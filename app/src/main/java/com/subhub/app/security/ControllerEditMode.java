package com.subhub.app.security;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.TextView;

import com.subhub.app.MainActivity;
import com.subhub.app.R;

/** Shared Dom/Sub workspace switch for Both devices. */
public final class ControllerEditMode {
    public interface Listener {
        void onEditStateChanged(boolean editing);
    }

    private final Activity activity;
    private final TextView button;
    private final Listener listener;

    private ControllerEditMode(Activity activity, TextView button, Listener listener) {
        this.activity = activity;
        this.button = button;
        this.listener = listener;
        boolean activePactSurface = supportsSubSurface();
        if ((!ControllerPinManager.isDomModeActive()
                || !com.subhub.app.people.People.isLocalConfigurationAllowed()
                || !com.subhub.app.people.PersonRoutes.isLocalTarget(activity.getIntent())) && !(activity instanceof MainActivity)
                && !activePactSurface) {
            button.setVisibility(View.GONE);
            listener.onEditStateChanged(false);
            return;
        }
        button.setOnClickListener(view -> toggle());
        refresh();
    }

    public static ControllerEditMode bind(
            Activity activity, TextView button, Listener listener) {
        return new ControllerEditMode(activity, button, listener);
    }

    public static void renderButton(Activity activity, TextView button) {
        boolean domWorkspace = DeviceRolePreferences.isDomWorkspace(activity);
        button.setVisibility(canSwitchWorkspace(activity) ? View.VISIBLE : View.GONE);
        button.setText(domWorkspace ? R.string.role_dom : R.string.role_sub);
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0);
        button.setContentDescription(activity.getString(domWorkspace ? R.string.role_enter_sub : R.string.role_enter_dom));
        androidx.appcompat.widget.TooltipCompat.setTooltipText(button, button.getContentDescription());
        button.setSelected(domWorkspace);
        TextView badge = activity.findViewById(R.id.header_role_badge);
        if (badge != null) badge.setText(domWorkspace ? R.string.role_dom : R.string.role_sub);
    }

    public static boolean canSwitchWorkspace(Context context) {
        return DeviceRolePreferences.get(context) == DeviceRolePreferences.Mode.BOTH;
    }

    public boolean isEditing() {
        return ControllerPinManager.isDomModeActive()
                && com.subhub.app.people.People.isLocalConfigurationAllowed()
                && com.subhub.app.people.PersonRoutes.isLocalTarget(activity.getIntent());
    }

    public void refresh() {
        renderButton(activity, button);
        listener.onEditStateChanged(isEditing());
    }

    public void setEditable(View... views) {
        boolean editing = isEditing();
        for (View view : views) {
            if (view != null) view.setEnabled(editing);
        }
    }

    private void toggle() {
        if (supportsSubSurface()) switchWorkspace(activity, this::refresh);
        else switchWorkspace(activity, () -> returnHome(activity));
    }

    private boolean supportsSubSurface() {
        // The popup editor retains its read-only safety stop in Sub space.
        return activity instanceof com.subhub.app.popup.PopupStormActivity;
    }

    public static void switchWorkspace(Activity activity, Runnable switched) {
        if (!canSwitchWorkspace(activity)) return;
        if (DeviceRolePreferences.isDomWorkspace(activity)) {
            ControllerPinManager.enterSubMode();
            if (!DeviceRolePreferences.isDomWorkspace(activity)) switched.run();
        } else {
            ControllerPinGate.unlockDomWorkspace(activity, switched, false);
        }
    }

    public static void switchWorkspace(Activity activity) {
        switchWorkspace(activity, () -> returnHome(activity));
    }

    private static void returnHome(Activity activity) {
        if (activity instanceof MainActivity) return;
        activity.startActivity(new Intent(activity, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        activity.finish();
        activity.overridePendingTransition(R.anim.subhub_page_pop_enter,
                R.anim.subhub_page_pop_exit);
    }
}
