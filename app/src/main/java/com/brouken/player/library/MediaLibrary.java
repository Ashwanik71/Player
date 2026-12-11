package com.brouken.player.library;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.ObjectInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Reads the phone's videos (MediaStore) and the player's resume positions. Background thread. */
final class MediaLibrary {

    static final String ALL_VIDEOS_ID = "__all__";
    static final long NEW_FOR_SECONDS = 7L * 24 * 3600;

    static final class Video {
        final long id;
        final Uri uri;
        final String name;
        final long durationMs;
        final long size;
        final long dateAddedSec;
        final int width;
        final int height;
        final String mime;
        final String folderId;
        final String folderName;
        final String path;
        /** Saved resume position, or -1 if never played in this app. */
        long positionMs = -1;

        Video(long id, Uri uri, String name, long durationMs, long size, long dateAddedSec, int width, int height,
              String mime, String folderId, String folderName, String path) {
            this.id = id;
            this.uri = uri;
            this.name = name;
            this.durationMs = durationMs;
            this.size = size;
            this.dateAddedSec = dateAddedSec;
            this.width = width;
            this.height = height;
            this.mime = mime;
            this.folderId = folderId;
            this.folderName = folderName;
            this.path = path;
        }

        boolean isNew(long nowSec) {
            return positionMs < 0 && nowSec - dateAddedSec < NEW_FOR_SECONDS;
        }

        /** 0..1 for partly watched, 1 for finished, 0 for not started. */
        float progress() {
            if (positionMs <= 0 || durationMs <= 0) return 0f;
            if (isWatched()) return 1f;
            return Math.min(1f, positionMs / (float) durationMs);
        }

        boolean isWatched() {
            return durationMs > 0 && positionMs > 0 && positionMs >= durationMs - Math.max(10_000L, durationMs / 30);
        }
    }

    static final class Folder {
        final String id;
        final String name;
        final String path;
        final List<Video> videos = new ArrayList<>();
        long totalSize;
        long latestAddedSec;
        int newCount;

        Folder(String id, String name, String path) {
            this.id = id;
            this.name = name;
            this.path = path;
        }
    }

    private MediaLibrary() {
    }

    static List<Video> scan(Context context) {
        ContentResolver cr = context.getContentResolver();
        Uri collection = Build.VERSION.SDK_INT >= 29
                ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                : MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        String[] projection = {
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.VideoColumns.DURATION,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DATE_ADDED,
                MediaStore.Video.Media.WIDTH,
                MediaStore.Video.Media.HEIGHT,
                MediaStore.Video.Media.MIME_TYPE,
                MediaStore.Video.VideoColumns.BUCKET_ID,
                MediaStore.Video.VideoColumns.BUCKET_DISPLAY_NAME,
                MediaStore.Video.Media.DATA,
        };
        List<Video> out = new ArrayList<>();
        try (Cursor c = cr.query(collection, projection, null, null, null)) {
            if (c == null) return out;
            int iId = c.getColumnIndex(projection[0]);
            int iName = c.getColumnIndex(projection[1]);
            int iDur = c.getColumnIndex(projection[2]);
            int iSize = c.getColumnIndex(projection[3]);
            int iAdded = c.getColumnIndex(projection[4]);
            int iW = c.getColumnIndex(projection[5]);
            int iH = c.getColumnIndex(projection[6]);
            int iMime = c.getColumnIndex(projection[7]);
            int iBucket = c.getColumnIndex(projection[8]);
            int iBucketName = c.getColumnIndex(projection[9]);
            int iData = c.getColumnIndex(projection[10]);
            while (c.moveToNext()) {
                long id = c.getLong(iId);
                String path = str(c, iData);
                String name = str(c, iName);
                if (name.isEmpty()) name = path.isEmpty() ? "Video " + id : new File(path).getName();
                String folderId = str(c, iBucket);
                String folderName = str(c, iBucketName);
                if (folderId.isEmpty()) folderId = path.isEmpty() ? "?" : String.valueOf(new File(path).getParent());
                if (folderName.isEmpty()) folderName = path.isEmpty() ? "Videos" : new File(path).getParentFile() != null
                        ? new File(path).getParentFile().getName() : "Videos";
                out.add(new Video(id, ContentUris.withAppendedId(collection, id), name,
                        lng(c, iDur), lng(c, iSize), lng(c, iAdded), (int) lng(c, iW), (int) lng(c, iH),
                        str(c, iMime), folderId, folderName, path));
            }
        } catch (Throwable ignored) {
            // No permission yet, or MediaStore unavailable.
        }
        return out;
    }

    static void applyHistory(List<Video> videos, Map<String, Long> history) {
        for (Video v : videos) {
            Long pos = history.get(v.uri.toString());
            v.positionMs = pos == null ? -1 : Math.max(0, pos);
        }
    }

