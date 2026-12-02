package com.subhub.app.people;

import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.text.Layout;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;
import com.subhub.app.R;
import com.subhub.app.commitment.ServiceElapsedView;
import com.subhub.app.util.UiIdentity;

/** Owns the Overview presentation of the existing Session controls. */
final class OverviewSession {
    private final AppCompatActivity activity;
    private final LinearLayout service, active, status, relationship;
    private final ServiceElapsedView clock;
    private final View originalCaption;
    private final LinearLayout.LayoutParams originalClockSize, originalActiveSize;
    private final OverviewUi.HomeHeader header;
    private final LinearLayout pairedHeader, pairedMetrics, statusLine, time, timeCopy;
    private final ImageView clockIcon;
    private final TextView state, caption, pay, pause;
    private final View stateDot;
    private final ActionFooter footer;
    private final Drawable normalPauseBackground;
    private final ColorStateList normalPauseText;
    private final int[] originalPadding, originalPausePadding;
    private final int originalTopMargin;
    private boolean compact, paired;
    private int renderedState;

    OverviewSession(AppCompatActivity activity, LinearLayout relationship, Runnable openContract) {
        this.activity = activity;
        this.relationship = relationship;
        service = activity.findViewById(R.id.home_service_widget);
        active = activity.findViewById(R.id.service_elapsed_panel);
        status = activity.findViewById(R.id.protection_status_row);
        clock = activity.findViewById(R.id.service_elapsed);
        pay = activity.findViewById(R.id.sub_wallet_pay);
        pause = activity.findViewById(R.id.sub_wallet_pause);
        normalPauseBackground = pause.getBackground();
        normalPauseText = pause.getTextColors();
        originalPausePadding = new int[]{pause.getPaddingStart(), pause.getPaddingTop(),
                pause.getPaddingEnd(), pause.getPaddingBottom()};
        originalClockSize = new LinearLayout.LayoutParams((LinearLayout.LayoutParams) clock.getLayoutParams());
        originalActiveSize = new LinearLayout.LayoutParams((LinearLayout.LayoutParams) active.getLayoutParams());
        originalCaption = active.getChildAt(0);
        originalPadding = new int[]{service.getPaddingStart(), service.getPaddingTop(), service.getPaddingEnd(), service.getPaddingBottom()};
        originalTopMargin = ((ViewGroup.MarginLayoutParams) service.getLayoutParams()).topMargin;
        header = new OverviewUi.HomeHeader(activity, R.string.role_session);
        boolean stacked = activity.getResources().getConfiguration().screenWidthDp < 335
                || activity.getResources().getConfiguration().fontScale >= 1.3f;
        pairedHeader = pairedHeader(openContract, stacked);
        pairedMetrics = new LinearLayout(activity);
        pairedMetrics.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        pairedMetrics.setGravity(Gravity.TOP);
        pairedMetrics.setTag("overview_session_metrics");
        statusLine = new LinearLayout(activity);
        statusLine.setGravity(Gravity.CENTER_VERTICAL);
        stateDot = new View(activity);
        stateDot.setBackgroundResource(R.drawable.bg_status_dot);
        stateDot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        statusLine.addView(stateDot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        state = OverviewUi.text(activity, activity.getString(R.string.overview_session_inactive), 12, false);
        state.setTag("overview_session_state");
        LinearLayout.LayoutParams stateSize = new LinearLayout.LayoutParams(-2, -2);
        stateSize.setMarginStart(dp(6));
        statusLine.addView(state, stateSize);
        time = new LinearLayout(activity);
        time.setGravity(Gravity.CENTER_VERTICAL);
        clockIcon = new ImageView(activity);
        clockIcon.setImageResource(R.drawable.ic_overview_clock);
        clockIcon.setBackgroundResource(R.drawable.bg_profile_avatar);
        clockIcon.setPadding(dp(14), dp(14), dp(14), dp(14));
        clockIcon.setImageTintList(ColorStateList.valueOf(activity.getColor(R.color.accent_text)));
        clockIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        time.addView(clockIcon, new LinearLayout.LayoutParams(dp(56), dp(56)));
        timeCopy = PersonUi.column(activity);
        time.addView(timeCopy, new LinearLayout.LayoutParams(0, -2, 1));
        caption = OverviewUi.text(activity, activity.getString(R.string.overview_time_served), 13, false);
        caption.setTag("overview_time_served");
        footer = new ActionFooter(activity);
        footer.setTag("overview_session_actions");
    }

    private LinearLayout pairedHeader(Runnable openContract, boolean stacked) {
        LinearLayout row = new LinearLayout(activity);
        row.setTag("home_card_header");
        row.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        TextView title = OverviewUi.text(activity, activity.getString(R.string.role_session), 16, true);
        title.setTag("home_card_title");
        ViewCompat.setAccessibilityHeading(title, true);
        row.addView(title, stacked ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -2, 1));
        TextView link = OverviewUi.text(activity, activity.getString(R.string.overview_open_contract), 13, false);
        link.setTag("home_open_contract");
        link.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        link.setMinHeight(dp(48));
        link.setMinWidth(dp(48));
        Drawable arrow = activity.getDrawable(R.drawable.ic_overview_chevron).mutate();
        arrow.setBounds(0, 0, dp(16), dp(16));
        arrow.setTint(activity.getColor(R.color.text_secondary));
        link.setCompoundDrawablesRelative(null, null, arrow, null);
        link.setCompoundDrawablePadding(dp(4));
        OverviewUi.click(link, openContract);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-2, -2);
        if (stacked) size.gravity = Gravity.END;
        else size.setMarginStart(dp(8));
        row.addView(link, size);
        return row;
    }

    void bind(boolean enabled) {
        if (compact == enabled) return;
        compact = enabled;
        compose();
    }

    void paired(boolean value) {
        if (paired == value) return;
        paired = value;
        if (compact) compose();
    }

    private void compose() {
        boolean merged = compact && paired;
        ViewGroup.MarginLayoutParams serviceSize = (ViewGroup.MarginLayoutParams) service.getLayoutParams();
        serviceSize.topMargin = merged ? activity.getResources().getDimensionPixelSize(R.dimen.primary_header_content_gap)
                : compact ? 0 : originalTopMargin;
        service.setLayoutParams(serviceSize);
        for (View view : new View[]{header, pairedHeader, active, pairedMetrics, time, clock, statusLine,
                caption, footer, relationship, pay, pause}) detach(view);
        status.setVisibility(compact ? View.GONE : View.VISIBLE);
        clock.setOverview(compact);
        originalCaption.setVisibility(compact ? View.GONE : View.VISIBLE);
        if (!compact) {
            active.addView(clock, originalClockSize);
            service.addView(active, 1, originalActiveSize);
            service.setBackgroundResource(R.drawable.bg_card);
            service.setPaddingRelative(originalPadding[0], originalPadding[1], originalPadding[2], originalPadding[3]);
        } else {
            service.setBackgroundResource(R.drawable.bg_overview_card);
            UiIdentity.cardPadding(service);
            service.addView(merged ? pairedHeader : header, 0, new LinearLayout.LayoutParams(-1, -2));
            service.addView(relationship, 1, new LinearLayout.LayoutParams(-1, -2));
            clockIcon.setVisibility(merged ? View.GONE : View.VISIBLE);
            LinearLayout.LayoutParams copySize = (LinearLayout.LayoutParams) timeCopy.getLayoutParams();
            copySize.setMarginStart(merged ? 0 : dp(14));
            timeCopy.setLayoutParams(copySize);
            timeCopy.addView(clock, new LinearLayout.LayoutParams(-1, clockHeight()));
            timeCopy.addView(caption, new LinearLayout.LayoutParams(-1, -2));
            active.addView(time, new LinearLayout.LayoutParams(-1, -2));
            if (merged) addPairedMetrics();
            else {
                header.trailing(statusLine);
                service.addView(active, 2, originalActiveSize);
            }
        }
        attachWalletActions(merged);
    }

    private void addPairedMetrics() {
        LinearLayout.LayoutParams metricsSize = new LinearLayout.LayoutParams(-1, -2);
        metricsSize.topMargin = dp(6);
        service.addView(pairedMetrics, 2, metricsSize);
        boolean stacked = pairedMetrics.getOrientation() == LinearLayout.VERTICAL;
        pairedMetrics.addView(active, stacked ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams stateSize = new LinearLayout.LayoutParams(-2, -2);
        stateSize.topMargin = dp(stacked ? 5 : 10);
        if (!stacked) stateSize.setMarginStart(dp(10));
        pairedMetrics.addView(statusLine, stateSize);
    }

    private void attachWalletActions(boolean merged) {
        pause.setBackground(merged ? activity.getDrawable(R.drawable.bg_role_primary) : normalPauseBackground);
        pause.setPaddingRelative(originalPausePadding[0], originalPausePadding[1],
                originalPausePadding[2], originalPausePadding[3]);
        pause.setTextColor(merged ? ColorStateList.valueOf(activity.getColor(R.color.text_primary)) : normalPauseText);
        if (merged) {
            footer.addView(pay, new LinearLayout.LayoutParams(-1, -2));
            footer.addView(pause, new LinearLayout.LayoutParams(-1, -2));
            service.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        } else {
            service.addView(pay, new LinearLayout.LayoutParams(-1, -2));
            service.addView(pause, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private static void detach(View view) {
        if (view.getParent() instanceof ViewGroup parent) parent.removeView(view);
    }

    void state(boolean active, boolean paused) {
        int next = paused ? R.string.overview_session_paused : active
                ? R.string.overview_session_active : R.string.overview_session_inactive;
        if (renderedState == next) return;
        renderedState = next;
        state.setText(next);
        stateDot.setBackgroundTintList(ColorStateList.valueOf(activity.getColor(
                active && !paused ? R.color.home_composition_current : R.color.text_muted)));
    }

    private int clockHeight() { return dp(Math.round(44 * Math.max(1f, activity.getResources().getConfiguration().fontScale))); }
    private int dp(int value) { return PersonUi.dp(activity, value); }

    /** Keep equal widths when both complete labels fit, otherwise use full-width controls. */
    private static final class ActionFooter extends LinearLayout {
        ActionFooter(AppCompatActivity activity) {
            super(activity);
            setOrientation(VERTICAL);
            setBaselineAligned(false);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            TextView first = (TextView) getChildAt(0), second = (TextView) getChildAt(1);
            int gap = PersonUi.dp(getContext(), 8);
            int available = MeasureSpec.getSize(widthSpec) - getPaddingStart() - getPaddingEnd();
            boolean horizontal = first.getVisibility() == VISIBLE && second.getVisibility() == VISIBLE
                    && available >= PersonUi.dp(getContext(), 280)
                    && getResources().getConfiguration().fontScale < 1.3f
                    && Math.max(labelWidth(first), labelWidth(second)) <= (available - gap) / 2;
            setOrientation(horizontal ? HORIZONTAL : VERTICAL);
            size(first, horizontal, 0, gap);
            size(second, horizontal, horizontal ? gap : 0, horizontal ? gap : PersonUi.dp(getContext(), 6));
            super.onMeasure(widthSpec, heightSpec);
            if (horizontal && first.getMeasuredHeight() != second.getMeasuredHeight()) {
                int sharedHeight = Math.max(first.getMeasuredHeight(), second.getMeasuredHeight());
                ((LayoutParams) first.getLayoutParams()).height = sharedHeight;
                ((LayoutParams) second.getLayoutParams()).height = sharedHeight;
                super.onMeasure(widthSpec, heightSpec);
            }
        }

        private static int labelWidth(TextView view) {
            return (int) Math.ceil(Layout.getDesiredWidth(view.getText(), view.getPaint()))
                    + view.getCompoundPaddingStart() + view.getCompoundPaddingEnd();
        }

        private static void size(TextView view, boolean horizontal, int start, int top) {
            LayoutParams params = (LayoutParams) view.getLayoutParams();
            params.width = horizontal ? 0 : LayoutParams.MATCH_PARENT;
            params.height = LayoutParams.WRAP_CONTENT;
            params.weight = horizontal ? 1f : 0f;
            params.topMargin = top;
            params.setMarginStart(start);
        }
    }
}
