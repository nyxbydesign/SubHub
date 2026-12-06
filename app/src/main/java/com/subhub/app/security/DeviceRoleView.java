package com.subhub.app.security;

import android.app.Activity;
import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.subhub.app.R;
import com.subhub.app.people.People;
import com.subhub.app.people.PersonUi;
import com.subhub.app.security.DeviceRolePreferences.Mode;
import com.subhub.app.util.AsyncUiScope;

/** Device role selector for Settings. */
public final class DeviceRoleView extends LinearLayout {
    private final Activity activity;
    private final Runnable changed;
    private final DeviceRoleTiles choices;
    private final TextView status;
    private final TextView retry;
    private final AsyncUiScope work;
    private final String authorityJob = "device-role-authority:" + View.generateViewId();
    private final String enableDomJob = "device-role-enable-dom:" + View.generateViewId();
    private boolean retryingRemoval;

    public DeviceRoleView(Activity activity, Runnable changed) {
        super(activity);
        this.activity = activity;
        this.changed = changed;
        work = AsyncUiScope.forContext(activity);
        setOrientation(VERTICAL);
        setTag("device_role_selector");
        PersonUi.text(this, activity.getString(R.string.device_role_title), true);
        choices = new DeviceRoleTiles(activity, this::request);
        LinearLayout.LayoutParams tileLayout = new LinearLayout.LayoutParams(-1, -2);
        tileLayout.topMargin = getResources().getDimensionPixelSize(R.dimen.ui_gap_control);
        addView(choices, tileLayout);
        status = PersonUi.text(this, "", false);
        status.setId(R.id.device_role_status);
        status.setVisibility(GONE);
        retry = PersonUi.action(this, R.string.device_role_remove_dom_retry, this::retryRemoval, false);
        retry.setVisibility(GONE);
        render(DeviceRolePreferences.get(activity), false);
    }

    private void request(Mode requested) {
        Mode current = DeviceRolePreferences.get(activity);
        if (requested == current || work.isPending(enableDomJob)
                || DeviceRolePreferences.isLocalDomRemovalPending(activity)) return;
        status.setVisibility(GONE);
        if (current == Mode.SUB_ONLY && requested == Mode.BOTH) {
            enableDomSection();
            return;
        }
        if (current == Mode.BOTH && requested == Mode.SUB_ONLY) {
            ControllerPinGate.confirmLocalDomRemoval(activity, this::roleChanged, this::refresh);
            return;
        }
        if (!localAuthority()) return;
        if (requested == Mode.BOTH) {
            ControllerPinGate.setupBothPin(activity, this::roleChanged);
            return;
        }
        if (requested == Mode.DOM_ONLY && DeviceRolePreferences.hasSubProtection(activity)) {
            showStatus(R.string.device_role_end_session); return;
        }
        if (current == Mode.BOTH && ControllerPinManager.isConfigured(activity)
                && !DeviceRolePreferences.isDomWorkspace(activity)) {
            showStatus(R.string.device_role_switch_to_dom_first);
            return;
        }
        if (DeviceRolePreferences.set(activity, requested)) roleChanged();
        else changeUnavailable();
    }

    private void enableDomSection() {
        Context app = activity.getApplicationContext();
        work.cancel(authorityJob);
        choices.bind(Mode.SUB_ONLY, false, false);
        work.loadSerial(enableDomJob, () -> DeviceRolePreferences.get(app) == Mode.SUB_ONLY
                        && DeviceRolePreferences.setSubLocalDomSectionEnabled(app, true),
                saved -> {
                    if (!isAttachedToWindow()) return;
                    if (saved) roleChanged();
                    else changeUnavailable();
                }, failure -> { if (isAttachedToWindow()) changeUnavailable(); });
    }

    public void refresh() {
        if (work.isPending(authorityJob) || work.isPending(enableDomJob)) return;
        Mode selected = DeviceRolePreferences.get(activity);
        KeyholderProvider provider = People.keyholder();
        render(selected, false);
        work.load(authorityJob, () -> provider.state() == KeyholderProvider.State.NONE
                && People.isLocalConfigurationAllowed(), local -> {
            if (!isAttachedToWindow()) return;
            if (People.keyholder() != provider || DeviceRolePreferences.get(activity) != selected) {
                refresh(); return;
            }
            render(selected, local);
        }, failure -> { if (isAttachedToWindow()) render(DeviceRolePreferences.get(activity), false); });
    }

    private void render(Mode selected, boolean local) {
        boolean removing = DeviceRolePreferences.isLocalDomRemovalPending(activity);
        boolean pending = removing || work.isPending(enableDomJob);
        choices.bind(selected, !pending && local, !pending && selected != Mode.DOM_ONLY);
        retry.setVisibility(removing ? VISIBLE : GONE);
        retry.setEnabled(!retryingRemoval);
    }

    private void retryRemoval() {
        if (retryingRemoval) return;
        retryingRemoval = true;
        status.setVisibility(GONE);
        retry.setEnabled(false);
        DeviceRolePreferences.resumeLocalDomRemoval(activity, saved -> {
            retryingRemoval = false;
            if (!isAttachedToWindow()) return;
            if (saved) roleChanged();
            else {
                render(DeviceRolePreferences.get(activity), false);
                showStatus(R.string.device_role_remove_dom_unavailable);
            }
        });
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        refresh();
    }

    @Override protected void onDetachedFromWindow() {
        work.cancel(authorityJob);
        super.onDetachedFromWindow();
    }

    private boolean localAuthority() {
        try { return People.keyholder().state() == KeyholderProvider.State.NONE && People.isLocalConfigurationAllowed(); }
        catch (RuntimeException unavailable) { return false; }
    }

    private void changeUnavailable() { refresh(); showStatus(R.string.device_role_change_unavailable); }
    private void roleChanged() { refresh(); changed.run(); }
    private void showStatus(int text) { status.setText(text); status.setVisibility(VISIBLE); }
}
