package com.brouken.player.wled;

// Ambient LED (WLED) support for Just Player.
// Color, geometry and network logic adapted from WLED TV by leonida92
// (https://github.com/leonida92/wled-tv, CC BY-NC 4.0). Personal, non-commercial build.

import android.content.SharedPreferences;

import java.util.Map;

/** Immutable snapshot of the Ambient LED settings. A new object is created whenever a setting changes. */
public final class WledSettings {

    public enum Protocol {
        DDP(4048), DRGB(21324), WARLS(21324);
        public final int port;
        Protocol(int port) { this.port = port; }
    }

    public enum Corner { BOTTOM_LEFT, BOTTOM_RIGHT, TOP_LEFT, TOP_RIGHT }

    public enum Direction { CLOCKWISE, COUNTER_CLOCKWISE }

    public enum ColorOrder { RGB, GRB, BGR, BRG, RBG, GBR }

    /** How the white channel of an RGBW strip is used (same as WLED TV). */
    public enum RgbwMode { AUTO_SUBTRACT, AUTO_ADD, OFF }

    public enum AfterPlayback { RESTORE, TURN_OFF }

    /** Which part of the picture the LEDs look at. Crop values are fractions of the picture (top, bottom, left, right). */
    public enum AspectMode {
        AUTO("Auto", "Auto: follows black bars", 0f, 0f, 0f, 0f),
        FULL_16_9("16:9", "16:9 full screen", 0f, 0f, 0f, 0f),
        SCOPE_2_39("2.39:1", "2.39:1 CinemaScope", 0.130f, 0.130f, 0f, 0f),
        WIDE_2_35("2.35:1", "2.35:1 widescreen", 0.121f, 0.121f, 0f, 0f),
        WIDE_2_20("2.20:1", "2.20:1 (70 mm)", 0.095f, 0.095f, 0f, 0f),
        UNIVISIUM_2_00("2.00:1", "2.00:1 (Netflix)", 0.055f, 0.055f, 0f, 0f),
        FLAT_1_85("1.85:1", "1.85:1 flat", 0.020f, 0.020f, 0f, 0f),
        PILLAR_4_3("4:3", "4:3 classic (side bars)", 0f, 0f, 0.125f, 0.125f),
        CUSTOM("Custom", "Custom: set each side", 0f, 0f, 0f, 0f);

        public final String shortLabel, label;
        public final float top, bottom, left, right;

        AspectMode(String shortLabel, String label, float top, float bottom, float left, float right) {
            this.shortLabel = shortLabel;
            this.label = label;
            this.top = top;
            this.bottom = bottom;
            this.left = left;
            this.right = right;
        }
    }

    /** Size of the video snapshot the colors are read from. */
    public enum Resolution {
        LOW(80, 45), STANDARD(160, 90), HIGH(320, 180);
        public final int width, height;
        Resolution(int width, int height) { this.width = width; this.height = height; }
    }

    /** Color presets matching WLED TV's profiles. Smoothing is 0 (instant) .. 100 (very smooth). */
    public enum ColorStyle {
        STANDARD(160, 100, 63, 8, 100, 100),
        CINEMA(140, 105, 68, 12, 100, 100),
        GAMING(180, 100, 26, 6, 100, 100),
        VIVID(220, 115, 58, 4, 100, 100),
        EYE_CARE(120, 90, 79, 8, 70, 85);

        public final int saturation, contrast, smoothing, blackLevel, brightness, blueGain;

        ColorStyle(int saturation, int contrast, int smoothing, int blackLevel, int brightness, int blueGain) {
            this.saturation = saturation;
            this.contrast = contrast;
            this.smoothing = smoothing;
            this.blackLevel = blackLevel;
            this.brightness = brightness;
            this.blueGain = blueGain;
        }
    }

