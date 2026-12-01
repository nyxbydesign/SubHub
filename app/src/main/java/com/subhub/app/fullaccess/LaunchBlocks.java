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
    private static final Set<String> ESSENTIAL_PERMISSIONS = Set.of(Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE, Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS,
            Manifest.permission.BIND_ACCESSIBILITY_SERVICE,
            Manifest.permission.BIND_DEVICE_ADMIN, Manifest.permission.BIND_INPUT_METHOD,
            "android.permission.BIND_AUTOFILL_SERVICE", "android.permission.BIND_CREDENTIAL_PROVIDER_SERVICE",
            "android.permission.BIND_VPN_SERVICE", "android.permission.BIND_VOICE_INTERACTION",
            "android.permission.BIND_INCALL_SERVICE", "android.permission.BIND_TELECOM_CONNECTION_SERVICE",
            "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
            "android.permission.BODY_SENSORS", "android.permission.BODY_SENSORS_BACKGROUND");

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
        if (owner == null || !eligible(context, app) || !current.getAsBoolean()) return "unavailable";
        var grant = new LaunchBlockLedger.Grant(identity, generation, epoch);
        if (FullAccessGrant.launchBlockNeedsRenewal(context, grant)) return "renew_required";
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

    /** Ordinary launcher apps in any category; system, access and recovery components stay available. */
    private static boolean eligible(Context context, String app) {
        if (app == null || app.isEmpty() || app.indexOf(',') >= 0
                || !FullAccessAppsSource.validPackages(app) || app.equals(context.getPackageName())
                || app.startsWith("com.android.") || app.startsWith("com.google.android.")) return false;
        PackageManager manager = context.getPackageManager();
        try {
            var info = manager.getPackageInfo(app, PackageManager.GET_PERMISSIONS | PackageManager.GET_SERVICES
                    | PackageManager.GET_RECEIVERS);
            var application = info.applicationInfo;
            if (application == null || !ordinaryLaunchTarget(application.enabled,
                    FullAccessAppsSource.isSystemApp(application.flags), manager.getLaunchIntentForPackage(app) != null))
                return false;
            TelecomManager telecom = context.getSystemService(TelecomManager.class);
            if ((telecom != null && app.equals(telecom.getDefaultDialerPackage()))
                    || app.equals(Telephony.Sms.getDefaultSmsPackage(context))
                    || handles(manager, app, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
                    || handles(manager, app, new Intent(Intent.ACTION_DIAL))
                    || handles(manager, app, new Intent(Intent.ACTION_CALL))
                    || handles(manager, app, new Intent(Settings.ACTION_SETTINGS))
                    || handles(manager, app, new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    || handles(manager, app, new Intent(Settings.ACTION_SECURITY_SETTINGS))) return false;
            if (info.requestedPermissions != null) {
                for (String permission : info.requestedPermissions)
                    if (protectedPermission(permission)) return false;
            }
            if (info.services != null) {
                for (var service : info.services)
                    if (protectedPermission(service.permission)) return false;
            }
            if (info.receivers != null) {
                for (var receiver : info.receivers)
                    if (protectedPermission(receiver.permission)) return false;
            }
            return true;
        } catch (PackageManager.NameNotFoundException | RuntimeException unavailable) {
            return false;
        }
    }

    static boolean ordinaryLaunchTarget(boolean enabled, boolean system, boolean launchable) {
        return enabled && !system && launchable;
    }

    static boolean protectedPermission(String permission) {
        return permission != null && (ESSENTIAL_PERMISSIONS.contains(permission)
                || permission.startsWith("android.permission.health."));
    }

    private static boolean handles(PackageManager manager, String app, Intent intent) {
        return !manager.queryIntentActivities(intent.setPackage(app), 0).isEmpty();
    }
}
