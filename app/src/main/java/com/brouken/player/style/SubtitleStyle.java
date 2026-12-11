package com.brouken.player.style;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;

import androidx.media3.ui.CaptionStyleCompat;
import androidx.preference.PreferenceManager;

/** The user's subtitle look: font, size, colours, border, background and position. */
public final class SubtitleStyle {

    // Shared with the existing player settings, so both stay in sync.
    static final String KEY_BOLD = "subtitleStyleBold";
    static final String KEY_EMBEDDED = "subtitleStyleEmbedded";

    static final String KEY_FONT = "subStyleFont";
    static final String KEY_SIZE = "subStyleSize";
    static final String KEY_TEXT_COLOR = "subStyleTextColor";
    static final String KEY_TEXT_OPACITY = "subStyleTextOpacity";
    static final String KEY_EDGE = "subStyleEdge";
    static final String KEY_EDGE_COLOR = "subStyleEdgeColor";
    static final String KEY_BG_COLOR = "subStyleBgColor";
    static final String KEY_BG_OPACITY = "subStyleBgOpacity";
    static final String KEY_POSITION = "subStylePosition";

    static final String[] FONT_IDS = {"default", "condensed", "medium", "light", "serif", "mono", "casual", "cursive", "smallcaps"};
    static final String[] FONT_LABELS = {"Default", "Condensed", "Medium", "Light", "Serif", "Monospace", "Casual", "Handwriting", "Small caps"};

    static final int[] EDGE_TYPES = {
            CaptionStyleCompat.EDGE_TYPE_NONE,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE,
            CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
            CaptionStyleCompat.EDGE_TYPE_RAISED,
            CaptionStyleCompat.EDGE_TYPE_DEPRESSED};
    static final String[] EDGE_LABELS = {"None", "Outline", "Shadow", "Raised", "Depressed"};

    static final int[] TEXT_COLORS = {0xFFFFFF, 0xFFFF00, 0xFFF59D, 0x00E5FF, 0x76FF03, 0xFFAB40, 0xFF80AB, 0xBDBDBD, 0x000000};
    static final int[] EDGE_COLORS = {0x000000, 0x424242, 0xFFFFFF, 0x1565C0, 0xC62828, 0x2E7D32};
    static final int[] BG_COLORS = {0x000000, 0x212121, 0x0D1B2A, 0x3E2723, 0xFFFFFF};

    public static final int DEFAULT_SIZE = 100;
    public static final int DEFAULT_POSITION = 5;

    public String font = "default";
    public boolean bold = false;
    public boolean embedded = true;
    /** Percent of the normal size, 50..250. */
    public int size = DEFAULT_SIZE;
    public int textColor = 0xFFFFFF;
    /** 20..100. */
    public int textOpacity = 100;
    public int edgeType = CaptionStyleCompat.EDGE_TYPE_OUTLINE;
    public int edgeColor = 0x000000;
    public int bgColor = 0x000000;
    /** 0 (no box) .. 100. */
    public int bgOpacity = 0;
    /** Height above the bottom of the video, percent 0..40. */
    public int position = DEFAULT_POSITION;

    public static SubtitleStyle load(Context context) {
        SharedPreferences p = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
        SubtitleStyle s = new SubtitleStyle();
        s.font = p.getString(KEY_FONT, s.font);
        s.bold = p.getBoolean(KEY_BOLD, s.bold);
        s.embedded = p.getBoolean(KEY_EMBEDDED, s.embedded);
        s.size = clamp(p.getInt(KEY_SIZE, s.size), 50, 250);
        s.textColor = p.getInt(KEY_TEXT_COLOR, s.textColor) & 0xFFFFFF;
        s.textOpacity = clamp(p.getInt(KEY_TEXT_OPACITY, s.textOpacity), 20, 100);
        s.edgeType = p.getInt(KEY_EDGE, s.edgeType);
        s.edgeColor = p.getInt(KEY_EDGE_COLOR, s.edgeColor) & 0xFFFFFF;
        s.bgColor = p.getInt(KEY_BG_COLOR, s.bgColor) & 0xFFFFFF;
        s.bgOpacity = clamp(p.getInt(KEY_BG_OPACITY, s.bgOpacity), 0, 100);
        s.position = clamp(p.getInt(KEY_POSITION, s.position), 0, 40);
        return s;
    }

    public void save(Context context) {
        PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext()).edit()
                .putString(KEY_FONT, font)
                .putBoolean(KEY_BOLD, bold)
                .putBoolean(KEY_EMBEDDED, embedded)
                .putInt(KEY_SIZE, size)
                .putInt(KEY_TEXT_COLOR, textColor)
                .putInt(KEY_TEXT_OPACITY, textOpacity)
                .putInt(KEY_EDGE, edgeType)
                .putInt(KEY_EDGE_COLOR, edgeColor)
                .putInt(KEY_BG_COLOR, bgColor)
                .putInt(KEY_BG_OPACITY, bgOpacity)
                .putInt(KEY_POSITION, position)
                .apply();
    }

    public static SubtitleStyle defaults() {
        return new SubtitleStyle();
    }

    public Typeface typeface() {
        Typeface base;
        switch (font) {
            case "condensed":
                base = Typeface.create("sans-serif-condensed", Typeface.NORMAL);
                break;
            case "medium":
                base = Typeface.create("sans-serif-medium", Typeface.NORMAL);
                break;
            case "light":
                base = Typeface.create("sans-serif-light", Typeface.NORMAL);
                break;
            case "serif":
                base = Typeface.SERIF;
                break;
            case "mono":
                base = Typeface.MONOSPACE;
                break;
            case "casual":
                base = Typeface.create("casual", Typeface.NORMAL);
                break;
            case "cursive":
                base = Typeface.create("cursive", Typeface.NORMAL);
                break;
            case "smallcaps":
                base = Typeface.create("sans-serif-smallcaps", Typeface.NORMAL);
                break;
            default:
                base = Typeface.DEFAULT;
                break;
        }
        return Typeface.create(base, bold ? Typeface.BOLD : Typeface.NORMAL);
    }

    public CaptionStyleCompat toCaptionStyle() {
        int fg = alpha(textOpacity) | textColor;
        int bg = bgOpacity <= 0 ? Color.TRANSPARENT : (alpha(bgOpacity) | bgColor);
        return new CaptionStyleCompat(fg, bg, Color.TRANSPARENT, edgeType, 0xFF000000 | edgeColor, typeface());
    }

    /** Multiplier for the player's normal subtitle size. */
    public float sizeMultiplier() {
        return size / 100f;
    }

    /** Gap below the subtitles, as a fraction of the video height. */
    public float bottomFraction() {
        return position / 100f;
    }

    private static int alpha(int percent) {
        return Math.round(clamp(percent, 0, 100) * 2.55f) << 24;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
