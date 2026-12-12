package com.brouken.player.wled;

// Adapted from WLED TV's ScreenColorProcessor (leonida92/wled-tv, CC BY-NC 4.0).

import java.nio.ByteBuffer;
import java.util.List;

/**
 * Turns a small RGBA video snapshot into LED colors: black-bar probing, chroma-weighted
 * box sampling, calibration curves, adaptive temporal smoothing and wire encoding.
 * Allocation-free in steady state. Not thread-safe: used only from the sampler thread.
 */
public final class WledColorProcessor {

    public float lastTopCrop = -1f, lastBottomCrop = -1f, lastLeftCrop = -1f, lastRightCrop = -1f;

    private WledColorCalibration lutKey;
    private float[] lutR, lutG, lutB;
    private float gainR, gainG, gainB;

    private int probeWidth = -1;
    private int[] probeX = new int[0];
    private static final int[] OUTER_INDICES = {0, 1, 30, 31};
    private int probeHeight = -1;
    private int[] probeY = new int[0];

    private float[] smoothed = new float[0];
    /** Width of the soft black-level fade, in 0..255 steps. */
    private static final float BLACK_KNEE = 6f;

    public void reset() {
        smoothed = new float[0];
        lutKey = null;
        probeWidth = -1;
        probeHeight = -1;
        lastTopCrop = lastBottomCrop = lastLeftCrop = lastRightCrop = -1f;
    }

    // ------------------------------------------------------------------ sampling

    public boolean extractRawColors(ByteBuffer buf, int width, int height, int rowStride, int pixelStride,
                                    List<WledZoneMapper.Zone> zones, WledColorCalibration cal, byte[] out) {
        if (width <= 0 || height <= 0) return false;
        int leds = zones.size();
        if (leds == 0 || out.length < leds * 3) return false;
        prepareLut(cal);
        for (int i = 0; i < leds; i++) {
            sampleBox(buf, width, height, rowStride, pixelStride, zones.get(i), cal, out, i * 3);
        }
        return true;
    }

    private void sampleBox(ByteBuffer buf, int width, int height, int rowStride, int pixelStride,
                           WledZoneMapper.Zone z, WledColorCalibration cal, byte[] out, int off) {
        int x0 = clamp((int) (z.left * width), 0, width - 1);
        int x1 = clamp((int) (z.right * width), x0 + 1, width);
        int y0 = clamp((int) (z.top * height), 0, height - 1);
        int y1 = clamp((int) (z.bottom * height), y0 + 1, height);
        // Stay one pixel inside larger zones, so a neighbouring edge never bleeds in (as WLED TV).
        if (x1 - x0 >= 4) { x0++; x1--; }
        if (y1 - y0 >= 4) { y0++; y1--; }
        int stepX = Math.max(1, Math.max(1, x1 - x0) / 8);
        int stepY = Math.max(1, Math.max(1, y1 - y0) / 8);
        int limit = buf.limit();

        double sumR = 0, sumG = 0, sumB = 0, weightSum = 0;
        for (int y = y0; y < y1; y += stepY) {
            int rowOffset = y * rowStride;
            for (int x = x0; x < x1; x += stepX) {
                int p = rowOffset + x * pixelStride;
                if (p + 3 > limit) continue;
                int r = buf.get(p) & 0xFF;
                int g = buf.get(p + 1) & 0xFF;
                int b = buf.get(p + 2) & 0xFF;
                int max = Math.max(r, Math.max(g, b));
                int min = Math.min(r, Math.min(g, b));
                double chroma = (max - min) / 255.0;
                double luma = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
                // Vivid pixels count more than washed-out ones; the floor keeps dark pixels in the average.
                double w = 0.35 + luma + chroma * 2.0;
                sumR += r * w;
                sumG += g * w;
                sumB += b * w;
                weightSum += w;
            }
        }

        float outR = 0f, outG = 0f, outB = 0f;
        if (weightSum >= 0.001) {
            outR = (float) (sumR / weightSum);
            outG = (float) (sumG / weightSum);
            outB = (float) (sumB / weightSum);
            float cutoff = clamp(cal.blackThreshold, 0, 50);
            float raw = Math.max(outR, Math.max(outG, outB));
            if (raw <= cutoff) {
                outR = outG = outB = 0f;
            } else {
                outR = lutR[clamp(Math.round(outR), 0, 255)];
                outG = lutG[clamp(Math.round(outG), 0, 255)];
                outB = lutB[clamp(Math.round(outB), 0, 255)];
                float sat = clampF(cal.saturation, 0.5f, 3f);
                if (sat != 1f) {
                    // Fade the boost in just above the black cutoff so dark noise is not amplified.
                    float satScale = clampF((raw - cutoff) / 20f, 0f, 1f);
                    float eff = 1f + (sat - 1f) * satScale;
                    float gray = 0.299f * outR + 0.587f * outG + 0.114f * outB;
                    outR = gray + (outR - gray) * eff;
                    outG = gray + (outG - gray) * eff;
                    outB = gray + (outB - gray) * eff;
                }
                // Soft black level: fade in over a few steps above the cutoff instead of
                // snapping on, which stops dark scenes from flickering on and off.
                float knee = clampF((raw - cutoff) / BLACK_KNEE, 0f, 1f);
                outR *= gainR * knee;
                outG *= gainG * knee;
                outB *= gainB * knee;
            }
        }
        out[off] = (byte) clamp(Math.round(outR), 0, 255);
        out[off + 1] = (byte) clamp(Math.round(outG), 0, 255);
        out[off + 2] = (byte) clamp(Math.round(outB), 0, 255);
    }

