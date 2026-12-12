package com.brouken.player.wled;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.view.View;

import androidx.annotation.Nullable;

import java.util.List;

/**
 * Draws, on top of the playing video, the box each LED reads its color from (filled with the
 * LED's current color) and shades the parts of the picture that are ignored. It sits above the
 * video surface, so the LED snapshots never see it.
 */
public class WledZoneOverlayView extends View {

    public interface VideoViewProvider {
        @Nullable View get();
    }

    private static final long REFRESH_MS = 50L;

    private final WledController controller;
    private final VideoViewProvider videoView;
    private final Paint fill = new Paint();
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shade = new Paint();
    private final Paint cropLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] videoLoc = new int[2];
    private final int[] selfLoc = new int[2];
    private final Runnable refresh = this::invalidate;

    public WledZoneOverlayView(Context context, WledController controller, VideoViewProvider videoView) {
        super(context);
        this.controller = controller;
        this.videoView = videoView;
        float d = getResources().getDisplayMetrics().density;
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(Math.max(1f, 0.75f * d));
        outline.setColor(0x99FFFFFF);
        shade.setColor(0x99000000);
        cropLine.setStyle(Paint.Style.STROKE);
        cropLine.setStrokeWidth(2f * d);
        cropLine.setColor(0xFF3DB2FF);
        cropLine.setPathEffect(new DashPathEffect(new float[]{8 * d, 6 * d}, 0));
        setWillNotDraw(false);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(refresh);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        postDelayed(refresh, REFRESH_MS);
        WledAmbientEngine engine = controller.liveEngine();
        View video = videoView.get();
        if (engine == null || video == null || video.getWidth() == 0) return;
        List<WledZoneMapper.Zone> zones = engine.zones();
        float[] crops = engine.crops();
        byte[] colors = engine.previewColors();
        if (zones == null) return;

        video.getLocationInWindow(videoLoc);
        getLocationInWindow(selfLoc);
        float vx = videoLoc[0] - selfLoc[0];
        float vy = videoLoc[1] - selfLoc[1];
        float vw = video.getWidth();
        float vh = video.getHeight();

        // Ignored picture area.
        float ct = crops[0] * vh, cb = crops[1] * vh, cl = crops[2] * vw, cr = crops[3] * vw;
        if (ct > 0) canvas.drawRect(vx, vy, vx + vw, vy + ct, shade);
        if (cb > 0) canvas.drawRect(vx, vy + vh - cb, vx + vw, vy + vh, shade);
        if (cl > 0) canvas.drawRect(vx, vy + ct, vx + cl, vy + vh - cb, shade);
        if (cr > 0) canvas.drawRect(vx + vw - cr, vy + ct, vx + vw, vy + vh - cb, shade);
        if (ct > 0 || cb > 0 || cl > 0 || cr > 0) {
            canvas.drawRect(vx + cl, vy + ct, vx + vw - cr, vy + vh - cb, cropLine);
        }

        // One box per LED, filled with what the LED shows now.
        for (int i = 0; i < zones.size(); i++) {
            WledZoneMapper.Zone z = zones.get(i);
            float l = vx + z.left * vw, t = vy + z.top * vh, r = vx + z.right * vw, b = vy + z.bottom * vh;
            if (colors != null && colors.length >= (i + 1) * 3) {
                fill.setColor(Color.argb(200, colors[i * 3] & 0xFF, colors[i * 3 + 1] & 0xFF, colors[i * 3 + 2] & 0xFF));
                canvas.drawRect(l, t, r, b, fill);
            }
            canvas.drawRect(l, t, r, b, outline);
        }
    }
}
