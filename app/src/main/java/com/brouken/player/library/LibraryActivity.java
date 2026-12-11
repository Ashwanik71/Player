package com.brouken.player.library;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.text.format.DateFormat;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SearchView;
import androidx.coordinatorlayout.widget.CoordinatorLayout;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.preference.PreferenceManager;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import com.brouken.player.PlayerActivity;
import com.brouken.player.R;
import com.brouken.player.SettingsActivity;
import com.brouken.player.ai.AiSettingsActivity;
import com.brouken.player.style.SubtitleStyleActivity;
import com.brouken.player.wled.WledSettingsActivity;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Home screen: the videos on this phone, by folder, with thumbnails, length, resume progress and
 * NEW tags. Tap a video to play it; back returns here. Sort, search, list/grid view.
 */
public class LibraryActivity extends AppCompatActivity implements LibraryAdapter.Callbacks {

    private static final int REQUEST_PERMISSION = 41;
    private static final String KEY_GRID = "libGrid";
    private static final String KEY_VIDEO_SORT = "libVideoSort";
    private static final String KEY_FOLDER_SORT = "libFolderSort";
    private static final String KEY_PERMISSION_ASKED = "libPermissionAsked";
    private static final String STATE_FOLDER = "folder";
    private static final String STATE_QUERY = "query";

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private MaterialToolbar toolbar;
    private RecyclerView list;
    private GridLayoutManager layoutManager;
    private SwipeRefreshLayout refresh;
    private View empty;
    private TextView emptyText;
    private MaterialButton emptyButton;
    private ExtendedFloatingActionButton resume;
    private ThumbnailLoader thumbs;
    private LibraryAdapter adapter;

    private List<MediaLibrary.Video> videos = new ArrayList<>();
    private List<MediaLibrary.Folder> folders = new ArrayList<>();
    private @Nullable String openFolderId;
    private String query = "";
    private boolean loadedOnce;
    private boolean loading;
    private boolean askedThisSession;
    private @Nullable Parcelable folderListState;

    private @Nullable MenuItem searchItem;
    private @Nullable MenuItem viewItem;

    private ActivityResultLauncher<IntentSenderRequest> deleteLauncher;
    private ActivityResultLauncher<String[]> openDocument;

