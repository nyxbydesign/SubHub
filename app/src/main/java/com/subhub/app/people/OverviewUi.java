package com.subhub.app.people;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import com.subhub.app.R;
import com.subhub.app.util.UiIdentity;
import java.util.ArrayList;
import java.util.List;

/** Compact native composition used by the two overviews and the Sub's Contract. */
public final class OverviewUi {
    private OverviewUi() { }

    private enum ValueLayout { RESPONSIVE, WEIGHTED, INLINE_END }

    public static LinearLayout card(LinearLayout parent) {
        return UiIdentity.addCard(parent, parent.getContext(), R.drawable.bg_overview_card);
    }

    public static LinearLayout compactCard(LinearLayout parent) {
        LinearLayout card = card(parent);
        card.setPadding(dp(parent.getContext(), 14), dp(parent.getContext(), 4),
                dp(parent.getContext(), 14), dp(parent.getContext(), 4));
        return card;
    }

    public static TextView text(Context context, CharSequence text, int size, boolean bold) {
        TextView view = new TextView(context);
        view.setText(text); view.setTextSize(size); view.setIncludeFontPadding(false);
        view.setTextColor(context.getColor(bold ? R.color.text_primary : R.color.text_secondary));
        view.setLineSpacing(dp(context, 2), 1);
        if (bold) view.setTypeface(null, Typeface.BOLD);
        return view;
    }

    public static void heading(LinearLayout parent, int title, int actionTitle, Runnable action) {
        heading(parent, title, actionTitle, action, false);
    }

    public static void heading(LinearLayout parent, int title, int actionTitle, Runnable action, boolean alignTitleTop) {
        Context context = parent.getContext();
        LinearLayout row = new LinearLayout(context); row.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = text(context, context.getString(title), 16, true);
        ViewCompat.setAccessibilityHeading(label, true);
        LinearLayout.LayoutParams titleSize = new LinearLayout.LayoutParams(0, -2, 1);
        if (alignTitleTop) titleSize.gravity = Gravity.TOP;
        row.addView(label, titleSize);
        if (action != null) {
            TextView link = text(context, context.getString(actionTitle), 12, false);
            link.setTextColor(context.getColor(R.color.accent_text));
            android.graphics.drawable.Drawable arrow = context.getDrawable(R.drawable.ic_overview_chevron).mutate();
            arrow.setBounds(0, 0, dp(context, 20), dp(context, 20));
            arrow.setTint(context.getColor(R.color.accent_text));
            link.setCompoundDrawablesRelative(null, null, arrow, null);
            link.setCompoundDrawablePadding(dp(context, 4));
            link.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            View actionView = link;
            if (alignTitleTop) {
                // Keep text and chevron on their natural line inside the full touch target.
                LinearLayout target = new LinearLayout(context); target.setOrientation(LinearLayout.VERTICAL);
                target.setGravity(Gravity.TOP | Gravity.END);
                target.setMinimumHeight(dp(context, 48)); target.setMinimumWidth(dp(context, 48));
                target.addView(link, new LinearLayout.LayoutParams(-2, -2));
                target.setBaselineAlignedChildIndex(0);
                target.setContentDescription(link.getText());
                link.setFocusable(false); link.setClickable(false);
                link.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                actionView = target;
            } else { link.setMinHeight(dp(context, 48)); link.setMinWidth(dp(context, 48)); }
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-2, -2);
            if (alignTitleTop) size.gravity = Gravity.TOP;
            size.setMarginStart(dp(context, 10)); row.addView(actionView, size); click(actionView, action);
        } else row.setMinimumHeight(dp(context, 28));
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    /** Title, trailing detail and divider for full-size Home cards. */
    public static final class HomeHeader extends LinearLayout {
        private final LinearLayout row;
        private final boolean stacked;
        private final TextView label;
        private TextView actionLink;

        public HomeHeader(Context context, int title) {
            this(context, context.getString(title), 0);
        }

        private HomeHeader(Context context, CharSequence title, int icon) {
            super(context);
            setOrientation(VERTICAL);
            setTag("home_card_header");
            stacked = context.getResources().getConfiguration().fontScale >= 1.3f;
            row = new LinearLayout(context);
            row.setOrientation(stacked ? VERTICAL : HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(context, 28));
            label = text(context, title, 16, true);
            label.setTag("home_card_title");
            if (icon != 0) UiIdentity.sectionIcon(label, icon);
            ViewCompat.setAccessibilityHeading(label, true);
            row.addView(label, stacked ? new LayoutParams(-1, -2) : new LayoutParams(0, -2, 1));
            addView(row, new LayoutParams(-1, -2));
            divider(this);
            getChildAt(1).setTag("home_card_underline");
        }