    private void prepareLut(WledColorCalibration cal) {
        if (lutKey != null && lutKey.sameAs(cal)) return;
        float contrast = clampF(cal.contrast, 0.5f, 1.5f);
        float scale = clamp(cal.maxBrightness, 0, 255) / 255f;
        lutR = new float[256];
        lutG = new float[256];
        lutB = new float[256];
        float gR = clampF(cal.gammaR, 0.5f, 2.5f);
        float gG = clampF(cal.gammaG, 0.5f, 2.5f);
        float gB = clampF(cal.gammaB, 0.5f, 2.5f);
        for (int i = 0; i < 256; i++) {
            lutR[i] = curve(i, gR, contrast);
            lutG[i] = curve(i, gG, contrast);
            lutB[i] = curve(i, gB, contrast);
        }
        gainR = clampF(cal.gainR, 0.2f, 2.5f) * scale;
        gainG = clampF(cal.gainG, 0.2f, 2.5f) * scale;
        gainB = clampF(cal.gainB, 0.2f, 2.5f) * scale;
        lutKey = cal;
    }

    private static float curve(int i, float gamma, float contrast) {
        float v = gamma != 1f ? 255f * (float) Math.pow(i / 255f, gamma) : i;
        if (contrast != 1f) v = Math.max(0f, 128f + (v - 128f) * contrast);
        return v;
    }

    // ------------------------------------------------------------------ smoothing

    /**
     * Motion smoothing, one step per LED update: moves every LED part of the way towards its
     * target color. {@code factor} is WLED TV's smoothing factor (share of the new color per
     * 60 Hz step; 1 = instant) and is rescaled for the actual update rate, so the feel is the
     * same at 30, 60 or 90 updates per second. With {@code adaptive}, big scene changes
     * (cuts, flashes) are followed faster than slow fades, as in WLED TV.
     * Returns true if any output byte changed.
     */
    public boolean smoothStep(byte[] target, int leds, float factor, boolean adaptive, float ticksPerSecond, byte[] out) {
        int total = leds * 3;
        if (total <= 0 || target.length < total || out.length < total) return false;
        if (smoothed.length != total) {
            smoothed = new float[total];
            for (int i = 0; i < total; i++) smoothed[i] = target[i] & 0xFF;
        }
        float base = clampF(factor, 0.05f, 1f);
        float alpha60 = base;
        if (adaptive && base < 1f) {
            double sumSq = 0;
            for (int i = 0; i < leds; i++) {
                int idx = i * 3;
                float dr = (target[idx] & 0xFF) - smoothed[idx];
                float dg = (target[idx + 1] & 0xFF) - smoothed[idx + 1];
                float db = (target[idx + 2] & 0xFF) - smoothed[idx + 2];
                sumSq += dr * dr + dg * dg + db * db;
            }
            double avgDistance = Math.sqrt(sumSq / leds);
            float maxAlpha = base >= 0.70f ? 0.90f : Math.max(base, Math.min(base * 1.6f, 0.55f));
            if (avgDistance >= 60.0) alpha60 = maxAlpha;
            else if (avgDistance >= 30.0) alpha60 = base + (float) ((avgDistance - 30.0) / 30.0) * (maxAlpha - base);
        }
        float alpha = alpha60;
        float steps = 60f / clampF(ticksPerSecond, 10f, 240f);
        if (alpha60 < 1f && steps != 1f) {
            alpha = clampF(1f - (float) Math.pow(1f - alpha60, steps), 0.005f, 1f);
        }
        float keep = 1f - alpha;
        boolean changed = false;
        for (int i = 0; i < total; i++) {
            float t = target[i] & 0xFF;
            float v = smoothed[i] * keep + t * alpha;
            // Land exactly on the target once within half a step, so fades finish cleanly.
            if (Math.abs(t - v) < 0.5f) v = t;
            smoothed[i] = v;
            byte b = (byte) clamp((int) (v + 0.5f), 0, 255);
            if (out[i] != b) {
                out[i] = b;
                changed = true;
            }
        }
        return changed;
    }

