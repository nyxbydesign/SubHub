package com.subhub.app.fullaccess;

import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class LaunchBlockEligibilityTest {
    @Test public void ordinaryTargetsDoNotRequireALauncherOrAppCategory() {
        assertTrue(LaunchBlocks.ordinaryLaunchTarget(true, false));
        assertFalse(LaunchBlocks.ordinaryLaunchTarget(true, true));
        assertFalse(LaunchBlocks.ordinaryLaunchTarget(false, false));
    }

    @Test public void protectsActualAccessAndRecoveryComponentsNotOrdinaryPermissionRequests() {
        for (String permission : new String[] {
                "android.permission.BIND_ACCESSIBILITY_SERVICE",
                "android.permission.BIND_DEVICE_ADMIN",
                "android.permission.BIND_INPUT_METHOD",
                "android.permission.BIND_CREDENTIAL_PROVIDER_SERVICE",
                "android.permission.BIND_AUTOFILL_SERVICE",
                "android.permission.BIND_VPN_SERVICE",
                "android.permission.BIND_INCALL_SERVICE"
        }) assertTrue(permission, LaunchBlocks.protectedComponentPermission(permission));
        for (String permission : new String[] {
                "android.permission.CALL_PHONE", "android.permission.READ_PHONE_STATE",
                "android.permission.SEND_SMS", "android.permission.BODY_SENSORS",
                "android.permission.health.READ_HEART_RATE", "android.permission.RECORD_AUDIO",
                "android.permission.INTERNET", null
        }) assertFalse(permission, LaunchBlocks.protectedComponentPermission(permission));
    }

    @Test public void corePackagesAreExactNotPublisherPrefixes() {
        assertTrue(LaunchBlocks.protectedPackage("com.subhub.app", "com.subhub.app"));
        assertTrue(LaunchBlocks.protectedPackage("com.google.android.gms", "com.subhub.app"));
        assertTrue(LaunchBlocks.protectedPackage("com.android.vending", "com.subhub.app"));
        assertFalse(LaunchBlocks.protectedPackage("com.google.android.youtube", "com.subhub.app"));
        assertFalse(LaunchBlocks.protectedPackage("com.android.example.launchable", "com.subhub.app"));
    }
}
