package com.subhub.app.appmode;

import android.accessibilityservice.AccessibilityServiceInfo;

import android.content.Context;
import com.subhub.app.points.PointsFeaturePauses;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

import com.subhub.app.runtime.AppRuntimeGateway;
import com.subhub.app.settings.CaptureMethod;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.StatsRepository;
import com.subhub.app.diagnostics.CensorLabCensorSession;

import java.util.LinkedHashSet;
import java.util.Set;

/** Active contract lifetime and the independent Censor and Time Limits app scopes. */
public final class AppModeManager {
    public static final String KEY_ARMED = "app_mode_armed";
    public static final String KEY_INCLUDED_PACKAGES = AppFeatureScopes.LEGACY_PACKAGES;
    public static final String KEY_ALL_APPS = AppFeatureScopes.LEGACY_ALL_APPS;
    public static final String KEY_CENSOR_PACKAGES = AppFeatureScopes.CENSOR_PACKAGES;
    public static final String KEY_CENSOR_ALL_APPS = AppFeatureScopes.CENSOR_ALL_APPS;
    public static final String KEY_TIME_LIMIT_PACKAGES = AppFeatureScopes.TIME_LIMIT_PACKAGES;
    public static final String KEY_TIME_LIMIT_ALL_APPS = AppFeatureScopes.TIME_LIMIT_ALL_APPS;
    private static final String KEY_ALL_APPS_PACKAGES = AppFeatureScopes.CATALOG_PACKAGES;
    private static final String KEY_LEGACY_ALL_APPS_PACKAGES = AppFeatureScopes.LEGACY_CATALOG_PACKAGES;
    private static final String KEY_SCOPE_REVISION = "app_include_revision_v1";

    private final Context context;
    private final SharedPreferences preferences;

