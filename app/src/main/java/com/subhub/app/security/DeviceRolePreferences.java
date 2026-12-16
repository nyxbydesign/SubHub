package com.subhub.app.security;

import android.content.Context;
import android.content.SharedPreferences;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.onboarding.OnboardingState;
import com.subhub.app.people.LocalSessionControls;
import com.subhub.app.people.People;
import com.subhub.app.settings.SettingsRepository;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** Device capabilities are independent of whether the local controller session is unlocked. */
public final class DeviceRolePreferences {
    public enum Mode { DOM_ONLY, SUB_ONLY, BOTH }
    public static final String KEY_MODE = "device_role_mode";
    private static final String KEY_LOCAL_DOM_REMOVAL = "local_dom_removal_pending";
    private DeviceRolePreferences() { }

    // Distinct from the controller's Dom-workspace witness. A Sub-capable physical device may
    // start its own ordinary session while Dom is locked. This only fences pending local starts.
    private static final java.util.Map<Context, DeviceStartState> STARTS = new java.util.WeakHashMap<>();
    private static final class DeviceStartState {
        long revision;
        boolean pending, uncertain;
        Mode localDomOriginal;
        boolean localDomFirstPin;
        boolean localDomRemovalPending;
        CompletableFuture<Boolean> localDomRemoval;
        Thread localDomCleanupOwner;
        com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation epoch =
                com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation.forDeviceLocalStart();
        void begin() {
            if (pending) throw new IllegalStateException("Role mutation already pending");
            long next = Math.incrementExact(revision);
            epoch.revoke(); epoch = com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation.forDeviceLocalStart();
            revision = next; pending = true;
        }
        void returned(boolean acknowledged) {
            if (!pending) throw new IllegalStateException("No pending role mutation");
            pending = false; uncertain = !acknowledged;
            if (!acknowledged) epoch.revoke();
        }
    }
    /** Process-local role observation, never configuration durability or an ACTIVE-session lease. */
    public static final class DeviceStartWitness {
        public final long revision;
        public final Mode mode;
        public final com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation revocation;
        private DeviceStartWitness(DeviceStartState state, Mode mode) {
            revision = state.revision; this.mode = mode; revocation = state.epoch;
        }
    }
    private static DeviceStartState startState(Context context) {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK)) throw new IllegalStateException("Role witness lock required");
        Context app = Objects.requireNonNull(context).getApplicationContext();
        return STARTS.computeIfAbsent(app, ignored -> new DeviceStartState());
    }
    /** Owner worker observes this once; actual permission launch reads only its monotonic bit. */
    public static DeviceStartWitness captureDeviceStartWitness(Context context) {
        Context app = Objects.requireNonNull(context).getApplicationContext();
        if (!(app instanceof android.app.Application)) throw new SecurityException("Physical application required");
        synchronized (RuntimeSessionIdentity.LOCK) {
            DeviceStartState state = startState(app);
            if (state.pending || state.uncertain || ControllerPinManager.runtimeRoleNeedsAcknowledgment())
                throw new SecurityException("Role persistence needs acknowledgment");
            // Keep the existing presentation fallback unchanged, but a corrupt stored role is
            // not affirmative authority to launch a new physical session.
            Mode observed;
            try { observed = Mode.valueOf(preferences(app).getString(KEY_MODE, Mode.BOTH.name())); }
            catch (IllegalArgumentException | ClassCastException invalid) { throw new SecurityException("Invalid role start authority", invalid); }
            if (observed == Mode.DOM_ONLY) throw new SecurityException("DEVICE session requires Sub capability");
            return new DeviceStartWitness(state, observed);
        }
    }
    private static boolean deviceRoleNeedsAcknowledgment(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            DeviceStartState state = startState(context);
            return state.pending || state.uncertain;
        }
    }

    private static boolean storedRoleValid(Context context) {
        try { Mode.valueOf(preferences(context).getString(KEY_MODE, Mode.BOTH.name())); return true; }
        catch (IllegalArgumentException | ClassCastException invalid) { return false; }
    }
    public static Mode get(Context context) {
        Mode acknowledged = ControllerPinManager.acknowledgedRoleDuringBothWrite(context);
        if (acknowledged != null) return acknowledged;
        synchronized (RuntimeSessionIdentity.LOCK) {
            if (isLocalDomRemovalPending(context)) return Mode.SUB_ONLY;
            Mode localDomOriginal = startState(context).localDomOriginal;
            if (localDomOriginal != null) return localDomOriginal;
            try { return Mode.valueOf(preferences(context).getString(KEY_MODE, Mode.BOTH.name())); }
            catch (IllegalArgumentException | ClassCastException invalid) { return Mode.BOTH; }
        }
    }
    public static boolean supportsDom(Context context) { return get(context) != Mode.SUB_ONLY; }
    public static boolean supportsSub(Context context) { return get(context) != Mode.DOM_ONLY; }
    public static boolean isDomWorkspace(Context context) {
        Mode mode = get(context);
        return mode == Mode.DOM_ONLY || mode == Mode.BOTH && ControllerPinManager.isDomWorkspaceUnlocked();
    }

    public static boolean enableBoth(Context context, String pin) {
        return ControllerPinManager.enableBoth(context, pin);
    }

    /** A Sub can add its local Dom workspace without changing Sub protection or opening Dom. */
    public static boolean setSubLocalDomSectionEnabled(Context context, boolean enabled) {
        if (!enabled) return false;
        Context app = context.getApplicationContext();
        if (!(app instanceof android.app.Application)) return false;
        synchronized (RuntimeSessionIdentity.LOCK) {
            if (!storedRoleValid(app) || ControllerPinManager.hasPendingBothWrite()
                    || isLocalDomRemovalPending(app)) return false;
            DeviceStartState state = startState(app);
            Mode current = get(app);
            if (current == Mode.DOM_ONLY || state.pending) return false;
            if (state.localDomOriginal == null) {
                if (state.uncertain || ControllerPinManager.runtimeRoleNeedsAcknowledgment()) return false;
                if (current == Mode.BOTH) return true;
                state.localDomOriginal = current;
                state.localDomFirstPin = ControllerPinManager.neverHadLocalDomPin(preferences(app));
            }
            // Repeat the exact transition after an uncertain commit, retaining its original PIN decision.
            return persistRole(app, Mode.BOTH, null, true);
        }
    }

    /** Pairing and active protection stay authoritative during local capability changes. */
    public static boolean set(Context context, Mode mode) {
        Objects.requireNonNull(mode);
        if (mode == Mode.BOTH) {
            return get(context) == Mode.BOTH && storedRoleValid(context)
                    && ControllerPinManager.isConfigured(context)
                    && !ControllerPinManager.runtimeRoleNeedsAcknowledgment()
                    && !deviceRoleNeedsAcknowledgment(context);
        }
        return writeRole(context, mode, null);
    }

    public static boolean isLocalDomRemovalPending(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            return startState(context).localDomRemovalPending || preferences(context).contains(KEY_LOCAL_DOM_REMOVAL);
        }
    }

    public static boolean isLocalDomCleanupAuthorized(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            return startState(context).localDomCleanupOwner == Thread.currentThread();
        }
    }

    /** A fresh PIN proof is consumed by the first attempt to durably authorize removal. */
    static boolean beginLocalDomRemoval(Context context, ControllerPinManager.LocalDomRemovalAuthorization authorization) {
        Context app = context.getApplicationContext();
        CompletableFuture<Boolean> operation = new CompletableFuture<>();
        synchronized (RuntimeSessionIdentity.LOCK) {
            if (!ControllerPinManager.isLocalDomRemovalAuthorized(app, authorization)) return false;
            DeviceStartState state = startState(app);
            state.localDomRemovalPending = true;
            state.localDomRemoval = operation;
            ControllerPinManager.localDomRemovalChanged();
        }
        return finishLocalDomRemoval(app, operation);
    }

    /** Resume only the already authorized operation, including after process death. */
    public static void resumeLocalDomRemoval(Context context, java.util.function.Consumer<Boolean> completed) {
        Context app = context.getApplicationContext();
        CompletableFuture<Boolean> operation;
        synchronized (RuntimeSessionIdentity.LOCK) {
            DeviceStartState state = startState(app);
            if (state.localDomRemoval != null) {
                operation = state.localDomRemoval;
            } else if (isLocalDomRemovalPending(app)) {
                operation = new CompletableFuture<>();
                state.localDomRemoval = operation;
                state.localDomRemovalPending = true;
                LocalDomRemovalWorker.EXECUTOR.execute(() -> finishLocalDomRemoval(app, operation));
            } else {
                operation = CompletableFuture.completedFuture(get(app) == Mode.SUB_ONLY);
            }
        }
        operation.thenAccept(saved -> LocalDomRemovalWorker.MAIN.post(() -> completed.accept(saved)));
    }

    private static final class LocalDomRemovalWorker {
        static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
        static final java.util.concurrent.Executor EXECUTOR = java.util.concurrent.Executors.newSingleThreadExecutor(
                task -> new Thread(task, "subhub-local-dom-removal"));
    }

    private static boolean finishLocalDomRemoval(Context app, CompletableFuture<Boolean> operation) {
        boolean saved = false;
        try {
            synchronized (RuntimeSessionIdentity.LOCK) {
                if (!preferences(app).edit().putBoolean(KEY_LOCAL_DOM_REMOVAL, true).commit()) return false;
                startState(app).localDomCleanupOwner = Thread.currentThread();
            }
            if (!LocalDomDataCleanup.clear(app)) return false;
            synchronized (RuntimeSessionIdentity.LOCK) {
                SharedPreferences.Editor transaction = preferences(app).edit()
                        .putString(KEY_MODE, Mode.SUB_ONLY.name()).remove(KEY_LOCAL_DOM_REMOVAL);
                ControllerPinManager.clearLocalWorkspacePin(transaction);
                saved = transaction.commit();
                if (!saved) return false;
                startState(app).localDomRemovalPending = false;
                ControllerPinManager.localDomRemovalChanged();
                return true;
            }
        } catch (RuntimeException unavailable) {
            return false;
        } finally {
            synchronized (RuntimeSessionIdentity.LOCK) {
                DeviceStartState state = startState(app);
                state.localDomCleanupOwner = null;
                state.localDomRemoval = null;
            }
            operation.complete(saved);
        }
    }

    static boolean isStoredBoth(Context context) {
        try { return Mode.BOTH.name().equals(preferences(context).getString(KEY_MODE, Mode.BOTH.name())); }
        catch (ClassCastException malformed) { return false; }
    }

    static boolean writeBoth(Context context, ControllerPinManager.BothPinWrite write) {
        return writeRole(context, Mode.BOTH, write);
    }

    static boolean writePairedBothPin(Context context, ControllerPinManager.BothPinWrite write) {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK) || !write.credentialOnly || !isStoredBoth(context)
                || isLocalDomRemovalPending(context)
                || startState(context).localDomOriginal != null)
            return false;
        return persistRole(context, Mode.BOTH, write);
    }

    private static boolean writeRole(Context context, Mode mode, ControllerPinManager.BothPinWrite write) {
        KeyholderProvider owner = People.keyholder();
        return ControllerPinManager.withLocalAuthority(() -> {
            synchronized (RuntimeSessionIdentity.LOCK) {
                if (owner != People.keyholder() || !People.isLocalConfigurationAllowed()) return false;
                if (startState(context).localDomOriginal != null || isLocalDomRemovalPending(context)) return false;
                if (write == null ? ControllerPinManager.hasPendingBothWrite()
                        : !ControllerPinManager.isCurrentBothWrite(context, write)) return false;
                if (mode == Mode.SUB_ONLY && get(context) != Mode.SUB_ONLY
                        && (preferences(context).contains(KEY_MODE)
                            || !OnboardingState.inProgress(context) || OnboardingState.completed(context)
                            || ControllerPinManager.isConfigured(context) || hasSubProtection(context)
                            || preferences(context).getBoolean("has_seen_onboarding", false))) return false;
                if (get(context) == Mode.BOTH && ControllerPinManager.isConfigured(context)
                        && !ControllerPinManager.isLocalDomWorkspaceUnlocked()) return false;
                if (mode == Mode.DOM_ONLY && hasSubProtection(context)) return false;
                return persistRole(context, mode, write);
            }
        });
    }

    private static boolean persistRole(Context context, Mode mode, ControllerPinManager.BothPinWrite write) {
        return persistRole(context, mode, write, false);
    }

    private static boolean persistRole(Context context, Mode mode, ControllerPinManager.BothPinWrite write,
            boolean localDomOnly) {
        boolean credentialOnly = write != null && write.credentialOnly;
        DeviceStartState start = startState(context);
        if (!credentialOnly) start.begin();
        long mutation = -1;
        boolean saved = false;
        try {
            if (!credentialOnly) mutation = ControllerPinManager.beginRuntimeRoleMutation();
            SharedPreferences.Editor transaction = preferences(context).edit();
            if (!credentialOnly) transaction.putString(KEY_MODE, mode.name());
            if (write != null) write.edit(transaction);
            else if (localDomOnly) ControllerPinManager.enableSubLocalDomSection(transaction, start.localDomFirstPin);
            else ControllerPinManager.clearLocalWorkspacePin(transaction);
            saved = transaction.commit();
            return saved;
        } finally {
            try {
                if (localDomOnly && saved) start.localDomOriginal = null;
                if (mutation >= 0) ControllerPinManager.runtimeRoleMutationReturned(mutation, saved);
                if (write != null) ControllerPinManager.bothWriteReturned(write, saved);
                ControllerPinManager.roleWriteReturned(context, saved, credentialOnly || localDomOnly);
            } finally {
                if (!credentialOnly) start.returned(saved);
            }
        }
    }
    public static boolean hasSubProtection(Context context) {
        HardcoreModeManager hardcore = new HardcoreModeManager(context);
        return LocalSessionControls.isActive(context) || hardcore.isRequested() || hardcore.isAdminActive();
    }
    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
    }
}
