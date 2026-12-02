package com.subhub.app.subliminal;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Build;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.RequiresApi;

/** Positions the complete, newly measured phrase in the overlay's usable local coordinates. */
class WhisperOverlayLayout extends FrameLayout {
    private final WindowManager windows;
    private final TextView message;
    private final Rect safe = new Rect();
    private final Rect visible = new Rect();
    private final int[] screenOrigin = new int[2];
    private WindowInsets lastInsets;
    private float horizontalAnchor, verticalAnchor;
    private int preferredSizeSp;

    WhisperOverlayLayout(Context context, WindowManager windows) {
        super(context);
        this.windows = windows;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        message = new TextView(context);
        message.setTextColor(Color.WHITE);
        message.setGravity(Gravity.CENTER);
        message.setAlpha(0f);
        int shadowRadius = dp(3), shadowOffset = dp(1);
        message.setShadowLayer(shadowRadius, 0f, shadowOffset, Color.BLACK);
        int shadowPadding = shadowRadius + shadowOffset;
        message.setPadding(shadowPadding, shadowPadding, shadowPadding, shadowPadding);
        message.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
        message.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
        addView(message, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
    }

    TextView message() { return message; }

    void setPreferredTextSizeSp(int sizeSp) {
        preferredSizeSp = sizeSp;
        message.setTextSize(sizeSp);
    }

    void setPhrase(String phrase, float horizontal, float vertical) {
        horizontalAnchor = horizontal;
        verticalAnchor = vertical;
        message.setText(phrase);
        requestLayout();
    }

    @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        if (!insets.equals(lastInsets)) {
            lastInsets = insets;
            requestLayout();
        }
        return super.onApplyWindowInsets(insets);
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        getLocationOnScreen(screenOrigin);
        readVisibleFrameOnScreen(visible);
        safe.set(screenOrigin[0], screenOrigin[1], screenOrigin[0] + right - left,
                screenOrigin[1] + bottom - top);
        if (!safe.intersect(visible)) {
            message.layout(0, 0, 0, 0);
            return;
        }
        safe.offset(-screenOrigin[0], -screenOrigin[1]);
        int margin = dp(24);
        safe.inset(Math.min(margin, safe.width() / 4), Math.min(margin, safe.height() / 4));
        int textWidth = safe.width() - message.getPaddingLeft() - message.getPaddingRight();
        int textHeight = safe.height() - message.getPaddingTop() - message.getPaddingBottom();
        if (textWidth <= 0 || textHeight <= 0 || preferredSizeSp <= 0) {
            message.layout(0, 0, 0, 0);
            return;
        }
        float size = fittingTextSize(textWidth, textHeight);
        if (size == 0f) {
            message.layout(0, 0, 0, 0);
            return;
        }
        if (message.getTextSize() != size) message.setTextSize(TypedValue.COMPLEX_UNIT_PX, size);
        message.measure(MeasureSpec.makeMeasureSpec(safe.width(), MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        int width = message.getMeasuredWidth();
        int height = message.getMeasuredHeight();
        if (height > safe.height()) {
            message.layout(0, 0, 0, 0);
            return;
        }
        int x = safe.left + Math.round(horizontalAnchor * (safe.width() - width));
        int y = safe.top + Math.round(verticalAnchor * (safe.height() - height));
        message.layout(x, y, x + width, y + height);
    }

    void readVisibleFrameOnScreen(Rect result) {
        getWindowVisibleDisplayFrame(result);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isAttachedToWindow())
            intersectWindowInsets(result);
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private void intersectWindowInsets(Rect result) {
        WindowMetrics metrics = windows.getCurrentWindowMetrics();
        WindowInsets insets = metrics.getWindowInsets();
        Insets system = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        Insets ime = insets.getInsets(WindowInsets.Type.ime());
        Rect bounds = metrics.getBounds();
        if (!result.intersect(bounds.left + Math.max(system.left, ime.left),
                bounds.top + Math.max(system.top, ime.top), bounds.right - Math.max(system.right, ime.right),
                bounds.bottom - Math.max(system.bottom, ime.bottom))) result.setEmpty();
    }

    private float fittingTextSize(int width, int height) {
        float preferred = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, preferredSizeSp,
                getResources().getDisplayMetrics());
        TextPaint paint = new TextPaint(message.getPaint());
        if (fits(paint, preferred, width, height)) return preferred;
        float lower = 1f, upper = preferred;
        if (!fits(paint, lower, width, height)) return 0f;
        while (upper - lower > 0.5f) {
            float middle = (upper + lower) / 2f;
            if (fits(paint, middle, width, height)) lower = middle;
            else upper = middle;
        }
        return lower;
    }

    private boolean fits(TextPaint paint, float size, int width, int height) {
        paint.setTextSize(size);
        CharSequence text = message.getText();
        StaticLayout.Builder builder = StaticLayout.Builder.obtain(text, 0, text.length(), paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setBreakStrategy(message.getBreakStrategy())
                .setHyphenationFrequency(message.getHyphenationFrequency())
                .setIncludePad(message.getIncludeFontPadding());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            builder.setUseLineSpacingFromFallbacks(message.isFallbackLineSpacing());
        StaticLayout layout = builder.build();
        if (layout.getHeight() > height) return false;
        for (int line = 0; line < layout.getLineCount(); line++)
            if (layout.getLineMax(line) > width) return false;
        return true;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
