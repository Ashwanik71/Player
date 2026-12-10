package com.brouken.player.wled;

// Ambient LED (WLED) support for Just Player.
// Color, geometry and network logic adapted from WLED TV by leonida92
// (https://github.com/leonida92/wled-tv, CC BY-NC 4.0). Personal, non-commercial build.

import android.content.SharedPreferences;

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

    public enum AfterPlayback { RESTORE, TURN_OFF }

    /** Color presets matching WLED TV's profiles: saturation, contrast, response, black level, brightness, blue gain. */
    public enum ColorStyle {
        STANDARD(160, 100, 40, 8, 100, 100),
        CINEMA(140, 105, 35, 12, 100, 100),
        GAMING(180, 100, 75, 6, 100, 100),
        VIVID(220, 115, 45, 4, 100, 100),
        EYE_CARE(120, 90, 25, 8, 70, 85);

        public final int saturation, contrast, response, blackLevel, brightness, blueGain;

        ColorStyle(int saturation, int contrast, int response, int blackLevel, int brightness, int blueGain) {
            this.saturation = saturation;
            this.contrast = contrast;
            this.response = response;
            this.blackLevel = blackLevel;
            this.brightness = brightness;
            this.blueGain = blueGain;
        }
    }

    // Preference keys (also used in res/xml/wled_preferences.xml).
    public static final String KEY_ENABLED = "wled_enabled";
    public static final String KEY_IP = "wled_ip";
    public static final String KEY_PROTOCOL = "wled_protocol";
    public static final String KEY_TOP = "wled_top";
    public static final String KEY_RIGHT = "wled_right";
    public static final String KEY_BOTTOM = "wled_bottom";
    public static final String KEY_LEFT = "wled_left";
    public static final String KEY_CORNER = "wled_corner";
    public static final String KEY_DIRECTION = "wled_direction";
    public static final String KEY_COLOR_ORDER = "wled_color_order";
    public static final String KEY_RGBW = "wled_rgbw";
    public static final String KEY_DEPTH = "wled_depth";
    public static final String KEY_LETTERBOX = "wled_letterbox";
    public static final String KEY_STYLE = "wled_style";
    public static final String KEY_BRIGHTNESS = "wled_brightness";
    public static final String KEY_SATURATION = "wled_saturation";
    public static final String KEY_CONTRAST = "wled_contrast";
    public static final String KEY_RESPONSE = "wled_response";
    public static final String KEY_BLACK = "wled_black";
    public static final String KEY_GAIN_R = "wled_gain_r";
    public static final String KEY_GAIN_G = "wled_gain_g";
    public static final String KEY_GAIN_B = "wled_gain_b";
    public static final String KEY_FPS = "wled_fps";
    public static final String KEY_AFTER = "wled_after";

    public final boolean enabled;
    public final String ip;
    public final Protocol protocol;
    public final int topLeds, rightLeds, bottomLeds, leftLeds;
    public final Corner startCorner;
    public final Direction direction;
    public final ColorOrder colorOrder;
    public final boolean isRgbw;
    public final int edgeDepthPercent;
    public final boolean autoLetterbox;
    public final int brightnessPercent, saturationPercent, contrastPercent, responsePercent, blackLevel;
    public final int redGainPercent, greenGainPercent, blueGainPercent;
    public final int updateFps;
    public final AfterPlayback afterPlayback;

    public WledSettings(boolean enabled, String ip, Protocol protocol,
                        int topLeds, int rightLeds, int bottomLeds, int leftLeds,
                        Corner startCorner, Direction direction, ColorOrder colorOrder, boolean isRgbw,
                        int edgeDepthPercent, boolean autoLetterbox,
                        int brightnessPercent, int saturationPercent, int contrastPercent,
                        int responsePercent, int blackLevel,
                        int redGainPercent, int greenGainPercent, int blueGainPercent,
                        int updateFps, AfterPlayback afterPlayback) {
        this.enabled = enabled;
        this.ip = ip == null ? "" : ip;
        this.protocol = protocol;
        this.topLeds = clamp(topLeds, 0, 600);
        this.rightLeds = clamp(rightLeds, 0, 600);
        this.bottomLeds = clamp(bottomLeds, 0, 600);
        this.leftLeds = clamp(leftLeds, 0, 600);
        this.startCorner = startCorner;
        this.direction = direction;
        this.colorOrder = colorOrder;
        this.isRgbw = isRgbw;
        this.edgeDepthPercent = clamp(edgeDepthPercent, 3, 30);
        this.autoLetterbox = autoLetterbox;
        this.brightnessPercent = clamp(brightnessPercent, 5, 100);
        this.saturationPercent = clamp(saturationPercent, 50, 300);
        this.contrastPercent = clamp(contrastPercent, 50, 150);
        this.responsePercent = clamp(responsePercent, 10, 100);
        this.blackLevel = clamp(blackLevel, 0, 50);
        this.redGainPercent = clamp(redGainPercent, 20, 250);
        this.greenGainPercent = clamp(greenGainPercent, 20, 250);
        this.blueGainPercent = clamp(blueGainPercent, 20, 250);
        this.updateFps = clamp(updateFps, 10, 60);
        this.afterPlayback = afterPlayback;
    }

    /** Defaults match WLED TV's defaults (54/30/54/30 strip, bottom-left, clockwise, Standard colors). */
    public static WledSettings defaults() {
        return new WledSettings(false, "", Protocol.DDP, 54, 30, 54, 30,
                Corner.BOTTOM_LEFT, Direction.CLOCKWISE, ColorOrder.RGB, false,
                12, true, 100, 160, 100, 40, 8, 100, 100, 100, 30, AfterPlayback.RESTORE);
    }

    public static WledSettings fromPrefs(SharedPreferences p) {
        WledSettings d = defaults();
        return new WledSettings(
                p.getBoolean(KEY_ENABLED, d.enabled),
                p.getString(KEY_IP, d.ip),
                enumOf(Protocol.class, p.getString(KEY_PROTOCOL, null), d.protocol),
                intOf(p, KEY_TOP, d.topLeds),
                intOf(p, KEY_RIGHT, d.rightLeds),
                intOf(p, KEY_BOTTOM, d.bottomLeds),
                intOf(p, KEY_LEFT, d.leftLeds),
                enumOf(Corner.class, p.getString(KEY_CORNER, null), d.startCorner),
                enumOf(Direction.class, p.getString(KEY_DIRECTION, null), d.direction),
                enumOf(ColorOrder.class, p.getString(KEY_COLOR_ORDER, null), d.colorOrder),
                p.getBoolean(KEY_RGBW, d.isRgbw),
                intOf(p, KEY_DEPTH, d.edgeDepthPercent),
                p.getBoolean(KEY_LETTERBOX, d.autoLetterbox),
                intOf(p, KEY_BRIGHTNESS, d.brightnessPercent),
                intOf(p, KEY_SATURATION, d.saturationPercent),
                intOf(p, KEY_CONTRAST, d.contrastPercent),
                intOf(p, KEY_RESPONSE, d.responsePercent),
                intOf(p, KEY_BLACK, d.blackLevel),
                intOf(p, KEY_GAIN_R, d.redGainPercent),
                intOf(p, KEY_GAIN_G, d.greenGainPercent),
                intOf(p, KEY_GAIN_B, d.blueGainPercent),
                intOf(p, KEY_FPS, d.updateFps),
                enumOf(AfterPlayback.class, p.getString(KEY_AFTER, null), d.afterPlayback));
    }

    /** Copy with a different IP (used to send to the address a session started with). */
    public WledSettings withIp(String newIp) {
        return new WledSettings(enabled, newIp, protocol, topLeds, rightLeds, bottomLeds, leftLeds,
                startCorner, direction, colorOrder, isRgbw, edgeDepthPercent, autoLetterbox,
                brightnessPercent, saturationPercent, contrastPercent, responsePercent, blackLevel,
                redGainPercent, greenGainPercent, blueGainPercent, updateFps, afterPlayback);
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
        return protocol.port;
    }

    /** RGBW (4 bytes per LED) is only carried by DDP; DRGB/WARLS are RGB only. */
    public int wireBytesPerLed() {
        return (isRgbw && protocol == Protocol.DDP) ? 4 : 3;
    }

    public int safeFps() {
        return clamp(updateFps, 10, 60);
    }

    public WledColorCalibration toCalibration() {
        return new WledColorCalibration(
                saturationPercent / 100f,
                contrastPercent / 100f,
                (brightnessPercent * 255 + 50) / 100,
                blackLevel,
                redGainPercent / 100f,
                greenGainPercent / 100f,
                blueGainPercent / 100f);
    }

    static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    /** Preference values may be stored as String (EditText/List) or Integer (SeekBar). */
    static int intOf(SharedPreferences p, String key, int fallback) {
        Object raw = p.getAll().get(key);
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

    static <E extends Enum<E>> E enumOf(Class<E> type, String raw, E fallback) {
        if (raw == null) return fallback;
        for (E e : type.getEnumConstants()) {
            if (e.name().equals(raw)) return e;
        }
        return fallback;
    }
}
