package com.brouken.player.wled;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.preference.Preference;
import androidx.preference.PreferenceViewHolder;

import com.brouken.player.R;

/** Settings row showing the TV, the strip and the ignored picture area for the current settings. */
public class WledPreviewPreference extends Preference {

    public WledPreviewPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        setLayoutResource(R.layout.wled_preview_preference);
    }

    @Override
    public void onBindViewHolder(@NonNull PreferenceViewHolder holder) {
        super.onBindViewHolder(holder);
        holder.itemView.setClickable(false);
        WledSettings s = WledController.get(getContext()).settings();
        WledLayoutPreviewView view = (WledLayoutPreviewView) holder.findViewById(R.id.wled_preview_view);
        TextView caption = (TextView) holder.findViewById(R.id.wled_preview_caption);
        String label = s.autoLetterbox ? "Auto" : s.aspectMode.shortLabel;
        if (view != null) view.show(s, null, null, label);
        if (caption != null) {
            caption.setText("Top red, right green, bottom blue, left white, as in the Edge check test. "
                    + "The ringed LED is the first one on the strip. Shaded: picture the LEDs ignore.");
        }
    }

    /** Redraws after a setting changed. */
    public void refresh() {
        notifyChanged();
    }
}
