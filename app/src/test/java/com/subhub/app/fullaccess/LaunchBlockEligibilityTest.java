package com.subhub.app.fullaccess;

import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class LaunchBlockEligibilityTest {
    @Test public void ordinaryLauncherTargetsAreNotFilteredByAppCategory() {
        assertTrue(LaunchBlocks.ordinaryLaunchTarget(true, false, true));
        assertFalse(LaunchBlocks.ordinaryLaunchTarget(true, true, true));
        assertFalse(LaunchBlocks.ordinaryLaunchTarget(true, false, false));
        assertFalse(LaunchBlocks.ordinaryLaunchTarget(false, false, true));
    }

    @Test public void dedicatedAccessRecoveryAndHealthPermissionsStayProtected() {
        for (String permission : new String[] {
                "android.permission.CALL_PHONE",
                "android.permission.SEND_SMS",
                "android.permission.BIND_ACCESSIBILITY_SERVICE",
                "android.permission.BIND_DEVICE_ADMIN",
                "android.permission.BIND_INPUT_METHOD",
                "android.permission.BIND_CREDENTIAL_PROVIDER_SERVICE",
                "android.permission.BIND_AUTOFILL_SERVICE",
                "android.permission.BIND_VPN_SERVICE",
                "android.permission.health.READ_HEART_RATE"
        }) assertTrue(permission, LaunchBlocks.protectedPermission(permission));
        assertFalse(LaunchBlocks.protectedPermission("android.permission.RECORD_AUDIO"));
        assertFalse(LaunchBlocks.protectedPermission("android.permission.INTERNET"));
        assertFalse(LaunchBlocks.protectedPermission(null));
    }
}
