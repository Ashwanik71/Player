package com.brouken.player.wled;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputType;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SeekBarPreference;

import com.brouken.player.R;

/** Settings screen for Ambient LEDs (WLED). Also reachable as its own icon on the TV home screen. */
public class WledSettingsActivity extends AppCompatActivity {

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.settings_activity);
        if (savedInstanceState == null) {
            getSupportFragmentManager()
                    .beginTransaction()
                    .replace(R.id.settings, new WledSettingsFragment())
                    .commit();
        }
    }

    public static class WledSettingsFragment extends PreferenceFragmentCompat
            implements SharedPreferences.OnSharedPreferenceChangeListener {

        private WledController controller;
        private String lastConnection = "Press to test the address";
        private WledHttpClient.DeviceInfo lastInfo;

        @Override
        public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
            setPreferencesFromResource(R.xml.wled_preferences, rootKey);
            controller = WledController.get(requireContext());

            EditTextPreference ip = findPreference(WledSettings.KEY_IP);
            if (ip != null) {
                ip.setOnBindEditTextListener(editText ->
                        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI));
                ip.setOnPreferenceChangeListener((preference, newValue) -> {
                    checkConnection(String.valueOf(newValue));
                    return true;
                });
            }
            for (String key : new String[]{WledSettings.KEY_TOP, WledSettings.KEY_RIGHT,
                    WledSettings.KEY_BOTTOM, WledSettings.KEY_LEFT}) {
                EditTextPreference count = findPreference(key);
                if (count != null) {
                    count.setOnBindEditTextListener(editText -> editText.setInputType(InputType.TYPE_CLASS_NUMBER));
                    count.setOnPreferenceChangeListener((preference, newValue) -> {
                        String digits = String.valueOf(newValue).replaceAll("[^0-9]", "");
                        if (digits.isEmpty()) return false;
                        try {
                            int v = Integer.parseInt(digits);
                            return v >= 0 && v <= 600;
                        } catch (NumberFormatException e) {
                            return false;
                        }
                    });
                }
            }

            Preference check = findPreference("wled_check");
            if (check != null) {
                check.setOnPreferenceClickListener(preference -> {
                    checkConnection(controller.settings().cleanIp());
                    return true;
                });
            }

            ListPreference style = findPreference(WledSettings.KEY_STYLE);
            if (style != null) {
                style.setOnPreferenceChangeListener((preference, newValue) -> {
                    String value = String.valueOf(newValue);
                    for (WledSettings.ColorStyle s : WledSettings.ColorStyle.values()) {
                        if (s.name().equals(value)) applyStyle(s);
                    }
                    return true;
                });
            }

            ListPreference test = findPreference("wled_test");
            if (test != null) {
                test.setOnPreferenceChangeListener((preference, newValue) -> {
                    WledController.TestPattern pattern = WledSettings.enumOf(
                            WledController.TestPattern.class, String.valueOf(newValue), WledController.TestPattern.OFF);
                    controller.runTest(pattern);
                    return true;
                });
            }
        }

        private void applyStyle(WledSettings.ColorStyle s) {
            setSeek(WledSettings.KEY_SATURATION, s.saturation);
            setSeek(WledSettings.KEY_CONTRAST, s.contrast);
            setSeek(WledSettings.KEY_RESPONSE, s.response);
            setSeek(WledSettings.KEY_BLACK, s.blackLevel);
            setSeek(WledSettings.KEY_BRIGHTNESS, s.brightness);
            setSeek(WledSettings.KEY_GAIN_R, 100);
            setSeek(WledSettings.KEY_GAIN_G, 100);
            setSeek(WledSettings.KEY_GAIN_B, s.blueGain);
        }

        private void setSeek(String key, int value) {
            SeekBarPreference p = findPreference(key);
            if (p != null) p.setValue(value);
        }

        private void checkConnection(String host) {
            final String clean = host == null ? "" : host.trim();
            if (clean.isEmpty()) {
                lastConnection = "Set the WLED address first";
                lastInfo = null;
                refreshSummaries();
                return;
            }
            lastConnection = "Contacting " + clean + "…";
            refreshSummaries();
            controller.fetchDeviceInfo(clean, info -> {
                lastInfo = info;
                if (info == null) {
                    lastConnection = "Can't reach " + clean + ". Check the address and that WLED is on the same Wi-Fi.";
                } else {
                    String version = info.version.isEmpty() ? "" : " " + info.version;
                    lastConnection = "Connected: " + info.name + " (WLED" + version + "), "
                            + info.ledCount + " LEDs" + (info.isRgbw ? ", RGBW" : "");
                }
                refreshSummaries();
            });
        }

        private void refreshSummaries() {
            if (!isAdded()) return;
            WledSettings s = controller.settings();
            Preference check = findPreference("wled_check");
            if (check != null) check.setSummary(lastConnection);
            Preference total = findPreference("wled_total");
            if (total != null) {
                String text = s.totalLeds() + " LEDs";
                if (lastInfo != null && lastInfo.ledCount > 0 && lastInfo.ledCount != s.totalLeds()) {
                    text += ", but WLED reports " + lastInfo.ledCount
                            + ". Fine if some LEDs are unused; otherwise check the counts.";
                }
                total.setSummary(text);
            }
            Preference last = findPreference("wled_last");
            if (last != null) {
                WledSessionStats stats = controller.lastSession();
                last.setSummary(stats == null ? "No LED playback yet since the app started." : stats.describe());
            }
        }

        @Override
        public void onResume() {
            super.onResume();
            getPreferenceManager().getSharedPreferences().registerOnSharedPreferenceChangeListener(this);
            refreshSummaries();
            String host = controller.settings().cleanIp();
            if (!host.isEmpty() && lastInfo == null) checkConnection(host);
        }

        @Override
        public void onPause() {
            getPreferenceManager().getSharedPreferences().unregisterOnSharedPreferenceChangeListener(this);
            controller.stopTest(true);
            ListPreference test = findPreference("wled_test");
            if (test != null) test.setValue("OFF");
            super.onPause();
        }

        @Override
        public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
            // The controller reloads its own copy; post so it has updated before we read it.
            if (getView() != null) getView().post(this::refreshSummaries);
        }
    }
}
