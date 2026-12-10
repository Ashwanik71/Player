package com.brouken.player.wled;

import java.util.Locale;

/** Numbers from one playback session, shown on the LED settings page to check things are working. */
public final class WledSessionStats {
    public final long durationMs;
    public final long framesSent;
    public final long snapshotFailures;
    public final float averageSnapshotMs;
    public final float averageProcessMs;

    WledSessionStats(long durationMs, long framesSent, long snapshotFailures,
                     float averageSnapshotMs, float averageProcessMs) {
        this.durationMs = durationMs;
        this.framesSent = framesSent;
        this.snapshotFailures = snapshotFailures;
        this.averageSnapshotMs = averageSnapshotMs;
        this.averageProcessMs = averageProcessMs;
    }

    public String describe() {
        long seconds = durationMs / 1000;
        String duration = seconds >= 60 ? (seconds / 60) + "m " + (seconds % 60) + "s" : seconds + "s";
        float fps = durationMs > 0 ? framesSent * 1000f / durationMs : 0f;
        return String.format(Locale.US,
                "%s, %d LED frames (%.1f per second), snapshot %.1f ms, color math %.1f ms, %d failed snapshots",
                duration, framesSent, fps, averageSnapshotMs, averageProcessMs, snapshotFailures);
    }
}
