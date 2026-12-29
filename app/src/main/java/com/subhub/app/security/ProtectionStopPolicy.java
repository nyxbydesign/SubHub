package com.subhub.app.security;

import android.content.Context;

import com.subhub.app.penance.PaidPauseManager;

/** One stop boundary shared by Home, foreground capture, and notification actions. */
public final class ProtectionStopPolicy {
    public enum Decision { ALLOW, REQUIRE_CONTROLLER }

    private ProtectionStopPolicy() {}

    public static Decision decision(Context context) {
        return evaluate(ControllerPinManager.isDomModeActive(), new PaidPauseManager(context).isActive());
    }

    static Decision evaluate(boolean domMode, boolean paidPauseActive) {
        return domMode || paidPauseActive ? Decision.ALLOW : Decision.REQUIRE_CONTROLLER;
    }

    public static boolean allowsSubSessionEnd(Context context) {
        return DeviceRolePreferences.supportsSub(context) && !DeviceRolePreferences.isDomWorkspace(context)
                && !new HardcoreModeManager(context).isRequested();
    }

    /** Notification actions cannot present the controller-PIN UI. */
    public static boolean showNotificationStop(Context context) {
        return ControllerPinManager.isDomModeActive()
                && !new HardcoreModeManager(context).isEnabled();
    }
}
