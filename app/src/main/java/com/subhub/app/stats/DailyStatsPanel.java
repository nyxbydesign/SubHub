package com.subhub.app.stats;

import android.content.Context;
import android.graphics.*;
import android.os.Bundle;
import android.view.*;
import android.widget.*;

import com.subhub.app.R;
import com.subhub.app.penance.WalletCurrency;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.WeekFields;
import java.util.*;

/** Daily activity chart and calendar, also reused by the compact Home summary. */
public final class DailyStatsPanel extends LinearLayout {
    private static final String[] METRICS = {
        "service_ms",
        "censors",
        "limits_ms",
        "limit_stops",
        "whispers",
        "popups",
        "photos",
        "videos",
        "assessed_EUR",
        "assessed_USD",
        "paid_EUR",
        "paid_USD"
    };
    private static final int[] LABELS = {
        R.string.daily_service,
        R.string.daily_censors,
        R.string.daily_limits_time,
        R.string.daily_limits_stops,
        R.string.daily_whispers,
        R.string.daily_popups,
        R.string.daily_photos,
        R.string.daily_videos,
        R.string.daily_assessed_eur,
        R.string.daily_assessed_usd,
        R.string.daily_paid_eur,
        R.string.daily_paid_usd
    };
    public interface Source {
        DailyData load(String first, String last) throws Exception;
        default boolean accessible() { return true; }
        /** Immutable observation identity, or the stable source itself for existing adapters. */
        default Object observationKey() { return this; }
        /** Calendar for that exact observation; existing sources retain their local-calendar behavior. */
        default LocalDate observationDay(Object observation) { return LocalDate.now(); }
        default boolean combined() { return false; }
    }
    private final Source source;
    private final String[] metrics;
    private final int[] labels;
    private final boolean compact;
    private int range = 30, metric, month, year;
    private LocalDate selected;
    private Bundle pendingCalendarState;
    private long rendered;
    private final DailyStatsObservationGate observations = new DailyStatsObservationGate();
    private Map<String, Map<String, Long>> data = Collections.emptyMap();
    private String since;
    private List<Object> renderedInput;
    private final com.subhub.app.util.AsyncUiScope uiData;
    private final String taskKey;
    private final Runnable initialContentChanged;
    private boolean awaitingLocalSnapshot, initialContentReady;

    public DailyStatsPanel(Context context, boolean compact) {
        this(context, compact, null);
    }

    public DailyStatsPanel(Context context, boolean compact, Bundle state) {
        this(context, compact, state, null);
    }
    public DailyStatsPanel(Context context, boolean compact, Bundle state, Source source) {
        this(context, compact, state, source, false, null);
    }

    DailyStatsPanel(Context context, boolean compact, Bundle state, Source source,
            boolean awaitingLocalSnapshot, Runnable initialContentChanged) {
        super(context);
        this.source = source == null ? new LocalDailyStatsSource(context) : source;
        this.awaitingLocalSnapshot = awaitingLocalSnapshot;
        this.initialContentChanged = initialContentChanged;
        metrics = source != null && source.combined() ? DomDailySnapshot.METRICS : METRICS;
        labels = source != null && source.combined() ? new int[] {
                R.string.dom_stats_time, R.string.dom_stats_sessions,
                R.string.daily_assessed_eur, R.string.daily_assessed_usd,
                R.string.daily_paid_eur, R.string.daily_paid_usd
        } : LABELS;
        this.compact = compact;
        if (compact) range = 7;
        uiData = com.subhub.app.util.AsyncUiScope.forContext(context);
        taskKey = "daily-panel:" + System.identityHashCode(this);
        setOrientation(VERTICAL);
        com.subhub.app.util.UiIdentity.cardPadding(this);
        setBackgroundResource(R.drawable.bg_card);
        setId(R.id.daily_statistics_panel);
        restoreState(state);
        if (!awaitingLocalSnapshot) refresh();
    }

    boolean initialContentReady() { return initialContentReady; }

    void presentInitialLocalSnapshot(LocalRetainedStatistics facts) {
        if (!awaitingLocalSnapshot) return;
        awaitingLocalSnapshot = false;
        if (facts == null) showUnavailable();
        else refresh(facts);
    }

    public void save(Bundle state) {
        state.putInt("daily_range", range);
        state.putInt("daily_metric", metric);
        if(selected!=null){
            state.putInt("daily_month", month);
            state.putInt("daily_year", year);
            state.putString("daily_selected", selected.toString());
        }else if(pendingCalendarState!=null){
            for(String key:new String[]{"daily_month","daily_year"})
                if(pendingCalendarState.containsKey(key))state.putInt(key,pendingCalendarState.getInt(key));
            if(pendingCalendarState.containsKey("daily_selected"))state.putString("daily_selected",pendingCalendarState.getString("daily_selected"));
        }
    }

