package com.brouken.player.wled;

// Adapted from WLED TV's WledHttpClient (leonida92/wled-tv, CC BY-NC 4.0).

import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Talks to WLED's JSON API. All calls block: run them on a background thread. */
public final class WledHttpClient {

    public static final class DeviceInfo {
        public final String name, version;
        public final int ledCount;
        public final boolean isRgbw;

        DeviceInfo(String name, String version, int ledCount, boolean isRgbw) {
            this.name = name;
            this.version = version;
            this.ledCount = ledCount;
            this.isRgbw = isRgbw;
        }
    }

    /** WLED's on/off and master brightness, remembered so they can be restored after playback. */
    public static final class PowerState {
        final boolean on;
        final int brightness;

        PowerState(boolean on, int brightness) {
            this.on = on;
            this.brightness = brightness;
        }
    }

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build();

    public DeviceInfo fetchInfo(String host) {
        JSONObject json = getJson(host, "/json/info");
        if (json == null) return null;
        JSONObject leds = json.optJSONObject("leds");
        return new DeviceInfo(
                json.optString("name", "WLED"),
                json.optString("ver", ""),
                leds != null ? leds.optInt("count", 0) : 0,
                leds != null && leds.optBoolean("rgbw", false));
    }

    public PowerState fetchPowerState(String host) {
        JSONObject json = getJson(host, "/json/state");
        if (json == null) return null;
        return new PowerState(json.optBoolean("on", false), json.optInt("bri", 128));
    }

    /** Turns WLED on at full master brightness; LED brightness is then controlled by this app. */
    public boolean wake(String host) {
        return postState(host, "{\"on\":true,\"bri\":255}");
    }

    public boolean restore(String host, PowerState state) {
        int bri = Math.max(1, Math.min(255, state.brightness));
        return postState(host, "{\"on\":" + state.on + ",\"bri\":" + bri + "}");
    }

    public boolean turnOff(String host) {
        return postState(host, "{\"on\":false}");
    }

    private boolean postState(String host, String body) {
        if (host == null || host.isEmpty()) return false;
        try {
            Request request = new Request.Builder()
                    .url("http://" + host + "/json/state")
                    .post(RequestBody.create(body, JSON))
                    .build();
            try (Response response = client.newCall(request).execute()) {
                return response.isSuccessful();
            }
        } catch (Exception e) {
            return false;
        }
    }

    private JSONObject getJson(String host, String path) {
        if (host == null || host.isEmpty()) return null;
        try {
            Request request = new Request.Builder().url("http://" + host + path).get().build();
            try (Response response = client.newCall(request).execute()) {
                if (!response.isSuccessful()) return null;
                return new JSONObject(response.body().string());
            }
        } catch (Exception e) {
            return null;
        }
    }
}