    // Preference keys (also used in res/xml/wled_preferences.xml and the live panel).
    public static final String KEY_ENABLED = "wled_enabled";
    public static final String KEY_IP = "wled_ip";
    public static final String KEY_PROTOCOL = "wled_protocol";
    public static final String KEY_PORT = "wled_port";
    public static final String KEY_TOP = "wled_top";
    public static final String KEY_RIGHT = "wled_right";
    public static final String KEY_BOTTOM = "wled_bottom";
    public static final String KEY_LEFT = "wled_left";
    public static final String KEY_CORNER = "wled_corner";
    public static final String KEY_DIRECTION = "wled_direction";
    public static final String KEY_COLOR_ORDER = "wled_color_order";
    public static final String KEY_RGBW = "wled_rgbw";
    public static final String KEY_RGBW_MODE = "wled_rgbw_mode";
    public static final String KEY_DEPTH = "wled_depth";
    public static final String KEY_LETTERBOX = "wled_letterbox"; // old on/off switch, read once for migration
    public static final String KEY_ASPECT = "wled_aspect";
    public static final String KEY_CROP_TOP = "wled_crop_top";
    public static final String KEY_CROP_BOTTOM = "wled_crop_bottom";
    public static final String KEY_CROP_LEFT = "wled_crop_left";
    public static final String KEY_CROP_RIGHT = "wled_crop_right";
    public static final String KEY_STYLE = "wled_style";
    public static final String KEY_BRIGHTNESS = "wled_brightness";
    public static final String KEY_SATURATION = "wled_saturation";
    public static final String KEY_CONTRAST = "wled_contrast";
    public static final String KEY_RESPONSE = "wled_response"; // old, read once for migration
    public static final String KEY_SMOOTHING = "wled_smoothing";
    public static final String KEY_ADAPTIVE = "wled_adaptive";
    public static final String KEY_BLACK = "wled_black";
    public static final String KEY_GAIN_R = "wled_gain_r";
    public static final String KEY_GAIN_G = "wled_gain_g";
    public static final String KEY_GAIN_B = "wled_gain_b";
    public static final String KEY_GAMMA_R = "wled_gamma_r";
    public static final String KEY_GAMMA_G = "wled_gamma_g";
    public static final String KEY_GAMMA_B = "wled_gamma_b";
    public static final String KEY_CAPTURE_FPS = "wled_capture_fps";
    public static final String KEY_OUTPUT_FPS = "wled_output_fps";
    public static final String KEY_RESOLUTION = "wled_resolution";
    public static final String KEY_LOW_LATENCY = "wled_low_latency";
    public static final String KEY_AFTER = "wled_after";

    /** Mutable values used to build a {@link WledSettings}; fields start at the defaults. */
    public static final class Builder {
        public boolean enabled = false;
        public String ip = "";
        public Protocol protocol = Protocol.DDP;
        public int customPort = 0;
        public int topLeds = 54, rightLeds = 30, bottomLeds = 54, leftLeds = 30;
        public Corner startCorner = Corner.BOTTOM_LEFT;
        public Direction direction = Direction.CLOCKWISE;
        public ColorOrder colorOrder = ColorOrder.RGB;
        public boolean isRgbw = false;
        public RgbwMode rgbwMode = RgbwMode.AUTO_SUBTRACT;
        public int edgeDepthPercent = 12;
        public AspectMode aspectMode = AspectMode.AUTO;
        public int cropTopPm = 0, cropBottomPm = 0, cropLeftPm = 0, cropRightPm = 0;
        public int brightnessPercent = 100, saturationPercent = 160, contrastPercent = 100, blackLevel = 8;
        public int redGainPercent = 100, greenGainPercent = 100, blueGainPercent = 100;
        public int gammaRPercent = 100, gammaGPercent = 100, gammaBPercent = 100;
        public int smoothingPercent = 63;
        public boolean adaptiveSmoothing = true;
        public int captureFps = 60;
        public int outputFps = 60;
        public Resolution resolution = Resolution.STANDARD;
        public boolean lowLatencyWifi = true;
        public AfterPlayback afterPlayback = AfterPlayback.RESTORE;

        public WledSettings build() {
            return new WledSettings(this);
        }
    }

