package com.subhub.app.security;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import com.subhub.app.settings.SettingsRepository;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Own workspace selection and process-local paired authorization. */
public final class ControllerPinManager {
    private static final java.util.concurrent.CopyOnWriteArrayList<Runnable> sessionObservers=new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final class SessionDispatch {static final android.os.Handler MAIN=new android.os.Handler(android.os.Looper.getMainLooper());}
    private static final java.util.concurrent.atomic.AtomicBoolean sessionNotification=new java.util.concurrent.atomic.AtomicBoolean();

    /** Presentation observers run asynchronously, including when callers retain an outer authority lock. */
    public static AutoCloseable observeSession(Runnable observer){
        java.util.Objects.requireNonNull(observer);sessionObservers.addIfAbsent(observer);
        return ()->sessionObservers.remove(observer);
    }
    private static void sessionChanged(){
        if(!sessionObservers.isEmpty()&&sessionNotification.compareAndSet(false,true))SessionDispatch.MAIN.post(()->{
            sessionNotification.set(false);
            for(Runnable observer:sessionObservers){try{observer.run();}catch(RuntimeException ignored){/* Observer owns failure. */}}
        });
    }
    private static final String KEY_SALT = "controller_pin_salt";
    private static final String KEY_HASH = "controller_pin_hash";
    private static final int ITERATIONS = 150_000;
    private static final int KEY_BITS = 256;
    private static final String KEY_DOM_WORKSPACE = "both_dom_workspace";
    private static final String KEY_FIRST_LOCAL_DOM_PIN = "first_local_dom_pin";
    private static final String KEY_OPTIONAL = "controller_keyholder_optional";
    private static KeyholderProvider pairedAuthorization;
    private static final long PROTECTION_REFRESH_MS = 30_000;
    private static final long PROTECTION_RETRY_MS = 2_000;
    private static ProtectionObservation localProtection;
    private static ProtectionObservation pendingProtection;
    private static java.util.concurrent.ScheduledFuture<?> protectionRefresh;
    private static ProtectionObservation scheduledProtection;
    private static long lastProtectionUse;
    private static final class ProtectionWorker {
        static final java.util.concurrent.ScheduledThreadPoolExecutor EXECUTOR = newExecutor();

        private static java.util.concurrent.ScheduledThreadPoolExecutor newExecutor() {
            java.util.concurrent.ScheduledThreadPoolExecutor worker = new java.util.concurrent.ScheduledThreadPoolExecutor(
                    1, work -> new Thread(work, "subhub-protection-authority"));
            worker.setRemoveOnCancelPolicy(true);
            return worker;
        }
    }
    private static final class ProtectionObservation {
        final KeyholderProvider owner;
        final long revision;
        boolean allowed;
        boolean conclusive;
        long observedAt;
        long refreshAt;
        long expires;

        ProtectionObservation(KeyholderProvider owner, long revision) {
            this.owner = owner;
            this.revision = revision;
        }

        boolean matches(KeyholderProvider candidate, long candidateRevision) {
            return owner == candidate && revision == candidateRevision;
        }
    }
    private static boolean workspaceWriteUncertain;
    private static volatile Context application;
    private static long workspaceRevision;
    private static com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation internalStartEpoch =
            new com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation();
    private static final MutationDomain roleMutations = new MutationDomain();
    private static final java.util.Map<Long, MutationOperation> mutations = new java.util.HashMap<>();
    private static long credentialMutation;
    private static final class MutationDomain {
        int outstanding;
        boolean uncertain;
        Object failureEpoch = new Object();
        boolean blocked() { return uncertain || outstanding != 0; }
    }
    private static final class MutationOperation {
        final MutationDomain domain;
        final Object failuresAtStart;
        MutationOperation(MutationDomain domain) { this.domain = domain; failuresAtStart = domain.failureEpoch; }
    }

