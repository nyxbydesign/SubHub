package com.subhub.app.points;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.icu.text.MeasureFormat;
import android.icu.util.Measure;
import android.icu.util.MeasureUnit;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.DrawableRes;
import androidx.annotation.StringRes;

import com.subhub.app.R;
import com.subhub.app.people.PersonUi;
import com.subhub.app.people.ProfileAvatarView;
import com.subhub.app.people.ProfileData;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.points.PointsRepository.ViewState;
import com.subhub.app.util.AsyncUiScope;
import com.subhub.app.util.UiIdentity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Native Points layouts reuse the app's typography, touch targets, and dark palette. */
final class PointsViews {
    record Icon(String key, @StringRes int label, @DrawableRes int drawable) {}
    record DurationTile(FrameLayout view, TextView badge) {}
    record DurationBadge(String label, long nextChangeMillis) {}

    private static final int ITEM_TILE_SIZE_DP = 38;
    private static final int DURATION_PILL_HEIGHT_DP = 14;
    private static final long MINUTE_MILLIS = 60_000;
    private static final long HOUR_MILLIS = 60 * MINUTE_MILLIS;
    private static final long DAY_MILLIS = 24 * HOUR_MILLIS;

    static final List<Icon> ICONS = List.of(
            new Icon("coins", R.string.points_icon_coins, R.drawable.ic_nav_points),
            new Icon("clock", R.string.points_icon_clock, R.drawable.ic_overview_clock),
            new Icon("pause", R.string.points_icon_pause, R.drawable.ic_journal_pause),
            new Icon("task", R.string.points_icon_task, R.drawable.ic_nav_tasks),
            new Icon("movie", R.string.points_icon_movie, R.drawable.ic_points_movie),
            new Icon("gift", R.string.points_icon_gift, R.drawable.ic_points_gift),
            new Icon("star", R.string.points_icon_star, R.drawable.ic_points_star),
            new Icon("shield", R.string.points_icon_shield, R.drawable.ic_nav_censor));

    private PointsViews() {}

    static Icon icon(String key) {
        for (Icon option : ICONS) if (option.key().equals(key)) return option;
        return ICONS.get(0);
    }

    static void section(LinearLayout parent, @StringRes int label) {
        TextView heading = PersonUi.text(parent, parent.getContext().getString(label), true);
        heading.setPadding(0, dp(parent, 12), 0, dp(parent, 4));
    }

    static LinearLayout row(LinearLayout parent, View tile, CharSequence label,
            CharSequence detail, CharSequence end, Runnable open) {
        return row(parent, tile, label, detail, end, open, null);
    }

