package com.subhub.app.service;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.AppTimerManager;
import com.subhub.app.appmode.AppTimerRuntimePolicy;
import com.subhub.app.diagnostics.CensorLabCensorSession;
import com.subhub.app.remote.ExtraTimeNotifications;
import com.subhub.app.remote.RemoteActivityRecorder;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.stats.StatsRepository;

import java.util.Set;

/** Foreground usage and Limits enforcement for a device Accessibility connection. */
final class AccessibilityAppLimits {
    private static final String TAG = "ScreenshotA11y";

    private final AccessibilityService host;
    private final StatsRepository stats;
    private final Runnable suspendEffects;
    private final boolean reportRemoteActivity;
    private AppTimerManager timers;
    private final ForegroundUsageSession usageSession = new ForegroundUsageSession();
    private final ForegroundLimitHandoff usageLimitHandoff = new ForegroundLimitHandoff();
    private final ForegroundLimitHandoff foregroundLimitHandoff = new ForegroundLimitHandoff();
    private String usageForegroundPackage = "";
    private String lastBlockedPackage = "";
    private long lastBlockedAtMillis;

    AccessibilityAppLimits(AccessibilityService host, StatsRepository stats,
            Runnable suspendEffects, boolean reportRemoteActivity) {
        this.host = host;
        this.stats = stats;
        this.suspendEffects = suspendEffects;
        this.reportRemoteActivity = reportRemoteActivity;
        timers = new AppTimerManager(host);
    }

    void resetUsage() {
        usageSession.reset();
        usageForegroundPackage = "";
    }

    void foregroundChanged(String packageName) {
        foregroundLimitHandoff.observed(packageName);
    }

    boolean effectsAllowed() {
        return foregroundLimitHandoff.effectsAllowed();
    }

    boolean usageActive(long nowMillis) {
        return appTimerRuntimeActive(nowMillis) && timers.loadSettings().anyEnabled();
    }

    void resetInactive() {
        resetUsage();
        clearLimitState();
    }

    private void clearLimitState() {
        usageLimitHandoff.budgetReached(false);
        foregroundLimitHandoff.budgetReached(false);
        lastBlockedPackage = "";
        lastBlockedAtMillis = 0L;
    }

    void account(long nowMillis) {
        usageForegroundPackage = "";
        if (!usageActive(nowMillis)) {
            usageSession.reset();
            return;
        }
        AppModeManager mode = new AppModeManager(host);
        String observed;
        try {
            observed = resolveUsageForegroundPackage(mode.inputMethodPackage());
        } catch (RuntimeException unavailable) {
            // A failed observation cannot extend a previously visible app's lifetime.
            usageSession.reset();
            throw unavailable;
        }
        usageForegroundPackage = observed;
        // Missing/locked windows are unknown, not proof that a requested Home completed.
        if (!observed.isEmpty()) usageLimitHandoff.observed(observed);
        Set<String> selected = mode.timerScopeForForeground(observed);
        if (observed.isEmpty() || !selected.contains(observed)
                || !usageLimitHandoff.accountingAllowed()) {
            usageSession.reset();
            return;
        }
        long elapsed = usageSession.observe(observed, SystemClock.elapsedRealtime());
        if (elapsed > 0L) timers.recordUsage(observed, elapsed, selected, nowMillis);
    }

    String resolveUsageForegroundPackage(String inputMethodPackage) {
        PowerManager power = host.getSystemService(PowerManager.class);
        KeyguardManager keyguard = host.getSystemService(KeyguardManager.class);
        boolean interactive = power != null && power.isInteractive();
        boolean locked = keyguard == null || keyguard.isKeyguardLocked();
        return ForegroundUsageWindowReader.read(interactive && !locked ? host.getWindows() : null,
                inputMethodPackage, interactive, locked);
    }

    /** Returns true while a confirmed app's spent budget suspends participation. */
    boolean enforce(String foregroundPackage, long nowMillis) {
        if (!usageActive(nowMillis)) {
            clearLimitState();
            return false;
        }
        if (usageForegroundPackage.isEmpty()) {
            if (!usageLimitHandoff.accountingAllowed()) return true;
            foregroundLimitHandoff.budgetReached(false);
            return false;
        }
        AppModeManager mode = new AppModeManager(host);
        String blockedPackage = usageForegroundPackage;
        Set<String> selected = mode.timerScopeForForeground(blockedPackage);
        AppTimerManager.LimitStatus status = timers.limitStatus(
                blockedPackage, selected, nowMillis);
        usageLimitHandoff.budgetReached(status != AppTimerManager.LimitStatus.NONE);
        if (status == AppTimerManager.LimitStatus.NONE
                || (usageLimitHandoff.accountingAllowed() && !usageSession.qualified(blockedPackage))) {
            foregroundLimitHandoff.budgetReached(false);
            return false;
        }

        foregroundLimitHandoff.budgetReached(blockedPackage.equals(foregroundPackage));
        if (!usageLimitHandoff.accountingAllowed()) return true;
        suspendEffects.run();
        boolean repeated = blockedPackage.equals(lastBlockedPackage)
                && nowMillis - lastBlockedAtMillis < 3_000L;
        lastBlockedPackage = blockedPackage;
        lastBlockedAtMillis = nowMillis;
        int message = status == AppTimerManager.LimitStatus.PER_APP
                ? com.subhub.app.R.string.app_timer_blocked_app
                : com.subhub.app.R.string.app_timer_blocked_total;
        if (!repeated) {
            Toast.makeText(host, message, Toast.LENGTH_LONG).show();
            ExtraTimeNotifications.reached(host, blockedPackage);
            stats.recordLimitIntervention();
        }
        if (reportRemoteActivity) RemoteActivityRecorder.limit(blockedPackage,
                status == AppTimerManager.LimitStatus.PER_APP,
                status == AppTimerManager.LimitStatus.PER_APP ? timers.allowanceMinutes(blockedPackage) : timers.loadSettings().totalMinutes,
                selected, nowMillis);
        Log.i(TAG, "Daily app limit enforced for " + blockedPackage + " (" + status + ")");
        if (host.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
            // A Home request is not an observed app exit; stale roots must not create another entry.
            foregroundLimitHandoff.homeRequested();
            usageLimitHandoff.homeRequested();
            usageSession.reset();
        }
        return true;
    }

    private boolean appTimerRuntimeActive(long nowMillis) {
        if (CensorLabCensorSession.isActive()) return false;
        boolean armed = new AppModeManager(host).isEffectivelyArmed(nowMillis);
        boolean limitsEnabled = new AppModeManager(host).limitsRuntimeEnabled();
        return AppTimerRuntimePolicy.shouldRun(armed, limitsEnabled);
    }
}
