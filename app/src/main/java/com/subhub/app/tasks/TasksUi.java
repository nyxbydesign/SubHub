package com.subhub.app.tasks;

import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import com.subhub.app.R;
import com.subhub.app.people.OverviewUi;
import com.subhub.app.people.PersonUi;
import com.subhub.app.util.UiIdentity;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/** Task cards share the role pages' surfaces, type scale and touch targets. */
final class TasksUi {
    private TasksUi() { }

    static void occurrenceHeader(LinearLayout card, TaskEngine.Occurrence occurrence, TaskDefinition task, int statusLabel) {
        Context context = card.getContext();
        TextView title = PersonUi.text(card, task.title, true);
        title.setTextSize(24);
        ViewCompat.setAccessibilityHeading(title, true);
        boolean inline = statusLabel != 0 && switch (occurrence.status) {
            case ACTIVE, SCHEDULED, TIMED_OUT, CANCELLED -> true;
            default -> false;
        };
        if (statusLabel != 0 && !inline) badge(card, context.getString(statusLabel));

        ZonedDateTime start = task.start(occurrence.date).atZone(task.zone);
        ZonedDateTime end = task.end(occurrence.date).atZone(task.zone);
        DateTimeFormatter dateTime = shortDateTime(context);
        DateTimeFormatter endFormat = start.toLocalDate().equals(end.toLocalDate())
                ? DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(dateTime.getLocale()) : dateTime;
        String schedule = context.getString(R.string.tasks_window, dateTime.format(start), endFormat.format(end));
        if (task.recurring()) {
            schedule = context.getString(R.string.tasks_window_with_days, schedule, scheduleDays(context, task.weekdays));
        }
        TextView window = inline
                ? inlineTiming(card, context.getString(statusLabel), schedule, "task_detail_status:" + occurrence.id)
                : PersonUi.text(card, schedule, false);
        window.setTag("task_window:" + occurrence.id);
        window.setTextColor(context.getColor(R.color.accent_text));
        window.setTypeface(null, Typeface.BOLD);
        if (!task.text.isEmpty()) {
            divider(card);
            PersonUi.text(card, task.text, false);
        }
    }

    static DateTimeFormatter shortDateTime(Context context) {
        return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
                .withLocale(context.getResources().getConfiguration().getLocales().get(0));
    }

    static String scheduleDays(Context context, Set<DayOfWeek> weekdays) {
        if (weekdays.size() == DayOfWeek.values().length) return context.getString(R.string.tasks_all_week);
        if (weekdays.equals(EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY))) {
            return context.getString(R.string.tasks_weekdays_label);
        }
        if (weekdays.equals(EnumSet.range(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY))
                || weekdays.equals(EnumSet.range(DayOfWeek.FRIDAY, DayOfWeek.SUNDAY))) {
            return context.getString(R.string.tasks_weekends);
        }

