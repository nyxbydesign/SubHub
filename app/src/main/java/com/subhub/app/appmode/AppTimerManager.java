package com.subhub.app.appmode;

import android.content.Context;
import android.content.SharedPreferences;

import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.StatsRepository;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Daily, opt-in usage budgets for apps explicitly selected in App Mode. */
public final class AppTimerManager {
    public static final String KEY_PER_APP_ENABLED = "app_timer_per_app_enabled";
    public static final String KEY_PER_APP_MINUTES = "app_timer_per_app_minutes";
    public static final String KEY_TOTAL_ENABLED = "app_timer_total_enabled";
    public static final String KEY_TOTAL_MINUTES = "app_timer_total_minutes";

    private static final String USAGE_PREFERENCES = "subhub_app_timer_usage";
    private static final String KEY_DAY = "day";
    private static final String KEY_TOTAL_USED = "total_used_ms";
    private static final String PACKAGE_PREFIX = "package_used_ms:";
    private static final String COMBINED_OVERAGE_PREFIX = "package_combined_overage_ms:";
    private static final String ALLOWANCE_PREFIX = "app_timer_allowance_minutes:";
    private static final int DEFAULT_PER_APP_MINUTES = 30;
    private static final int DEFAULT_TOTAL_MINUTES = 120;
    private static final int MAX_DAILY_MINUTES = 24 * 60;

    public enum LimitStatus { NONE, PER_APP, COMBINED }

    public static final class Settings {
        public final boolean perAppEnabled;
        public final int perAppMinutes;
        public final boolean totalEnabled;
        public final int totalMinutes;

        private Settings(boolean perAppEnabled, int perAppMinutes,
                boolean totalEnabled, int totalMinutes) {
            this.perAppEnabled = perAppEnabled;
            this.perAppMinutes = perAppMinutes;
            this.totalEnabled = totalEnabled;
            this.totalMinutes = totalMinutes;
        }

        public boolean anyEnabled() {
            return perAppEnabled || totalEnabled;
        }
    }

    public static final class UsageSnapshot {
        public final long appUsedMillis;
        public final long totalUsedMillis;
        public final long combinedOverageMillis;

        private UsageSnapshot(long appUsedMillis, long totalUsedMillis) {
            this(appUsedMillis, totalUsedMillis, 0);
        }

        private UsageSnapshot(long appUsedMillis, long totalUsedMillis, long combinedOverageMillis) {
            this.appUsedMillis = Math.max(0L, appUsedMillis);
            this.totalUsedMillis = Math.max(0L, totalUsedMillis);
            this.combinedOverageMillis = Math.min(this.appUsedMillis, Math.max(0L, combinedOverageMillis));
        }

        /** Actual measured owner data. Unavailable storage must throw, never supply fabricated zero. */
        public static UsageSnapshot measured(long appUsedMillis, long totalUsedMillis) {
            if (appUsedMillis < 0 || totalUsedMillis < 0 || appUsedMillis > totalUsedMillis)
                throw new IllegalArgumentException("Invalid measured usage");
            return new UsageSnapshot(appUsedMillis, totalUsedMillis);
        }
    }

