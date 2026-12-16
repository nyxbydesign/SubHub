package com.subhub.app.people;

import android.content.Context;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.ProtectionSessionManager;
import com.subhub.app.appmode.ResumeNotificationManager;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.appmode.SessionExpiryEffects;
import com.subhub.app.commitment.CommitmentManager;
import com.subhub.app.penance.PaidPauseManager;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ProtectionStopPolicy;
import com.subhub.app.runtime.AppRuntimeGateway;
import com.subhub.app.service.ScreenCaptureService;
import com.subhub.app.service.ScreenshotAccessibilityService;
import java.util.concurrent.CompletableFuture;

/** Local runtime actions are fenced by the observed session and the caller's role. */
public final class LocalSessionControls {
    private LocalSessionControls() {}

    public static boolean isActive(Context context) {
        return CommitmentManager.isActive(context) || new PaidPauseManager(context).isActive()
                || new AppModeManager(context).isArmed() || ScreenCaptureService.isRunning()
                || ScreenshotAccessibilityService.isRecognitionActive();
    }

    public static CompletableFuture<Boolean> endAsync(Context context, PersonId person) {
        if (person == null || !person.isLocal() || !ControllerPinManager.isDomModeActive())
            return CompletableFuture.completedFuture(false);
        AppRuntimeGateway gateway = AppRuntimeGateway.current(context);
        if (gateway != null)
            return gateway.endLocalDevice(RuntimeSessionIdentity.componentObservation(context),
                    ControllerPinManager.domWorkspaceRevision());
        return CompletableFuture.completedFuture(end(context, person));
    }

    public static boolean end(Context context, PersonId person) {
        if (person == null || !person.isLocal() || !ControllerPinManager.isDomModeActive()) return false;
        try (AppRuntimeGateway.LegacyWork admitted = AppRuntimeGateway.tryBeginLegacyWork(context)) {
            if (admitted == null) return false;
            synchronized (RuntimeSessionIdentity.LOCK) {
                if (!ControllerPinManager.isDomModeActive()) return false;
                endLegacy(context);
                return true;
            }
        }
    }

    public static CompletableFuture<Boolean> endAsSub(Context context) {
        if (!ProtectionStopPolicy.allowsSubSessionEnd(context) || !isActive(context))
            return CompletableFuture.completedFuture(false);
        RuntimeSessionIdentity.ComponentObservation expected = RuntimeSessionIdentity.componentObservation(context);
        long revision = ControllerPinManager.domWorkspaceRevision();
        AppRuntimeGateway gateway = AppRuntimeGateway.current(context);
        if (gateway != null) return gateway.endSubDevice(expected, revision);
        try (AppRuntimeGateway.LegacyWork admitted = AppRuntimeGateway.tryBeginLegacyWork(context)) {
            if (admitted == null) return CompletableFuture.completedFuture(false);
            ScreenCaptureService.StopTarget capture;
            RuntimeSessionIdentity.ComponentObservation stopped;
            synchronized (RuntimeSessionIdentity.LOCK) {
                if (!expected.isCurrent() || revision != ControllerPinManager.domWorkspaceRevision()
                        || !ProtectionStopPolicy.allowsSubSessionEnd(context) || !isActive(context))
                    return CompletableFuture.completedFuture(false);
                capture = ScreenCaptureService.observedStopTarget(context);
                endLegacy(context);
                stopped = RuntimeSessionIdentity.componentObservation(context);
            }
            SessionExpiryEffects.post(context, stopped, capture, false, false);
            return SessionExpiryEffects.whenDispatched().thenApply(ignored -> true);
        }
    }

    private static void endLegacy(Context context) {
        ProtectionSessionManager.markMediaProjectionExplicitlyStopped(context);
        CommitmentManager.emergencyRelease(context);
        new PaidPauseManager(context).finish();
        new AppModeManager(context).setArmed(false);
        ResumeNotificationManager.cancel(context);
    }
}
