package com.subhub.app.security;

import android.app.Activity;
import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.ViewGroup;
import android.view.Window;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.subhub.app.R;
import com.subhub.app.penance.TamperTributeReporter;
import com.subhub.app.util.AsyncUiScope;
import com.subhub.app.util.ThemedDialogs;

/** Consistent setup and unlock dialogs for settings-changing surfaces. */
public final class ControllerPinGate {
    private ControllerPinGate() {}

    /** Selecting Both creates its workspace switch PIN before changing the device role. */
    public static void setupBothPin(Activity activity, Runnable changed) {
        setupBothPin(activity, null, false, changed);
    }

    private static void setupBothPin(Activity activity, ControllerPinManager.FirstLocalPinWitness firstLocal,
            boolean enterWorkspace, Runnable changed) {
        Context app = activity.getApplicationContext();
        KeyholderProvider provider = com.subhub.app.people.People.keyholder();
        java.util.function.BooleanSupplier current = firstLocal == null ? () -> allowsLocalSetup(provider)
                : () -> ControllerPinManager.isFirstLocalPinCurrent(app, firstLocal);
        if (!current.getAsBoolean()) { notifyLocked(activity); return; }
        LinearLayout panel = ThemedDialogs.formPanel(activity);
        panel.addView(ThemedDialogs.formTitle(activity, activity.getString(R.string.controller_pin_setup_title)));
        panel.addView(explainer(activity, activity.getString(R.string.controller_pin_setup_body)));
        EditText pin = pinInput(activity, R.string.controller_pin_label);
        EditText confirmation = pinInput(activity, R.string.controller_pin_confirm_label);
        panel.addView(pin);
        panel.addView(confirmation);
        AsyncUiScope work = AsyncUiScope.forContext(activity);
        String job = "first-local-dom-pin:" + android.view.View.generateViewId();
        AlertDialog dialog = ThemedDialogs.builder(activity).setView(panel)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.controller_pin_set, null).create();
        dialog.setOnShowListener(ignored -> {
            styleSecureDialog(dialog);
            bindSubmit(dialog, pin, confirmation);
            com.subhub.app.util.InputFocusPolicy.focusController(dialog, pin);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                if (work.isPending(job)) return;
                if (!current.getAsBoolean()) { dialog.dismiss(); return; }
                String value = pin.getText().toString();
                if (!value.matches("[0-9]{4,12}")) {
                    pin.setError(activity.getString(R.string.controller_pin_invalid));
                } else if (!value.contentEquals(confirmation.getText())) {
                    confirmation.setError(activity.getString(R.string.controller_pin_mismatch));
                } else if (firstLocal != null) {
                    setRecoveryFormEnabled(dialog, false, pin, confirmation);
                    work.loadSerial(job, () -> ControllerPinManager.enrollFirstLocalPin(app, firstLocal, value)
                                    && (!enterWorkspace || ControllerPinManager.verifyLocalDomWorkspace(app, value)),
                            saved -> {
                                dialog.dismiss();
                                if (saved) changed.run();
                                else showLocalPinSaveUnavailable(activity);
                            }, failure -> {
                                dialog.dismiss();
                                showLocalPinSaveUnavailable(activity);
                            });
                } else if (!DeviceRolePreferences.enableBoth(activity, value)) {
                    pin.setError(activity.getString(R.string.device_role_pin_save_unavailable));
                } else {
                    dialog.dismiss();
                    changed.run();
                }
            });
        });
        dialog.show();
        watchAuthority(activity, dialog, () -> work.isPending(job) || current.getAsBoolean(), () -> {});
    }

    private static void showLocalPinSaveUnavailable(Activity activity) {
        android.widget.Toast.makeText(activity, R.string.device_role_pin_save_unavailable,
                android.widget.Toast.LENGTH_LONG).show();
    }

    /** A paired legacy Both device can enroll only its missing workspace switch PIN. */
    static void recoverPairedBothPin(Activity activity, ControllerPinManager.RecoveryWitness witness,
            Runnable changed, Runnable refresh) {
        Context app = activity.getApplicationContext();
        if (!ControllerPinManager.isPairedBothPinRecoveryCurrent(app, witness)) return;
        LinearLayout panel = ThemedDialogs.formPanel(activity);
        panel.addView(ThemedDialogs.formTitle(activity, activity.getString(R.string.controller_pin_setup_title)));
        panel.addView(explainer(activity, activity.getString(R.string.device_role_paired_pin_setup_body)));
        EditText code = pinInput(activity, R.string.authenticator_code);
        com.subhub.app.util.InputBounds.limit(code, 6);
        EditText pin = pinInput(activity, R.string.controller_pin_label);
        EditText confirmation = pinInput(activity, R.string.controller_pin_confirm_label);
        panel.addView(code);
        panel.addView(pin);
        panel.addView(confirmation);
        AsyncUiScope work = AsyncUiScope.forContext(activity);
        String job = "paired-switch-pin-setup:" + android.view.View.generateViewId();
        AlertDialog dialog = ThemedDialogs.builder(activity).setView(panel)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.controller_pin_set, null).create();
        dialog.setOnShowListener(ignored -> {
            styleSecureDialog(dialog);
            bindSubmit(dialog, confirmation);
            com.subhub.app.util.InputFocusPolicy.focusController(dialog, code);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                if (work.isPending(job)) return;
                if (!ControllerPinManager.isPairedBothPinRecoveryCurrent(app, witness)) {
                    pairedSetupUnavailable(activity, dialog, refresh);
                    return;
                }
                String value = pin.getText().toString();
                if (!value.matches("[0-9]{4,12}")) {
                    pin.setError(activity.getString(R.string.controller_pin_invalid));
                    return;
                }
                if (!value.contentEquals(confirmation.getText())) {
                    confirmation.setError(activity.getString(R.string.controller_pin_mismatch));
                    return;
                }
                String freshCode = code.getText().toString();
                if (!freshCode.matches("[0-9]{6}")) {
                    code.setError(activity.getString(R.string.authenticator_invalid));
                    return;
                }
                code.getText().clear();
                setRecoveryFormEnabled(dialog, false, code, pin, confirmation);
                work.loadSerial(job, () -> {
                            ControllerAuthenticator.Result result =
                                    ControllerPinManager.enrollPairedBothPin(app, witness, value, freshCode);
                            if (result == ControllerAuthenticator.Result.INVALID
                                    && ControllerPinManager.isPairedBothPinRecoveryCurrent(app, witness)) {
                                // Ledger work must neither hold the PIN form nor depend on its lifecycle.
                                java.util.concurrent.CompletableFuture.runAsync(() -> TamperTributeReporter.record(app));
                            }
                            return result;
                        },
                        result -> {
                            if (!dialog.isShowing()) return;
                            if (result == ControllerAuthenticator.Result.SUCCESS) {
                                dialog.dismiss();
                                changed.run();
                            } else if (result == ControllerAuthenticator.Result.UNAVAILABLE
                                    || !ControllerPinManager.isPairedBothPinRecoveryCurrent(app, witness)) {
                                pairedSetupUnavailable(activity, dialog, refresh);
                            } else {
                                setRecoveryFormEnabled(dialog, true, code, pin, confirmation);
                                code.requestFocus();
                                code.setError(activity.getString(result == ControllerAuthenticator.Result.THROTTLED
                                        ? R.string.keyholder_remote_throttled : R.string.authenticator_invalid));
                            }
                        }, failure -> pairedSetupUnavailable(activity, dialog, refresh));
            });
        });
        dialog.show();
        watchAuthority(activity, dialog, () -> work.isPending(job)
                || ControllerPinManager.isPairedBothPinRecoveryCurrent(app, witness), refresh);
    }

    private static void setRecoveryFormEnabled(AlertDialog dialog, boolean enabled, EditText... fields) {
        dialog.setCancelable(enabled);
        dialog.setCanceledOnTouchOutside(enabled);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(enabled);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(enabled);
        for (EditText field : fields) field.setEnabled(enabled);
    }

    private static void pairedSetupUnavailable(Activity activity, AlertDialog dialog, Runnable refresh) {
        if (!dialog.isShowing()) return;
        dialog.dismiss();
        refresh.run();
        android.widget.Toast.makeText(activity, R.string.device_role_paired_pin_setup_unavailable,
                android.widget.Toast.LENGTH_LONG).show();
    }

    private static boolean allowsLocalSetup(KeyholderProvider provider) {
        return provider == com.subhub.app.people.People.keyholder()
                && keyholderState() == KeyholderProvider.State.NONE
                && com.subhub.app.people.People.isLocalConfigurationAllowed();
    }

    private static KeyholderProvider.State keyholderState() {
        return ControllerPinManager.remoteKeyholderState();
    }

    /** A protected action never opens an authentication dialog or changes the current role. */
    public static void require(Activity activity, Runnable authorized, boolean finishIfLocked) {
        if (ControllerPinManager.isDomModeActive()) {
            authorized.run();
            return;
        }
        notifyLocked(activity);
        if (finishIfLocked) activity.finish();
    }

    public static void notifyLocked(android.content.Context context) {
        android.widget.Toast.makeText(context, keyholderState() == KeyholderProvider.State.NONE
                ? R.string.controller_pin_unlock_title : R.string.keyholder_remote_unlock,
                android.widget.Toast.LENGTH_SHORT).show();
    }

    /** Keep protected actions readable and tappable so their existing guard can explain the lock. */
    public static void markLocked(android.view.View view) {
        boolean locked = !ControllerPinManager.isDomModeActive();
        view.setAlpha(locked ? .45f : 1f);
        androidx.core.view.ViewCompat.setStateDescription(view,
                locked ? view.getContext().getString(R.string.controller_pin_unlock_title) : null);
    }

    /** A paired Sub operation can obtain its own process-local authorization. */
    public static void unlockPaired(Activity activity, Runnable authorized, boolean finishOnCancel) {
        KeyholderProvider.State state = keyholderState();
        if (state == KeyholderProvider.State.READY && ControllerPinManager.isSessionUnlocked()) {
            authorized.run();
        } else {
            authenticatePaired(activity, authorized, finishOnCancel);
        }
    }

    /** Explicit Sub-to-Dom navigation on a Both device uses its local workspace PIN. */
    public static void unlockDomWorkspace(Activity activity, Runnable authorized, boolean finishOnCancel) {
        ControllerPinManager.FirstLocalPinWitness firstLocal = ControllerPinManager.captureFirstLocalPin(activity);
        if (DeviceRolePreferences.supportsDom(activity) && ControllerPinManager.isDomWorkspaceUnlocked()) {
            authorized.run();
        } else if (firstLocal != null) {
            setupBothPin(activity, firstLocal, true, authorized);
        } else if (ControllerPinManager.canUnlockLocalDomWorkspace(activity)) {
            showCredentialPrompt(activity, authorized, finishOnCancel, true);
        } else {
            notifyLocked(activity);
            if (finishOnCancel) activity.finish();
        }
    }

    /** A local PIN proof for deletion never switches workspace or borrows the paired authorization. */
    public static void confirmLocalDomRemoval(Activity activity, Runnable applied, Runnable refresh) {
        Context app = activity.getApplicationContext();
        ControllerPinManager.LocalDomRemovalWitness witness = ControllerPinManager.captureLocalDomRemoval(app);
        if (witness == null) {
            ControllerPinManager.FirstLocalPinWitness first = ControllerPinManager.captureFirstLocalPin(app);
            Runnable retry = () -> confirmLocalDomRemoval(activity, applied, refresh);
            if (first != null) {
                setupBothPin(activity, first, false, retry);
            } else {
                AsyncUiScope work = AsyncUiScope.forContext(activity);
                String job = "local-dom-removal-pin-recovery";
                if (!work.isPending(job)) {
                    work.load(job, () -> ControllerPinManager.capturePairedBothPinRecovery(app), paired -> {
                        if (paired != null) recoverPairedBothPin(activity, paired, retry, refresh);
                        else if (ControllerPinManager.canEnrollUnconfiguredLocalBoth(app)
                                && allowsLocalSetup(com.subhub.app.people.People.keyholder())) setupBothPin(activity, retry);
                        else showLocalDomRemovalUnavailable(activity);
                    }, failure -> showLocalDomRemovalUnavailable(activity));
                }
            }
            return;
        }
        LinearLayout panel = ThemedDialogs.formPanel(activity);
        panel.addView(ThemedDialogs.formTitle(activity, activity.getString(R.string.device_role_remove_dom_title)));
        panel.addView(explainer(activity, activity.getString(R.string.device_role_remove_dom_pin_body)));
        EditText pin = pinInput(activity, R.string.controller_pin_label);
        panel.addView(pin);
        AsyncUiScope work = AsyncUiScope.forContext(activity);
        String job = "verify-local-dom-removal:" + android.view.View.generateViewId();
        AlertDialog dialog = ThemedDialogs.builder(activity).setView(panel)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.device_role_remove_dom_continue, null).create();
        dialog.setOnShowListener(ignored -> {
            styleSecureDialog(dialog);
            bindSubmit(dialog, pin);
            com.subhub.app.util.InputFocusPolicy.focusController(dialog, pin);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                if (work.isPending(job)) return;
                String value = pin.getText().toString();
                if (!value.matches("[0-9]{4,12}")) {
                    pin.setError(activity.getString(R.string.controller_pin_invalid));
                    return;
                }
                setRecoveryFormEnabled(dialog, false, pin);
                work.load(job, () -> ControllerPinManager.verifyLocalDomRemoval(app, witness, value), authorization -> {
                    if (!dialog.isShowing()) return;
                    if (authorization != null) {
                        dialog.dismiss();
                        showLocalDomRemovalConfirmation(activity, authorization, applied, refresh);
                    } else if (ControllerPinManager.isLocalDomRemovalCurrent(app, witness)) {
                        setRecoveryFormEnabled(dialog, true, pin);
                        pin.setError(activity.getString(R.string.controller_pin_wrong));
                    } else {
                        dialog.dismiss();
                        refresh.run();
                        showLocalDomRemovalUnavailable(activity);
                    }
                }, failure -> {
                    dialog.dismiss();
                    refresh.run();
                    showLocalDomRemovalUnavailable(activity);
                });
            });
        });
        dialog.show();
        watchAuthority(activity, dialog, () -> work.isPending(job)
                || ControllerPinManager.isLocalDomRemovalCurrent(app, witness), refresh);
    }

    private static void showLocalDomRemovalConfirmation(Activity activity,
            ControllerPinManager.LocalDomRemovalAuthorization authorization, Runnable applied, Runnable refresh) {
        Context app = activity.getApplicationContext();
        AsyncUiScope work = AsyncUiScope.forContext(activity);
        String job = "remove-local-dom:" + android.view.View.generateViewId();
        LinearLayout panel = ThemedDialogs.formPanel(activity);
        panel.addView(ThemedDialogs.formTitle(activity, activity.getString(R.string.device_role_remove_dom_title)));
        panel.addView(explainer(activity, activity.getString(R.string.device_role_remove_dom_confirm_body)));
        AlertDialog dialog = ThemedDialogs.builder(activity).setView(panel)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.device_role_remove_dom_confirm, null).create();
        dialog.setOnShowListener(ignored -> {
            styleSecureDialog(dialog);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                if (work.isPending(job)) return;
                setRecoveryFormEnabled(dialog, false);
                work.loadSerial(job, () -> DeviceRolePreferences.beginLocalDomRemoval(app, authorization), saved -> {
                    dialog.dismiss();
                    if (saved) applied.run();
                    else {
                        refresh.run();
                        showLocalDomRemovalUnavailable(activity);
                    }
                }, failure -> {
                    dialog.dismiss();
                    refresh.run();
                    showLocalDomRemovalUnavailable(activity);
                });
            });
        });
        dialog.show();
        watchAuthority(activity, dialog, () -> work.isPending(job)
                || ControllerPinManager.isLocalDomRemovalAuthorized(app, authorization), refresh);
    }

    private static void showLocalDomRemovalUnavailable(Activity activity) {
        android.widget.Toast.makeText(activity, R.string.device_role_remove_dom_unavailable,
                android.widget.Toast.LENGTH_LONG).show();
    }

    public static void requireDomWorkspace(Activity activity, Runnable authorized, boolean finishIfLocked) {
        if (DeviceRolePreferences.supportsDom(activity) && ControllerPinManager.isDomWorkspaceUnlocked()) {
            authorized.run();
            return;
        }
        notifyLocked(activity);
        if (finishIfLocked) activity.finish();
    }

    /** Fresh authorization for an operation controlled by a paired peer. */
    public static void authenticatePaired(Activity activity, Runnable authorized, boolean finishOnCancel) {
        KeyholderProvider.State state = keyholderState();
        if (state == KeyholderProvider.State.READY) {
            showCredentialPrompt(activity, authorized, finishOnCancel, false);
        } else {
            android.widget.Toast.makeText(activity, state == KeyholderProvider.State.PENDING
                    ? R.string.keyholder_pairing_in_progress : R.string.keyholder_remote_code_unavailable,
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private static void showCredentialPrompt(Activity activity, Runnable authorized,
            boolean finishOnCancel, boolean workspaceOnly) {
        LinearLayout panel = ThemedDialogs.formPanel(activity);
        panel.addView(ThemedDialogs.formTitle(activity, activity.getString(workspaceOnly
                ? R.string.controller_pin_unlock_title : R.string.keyholder_remote_unlock)));
        panel.addView(explainer(activity, activity.getString(workspaceOnly
                ? R.string.controller_pin_unlock_body : R.string.keyholder_remote_unlock_help)));
        EditText pin = pinInput(activity, workspaceOnly ? R.string.controller_pin_label : R.string.authenticator_code);
        ControllerCredentialChoice credential = new ControllerCredentialChoice(activity, pin, workspaceOnly);
        panel.addView(pin);
        AlertDialog dialog = ThemedDialogs.builder(activity)
                .setView(panel)
                .setNegativeButton(android.R.string.cancel, (ignored, which) -> {
                    if (finishOnCancel) activity.finish();
                })
                .setPositiveButton(R.string.controller_pin_unlock, null)
                .setOnCancelListener(ignored -> {
                    if (finishOnCancel) activity.finish();
                }).create();
        dialog.setOnShowListener(ignored -> {
            styleSecureDialog(dialog);
            bindSubmit(dialog, pin);
            com.subhub.app.util.InputFocusPolicy.focusController(dialog, pin);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                if (credential.verify()) {
                    dialog.dismiss();
                    authorized.run();
                }
            });
        });
        dialog.show();
        watchAuthority(activity, dialog, credential::isCurrentAuthority, () -> {
            if (workspaceOnly) unlockDomWorkspace(activity, authorized, finishOnCancel);
            else notifyLocked(activity);
        });
    }

    private static void watchAuthority(Activity activity, AlertDialog dialog,
            java.util.function.BooleanSupplier current, Runnable changed) {
        android.os.Handler clock = new android.os.Handler(android.os.Looper.getMainLooper());
        Runnable observe = new Runnable() {
            @Override public void run() {
                if (!dialog.isShowing()) return;
                if (activity.isFinishing() || activity.isDestroyed()) { dialog.dismiss(); return; }
                if (!current.getAsBoolean()) { dialog.dismiss(); changed.run(); return; }
                clock.postDelayed(this, 250);
            }
        };
        dialog.setOnDismissListener(ignored -> clock.removeCallbacks(observe));
        clock.postDelayed(observe, 250);
    }

    /** Keyboard submission follows the existing validated button action. */
    public static void submitOnEnter(EditText input, Runnable submit) {
        input.setImeOptions((input.getImeOptions() & ~EditorInfo.IME_MASK_ACTION)
                | EditorInfo.IME_ACTION_DONE);
        input.setOnEditorActionListener((view, action, event) -> {
            if (event != null && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                if (event.getAction() == KeyEvent.ACTION_UP && event.getRepeatCount() == 0)
                    submit.run();
                return true;
            }
            if (action == EditorInfo.IME_ACTION_DONE || action == EditorInfo.IME_ACTION_GO
                    || action == EditorInfo.IME_ACTION_SEND) {
                submit.run();
                return true;
            }
            return false;
        });
    }

    private static void bindSubmit(AlertDialog dialog, EditText... inputs) {
        for (EditText input : inputs) submitOnEnter(input, () -> {
            if (dialog.isShowing()) dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        });
    }

    private static TextView explainer(Activity activity, String text) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextColor(activity.getColor(R.color.text_secondary));
        com.subhub.app.util.UiIdentity.textSize(view, R.dimen.ui_text_caption);
        view.setIncludeFontPadding(false);
        view.setPadding(0, 0, 0, dp(activity, 10));
        return view;
    }

    private static EditText pinInput(Activity activity, int hint) {
        EditText input = new EditText(activity);
        com.subhub.app.util.InputBounds.limit(input, 12);
        input.setHint(hint);
        input.setSaveEnabled(false);
        input.setSingleLine(true);
        input.setMaxLines(1);
        com.subhub.app.util.UiIdentity.inputType(input, InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                if (input.getError() != null) input.setError(null);
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        input.setBackgroundTintList(null);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = activity.getResources().getDimensionPixelSize(R.dimen.ui_gap_control);
        input.setLayoutParams(params);
        return input;
    }

    private static void styleSecureDialog(AlertDialog dialog) {
        Window window = dialog.getWindow();
        if (window != null) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        ThemedDialogs.styleForm(dialog);
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
