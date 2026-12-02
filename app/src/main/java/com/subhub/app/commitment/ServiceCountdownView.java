package com.subhub.app.commitment;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import androidx.core.view.ViewCompat;
import com.subhub.app.R;

/** Draws current time served, or a separately labeled configured duration. */
public final class ServiceCountdownView extends View {
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final RectF circle = new RectF(), center = new RectF();
    private String label = "", overviewLabel = "";
    private float fraction;
    private boolean overview;
    private ValueAnimator reveal;

    public ServiceCountdownView(Context context, AttributeSet attributes) {
        super(context, attributes);
        track.setColor(context.getColor(R.color.outline_subtle));
        track.setStyle(Paint.Style.STROKE);
        arc.setColor(context.getColor(R.color.accent_mid));
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeCap(Paint.Cap.ROUND);
        text.setColor(context.getColor(R.color.text_primary));
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextAlign(Paint.Align.CENTER);
        ViewCompat.setScreenReaderFocusable(this, true);
    }

    public void setServed(long elapsed, boolean animate) {
        long seconds = Math.max(0L, elapsed) / 1000L;
        updateLabels(seconds * 1000L, seconds);
        setContentDescription(getContext().getString(R.string.commitment_time_served, label));
        // A count-up never implies a finish time, including through the decorative ring.
        setFraction(1f, animate);
        invalidate();
    }

    /** Remote profiles show configured limits, not invented live peer timing. */
    public void setConfiguredDuration(long duration, CharSequence description) {
        if (duration < 0) {
            label = "\u221e";
            overviewLabel = label;
        } else {
            updateLabels(duration, duration / 1000L);
        }
        setContentDescription(description);
        setFraction(1f, false);
        invalidate();
    }

    private void updateLabels(long millis, long seconds) {
        label = CommitmentManager.formatDuration(millis);
        overviewLabel = seconds >= 86400L
                ? getContext().getString(R.string.overview_days_hours, seconds / 86400L, seconds % 86400L / 3600L)
                : seconds >= 3600L
                        ? getContext().getString(R.string.overview_hours_minutes, seconds / 3600L, seconds % 3600L / 60L)
                        : getContext().getString(R.string.overview_minutes_seconds, seconds / 60L, seconds % 60L);
    }

    private void setFraction(float next, boolean animate) {
        if (animate && ValueAnimator.areAnimatorsEnabled()) {
            if (reveal != null) reveal.cancel();
            reveal = ValueAnimator.ofFloat(0f, next);
            reveal.setDuration(650);
            reveal.setInterpolator(new DecelerateInterpolator());
            reveal.addUpdateListener(animation -> {
                fraction = (float) animation.getAnimatedValue();
                invalidate();
            });
            reveal.start();
        } else if (reveal == null || !reveal.isRunning()) fraction = next;
    }

    public void stop() {
        if (reveal != null) { reveal.cancel(); reveal = null; }
    }

    public void setOverview(boolean value) {
        if (overview != value) { overview = value; invalidate(); }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (overview) {
            float width = Math.max(0, getWidth());
            float height = Math.min(getHeight(), width * 76 / 240f);
            center.set(0, (getHeight() - height) / 2f, width, (getHeight() + height) / 2f);
            text.setTextAlign(Paint.Align.LEFT);
            text.setTextSize(32 * getResources().getDisplayMetrics().scaledDensity);
            float measured = text.measureText(overviewLabel);
            if (measured > width) text.setTextSize(text.getTextSize() * width / measured);
            canvas.drawText(overviewLabel, 0, (getHeight() - text.ascent() - text.descent()) / 2f, text);
            return;
        }
        text.setTextAlign(Paint.Align.CENTER);
        float size = Math.min(getWidth(), getHeight());
        float stroke = Math.max(dp(7), size * .047f);
        float radius = Math.max(0, (size - stroke - dp(8)) / 2);
        float x = getWidth() / 2f, y = getHeight() / 2f;
        circle.set(x - radius, y - radius, x + radius, y + radius);
        track.setStrokeWidth(stroke); arc.setStrokeWidth(stroke);
        canvas.drawOval(circle, track);
        canvas.drawArc(circle, -90, 360 * fraction, false, arc);
        float width = radius * 1.65f, height = width * 76 / 240;
        center.set(x - width / 2, y - height / 2, x + width / 2, y + height / 2);
        text.setTextSize(26 * getResources().getDisplayMetrics().scaledDensity);
        float measured = text.measureText(label);
        if (measured > width) text.setTextSize(text.getTextSize() * width / measured);
        canvas.drawText(label, x, y - (text.ascent() + text.descent()) / 2, text);
    }

    @Override protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    private float dp(float value) { return value * getResources().getDisplayMetrics().density; }
}
