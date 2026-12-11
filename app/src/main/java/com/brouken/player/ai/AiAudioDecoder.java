package com.brouken.player.ai;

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
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.decoder.SimpleDecoderOutputBuffer;
import androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder;
import androidx.media3.decoder.ffmpeg.FfmpegLibrary;

import java.nio.ByteBuffer;

/**
 * Turns compressed audio samples into PCM. Uses the phone's decoders first and the player's bundled
 * FFmpeg (DTS, TrueHD, AC-3, ...) when the phone has none for the format.
 */
abstract class AiAudioDecoder {

    private static final String TAG = "AiAudioDecoder";

    interface PcmSink {
        /** {@code encoding} is {@link AudioFormat#ENCODING_PCM_16BIT} or {@link AudioFormat#ENCODING_PCM_FLOAT}. */
        void onPcm(byte[] pcm, long timeUs, int sampleRate, int channels, int encoding);
    }

    abstract void decode(byte[] data, long timeUs, PcmSink sink) throws Exception;

    abstract void flush();

    abstract void release();

    abstract String name();

    /** True for the phone's own decoder, false for FFmpeg. */
    abstract boolean isPhoneDecoder();

    /** Returns a decoder for the format, or null if neither the phone nor FFmpeg can decode it. */
    static @Nullable AiAudioDecoder create(Format format, boolean allowPhoneDecoder) {
        String mime = format.sampleMimeType;
        if (mime == null || MimeTypes.AUDIO_RAW.equals(mime)) return null;
        if (allowPhoneDecoder) {
            AiAudioDecoder d = Phone.create(format);
            if (d != null) return d;
        }
        try {
            if (FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsFormat(mime)) {
                return new Ffmpeg(format);
            }
        } catch (Throwable t) {
            Log.w(TAG, "FFmpeg decoder unavailable for " + mime, t);
        }
        return null;
    }

    // ------------------------------------------------------------------ phone (MediaCodec)

    private static final class Phone extends AiAudioDecoder {
        private final MediaCodec codec;
        private final String codecName;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private int rate;
        private int channels;
        private int encoding = AudioFormat.ENCODING_PCM_16BIT;

        private Phone(MediaCodec codec, Format format) {
            this.codec = codec;
            this.codecName = codec.getName();
            this.rate = format.sampleRate;
            this.channels = format.channelCount;
        }

        static @Nullable Phone create(Format format) {
            String mime = format.sampleMimeType;
            String[] candidates = MimeTypes.AUDIO_E_AC3_JOC.equals(mime)
                    ? new String[]{mime, MimeTypes.AUDIO_E_AC3}
                    : new String[]{mime};
            for (String candidate : candidates) {
                MediaCodec c = null;
                try {
                    MediaFormat mediaFormat = MediaFormatUtil.createMediaFormatFromFormat(format);
                    mediaFormat.setString(MediaFormat.KEY_MIME, candidate);
                    if (format.sampleRate != Format.NO_VALUE) mediaFormat.setInteger(MediaFormat.KEY_SAMPLE_RATE, format.sampleRate);
                    if (format.channelCount != Format.NO_VALUE) mediaFormat.setInteger(MediaFormat.KEY_CHANNEL_COUNT, format.channelCount);
                    c = MediaCodec.createDecoderByType(candidate);
                    c.configure(mediaFormat, null, null, 0);
                    c.start();
                    return new Phone(c, format);
                } catch (Throwable t) {
                    if (c != null) {
                        try {
                            c.release();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            return null;
        }

        @Override
        void decode(byte[] data, long timeUs, PcmSink sink) {
            long deadline = SystemClock.elapsedRealtime() + 500;
            int index = codec.dequeueInputBuffer(5_000);
            while (index < 0) {
                drain(sink);
                if (SystemClock.elapsedRealtime() > deadline) return;
                index = codec.dequeueInputBuffer(5_000);
            }
            ByteBuffer input = codec.getInputBuffer(index);
            if (input == null || data.length > input.capacity()) {
                codec.queueInputBuffer(index, 0, 0, timeUs, 0);
                return;
            }
            input.clear();
            input.put(data);
            codec.queueInputBuffer(index, 0, data.length, timeUs, 0);
            drain(sink);
        }

        private void drain(PcmSink sink) {
            for (int guard = 0; guard < 64; guard++) {
                int index = codec.dequeueOutputBuffer(info, 0);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = codec.getOutputFormat();
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    encoding = f.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ? f.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
                    continue;
                }
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return;
                if (index < 0) continue;
                ByteBuffer output = codec.getOutputBuffer(index);
                if (output != null && info.size > 0 && rate > 0 && channels > 0) {
                    byte[] pcm = new byte[info.size];
                    output.position(info.offset);
                    output.limit(info.offset + info.size);
                    output.get(pcm);
                    sink.onPcm(pcm, info.presentationTimeUs, rate, channels, encoding);
                }
                codec.releaseOutputBuffer(index, false);
            }
        }

        @Override
        void flush() {
            try {
                codec.flush();
            } catch (Throwable ignored) {
            }
        }

        @Override
        void release() {
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
        }

        @Override
        String name() {
            return codecName;
        }

        @Override
        boolean isPhoneDecoder() {
            return true;
        }
    }

    // ------------------------------------------------------------------ FFmpeg

    private static final class Ffmpeg extends AiAudioDecoder {
        private final FfmpegAudioDecoder decoder;

        Ffmpeg(Format format) throws Exception {
            int inputSize = format.maxInputSize != Format.NO_VALUE ? format.maxInputSize : 960 * 6;
            decoder = new FfmpegAudioDecoder(format, 16, 16, inputSize, false);
        }

        @Override
        void decode(byte[] data, long timeUs, PcmSink sink) throws Exception {
            long deadline = SystemClock.elapsedRealtime() + 1000;
            DecoderInputBuffer input = decoder.dequeueInputBuffer();
            while (input == null) {
                drain(sink);
                if (SystemClock.elapsedRealtime() > deadline) return;
                Thread.sleep(2);
                input = decoder.dequeueInputBuffer();
            }
            input.ensureSpaceForWrite(data.length);
            ByteBuffer buffer = input.data;
            if (buffer == null) return;
            buffer.put(data);
            input.timeUs = timeUs;
            input.flip();
            decoder.queueInputBuffer(input);
            drain(sink);
        }

        private void drain(PcmSink sink) throws Exception {
            SimpleDecoderOutputBuffer out;
            while ((out = decoder.dequeueOutputBuffer()) != null) {
                try {
                    ByteBuffer data = out.data;
                    if (!out.isEndOfStream() && !out.shouldBeSkipped && data != null && data.remaining() > 0) {
                        byte[] pcm = new byte[data.remaining()];
                        data.get(pcm);
                        int enc = decoder.getEncoding() == C.ENCODING_PCM_FLOAT
                                ? AudioFormat.ENCODING_PCM_FLOAT : AudioFormat.ENCODING_PCM_16BIT;
                        sink.onPcm(pcm, out.timeUs, decoder.getSampleRate(), decoder.getChannelCount(), enc);
                    }
                } finally {
                    out.release();
                }
            }
        }

        @Override
        void flush() {
            try {
                decoder.flush();
            } catch (Throwable ignored) {
            }
        }

        @Override
        void release() {
            try {
                decoder.release();
            } catch (Throwable ignored) {
            }
        }

        @Override
        String name() {
            return decoder.getName();
        }

        @Override
        boolean isPhoneDecoder() {
            return false;
        }
    }
}
