package com.subhub.app.penance;

import android.app.AlarmManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.appmode.SessionExpiryAlarms;
import com.subhub.app.commitment.CommitmentManager;
import com.subhub.app.configuration.FeatureEditorSession;
import com.subhub.app.people.People;
import com.subhub.app.remote.RemoteSessionClock;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.HardcoreModeManager;
import com.subhub.app.security.KeyholderProvider;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.StatsRepository;

import java.util.UUID;

/** A versioned local grant for automatic saved-wallet payments during permanent device service. */
public final class HardcoreAutoPayManager {
    static final String ACTION_AUTO_PAY = "com.subhub.app.action.HARDCORE_AUTO_PAY";
    private static final String PREFS = "subhub_hardcore_auto_pay";
    private static final String LEGACY_ENABLED = "enabled";
    private static final String GRANT = "permanent_session_grant_v1";
    private static final String BOUNDARY = "permanent_session_paypal_boundary_v1";
    private static final String STATUS = "permanent_session_status_v1";
    private static final String ERROR = "permanent_session_error_v1";
    private static final int REQUEST_CODE = 9062;
    private static final long RETRY_DELAY_MS = 15L * 60L * 1000L;

    private final Context context;
    private final SharedPreferences preferences;

    public HardcoreAutoPayManager(Context context) {
        this.context = context.getApplicationContext();
        preferences = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Called only after the local controller confirms the permanent-session scope. */
    public boolean enable(long reviewedControllerRevision) {
        if (!physical() || !ControllerPinManager.canEditConfiguration()) return false;
        PayPalCredentialStore saved = new PayPalCredentialStore(context);
        PayPalCredentialStore.Credentials credentials = saved.load();
        PayPalCredentialStore.VaultState vault = saved.vaultState();
        if (!credentials.isComplete() || !saved.hasVerifiedCredentials() || !vault.isReady()) return false;
        String reviewedWallet = walletBoundary(credentials, vault);
        KeyholderProvider owner = People.keyholder();
        boolean committed = owner.withLocalAuthority(() -> {
            synchronized (RuntimeSessionIdentity.LOCK) {
                if (owner != People.keyholder() || !ControllerPinManager.isDomModeActive()
                        || reviewedControllerRevision != ControllerPinManager.domWorkspaceRevision()) return false;
                String existing = preferences.getString(GRANT, "");
                if (SessionExpiryAlarms.validIdentity(existing)
                        && reviewedWallet.equals(preferences.getString(BOUNDARY, ""))) return preferences.edit().commit();
                return preferences.edit().putString(GRANT, UUID.randomUUID().toString())
                        .putString(BOUNDARY, reviewedWallet).putString(STATUS, "READY")
                        .remove(ERROR).commit();
            }
        });
        if (committed) schedule(context);
        return committed;
    }

    public void disable() {
        String grant;
        synchronized (RuntimeSessionIdentity.LOCK) {
            grant = preferences.getString(GRANT, "");
            preferences.edit().remove(GRANT).remove(BOUNDARY).putString(STATUS, "OFF").remove(ERROR).commit();
        }
        try {
            cancel(context);
        } finally {
            if (physical() && !grant.isEmpty()) {
                Runnable release = () -> new PenanceManager(context).releaseUnsubmittedAutomaticCheckoutForGrant(grant);
                if (Thread.holdsLock(RuntimeSessionIdentity.LOCK))
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(release);
                else release.run();
            }
        }
    }

    private boolean physical() {
        return context instanceof Application && !FeatureEditorSession.internal(context);
    }

    public boolean requiresPermanentConsent() {
        return !isConfigured() && preferences.getBoolean(LEGACY_ENABLED, false);
    }

    public boolean isConfigured() {
        return SessionExpiryAlarms.validIdentity(preferences.getString(GRANT, ""));
    }

    public boolean isEnabled() {
        if (!physical() || !isConfigured()) return false;
        String wallet = currentWalletBoundary();
        return !wallet.isEmpty() && wallet.equals(preferences.getString(BOUNDARY, ""));
    }

    private String currentWalletBoundary() {
        PayPalCredentialStore store = new PayPalCredentialStore(context);
        PayPalCredentialStore.Credentials credentials = store.load();
        PayPalCredentialStore.VaultState vault = store.vaultState();
        return credentials.isComplete() && store.hasVerifiedCredentials() && vault.isReady()
                ? walletBoundary(credentials, vault) : "";
    }

    static String walletBoundary(PayPalCredentialStore.Credentials credentials, PayPalCredentialStore.VaultState vault) {
        return com.subhub.app.remote.RemoteProtocol.sha256((credentials.boundaryId() + "\n" + vault.vaultId())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public boolean isAutomaticContextActive() {
        return physical() && new HardcoreModeManager(context).isEnabled()
                && new PenanceManager(context).isEnabled() && !permanentDeviceIdentity().isEmpty();
    }

    public boolean isEligibleNow() {
        return authorization() != null;
    }

    static final class Authorization {
        final String grant, boundary, session;
        Authorization(String grant, String boundary, String session) {
            this.grant = grant; this.boundary = boundary; this.session = session;
        }
    }

    Authorization authorization() {
        if (!physical() || !isConfigured() || !isAutomaticContextActive()) return null;
        String wallet = currentWalletBoundary();
        synchronized (RuntimeSessionIdentity.LOCK) {
            String grant = preferences.getString(GRANT, ""), boundary = preferences.getString(BOUNDARY, "");
            String session = permanentDeviceIdentity();
            return SessionExpiryAlarms.validIdentity(grant) && !wallet.isEmpty() && wallet.equals(boundary) && !session.isEmpty()
                    ? new Authorization(grant, boundary, session) : null;
        }
    }

    boolean stillAuthorized(Authorization expected) {
        try {
            Authorization current = authorization();
            return current != null && current.grant.equals(expected.grant) && current.boundary.equals(expected.boundary)
                    && current.session.equals(expected.session);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Pure grant/session recheck inside the checkout's durable dispatch transition. */
    boolean ownsAuthorizationLocked(Authorization expected) {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK)) throw new IllegalStateException("Runtime transaction required");
        return expected.grant.equals(preferences.getString(GRANT, ""))
                && expected.boundary.equals(preferences.getString(BOUNDARY, ""))
                && context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0)
                        .getBoolean(HardcoreModeManager.KEY_REQUESTED, false)
                && expected.session.equals(permanentDeviceIdentity());
    }

    private String permanentDeviceIdentity() {
        synchronized (RuntimeSessionIdentity.LOCK) {
            if (CommitmentManager.hasRetiringTimedSession(context)
                    || com.subhub.app.appmode.SessionPauses.blocksAutomaticPayment(context)) return "";
            SharedPreferences main = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
            RemoteSessionClock.Sample now = RemoteSessionClock.local();
            RuntimeSessionIdentity.Observed observed = RuntimeSessionIdentity.observe(context, now);
            if (!main.getString(StatsRepository.NATIVE_OWNER_KEY, "").isEmpty()
                    && com.subhub.app.remote.RemoteSessionNative.currentPermanentElapsedMillis(context, now) < 0L)
                return "";
            String managed = main.getString(com.subhub.app.appmode.AppModeManager.KEY_MANAGED_DEVICE_SESSION, "");
            if (!managed.isEmpty() && !com.subhub.app.commitment.PermanentServiceClock
                    .matchesActiveManagedOrigin(context, managed, observed.statsIdentity)) return "";
            return observed.armed && !observed.paused && !observed.pact && !observed.statsIdentity.isEmpty()
                    ? observed.identity : "";
        }
    }

    public String status() { return preferences.getString(STATUS, "OFF"); }
    public String lastError() { return preferences.getString(ERROR, ""); }

    void markPaid(Authorization expected) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            if (!expected.grant.equals(preferences.getString(GRANT, ""))) return;
            preferences.edit().putString(STATUS, "PAID").remove(ERROR).apply();
        }
    }

