package com.subhub.app.security;

import android.app.Activity;
import android.widget.EditText;
import com.subhub.app.R;
import com.subhub.app.people.People;
import com.subhub.app.penance.TamperTributeReporter;

/** A Both workspace PIN and a paired peer's code authorize distinct operations. */
final class ControllerCredentialChoice {
    private final Activity activity;
    private final EditText input;
    private final KeyholderProvider provider;
    private final boolean workspaceOnly;

    ControllerCredentialChoice(Activity activity, EditText input, boolean workspaceOnly) {
        this.activity = activity;
        this.input = input;
        this.workspaceOnly = workspaceOnly;
        provider = People.keyholder();
    }

    boolean verify() {
        if (workspaceOnly) {
            if (isCurrentAuthority() && ControllerPinManager.verifyLocalDomWorkspace(activity, input.getText().toString()))
                return true;
            input.setError(activity.getString(R.string.controller_pin_wrong));
            return false;
        }
        ControllerAuthenticator.Result result;
        try {
            result = isCurrentAuthority() ? provider.verifyCode(input.getText().toString())
                    : ControllerAuthenticator.Result.UNAVAILABLE;
        } catch (RuntimeException unavailable) {
            result = ControllerAuthenticator.Result.UNAVAILABLE;
        }
        if (result == ControllerAuthenticator.Result.SUCCESS)
            return ControllerPinManager.isSessionUnlocked();
        if (result == ControllerAuthenticator.Result.INVALID) TamperTributeReporter.record(activity);
        input.setError(activity.getString(result == ControllerAuthenticator.Result.THROTTLED
                ? R.string.keyholder_remote_throttled : result == ControllerAuthenticator.Result.INVALID
                ? R.string.authenticator_invalid : R.string.keyholder_remote_code_unavailable));
        return false;
    }

    boolean isCurrentAuthority() {
        if (workspaceOnly) return ControllerPinManager.canUnlockLocalDomWorkspace(activity);
        return provider == People.keyholder()
                && ControllerPinManager.remoteKeyholderState() == KeyholderProvider.State.READY;
    }
}