    /** The player's saved resume positions (file "positions", written by Prefs). */
    @SuppressWarnings("rawtypes")
    static Map<String, Long> loadHistory(Context context) {
        Map<String, Long> out = new HashMap<>();
        try (ObjectInputStream in = new ObjectInputStream(context.openFileInput("positions"))) {
            Object o = in.readObject();
            if (o instanceof Map) {
                for (Object e : ((Map) o).entrySet()) {
                    Map.Entry entry = (Map.Entry) e;
                    if (entry.getKey() instanceof String && entry.getValue() instanceof Number) {
                        out.put((String) entry.getKey(), ((Number) entry.getValue()).longValue());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static List<Folder> group(List<Video> videos) {
        long now = System.currentTimeMillis() / 1000;
        LinkedHashMap<String, Folder> map = new LinkedHashMap<>();
        for (Video v : videos) {
            Folder f = map.get(v.folderId);
            if (f == null) {
                String parent = v.path.isEmpty() ? "" : String.valueOf(new File(v.path).getParent());
                f = new Folder(v.folderId, v.folderName, parent);
                map.put(v.folderId, f);
            }
            f.videos.add(v);
            f.totalSize += v.size;
            f.latestAddedSec = Math.max(f.latestAddedSec, v.dateAddedSec);
            if (v.isNew(now)) f.newCount++;
        }
        return new ArrayList<>(map.values());
    }

    static Folder allVideos(List<Video> videos) {
        long now = System.currentTimeMillis() / 1000;
        Folder all = new Folder(ALL_VIDEOS_ID, "All videos", "");
        for (Video v : videos) {
            all.videos.add(v);
            all.totalSize += v.size;
            all.latestAddedSec = Math.max(all.latestAddedSec, v.dateAddedSec);
            if (v.isNew(now)) all.newCount++;
        }
        return all;
    }

    // ------------------------------------------------------------------ sorting

    static final String[] VIDEO_SORT_LABELS = {"Name (A–Z)", "Name (Z–A)", "Newest first", "Oldest first",
            "Largest first", "Smallest first", "Longest first", "Shortest first"};
    static final String[] FOLDER_SORT_LABELS = {"Name (A–Z)", "Name (Z–A)", "Most videos", "Recently added"};

    static void sortVideos(List<Video> list, int mode) {
        Comparator<Video> byName = (a, b) -> natural(a.name, b.name);
        Comparator<Video> c;
        switch (mode) {
            case 1: c = byName.reversed(); break;
            case 2: c = (a, b) -> Long.compare(b.dateAddedSec, a.dateAddedSec); break;
            case 3: c = (a, b) -> Long.compare(a.dateAddedSec, b.dateAddedSec); break;
            case 4: c = (a, b) -> Long.compare(b.size, a.size); break;
            case 5: c = (a, b) -> Long.compare(a.size, b.size); break;
            case 6: c = (a, b) -> Long.compare(b.durationMs, a.durationMs); break;
            case 7: c = (a, b) -> Long.compare(a.durationMs, b.durationMs); break;
            default: c = byName; break;
        }
        Collections.sort(list, c);
    }

    static void sortFolders(List<Folder> list, int mode) {
        Comparator<Folder> byName = (a, b) -> natural(a.name, b.name);
        Comparator<Folder> c;
        switch (mode) {
            case 1: c = byName.reversed(); break;
            case 2: c = (a, b) -> Integer.compare(b.videos.size(), a.videos.size()); break;
            case 3: c = (a, b) -> Long.compare(b.latestAddedSec, a.latestAddedSec); break;
            default: c = byName; break;
        }
        Collections.sort(list, c);
    }

    /** Compares names so that "Episode 2" comes before "Episode 10". */
    static int natural(String a, String b) {
        String x = a.toLowerCase(Locale.ROOT);
        String y = b.toLowerCase(Locale.ROOT);
        int i = 0, j = 0;
        while (i < x.length() && j < y.length()) {
            char cx = x.charAt(i);
            char cy = y.charAt(j);
            if (Character.isDigit(cx) && Character.isDigit(cy)) {
                int si = i, sj = j;
                while (si < x.length() && x.charAt(si) == '0') si++;
                while (sj < y.length() && y.charAt(sj) == '0') sj++;
                int ei = si, ej = sj;
                while (ei < x.length() && Character.isDigit(x.charAt(ei))) ei++;
                while (ej < y.length() && Character.isDigit(y.charAt(ej))) ej++;
                int lenX = ei - si, lenY = ej - sj;
                if (lenX != lenY) return lenX - lenY;
                int cmp = x.substring(si, ei).compareTo(y.substring(sj, ej));
                if (cmp != 0) return cmp;
                i = ei;
                j = ej;
            } else {
                if (cx != cy) return cx - cy;
                i++;
                j++;
            }
        }
        return (x.length() - i) - (y.length() - j);
    }

    // ------------------------------------------------------------------ labels

    static String duration(long ms) {
        if (ms <= 0) return "";
        long s = ms / 1000;
        long h = s / 3600, m = (s / 60) % 60, sec = s % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, sec) : String.format(Locale.US, "%d:%02d", m, sec);
    }

    static String size(long bytes) {
        if (bytes <= 0) return "";
        if (bytes >= 1_000_000_000L) return String.format(Locale.US, "%.1f GB", bytes / 1e9);
        if (bytes >= 1_000_000L) return String.format(Locale.US, "%.0f MB", bytes / 1e6);
        return String.format(Locale.US, "%.0f KB", bytes / 1e3);
    }

    static String resolution(int width, int height) {
        int p = Math.min(width, height);
        if (p <= 0) return "";
        if (p >= 2000) return "4K";
        if (p >= 1400) return "1440p";
        if (p >= 1000) return "1080p";
        if (p >= 700) return "720p";
        if (p >= 470) return "480p";
        return p + "p";
    }

    static String join(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isEmpty()) continue;
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append(p);
        }
        return sb.toString();
    }

    private static String str(Cursor c, int index) {
        if (index < 0) return "";
        String s = c.getString(index);
        return s == null ? "" : s;
    }

    private static long lng(Cursor c, int index) {
        if (index < 0 || c.isNull(index)) return 0;
        try {
            return c.getLong(index);
        } catch (Throwable t) {
            return 0;
        }
    }

    static @Nullable Folder find(List<Folder> folders, @Nullable String id) {
        if (id == null) return null;
        for (Folder f : folders) if (f.id.equals(id)) return f;
        return null;
    }
}
