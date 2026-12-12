package com.brouken.player.wled;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;

import androidx.preference.PreferenceManager;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Owns the LED session: starts the video sampler while the player is on screen and the feature
 * is enabled, wakes WLED first, and restores or switches it off afterwards. A short grace period
 * keeps the session alive across quick player restarts so the lights don't blink.
 */
public final class WledController implements SharedPreferences.OnSharedPreferenceChangeListener {

    public enum TestPattern { OFF, EDGES, START_END, WHITE, RED, GREEN, BLUE }

    public interface ResultCallback<T> { void onResult(T value); }

    /** What the LEDs are doing right now, for the live panel. */
    public static final class LiveInfo {
        public final float snapshotsPerSecond;
        public final float sendsPerSecond;
        public final float snapshotMs;
        public final long failedSnapshots;
        public final String detectedShape;
        public final boolean wifiLowLatency;

        LiveInfo(float snapshotsPerSecond, float sendsPerSecond, float snapshotMs, long failedSnapshots,
                 String detectedShape, boolean wifiLowLatency) {
            this.snapshotsPerSecond = snapshotsPerSecond;
            this.sendsPerSecond = sendsPerSecond;
            this.snapshotMs = snapshotMs;
            this.failedSnapshots = failedSnapshots;
            this.detectedShape = detectedShape;
            this.wifiLowLatency = wifiLowLatency;
        }
    }

    private static final String TAG = "WledController";
    private static final long FINISH_GRACE_MS = 2500L;
    private static final long TEST_REFRESH_MS = 500L;

    private static WledController instance;

    public static synchronized WledController get(Context context) {
        if (instance == null) instance = new WledController(context.getApplicationContext());
        return instance;
    }

    private final Context appContext;
    private final SharedPreferences prefs;
    private WifiManager.WifiLock wifiLock;
    private final WledUdpSender sender = new WledUdpSender(message -> Log.w(TAG, message));
    private final WledHttpClient http = new WledHttpClient();
    /** Serializes all WLED HTTP calls (wake, restore, off) and the test pattern. */
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService lookups = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();

    private volatile WledSettings settings;

    private Object attachToken;
    private WledFrameSampler.ViewProvider attachView;
    private WledFrameSampler.PlayingProvider attachPlaying;
    private WledFrameSampler sampler;
    private Object samplerToken;
    private Runnable pendingFinish;
    private ScheduledFuture<?> testTask;
    private volatile TestPattern activeTest = TestPattern.OFF;
    private volatile WledSessionStats lastSession;

    // io-thread only.
    private String sessionHost;
    private WledHttpClient.PowerState savedState;

    private WledController(Context appContext) {
        this.appContext = appContext;
        prefs = PreferenceManager.getDefaultSharedPreferences(appContext);
        settings = WledSettings.fromPrefs(prefs);
        // Store values carried over from older versions, so every screen shows the same thing.
        SharedPreferences.Editor migrate = prefs.edit();
        boolean changed = false;
        if (!prefs.contains(WledSettings.KEY_ASPECT)) {
            migrate.putString(WledSettings.KEY_ASPECT, settings.aspectMode.name());
            changed = true;
        }
        if (!prefs.contains(WledSettings.KEY_SMOOTHING) && prefs.contains(WledSettings.KEY_RESPONSE)) {
            migrate.putInt(WledSettings.KEY_SMOOTHING, settings.smoothingPercent);
            changed = true;
        }
        if (changed) migrate.apply();
        prefs.registerOnSharedPreferenceChangeListener(this);
    }

    public WledSettings settings() { return settings; }

    public WledSessionStats lastSession() { return lastSession; }

    public TestPattern activeTest() { return activeTest; }

    /** Turns syncing on or off (same as the switch in the LED settings). */
    public void setEnabled(boolean on) {
        prefs.edit().putBoolean(WledSettings.KEY_ENABLED, on).apply();
    }

