package com.brouken.player.wled;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * The LED pipeline, split in two like WLED TV:
 * <ul>
 *   <li>{@link #captureFrame} (snapshot thread): black-bar probing and per-LED colors from each
 *       video snapshot; publishes them as the new target.</li>
 *   <li>{@link #tick} (output thread, steady 60 Hz): one motion-smoothing step towards the latest
 *       target, then wire encoding and UDP. New colors go out within one tick of being read,
 *       and fades are drawn at the full update rate even when snapshots are slower.</li>
 * </ul>
 * Settings arrive with every call as an immutable snapshot, so changes never race the loops.
 */
public final class WledAmbientEngine {

    /** Resend an unchanged frame this often, so WLED stays in realtime mode (its timeout is ~2.5 s). */
    private static final long KEEPALIVE_MS = 500L;
    private static final long PREVIEW_EVERY_MS = 50L;

    private final WledFrameSink sink;

    // Snapshot thread.
    private final WledColorProcessor captureProcessor = new WledColorProcessor();
    private final WledZoneMapper zoneMapper = new WledZoneMapper();
    private WledSettings captureSettings;
    private WledColorCalibration calibration;
    private byte[] raw = new byte[0];

    // Shared between the threads.
    private final Object lock = new Object();
    private byte[] published = new byte[0];
    private int publishedLeds;
    private long publishedVersion;
    private volatile List<WledZoneMapper.Zone> lastZones;
    private volatile float[] lastCrops = new float[4];
    private volatile String detectedLabel = "16:9";
    private volatile byte[] previewRgb;
    private volatile long captures;
    private volatile long framesSent;
    private volatile float captureRate;
    private volatile float sendRate;

    // Output thread.
    private final WledColorProcessor outputProcessor = new WledColorProcessor();
    private byte[] target = new byte[0];
    private byte[] smooth = new byte[0];
    private byte[] wire = new byte[0];
    private long seenVersion = -1;
    private boolean haveTarget;
    private boolean sentOnce;
    private long lastSendAt;
    private long lastPreviewAt;
    private long rateWindowStart;
    private long rateCaptures;
    private long rateSends;

    public WledAmbientEngine(WledFrameSink sink) {
        this.sink = sink;
    }

    public long framesSent() { return framesSent; }

    public long captures() { return captures; }

    /** Snapshots read per second (last second). */
    public float captureRate() { return captureRate; }

    /** LED frames sent per second (last second); lower than the update rate when the picture is still. */
    public float sendRate() { return sendRate; }

    public String detectedLabel() { return detectedLabel; }

    public float[] crops() { return lastCrops; }

    public List<WledZoneMapper.Zone> zones() { return lastZones; }

    /** The colors currently on the strip (RGB per LED), refreshed about 20 times a second. */
    public byte[] previewColors() { return previewRgb; }

    // ------------------------------------------------------------------ snapshot thread

    /** Reads LED colors from one RGBA snapshot (R at byte 0 of each pixel) and makes them the new target. */
    public void captureFrame(WledSettings s, ByteBuffer buf, int width, int height, int rowStride, int pixelStride) {
        if (s != captureSettings) {
            WledSettings previous = captureSettings;
            captureSettings = s;
            calibration = s.toCalibration();
            if (previous != null && previous.aspectMode != s.aspectMode) zoneMapper.reset();
        }
        int leds = s.totalLeds();
        if (leds <= 0 || width <= 0 || height <= 0) return;
        if (raw.length != leds * 3) raw = new byte[leds * 3];
        if (s.autoLetterbox) {
            captureProcessor.scanBorderProbes(buf, width, height, rowStride, pixelStride);
            zoneMapper.updateDetectedBorders(captureProcessor.lastTopCrop, captureProcessor.lastBottomCrop,
                    captureProcessor.lastLeftCrop, captureProcessor.lastRightCrop);
            detectedLabel = zoneMapper.detectedLabel();
        }
        List<WledZoneMapper.Zone> zones = zoneMapper.zones(s);
        if (zones.size() != leds) return;
        if (!captureProcessor.extractRawColors(buf, width, height, rowStride, pixelStride, zones, calibration, raw)) {
            return;
        }
        synchronized (lock) {
            if (published.length != raw.length) published = new byte[raw.length];
            System.arraycopy(raw, 0, published, 0, raw.length);
            publishedLeds = leds;
            publishedVersion++;
        }
        lastZones = zones;
        lastCrops = zoneMapper.effectiveCrops(s);
        captures++;
    }

    // ------------------------------------------------------------------ output thread

    /** One output step: smooth towards the latest target and send if anything changed. Returns true if sent. */
    public boolean tick(WledSettings s, long nowMs) {
        updateRates(nowMs);
        int leds = s.totalLeds();
        if (leds <= 0) return false;
        synchronized (lock) {
            if (publishedVersion != seenVersion && publishedLeds == leds && published.length == leds * 3) {
                if (target.length != published.length) target = new byte[published.length];
                System.arraycopy(published, 0, target, 0, published.length);
                seenVersion = publishedVersion;
                haveTarget = true;
            }
        }
        if (!haveTarget || target.length != leds * 3) return false;
        if (smooth.length != leds * 3) {
            smooth = new byte[leds * 3];
            outputProcessor.resetSmoothing();
            sentOnce = false;
        }
        boolean changed = outputProcessor.smoothStep(target, leds, s.smoothingFactor(), s.adaptiveSmoothing,
                s.outputFps, smooth);
        if (nowMs - lastPreviewAt >= PREVIEW_EVERY_MS) {
            lastPreviewAt = nowMs;
            previewRgb = smooth.clone();
        }
        if (sentOnce && !changed && nowMs - lastSendAt < KEEPALIVE_MS) return false;
        int packets = sendRgb(s, smooth, leds);
        lastSendAt = nowMs;
        sentOnce = true;
        return packets > 0;
    }

    private void updateRates(long nowMs) {
        if (rateWindowStart == 0) {
            rateWindowStart = nowMs;
            rateCaptures = captures;
            rateSends = framesSent;
            return;
        }
        long elapsed = nowMs - rateWindowStart;
        if (elapsed < 1000) return;
        captureRate = (captures - rateCaptures) * 1000f / elapsed;
        sendRate = (framesSent - rateSends) * 1000f / elapsed;
        rateWindowStart = nowMs;
        rateCaptures = captures;
        rateSends = framesSent;
    }

    // ------------------------------------------------------------------ sending

    /** Sends canonical RGB bytes (leds x 3) after color-order / RGBW encoding. */
    public int sendRgb(WledSettings s, byte[] rgb, int leds) {
        int required = leds * s.wireBytesPerLed();
        if (wire.length != required) wire = new byte[required];
        int written = WledColorProcessor.encodeWireFrame(rgb, leds, s.colorOrder, s.wireBytesPerLed() == 4,
                s.rgbwMode, wire);
        if (written == 0) return 0;
        int packets = sink.send(s, wire, leds);
        if (packets > 0) framesSent++;
        return packets;
    }

    public int sendBlack(WledSettings s) {
        int leds = s.totalLeds();
        if (leds <= 0) return 0;
        return sendRgb(s, new byte[leds * 3], leds);
    }
}