        String[] labels = context.getResources().getStringArray(R.array.tasks_weekdays);
        ArrayList<String> days = new ArrayList<>();
        for (DayOfWeek day : DayOfWeek.values()) if (weekdays.contains(day)) days.add(labels[day.getValue() - 1]);
        return String.join(" · ", days);
    }

    static DateTimeFormatter shortTime(Context context) {
        return DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
                .withLocale(context.getResources().getConfiguration().getLocales().get(0));
    }

    static ImageButton iconButton(Context context, int icon, CharSequence label, Runnable action) {
        ImageButton button = new ImageButton(context);
        button.setImageResource(icon);
        button.setImageTintList(android.content.res.ColorStateList.valueOf(context.getColor(R.color.accent_text)));
        android.util.TypedValue selectable = new android.util.TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, selectable, true))
            button.setBackgroundResource(selectable.resourceId);
        button.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        int inset = PersonUi.dp(context, 12);
        button.setPadding(inset, inset, inset, inset);
        button.setContentDescription(label);
        androidx.appcompat.widget.TooltipCompat.setTooltipText(button, label);
        button.setSaveEnabled(false);
        button.setOnClickListener(v -> action.run());
        int size = PersonUi.dp(context, 48);
        button.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return button;
    }

    static void week(LinearLayout parent, LocalDate first, LocalDate selected, Set<LocalDate> marked,
            Consumer<LocalDate> open) {
        Context context = parent.getContext();
        Locale locale = context.getResources().getConfiguration().getLocales().get(0);
        DateTimeFormatter dateLabel = DateTimeFormatter.ofPattern("EEE d", locale);
        DateTimeFormatter accessibleDate = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale);
        LinearLayout card = PersonUi.card(parent);
        card.setTag("tasks_week");
        card.setPadding(PersonUi.dp(context, 6), PersonUi.dp(context, 6),
                PersonUi.dp(context, 6), PersonUi.dp(context, 6));
        ViewCompat.setAccessibilityPaneTitle(card, context.getString(R.string.tasks_week));
        var config = context.getResources().getConfiguration();
        boolean wrap = config.screenWidthDp < 395 || config.fontScale >= 1.25f;
        LinearLayout strip = null;
        for (int day = 0; day < 7; day++) {
            if (day == 0 || wrap && day == 4) {
                strip = new LinearLayout(context);
                card.addView(strip, new LinearLayout.LayoutParams(-1, -2));
            }
            LocalDate date = first.plusDays(day);
            TextView control = OverviewUi.text(context, dateLabel.format(date), 12, true);
            control.setTag("tasks_date:" + date);
            control.setGravity(Gravity.CENTER);
            control.setMinimumHeight(PersonUi.dp(context, 48));
            control.setBackgroundResource(R.drawable.bg_choice_card);
            control.setSelected(date.equals(selected));
            control.setTextColor(context.getColor(marked.contains(date) || date.equals(selected)
                    ? R.color.accent_text : R.color.text_secondary));
            control.setContentDescription(marked.contains(date)
                    ? context.getString(R.string.tasks_day_has_tasks, accessibleDate.format(date)) : accessibleDate.format(date));
            UiIdentity.bindClick(control, () -> open.accept(date));
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
            size.setMarginStart(PersonUi.dp(context, 2));
            size.setMarginEnd(PersonUi.dp(context, 2));
            size.topMargin = PersonUi.dp(context, 2);
            size.bottomMargin = PersonUi.dp(context, 2);
            strip.addView(control, size);
        }
    }

    static void weekdays(LinearLayout outer, Set<DayOfWeek> selected, DayOfWeek today) {
        Context context = outer.getContext();
        LinearLayout row = new LinearLayout(context);
        row.setTag("tasks_repeat_days");
        row.setContentDescription(scheduleDays(context, selected));
        outer.addView(row, new LinearLayout.LayoutParams(-1, -2));
        String[] dayNames = context.getResources().getStringArray(R.array.tasks_weekdays);
        for (DayOfWeek day : DayOfWeek.values()) {
            String name = dayNames[day.getValue() - 1];
            int first = name.offsetByCodePoints(0, 1);
            TextView mark = OverviewUi.text(context, name.substring(0, first), 11, true);
            mark.setGravity(Gravity.CENTER);
            mark.setMinimumHeight(PersonUi.dp(context, 27));
            mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            if (selected.contains(day)) {
                mark.setBackgroundResource(day == today ? R.drawable.bg_role_primary : R.drawable.bg_tasks_badge);
                // The large action background has its own insets. These compact weekday marks supply theirs.
                mark.setPadding(0, PersonUi.dp(context, 3), 0, PersonUi.dp(context, 3));
                mark.setTextColor(context.getColor(R.color.accent_text));
            } else mark.setTextColor(context.getColor(R.color.text_secondary));
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
            size.setMarginEnd(PersonUi.dp(context, 3));
            row.addView(mark, size);
        }
    }

    static LinearLayout requestHeading(LinearLayout card) {
        Context context = card.getContext();
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
        TextView title = PersonUi.text(row, context.getString(R.string.tasks_submission_heading), true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        ViewCompat.setAccessibilityHeading(title, true);
        return row;
    }

    static void divider(LinearLayout card) {
        Context context = card.getContext();
        android.view.View line = new android.view.View(context);
        line.setBackgroundColor(context.getColor(R.color.outline_subtle));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, PersonUi.dp(context, 1));
        size.topMargin = PersonUi.dp(context, 6);
        size.bottomMargin = PersonUi.dp(context, 6);
        card.addView(line, size);
    }

    static TextView inlineBadge(LinearLayout row, CharSequence label) {
        TextView badge = badge(row, label);
        LinearLayout.LayoutParams size = (LinearLayout.LayoutParams) badge.getLayoutParams();
        size.setMarginStart(PersonUi.dp(row.getContext(), 8));
        size.topMargin = 0;
        size.bottomMargin = 0;
        badge.setMaxWidth(PersonUi.dp(row.getContext(), 112));
        badge.setLayoutParams(size);
        return badge;
    }

    static void previewTiming(LinearLayout copy, String id, String status, String timing) {
        inlineTiming(copy, status, timing, "task_preview_status:" + id).setTag("task_preview_timing:" + id);
    }

    private static TextView inlineTiming(LinearLayout parent, String status, String timing, String badgeTag) {
        LinearLayout row = new InlineTiming(parent.getContext());
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        TextView badge = badge(row, status);
        badge.setTag(badgeTag);
        LinearLayout.LayoutParams badgeSize = (LinearLayout.LayoutParams) badge.getLayoutParams();
        badgeSize.topMargin = 0;
        badgeSize.bottomMargin = 0;
        TextView date = PersonUi.text(row, timing, false);
        date.setPadding(0, 0, 0, 0);
        date.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
        return date;
    }

    /** Keep the badge beside the date unless the date needs more than two lines at that width. */
    private static final class InlineTiming extends LinearLayout {
        private final int inlineGap, stackedGap;

        InlineTiming(Context context) {
            super(context);
            inlineGap = PersonUi.dp(context, 8);
            stackedGap = PersonUi.dp(context, 4);
            setPadding(0, stackedGap, 0, 0);
            setGravity(Gravity.START | Gravity.TOP);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int unconstrained = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            android.view.View badge = getChildAt(0);
            TextView date = (TextView) getChildAt(1);
            badge.measure(unconstrained, unconstrained);
            int dateWidth = MeasureSpec.getSize(widthSpec) - badge.getMeasuredWidth() - inlineGap;
            boolean inline = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED;
            if (!inline && dateWidth > 0) {
                date.measure(MeasureSpec.makeMeasureSpec(dateWidth, MeasureSpec.AT_MOST), unconstrained);
                inline = date.getLineCount() <= 2;
            }
            setOrientation(inline ? HORIZONTAL : VERTICAL);
            LayoutParams dateSize = (LayoutParams) date.getLayoutParams();
            int start = inline ? inlineGap : 0;
            int top = inline ? 0 : stackedGap;
            if (dateSize.getMarginStart() != start || dateSize.topMargin != top) {
                dateSize.setMarginStart(start);
                dateSize.topMargin = top;
                date.setLayoutParams(dateSize);
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    static void counts(LinearLayout parent, int active, int pending, int scheduled) {
        LinearLayout row = new LinearLayout(parent.getContext());
        row.setTag("tasks_counts");
        row.setPadding(0, PersonUi.dp(parent.getContext(), 12), 0, 0);
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        count(row, active, R.string.tasks_active);
        count(row, pending, R.string.tasks_pending);
        count(row, scheduled, R.string.tasks_scheduled);
    }

    private static void count(LinearLayout row, int number, int label) {
        Context context = row.getContext();
        LinearLayout column = PersonUi.column(context);
        column.setPadding(0, 0, PersonUi.dp(context, 8), 0);
        row.addView(column, new LinearLayout.LayoutParams(0, -2, 1));
        TextView value = PersonUi.text(column, Integer.toString(number), true);
        value.setTextSize(26);
        value.setTextColor(context.getColor(R.color.accent_text));
        ViewCompat.setAccessibilityHeading(value, false);
        TextView caption = PersonUi.text(column, context.getString(label), false);
        caption.setTextSize(12);
        caption.setPadding(0, 0, 0, 0);
    }

    static TextView badge(LinearLayout parent, CharSequence label) {
        Context context = parent.getContext();
        TextView value = new TextView(context);
        value.setText(label);
        value.setTextSize(12);
        value.setTypeface(null, Typeface.BOLD);
        value.setTextColor(context.getColor(R.color.accent_text));
        value.setBackgroundResource(R.drawable.bg_tasks_badge);
        value.setPadding(PersonUi.dp(context, 10), PersonUi.dp(context, 5),
                PersonUi.dp(context, 10), PersonUi.dp(context, 5));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-2, -2);
        size.topMargin = PersonUi.dp(context, 8);
        size.bottomMargin = PersonUi.dp(context, 8);
        parent.addView(value, size);
        return value;
    }

    static void empty(LinearLayout parent, int label) {
        LinearLayout card = PersonUi.card(parent);
        card.setPadding(PersonUi.dp(parent.getContext(), 20), PersonUi.dp(parent.getContext(), 28),
                PersonUi.dp(parent.getContext(), 20), PersonUi.dp(parent.getContext(), 28));
        android.widget.ImageView icon = new android.widget.ImageView(parent.getContext());
        icon.setImageResource(R.drawable.ic_nav_tasks);
        icon.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(PersonUi.dp(parent.getContext(), 32),
                PersonUi.dp(parent.getContext(), 32));
        size.gravity = Gravity.CENTER_HORIZONTAL;
        size.bottomMargin = PersonUi.dp(parent.getContext(), 12);
        card.addView(icon, size);
        PersonUi.text(card, parent.getContext().getString(label), true).setGravity(Gravity.CENTER);
    }
}
