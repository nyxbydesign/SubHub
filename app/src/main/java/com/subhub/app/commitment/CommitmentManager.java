package com.subhub.app.commitment;

import android.content.Context;
import android.content.SharedPreferences;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.ProtectionSessionManager;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.appmode.SessionExpiryAlarms;
import com.subhub.app.appmode.SessionExpiryEffects;
import com.subhub.app.penance.PaidPauseManager;
import com.subhub.app.remote.RemoteSessionClock;
import com.subhub.app.remote.RemoteSessionNative;
import com.subhub.app.runtime.AppRuntimeGateway;
import com.subhub.app.service.ScreenCaptureService;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.StatsRepository;

import java.util.Locale;
import java.util.UUID;

/** Retires timed service left by versions that could create a commitment. */
public final class CommitmentManager {
    private static final String PACT = "commitment_session_identity";
    private static final String STARTED = "commitment_started_at";
    private static final String END = "commitment_ends_at";
    private static final String DURATION = "commitment_duration";
    private static final String PENDING = "retired_timed_session_pending_v1";
    private static final String RETIRED_PACT = "retired_timed_session_pact_v1";
    private static final String RETIRED_DEVICE = "retired_timed_session_device_v1";
    private static final String RETIRED_STATS = "retired_timed_session_stats_v1";
    private static final String RETIRED_STARTED = "retired_timed_session_stats_start_v1";
    private static final String RETIRED_AT = "retired_timed_session_end_v1";
    private static final String RETIRED_PAUSE = "retired_timed_session_pause_v1";
    private static final String RETIRED_PAUSE_UNTIL = "retired_timed_session_pause_until_v1";

    private CommitmentManager() {}

    /** Old finite data is retained for exact Stop/recovery until the upgrade retires it. */
    public static boolean isActive(Context context) { return observedActive(context); }
    public static boolean observedActive(Context context) {
        SharedPreferences values = preferences(context);
        return isActive(values, RemoteSessionClock.local());
    }
    public static boolean isActive(SharedPreferences values, RemoteSessionClock.Sample clock) {
        long end = values.getLong(END, 0);
        return end > 0 && (clock.boot >= 0 && values.getInt("commitment_boot", -2) == clock.boot
                && values.contains("commitment_ends_elapsed")
                ? values.getLong("commitment_ends_elapsed", 0) > clock.elapsed : clock.wall <= 0 || end > clock.wall);
    }
    public static boolean mayStopProtection(Context context) { return !isActive(context); }