    public void restore(Bundle state) {
        restoreState(state);
        refresh();
    }

    private void restoreState(Bundle state) {
        pendingCalendarState=state==null?null:new Bundle(state);
        selected=null;
        if (state == null) return;
        int requested = state.getInt("daily_range", compact ? 7 : 30);
        range = requested == 7 || requested == 30 || requested == 365 ? requested : 30;
        metric = Math.max(0, Math.min(metrics.length - 1, state.getInt("daily_metric", 0)));
    }

    private void initializeCalendar(LocalDate today) {
        if(selected!=null)return;
        year=today.getYear();month=today.getMonthValue();selected=today;
        Bundle state=pendingCalendarState;pendingCalendarState=null;
        if(state==null)return;
        year = Math.max(1, Math.min(today.getYear(), state.getInt("daily_year", year)));
        month =
                Math.max(
                        1,
                        Math.min(
                                year == today.getYear() ? today.getMonthValue() : 12,
                                state.getInt("daily_month", month)));
        try {
            selected =
                    LocalDate.parse(state.getString("daily_selected", today.toString()));
        } catch (RuntimeException ignored) {
            selected = today;
        }
    }

    public void refreshIfNeeded() {
        if (!awaitingLocalSnapshot && (observations.changed(source.observationKey())
                || android.os.SystemClock.elapsedRealtime() - rendered >= 15000)) refresh();
    }

    public void refresh() {
        if (!awaitingLocalSnapshot) refresh(null);
    }

    private void refresh(LocalRetainedStatistics prepared) {
        rendered = android.os.SystemClock.elapsedRealtime();
        Object observation = source.observationKey();
        observations.requested(observation);
        final LocalDate today;
        try {
            if(!source.accessible())throw new IllegalStateException("Daily observation unavailable");
            today=java.util.Objects.requireNonNull(source.observationDay(observation));
        }catch(RuntimeException unavailable){
            uiData.cancel(taskKey);
            showUnavailable();
            return;
        }
        initializeCalendar(today);
        LocalDate first = range == 365 ? LocalDate.of(year, 1, 1) : today.minusDays(range - 1);
        LocalDate end = range == 365 && year < today.getYear() ? LocalDate.of(year, 12, 31) : today;
        if (prepared != null) {
            // The totals read has already materialized retained history. Only copy this calendar range.
            DailyData loaded;
            try {
                loaded = new DailyData(prepared.since, prepared.range(first.toString(), end.toString()));
            } catch (RuntimeException unavailable) {
                showUnavailable();
                return;
            }
            present(today, first, end, loaded);
            return;
        }
        uiData.load(
                taskKey,
                () -> source.load(first.toString(), end.toString()),
                loaded -> {
                    if (!observations.accepts(observation, source.observationKey(), source.accessible())) {
                        if (!initialContentReady && initialContentChanged != null) showUnavailable();
                        else { renderedInput = null; removeAllViews(); }
                        return;
                    }
                    present(today, first, end, loaded);
                },
                failure -> {
                    if (!java.util.Objects.equals(observation, source.observationKey())) return;
                    showUnavailable();
                });
    }

    private void present(LocalDate today, LocalDate first, LocalDate end, DailyData loaded) {
        since = loaded.since;
        data = loaded.days;
        render(today, first, end);
        settleInitialContent();
    }

    private void showUnavailable() {
        renderedInput = null;
        data = Collections.emptyMap();
        since = null;
        removeAllViews();
        label(this, getContext().getString(R.string.daily_unavailable), 14, true);
        settleInitialContent();
    }

    private void settleInitialContent() {
        if (initialContentReady) return;
        initialContentReady = true;
        if (initialContentChanged != null) initialContentChanged.run();
    }

