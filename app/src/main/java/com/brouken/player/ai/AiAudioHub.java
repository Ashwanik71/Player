package com.brouken.player.ai;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.exoplayer.audio.TeeAudioProcessor;

import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Shared state between the player screen (main thread), the playback thread and the AI worker.
 * <ul>
 *   <li>Background mode: the worker reads the video file itself and translates all of it
 *       (see {@link AiJob}); nothing here is needed except the player's position.</li>
 *   <li>Live mode (fallback): decoded audio just before it is played, copied by {@link #createTap()}.</li>
 * </ul>
 */
final class AiAudioHub {

    static final int MODE_PENDING = 0;
    static final int MODE_BACKGROUND = 1;
    static final int MODE_LIVE = 2;

    /** Upper bound on queued live audio chunks; extra chunks are dropped. */
    private static final int MAX_QUEUE = 4_000;

    static final class Item {
        long session;
        long timeUs;
        byte[] data;
        int sampleRate;
        int channels;
        int encoding;
    }

    final LinkedBlockingQueue<Item> queue = new LinkedBlockingQueue<>();

    volatile boolean enabled;
    volatile long session;
    /** How this video is handled; see MODE_*. */
    volatile int mode = MODE_PENDING;
    /** The background job for the current video, or null. */
    volatile @Nullable AiJob job;
    /** Set by the worker: whether live audio should be queued. */
    volatile boolean liveWanted;

    /** Current playback position in microseconds (updated by the main thread). */
    volatile long playheadUs;
    volatile boolean playing;
    /** When the user last jumped in the video (elapsedRealtime ms). */
    volatile long lastSeekWallMs;
    /** True while the player is short of buffered video; the background reader then pauses. */
    volatile boolean playerNeedsBandwidth;
    /** Format of the audio track being played (updated by the main thread). */
    volatile @Nullable Format selectedAudio;

    long newSession() {
        session = session + 1;
        job = null;
        mode = MODE_PENDING;
        queue.clear();
        return session;
    }

    /** Audio processor placed first in the player's audio chain; sees decoded PCM before speed changes. */
    TeeAudioProcessor createTap() {
        return new TeeAudioProcessor(new TeeAudioProcessor.AudioBufferSink() {
            private int rate;
            private int channels;
            private int encoding;
            private long baseUs;
            private long frames;

            @Override
            public void flush(int sampleRateHz, int channelCount, int pcmEncoding) {
                rate = sampleRateHz;
                channels = channelCount;
                encoding = pcmEncoding;
                baseUs = playheadUs;
                frames = 0;
            }

            @Override
            public void handleBuffer(ByteBuffer buffer) {
                int bytesPerSample = encoding == C.ENCODING_PCM_FLOAT ? 4 : (encoding == C.ENCODING_PCM_16BIT ? 2 : 0);
                if (rate <= 0 || channels <= 0 || bytesPerSample == 0) return;
                int bytes = buffer.remaining();
                int frameCount = bytes / (bytesPerSample * channels);
                long timeUs = baseUs + frames * 1_000_000L / rate;
                frames += frameCount;
                if (!enabled || !liveWanted || queue.size() > MAX_QUEUE) return;
                Item item = new Item();
                item.session = session;
                item.timeUs = timeUs;
                item.sampleRate = rate;
                item.channels = channels;
                item.encoding = encoding;
                item.data = new byte[bytes];
                buffer.duplicate().get(item.data);
                queue.offer(item);
            }
        });
    }
}
