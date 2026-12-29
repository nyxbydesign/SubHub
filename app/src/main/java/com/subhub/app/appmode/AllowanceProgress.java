package com.subhub.app.appmode;

import android.content.Context;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import com.subhub.app.R;
import com.subhub.app.people.PersonSnapshot;
import com.subhub.app.people.PersonUi;

/** Shared, non-animated daily-allowance meter for Profile and Overview. */
public final class AllowanceProgress {
    private AllowanceProgress() {}

    public static ProgressBar add(LinearLayout parent, PersonSnapshot.Allowance allowance) {
        return add(parent, allowance, 36);
    }

    public static ProgressBar add(LinearLayout parent, PersonSnapshot.Allowance allowance, int startIndentDp) {
        // Unknown usage is text-only, never a reassuring empty meter.
        if (allowance.usedMillis < 0) return null;
        Context context = parent.getContext();
        ProgressBar progress = new ProgressBar(context, null, 0, R.style.Widget_SubHub_ProgressMeter);
        progress.setMax(1000);
        progress.setProgress(allowance.budgetMillis <= 0 ? 0 : (int) Math.min(1000,
                allowance.usedMillis / (double) allowance.budgetMillis * 1000));
        progress.setContentDescription(context.getString(R.string.role_allowance_progress_description,
                allowance.label, allowance.usedMillis / 60_000L, allowance.displayMinutes()));
        progress.setTag("allowance_progress:" + allowance.packageName);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, context.getResources().getDimensionPixelSize(R.dimen.progress_meter_height));
        size.setMarginStart(PersonUi.dp(context, startIndentDp));
        size.topMargin = PersonUi.dp(context, 2);
        size.bottomMargin = PersonUi.dp(context, 12);
        parent.addView(progress, size);
        return progress;
    }

    /** Centers the app icon in the usage row and sizes it to the labels and meter. */
    public static final class IconRow extends LinearLayout {
        private final ImageView icon;
        private final LinearLayout details;
        private final ProgressBar meter;
        private final LayoutParams iconParams;
        private final int standaloneSize, iconGap;
        private final int iconContentLimit, minimumIconInset;

        public IconRow(ImageView icon, LinearLayout details, ProgressBar meter, int sizeDp, int gapDp) {
            this(icon, details, meter, sizeDp, gapDp, 0);
        }

        public IconRow(ImageView icon, LinearLayout details, ProgressBar meter, int sizeDp, int gapDp,
                int iconContentLimit) {
            super(icon.getContext());
            this.icon = icon;
            this.details = details;
            this.meter = meter;
            this.iconContentLimit = iconContentLimit;
            minimumIconInset = icon.getPaddingLeft();
            standaloneSize = PersonUi.dp(getContext(), sizeDp);
            iconGap = PersonUi.dp(getContext(), gapDp);
            setOrientation(HORIZONTAL);
            setBaselineAligned(false);
            setGravity(Gravity.CENTER_VERTICAL);
            iconParams = new LayoutParams(standaloneSize, standaloneSize);
            iconParams.setMarginEnd(iconGap);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            addView(icon, iconParams);
            addView(details, new LayoutParams(0, -2, 1));
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            boolean showMeter = meter.getVisibility() == VISIBLE;
            int size = standaloneSize;
            if (showMeter && MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED) {
                int width = MeasureSpec.getSize(widthSpec);
                int trailingSpace = ((LayoutParams) meter.getLayoutParams()).bottomMargin;
                // A wider icon can wrap the details. Resolve that before laying out either child.
                for (int pass = 0; pass < 4; pass++) {
                    int detailWidth = Math.max(0, width - size - iconGap);
                    details.measure(MeasureSpec.makeMeasureSpec(detailWidth, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                    // Keep the remaining width available to text at extreme font scales.
                    int measured = Math.min(Math.max(0, (width - iconGap) / 2),
                            Math.max(0, details.getMeasuredHeight() - trailingSpace));
                    if (measured == size) break;
                    size = measured;
                }
            }
            iconParams.width = iconParams.height = size;
            if (iconContentLimit > 0) {
                // Inset the drawable without shrinking the measured icon slot or changing text width.
                int contentSize = Math.max(0, Math.min(iconContentLimit, size - minimumIconInset * 2));
                int firstInset = (size - contentSize) / 2;
                int lastInset = size - contentSize - firstInset;
                icon.setPadding(firstInset, firstInset, lastInset, lastInset);
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }
}