    public final boolean enabled;
    public final String ip;
    public final Protocol protocol;
    public final int customPort;
    public final int topLeds, rightLeds, bottomLeds, leftLeds;
    public final Corner startCorner;
    public final Direction direction;
    public final ColorOrder colorOrder;
    public final boolean isRgbw;
    public final RgbwMode rgbwMode;
    public final int edgeDepthPercent;
    public final AspectMode aspectMode;
    /** True when black bars are detected automatically. */
    public final boolean autoLetterbox;
    /** Custom crop per side, in tenths of a percent (0..400). */
    public final int cropTopPm, cropBottomPm, cropLeftPm, cropRightPm;
    public final int brightnessPercent, saturationPercent, contrastPercent, blackLevel;
    public final int redGainPercent, greenGainPercent, blueGainPercent;
    public final int gammaRPercent, gammaGPercent, gammaBPercent;
    public final int smoothingPercent;
    public final boolean adaptiveSmoothing;
    public final int captureFps;
    public final int outputFps;
    public final Resolution resolution;
    public final boolean lowLatencyWifi;
    public final AfterPlayback afterPlayback;

    private WledSettings(Builder b) {
        enabled = b.enabled;
        ip = b.ip == null ? "" : b.ip;
        protocol = b.protocol;
        customPort = clamp(b.customPort, 0, 65535);
        topLeds = clamp(b.topLeds, 0, 600);
        rightLeds = clamp(b.rightLeds, 0, 600);
        bottomLeds = clamp(b.bottomLeds, 0, 600);
        leftLeds = clamp(b.leftLeds, 0, 600);
        startCorner = b.startCorner;
        direction = b.direction;
        colorOrder = b.colorOrder;
        isRgbw = b.isRgbw;
        rgbwMode = b.rgbwMode;
        edgeDepthPercent = clamp(b.edgeDepthPercent, 3, 30);
        aspectMode = b.aspectMode;
        autoLetterbox = b.aspectMode == AspectMode.AUTO;
        cropTopPm = clamp(b.cropTopPm, 0, 400);
        cropBottomPm = clamp(b.cropBottomPm, 0, 400);
        cropLeftPm = clamp(b.cropLeftPm, 0, 400);
        cropRightPm = clamp(b.cropRightPm, 0, 400);
        brightnessPercent = clamp(b.brightnessPercent, 5, 100);
        saturationPercent = clamp(b.saturationPercent, 50, 300);
        contrastPercent = clamp(b.contrastPercent, 50, 150);
        blackLevel = clamp(b.blackLevel, 0, 50);
        redGainPercent = clamp(b.redGainPercent, 20, 250);
        greenGainPercent = clamp(b.greenGainPercent, 20, 250);
        blueGainPercent = clamp(b.blueGainPercent, 20, 250);
        gammaRPercent = clamp(b.gammaRPercent, 50, 250);
        gammaGPercent = clamp(b.gammaGPercent, 50, 250);
        gammaBPercent = clamp(b.gammaBPercent, 50, 250);
        smoothingPercent = clamp(b.smoothingPercent, 0, 100);
        adaptiveSmoothing = b.adaptiveSmoothing;
        captureFps = clamp(b.captureFps, 10, 60);
        outputFps = clamp(b.outputFps, 20, 120);
        resolution = b.resolution;
        lowLatencyWifi = b.lowLatencyWifi;
        afterPlayback = b.afterPlayback;
    }

    public Builder toBuilder() {
        Builder b = new Builder();
        b.enabled = enabled;
        b.ip = ip;
        b.protocol = protocol;
        b.customPort = customPort;
        b.topLeds = topLeds;
        b.rightLeds = rightLeds;
        b.bottomLeds = bottomLeds;
        b.leftLeds = leftLeds;
        b.startCorner = startCorner;
        b.direction = direction;
        b.colorOrder = colorOrder;
        b.isRgbw = isRgbw;
        b.rgbwMode = rgbwMode;
        b.edgeDepthPercent = edgeDepthPercent;
        b.aspectMode = aspectMode;
        b.cropTopPm = cropTopPm;
        b.cropBottomPm = cropBottomPm;
        b.cropLeftPm = cropLeftPm;
        b.cropRightPm = cropRightPm;
        b.brightnessPercent = brightnessPercent;
        b.saturationPercent = saturationPercent;
        b.contrastPercent = contrastPercent;
        b.blackLevel = blackLevel;
        b.redGainPercent = redGainPercent;
        b.greenGainPercent = greenGainPercent;
        b.blueGainPercent = blueGainPercent;
        b.gammaRPercent = gammaRPercent;
        b.gammaGPercent = gammaGPercent;
        b.gammaBPercent = gammaBPercent;
        b.smoothingPercent = smoothingPercent;
        b.adaptiveSmoothing = adaptiveSmoothing;
        b.captureFps = captureFps;
        b.outputFps = outputFps;
        b.resolution = resolution;
        b.lowLatencyWifi = lowLatencyWifi;
        b.afterPlayback = afterPlayback;
        return b;
    }

