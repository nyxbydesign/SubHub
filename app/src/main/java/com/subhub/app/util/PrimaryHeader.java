package com.subhub.app.util;

import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.DrawableRes;
import androidx.annotation.StringRes;
import androidx.core.view.ViewCompat;

import com.subhub.app.R;
import com.subhub.app.security.ControllerEditMode;

/** Shared, accessible header geometry for primary destinations and secondary pages. */
public final class PrimaryHeader {
    private PrimaryHeader() {}

    public static void bind(View root, @DrawableRes int iconRes, @StringRes int titleRes,
            @StringRes int subtitleRes) {
        bind(root, iconRes, titleRes, subtitleRes, false);
    }

    public static void bindPrimary(View root, @DrawableRes int iconRes, @StringRes int titleRes,
            @StringRes int subtitleRes) {
        bind(root, iconRes, titleRes, subtitleRes, true);
    }

    private static void bind(View root, @DrawableRes int iconRes, @StringRes int titleRes,
            @StringRes int subtitleRes, boolean keepIcon) {
        ImageView icon = root.findViewById(R.id.primary_header_icon);
        TextView title = root.findViewById(R.id.primary_header_title);
        TextView subtitle = root.findViewById(R.id.primary_header_subtitle);
        icon.setImageResource(iconRes);
        icon.setContentDescription(null);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ViewCompat.setAccessibilityHeading(title, true);
        if (keepIcon && iconRes != 0 && android.os.Build.VERSION.SDK_INT >= 29) {
            title.setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED);
            title.setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_FULL);
        }
        title.setText(titleRes);
        TextView role = root.findViewById(R.id.header_role_badge);
        if (role != null) role.setText(com.subhub.app.security.DeviceRolePreferences.isDomWorkspace(root.getContext())
                ? R.string.role_dom : R.string.role_sub);
        subtitle.setText(subtitleRes == 0 ? "" : root.getResources().getString(subtitleRes));
        subtitle.setVisibility(subtitleRes == 0 ? View.GONE : View.VISIBLE);
        fitHeader(root, icon, title, iconRes != 0, keepIcon);
    }

    public static void bindSecondary(View root, @StringRes int titleRes,
            boolean controllerControl) {
        backButton(root).setVisibility(View.VISIBLE);
        editLockButton(root).setVisibility(controllerControl ? View.VISIBLE : View.GONE);
        bind(root, 0, titleRes, 0);
    }

    public static void settings(android.app.Activity activity, View root, boolean selected) {
        ImageView settings = root.findViewById(R.id.primary_header_settings);
        if (settings == null) return;
        settings.setVisibility(View.VISIBLE);
        updateRoleVisibility(root);
        settings.setSelected(selected);
        ViewCompat.setAccessibilityDelegate(settings, new androidx.core.view.AccessibilityDelegateCompat() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        settings.setOnClickListener(view -> {
            if (!(activity instanceof com.subhub.app.settings.GlobalSettingsActivity))
                activity.startActivity(new android.content.Intent(activity,
                        com.subhub.app.settings.GlobalSettingsActivity.class));
        });
    }

    private static void updateRoleVisibility(View root) {
        View control = editLockButton(root);
        boolean canSwitch = ControllerEditMode.canSwitchWorkspace(root.getContext());
        if (!canSwitch) control.setVisibility(View.GONE);
        View settings = root.findViewById(R.id.primary_header_settings);
        boolean singleRoleShell = !canSwitch && backButton(root).getVisibility() == View.GONE
                && settings != null && settings.getVisibility() == View.VISIBLE;
        View badge = root.findViewById(R.id.header_role_badge);
        badge.setVisibility(control.getVisibility() == View.GONE && !singleRoleShell ? View.VISIBLE : View.GONE);
    }

    private static void fitHeader(View root, ImageView icon, TextView title, boolean hasIcon, boolean keepIcon) {
        updateRoleVisibility(root);
        TextView control = editLockButton(root);
        ViewGroup header = (ViewGroup) view(root);
        float density = root.getResources().getDisplayMetrics().density;
        int widthDp = root.getResources().getConfiguration().screenWidthDp;
        int controlMinimum = Math.round(48 * density);
        control.setMinWidth(controlMinimum);
        control.setMinimumWidth(controlMinimum);
        control.setSingleLine(false);
        control.setEllipsize(null);
        TextView badge = root.findViewById(R.id.header_role_badge);
        TextView back = backButton(root);
        back.setText("");
        back.setContentDescription(root.getResources().getString(R.string.back));
        androidx.appcompat.widget.TooltipCompat.setTooltipText(back,
                root.getResources().getString(R.string.back));
        back.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_shell_back, 0, 0, 0);
        back.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(
                root.getContext().getColor(R.color.text_primary)));
        int headerWidth = Math.round(widthDp * density) - 2 * root.getResources()
                .getDimensionPixelSize(R.dimen.page_margin);
        int controlWidth = control.getVisibility() == View.GONE ? 0
                : Math.max(control.getMinWidth(), (int) Math.ceil(
                control.getPaint().measureText(control.getText().toString()))
                + control.getPaddingLeft() + control.getPaddingRight());
        int backWidth = back.getVisibility() == View.GONE ? 0
                : Math.round(48 * density);
        ViewGroup.MarginLayoutParams bodyParams =
                (ViewGroup.MarginLayoutParams) root.findViewById(R.id.primary_header_copy).getLayoutParams();
        int iconWidth = root.getResources().getDimensionPixelSize(R.dimen.primary_header_icon_size);
        int textWidth = headerWidth - header.getPaddingLeft() - header.getPaddingRight()
                - backWidth - iconWidth - Math.round(19 * density) - controlWidth;
        View settings = root.findViewById(R.id.primary_header_settings);
        if (settings != null && settings.getVisibility() == View.VISIBLE)
            textWidth -= Math.round(48 * density);
        if (badge.getVisibility() == View.VISIBLE) textWidth -= (int) Math.ceil(
                badge.getPaint().measureText(badge.getText().toString()))
                + badge.getPaddingLeft() + badge.getPaddingRight() + Math.round(8 * density);
        boolean showIcon = hasIcon
                && (keepIcon || title.getPaint().measureText(title.getText().toString()) <= textWidth);
        icon.setVisibility(showIcon ? View.VISIBLE : View.GONE);
        bodyParams.setMarginStart(showIcon || backWidth > 0 ? Math.round(11 * density) : 0);
        View body = root.findViewById(R.id.primary_header_copy);
        body.setLayoutParams(bodyParams);
    }

    @DrawableRes public static int icon(SubHubNavigation.Screen screen) {
        switch (screen) {
            case PEOPLE: return R.drawable.ic_nav_people;
            case CONTRACT: return R.drawable.ic_nav_contract;
            case TASKS: return R.drawable.ic_nav_tasks;
            case POINTS: return R.drawable.ic_nav_points;
            case ACTIVITY: return R.drawable.ic_shell_activity;
            case STATS: return R.drawable.ic_nav_stats;
            case PROFILE: return R.drawable.ic_nav_profile;
            case CENSOR: return R.drawable.ic_nav_censor;
            case LIMITS: return R.drawable.ic_nav_limits;
            case MONEY: return R.drawable.ic_nav_money;
            case ATMOSPHERE: return R.drawable.ic_atmosphere;
            case SETTINGS: return R.drawable.ic_tab_settings;
            default: return R.drawable.ic_tab_home;
        }
    }

    public static View view(View root) {
        return root.findViewById(R.id.primary_header);
    }

    public static TextView backButton(View root) {
        return root.findViewById(R.id.button_back);
    }

    public static TextView editLockButton(View root) {
        return root.findViewById(R.id.button_edit_lock);
    }

    public static TextView subtitle(View root) {
        return root.findViewById(R.id.primary_header_subtitle);
    }
}
