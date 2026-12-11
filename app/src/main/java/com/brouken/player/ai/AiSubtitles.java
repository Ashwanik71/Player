package com.brouken.player.ai;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Player;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.text.Cue;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * AI English subtitles for the player screen. The whole video is translated in the background
 * (starting where you are watching) and saved as an .srt file; the lines are shown in an extra
 * subtitle layer, so playback is never interrupted. Next time the same video opens, the saved
 * subtitles appear instantly. Main thread only.
 */
public final class AiSubtitles implements AiWorker.Listener {

    private static final String TAG = "AiSubtitles";
    private static final long TICK_MS = 100;
    private static final long STATUS_MS = 5000;
    private static final long SAVE_EVERY_MS = 20_000;

    /** One video's background subtitles, as shown and as saved. */
    private static final class Doc {
        final AiJob job;
        final AiCueStore store = new AiCueStore();
        final AiCoverage coverage = new AiCoverage();
        String language = "";
        float fraction;
        boolean complete;
        boolean stopped;
        boolean dirty;
        long lastSaveMs;

        Doc(AiJob job) {
            this.job = job;
            coverage.setDurationUs(job.durationUs);
        }
    }

    private static final class Media {
        final Uri uri;
        final @Nullable String mimeType;
        final DataSource.Factory factory;
        final @Nullable String title;
        final boolean network;

        Media(Uri uri, @Nullable String mimeType, DataSource.Factory factory, @Nullable String title) {
            this.uri = uri;
            this.mimeType = mimeType;
            this.factory = factory;
            this.title = title;
            String scheme = uri.getScheme();
            this.network = scheme != null && scheme.toLowerCase(Locale.ROOT).startsWith("http");
        }
    }

    private final Activity activity;
    private final PlayerView playerView;
    private final AiAudioHub hub = new AiAudioHub();
    private final AiCueStore liveStore = new AiCueStore();
    private final AiWorker worker;
    private final Handler main = new Handler(Looper.getMainLooper());

    private @Nullable SubtitleView overlay;
    private @Nullable TextView statusView;
    private @Nullable View topAnchor;
    private @Nullable ExoPlayer player;
    private long session;
    private @Nullable Media media;
    private @Nullable Doc doc;
    private @Nullable Doc retiredDoc;
    private List<AiCue> shown = Collections.emptyList();
    private String language = "";
    private long statusUntilMs;
    private boolean progressShowing;

    private final Runnable ticker = this::tick;
    private final Runnable hideStatus = () -> {
        progressShowing = false;
        if (statusView != null) statusView.setVisibility(View.GONE);
    };
    private final Runnable saveRetired = () -> {
        if (retiredDoc != null) saveDoc(retiredDoc);
    };

