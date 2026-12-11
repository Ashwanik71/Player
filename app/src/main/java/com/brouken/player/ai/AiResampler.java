package com.brouken.player.ai;

/**
 * Streaming converter from mono float audio at any sample rate to 16 kHz (what Whisper and the
 * voice detector expect). A short moving-average filter limits aliasing, then linear interpolation.
 * Not thread-safe.
 */
final class AiResampler {

    static final int TARGET_RATE = 16_000;

    private final int srcRate;
    private final double step;
    private final float[] box;
    private int boxPos;
    private float boxSum;
    private int boxFill;
    /** Next output position, in input samples relative to the start of the next buffer (may be in [-1, 0)). */
    private double t;
    private float prev;
    private float[] filtered = new float[0];

    /** Offset (in microseconds, relative to the last input buffer's start) of the first output sample. */
    long lastFirstOffsetUs;

    AiResampler(int srcRate) {
        this.srcRate = srcRate;
        this.step = srcRate / (double) TARGET_RATE;
        this.box = new float[Math.max(1, (int) Math.round(step))];
    }

    int sourceRate() {
        return srcRate;
    }

    /** Returns the 16 kHz samples produced from {@code n} input samples. */
    float[] process(float[] in, int n) {
        lastFirstOffsetUs = Math.round(t * 1_000_000.0 / srcRate);
        if (n <= 0) return new float[0];
        if (srcRate == TARGET_RATE) {
            float[] copy = new float[n];
            System.arraycopy(in, 0, copy, 0, n);
            prev = in[n - 1];
            return copy;
        }
        if (filtered.length < n) filtered = new float[n];
        int k = box.length;
        for (int i = 0; i < n; i++) {
            boxSum += in[i] - box[boxPos];
            box[boxPos] = in[i];
            boxPos = (boxPos + 1) % k;
            if (boxFill < k) boxFill++;
            filtered[i] = boxSum / boxFill;
        }
        int estimate = (int) ((n - t) / step) + 2;
        float[] out = new float[Math.max(0, estimate)];
        int count = 0;
        while (t < n - 1) {
            int i0 = (int) Math.floor(t);
            double frac = t - i0;
            float a = i0 < 0 ? prev : filtered[i0];
            float b = filtered[i0 + 1];
            if (count == out.length) out = java.util.Arrays.copyOf(out, out.length * 2 + 16);
            out[count++] = (float) (a + (b - a) * frac);
            t += step;
        }
        prev = filtered[n - 1];
        t -= n;
        return count == out.length ? out : java.util.Arrays.copyOf(out, count);
    }
}
