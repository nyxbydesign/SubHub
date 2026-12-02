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

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** One included-app scope shared by every enabled runtime feature. */
public final class AppModeManager {
    public static final String KEY_ARMED = "app_mode_armed";
    public static final String KEY_INCLUDED_PACKAGES = "app_included_packages_v1";
    public static final String KEY_ALL_APPS = "app_include_all_v1";
    private static final String KEY_ALL_APPS_PACKAGES = "app_include_all_packages_v1";
    private static final String KEY_SCOPE_REVISION = "app_include_revision_v1";

    private final Context context;
    private final SharedPreferences preferences;

    public AppModeManager(Context context) {
        this.context = context.getApplicationContext();
        preferences = this.context.getSharedPreferences(
                SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
        migrateAppSelection();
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

    /** Effective runtime scope; All Apps never changes the saved checkbox selection. */
    public Set<String> getIncludedPackages() {
        migrateAppSelection();
        if (isAllApps()) return AppModePolicy.sanitizePackages(preferences.getStringSet(
                KEY_ALL_APPS_PACKAGES, getSelectedPackages()));
        return getSelectedPackages();
    }

    /** Observe the effective saved scope without applying the legacy selection migration. */
    public static Set<String> observedIncludedPackages(Context context) {
        SharedPreferences saved = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
        Set<String> selected;
        if (saved.contains(KEY_INCLUDED_PACKAGES))
            selected = saved.getStringSet(KEY_INCLUDED_PACKAGES, Collections.emptySet());
        else {
            Set<String> censor = saved.getStringSet("app_mode_selected_packages", Collections.emptySet());
            selected = LegacyAppSelection.merge(false, censor,
                    saved.getStringSet("app_timer_selected_packages", censor),
                    saved.getStringSet("subliminal_selected_packages", Collections.emptySet()), Collections.emptySet());
        }
        return AppModePolicy.sanitizePackages(saved.getBoolean(KEY_ALL_APPS, false)
                ? saved.getStringSet(KEY_ALL_APPS_PACKAGES, selected) : selected);
    }

    public Set<String> getSelectedPackages() {
        migrateAppSelection();
        return AppModePolicy.sanitizePackages(preferences.getStringSet(
                KEY_INCLUDED_PACKAGES, Collections.emptySet()));
    }

    /** Edit the retained selection without disabling a global override or changing allowances. */
    public void saveIncludedPackages(Set<String> packages) {
        synchronized (AppModeManager.class) {
            preferences.edit().putStringSet(KEY_INCLUDED_PACKAGES,
                    new LinkedHashSet<>(AppModePolicy.sanitizePackages(packages))).apply();
        }
    }

    public boolean isAllApps() {
        return preferences.getBoolean(KEY_ALL_APPS, false);
    }

    public long scopeRevision() {
        return preferences.getLong(KEY_SCOPE_REVISION, 0);
    }

    public void saveAllApps(Set<String> installedPackages) {
        synchronized (AppModeManager.class) {
            preferences.edit().putStringSet(KEY_ALL_APPS_PACKAGES,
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
            preferences.edit().putStringSet(KEY_ALL_APPS_PACKAGES,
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

    private void migrateAppSelection() {
        if (preferences.contains(KEY_INCLUDED_PACKAGES)) return;
        synchronized (AppModeManager.class) {
            if (preferences.contains(KEY_INCLUDED_PACKAGES)) return;
            Set<String> censor = preferences.getStringSet("app_mode_selected_packages", Set.of());
            Set<String> limits = preferences.getStringSet("app_timer_selected_packages", censor);
            Set<String> whispers =
                    preferences.getStringSet("subliminal_selected_packages", Set.of());
            boolean legacy =
                    preferences.contains(KEY_ARMED)
                            || preferences.contains("app_mode_kind")
                            || preferences.contains("app_mode_selected_packages")
                            || preferences.contains("app_timer_selected_packages")
                            || preferences.contains("subliminal_selected_packages");
            boolean all =
                    LegacyAppSelection.wasAllApps(
                            preferences.getString("app_mode_kind", "always"),
                            preferences.getBoolean("app_mode_kind_explicit_v2", false),
                            censor,
                            legacy);
            preferences
                    .edit()
                    .putStringSet(
                            KEY_INCLUDED_PACKAGES,
                            new LinkedHashSet<>(
                                    LegacyAppSelection.merge(
                                            false, censor, limits, whispers, Collections.emptySet())))
                    .putBoolean(KEY_ALL_APPS, all)
                    .remove("app_mode_kind")
                    .remove("app_mode_kind_explicit_v2")
                    .remove("app_mode_selected_packages")
                    .remove("app_timer_selected_packages")
                    .remove("subliminal_selected_packages")
                    .apply();
        }
    }

    /** Capture-method independent participation used by projection as well as Accessibility. */
    public boolean shouldCensorForeground(String foregroundPackage) {
        return !PointsFeaturePauses.paused(context, PointsFeaturePauses.CENSOR)
                && new FeatureModuleManager(context).isCensorEnabled() && participates(foregroundPackage);
    }

    private boolean participates(String foregroundPackage) {
        return AppModePolicy.shouldRecognize(
                isEffectivelyArmed(System.currentTimeMillis()),
                getIncludedPackages(),
                foregroundPackage,
                context.getPackageName(),
                inputMethodPackage());
    }

    public boolean shouldRecognize(String foregroundPackage) {
        // Lab reserves MediaProjection for video and runs only Accessibility censoring. It does
        // not replace the saved capture method, module switches or normal-session intent.
        if (CensorLabCensorSession.isActive()) {
            return AppModePolicy.shouldRecognize(true, getIncludedPackages(), foregroundPackage,
                    context.getPackageName(), inputMethodPackage());
        }
        if (PointsFeaturePauses.paused(context, PointsFeaturePauses.CENSOR)
                || !new FeatureModuleManager(context).isCensorEnabled()) return false;
        if (new SettingsRepository(context).loadCaptureMethod() != CaptureMethod.APP_MODE) {
            return false;
        }
        return participates(foregroundPackage);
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
        android.content.pm.ResolveInfo home = context.getPackageManager().resolveActivity(
                new android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME),
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
        String homePackage = home == null || home.activityInfo == null ? "" : home.activityInfo.packageName;
        boolean eligible = AppModePolicy.shouldLimit(isEffectivelyArmed(System.currentTimeMillis()),
                        getIncludedPackages(), foregroundPackage,
                context.getPackageName(), inputMethodPackage(), homePackage);
        return eligible ? Set.of(foregroundPackage.trim()) : Set.of();
    }

    public boolean limitsRuntimeEnabled() {
        return !PointsFeaturePauses.paused(context, PointsFeaturePauses.LIMITS)
                && new FeatureModuleManager(context).isLimitsEnabled();
    }

    /** Effects use the same included apps without requiring the Censor module. */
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
