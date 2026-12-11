package com.brouken.player.ai;

import android.content.Context;
import android.media.AudioFormat;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.ParserException;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.TsExtractor;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.SpeechSegment;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Background thread that turns audio into English subtitles, fully on the device:
 * decode -> 16 kHz mono -> voice detection (Silero VAD) -> Whisper "translate" (sherpa-onnx), which
 * detects the spoken language and writes English.
 *
 * <p>Main mode: it reads the video file itself (a second, independent connection) and translates
 * the whole video, starting where the viewer is, then saves the result as an .srt file. Fallback:
 * "live" mode listens to the audio as it plays (streams that can't be read separately).
 */
final class AiWorker {

    interface Listener {
        void onAiStatus(String message, boolean important);

        /** A new line. {@code job} is null for live-mode lines (to be shown as soon as possible). */
        void onAiCue(@Nullable AiJob job, AiCue cue);

        void onAiLanguage(String language);

        /** Saved subtitles found for this video. */
        void onAiLoaded(AiJob job, List<AiCue> cues, List<long[]> ranges, String language);

        /** [startUs, endUs] is now done; every line in it was sent before this call. */
        void onAiProgress(AiJob job, long startUs, long endUs, float fraction, boolean complete);

        /** Background translation can't continue for this video (live mode takes over). */
        void onAiBackgroundStopped(AiJob job, String reason);
    }

    private static final String TAG = "AiWorker";
    private static final int RATE = AiResampler.TARGET_RATE;
    private static final int VAD_WINDOW = 512;
    private static final String VAD_ASSET = "silero_vad.onnx";

    /** Keep at least this much translated ahead of the viewer before working elsewhere. */
    private static final long LEAD_US = 180_000_000L;
    /** Wait this long after the viewer jumps before moving the reader (they may still be scrubbing). */
    private static final long SEEK_SETTLE_MS = 1500;
    /** If the viewer has had no subtitles this long while playing, live mode helps out. */
    private static final long LIVE_HELP_AFTER_MS = 8000;

    private final Context context;
    private final AiAudioHub hub;
    private final Listener listener;
    private final AiModelDownloader models;
    private Thread thread;
    private volatile boolean running;

    // Whisper
    private @Nullable OfflineRecognizer recognizer;
    private @Nullable AiModel loadedModel;
    private @Nullable AiModel loadFailedFor;
    private long lastModelCheckMs;
    private volatile String lastStatus;

    // Session
    private long session = -1;
    private @Nullable AiJob currentJob;
    private @Nullable Background bg;
    private @Nullable String lastLanguage;

    // Live path
    private final SpeechRun liveRun = new SpeechRun(null);
    private @Nullable AiResampler liveResampler;
    private boolean liveNoticeShown;

    AiWorker(Context context, AiAudioHub hub, Listener listener) {
        this.context = context.getApplicationContext();
        this.hub = hub;
        this.listener = listener;
        this.models = AiModelDownloader.get(context);
    }

    void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "AiSubtitles");
        thread.start();
    }

    void stop() {
        running = false;
        if (thread != null) thread.interrupt();
    }

    /** Forces the next status to be shown again (e.g. after the user toggles the feature). */
    void resetStatus() {
        lastStatus = null;
        loadFailedFor = null;
        lastModelCheckMs = 0;
    }

    // ------------------------------------------------------------------ main loop

    private void loop() {
        try {
            // Slightly below normal: playback threads always win, but stay on the fast cores.
            android.os.Process.setThreadPriority(5);
        } catch (Throwable ignored) {
        }
        try {
            while (running) {
                try {
                    if (!hub.enabled) {
                        pauseAll();
                        Thread.sleep(250);
                        continue;
                    }
                    if (!ensureModel()) {
                        hub.liveWanted = false;
                        Thread.sleep(250);
                        continue;
                    }
                    long s = hub.session;
                    if (s != session) resetSession(s);
                    AiJob job = hub.job;
                    if (job != currentJob) switchJob(job);
                    updateLiveWanted();

                    boolean worked = drainLive();
                    if (bg != null) worked |= bg.step();
                    if (!worked) {
                        AiAudioHub.Item item = hub.queue.poll(100, TimeUnit.MILLISECONDS);
                        if (item != null) handleLive(item);
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable t) {
                    Log.w(TAG, "AI subtitle processing failed", t);
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        } finally {
            if (bg != null) bg.close();
            bg = null;
            liveRun.release();
            releaseModel();
        }
    }

    private void pauseAll() {
        hub.liveWanted = false;
        hub.queue.clear();
        if (bg != null) bg.pause();
        liveRun.release();
        if (recognizer != null) releaseModel();
    }

    private void resetSession(long newSession) {
        session = newSession;
        liveRun.release();
        liveResampler = null;
        liveNoticeShown = false;
        lastLanguage = null;
    }

    private void switchJob(@Nullable AiJob job) {
        if (bg != null) bg.close();
        bg = null;
        currentJob = job;
        if (job != null) bg = new Background(job);
    }

    private void updateLiveWanted() {
        boolean fallback = currentJob == null ? hub.mode == AiAudioHub.MODE_LIVE : (bg == null || bg.stopped);
        boolean want = fallback || (bg != null && bg.needsLiveHelp());
        if (want && !hub.liveWanted) {
            liveRun.release();
            liveResampler = null;
        }
        if (fallback && !liveNoticeShown) {
            liveNoticeShown = true;
            status("AI subtitles: live mode for this video; lines appear just after they are spoken", false);
        }
        hub.liveWanted = want;
    }

    // ------------------------------------------------------------------ model

    private boolean ensureModel() {
        AiModel wanted = AiSettings.model(context);
        if (recognizer != null && loadedModel == wanted) return true;
        long now = SystemClock.elapsedRealtime();
        if (recognizer == null && now - lastModelCheckMs < 2000) return false;
        lastModelCheckMs = now;
        if (recognizer != null) releaseModel();
        if (!models.isReady(wanted)) {
            hub.queue.clear();
            status("AI subtitles: download the " + wanted.label + " AI model first (hold the translate button, then Download)", true);
            return false;
        }
        if (loadFailedFor == wanted) {
            hub.queue.clear();
            return false;
        }
        status("AI subtitles: loading the AI model…", true);
        try {
            OfflineWhisperModelConfig whisper = new OfflineWhisperModelConfig();
            whisper.setEncoder(models.encoder(wanted).getAbsolutePath());
            whisper.setDecoder(models.decoder(wanted).getAbsolutePath());
            whisper.setLanguage("");        // empty = detect the spoken language
            whisper.setTask("translate");   // always write English
            whisper.setTailPaddings(1000);

            OfflineModelConfig modelConfig = new OfflineModelConfig();
            modelConfig.setWhisper(whisper);
            modelConfig.setTokens(models.tokens(wanted).getAbsolutePath());
            modelConfig.setNumThreads(threads());
            modelConfig.setProvider("cpu");
            modelConfig.setDebug(false);

            FeatureConfig featureConfig = new FeatureConfig();
            featureConfig.setSampleRate(RATE);
            featureConfig.setFeatureDim(80);

            OfflineRecognizerConfig config = new OfflineRecognizerConfig();
            config.setFeatConfig(featureConfig);
            config.setModelConfig(modelConfig);
            config.setDecodingMethod("greedy_search");

            recognizer = new OfflineRecognizer(null, config);
            loadedModel = wanted;
            status("AI subtitles on (" + wanted.label + " model)", false);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Could not load Whisper", t);
            loadFailedFor = wanted;
            recognizer = null;
            loadedModel = null;
            hub.queue.clear();
            status("AI subtitles could not start: " + t.getClass().getSimpleName()
                    + (t.getMessage() != null ? " " + t.getMessage() : ""), true);
            return false;
        }
    }

    private void releaseModel() {
        if (recognizer != null) {
            try {
                recognizer.release();
            } catch (Throwable ignored) {
            }
        }
        recognizer = null;
        loadedModel = null;
    }

    private static int threads() {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(1, Math.min(4, cores / 2));
    }

    private void status(String message, boolean important) {
        if (message.equals(lastStatus)) return;
        lastStatus = message;
        listener.onAiStatus(message, important);
    }

    // ------------------------------------------------------------------ live path

    private boolean drainLive() {
        boolean any = false;
        for (int i = 0; i < 400; i++) {
            AiAudioHub.Item item = hub.queue.poll();
            if (item == null) break;
            handleLive(item);
            any = true;
        }
        return any;
    }

    private void handleLive(AiAudioHub.Item item) {
        if (item.session != session || !hub.liveWanted) return;
        float[] mono = toMono(item.data, item.encoding == C.ENCODING_PCM_FLOAT
                ? AudioFormat.ENCODING_PCM_FLOAT : AudioFormat.ENCODING_PCM_16BIT, item.channels);
        if (mono.length == 0) return;
        if (liveResampler == null || liveResampler.sourceRate() != item.sampleRate) {
            liveResampler = new AiResampler(item.sampleRate);
        }
        float[] samples = liveResampler.process(mono, mono.length);
        liveRun.accept(item.timeUs + liveResampler.lastFirstOffsetUs, samples);
    }

    private static float[] toMono(byte[] pcm, int encoding, int channels) {
        if (channels <= 0) return new float[0];
        ByteBuffer buffer = ByteBuffer.wrap(pcm).order(ByteOrder.nativeOrder());
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            FloatBuffer fb = buffer.asFloatBuffer();
            int frames = fb.remaining() / channels;
            float[] out = new float[frames];
            for (int i = 0; i < frames; i++) {
                float sum = 0;
                for (int ch = 0; ch < channels; ch++) sum += fb.get(i * channels + ch);
                out[i] = sum / channels;
            }
            return out;
        }
        if (encoding != AudioFormat.ENCODING_PCM_16BIT) return new float[0];
        ShortBuffer sb = buffer.asShortBuffer();
        int frames = sb.remaining() / channels;
        float[] out = new float[frames];
        for (int i = 0; i < frames; i++) {
            int sum = 0;
            for (int ch = 0; ch < channels; ch++) sum += sb.get(i * channels + ch);
            out[i] = sum / (32768f * channels);
        }
        return out;
    }

    // ------------------------------------------------------------------ background (whole video)

    private static ExtractorsFactory extractorsFactory() {
        // Same settings as the player, so times match exactly.
        return new DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
                .setTsExtractorTimestampSearchBytes(1500 * TsExtractor.TS_PACKET_SIZE);
    }

    private final class Background {
        final AiJob job;
        final AiCoverage covered = new AiCoverage();
        final SpeechRun run = new SpeechRun(this);
        final AiAudioDecoder.PcmSink sink = this::onPcm;

        @Nullable AiAudioReader reader;
        boolean loaded;
        boolean complete;
        /** Gave up, or nothing more can be read; live mode takes over. */
        boolean stopped;

        int ioFailures;
        long retryAtMs;
        long lastScheduleMs;
        boolean firstScheduleDone;
        long lastJumpTargetUs = C.TIME_UNSET;
        int jumpCount;
        long lastScheduleTargetUs = C.TIME_UNSET;
        /** The gap the reader went back to fill at the end of a pass, or unset. */
        long gapAttemptUs = C.TIME_UNSET;
        /** Media time the reader has reached (last audio sample, or where it was sent). */
        long positionUs = C.TIME_UNSET;
        /** Time of the previous audio sample of the chosen track (to notice stretches without audio). */
        long prevSampleUs = C.TIME_UNSET;
        long uncoveredSinceMs;

        @Nullable Format lastSelection;
        boolean selectionMatched;
        boolean selectionPending;
        int unmatchedSamples;
        @Nullable Integer lockedTrack;

        @Nullable AiAudioDecoder decoder;
        @Nullable Format decoderFormat;
        boolean phoneDecoderFailed;
        int decodeErrors;
        long lastSampleUs = C.TIME_UNSET;
        @Nullable AiResampler resampler;

        Background(AiJob job) {
            this.job = job;
            covered.setDurationUs(job.durationUs);
        }

        /** Does a little work; returns false when there was nothing to do right now. */
        boolean step() throws InterruptedException {
            if (stopped || complete) return false;
            if (!loaded) {
                load();
                return true;
            }
            long now = SystemClock.elapsedRealtime();
            if (now < retryAtMs || hub.playerNeedsBandwidth) return false;
            if (reader == null) {
                reader = new AiAudioReader(job.uri, job.dataSourceFactory, extractorsFactory());
                positionUs = 0;
            }

            if (firstScheduleDone && now - lastScheduleMs >= 250) {
                lastScheduleMs = now;
                if (schedule(false)) return true;
            }
            // Read in short bursts so live audio and job changes are still noticed quickly.
            do {
                AiAudioReader r = reader;
                if (r == null) return true;
                int result;
                try {
                    result = r.step();
                } catch (IOException | RuntimeException e) {
                    onReadError(e);
                    return true;
                }
                if (!firstScheduleDone && r.canSeek()) {
                    firstScheduleDone = true;
                    lastScheduleMs = now;
                    if (schedule(true)) return true;
                }
                int jumps = jumpCount;
                processSamples();
                if (stopped || complete || reader == null || jumps != jumpCount) return true;
                if (result == AiAudioReader.STEP_END) {
                    onEndOfFile();
                    return true;
                }
            } while (SystemClock.elapsedRealtime() - now < 30 && running && hub.job == job);
            return true;
        }

        void pause() {
            if (reader != null) reader.suspend();
        }

        void close() {
            run.finish(false);
            releaseDecoder();
            closeReader();
        }

        // ---------------------------------------------------------- saved progress

        void load() throws InterruptedException {
            loaded = true;
            AiSrt.Progress progress = null;
            List<AiCue> cues = null;
            try {
                Object[] result = AiSrtStore.IO.submit(() -> {
                    String p = AiSrtStore.read(job.progressFile);
                    String s = AiSrtStore.read(job.srtFile);
                    return new Object[]{p == null ? null : AiSrt.parseProgress(p), s == null ? null : AiSrt.parse(s)};
                }).get();
                progress = (AiSrt.Progress) result[0];
                //noinspection unchecked
                cues = (List<AiCue>) result[1];
            } catch (ExecutionException e) {
                Log.w(TAG, "Could not read saved AI subtitles", e);
            }
            String language = "";
            if (progress != null && (progress.durationUs == 0 || Math.abs(progress.durationUs - job.durationUs) < 3_000_000L)) {
                covered.addAll(progress.ranges);
                language = progress.language;
            }
            if ((cues != null && !cues.isEmpty()) || !covered.isEmpty()) {
                listener.onAiLoaded(job, cues == null ? Collections.<AiCue>emptyList() : cues, covered.snapshot(), language);
            }
            if (covered.isComplete()) {
                complete = true;
                return;
            }
            status(covered.isEmpty()
                    ? "AI subtitles: translating the whole video in the background"
                    : "AI subtitles: continuing the background translation (" + Math.round(covered.fraction() * 100) + "% done)", false);
        }

        void commit(long startUs, long endUs) {
            if (endUs <= startUs) return;
            covered.add(startUs, endUs);
            listener.onAiProgress(job, startUs, endUs, covered.fraction(), covered.isComplete());
        }

        // ---------------------------------------------------------- where to read next

        /** Moves the reader to where the viewer needs subtitles next. Returns true if it jumped. */
        boolean schedule(boolean ignoreSettle) {
            AiAudioReader r = reader;
            if (r == null || !r.canSeek()) return false;
            if (!ignoreSettle && SystemClock.elapsedRealtime() - hub.lastSeekWallMs < SEEK_SETTLE_MS) return false;
            long playhead = Math.max(0, hub.playheadUs);
            AiCoverage effective = covered.copy();
            if (run.active()) effective.add(run.startUs, run.endUs());
            long gap = effective.firstGap(playhead);
            if (gap >= job.durationUs) return false;      // done from here to the end
            if (gap - playhead > LEAD_US) return false;   // plenty ready ahead of the viewer
            if (positionUs != C.TIME_UNSET && positionUs >= playhead - 30_000_000L && positionUs <= gap + 2_000_000L) {
                return false; // already working right there
            }
            long target = Math.max(0, gap - 1_000_000L);
            if (lastScheduleTargetUs != C.TIME_UNSET && Math.abs(target - lastScheduleTargetUs) < 2_000_000L) {
                return false; // just tried this spot (e.g. a stretch with no audio); don't loop
            }
            lastScheduleTargetUs = target;
            gapAttemptUs = C.TIME_UNSET;
            jumpTo(target);
            return true;
        }

        void jumpTo(long timeUs) {
            run.finish(true);
            if (decoder != null) decoder.flush();
            resampler = null;
            lastSampleUs = C.TIME_UNSET;
            if (reader != null) reader.seekTo(timeUs);
            prevSampleUs = timeUs; // audio should start at about this time
            jumpCount++;
            lastJumpTargetUs = timeUs;
            positionUs = timeUs;
        }

        void processSamples() {
            AiAudioReader r = reader;
            if (r == null) return;
            AiAudioReader.Sample s;
            while ((s = r.pollSample()) != null) {
                if (!isSelected(s)) continue;
                if (selectionPending) {
                    selectionPending = false;
                    prevSampleUs = C.TIME_UNSET; // samples were skipped while picking the track
                }
                if (prevSampleUs != C.TIME_UNSET && s.timeUs - prevSampleUs > 2_000_000L) {
                    commit(prevSampleUs, s.timeUs); // a stretch with no audio at all
                }
                prevSampleUs = s.timeUs;
                positionUs = s.timeUs;
                long[] done = covered.rangeAt(s.timeUs);
                if (done != null && done[1] - s.timeUs > 3_000_000L) {
                    // Already translated: skip ahead.
                    if (run.active()) run.finish(true);
                    if (done[1] >= job.durationUs) {
                        finishPass();
                        return;
                    }
                    long target = done[1] - 1_000_000L;
                    if (r.canSeek() && done[1] - s.timeUs > 20_000_000L
                            && (lastJumpTargetUs == C.TIME_UNSET || target > lastJumpTargetUs + 2_000_000L)) {
                        jumpTo(target);
                        return;
                    }
                    continue;
                }
                decode(s);
                if (stopped || reader == null) return;
            }
        }

        void onEndOfFile() {
            boolean wasActive = run.active();
            long runStart = run.startUs;
            run.finish(true);
            if (wasActive) commit(runStart, job.durationUs); // no audio after this point
            finishPass();
        }

        /** Reached the end: go back for anything skipped, or finish. */
        void finishPass() {
            long next = covered.firstGap(0);
            if (next < job.durationUs && gapAttemptUs != C.TIME_UNSET && Math.abs(next - gapAttemptUs) < 2_000_000L) {
                // Went back for this stretch and found no audio in it: count it as done.
                commit(next, covered.nextCoveredAfter(next));
                next = covered.firstGap(0);
            }
            gapAttemptUs = next;
            if (next >= job.durationUs) {
                complete = true;
                releaseDecoder();
                closeReader();
                return;
            }
            if (reader != null && reader.canSeek()) {
                jumpTo(Math.max(0, next - 1_000_000L));
                return;
            }
            giveUp("this file can't be searched, so only part of it was translated");
        }

        boolean needsLiveHelp() {
            if (stopped) return true;
            if (complete || !loaded) return false;
            long playhead = hub.playheadUs;
            boolean ready = covered.contains(playhead)
                    || (run.active() && playhead >= run.startUs && playhead <= run.endUs());
            if (ready || !hub.playing) {
                uncoveredSinceMs = 0;
                return false;
            }
            long now = SystemClock.elapsedRealtime();
            if (uncoveredSinceMs == 0) uncoveredSinceMs = now;
            return now - uncoveredSinceMs > LIVE_HELP_AFTER_MS;
        }

        // ---------------------------------------------------------- errors

        void onReadError(Exception e) {
            ioFailures++;
            Log.w(TAG, "Background read failed (" + ioFailures + ")", e);
            String reason = null;
            if (e instanceof UnrecognizedInputFormatException) {
                reason = "this file type can't be read separately";
            } else if (e instanceof HttpDataSource.InvalidResponseCodeException) {
                int code = ((HttpDataSource.InvalidResponseCodeException) e).responseCode;
                if (ioFailures >= 3 && (code == 401 || code == 403 || code == 404 || code == 410 || code == 429)) {
                    reason = "the server refused a second connection (HTTP " + code + ")";
                }
            } else if (e instanceof ParserException && ioFailures >= 3) {
                reason = "the file could not be read";
            }
            if (reason == null && ioFailures >= 10) reason = "reading the file kept failing";
            if (reason != null) {
                giveUp(reason);
                return;
            }
            retryAtMs = SystemClock.elapsedRealtime() + Math.min(30_000L, 1000L << Math.min(5, ioFailures - 1));
        }

        void giveUp(String reason) {
            if (stopped) return;
            stopped = true;
            run.finish(false);
            releaseDecoder();
            closeReader();
            listener.onAiBackgroundStopped(job, reason);
        }

        void closeReader() {
            if (reader != null) reader.release();
            reader = null;
        }

        // ---------------------------------------------------------- audio

        boolean isSelected(AiAudioReader.Sample s) {
            Format selected = hub.selectedAudio;
            if (selected != lastSelection) {
                lastSelection = selected;
                selectionMatched = false;
                unmatchedSamples = 0;
            }
            if (selected != null && matches(s.format, selected)) {
                selectionMatched = true;
                lockedTrack = s.trackId;
                return true;
            }
            if (selectionMatched) return false;
            if (lockedTrack == null) {
                if (selected != null && ++unmatchedSamples < 300) {
                    selectionPending = true;
                    return false;
                }
                lockedTrack = s.trackId;
            }
            return s.trackId == lockedTrack;
        }

        void decode(AiAudioReader.Sample s) {
            if (decoder == null || !sameAudioFormat(s.format, decoderFormat)) {
                releaseDecoder();
                decoder = AiAudioDecoder.create(s.format, !phoneDecoderFailed);
                decoderFormat = s.format;
                lastSampleUs = C.TIME_UNSET;
                resampler = null;
                if (decoder == null) {
                    giveUp("there is no decoder for its " + s.format.sampleMimeType + " audio");
                    return;
                }
                Log.i(TAG, "Background audio decoder: " + decoder.name());
            }
            boolean jump = lastSampleUs != C.TIME_UNSET
                    && (s.timeUs < lastSampleUs || s.timeUs - lastSampleUs > 1_000_000L);
            if (jump) {
                decoder.flush();
                resampler = null;
            }
            lastSampleUs = s.timeUs;
            ioFailures = 0;
            try {
                decoder.decode(s.data, s.timeUs, sink);
            } catch (Throwable t) {
                Log.w(TAG, "Audio decode failed", t);
                boolean phone = decoder != null && decoder.isPhoneDecoder();
                releaseDecoder();
                if (++decodeErrors >= 5) {
                    decodeErrors = 0;
                    if (phone && !phoneDecoderFailed) {
                        phoneDecoderFailed = true; // try FFmpeg instead
                    } else {
                        giveUp("its audio could not be decoded");
                    }
                }
            }
        }

        void onPcm(byte[] pcm, long timeUs, int sampleRate, int channels, int encoding) {
            decodeErrors = 0;
            float[] mono = toMono(pcm, encoding, channels);
            if (mono.length == 0 || sampleRate <= 0) return;
            if (resampler == null || resampler.sourceRate() != sampleRate) resampler = new AiResampler(sampleRate);
            float[] samples = resampler.process(mono, mono.length);
            run.accept(timeUs + resampler.lastFirstOffsetUs, samples);
        }

        void releaseDecoder() {
            if (decoder != null) decoder.release();
            decoder = null;
            decoderFormat = null;
        }
    }

    private static boolean matches(Format f, Format selected) {
        if (f.id != null && f.id.equals(selected.id)) return true;
        return eq(f.sampleMimeType, selected.sampleMimeType)
                && eq(f.language, selected.language)
                && f.channelCount == selected.channelCount
                && f.sampleRate == selected.sampleRate;
    }

    private static boolean sameAudioFormat(Format a, @Nullable Format b) {
        if (b == null) return false;
        if (!eq(a.sampleMimeType, b.sampleMimeType) || a.sampleRate != b.sampleRate
                || a.channelCount != b.channelCount) return false;
        List<byte[]> x = a.initializationData;
        List<byte[]> y = b.initializationData;
        if (x.size() != y.size()) return false;
        for (int i = 0; i < x.size(); i++) {
            if (!Arrays.equals(x.get(i), y.get(i))) return false;
        }
        return true;
    }

    private static boolean eq(@Nullable String a, @Nullable String b) {
        return a == null ? b == null : a.equals(b);
    }

    // ------------------------------------------------------------------ speech -> text

    /** A continuous stretch of 16 kHz audio fed to one voice detector. */
    private final class SpeechRun {
        /** The background job this run belongs to, or null for live audio. */
        final @Nullable Background owner;
        @Nullable Vad vad;
        long startUs = C.TIME_UNSET;
        long samples;
        long committedUs = C.TIME_UNSET;
        final float[] window = new float[VAD_WINDOW];
        int fill;
        @Nullable String lastText;

        SpeechRun(@Nullable Background owner) {
            this.owner = owner;
        }

        boolean active() {
            return vad != null && startUs != C.TIME_UNSET;
        }

        long endUs() {
            return startUs + samples * 1_000_000L / RATE;
        }

        void accept(long chunkStartUs, float[] chunk) {
            if (!active() || Math.abs(chunkStartUs - endUs()) > 300_000L) {
                finish(owner != null);
                begin(chunkStartUs);
                if (vad == null) return;
            }
            for (float v : chunk) {
                window[fill++] = v;
                if (fill == VAD_WINDOW) {
                    vad.acceptWaveform(window);
                    fill = 0;
                    drainSegments();
                    if (vad == null) return;
                }
            }
            samples += chunk.length;
            // Record progress now and then, at moments with no speech in progress.
            if (owner != null && !vad.isSpeechDetected() && endUs() - committedUs > 5_000_000L) {
                long safe = endUs() - 400_000L;
                if (safe > committedUs) {
                    owner.commit(startUs, safe);
                    committedUs = safe;
                }
            }
        }

        void drainSegments() {
            while (vad != null && !vad.empty()) {
                SpeechSegment segment = vad.front();
                vad.pop();
                onSegment(this, segment);
            }
        }

        /** Ends this stretch, optionally transcribing speech still in progress, and records what was done. */
        void finish(boolean flushSpeech) {
            if (!active()) {
                release();
                return;
            }
            boolean speaking = false;
            try {
                if (flushSpeech) {
                    vad.flush();
                    drainSegments();
                } else {
                    speaking = vad.isSpeechDetected();
                }
            } catch (Throwable t) {
                Log.w(TAG, "Could not finish speech", t);
                speaking = true;
            }
            if (owner != null) {
                long end = speaking ? committedUs : endUs();
                if (end > startUs) owner.commit(startUs, end);
            }
            release();
        }

        void begin(long newStartUs) {
            release();
            try {
                vad = createVad();
            } catch (Throwable t) {
                Log.e(TAG, "Could not start voice detection", t);
                status("AI subtitles: voice detection failed to start", true);
                vad = null;
                return;
            }
            startUs = newStartUs;
            committedUs = newStartUs;
            samples = 0;
            fill = 0;
        }

        void release() {
            if (vad != null) {
                try {
                    vad.release();
                } catch (Throwable ignored) {
                }
            }
            vad = null;
            startUs = C.TIME_UNSET;
            committedUs = C.TIME_UNSET;
            samples = 0;
            fill = 0;
            lastText = null;
        }
    }

    private Vad createVad() {
        SileroVadModelConfig silero = new SileroVadModelConfig();
        silero.setModel(VAD_ASSET);
        silero.setThreshold(0.5f);
        silero.setMinSilenceDuration(0.4f);
        silero.setMinSpeechDuration(0.25f);
        silero.setWindowSize(VAD_WINDOW);
        silero.setMaxSpeechDuration(8f);
        VadModelConfig config = new VadModelConfig();
        config.setSileroVadModelConfig(silero);
        config.setSampleRate(RATE);
        config.setNumThreads(1);
        config.setProvider("cpu");
        return new Vad(context.getAssets(), config);
    }

    private void onSegment(SpeechRun run, SpeechSegment segment) {
        OfflineRecognizer r = recognizer;
        if (r == null) return;
        float[] samples = segment.getSamples();
        if (samples.length < RATE * 3 / 10) return; // under 0.3 s: usually a noise blip
        long startUs = run.startUs + segment.getStart() * 1_000_000L / RATE;
        long endUs = startUs + samples.length * 1_000_000L / RATE;

        OfflineRecognizerResult result;
        OfflineStream stream = r.createStream();
        try {
            stream.acceptWaveform(samples, RATE);
            r.decode(stream);
            result = r.getResult(stream);
        } finally {
            stream.release();
        }
        String text = AiTextUtil.clean(result.getText());
        if (AiTextUtil.isNoise(text)) return;
        if (text.equals(run.lastText) && samples.length < RATE * 2) return; // repeated filler
        run.lastText = text;

        String language = AiTextUtil.languageName(result.getLang());
        if (!language.isEmpty() && !language.equals(lastLanguage)) {
            lastLanguage = language;
            listener.onAiLanguage(language);
        }
        AiJob job = run.owner != null ? run.owner.job : null;
        for (AiCue cue : AiTextUtil.toCues(text, startUs, endUs)) listener.onAiCue(job, cue);
    }
}