    private void render(LocalDate today, LocalDate first, LocalDate end) {
        Map<String, Map<String, Long>> values = new TreeMap<>();
        for (Map.Entry<String, Map<String, Long>> day : data.entrySet())
            values.put(day.getKey(), new TreeMap<>(day.getValue()));
        List<Object> input = Arrays.asList(today, first, end, range, metric, year, month, selected, since, values);
        if (input.equals(renderedInput) && getChildCount() > 0) return;
        renderedInput = input;
        removeAllViews();
        if (compact) {
            label(this, getContext().getString(R.string.daily_today), 18, false)
                    .setTypeface(null, Typeface.BOLD);
            calendar(first, today, today, true, today);
            TextView summary =
                    label(
                            this,
                            getContext()
                                    .getString(
                                            R.string.daily_compact_summary,
                                            format("service_ms", value(today, "service_ms")),
                                            value(today, "censors")),
                            14,
                            true);
            summary.setId(R.id.daily_day_summary);
            action(
                            this,
                            getContext().getString(R.string.daily_open),
                            () ->
                                    getContext()
                                            .startActivity(
                                                    new android.content.Intent(
                                                            getContext(), StatsActivity.class)))
                    .setId(R.id.daily_open_statistics);
            return;
        }
        TextView heading = label(this, getContext().getString(R.string.daily_activity), 16, false);
        heading.setTypeface(null, Typeface.BOLD);
        com.subhub.app.util.UiIdentity.sectionIcon(heading, R.drawable.ic_nav_stats);
        androidx.core.view.ViewCompat.setAccessibilityHeading(heading, true);
        LinearLayout ranges = new LinearLayout(getContext());
        addView(ranges, new LayoutParams(-1, -2));
        int[] counts = {7, 30, 365},
                ids = {R.id.daily_range_7, R.id.daily_range_30, R.id.daily_range_year};
        for (int i = 0; i < counts.length; i++) {
            final int count = counts[i];
            Button choice =
                    action(
                            ranges,
                            getContext()
                                    .getString(
                                            count == 7
                                                    ? R.string.daily_7
                                                    : count == 30
                                                            ? R.string.daily_30
                                                            : R.string.daily_year),
                            () -> {
                                range = count;
                                month = today.getMonthValue();
                                year = today.getYear();
                                selected = today;
                                refresh();
                            });
            choice.setId(ids[i]);
            choice.setSelected(range == count);
            choice.setTextColor(
                    getContext()
                            .getColor(range == count ? R.color.text_primary : R.color.accent_hot));
            choice.setBackgroundResource(
                    range == count ? R.drawable.bg_primary_button : R.drawable.bg_outline_button);
        }
        String[] optionsText = new String[labels.length];
        for (int i = 0; i < optionsText.length; i++) optionsText[i] = getContext().getString(labels[i]);
        Spinner filter = new Spinner(getContext());
        ArrayAdapter<String> options = new ArrayAdapter<>(getContext(), R.layout.view_form_spinner_value, optionsText);
        options.setDropDownViewResource(R.layout.view_form_spinner_option);
        filter.setAdapter(options);
        filter.setSelection(metric);
        filter.setMinimumHeight(dp(48));
        filter.setContentDescription(getContext().getString(R.string.daily_filter));
        addView(filter, new LayoutParams(-1, -2));
        filter.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onNothingSelected(AdapterView<?> parent) { }
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (metric == position) return;
                metric = position;
                refresh();
            }
        });
        filter.setId(R.id.daily_metric_filter);
        long total = 0;
        boolean complete = true;
        List<Long> trend = new ArrayList<>();
        LocalDate recorded = LocalDate.parse(since);
        for (LocalDate day = first; !day.isAfter(end); day = day.plusDays(1)) {
            long v = value(day, metrics[metric]);
            if (v < 0) complete = false;
            else total = total > Long.MAX_VALUE - v ? Long.MAX_VALUE : total + v;
            if (!day.isBefore(recorded)) trend.add(v);
        }
        if (complete) {
            TextView amount = label(this, format(metrics[metric], total), 32, false);
            amount.setId(R.id.daily_period_total);
            amount.setTypeface(null, Typeface.BOLD);
        }
        label(
                this,
                range == 365 && year < today.getYear() ? Integer.toString(year) : getContext()
                        .getString(
                                range == 7
                                        ? R.string.stats_period_week
                                        : range == 30
                                                ? R.string.stats_period_month
                                                : R.string.stats_period_year),
                12,
                true);
        if (total > 0) {
            addView(new Trend(getContext(), trend), new LayoutParams(-1, dp(76)));
            LocalDate graphStart = recorded.isAfter(first) ? recorded : first;
            LinearLayout axis = new LinearLayout(getContext());
            addView(axis, new LayoutParams(-1, -2));
            TextView start = label(axis, pretty(graphStart), 11, true);
            start.setLayoutParams(new LayoutParams(0, -2, 1));
            if (!graphStart.equals(end)) {
                TextView endLabel = label(axis, pretty(end), 11, true);
                endLabel.setGravity(Gravity.END);
                endLabel.setLayoutParams(new LayoutParams(0, -2, 1));
            }
        } else
            label(this, getContext().getString(R.string.stats_no_activity_period), 14, true)
                    .setId(R.id.stats_empty_activity);
        // Old lifetime totals have no dates. Never display an invented historical calendar.
        if (recorded.isAfter(first))
            label(
                    this,
                    getContext().getString(R.string.stats_history_from, pretty(recorded)),
                    12,
                    true);
        LocalDate calendarStart = first, calendarEnd = end;
        if (range == 365) {
            LinearLayout navigation = new LinearLayout(getContext());
            navigation.setGravity(Gravity.CENTER_VERTICAL);
            addView(navigation, new LayoutParams(-1, -2));
            Button previous =
                    action(
                            navigation,
                            "‹",
                            () -> {
                                java.time.YearMonth chosen = java.time.YearMonth.of(year, month).minusMonths(1);
                                year = chosen.getYear(); month = chosen.getMonthValue(); selected = chosen.atDay(1);
                                refresh();
                            });
            previous.setEnabled(java.time.YearMonth.of(year, month).isAfter(java.time.YearMonth.from(LocalDate.parse(since))));
            previous.setContentDescription(getContext().getString(R.string.stats_previous_month));
            TextView name =
                    label(
                            navigation,
                            LocalDate.of(year, month, 1)
                                    .format(
                                            DateTimeFormatter.ofPattern(
                                                    "MMMM yyyy", Locale.getDefault())),
                            15,
                            false);
            name.setGravity(Gravity.CENTER);
            name.setLayoutParams(new LayoutParams(0, -2, 3));
            Button next =
                    action(
                            navigation,
                            "›",
                            () -> {
                                java.time.YearMonth chosen = java.time.YearMonth.of(year, month).plusMonths(1);
                                year = chosen.getYear(); month = chosen.getMonthValue(); selected = chosen.atDay(1);
                                refresh();
                            });
            next.setEnabled(java.time.YearMonth.of(year, month).isBefore(java.time.YearMonth.from(today)));
            next.setContentDescription(getContext().getString(R.string.stats_next_month));
            calendarStart = LocalDate.of(year, month, 1);
            calendarEnd = calendarStart.withDayOfMonth(calendarStart.lengthOfMonth());
            if (calendarEnd.isAfter(today)) calendarEnd = today;
        }
        if (calendarEnd.isBefore(recorded)) {
            label(this, getContext().getString(R.string.stats_no_daily_month), 14, true);
            return;
        }
        if (calendarStart.isBefore(recorded)) calendarStart = recorded;
        if (selected.isBefore(calendarStart) || selected.isAfter(calendarEnd))
            selected = calendarEnd;
        calendar(calendarStart, calendarEnd, selected, false, today);
        TextView detail =
                label(
                        this,
                        pretty(selected)
                                + " · "
                                + format(metrics[metric], value(selected, metrics[metric])),
                        16,
                        false);
        detail.setTypeface(null, Typeface.BOLD);
        detail.setId(R.id.daily_day_summary);
    }

    private void calendar(LocalDate first, LocalDate last, LocalDate selection, boolean week, LocalDate today) {
        GridLayout grid = new GridLayout(getContext());
        grid.setColumnCount(7);
        LayoutParams gp = new LayoutParams(-1, -2);
        gp.topMargin = dp(12);
        gp.bottomMargin = dp(8);
        addView(grid, gp);
        java.time.DayOfWeek start = WeekFields.of(Locale.getDefault()).getFirstDayOfWeek();
        int offset =
                week ? 0 : Math.floorMod(first.getDayOfWeek().getValue() - start.getValue(), 7);
        if (!week) {
            for (int i = 0; i < 7; i++) {
                java.time.DayOfWeek d = start.plus(i);
                TextView title = new TextView(getContext());
                title.setText(
                        d.getDisplayName(java.time.format.TextStyle.NARROW, Locale.getDefault()));
                title.setGravity(Gravity.CENTER);
                com.subhub.app.util.UiIdentity.textSize(title, R.dimen.ui_text_caption);
                title.setTextColor(getContext().getColor(R.color.text_secondary));
                cell(grid, title, i, dp(24));
            }
        }
        int index = week ? 0 : 7;
        for (int i = 0; i < offset; i++) {
            View blank = new View(getContext());
            blank.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            cell(grid, blank, index++, dp(44));
        }
        long maximum = 1;
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1))
            maximum = Math.max(maximum, value(d, metrics[metric]));
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            final LocalDate chosen = d;
            long amount = value(d, metrics[metric]);
            boolean known = d.toString().compareTo(since) >= 0 && !d.isAfter(today)
                    && data.containsKey(d.toString()) && amount >= 0;
            TextView day = new TextView(getContext());
            day.setText(Integer.toString(d.getDayOfMonth()));
            com.subhub.app.util.UiIdentity.textSize(day, R.dimen.ui_text_body);
            day.setGravity(Gravity.CENTER);
            day.setTextColor(getContext().getColor(R.color.text_primary));
            android.graphics.drawable.GradientDrawable tile =
                    new android.graphics.drawable.GradientDrawable();
            tile.setCornerRadius(dp(8));
            int alpha = amount == 0 ? 20 : 65 + (int) (155 * Math.sqrt(amount / (double) maximum));
            tile.setColor((getContext().getColor(R.color.accent) & 0x00ffffff) | (alpha << 24));
            if (d.equals(selection))
                tile.setStroke(dp(2), getContext().getColor(R.color.accent_hot));
            day.setBackground(tile);
            day.setAlpha(known ? 1f : .3f);
            day.setEnabled(known);
            day.setFocusable(known);
            day.setContentDescription(
                    d
                            + ": "
                            + (known
                                    ? getContext().getString(labels[metric])
                                            + " "
                                            + format(metrics[metric], amount)
                                    : getContext().getString(R.string.daily_no_history)));
            if (known && !week)
                day.setOnClickListener(
                        v -> {
                            selected = chosen;
                            refresh();
                        });
            cell(grid, day, index++, dp(week ? 44 : 48));
        }
    }

    private void cell(GridLayout grid, View v, int index, int height) {
        GridLayout.LayoutParams p =
                new GridLayout.LayoutParams(
                        GridLayout.spec(index / 7), GridLayout.spec(index % 7, 1f));
        p.width = 0;
        p.height = v instanceof TextView ? LayoutParams.WRAP_CONTENT : height;
        v.setMinimumHeight(height);
        p.setMargins(dp(2), dp(2), dp(2), dp(2));
        grid.addView(v, p);
    }

    private long value(LocalDate day, String metric) {
        Map<String, Long> row = data.get(day.toString());
        return row == null ? -1 : row.getOrDefault(metric, 0L);
    }

    private String format(String metric, long value) {
        if (value < 0) return getContext().getString(R.string.role_unknown_data);
        if (metric.endsWith("_ms"))
            return value > 0 && value < 60000
                    ? getContext().getString(R.string.stats_seconds_value, (value + 999) / 1000)
                    : StatsSnapshot.formatDuration(value / 1000);
        if (metric.endsWith("_EUR") || metric.endsWith("_USD")) {
            String currency = metric.substring(metric.length() - 3);
            return WalletCurrency.format(currency, value) + " " + currency;
        }
        return java.text.NumberFormat.getIntegerInstance().format(value);
    }

    private String pretty(LocalDate day) {
        return day.format(DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM));
    }

    private TextView label(LinearLayout parent, String value, int size, boolean muted) {
        TextView t = new TextView(getContext());
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(
                getContext().getColor(muted ? R.color.text_secondary : R.color.text_primary));
        t.setPadding(0, dp(5), 0, dp(5));
        parent.addView(t, new LayoutParams(-1, -2));
        return t;
    }

    private Button action(LinearLayout parent, String title, Runnable run) {
        Button b =
                (Button)
                        LayoutInflater.from(getContext())
                                .inflate(R.layout.view_ux_action, parent, false);
        b.setText(title);
        b.setAllCaps(false);
        b.setOnClickListener(v -> run.run());
        LayoutParams p = parent == this ? new LayoutParams(-1, -2) : new LayoutParams(0, -2, 1);
        p.setMargins(dp(2), dp(5), dp(2), dp(4));
        parent.addView(b, p);
        return b;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    public static final class DailyData {
        final String since;
        final Map<String, Map<String, Long>> days;

        public DailyData(String since, Map<String, Map<String, Long>> days) {
            this.since = since;
            this.days = days;
        }
    }

    private final class Trend extends View {
        private final List<Long> values;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Trend(Context c, List<Long> values) {
            super(c);
            this.values = values;
            setContentDescription(c.getString(R.string.daily_trend));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            long max = 1;
            for (long v : values) max = Math.max(max, v);
            paint.setColor(getContext().getColor(R.color.progress_fill));
            float radius = getResources().getDimension(R.dimen.progress_meter_radius);
            float step = getWidth() / (float) Math.max(1, values.size());
            for (int i = 0; i < values.size(); i++) {
                long v = values.get(i);
                if (v <= 0) continue;
                float h = (getHeight() - dp(4)) * v / (float) max;
                canvas.drawRoundRect(
                        i * step,
                        getHeight() - h,
                        Math.max(i * step + 1, (i + 1) * step - dp(2)),
                        getHeight(),
                        radius,
                        radius,
                        paint);
            }
        }
    }
}