    /**
     * Explicit internal usage provider. It owns daily rollover, retained usage and session counters
     * in the same internal namespace. It must never call device singleton stores, remote extra-time
     * credit, remote notifications or financial effects. A write returns only after its source
     * delta/accounting was acknowledged; failure or uncertain writes throw and fence that provider.
     * Runtime writers additionally hold the exact owner's effect permit through this call. Editor
     * readers have no write capability. Any asynchronous history work has an owned drain receipt.
     */
    public interface OwnerUsage {
        UsageSnapshot snapshot(String packageName, long nowMillis);
        /** Includes the empty-string aggregate and every requested nonempty package, even at zero. */
        Map<String, UsageSnapshot> snapshots(Set<String> packages, long nowMillis);
        void recordUsage(String packageName, long elapsedMillis, long nowMillis);
        void checkpointHistory(long nowMillis);
    }
    public static final class UsageUnavailableException extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        private UsageUnavailableException() { super("Internal usage data is not connected to this configuration editor"); }
    }

    /** Compact description data for the enabled apps' individual daily allowances. */
    public static final class AllowanceSummary {
        public final int appCount;
        public final int minimumMinutes;
        public final int maximumMinutes;

        private AllowanceSummary(int appCount, int minimumMinutes, int maximumMinutes) {
            this.appCount = Math.max(0, appCount);
            this.minimumMinutes = Math.max(0, minimumMinutes);
            this.maximumMinutes = Math.max(0, maximumMinutes);
        }

        public boolean isEmpty() { return appCount == 0; }
        public boolean isUniform() {
            return appCount > 0 && minimumMinutes == maximumMinutes;
        }
    }

    private final SharedPreferences settingsPreferences;
    private final SharedPreferences usagePreferences;
    private final StatsRepository stats;
    private final Context context;
    private final com.subhub.app.stats.DailyAppUsageStore suppliedHistory;
    private final OwnerUsage ownerUsage;
    private final boolean configurationOnly;

    public AppTimerManager(Context context) {
        this(context,null);
    }
    AppTimerManager(Context context,com.subhub.app.stats.DailyAppUsageStore history) {
        Context application = context.getApplicationContext();
        if (com.subhub.app.configuration.FeatureEditorSession.internal(application))
            throw new SecurityException("Internal Limits requires its explicit owner usage provider");
        this.context = application;
        ownerUsage = null;
        configurationOnly = false;
        suppliedHistory=history;
        settingsPreferences = application.getSharedPreferences(
                SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
        usagePreferences = application.getSharedPreferences(
                USAGE_PREFERENCES, Context.MODE_PRIVATE);
        // StatsRepository construction itself queues live daily-history work.
        stats = new StatsRepository(application);
    }

    /** No Context, device statistics constructor, global history, policy lookup or peer credit. */
    public static AppTimerManager forOwner(SharedPreferences configuration, OwnerUsage usage) {
        return new AppTimerManager(configuration, java.util.Objects.requireNonNull(usage), false);
    }
    /** Editable rule values only; every measurement/runtime/history operation explicitly refuses. */
    public static AppTimerManager forConfiguration(SharedPreferences configuration) {
        return new AppTimerManager(configuration, null, true);
    }
    private AppTimerManager(SharedPreferences configuration, OwnerUsage usage, boolean configurationOnly) {
        settingsPreferences = java.util.Objects.requireNonNull(configuration);
        ownerUsage = usage; this.configurationOnly = configurationOnly;
        context = null; usagePreferences = null; stats = null; suppliedHistory = null;
    }

    public Settings loadSettings() {
        if (ownerUsage == null && !configurationOnly && !com.subhub.app.security.SubFeaturePolicy.allowed(context, "limits"))
            return new Settings(false, DEFAULT_PER_APP_MINUTES, false, DEFAULT_TOTAL_MINUTES);
        return new Settings(
                settingsPreferences.getBoolean(KEY_PER_APP_ENABLED, false),
                sanitizeMinutes(settingsPreferences.getInt(
                        KEY_PER_APP_MINUTES, DEFAULT_PER_APP_MINUTES)),
                settingsPreferences.getBoolean(KEY_TOTAL_ENABLED, false),
                sanitizeMinutes(settingsPreferences.getInt(
                        KEY_TOTAL_MINUTES, DEFAULT_TOTAL_MINUTES)));
    }

    /** Disable an individual budget without requiring valid drafts in the other editor. */
    public void disableBudget(boolean perApp) {
        settingsPreferences.edit().putBoolean(perApp ? KEY_PER_APP_ENABLED : KEY_TOTAL_ENABLED, false).apply();
    }

    public void saveSettings(boolean perAppEnabled, int perAppMinutes,
            boolean totalEnabled, int totalMinutes) {
        settingsPreferences.edit()
                .putBoolean(KEY_PER_APP_ENABLED, perAppEnabled)
                .putInt(KEY_PER_APP_MINUTES, sanitizeMinutes(perAppMinutes))
                .putBoolean(KEY_TOTAL_ENABLED, totalEnabled)
                .putInt(KEY_TOTAL_MINUTES, sanitizeMinutes(totalMinutes))
                .apply();
    }

    public int allowanceMinutes(String packageName) {
        return allowanceMinutes(packageName, loadSettings());
    }

    /** Resolve an override against the same settings sample used by a budget list. */
    public int allowanceMinutes(String packageName, Settings settings) {
        return sanitizeMinutes(settingsPreferences.getInt(
                ALLOWANCE_PREFIX + safePackage(packageName),
                settings.perAppMinutes));
    }

    public Map<String, Integer> loadAllowances(Set<String> packages) {
        Map<String, Integer> result = new LinkedHashMap<>();
        if (packages == null) return result;
        for (String packageName : packages) {
            if (packageName != null && !packageName.trim().isEmpty()) {
                result.put(packageName, allowanceMinutes(packageName));
            }
        }
        return result;
    }

    public AllowanceSummary summarizeAllowances(Set<String> packages) {
        Map<String, Integer> allowances = loadAllowances(packages);
        if (allowances.isEmpty()) return new AllowanceSummary(0, 0, 0);
        int minimum = Integer.MAX_VALUE;
        int maximum = 0;
        for (int minutes : allowances.values()) {
            minimum = Math.min(minimum, minutes);
            maximum = Math.max(maximum, minutes);
        }
        return new AllowanceSummary(allowances.size(), minimum, maximum);
    }

    public void saveAllowances(Set<String> selectedPackages, Map<String, Integer> allowances) {
        SharedPreferences.Editor editor = settingsPreferences.edit();
        for (String key : settingsPreferences.getAll().keySet()) {
            if (key.startsWith(ALLOWANCE_PREFIX)) editor.remove(key);
        }
        if (selectedPackages != null) {
            for (String packageName : selectedPackages) {
                if (packageName == null || packageName.trim().isEmpty()) continue;
                Integer minutes = allowances == null ? null : allowances.get(packageName);
                editor.putInt(ALLOWANCE_PREFIX + safePackage(packageName),
                        sanitizeMinutes(minutes == null ? DEFAULT_PER_APP_MINUTES : minutes));
            }
        }
        editor.apply();
    }

    /** Editing visible apps must not erase a retained allowance for an excluded app. */
    public void updateAllowances(Map<String, Integer> allowances) {
        SharedPreferences.Editor editor = settingsPreferences.edit();
        for (Map.Entry<String, Integer> entry : allowances.entrySet()) {
            String name = safePackage(entry.getKey());
            if (!name.isEmpty() && entry.getValue() != null)
                editor.putInt(ALLOWANCE_PREFIX + name, sanitizeMinutes(entry.getValue()));
        }
        editor.apply();
    }

    public synchronized void recordUsage(String packageName, long elapsedMillis,
            Set<String> selectedPackages, long nowMillis) {
        requireUsage();
        Settings settings = loadSettings();
        if (!settings.anyEnabled() || elapsedMillis <= 0L
                || !isSelected(packageName, selectedPackages)) return;
        if (ownerUsage != null) {
            ownerUsage.recordUsage(packageName, elapsedMillis, nowMillis);
            return;
        }
        synchronized (usagePreferences) {
            ensureCurrentDay(nowMillis);
            String packageKey = packageKey(packageName);
            long appUsed = safeAdd(usagePreferences.getLong(packageKey, 0L), elapsedMillis);
            long totalBefore = usagePreferences.getLong(KEY_TOTAL_USED, 0L);
            long totalUsed = safeAdd(totalBefore, elapsedMillis);
            SharedPreferences.Editor usage = usagePreferences.edit()
                    .putLong(packageKey, appUsed)
                    .putLong(KEY_TOTAL_USED, totalUsed);
            if (settings.totalEnabled) {
                // Charge a straddling sample to the shared budget first, then to this app's overage.
                long sharedRemaining = Math.max(0L, minutesToMillis(settings.totalMinutes) - totalBefore);
                long overage = elapsedMillis - Math.min(elapsedMillis, sharedRemaining);
                if (overage > 0) {
                    String key = combinedOverageKey(packageName, settings.totalMinutes);
                    usage.putLong(key, safeAdd(usagePreferences.getLong(key, 0L), overage));
                }
            }
            usage.apply();
            queueHistory(packageName,appUsed);
            queueHistory("",totalUsed);
        }
        stats.recordLimitedAppUsage(elapsedMillis);
        com.subhub.app.remote.RemoteDeviceData.changed(context);
    }

    public synchronized UsageSnapshot snapshot(String packageName, long nowMillis) {
        return snapshot(packageName, nowMillis, loadSettings());
    }

    private UsageSnapshot snapshot(String packageName, long nowMillis, Settings settings) {
        requireUsage();
        if (ownerUsage != null) return measured(ownerUsage.snapshot(packageName == null ? "" : packageName, nowMillis));
        synchronized (usagePreferences) {
            ensureCurrentDay(nowMillis);
            return deviceUsageSnapshot(packageName, usagePreferences.getLong(KEY_TOTAL_USED, 0L), settings);
        }
    }

    /** One day check and one consistent aggregate for a visible list of app budgets. */
    public synchronized Map<String, UsageSnapshot> snapshots(Set<String> packages, long nowMillis) {
        return snapshots(packages, nowMillis, loadSettings());
    }

    public synchronized Map<String, UsageSnapshot> snapshots(Set<String> packages, long nowMillis, Settings settings) {
        requireUsage();
        if (ownerUsage != null) {
            java.util.LinkedHashSet<String> expected = new java.util.LinkedHashSet<>();
            expected.add("");
            if (packages != null) for (String name : packages) if (name != null && !name.isEmpty()) expected.add(name);
            java.util.Set<String> requested = new java.util.LinkedHashSet<>(expected); requested.remove("");
            Map<String, UsageSnapshot> loaded = java.util.Objects.requireNonNull(
                    ownerUsage.snapshots(java.util.Collections.unmodifiableSet(requested), nowMillis));
            if (!loaded.keySet().equals(expected)) throw new IllegalStateException("Incomplete owner usage snapshot");
            Map<String, UsageSnapshot> result = new LinkedHashMap<>();
            for (String name : expected) result.put(name, measured(loaded.get(name)));
            long total = result.get("").totalUsedMillis;
            for (UsageSnapshot row : result.values()) if (row.totalUsedMillis != total)
                throw new IllegalStateException("Inconsistent owner usage snapshot");
            return java.util.Collections.unmodifiableMap(result);
        }
        synchronized (usagePreferences) {
            ensureCurrentDay(nowMillis);
            long total = usagePreferences.getLong(KEY_TOTAL_USED, 0L);
            Map<String, UsageSnapshot> result = new LinkedHashMap<>();
            result.put("", new UsageSnapshot(0L, total));
            if (packages != null)
                for (String name : packages) {
                    if (name != null && !name.isEmpty())
                        result.put(name, deviceUsageSnapshot(name, total, settings));
                }
            return java.util.Collections.unmodifiableMap(result);
        }
    }

    private UsageSnapshot deviceUsageSnapshot(String packageName, long total, Settings settings) {
        long overage = settings.totalEnabled
                ? usagePreferences.getLong(combinedOverageKey(packageName, settings.totalMinutes), 0L) : 0L;
        return new UsageSnapshot(usagePreferences.getLong(packageKey(packageName), 0L), total, overage);
    }

    public synchronized LimitStatus limitStatus(String packageName,
            Set<String> selectedPackages, long nowMillis) {
        requireUsage();
        if (!isSelected(packageName, selectedPackages)) return LimitStatus.NONE;
        Settings settings = loadSettings();
        if (!settings.anyEnabled()) return LimitStatus.NONE;
        UsageSnapshot usage = snapshot(packageName, nowMillis, settings);
        ExtraTimeAllowance extra = ownerUsage != null ? ExtraTimeAllowance.NONE
                : com.subhub.app.remote.ExtraTimeRequests.allowance(context, packageName, nowMillis);
        return evaluateLimit(settings, usage, settings.perAppEnabled ? allowanceMinutes(packageName, settings) : 0, extra);
    }

    /** Project one already sampled budget for an included app. */
    public LimitStatus projectedLimit(Settings settings, UsageSnapshot usage,
            int individualMinutes, ExtraTimeAllowance extra) {
        requireUsage();
        return evaluateLimit(settings, usage, individualMinutes, extra);
    }

    private static LimitStatus evaluateLimit(Settings settings, UsageSnapshot usage,
            int individualMinutes, ExtraTimeAllowance extra) {
        if (settings.perAppEnabled
                && usage.appUsedMillis >= extra.individualBudget(minutesToMillis(individualMinutes))) {
            return LimitStatus.PER_APP;
        }
        if (settings.totalEnabled
                && usage.totalUsedMillis >= minutesToMillis(settings.totalMinutes)
                && !extra.forUsage(usage, minutesToMillis(settings.totalMinutes))
                        .permitsSharedException(usage.appUsedMillis)) {
            return LimitStatus.COMBINED;
        }
        return LimitStatus.NONE;
    }

    public static int sanitizeMinutes(int minutes) {
        return Math.max(1, Math.min(MAX_DAILY_MINUTES, minutes));
    }

    public static long minutesToMillis(int minutes) {
        return sanitizeMinutes(minutes) * 60_000L;
    }

    /** Keeps device tests isolated without exposing a reset control in the product UI. */
    synchronized void clearUsageForTesting() {
        requireUsage();
        if (ownerUsage != null) throw new UnsupportedOperationException("Owner usage cleanup belongs to its test fixture");
        synchronized (usagePreferences) { usagePreferences.edit().clear().commit(); }
    }

    private void ensureCurrentDay(long nowMillis) {
        String today = dayKey(nowMillis);
        String previous=usagePreferences.getString(KEY_DAY, "");
        if(today.equals(previous)) {
            if(!usagePreferences.contains("history_epoch"))usagePreferences.edit()
                    .putString("history_epoch",java.util.UUID.randomUUID().toString())
                    .putString("history_zone","").commit();
            return;
        }
        if(!previous.isEmpty()) {
            String epoch=usagePreferences.getString("history_epoch","");
            if(epoch.isEmpty()) {
                epoch=java.util.UUID.randomUUID().toString();
                if(!usagePreferences.edit().putString("history_epoch",epoch).putString("history_zone","").commit())return;
            }
            java.util.List<com.subhub.app.stats.DailyAppUsageStore.Entry> rows=new java.util.ArrayList<>();
            String zone=usagePreferences.getString("history_zone",java.time.ZoneId.systemDefault().getId());
            for(Map.Entry<String,?> item:usagePreferences.getAll().entrySet()) {
                String name=item.getKey();if(!(item.getValue() instanceof Long))continue;
                if(name.startsWith(PACKAGE_PREFIX) || name.equals(KEY_TOTAL_USED))rows.add(new com.subhub.app.stats.DailyAppUsageStore.Entry(
                        epoch,previous,zone,name.equals(KEY_TOTAL_USED)?"":name.substring(PACKAGE_PREFIX.length()),Math.max(0,(Long)item.getValue())));
            }
            history().checkpoint(rows);
        }
        usagePreferences.edit().clear().putString(KEY_DAY,today).putString("history_epoch",java.util.UUID.randomUUID().toString())
                .putString("history_zone",java.time.ZoneId.systemDefault().getId()).commit();
    }

    private void queueHistory(String packageName,long millis) {
        history().queue(new com.subhub.app.stats.DailyAppUsageStore.Entry(
                usagePreferences.getString("history_epoch",""),usagePreferences.getString(KEY_DAY,""),
                usagePreferences.getString("history_zone",java.time.ZoneId.systemDefault().getId()),packageName,millis));
    }

    /** Reconciles a durable current-day source after process restart, without waiting for more usage. */
    public synchronized void checkpointHistory(long nowMillis) {
        requireUsage();
        if (ownerUsage != null) { ownerUsage.checkpointHistory(nowMillis); return; }
        java.util.List<com.subhub.app.stats.DailyAppUsageStore.Entry> rows=new java.util.ArrayList<>();
        synchronized (usagePreferences) {
            ensureCurrentDay(nowMillis);
            String epoch=usagePreferences.getString("history_epoch",""),day=usagePreferences.getString(KEY_DAY,""),zone=usagePreferences.getString("history_zone","");
            for(Map.Entry<String,?> item:usagePreferences.getAll().entrySet()) {
                String name=item.getKey();if(!(item.getValue() instanceof Long))continue;
                if(name.startsWith(PACKAGE_PREFIX) || name.equals(KEY_TOTAL_USED))rows.add(new com.subhub.app.stats.DailyAppUsageStore.Entry(
                        epoch,day,zone,name.equals(KEY_TOTAL_USED)?"":name.substring(PACKAGE_PREFIX.length()),Math.max(0,(Long)item.getValue())));
            }
        }
        history().checkpoint(rows);
    }

    private com.subhub.app.stats.DailyAppUsageStore history() {
        requireUsage();
        if (ownerUsage != null) throw new IllegalStateException("Owner usage never enters device history");
        return suppliedHistory==null?com.subhub.app.stats.DailyAppUsageStore.get(context):suppliedHistory;
    }

    private static boolean isSelected(String packageName, Set<String> selectedPackages) {
        return packageName != null && !packageName.isEmpty()
                && selectedPackages != null && selectedPackages.contains(packageName);
    }

    private static String packageKey(String packageName) {
        return PACKAGE_PREFIX + (packageName == null ? "" : packageName);
    }

    private static String combinedOverageKey(String packageName, int combinedMinutes) {
        return COMBINED_OVERAGE_PREFIX + combinedMinutes + ":" + packageName;
    }

    private static String safePackage(String packageName) {
        return packageName == null ? "" : packageName.trim();
    }

    private static UsageSnapshot measured(UsageSnapshot value) {
        java.util.Objects.requireNonNull(value, "Unavailable owner usage");
        return UsageSnapshot.measured(value.appUsedMillis, value.totalUsedMillis);
    }

    private void requireUsage() { if (configurationOnly) throw new UsageUnavailableException(); }

    private static String dayKey(long nowMillis) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(nowMillis));
    }

    private static long safeAdd(long left, long right) {
        if (right > 0L && left > Long.MAX_VALUE - right) return Long.MAX_VALUE;
        return Math.max(0L, left + right);
    }
}
