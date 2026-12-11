package com.brouken.player.ai;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceUtil;
import androidx.media3.datasource.DataSpec;
import androidx.media3.exoplayer.source.BundledExtractorsAdapter;
import androidx.media3.extractor.DiscardingTrackOutput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;

import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;

/**
 * Reads a video file on its own (separately from the player) and hands out its compressed audio
 * samples. It can jump to any time the file's index allows. Single thread (the AI worker).
 */
final class AiAudioReader {

    static final int STEP_CONTINUE = 0;
    static final int STEP_END = 1;

    static final class Sample {
        final int trackId;
        final Format format;
        final long timeUs;
        final byte[] data;

        Sample(int trackId, Format format, long timeUs, byte[] data) {
            this.trackId = trackId;
            this.format = format;
            this.timeUs = timeUs;
            this.data = data;
        }
    }

    private final Uri uri;
    private final DataSource.Factory factory;
    private final BundledExtractorsAdapter adapter;
    private final PositionHolder positionHolder = new PositionHolder();
    private final HashMap<Integer, Collector> audioTracks = new HashMap<>();
    private final DiscardingTrackOutput discard = new DiscardingTrackOutput();
    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private final Output output = new Output();

    private @Nullable DataSource dataSource;
    private @Nullable SeekMap seekMap;
    private boolean pendingSeek;
    private long pendingSeekTimeUs;
    private boolean ended;
    private boolean released;

    AiAudioReader(Uri uri, DataSource.Factory factory, ExtractorsFactory extractorsFactory) {
        this.uri = uri;
        this.factory = factory;
        this.adapter = new BundledExtractorsAdapter(extractorsFactory);
    }

    /** Reads a little of the file. New audio samples can then be taken with {@link #pollSample()}. */
    int step() throws IOException {
        if (released || ended) return STEP_END;
        if (dataSource == null) open(positionHolder.position);
        int result;
        try {
            result = adapter.read(positionHolder);
        } catch (IOException | RuntimeException e) {
            close(true);
            throw e;
        }
        if (result == Extractor.RESULT_SEEK) {
            close(false); // reopen at positionHolder.position on the next step
        } else if (result == Extractor.RESULT_END_OF_INPUT) {
            close(true);
            ended = true;
            return STEP_END;
        }
        return STEP_CONTINUE;
    }

    @Nullable
    Sample pollSample() {
        return samples.poll();
    }

    boolean canSeek() {
        return seekMap != null && seekMap.isSeekable();
    }

    /** Continues reading from about {@code timeUs} (from the nearest index point before it). */
    boolean seekTo(long timeUs) {
        SeekMap map = seekMap;
        if (map == null || !map.isSeekable() || released) return false;
        long position = map.getSeekPoints(Math.max(0, timeUs)).first.position;
        close(false);
        positionHolder.position = position;
        pendingSeek = true;
        pendingSeekTimeUs = Math.max(0, timeUs);
        ended = false;
        samples.clear();
        for (Collector c : audioTracks.values()) c.reset();
        return true;
    }

    /** Drops the network connection (it is reopened at the same place by the next {@link #step()}). */
    void suspend() {
        if (dataSource != null) close(true);
    }

    void release() {
        if (released) return;
        released = true;
        close(false);
        samples.clear();
        try {
            adapter.release();
        } catch (Throwable ignored) {
        }
    }

    private void open(long position) throws IOException {
        DataSource source = factory.createDataSource();
        DataSpec spec = new DataSpec.Builder().setUri(uri).setPosition(position).build();
        try {
            long length = source.open(spec);
            if (length != C.LENGTH_UNSET) length += position;
            adapter.init(source, uri, source.getResponseHeaders(), position, length, output);
            if (pendingSeek) {
                adapter.seek(position, pendingSeekTimeUs);
                pendingSeek = false;
            }
            dataSource = source;
        } catch (IOException | RuntimeException e) {
            DataSourceUtil.closeQuietly(source);
            throw e;
        }
    }

    private void close(boolean keepPosition) {
        if (keepPosition && dataSource != null) {
            long current = adapter.getCurrentInputPosition();
            if (current != C.INDEX_UNSET) positionHolder.position = current;
        }
        DataSourceUtil.closeQuietly(dataSource);
        dataSource = null;
    }

    private final class Output implements ExtractorOutput {
        @Override
        public TrackOutput track(int id, int type) {
            if (type != C.TRACK_TYPE_AUDIO) return discard;
            Collector c = audioTracks.get(id);
            if (c == null) {
                c = new Collector(id);
                audioTracks.put(id, c);
            }
            return c;
        }

        @Override
        public void endTracks() {
        }

        @Override
        public void seekMap(SeekMap map) {
            seekMap = map;
        }
    }

    /** Keeps each finished audio sample of one track. */
    private final class Collector implements TrackOutput {
        private static final int MAX_PENDING = 16 * 1024 * 1024;

        private final int trackId;
        private byte[] scratch = new byte[16 * 1024];
        /** Bytes received since the end of the last finished sample. */
        private byte[] pending = new byte[64 * 1024];
        private int pendingLength;
        private @Nullable Format format;

        Collector(int trackId) {
            this.trackId = trackId;
        }

        void reset() {
            pendingLength = 0;
        }

        @Override
        public void format(Format format) {
            this.format = format;
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput, int sampleDataPart)
                throws IOException {
            int want = Math.min(length, 256 * 1024);
            if (scratch.length < want) scratch = new byte[want];
            int read = input.read(scratch, 0, want);
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT;
                throw new EOFException();
            }
            append(scratch, 0, read);
            return read;
        }

        @Override
        public void sampleData(ParsableByteArray data, int length, int sampleDataPart) {
            append(data.getData(), data.getPosition(), length);
            data.skipBytes(length);
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset, @Nullable CryptoData cryptoData) {
            int end = pendingLength - offset;
            int start = end - size;
            Format f = format;
            if (start >= 0 && size > 0 && cryptoData == null && f != null && samples.size() < 4096) {
                byte[] copy = new byte[size];
                System.arraycopy(pending, start, copy, 0, size);
                samples.add(new Sample(trackId, f, timeUs, copy));
            }
            int keep = Math.max(0, Math.min(offset, pendingLength));
            if (keep > 0) System.arraycopy(pending, pendingLength - keep, pending, 0, keep);
            pendingLength = keep;
        }

        private void append(byte[] src, int offset, int length) {
            if (length <= 0) return;
            if (pendingLength + length > MAX_PENDING) {
                pendingLength = 0;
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
