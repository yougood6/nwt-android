package com.nwt.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

public class RadarView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix matrix = new Matrix();
    private ValueAnimator animator;
    private float angle = 0f;

    public RadarView(Context context) {
        super(context);
    }

    public RadarView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public RadarView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desired = Util.dp(getContext(), 132);
        setMeasuredDimension(resolveSize(desired, widthMeasureSpec), resolveSize(desired, heightMeasureSpec));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        animator = ValueAnimator.ofFloat(0f, 360f);
        animator.setDuration(2600L);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(animation -> {
            angle = (float) animation.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float width = getWidth();
        float height = getHeight();
        float cx = width / 2f;
        float cy = height / 2f;
        float radius = Math.min(width, height) / 2f;
        float corner = radius * 0.40f;

        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new LinearGradient(0f, 0f, width, height,
                getContext().getColor(R.color.primary), getContext().getColor(R.color.accent), Shader.TileMode.CLAMP));
        canvas.drawRoundRect(0f, 0f, width, height, corner, corner, paint);
        paint.setShader(null);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Util.dp(getContext(), 1f));
        for (int index = 1; index <= 3; index++) {
            paint.setColor(Color.argb(index == 3 ? 30 : 52, 255, 255, 255));
            canvas.drawCircle(cx, cy, radius * (0.20f + 0.19f * index), paint);
        }

        paint.setStyle(Paint.Style.FILL);
        SweepGradient sweep = new SweepGradient(cx, cy,
                new int[]{Color.TRANSPARENT, 0x00FFFFFF, 0x66FFFFFF},
                new float[]{0f, 0.72f, 1f});
        matrix.setRotate(angle, cx, cy);
        sweep.setLocalMatrix(matrix);
        paint.setShader(sweep);
        canvas.drawCircle(cx, cy, radius * 0.78f, paint);
        paint.setShader(null);

        paint.setColor(Color.WHITE);
        canvas.drawCircle(cx, cy, radius * 0.085f, paint);

        paint.setColor(0xCCFFFFFF);
        canvas.drawCircle(cx + radius * 0.36f, cy - radius * 0.28f, radius * 0.035f, paint);
        canvas.drawCircle(cx - radius * 0.45f, cy + radius * 0.30f, radius * 0.03f, paint);
        canvas.drawCircle(cx + radius * 0.12f, cy + radius * 0.48f, radius * 0.026f, paint);
    }
}
