package com.brouken.player.style;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.media3.common.text.Cue;
import androidx.media3.ui.SubtitleView;

import com.brouken.player.R;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.Slider;

import java.util.Collections;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/**
 * The subtitle formatting controls (font, size, colours, border, background, position) with a live
 * preview. Every change is saved at once and reported to the listener, so a player can restyle
 * its subtitles while the video keeps playing. Needs a Material 3 themed context.
 */
public final class SubtitleStylePanel {

    public interface Listener {
        void onStyleChanged(SubtitleStyle style);
    }

    private final Context context;
    private final @Nullable Listener listener;
    private final View root;
    private final SubtitleView preview;
    private final ChipGroup fontGroup;
    private final ChipGroup edgeGroup;
    private final MaterialSwitch bold;
    private final MaterialSwitch embedded;
    private final Slider size;
    private final Slider textOpacity;
    private final Slider bgOpacity;
    private final Slider position;
    private final TextView sizeValue;
    private final TextView textOpacityValue;
    private final TextView bgOpacityValue;
    private final TextView positionValue;
    private final LinearLayout textColors;
    private final LinearLayout edgeColors;
    private final LinearLayout bgColors;

    private SubtitleStyle style;
    private boolean updating;

    public static View create(Context themedContext, @Nullable Listener listener) {
        return new SubtitleStylePanel(themedContext, listener).root;
    }

    private SubtitleStylePanel(Context context, @Nullable Listener listener) {
        this.context = context;
        this.listener = listener;
        this.style = SubtitleStyle.load(context);
        root = LayoutInflater.from(context).inflate(R.layout.subtitle_style_panel, null, false);
        preview = root.findViewById(R.id.style_preview);
        fontGroup = root.findViewById(R.id.style_font_group);
        edgeGroup = root.findViewById(R.id.style_edge_group);
        bold = root.findViewById(R.id.style_bold);
        embedded = root.findViewById(R.id.style_embedded);
        size = root.findViewById(R.id.style_size);
        textOpacity = root.findViewById(R.id.style_text_opacity);
        bgOpacity = root.findViewById(R.id.style_bg_opacity);
        position = root.findViewById(R.id.style_position);
        sizeValue = root.findViewById(R.id.style_size_value);
        textOpacityValue = root.findViewById(R.id.style_text_opacity_value);
        bgOpacityValue = root.findViewById(R.id.style_bg_opacity_value);
        positionValue = root.findViewById(R.id.style_position_value);
        textColors = root.findViewById(R.id.style_text_colors);
        edgeColors = root.findViewById(R.id.style_edge_colors);
        bgColors = root.findViewById(R.id.style_bg_colors);

        buildChips();
        buildSwatches(textColors, SubtitleStyle.TEXT_COLORS, () -> style.textColor, c -> style.textColor = c);
        buildSwatches(edgeColors, SubtitleStyle.EDGE_COLORS, () -> style.edgeColor, c -> style.edgeColor = c);
        buildSwatches(bgColors, SubtitleStyle.BG_COLORS, () -> style.bgColor, c -> {
            style.bgColor = c;
            if (style.bgOpacity == 0) style.bgOpacity = 60; // picking a colour should show the box
        });

        bold.setOnCheckedChangeListener((b, checked) -> {
            style.bold = checked;
            changed();
        });
        embedded.setOnCheckedChangeListener((b, checked) -> {
            style.embedded = checked;
            changed();
        });
        size.addOnChangeListener((s, value, fromUser) -> {
            style.size = Math.round(value);
            changed();
        });
        textOpacity.addOnChangeListener((s, value, fromUser) -> {
            style.textOpacity = Math.round(value);
            changed();
        });
        bgOpacity.addOnChangeListener((s, value, fromUser) -> {
            style.bgOpacity = Math.round(value);
            changed();
        });
        position.addOnChangeListener((s, value, fromUser) -> {
            style.position = Math.round(value);
            changed();
        });
        MaterialButton reset = root.findViewById(R.id.style_reset);
        reset.setOnClickListener(v -> {
            style = SubtitleStyle.defaults();
            refreshControls();
            updating = false;
            changed();
        });

        refreshControls();
        updatePreview();
    }

