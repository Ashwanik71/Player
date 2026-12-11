package com.brouken.player.ai;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Downloads Whisper models once into app storage, with progress. One download at a time. */
public final class AiModelDownloader {

    public enum State { NOT_DOWNLOADED, DOWNLOADING, READY, FAILED }

    public interface Listener {
        void onDownloadChanged();
    }

    private static AiModelDownloader instance;

    public static synchronized AiModelDownloader get(Context context) {
        if (instance == null) instance = new AiModelDownloader(context.getApplicationContext());
        return instance;
    }

    private final File root;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private volatile AiModel downloading;
    private volatile long downloadedBytes;
    private volatile boolean cancelRequested;
    private volatile AiModel failedModel;
    private volatile String lastError;
    private long lastNotify;

    private AiModelDownloader(Context appContext) {
        root = new File(appContext.getFilesDir(), "ai-whisper");
    }

    public void addListener(Listener l) { listeners.add(l); }

    public void removeListener(Listener l) { listeners.remove(l); }

    File dir(AiModel m) { return new File(root, m.whisperName); }

    File encoder(AiModel m) { return new File(dir(m), m.encoderFile()); }

    File decoder(AiModel m) { return new File(dir(m), m.decoderFile()); }

    File tokens(AiModel m) { return new File(dir(m), m.tokensFile()); }

    private File marker(AiModel m) { return new File(dir(m), "complete"); }

    public boolean isReady(AiModel m) {
        return marker(m).exists() && encoder(m).length() > 0 && decoder(m).length() > 0 && tokens(m).length() > 0;
    }

    public State state(AiModel m) {
        if (downloading == m) return State.DOWNLOADING;
        if (isReady(m)) return State.READY;
        if (failedModel == m) return State.FAILED;
        return State.NOT_DOWNLOADED;
    }

    public String lastError() { return lastError; }

    public int progressPercent(AiModel m) {
        if (downloading != m) return 0;
        return (int) Math.min(100, downloadedBytes * 100 / Math.max(1, m.totalBytes()));
    }

    public long downloadedBytes() { return downloadedBytes; }

    public boolean isBusy() { return downloading != null; }

    public synchronized void download(final AiModel m) {
        if (downloading != null) return;
        downloading = m;
        downloadedBytes = 0;
        cancelRequested = false;
        failedModel = null;
        lastError = null;
        notifyChanged(true);
        executor.execute(() -> run(m));
    }

    public void cancel() {
        cancelRequested = true;
    }

    /** Deletes every downloaded model except {@code keep} (may be null to delete all). */
    public void deleteAllExcept(AiModel keep) {
        executor.execute(() -> {
            for (AiModel m : AiModel.values()) {
                if (m != keep && m != downloading) deleteRecursively(dir(m));
            }
            notifyChanged(true);
        });
    }

    public long bytesOnDisk() {
        return sizeOf(root);
    }

    private void run(AiModel m) {
        try {
            File d = dir(m);
            if (!d.isDirectory() && !d.mkdirs()) throw new IOException("Cannot create " + d);
            //noinspection ResultOfMethodCallIgnored
            marker(m).delete();
            fetch(m.url(m.encoderFile()), encoder(m), m.encoderBytes);
            fetch(m.url(m.decoderFile()), decoder(m), m.decoderBytes);
            fetch(m.url(m.tokensFile()), tokens(m), m.tokensBytes);
            if (!marker(m).createNewFile() && !marker(m).exists()) throw new IOException("Cannot finish download");
        } catch (Exception e) {
            failedModel = m;
            lastError = cancelRequested ? "Cancelled" : (e.getMessage() != null ? e.getMessage() : e.toString());
        } finally {
            downloading = null;
            notifyChanged(true);
        }
    }

    private void fetch(String url, File target, long expectedBytes) throws IOException {
        if (target.exists() && target.length() == expectedBytes) {
            downloadedBytes += expectedBytes; // already complete from an earlier attempt
            return;
        }
        File part = new File(target.getPath() + ".part");
        Request request = new Request.Builder().url(url).build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("Download failed (HTTP " + response.code() + ")");
            ResponseBody body = response.body();
            try (InputStream in = body.byteStream(); OutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (cancelRequested) throw new IOException("Cancelled");
                    out.write(buf, 0, n);
                    downloadedBytes += n;
                    notifyChanged(false);
                }
            }
        }
        if (target.exists()) //noinspection ResultOfMethodCallIgnored
            target.delete();
        if (!part.renameTo(target)) throw new IOException("Could not save " + target.getName());
    }

    private void notifyChanged(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastNotify < 400) return;
        lastNotify = now;
        main.post(() -> {
            for (Listener l : listeners) l.onDownloadChanged();
        });
    }

    private static void deleteRecursively(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRecursively(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static long sizeOf(File f) {
        if (f.isFile()) return f.length();
        long total = 0;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) total += sizeOf(c);
        return total;
    }
}
