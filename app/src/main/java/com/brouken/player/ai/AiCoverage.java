package com.brouken.player.ai;

import java.util.ArrayList;
import java.util.List;

/**
 * The parts of a video (in microseconds) whose audio has already been turned into subtitles.
 * Ranges are kept sorted and merged; tiny gaps are ignored.
 */
final class AiCoverage {

    /** Gaps shorter than this are treated as covered. */
    static final long TOLERANCE_US = 1_500_000L;

    private final ArrayList<long[]> ranges = new ArrayList<>();
    private long durationUs;

    synchronized void setDurationUs(long durationUs) {
        this.durationUs = Math.max(0, durationUs);
    }

    synchronized long durationUs() {
        return durationUs;
    }

    synchronized void clear() {
        ranges.clear();
    }

    synchronized boolean isEmpty() {
        return ranges.isEmpty();
    }

    synchronized void add(long startUs, long endUs) {
        long s = startUs < TOLERANCE_US ? 0 : startUs;
        long e = endUs;
        if (durationUs > 0) {
            if (e > durationUs - TOLERANCE_US) e = durationUs;
            if (s >= durationUs) return;
        }
        if (e <= s) return;
        ArrayList<long[]> out = new ArrayList<>(ranges.size() + 1);
        boolean placed = false;
        for (long[] r : ranges) {
            if (r[1] + TOLERANCE_US < s) {
                out.add(r);
            } else if (r[0] - TOLERANCE_US > e) {
                if (!placed) {
                    out.add(new long[]{s, e});
                    placed = true;
                }
                out.add(r);
            } else {
                s = Math.min(s, r[0]);
                e = Math.max(e, r[1]);
            }
        }
        if (!placed) out.add(new long[]{s, e});
        ranges.clear();
        ranges.addAll(out);
    }

    synchronized void addAll(List<long[]> list) {
        for (long[] r : list) add(r[0], r[1]);
    }

    synchronized boolean contains(long timeUs) {
        return rangeAt(timeUs) != null;
    }

    /** The covered range holding {@code timeUs}, or null. */
    synchronized long[] rangeAt(long timeUs) {
        for (long[] r : ranges) {
            if (r[0] > timeUs) return null;
            if (timeUs <= r[1]) return new long[]{r[0], r[1]};
        }
        return null;
    }

    /**
     * The first time at or after {@code fromUs} that still needs subtitles, or the duration when
     * everything from there to the end is done.
     */
    synchronized long firstGap(long fromUs) {
        long t = Math.max(0, fromUs);
        for (long[] r : ranges) {
            if (r[1] < t) continue;
            if (r[0] > t) break;
            t = r[1];
        }
        if (durationUs > 0 && t >= durationUs - TOLERANCE_US) return durationUs;
        return t;
    }

    /** Start of the first covered range after {@code timeUs}, or the duration. */
    synchronized long nextCoveredAfter(long timeUs) {
        for (long[] r : ranges) {
            if (r[0] > timeUs) return r[0];
        }
        return durationUs > 0 ? durationUs : timeUs;
    }

    synchronized boolean isComplete() {
        return durationUs > 0 && firstGap(0) >= durationUs;
    }

    synchronized long coveredUs() {
        long sum = 0;
        for (long[] r : ranges) sum += r[1] - r[0];
        return sum;
    }

    /** Share of the video already done, 0..1. */
    synchronized float fraction() {
        if (durationUs <= 0) return 0f;
        if (isComplete()) return 1f;
        return Math.min(0.999f, coveredUs() / (float) durationUs);
    }

    synchronized List<long[]> snapshot() {
        ArrayList<long[]> copy = new ArrayList<>(ranges.size());
        for (long[] r : ranges) copy.add(new long[]{r[0], r[1]});
        return copy;
    }

    synchronized AiCoverage copy() {
        AiCoverage c = new AiCoverage();
        c.durationUs = durationUs;
        for (long[] r : ranges) c.ranges.add(new long[]{r[0], r[1]});
        return c;
    }
}