    private void buildChips() {
        LayoutInflater inflater = LayoutInflater.from(context);
        for (int i = 0; i < SubtitleStyle.FONT_IDS.length; i++) {
            Chip chip = (Chip) inflater.inflate(R.layout.item_style_chip, fontGroup, false);
            chip.setId(View.generateViewId());
            chip.setText(SubtitleStyle.FONT_LABELS[i]);
            chip.setTag(SubtitleStyle.FONT_IDS[i]);
            SubtitleStyle sample = new SubtitleStyle();
            sample.font = SubtitleStyle.FONT_IDS[i];
            chip.setTypeface(sample.typeface());
            fontGroup.addView(chip);
        }
        fontGroup.setOnCheckedStateChangeListener((group, ids) -> {
            if (ids.isEmpty()) return;
            View chip = group.findViewById(ids.get(0));
            if (chip != null && chip.getTag() instanceof String) {
                style.font = (String) chip.getTag();
                changed();
            }
        });
        for (int i = 0; i < SubtitleStyle.EDGE_TYPES.length; i++) {
            Chip chip = (Chip) inflater.inflate(R.layout.item_style_chip, edgeGroup, false);
            chip.setId(View.generateViewId());
            chip.setText(SubtitleStyle.EDGE_LABELS[i]);
            chip.setTag(SubtitleStyle.EDGE_TYPES[i]);
            edgeGroup.addView(chip);
        }
        edgeGroup.setOnCheckedStateChangeListener((group, ids) -> {
            if (ids.isEmpty()) return;
            View chip = group.findViewById(ids.get(0));
            if (chip != null && chip.getTag() instanceof Integer) {
                style.edgeType = (Integer) chip.getTag();
                changed();
            }
        });
    }

    /** Puts every control in line with {@link #style} without reporting changes. */
    private void refreshControls() {
        updating = true;
        checkChip(fontGroup, style.font);
        checkChip(edgeGroup, style.edgeType);
        bold.setChecked(style.bold);
        embedded.setChecked(style.embedded);
        size.setValue(snap(style.size, 50, 250, 5));
        textOpacity.setValue(snap(style.textOpacity, 20, 100, 5));
        bgOpacity.setValue(snap(style.bgOpacity, 0, 100, 5));
        position.setValue(snap(style.position, 0, 40, 1));
        markSwatches(textColors, style.textColor);
        markSwatches(edgeColors, style.edgeColor);
        markSwatches(bgColors, style.bgColor);
        updateLabels();
        updating = false;
    }

    private static void checkChip(ChipGroup group, Object tag) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (tag.equals(child.getTag())) {
                group.check(child.getId());
                return;
            }
        }
        if (group.getChildCount() > 0) group.check(group.getChildAt(0).getId());
    }

    private static float snap(int value, int min, int max, int step) {
        int v = Math.max(min, Math.min(max, value));
        return min + Math.round((v - min) / (float) step) * step;
    }

    private void changed() {
        if (updating) return;
        updateLabels();
        style.save(context);
        updatePreview();
        if (listener != null) listener.onStyleChanged(style);
    }

    private void updateLabels() {
        sizeValue.setText(style.size + "%");
        textOpacityValue.setText(style.textOpacity + "%");
        bgOpacityValue.setText(style.bgOpacity == 0 ? "Off" : style.bgOpacity + "%");
        positionValue.setText(style.position + "%");
        // Keep the background slider in step when a colour tap switched the box on.
        float bg = snap(style.bgOpacity, 0, 100, 5);
        if (bgOpacity.getValue() != bg) {
            boolean was = updating;
            updating = true;
            bgOpacity.setValue(bg);
            updating = was;
        }
    }

    private void updatePreview() {
        preview.setStyle(style.toCaptionStyle());
        preview.setApplyEmbeddedStyles(false);
        preview.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, 17f * style.sizeMultiplier());
        preview.setBottomPaddingFraction(0.06f + style.bottomFraction() * 0.6f);
        preview.setCues(Collections.singletonList(
                new Cue.Builder().setText("This is how your subtitles\nwill look").build()));
    }

    // ------------------------------------------------------------------ colour swatches

    private void buildSwatches(LinearLayout row, int[] colors, IntSupplier current, IntConsumer onPick) {
        row.removeAllViews();
        int d = dp(34);
        for (int color : colors) {
            View swatch = new View(context);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(d, d);
            lp.setMarginEnd(dp(12));
            swatch.setTag(color);
            swatch.setFocusable(true);
            swatch.setClickable(true);
            swatch.setContentDescription(String.format("Colour #%06X", color));
            swatch.setOnClickListener(v -> {
                onPick.accept(color);
                markSwatches(row, current.getAsInt());
                changed();
            });
            row.addView(swatch, lp);
        }
        markSwatches(row, current.getAsInt());
    }

    private void markSwatches(LinearLayout row, int selected) {
        int accent = context.getResources().getColor(R.color.lib_accent);
        for (int i = 0; i < row.getChildCount(); i++) {
            View swatch = row.getChildAt(i);
            int color = (Integer) swatch.getTag();
            boolean isSelected = color == selected;
            StateListDrawable states = new StateListDrawable();
            states.addState(new int[]{android.R.attr.state_focused}, circle(color, dp(4), 0xFFFFFFFF));
            states.addState(new int[]{}, isSelected ? circle(color, dp(3), accent) : circle(color, dp(1), 0x66FFFFFF));
            swatch.setBackground(states);
            swatch.setScaleX(isSelected ? 1.1f : 1f);
            swatch.setScaleY(isSelected ? 1.1f : 1f);
        }
    }

    private static GradientDrawable circle(int color, int strokeWidth, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(0xFF000000 | color);
        d.setStroke(strokeWidth, strokeColor);
        return d;
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
