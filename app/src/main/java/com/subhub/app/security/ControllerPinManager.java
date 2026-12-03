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
    private static final String KEY_OPTIONAL = "controller_keyholder_optional";
    private static KeyholderProvider pairedAuthorization;
    private static KeyholderProvider localProtectionOwner;
    private static long localProtectionRevision;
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
            boolean singleRole = DeviceRolePreferences.get(app) != DeviceRolePreferences.Mode.BOTH;
            boolean obsoletePin = singleRole && (preferences.contains(KEY_SALT) || preferences.contains(KEY_HASH)
                    || preferences.contains(KEY_DOM_WORKSPACE));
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
        return canUnlockLocalDomWorkspace(context);
    }

    /** Writes the new role and its initial PIN in the same preference transaction. */
    public static boolean enableBoth(Context context, String pin) {
        String value = normalize(pin);
        if (!value.matches("[0-9]{4,12}")) return false;
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        try {
            String encodedSalt = Base64.encodeToString(salt, Base64.NO_WRAP);
            String encodedHash = Base64.encodeToString(derive(value, salt), Base64.NO_WRAP);
            return DeviceRolePreferences.writeBoth(context, editor -> editor
                    .putString(KEY_SALT, encodedSalt).putString(KEY_HASH, encodedHash)
                    .remove(KEY_DOM_WORKSPACE).remove(KEY_OPTIONAL));
        } catch (GeneralSecurityException invalid) {
            return false;
        }
    }

    static void clearLocalWorkspacePin(SharedPreferences.Editor editor) {
        editor.remove(KEY_SALT).remove(KEY_HASH).remove(KEY_DOM_WORKSPACE).remove(KEY_OPTIONAL);
    }

    static void roleWriteReturned(Context context, boolean saved) {
        if (context.getApplicationContext() != null) application = context.getApplicationContext();
        workspaceWriteUncertain = !saved;
        workspaceRevision++;
        retireInternalStarts();
        if (saved) pairedAuthorization = null;
        sessionChanged();
    }

    public static boolean canUnlockLocalDomWorkspace(Context context) {
        try {
            if (DeviceRolePreferences.get(context) != DeviceRolePreferences.Mode.BOTH) return false;
            SharedPreferences preferences = preferences(context);
            return !preferences.getString(KEY_SALT, "").isEmpty()
                    && !preferences.getString(KEY_HASH, "").isEmpty();
        } catch (RuntimeException invalid) {
            return false;
        }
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
            byte[] expected = Base64.decode(hash, Base64.NO_WRAP);
            byte[] actual = derive(value, Base64.decode(salt, Base64.NO_WRAP));
            if (expected.length != KEY_BITS / 8 || !MessageDigest.isEqual(expected, actual)) return false;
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
            localProtectionOwner = null;
            workspaceRevision++;
            retireInternalStarts();
            sessionChanged();
        }
    }

    /** Local navigation can never authorize protection on a device governed by a paired peer. */
    public static boolean isDomModeActive() {
        KeyholderProvider provider = com.subhub.app.people.People.keyholder();
        boolean alreadyLocked = Thread.holdsLock(com.subhub.app.appmode.RuntimeSessionIdentity.LOCK);
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (isSessionUnlocked()) return true;
            if (!isLocalDomWorkspaceUnlocked()) return false;
            if (localProtectionOwner == provider && localProtectionRevision == workspaceRevision) return true;
            if (alreadyLocked) return false;
        }
        try {
            // Pairing takes its owner lock before RuntimeSessionIdentity.LOCK.
            return provider.withLocalAuthority(() -> {
                if (!com.subhub.app.people.People.isLocalConfigurationAllowed()) return false;
                synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                    if (provider != com.subhub.app.people.People.keyholder() || !isLocalDomWorkspaceUnlocked())
                        return false;
                    localProtectionOwner = provider;
                    localProtectionRevision = workspaceRevision;
                    return true;
                }
            });
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Called after the paired provider has durably consumed its code. */
    public static void enterPairedAuthorization(KeyholderProvider provider) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (provider != com.subhub.app.people.People.keyholder()) return;
            pairedAuthorization = provider;
            workspaceRevision++;
            retireInternalStarts();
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
        boolean saved = preferences.edit().putBoolean(KEY_DOM_WORKSPACE, selectDom).commit();
        workspaceWriteUncertain = !saved;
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
