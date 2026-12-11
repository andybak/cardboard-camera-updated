package org.ixxyxr.sweepcamera;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

final class PanoramaView extends View {
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF destination = new RectF();
    private final GestureDetector drag;
    private final ScaleGestureDetector pinch;
    private Bitmap image;
    private PanoramaPhoto geometry;
    private double x;
    private double y;
    private double pixelsPerImagePixel;
    private long flingStart;
    private double flingX;
    private double flingY;
    private double flingVelocityX;
    private double flingVelocityY;

    PanoramaView(Context context) {
        super(context);
        setContentDescription("Panorama");
        drag = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) {
                flingStart = 0;
                return true;
            }

            @Override public boolean onScroll(MotionEvent down, MotionEvent event, float dx, float dy) {
                if (geometry == null) return false;
                if (!pinch.isInProgress() && event.getPointerCount() == 1) {
                    move(x + dx / pixelsX(), y + dy / pixelsY());
                }
                return true;
            }

            @Override public boolean onFling(MotionEvent down, MotionEvent up, float vx, float vy) {
                if (geometry == null || pinch.isInProgress() || Math.hypot(vx, vy) < 100) return false;
                flingX = x;
                flingY = y;
                flingVelocityX = -vx / (8 * pixelsX());
                flingVelocityY = -vy / (8 * pixelsY());
                flingStart = System.nanoTime();
                postInvalidateOnAnimation();
                return true;
            }
        });
        pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                flingStart = 0;
                return geometry != null;
            }

            @Override public boolean onScale(ScaleGestureDetector detector) {
                double dx = detector.getFocusX() - getWidth() / 2.0;
                double dy = detector.getFocusY() - getHeight() / 2.0;
                double anchorX = x + dx / pixelsX();
                double anchorY = y + dy / pixelsY();
                setScale(pixelsPerImagePixel * detector.getScaleFactor());
                move(anchorX - dx / pixelsX(), anchorY - dy / pixelsY());
                return true;
            }
        });
        pinch.setQuickScaleEnabled(false);
    }

    void show(Bitmap bitmap, PanoramaPhoto photo) {
        image = bitmap;
        geometry = photo;
        if (getWidth() > 0 && getHeight() > 0) fit();
    }

    float heading() {
        return (float) (x * 360);
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        if (geometry == null || width == 0 || height == 0) return;
        if (pixelsPerImagePixel == 0) {
            fit();
        } else {
            setScale(pixelsPerImagePixel);
            move(x, y);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (geometry == null) return true;
        pinch.onTouchEvent(event);
        drag.onTouchEvent(event);
        return true;
    }

    @Override protected void onDraw(Canvas canvas) {
        canvas.drawColor(0xff000000);
        if (image == null || pixelsPerImagePixel == 0) return;
        if (flingStart != 0) {
            double t = (System.nanoTime() - flingStart) * 1e-9;
            double progress = 1 - Math.exp(-8 * t);
            setCenter(flingX + flingVelocityX * progress, flingY + flingVelocityY * progress);
            if (progress > .95) flingStart = 0;
            else postInvalidateOnAnimation();
        }
        double width = pixelsX();
        double height = pixelsY();
        double left = geometry.left() / (double) geometry.fullWidth();
        double top = geometry.top() / (double) geometry.fullHeight();
        double bottom = top + geometry.height() / (double) geometry.fullHeight();
        float upper = (float) (getHeight() / 2.0 + (top - y) * height);
        float lower = (float) (getHeight() / 2.0 + (bottom - y) * height);
        if (geometry.width() == geometry.fullWidth()) {
            double center = modulo(x - left);
            double screenLeft = getWidth() / 2.0 - center * width;
            for (double start = screenLeft - Math.ceil(Math.max(0, screenLeft) / width) * width;
                    start < getWidth(); start += width) {
                draw(canvas, start, start + width, upper, lower);
            }
        } else {
            double start = getWidth() / 2.0 + (left - x) * width;
            draw(canvas, start, start + width * geometry.width() / geometry.fullWidth(), upper, lower);
        }
    }

    private void draw(Canvas canvas, double left, double right, float top, float bottom) {
        destination.set((float) left, top, (float) right, bottom);
        canvas.drawBitmap(image, null, destination, paint);
    }

    private void fit() {
        pixelsPerImagePixel = getWidth() / (double) geometry.width();
        move((geometry.left() + geometry.width() / 2.0) / geometry.fullWidth(),
                (geometry.top() + geometry.height() / 2.0) / geometry.fullHeight());
    }

    private void setScale(double scale) {
        double fitWidth = getWidth() / (double) geometry.width();
        double fitHeight = getHeight() / (double) geometry.height();
        pixelsPerImagePixel = clamp(scale, Math.min(fitWidth, fitHeight), 8 * Math.max(fitWidth, fitHeight));
    }

    private double pixelsX() { return geometry.fullWidth() * pixelsPerImagePixel; }
    private double pixelsY() { return geometry.fullHeight() * pixelsPerImagePixel; }

    private void move(double nextX, double nextY) {
        setCenter(nextX, nextY);
        invalidate();
    }

    private void setCenter(double nextX, double nextY) {
        x = geometry.width() == geometry.fullWidth() ? nextX : center(nextX,
                geometry.left(), geometry.width(), geometry.fullWidth(), getWidth() * .5 / pixelsX());
        y = center(nextY, geometry.top(), geometry.height(), geometry.fullHeight(), getHeight() * .5 / pixelsY());
    }

    private static double center(double value, int start, int size, int full, double half) {
        double first = start / (double) full;
        double last = (start + (double) size) / full;
        if (2 * half >= last - first) return (first + last) / 2;
        return clamp(value, first + half, last - half);
    }

    private static double clamp(double value, double low, double high) {
        return Math.max(low, Math.min(value, high));
    }

    private static double modulo(double value) {
        return value - Math.floor(value);
    }
}
