package com.subhub.app.service;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;

import com.subhub.app.detection.DetectorConfig;

final class AccessibilityServiceCadence {
    private AccessibilityServiceCadence() { }

    static void apply(AccessibilityService host, DetectorConfig config) {
        AccessibilityServiceInfo info = host.getServiceInfo();
        if (info == null) return;
        boolean ultra = config != null && config.getInferenceThreads() >= 4;
        info.notificationTimeout = ultra ? 0L : 16L;
        if (ultra) info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        else info.flags &= ~AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        host.setServiceInfo(info);
    }
}
