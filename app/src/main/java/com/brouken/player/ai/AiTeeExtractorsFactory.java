package com.brouken.player.ai;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SniffFailure;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.SubtitleParser;

import java.io.EOFException;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Wraps the player's extractors so every compressed audio sample is also copied to the
 * {@link AiAudioHub} as soon as it is downloaded (well before it is played). Video, subtitles and
 * playback are untouched: the original output receives exactly the same bytes and metadata.
 */
final class AiTeeExtractorsFactory implements ExtractorsFactory {

    private final ExtractorsFactory delegate;
    private final AiAudioHub hub;
    private final long session;

    AiTeeExtractorsFactory(ExtractorsFactory delegate, AiAudioHub hub, long session) {
        this.delegate = delegate;
        this.hub = hub;
        this.session = session;
    }

    @SuppressWarnings("deprecation")
    @Override
    public ExtractorsFactory experimentalSetTextTrackTranscodingEnabled(boolean enabled) {
        delegate.experimentalSetTextTrackTranscodingEnabled(enabled);
        return this;
    }

    @Override
    public ExtractorsFactory setSubtitleParserFactory(SubtitleParser.Factory subtitleParserFactory) {
        delegate.setSubtitleParserFactory(subtitleParserFactory);
        return this;
    }

    @Override
    public ExtractorsFactory setParseHagcMetadata(boolean parseHagcMetadata) {
        delegate.setParseHagcMetadata(parseHagcMetadata);
        return this;
    }

    @Override
    public Extractor[] createExtractors() {
        return wrap(delegate.createExtractors());
    }

    @Override
    public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
        return wrap(delegate.createExtractors(uri, responseHeaders));
    }

    private Extractor[] wrap(Extractor[] extractors) {
        Extractor[] wrapped = new Extractor[extractors.length];
        for (int i = 0; i < extractors.length; i++) wrapped[i] = new TeeExtractor(extractors[i]);
        return wrapped;
    }

    private final class TeeExtractor implements Extractor {
        private final Extractor inner;

        TeeExtractor(Extractor inner) {
            this.inner = inner;
        }

        @Override
        public boolean sniff(ExtractorInput input) throws IOException {
            return inner.sniff(input);
        }

        @Override
        public List<SniffFailure> getSniffFailureDetails() {
            return inner.getSniffFailureDetails();
        }

        @Override
        public void init(ExtractorOutput output) {
            inner.init(new TeeExtractorOutput(output));
        }

        @Override
        public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
            return inner.read(input, seekPosition);
        }

        @Override
        public void seek(long position, long timeUs) {
            inner.seek(position, timeUs);
        }

        @Override
        public void release() {
            inner.release();
        }

        @Override
        public Extractor getUnderlyingImplementation() {
            return inner.getUnderlyingImplementation();
        }
    }

    private final class TeeExtractorOutput implements ExtractorOutput {
        private final ExtractorOutput inner;

        TeeExtractorOutput(ExtractorOutput inner) {
            this.inner = inner;
        }

        @Override
        public TrackOutput track(int id, int type) {
            TrackOutput output = inner.track(id, type);
            return type == C.TRACK_TYPE_AUDIO ? new TeeTrackOutput(output, id) : output;
        }

        @Override
        public void endTracks() {
            inner.endTracks();
        }

        @Override
        public void seekMap(SeekMap seekMap) {
            inner.seekMap(seekMap);
        }
    }

    /** Passes everything through and keeps a copy of each finished audio sample. */
    private final class TeeTrackOutput implements TrackOutput {
        private static final int MAX_PENDING = 16 * 1024 * 1024;

        private final TrackOutput inner;
        private final int trackId;
        private final ParsableByteArray wrapper = new ParsableByteArray();
        private byte[] scratch = new byte[16 * 1024];
        /** Bytes received since the end of the last finished sample. */
        private byte[] pending = new byte[64 * 1024];
        private int pendingLength;
        private @Nullable Format format;

        TeeTrackOutput(TrackOutput inner, int trackId) {
            this.inner = inner;
            this.trackId = trackId;
        }

        @Override
        public void durationUs(long durationUs) {
            inner.durationUs(durationUs);
        }

        @Override
        public void format(Format format) {
            this.format = format;
            inner.format(format);
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput, int sampleDataPart)
                throws IOException {
            if (scratch.length < Math.min(length, 256 * 1024)) scratch = new byte[Math.min(length, 256 * 1024)];
            int toRead = Math.min(length, scratch.length);
            int read = input.read(scratch, 0, toRead);
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT;
                throw new EOFException();
            }
            append(scratch, 0, read);
            wrapper.reset(scratch, read);
            inner.sampleData(wrapper, read, sampleDataPart);
            return read;
        }

        @Override
        public void sampleData(ParsableByteArray data, int length, int sampleDataPart) {
            append(data.getData(), data.getPosition(), length);
            inner.sampleData(data, length, sampleDataPart);
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset,
                                   @Nullable CryptoData cryptoData) {
            inner.sampleMetadata(timeUs, flags, size, offset, cryptoData);
            int end = pendingLength - offset;
            int start = end - size;
            Format f = format;
            if (start >= 0 && size > 0 && cryptoData == null && f != null) {
                hub.onSample(session, trackId, f, timeUs, pending, start, size);
            }
            int keep = Math.max(0, Math.min(offset, pendingLength));
            if (keep > 0) System.arraycopy(pending, pendingLength - keep, pending, 0, keep);
            pendingLength = keep;
        }

        private void append(byte[] src, int offset, int length) {
            if (length <= 0) return;
            if (pendingLength + length > MAX_PENDING) {
                pendingLength = 0; // something is off; start over rather than grow without bound
                if (length > MAX_PENDING) return;
            }
            if (pendingLength + length > pending.length) {
                byte[] bigger = new byte[Math.max(pending.length * 2, pendingLength + length)];
                System.arraycopy(pending, 0, bigger, 0, pendingLength);
                pending = bigger;
            }
            System.arraycopy(src, offset, pending, pendingLength, length);
            pendingLength += length;
        }
    }
}
