package com.subhub.app.remote;

import static org.junit.Assert.*;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.appmode.SessionExpiryAlarms;
import com.subhub.app.commitment.CommitmentExpiryReceiver;
import com.subhub.app.commitment.CommitmentManager;
import com.subhub.app.penance.PaidPauseExpiryReceiver;
import com.subhub.app.penance.PaidPauseManager;
import com.subhub.app.penance.PenanceManager;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.RemoteSessionStatsFixture;
import com.subhub.app.stats.StatsRepository;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Actual receiver calls and Android alarm tokens, with private preferences and no runtime grants. */
@RunWith(AndroidJUnit4.class)
public final class RemoteSessionExpiryAndroidTest {
    private Context target, context;
    private String prefix;
    private RemoteSessionNative nativeSession;
    private StatsRepository stats;
    private final List<String> lockViolations = Collections.synchronizedList(new ArrayList<>());
    private final List<String> serviceCalls = Collections.synchronizedList(new ArrayList<>());
    private final AtomicBoolean blockAlarm = new AtomicBoolean();
    private CountDownLatch alarmEntered, releaseAlarm;

    @Before public void setup() {
        target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        prefix = "native-session-expiry-" + UUID.randomUUID() + "-";
        context = new ContextWrapper(target) {
            @Override public Context getApplicationContext() { return this; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return target.getSharedPreferences(prefix + name, mode);
            }
            @Override public Object getSystemService(String name) {
                serviceCalls.add(name);
                if (Thread.holdsLock(RuntimeSessionIdentity.LOCK)) lockViolations.add(name);
                if (Context.ALARM_SERVICE.equals(name) && blockAlarm.compareAndSet(true, false)) {
                    alarmEntered.countDown();
                    try { assertTrue("Release alarm observer", releaseAlarm.await(15, TimeUnit.SECONDS)); }
                    catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                }
                return super.getSystemService(name);
            }
            @Override public android.content.ContentResolver getContentResolver() {
                if (Thread.holdsLock(RuntimeSessionIdentity.LOCK)) lockViolations.add("resolver");
                return super.getContentResolver();
            }
        };
        stats = RemoteSessionStatsFixture.create(context);
        nativeSession = RemoteSessionNative.installLegacyFixture(context, () -> stats,
                (android.app.Application) target.getApplicationContext());
        RemoteSessionClock.observe(context);
    }
    @After public void cleanup() throws Exception {
        if (releaseAlarm != null) releaseAlarm.countDown();
        synchronized (RuntimeSessionIdentity.LOCK) {
            for (SessionExpiryAlarms.Kind kind : SessionExpiryAlarms.Kind.values()) {
                SharedPreferences saved = kind == SessionExpiryAlarms.Kind.PACT ? main() : pause();
                String key = kind == SessionExpiryAlarms.Kind.PACT ? "commitment_session_identity" : "paid_pause_session_identity";
                String identity = saved.getString(key, "");
                saved.edit().remove(key).commit();
                SessionExpiryAlarms.update(context, kind, identity, "", 0L);
            }
            RuntimeSessionIdentity.changed();
        }
        drain(); InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        nativeSession.close();
        for (String name : new String[]{SettingsRepository.PREFERENCES_NAME, StatsRepository.PREFS_NAME,
                PenanceManager.PREFS_NAME, "subhub_hardcore_auto_pay", com.subhub.app.security.SubFeaturePolicy.STORE})
            target.getSharedPreferences(prefix + name, 0).edit().clear().commit();
        assertTrue("Android services/providers queried under Runtime: " + lockViolations, lockViolations.isEmpty());
    }
    private SharedPreferences main() { return context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0); }
    private SharedPreferences pause() { return context.getSharedPreferences(PenanceManager.PREFS_NAME, 0); }
    private static String id() { return UUID.randomUUID().toString(); }
    /** Establish the state written by the previous app, without using a timed runtime API. */
    public static String seedLegacyTimedSession(Context context, long duration, long remaining) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            RemoteSessionClock.Sample clock = RemoteSessionClock.local();
            String identity = id();
            assertTrue(context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0).edit()
                    .putBoolean(AppModeManager.KEY_ARMED, true)
                    .putString("commitment_session_identity", identity)
                    .putLong("commitment_started_at", clock.wall + remaining - duration)
                    .putLong("commitment_ends_at", clock.wall + remaining)
                    .putLong("commitment_ends_elapsed", clock.elapsed + remaining)
                    .putInt("commitment_boot", clock.boot).putLong("commitment_duration", duration).commit());
            RuntimeSessionIdentity.changed();
            return identity;
        }
    }

    private void pause(String identity, long remaining, boolean rearm) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            assertTrue(pause().edit().putString("paid_pause_session_identity", identity)
                    .putLong("paid_pause_active_until", System.currentTimeMillis() + remaining)
                    .putBoolean("paid_pause_rearm", rearm).commit());
            RuntimeSessionIdentity.changed();
        }
    }
    private void pactDelivery(String identity) {
        new CommitmentExpiryReceiver().onReceive(context, identity == null
                ? new Intent("com.subhub.app.action.PACT_EXPIRED")
                : SessionExpiryAlarms.intent(context, SessionExpiryAlarms.Kind.PACT, identity));
    }
    private void pauseDelivery(String identity) {
        new PaidPauseExpiryReceiver().onReceive(context, identity == null
                ? new Intent("com.subhub.app.action.PAID_PAUSE_EXPIRED")
                : SessionExpiryAlarms.intent(context, SessionExpiryAlarms.Kind.PAUSE, identity));
    }
    private static void drain() throws Exception {
        Field worker = SessionExpiryAlarms.class.getDeclaredField("WORKER"); worker.setAccessible(true);
        ((ExecutorService) worker.get(null)).submit(() -> { }).get(15, TimeUnit.SECONDS);
    }
    private PendingIntent pending(SessionExpiryAlarms.Kind kind, String identity) {
        return PendingIntent.getBroadcast(context, kind == SessionExpiryAlarms.Kind.PACT ? 8317 : 8349,
                SessionExpiryAlarms.intent(context, kind, identity), PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
    }
    @Test public void packageUpdateRetiresExactFiniteSessionAndStaleAlarmCannotEndReplacement() throws Exception {
        stats.startSession();
        String statistics = stats.activeSessionIdentity();
        String pact = seedLegacyTimedSession(context, 3_600_000L, 3_500_000L);
        PendingIntent old = PendingIntent.getBroadcast(context, 8317,
                SessionExpiryAlarms.intent(context, SessionExpiryAlarms.Kind.PACT, pact), PendingIntent.FLAG_IMMUTABLE);
        assertNotNull(old);
        new com.subhub.app.appmode.BootReceiver().onReceive(context, new Intent(Intent.ACTION_MY_PACKAGE_REPLACED));
        drain();
        assertFalse(new AppModeManager(context).isArmed());
        assertFalse(main().contains("commitment_ends_at"));
        assertTrue(stats.activeSessionIdentity().isEmpty());
        assertEquals(1, stats.getSessionHistory().size());
        assertNull(pending(SessionExpiryAlarms.Kind.PACT, pact));
        assertTrue(new AppModeManager(context).startPermanentService());
        String current = stats.activeSessionIdentity();
        assertFalse(current.isEmpty());
        assertNotEquals(statistics, current);
        pactDelivery(pact);
        assertTrue(CommitmentManager.retireLegacyTimedSession(context));
        assertTrue(new AppModeManager(context).isArmed());
        assertEquals(current, stats.activeSessionIdentity());
        assertEquals(1, stats.getSessionHistory().size());
    }

    @Test public void upgradeKeepsPaidPauseIdentityAndDeadlineWithoutRearmingRetiredService() {
        seedLegacyTimedSession(context, 3_600_000L, 3_500_000L);
        String paused = id();
        pause(paused, 60_000L, true);
        long until = pause().getLong("paid_pause_active_until", 0);
        assertTrue(CommitmentManager.retireLegacyTimedSession(context));
        assertEquals(paused, pause().getString("paid_pause_session_identity", ""));
        assertEquals(until, pause().getLong("paid_pause_active_until", 0));
        assertTrue(CommitmentManager.suppressRetiredPauseRearm(context, paused, until));
        assertFalse(CommitmentManager.suppressRetiredPauseRearm(context, id(), until));
        new PaidPauseManager(context).finish();
        assertFalse(new AppModeManager(context).isArmed());
        assertFalse(pause().contains("paid_pause_session_identity"));
    }

    @Test public void expiredPauseObservesDeniedAndroidAdminOutsideRuntimeWithoutGrantingARearm() {
        main().edit().putBoolean(com.subhub.app.security.HardcoreModeManager.KEY_REQUESTED, true).commit();
        assertFalse("Fixture requires the unchanged ungranted admin state",
                new com.subhub.app.security.HardcoreModeManager(context).isAdminActive());
        serviceCalls.clear(); String pause = id(); pause(pause, -1000, true);
        pauseDelivery(pause);
        assertFalse(pause().contains("paid_pause_active_until"));
        assertFalse(new AppModeManager(context).isArmed()); assertEquals("", stats.activeSessionIdentity());
        assertTrue(serviceCalls.contains(Context.DEVICE_POLICY_SERVICE)); assertTrue(lockViolations.isEmpty());
    }
    @Test public void deferredHardcoreRearmRejectsOffCommittedWhileItWaitedForRuntime() throws Exception {
        main().edit().putBoolean(com.subhub.app.security.HardcoreModeManager.KEY_REQUESTED, true).commit();
        RuntimeSessionIdentity.ComponentObservation scope = RuntimeSessionIdentity.componentObservation(context);
        java.lang.reflect.Method rearm = com.subhub.app.appmode.SessionExpiryEffects.class.getDeclaredMethod(
                "rearmHardcore", Context.class, RuntimeSessionIdentity.ComponentObservation.class, boolean.class);
        rearm.setAccessible(true);
        java.util.concurrent.atomic.AtomicReference<Thread> thread = new java.util.concurrent.atomic.AtomicReference<>();
        ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread value = new Thread(r, "expiry-hc-observation"); thread.set(value); return value;
        });
        java.util.concurrent.Future<?> result;
        try {
            synchronized (RuntimeSessionIdentity.LOCK) {
                // Synthetic prior-enabled observation; the test never enables Android Device Admin.
                result = worker.submit(() -> {
                    try { return rearm.invoke(null, context, scope, true); }
                    catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
                });
                long deadline = android.os.SystemClock.elapsedRealtime() + 5000;
                while ((thread.get() == null || thread.get().getState() != Thread.State.BLOCKED)
                        && android.os.SystemClock.elapsedRealtime() < deadline) Thread.yield();
                assertNotNull(thread.get()); assertEquals(Thread.State.BLOCKED, thread.get().getState());
                java.util.concurrent.FutureTask<Boolean> off = new java.util.concurrent.FutureTask<>(() ->
                        com.subhub.app.security.SubFeaturePolicy.consentHardcore(context, false)
                                && main().edit().putBoolean(com.subhub.app.security.HardcoreModeManager.KEY_REQUESTED, false).commit());
                Thread offThread = new Thread(off, "expiry-policy-off"); offThread.start();
                assertTrue(off.get(5, TimeUnit.SECONDS)); offThread.join(5000); assertFalse(offThread.isAlive());
                // Actual policy off intentionally leaves Runtime's component fence unchanged.
                assertTrue(scope.isCurrent());
            }
            assertNull(result.get(10, TimeUnit.SECONDS));
            assertFalse(new AppModeManager(context).isArmed()); assertEquals("", stats.activeSessionIdentity());
            assertTrue(main().edit().putBoolean(com.subhub.app.security.HardcoreModeManager.KEY_REQUESTED, true).commit());
            RuntimeSessionIdentity.ComponentObservation unchanged = RuntimeSessionIdentity.componentObservation(context);
            assertNotNull(rearm.invoke(null, context, unchanged, true));
            assertTrue(new AppModeManager(context).isArmed()); assertFalse(stats.activeSessionIdentity().isEmpty());
        } finally { worker.shutdownNow(); assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS)); }
    }
}