    /** Defaults match WLED TV's defaults (54/30/54/30 strip, bottom-left, clockwise, Standard colors). */
    public static WledSettings defaults() {
        return new Builder().build();
    }

    public static WledSettings fromPrefs(SharedPreferences p) {
        Map<String, ?> all = p.getAll();
        Builder b = new Builder();
        b.enabled = bool(all, KEY_ENABLED, b.enabled);
        Object ip = all.get(KEY_IP);
        b.ip = ip instanceof String ? (String) ip : b.ip;
        b.protocol = enumOf(Protocol.class, str(all, KEY_PROTOCOL), b.protocol);
        b.customPort = intOf(all, KEY_PORT, 0);
        b.topLeds = intOf(all, KEY_TOP, b.topLeds);
        b.rightLeds = intOf(all, KEY_RIGHT, b.rightLeds);
        b.bottomLeds = intOf(all, KEY_BOTTOM, b.bottomLeds);
        b.leftLeds = intOf(all, KEY_LEFT, b.leftLeds);
        b.startCorner = enumOf(Corner.class, str(all, KEY_CORNER), b.startCorner);
        b.direction = enumOf(Direction.class, str(all, KEY_DIRECTION), b.direction);
        b.colorOrder = enumOf(ColorOrder.class, str(all, KEY_COLOR_ORDER), b.colorOrder);
        b.isRgbw = bool(all, KEY_RGBW, b.isRgbw);
        b.rgbwMode = enumOf(RgbwMode.class, str(all, KEY_RGBW_MODE), b.rgbwMode);
        b.edgeDepthPercent = intOf(all, KEY_DEPTH, b.edgeDepthPercent);
        String aspect = str(all, KEY_ASPECT);
        if (aspect != null) {
            b.aspectMode = enumOf(AspectMode.class, aspect, b.aspectMode);
        } else {
            // Earlier versions had a single "Ignore black bars" switch.
            b.aspectMode = bool(all, KEY_LETTERBOX, true) ? AspectMode.AUTO : AspectMode.FULL_16_9;
        }
        b.cropTopPm = intOf(all, KEY_CROP_TOP, 0);
        b.cropBottomPm = intOf(all, KEY_CROP_BOTTOM, 0);
        b.cropLeftPm = intOf(all, KEY_CROP_LEFT, 0);
        b.cropRightPm = intOf(all, KEY_CROP_RIGHT, 0);
        b.brightnessPercent = intOf(all, KEY_BRIGHTNESS, b.brightnessPercent);
        b.saturationPercent = intOf(all, KEY_SATURATION, b.saturationPercent);
        b.contrastPercent = intOf(all, KEY_CONTRAST, b.contrastPercent);
        b.blackLevel = intOf(all, KEY_BLACK, b.blackLevel);
        b.redGainPercent = intOf(all, KEY_GAIN_R, b.redGainPercent);
        b.greenGainPercent = intOf(all, KEY_GAIN_G, b.greenGainPercent);
        b.blueGainPercent = intOf(all, KEY_GAIN_B, b.blueGainPercent);
        b.gammaRPercent = intOf(all, KEY_GAMMA_R, b.gammaRPercent);
        b.gammaGPercent = intOf(all, KEY_GAMMA_G, b.gammaGPercent);
        b.gammaBPercent = intOf(all, KEY_GAMMA_B, b.gammaBPercent);
        if (all.containsKey(KEY_SMOOTHING)) {
            b.smoothingPercent = intOf(all, KEY_SMOOTHING, b.smoothingPercent);
        } else if (all.containsKey(KEY_RESPONSE)) {
            // Earlier versions stored "response speed" (WLED TV's smoothing factor x100).
            b.smoothingPercent = smoothingFromFactor(intOf(all, KEY_RESPONSE, 40) / 100f);
        }
        b.adaptiveSmoothing = bool(all, KEY_ADAPTIVE, b.adaptiveSmoothing);
        b.captureFps = intOf(all, KEY_CAPTURE_FPS, b.captureFps);
        b.outputFps = intOf(all, KEY_OUTPUT_FPS, b.outputFps);
        b.resolution = enumOf(Resolution.class, str(all, KEY_RESOLUTION), b.resolution);
        b.lowLatencyWifi = bool(all, KEY_LOW_LATENCY, b.lowLatencyWifi);
        b.afterPlayback = enumOf(AfterPlayback.class, str(all, KEY_AFTER), b.afterPlayback);
        return b.build();
    }

