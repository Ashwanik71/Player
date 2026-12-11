package com.brouken.player.library;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.LruCache;
import android.util.Size;
import android.widget.ImageView;

import com.brouken.player.R;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Loads video thumbnails from the system's media index, in the background, with a memory cache. */
final class ThumbnailLoader {

    private final ContentResolver resolver;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final Set<Long> failed = Collections.synchronizedSet(new HashSet<>());
    private final LruCache<Long, Bitmap> cache;

    ThumbnailLoader(Context context) {
        resolver = context.getApplicationContext().getContentResolver();
        int kb = (int) Math.min(Integer.MAX_VALUE, Runtime.getRuntime().maxMemory() / 1024 / 8);
        cache = new LruCache<Long, Bitmap>(kb) {
            @Override
            protected int sizeOf(Long key, Bitmap value) {
                return Math.max(1, value.getByteCount() / 1024);
            }
        };
    }

    void load(MediaLibrary.Video video, ImageView view) {
        view.setTag(video.id);
        Bitmap cached = cache.get(video.id);
        if (cached != null) {
            show(view, cached);
            return;
        }
        if (failed.contains(video.id)) {
            showPlaceholder(view);
            return;
        }
        view.setImageDrawable(null);
        pool.execute(() -> {
            Bitmap bitmap = null;
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    bitmap = resolver.loadThumbnail(video.uri, new Size(384, 216), null);
                } else {
                    //noinspection deprecation
                    bitmap = MediaStore.Video.Thumbnails.getThumbnail(resolver, video.id,
                            MediaStore.Video.Thumbnails.MINI_KIND, null);
                }
            } catch (Throwable ignored) {
            }
            final Bitmap result = bitmap;
            main.post(() -> {
                if (result != null) cache.put(video.id, result);
                else failed.add(video.id);
                Object tag = view.getTag();
                if (tag instanceof Long && (Long) tag == video.id) {
                    if (result != null) show(view, result);
                    else showPlaceholder(view);
                }
            });
        });
    }

    private static void show(ImageView view, Bitmap bitmap) {
        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        view.setImageBitmap(bitmap);
    }

    private static void showPlaceholder(ImageView view) {
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setImageResource(R.drawable.ic_lib_movie_24);
    }

    void shutdown() {
        pool.shutdownNow();
    }
}
