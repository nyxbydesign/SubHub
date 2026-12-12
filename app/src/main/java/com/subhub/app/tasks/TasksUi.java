package com.subhub.app.tasks;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.content.res.ColorStateList;
import android.graphics.drawable.RotateDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Space;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import com.subhub.app.R;
import com.subhub.app.people.OverviewUi;
import com.subhub.app.people.PersonUi;
import com.subhub.app.util.UiIdentity;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Task cards share the role pages' surfaces, type scale and touch targets. */
final class TasksUi {
    private TasksUi() { }

    static void occurrenceHeader(LinearLayout card, TaskEngine.Occurrence occurrence, TaskDefinition task, int statusLabel) {
        occurrenceHeader(card, occurrence, task, statusLabel, null, false);
    }

    static void occurrenceHeader(LinearLayout card, TaskEngine.Occurrence occurrence, TaskDefinition task, int statusLabel,
            String reward, boolean rewardAvailable) {
        Context context = card.getContext();
        TextView title;
        if (reward == null) {
            title = PersonUi.text(card, task.title, true);
            title.setTextSize(24);
        } else {
            title = titleWithReward(card, occurrence.id, task.title, reward, 24, rewardAvailable);
            title.setMaxLines(Integer.MAX_VALUE);
            title.setEllipsize(null);
        }
        ViewCompat.setAccessibilityHeading(title, true);
        String schedule = scheduleWindow(context, task, occurrence.date);
        if (task.recurring()) {
            schedule = context.getString(R.string.tasks_window_with_days, schedule, scheduleDays(context, task.weekdays));
        }
        TextView window = statusLabel != 0
                ? inlineTiming(card, occurrence.id, statusLabel == R.string.tasks_late ? null : context.getString(statusLabel),
                        schedule, "task_detail_status:" + occurrence.id, statusLabel == R.string.tasks_late)
                : PersonUi.text(card, schedule, false);
        window.setTag("task_window:" + occurrence.id);
        window.setTextColor(context.getColor(R.color.accent_text));
        window.setTypeface(null, Typeface.BOLD);
        if (!task.text.isEmpty()) {
            divider(card);
            PersonUi.text(card, task.text, false);
        }
    }

    static String scheduleWindow(Context context, TaskDefinition task, LocalDate date) {
        ZonedDateTime start = task.start(date).atZone(task.zone);
        DateTimeFormatter dateTime = shortDateTime(context);
        String startLabel = dateTime.format(start);
        if (!task.hasDeadline()) return context.getString(R.string.tasks_starts_no_deadline, startLabel);

        ZonedDateTime end = task.end(date).atZone(task.zone);
        DateTimeFormatter endFormat = start.toLocalDate().equals(end.toLocalDate())
                ? DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(dateTime.getLocale()) : dateTime;
        return context.getString(R.string.tasks_window, startLabel, endFormat.format(end));
    }

