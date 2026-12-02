package com.subhub.app.commitment;

import static com.subhub.app.commitment.PermanentServiceMilestone.LONGEST_ELAPSED;

import com.subhub.app.runtime.AppRuntimeGateway;
import android.content.Context;
import android.content.SharedPreferences;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.appmode.SessionExpiryAlarms;
import com.subhub.app.appmode.SessionExpiryEffects;
import com.subhub.app.remote.RemoteSessionClock;
import com.subhub.app.remote.RemoteSessionNative;
import com.subhub.app.service.ScreenCaptureService;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.StatsRepository;

import java.util.Locale;

/** Bounded, app-local commitment pact guarded by the controller PIN. */
public final class CommitmentManager {
    public static final long MIN_DURATION_MS = 30L * 60L * 1000L;
    public static final long MAX_DURATION_MS = 30L * 24L * 60L * 60L * 1000L;
    private static final String KEY_ENDS_AT = "commitment_ends_at";
    private static final String KEY_STARTED_AT = "commitment_started_at";
    private static final String KEY_SALT = "commitment_code_salt";
    private static final String KEY_HASH = "commitment_code_hash";
    private static final String KEY_DURATION = "commitment_duration";
    private static final String KEY_STARTED_ONCE = "commitment_started_once";

    private CommitmentManager() {}

    /** Adds the chosen native pact to the same editor as its armed intent and application marker. */
    public static void appendNativeStart(SharedPreferences.Editor edit,
            com.subhub.app.remote.RemoteSessionNative.PreparedStart prepared) {
        if (!Thread.holdsLock(com.subhub.app.appmode.RuntimeSessionIdentity.LOCK))
            throw new IllegalStateException("Native runtime transaction required");
        edit.remove(KEY_SALT).remove(KEY_HASH);
        if (prepared.selectedDuration == -1) {
            edit.remove("commitment_session_identity").remove(KEY_STARTED_AT).remove(KEY_ENDS_AT).remove(KEY_DURATION)
                    .remove("commitment_hide_countdown").remove("commitment_range_min").remove("commitment_range_max")
                    .remove("commitment_ends_elapsed").remove("commitment_boot");
        } else {
            edit.putBoolean(KEY_STARTED_ONCE, true)
                    .putString("commitment_session_identity", prepared.pactIdentity)
                    .putLong(KEY_STARTED_AT, prepared.statistics.startedAt).putLong(KEY_ENDS_AT, prepared.endsAt)
                    .putLong(KEY_DURATION, prepared.selectedDuration).putBoolean("commitment_hide_countdown", prepared.request.service.hidden)
                    .putLong("commitment_range_min", prepared.request.service.minimum)
                    .putLong("commitment_range_max", prepared.request.service.maximum)
                    .putLong("commitment_ends_elapsed", prepared.endsElapsed).putInt("commitment_boot", prepared.boot);
        }
    }

    /** A native Stop clears the pact in the same main-preference commit as its application marker. */
    public static void appendNativeStop(Context context, SharedPreferences.Editor edit) {
        appendNativeStop(context, edit, RemoteSessionClock.local());
    }

