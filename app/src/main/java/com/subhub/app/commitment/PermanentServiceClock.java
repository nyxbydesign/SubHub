package com.subhub.app.commitment;

import android.content.Context;
import android.content.SharedPreferences;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.appmode.SessionExpiryAlarms;
import com.subhub.app.remote.RemoteSessionClock;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.StatsRepository;

/** Exact active device origin for the Time served display. Persisted keys predate that display. */
public final class PermanentServiceClock {
    private static final String ID = "permanent_milestone_statistics";
    private static final String ORIGIN = "permanent_milestone_origin";
    private static final String OWNER = "permanent_milestone_owner";
    private static final String WALL = "permanent_milestone_wall";
    private static final String ELAPSED = "permanent_milestone_elapsed";
    private static final String BOOT = "permanent_milestone_boot";

    private PermanentServiceClock() {}

    public static void recordStart(Context context, String owner, String statistics) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            try {
                SharedPreferences main = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
                if (!owner.equals(main.getString(AppModeManager.KEY_MANAGED_DEVICE_SESSION, ""))
                        || !main.getBoolean(AppModeManager.KEY_ARMED, false)
                        || !main.getString(StatsRepository.NATIVE_OWNER_KEY, "").isEmpty()
                        || CommitmentManager.hasRetiringTimedSession(context)) return;
                SharedPreferences stats = context.getSharedPreferences(StatsRepository.PREFS_NAME, 0);
                long startedAt = stats.getLong("active_session_start_ms", 0);
                if (!matchesStatistics(context, statistics, startedAt) || matchesLocal(main, statistics, startedAt, owner))
                    return;
                RemoteSessionClock.Sample now = RemoteSessionClock.local();
                if (now.wall <= 0 || now.elapsed < 0) return;
                main.edit().putString(ID, statistics).putLong(ORIGIN, startedAt).putString(OWNER, owner)
                        .putLong(WALL, now.wall).putLong(ELAPSED, now.elapsed).putInt(BOOT, now.boot).commit();
            } catch (RuntimeException unavailable) {
                // Optional display evidence does not change the already admitted start.
            }
        }
    }

    static boolean matchesLocal(SharedPreferences main, String statistics, long startedAt, String owner) {
        return main.contains(OWNER) && owner.equals(main.getString(OWNER, ""))
                && statistics.equals(main.getString(ID, "")) && startedAt == main.getLong(ORIGIN, 0);
    }

    public static boolean matchesActiveManagedOrigin(Context context, String owner, String statistics) {
        if (!owner.isEmpty() && !SessionExpiryAlarms.validIdentity(owner)) return false;
        SharedPreferences main = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        SharedPreferences stats = context.getSharedPreferences(StatsRepository.PREFS_NAME, 0);
        long origin = stats.getLong("active_session_start_ms", 0);
        return matchesStatistics(context, statistics, origin) && matchesLocal(main, statistics, origin, owner)
                && main.getLong(WALL, 0) > 0 && main.getLong(ELAPSED, -1) >= 0;
    }

    public static boolean matchesStatistics(Context context, String identity, long startedAt) {
        SharedPreferences stats = context.getSharedPreferences(StatsRepository.PREFS_NAME, 0);
        return SessionExpiryAlarms.validIdentity(identity) && startedAt > 0
                && identity.equals(stats.getString("active_session_identity", ""))
                && startedAt == stats.getLong("active_session_start_ms", 0);
    }

    static long currentLocalElapsedMillis(SharedPreferences main, String statistics, long startedAt,
            RemoteSessionClock.Sample now) {
        String owner = main.getString(AppModeManager.KEY_MANAGED_DEVICE_SESSION, "");
        if (!matchesLocal(main, statistics, startedAt, owner)) return -1L;
        long wall = main.getLong(WALL, 0), elapsed = main.getLong(ELAPSED, -1);
        int boot = main.getInt(BOOT, -2);
        return elapsedMillis(new RemoteSessionClock.Sample(wall, elapsed, boot), now);
    }

    public static long elapsedMillis(RemoteSessionClock.Sample start, RemoteSessionClock.Sample now) {
        if (start.wall <= 0 || start.elapsed < 0 || start.boot < -1 || now.boot < -1) return -1L;
        if (start.boot >= 0 && start.boot == now.boot)
            return now.elapsed >= start.elapsed ? now.elapsed - start.elapsed : 0L;
        return now.wall >= start.wall ? now.wall - start.wall : 0L;
    }
}