    static String submissionTime(Context context, TaskDefinition task, long timestamp) {
        return shortDateTime(context).withZone(task.zone).format(Instant.ofEpochMilli(timestamp));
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

    record DayProgress(int completed, int total) { }

    static void week(LinearLayout parent, LocalDate first, LocalDate selected,
            LocalDate today, LocalDate earliestWeek, Map<LocalDate, DayProgress> progress, Consumer<LocalDate> open) {
        Context context = parent.getContext();
        Locale locale = context.getResources().getConfiguration().getLocales().get(0);
        DateTimeFormatter dateLabel = DateTimeFormatter.ofPattern("EEE d", locale);
        DateTimeFormatter accessibleDate = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale);
        LinearLayout card = PersonUi.card(parent);
        card.setTag("tasks_week");
        ViewCompat.setAccessibilityPaneTitle(card, context.getString(R.string.tasks_week));
        LinearLayout header = PersonUi.column(context);
        header.setTag("tasks_selected_day");
        TextView title = OverviewUi.text(context, context.getString(R.string.tasks_selected_day), 18, true);
        ViewCompat.setAccessibilityHeading(title, true);
        header.addView(title);
        TextView selectedDate = OverviewUi.text(context, accessibleDate.format(selected), 14, false);
        selectedDate.setTag("tasks_selected_date");
        LinearLayout.LayoutParams dateSize = new LinearLayout.LayoutParams(-1, -2);
        dateSize.topMargin = PersonUi.dp(context, 4);
        header.addView(selectedDate, dateSize);
        LinearLayout.LayoutParams headerSize = new LinearLayout.LayoutParams(-1, -2);
        headerSize.bottomMargin = PersonUi.dp(context, 8);
        card.addView(header, headerSize);
        weekNavigation(card, first, selected, today, earliestWeek, open);
        var config = context.getResources().getConfiguration();
        boolean wrap = config.screenWidthDp < 378 || config.fontScale >= 1.3f;
        LinearLayout strip = null;
        for (int day = 0; day < 7; day++) {
            if (day == 0 || wrap && day == 4) {
                strip = new LinearLayout(context);
                card.addView(strip, new LinearLayout.LayoutParams(-1, -2));
            }
            LocalDate date = first.plusDays(day);
            DayProgress count = progress.getOrDefault(date, new DayProgress(0, 0));
            LinearLayout control = PersonUi.column(context);
            control.setTag("tasks_date:" + date);
            control.setGravity(Gravity.CENTER);
            control.setMinimumHeight(PersonUi.dp(context, 54));
            control.setBackgroundResource(R.drawable.bg_tasks_day);
            control.setSelected(date.equals(selected));
            control.setContentDescription(context.getString(R.string.tasks_day_progress_description,
                    accessibleDate.format(date), count.completed(), count.total()));
            TextView label = OverviewUi.text(context, dateLabel.format(date), 11, true);
            label.setMaxLines(1);
            label.setEllipsize(TextUtils.TruncateAt.END);
            label.setGravity(Gravity.CENTER);
            label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            control.addView(label, new LinearLayout.LayoutParams(-1, -2));
            TextView ratio = OverviewUi.text(context, context.getString(R.string.tasks_day_progress,
                    count.completed(), count.total()), 13, true);
            ratio.setTag("tasks_date_progress:" + date);
            ratio.setTextColor(context.getColor(count.total() > 0 || date.equals(selected)
                    ? R.color.accent_text : R.color.text_muted));
            ratio.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams ratioSize = new LinearLayout.LayoutParams(-2, -2);
            ratioSize.topMargin = PersonUi.dp(context, 4);
            control.addView(ratio, ratioSize);
            UiIdentity.bindClick(control, () -> open.accept(date));
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
            size.setMarginStart(PersonUi.dp(context, 2));
            size.setMarginEnd(PersonUi.dp(context, 2));
            size.topMargin = PersonUi.dp(context, 2);
            size.bottomMargin = PersonUi.dp(context, 2);
            strip.addView(control, size);
        }
    }

    private static void weekNavigation(LinearLayout card, LocalDate first, LocalDate selected, LocalDate today,
            LocalDate earliestWeek, Consumer<LocalDate> open) {
        boolean previous = first.isAfter(earliestWeek);
        boolean next = first.isBefore(today.minusDays(today.getDayOfWeek().getValue() - 1L));
        boolean showToday = !selected.equals(today);
        if (!previous && !next && !showToday) return;

        Context context = card.getContext();
        LinearLayout controls = new LinearLayout(context);
        controls.setTag("tasks_week_navigation");
        controls.setGravity(Gravity.CENTER_VERTICAL);
        int size = PersonUi.dp(context, 48);
        boolean rtl = context.getResources().getConfiguration().getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        if (previous) controls.addView(weekArrow(context, R.string.tasks_previous_week, "tasks_previous_week",
                !rtl, () -> open.accept(first.minusDays(1))));
        else controls.addView(new Space(context), new LinearLayout.LayoutParams(size, 0));

        LinearLayout.LayoutParams center = new LinearLayout.LayoutParams(0, -2, 1);
        center.setMarginStart(PersonUi.dp(context, 8));
        center.setMarginEnd(PersonUi.dp(context, 8));
        if (showToday) {
            TextView jumpToday = OverviewUi.text(context, context.getString(R.string.tasks_today), 14, true);
            jumpToday.setGravity(Gravity.CENTER);
            jumpToday.setMinimumHeight(size);
            jumpToday.setTextColor(context.getColor(R.color.background));
            jumpToday.setBackgroundResource(R.drawable.bg_tasks_week_control);
            jumpToday.setTag("tasks_jump_today");
            jumpToday.setFocusable(true);
            jumpToday.setOnClickListener(v -> open.accept(today));
            controls.addView(jumpToday, center);
        } else {
            controls.addView(new Space(context), center);
        }

        if (next) controls.addView(weekArrow(context, R.string.tasks_next_week, "tasks_next_week",
                rtl, () -> open.accept(first.plusWeeks(1))));
        else controls.addView(new Space(context), new LinearLayout.LayoutParams(size, 0));

        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(-1, -2);
        placement.bottomMargin = PersonUi.dp(context, 6);
        card.addView(controls, placement);
    }

    private static ImageButton weekArrow(Context context, int label, String tag, boolean reversed, Runnable action) {
        ImageButton button = iconButton(context, R.drawable.ic_overview_chevron, context.getString(label), action);
        button.setBackgroundResource(R.drawable.bg_tasks_week_control);
        button.setImageTintList(ColorStateList.valueOf(context.getColor(R.color.background)));
        button.setTag(tag);
        if (reversed) rotateArrow(button);
        return button;
    }

