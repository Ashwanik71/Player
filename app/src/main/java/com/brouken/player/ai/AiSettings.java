package com.brouken.player.ai;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;

/** Preference keys and helpers for AI English subtitles. */
public final class AiSettings {
    public static final String KEY_ENABLED = "ai_enabled";
    public static final String KEY_MODEL = "ai_model";
    public static final String KEY_SHOW_STATUS = "ai_show_status";
    public static final String KEY_BACKGROUND = "ai_background";

    private AiSettings() {
    }

    static SharedPreferences prefs(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static AiModel model(Context context) {
        return AiModel.fromName(prefs(context).getString(KEY_MODEL, AiModel.BALANCED.name()));
    }

    static boolean showStatus(Context context) {
        return prefs(context).getBoolean(KEY_SHOW_STATUS, true);
    }

    /** Translate the whole video in the background and save it (on by default). */
    static boolean background(Context context) {
        return prefs(context).getBoolean(KEY_BACKGROUND, true);
    }
}
