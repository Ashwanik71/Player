package com.brouken.player.wled;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Takes a tiny snapshot (160x90 by default) of the player's own video surface up to 60 times a
 * second and feeds it to {@link WledAmbientEngine}; a separate {@link WledOutputLoop} sends the
 * smoothed colors at a steady rate.
 *
 * This replaces full-screen recording (MediaProjection): the GPU only scales the current
 * video frame down into a 57 KB bitmap, and the color math runs over 14,400 pixels.
 * Player controls and subtitles are not in the video surface, so they never tint the LEDs.
 */
public final class WledFrameSampler {

    public interface SettingsProvider { WledSettings get(); }

    /** Returns the current video view; called from a background thread, so only return a reference. */
    public interface ViewProvider { View get(); }

    /** Must be safe to call from a background thread (do not call ExoPlayer here). */
    public interface PlayingProvider { boolean isPlaying(); }

    private static final String TAG = "WledFrameSampler";
    private static final long COPY_TIMEOUT_MS = 1000L;
    /** While paused, keep refreshing so WLED stays on the paused picture (its realtime timeout is ~2.5 s). */
    private static final long PAUSED_INTERVAL_MS = 200L;
    private static final int FAILURE_BACKOFF_THRESHOLD = 10;
    private static final long FAILURE_INTERVAL_MS = 500L;
    private static final int FAILURE_LOG_THRESHOLD = 30;

    private final WledAmbientEngine engine;
    private final SettingsProvider settingsProvider;
    private final ViewProvider viewProvider;
    private final PlayingProvider playingProvider;

    private final HandlerThread thread = new HandlerThread("JustPlayerWledLeds", Process.THREAD_PRIORITY_DISPLAY);
    private Handler handler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final WledOutputLoop output;
    // Snapshot buffers; replaced (on the snapshot thread, between copies) when the resolution setting changes.
    private Bitmap bitmap;
    private ByteBuffer pixels;
    private int sampleWidth, sampleHeight;
    private volatile float averageSnapshotMs;

    private volatile boolean running;

    // Sampler-thread state.
    private int copyGeneration;
    private int pendingCopy;
    private long copyStartedAt;
    private long tickStartedAt;
    private int consecutiveFailures;

    private final long startedAt = SystemClock.uptimeMillis();
    private final AtomicLong framesProcessed = new AtomicLong();
    private final AtomicLong snapshotFailures = new AtomicLong();
    private final AtomicLong snapshotMsTotal = new AtomicLong();
    private final AtomicLong processMsTotal = new AtomicLong();

    private final Runnable tick = this::runTick;

    WledFrameSampler(WledAmbientEngine engine, SettingsProvider settingsProvider,
                     ViewProvider viewProvider, PlayingProvider playingProvider) {
        this.engine = engine;
        this.settingsProvider = settingsProvider;
        this.viewProvider = viewProvider;
        this.playingProvider = playingProvider;
        this.output = new WledOutputLoop(engine, settingsProvider);
    }

    /** Average time the GPU takes to hand over a snapshot, in ms (recent frames). */
    float averageSnapshotMs() { return averageSnapshotMs; }

    long snapshotFailures() { return snapshotFailures.get(); }

    WledAmbientEngine engine() { return engine; }

    void start() {
        thread.start();
        handler = new Handler(thread.getLooper());
        running = true;
        handler.post(tick);
        output.start();
    }

    /** Stops sampling and returns this session's numbers. Safe from any thread. */
    WledSessionStats stop() {
        running = false;
        output.stop();
        if (handler != null) handler.removeCallbacksAndMessages(null);
        thread.quitSafely();
        long frames = framesProcessed.get();
        return new WledSessionStats(
                SystemClock.uptimeMillis() - startedAt,
                engine.framesSent(),
                snapshotFailures.get(),
                frames > 0 ? (float) snapshotMsTotal.get() / frames : 0f,
                frames > 0 ? (float) processMsTotal.get() / frames : 0f);
    }

    private void runTick() {
        if (!running) return;
        tickStartedAt = SystemClock.uptimeMillis();
        ensureBuffers(settingsProvider.get().resolution);
        View view = viewProvider.get();
        if (view instanceof SurfaceView) {
            copyFromSurface((SurfaceView) view);
        } else if (view instanceof TextureView) {
            copyFromTexture((TextureView) view);
        } else {
            onSnapshot(false, -100);
        }
    }

