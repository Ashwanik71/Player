package com.brouken.player.wled;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * One step per video snapshot: black-bar probing, per-LED sampling, smoothing, wire encoding, UDP.
 * Settings arrive with every call as an immutable snapshot, so settings changes never race the loop.
 */
public final class WledAmbientEngine {

    private final WledFrameSink sink;
    private final WledColorProcessor processor = new WledColorProcessor();
    private final WledZoneMapper zoneMapper = new WledZoneMapper();

    private WledSettings current;
    private WledColorCalibration calibration;
    private float stepsPer60Hz = 2f;
    private byte[] rawRgb = new byte[0];
    private byte[] smoothRgb = new byte[0];
    private byte[] wire = new byte[0];

    private volatile long framesSent;

    public WledAmbientEngine(WledFrameSink sink) {
        this.sink = sink;
    }

    public long framesSent() { return framesSent; }

    public float detectedTopBar() { return zoneMapper.currentTopCrop(); }

    /** Processes one RGBA snapshot (R at byte 0 of each pixel) and sends it. Returns UDP packets sent. */
    public int processFrame(WledSettings s, ByteBuffer buf, int width, int height, int rowStride, int pixelStride) {
        apply(s);
        int leds = s.totalLeds();
        if (leds <= 0 || width <= 0 || height <= 0) return 0;
        if (s.autoLetterbox) {
            processor.scanBorderProbes(buf, width, height, rowStride, pixelStride);
            zoneMapper.updateDetectedBorders(processor.lastTopCrop, processor.lastBottomCrop,
                    processor.lastLeftCrop, processor.lastRightCrop);
        }
        List<WledZoneMapper.Zone> zones = zoneMapper.zones(s);
        if (zones.size() != leds) return 0;
        if (!processor.extractRawColors(buf, width, height, rowStride, pixelStride, zones, calibration, rawRgb)) {
            return 0;
        }
        processor.applySmoothing(rawRgb, leds, s.responsePercent / 100f, smoothRgb, stepsPer60Hz);
        return sendRgb(s, smoothRgb, leds);
    }

    /** Sends canonical RGB bytes (leds x 3) after color-order / RGBW encoding. */
    public int sendRgb(WledSettings s, byte[] rgb, int leds) {
        int required = leds * s.wireBytesPerLed();
        if (wire.length != required) wire = new byte[required];
        int written = WledColorProcessor.encodeWireFrame(rgb, leds, s.colorOrder, s.wireBytesPerLed() == 4, wire);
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

    private void apply(WledSettings s) {
        if (s == current) return;
        WledSettings previous = current;
        current = s;
        calibration = s.toCalibration();
        stepsPer60Hz = 60f / s.safeFps();
        int size = s.totalLeds() * 3;
        if (rawRgb.length != size) {
            rawRgb = new byte[size];
            smoothRgb = new byte[size];
        }
        if (previous != null && previous.autoLetterbox != s.autoLetterbox) zoneMapper.reset();
    }
}
