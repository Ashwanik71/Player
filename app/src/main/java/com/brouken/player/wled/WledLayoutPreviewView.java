package com.brouken.player.wled;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.Nullable;

import java.util.List;

/**
 * A drawing of the TV with the LED strip around it: the screen, the parts of the picture the LEDs
 * ignore (shaded), and every LED in strip order (first LED ringed). LEDs show their live colors
 * when given, otherwise one color per edge like the "Edges" test pattern.
 */
public class WledLayoutPreviewView extends View {

    private final Paint screenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadePaint = new Paint();
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ledPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF screen = new RectF();
    private final RectF tmp = new RectF();

    private WledSettings settings;
    private float[] crops = new float[4];
    private @Nullable byte[] colors;
    private @Nullable String label;
    private List<WledZoneMapper.Zone> physical;
    private List<WledZoneMapper.Edge> edges;
    private WledSettings layoutFor;

    public WledLayoutPreviewView(Context context) {
        this(context, null);
    }

    public WledLayoutPreviewView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        float d = getResources().getDisplayMetrics().density;
        screenPaint.setColor(0xFF1C2228);
        shadePaint.setColor(0xCC05070A);
        linePaint.setColor(0xFF3DB2FF);
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(1.5f * d);
        linePaint.setPathEffect(new DashPathEffect(new float[]{5 * d, 4 * d}, 0));
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2f * d);
        ringPaint.setColor(Color.WHITE);
        textPaint.setColor(0xFFF1F3F5);
        textPaint.setTextSize(12 * d);
        textPaint.setTextAlign(Paint.Align.CENTER);
    }

    /** Shows the layout and crops of {@code s}; {@code liveCrops} (top, bottom, left, right) override them when not null. */
    public void show(WledSettings s, @Nullable float[] liveCrops, @Nullable byte[] liveColors, @Nullable String centerLabel) {
        settings = s;
        crops = liveCrops != null ? liveCrops : (s.autoLetterbox ? new float[4] : s.manualCrops());
        colors = liveColors;
        label = centerLabel;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        WledSettings s = settings;
        if (s == null) return;
        float d = getResources().getDisplayMetrics().density;
        float led = Math.max(3 * d, Math.min(6 * d, getWidth() / 70f));
        float gap = led * 1.2f;
        float availW = getWidth() - 2 * (led + gap) - getPaddingLeft() - getPaddingRight();
        float availH = getHeight() - 2 * (led + gap) - getPaddingTop() - getPaddingBottom();
        float w = Math.min(availW, availH * 16f / 9f);
        float h = w * 9f / 16f;
        float left = (getWidth() - w) / 2f;
        float top = (getHeight() - h) / 2f;
        screen.set(left, top, left + w, top + h);
        canvas.drawRoundRect(screen, 4 * d, 4 * d, screenPaint);

        // Picture area the LEDs ignore.
        float ct = clamp(crops[0]) * h, cb = clamp(crops[1]) * h, cl = clamp(crops[2]) * w, cr = clamp(crops[3]) * w;
        if (ct > 0) canvas.drawRect(left, top, left + w, top + ct, shadePaint);
        if (cb > 0) canvas.drawRect(left, top + h - cb, left + w, top + h, shadePaint);
        if (cl > 0) canvas.drawRect(left, top + ct, left + cl, top + h - cb, shadePaint);
        if (cr > 0) canvas.drawRect(left + w - cr, top + ct, left + w, top + h - cb, shadePaint);
        if (ct > 0 || cb > 0 || cl > 0 || cr > 0) {
            canvas.drawRect(left + cl, top + ct, left + w - cr, top + h - cb, linePaint);
        }
        if (label != null) canvas.drawText(label, screen.centerX(), screen.centerY() + 4 * d, textPaint);

        // LEDs where they physically are, in strip order.
        if (layoutFor != s) {
            physical = WledZoneMapper.computeLedZones(s, 0f, 0f, 0f, 0f);
            edges = WledZoneMapper.ledEdges(s);
            layoutFor = s;
        }
        int n = Math.min(physical.size(), edges.size());
        byte[] c = colors;
        for (int i = 0; i < n; i++) {
            WledZoneMapper.Zone z = physical.get(i);
            float cx, cy;
            switch (edges.get(i)) {
                case TOP: cx = left + (z.left + z.right) / 2f * w; cy = top - gap - led / 2f; break;
                case BOTTOM: cx = left + (z.left + z.right) / 2f * w; cy = top + h + gap + led / 2f; break;
                case LEFT: cx = left - gap - led / 2f; cy = top + (z.top + z.bottom) / 2f * h; break;
                case RIGHT:
                default: cx = left + w + gap + led / 2f; cy = top + (z.top + z.bottom) / 2f * h; break;
            }
            int color;
            if (c != null && c.length >= (i + 1) * 3) {
                color = Color.rgb(c[i * 3] & 0xFF, c[i * 3 + 1] & 0xFF, c[i * 3 + 2] & 0xFF);
            } else {
                switch (edges.get(i)) {
                    case TOP: color = 0xFFE53935; break;
                    case RIGHT: color = 0xFF43A047; break;
                    case BOTTOM: color = 0xFF1E88E5; break;
                    default: color = 0xFFF5F5F5; break;
                }
            }
            ledPaint.setColor(color);
            tmp.set(cx - led / 2f, cy - led / 2f, cx + led / 2f, cy + led / 2f);
            canvas.drawRoundRect(tmp, led / 4f, led / 4f, ledPaint);
            if (i == 0) canvas.drawCircle(cx, cy, led * 1.1f, ringPaint);
        }
    }

    private static float clamp(float v) {
        return Math.max(0f, Math.min(0.4f, v));
    }
}