    public void resetSmoothing() {
        smoothed = new float[0];
    }

    // ------------------------------------------------------------------ black bars

    public void scanBorderProbes(ByteBuffer buf, int width, int height, int rowStride, int pixelStride) {
        if (width < 8 || height < 8) return;
        detectLetterbox(buf, width, height, rowStride, pixelStride);
        detectPillarbox(buf, width, height, rowStride, pixelStride);
    }

    private void detectLetterbox(ByteBuffer buf, int width, int height, int rowStride, int pixelStride) {
        if (probeWidth != width || probeX.length == 0) {
            probeWidth = width;
            int[] probes = new int[32];
            int leftMin = (int) (width * 0.12f), leftMax = (int) (width * 0.35f);
            float leftStep = (leftMax - leftMin) / 15f;
            for (int i = 0; i < 16; i++) probes[i] = clamp((int) (leftMin + i * leftStep), 0, width - 1);
            int rightMin = (int) (width * 0.65f), rightMax = (int) (width * 0.88f);
            float rightStep = (rightMax - rightMin) / 15f;
            for (int i = 0; i < 16; i++) probes[16 + i] = clamp((int) (rightMin + i * rightStep), 0, width - 1);
            probeX = probes;
        }
        int maxRows = (int) (height * 0.22f);

        int foundTop = -1;
        for (int y = 0; y < maxRows; y++) {
            int row = y * rowStride;
            int l = 0, r = 0;
            for (int i = 0; i < 16; i++) if (nonBlack(buf, row + probeX[i] * pixelStride)) l++;
            for (int i = 16; i < 32; i++) if (nonBlack(buf, row + probeX[i] * pixelStride)) r++;
            if ((l >= 2 && r >= 2) || l + r >= 4) {
                foundTop = y;
                break;
            }
        }

        // Bottom-up scan that ignores subtitle-like rows (bright text, dark outer probes).
        int subtitleMaxDist = (int) (height * 0.125f);
        int foundBottom = -1;
        for (int y = height - 1; y >= height - maxRows; y--) {
            int dist = height - 1 - y;
            int row = y * rowStride;
            int l = 0, r = 0, maxVal = 0;
            for (int px : probeX) {
                int o = row + px * pixelStride;
                if (o + 3 > buf.limit()) continue;
                int m = Math.max(buf.get(o) & 0xFF, Math.max(buf.get(o + 1) & 0xFF, buf.get(o + 2) & 0xFF));
                if (m > maxVal) maxVal = m;
            }
            for (int i = 0; i < 16; i++) if (nonBlack(buf, row + probeX[i] * pixelStride)) l++;
            for (int i = 16; i < 32; i++) if (nonBlack(buf, row + probeX[i] * pixelStride)) r++;
            int total = l + r;
            boolean outerLight = false;
            for (int oi : OUTER_INDICES) {
                if (nonBlack(buf, row + probeX[oi] * pixelStride)) {
                    outerLight = true;
                    break;
                }
            }
            boolean subtitle = dist <= subtitleMaxDist && !outerLight && maxVal > 40 && total <= 6;
            boolean scene = (l >= 2 && r >= 2) || total >= 4;
            if (scene && !subtitle) {
                foundBottom = dist;
                break;
            }
        }
        lastTopCrop = foundTop >= 0 ? (float) foundTop / height : -1f;
        lastBottomCrop = foundBottom >= 0 ? (float) foundBottom / height : -1f;
    }