    public static void appendNativeStop(Context context, SharedPreferences.Editor edit,
            RemoteSessionClock.Sample permanentEnd) {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK)) throw new IllegalStateException("Runtime transaction required");
        SharedPreferences values = preferences(context);
        if (hasRecordedLock(values)) {
            // Preserve earned progress in the same acknowledged transaction as the lock's removal.
            edit.putBoolean(KEY_STARTED_ONCE, true).putLong(LONGEST_ELAPSED,
                    Math.max(values.getLong(LONGEST_ELAPSED, 0L), elapsedMillis(values, RemoteSessionClock.local())));
        }
        PermanentServiceMilestone.appendLocalEnd(context, edit, permanentEnd);
        edit.remove("commitment_session_identity").remove(KEY_STARTED_AT).remove(KEY_ENDS_AT).remove(KEY_DURATION)
                .remove("commitment_hide_countdown").remove("commitment_range_min").remove("commitment_range_max")
                .remove("commitment_ends_elapsed").remove("commitment_boot").remove(KEY_SALT).remove(KEY_HASH);
    }

    public static boolean start(Context context, long requestedDurationMs) {
        long duration = Math.max(MIN_DURATION_MS,
                Math.min(MAX_DURATION_MS, requestedDurationMs));
        return start(context, duration, duration, false);
    }

    /** Selects once; neither UI recreation nor reboot draws another duration. */
    public static boolean start(Context context, long minimum, long maximum, boolean hideCountdown) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            if (!AppRuntimeGateway.legacyMutationAllowed()) return false;
            if (!com.subhub.app.remote.RemoteSessionNative.beforeLocalStart(context) || isActive(context)) return false;
            long duration = PactDuration.choose(minimum, maximum, new java.security.SecureRandom());
            RemoteSessionClock.Sample now = RemoteSessionClock.local();
            String identity = java.util.UUID.randomUUID().toString();
            String retired = preferences(context).getString("commitment_session_identity", "");
            boolean saved = preferences(context).edit()
                    .putBoolean(KEY_STARTED_ONCE, true)
                    .putLong(KEY_STARTED_AT, now.wall).putString("commitment_session_identity", identity)
                    .putLong(KEY_ENDS_AT, now.wall + duration).putLong(KEY_DURATION, duration)
                    .putBoolean("commitment_hide_countdown", hideCountdown)
                    .putLong("commitment_range_min", minimum).putLong("commitment_range_max", maximum)
                    .putLong("commitment_ends_elapsed", now.elapsed + duration).putInt("commitment_boot", now.boot)
                    .remove(KEY_SALT).remove(KEY_HASH).commit();
            if (!saved) return false;
            RuntimeSessionIdentity.changed();
            scheduleExpiry(context, retired);
            reinforceProtection(context);
            return true;
        }
    }

    /** Exact managed pact, retained before its first write; old start/expiry behavior is unchanged. */
    public static ManagedPact prepareManaged(Context context, com.subhub.app.runtime.RuntimeLease.Identity owner,
            long minimum, long maximum, boolean hidden) {
        if (owner == null || owner.target.kind != com.subhub.app.runtime.RuntimeTarget.Kind.DEVICE)
            throw new SecurityException("Managed pact requires DEVICE evidence");
        PactDuration.validate(minimum, maximum);
        return new ManagedPact(context.getApplicationContext(), owner, minimum, maximum, hidden);
    }
    public static final class ManagedPact {
        private final Context context;
        private final com.subhub.app.runtime.RuntimeLease.Identity fullOwner;
        private final String owner, identity = java.util.UUID.randomUUID().toString();
        private final long minimum, maximum;
        private final boolean hidden;
        private SessionExpiryAlarms.ManagedAlarm alarm;
        private boolean attempted, acknowledged, finished;
        private ManagedPact(Context context, com.subhub.app.runtime.RuntimeLease.Identity owner, long minimum, long maximum, boolean hidden) {
            this.context = context; this.fullOwner = owner; this.owner = owner.session; this.minimum = minimum; this.maximum = maximum; this.hidden = hidden;
        }
        /** Chooses once on the admitted owner worker; never queues legacy reinforcement. */
        public synchronized void start() {
            requireManagedWorker(context);
            if (attempted || finished) throw new IllegalStateException("Managed pact already attempted");
            try (com.subhub.app.runtime.AppRuntimeGateway.DeviceMutationPermit permit =
                    com.subhub.app.runtime.AppRuntimeGateway.admitManagedDeviceMutation(context, fullOwner,
                            com.subhub.app.runtime.AppRuntimeGateway.Mutation.ARM, com.subhub.app.runtime.AppRuntimeGateway.ManagedDevicePhase.STARTUP)) {
                java.util.Objects.requireNonNull(permit);
                long trigger;
                synchronized (RuntimeSessionIdentity.LOCK) {
                    SharedPreferences values = preferences(context);
                    if (!owner.equals(values.getString(AppModeManager.KEY_MANAGED_DEVICE_SESSION, ""))
                            || !values.getBoolean(AppModeManager.KEY_ARMED, false)
                            || !values.getString("commitment_session_identity", "").isEmpty()
                            || values.getLong(KEY_ENDS_AT, 0) != 0)
                        throw new SecurityException("Physical pact ownership changed before start");
                    long duration = PactDuration.choose(minimum, maximum, new java.security.SecureRandom());
                    RemoteSessionClock.Sample now = RemoteSessionClock.local();
                    if (now.wall <= 0 || now.elapsed < 0) throw new IllegalStateException("Pact clock unavailable");
                    long endsAt = Math.addExact(now.wall, duration); trigger = Math.addExact(now.elapsed, duration);
                    alarm = SessionExpiryAlarms.prepareManaged(context, fullOwner, SessionExpiryAlarms.Kind.PACT, identity, trigger);
                    attempted = true;
                    if (!values.edit().putBoolean(KEY_STARTED_ONCE, true)
                            .putLong(KEY_STARTED_AT, now.wall).putString("commitment_session_identity", identity)
                            .putLong(KEY_ENDS_AT, endsAt).putLong(KEY_DURATION, duration)
                            .putBoolean("commitment_hide_countdown", hidden)
                            .putLong("commitment_range_min", minimum).putLong("commitment_range_max", maximum)
                            .putLong("commitment_ends_elapsed", trigger).putInt("commitment_boot", now.boot)
                            .remove(KEY_SALT).remove(KEY_HASH).commit())
                        throw new IllegalStateException("Physical pact start was not acknowledged");
                    RuntimeSessionIdentity.changed();
                }
                // Binder never runs while holding Runtime. Actual return, not posting, is the receipt.
                alarm.install(); acknowledged = true;
            }
        }
        public synchronized void finish() {
            requireManagedWorker(context);
            if (finished) return;
            try (com.subhub.app.runtime.AppRuntimeGateway.DeviceMutationPermit permit =
                    com.subhub.app.runtime.AppRuntimeGateway.admitManagedDeviceMutation(context, fullOwner,
                            com.subhub.app.runtime.AppRuntimeGateway.Mutation.DISARM, com.subhub.app.runtime.AppRuntimeGateway.ManagedDevicePhase.CLEANUP)) {
                java.util.Objects.requireNonNull(permit);
                if (!attempted) { finished = true; return; }
                if (alarm != null) alarm.cancel();
                synchronized (RuntimeSessionIdentity.LOCK) {
                    SharedPreferences values = preferences(context);
                    if (!owner.equals(values.getString(AppModeManager.KEY_MANAGED_DEVICE_SESSION, ""))
                            || !identity.equals(values.getString("commitment_session_identity", "")))
                        throw new SecurityException("Physical pact changed before managed cleanup");
                    SharedPreferences.Editor edit = values.edit(); appendNativeStop(context, edit);
                    if (!edit.commit()) throw new IllegalStateException("Physical pact end was not acknowledged");
                    RuntimeSessionIdentity.changed(); acknowledged = false; finished = true;
                }
            }
        }
        public synchronized boolean startAcknowledged() { return acknowledged && !finished; }
        public synchronized boolean finishAcknowledged() { return finished; }
    }
    private static void requireManagedWorker(Context context) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            throw new IllegalStateException("Managed pact requires the owner worker");
        if (com.subhub.app.runtime.AppRuntimeGateway.current(context) == null)
            throw new SecurityException("Managed pact requires installed physical ownership");
    }

    public static boolean isActive(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            SharedPreferences values = preferences(context);
            if (remaining(values, RemoteSessionClock.local()) > 0) return true;
            if (values.getLong(KEY_ENDS_AT, 0L) != 0L)
                expireLocked(context, values.getString("commitment_session_identity", ""), true);
            return false;
        }
    }

    /** Statistics may observe expiry without releasing a pact or running its cleanup effects. */
    public static boolean observedActive(Context context) {
        return remaining(preferences(context), RemoteSessionClock.local()) > 0;
    }

    public static long remainingMillis(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            return isActive(context) ? Math.max(0L, remaining(preferences(context), RemoteSessionClock.local())) : 0L;
        }
    }

    private static long remaining(SharedPreferences values, RemoteSessionClock.Sample clock) {
        if (values.getLong(KEY_ENDS_AT, 0L) == 0L) return 0L;
        if (clock.boot >= 0 && values.contains("commitment_ends_elapsed")
                && values.getInt("commitment_boot", -2) == clock.boot)
            return values.getLong("commitment_ends_elapsed", 0L) - clock.elapsed;
        return values.getLong(KEY_ENDS_AT, 0L) - clock.wall;
    }

    /** Display only the current service, never retained achievement time from an earlier one. */
    public static long currentServiceElapsedMillis(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            SharedPreferences values = preferences(context);
            RemoteSessionClock.Sample now = RemoteSessionClock.local();
            if (remaining(values, now) > 0) {
                return Math.min(Math.max(0L, values.getLong(KEY_DURATION, 0L)), elapsedMillis(values, now));
            }
            RuntimeSessionIdentity.Observed running = RuntimeSessionIdentity.observe(context, now);
            if (!running.active) return 0L;
            long remote = RemoteSessionNative.currentPermanentElapsedMillis(context, now);
            if (remote >= 0L) return remote; // A valid zero must not fall through to wall time.
            long monotonic = PermanentServiceMilestone.observedLocal(context, now);
            if (monotonic > 0) return monotonic;
            // Unqualified remote receipts must not silently fall back to a wall-clock duration.
            if (!values.getString(StatsRepository.NATIVE_OWNER_KEY, "").isEmpty()
                    || running.statsIdentity.isEmpty()) return 0L;
            long start = context.getSharedPreferences(StatsRepository.PREFS_NAME, Context.MODE_PRIVATE)
                    .getLong("active_session_start_ms", 0L);
            return start > 0 && now.wall >= start ? now.wall - start : 0L;
        }
    }

    public static String timeServedLabel(Context context) {
        long elapsed = currentServiceElapsedMillis(context);
        return context.getString(com.subhub.app.R.string.commitment_time_served,
                formatDuration(elapsed / 1000L * 1000L));
    }

    public static String formatDuration(long milliseconds) {
        long seconds = Math.max(0L, (milliseconds + 999L) / 1000L);
        long days = seconds / 86400L;
        long hours = (seconds % 86400L) / 3600L;
        long minutes = (seconds % 3600L) / 60L;
        long remainder = seconds % 60L;
        return days > 0
                ? String.format(Locale.ROOT, "%dd %02d:%02d:%02d", days, hours, minutes, remainder)
                : String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, remainder);
    }

    /** Dom mode may release the pact without the separate keeper code. */
    public static void emergencyRelease(Context context) {
        expire(context);
    }

    /** Sub mode cannot stop protection while the pact is active. */
    public static boolean mayStopProtection(Context context) {
        return !isActive(context);
    }

    /** Re-arms the persistent capture path when Android has already granted it. */
    public static void reinforceProtection(Context context) {
        try (AppRuntimeGateway.LegacyWork admitted = AppRuntimeGateway.tryBeginLegacyWork(context)) {
            if (admitted == null) return;
            synchronized (RuntimeSessionIdentity.LOCK) {
                RuntimeSessionIdentity.Observed current = RuntimeSessionIdentity.observe(context, RemoteSessionClock.local());
                if (!current.pact || current.paused) return;
                new AppModeManager(context).setArmed(true);
                SessionExpiryEffects.post(context, RuntimeSessionIdentity.componentObservation(context), null, false, true);
            }
        }
    }

    /** A sealed pact always re-arms; otherwise App Mode retains its stored state. */
    public static void applyBootPolicy(Context context) {
        try (AppRuntimeGateway.LegacyWork admitted = AppRuntimeGateway.tryBeginLegacyWork(context)) {
            if (admitted == null) return;
            synchronized (RuntimeSessionIdentity.LOCK) {
                if (!isActive(context)) return;
                String identity = preferences(context).getString("commitment_session_identity", "");
                if (!SessionExpiryAlarms.validIdentity(identity)) {
                    identity = java.util.UUID.randomUUID().toString();
                    if (!preferences(context).edit().putString("commitment_session_identity", identity).commit()) return;
                    RuntimeSessionIdentity.changed();
                }
                scheduleExpiry(context, "");
                reinforceProtection(context);
            }
        }
    }

    /** A completed lock remains evidence after its runtime fields have been cleared. */
    public static boolean observedStarted(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            SharedPreferences values = preferences(context);
            return values.getBoolean(KEY_STARTED_ONCE, false) || hasRecordedLock(values);
        }
    }

    /** Longest qualifying service lifetime, including the current one, without expiry side effects. */
    public static long observedElapsedMillis(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            SharedPreferences values = preferences(context);
            RemoteSessionClock.Sample now = RemoteSessionClock.local();
            long timed = Math.max(Math.max(0L, values.getLong(LONGEST_ELAPSED, 0L)),
                    elapsedMillis(values, now));
            long permanent = Math.max(PermanentServiceMilestone.observedLocal(context, now),
                    RemoteSessionNative.observedPermanentElapsedMillis(context, now));
            return Math.max(timed, permanent);
        }
    }

    private static boolean hasRecordedLock(SharedPreferences values) {
        return values.getLong(KEY_STARTED_AT, 0L) > 0 && values.getLong(KEY_ENDS_AT, 0L) > 0
                && values.getLong(KEY_DURATION, 0L) > 0;
    }

    private static long elapsedMillis(SharedPreferences values, RemoteSessionClock.Sample clock) {
        if (!hasRecordedLock(values)) return 0L;
        long duration = values.getLong(KEY_DURATION, 0L);
        return Math.max(0L, duration - Math.max(0L, remaining(values, clock)));
    }

    public static long originalDurationMillis(Context context) {
        return preferences(context).getLong(KEY_DURATION, 0L);
    }

    public static long startedAtMillis(Context context) {
        return preferences(context).getLong(KEY_STARTED_AT, 0L);
    }

    /** A delayed or legacy alarm can end only a currently due pact. */
    public static boolean expireIfDue(Context context, String expectedIdentity) {
        if (expectedIdentity != null && !SessionExpiryAlarms.validIdentity(expectedIdentity)) return false;
        synchronized (RuntimeSessionIdentity.LOCK) {
            return expireLocked(context, expectedIdentity, true);
        }
    }

    static void expire(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) { expireLocked(context, null, false); }
    }

    private static boolean expireLocked(Context context, String expectedIdentity, boolean dueOnly) {
        try (AppRuntimeGateway.LegacyWork admitted = AppRuntimeGateway.tryBeginLegacyWork(context)) {
            if (admitted == null) return false;
            SharedPreferences values = preferences(context);
            String identity = values.getString("commitment_session_identity", "");
            if (expectedIdentity != null && !expectedIdentity.equals(identity)) return false;
            if (dueOnly && (values.getLong(KEY_ENDS_AT, 0L) == 0L
                    || remaining(values, RemoteSessionClock.local()) > 0L)) return false;
            ScreenCaptureService.StopTarget capture = ScreenCaptureService.observedStopTarget(context);
            String statistics = context.getSharedPreferences(com.subhub.app.stats.StatsRepository.PREFS_NAME, 0)
                    .getString("active_session_identity", "");
            SharedPreferences.Editor edit = values.edit().putBoolean(AppModeManager.KEY_ARMED, false);
            // Only the due-alarm path creates a local expiry event; manual End has its own receipt.
            long notificationSequence = values.getLong("notification_pact_expiry_sequence", 0);
            boolean notifyExpiry = dueOnly && SessionExpiryAlarms.validIdentity(identity)
                    && notificationSequence < Long.MAX_VALUE;
            if (notifyExpiry) {
                edit.putLong("notification_pact_expiry_sequence", ++notificationSequence);
                com.subhub.app.notifications.LocalPactExpiryNotifications.append(edit, identity, statistics, notificationSequence);
            }
            appendNativeStop(context, edit);
            com.subhub.app.remote.RemoteSessionNative.appendLocalEnd(context, edit);
            boolean saved = edit.commit();
            RuntimeSessionIdentity.changed();
            if (!saved) return false;
            com.subhub.app.remote.RemoteSessionNative.reconcile(context);
            if (SessionExpiryAlarms.validIdentity(statistics))
                com.subhub.app.remote.RemoteSessionNative.statistics(context).endSessionForIdentity(statistics);
            SessionExpiryAlarms.update(context, SessionExpiryAlarms.Kind.PACT, identity, "", 0L);
            SessionExpiryEffects.post(context, RuntimeSessionIdentity.componentObservation(context), capture, false, false);
            if (notifyExpiry) com.subhub.app.notifications.PeerNotifications.pactExpired(context, capture, notificationSequence);
            return true;
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    private static void scheduleExpiry(Context context, String retired) {
        SharedPreferences values = preferences(context);
        RemoteSessionClock.Sample clock = RemoteSessionClock.local();
        SessionExpiryAlarms.update(context, SessionExpiryAlarms.Kind.PACT, retired,
                values.getString("commitment_session_identity", ""),
                clock.elapsed + Math.max(0L, remaining(values, clock)));
    }
}
