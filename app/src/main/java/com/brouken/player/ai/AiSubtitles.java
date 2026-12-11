package com.brouken.player.ai;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.media3.common.Player;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.text.Cue;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * AI English subtitles for the player screen: feeds audio to {@link AiWorker} and shows the
 * resulting lines in an extra subtitle layer that follows playback. Main thread only.
 */
public final class AiSubtitles implements AiWorker.Listener {

    private static final long TICK_MS = 100;
    private static final long STATUS_MS = 5000;

    private final Activity activity;
    private final PlayerView playerView;
    private final AiAudioHub hub = new AiAudioHub();
    private final AiCueStore store = new AiCueStore();
    private final AiWorker worker;
    private final Handler main = new Handler(Looper.getMainLooper());

    private @Nullable SubtitleView overlay;
    private @Nullable TextView statusView;
    private @Nullable ExoPlayer player;
    private long session;
    private List<AiCue> shown = Collections.emptyList();
    private String language = "";

    private final Runnable ticker = this::tick;
    private final Runnable hideStatus = () -> {
        if (statusView != null) statusView.setVisibility(View.GONE);
    };

    private final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
            hub.playheadUs = newPosition.positionMs * 1000;
        }
    };

    public AiSubtitles(Activity activity, PlayerView playerView) {
        this.activity = activity;
        this.playerView = playerView;
        this.worker = new AiWorker(activity, hub, this);
        hub.enabled = AiSettings.isEnabled(activity);
        createViews();
        worker.start();
    }

    // ------------------------------------------------------------------ player wiring

    /** Call before building a new player; starts a fresh set of subtitles. */
    public void beginSession() {
        session = hub.newSession();
        hub.playheadUs = 0;
        hub.selectedAudio = null;
        store.clear();
        language = "";
        showCues(Collections.<AiCue>emptyList());
    }

    public ExtractorsFactory wrapExtractorsFactory(ExtractorsFactory factory) {
        return new AiTeeExtractorsFactory(factory, hub, session);
    }

    public AudioProcessor createAudioTap() {
        return hub.createTap();
    }

    public void attachPlayer(ExoPlayer newPlayer) {
        detachPlayer();
        player = newPlayer;
        newPlayer.addListener(playerListener);
        main.removeCallbacks(ticker);
        main.post(ticker);
    }

    public void detachPlayer() {
        if (player != null) player.removeListener(playerListener);
        player = null;
        main.removeCallbacks(ticker);
        showCues(Collections.<AiCue>emptyList());
    }

    public void release() {
        detachPlayer();
        worker.stop();
        main.removeCallbacksAndMessages(null);
    }

    // ------------------------------------------------------------------ on/off

    public boolean isEnabled() {
        return hub.enabled;
    }

    /** Returns the new state. Opens the AI settings when the model still needs downloading. */
    public boolean toggle() {
        boolean on = !hub.enabled;
        if (on && !AiModelDownloader.get(activity).isReady(AiSettings.model(activity))) {
            Toast.makeText(activity, "Download the AI model first", Toast.LENGTH_LONG).show();
            openSettings();
            return false;
        }
        setEnabled(on);
        return on;
    }

    public void setEnabled(boolean on) {
        AiSettings.setEnabled(activity, on);
        hub.enabled = on;
        worker.resetStatus();
        if (!on) {
            showCues(Collections.<AiCue>emptyList());
            showStatus("AI subtitles off", false);
        } else {
            showStatus("AI subtitles on", false);
        }
    }

    /** Re-reads the settings (after returning from the AI settings screen). */
    public void refreshSettings() {
        boolean on = AiSettings.isEnabled(activity);
        if (on != hub.enabled) setEnabled(on);
        worker.resetStatus();
    }

    public void openSettings() {
        activity.startActivity(new Intent(activity, AiSettingsActivity.class));
    }

    // ------------------------------------------------------------------ style (mirrors the video's subtitles)

    public void applyStyle(CaptionStyleCompat style, float bottomPaddingFraction) {
        if (overlay == null) return;
        overlay.setStyle(style);
        overlay.setBottomPaddingFraction(bottomPaddingFraction);
    }

    public void setTextSize(float fraction) {
        if (overlay != null) overlay.setFractionalTextSize(fraction);
    }

    // ------------------------------------------------------------------ worker callbacks (worker thread)

    @Override
    public void onAiStatus(String message, boolean important) {
        main.post(() -> showStatus(message, important));
    }

    @Override
    public void onAiCue(AiCue cue) {
        main.post(() -> {
            if (!hub.enabled) return;
            long now = currentPositionUs();
            // Late line (live mode, or the AI fell behind): show it now rather than never.
            AiCue c = (now != Long.MIN_VALUE && cue.endUs < now + 300_000L) ? cue.shiftedTo(now) : cue;
            store.add(c);
        });
    }

    @Override
    public void onAiLanguage(String detected) {
        main.post(() -> {
            if (detected.equals(language)) return;
            language = detected;
            showStatus("AI subtitles: " + detected + " → English", false);
        });
    }

    // ------------------------------------------------------------------ display

    private void createViews() {
        SubtitleView original = playerView.getSubtitleView();
        if (original != null && original.getParent() instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) original.getParent();
            overlay = new SubtitleView(activity);
            overlay.setLayoutParams(original.getLayoutParams());
            parent.addView(overlay, parent.indexOfChild(original) + 1);
        }
        FrameLayout frame = playerView.getOverlayFrameLayout();
        if (frame != null) {
            TextView tv = new TextView(activity);
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tv.setBackgroundColor(0x99000000);
            int pad = dp(8);
            tv.setPadding(pad, dp(4), pad, dp(4));
            tv.setVisibility(View.GONE);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START);
            lp.setMargins(dp(16), dp(16), dp(16), 0);
            frame.addView(tv, lp);
            statusView = tv;
        }
    }

    private void tick() {
        ExoPlayer p = player;
        if (p == null) return;
        long positionUs = p.getCurrentPosition() * 1000;
        hub.playheadUs = positionUs;
        hub.selectedAudio = p.getAudioFormat();
        if (hub.enabled) {
            List<AiCue> active = store.activeAt(positionUs);
            if (!active.equals(shown)) showCues(active);
        } else if (!shown.isEmpty()) {
            showCues(Collections.<AiCue>emptyList());
        }
        // Follow the video subtitles' margins (Just Player adjusts them for letterboxing).
        SubtitleView original = playerView.getSubtitleView();
        if (overlay != null && original != null && overlay.getLayoutParams() != original.getLayoutParams()) {
            overlay.setLayoutParams(original.getLayoutParams());
        }
        main.postDelayed(ticker, TICK_MS);
    }

    private long currentPositionUs() {
        ExoPlayer p = player;
        return p == null ? Long.MIN_VALUE : p.getCurrentPosition() * 1000;
    }

    private void showCues(List<AiCue> cues) {
        shown = cues;
        if (overlay == null) return;
        List<Cue> list = new ArrayList<>(cues.size());
        for (AiCue c : cues) list.add(new Cue.Builder().setText(c.text).build());
        overlay.setCues(list);
    }

    private void showStatus(String message, boolean important) {
        if (statusView == null) return;
        if (!important && !AiSettings.showStatus(activity)) return;
        statusView.setText(message);
        statusView.setVisibility(View.VISIBLE);
        main.removeCallbacks(hideStatus);
        main.postDelayed(hideStatus, important ? STATUS_MS * 2 : STATUS_MS);
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
