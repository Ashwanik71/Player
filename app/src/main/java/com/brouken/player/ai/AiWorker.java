package com.brouken.player.ai;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.MediaFormatUtil;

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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Background thread that turns audio into English subtitles, fully on the device:
 * decode (MediaCodec) -> 16 kHz mono -> voice detection (Silero VAD) -> Whisper "translate"
 * (sherpa-onnx), which detects the spoken language and writes English.
 */
final class AiWorker {

    interface Listener {
        void onAiStatus(String message, boolean important);

        void onAiCue(AiCue cue);

        void onAiLanguage(String language);
    }

    private static final String TAG = "AiWorker";
    private static final int RATE = AiResampler.TARGET_RATE;
    private static final int VAD_WINDOW = 512;
    private static final String VAD_ASSET = "silero_vad.onnx";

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
    private String lastStatus;

    // Session state
    private long session = -1;
    private @Nullable Integer lockedTrackId;
    private @Nullable String lastText;
    private @Nullable String lastLanguage;

    // Ahead path
    private @Nullable MediaCodec codec;
    private @Nullable Format codecFormat;
    private @Nullable Format unsupportedFormat;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private int outRate;
    private int outChannels;
    private int outEncoding = AudioFormat.ENCODING_PCM_16BIT;
    private long lastAheadSampleUs = C.TIME_UNSET;
    private boolean aheadNeedsFlush;
    private boolean aheadWorked;
    private long lastAheadWallMs;
    private @Nullable AiResampler aheadResampler;

    // Live path
    private @Nullable AiResampler liveResampler;
    private long liveFirstWallMs;
    private boolean liveNoticeShown;

    private final SpeechRun aheadRun = new SpeechRun(true);
    private final SpeechRun liveRun = new SpeechRun(false);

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
            while (running) {
                AiAudioHub.Item item;
                try {
                    item = hub.queue.poll(250, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
                if (!hub.enabled) {
                    if (recognizer != null) releaseModel();
                    continue;
                }
                if (!ensureModel()) continue;
                if (item == null) continue;
                if (item.session != session) resetSession(item.session);
                try {
                    if (item.kind == AiAudioHub.KIND_SAMPLE) {
                        handleSample(item);
                    } else {
                        handlePcm(item);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "AI subtitle processing failed for one chunk", t);
                }
            }
        } finally {
            releaseCodec();
            aheadRun.release();
            liveRun.release();
            releaseModel();
        }
    }

