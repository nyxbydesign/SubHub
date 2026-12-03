package com.subhub.app.security;

import android.app.Activity;
import android.content.Context;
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
    private ControllerPinManager.RecoveryWitness pairedPinRecovery;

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
        if (requested == DeviceRolePreferences.Mode.BOTH && pairedPinRecovery != null) {
            if (ControllerPinManager.isPairedBothPinRecoveryCurrent(activity, pairedPinRecovery))
                ControllerPinGate.recoverPairedBothPin(activity, pairedPinRecovery, this::roleChanged, this::refresh);
            else refresh();
            return;
        }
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
        Context app = activity.getApplicationContext();
        render(selected, false, true, null);
        work.load(authorityJob, () -> {
            KeyholderProvider.State state = provider.state();
            boolean local = state == KeyholderProvider.State.NONE && People.isLocalConfigurationAllowed();
            ControllerPinManager.RecoveryWitness recovery = selected == DeviceRolePreferences.Mode.BOTH
                    && state == KeyholderProvider.State.READY
                    ? ControllerPinManager.capturePairedBothPinRecovery(app) : null;
            return new AuthorityDisplay(local, state == KeyholderProvider.State.UNAVAILABLE, recovery);
        }, display -> {
            if (!isAttachedToWindow()) return;
            if (People.keyholder() != provider || DeviceRolePreferences.get(activity) != selected) {
                refresh(); return;
            }
            render(selected, display.local, display.unavailable,
                    display.recovery != null && ControllerPinManager.isPairedBothPinRecoveryCurrent(app, display.recovery)
                            ? display.recovery : null);
        }, failure -> { if (isAttachedToWindow()) render(DeviceRolePreferences.get(activity), false, true, null); });
    }
    private void render(DeviceRolePreferences.Mode selected, boolean local, boolean unavailable,
            ControllerPinManager.RecoveryWitness recovery) {
        pairedPinRecovery = recovery;
        select(selected);
        for (int index = 0; index < choices.getChildCount(); index++) {
            View choice = choices.getChildAt(index);
            choice.setEnabled(local || recovery != null && choice.getTag().equals("device_role:BOTH"));
        }
        status.setText(local ? "" : activity.getString(recovery != null ? R.string.device_role_paired_pin_required
                : unavailable ? R.string.device_role_unavailable : R.string.device_role_managed));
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
        final ControllerPinManager.RecoveryWitness recovery;
        AuthorityDisplay(boolean local, boolean unavailable, ControllerPinManager.RecoveryWitness recovery) {
            this.local = local; this.unavailable = unavailable;
            this.recovery = recovery;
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
