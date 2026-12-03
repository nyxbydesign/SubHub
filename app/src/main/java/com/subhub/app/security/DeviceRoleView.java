package com.subhub.app.security;

import android.app.Activity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import com.subhub.app.R;
import com.subhub.app.people.People;
import com.subhub.app.people.PersonUi;

/** Device role selector for Settings. */
public final class DeviceRoleView extends LinearLayout {
    private final Activity activity;
    private final Runnable changed;
    private final RadioGroup choices;
    private final TextView status;
    private final com.subhub.app.util.AsyncUiScope work;
    private final String authorityJob = "device-role-authority:" + View.generateViewId();

    public DeviceRoleView(Activity activity, Runnable changed) {
        super(activity);
        this.activity = activity;
        this.changed = changed;
        work = com.subhub.app.util.AsyncUiScope.forContext(activity);
        setOrientation(VERTICAL);
        setTag("device_role_selector");
        PersonUi.text(this, activity.getString(R.string.device_role_title), true);
        choices = new RadioGroup(activity);
        choices.setOrientation(VERTICAL);
        addView(choices, new LinearLayout.LayoutParams(-1, -2));
        int[] labels = {R.string.device_role_dom_only, R.string.device_role_sub_only, R.string.device_role_both};
        int index = 0;
        for (DeviceRolePreferences.Mode mode : DeviceRolePreferences.Mode.values()) {
            RadioButton choice = new RadioButton(activity);
            choice.setId(View.generateViewId());
            choice.setTag("device_role:" + mode.name());
            choice.setText(labels[index++]);
            choice.setMinHeight(PersonUi.dp(activity, 48));
            choice.setOnClickListener(view -> request(mode));
            choices.addView(choice, new RadioGroup.LayoutParams(-1, -2));
        }
        status = PersonUi.text(this, "", false);
        status.setId(R.id.device_role_status);
        refresh();
    }

    private void request(DeviceRolePreferences.Mode requested) {
        DeviceRolePreferences.Mode current = DeviceRolePreferences.get(activity);
        select(current);
        if (!localAuthority()) return;
        if (requested == DeviceRolePreferences.Mode.BOTH) {
            if (current != requested || !ControllerPinManager.isConfigured(activity))
                ControllerPinGate.setupBothPin(activity, this::roleChanged);
            return;
        }
        if (requested == current) return;
        if (requested == DeviceRolePreferences.Mode.DOM_ONLY && DeviceRolePreferences.hasSubProtection(activity)) {
            showStatus(R.string.device_role_end_session); return;
        }
        if (current == DeviceRolePreferences.Mode.BOTH && ControllerPinManager.isConfigured(activity)
                && !DeviceRolePreferences.isDomWorkspace(activity)) {
            showStatus(R.string.device_role_switch_to_dom_first);
            return;
        }
        apply(requested);
    }

    private void select(DeviceRolePreferences.Mode mode) {
        View choice = choices.findViewWithTag("device_role:" + mode.name());
        choices.check(choice.getId());
    }

    public void refresh() {
        // A witness read can decrypt credentials through Binder. Rendering must never wait for it.
        if (work.isPending(authorityJob)) return;
        DeviceRolePreferences.Mode selected = DeviceRolePreferences.get(activity);
        KeyholderProvider provider = People.keyholder();
        render(selected, false, true);
        work.load(authorityJob, () -> {
            KeyholderProvider.State state = provider.state();
            boolean local = state == KeyholderProvider.State.NONE && People.isLocalConfigurationAllowed();
            return new AuthorityDisplay(local, state == KeyholderProvider.State.UNAVAILABLE);
        }, display -> {
            if (!isAttachedToWindow()) return;
            if (People.keyholder() != provider || DeviceRolePreferences.get(activity) != selected) {
                refresh(); return;
            }
            render(selected, display.local, display.unavailable);
        }, failure -> { if (isAttachedToWindow()) render(DeviceRolePreferences.get(activity), false, true); });
    }
    private void render(DeviceRolePreferences.Mode selected, boolean local, boolean unavailable) {
        select(selected);
        for (int index = 0; index < choices.getChildCount(); index++)
            choices.getChildAt(index).setEnabled(local);
        status.setText(local ? "" : activity.getString(unavailable
                ? R.string.device_role_unavailable : R.string.device_role_managed));
        status.setVisibility(local ? GONE : VISIBLE);
    }
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        refresh();
    }
    @Override protected void onDetachedFromWindow() {
        work.cancel(authorityJob);
        super.onDetachedFromWindow();
    }
    private static final class AuthorityDisplay {
        final boolean local, unavailable;
        AuthorityDisplay(boolean local, boolean unavailable) {
            this.local = local; this.unavailable = unavailable;
        }
    }
    private boolean localAuthority() {
        try { return People.keyholder().state() == KeyholderProvider.State.NONE && People.isLocalConfigurationAllowed(); }
        catch (RuntimeException unavailable) { return false; }
    }
    private void apply(DeviceRolePreferences.Mode mode) {
        if (DeviceRolePreferences.set(activity, mode)) {
            roleChanged();
        } else {
            refresh(); showStatus(R.string.device_role_change_unavailable);
        }
    }
    private void roleChanged() { refresh(); changed.run(); }
    private void showStatus(int text) { status.setText(text); status.setVisibility(VISIBLE); }
}