    private final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
            hub.playheadUs = newPosition.positionMs * 1000;
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                hub.lastSeekWallMs = SystemClock.elapsedRealtime();
            }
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
        retireDoc(true);
        session = hub.newSession();
        hub.playheadUs = 0;
        hub.selectedAudio = null;
        hub.lastSeekWallMs = 0;
        hub.playerNeedsBandwidth = false;
        media = null;
        liveStore.clear();
        language = "";
        showCues(Collections.<AiCue>emptyList());
    }

    /**
     * The video about to play. {@code factory} must open it the same way the player does (headers,
     * sign-in), so the background reader gets the same file.
     */
    public void setMedia(@Nullable Uri uri, @Nullable String mimeType, DataSource.Factory factory, @Nullable String title) {
        media = uri == null ? null : new Media(uri, mimeType, factory, title);
    }

    /** The view at the top of the controls (the title bar); status text is placed below it. */
    public void setTopAnchor(@Nullable View view) {
        topAnchor = view;
    }

    public AudioProcessor createAudioTap() {
        return hub.createTap();
    }

    public void attachPlayer(ExoPlayer newPlayer) {
        if (player != null) player.removeListener(playerListener);
        player = newPlayer;
        newPlayer.addListener(playerListener);
        main.removeCallbacks(ticker);
        main.post(ticker);
    }

    /** Call when the player is released; the background work pauses and progress is saved. */
    public void detachPlayer() {
        if (player != null) player.removeListener(playerListener);
        player = null;
        main.removeCallbacks(ticker);
        retireDoc(true);
        hub.mode = AiAudioHub.MODE_PENDING;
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
            if (doc != null) saveDoc(doc);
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
        if (doc != null && doc.lastSaveMs > 0 && !doc.job.progressFile.exists() && !doc.job.srtFile.exists()) {
            // The saved subtitles were deleted in settings: start this video over.
            doc = null;
            hub.job = null;
            hub.mode = AiAudioHub.MODE_PENDING;
            showCues(Collections.<AiCue>emptyList());
        }
        boolean background = AiSettings.background(activity);
        if (!background && doc != null) {
            retireDoc(true);
            hub.mode = AiAudioHub.MODE_LIVE;
        } else if (background && doc == null && hub.mode == AiAudioHub.MODE_LIVE) {
            hub.mode = AiAudioHub.MODE_PENDING; // try background again on the next tick
        }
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

    // ------------------------------------------------------------------ background job

    private void maybeStartJob(ExoPlayer p) {
        Media m = media;
        if (m == null || doc != null || !hub.enabled || hub.mode != AiAudioHub.MODE_PENDING) return;
        int state = p.getPlaybackState();
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return;
        long durationMs = p.getDuration();
        if (durationMs == C.TIME_UNSET || durationMs <= 0) {
            if (state == Player.STATE_READY) hub.mode = AiAudioHub.MODE_LIVE;
            return;
        }
        if (p.isCurrentMediaItemLive() || !AiSettings.background(activity) || !canReadSeparately(m)) {
            hub.mode = AiAudioHub.MODE_LIVE;
            return;
        }
        long durationUs = durationMs * 1000;
        try {
            String key = AiSrtStore.key(m.uri, m.title, durationUs);
            File base = AiSrtStore.base(activity, key, m.title);
            AiJob job = new AiJob(session, m.uri, m.factory, durationUs, base);
            doc = new Doc(job);
            hub.job = job;
            hub.mode = AiAudioHub.MODE_BACKGROUND;
        } catch (Throwable t) {
            Log.w(TAG, "Could not start background subtitles", t);
            hub.mode = AiAudioHub.MODE_LIVE;
        }
    }

    private static boolean canReadSeparately(Media m) {
        String scheme = m.uri.getScheme();
        if (scheme == null) return false;
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("file") && !scheme.equals("content")) {
            return false;
        }
        // Single files only (MKV, MP4, TS, ...); HLS/DASH playlists use live mode.
        return Util.inferContentTypeForUriAndMimeType(m.uri, m.mimeType) == C.CONTENT_TYPE_OTHER;
    }

    private void retireDoc(boolean save) {
        if (doc == null) return;
        if (save) saveDoc(doc);
        retiredDoc = doc;
        doc = null;
        hub.job = null;
    }

    private @Nullable Doc docFor(AiJob job) {
        if (doc != null && doc.job == job) return doc;
        if (retiredDoc != null && retiredDoc.job == job) return retiredDoc;
        return null;
    }

    private void saveDoc(Doc d) {
        if (!d.dirty) return;
        d.dirty = false;
        d.lastSaveMs = SystemClock.elapsedRealtime();
        final List<AiCue> cues = d.store.snapshot();
        final List<long[]> ranges = d.coverage.snapshot();
        if (cues.isEmpty() && ranges.isEmpty()) return;
        final File srt = d.job.srtFile;
        final File progress = d.job.progressFile;
        final long durationUs = d.job.durationUs;
        final String lang = d.language;
        AiSrtStore.IO.execute(() -> {
            try {
                // Subtitles first, then progress: a crash in between only means redoing a little.
                AiSrtStore.writeAtomic(srt, AiSrt.format(cues));
                AiSrtStore.writeAtomic(progress, AiSrt.formatProgress(ranges, durationUs, lang));
            } catch (Throwable t) {
                Log.w(TAG, "Could not save AI subtitles", t);
            }
        });
    }

    private void touchedRetired(Doc d) {
        if (d != retiredDoc) return;
        main.removeCallbacks(saveRetired);
        main.postDelayed(saveRetired, 1500);
    }

    // ------------------------------------------------------------------ worker callbacks (worker thread)

    @Override
    public void onAiStatus(String message, boolean important) {
        main.post(() -> showStatus(message, important));
    }

    @Override
    public void onAiCue(@Nullable AiJob job, AiCue cue) {
        main.post(() -> {
            if (job == null) {
                if (!hub.enabled) return;
                long now = currentPositionUs();
                // Live line: it was spoken just now, so show it now rather than never.
                AiCue c = (now != Long.MIN_VALUE && cue.endUs < now + 300_000L) ? cue.shiftedTo(now) : cue;
                liveStore.add(c);
                return;
            }
            Doc d = docFor(job);
            if (d != null && d.store.add(cue)) {
                d.dirty = true;
                touchedRetired(d);
            }
        });
    }

    @Override
    public void onAiLanguage(String detected) {
        main.post(() -> {
            if (doc != null && !detected.equals(doc.language)) {
                doc.language = detected;
                doc.dirty = true;
            }
            if (detected.equals(language)) return;
            language = detected;
            showStatus("AI subtitles: " + detected + " → English", false);
        });
    }

    @Override
    public void onAiLoaded(AiJob job, List<AiCue> cues, List<long[]> ranges, String lang) {
        main.post(() -> {
            Doc d = docFor(job);
            if (d == null) return;
            d.store.addAll(cues);
            d.coverage.addAll(ranges);
            if (!lang.isEmpty() && d.language.isEmpty()) d.language = lang;
            d.fraction = d.coverage.fraction();
            d.complete = d.coverage.isComplete();
            if (d == doc) {
                showStatus(d.complete
                        ? "AI subtitles: saved English subtitles loaded"
                        : "AI subtitles: saved part loaded (" + percent(d.fraction) + "), translating the rest", false);
            }
        });
    }

    @Override
    public void onAiProgress(AiJob job, long startUs, long endUs, float fraction, boolean complete) {
        main.post(() -> {
            Doc d = docFor(job);
            if (d == null) return;
            d.coverage.add(startUs, endUs);
            d.fraction = fraction;
            d.dirty = true;
            if (complete && !d.complete) {
                d.complete = true;
                saveDoc(d);
                if (d == doc) showStatus("AI subtitles: whole video translated and saved", false);
            }
            touchedRetired(d);
        });
    }

    @Override
    public void onAiBackgroundStopped(AiJob job, String reason) {
        main.post(() -> {
            Doc d = docFor(job);
            if (d == null) return;
            d.stopped = true;
            saveDoc(d);
            if (d == doc) {
                showStatus("AI subtitles: can't translate this video ahead (" + reason + "); using live mode", true);
            }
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
        long now = SystemClock.elapsedRealtime();
        long positionUs = p.getCurrentPosition() * 1000;
        hub.playheadUs = positionUs;
        hub.playing = p.isPlaying();
        hub.selectedAudio = p.getAudioFormat();
        Media m = media;
        hub.playerNeedsBandwidth = m != null && m.network && needsBandwidth(p);
        maybeStartJob(p);

        if (hub.enabled) {
            List<AiCue> active;
            Doc d = doc;
            if (d == null) {
                active = liveStore.activeAt(positionUs);
            } else {
                active = d.store.activeAt(positionUs);
                if (!d.coverage.contains(positionUs)) {
                    List<AiCue> live = liveStore.activeAt(positionUs);
                    if (!live.isEmpty()) {
                        List<AiCue> both = new ArrayList<>(active);
                        both.addAll(live);
                        active = both;
                    }
                }
            }
            if (!active.equals(shown)) showCues(active);
        } else if (!shown.isEmpty()) {
            showCues(Collections.<AiCue>emptyList());
        }

        if (doc != null && doc.dirty && now - doc.lastSaveMs > SAVE_EVERY_MS) saveDoc(doc);
        updateProgressStatus(now);
        placeStatus();

        // Follow the video subtitles' margins (Just Player adjusts them for letterboxing).
        SubtitleView original = playerView.getSubtitleView();
        if (overlay != null && original != null && overlay.getLayoutParams() != original.getLayoutParams()) {
            overlay.setLayoutParams(original.getLayoutParams());
        }
        main.postDelayed(ticker, TICK_MS);
    }

    /** True while the player is short of video, so the background reader should leave it the bandwidth. */
    private static boolean needsBandwidth(ExoPlayer p) {
        int state = p.getPlaybackState();
        if (state == Player.STATE_BUFFERING) return true;
        if (state != Player.STATE_READY) return false;
        long duration = p.getDuration();
        if (duration != C.TIME_UNSET && p.getBufferedPosition() >= duration - 1000) return false;
        return p.getTotalBufferedDuration() < 15_000;
    }

    /** While the controls are showing, shows how far the background translation is. */
    private void updateProgressStatus(long now) {
        if (statusView == null) return;
        Doc d = doc;
        boolean want = d != null && hub.enabled && AiSettings.showStatus(activity)
                && playerView.isControllerFullyVisible() && now >= statusUntilMs;
        if (want) {
            String text;
            if (d.complete) {
                text = "AI subtitles: whole video done ✓ saved";
            } else if (d.stopped) {
                text = "AI subtitles: live mode (" + percent(d.fraction) + " saved)";
            } else {
                text = "AI subtitles: " + percent(d.fraction) + " translated in background";
            }
            if (!d.language.isEmpty()) text += " · " + d.language + " → English";
            if (!text.contentEquals(statusView.getText())) statusView.setText(text);
            if (statusView.getVisibility() != View.VISIBLE) statusView.setVisibility(View.VISIBLE);
            main.removeCallbacks(hideStatus);
            progressShowing = true;
        } else if (progressShowing && now >= statusUntilMs) {
            hideStatus.run();
        }
    }

    /** Keeps the status text below the title bar when the controls are showing. */
    private void placeStatus() {
        TextView tv = statusView;
        if (tv == null || tv.getVisibility() != View.VISIBLE) return;
        int top = dp(16);
        View anchor = topAnchor;
        if (anchor != null && anchor.isShown() && playerView.isControllerFullyVisible() && tv.getParent() instanceof View) {
            int[] a = new int[2];
            int[] b = new int[2];
            anchor.getLocationInWindow(a);
            ((View) tv.getParent()).getLocationInWindow(b);
            top = Math.max(top, a[1] - b[1] + anchor.getHeight() + dp(8));
        }
        ViewGroup.LayoutParams params = tv.getLayoutParams();
        if (params instanceof FrameLayout.LayoutParams && ((FrameLayout.LayoutParams) params).topMargin != top) {
            ((FrameLayout.LayoutParams) params).topMargin = top;
            tv.setLayoutParams(params);
        }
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
        long duration = important ? STATUS_MS * 2 : STATUS_MS;
        statusUntilMs = SystemClock.elapsedRealtime() + duration;
        progressShowing = false;
        statusView.setText(message);
        statusView.setVisibility(View.VISIBLE);
        placeStatus();
        main.removeCallbacks(hideStatus);
        main.postDelayed(hideStatus, duration);
    }

    private static String percent(float fraction) {
        return Math.round(fraction * 100) + "%";
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
