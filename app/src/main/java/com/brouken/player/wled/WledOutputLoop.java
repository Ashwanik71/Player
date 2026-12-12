package com.brouken.player.wled;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

/**
 * Steady LED update clock (default 60 per second) on its own high-priority thread: each tick
 * runs one smoothing step and sends the frame (see {@link WledAmbientEngine#tick}).
 */
final class WledOutputLoop {

    private static final String TAG = "WledOutputLoop";

    private final WledAmbientEngine engine;
    private final WledFrameSampler.SettingsProvider settings;
    private final HandlerThread thread = new HandlerThread("JustPlayerWledOut", Process.THREAD_PRIORITY_DISPLAY);
    private Handler handler;
    private volatile boolean running;
    private double nextAt;
    private final Runnable tick = this::runTick;

    WledOutputLoop(WledAmbientEngine engine, WledFrameSampler.SettingsProvider settings) {
        this.engine = engine;
        this.settings = settings;
    }

    void start() {
        thread.start();
        handler = new Handler(thread.getLooper());
        running = true;
        nextAt = SystemClock.uptimeMillis();
        handler.post(tick);
    }

    void stop() {
        running = false;
        if (handler != null) handler.removeCallbacksAndMessages(null);
        thread.quitSafely();
    }

    private void runTick() {
        if (!running) return;
        WledSettings s = settings.get();
        long now = SystemClock.uptimeMillis();
        try {
            engine.tick(s, now);
        } catch (Exception e) {
            Log.w(TAG, "LED update failed", e);
        }
        double interval = 1000.0 / Math.max(20, s.outputFps);
        nextAt += interval;
        // If we fell far behind (thread stalled), restart the clock instead of bursting.
        if (nextAt < now - interval) nextAt = now + interval;
        Handler h = handler;
        if (h != null && running) h.postAtTime(tick, (long) nextAt);
    }
}