    private void ensureBuffers(WledSettings.Resolution r) {
        if (bitmap != null && sampleWidth == r.width && sampleHeight == r.height) return;
        sampleWidth = r.width;
        sampleHeight = r.height;
        bitmap = Bitmap.createBitmap(sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888);
        pixels = ByteBuffer.allocateDirect(sampleWidth * sampleHeight * 4);
    }

    private void copyFromSurface(SurfaceView view) {
        final Handler h = handler;
        if (h == null) return;
        Surface surface = view.getHolder() != null ? view.getHolder().getSurface() : null;
        if (surface == null || !surface.isValid()) {
            onSnapshot(false, -101);
            return;
        }
        final int generation = ++copyGeneration;
        pendingCopy = generation;
        copyStartedAt = SystemClock.uptimeMillis();
        try {
            PixelCopy.request(view, bitmap, result -> {
                if (pendingCopy == generation) {
                    pendingCopy = 0;
                    onSnapshot(result == PixelCopy.SUCCESS, result);
                }
            }, h);
            // Safety net in case the platform never answers.
            h.postDelayed(() -> {
                if (pendingCopy == generation) {
                    pendingCopy = 0;
                    onSnapshot(false, -102);
                }
            }, COPY_TIMEOUT_MS);
        } catch (Exception e) {
            // Surface released between the check and the request, or a device-specific refusal.
            pendingCopy = 0;
            onSnapshot(false, -103);
        }
    }

    private void copyFromTexture(final TextureView view) {
        final Bitmap target = bitmap;
        final int generation = ++copyGeneration;
        pendingCopy = generation;
        copyStartedAt = SystemClock.uptimeMillis();
        mainHandler.post(() -> {
            boolean ok = false;
            try {
                if (running && view.isAvailable()) {
                    view.getBitmap(target);
                    ok = true;
                }
            } catch (Exception ignored) {
            }
            final boolean success = ok;
            Handler h = handler;
            if (h != null) {
                h.post(() -> {
                    if (pendingCopy == generation) {
                        pendingCopy = 0;
                        onSnapshot(success, success ? PixelCopy.SUCCESS : -104);
                    }
                });
            }
        });
    }

    private void onSnapshot(boolean success, int code) {
        if (!running) return;
        WledSettings s = settingsProvider.get();
        long now = SystemClock.uptimeMillis();
        if (success) {
            long snapshotMs = now - copyStartedAt;
            averageSnapshotMs = averageSnapshotMs == 0f ? snapshotMs : averageSnapshotMs * 0.9f + snapshotMs * 0.1f;
            try {
                pixels.rewind();
                bitmap.copyPixelsToBuffer(pixels);
                pixels.rewind();
                engine.captureFrame(s, pixels, sampleWidth, sampleHeight, sampleWidth * 4, 4);
                framesProcessed.incrementAndGet();
                snapshotMsTotal.addAndGet(snapshotMs);
                processMsTotal.addAndGet(SystemClock.uptimeMillis() - now);
                consecutiveFailures = 0;
            } catch (Exception e) {
                Log.w(TAG, "LED frame processing failed", e);
            }
        } else {
            snapshotFailures.incrementAndGet();
            consecutiveFailures++;
            if (consecutiveFailures == FAILURE_LOG_THRESHOLD) {
                Log.w(TAG, "Video snapshots keep failing (code " + code + "); protected video or no frame yet");
            }
        }
        scheduleNext(s);
    }

    private void scheduleNext(WledSettings s) {
        Handler h = handler;
        if (h == null || !running) return;
        long interval;
        if (consecutiveFailures >= FAILURE_BACKOFF_THRESHOLD) {
            interval = FAILURE_INTERVAL_MS;
        } else if (!playingProvider.isPlaying()) {
            interval = PAUSED_INTERVAL_MS;
        } else {
            interval = 1000L / Math.max(10, s.captureFps);
        }
        long elapsed = SystemClock.uptimeMillis() - tickStartedAt;
        h.postDelayed(tick, Math.max(1L, interval - elapsed));
    }
}
