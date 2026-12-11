package com.brouken.player.library;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.brouken.player.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Folders, or the videos of a folder (as a list or a grid). */
final class LibraryAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    interface Callbacks {
        void onFolderClick(MediaLibrary.Folder folder);

        void onVideoClick(MediaLibrary.Video video);

        void onVideoMenu(MediaLibrary.Video video, View anchor);
    }

    private static final int TYPE_FOLDER = 0;
    private static final int TYPE_VIDEO = 1;
    private static final int TYPE_VIDEO_GRID = 2;

    private final Callbacks callbacks;
    private final ThumbnailLoader thumbs;
    private final List<Object> items = new ArrayList<>();
    private boolean grid;
    private boolean showFolderNames;

    LibraryAdapter(Callbacks callbacks, ThumbnailLoader thumbs) {
        this.callbacks = callbacks;
        this.thumbs = thumbs;
        setHasStableIds(true);
    }

    @SuppressWarnings("NotifyDataSetChanged")
    void setItems(List<?> newItems, boolean grid, boolean showFolderNames) {
        items.clear();
        items.addAll(newItems);
        this.grid = grid;
        this.showFolderNames = showFolderNames;
        notifyDataSetChanged();
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    @Override
    public long getItemId(int position) {
        Object o = items.get(position);
        if (o instanceof MediaLibrary.Video) return ((MediaLibrary.Video) o).id;
        return -1L - Math.abs((long) ((MediaLibrary.Folder) o).id.hashCode());
    }

    @Override
    public int getItemViewType(int position) {
        if (items.get(position) instanceof MediaLibrary.Folder) return TYPE_FOLDER;
        return grid ? TYPE_VIDEO_GRID : TYPE_VIDEO;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater inflater = LayoutInflater.from(parent.getContext());
        if (viewType == TYPE_FOLDER) {
            return new FolderHolder(inflater.inflate(R.layout.item_lib_folder, parent, false));
        }
        int layout = viewType == TYPE_VIDEO_GRID ? R.layout.item_lib_video_grid : R.layout.item_lib_video;
        return new VideoHolder(inflater.inflate(layout, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        Object o = items.get(position);
        if (holder instanceof FolderHolder) ((FolderHolder) holder).bind((MediaLibrary.Folder) o);
        else ((VideoHolder) holder).bind((MediaLibrary.Video) o);
    }

    private final class FolderHolder extends RecyclerView.ViewHolder {
        final TextView name;
        final TextView info;
        final TextView newBadge;
        final ImageView icon;

        FolderHolder(View v) {
            super(v);
            name = v.findViewById(R.id.folder_name);
            info = v.findViewById(R.id.folder_info);
            newBadge = v.findViewById(R.id.folder_new);
            icon = v.findViewById(R.id.folder_icon);
        }

        void bind(MediaLibrary.Folder f) {
            boolean all = MediaLibrary.ALL_VIDEOS_ID.equals(f.id);
            icon.setImageResource(all ? R.drawable.ic_lib_video_library_24 : R.drawable.ic_lib_folder_24);
            name.setText(f.name);
            int n = f.videos.size();
            info.setText(MediaLibrary.join(n + (n == 1 ? " video" : " videos"), MediaLibrary.size(f.totalSize)));
            if (f.newCount > 0) {
                newBadge.setVisibility(View.VISIBLE);
                newBadge.setText(String.format(Locale.US, "%d NEW", f.newCount));
            } else {
                newBadge.setVisibility(View.GONE);
            }
            itemView.setOnClickListener(v -> callbacks.onFolderClick(f));
        }
    }

    private final class VideoHolder extends RecyclerView.ViewHolder {
        final View thumbBox;
        final ImageView thumb;
        final TextView duration;
        final TextView newBadge;
        final ImageView watched;
        final View progress;
        final View progressFill;
        final View progressRest;
        final TextView title;
        final TextView info;
        final View more;

        VideoHolder(View v) {
            super(v);
            thumbBox = v.findViewById(R.id.video_thumb_box);
            thumbBox.setClipToOutline(true); // round the thumbnail corners
            thumb = v.findViewById(R.id.video_thumb);
            duration = v.findViewById(R.id.video_duration);
            newBadge = v.findViewById(R.id.video_new);
            watched = v.findViewById(R.id.video_watched);
            progress = v.findViewById(R.id.video_progress);
            progressFill = v.findViewById(R.id.video_progress_fill);
            progressRest = v.findViewById(R.id.video_progress_rest);
            title = v.findViewById(R.id.video_title);
            info = v.findViewById(R.id.video_info);
            more = v.findViewById(R.id.video_more);
        }

        void bind(MediaLibrary.Video video) {
            long now = System.currentTimeMillis() / 1000;
            title.setText(video.name);
            info.setText(MediaLibrary.join(
                    MediaLibrary.resolution(video.width, video.height),
                    MediaLibrary.size(video.size),
                    showFolderNames ? video.folderName : null));
            String d = MediaLibrary.duration(video.durationMs);
            duration.setText(d);
            duration.setVisibility(d.isEmpty() ? View.GONE : View.VISIBLE);
            newBadge.setVisibility(video.isNew(now) ? View.VISIBLE : View.GONE);
            watched.setVisibility(video.isWatched() ? View.VISIBLE : View.GONE);
            float p = video.progress();
            if (p > 0f && !video.isWatched()) {
                progress.setVisibility(View.VISIBLE);
                ((LinearLayout.LayoutParams) progressFill.getLayoutParams()).weight = p;
                ((LinearLayout.LayoutParams) progressRest.getLayoutParams()).weight = 1f - p;
                progressFill.requestLayout();
            } else {
                progress.setVisibility(View.GONE);
            }
            thumb.setAlpha(video.isWatched() ? 0.6f : 1f);
            thumbs.load(video, thumb);
            itemView.setOnClickListener(v -> callbacks.onVideoClick(video));
            itemView.setOnLongClickListener(v -> {
                callbacks.onVideoMenu(video, more);
                return true;
            });
            more.setOnClickListener(v -> callbacks.onVideoMenu(video, more));
        }
    }
}