        public TextView detail(CharSequence value) {
            TextView detail = text(getContext(), value, 12, false);
            detail.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            trailing(detail);
            return detail;
        }

        public void trailing(View view) {
            LayoutParams size = new LayoutParams(-2, -2);
            if (stacked) size.gravity = Gravity.END;
            else size.setMarginStart(dp(getContext(), 8));
            row.addView(view, size);
        }

        public View action(int title, Runnable action) {
            Context context = getContext();
            TextView link = detail(context.getString(title));
            setChevron(link);
            if (stacked) link.setMinHeight(dp(context, 48));
            link.setMinWidth(dp(context, 48));
            click(link, action);
            actionLink = link;
            return link;
        }

        /** Indicates that the card itself opens a destination. */
        public void showCardChevron() {
            setChevron(label);
        }

        private static void setChevron(TextView text) {
            Context context = text.getContext();
            android.graphics.drawable.Drawable arrow = context.getDrawable(R.drawable.ic_overview_chevron).mutate();
            arrow.setBounds(0, 0, dp(context, 16), dp(context, 16));
            arrow.setTint(context.getColor(R.color.text_secondary));
            text.setCompoundDrawablesRelative(null, null, arrow, null);
            text.setCompoundDrawablePadding(dp(context, 4));
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            super.onLayout(changed, left, top, right, bottom);
            if (stacked || actionLink == null || !(getParent() instanceof ViewGroup)) return;

            // Use the card's blank top padding for the hit area, not the header's measured height.
            ViewGroup card = (ViewGroup) getParent();
            Rect hit = new Rect(0, 0, actionLink.getWidth(), actionLink.getHeight());
            card.offsetDescendantRectToMyCoords(actionLink, hit);
            hit.top = Math.max(0, hit.bottom - dp(getContext(), 48));
            hit.bottom = Math.max(hit.bottom, hit.top + dp(getContext(), 48));
            card.setTouchDelegate(new TouchDelegate(hit, actionLink));
        }
    }

    public static HomeHeader homeHeader(LinearLayout card, int title) {
        return homeHeader(card, title, 0);
    }

    public static HomeHeader homeHeader(LinearLayout card, int title, int icon) {
        return homeHeader(card, card.getContext().getString(title), icon);
    }

    public static HomeHeader homeHeader(LinearLayout card, CharSequence title) {
        return homeHeader(card, title, 0);
    }

    private static HomeHeader homeHeader(LinearLayout card, CharSequence title, int icon) {
        HomeHeader header = new HomeHeader(card.getContext(), title, icon);
        card.addView(header, new LinearLayout.LayoutParams(-1, -2));
        return header;
    }

    public static Identity identity(LinearLayout parent, ProfileData profile, boolean dom, String prefix) {
        return identity(parent, profile, dom, prefix, null);
    }