    public AppModeManager(Context context) {
        this.context = context.getApplicationContext();
        preferences = this.context.getSharedPreferences(
                SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    public boolean isArmed() {
        return preferences.getBoolean(KEY_ARMED, false);
    }

    /** User-selected permanent Start shares the usual App Mode admission. */
    public boolean startPermanentService() {
        boolean armed = changeArmed(true, true);
        if (armed) com.subhub.app.penance.HardcoreAutoPayManager.schedule(context);
        return armed;
    }

    public void setArmed(boolean armed) { changeArmed(armed, false); }

    private boolean changeArmed(boolean armed, boolean explicitStart) {
        AppRuntimeGateway.DeviceMutationPermit permit = AppRuntimeGateway.admitDeviceMutation(
                context, armed ? AppRuntimeGateway.Mutation.ARM : AppRuntimeGateway.Mutation.DISARM);
        try {
            synchronized (RuntimeSessionIdentity.LOCK) {
                if (armed && !com.subhub.app.remote.RemoteSessionNative.beforeLocalStart(context)) return false;
                boolean wasArmed = isArmed();
                SharedPreferences.Editor edit = preferences.edit().putBoolean(KEY_ARMED, armed);
                if (!armed) com.subhub.app.remote.RemoteSessionNative.appendLocalEnd(context, edit);
                if (!edit.commit()) return false;
                RuntimeSessionIdentity.changed();
                if (!armed) com.subhub.app.remote.RemoteSessionNative.reconcile(context);
                syncProtectionSession(wasArmed, armed);
                if (explicitStart && !wasArmed)
                    com.subhub.app.commitment.PermanentServiceClock.recordStart(context, "",
                            com.subhub.app.remote.RemoteSessionNative.statistics(context).activeSessionIdentity());
                return true;
            }
        } finally { permit.close(); }
    }

    /** Persistent ownership evidence for a managed physical start, never executable authority. */
    public static final String KEY_MANAGED_DEVICE_SESSION = "managed_device_session_v1";

    /**
     * Retain this exact handle before managed start. Old public setters remain unchanged. The
     * installed gateway supplies executable admission; a copied Identity cannot mint that permit.
     */
    public static ManagedArm prepareManaged(Context source, com.subhub.app.runtime.RuntimeLease.Identity owner) {
        if (owner == null || owner.target.kind != com.subhub.app.runtime.RuntimeTarget.Kind.DEVICE)
            throw new SecurityException("Managed arm requires DEVICE evidence");
        return new ManagedArm(source.getApplicationContext(), owner);
    }
    public static final class ManagedArm {
        private final Context context;
        private final com.subhub.app.runtime.RuntimeLease.Identity fullOwner;
        private final String owner;
        private final SharedPreferences main, statistics;
        private StatsRepository repository;
        private String statisticsIdentity;
        private StatsRepository.SessionStamp statisticsStamp;
        private boolean attempted, acknowledged, finished;
        private ManagedArm(Context context, com.subhub.app.runtime.RuntimeLease.Identity owner) {
            this.context = context; this.fullOwner = owner; this.owner = owner.session;
            main = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
            statistics = context.getSharedPreferences(StatsRepository.PREFS_NAME, Context.MODE_PRIVATE);
        }
        /** Worker + admitted STARTUP only in the backend; no OS posts or alarm side effects. */
        public synchronized void start() {
            requireManagedWorker(context);
            if (attempted || finished) throw new IllegalStateException("Managed arm already attempted");
            try (AppRuntimeGateway.DeviceMutationPermit permit = AppRuntimeGateway.admitManagedDeviceMutation(context, fullOwner, AppRuntimeGateway.Mutation.ARM, AppRuntimeGateway.ManagedDevicePhase.STARTUP)) {
                java.util.Objects.requireNonNull(permit);
                synchronized (RuntimeSessionIdentity.LOCK) {
                    if (!com.subhub.app.remote.RemoteSessionNative.beforeLocalStart(context))
                        throw new SecurityException("Existing remote session requires reconciliation");
                    if (RuntimeSessionIdentity.observe(context, com.subhub.app.remote.RemoteSessionClock.local()).active
                            || !main.getString(KEY_MANAGED_DEVICE_SESSION, "").isEmpty()
                            || !main.getString("commitment_session_identity", "").isEmpty()
                            || main.getLong("commitment_ends_at", 0) != 0
                            || main.getBoolean("media_projection_session_desired", false)
                            || !statistics.getString("active_session_identity", "").isEmpty()
                            || statistics.getLong("active_session_start_ms", 0) != 0)
                        throw new SecurityException("Existing physical session must not be overwritten");
                    attempted = true;
                    if (!main.edit().putString(KEY_MANAGED_DEVICE_SESSION, owner).putBoolean(KEY_ARMED, true).commit())
                        throw new IllegalStateException("Physical arm was not acknowledged");
                    RuntimeSessionIdentity.changed();
                    repository = com.subhub.app.remote.RemoteSessionNative.statistics(context);
                    repository.startSession();
                    statisticsIdentity = repository.activeSessionIdentity();
                    if (!SessionExpiryAlarms.validIdentity(statisticsIdentity)
                            || !statistics.edit().commit())
                        throw new IllegalStateException("Physical statistics start was not acknowledged");
                    statisticsStamp = repository.observedSessionStamp();
                    if (statisticsStamp == null || !statisticsStamp.isDeviceSession() || !statisticsStamp.isCurrent())
                        throw new IllegalStateException("Physical statistics source was not established");
                    acknowledged = true;
                }
            }
        }
        /** Captured exact instance; callers must still obtain runtime admission before using it. */
        public synchronized StatsRepository acknowledgedStatisticsRepository() {
            if (!startAcknowledged() || repository == null) throw new SecurityException("Statistics startup not acknowledged");
            return repository;
        }
        public synchronized StatsRepository.SessionStamp statisticsStamp() {
            if (!startAcknowledged()) throw new SecurityException("Statistics start not acknowledged");
            return statisticsStamp;
        }
        public synchronized String statisticsIdentity() {
            if (!startAcknowledged()) throw new SecurityException("Statistics start not acknowledged");
            return statisticsIdentity;
        }
        /**
         * Exact owned cleanup, after capture/pact retirement. Never clears an unrelated statistics
         * identity. An uncertain write remains a failed receipt until explicit recovery.
         */
        public synchronized void finish() {
            requireManagedWorker(context);
            if (finished) return;
            try (AppRuntimeGateway.DeviceMutationPermit permit = AppRuntimeGateway.admitManagedDeviceMutation(context, fullOwner, AppRuntimeGateway.Mutation.DISARM, AppRuntimeGateway.ManagedDevicePhase.CLEANUP)) {
                java.util.Objects.requireNonNull(permit);
                synchronized (RuntimeSessionIdentity.LOCK) {
                    if (!attempted) { finished = true; return; }
                    if (!owner.equals(main.getString(KEY_MANAGED_DEVICE_SESSION, "")))
                        throw new SecurityException("Managed physical ownership changed before cleanup");
                    String active = statistics.getString("active_session_identity", "");
                    if (!active.isEmpty() && !active.equals(statisticsIdentity))
                        throw new SecurityException("Different or uncertain physical statistics session");
                    SharedPreferences.Editor edit = main.edit().putBoolean(KEY_ARMED, false);
                    if (!edit.commit())
                        throw new IllegalStateException("Physical disarm was not acknowledged");
                    RuntimeSessionIdentity.changed();
                    if (!active.isEmpty()) {
                        if (repository == null) throw new IllegalStateException("Missing exact statistics owner");
                        repository.endSession();
                    }
                    if (!statistics.getString("active_session_identity", "").isEmpty()
                            || statistics.getLong("active_session_start_ms", 0) != 0
                            || !statistics.edit().commit())
                        throw new IllegalStateException("Physical statistics end was not acknowledged");
                    if (!main.edit().remove(KEY_MANAGED_DEVICE_SESSION).commit())
                        throw new IllegalStateException("Physical owner retirement was not acknowledged");
                    acknowledged = false; finished = true;
                }
            }
        }
        public synchronized boolean startAcknowledged() { return acknowledged && !finished; }
        public synchronized boolean finishAcknowledged() { return finished; }
    }
    private static void requireManagedWorker(Context context) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            throw new IllegalStateException("Managed physical writes require the owner worker");
        if (AppRuntimeGateway.current(context) == null)
            throw new SecurityException("Managed physical writes require the installed gateway");
    }

    public Set<String> getCensorSelectedPackages() { return AppFeatureScopes.censor(preferences).selected(); }

    public Set<String> getCensorPackages() {
        return AppFeatureScopes.effective(preferences, AppFeatureScopes.censor(preferences));
    }

    public boolean isCensorAllApps() { return AppFeatureScopes.censor(preferences).all(); }

    public boolean isCensorPackage(String packageName) {
        return AppFeatureScopes.includesCensor(preferences, packageName);
    }

    public Set<String> getTimeLimitSelectedPackages() { return AppFeatureScopes.timeLimits(preferences).selected(); }

    public Set<String> getTimeLimitPackages() { return observedTimeLimitPackages(context); }

    public static Set<String> observedTimeLimitPackages(Context context) {
        SharedPreferences saved = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
        return AppFeatureScopes.effective(saved, AppFeatureScopes.timeLimits(saved));
    }

    public boolean isTimeLimitsAllApps() { return AppFeatureScopes.timeLimits(preferences).all(); }

    public boolean isTimeLimitPackage(String packageName) {
        return AppFeatureScopes.includesTimeLimits(preferences, packageName);
    }

    public void saveCensorSelectedPackages(Set<String> packages) {
        synchronized (AppModeManager.class) {
            saveFeatureScope(KEY_CENSOR_PACKAGES, KEY_CENSOR_ALL_APPS, packages, isCensorAllApps());
        }
    }

    public void setCensorAllAppsEnabled(boolean all) {
        synchronized (AppModeManager.class) {
            saveFeatureScope(KEY_CENSOR_PACKAGES, KEY_CENSOR_ALL_APPS, getCensorSelectedPackages(), all);
        }
    }

    public void saveTimeLimitSelectedPackages(Set<String> packages) {
        synchronized (AppModeManager.class) {
            saveFeatureScope(KEY_TIME_LIMIT_PACKAGES, KEY_TIME_LIMIT_ALL_APPS, packages, isTimeLimitsAllApps());
        }
    }

    public void setTimeLimitsAllAppsEnabled(boolean all) {
        synchronized (AppModeManager.class) {
            saveFeatureScope(KEY_TIME_LIMIT_PACKAGES, KEY_TIME_LIMIT_ALL_APPS, getTimeLimitSelectedPackages(), all);
        }
    }

    private void saveFeatureScope(String packagesKey, String allKey, Set<String> packages, boolean all) {
        preferences.edit().putStringSet(packagesKey, new LinkedHashSet<>(AppModePolicy.sanitizePackages(packages)))
                .putBoolean(allKey, all)
                .putLong(KEY_SCOPE_REVISION, scopeRevision() + 1).apply();
    }

    public boolean needsAppCatalog() { return isCensorAllApps() || isTimeLimitsAllApps(); }

    /** Package identities of All Apps selections are refreshed only off the capture thread. */
    public void refreshAppCatalog(long expectedRevision, Set<String> installedPackages) {
        synchronized (AppModeManager.class) {
            if (!needsAppCatalog() || expectedRevision != scopeRevision()) return;
            Set<String> sanitized = AppModePolicy.sanitizePackages(installedPackages);
            if (!sanitized.equals(preferences.getAll().get(KEY_ALL_APPS_PACKAGES))) {
                preferences.edit().putStringSet(KEY_ALL_APPS_PACKAGES, new LinkedHashSet<>(sanitized)).apply();
            }
        }
    }

    /** Shared app selection retained for historical records and the legacy wire/settings boundary. */
    @Deprecated
    public Set<String> getIncludedPackages() {
        return observedIncludedPackages(context);
    }

    /** Observe the effective saved scope without applying the legacy selection migration. */
    public static Set<String> observedIncludedPackages(Context context) {
        SharedPreferences saved = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
        Set<String> selected;
        if (saved.contains(KEY_INCLUDED_PACKAGES))
            selected = AppFeatureScopes.strings(saved, KEY_INCLUDED_PACKAGES, Set.of());
        else {
            Set<String> censor = AppFeatureScopes.strings(saved, AppFeatureScopes.PRE_SHARED_CENSOR, Set.of());
            selected = LegacyAppSelection.merge(false, censor,
                    AppFeatureScopes.strings(saved, AppFeatureScopes.PRE_SHARED_LIMITS, censor),
                    AppFeatureScopes.strings(saved, AppFeatureScopes.PRE_SHARED_WHISPERS, Set.of()), Set.of());
        }
        return AppModePolicy.sanitizePackages(legacyAllApps(saved)
                ? AppFeatureScopes.strings(saved, KEY_LEGACY_ALL_APPS_PACKAGES, selected) : selected);
    }

    @Deprecated
    public Set<String> getSelectedPackages() {
        if (preferences.contains(KEY_INCLUDED_PACKAGES))
            return AppModePolicy.sanitizePackages(preferences.getStringSet(KEY_INCLUDED_PACKAGES, Set.of()));
        return LegacyAppSelection.merge(false, preferences.getStringSet(AppFeatureScopes.PRE_SHARED_CENSOR, Set.of()),
                preferences.getStringSet(AppFeatureScopes.PRE_SHARED_LIMITS, Set.of()),
                preferences.getStringSet(AppFeatureScopes.PRE_SHARED_WHISPERS, Set.of()), Set.of());
    }

    /** Edit the retained selection without disabling a global override or changing allowances. */
    public void saveIncludedPackages(Set<String> packages) {
        synchronized (AppModeManager.class) {
            preferences.edit().putStringSet(KEY_INCLUDED_PACKAGES,
                    new LinkedHashSet<>(AppModePolicy.sanitizePackages(packages))).apply();
        }
    }

    public boolean isAllApps() {
        return legacyAllApps(preferences);
    }

    private static boolean legacyAllApps(SharedPreferences saved) {
        if (saved.contains(KEY_ALL_APPS) || saved.contains(KEY_INCLUDED_PACKAGES)) {
            return AppFeatureScopes.flag(saved, KEY_ALL_APPS);
        }
        return LegacyAppSelection.wasAllApps(AppFeatureScopes.legacyKind(saved),
                AppFeatureScopes.flag(saved, AppFeatureScopes.PRE_SHARED_EXPLICIT_KIND),
                AppFeatureScopes.strings(saved, AppFeatureScopes.PRE_SHARED_CENSOR, Set.of()),
                AppFeatureScopes.hasPreSharedScope(saved));
    }

    public long scopeRevision() {
        return preferences.getLong(KEY_SCOPE_REVISION, 0);
    }

    public void saveAllApps(Set<String> installedPackages) {
        synchronized (AppModeManager.class) {
            preferences.edit().putStringSet(KEY_LEGACY_ALL_APPS_PACKAGES,
                    new LinkedHashSet<>(AppModePolicy.sanitizePackages(installedPackages)))
                    .putBoolean(KEY_ALL_APPS, true)
                    .putLong(KEY_SCOPE_REVISION, scopeRevision() + 1).apply();
        }
    }

    public void setAllAppsEnabled(boolean enabled) {
        synchronized (AppModeManager.class) {
            preferences.edit().putBoolean(KEY_ALL_APPS, enabled)
                    .putLong(KEY_SCOPE_REVISION, scopeRevision() + 1).apply();
        }
    }

    /** An All Apps refresh cannot replace a later user selection. */
    public boolean refreshAllApps(long expectedRevision, Set<String> installedPackages) {
        synchronized (AppModeManager.class) {
            if (!isAllApps() || expectedRevision != scopeRevision()) return false;
            preferences.edit().putStringSet(KEY_LEGACY_ALL_APPS_PACKAGES,
                    new LinkedHashSet<>(AppModePolicy.sanitizePackages(installedPackages))).apply();
            return true;
        }
    }

    public void save(boolean armed, Set<String> packages) {
        AppRuntimeGateway.DeviceMutationPermit permit = AppRuntimeGateway.admitDeviceMutation(
                context, armed ? AppRuntimeGateway.Mutation.SAVE_ARMED : AppRuntimeGateway.Mutation.SAVE_DISARMED);
        try {
            synchronized (RuntimeSessionIdentity.LOCK) {
                if (armed && !com.subhub.app.remote.RemoteSessionNative.beforeLocalStart(context)) return;
                boolean wasArmed = isArmed();
                synchronized (AppModeManager.class) {
                    SharedPreferences.Editor edit = preferences.edit()
                            .putBoolean(KEY_ARMED, armed)
                            .putStringSet(KEY_INCLUDED_PACKAGES,
                                    new LinkedHashSet<>(AppModePolicy.sanitizePackages(packages)))
                            .putBoolean(KEY_ALL_APPS, false)
                            .putLong(KEY_SCOPE_REVISION, scopeRevision() + 1);
                    if (!armed) com.subhub.app.remote.RemoteSessionNative.appendLocalEnd(context, edit);
                    edit.commit();
                }
                RuntimeSessionIdentity.changed();
                if (!armed) com.subhub.app.remote.RemoteSessionNative.reconcile(context);
                syncProtectionSession(wasArmed, armed);
            }
        } finally { permit.close(); }
    }

    /** Capture-method independent participation used by projection as well as Accessibility. */
    public boolean shouldCensorForeground(String foregroundPackage) {
        return !PointsFeaturePauses.paused(context, PointsFeaturePauses.CENSOR)
                && new FeatureModuleManager(context).isCensorEnabled()
                && isCensorPackage(foregroundPackage) && participates(foregroundPackage);
    }

    private boolean participates(String foregroundPackage) {
        return AppModePolicy.participates(
                isEffectivelyArmed(System.currentTimeMillis()),
                foregroundPackage,
                context.getPackageName(),
                inputMethodPackage());
    }

    public boolean shouldRecognize(String foregroundPackage) {
        // Lab reserves MediaProjection for video and runs only Accessibility censoring. It does
        // not replace the saved capture method, module switches or normal-session intent.
        if (CensorLabCensorSession.isActive()) {
            return isCensorPackage(foregroundPackage) && AppModePolicy.participates(true, foregroundPackage,
                    context.getPackageName(), inputMethodPackage());
        }
        if (PointsFeaturePauses.paused(context, PointsFeaturePauses.CENSOR)
                || !new FeatureModuleManager(context).isCensorEnabled()) return false;
        if (new SettingsRepository(context).loadCaptureMethod() != CaptureMethod.APP_MODE) {
            return false;
        }
        return isCensorPackage(foregroundPackage) && participates(foregroundPackage);
    }

    public boolean shouldShowSubliminal(String foregroundPackage) {
        if (CensorLabCensorSession.isActive()) return false;
        if (PointsFeaturePauses.paused(context, PointsFeaturePauses.WHISPERS)
                || !new FeatureModuleManager(context).isSubliminalEnabled()) return false;
        return participates(foregroundPackage);
    }

    /** Effective one-app scope for usage accounting, without enumerating installed apps. */
    public Set<String> timerScopeForForeground(String foregroundPackage) {
        if (CensorLabCensorSession.isActive()) return Set.of();
        if (!limitsRuntimeEnabled()) return Set.of();
        boolean eligible = AppModePolicy.shouldLimit(isEffectivelyArmed(System.currentTimeMillis()),
                        isTimeLimitPackage(foregroundPackage), foregroundPackage,
                context.getPackageName(), inputMethodPackage(), homePackage());
        return eligible ? Set.of(foregroundPackage.trim()) : Set.of();
    }

    public boolean isActivityApp(String foregroundPackage) {
        return AppModePolicy.isAppVisit(foregroundPackage, context.getPackageName(), inputMethodPackage(), homePackage());
    }

    private String homePackage() {
        android.content.pm.ResolveInfo home = context.getPackageManager().resolveActivity(
                new android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME),
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
        return home == null || home.activityInfo == null ? "" : home.activityInfo.packageName;
    }

    public boolean limitsRuntimeEnabled() {
        return !PointsFeaturePauses.paused(context, PointsFeaturePauses.LIMITS)
                && new FeatureModuleManager(context).isLimitsEnabled();
    }

    /** Popup participation follows the active contract regardless of Censor app scope. */
    public boolean shouldShowPopups(String foregroundPackage) {
        if (CensorLabCensorSession.isActive()) return false;
        if (PointsFeaturePauses.paused(context, PointsFeaturePauses.POPUPS)
                || !com.subhub.app.popup.PopupStormSettings.load(context).isEnabled()) return false;
        return participates(foregroundPackage);
    }

    public boolean isEffectivelyArmed(long nowMillis) {
        return isArmed() && !com.subhub.app.appmode.SessionPauses.paused(context);
    }

    public boolean isAccessibilityEnabled() {
        AccessibilityManager accessibility = context.getSystemService(AccessibilityManager.class);
        if (accessibility == null) return false;
        for (AccessibilityServiceInfo service : accessibility
                .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            if (service.getResolveInfo() != null
                    && context.getPackageName().equals(
                    service.getResolveInfo().serviceInfo.packageName)) return true;
        }
        return false;
    }

    /**
     * App Mode already persists its exact armed/disarmed state across process and device restarts.
     */
    public void applyBootPolicy() {
        // Intentionally preserve KEY_ARMED. Android permissions remain independently revocable.
    }

    public String inputMethodPackage() {
        String setting = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        if (setting == null) return "";
        int separator = setting.indexOf('/');
        return separator < 0 ? setting : setting.substring(0, separator);
    }

    /** One statistics session follows the explicit armed lifetime, not foreground app changes. */
    private void syncProtectionSession(boolean wasArmed, boolean armed) {
        if (wasArmed == armed) return;
        StatsRepository stats = com.subhub.app.remote.RemoteSessionNative.statistics(context);
        if (armed) stats.startSession();
        else stats.endSession();
    }
}
