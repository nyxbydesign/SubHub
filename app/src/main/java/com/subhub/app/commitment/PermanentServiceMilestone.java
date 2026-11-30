package com.subhub.app.commitment;

import android.content.Context;
import android.content.SharedPreferences;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.appmode.SessionExpiryAlarms;
import com.subhub.app.remote.RemoteSessionClock;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.StatsRepository;

/** Achievement evidence recorded only at a qualified Permanent Start. */
public final class PermanentServiceMilestone {
    static final String LONGEST_ELAPSED = "commitment_longest_elapsed_ms";
    private static final String STATISTICS_ID = "active_session_identity";
    private static final String STATISTICS_START = "active_session_start_ms";
    private static final String ID = "permanent_milestone_statistics";
    private static final String ORIGIN = "permanent_milestone_origin";
    private static final String OWNER = "permanent_milestone_owner";
    private static final String WALL = "permanent_milestone_wall";
    private static final String ELAPSED = "permanent_milestone_elapsed";
    private static final String BOOT = "permanent_milestone_boot";

    private PermanentServiceMilestone() {}

    private static SharedPreferences main(Context context) {
        return context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    private static SharedPreferences statistics(Context context) {
        return context.getSharedPreferences(StatsRepository.PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** Called under the existing admission, before a local start can capture any statistics UUID. */
    public static boolean canRecordLocalStart(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            try {
                RuntimeSessionIdentity.Observed before =
                        RuntimeSessionIdentity.observe(context, RemoteSessionClock.local());
                return !before.active && before.statsIdentity.isEmpty()
                        && statistics(context).getLong(STATISTICS_START, 0) == 0;
            } catch (RuntimeException unavailable) {
                return false;
            }
        }
    }

    public static void recordLocalStart(Context context) {
        recordStart(context, "", null);
    }

    public static void recordManagedStart(Context context, String owner, String statisticsIdentity) {
        if (!SessionExpiryAlarms.validIdentity(owner) || !SessionExpiryAlarms.validIdentity(statisticsIdentity)) return;
        recordStart(context, owner, statisticsIdentity);
    }

    private static void recordStart(Context context, String owner, String expectedStatistics) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            try {
                SharedPreferences values = main(context), stats = statistics(context);
                String identity = stats.getString(STATISTICS_ID, "");
                long origin = stats.getLong(STATISTICS_START, 0);
                if (!SessionExpiryAlarms.validIdentity(identity) || origin <= 0
                        || expectedStatistics != null && !expectedStatistics.equals(identity)
                        || !localOwner(values, owner) || active(context, values) != null) return;
                RemoteSessionClock.Sample now = RemoteSessionClock.local();
                if (now.wall <= 0 || now.elapsed < 0) return;
                values.edit().putString(ID, identity).putLong(ORIGIN, origin).putString(OWNER, owner)
                        .putLong(WALL, now.wall).putLong(ELAPSED, now.elapsed)
                        .putInt(BOOT, now.boot).commit();
            } catch (RuntimeException unavailable) {
                // Optional achievement evidence never prevents an accepted service start.
            }
        }
    }

    private static boolean localOwner(SharedPreferences main, String owner) {
        return main.getBoolean(AppModeManager.KEY_ARMED, false)
                && owner.equals(main.getString(AppModeManager.KEY_MANAGED_DEVICE_SESSION, ""))
                && main.getString(StatsRepository.NATIVE_OWNER_KEY, "").isEmpty()
                && main.getLong("commitment_ends_at", 0) == 0;
    }

    public static boolean matchesStatistics(Context context, String identity, long startedAt) {
        SharedPreferences stats = statistics(context);
        return SessionExpiryAlarms.validIdentity(identity) && startedAt > 0
                && identity.equals(stats.getString(STATISTICS_ID, ""))
                && startedAt == stats.getLong(STATISTICS_START, 0);
    }

    private static RemoteSessionClock.Sample active(Context context, SharedPreferences main) {
        String owner = main.getString(OWNER, "");
        if (!main.contains(OWNER) || !localOwner(main, owner)
                || !matchesStatistics(context, main.getString(ID, ""), main.getLong(ORIGIN, 0))) return null;
        long wall = main.getLong(WALL, 0), elapsed = main.getLong(ELAPSED, -1);
        int boot = main.getInt(BOOT, -2);
        return wall > 0 && elapsed >= 0 && boot >= -1 ? new RemoteSessionClock.Sample(wall, elapsed, boot) : null;
    }

    static long observedLocal(Context context, RemoteSessionClock.Sample now) {
        try {
            RemoteSessionClock.Sample start = active(context, main(context));
            return start == null ? 0 : elapsedMillis(start, now);
        } catch (RuntimeException unavailable) {
            return 0;
        }
    }

    /** The caller is already applying the existing exact End under the runtime lock. */
    public static void appendLocalEnd(Context context, SharedPreferences.Editor edit, RemoteSessionClock.Sample now) {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK)) return;
        try {
            RemoteSessionClock.Sample start = active(context, main(context));
            if (start == null) return;
            appendCompleted(context, edit, elapsedMillis(start, now));
            edit.remove(ID).remove(ORIGIN).remove(OWNER).remove(WALL).remove(ELAPSED).remove(BOOT);
        } catch (RuntimeException unavailable) {
            // An optional achievement record must not block or redirect End.
        }
    }

    /** Save a qualified elapsed interval alongside the existing transition that retires it. */
    public static void appendCompleted(Context context, SharedPreferences.Editor edit, long elapsed) {
        if (elapsed <= 0 || !Thread.holdsLock(RuntimeSessionIdentity.LOCK)) return;
        try {
            long longest = main(context).getLong(LONGEST_ELAPSED, 0);
            if (elapsed > longest) edit.putLong(LONGEST_ELAPSED, elapsed);
        } catch (RuntimeException unavailable) {
            // Retention of optional evidence does not change the transaction's authority.
        }
    }

    public static long elapsedMillis(RemoteSessionClock.Sample start, RemoteSessionClock.Sample now) {
        if (start.wall <= 0 || start.elapsed < 0 || start.boot < -1 || now.boot < -1) return 0;
        if (start.boot >= 0 && start.boot == now.boot)
            return now.elapsed >= start.elapsed ? now.elapsed - start.elapsed : 0;
        return now.wall >= start.wall ? now.wall - start.wall : 0;
    }
}
