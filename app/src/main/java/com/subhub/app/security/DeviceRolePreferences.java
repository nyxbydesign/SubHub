package com.subhub.app.security;

import android.content.Context;
import android.content.SharedPreferences;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.people.LocalSessionControls;
import com.subhub.app.people.People;
import com.subhub.app.settings.SettingsRepository;
import java.util.Objects;

/** Device capabilities are independent of whether the local controller session is unlocked. */
public final class DeviceRolePreferences {
    public enum Mode { DOM_ONLY, SUB_ONLY, BOTH }
    public static final String KEY_MODE = "device_role_mode";
    private DeviceRolePreferences() { }

    // Distinct from the controller's Dom-workspace witness. A Sub-capable physical device may
    // start its own ordinary session while Dom is locked. This only fences pending local starts.
    private static final java.util.Map<Context, DeviceStartState> STARTS = new java.util.WeakHashMap<>();
    private static final class DeviceStartState {
        long revision;
        boolean pending, uncertain;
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
        try { return Mode.valueOf(preferences(context).getString(KEY_MODE, Mode.BOTH.name())); }
        catch (IllegalArgumentException | ClassCastException invalid) { return Mode.BOTH; }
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

    static boolean isStoredBoth(Context context) {
        try { return Mode.BOTH.name().equals(preferences(context).getString(KEY_MODE, Mode.BOTH.name())); }
        catch (ClassCastException malformed) { return false; }
    }

    static boolean writeBoth(Context context, ControllerPinManager.BothPinWrite write) {
        return writeRole(context, Mode.BOTH, write);
    }

    static boolean writePairedBothPin(Context context, ControllerPinManager.BothPinWrite write) {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK) || !write.credentialOnly || !isStoredBoth(context))
            return false;
        return persistRole(context, Mode.BOTH, write);
    }

    private static boolean writeRole(Context context, Mode mode, ControllerPinManager.BothPinWrite write) {
        KeyholderProvider owner = People.keyholder();
        return ControllerPinManager.withLocalAuthority(() -> {
            synchronized (RuntimeSessionIdentity.LOCK) {
                if (owner != People.keyholder() || !People.isLocalConfigurationAllowed()) return false;
                if (write == null ? ControllerPinManager.hasPendingBothWrite()
                        : !ControllerPinManager.isCurrentBothWrite(context, write)) return false;
                if (get(context) == Mode.BOTH && ControllerPinManager.isConfigured(context)
                        && !ControllerPinManager.isLocalDomWorkspaceUnlocked()) return false;
                if (mode == Mode.DOM_ONLY && hasSubProtection(context)) return false;
                return persistRole(context, mode, write);
            }
        });
    }

    private static boolean persistRole(Context context, Mode mode, ControllerPinManager.BothPinWrite write) {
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
            else ControllerPinManager.clearLocalWorkspacePin(transaction);
            saved = transaction.commit();
            return saved;
        } finally {
            try {
                if (mutation >= 0) ControllerPinManager.runtimeRoleMutationReturned(mutation, saved);
                if (write != null) ControllerPinManager.bothWriteReturned(write, saved);
                ControllerPinManager.roleWriteReturned(context, saved, credentialOnly);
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