    static Identity identity(LinearLayout parent, ProfileData profile, boolean dom, String prefix,
            android.graphics.Bitmap portrait) {
        Context context = parent.getContext();
        LinearLayout row = new LinearLayout(context); row.setGravity(Gravity.CENTER_VERTICAL);
        View avatar = new ProfileAvatarView(context, profile, portrait); avatar.setTag(prefix + "_avatar");
        row.addView(avatar, new LinearLayout.LayoutParams(dp(context, 56), dp(context, 56)));
        LinearLayout copy = PersonUi.column(context);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
        size.setMarginStart(dp(context, 14)); row.addView(copy, size);
        TextView name = text(context, profile.name, 20, true); name.setTag(prefix + "_name");
        copy.addView(name, new LinearLayout.LayoutParams(-1, -2));
        List<String> values = new ArrayList<>();
        if (profile.isSwitch) values.add(context.getString(R.string.profile_role_switch));
        if (profile.age != 0) values.add(context.getResources().getQuantityString(R.plurals.profile_age_value, profile.age, profile.age));
        if (!profile.gender.isEmpty()) values.add(profile.gender);
        TextView details = text(context, String.join(" · ", values), 13, false); details.setTag(prefix + "_details");
        details.setVisibility(values.isEmpty() ? View.GONE : View.VISIBLE);
        details.setPadding(0, dp(context, 4), 0, 0); copy.addView(details, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams rowSize = new LinearLayout.LayoutParams(-1, -2);
        rowSize.topMargin = dp(context, 4); rowSize.bottomMargin = dp(context, 4);
        parent.addView(row, rowSize);
        return new Identity(row, copy, name, details);
    }

    public static LinearLayout row(LinearLayout parent, int icon, CharSequence title, CharSequence value, Runnable action) {
        return row(parent, icon, title, value, action, false);
    }

    public static LinearLayout row(LinearLayout parent, int icon, CharSequence title, CharSequence value,
            Runnable action, boolean inlineValue) {
        return row(parent, icon, title, value, action, inlineValue ? ValueLayout.WEIGHTED : ValueLayout.RESPONSIVE);
    }

    static ImageView appTimeRow(LinearLayout parent, PersonSnapshot.Allowance allowance,
            CharSequence value, boolean compact) {
        Context context = parent.getContext();
        LinearLayout details = PersonUi.column(context);
        LinearLayout nameAndTime = row(details, 0, allowance.label, value, null,
                compact ? ValueLayout.RESPONSIVE : ValueLayout.INLINE_END);
        int compactLabelHeight = dp(context, 32);
        if (compact) {
            nameAndTime.setMinimumHeight(compactLabelHeight);
            nameAndTime.setPadding(0, dp(context, 4), 0, dp(context, 4));
        }
        android.widget.ProgressBar meter = com.subhub.app.appmode.AllowanceProgress.add(details, allowance, 0);
        ImageView icon = new ImageView(context);
        int iconInset = dp(context, 2);
        icon.setPadding(iconInset, iconInset, iconInset, iconInset);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams meterSize = (LinearLayout.LayoutParams) meter.getLayoutParams();
        int homeIconContentSize = compactLabelHeight + meterSize.topMargin + meterSize.height - iconInset * 2;
        LinearLayout meterRow = new com.subhub.app.appmode.AllowanceProgress.IconRow(icon, details, meter, 24, 12,
                homeIconContentSize);
        parent.addView(meterRow, new LinearLayout.LayoutParams(-1, -2));
        return icon;
    }

    private static LinearLayout row(LinearLayout parent, int icon, CharSequence title, CharSequence value,
            Runnable action, ValueLayout valueLayout) {
        Context context = parent.getContext();
        LinearLayout row = new LinearLayout(context); row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(context, 48)); row.setPadding(0, dp(context, 6), 0, dp(context, 6));
        if (icon != 0) {
            ImageView image = new ImageView(context); image.setImageResource(icon);
            image.setImageTintList(android.content.res.ColorStateList.valueOf(context.getColor(R.color.text_primary)));
            image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(context, 24), dp(context, 24));
            size.setMarginEnd(dp(context, 12)); row.addView(image, size);
        }
        boolean stacked = valueLayout == ValueLayout.RESPONSIVE
                && context.getResources().getConfiguration().fontScale >= 1.3f;
        LinearLayout copy = new LinearLayout(context);
        copy.setGravity(Gravity.CENTER_VERTICAL); copy.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        TextView label = text(context, title, 14, true);
        if (valueLayout == ValueLayout.INLINE_END) {
            label.setMaxLines(1);
            label.setEllipsize(TextUtils.TruncateAt.END);
        }
        copy.addView(label, stacked ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -2, 1));
        TextView detail = text(context, value, 13, false); detail.setTag("overview_row_value");
        if (stacked) detail.setPadding(0, dp(context, 4), 0, 0);
        else {
            if (valueLayout != ValueLayout.WEIGHTED) detail.setMaxWidth(dp(context, 150));
            detail.setGravity(Gravity.END);
        }
        detail.setVisibility(value == null || value.length() == 0 ? View.GONE : View.VISIBLE);
        LinearLayout.LayoutParams detailSize = valueLayout == ValueLayout.WEIGHTED
                ? new LinearLayout.LayoutParams(0, -2, 1.7f)
                : new LinearLayout.LayoutParams(stacked ? -1 : -2, -2);
        if (!stacked) detailSize.setMarginStart(dp(context, 10));
        copy.addView(detail, detailSize);
        if (action != null) {
            UiIdentity.addActionChevron(row);
            click(row, action);
        }
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2)); return row;
    }

    public static void divider(LinearLayout parent) {
        View line = new View(parent.getContext()); line.setBackgroundColor(parent.getContext().getColor(R.color.outline_subtle));
        parent.addView(line, new LinearLayout.LayoutParams(-1, dp(parent.getContext(), 1)));
    }

    public static void click(View view, Runnable action) {
        UiIdentity.bindClick(view, action);
    }

    private static int dp(Context context, int value) { return PersonUi.dp(context, value); }

    public static final class Identity {
        public final LinearLayout view, copy;
        public final TextView name, details;
        Identity(LinearLayout view, LinearLayout copy, TextView name, TextView details) {
            this.view = view; this.copy = copy; this.name = name; this.details = details;
        }
    }
}
