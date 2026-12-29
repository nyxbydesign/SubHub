package com.subhub.app.fullaccess;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.provider.Telephony;
import android.telecom.TelecomManager;

import java.util.Set;
import java.util.function.BooleanSupplier;

/** Source-side launch restriction. Never modifies installed packages or the app limit budget. */
public final class LaunchBlocks {
    private static final LaunchBlockLedger RULES = new LaunchBlockLedger();
    public static final String CAPABILITY = "launchBlockV1";
    private static final Set<String> CORE_PACKAGES = Set.of("android", "com.android.vending",
            "com.google.android.gms", "com.google.android.gsf");
    private static final Set<String> ESSENTIAL_COMPONENT_PERMISSIONS = Set.of(
            Manifest.permission.BIND_ACCESSIBILITY_SERVICE, Manifest.permission.BIND_DEVICE_ADMIN,
            Manifest.permission.BIND_INPUT_METHOD, "android.permission.BIND_AUTOFILL_SERVICE",
            "android.permission.BIND_CREDENTIAL_PROVIDER_SERVICE", "android.permission.BIND_VPN_SERVICE",
            "android.permission.BIND_VOICE_INTERACTION", "android.permission.BIND_INCALL_SERVICE",
            "android.permission.BIND_TELECOM_CONNECTION_SERVICE",
            "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE");

    private LaunchBlocks() { }

    public static void attach(Object owner) { RULES.attach(owner); }

    public static void detach(Object owner) { RULES.detach(owner); }

    static void clear() { RULES.clear(); }

    /** Called synchronously by the pairing lifecycle before asynchronous share cleanup. */
    public static void retirePair(String identity, String generation) { RULES.retirePair(identity, generation); }

    public static boolean hasRules(Object owner) { return RULES.hasRules(owner); }

    public static String state(Context context, String identity, String generation,
            long epoch, String app, Boolean requested, BooleanSupplier current) {
        Object owner = RULES.owner();
        if (!current.getAsBoolean()) return "unavailable";
        if (!eligible(context, app)) return "ineligible";
        var grant = new LaunchBlockLedger.Grant(identity, generation, epoch);
        if (FullAccessGrant.launchBlockNeedsRenewal(context, grant)) return "renew_required";
        if (owner == null) return "runtime_inactive";
        String[] result = { "unavailable" };
        FullAccessGrant.withLaunchBlockGrant(context, grant, () -> {
            if (RULES.owner() != owner) return false;
            if (requested != null && !RULES.set(owner, grant, app, requested)) return false;
            result[0] = grant.equals(RULES.rule(owner, app)) ? "blocked" : "unblocked";
            return true;
        });
        return result[0];
    }

    public static boolean enforce(Context context, Object owner, String app, BooleanSupplier requestHome) {
        var grant = RULES.rule(owner, app);
        if (grant == null || !eligible(context, app)) return false;
        return FullAccessGrant.withLaunchBlockGrant(context, grant, () ->
                grant.equals(RULES.rule(owner, app)) && requestHome.getAsBoolean());
    }

    /** Ordinary apps opened from any entry point; system, access and recovery components stay available. */
    static boolean eligible(Context context, String app) {
        if (app == null || app.isEmpty() || app.indexOf(',') >= 0
                || !FullAccessAppsSource.validPackages(app) || protectedPackage(app, context.getPackageName()))
            return false;
        PackageManager manager = context.getPackageManager();
        try {
            var info = manager.getPackageInfo(app, PackageManager.GET_SERVICES | PackageManager.GET_RECEIVERS);
            var application = info.applicationInfo;
            if (application == null || !ordinaryLaunchTarget(application.enabled,
                    (application.flags & (android.content.pm.ApplicationInfo.FLAG_SYSTEM
                            | android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0))
                return false;
            TelecomManager telecom = context.getSystemService(TelecomManager.class);
            if ((telecom != null && app.equals(telecom.getDefaultDialerPackage()))
                    || (manager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
                            && app.equals(Telephony.Sms.getDefaultSmsPackage(context)))
                    || handles(manager, app, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
                    || handles(manager, app, new Intent(Settings.ACTION_SETTINGS))
                    || handles(manager, app, new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    || handles(manager, app, new Intent(Settings.ACTION_SECURITY_SETTINGS))) return false;
            // Requesting phone, messaging, or sensor permissions does not make an app a
            // provider of those services. Only actual roles and protected components count.
            if (info.services != null) {
                for (var service : info.services)
                    if (protectedComponentPermission(service.permission)) return false;
            }
            if (info.receivers != null) {
                for (var receiver : info.receivers)
                    if (protectedComponentPermission(receiver.permission)) return false;
            }
            return true;
        } catch (PackageManager.NameNotFoundException | RuntimeException unavailable) {
            return false;
        }
    }

    static boolean ordinaryLaunchTarget(boolean enabled, boolean system) {
        return enabled && !system;
    }

    static boolean protectedPackage(String pkg, String ownPackage) {
        return pkg.equals(ownPackage) || CORE_PACKAGES.contains(pkg);
    }

    static boolean protectedComponentPermission(String permission) {
        return permission != null && ESSENTIAL_COMPONENT_PERMISSIONS.contains(permission);
    }

    private static boolean handles(PackageManager manager, String app, Intent intent) {
        return !manager.queryIntentActivities(intent.setPackage(app), 0).isEmpty();
    }
}
