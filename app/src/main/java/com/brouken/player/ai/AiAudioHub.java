package com.brouken.player.ai;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.exoplayer.audio.TeeAudioProcessor;

import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Collects audio for the AI worker from two places:
 * <ul>
 *   <li>"ahead": compressed audio samples copied from the demuxer as the player downloads them,
 *       typically up to ~50 s before they are heard (see {@link AiTeeExtractorsFactory});</li>
 *   <li>"live": decoded PCM just before it is played (fallback for streams the ahead path can't read).</li>
 * </ul>
 * Producer callbacks never block; the worker drains {@link #queue}.
 */
final class AiAudioHub {

    static final int KIND_SAMPLE = 1;
    static final int KIND_PCM = 2;

    /** Upper bound on queued items (about several minutes of audio frames); extra items are dropped. */
    private static final int MAX_QUEUE = 40_000;

    static final class Item {
        int kind;
        long session;
        long timeUs;
        byte[] data;
        // KIND_SAMPLE
        int trackId;
        Format format;
        // KIND_PCM
        int sampleRate;
        int channels;
        int encoding;
    }

    final LinkedBlockingQueue<Item> queue = new LinkedBlockingQueue<>();
    private final AtomicInteger dropped = new AtomicInteger();

    volatile boolean enabled;
    volatile long session;
    /** Current playback position in microseconds (updated by the main thread). */
    volatile long playheadUs;
    /** Format of the audio track being played (updated by the main thread). */
    volatile @Nullable Format selectedAudio;

    long newSession() {
        session = session + 1;
        queue.clear();
        return session;
    }

    // ------------------------------------------------------------------ ahead (loader thread)

    void onSample(long sampleSession, int trackId, Format format, long timeUs, byte[] src, int offset, int size) {
        if (!enabled || sampleSession != session || size <= 0) return;
        if (queue.size() > MAX_QUEUE) {
            dropped.incrementAndGet();
            return;
        }
        Item item = new Item();
        item.kind = KIND_SAMPLE;
        item.session = sampleSession;
        item.trackId = trackId;
        item.format = format;
        item.timeUs = timeUs;
        item.data = new byte[size];
        System.arraycopy(src, offset, item.data, 0, size);
        queue.offer(item);
    }

    // ------------------------------------------------------------------ live (playback thread)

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
                if (!enabled || queue.size() > MAX_QUEUE) return;
                Item item = new Item();
                item.kind = KIND_PCM;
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