    /** Live numbers while a video drives the LEDs, else null. */
    public LiveInfo liveInfo() {
        WledFrameSampler current;
        synchronized (lock) {
            current = sampler;
        }
        if (current == null) return null;
        WledAmbientEngine engine = current.engine();
        WifiManager.WifiLock w = wifiLock;
        return new LiveInfo(engine.captureRate(), engine.sendRate(), current.averageSnapshotMs(),
                current.snapshotFailures(), engine.detectedLabel(), w != null && w.isHeld());
    }

    /** The running engine (zones, crops and current colors for the on-video overlay), else null. */
    public WledAmbientEngine liveEngine() {
        synchronized (lock) {
            return sampler != null ? sampler.engine() : null;
        }
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (key == null || key.startsWith("wled_")) {
            settings = WledSettings.fromPrefs(prefs);
            reconcile();
        }
    }

    /** Called by the player when its video view is on screen. */
    public void attach(Object token, WledFrameSampler.ViewProvider view, WledFrameSampler.PlayingProvider playing) {
        stopTest(false);
        synchronized (lock) {
            attachToken = token;
            attachView = view;
            attachPlaying = playing;
            samplerToken = null; // force a fresh sampler for this attachment
        }
        reconcile();
    }

    /** Called by the player when it leaves the screen. */
    public void detach(Object token) {
        synchronized (lock) {
            if (attachToken != token) return;
            attachToken = null;
            attachView = null;
            attachPlaying = null;
        }
        reconcile();
    }

    private void reconcile() {
        synchronized (lock) {
            WledSettings s = settings;
            boolean shouldRun = attachToken != null && s.enabled && s.isConfigured();
            if (shouldRun) {
                if (sampler != null && samplerToken == attachToken) {
                    setWifiLowLatency(s.lowLatencyWifi);
                    return;
                }
                cancelPendingFinishLocked();
                if (sampler != null) lastSession = sampler.stop();
                beginSession(s.cleanIp());
                sampler = new WledFrameSampler(new WledAmbientEngine(sender), () -> settings, attachView, attachPlaying);
                samplerToken = attachToken;
                sampler.start();
                setWifiLowLatency(s.lowLatencyWifi);
            } else if (sampler != null) {
                lastSession = sampler.stop();
                sampler = null;
                samplerToken = null;
                setWifiLowLatency(false);
                scheduleFinishLocked(false);
            }
        }
    }

    /**
     * Keeps Wi-Fi out of power-saving while LEDs run: without this, Android may hold packets
     * back for tens of milliseconds, which makes the lights lag behind the picture.
     */
    private void setWifiLowLatency(boolean on) {
        try {
            if (on) {
                if (wifiLock == null) {
                    WifiManager wifi = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
                    if (wifi == null) return;
                    int mode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wifi.createWifiLock(mode, "JustPlayerLED:ambient");
                    wifiLock.setReferenceCounted(false);
                }
                if (!wifiLock.isHeld()) wifiLock.acquire();
            } else if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception e) {
            Log.w(TAG, "Wi-Fi low-latency mode unavailable", e);
        }
    }

    private void beginSession(final String host) {
        io.execute(() -> {
            if (host.equals(sessionHost)) return;
            if (sessionHost != null) finishOnIo(true);
            sessionHost = host;
            savedState = http.fetchPowerState(host);
            http.wake(host);
        });
    }

    private void cancelPendingFinishLocked() {
        if (pendingFinish != null) {
            main.removeCallbacks(pendingFinish);
            pendingFinish = null;
        }
    }

    private void scheduleFinishLocked(final boolean forceRestore) {
        cancelPendingFinishLocked();
        pendingFinish = () -> {
            synchronized (lock) {
                pendingFinish = null;
                if (sampler != null || testTask != null) return;
            }
            io.execute(() -> finishOnIo(forceRestore));
        };
        main.postDelayed(pendingFinish, FINISH_GRACE_MS);
    }

