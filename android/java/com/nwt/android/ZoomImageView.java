package com.nwt.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

public class ZoomImageView extends ImageView {
    private final Matrix matrix = new Matrix();
    private final float[] values = new float[9];
    private final RectF rect = new RectF();
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private float minScale = 1f;
    private float maxScale = 4f;

    public ZoomImageView(Context context) {
        this(context, null);
    }

    public ZoomImageView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setScaleType(ScaleType.MATRIX);
        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                float current = currentScale();
                if (current <= 0f) {
                    return false;
                }
                float target = clamp(current * detector.getScaleFactor(), minScale, maxScale);
                float factor = target / current;
                matrix.postScale(factor, factor, detector.getFocusX(), detector.getFocusY());
                clampTranslation();
                setImageMatrix(matrix);
                return true;
            }
        });
        gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
                if (currentScale() > minScale + 0.01f) {
                    matrix.postTranslate(-distanceX, -distanceY);
                    clampTranslation();
                    setImageMatrix(matrix);
                    return true;
                }
                return false;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (currentScale() > minScale + 0.01f) {
                    fitCenter();
                } else {
                    float target = clamp(minScale * 2.2f, minScale, maxScale);
                    float factor = target / currentScale();
                    matrix.postScale(factor, factor, e.getX(), e.getY());
                    clampTranslation();
                    setImageMatrix(matrix);
                }
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                return performClick();
            }
        });
    }

    @Override
    public void setImageBitmap(Bitmap bitmap) {
        super.setImageBitmap(bitmap);
        post(this::fitCenter);
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        post(this::fitCenter);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        scaleDetector.onTouchEvent(event);
        gestureDetector.onTouchEvent(event);
        return true;
    }

    private float currentScale() {
        matrix.getValues(values);
        return values[Matrix.MSCALE_X];
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private void fitCenter() {
        Drawable drawable = getDrawable();
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (drawable == null || viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        float drawableWidth = drawable.getIntrinsicWidth();
        float drawableHeight = drawable.getIntrinsicHeight();
        if (drawableWidth <= 0f || drawableHeight <= 0f) {
            return;
        }
        float scale = Math.min(viewWidth / drawableWidth, viewHeight / drawableHeight);
        matrix.reset();
        matrix.postScale(scale, scale);
        matrix.postTranslate((viewWidth - drawableWidth * scale) / 2f,
                (viewHeight - drawableHeight * scale) / 2f);
        minScale = scale;
        maxScale = scale * 5f;
        setImageMatrix(matrix);
    }

    private void clampTranslation() {
        Drawable drawable = getDrawable();
        if (drawable == null) {
            return;
        }
        float scale = currentScale();
        if (scale <= minScale + 0.001f) {
            fitCenter();
            return;
        }
        float width = drawable.getIntrinsicWidth() * scale;
        float height = drawable.getIntrinsicHeight() * scale;
        matrix.getValues(values);
        float left = values[Matrix.MTRANS_X];
        float top = values[Matrix.MTRANS_Y];
        float viewWidth = getWidth();
        float viewHeight = getHeight();
        float dx = 0f;
        float dy = 0f;
        if (width <= viewWidth) {
            dx = (viewWidth - width) / 2f - left;
        } else if (left > 0f) {
            dx = -left;
        } else if (left + width < viewWidth) {
            dx = viewWidth - (left + width);
        }
        if (height <= viewHeight) {
            dy = (viewHeight - height) / 2f - top;
        } else if (top > 0f) {
            dy = -top;
        } else if (top + height < viewHeight) {
            dy = viewHeight - (top + height);
        }
        if (dx != 0f || dy != 0f) {
            matrix.postTranslate(dx, dy);
        }
    }
}
