package com.jpitsg.sysman;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.OverScroller;

/**
 * Shows one picture fitted to the view, and lets the user zoom it with a pinch, a
 * double tap or a mouse wheel, pan it while zoomed and fling it. The picture never
 * leaves the view: zoomed out it is centred, zoomed in its edges stop at the view's.
 * Zoom is measured against the fitted size, so 1 is "whole picture on screen".
 */
final class ZoomImageView extends View {
    interface Listener {
        void onSingleTap();

        /** The zoom changed; {@code scale} is relative to the fitted size. */
        void onZoomChanged(float scale);
    }

    static final float DOUBLE_TAP_SCALE = 2.5f;
    private static final float MIN_MAX_SCALE = 4f;
    private static final float MAX_MAX_SCALE = 8f;
    private static final float ZOOMED_EPSILON = 0.01f;

    private final Matrix matrix = new Matrix();
    private final Matrix fit = new Matrix();
    private final RectF bounds = new RectF();
    private final float[] values = new float[9];
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private final OverScroller scroller;
    private Bitmap bitmap;
    private int rotationDegrees;
    private float maxScale = MIN_MAX_SCALE;
    private ValueAnimator zoomAnimator;
    private Listener listener;

    ZoomImageView(Context context) {
        super(context);
        scroller = new OverScroller(context, new DecelerateInterpolator());
        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                zoomBy(detector.getScaleFactor(), detector.getFocusX(), detector.getFocusY());
                return true;
            }
        });
        // A double tap zooms in place; quick-scale (double tap and drag) would fight the
        // viewer's own drag gestures.
        scaleDetector.setQuickScaleEnabled(false);
        gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (listener != null) {
                    listener.onSingleTap();
                }
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (bitmap == null) {
                    return false;
                }
                animateZoomTo(isZoomed() ? 1f : Math.min(maxScale, DOUBLE_TAP_SCALE), e.getX(), e.getY());
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
                if (bitmap == null || scaleDetector.isInProgress()) {
                    return false;
                }
                matrix.postTranslate(-distanceX, -distanceY);
                keepInside();
                invalidate();
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                if (bitmap == null || !isZoomed()) {
                    return false;
                }
                fling(velocityX, velocityY);
                return true;
            }
        });
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Shows {@code bitmap} (or nothing) turned by {@code degrees}, fitted to the view. */
    void setImage(Bitmap bitmap, int degrees) {
        this.bitmap = bitmap;
        this.rotationDegrees = ((degrees % 360) + 360) % 360;
        resetToFit();
    }

    boolean hasImage() {
        return bitmap != null;
    }

    /** Turns the picture shown now to {@code degrees} and fits it again. */
    void setImageRotation(int degrees) {
        rotationDegrees = ((degrees % 360) + 360) % 360;
        resetToFit();
    }

    /** Relative to the fitted size: 1 is the whole picture on screen. */
    float scale() {
        float fitScale = scaleOf(fit);
        return fitScale <= 0f ? 1f : scaleOf(matrix) / fitScale;
    }

    boolean isZoomed() {
        return scale() > 1f + ZOOMED_EPSILON;
    }

    /** Zooms by {@code factor} around the view's centre, animated (keyboard and buttons). */
    void zoomStep(float factor) {
        if (bitmap != null) {
            animateZoomTo(Math.max(1f, Math.min(maxScale, scale() * factor)), getWidth() / 2f, getHeight() / 2f);
        }
    }

    void resetToFit() {
        stopMotion();
        computeFit();
        matrix.set(fit);
        invalidate();
        notifyZoom();
    }

    // ------------------------------------------------------------
    //  Drawing and measuring
    // ------------------------------------------------------------

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        // A turned screen or a new window size: start again from the whole picture.
        resetToFit();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (bitmap != null && !bitmap.isRecycled()) {
            canvas.drawBitmap(bitmap, matrix, paint);
        }
    }

    private void computeFit() {
        fit.reset();
        maxScale = MIN_MAX_SCALE;
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (bitmap == null || viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        boolean sideways = rotationDegrees % 180 != 0;
        float shownWidth = sideways ? height : width;
        float shownHeight = sideways ? width : height;
        float fitScale = Math.min(viewWidth / shownWidth, viewHeight / shownHeight);
        fit.postTranslate(-width / 2f, -height / 2f);
        fit.postRotate(rotationDegrees);
        fit.postScale(fitScale, fitScale);
        fit.postTranslate(viewWidth / 2f, viewHeight / 2f);
        // Far enough to see the picture's own pixels well magnified, never absurdly far.
        maxScale = Math.max(MIN_MAX_SCALE, Math.min(MAX_MAX_SCALE, 3f / fitScale));
    }

    private float scaleOf(Matrix m) {
        m.getValues(values);
        return (float) Math.hypot(values[Matrix.MSCALE_X], values[Matrix.MSKEW_Y]);
    }

    private RectF shownBounds() {
        bounds.set(0, 0, bitmap.getWidth(), bitmap.getHeight());
        matrix.mapRect(bounds);
        return bounds;
    }

    /** Centres a picture smaller than the view; keeps a larger one's edges at the view's. */
    private void keepInside() {
        if (bitmap == null) {
            return;
        }
        RectF rect = shownBounds();
        float dx = 0f;
        float dy = 0f;
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (rect.width() <= viewWidth) {
            dx = (viewWidth - rect.width()) / 2f - rect.left;
        } else if (rect.left > 0f) {
            dx = -rect.left;
        } else if (rect.right < viewWidth) {
            dx = viewWidth - rect.right;
        }
        if (rect.height() <= viewHeight) {
            dy = (viewHeight - rect.height()) / 2f - rect.top;
        } else if (rect.top > 0f) {
            dy = -rect.top;
        } else if (rect.bottom < viewHeight) {
            dy = viewHeight - rect.bottom;
        }
        matrix.postTranslate(dx, dy);
    }

    // ------------------------------------------------------------
    //  Zoom, pan, fling
    // ------------------------------------------------------------

    private void zoomBy(float factor, float focusX, float focusY) {
        if (bitmap == null || factor <= 0f) {
            return;
        }
        float current = scale();
        float target = Math.max(1f, Math.min(maxScale, current * factor));
        float applied = target / current;
        matrix.postScale(applied, applied, focusX, focusY);
        keepInside();
        invalidate();
        notifyZoom();
    }

    private void animateZoomTo(final float target, final float focusX, final float focusY) {
        stopMotion();
        final float start = scale();
        if (Math.abs(target - start) < 0.001f) {
            return;
        }
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f);
        zoomAnimator.setDuration(220);
        zoomAnimator.setInterpolator(new DecelerateInterpolator(1.6f));
        zoomAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                float wanted = start + (target - start) * (Float) animation.getAnimatedValue();
                zoomBy(wanted / scale(), focusX, focusY);
            }
        });
        zoomAnimator.start();
    }

    private void fling(float velocityX, float velocityY) {
        RectF rect = shownBounds();
        int startX = Math.round(rect.left);
        int startY = Math.round(rect.top);
        int minX = rect.width() > getWidth() ? Math.round(getWidth() - rect.width()) : startX;
        int minY = rect.height() > getHeight() ? Math.round(getHeight() - rect.height()) : startY;
        int maxX = rect.width() > getWidth() ? 0 : startX;
        int maxY = rect.height() > getHeight() ? 0 : startY;
        scroller.fling(startX, startY, Math.round(velocityX), Math.round(velocityY), minX, maxX, minY, maxY);
        postInvalidateOnAnimation();
    }

    @Override
    public void computeScroll() {
        if (bitmap != null && scroller.computeScrollOffset()) {
            RectF rect = shownBounds();
            matrix.postTranslate(scroller.getCurrX() - rect.left, scroller.getCurrY() - rect.top);
            keepInside();
            postInvalidateOnAnimation();
        }
    }

    private void stopMotion() {
        scroller.forceFinished(true);
        if (zoomAnimator != null) {
            zoomAnimator.cancel();
            zoomAnimator = null;
        }
    }

    private void notifyZoom() {
        if (listener != null) {
            listener.onZoomChanged(scale());
        }
    }

    // ------------------------------------------------------------
    //  Input
    // ------------------------------------------------------------

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            stopMotion();
        }
        scaleDetector.onTouchEvent(event);
        gestureDetector.onTouchEvent(event);
        return true;
    }

    /** A mouse wheel (or a touchpad scroll) zooms around the pointer. */
    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (bitmap != null && event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)
                && event.getActionMasked() == MotionEvent.ACTION_SCROLL) {
            float wheel = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            if (wheel != 0f) {
                stopMotion();
                zoomBy(wheel > 0f ? 1.25f : 0.8f, event.getX(), event.getY());
                return true;
            }
        }
        return super.onGenericMotionEvent(event);
    }
}