    /** Copy with a different IP (used to send to the address a session started with). */
    public WledSettings withIp(String newIp) {
        Builder b = toBuilder();
        b.ip = newIp;
        return b.build();
    }

    public int totalLeds() {
        return topLeds + rightLeds + bottomLeds + leftLeds;
    }

    public String cleanIp() {
        String s = ip.trim();
        if (s.startsWith("http://")) s = s.substring(7);
        if (s.startsWith("https://")) s = s.substring(8);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    public boolean isConfigured() {
        return !cleanIp().isEmpty() && totalLeds() > 0;
    }

    public int port() {
        return customPort > 0 ? customPort : protocol.port;
    }

    /** RGBW (4 bytes per LED) is only carried by DDP; DRGB/WARLS are RGB only. */
    public int wireBytesPerLed() {
        return (isRgbw && protocol == Protocol.DDP) ? 4 : 3;
    }

    /** Fixed crops (top, bottom, left, right) for the manual modes; AUTO returns zeros. */
    public float[] manualCrops() {
        if (aspectMode == AspectMode.CUSTOM) {
            return new float[]{cropTopPm / 1000f, cropBottomPm / 1000f, cropLeftPm / 1000f, cropRightPm / 1000f};
        }
        return new float[]{aspectMode.top, aspectMode.bottom, aspectMode.left, aspectMode.right};
    }

    /** WLED TV's smoothing factor: share of the new color taken per 60 Hz step (1 = instant). */
    public float smoothingFactor() {
        return factorFromSmoothing(smoothingPercent);
    }

    static float factorFromSmoothing(int smoothingPercent) {
        return 1f - 0.95f * clamp(smoothingPercent, 0, 100) / 100f;
    }

    static int smoothingFromFactor(float factor) {
        return clamp(Math.round((1f - factor) / 0.95f * 100f), 0, 100);
    }

    public WledColorCalibration toCalibration() {
        return new WledColorCalibration(
                saturationPercent / 100f,
                contrastPercent / 100f,
                (brightnessPercent * 255 + 50) / 100,
                blackLevel,
                redGainPercent / 100f,
                greenGainPercent / 100f,
                blueGainPercent / 100f,
                gammaRPercent / 100f,
                gammaGPercent / 100f,
                gammaBPercent / 100f);
    }

    static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static String str(Map<String, ?> all, String key) {
        Object v = all.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static boolean bool(Map<String, ?> all, String key, boolean fallback) {
        Object v = all.get(key);
        return v instanceof Boolean ? (Boolean) v : fallback;
    }

    /** Preference values may be stored as String (EditText/List) or Integer (SeekBar). */
    static int intOf(Map<String, ?> all, String key, int fallback) {
        Object raw = all.get(key);
        if (raw instanceof Integer) return (Integer) raw;
        if (raw instanceof String) {
            String digits = ((String) raw).replaceAll("[^0-9]", "");
            if (!digits.isEmpty()) {
                try {
                    return Integer.parseInt(digits);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return fallback;
    }

    static int intOf(SharedPreferences p, String key, int fallback) {
        return intOf(p.getAll(), key, fallback);
    }

    static <E extends Enum<E>> E enumOf(Class<E> type, String raw, E fallback) {
        if (raw == null) return fallback;
        for (E e : type.getEnumConstants()) {
            if (e.name().equals(raw)) return e;
        }
        return fallback;
    }
}
