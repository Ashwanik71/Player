package com.brouken.player.ai;

import android.net.Uri;

import androidx.media3.datasource.DataSource;

import java.io.File;

/** One video to translate in the background, from start to end, into a saved .srt file. */
final class AiJob {
    final long session;
    final Uri uri;
    final DataSource.Factory dataSourceFactory;
    final long durationUs;
    final File srtFile;
    final File progressFile;

    AiJob(long session, Uri uri, DataSource.Factory dataSourceFactory, long durationUs, File base) {
        this.session = session;
        this.uri = uri;
        this.dataSourceFactory = dataSourceFactory;
        this.durationUs = durationUs;
        this.srtFile = AiSrtStore.srt(base);
        this.progressFile = AiSrtStore.progress(base);
    }
}
