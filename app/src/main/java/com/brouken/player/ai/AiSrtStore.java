package com.brouken.player.ai;

import android.content.Context;
import android.net.Uri;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Where saved AI subtitles live: app storage, folder "AI subtitles", one ".en.srt" per video plus a
 * small ".progress" file that records which parts are already done.
 */
public final class AiSrtStore {

    private static final String DIR = "AI subtitles";
    static final String SRT_SUFFIX = ".en.srt";
    static final String PROGRESS_SUFFIX = ".progress";

    /** One thread for all saved-subtitle file work, so reads and writes never overlap. */
    static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AiSrtStore");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private AiSrtStore() {
    }

    public static File dir(Context context) {
        File base = context.getApplicationContext().getExternalFilesDir(null);
        if (base == null) base = context.getApplicationContext().getFilesDir();
        return new File(base, DIR);
    }

    /** A stable id for a video: its file name (or path) plus its length, and the title when the name says little. */
    static String key(Uri uri, @Nullable String title, long durationUs) {
        String segment = uri.getLastPathSegment();
        String ident;
        if (segment != null && segment.contains(".") && segment.length() >= 5) {
            ident = segment.toLowerCase(Locale.ROOT);
        } else {
            ident = (title == null ? "" : title.trim().toLowerCase(Locale.ROOT)) + "|" + uri.getPath() + "?" + uri.getQuery();
        }
        return sha1(ident + "|" + (durationUs / 1_000_000L)).substring(0, 12);
    }

    /** Base path (without suffix) for a video's files; reuses an existing one with the same id. */
    static File base(Context context, String key, @Nullable String displayName) {
        File dir = dir(context);
        String tag = "." + key;
        File[] existing = dir.listFiles();
        if (existing != null) {
            for (File f : existing) {
                String n = f.getName();
                if (n.endsWith(tag + SRT_SUFFIX)) return new File(dir, n.substring(0, n.length() - SRT_SUFFIX.length()));
                if (n.endsWith(tag + PROGRESS_SUFFIX)) return new File(dir, n.substring(0, n.length() - PROGRESS_SUFFIX.length()));
            }
        }
        return new File(dir, safeName(displayName) + tag);
    }

    static File srt(File base) {
        return new File(base.getPath() + SRT_SUFFIX);
    }

    static File progress(File base) {
        return new File(base.getPath() + PROGRESS_SUFFIX);
    }

    static String safeName(@Nullable String name) {
        if (name == null) name = "";
        String n = name;
        int dot = n.lastIndexOf('.');
        if (dot > 0 && n.length() - dot <= 5) n = n.substring(0, dot); // drop a file extension
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (Character.isLetterOrDigit(c) || c == ' ' || c == '-' || c == '_') sb.append(c);
            else if (c == '.' || c == ',' || c == ':') sb.append(' ');
        }
        String s = sb.toString().replaceAll("\\s+", " ").trim();
        if (s.length() > 80) s = s.substring(0, 80).trim();
        return s.isEmpty() ? "Video" : s;
    }

    static void writeAtomic(File target, String content) throws IOException {
        File dir = target.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
        File tmp = new File(target.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            if (!tmp.renameTo(target)) throw new IOException("Cannot save " + target);
        }
    }

    static @Nullable String read(File file) {
        if (!file.isFile()) return null;
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 4 << 20));
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** [number of saved subtitle files, bytes used]. */
    public static long[] stats(Context context) {
        File[] files = dir(context).listFiles();
        long count = 0, bytes = 0;
        if (files != null) {
            for (File f : files) {
                if (f.getName().endsWith(SRT_SUFFIX)) count++;
                bytes += f.length();
            }
        }
        return new long[]{count, bytes};
    }

    public static void deleteAll(Context context) {
        File[] files = dir(context).listFiles();
        if (files == null) return;
        for (File f : files) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static String sha1(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.format(Locale.US, "%040x", s.hashCode() & 0xffffffffL);
        }
    }
}
