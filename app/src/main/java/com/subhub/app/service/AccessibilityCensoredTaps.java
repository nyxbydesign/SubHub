package com.subhub.app.service;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.subhub.app.diagnostics.CensorLabCensorSession;
import com.subhub.app.penance.CensorTapTracker;
import com.subhub.app.penance.PenanceChargeNotifier;
import com.subhub.app.penance.PenanceInfraction;
import com.subhub.app.penance.PenanceManager;
import com.subhub.app.security.ControllerPinManager;

/** Tap attribution uses the last qualified mask scope regardless of the capture engine. */
final class AccessibilityCensoredTaps {
    private final AccessibilityService host;
    private final PenanceManager penance;
    private final CensorTapTracker tapTracker;
    private long lastMatchedTapUptimeMillis;
    private long lastMatchedTapEventUptimeMillis;

    AccessibilityCensoredTaps(AccessibilityService host, PenanceManager penance, CensorTapTracker tapTracker) {
        this.host = host;
        this.penance = penance;
        this.tapTracker = tapTracker;
    }

    void record(AccessibilityEvent event, String packageName, String foregroundPackage,
            int activeWindow, boolean recognitionActive) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_VIEW_CLICKED
                || (!recognitionActive && !ScreenCaptureService.isRunning())
                || packageName.isEmpty() || !packageName.equals(foregroundPackage)
                || penance == null || CensorLabCensorSession.isActive()
                || com.subhub.app.points.PointsFeaturePauses.paused(host, com.subhub.app.points.PointsFeaturePauses.CENSOR)
                || com.subhub.app.appmode.SessionPauses.paused(host)
                || ControllerPinManager.isDomModeActive()) return;
        long nowUptime = SystemClock.uptimeMillis();
        long eventUptime = event.getEventTime();
        if (eventUptime <= lastMatchedTapEventUptimeMillis
                || (lastMatchedTapUptimeMillis > 0L
                && nowUptime - lastMatchedTapUptimeMillis < 500L)) return;
        if (activeWindow >= 0 && event.getWindowId() != activeWindow) return;
        if (matchesTapSource(event.getSource(), packageName, eventUptime, nowUptime)) {
            chargeCensoredTap(System.currentTimeMillis(), eventUptime, nowUptime);
        }
    }

    private void chargeCensoredTap(long nowMillis, long eventUptime, long nowUptime) {
        if (CensorLabCensorSession.isActive()
                || ControllerPinManager.isDomModeActive() || penance == null
                || eventUptime <= lastMatchedTapEventUptimeMillis
                || (lastMatchedTapUptimeMillis > 0L
                && nowUptime - lastMatchedTapUptimeMillis < 500L)) return;
        lastMatchedTapUptimeMillis = nowUptime;
        lastMatchedTapEventUptimeMillis = eventUptime;
        int charged = penance.recordInfraction(PenanceInfraction.CENSORED_TAP, 1, nowMillis);
        PenanceChargeNotifier.show(host, penance,
                PenanceInfraction.CENSORED_TAP, charged, nowMillis);
    }

    private boolean matchesTapSource(
            AccessibilityNodeInfo source,
            String packageName,
            long eventUptime,
            long nowUptime) {
        if (source == null) return false;
        Rect bounds = new Rect();
        try {
            if (!source.isVisibleToUser() || source.getPackageName() == null
                    || !packageName.contentEquals(source.getPackageName())) return false;
            source.getBoundsInScreen(bounds);
            // Source bounds contain no finger coordinates. Never substitute an ancestor or a
            // companion record when this clicked target is empty or only partly censored.
            return tapTracker.matchesClickAt(bounds.left, bounds.top, bounds.right, bounds.bottom,
                    eventUptime, nowUptime);
        } finally {
            source.recycle();
        }
    }
}
