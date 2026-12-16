package com.subhub.app.appmode;

import android.content.SharedPreferences;
import java.util.Map;
import java.util.Set;

/** Reads independent feature scopes, with a read-through upgrade for older settings. */
public final class AppFeatureScopes {
    public static final String CENSOR_PACKAGES = "censor_app_packages_v1";
    public static final String CENSOR_ALL_APPS = "censor_all_apps_v1";
    public static final String TIME_LIMIT_PACKAGES = "time_limit_app_packages_v1";
    public static final String TIME_LIMIT_ALL_APPS = "time_limit_all_apps_v1";
    public static final String CATALOG_PACKAGES = "feature_app_catalog_v1";
    public static final String LEGACY_CATALOG_PACKAGES = "app_include_all_packages_v1";
    public static final String LEGACY_PACKAGES = "app_included_packages_v1";
    public static final String LEGACY_ALL_APPS = "app_include_all_v1";
    public static final String PRE_SHARED_CENSOR = "app_mode_selected_packages";
    public static final String PRE_SHARED_LIMITS = "app_timer_selected_packages";
    public static final String PRE_SHARED_KIND = "app_mode_kind";
    public static final String PRE_SHARED_EXPLICIT_KIND = "app_mode_kind_explicit_v2";
    public static final String PRE_SHARED_WHISPERS = "subliminal_selected_packages";

    public record Scope(boolean all, Set<String> selected) {
        public Scope {
            selected = AppModePolicy.sanitizePackages(selected);
        }
    }

    private AppFeatureScopes() { }

    public static Scope censor(SharedPreferences saved) {
        return read(saved, CENSOR_PACKAGES, CENSOR_ALL_APPS);
    }

    public static Scope timeLimits(SharedPreferences saved) {
        return read(saved, TIME_LIMIT_PACKAGES, TIME_LIMIT_ALL_APPS);
    }

    public static Scope internalCensor(Map<String, Object> apps) {
        return readInternal(apps, CENSOR_PACKAGES, CENSOR_ALL_APPS);
    }

    public static Scope internalTimeLimits(Map<String, Object> apps) {
        return readInternal(apps, TIME_LIMIT_PACKAGES, TIME_LIMIT_ALL_APPS);
    }

    public static Set<String> internalTimeLimitPackages(Map<String, Object> apps) {
        Scope scope = internalTimeLimits(apps);
        if (!scope.all) return scope.selected;
        if (apps.containsKey(CATALOG_PACKAGES)) return AppModePolicy.sanitizePackages(internalPackages(apps, CATALOG_PACKAGES));
        if (apps.containsKey(LEGACY_CATALOG_PACKAGES)) return AppModePolicy.sanitizePackages(internalPackages(apps, LEGACY_CATALOG_PACKAGES));
        return scope.selected;
    }

    private static Scope readInternal(Map<String, Object> apps, String packages, String all) {
        if (apps.containsKey(packages) || apps.containsKey(all)) {
            return new Scope(Boolean.TRUE.equals(apps.get(all)), internalPackages(apps, packages));
        }
        return new Scope(Boolean.TRUE.equals(apps.get(LEGACY_ALL_APPS)), internalPackages(apps, LEGACY_PACKAGES));
    }

    @SuppressWarnings("unchecked")
    private static Set<String> internalPackages(Map<String, Object> apps, String key) {
        return (Set<String>) apps.getOrDefault(key, Set.of());
    }

    public static Set<String> effective(SharedPreferences saved, Scope scope) {
        return scope.all ? AppModePolicy.sanitizePackages(catalog(saved, scope.selected))
                : scope.selected;
    }

    public static boolean includesCensor(SharedPreferences saved, String packageName) {
        return includes(saved, CENSOR_PACKAGES, CENSOR_ALL_APPS, packageName);
    }

    public static boolean includesTimeLimits(SharedPreferences saved, String packageName) {
        return includes(saved, TIME_LIMIT_PACKAGES, TIME_LIMIT_ALL_APPS, packageName);
    }

    private static boolean includes(SharedPreferences saved, String packages, String all, String packageName) {
        String candidate = packageName == null ? "" : packageName.trim();
        if (candidate.isEmpty()) return false;
        if (!saved.contains(packages) && !saved.contains(all)) {
            if (saved.contains(LEGACY_PACKAGES) || saved.contains(LEGACY_ALL_APPS))
                return includesStored(saved, LEGACY_PACKAGES, LEGACY_ALL_APPS, candidate);
            return effective(saved, legacy(saved, CENSOR_PACKAGES.equals(packages))).contains(candidate);
        }
        return includesStored(saved, packages, all, candidate);
    }

    private static boolean includesStored(SharedPreferences saved, String packages, String all, String candidate) {
        Set<String> selected = strings(saved, packages, Set.of());
        return (flag(saved, all) ? catalog(saved, selected) : selected).contains(candidate);
    }

    private static Scope read(SharedPreferences saved, String packages, String all) {
        if (saved.contains(packages) || saved.contains(all)) {
            return new Scope(flag(saved, all), strings(saved, packages, Set.of()));
        }
        return legacy(saved, CENSOR_PACKAGES.equals(packages));
    }

    private static Scope legacy(SharedPreferences saved, boolean forCensor) {
        if (saved.contains(LEGACY_PACKAGES) || saved.contains(LEGACY_ALL_APPS)) {
            return new Scope(flag(saved, LEGACY_ALL_APPS), strings(saved, LEGACY_PACKAGES, Set.of()));
        }
        Set<String> censor = strings(saved, PRE_SHARED_CENSOR, Set.of());
        boolean priorAppMode = hasPreSharedScope(saved);
        boolean censorAll = !priorAppMode || LegacyAppSelection.wasAllApps(legacyKind(saved),
                flag(saved, PRE_SHARED_EXPLICIT_KIND), censor, true);
        if (forCensor) return new Scope(censorAll, censor);
        if (saved.contains(PRE_SHARED_LIMITS)) return new Scope(false, strings(saved, PRE_SHARED_LIMITS, Set.of()));
        return new Scope(priorAppMode && censorAll, censor);
    }

    static boolean hasPreSharedScope(SharedPreferences saved) {
        return saved.contains(PRE_SHARED_KIND) || saved.contains(PRE_SHARED_CENSOR)
                || saved.contains(PRE_SHARED_LIMITS) || saved.contains(PRE_SHARED_WHISPERS);
    }

    static String legacyKind(SharedPreferences saved) {
        try { return saved.getString(PRE_SHARED_KIND, "always"); }
        catch (ClassCastException malformed) { return "selected"; }
    }

    static Set<String> strings(SharedPreferences saved, String key, Set<String> fallback) {
        try { return saved.getStringSet(key, fallback); }
        catch (ClassCastException malformed) { return Set.of(); }
    }

    static boolean flag(SharedPreferences saved, String key) {
        try { return saved.getBoolean(key, false); }
        catch (ClassCastException malformed) { return false; }
    }

    private static Set<String> catalog(SharedPreferences saved, Set<String> fallback) {
        if (saved.contains(CATALOG_PACKAGES)) return strings(saved, CATALOG_PACKAGES, fallback);
        return strings(saved, LEGACY_CATALOG_PACKAGES, fallback);
    }
}
