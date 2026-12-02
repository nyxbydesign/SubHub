package com.subhub.app.remote;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.AppCompatEditText;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.SavedStateHandle;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import androidx.lifecycle.ViewModelStoreOwner;
import com.subhub.app.R;
import com.subhub.app.people.PersonId;
import com.subhub.app.people.PersonSnapshot;
import com.subhub.app.people.PersonUi;
import com.subhub.app.security.ControllerPinGate;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.util.AsyncUiScope;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Explicit profile actions keep receipts separate from the recipient's application proof. */
public final class RemoteSessionControls implements DefaultLifecycleObserver {
    interface Gateway {
        CompletableFuture<RemoteSessionRuntime.Snapshot> snapshot();
        CompletableFuture<RemoteSessionRuntime.Review> review(RemoteSessionCommands.Action action);
        CompletableFuture<String> confirm(RemoteSessionRuntime.Review review);
        default CompletableFuture<RemotePauseCommands.Snapshot> pauseSnapshot() {
            return CompletableFuture.completedFuture(RemotePauseCommands.Snapshot.EMPTY);
        }
        default CompletableFuture<String> pause(String target, int minutes) {
            CompletableFuture<String> unavailable = new CompletableFuture<>();
            unavailable.completeExceptionally(new UnsupportedOperationException("Session pause unavailable"));
            return unavailable;
        }
    }

    private record Read(RemoteSessionRuntime.Snapshot session, RemotePauseCommands.Snapshot pause) { }

    public static final class Operation extends ViewModel {
        final SavedStateHandle saved;
        CompletableFuture<String> pending;
        CompletableFuture<String> pendingPause;
        public Operation(SavedStateHandle saved) { this.saved = saved; }
    }

