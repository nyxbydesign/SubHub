package com.subhub.app.atmosphere;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import androidx.core.graphics.ColorUtils;

import static com.subhub.app.atmosphere.KeyboardOptions.Number.*;
import static com.subhub.app.atmosphere.KeyboardOptions.Shade.*;

final class KeyboardAppearance {
    private final Context context;
    private final KeyboardPreferences settings;
    private final boolean landscape;

    KeyboardAppearance(Context context, KeyboardPreferences settings, boolean landscape) {
        this.context = context;
        this.settings = settings;
        this.landscape = landscape;
    }

    int dp(float value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }
    int keyHeight() { return dp(settings.get(landscape ? LANDSCAPE_HEIGHT : PORTRAIT_HEIGHT)); }
    int verticalPadding() { return dp(settings.get(landscape ? LANDSCAPE_PADDING : PORTRAIT_PADDING)); }
    int labelSize(int base) { return KeyboardOptions.scaleLabel(base, settings.get(LABEL_SIZE)); }

    Drawable backdrop(Bitmap image) {
        int base = settings.get(BACKGROUND_TOP);
        if (settings.get(BACKGROUND) == KeyboardOptions.GRADIENT)
            return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{base, settings.get(BACKGROUND_BOTTOM)});
        if (settings.get(BACKGROUND) != KeyboardOptions.ARTWORK || image == null) return new ColorDrawable(base);
        return new LayerDrawable(new Drawable[]{new ColorDrawable(base), new Artwork(image,
                Math.round(settings.get(ARTWORK_OPACITY) * 255 / 100f),
                settings.get(ARTWORK_SCALE) / 100f, settings.get(ARTWORK_OFFSET) / 100f)});
    }

    InsetDrawable key(int color, boolean action) {
        int radius = dp(settings.get(action ? ACTION_RADIUS : KEY_RADIUS));
        int horizontal = dp(settings.get(HORIZONTAL_GAP));
        int vertical = dp(settings.get(landscape ? LANDSCAPE_GAP : PORTRAIT_GAP));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed},
                face(ColorUtils.compositeColors(0x35ffffff, color), radius));
        states.addState(new int[0], face(color, radius));
        return new InsetDrawable(states, horizontal, vertical, horizontal, vertical);
    }

    private static Drawable face(int color, int radius) {
        GradientDrawable face = new GradientDrawable();
        face.setColor(color);
        face.setCornerRadius(radius);
        return face;
    }

    private static final class Artwork extends Drawable {
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final BitmapShader shader;
        private final Matrix transform = new Matrix();
        private final int width, opacity;
        private final float zoom, offset;

        Artwork(Bitmap image, int opacity, float zoom, float offset) {
            width = image.getWidth();
            this.opacity = opacity;
            this.zoom = zoom;
            this.offset = offset;
            shader = new BitmapShader(image, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
            paint.setShader(shader);
            paint.setAlpha(opacity);
        }

        @Override protected void onBoundsChange(Rect bounds) {
            float scale = (float) bounds.width() * zoom / width;
            if (scale <= 0f) return;
            transform.setScale(scale, scale);
            transform.postTranslate(bounds.left + bounds.width() * (1f - zoom) / 2f,
                    bounds.top - bounds.width() * offset);
            shader.setLocalMatrix(transform);
        }

        @Override public void draw(Canvas canvas) { canvas.drawRect(getBounds(), paint); }
        @Override public void setAlpha(int alpha) {
            paint.setAlpha(Math.round(alpha * opacity / 255f));
            invalidateSelf();
        }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
        @Override @SuppressWarnings("deprecation") public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
