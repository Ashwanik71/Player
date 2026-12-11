package com.brouken.player.library;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/** A frame that is always 16:9 (height follows width), for video thumbnails. */
public class Aspect169FrameLayout extends FrameLayout {

    public Aspect169FrameLayout(Context context) {
        super(context);
    }

    public Aspect169FrameLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = width * 9 / 16;
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }
}