    private final Activity activity;
    private final android.content.Context application;
    private final LinearLayout parent, controls;
    private final PersonId person;
    private final PersonSnapshot observed;
    private final RemoteFeature feature;
    private final RemoteStore.Peer peer;
    private final Lifecycle lifecycle;
    private final AsyncUiScope work;
    private final Operation operation;
    private final Gateway gateway;
    private final Handler clock = new Handler(Looper.getMainLooper());
    private final String key;
    private RemoteSessionRuntime.Snapshot snapshot;
    private RemotePauseCommands.Snapshot pauseState = RemotePauseCommands.Snapshot.EMPTY;
    private TextView action, status, reason, pause, pauseStatus;
    private AlertDialog pauseDialog;
    private boolean pauseFailed;
    private boolean showingStop;
    private boolean reviewing, readUnavailable;
    private long observationEpoch;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!attached()) { lifecycle.removeObserver(RemoteSessionControls.this); return; }
            load();
            clock.postDelayed(this, 2000);
        }
    };

    RemoteSessionControls(Activity activity, LinearLayout parent, PersonSnapshot person, Gateway provided) {
        this.activity = activity; this.application = activity.getApplicationContext();
        this.parent = parent; this.person = person.id; this.observed = person;
        controls = PersonUi.column(activity); controls.setTag("remote_session_controls");
        feature = RemoteFeature.get(application);
        peer = new RemotePersonRepository(application, feature).peer(person.id);
        RemoteFeature backend = feature; RemoteStore.Peer selected = peer;
        gateway = provided != null ? provided : new Gateway() {
            public CompletableFuture<RemoteSessionRuntime.Snapshot> snapshot() { return backend.sessionSnapshot(selected); }
            public CompletableFuture<RemoteSessionRuntime.Review> review(RemoteSessionCommands.Action action) {
                return backend.reviewSession(selected, action);
            }
            public CompletableFuture<String> confirm(RemoteSessionRuntime.Review review) { return backend.confirmSession(review); }
            public CompletableFuture<RemotePauseCommands.Snapshot> pauseSnapshot() { return backend.pauseSnapshot(selected); }
            public CompletableFuture<String> pause(String target, int minutes) { return backend.pauseSession(selected, target, minutes); }
        };
        lifecycle = ((LifecycleOwner) activity).getLifecycle();
        work = AsyncUiScope.forContext(activity);
        key = "session-control:" + person.id.value();
        operation = new ViewModelProvider((ViewModelStoreOwner) activity).get(key, Operation.class);
    }

    void bind() {
        parent.addView(controls);
        android.view.LayoutInflater.from(activity).inflate(R.layout.view_remote_session_control, controls, true);
        action = controls.findViewById(R.id.remote_session_action_button);
        pause = controls.findViewById(R.id.remote_session_pause_button);
        pause.setOnClickListener(v -> choosePause());
        showAction(observed.serviceActive);
        action.setOnClickListener(v -> {
            if (showingStop) stop();
            else request(RemoteSessionCommands.Action.START);
        });
        status = PersonUi.text(controls, "", false);
        status.setTag("remote_session_status");
        status.setVisibility(View.GONE);
        pauseStatus = PersonUi.text(controls, "", false);
        pauseStatus.setTag("remote_session_pause_status");
        pauseStatus.setVisibility(View.GONE);
        reason = PersonUi.text(controls, "", false); reason.setTag("remote_session_reason");
        action.setEnabled(false);
        lifecycle.addObserver(this);
    }

    private boolean attached() {
        return !activity.isFinishing() && !activity.isDestroyed() && controls.getParent() == parent
                && controls.isAttachedToWindow() && lifecycle.getCurrentState().isAtLeast(Lifecycle.State.STARTED);
    }

    private boolean authorized() {
        if (peer == null || !feature.recoveryReady() || !DeviceRolePreferences.supportsDom(application)
                || !ControllerPinManager.isDomWorkspaceUnlocked() || !(ControllerPinManager.isLocalDomWorkspaceUnlocked()||ControllerPinManager.hasCredentials(application))) return false;
        RemoteStore.Peer current = feature.store.peer(peer.identity, peer.generation);
        return current != null && current.state == RemoteStore.State.ACTIVE
                && current.localRole == RemoteProtocol.Role.DOM;
    }

    private void load() {
        if (!attached()) return;
        if (!authorized()) { controls.removeAllViews(); onStop((LifecycleOwner) activity); return; }
        if (work.isPending(key + ":snapshot")) return;
        Gateway backend = gateway;
        long revision=ControllerPinManager.domWorkspaceRevision();
        work.load(key + ":snapshot", () -> new Read(backend.snapshot().get(15, TimeUnit.SECONDS),
                backend.pauseSnapshot().exceptionally(error -> RemotePauseCommands.Snapshot.EMPTY).get(5, TimeUnit.SECONDS)), value -> {
            if (!attached() || !authorized()||revision!=ControllerPinManager.domWorkspaceRevision()) return;
            if (!peer.identity.equals(value.session.peer) || !peer.generation.equals(value.session.generation)) { unavailable(); return; }
            snapshot = value.session; pauseState = value.pause; readUnavailable = false; render();
        }, failure -> {
            if (!attached()) return;
            if (!authorized()) { controls.removeAllViews(); onStop((LifecycleOwner) activity); return; }
            if (revision != ControllerPinManager.domWorkspaceRevision()) { unavailable(); return; }
            readFailed();
        });
    }

    private boolean busy() {
        return reviewing || operation.pending != null && !operation.pending.isDone()
                || snapshot != null && snapshot.latestResult != null && !snapshot.latestResult.state.terminal();
    }

    private void render() {
        // A stale active report still presents Stop, but never authorizes it. Unknown
        // state keeps the observed mode instead of advertising an unrelated Start.
        showAction(snapshot.supported
                ? snapshot.canStop || !snapshot.sessionIdentity.isEmpty()
                        || snapshot.idleFence.isEmpty() && observed.serviceActive
                : observed.serviceActive);
        action.setEnabled(!readUnavailable && !busy() && (showingStop
                ? snapshot.supported ? snapshot.canStop : legacyStopAvailable()
                : snapshot.supported && snapshot.canStart));
        RemoteSessionCommands.Result result = snapshot.latestResult;
        String queued = operation.saved.get("operation");
        status.setText(operation.pending != null && !operation.pending.isDone()
                ? activity.getString(R.string.role_action_pending)
                : queued != null && (result == null || !queued.equals(result.id))
                ? activity.getString(R.string.remote_unknown)
                : result != null ? activity.getString(stateLabel(result.state)) : "");
        status.setVisibility(status.length() == 0 ? View.GONE : View.VISIBLE);
        int explanation = !snapshot.supported ? R.string.remote_session_unsupported
                : reasonLabel(snapshot.reason);
        reason.setText(explanation == 0 ? "" : activity.getString(explanation));
        reason.setVisibility(explanation == 0 ? View.GONE : View.VISIBLE);
        renderPause();
    }

    private void renderPause() {
        boolean submitting = operation.pendingPause != null && !operation.pendingPause.isDone();
        pause.setVisibility(pauseState.target().isEmpty() ? View.GONE : View.VISIBLE);
        pause.setEnabled(!readUnavailable && !busy() && !submitting && pauseState.canPause());
        int label = submitting ? R.string.role_action_pending : pauseFailed ? R.string.remote_pause_failed
                : switch (pauseState.state()) {
                    case NONE -> 0;
                    case QUEUED -> R.string.remote_pause_queued;
                    case WAITING_FOR_RESULT -> R.string.remote_pause_waiting;
                    case APPLIED -> R.string.remote_pause_applied;
                    case REJECTED -> R.string.remote_pause_rejected;
                    case EXPIRED -> R.string.remote_pause_expired;
                };
        pauseStatus.setText(label == 0 ? "" : activity.getString(label));
        pauseStatus.setVisibility(label == 0 ? View.GONE : View.VISIBLE);
    }

    private void choosePause() {
        if (!attached() || !authorized() || !pause.isEnabled() || pauseDialog != null) return;
        String target = pauseState.target();
        ControllerPinGate.requireDomWorkspace(activity, () -> openPauseDialog(target), false);
    }

    private void openPauseDialog(String target) {
        if (!attached() || !authorized() || !pause.isEnabled() || !target.equals(pauseState.target())) return;
        AppCompatEditText input = new AppCompatEditText(activity);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});
        input.setHint(R.string.remote_pause_minutes);
        input.setSingleLine(true);
        LinearLayout form = PersonUi.column(activity);
        int inset = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        form.setPadding(inset, 0, inset, 0);
        form.addView(input, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(R.string.remote_pause_session)
                .setView(form).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.remote_pause_session, null).create();
        pauseDialog = dialog;
        dialog.setOnDismissListener(ignored -> pauseDialog = null);
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (!attached() || !authorized() || !pause.isEnabled() || !target.equals(pauseState.target())) {
                dialog.dismiss(); return;
            }
            int minutes;
            try { minutes = Integer.parseInt(input.getText().toString()); }
            catch (NumberFormatException invalid) { minutes = 0; }
            if (minutes < 1 || minutes > 1440) { input.setError(activity.getString(R.string.remote_pause_invalid_duration)); return; }
            dialog.dismiss();
            submitPause(target, minutes);
        }));
        dialog.show();
    }

    private void submitPause(String target, int minutes) {
        long revision = ControllerPinManager.domWorkspaceRevision();
        pauseFailed = false;
        CompletableFuture<String> pending = gateway.pause(target, minutes);
        operation.pendingPause = pending;
        renderPause();
        pending.whenComplete((id, error) -> clock.post(() -> {
            if (!attached() || !authorized() || revision != ControllerPinManager.domWorkspaceRevision()) return;
            pauseFailed = error != null;
            if (error == null) {
                pauseState = new RemotePauseCommands.Snapshot(target, RemotePauseCommands.State.QUEUED);
                load();
            }
            renderPause();
        }));
    }

    private void showAction(boolean stop) {
        showingStop = stop;
        action.setText(stop ? R.string.remote_session_stop : R.string.remote_session_start_action);
        action.setTag(stop ? "remote_session_stop" : "remote_session_start");
    }

    private boolean legacyStopAvailable() {
        return observed.serviceActive && observed.sync.runtime == PersonSnapshot.Freshness.CURRENT
                && observed.can(PersonSnapshot.Capability.END_SESSION) && !observed.sessionIdentity.isEmpty();
    }

    private void stop() {
        if (!attached() || !authorized() || snapshot == null || readUnavailable || busy()) return;
        if (snapshot.supported) request(RemoteSessionCommands.Action.STOP);
        else if (legacyStopAvailable()) {
            com.subhub.app.people.ConnectionUi provider = com.subhub.app.people.People.connectionUi();
            if (provider != null) provider.endSession(activity, person, observed.sessionIdentity);
        }
    }

    private void request(RemoteSessionCommands.Action action) {
        if (!attached() || !authorized() || snapshot == null || readUnavailable || busy()
                || (action == RemoteSessionCommands.Action.START ? !snapshot.canStart
                        : !snapshot.canStop)) return;
        RemoteSessionRuntime.Snapshot source = snapshot;
        ControllerPinGate.requireDomWorkspace(activity, () -> review(action, source), false);
    }

    private void review(RemoteSessionCommands.Action action, RemoteSessionRuntime.Snapshot source) {
        if (!attached() || !authorized() || busy() || snapshot == null
                || !source.sourceWitness.equals(snapshot.sourceWitness)) return;
        reviewing = true; render();
        long epoch = observationEpoch;
        long revision=ControllerPinManager.domWorkspaceRevision();
        Gateway backend = gateway;
        work.load(key + ":review", () -> backend.review(action).get(15, TimeUnit.SECONDS), value -> {
            reviewing = false;
            if (!attached() || !authorized()) return;
            if (revision!=ControllerPinManager.domWorkspaceRevision()||epoch != observationEpoch || snapshot == null
                    || !source.sourceWitness.equals(snapshot.sourceWitness)
                    || !source.sourceWitness.equals(value.sourceWitness) || !peer.identity.equals(value.request.recipient)
                    || !peer.generation.equals(value.request.generation)
                    || value.request.action != action
                    || action == RemoteSessionCommands.Action.START
                            && (value.request.service == null || value.request.service.duration != -1)) {
                unavailable(); return;
            }
            // Only an explicit attached click reaches confirmation; restoration never queues an operation.
            CompletableFuture<String> pending = backend.confirm(value);
            operation.pending = pending; render();
            Operation retained = operation;
            pending.whenComplete((id, error) -> clock.post(() -> {
                if (error == null) retained.saved.set("operation", id);
                if (!attached() || !authorized()||revision!=ControllerPinManager.domWorkspaceRevision()) return;
                if (error != null) unavailable(); else load();
            }));
        }, failure -> { reviewing = false; if (attached() && authorized()) unavailable(); });
    }

    private void readFailed() {
        if (snapshot == null) { unavailable(); return; }
        observationEpoch++; reviewing = false; work.cancel(key + ":review");
        // Preserve already observed session facts, never old command permission.
        readUnavailable = true; action.setEnabled(false); pause.setEnabled(false);
        status.setText(R.string.role_refresh_failed); status.setVisibility(View.VISIBLE);
        reason.setText(R.string.remote_session_changed); reason.setVisibility(View.VISIBLE);
    }

    private void unavailable() {
        observationEpoch++; reviewing = false; work.cancel(key + ":review");
        snapshot = null; action.setEnabled(false); pause.setEnabled(false);
        status.setText(R.string.remote_unknown); status.setVisibility(View.VISIBLE);
        reason.setText(R.string.remote_session_changed); reason.setVisibility(View.VISIBLE);
    }

    static int stateLabel(RemoteSessionCommands.State state) {
        switch (state) {
            case QUEUED: return R.string.remote_session_queued;
            case ACKNOWLEDGED: return R.string.remote_session_received;
            case APPLYING: return R.string.remote_session_applying;
            case APPLIED: return R.string.remote_session_applied;
            case REJECTED: return R.string.remote_session_rejected;
            case EXPIRED: return R.string.remote_session_expired;
            case NEEDS_SUB_ACTION: return R.string.remote_session_needs_action;
            default: return R.string.remote_session_failed;
        }
    }

    private static int reasonLabel(RemoteSessionCommands.Reason reason) {
        switch (reason) {
            case NONE: return 0;
            case UNSUPPORTED: return R.string.remote_session_unsupported;
            case HARDCORE_REQUIRED: return R.string.remote_session_hardcore_required;
            case CONSENT_REQUIRED: return R.string.remote_session_consent_required;
            case READINESS_REQUIRED: return R.string.remote_session_needs_action;
            default: return R.string.remote_session_changed;
        }
    }

    @Override public void onStart(LifecycleOwner owner) { clock.removeCallbacks(poll); clock.post(poll); }
    @Override public void onStop(LifecycleOwner owner) {
        observationEpoch++; clock.removeCallbacks(poll); work.cancel(key + ":snapshot"); work.cancel(key + ":review"); reviewing = false;
        if (pauseDialog != null) pauseDialog.dismiss();
    }
    @Override public void onDestroy(LifecycleOwner owner) { onStop(owner); lifecycle.removeObserver(this); }
}