    private final OnBackPressedCallback back = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            goUp();
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_library);
        prefs = PreferenceManager.getDefaultSharedPreferences(this);

        toolbar = findViewById(R.id.lib_toolbar);
        list = findViewById(R.id.lib_list);
        refresh = findViewById(R.id.lib_refresh);
        empty = findViewById(R.id.lib_empty);
        emptyText = findViewById(R.id.lib_empty_text);
        emptyButton = findViewById(R.id.lib_empty_button);
        resume = findViewById(R.id.lib_resume);

        setSupportActionBar(toolbar);
        toolbar.setNavigationOnClickListener(v -> goUp());

        thumbs = new ThumbnailLoader(this);
        adapter = new LibraryAdapter(this, thumbs);
        layoutManager = new GridLayoutManager(this, 1);
        list.setLayoutManager(layoutManager);
        list.setAdapter(adapter);
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                if (dy > 6) resume.shrink();
                else if (dy < -6) resume.extend();
            }
        });

        refresh.setColorSchemeColors(getResources().getColor(R.color.lib_accent));
        refresh.setProgressBackgroundColorSchemeColor(getResources().getColor(R.color.lib_surface_high));
        refresh.setOnRefreshListener(this::reload);
        resume.setOnClickListener(v -> openPlayer(null));
        getOnBackPressedDispatcher().addCallback(this, back);

        deleteLauncher = registerForActivityResult(new ActivityResultContracts.StartIntentSenderForResult(), result -> {
            if (result.getResultCode() == RESULT_OK) reload();
        });
        openDocument = registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
            if (uri == null) return;
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
            }
            openPlayer(uri);
        });

        View column = findViewById(R.id.lib_column);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.lib_root), (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            column.setPadding(bars.left, bars.top, bars.right, 0);
            list.setPadding(list.getPaddingLeft(), list.getPaddingTop(), list.getPaddingRight(), bars.bottom + dp(96));
            CoordinatorLayout.LayoutParams lp = (CoordinatorLayout.LayoutParams) resume.getLayoutParams();
            lp.bottomMargin = bars.bottom + dp(16);
            lp.rightMargin = bars.right + dp(16);
            resume.setLayoutParams(lp);
            return insets;
        });

        if (savedInstanceState != null) {
            openFolderId = savedInstanceState.getString(STATE_FOLDER);
            query = savedInstanceState.getString(STATE_QUERY, "");
        }
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateResumeButton();
        if (hasPermission()) {
            reload(); // also picks up new resume positions after watching
        } else {
            showPermissionNeeded();
            if (!askedThisSession && !prefs.getBoolean(KEY_PERMISSION_ASKED, false)) {
                askedThisSession = true;
                requestPermissions(new String[]{permissionName()}, REQUEST_PERMISSION);
            }
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_FOLDER, openFolderId);
        outState.putString(STATE_QUERY, query);
    }

    @Override
    protected void onDestroy() {
        thumbs.shutdown();
        io.shutdownNow();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ permission

    private String permissionName() {
        if (Build.VERSION.SDK_INT >= 33 && getApplicationInfo().targetSdkVersion >= 33) {
            return Manifest.permission.READ_MEDIA_VIDEO;
        }
        return Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasPermission() {
        if (checkSelfPermission(permissionName()) == PackageManager.PERMISSION_GRANTED) return true;
        // Android 14+: "Allow limited access" to selected videos.
        return Build.VERSION.SDK_INT >= 34
                && checkSelfPermission("android.permission.READ_MEDIA_VISUAL_USER_SELECTED") == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_PERMISSION) return;
        prefs.edit().putBoolean(KEY_PERMISSION_ASKED, true).apply();
        if (hasPermission()) reload();
        else showPermissionNeeded();
    }

    private void showPermissionNeeded() {
        refresh.setRefreshing(false);
        adapter.setItems(Collections.emptyList(), false, false);
        empty.setVisibility(View.VISIBLE);
        emptyText.setText("Allow access to your videos to see them here.\nYou can still play videos from other apps without this.");
        boolean blocked = prefs.getBoolean(KEY_PERMISSION_ASKED, false) && !shouldShowRequestPermissionRationale(permissionName());
        emptyButton.setText(blocked ? "Open app settings" : "Allow access");
        emptyButton.setOnClickListener(v -> {
            if (blocked) {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null)));
            } else {
                requestPermissions(new String[]{permissionName()}, REQUEST_PERMISSION);
            }
        });
        toolbar.setTitle("Videos");
        toolbar.setSubtitle(null);
    }

    // ------------------------------------------------------------------ data

    private void reload() {
        if (!hasPermission()) {
            showPermissionNeeded();
            return;
        }
        if (loading) return;
        loading = true;
        if (!loadedOnce) refresh.setRefreshing(true);
        final Context app = getApplicationContext();
        io.execute(() -> {
            List<MediaLibrary.Video> v = MediaLibrary.scan(app);
            MediaLibrary.applyHistory(v, MediaLibrary.loadHistory(app));
            List<MediaLibrary.Folder> f = MediaLibrary.group(v);
            main.post(() -> {
                if (isDestroyed()) return;
                loading = false;
                loadedOnce = true;
                refresh.setRefreshing(false);
                videos = v;
                folders = f;
                render();
            });
        });
    }

    private void render() {
        boolean searching = !query.isEmpty();
        MediaLibrary.Folder open = null;
        if (openFolderId != null) {
            open = MediaLibrary.ALL_VIDEOS_ID.equals(openFolderId) ? MediaLibrary.allVideos(videos) : MediaLibrary.find(folders, openFolderId);
            if (open == null && loadedOnce) openFolderId = null; // folder is gone
        }
        List<Object> items = new ArrayList<>();
        boolean showingVideos;
        if (searching) {
            String q = query.toLowerCase(Locale.ROOT);
            List<MediaLibrary.Video> hits = new ArrayList<>();
            for (MediaLibrary.Video v : videos) {
                if (v.name.toLowerCase(Locale.ROOT).contains(q) || v.folderName.toLowerCase(Locale.ROOT).contains(q)) hits.add(v);
            }
            MediaLibrary.sortVideos(hits, prefs.getInt(KEY_VIDEO_SORT, 0));
            items.addAll(hits);
            showingVideos = true;
            toolbar.setTitle("Search");
            toolbar.setSubtitle(hits.size() + (hits.size() == 1 ? " video" : " videos"));
        } else if (open != null) {
            List<MediaLibrary.Video> vs = new ArrayList<>(open.videos);
            MediaLibrary.sortVideos(vs, prefs.getInt(KEY_VIDEO_SORT, 0));
            items.addAll(vs);
            showingVideos = true;
            toolbar.setTitle(open.name);
            toolbar.setSubtitle(MediaLibrary.join(vs.size() + (vs.size() == 1 ? " video" : " videos"), MediaLibrary.size(open.totalSize)));
        } else {
            showingVideos = false;
            List<MediaLibrary.Folder> fs = new ArrayList<>(folders);
            MediaLibrary.sortFolders(fs, prefs.getInt(KEY_FOLDER_SORT, 0));
            if (!videos.isEmpty()) items.add(MediaLibrary.allVideos(videos));
            items.addAll(fs);
            toolbar.setTitle("Folders");
            toolbar.setSubtitle(videos.isEmpty() ? null : videos.size() + (videos.size() == 1 ? " video" : " videos"));
        }

        boolean grid = showingVideos && prefs.getBoolean(KEY_GRID, false);
        layoutManager.setSpanCount(grid ? Math.max(2, getResources().getConfiguration().screenWidthDp / 180) : 1);
        adapter.setItems(items, grid, searching || MediaLibrary.ALL_VIDEOS_ID.equals(openFolderId));

        if (openFolderId != null && !searching) {
            toolbar.setNavigationIcon(R.drawable.ic_lib_arrow_back_24);
            toolbar.setNavigationContentDescription("Back");
        } else {
            toolbar.setNavigationIcon((android.graphics.drawable.Drawable) null);
        }
        back.setEnabled(openFolderId != null || searching);
        if (viewItem != null) {
            viewItem.setVisible(showingVideos);
            viewItem.setIcon(grid ? R.drawable.ic_lib_list_24 : R.drawable.ic_lib_grid_24);
            viewItem.setTitle(grid ? "List view" : "Grid view");
        }

        if (loadedOnce && items.isEmpty() && hasPermission()) {
            empty.setVisibility(View.VISIBLE);
            emptyText.setText(searching ? "No videos match “" + query + "”" : "No videos found on this phone yet.");
            emptyButton.setText("Refresh");
            emptyButton.setOnClickListener(v -> reload());
        } else if (hasPermission()) {
            empty.setVisibility(View.GONE);
        }
    }

    private void goUp() {
        if (searchItem != null && searchItem.isActionViewExpanded()) {
            searchItem.collapseActionView();
            return;
        }
        if (!query.isEmpty()) {
            query = "";
            render();
            return;
        }
        if (openFolderId != null) {
            openFolderId = null;
            render();
            if (folderListState != null) layoutManager.onRestoreInstanceState(folderListState);
        }
    }

    private void updateResumeButton() {
        String last = prefs.getString("mediaUri", null);
        boolean local = last != null && (last.startsWith("content://") || last.startsWith("file://"));
        resume.setVisibility(local ? View.VISIBLE : View.GONE);
    }

    // ------------------------------------------------------------------ list callbacks

    @Override
    public void onFolderClick(MediaLibrary.Folder folder) {
        folderListState = layoutManager.onSaveInstanceState();
        openFolderId = folder.id;
        render();
        list.scrollToPosition(0);
    }

    @Override
    public void onVideoClick(MediaLibrary.Video video) {
        openPlayer(video.uri);
    }

    @Override
    public void onVideoMenu(MediaLibrary.Video video, View anchor) {
        PopupMenu popup = new PopupMenu(this, anchor);
        popup.getMenuInflater().inflate(R.menu.library_video_menu, popup.getMenu());
        popup.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.video_play) {
                openPlayer(video.uri);
            } else if (id == R.id.video_share) {
                share(video);
            } else if (id == R.id.video_properties) {
                properties(video);
            } else if (id == R.id.video_delete) {
                delete(video);
            }
            return true;
        });
        popup.show();
    }

    private void openPlayer(@Nullable Uri uri) {
        Intent intent = new Intent(this, PlayerActivity.class);
        if (uri != null) {
            intent.setAction(Intent.ACTION_VIEW);
            intent.setData(uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        startActivity(intent);
    }

    private void share(MediaLibrary.Video video) {
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType(video.mime.isEmpty() ? "video/*" : video.mime)
                .putExtra(Intent.EXTRA_STREAM, video.uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(send, "Share video"));
    }

    private void properties(MediaLibrary.Video video) {
        StringBuilder sb = new StringBuilder();
        line(sb, "Folder", video.path.isEmpty() ? video.folderName : String.valueOf(new java.io.File(video.path).getParent()));
        line(sb, "Size", MediaLibrary.size(video.size));
        line(sb, "Resolution", video.width > 0 ? video.width + " × " + video.height : "");
        line(sb, "Length", MediaLibrary.duration(video.durationMs));
        if (video.dateAddedSec > 0) {
            Date added = new Date(video.dateAddedSec * 1000);
            line(sb, "Added", DateFormat.getMediumDateFormat(this).format(added) + " " + DateFormat.getTimeFormat(this).format(added));
        }
        line(sb, "Type", video.mime);
        if (video.positionMs > 0) line(sb, "Watched up to", MediaLibrary.duration(video.positionMs));
        new MaterialAlertDialogBuilder(this)
                .setTitle(video.name)
                .setMessage(sb.toString().trim())
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private static void line(StringBuilder sb, String label, String value) {
        if (value == null || value.isEmpty()) return;
        sb.append(label).append(": ").append(value).append('\n');
    }

    private void delete(MediaLibrary.Video video) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                PendingIntent pi = MediaStore.createDeleteRequest(getContentResolver(), Collections.singletonList(video.uri));
                deleteLauncher.launch(new IntentSenderRequest.Builder(pi.getIntentSender()).build());
            } catch (Exception e) {
                Toast.makeText(this, "Can't delete this video", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("Delete video?")
                .setMessage(video.name)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Delete", (d, w) -> io.execute(() -> {
                    boolean ok;
                    try {
                        ok = getContentResolver().delete(video.uri, null, null) > 0;
                    } catch (Exception e) {
                        ok = false;
                    }
                    final boolean deleted = ok;
                    main.post(() -> {
                        if (deleted) reload();
                        else Toast.makeText(this, "Can't delete this video", Toast.LENGTH_SHORT).show();
                    });
                }))
                .show();
    }

    // ------------------------------------------------------------------ menu

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.library_menu, menu);
        searchItem = menu.findItem(R.id.lib_search);
        viewItem = menu.findItem(R.id.lib_view);
        SearchView searchView = (SearchView) searchItem.getActionView();
        if (searchView != null) {
            searchView.setQueryHint("Search videos");
            searchView.setMaxWidth(Integer.MAX_VALUE);
            searchView.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
                @Override
                public boolean onQueryTextSubmit(String text) {
                    searchView.clearFocus();
                    return true;
                }

                @Override
                public boolean onQueryTextChange(String text) {
                    query = text == null ? "" : text.trim();
                    render();
                    return true;
                }
            });
        }
        searchItem.setOnActionExpandListener(new MenuItem.OnActionExpandListener() {
            @Override
            public boolean onMenuItemActionExpand(@NonNull MenuItem item) {
                back.setEnabled(true);
                return true;
            }

            @Override
            public boolean onMenuItemActionCollapse(@NonNull MenuItem item) {
                query = "";
                render();
                return true;
            }
        });
        if (!query.isEmpty() && searchView != null) {
            String q = query;
            searchItem.expandActionView();
            searchView.setQuery(q, false);
        }
        render();
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.lib_sort) {
            showSortDialog();
        } else if (id == R.id.lib_view) {
            prefs.edit().putBoolean(KEY_GRID, !prefs.getBoolean(KEY_GRID, false)).apply();
            render();
        } else if (id == R.id.lib_refresh) {
            refresh.setRefreshing(true);
            reload();
        } else if (id == R.id.lib_open_url) {
            showOpenUrlDialog();
        } else if (id == R.id.lib_open_file) {
            openDocument.launch(new String[]{"video/*"});
        } else if (id == R.id.lib_subtitle_style) {
            startActivity(new Intent(this, SubtitleStyleActivity.class));
        } else if (id == R.id.lib_ai) {
            startActivity(new Intent(this, AiSettingsActivity.class));
        } else if (id == R.id.lib_led) {
            startActivity(new Intent(this, WledSettingsActivity.class));
        } else if (id == R.id.lib_settings) {
            startActivity(new Intent(this, SettingsActivity.class));
        } else {
            return super.onOptionsItemSelected(item);
        }
        return true;
    }

    private void showSortDialog() {
        boolean videosShown = !query.isEmpty() || openFolderId != null;
        String key = videosShown ? KEY_VIDEO_SORT : KEY_FOLDER_SORT;
        String[] labels = videosShown ? MediaLibrary.VIDEO_SORT_LABELS : MediaLibrary.FOLDER_SORT_LABELS;
        new MaterialAlertDialogBuilder(this)
                .setTitle(videosShown ? "Sort videos" : "Sort folders")
                .setSingleChoiceItems(labels, prefs.getInt(key, 0), (d, which) -> {
                    prefs.edit().putInt(key, which).apply();
                    d.dismiss();
                    render();
                })
                .show();
    }

    private void showOpenUrlDialog() {
        EditText input = new EditText(this);
        input.setHint("https://…");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(input, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new MaterialAlertDialogBuilder(this)
                .setTitle("Open network stream")
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Play", (d, w) -> {
                    String text = input.getText().toString().trim();
                    Uri uri = Uri.parse(text);
                    if (uri.getScheme() == null) {
                        Toast.makeText(this, "Enter a full link, starting with http:// or https://", Toast.LENGTH_LONG).show();
                        return;
                    }
                    openPlayer(uri);
                })
                .show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