    private void finishOnIo(boolean forceRestore) {
        String host = sessionHost;
        if (host == null) return;
        WledSettings s = settings.withIp(host);
        if (!forceRestore && s.afterPlayback == WledSettings.AfterPlayback.TURN_OFF) {
            WledAmbientEngine engine = new WledAmbientEngine(sender);
            for (int i = 0; i < 3; i++) engine.sendBlack(s);
            http.turnOff(host);
        } else if (savedState != null) {
            http.restore(host, savedState);
        }
        sessionHost = null;
        savedState = null;
    }

    // ------------------------------------------------------------------ settings-page helpers

    /** Looks up the WLED device; the callback runs on the main thread (null if unreachable). */
    public void fetchDeviceInfo(final String host, final ResultCallback<WledHttpClient.DeviceInfo> callback) {
        lookups.execute(() -> {
            final WledHttpClient.DeviceInfo info = http.fetchInfo(host);
            main.post(() -> callback.onResult(info));
        });
    }

    /** Shows a fixed pattern on the strip until OFF or {@link #stopTest}; used to check the layout. */
    public void runTest(final TestPattern pattern) {
        if (pattern == TestPattern.OFF) {
            stopTest(true);
            return;
        }
        final String host;
        synchronized (lock) {
            if (sampler != null) return; // a video is driving the LEDs
            cancelPendingFinishLocked();
            if (testTask != null) testTask.cancel(false);
            host = settings.cleanIp();
            if (host.isEmpty()) return;
            activeTest = pattern;
            beginSession(host);
            final WledAmbientEngine engine = new WledAmbientEngine(sender);
            testTask = io.scheduleWithFixedDelay(() -> {
                WledSettings s = settings;
                int leds = s.totalLeds();
                if (leds > 0) engine.sendRgb(s, testFrame(s, pattern), leds);
            }, 0, TEST_REFRESH_MS, TimeUnit.MILLISECONDS);
        }
    }

    public void stopTest(boolean finish) {
        synchronized (lock) {
            if (testTask == null) return;
            testTask.cancel(false);
            testTask = null;
            activeTest = TestPattern.OFF;
            if (finish) {
                io.execute(() -> new WledAmbientEngine(sender).sendBlack(settings));
                if (sampler == null) scheduleFinishLocked(true);
            }
        }
    }

    private static byte[] testFrame(WledSettings s, TestPattern pattern) {
        int leds = s.totalLeds();
        byte[] rgb = new byte[leds * 3];
        int level = s.brightnessPercent * 255 / 100;
        switch (pattern) {
            case WHITE: for (int i = 0; i < leds; i++) set(rgb, i, level, level, level); break;
            case RED: for (int i = 0; i < leds; i++) set(rgb, i, level, 0, 0); break;
            case GREEN: for (int i = 0; i < leds; i++) set(rgb, i, 0, level, 0); break;
            case BLUE: for (int i = 0; i < leds; i++) set(rgb, i, 0, 0, level); break;
            case START_END: {
                int marker = Math.max(1, leds / 10);
                for (int i = 0; i < leds; i++) {
                    if (i < marker) set(rgb, i, 0, level, 0);
                    else if (i >= leds - marker) set(rgb, i, level, 0, 0);
                    else set(rgb, i, level / 12, level / 12, level / 12);
                }
                break;
            }
            case EDGES: {
                List<WledZoneMapper.Edge> edges = WledZoneMapper.ledEdges(s);
                for (int i = 0; i < Math.min(leds, edges.size()); i++) {
                    switch (edges.get(i)) {
                        case TOP: set(rgb, i, level, 0, 0); break;
                        case RIGHT: set(rgb, i, 0, level, 0); break;
                        case BOTTOM: set(rgb, i, 0, 0, level); break;
                        case LEFT: set(rgb, i, level, level, level); break;
                    }
                }
                break;
            }
            case OFF:
            default:
                break;
        }
        return rgb;
    }

    private static void set(byte[] rgb, int i, int r, int g, int b) {
        rgb[i * 3] = (byte) r;
        rgb[i * 3 + 1] = (byte) g;
        rgb[i * 3 + 2] = (byte) b;
    }
}
