package com.subhub.app.fullaccess;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import com.subhub.app.R;
import com.subhub.app.people.PersonSnapshot;
import com.subhub.app.people.PersonUi;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Foreground previews and links to the existing scoped views. */
final class DeviceAccessDashboard {
    private final Context context;
    private final LinearLayout overview;
    private final TextView deviceName;
    private final TextView deviceStatus;
    private final View presenceDot;
    private final Map<String, LinearLayout> previews = new LinkedHashMap<>();

    DeviceAccessDashboard(LinearLayout overview, boolean demo, Runnable refresh) {
        this.overview = overview;
        context = overview.getContext();
        overview.setTag("device_access_overview");

        TextView heading = text(R.string.device_access_overview, R.dimen.ui_text_section, R.color.accent_text, true);
        ViewCompat.setAccessibilityHeading(heading, true);
        LinearLayout header = row();
        LinearLayout.LayoutParams headingSize = new LinearLayout.LayoutParams(-1, -2);
        headingSize.bottomMargin = dp(6);
        overview.addView(header, headingSize);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        BlackmailViews.action(header, R.string.device_access_refresh_previews, refresh, false);

        LinearLayout card = card();
        card.setTag("device_access_status");
        card.setBackgroundResource(R.drawable.bg_home_composition_person);
        LinearLayout row = row();
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
        FrameLayout badge = new FrameLayout(context);
        badge.setBackground(surface(R.color.blackmail_entry_violet, 18));
        badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        FrameLayout.LayoutParams phoneSize = new FrameLayout.LayoutParams(dp(15), dp(24), Gravity.CENTER);
        badge.addView(phone(false), phoneSize);
        LinearLayout.LayoutParams badgeSize = new LinearLayout.LayoutParams(dp(38), dp(38));
        badgeSize.setMarginEnd(dp(10));
        row.addView(badge, badgeSize);

        LinearLayout copy = PersonUi.column(context);
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        deviceName = text(demo ? R.string.device_access_on_this_phone : R.string.device_access_paired_device,
                R.dimen.ui_text_row_title, R.color.text_primary, true);
        copy.addView(deviceName, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout statusRow = row();
        presenceDot = new View(context);
        presenceDot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams dotSize = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotSize.setMarginEnd(dp(6));
        statusRow.addView(presenceDot, dotSize);
        deviceStatus = text(R.string.device_access_status_unavailable, R.dimen.ui_text_label,
                R.color.text_secondary, false);
        statusRow.addView(deviceStatus, new LinearLayout.LayoutParams(0, -2, 1));
        copy.addView(statusRow, new LinearLayout.LayoutParams(-1, -2));
        if (demo) statusRow.setVisibility(View.GONE);
        else showDevice(null);
    }

    void showDevice(PersonSnapshot person) {
        boolean available = person != null && switch (person.connection) {
            case PAIRED, CONNECTED, IDLE, OFFLINE -> true;
            default -> false;
        };
        deviceName.setText(available && person.device != null && !person.device.trim().isEmpty()
                ? person.device : context.getText(R.string.device_access_paired_device));
        deviceStatus.setText(available ? PersonUi.connection(context, person)
                : context.getText(R.string.device_access_status_unavailable));
        int dotColor = !available ? R.color.text_secondary : switch (person.connection) {
            case CONNECTED -> R.color.avatar_presence_online;
            case IDLE -> R.color.avatar_presence_idle;
            case OFFLINE -> R.color.avatar_presence_offline;
            default -> R.color.text_secondary;
        };
        presenceDot.setBackground(surface(dotColor, 4));
    }

    void addSection(String scope, int label, int glyph, Runnable open) {
        LinearLayout card = card();
        card.setTag("blackmail_entry:" + scope);
        LinearLayout title = row();
        card.addView(title, new LinearLayout.LayoutParams(-1, -2));
        addBadge(title, scope, glyph);
        TextView name = text(label, R.dimen.ui_text_section, R.color.text_primary, true);
        ViewCompat.setAccessibilityHeading(name, true);
        title.addView(name, new LinearLayout.LayoutParams(0, -2, 1));

        if ("screen".equals(scope)) {
            addScreen(card, open);
            return;
        }
        addLink(title, "files".equals(scope) ? R.string.device_access_browse : R.string.device_access_view_all);
        LinearLayout preview = PersonUi.column(context);
        preview.setTag("device_access_preview:" + scope);
        previews.put(scope, preview);
        addCardDetail(card, preview, 38);
        showPreview(scope, summary(scope), List.of());
        card.setMinimumHeight(dp(52));
        card.setForeground(new RippleDrawable(ColorStateList.valueOf(context.getColor(R.color.accent_dim)),
                null, surface(R.color.surface_card, 15)));
        card.setFocusable(true);
        ViewCompat.setScreenReaderFocusable(card, true);
        card.setOnClickListener(view -> open.run());
    }

    void clearPreviews() {
        previews.keySet().forEach(scope -> showPreview(scope, summary(scope), List.of()));
    }

    void showPreview(String scope, int status, List<PreviewRow> items) {
        LinearLayout preview = previews.get(scope);
        preview.removeAllViews();
        if (items.isEmpty()) {
            preview.addView(text(status, R.dimen.ui_text_label, R.color.text_secondary, false));
            return;
        }
        for (PreviewRow item : items) {
            TextView title = previewText(item.title, R.color.text_primary, true);
            if (preview.getChildCount() > 0) title.setPaddingRelative(0, dp(5), 0, 0);
            preview.addView(title);
            if (!item.detail.isEmpty()) preview.addView(previewText(item.detail, R.color.text_secondary, false));
        }
    }

    private TextView previewText(String value, int color, boolean strong) {
        TextView line = BlackmailViews.text(context, value, R.dimen.ui_text_label, color, strong);
        line.setMaxLines(1);
        line.setEllipsize(TextUtils.TruncateAt.END);
        return line;
    }

    record PreviewRow(String title, String detail) {}

    private void addScreen(LinearLayout card, Runnable open) {
        LinearLayout row = row();
        row.setGravity(Gravity.TOP);
        FrameLayout handset = phone(true);
        handset.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        LinearLayout.LayoutParams handsetSize = new LinearLayout.LayoutParams(dp(52), dp(83));
        handsetSize.setMarginEnd(dp(12));
        row.addView(handset, handsetSize);
        LinearLayout copy = PersonUi.column(context);
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        copy.addView(text(R.string.device_access_screen_sharing, R.dimen.ui_text_row_title, R.color.text_primary, true),
                new LinearLayout.LayoutParams(-1, -2));
        copy.addView(text(R.string.device_access_screen_summary, R.dimen.ui_text_label, R.color.text_secondary, false),
                new LinearLayout.LayoutParams(-1, -2));
        var button = BlackmailViews.action(copy, R.string.device_access_request_preview, open, true);
        int foreground = context.getColor(R.color.background);
        button.setTextColor(foreground);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(context.getColor(R.color.accent_hot_dim)),
                surface(R.color.accent_text, 14), null));
        var play = context.getDrawable(R.drawable.ic_journal_play).mutate();
        play.setTint(foreground);
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(play, null, null, null);
        button.setCompoundDrawablePadding(dp(6));
        addCardDetail(card, row, 0);
    }

    private void addCardDetail(LinearLayout card, View detail, int indent) {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.setMarginStart(dp(indent));
        size.topMargin = dp(6);
        card.addView(detail, size);
    }

    private void addLink(LinearLayout row, int label) {
        TextView link = text(label, R.dimen.ui_text_label, R.color.accent_text, false);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-2, -2);
        size.setMarginStart(dp(8));
        row.addView(link, size);
        ImageView arrow = icon(R.drawable.ic_overview_chevron);
        row.addView(arrow, new LinearLayout.LayoutParams(dp(16), dp(16)));
    }

    private void addBadge(LinearLayout row, String scope, int glyph) {
        FrameLayout badge = new FrameLayout(context);
        int color = switch (scope) {
            case "contacts", "files" -> R.color.blackmail_entry_iris;
            case "notifications", "screen" -> R.color.blackmail_entry_rose;
            default -> R.color.blackmail_entry_violet;
        };
        badge.setBackground(surface(color, 10));
        badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        ImageView icon = icon(glyph);
        icon.setTag("blackmail_entry_icon");
        badge.addView(icon, new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(30), dp(30));
        size.setMarginEnd(dp(8));
        row.addView(badge, size);
    }

    private FrameLayout phone(boolean large) {
        FrameLayout phone = new FrameLayout(context);
        GradientDrawable frame = new GradientDrawable();
        frame.setCornerRadius(dp(large ? 9 : 3));
        frame.setColor(large ? context.getColor(R.color.surface_card_raised) : Color.TRANSPARENT);
        frame.setStroke(dp(1), context.getColor(R.color.accent_text));
        phone.setBackground(frame);
        if (large) {
            View screen = new View(context);
            GradientDrawable panel = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{
                    context.getColor(R.color.surface_card), context.getColor(R.color.accent_dark)});
            panel.setCornerRadius(dp(6));
            screen.setBackground(panel);
            FrameLayout.LayoutParams inset = new FrameLayout.LayoutParams(-1, -1);
            inset.setMargins(dp(4), dp(6), dp(4), dp(8));
            phone.addView(screen, inset);
        }
        View handle = new View(context);
        handle.setBackground(surface(R.color.accent_text, 1));
        FrameLayout.LayoutParams bottom = new FrameLayout.LayoutParams(dp(large ? 13 : 5), dp(1),
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        bottom.bottomMargin = dp(large ? 4 : 3);
        phone.addView(handle, bottom);
        return phone;
    }

    private LinearLayout card() {
        LinearLayout card = PersonUi.card(overview);
        int horizontal = dp(10), vertical = dp(8);
        card.setPaddingRelative(horizontal, vertical, horizontal, vertical);
        LinearLayout.LayoutParams size = (LinearLayout.LayoutParams) card.getLayoutParams();
        size.bottomMargin = dp(8);
        card.setLayoutParams(size);
        return card;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private ImageView icon(int glyph) {
        ImageView icon = new ImageView(context);
        icon.setImageResource(glyph);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImageTintList(ColorStateList.valueOf(context.getColor(R.color.accent_text)));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    private TextView text(int label, int size, int color, boolean strong) {
        return BlackmailViews.text(context, context.getText(label), size, color, strong);
    }

    private GradientDrawable surface(int color, int radius) {
        GradientDrawable surface = new GradientDrawable();
        surface.setColor(context.getColor(color));
        surface.setCornerRadius(dp(radius));
        return surface;
    }

    private int dp(int size) { return PersonUi.dp(context, size); }

    private static int summary(String scope) {
        return switch (scope) {
            case "sms" -> R.string.device_access_messages_summary;
            case "notifications" -> R.string.device_access_notifications_summary;
            case "contacts" -> R.string.device_access_contacts_summary;
            case "apps" -> R.string.device_access_apps_summary;
            case "files" -> R.string.device_access_files_summary;
            default -> throw new IllegalArgumentException("Unknown dashboard scope");
        };
    }
}