    private void resetSession(long newSession) {
        session = newSession;
        releaseCodec();
        aheadRun.release();
        liveRun.release();
        unsupportedFormat = null;
        lockedTrackId = null;
        lastAheadSampleUs = C.TIME_UNSET;
        aheadNeedsFlush = false;
        aheadWorked = false;
        lastAheadWallMs = 0;
        aheadResampler = null;
        liveResampler = null;
        liveFirstWallMs = 0;
        liveNoticeShown = false;
        lastText = null;
        lastLanguage = null;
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
            hub.queue.clear(); // nothing can use this audio yet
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
            status("AI subtitles on: listening (" + wanted.label + " model)", false);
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

    // ------------------------------------------------------------------ ahead path

    private void handleSample(AiAudioHub.Item item) {
        Format format = item.format;
        if (!isSelected(item)) return;
        if (unsupportedFormat != null && sameAudioFormat(format, unsupportedFormat)) return;

        if (item.timeUs < hub.playheadUs - 3_000_000L) {
            aheadNeedsFlush = true; // already heard; skip to catch up
            return;
        }
        if (codec == null || !sameAudioFormat(format, codecFormat)) {
            releaseCodec();
            if (!openCodec(format)) {
                unsupportedFormat = format;
                Log.i(TAG, "No decoder for " + format.sampleMimeType + "; using live mode");
                return;
            }
            lastAheadSampleUs = C.TIME_UNSET;
        }
        boolean jump = lastAheadSampleUs != C.TIME_UNSET
                && (item.timeUs < lastAheadSampleUs || item.timeUs - lastAheadSampleUs > 1_000_000L);
        if (aheadNeedsFlush || jump) {
            codec.flush();
            aheadNeedsFlush = false;
            aheadResampler = null;
        }
        lastAheadSampleUs = item.timeUs;
        queueToCodec(item);
    }

    private boolean isSelected(AiAudioHub.Item item) {
        Format selected = hub.selectedAudio;
        if (selected != null) {
            lockedTrackId = null;
            return matches(item.format, selected);
        }
        if (lockedTrackId == null) lockedTrackId = item.trackId;
        return item.trackId == lockedTrackId;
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

    private boolean openCodec(Format format) {
        String mime = format.sampleMimeType;
        if (mime == null || MimeTypes.AUDIO_RAW.equals(mime)) return false;
        String[] candidates = MimeTypes.AUDIO_E_AC3_JOC.equals(mime)
                ? new String[]{mime, MimeTypes.AUDIO_E_AC3}
                : new String[]{mime};
        for (String candidate : candidates) {
            MediaCodec c = null;
            try {
                MediaFormat mediaFormat = MediaFormatUtil.createMediaFormatFromFormat(format);
                mediaFormat.setString(MediaFormat.KEY_MIME, candidate);
                if (format.sampleRate != Format.NO_VALUE) {
                    mediaFormat.setInteger(MediaFormat.KEY_SAMPLE_RATE, format.sampleRate);
                }
                if (format.channelCount != Format.NO_VALUE) {
                    mediaFormat.setInteger(MediaFormat.KEY_CHANNEL_COUNT, format.channelCount);
                }
                c = MediaCodec.createDecoderByType(candidate);
                c.configure(mediaFormat, null, null, 0);
                c.start();
                codec = c;
                codecFormat = format;
                outRate = format.sampleRate;
                outChannels = format.channelCount;
                outEncoding = AudioFormat.ENCODING_PCM_16BIT;
                return true;
            } catch (Throwable t) {
                if (c != null) {
                    try {
                        c.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return false;
    }

    private void releaseCodec() {
        if (codec != null) {
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
        }
        codec = null;
        codecFormat = null;
    }

    private void queueToCodec(AiAudioHub.Item item) {
        MediaCodec c = codec;
        if (c == null) return;
        long deadline = SystemClock.elapsedRealtime() + 500;
        int index = c.dequeueInputBuffer(5_000);
        while (index < 0) {
            drainCodec();
            if (SystemClock.elapsedRealtime() > deadline) return;
            index = c.dequeueInputBuffer(5_000);
        }
        ByteBuffer input = c.getInputBuffer(index);
        if (input == null || item.data.length > input.capacity()) {
            c.queueInputBuffer(index, 0, 0, item.timeUs, 0);
            return;
        }
        input.clear();
        input.put(item.data);
        c.queueInputBuffer(index, 0, item.data.length, item.timeUs, 0);
        drainCodec();
    }

    private void drainCodec() {
        MediaCodec c = codec;
        if (c == null) return;
        for (int guard = 0; guard < 64; guard++) {
            int index = c.dequeueOutputBuffer(bufferInfo, 0);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = c.getOutputFormat();
                if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) outRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) outChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                outEncoding = f.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ? f.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
                continue;
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (index < 0) continue;
            ByteBuffer output = c.getOutputBuffer(index);
            if (output != null && bufferInfo.size > 0 && outRate > 0 && outChannels > 0) {
                byte[] pcm = new byte[bufferInfo.size];
                output.position(bufferInfo.offset);
                output.limit(bufferInfo.offset + bufferInfo.size);
                output.get(pcm);
                onAheadPcm(pcm, bufferInfo.presentationTimeUs);
            }
            c.releaseOutputBuffer(index, false);
        }
    }

    private void onAheadPcm(byte[] pcm, long timeUs) {
        float[] mono = toMono(pcm, outEncoding, outChannels);
        if (mono.length == 0) return;
        if (aheadResampler == null || aheadResampler.sourceRate() != outRate) aheadResampler = new AiResampler(outRate);
        float[] samples = aheadResampler.process(mono, mono.length);
        aheadWorked = true;
        lastAheadWallMs = SystemClock.elapsedRealtime();
        aheadRun.accept(timeUs + aheadResampler.lastFirstOffsetUs, samples);
    }

    // ------------------------------------------------------------------ live path

    private void handlePcm(AiAudioHub.Item item) {
        long now = SystemClock.elapsedRealtime();
        if (liveFirstWallMs == 0) liveFirstWallMs = now;
        boolean aheadAvailable = unsupportedFormat == null && aheadWorked && now - lastAheadWallMs < 20_000L;
        if (aheadAvailable && aheadRun.startUs != C.TIME_UNSET && item.timeUs >= aheadRun.startUs - 500_000L) {
            return; // the ahead path already covers this audio
        }
        if (!aheadWorked && unsupportedFormat == null && now - liveFirstWallMs < 6_000L) {
            return; // give the ahead path a moment to start before falling back
        }
        if (!aheadAvailable && !liveNoticeShown) {
            liveNoticeShown = true;
            status("AI subtitles: live mode for this video; lines appear just after they are spoken", false);
        }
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

    // ------------------------------------------------------------------ speech -> text

    /** A continuous stretch of 16 kHz audio fed to one voice detector. */
    private final class SpeechRun {
        final boolean ahead;
        @Nullable Vad vad;
        long startUs = C.TIME_UNSET;
        long samples;
        final float[] window = new float[VAD_WINDOW];
        int fill;

        SpeechRun(boolean ahead) {
            this.ahead = ahead;
        }

        void accept(long chunkStartUs, float[] chunk) {
            long expected = startUs == C.TIME_UNSET ? C.TIME_UNSET : startUs + samples * 1_000_000L / RATE;
            if (vad == null || expected == C.TIME_UNSET || Math.abs(chunkStartUs - expected) > 300_000L) {
                restart(chunkStartUs);
                if (vad == null) return;
            }
            for (float v : chunk) {
                window[fill++] = v;
                if (fill == VAD_WINDOW) {
                    vad.acceptWaveform(window);
                    fill = 0;
                    while (vad != null && !vad.empty()) {
                        SpeechSegment segment = vad.front();
                        vad.pop();
                        onSegment(this, segment);
                    }
                }
            }
            samples += chunk.length;
        }

        void restart(long newStartUs) {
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
            samples = 0;
            fill = 0;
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
        if (run.ahead && endUs < hub.playheadUs - 500_000L) return; // already passed while we were busy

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
        if (text.equals(lastText) && samples.length < RATE * 2) return; // repeated filler
        lastText = text;

        String language = AiTextUtil.languageName(result.getLang());
        if (!language.isEmpty() && !language.equals(lastLanguage)) {
            lastLanguage = language;
            listener.onAiLanguage(language);
        }
        for (AiCue cue : AiTextUtil.toCues(text, startUs, endUs)) listener.onAiCue(cue);
    }
}