    void pause(Authorization expected, String reason) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            if (!expected.grant.equals(preferences.getString(GRANT, ""))) return;
            preferences.edit().remove(GRANT).remove(BOUNDARY).putString(STATUS, "PAUSED")
                    .putString(ERROR, reason == null ? "" : reason).apply();
        }
        cancel(context);
    }

    public static void schedule(Context context) {
        Context app = context.getApplicationContext();
        if (Thread.holdsLock(RuntimeSessionIdentity.LOCK)) {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> schedule(app));
            return;
        }
        try {
            HardcoreAutoPayManager policy = new HardcoreAutoPayManager(app);
            cancel(app);
            if (!policy.physical()) return;
            PenanceManager.recoverUnsubmittedAutomaticCheckout(app);
            Authorization authorization = policy.authorization();
            if (authorization == null) return;
            PenanceManager penance = new PenanceManager(app);
            long now = System.currentTimeMillis();
            long trigger = penance.nextPermanentAutomaticDueAt(now, authorization);
            if (trigger < 0) return;
            scheduleAt(app, trigger == 0 ? now + RETRY_DELAY_MS : Math.max(now + 1_000L, trigger));
        } catch (RuntimeException unavailable) {
            android.util.Log.w("HardcoreAutoPay", "Wallet scheduling unavailable");
        }
    }

    static void scheduleRetry(Context context, Authorization expected) {
        Context app = context.getApplicationContext();
        if (new HardcoreAutoPayManager(app).stillAuthorized(expected))
            scheduleAt(app, System.currentTimeMillis() + RETRY_DELAY_MS);
    }

    public static void cancel(Context context) {
        Context app = context.getApplicationContext();
        PendingIntent existing = pending(app, PendingIntent.FLAG_NO_CREATE);
        if (existing == null) return;
        AlarmManager alarm = app.getSystemService(AlarmManager.class);
        if (alarm != null) alarm.cancel(existing);
        existing.cancel();
    }

    private static void scheduleAt(Context app, long trigger) {
        AlarmManager alarm = app.getSystemService(AlarmManager.class);
        if (alarm == null) return;
        PendingIntent callback = pending(app, PendingIntent.FLAG_UPDATE_CURRENT);
        if (callback != null) alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, callback);
    }

    private static PendingIntent pending(Context app, int flags) {
        Intent intent = new Intent(app, HardcoreAutoPayReceiver.class).setAction(ACTION_AUTO_PAY);
        return PendingIntent.getBroadcast(app, REQUEST_CODE, intent, flags | PendingIntent.FLAG_IMMUTABLE);
    }
}
