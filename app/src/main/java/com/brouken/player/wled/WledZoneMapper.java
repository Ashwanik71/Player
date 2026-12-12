package com.brouken.player.wled;

// Adapted from WLED TV's FixtureGeometryEngine (leonida92/wled-tv, CC BY-NC 4.0).

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Works out which part of the picture each LED looks at, in strip order, and tracks
 * letterbox / pillarbox bars so the edge LEDs follow the real picture edge.
 * Not thread-safe: used only from the sampler thread.
 */
public final class WledZoneMapper {

    public enum Edge { TOP, RIGHT, BOTTOM, LEFT }

    /** A rectangle in normalized picture coordinates (0..1). */
    public static final class Zone {
        public final float left, top, right, bottom;

        Zone(float left, float top, float right, float bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    private float detectedTopCrop, detectedBottomCrop, candidateTopCrop;
    private int stableFrameCount;
    private float detectedLeftCrop, detectedRightCrop, candidateLeftCrop;
    private int stablePillarFrameCount;

    private List<Zone> cachedZones;
    private WledSettings cachedFor;
    private final float[] cachedCrops = new float[4];

    public float currentTopCrop() { return detectedTopCrop; }

    /** Crops in use (top, bottom, left, right): detected ones in Auto mode, else the chosen preset/custom values. */
    public float[] effectiveCrops(WledSettings s) {
        if (s.autoLetterbox) return new float[]{detectedTopCrop, detectedBottomCrop, detectedLeftCrop, detectedRightCrop};
        return s.manualCrops();
    }

    /** Picture shape found by Auto mode, e.g. "2.39:1". */
    public String detectedLabel() {
        return labelFor(detectedTopCrop, detectedLeftCrop);
    }

    static String labelFor(float topCrop, float leftCrop) {
        if (leftCrop >= 0.10f) return "4:3";
        if (leftCrop >= 0.05f) return "1.66:1";
        if (topCrop >= 0.15f) return "2.55:1";
        if (topCrop >= 0.12f) return "2.39:1";
        if (topCrop >= 0.09f) return "2.20:1";
        if (topCrop >= 0.05f) return "2.00:1";
        if (topCrop >= 0.015f) return "1.85:1";
        return "16:9";
    }

    public void reset() {
        detectedTopCrop = detectedBottomCrop = candidateTopCrop = 0f;
        stableFrameCount = 0;
        detectedLeftCrop = detectedRightCrop = candidateLeftCrop = 0f;
        stablePillarFrameCount = 0;
        cachedZones = null;
        cachedFor = null;
    }

    /** Cached zones; recomputed only when the settings object or the crops in use change. */
    public List<Zone> zones(WledSettings s) {
        float[] c = effectiveCrops(s);
        if (cachedZones != null && cachedFor == s && c[0] == cachedCrops[0] && c[1] == cachedCrops[1]
                && c[2] == cachedCrops[2] && c[3] == cachedCrops[3]) {
            return cachedZones;
        }
        cachedZones = computeLedZones(s, c[0], c[1], c[2], c[3]);
        cachedFor = s;
        System.arraycopy(c, 0, cachedCrops, 0, 4);
        return cachedZones;
    }

    /** Feeds one frame's raw bar measurements (negative = nothing found). */
    public void updateDetectedBorders(float top, float bottom, float left, float right) {
        updateLetterbox(top, bottom);
        updatePillarbox(left, right);
    }

    private void updateLetterbox(float top, float bottom) {
        boolean topContent = top >= 0f && top <= 0.014f;
        boolean bottomContent = bottom >= 0f && bottom <= 0.014f;
        float snapped;
        if (topContent || bottomContent) {
            snapped = 0f;
        } else if (top >= 0.014f && bottom >= 0.014f) {
            if (top >= 0.145f && bottom >= 0.145f) {
                snapped = 0.153f; // 2.55:1
            } else {
                float chosen = (top >= 0.110f && bottom >= 0.110f) ? Math.min(top, bottom) : top;
                snapped = snapLetterbox(chosen);
            }
        } else if (detectedTopCrop == 0f && (top >= 0.014f || bottom >= 0.014f)) {
            snapped = snapLetterbox(top >= 0.014f ? top : bottom);
        } else {
            return; // Dark scene: hold.
        }
        int required = snapped < detectedTopCrop ? 15 : 30;
        if (snapped == candidateTopCrop) {
            stableFrameCount++;
            if (stableFrameCount >= required) {
                if (detectedTopCrop != snapped || detectedBottomCrop != snapped) {
                    detectedTopCrop = snapped;
                    detectedBottomCrop = snapped;
                    cachedZones = null;
                }
                stableFrameCount = 0;
            }
        } else {
            candidateTopCrop = snapped;
            stableFrameCount = 1;
        }
    }

    private static float snapLetterbox(float v) {
        if (v >= 0.112f) return 0.130f; // 2.39:1
        if (v >= 0.075f) return 0.095f; // 2.20:1
        if (v >= 0.035f) return 0.055f; // 2.00:1
        if (v >= 0.012f) return 0.020f; // 1.85:1
        return 0f;
    }

    private void updatePillarbox(float left, float right) {
        boolean leftContent = left >= 0f && left <= 0.020f;
        boolean rightContent = right >= 0f && right <= 0.020f;
        float snapped;
        if (leftContent || rightContent) {
            snapped = 0f;
        } else if (left >= 0.020f && right >= 0.020f) {
            snapped = snapPillar(Math.min(left, right));
        } else if (detectedLeftCrop == 0f && (left >= 0.020f || right >= 0.020f)) {
            snapped = snapPillar(left >= 0.020f ? left : right);
        } else {
            return;
        }
        int required = snapped < detectedLeftCrop ? 15 : 30;
        if (snapped == candidateLeftCrop) {
            stablePillarFrameCount++;
            if (stablePillarFrameCount >= required) {
                if (detectedLeftCrop != snapped || detectedRightCrop != snapped) {
                    detectedLeftCrop = snapped;
                    detectedRightCrop = snapped;
                    cachedZones = null;
                }
                stablePillarFrameCount = 0;
            }
        } else {
            candidateLeftCrop = snapped;
            stablePillarFrameCount = 1;
        }
    }

    private static float snapPillar(float v) {
        if (v >= 0.095f) return 0.125f; // 4:3
        if (v >= 0.045f) return 0.065f; // 1.66:1
        return 0f;
    }

    /** Which TV edge each LED sits on, in strip order (for the layout test pattern). */
    public static List<Edge> ledEdges(WledSettings s) {
        List<Edge> top = Collections.nCopies(s.topLeds, Edge.TOP);
        List<Edge> right = Collections.nCopies(s.rightLeds, Edge.RIGHT);
        List<Edge> bottom = Collections.nCopies(s.bottomLeds, Edge.BOTTOM);
        List<Edge> left = Collections.nCopies(s.leftLeds, Edge.LEFT);
        List<Edge> cw = new ArrayList<>(s.totalLeds());
        appendClockwise(cw, s.startCorner, top, right, bottom, left);
        if (s.direction == WledSettings.Direction.COUNTER_CLOCKWISE) Collections.reverse(cw);
        return cw;
    }

    private static <T> void appendClockwise(List<T> out, WledSettings.Corner corner,
                                            List<T> top, List<T> right, List<T> bottom, List<T> left) {
        switch (corner) {
            case BOTTOM_LEFT:
                out.addAll(left); out.addAll(top); out.addAll(right); out.addAll(bottom);
                break;
            case TOP_LEFT:
                out.addAll(top); out.addAll(right); out.addAll(bottom); out.addAll(left);
                break;
            case TOP_RIGHT:
                out.addAll(right); out.addAll(bottom); out.addAll(left); out.addAll(top);
                break;
            case BOTTOM_RIGHT:
            default:
                out.addAll(bottom); out.addAll(left); out.addAll(top); out.addAll(right);
                break;
        }
    }

    /** One sampling box per LED around the picture edge, ordered along the physical strip. */
    public static List<Zone> computeLedZones(WledSettings s, float topCrop, float bottomCrop,
                                             float leftCrop, float rightCrop) {
        float yTop = clamp(topCrop, 0f, 0.40f);
        float yBottom = clamp(1f - bottomCrop, 0.60f, 1f);
        float xLeft = clamp(leftCrop, 0f, 0.40f);
        float xRight = clamp(1f - rightCrop, 0.60f, 1f);
        float activeH = Math.max(yBottom - yTop, 0.1f);
        float activeW = Math.max(xRight - xLeft, 0.1f);

        float depth = clamp(s.edgeDepthPercent / 100f, 0.03f, 0.30f);
        float depthY = depth * activeH;
        // 16:9 aspect correction so side boxes are as deep (in pixels) as top/bottom boxes.
        float depthX = clamp(depthY * (9f / 16f), 0.02f, activeW * 0.40f);

        List<Zone> top = new ArrayList<>(s.topLeds);
        if (s.topLeds > 0) {
            float step = activeW / s.topLeds;
            for (int i = 0; i < s.topLeds; i++) {
                float l = xLeft + i * step;
                top.add(new Zone(l, yTop, l + step, yTop + depthY));
            }
        }
        List<Zone> right = new ArrayList<>(s.rightLeds);
        if (s.rightLeds > 0) {
            float step = activeH / s.rightLeds;
            for (int i = 0; i < s.rightLeds; i++) {
                float t = yTop + i * step;
                right.add(new Zone(xRight - depthX, t, xRight, t + step));
            }
        }
        List<Zone> bottom = new ArrayList<>(s.bottomLeds);
        if (s.bottomLeds > 0) {
            float step = activeW / s.bottomLeds;
            for (int i = 0; i < s.bottomLeds; i++) {
                float r = xRight - i * step;
                bottom.add(new Zone(r - step, yBottom - depthY, r, yBottom));
            }
        }
        List<Zone> left = new ArrayList<>(s.leftLeds);
        if (s.leftLeds > 0) {
            float step = activeH / s.leftLeds;
            for (int i = 0; i < s.leftLeds; i++) {
                float b = yBottom - i * step;
                left.add(new Zone(xLeft, b - step, xLeft + depthX, b));
            }
        }
        List<Zone> cw = new ArrayList<>(s.totalLeds());
        appendClockwise(cw, s.startCorner, top, right, bottom, left);
        if (s.direction == WledSettings.Direction.COUNTER_CLOCKWISE) Collections.reverse(cw);
        return cw;
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