    private static void rotateArrow(ImageButton button) {
        // Keep the touch target's coordinate transform identical in both layout directions.
        RotateDrawable arrow = new RotateDrawable();
        arrow.setDrawable(button.getDrawable());
        arrow.setFromDegrees(180f);
        arrow.setToDegrees(180f);
        button.setImageDrawable(arrow);
        button.setImageLevel(10_000);
    }

    static TextView titleWithReward(LinearLayout parent, String id, String label, String reward, int size,
            boolean available) {
        Context context = parent.getContext();
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        parent.addView(row, new LinearLayout.LayoutParams(-2, -2));
        TextView title = OverviewUi.text(context, label, size, true);
        title.setTag("task_title:" + id);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(title, new LinearLayout.LayoutParams(-2, -2, 1));
        if (reward != null) {
            TextView points = inlineBadge(row, reward);
            points.setTag("task_points:" + id);
            points.setTextSize(11);
            points.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_points_star, 0, 0, 0);
            int iconSize = PersonUi.dp(context, 12);
            android.graphics.drawable.Drawable star = points.getCompoundDrawablesRelative()[0];
            star.setBounds(0, 0, iconSize, iconSize);
            if (!available) {
                points.setTextColor(context.getColor(R.color.tasks_reward_unavailable_text));
                points.setBackgroundTintList(ColorStateList.valueOf(
                        context.getColor(R.color.tasks_reward_unavailable_surface)));
                ViewCompat.setStateDescription(points, context.getString(R.string.tasks_reward_unavailable));
            }
            star.setTint(points.getCurrentTextColor());
            points.setCompoundDrawablesRelative(star, null, null, null);
            points.setCompoundDrawablePadding(PersonUi.dp(context, 4));
        }
        return title;
    }

    static void tile(LinearLayout row, int icon, boolean done) {
        Context context = row.getContext();
        int size = PersonUi.dp(context, 38);
        int inset = PersonUi.dp(context, 9);
        ImageView image = new ImageView(context);
        image.setImageResource(icon);
        image.setImageTintList(ColorStateList.valueOf(context.getColor(done ? R.color.control_checked_text : R.color.accent_text)));
        image.setPadding(inset, inset, inset, inset);
        image.setBackgroundResource(done ? R.drawable.bg_tasks_done_tile : R.drawable.bg_tasks_badge);
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(size, size);
        placement.setMarginEnd(PersonUi.dp(context, 10));
        row.addView(image, placement);
    }

    static void cardTiming(LinearLayout copy, String id, String status, String timing, boolean late) {
        if (status != null || late) {
            inlineTiming(copy, id, status, timing, "task_preview_status:" + id, late)
                    .setTag("task_preview_timing:" + id);
            return;
        }
        TextView detail = OverviewUi.text(copy.getContext(), timing, 13, false);
        detail.setTag("task_preview_timing:" + id);
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(-2, -2);
        placement.topMargin = PersonUi.dp(copy.getContext(), 4);
        copy.addView(detail, placement);
    }

    static void prominentAction(TextView button) {
        Context context = button.getContext();
        button.setBackgroundResource(R.drawable.bg_tasks_primary);
        button.setTextColor(new ColorStateList(new int[][] { {-android.R.attr.state_enabled}, {} },
                new int[] {context.getColor(R.color.text_muted), context.getColor(R.color.background)}));
    }

    /** Keeps Save above the shared navigation while a schedule editor is on screen. */
    static final class ScheduleFooter {
        private final View scroll, content, navigation;
        private final FrameLayout root;
        private final Window window;
        private final LinearLayout bar;
        private final View.OnLayoutChangeListener railLayout;
        private final int oldMargin, oldPadding, oldNavigation, oldSoftInputAdjust;

        ScheduleFooter(Activity activity) {
            scroll = activity.findViewById(R.id.role_page_scroll);
            content = activity.findViewById(R.id.role_page_content);
            navigation = activity.findViewById(R.id.bottom_navigation);
            root = (FrameLayout) scroll.getParent();
            window = activity.getWindow();
            oldMargin = scrollSize().bottomMargin;
            oldPadding = content.getPaddingBottom();
            oldNavigation = navigation.getVisibility();
            oldSoftInputAdjust = window.getAttributes().softInputMode & WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST;

            bar = PersonUi.column(activity);
            bar.setTag("tasks_save_footer");
            bar.setBackgroundColor(activity.getColor(R.color.background));
            int margin = activity.getResources().getDimensionPixelSize(R.dimen.page_margin);
            bar.setPaddingRelative(margin, 0, margin, 0);
            railLayout = (view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                    updateViewport(ViewCompat.getRootWindowInsets(root));
            bar.addOnLayoutChangeListener(railLayout);
            navigation.addOnLayoutChangeListener(railLayout);
            ViewCompat.setOnApplyWindowInsetsListener(bar, (view, insets) -> {
                updateViewport(insets);
                return insets;
            });
            root.addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
            setSoftInputAdjust(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            updateViewport(ViewCompat.getRootWindowInsets(root));
            ViewCompat.requestApplyInsets(bar);
        }

        LinearLayout actions() { return bar; }
        void refresh() { updateViewport(ViewCompat.getRootWindowInsets(root)); }

        void close() {
            navigation.removeOnLayoutChangeListener(railLayout);
            root.removeView(bar);
            navigation.setVisibility(oldNavigation);
            setBottomMargin(oldMargin);
            setBottomPadding(oldPadding);
            setSoftInputAdjust(oldSoftInputAdjust);
        }

        private void updateViewport(WindowInsetsCompat insets) {
            int keyboard = insets != null && insets.isVisible(WindowInsetsCompat.Type.ime())
                    ? insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                            - insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()).bottom
                    : 0;
            boolean typing = keyboard > 0;
            bar.setVisibility(typing ? View.INVISIBLE : View.VISIBLE);
            if (oldNavigation == View.VISIBLE) navigation.setVisibility(typing ? View.INVISIBLE : View.VISIBLE);
            int rail = 0;
            if (oldNavigation == View.VISIBLE) {
                FrameLayout.LayoutParams size = (FrameLayout.LayoutParams) navigation.getLayoutParams();
                rail = size.bottomMargin + Math.max(navigation.getHeight(),
                        root.getResources().getDimensionPixelSize(R.dimen.bottom_nav_height));
            }
            FrameLayout.LayoutParams barSize = (FrameLayout.LayoutParams) bar.getLayoutParams();
            if (barSize.bottomMargin != rail) {
                barSize.bottomMargin = rail;
                bar.setLayoutParams(barSize);
            }
            setBottomPadding(root.getResources().getDimensionPixelSize(R.dimen.page_content_tail_gap));
            setBottomMargin(typing ? keyboard : bar.getHeight() + rail);
        }

        private FrameLayout.LayoutParams scrollSize() { return (FrameLayout.LayoutParams) scroll.getLayoutParams(); }

        private void setBottomMargin(int margin) {
            FrameLayout.LayoutParams size = scrollSize();
            if (size.bottomMargin == margin) return;
            size.bottomMargin = margin;
            scroll.setLayoutParams(size);
        }

        private void setBottomPadding(int padding) {
            if (content.getPaddingBottom() != padding)
                content.setPaddingRelative(content.getPaddingStart(), content.getPaddingTop(), content.getPaddingEnd(), padding);
        }

        private void setSoftInputAdjust(int adjust) {
            int current = window.getAttributes().softInputMode;
            int requested = (current & ~WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST) | adjust;
            if (requested != current) window.setSoftInputMode(requested);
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
        previewTiming(copy, id, status, timing, false);
    }

    static void previewTiming(LinearLayout copy, String id, String status, String timing, boolean late) {
        inlineTiming(copy, id, status, timing, "task_preview_status:" + id, late)
                .setTag("task_preview_timing:" + id);
    }

    private static TextView inlineTiming(LinearLayout parent, String id, String status, String timing,
            String badgeTag, boolean late) {
        LinearLayout row = new InlineTiming(parent.getContext());
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        statusPills(row, id, status, badgeTag, late);
        TextView date = OverviewUi.text(parent.getContext(), timing, 13, false);
        row.addView(date, new LinearLayout.LayoutParams(-2, -2));
        return date;
    }

    static void statusPills(LinearLayout parent, String id, String status, String badgeTag, boolean late) {
        LinearLayout pills = parent;
        if (late && status != null) {
            pills = new LinearLayout(parent.getContext());
            pills.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            parent.addView(pills, new LinearLayout.LayoutParams(-2, -2));
        }
        if (late) addStatusPill(pills, parent.getContext().getString(R.string.tasks_late),
                "task_late:" + id, false);
        if (status != null) addStatusPill(pills, status, badgeTag, late);
    }

    private static void addStatusPill(LinearLayout row, String text, String tag, boolean spaced) {
        TextView pill = badge(row, text);
        pill.setTag(tag);
        LinearLayout.LayoutParams size = (LinearLayout.LayoutParams) pill.getLayoutParams();
        size.topMargin = 0;
        size.bottomMargin = 0;
        if (spaced) size.setMarginStart(PersonUi.dp(row.getContext(), 4));
    }

    /** Keep the badge beside the date unless the date needs more than two lines at that width. */
    private static final class InlineTiming extends LinearLayout {
        private final int inlineGap, stackedGap;

        InlineTiming(Context context) {
            super(context);
            inlineGap = PersonUi.dp(context, 8);
            stackedGap = PersonUi.dp(context, 4);
            setPadding(0, stackedGap, 0, 0);
            setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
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