    static LinearLayout row(LinearLayout parent, View tile, CharSequence label,
            CharSequence detail, CharSequence end, Runnable open, java.util.function.Consumer<LinearLayout> belowCopy) {
        Context context = parent.getContext();
        LinearLayout row = new LinearLayout(context);
        row.setMinimumHeight(dp(parent, 48));
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(parent, 7), 0, dp(parent, 7));
        if (tile != null) {
            int height = ITEM_TILE_SIZE_DP;
            if (tile instanceof DurationTileView) height += DURATION_PILL_HEIGHT_DP / 2;
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(parent, ITEM_TILE_SIZE_DP), dp(parent, height));
            params.setMarginEnd(dp(parent, 12));
            row.addView(tile, params);
        }
        LinearLayout copy = PersonUi.column(context);
        row.addView(copy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView title = PersonUi.text(copy, label, true);
        UiIdentity.textSize(title, R.dimen.ui_text_body);
        title.setPadding(0, 0, 0, 0);
        androidx.core.view.ViewCompat.setAccessibilityHeading(title, false);
        if (!TextUtils.isEmpty(detail)) {
            TextView subtitle = PersonUi.text(copy, detail, false);
            UiIdentity.textSize(subtitle, R.dimen.ui_text_label);
            subtitle.setPadding(0, dp(parent, 3), 0, 0);
        }
        if (belowCopy != null) belowCopy.accept(copy);
        if (!TextUtils.isEmpty(end)) {
            TextView amount = new TextView(context);
            amount.setText(end);
            UiIdentity.textSize(amount, R.dimen.ui_text_label);
            amount.setTypeface(null, Typeface.BOLD);
            amount.setTextColor(context.getColor(R.color.accent_text));
            amount.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            amount.setMaxWidth(dp(parent, 108));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMarginStart(dp(parent, 8));
            row.addView(amount, params);
        }
        if (open != null) {
            UiIdentity.addActionChevron(row);
            UiIdentity.bindClick(row, open);
        }
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    static ImageView tile(Context context, @DrawableRes int icon) {
        ImageView view = new ImageView(context);
        view.setImageResource(icon);
        view.setImageTintList(ColorStateList.valueOf(context.getColor(R.color.accent_text)));
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int padding = PersonUi.dp(context, 7);
        view.setPadding(padding, padding, padding, padding);
        view.setBackgroundResource(R.drawable.bg_role_badge);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    static ImageView iconTile(Context context, String fallback, String customIcon) {
        ImageView view = tile(context, icon(fallback).drawable());
        if (TextUtils.isEmpty(customIcon)) return view;
        AsyncUiScope scope = AsyncUiScope.forContext(context);
        String key = "points-icon-preview:" + View.generateViewId();
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View attached) {
                scope.load(key, () -> PointsIconImage.preview(customIcon), bitmap -> {
                    if (bitmap == null) return;
                    view.setImageTintList(null);
                    int inset = dp(view, 2);
                    view.setPadding(inset, inset, inset, inset);
                    view.setImageBitmap(bitmap);
                    view.removeOnAttachStateChangeListener(this);
                }, failure -> view.removeOnAttachStateChangeListener(this));
            }

            @Override public void onViewDetachedFromWindow(View detached) { scope.cancel(key); }
        });
        return view;
    }

    static DurationTile durationTile(ImageView icon) {
        Context context = icon.getContext();
        FrameLayout tile = new DurationTileView(context);
        tile.addView(icon, new FrameLayout.LayoutParams(-1, dp(tile, ITEM_TILE_SIZE_DP), Gravity.TOP));

        TextView badge = new TextView(context);
        badge.setTag("points_effect_time_badge");
        badge.setTypeface(null, Typeface.BOLD);
        badge.setIncludeFontPadding(false);
        badge.setMaxLines(1);
        badge.setEllipsize(TextUtils.TruncateAt.END);
        badge.setGravity(Gravity.CENTER);
        badge.setMaxWidth(dp(tile, 36));
        badge.setMinWidth(dp(tile, 18));
        badge.setPadding(dp(tile, 3), 0, dp(tile, 3), 0);
        badge.setAutoSizeTextTypeUniformWithConfiguration(7, 10, 1, TypedValue.COMPLEX_UNIT_DIP);
        badge.setTextColor(context.getColor(R.color.text_primary));
        badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(context.getColor(R.color.background));
        pill.setCornerRadius(dp(tile, 8));
        pill.setStroke(dp(tile, 1), context.getColor(R.color.control_checked_outline));
        badge.setBackground(pill);
        FrameLayout.LayoutParams placement = new FrameLayout.LayoutParams(-2, dp(tile, DURATION_PILL_HEIGHT_DP),
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        tile.addView(badge, placement);
        return new DurationTile(tile, badge);
    }

    private static final class DurationTileView extends FrameLayout {
        DurationTileView(Context context) { super(context); }
    }

    static DurationBadge durationBadge(Context context, long millis) {
        MeasureFormat format = MeasureFormat.getInstance(context.getResources().getConfiguration().getLocales().get(0),
                MeasureFormat.FormatWidth.NARROW);
        if (millis < MINUTE_MILLIS)
            return new DurationBadge("<" + format.formatMeasures(new Measure(1, MeasureUnit.MINUTE)), millis);

        long minutes = roundHalfUp(millis, MINUTE_MILLIS);
        long hours = roundHalfUp(millis, HOUR_MILLIS);
        Measure measure;
        long lowerBound;
        if (minutes < 60) {
            measure = new Measure(minutes, MeasureUnit.MINUTE);
            lowerBound = Math.max(MINUTE_MILLIS, minutes * MINUTE_MILLIS - MINUTE_MILLIS / 2);
        } else if (hours < 24) {
            measure = new Measure(hours, MeasureUnit.HOUR);
            lowerBound = Math.max(HOUR_MILLIS - MINUTE_MILLIS / 2, hours * HOUR_MILLIS - HOUR_MILLIS / 2);
        } else {
            long days = roundHalfUp(millis, DAY_MILLIS);
            measure = new Measure(days, MeasureUnit.DAY);
            lowerBound = Math.max(DAY_MILLIS - HOUR_MILLIS / 2, days * DAY_MILLIS - DAY_MILLIS / 2);
        }
        // Half-up still displays the current value at the exact boundary.
        return new DurationBadge(format.formatMeasures(measure), millis - lowerBound + 1);
    }

    private static long roundHalfUp(long millis, long unit) {
        return millis / unit + (millis % unit >= unit / 2 ? 1 : 0);
    }

    static View avatar(Context context, String name) {
        return new ProfileAvatarView(context, ProfileData.empty(name));
    }

    static TextView action(LinearLayout parent, @StringRes int label, Runnable action, boolean primary) {
        TextView button = PersonUi.action(parent, label, action, primary);
        button.setPadding(dp(parent, 12), dp(parent, 10), dp(parent, 12), dp(parent, 10));
        if (action == null) {
            button.setEnabled(false);
            button.setAlpha(.55f);
        }
        return button;
    }

    static void purchaseAction(LinearLayout parent, @StringRes int label, String note, boolean enabled, Runnable purchase) {
        TextView button = action(parent, label, purchase, true);
        Context context = parent.getContext();
        SpannableStringBuilder copy = new SpannableStringBuilder(button.getText()).append('\n');
        int noteStart = copy.length();
        copy.append(note);
        copy.setSpan(new RelativeSizeSpan(0.9f), noteStart, copy.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        copy.setSpan(new ForegroundColorSpan(context.getColor(R.color.text_muted)),
                noteStart, copy.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        button.setText(copy);
        button.setEnabled(enabled);
        button.setTextColor(context.getColor(enabled ? R.color.text_primary : R.color.text_secondary));
        button.setTag("points_purchase_action");
    }

    static TextView rowAction(LinearLayout card, LinearLayout row, @StringRes int label,
            Runnable action, boolean primary) {
        if (row.getContext().getResources().getConfiguration().fontScale > 1.25f)
            return action(card, label, action, primary);
        TextView button = action(row, label, action, primary);
        button.setMinimumWidth(dp(row, 48));
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) button.getLayoutParams();
        params.width = ViewGroup.LayoutParams.WRAP_CONTENT;
        params.topMargin = 0;
        params.bottomMargin = 0;
        params.setMarginStart(dp(row, 8));
        button.setLayoutParams(params);
        return button;
    }

    static LinearLayout twoActions(LinearLayout parent, @StringRes int firstLabel, Runnable first,
            @StringRes int secondLabel, Runnable second, boolean secondPrimary) {
        Context context = parent.getContext();
        LinearLayout row = new LinearLayout(context);
        boolean stacked = context.getResources().getConfiguration().fontScale > 1.25f;
        row.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        TextView firstButton = action(row, firstLabel, first, false);
        TextView secondButton = action(row, secondLabel, second, secondPrimary);
        if (!stacked) {
            equalWidth(row, firstButton, false);
            equalWidth(row, secondButton, true);
        }
        return row;
    }

    private static void equalWidth(LinearLayout row, View button, boolean after) {
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) button.getLayoutParams();
        params.width = 0;
        params.weight = 1;
        if (after) params.setMarginStart(dp(row, 10));
        button.setLayoutParams(params);
    }

    static String targetNames(Context context, List<String> targets, Map<String, String> options) {
        List<String> labels = new ArrayList<>();
        for (String target : targets) {
            String label = options.getOrDefault(target, context.getString(R.string.points_missing_target));
            if (!labels.contains(label)) labels.add(label);
        }
        return TextUtils.join(", ", labels);
    }

    static String effectSummary(Context context, Item item, ViewState state) {
        return switch (item.effect()) {
            case CUSTOM -> "";
            case TIMED_EFFECT -> context.getString(R.string.points_effect_timed_summary, effectDuration(context, item.minutes()));
            case APP_TIME -> context.getString(R.string.points_effect_app_time_summary,
                    targetNames(context, item.targets(), state.apps()), item.minutes());
            case FEATURE_PAUSE -> context.getString(R.string.points_effect_features_summary,
                    targetNames(context, item.targets(), state.features()), item.minutes());
            case SESSION_PAUSE -> context.getString(R.string.points_effect_session_summary, item.minutes());
            case TASK_FORGIVENESS -> context.getString(R.string.points_effect_forgive_summary);
        };
    }

    static TextView effectExpiryLine(LinearLayout parent) {
        Context context = parent.getContext();
        TextView line = PersonUi.text(parent, "", false);
        UiIdentity.textSize(line, R.dimen.ui_text_label);
        line.setTextColor(context.getColor(R.color.text_muted));
        line.setPadding(0, dp(parent, 3), 0, 0);
        android.graphics.drawable.Drawable clock = context.getDrawable(R.drawable.ic_overview_clock).mutate();
        clock.setTint(context.getColor(R.color.text_muted));
        clock.setBounds(0, 0, dp(parent, 14), dp(parent, 14));
        line.setCompoundDrawablesRelative(clock, null, null, null);
        line.setCompoundDrawablePadding(dp(parent, 6));
        return line;
    }

    static String effectExpiry(Context context, long remainingMillis) {
        long minutes = 1 + (remainingMillis - 1) / 60_000;
        return context.getString(R.string.points_effect_expires_in, effectDuration(context, minutes));
    }

    private static String effectDuration(Context context, long minutes) {
        MeasureFormat format = MeasureFormat.getInstance(context.getResources().getConfiguration().getLocales().get(0),
                MeasureFormat.FormatWidth.SHORT);
        long hours = minutes / 60;
        if (hours == 0) return format.formatMeasures(new Measure(minutes, MeasureUnit.MINUTE));
        boolean days = hours >= 24;
        String first = format.formatMeasures(new Measure(days ? hours / 24 : hours,
                days ? MeasureUnit.DAY : MeasureUnit.HOUR));
        long remainder = days ? hours % 24 : minutes % 60;
        if (remainder == 0) return first;
        String second = format.formatMeasures(new Measure(remainder, days ? MeasureUnit.HOUR : MeasureUnit.MINUTE));
        return context.getString(R.string.points_effect_duration_parts, first, second);
    }

    static int dp(View view, int value) {
        return PersonUi.dp(view.getContext(), value);
    }
}