    /** Start-only evidence. Retiring it never ends an admitted INTERNAL protection session. */
    public static final class InternalStartWitness {
        public final long revision;
        public final com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation revocation;
        private InternalStartWitness(long revision,
                com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation revocation) {
            this.revision = revision; this.revocation = revocation;
        }
    }
    /** Owner worker only; actual launch later reads the token's one volatile bit without this lock. */
    public static InternalStartWitness captureInternalStartWitness(Context source) {
        Context physical = java.util.Objects.requireNonNull(source).getApplicationContext();
        if (!(physical instanceof android.app.Application)) throw new SecurityException("Physical application required");
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (roleMutations.blocked()
                    || !isDomWorkspaceUnlocked()
                    || !DeviceRolePreferences.supportsDom(physical))
                throw new SecurityException("Internal start requires current acknowledged controller authority");
            return new InternalStartWitness(workspaceRevision, internalStartEpoch);
        }
    }

    /** A local Sub workspace read for input handling, with no session or configuration grant. */
    public static final class SubWorkspaceObservation {
        private final com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation retirement;
        public final boolean allowed;
        private SubWorkspaceObservation(
                com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation retirement, boolean allowed) {
            this.retirement = retirement;
            this.allowed = allowed;
        }
        public boolean isCurrent() { return !retirement.isRevoked(); }
    }

    /** Capture on a worker; consumers recheck the same retirement bit without the runtime lock. */
    public static SubWorkspaceObservation captureSubWorkspace(Context context) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (roleMutations.blocked() || workspaceWriteUncertain)
                throw new IllegalStateException("Workspace persistence needs acknowledgment");
            boolean allowed = com.subhub.app.people.ProfileStore.mayEdit(context, false);
            return new SubWorkspaceObservation(internalStartEpoch, allowed);
        }
    }

    private static void retireInternalStarts() {
        internalStartEpoch.revoke();
        internalStartEpoch = new com.subhub.app.runtime.RuntimeAdmissionAuthority.Revocation();
    }
    private static long beginMutation(MutationDomain domain) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            long ticket = Math.incrementExact(credentialMutation);
            int outstanding = Math.incrementExact(domain.outstanding);
            retireInternalStarts(); credentialMutation = ticket; domain.outstanding = outstanding;
            mutations.put(ticket, new MutationOperation(domain));
            return ticket;
        }
    }
    private static void credentialMutationReturned(long mutation, boolean acknowledged) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            MutationOperation operation = mutations.remove(mutation);
            if (operation == null) throw new IllegalStateException("Unknown credential mutation return");
            MutationDomain domain = operation.domain;
            domain.outstanding--;
            if (!acknowledged) {
                domain.uncertain = true; domain.failureEpoch = new Object();
                retireInternalStarts();
            } else if (domain.outstanding == 0 && operation.failuresAtStart == domain.failureEpoch) {
                // Only a store/domain ACK begun after all known failures can reconcile them.
                // An overlapping late failure is never hidden by a newer successful operation.
                domain.uncertain = false;
            }
        }
    }
    static long beginRuntimeRoleMutation() { return beginMutation(roleMutations); }
    static void runtimeRoleMutationReturned(long mutation, boolean acknowledged) {
        credentialMutationReturned(mutation, acknowledged);
    }
    static boolean runtimeRoleNeedsAcknowledgment() {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            return roleMutations.blocked();
        }
    }
    private ControllerPinManager() {}

    public static void initialize(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) return;
        application = app;
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            SharedPreferences preferences = preferences(app);
            SharedPreferences retired = app.getSharedPreferences("subhub_controller_auth", Context.MODE_PRIVATE);
            boolean retiredSetup = retired.contains("encrypted_secret")
                    || preferences.contains(KEY_OPTIONAL) && Boolean.TRUE.equals(preferences.getAll().get(KEY_OPTIONAL));
            DeviceRolePreferences.Mode mode = DeviceRolePreferences.get(app);
            boolean obsoletePin = mode != DeviceRolePreferences.Mode.BOTH
                    && !DeviceRolePreferences.isLocalDomRemovalPending(app)
                    && (hasPinMaterial(preferences) || preferences.contains(KEY_DOM_WORKSPACE)
                        || preferences.contains(KEY_FIRST_LOCAL_DOM_PIN));
            if (retiredSetup || obsoletePin || preferences.contains(KEY_OPTIONAL)) {
                SharedPreferences.Editor cleanup = preferences.edit();
                // Preserve completed setup when the obsolete credential was its only marker.
                if (retiredSetup) cleanup.putBoolean("has_seen_onboarding", true);
                if (obsoletePin) clearLocalWorkspacePin(cleanup);
                else cleanup.remove(KEY_OPTIONAL);
                cleanup.apply();
            }
            if (!retired.getAll().isEmpty()) retired.edit().clear().apply();
        }
    }

    /** The local PIN belongs solely to the Both workspace switch. */
    public static boolean isConfigured(Context context) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            try {
                SharedPreferences preferences = preferences(context);
                return DeviceRolePreferences.get(context) == DeviceRolePreferences.Mode.BOTH
                        && (pendingBothPin == null || pendingBothPin.preferences != preferences)
                        && hasStoredPin(preferences);
            } catch (RuntimeException invalid) {
                return false;
            }
        }
    }

    /** Writes the new role and its initial PIN in the same preference transaction. */
    public static boolean enableBoth(Context context, String pin) {
        try {
            BothPinWrite write = prepareBothWrite(context, pin, false);
            return write != null && DeviceRolePreferences.writeBoth(context, write);
        } catch (GeneralSecurityException | RuntimeException invalid) {
            return false;
        }
    }

    private static BothPinWrite pendingBothPin;

    static final class BothPinWrite {
        final SharedPreferences preferences;
        final KeyholderProvider owner;
        final String salt;
        final String hash;
        final boolean credentialOnly;
        final boolean firstLocal;
        final DeviceRolePreferences.Mode originalRole;
        private final BothPinWrite retryOf;

        private BothPinWrite(SharedPreferences preferences, KeyholderProvider owner, String salt, String hash,
                boolean credentialOnly, boolean firstLocal, DeviceRolePreferences.Mode originalRole, BothPinWrite retryOf) {
            this.preferences = preferences;
            this.owner = owner;
            this.salt = salt;
            this.hash = hash;
            this.credentialOnly = credentialOnly;
            this.firstLocal = firstLocal;
            this.originalRole = originalRole;
            this.retryOf = retryOf;
        }

        void edit(SharedPreferences.Editor editor) {
            editor.putString(KEY_SALT, salt).putString(KEY_HASH, hash)
                    .remove(KEY_OPTIONAL).remove(KEY_DOM_WORKSPACE)
                    .remove(KEY_FIRST_LOCAL_DOM_PIN);
        }
    }

    private static BothPinWrite prepareBothWrite(Context context, String pin, boolean credentialOnly)
            throws GeneralSecurityException {
        return prepareBothWrite(context, pin, credentialOnly, false);
    }

    private static BothPinWrite prepareBothWrite(Context context, String pin, boolean credentialOnly, boolean firstLocal)
            throws GeneralSecurityException {
        String value = normalize(pin);
        if (!value.matches("[0-9]{4,12}")) return null;
        SharedPreferences preferences = preferences(context);
        KeyholderProvider owner = firstLocal ? null : com.subhub.app.people.People.keyholder();
        BothPinWrite prior;
        DeviceRolePreferences.Mode originalRole;
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            prior = pendingBothPin;
            originalRole = prior == null ? DeviceRolePreferences.get(context) : prior.originalRole;
            if (prior != null && (prior.preferences != preferences || prior.owner != owner
                    || prior.credentialOnly != credentialOnly || prior.firstLocal != firstLocal)) return null;
        }
        byte[] salt;
        if (prior == null) {
            salt = new byte[16];
            new SecureRandom().nextBytes(salt);
        } else {
            salt = Base64.decode(prior.salt, Base64.NO_WRAP);
        }
        byte[] hash = derive(value, salt);
        if (prior != null && !MessageDigest.isEqual(Base64.decode(prior.hash, Base64.NO_WRAP), hash)) return null;
        return new BothPinWrite(preferences, owner, Base64.encodeToString(salt, Base64.NO_WRAP),
                Base64.encodeToString(hash, Base64.NO_WRAP), credentialOnly, firstLocal, originalRole, prior);
    }

    static boolean hasPendingBothWrite() {
        return pendingBothPin != null;
    }

    static DeviceRolePreferences.Mode acknowledgedRoleDuringBothWrite(Context context) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            return pendingBothPin != null && !pendingBothPin.credentialOnly
                    && pendingBothPin.preferences == preferences(context) ? pendingBothPin.originalRole : null;
        }
    }

    public static boolean isPendingBothEnrollmentFrom(Context context, DeviceRolePreferences.Mode originalRole) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            return pendingBothPin != null && !pendingBothPin.credentialOnly && pendingBothPin.originalRole == originalRole
                    && pendingBothPin.owner == com.subhub.app.people.People.keyholder()
                    && pendingBothPin.preferences == preferences(context);
        }
    }

    static boolean isCurrentBothWrite(Context context, BothPinWrite write) {
        return write.retryOf == pendingBothPin && write.preferences == preferences(context)
                && (write.firstLocal || write.owner == com.subhub.app.people.People.keyholder())
                && (write.retryOf == null ? write.originalRole == DeviceRolePreferences.get(context)
                    : !hasStoredPin(write.preferences)
                    || write.salt.equals(write.preferences.getString(KEY_SALT, ""))
                    && write.hash.equals(write.preferences.getString(KEY_HASH, "")));
    }

    static void bothWriteReturned(BothPinWrite write, boolean saved) {
        pendingBothPin = saved ? null : new BothPinWrite(write.preferences, write.owner, write.salt, write.hash,
                write.credentialOnly, write.firstLocal, write.originalRole, null);
    }

    static final class FirstLocalPinWitness {
        private final long revision;
        private final SharedPreferences preferences;

        private FirstLocalPinWitness(long revision, SharedPreferences preferences) {
            this.revision = revision;
            this.preferences = preferences;
        }
    }

    static FirstLocalPinWitness captureFirstLocalPin(Context context) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            FirstLocalPinWitness witness = new FirstLocalPinWitness(workspaceRevision, preferences(context));
            return isFirstLocalPinCurrent(context, witness) ? witness : null;
        }
    }

    static boolean isFirstLocalPinCurrent(Context context, FirstLocalPinWitness witness) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (witness == null || witness.revision != workspaceRevision
                    || witness.preferences != preferences(context) || !DeviceRolePreferences.isStoredBoth(context)
                    || DeviceRolePreferences.isLocalDomRemovalPending(context)
                    || DeviceRolePreferences.get(context) != DeviceRolePreferences.Mode.BOTH) return false;
            if (pendingBothPin != null)
                return pendingBothPin.firstLocal && pendingBothPin.preferences == witness.preferences;
            return !roleMutations.blocked() && firstLocalPinOffered(witness.preferences);
        }
    }

    static boolean enrollFirstLocalPin(Context context, FirstLocalPinWitness witness, String pin) {
        try {
            if (!isFirstLocalPinCurrent(context, witness)) return false;
            BothPinWrite write = prepareBothWrite(context, pin, true, true);
            synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                return write != null && isFirstLocalPinCurrent(context, witness) && isCurrentBothWrite(context, write)
                        && DeviceRolePreferences.writePairedBothPin(context, write);
            }
        } catch (GeneralSecurityException | RuntimeException unavailable) {
            return false;
        }
    }

    public static final class RecoveryWitness {
        private final KeyholderProvider provider;
        private final long revision;
        private final SharedPreferences preferences;

        private RecoveryWitness(KeyholderProvider provider, long revision, SharedPreferences preferences) {
            this.provider = provider;
            this.revision = revision;
            this.preferences = preferences;
        }
    }

    /** Observes the current paired owner off the main thread before displaying credential repair. */
    public static RecoveryWitness capturePairedBothPinRecovery(Context context) {
        RecoveryWitness candidate = new RecoveryWitness(com.subhub.app.people.People.keyholder(),
                domWorkspaceRevision(), preferences(context));
        try {
            return isPairedBothPinRecoveryCurrent(context, candidate)
                    && candidate.provider.state() == KeyholderProvider.State.READY
                    && isPairedBothPinRecoveryCurrent(context, candidate) ? candidate : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    public static boolean isPairedBothPinRecoveryCurrent(Context context, RecoveryWitness witness) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (witness == null || witness.provider != com.subhub.app.people.People.keyholder()
                    || witness.revision != workspaceRevision || witness.preferences != preferences(context)
                    || !DeviceRolePreferences.isStoredBoth(context)
                    || DeviceRolePreferences.isLocalDomRemovalPending(context)) return false;
            if (pendingBothPin != null) {
                return pendingBothPin.credentialOnly && !pendingBothPin.firstLocal && pendingBothPin.owner == witness.provider
                        && pendingBothPin.preferences == witness.preferences;
            }
            return !roleMutations.blocked() && !firstLocalPinOffered(witness.preferences)
                    && !hasStoredPin(witness.preferences);
        }
    }

    public static ControllerAuthenticator.Result enrollPairedBothPin(Context context, RecoveryWitness witness,
            String pin, String freshCode) {
        try {
            if (!isPairedBothPinRecoveryCurrent(context, witness)) return ControllerAuthenticator.Result.UNAVAILABLE;
            BothPinWrite write = prepareBothWrite(context, pin, true);
            if (write == null) return ControllerAuthenticator.Result.UNAVAILABLE;
            return witness.provider.verifyCodeForLocalWorkspaceSetup(freshCode, () -> {
                synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                    return isPairedBothPinRecoveryCurrent(context, witness) && isCurrentBothWrite(context, write)
                            && DeviceRolePreferences.writePairedBothPin(context, write);
                }
            });
        } catch (GeneralSecurityException | RuntimeException unavailable) {
            return ControllerAuthenticator.Result.UNAVAILABLE;
        }
    }

    static void clearLocalWorkspacePin(SharedPreferences.Editor editor) {
        editor.remove(KEY_SALT).remove(KEY_HASH).remove(KEY_DOM_WORKSPACE).remove(KEY_OPTIONAL)
                .remove(KEY_FIRST_LOCAL_DOM_PIN);
    }

    private static boolean hasPinMaterial(SharedPreferences preferences) {
        return preferences.contains(KEY_SALT) || preferences.contains(KEY_HASH);
    }

    static boolean neverHadLocalDomPin(SharedPreferences preferences) {
        return !hasPinMaterial(preferences) && !preferences.contains(KEY_FIRST_LOCAL_DOM_PIN)
                && !preferences.contains(KEY_DOM_WORKSPACE);
    }

    private static boolean firstLocalPinOffered(SharedPreferences preferences) {
        return Boolean.TRUE.equals(preferences.getAll().get(KEY_FIRST_LOCAL_DOM_PIN)) && !hasPinMaterial(preferences);
    }

    static boolean canEnrollUnconfiguredLocalBoth(Context context) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            return DeviceRolePreferences.isStoredBoth(context) && DeviceRolePreferences.get(context) == DeviceRolePreferences.Mode.BOTH
                    && !roleMutations.blocked() && !hasPinMaterial(preferences(context));
        }
    }

    static void enableSubLocalDomSection(SharedPreferences.Editor editor, boolean firstPin) {
        editor.remove(KEY_DOM_WORKSPACE);
        if (firstPin) editor.putBoolean(KEY_FIRST_LOCAL_DOM_PIN, true);
    }

    static void roleWriteReturned(Context context, boolean saved, boolean preservesPairedAuthorization) {
        if (context.getApplicationContext() != null) application = context.getApplicationContext();
        workspaceWriteUncertain = !saved;
        workspaceRevision++;
        retireInternalStarts();
        retireProtectionObservation();
        if (saved && !preservesPairedAuthorization) pairedAuthorization = null;
        if (saved) isDomModeActive();
        sessionChanged();
    }

    public static boolean canUnlockLocalDomWorkspace(Context context) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            return !roleMutations.blocked() && isConfigured(context);
        }
    }

    private static boolean hasStoredPin(SharedPreferences preferences) {
        return !preferences.getString(KEY_SALT, "").isEmpty() && !preferences.getString(KEY_HASH, "").isEmpty();
    }

    static final class LocalDomRemovalWitness {
        private final long revision;
        private final SharedPreferences preferences;
        private final String salt;
        private final String hash;

        private LocalDomRemovalWitness(SharedPreferences preferences) {
            this.revision = workspaceRevision;
            this.preferences = preferences;
            this.salt = preferences.getString(KEY_SALT, "");
            this.hash = preferences.getString(KEY_HASH, "");
        }
    }

    static final class LocalDomRemovalAuthorization {
        private final LocalDomRemovalWitness witness;

        private LocalDomRemovalAuthorization(LocalDomRemovalWitness witness) {
            this.witness = witness;
        }
    }

    static LocalDomRemovalWitness captureLocalDomRemoval(Context context) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (!DeviceRolePreferences.isStoredBoth(context) || !canUnlockLocalDomWorkspace(context)
                    || workspaceWriteUncertain) return null;
            return new LocalDomRemovalWitness(preferences(context));
        }
    }

    static boolean isLocalDomRemovalCurrent(Context context, LocalDomRemovalWitness witness) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            return witness != null && witness.revision == workspaceRevision && !workspaceWriteUncertain
                    && DeviceRolePreferences.isStoredBoth(context) && canUnlockLocalDomWorkspace(context)
                    && witness.preferences == preferences(context)
                    && witness.salt.equals(witness.preferences.getString(KEY_SALT, ""))
                    && witness.hash.equals(witness.preferences.getString(KEY_HASH, ""));
        }
    }

    static LocalDomRemovalAuthorization verifyLocalDomRemoval(Context context, LocalDomRemovalWitness witness,
            String pin) {
        String value = normalize(pin);
        if (!value.matches("[0-9]{4,12}")) return null;
        try {
            return isLocalDomRemovalCurrent(context, witness) && matchesPin(value, witness.salt, witness.hash)
                    && isLocalDomRemovalCurrent(context, witness) ? new LocalDomRemovalAuthorization(witness) : null;
        } catch (RuntimeException | GeneralSecurityException unavailable) {
            return null;
        }
    }

    static boolean isLocalDomRemovalAuthorized(Context context, LocalDomRemovalAuthorization authorization) {
        return authorization != null && isLocalDomRemovalCurrent(context, authorization.witness);
    }

    static void localDomRemovalChanged() {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            workspaceRevision++;
            retireInternalStarts();
            retireProtectionObservation();
            sessionChanged();
        }
    }

    private static boolean matchesPin(String pin, String salt, String hash) throws GeneralSecurityException {
        byte[] expected = Base64.decode(hash, Base64.NO_WRAP);
        return expected.length == KEY_BITS / 8
                && MessageDigest.isEqual(expected, derive(pin, Base64.decode(salt, Base64.NO_WRAP)));
    }

    public static boolean verifyLocalDomWorkspace(Context context, String pin) {
        String value = normalize(pin);
        if (!value.matches("[0-9]{4,12}")) return false;
        try {
            SharedPreferences preferences = preferences(context);
            String salt;
            String hash;
            long revision;
            synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                if (!canUnlockLocalDomWorkspace(context) || roleMutations.blocked()) return false;
                salt = preferences.getString(KEY_SALT, "");
                hash = preferences.getString(KEY_HASH, "");
                revision = workspaceRevision;
            }
            if (!matchesPin(value, salt, hash)) return false;
            synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                if (revision != workspaceRevision || roleMutations.blocked()
                        || !canUnlockLocalDomWorkspace(context)
                        || !salt.equals(preferences.getString(KEY_SALT, ""))
                        || !hash.equals(preferences.getString(KEY_HASH, ""))) return false;
                if (context.getApplicationContext() != null) application = context.getApplicationContext();
                if (isLocalDomWorkspaceUnlocked()) return true;
                return saveWorkspaceSelection(preferences, true);
            }
        } catch (RuntimeException | GeneralSecurityException invalid) {
            return false;
        }
    }

    public static boolean isLocalDomWorkspaceUnlocked() {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            Context context = application;
            if (context == null || roleMutations.blocked() || workspaceWriteUncertain) return false;
            try {
                DeviceRolePreferences.Mode mode = DeviceRolePreferences.get(context);
                return mode == DeviceRolePreferences.Mode.DOM_ONLY
                        || mode == DeviceRolePreferences.Mode.BOTH && canUnlockLocalDomWorkspace(context)
                        && preferences(context).getBoolean(KEY_DOM_WORKSPACE, false);
            } catch (RuntimeException invalid) {
                return false;
            }
        }
    }

    public static boolean isDomWorkspaceUnlocked() { return isLocalDomWorkspaceUnlocked(); }

    /** Process-only witness for reviews that must belong to the same workspace selection. */
    public static long domWorkspaceRevision() {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) { return workspaceRevision; }
    }

    public static boolean isSessionUnlocked() {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            return pairedAuthorization != null && pairedAuthorization == com.subhub.app.people.People.keyholder();
        }
    }

    /** Local editing never displaces a governing peer's authorization. */
    public static boolean canEditConfiguration() {
        Context context = application;
        return context != null && DeviceRolePreferences.supportsSub(context)
                && com.subhub.app.configuration.LegacyPackMigration.isReady(context)
                && isLocalDomWorkspaceUnlocked()
                && com.subhub.app.people.People.isLocalConfigurationAllowed();
    }

    /** Retires controller authorization and pending starts while keeping workspace selection. */
    public static void lockNow() {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            pairedAuthorization = null;
            retireProtectionObservation();
            workspaceRevision++;
            retireInternalStarts();
            sessionChanged();
        }
    }

    /** Hot callers consume only a current observation. Provider reads run on the owner worker. */
    public static boolean isDomModeActive() {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            return isSessionUnlocked() || hasLocalProtectionAuthority();
        }
    }

    public enum LocalProtectionAccess { GRANTED, PENDING, DENIED }

    /** Local editors cannot borrow a paired peer's process authorization. */
    public static boolean hasLocalProtectionAuthority() {
        return localProtectionAccess() == LocalProtectionAccess.GRANTED;
    }

    public static LocalProtectionAccess localProtectionAccess() {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (!isLocalDomWorkspaceUnlocked()) return LocalProtectionAccess.DENIED;
            KeyholderProvider owner = com.subhub.app.people.People.keyholder();
            long now = android.os.SystemClock.elapsedRealtime();
            lastProtectionUse = now;
            ProtectionObservation current = localProtection;
            boolean usable = current != null && current.matches(owner, workspaceRevision) && now < current.expires;
            if (!usable || now >= current.refreshAt) queueProtectionObservation(owner);
            else if (current.allowed && protectionRefresh == null) scheduleProtectionRefresh(current);
            if (!usable) return LocalProtectionAccess.PENDING;
            if (current.allowed) return LocalProtectionAccess.GRANTED;
            return current.conclusive ? LocalProtectionAccess.DENIED : LocalProtectionAccess.PENDING;
        }
    }

    private static void queueProtectionObservation(KeyholderProvider owner) {
        if (pendingProtection != null && pendingProtection.matches(owner, workspaceRevision)) return;
        ProtectionObservation request = new ProtectionObservation(owner, workspaceRevision);
        pendingProtection = request;
        ProtectionWorker.EXECUTOR.execute(() -> observeProtection(request));
    }

    private static void retireProtectionObservation() {
        localProtection = null;
        pendingProtection = null;
        scheduledProtection = null;
        if (protectionRefresh != null) {
            protectionRefresh.cancel(false);
            protectionRefresh = null;
        }
    }

    private static void scheduleProtectionRefresh(ProtectionObservation observation) {
        if (protectionRefresh != null) protectionRefresh.cancel(false);
        scheduledProtection = observation;
        protectionRefresh = ProtectionWorker.EXECUTOR.schedule(() -> {
            synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                if (scheduledProtection != observation) return;
                scheduledProtection = null;
                protectionRefresh = null;
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastProtectionUse < PROTECTION_REFRESH_MS && localProtection == observation
                        && observation.matches(com.subhub.app.people.People.keyholder(), workspaceRevision)
                        && isLocalDomWorkspaceUnlocked()) queueProtectionObservation(observation.owner);
            }
        }, Math.max(0, observation.refreshAt - android.os.SystemClock.elapsedRealtime()),
                java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private static void observeProtection(ProtectionObservation request) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (pendingProtection != request || !request.matches(com.subhub.app.people.People.keyholder(), workspaceRevision))
                return;
        }
        boolean allowed = false;
        boolean stable = false;
        try {
            allowed = request.owner.withLocalAuthority(() -> {
                boolean local = com.subhub.app.people.People.isLocalConfigurationAllowed();
                if (local) request.observedAt = android.os.SystemClock.elapsedRealtime();
                return local;
            });
            stable = allowed || request.owner.state() == KeyholderProvider.State.READY;
        } catch (RuntimeException unavailable) {
            // Temporary denial is refreshed after the retry period.
        }
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (pendingProtection != request) return;
            pendingProtection = null;
            if (!request.matches(com.subhub.app.people.People.keyholder(), workspaceRevision)
                    || !isLocalDomWorkspaceUnlocked()) return;
            long now = android.os.SystemClock.elapsedRealtime();
            request.allowed = allowed && now - request.observedAt < PROTECTION_REFRESH_MS;
            request.conclusive = request.allowed || stable && !allowed;
            request.expires = request.allowed ? request.observedAt + PROTECTION_REFRESH_MS
                    : now + (stable && !allowed ? PROTECTION_REFRESH_MS : PROTECTION_RETRY_MS);
            request.refreshAt = request.allowed ? request.expires - PROTECTION_RETRY_MS : request.expires;
            ProtectionObservation previous = localProtection;
            localProtection = request;
            if (request.allowed || !request.conclusive) scheduleProtectionRefresh(request);
            if (previous == null || previous.allowed != request.allowed
                    || previous.conclusive != request.conclusive || previous.expires <= now) sessionChanged();
        }
    }

    /** Called after the paired provider has durably consumed its code. */
    public static void enterPairedAuthorization(KeyholderProvider provider) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (provider != com.subhub.app.people.People.keyholder()) return;
            pairedAuthorization = provider;
            workspaceRevision++;
            retireInternalStarts();
            retireProtectionObservation();
            sessionChanged();
        }
    }

    public static void enterSubMode() {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            lockNow();
            Context context = application;
            if (context == null || DeviceRolePreferences.get(context) != DeviceRolePreferences.Mode.BOTH) return;
            SharedPreferences preferences = preferences(context);
            if (workspaceWriteUncertain || preferences.getBoolean(KEY_DOM_WORKSPACE, false))
                saveWorkspaceSelection(preferences, false);
        }
    }

    private static boolean saveWorkspaceSelection(SharedPreferences preferences, boolean selectDom) {
        workspaceWriteUncertain = true;
        workspaceRevision++;
        retireInternalStarts();
        retireProtectionObservation();
        boolean saved = preferences.edit().putBoolean(KEY_DOM_WORKSPACE, selectDom).commit();
        workspaceWriteUncertain = !saved;
        if (saved && selectDom) isDomModeActive();
        sessionChanged();
        return saved;
    }

    static KeyholderProvider.State remoteKeyholderState() {
        try { return com.subhub.app.people.People.keyholder().state(); }
        catch (RuntimeException unavailable) { return KeyholderProvider.State.UNAVAILABLE; }
    }

    static boolean withLocalAuthority(java.util.function.BooleanSupplier action) {
        try { return com.subhub.app.people.People.keyholder().withLocalAuthority(action); }
        catch (RuntimeException unavailable) { return false; }
    }

    private static String normalize(String pin) {
        return pin == null ? "" : pin.trim();
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(
                SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    private static byte[] derive(String pin, byte[] salt) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }
}
