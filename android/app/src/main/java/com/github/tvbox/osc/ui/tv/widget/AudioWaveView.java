package com.github.tvbox.osc.ui.tv.widget;


import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.util.MotionHelper;

import java.util.Random;

public class AudioWaveView extends View {
    private static final long TICK_INTERVAL_MS = 200L;
    private static final float[] STATIC_RATIOS = {0.45f, 0.80f, 0.55f, 0.90f, 0.65f};

    private Paint paint;
    private RectF rectF1;
    private RectF rectF2;
    private RectF rectF3;
    private RectF rectF4;
    private RectF rectF5;
    private int viewWidth;
    private int viewHeight;
    /** 每个条的宽度 */
    private int rectWidth;
    /** 条数 */
    private final int columnCount = 7;
    /** 条间距 */
    private final int space = 8;
    private Random random;
    private boolean attached;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (shouldAnimate()) {
                invalidate();
            }
        }
    };

    public AudioWaveView(Context context) {
        super(context);
        init();
    }

    public AudioWaveView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private boolean shouldAnimate() {
        return attached && getVisibility() == VISIBLE && !MotionHelper.isReduceMotion();
    }

    private void stopAnimation() {
        handler.removeCallbacks(tickRunnable);
    }

    private void scheduleNextTick() {
        handler.removeCallbacks(tickRunnable);
        if (shouldAnimate()) {
            handler.postDelayed(tickRunnable, TICK_INTERVAL_MS);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        if (shouldAnimate()) {
            scheduleNextTick();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        stopAnimation();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE && shouldAnimate()) {
            invalidate();
        } else {
            stopAnimation();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);

        viewWidth = MeasureSpec.getSize(widthMeasureSpec);
        viewHeight = MeasureSpec.getSize(heightMeasureSpec);

        rectWidth = Math.max(1, (viewWidth - space * (columnCount - 1)) / columnCount);
    }

    private void init() {
        paint = new Paint();
        paint.setColor(ContextCompat.getColor(getContext(), R.color.md3_on_primary));
        paint.setStyle(Paint.Style.FILL);
        random = new Random();

        initRect();
    }

    private void initRect() {
        rectF1 = new RectF();
        rectF2 = new RectF();
        rectF3 = new RectF();
        rectF4 = new RectF();
        rectF5 = new RectF();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (viewHeight <= 0 || viewWidth <= 0) {
            return;
        }

        int left = rectWidth + space;
        boolean animate = shouldAnimate();

        float h0 = animate ? random.nextInt(viewHeight) : viewHeight * (1f - STATIC_RATIOS[0]);
        float h1 = animate ? random.nextInt(viewHeight) : viewHeight * (1f - STATIC_RATIOS[1]);
        float h2 = animate ? random.nextInt(viewHeight) : viewHeight * (1f - STATIC_RATIOS[2]);
        float h3 = animate ? random.nextInt(viewHeight) : viewHeight * (1f - STATIC_RATIOS[3]);
        float h4 = animate ? random.nextInt(viewHeight) : viewHeight * (1f - STATIC_RATIOS[4]);

        rectF1.set(0, h0, rectWidth, viewHeight);
        rectF2.set(left, h1, left + rectWidth, viewHeight);
        rectF3.set(left * 2, h2, left * 2 + rectWidth, viewHeight);
        rectF4.set(left * 3, h3, left * 3 + rectWidth, viewHeight);
        rectF5.set(left * 4, h4, left * 4 + rectWidth, viewHeight);

        canvas.drawRect(rectF1, paint);
        canvas.drawRect(rectF2, paint);
        canvas.drawRect(rectF3, paint);
        canvas.drawRect(rectF4, paint);
        canvas.drawRect(rectF5, paint);

        if (animate) {
            scheduleNextTick();
        } else {
            stopAnimation();
        }
    }
}