    /** Existing exact native Stop also clears any legacy pact fields. Historical receipts stay in storage. */
    public static void appendNativeStop(Context context, SharedPreferences.Editor edit) {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK)) throw new IllegalStateException("Runtime transaction required");
        clearPact(edit);
    }

    private static SharedPreferences.Editor clearPact(SharedPreferences.Editor edit) {
        return edit.remove(PACT).remove(STARTED).remove(END).remove(DURATION)
                .remove("commitment_hide_countdown").remove("commitment_range_min").remove("commitment_range_max")
                .remove("commitment_ends_elapsed").remove("commitment_boot")
                .remove("commitment_code_salt").remove("commitment_code_hash");
    }

    public static boolean hasRetiringTimedSession(Context context) {
        SharedPreferences values = preferences(context);
        return values.getBoolean(PENDING, false) || values.getLong(END, 0) != 0;
    }

    /** The startup fence also retries a disarm whose separate history or owner write did not finish. */
    public static boolean retireLegacyTimedSession(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            SharedPreferences main = preferences(context);
            if (!main.getBoolean(PENDING, false) && main.getLong(END, 0) == 0) return true;
            try (AppRuntimeGateway.LegacyWork work = AppRuntimeGateway.tryBeginLegacyWork(context)) {
                if (work == null) return false;
                if (main.getBoolean(PENDING, false)) return finishRetirement(context, main);
                return retireLocked(context, main);
            }
        }
    }

    private static boolean retireLocked(Context context, SharedPreferences main) {
        RemoteSessionClock.Sample now = RemoteSessionClock.local();
        long started = main.getLong(STARTED, 0), end = main.getLong(END, 0), duration = main.getLong(DURATION, 0);
        long elapsedEnd = main.getLong("commitment_ends_elapsed", 0);
        long observedEnd = now.boot >= 0 && now.boot == main.getInt("commitment_boot", -2) && elapsedEnd >= duration
                ? end - Math.max(0, elapsedEnd - now.elapsed) : now.wall;
        String pact = main.getString(PACT, "");
        long endedAt = PactDuration.retirementTime(started, end, duration, observedEnd, pact);
        if (endedAt <= 0) return false;

        String managed = main.getString(AppModeManager.KEY_MANAGED_DEVICE_SESSION, "");
        SharedPreferences stats = context.getSharedPreferences(StatsRepository.PREFS_NAME, 0);
        String identity = stats.getString("active_session_identity", "");
        long statsStarted = stats.getLong("active_session_start_ms", 0);
        if (statsStarted < 0 || !identity.isEmpty() && (!SessionExpiryAlarms.validIdentity(identity) || statsStarted == 0))
            return false;
        if (hasPermanentSession(context, main, identity, statsStarted, managed)) {
            if (!clearPact(main.edit()).putString(RETIRED_PACT, pact).commit()) return false;
            RuntimeSessionIdentity.changed();
            SessionExpiryAlarms.update(context, SessionExpiryAlarms.Kind.PACT, pact, "", 0L);
            return true;
        }
        if (!managed.isEmpty() && (!SessionExpiryAlarms.validIdentity(pact)
                || !AppRuntimeGateway.verifyRetiredTimedDeviceOwner(context, managed, false))) return false;
        if (managed.isEmpty() && statsStarted > end) return false;

        SharedPreferences.Editor edit = main.edit().putBoolean(AppModeManager.KEY_ARMED, false)
                .putBoolean(PENDING, true).putString(RETIRED_PACT, pact).putString(RETIRED_DEVICE, managed)
                .putString(RETIRED_STATS, identity.isEmpty() && statsStarted > 0 ? UUID.randomUUID().toString() : identity)
                .putLong(RETIRED_STARTED, statsStarted).putLong(RETIRED_AT, endedAt);
        if (!RemoteSessionNative.appendTimedUpgradeEnd(context, edit, pact, started, end, identity, endedAt, now))
            return false;
        ProtectionSessionManager.appendRetiredProjectionStop(edit);
        PaidPauseManager.recordRetiredServicePause(context, edit, RETIRED_PAUSE, RETIRED_PAUSE_UNTIL);
        clearPact(edit);
        if (!edit.commit()) return false;
        return finishRetirement(context, main);
    }

    private static boolean hasPermanentSession(Context context, SharedPreferences main,
            String statistics, long startedAt, String managed) {
        if (!main.getBoolean(AppModeManager.KEY_ARMED, false) || statistics.isEmpty() || startedAt <= 0) return false;
        // The retired milestone supplied an exact independent permanent origin in prior installs.
        return PermanentServiceClock.matchesLocal(main, statistics, startedAt, managed)
                || RemoteSessionNative.matchesPermanentOwner(context, statistics, startedAt);
    }

    private static boolean finishRetirement(Context context, SharedPreferences main) {
        String pact = main.getString(RETIRED_PACT, "");
        String managed = main.getString(RETIRED_DEVICE, "");
        String identity = main.getString(RETIRED_STATS, "");
        long started = main.getLong(RETIRED_STARTED, 0), endedAt = main.getLong(RETIRED_AT, 0);
        if (main.getLong(END, 0) != 0 || main.getBoolean(AppModeManager.KEY_ARMED, false)
                || !managed.equals(main.getString(AppModeManager.KEY_MANAGED_DEVICE_SESSION, ""))
                || endedAt <= 0 || !main.edit().putBoolean(PENDING, true).commit()) return false;
        SharedPreferences stats = context.getSharedPreferences(StatsRepository.PREFS_NAME, 0);
        String activeStatistics = stats.getString("active_session_identity", "");
        ScreenCaptureService.StopTarget capture = activeStatistics.isEmpty() || activeStatistics.equals(identity)
                ? ScreenCaptureService.observedStopTarget(activeStatistics, pact, main.getString(RETIRED_PAUSE, "")) : null;
        RuntimeSessionIdentity.changed();
        SessionExpiryEffects.post(context, RuntimeSessionIdentity.componentObservation(context), capture, false, false);
        if (!RemoteSessionNative.reconcile(context)) return false;
        if (!identity.isEmpty() && !RemoteSessionNative.statistics(context)
                .finishTimedUpgradeSession(identity, started, endedAt)) return false;
        if (!managed.isEmpty() && !AppRuntimeGateway.verifyRetiredTimedDeviceOwner(context, managed, true)) return false;
        // Exact token cancellation is safe to retry. Delivered legacy broadcasts can no longer end sessions.
        SessionExpiryAlarms.update(context, SessionExpiryAlarms.Kind.PACT, pact, "", 0L);
        SharedPreferences.Editor edit = main.edit().remove(PENDING).remove(RETIRED_STATS).remove(RETIRED_STARTED)
                .remove(RETIRED_AT).remove(RETIRED_DEVICE);
        if (!managed.isEmpty()) edit.remove(AppModeManager.KEY_MANAGED_DEVICE_SESSION);
        return edit.commit();
    }

    /** Exact persisted DEVICE evidence, independent of any caller-supplied runtime intent. */
    public static boolean matchesRetiredManagedDeviceOwner(Context context, String identity, boolean finishing) {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK)) throw new IllegalStateException("Runtime transaction required");
        SharedPreferences main = preferences(context);
        if (!SessionExpiryAlarms.validIdentity(identity)
                || !identity.equals(main.getString(AppModeManager.KEY_MANAGED_DEVICE_SESSION, ""))) return false;
        if (finishing)
            return main.getBoolean(PENDING, false) && identity.equals(main.getString(RETIRED_DEVICE, ""))
                    && SessionExpiryAlarms.validIdentity(main.getString(RETIRED_PACT, ""))
                    && !main.getBoolean(AppModeManager.KEY_ARMED, false)
                    && !main.getBoolean("media_projection_session_desired", false) && main.getLong(END, 0) == 0;
        return SessionExpiryAlarms.validIdentity(main.getString(PACT, "")) && main.getLong(END, 0) > 0;
    }

    /** While a former pause is still current, expiry must not re-arm its retired service. */
    public static boolean suppressRetiredPauseRearm(Context context, String identity, long until) {
        SharedPreferences main = preferences(context);
        return until > 0 && until == main.getLong(RETIRED_PAUSE_UNTIL, 0)
                && identity.equals(main.getString(RETIRED_PAUSE, ""));
    }

    /** Captured timer broadcasts may retry the upgrade only while their own pact is present. */
    public static boolean expireIfDue(Context context, String expectedIdentity) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            SharedPreferences main = preferences(context);
            if (main.getLong(END, 0) <= 0 || expectedIdentity != null
                    && !expectedIdentity.equals(main.getString(PACT, ""))) return false;
            return retireLegacyTimedSession(context);
        }
    }

    public static void emergencyRelease(Context context) { retireLegacyTimedSession(context); }

    /** Returns -1 for an unqualified origin and zero for a just-started session. */
    public static long currentServiceElapsedMillis(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            if (hasRetiringTimedSession(context)) return -1L;
            SharedPreferences main = preferences(context);
            RemoteSessionClock.Sample now = RemoteSessionClock.local();
            RuntimeSessionIdentity.Observed running = RuntimeSessionIdentity.observe(context, now);
            if (!running.armed || running.paused || running.statsIdentity.isEmpty()) return -1L;
            long remote = RemoteSessionNative.currentPermanentElapsedMillis(context, now);
            if (remote >= 0L) return remote;
            // Do not turn a missing or obsolete remote proof into a wall-clock duration.
            if (!main.getString(StatsRepository.NATIVE_OWNER_KEY, "").isEmpty()) return -1L;
            long start = context.getSharedPreferences(StatsRepository.PREFS_NAME, 0).getLong("active_session_start_ms", 0L);
            if (!PermanentServiceClock.matchesStatistics(context, running.statsIdentity, start)) return -1L;
            long monotonic = PermanentServiceClock.currentLocalElapsedMillis(main, running.statsIdentity, start, now);
            if (monotonic >= 0L) return monotonic;
            // Older local builds have an active statistics origin but may lack a monotonic stamp.
            return now.wall >= start ? now.wall - start : 0L;
        }
    }

    public static String timeServedLabel(Context context) {
        long elapsed = Math.max(0L, currentServiceElapsedMillis(context));
        return context.getString(com.subhub.app.R.string.commitment_time_served, formatDuration(elapsed / 1000L * 1000L));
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

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
    }
}
