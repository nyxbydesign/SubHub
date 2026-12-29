package com.subhub.app.atmosphere;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/** Outlined picker pictograms drawn with one theme color on a 24-unit grid. */
final class GagEmojiIcon extends Drawable {
    enum Shape {
        CLOCK, FACE, PERSON, LEAF, MUG, PIN, TROPHY, BULB, SYMBOLS, FLAG, COMPONENT, BACK, CLEAR
    }

    private final Shape shape;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    GagEmojiIcon(Shape shape, int color) {
        this.shape = shape;
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.8f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    static Shape category(String name) {
        return switch (name) {
            case "Smileys & Emotion" -> Shape.FACE;
            case "People & Body" -> Shape.PERSON;
            case "Animals & Nature" -> Shape.LEAF;
            case "Food & Drink" -> Shape.MUG;
            case "Travel & Places" -> Shape.PIN;
            case "Activities" -> Shape.TROPHY;
            case "Objects" -> Shape.BULB;
            case "Flags" -> Shape.FLAG;
            case "Component" -> Shape.COMPONENT;
            default -> Shape.SYMBOLS;
        };
    }

    @Override public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        int state = canvas.save();
        canvas.translate(bounds.left, bounds.top);
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f);
        switch (shape) {
            case CLOCK -> {
                circle(canvas, 12, 12, 8);
                line(canvas, 12, 7, 12, 12, 15, 14);
            }
            case FACE -> {
                circle(canvas, 12, 12, 8);
                circle(canvas, 9, 10, .4f);
                circle(canvas, 15, 10, .4f);
                canvas.drawArc(8, 9, 16, 16, 20, 140, false, paint);
            }
            case PERSON -> {
                circle(canvas, 12, 7, 3);
                canvas.drawArc(5, 12, 19, 25, 190, 160, false, paint);
            }
            case LEAF -> {
                path.reset();
                path.moveTo(6, 18);
                path.cubicTo(3, 12, 9, 6, 20, 4);
                path.cubicTo(20, 14, 15, 20, 6, 18);
                canvas.drawPath(path, paint);
                line(canvas, 4, 20, 14, 10);
            }
            case MUG -> {
                canvas.drawRoundRect(4, 8, 15, 18, 2, 2, paint);
                canvas.drawArc(11, 9, 21, 15, -90, 180, false, paint);
                line(canvas, 8, 4, 8, 5);
                line(canvas, 12, 4, 12, 5);
            }
            case PIN -> {
                path.reset();
                path.moveTo(12, 21);
                path.cubicTo(18, 15, 19, 13, 19, 10);
                path.cubicTo(19, 2, 5, 2, 5, 10);
                path.cubicTo(5, 13, 6, 15, 12, 21);
                canvas.drawPath(path, paint);
                circle(canvas, 12, 10, 2);
            }
            case TROPHY -> {
                line(canvas, 7, 5, 17, 5, 17, 10, 15, 14, 9, 14, 7, 10, 7, 5);
                line(canvas, 7, 7, 4, 7, 4, 10, 8, 12);
                line(canvas, 17, 7, 20, 7, 20, 10, 16, 12);
                line(canvas, 12, 14, 12, 19);
                line(canvas, 8, 19, 16, 19);
            }
            case BULB -> {
                path.reset();
                path.moveTo(9, 17);
                path.cubicTo(9, 14, 6, 14, 6, 10);
                path.cubicTo(6, 2, 18, 2, 18, 10);
                path.cubicTo(18, 14, 15, 14, 15, 17);
                path.close();
                canvas.drawPath(path, paint);
                line(canvas, 10, 20, 14, 20);
            }
            case SYMBOLS -> {
                line(canvas, 6, 5, 6, 13);
                line(canvas, 2, 9, 10, 9);
                line(canvas, 14, 14, 22, 14);
                line(canvas, 14, 18, 22, 18);
            }
            case FLAG -> {
                line(canvas, 5, 20, 5, 5, 10, 4, 15, 6, 20, 5, 20, 14, 15, 15, 10, 13, 5, 14);
            }
            case COMPONENT -> {
                canvas.drawRoundRect(4, 4, 20, 20, 4, 4, paint);
                line(canvas, 8, 12, 16, 12);
                line(canvas, 12, 8, 12, 16);
            }
            case BACK -> {
                line(canvas, 14, 6, 8, 12, 14, 18);
                line(canvas, 8, 12, 20, 12);
            }
            case CLEAR -> {
                line(canvas, 7, 7, 17, 17);
                line(canvas, 17, 7, 7, 17);
            }
        }
        canvas.restoreToCount(state);
    }

    private void circle(Canvas canvas, float x, float y, float radius) {
        canvas.drawCircle(x, y, radius, paint);
    }

    private void line(Canvas canvas, int... points) {
        path.reset();
        path.moveTo(points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
        canvas.drawPath(path, paint);
    }

    @Override public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override public void setColorFilter(ColorFilter filter) {
        paint.setColorFilter(filter);
        invalidateSelf();
    }

    @Override public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
