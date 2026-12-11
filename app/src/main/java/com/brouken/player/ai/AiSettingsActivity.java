package com.brouken.player.ai;

import android.os.Bundle;
import android.view.WindowManager;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;

import com.brouken.player.R;

import java.util.Locale;

/** Settings for AI English subtitles: on/off, model choice and the one-time model download. */
public class AiSettingsActivity extends AppCompatActivity {

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.settings_activity);
        if (savedInstanceState == null) {
            getSupportFragmentManager()
                    .beginTransaction()
                    .replace(R.id.settings, new AiSettingsFragment())
                    .commit();
        }
    }

    public static class AiSettingsFragment extends PreferenceFragmentCompat
            implements AiModelDownloader.Listener {

        private AiModelDownloader downloader;

        @Override
        public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
            setPreferencesFromResource(R.xml.ai_preferences, rootKey);
            downloader = AiModelDownloader.get(requireContext());

            SwitchPreferenceCompat enabled = findPreference(AiSettings.KEY_ENABLED);
            if (enabled != null) {
                enabled.setOnPreferenceChangeListener((preference, newValue) -> {
                    if (Boolean.TRUE.equals(newValue) && !downloader.isReady(currentModel())) {
                        startDownload();
                    }
                    return true;
                });
            }

            ListPreference model = findPreference(AiSettings.KEY_MODEL);
            if (model != null) {
                model.setOnPreferenceChangeListener((preference, newValue) -> {
                    // The new value is saved after this returns; refresh once it is.
                    getListView().post(this::refresh);
                    return true;
                });
            }

            Preference download = findPreference("ai_download");
            if (download != null) {
                download.setOnPreferenceClickListener(preference -> {
                    AiModel m = currentModel();
                    switch (downloader.state(m)) {
                        case DOWNLOADING:
                            downloader.cancel();
                            break;
                        case READY:
                            break;
                        default:
                            startDownload();
                            break;
                    }
                    return true;
                });
            }

            Preference deleteOthers = findPreference("ai_delete_others");
            if (deleteOthers != null) {
                deleteOthers.setOnPreferenceClickListener(preference -> {
                    downloader.deleteAllExcept(currentModel());
                    return true;
                });
            }

            Preference saved = findPreference("ai_saved");
            if (saved != null) {
                saved.setOnPreferenceClickListener(preference -> {
                    long[] stats = AiSrtStore.stats(requireContext());
                    if (stats[0] == 0 && stats[1] == 0) return true;
                    new AlertDialog.Builder(requireContext())
                            .setTitle("Delete saved AI subtitles?")
                            .setMessage("Videos will be translated again the next time you play them.")
                            .setPositiveButton("Delete", (dialog, which) -> {
                                final android.content.Context app = requireContext().getApplicationContext();
                                final android.view.View list = getListView();
                                AiSrtStore.IO.execute(() -> {
                                    AiSrtStore.deleteAll(app);
                                    if (list != null) list.post(this::refresh);
                                });
                            })
                            .setNegativeButton(android.R.string.cancel, null)
                            .show();
                    return true;
                });
            }
        }

        private AiModel currentModel() {
            return AiSettings.model(requireContext());
        }

        private void startDownload() {
            if (downloader.isBusy()) return;
            downloader.download(currentModel());
        }

        @Override
        public void onResume() {
            super.onResume();
            downloader.addListener(this);
            refresh();
        }

        @Override
        public void onPause() {
            downloader.removeListener(this);
            super.onPause();
        }

        @Override
        public void onDownloadChanged() {
            refresh();
        }

        private void refresh() {
            if (!isAdded()) return;
            AiModel m = currentModel();
            Preference download = findPreference("ai_download");
            boolean busy = false;
            if (download != null) {
                switch (downloader.state(m)) {
                    case DOWNLOADING:
                        busy = true;
                        download.setTitle("Downloading " + m.label + " model… " + downloader.progressPercent(m) + "%");
                        download.setSummary(String.format(Locale.US, "%d of %d MB. Keep this screen open. Tap to cancel.",
                                downloader.downloadedBytes() / 1_000_000, m.totalBytes() / 1_000_000));
                        break;
                    case READY:
                        download.setTitle(m.label + " model ready");
                        download.setSummary("Downloaded (" + m.sizeLabel() + "). AI subtitles work offline.");
                        break;
                    case FAILED:
                        download.setTitle("Download failed: tap to try again");
                        download.setSummary(downloader.lastError() + ". Use Wi-Fi; needs " + m.sizeLabel() + ".");
                        break;
                    default:
                        download.setTitle("Download " + m.label + " model (" + m.sizeLabel() + ")");
                        download.setSummary("One-time download, best on Wi-Fi. Needed before AI subtitles can run.");
                        break;
                }
            }
            Preference saved = findPreference("ai_saved");
            if (saved != null) {
                long[] stats = AiSrtStore.stats(requireContext());
                saved.setSummary(stats[0] == 0
                        ? "None yet. Translated videos are kept here as .srt files."
                        : String.format(Locale.US, "%d video%s, %.1f MB. Tap to delete all.",
                        stats[0], stats[0] == 1 ? "" : "s", stats[1] / 1_000_000f));
            }
            Preference deleteOthers = findPreference("ai_delete_others");
            if (deleteOthers != null) {
                deleteOthers.setSummary(String.format(Locale.US,
                        "All AI models use %d MB now. Frees space used by models other than %s.",
                        downloader.bytesOnDisk() / 1_000_000, m.label));
            }
            if (getActivity() != null) {
                if (busy) {
                    getActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            }
        }
    }
}