    private void detectPillarbox(ByteBuffer buf, int width, int height, int rowStride, int pixelStride) {
        if (probeHeight != height || probeY.length == 0) {
            probeHeight = height;
            int[] probes = new int[16];
            int minH = (int) (height * 0.15f), maxH = (int) (height * 0.85f);
            float step = (maxH - minH) / 15f;
            for (int i = 0; i < 16; i++) probes[i] = clamp((int) (minH + i * step), 0, height - 1);
            probeY = probes;
        }
        int maxCols = (int) (width * 0.20f);
        int foundLeft = -1;
        for (int x = 0; x < maxCols; x++) {
            if (columnHasContent(buf, x, rowStride, pixelStride)) {
                foundLeft = x;
                break;
            }
        }
        int foundRight = -1;
        for (int x = width - 1; x >= width - maxCols; x--) {
            if (columnHasContent(buf, x, rowStride, pixelStride)) {
                foundRight = width - 1 - x;
                break;
            }
        }
        lastLeftCrop = foundLeft >= 0 ? (float) foundLeft / width : -1f;
        lastRightCrop = foundRight >= 0 ? (float) foundRight / width : -1f;
    }

    private boolean columnHasContent(ByteBuffer buf, int x, int rowStride, int pixelStride) {
        int upper = 0, lower = 0;
        for (int i = 0; i < 8; i++) if (nonBlack(buf, probeY[i] * rowStride + x * pixelStride)) upper++;
        for (int i = 8; i < 16; i++) if (nonBlack(buf, probeY[i] * rowStride + x * pixelStride)) lower++;
        return (upper >= 2 && lower >= 2) || upper + lower >= 4;
    }

    private static boolean nonBlack(ByteBuffer buf, int offset) {
        if (offset < 0 || offset + 3 > buf.limit()) return false;
        int r = buf.get(offset) & 0xFF;
        int g = buf.get(offset + 1) & 0xFF;
        int b = buf.get(offset + 2) & 0xFF;
        int max = Math.max(r, Math.max(g, b));
        float luma = 0.299f * r + 0.587f * g + 0.114f * b;
        return max >= 7 || luma >= 6f;
    }

    // ------------------------------------------------------------------ wire encoding

    /**
     * Converts canonical RGB into the strip's byte layout. For RGBW strips the white channel
     * takes the common part of R, G and B. Returns bytes written (0 on bad input).
     */
    public static int encodeWireFrame(byte[] src, int leds, WledSettings.ColorOrder order,
                                      boolean rgbw, byte[] out) {
        return encodeWireFrame(src, leds, order, rgbw, WledSettings.RgbwMode.AUTO_SUBTRACT, out);
    }

    /**
     * RGBW modes (as WLED TV): AUTO_SUBTRACT moves the common part of R, G, B to the white LED;
     * AUTO_ADD keeps R, G, B and adds that white on top (brighter); OFF leaves white dark.
     */
    public static int encodeWireFrame(byte[] src, int leds, WledSettings.ColorOrder order,
                                      boolean rgbw, WledSettings.RgbwMode mode, byte[] out) {
        if (leds <= 0 || src.length < leds * 3) return 0;
        int bpl = rgbw ? 4 : 3;
        int required = leds * bpl;
        if (out.length < required) return 0;
        if (!rgbw && order == WledSettings.ColorOrder.RGB) {
            System.arraycopy(src, 0, out, 0, required);
            return required;
        }
        int dst = 0;
        for (int i = 0; i < leds; i++) {
            int s = i * 3;
            int r = src[s] & 0xFF, g = src[s + 1] & 0xFF, b = src[s + 2] & 0xFF, w = 0;
            if (rgbw && mode != WledSettings.RgbwMode.OFF) {
                w = Math.min(r, Math.min(g, b));
                if (mode == WledSettings.RgbwMode.AUTO_SUBTRACT) {
                    r -= w;
                    g -= w;
                    b -= w;
                }
            }
            int c0, c1, c2;
            switch (order) {
                case GRB: c0 = g; c1 = r; c2 = b; break;
                case BGR: c0 = b; c1 = g; c2 = r; break;
                case BRG: c0 = b; c1 = r; c2 = g; break;
                case RBG: c0 = r; c1 = b; c2 = g; break;
                case GBR: c0 = g; c1 = b; c2 = r; break;
                case RGB:
                default: c0 = r; c1 = g; c2 = b; break;
            }
            out[dst++] = (byte) c0;
            out[dst++] = (byte) c1;
            out[dst++] = (byte) c2;
            if (rgbw) out[dst++] = (byte) w;
        }
        return required;
    }

    static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    static float clampF(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
