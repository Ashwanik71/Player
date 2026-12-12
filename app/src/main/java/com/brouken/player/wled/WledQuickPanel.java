package com.brouken.player.wled;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;

import com.brouken.player.R;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.Slider;

import java.util.Locale;

/**
 * Side panel over the playing video with the LED controls that matter while watching: on/off,
 * picture area (auto / aspect presets / custom per side), edge depth, motion smoothing, speed and
 * colors. Every change is saved and applied immediately; the video keeps playing. Optionally draws
 * the LED zones on the video.
 */
public final class WledQuickPanel {

    public interface Host {
        /** The video surface view (for the zone overlay position). */
        @Nullable View videoView();

        /** A frame above the video to put the zone overlay in. */
        @Nullable FrameLayout overlayFrame();

        void openFullSettings();
    }

    private static final int[] CAPTURE_FPS = {30, 45, 60};
    private static final int[] OUTPUT_FPS = {30, 60, 90};
    private static final String[] STYLE_LABELS = {"Standard", "Cinema", "Gaming", "Vivid", "Eye care"};

    private final Context context;
    private final Host host;
    private final WledController controller;
    private final SharedPreferences prefs;
    private final View root;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final TextView status;
    private final TextView aspectHint;
    private final WledLayoutPreviewView preview;
    private final LinearLayout customBox;
    private final ChipGroup styleGroup;
    private @Nullable WledZoneOverlayView overlay;
    private @Nullable Dialog dialog;
    private boolean updating;
    private Slider brightness, saturation, black, smoothing;

    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            refreshLive();
            main.postDelayed(this, 150);
        }
    };

    public static Dialog show(Activity activity, Host host) {
        Context themed = new ContextThemeWrapper(activity, R.style.Theme_Library);
        WledQuickPanel panel = new WledQuickPanel(themed, host);
        Dialog dialog = new Dialog(themed);
        panel.dialog = dialog;
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(panel.root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0xF2141619));
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            DisplayMetrics m = activity.getResources().getDisplayMetrics();
            WindowManager.LayoutParams lp = window.getAttributes();
            if (m.widthPixels > m.heightPixels) {
                lp.gravity = Gravity.END;
                lp.width = Math.min(Math.round(420 * m.density), (int) (m.widthPixels * 0.5f));
                lp.height = WindowManager.LayoutParams.MATCH_PARENT;
            } else {
                lp.gravity = Gravity.BOTTOM;
                lp.width = WindowManager.LayoutParams.MATCH_PARENT;
                lp.height = Math.round(m.heightPixels * 0.6f);
            }
            window.setAttributes(lp);
        }
        dialog.setOnShowListener(d -> panel.main.post(panel.refresher));
        dialog.setOnDismissListener(d -> panel.close());
        dialog.show();
        return dialog;
    }

    private WledQuickPanel(Context context, Host host) {
        this.context = context;
        this.host = host;
        this.controller = WledController.get(context);
        this.prefs = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
        root = LayoutInflater.from(context).inflate(R.layout.wled_quick_panel, null, false);
        status = root.findViewById(R.id.led_status);
        aspectHint = root.findViewById(R.id.led_aspect_hint);
        preview = root.findViewById(R.id.led_preview);
        customBox = root.findViewById(R.id.led_custom_box);
        styleGroup = root.findViewById(R.id.led_style);
        WledSettings s = controller.settings();

        MaterialSwitch enabled = root.findViewById(R.id.led_enabled);
        enabled.setChecked(s.enabled);
        enabled.setOnCheckedChangeListener((b, on) -> controller.setEnabled(on));
        enabled.requestFocus();

        buildAspect(s);
        LinearLayout sliders = root.findViewById(R.id.led_sliders_area);
        addSlider(sliders, "EDGE DEPTH (HOW FAR INTO THE PICTURE EACH LED LOOKS)", 3, 30, 1, s.edgeDepthPercent,
                v -> v + "%", v -> putInt(WledSettings.KEY_DEPTH, v));

        MaterialSwitch zones = root.findViewById(R.id.led_show_zones);
        zones.setOnCheckedChangeListener((b, on) -> setOverlay(on));

        LinearLayout motion = root.findViewById(R.id.led_motion_area);
        smoothing = addSlider(motion, "MOTION SMOOTHING", 0, 100, 1, s.smoothingPercent,
                WledQuickPanel::smoothingLabel, v -> putInt(WledSettings.KEY_SMOOTHING, v));
        MaterialSwitch adaptive = root.findViewById(R.id.led_adaptive);
        adaptive.setChecked(s.adaptiveSmoothing);
        adaptive.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean(WledSettings.KEY_ADAPTIVE, on).apply());

        buildNumberChips(root.findViewById(R.id.led_capture_fps), CAPTURE_FPS, s.captureFps, WledSettings.KEY_CAPTURE_FPS);
        buildNumberChips(root.findViewById(R.id.led_output_fps), OUTPUT_FPS, s.outputFps, WledSettings.KEY_OUTPUT_FPS);

        buildStyles();
        LinearLayout colors = root.findViewById(R.id.led_color_area);
        brightness = addSlider(colors, "BRIGHTNESS", 5, 100, 5, s.brightnessPercent, v -> v + "%", v -> {
            putInt(WledSettings.KEY_BRIGHTNESS, v);
            markCustomStyle();
        });
        saturation = addSlider(colors, "SATURATION", 50, 300, 10, s.saturationPercent, v -> v + "%", v -> {
            putInt(WledSettings.KEY_SATURATION, v);
            markCustomStyle();
        });
        black = addSlider(colors, "BLACK LEVEL (DARK SCENES BELOW THIS TURN THE LEDS OFF)", 0, 50, 1, s.blackLevel,
                String::valueOf, v -> {
                    putInt(WledSettings.KEY_BLACK, v);
                    markCustomStyle();
                });

        root.findViewById(R.id.led_all_settings).setOnClickListener(v -> {
            if (dialog != null) dialog.dismiss();
            host.openFullSettings();
        });
        refreshLive();
    }

    private void close() {
        main.removeCallbacksAndMessages(null);
        setOverlay(false);
    }

    // ------------------------------------------------------------------ picture area

    private void buildAspect(WledSettings s) {
        ChipGroup group = root.findViewById(R.id.led_aspect);
        LayoutInflater inflater = LayoutInflater.from(context);
        for (WledSettings.AspectMode mode : WledSettings.AspectMode.values()) {
            Chip chip = (Chip) inflater.inflate(R.layout.item_style_chip, group, false);
            chip.setId(View.generateViewId());
            chip.setText(mode.shortLabel);
            chip.setTag(mode);
            group.addView(chip);
            if (mode == s.aspectMode) chip.setChecked(true);
        }
        group.setOnCheckedStateChangeListener((g, ids) -> {
            if (updating || ids.isEmpty()) return;
            View chip = g.findViewById(ids.get(0));
            if (!(chip != null && chip.getTag() instanceof WledSettings.AspectMode)) return;
            WledSettings.AspectMode mode = (WledSettings.AspectMode) chip.getTag();
            SharedPreferences.Editor e = prefs.edit();
            if (mode == WledSettings.AspectMode.CUSTOM && controller.settings().aspectMode != WledSettings.AspectMode.CUSTOM) {
                // Start the custom values from what is in use now.
                float[] now = currentCrops();
                e.putInt(WledSettings.KEY_CROP_TOP, Math.round(now[0] * 1000));
                e.putInt(WledSettings.KEY_CROP_BOTTOM, Math.round(now[1] * 1000));
                e.putInt(WledSettings.KEY_CROP_LEFT, Math.round(now[2] * 1000));
                e.putInt(WledSettings.KEY_CROP_RIGHT, Math.round(now[3] * 1000));
            }
            e.putString(WledSettings.KEY_ASPECT, mode.name()).commit();
            buildCustomBox();
        });
        buildCustomBox();
    }

    private float[] currentCrops() {
        WledAmbientEngine engine = controller.liveEngine();
        WledSettings s = controller.settings();
        if (s.autoLetterbox && engine != null) return engine.crops().clone();
        return s.manualCrops();
    }

    private void buildCustomBox() {
        customBox.removeAllViews();
        WledSettings s = controller.settings();
        if (s.aspectMode != WledSettings.AspectMode.CUSTOM) {
            customBox.setVisibility(View.GONE);
            return;
        }
        customBox.setVisibility(View.VISIBLE);
        addCropSlider("TOP", WledSettings.KEY_CROP_TOP, s.cropTopPm);
        addCropSlider("BOTTOM", WledSettings.KEY_CROP_BOTTOM, s.cropBottomPm);
        addCropSlider("LEFT", WledSettings.KEY_CROP_LEFT, s.cropLeftPm);
        addCropSlider("RIGHT", WledSettings.KEY_CROP_RIGHT, s.cropRightPm);
    }

    private void addCropSlider(String side, String key, int perMille) {
        // 0..40 % in 0.5 % steps; stored in tenths of a percent.
        int halfSteps = Math.round(perMille / 5f);
        addSlider(customBox, "IGNORE " + side + " (BLACK BAR)", 0, 80, 1, halfSteps,
                v -> String.format(Locale.US, "%.1f%%", v / 2f), v -> putInt(key, v * 5));
    }

    // ------------------------------------------------------------------ chips

    private void buildNumberChips(ChipGroup group, int[] values, int current, String key) {
        LayoutInflater inflater = LayoutInflater.from(context);
        int best = values[0];
        for (int v : values) if (Math.abs(v - current) < Math.abs(best - current)) best = v;
        for (int v : values) {
            Chip chip = (Chip) inflater.inflate(R.layout.item_style_chip, group, false);
            chip.setId(View.generateViewId());
            chip.setText(String.valueOf(v));
            chip.setTag(v);
            group.addView(chip);
            if (v == best) chip.setChecked(true);
        }
        group.setOnCheckedStateChangeListener((g, ids) -> {
            if (ids.isEmpty()) return;
            View chip = g.findViewById(ids.get(0));
            if (chip != null && chip.getTag() instanceof Integer) {
                prefs.edit().putString(key, String.valueOf(chip.getTag())).apply();
            }
        });
    }

    private void buildStyles() {
        LayoutInflater inflater = LayoutInflater.from(context);
        WledSettings.ColorStyle[] styles = WledSettings.ColorStyle.values();
        String current = prefs.getString(WledSettings.KEY_STYLE, "STANDARD");
        for (int i = 0; i < styles.length; i++) {
            Chip chip = (Chip) inflater.inflate(R.layout.item_style_chip, styleGroup, false);
            chip.setId(View.generateViewId());
            chip.setText(STYLE_LABELS[i]);
            chip.setTag(styles[i]);
            styleGroup.addView(chip);
            if (styles[i].name().equals(current)) chip.setChecked(true);
        }
        styleGroup.setOnCheckedStateChangeListener((g, ids) -> {
            if (updating || ids.isEmpty()) return;
            View chip = g.findViewById(ids.get(0));
            if (!(chip != null && chip.getTag() instanceof WledSettings.ColorStyle)) return;
            WledSettings.ColorStyle st = (WledSettings.ColorStyle) chip.getTag();
            prefs.edit()
                    .putString(WledSettings.KEY_STYLE, st.name())
                    .putInt(WledSettings.KEY_SATURATION, st.saturation)
                    .putInt(WledSettings.KEY_CONTRAST, st.contrast)
                    .putInt(WledSettings.KEY_SMOOTHING, st.smoothing)
                    .putInt(WledSettings.KEY_BLACK, st.blackLevel)
                    .putInt(WledSettings.KEY_BRIGHTNESS, st.brightness)
                    .putInt(WledSettings.KEY_GAIN_R, 100)
                    .putInt(WledSettings.KEY_GAIN_G, 100)
                    .putInt(WledSettings.KEY_GAIN_B, st.blueGain)
                    .apply();
            updating = true;
            setSlider(brightness, st.brightness);
            setSlider(saturation, st.saturation);
            setSlider(black, st.blackLevel);
            setSlider(smoothing, st.smoothing);
            updating = false;
        });
    }

    private void markCustomStyle() {
        if (updating) return;
        prefs.edit().putString(WledSettings.KEY_STYLE, "CUSTOM").apply();
        updating = true;
        styleGroup.clearCheck();
        updating = false;
    }

    // ------------------------------------------------------------------ sliders

    private interface IntFormat {
        String format(int v);
    }

    private interface IntChange {
        void changed(int v);
    }

    private Slider addSlider(LinearLayout parent, String title, int from, int to, int step, int value,
                             IntFormat format, IntChange change) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView label = new TextView(context, null, 0, R.style.LibSectionLabel);
        label.setText(title);
        TextView valueView = new TextView(context, null, 0, R.style.LibValueLabel);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.topMargin = dp(16);
        row.addView(label, lp);
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vp.topMargin = dp(16);
        vp.setMarginStart(dp(8));
        row.addView(valueView, vp);
        parent.addView(row);

        Slider slider = new Slider(context);
        slider.setValueFrom(from);
        slider.setValueTo(to);
        slider.setStepSize(step);
        slider.setValue(snap(value, from, to, step));
        slider.setLabelBehavior(com.google.android.material.slider.LabelFormatter.LABEL_GONE);
        valueView.setText(format.format(Math.round(slider.getValue())));
        slider.addOnChangeListener((sl, v, fromUser) -> {
            int iv = Math.round(v);
            valueView.setText(format.format(iv));
            if (!updating) change.changed(iv);
        });
        parent.addView(slider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return slider;
    }

    private static void setSlider(@Nullable Slider slider, int value) {
        if (slider == null) return;
        slider.setValue(snap(value, (int) slider.getValueFrom(), (int) slider.getValueTo(), (int) slider.getStepSize()));
    }

    private static float snap(int value, int from, int to, int step) {
        int v = Math.max(from, Math.min(to, value));
        return from + Math.round((v - from) / (float) Math.max(1, step)) * Math.max(1, step);
    }

    private void putInt(String key, int value) {
        prefs.edit().putInt(key, value).apply();
    }

    static String smoothingLabel(int v) {
        String word;
        if (v == 0) word = "Off (instant)";
        else if (v < 25) word = "Light";
        else if (v < 60) word = "Medium";
        else if (v < 85) word = "Strong";
        else word = "Very strong";
        return v == 0 ? word : word + " · " + v;
    }

    // ------------------------------------------------------------------ live status

    private void refreshLive() {
        WledSettings s = controller.settings();
        WledAmbientEngine engine = controller.liveEngine();
        WledController.LiveInfo info = controller.liveInfo();
        String text;
        if (!s.enabled) {
            text = "Off. Turn on to light the LEDs with this video.";
        } else if (!s.isConfigured()) {
            text = "Set the WLED address in All LED settings.";
        } else if (info == null) {
            text = "Starting…";
        } else if (info.snapshotsPerSecond < 1 && info.failedSnapshots > 20) {
            text = "This video can't be read (protected video); the LEDs hold their last colors.";
        } else {
            text = String.format(Locale.US, "Picture read %.0f×/s (%.0f ms) · LED frames sent %.0f×/s%s",
                    info.snapshotsPerSecond, info.snapshotMs, info.sendsPerSecond,
                    info.wifiLowLatency ? " · Wi-Fi fast mode" : "");
        }
        status.setText(text);

        float[] crops = s.autoLetterbox && engine != null ? engine.crops() : null;
        String centerLabel;
        if (s.autoLetterbox) {
            String found = engine != null ? engine.detectedLabel() : null;
            centerLabel = found != null ? "Auto: " + found : "Auto";
            aspectHint.setText(found != null
                    ? "Auto found " + found + ". Black bars are ignored as they come and go."
                    : "Black bars are found automatically while the video plays.");
        } else if (s.aspectMode == WledSettings.AspectMode.CUSTOM) {
            centerLabel = "Custom";
            aspectHint.setText("Set how much of each edge to ignore. Turn on “Show LED zones” to see it on the video.");
        } else {
            centerLabel = s.aspectMode.shortLabel;
            aspectHint.setText("Fixed " + s.aspectMode.label + ": the LEDs always read the same picture area.");
        }
        preview.show(s, crops, engine != null ? engine.previewColors() : null, centerLabel);
    }

    private void setOverlay(boolean on) {
        FrameLayout frame = host.overlayFrame();
        if (on && overlay == null && frame != null) {
            overlay = new WledZoneOverlayView(context, controller, host::videoView);
            frame.addView(overlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else if (!on && overlay != null) {
            ViewGroup parent = (ViewGroup) overlay.getParent();
            if (parent != null) parent.removeView(overlay);
            overlay = null;
        }
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
