package com.subhub.app.service;

import android.accessibilityservice.AccessibilityService;
import android.os.Build;
import android.os.Looper;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

import com.subhub.app.censor.android.ProductCensorQualification;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.runtime.AppRuntimeGateway;

import java.util.List;

/** Neutral OS and exact-selection shell; each pipeline is a fresh resource owner. */
public final class ScreenshotAccessibilityService extends AccessibilityService {
    /** Read-only, text-free native image admission facts for explicit diagnostics. */
    public static java.util.Map<String, Object> nativeImageSizeDiagnostics() {
        return AccessibilityLegacyPipeline.nativeImageSizeDiagnostics();
    }

    /** Actual post-inference boundary for deterministic debug qualification, disabled in release. */
    public static void setNativeImageQualityOutputHookForTest(
            java.util.function.Consumer<java.util.Map<String, Object>> hook) {
        AccessibilityLegacyPipeline.setNativeImageQualityOutputHookForTest(hook);
    }
    private static final String TAG = "ScreenshotA11y";
    private volatile AccessibilityLegacyPipeline pipeline;
    private static volatile ReplacementAccessibilityDevice replacementOwner;
    private ReplacementAccessibilityDevice replacementDevice;
    private static LegacyOwner legacyOwner;
    private boolean waitingForOrdinaryDrain;
    private AccessibilityLegacyPipeline parkedLegacy;
    private static ScreenshotAccessibilityService liveShell;
    private java.util.concurrent.CompletableFuture<Void> retiringDemoSource;
    private AccessibilityServiceConnection managedConnection;

    private boolean managedShell;

    private boolean managedOsConnected;

    private com.subhub.app.runtime.AppRuntimeGateway.ServiceAccess managedServiceAccess;

    private final android.os.Handler osMain = new android.os.Handler(android.os.Looper.getMainLooper());

    /** Main-confined real compatibility owner, independent of the newest connected OS shell. */
    private static final class LegacyOwner {
        final ScreenshotAccessibilityService shell;
        final AccessibilityLegacyPipeline pipeline;
        final AppRuntimeGateway.LegacyWork admission;
        boolean retiring, uncertain;

        LegacyOwner(ScreenshotAccessibilityService shell, AccessibilityLegacyPipeline pipeline,
                AppRuntimeGateway.LegacyWork admission) {
            this.shell = shell;
            this.pipeline = pipeline;
            this.admission = admission;
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        liveShell = this;
        if (managedShell) {
            if (managedServiceAccess != null) {
                boolean reconnected = !managedOsConnected;
                managedOsConnected = true;
                if (reconnected && managedConnection != null && managedConnection.retired()) registerManagedSource();
            }
            return;
        }
        managedOsConnected = true;
        connectCurrentSource();
    }

    private void connectCurrentSource() {
        if (liveShell != this || !managedOsConnected || pipeline != null
                || (replacementDevice != null && !waitingForOrdinaryDrain)) return;
        if (legacyOwner != null || replacementOwner != null) {
            waitingForOrdinaryDrain = true;
            return;
        }
        waitingForOrdinaryDrain = false;
        com.subhub.app.runtime.AppRuntimeGateway.ServiceAccess access;
        try {
            access = com.subhub.app.runtime.AppRuntimeGateway.services(this);
        } catch (RuntimeException failure) {
            managedShell = true; // Installed route failure can never revive legacy DEVICE state.
            Log.e(TAG, "Managed Accessibility ingress unavailable", failure);
            return;
        }
        if (access != null) {
            managedShell = true;
            managedOsConnected = true;
            managedServiceAccess = access;
            registerManagedSource();
            return;
        }
        connectOrdinaryDevice();
    }

    private void connectOrdinaryDevice() {
        if (!com.subhub.app.commitment.CommitmentManager.retireLegacyTimedSession(this)) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.w(TAG, "Accessibility screenshot capture requires Android 11 or newer");
            disableSelf();
            return;
        }
        com.subhub.app.runtime.AppRuntimeGateway.LegacyWork admission;
        try {
            admission = com.subhub.app.runtime.AppRuntimeGateway.beginLegacyWork(this);
        } catch (RuntimeException unavailable) {
            managedShell = true; // Preparing/failed bootstrap is also fail-closed, not legacy null.
            Log.e(TAG, "Legacy Accessibility admission unavailable", unavailable);
            return;
        }
        AccessibilityLegacyPipeline previous = parkedLegacy;
        parkedLegacy = null;
        if (previous != null) {
            attachLegacyDevice(previous, admission, true);
        } else if (Build.VERSION.SDK_INT >= 34 && ProductCensorQualification.enabled(this)) {
            attachReplacementDevice(admission);
        } else {
            AccessibilityLegacyPipeline selected;
            try { selected = new AccessibilityLegacyPipeline(this); }
            catch (RuntimeException failure) {
                // The constructor has not registered effects or started workers.
                admission.close();
                Log.e(TAG, "Legacy Accessibility allocation failed", failure);
                return;
            }
            attachLegacyDevice(selected, admission, false);
        }
    }

    private void attachLegacyDevice(AccessibilityLegacyPipeline selected,
            AppRuntimeGateway.LegacyWork admission, boolean resume) {
        LegacyOwner exact = new LegacyOwner(this, selected, admission);
        legacyOwner = exact;
        pipeline = selected;
        try {
            if (resume) selected.resumeParkedLegacy(); else selected.initializeDeviceRuntime();
        } catch (RuntimeException | Error failure) {
            exact.uncertain = true;
            Log.e(TAG, "Legacy Accessibility startup could not be confirmed", failure);
            retireLegacyDevice();
        }
    }

    private void retireLegacyDevice() {
        LegacyOwner exact = legacyOwner;
        if (exact == null || exact.shell != this || exact.retiring) return;
        exact.retiring = true;
        if (pipeline == exact.pipeline) pipeline = null;
        try { exact.pipeline.destroyLegacy(); }
        catch (RuntimeException | Error failure) {
            exact.uncertain = true;
            Log.e(TAG, "Legacy Accessibility shutdown could not be confirmed", failure);
        }
        if (!exact.uncertain && !osMain.post(() -> awaitLegacyDrain(exact))) {
            exact.uncertain = true;
            Log.e(TAG, "Legacy Accessibility drain observation was refused");
        }
    }

    private void awaitLegacyDrain(LegacyOwner exact) {
        if (legacyOwner != exact || !exact.retiring || exact.uncertain) return;
        try {
            if (!exact.pipeline.legacyCoreResourcesDrained()) {
                if (!osMain.postDelayed(() -> awaitLegacyDrain(exact), 32L)) {
                    exact.uncertain = true;
                    Log.e(TAG, "Legacy Accessibility drain observation was refused");
                }
                return;
            }
            exact.admission.close();
        } catch (RuntimeException | Error failure) {
            exact.uncertain = true;
            Log.e(TAG, "Legacy Accessibility drain could not be confirmed", failure);
            return;
        }
        legacyOwner = null;
        connectWaitingOrdinaryShell();
    }

    @androidx.annotation.RequiresApi(34)
    private void attachReplacementDevice(com.subhub.app.runtime.AppRuntimeGateway.LegacyWork admission) {
        ReplacementAccessibilityDevice selected = new ReplacementAccessibilityDevice(this, admission, this::replacementRetired);
        replacementOwner = selected;
        replacementDevice = selected;
        try { selected.start(); }
        catch (RuntimeException failure) {
            Log.e(TAG, "Replacement Accessibility startup failed", failure);
            selected.retire();
        }
    }

    private void replacementRetired() {
        if (replacementOwner != replacementDevice) return;
        replacementOwner = null;
        replacementDevice = null;
        connectWaitingOrdinaryShell();
    }

    private static void connectWaitingOrdinaryShell() {
        ScreenshotAccessibilityService connected = liveShell;
        if (connected != null && connected.managedOsConnected && connected.waitingForOrdinaryDrain) {
            connected.connectCurrentSource();
        }
    }

    public enum LegacyParking { PARKED, BUSY, BLOCKED }

    /** The factory still seals and checks every other legacy admission before provisioning. */
    public static LegacyParking parkLegacyForDemo(android.app.Application physical) {
        requireShellMain();
        if (replacementOwner != null) return LegacyParking.BLOCKED;
        LegacyOwner exact = legacyOwner;
        if (exact != null && exact.retiring) return exact.uncertain ? LegacyParking.BLOCKED : LegacyParking.BUSY;
        ScreenshotAccessibilityService shell = liveShell;
        if (shell == null) return exact == null ? LegacyParking.PARKED : LegacyParking.BLOCKED;
        if (shell.getApplication() != physical || shell.managedShell) return LegacyParking.BLOCKED;
        AccessibilityLegacyPipeline current = shell.pipeline;
        if (current == null) return exact == null ? LegacyParking.PARKED : LegacyParking.BLOCKED;
        if (exact == null || exact.shell != shell || exact.pipeline != current) return LegacyParking.BLOCKED;
        LegacyParking parking = current.parkLegacy();
        if (parking != LegacyParking.PARKED) return parking;
        shell.parkedLegacy = current;
        shell.pipeline = null;
        exact.admission.close();
        legacyOwner = null;
        return LegacyParking.PARKED;
    }

    public static void connectDemoSource(android.app.Application physical,
            com.subhub.app.runtime.AppRuntimeGateway.ServiceAccess access) {
        requireShellMain();
        ScreenshotAccessibilityService shell = liveShell;
        if (shell == null || !shell.managedOsConnected) return;
        if (shell.getApplication() != physical || replacementOwner != null || legacyOwner != null || shell.pipeline != null)
            throw new SecurityException("Accessibility still owns a legacy source");
        if (shell.managedConnection != null) {
            if (shell.managedServiceAccess != access) throw new SecurityException("Accessibility gateway changed");
            return;
        }
        shell.managedShell = true;
        shell.managedServiceAccess = access;
        shell.registerManagedSource();
    }

    public static java.util.concurrent.CompletableFuture<Void> retireDemoSource(android.app.Application physical,
            com.subhub.app.runtime.AppRuntimeGateway.ServiceAccess access) {
        requireShellMain();
        ScreenshotAccessibilityService shell = liveShell;
        if (shell == null || shell.managedConnection == null)
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        if (shell.getApplication() != physical || shell.managedServiceAccess != access)
            throw new SecurityException("Different Accessibility Demo source");
        if (shell.retiringDemoSource != null) return shell.retiringDemoSource;
        var result = new java.util.concurrent.CompletableFuture<Void>();
        shell.retiringDemoSource = result;
        if (shell.managedConnection.retired()) result.complete(null);
        else shell.managedConnection.disconnect();
        return result;
    }

    public static void resumeLegacySource(android.app.Application physical) {
        requireShellMain();
        ScreenshotAccessibilityService shell = liveShell;
        if (shell == null || !shell.managedOsConnected) return;
        if (shell.getApplication() != physical || replacementOwner != null || legacyOwner != null || shell.pipeline != null) return;
        if (shell.managedConnection != null && !shell.managedConnection.retired())
            throw new SecurityException("Accessibility Demo source still owns callbacks");
        shell.managedConnection = null;
        shell.managedServiceAccess = null;
        shell.retiringDemoSource = null;
        shell.managedShell = false;
        shell.connectOrdinaryDevice();
    }

    private static void requireShellMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Accessibility handoff requires main");
    }

    private void registerManagedSource() {
        if (liveShell != this || !managedOsConnected || managedServiceAccess == null) return;
        com.subhub.app.runtime.AppRuntimeGateway.ServiceAccess access = managedServiceAccess;
        managedConnection = new AccessibilityServiceConnection(() -> this,
                new AccessibilityServiceConnection.Port() {
                    @Override public java.util.concurrent.CompletableFuture<Void> connected(
                            RuntimeCaptureHost.Connection connection, RuntimeCaptureHost.Completion completion) {
                        return access.accessibilityConnected(connection, completion);
                    }
                    @Override public java.util.concurrent.CompletableFuture<Void> disconnected(
                            RuntimeCaptureHost.Connection connection) {
                        return access.disconnected(connection);
                    }
                    @Override public java.util.concurrent.CompletableFuture<Void> rejected(
                            RuntimeCaptureHost.Connection connection, RuntimeCaptureHost.Request request,
                            RuntimeCaptureHost.Rejection reason) {
                        return access.rejected(connection, request, reason);
                    }
                    @Override public java.util.concurrent.CompletableFuture<Void> drained(
                            RuntimeCaptureHost.Connection connection, RuntimeCaptureHost.Selection selection) {
                        return access.attachmentDrained(connection, selection);
                    }
                }, new AccessibilityServiceConnection.MainQueue() {
                    @Override public boolean post(Runnable callback) { return osMain.post(callback); }
                    @Override public boolean postDelayed(Runnable callback, long delayMillis) {
                        return osMain.postDelayed(callback, delayMillis);
                    }
                }, this::managedConnectionRetired);
        try { managedConnection.connect(); }
        catch (RuntimeException failure) { Log.e(TAG, "Managed Accessibility connection failed", failure); }
    }

    private void managedConnectionRetired(AccessibilityServiceConnection exact) {
        if (managedConnection != exact || exact.occupied()) return;
        // Old callbacks keep their old connection/attachment. This is a fresh logical generation
        // on the same still-bound OS source, never adoption of old DEVICE state or its resources.
        pipeline = null; // Exact old selection/resource/gateway receipts returned even if OS disconnected.
        if (!managedOsConnected && liveShell == this) liveShell = null;
        if (retiringDemoSource != null) retiringDemoSource.complete(null);
        else if (liveShell == this && managedOsConnected) registerManagedSource();
    }

    public RuntimeCaptureHost.Attachment prepareDeviceAttachment(RuntimeCaptureHost.DeviceRequest request) {
        if (request.connection.accessibility().service() != this) throw new SecurityException("Foreign Accessibility host");
        return DeviceAccessibilityAttachment.prepare(request);
    }

    boolean isLaunchBlockConnectionActive() { return managedOsConnected; }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        managedOsConnected = false;
        AccessibilityLegacyPipeline p = pipeline;
        if (p != null) p.detachLaunchBlocks();
        if (Build.VERSION.SDK_INT >= 34 && replacementDevice != null) {
            waitingForOrdinaryDrain = true;
            replacementDevice.retire();
        } else if (!managedShell) retireLegacyDevice();
        AccessibilityServiceConnection exact = managedConnection;
        try { if (exact != null) exact.disconnect(); }
        catch (RuntimeException failure) { Log.e(TAG, "Managed Accessibility disconnect failed", failure); }
        return super.onUnbind(intent);
    }

    @Override
    public void onInterrupt() {
        // Android may temporarily interrupt feedback; the scheduled capture loop remains owned
        // here.
    }

    public static boolean isRunning() {
        ReplacementAccessibilityDevice selected = replacementOwner;
        return Build.VERSION.SDK_INT >= 34 && selected != null ? selected.running() : AccessibilityLegacyPipeline.isRunning();
    }

    public static boolean isRecognitionActive() {
        ReplacementAccessibilityDevice selected = replacementOwner;
        return Build.VERSION.SDK_INT >= 34 && selected != null ? selected.recognitionActive() : AccessibilityLegacyPipeline.isRecognitionActive();
    }

    public static boolean isCensorRuntimeActive() {
        ReplacementAccessibilityDevice selected = replacementOwner;
        return Build.VERSION.SDK_INT >= 34 && selected != null ? selected.runtimeActive() : AccessibilityLegacyPipeline.isCensorRuntimeActive();
    }

    public boolean legacyCensorRuntimeAbsentForQualification() {
        if (replacementDevice != null) return pipeline == null && parkedLegacy == null;
        AccessibilityLegacyPipeline exact = pipeline;
        return exact != null && exact.legacyCensorRuntimeAbsentForQualification();
    }

    public int qualificationBoundPid() {
        if (Build.VERSION.SDK_INT >= 34 && replacementDevice != null) return replacementDevice.boundPid();
        AccessibilityLegacyPipeline exact = pipeline;
        return exact == null ? -1 : exact.qualificationBoundPid();
    }

    static String observedCensorForeground() {
        ReplacementAccessibilityDevice selected = replacementOwner;
        return Build.VERSION.SDK_INT >= 34 && selected != null ? selected.observedForeground() : AccessibilityLegacyPipeline.observedCensorForeground();
    }

    static SceneTransactionCoordinator.Mode scenePresentationMode(boolean motionSettled) { return AccessibilityLegacyPipeline.scenePresentationMode(motionSettled); }

    static boolean shouldScheduleQualityNow(boolean fastDemand, boolean fastDraining) { return AccessibilityLegacyPipeline.shouldScheduleQualityNow(fastDemand, fastDraining); }

    static boolean qualityCircuitAllows(long nowUptime, long openUntilUptime) { return AccessibilityLegacyPipeline.qualityCircuitAllows(nowUptime, openUntilUptime); }

    static boolean usesSplitHardwareQuality(String fastProvider, String qualityProvider) { return AccessibilityLegacyPipeline.usesSplitHardwareQuality(fastProvider, qualityProvider); }

    static boolean qualityObservationAccepted(
            QualityBackfillCoordinator.ObservationStatus status) { return AccessibilityLegacyPipeline.qualityObservationAccepted(status); }

    static long backfillTransformToken(
            int sourceWidth, int sourceHeight, int viewportWidth, int viewportHeight) { return AccessibilityLegacyPipeline.backfillTransformToken(sourceWidth, sourceHeight, viewportWidth, viewportHeight); }

    static boolean isQualitySubmissionCurrent(
            long sourceMotionGeneration,
            long currentMotionGeneration,
            long sourceFastSequence,
            long currentFastSequence) { return AccessibilityLegacyPipeline.isQualitySubmissionCurrent(sourceMotionGeneration, currentMotionGeneration, sourceFastSequence, currentFastSequence); }

    static boolean isFastSubmissionCurrent(
            long sourceFastSequence,
            long currentFastSequence) { return AccessibilityLegacyPipeline.isFastSubmissionCurrent(sourceFastSequence, currentFastSequence); }

    static long qualityAvailableSlackMs(long lastScreenshotRequestUptime, long nowUptime) { return AccessibilityLegacyPipeline.qualityAvailableSlackMs(lastScreenshotRequestUptime, nowUptime); }

    static boolean shouldReserveQualityTick(
            long nowUptime,
            long lastMotionUptime,
            long reservationUntilUptime,
            boolean qualityPending,
            boolean qualityActive) { return AccessibilityLegacyPipeline.shouldReserveQualityTick(nowUptime, lastMotionUptime, reservationUntilUptime, qualityPending, qualityActive); }

    static long qualityExecutionBudgetMs(long lastSuccessfulDurationMs) { return AccessibilityLegacyPipeline.qualityExecutionBudgetMs(lastSuccessfulDurationMs); }

    static long qualityReservationWindowMs(long lastSuccessfulDurationMs) { return AccessibilityLegacyPipeline.qualityReservationWindowMs(lastSuccessfulDurationMs); }

    public static int[] rectangularFastInputShape(
            int sourceWidth, int sourceHeight, int longEdge) { return AccessibilityLegacyPipeline.rectangularFastInputShape(sourceWidth, sourceHeight, longEdge); }

    static long captureDelayMs(DetectorConfig config) { return AccessibilityLegacyPipeline.captureDelayMs(config); }

    static DetectorConfig fastDetectorConfig(DetectorConfig quality) { return AccessibilityLegacyPipeline.fastDetectorConfig(quality); }

    static DetectorConfig qualityDetectorConfig(DetectorConfig source) { return AccessibilityLegacyPipeline.qualityDetectorConfig(source); }

    static DetectorConfig accessibilityTrackerConfig(DetectorConfig configured) { return AccessibilityLegacyPipeline.accessibilityTrackerConfig(configured); }

    static boolean shouldRunQualityRefinement(
            long nowUptime,
            long lastMotionUptime,
            long lastQualityUptime,
            boolean firstFrameReported,
            boolean qualityCacheEmpty) { return AccessibilityLegacyPipeline.shouldRunQualityRefinement(nowUptime, lastMotionUptime, lastQualityUptime, firstFrameReported, qualityCacheEmpty); }

    static boolean shouldRunQualityRefinement(
            long nowUptime,
            long lastMotionUptime,
            long lastQualityUptime,
            boolean firstFrameReported,
            boolean qualityCacheEmpty,
            long lastQualityRuntimeMs,
            boolean fastFramePending) { return AccessibilityLegacyPipeline.shouldRunQualityRefinement(nowUptime, lastMotionUptime, lastQualityUptime, firstFrameReported, qualityCacheEmpty, lastQualityRuntimeMs, fastFramePending); }

    static boolean shouldRunQualityRefinement(
            long nowUptime,
            long lastMotionUptime,
            long lastQualityUptime,
            boolean firstFrameReported,
            boolean qualityCacheEmpty,
            long lastQualityRuntimeMs,
            boolean fastFramePending,
            boolean confirmationRequested) { return AccessibilityLegacyPipeline.shouldRunQualityRefinement(nowUptime, lastMotionUptime, lastQualityUptime, firstFrameReported, qualityCacheEmpty, lastQualityRuntimeMs, fastFramePending, confirmationRequested); }

    static List<Detection> transactionalQualityCoverage(
            List<Detection> qualityCoverage,
            int pendingCandidates,
            boolean batchClosed) { return AccessibilityLegacyPipeline.transactionalQualityCoverage(qualityCoverage, pendingCandidates, batchClosed); }

    static boolean shouldReplaceQualityCache(
            int previousCount,
            int candidateCount,
            boolean completeScene) { return AccessibilityLegacyPipeline.shouldReplaceQualityCache(previousCount, candidateCount, completeScene); }

    static boolean usesContinuousMotionInference(DetectorConfig config) { return AccessibilityLegacyPipeline.usesContinuousMotionInference(config); }

    static boolean usesStreamingQualityPipeline(DetectorConfig config) { return AccessibilityLegacyPipeline.usesStreamingQualityPipeline(config); }

    static boolean usesAtomicScenePipeline(DetectorConfig config) { return AccessibilityLegacyPipeline.usesAtomicScenePipeline(config); }

    static boolean shouldPreemptQualityForCapture(boolean qualityActive) { return AccessibilityLegacyPipeline.shouldPreemptQualityForCapture(qualityActive); }

    static int fastInferenceFrameResolution(
            DetectorConfig config,
            boolean fastDetectorReady,
            boolean sourceFrameRequired) { return AccessibilityLegacyPipeline.fastInferenceFrameResolution(config, fastDetectorReady, sourceFrameRequired); }

    static boolean shouldEstimateFrameMotion(
            DetectorConfig config,
            long nowUptime,
            long lastAccessibilityScrollUptime) { return AccessibilityLegacyPipeline.shouldEstimateFrameMotion(config, nowUptime, lastAccessibilityScrollUptime); }

    static boolean usesSemanticTextModel(DetectorConfig config) { return AccessibilityLegacyPipeline.usesSemanticTextModel(config); }

    static boolean usesScreenshotOcr(DetectorConfig config) { return AccessibilityLegacyPipeline.usesScreenshotOcr(config); }

    static long capturePollDelayMs(DetectorConfig config) { return AccessibilityLegacyPipeline.capturePollDelayMs(config); }

    static ContentSpaceRegionCache.Evidence worldCacheEvidence(
            SceneTransactionCoordinator.CommitKind kind, boolean motionCurrent, long capturedAtUptime) { return AccessibilityLegacyPipeline.worldCacheEvidence(kind, motionCurrent, capturedAtUptime); }

    static long settledCaptureDelayMs(
            long nowUptime, long lastMotionUptime, long lastRequestUptime) { return AccessibilityLegacyPipeline.settledCaptureDelayMs(nowUptime, lastMotionUptime, lastRequestUptime); }

    static boolean shouldPublishTextScan(
            long sampledMotionGeneration,
            long currentMotionGeneration,
            long sampledScrollX,
            long sampledScrollY,
            long currentScrollX,
            long currentScrollY) { return AccessibilityLegacyPipeline.shouldPublishTextScan(sampledMotionGeneration, currentMotionGeneration, sampledScrollX, sampledScrollY, currentScrollX, currentScrollY); }

    static boolean shouldBridgeTextMisses(
            long scanStartedUptime,
            long lastMotionUptime,
            long lastContentChangeUptime) { return AccessibilityLegacyPipeline.shouldBridgeTextMisses(scanStartedUptime, lastMotionUptime, lastContentChangeUptime); }

    static long textRefreshDelayAfterMotion(long nowUptime, long lastMotionUptime) { return AccessibilityLegacyPipeline.textRefreshDelayAfterMotion(nowUptime, lastMotionUptime); }

    static long textScanStartDelayMs(
            long nowUptime,
            long lastMotionUptime,
            long nowMillis,
            long lastRefreshMillis) { return AccessibilityLegacyPipeline.textScanStartDelayMs(nowUptime, lastMotionUptime, nowMillis, lastRefreshMillis); }

    static long contentTextRefreshDelayMs(
            long nowUptime,
            long lastContentChangeUptime,
            long contentBurstStartedUptime) { return AccessibilityLegacyPipeline.contentTextRefreshDelayMs(nowUptime, lastContentChangeUptime, contentBurstStartedUptime); }

    static boolean isAccessibilityTextSnapshotFresh(
            long nowUptime,
            long capturedAtUptime,
            long invalidatedAtUptime) { return AccessibilityLegacyPipeline.isAccessibilityTextSnapshotFresh(nowUptime, capturedAtUptime, invalidatedAtUptime); }

    static boolean isQualityCacheGenerationCurrent(
            long cacheMotionGeneration,
            long currentMotionGeneration) { return AccessibilityLegacyPipeline.isQualityCacheGenerationCurrent(cacheMotionGeneration, currentMotionGeneration); }

    static long ocrDelayMs(
            long nowUptime,
            long lastCompletionUptime,
            long lastMotionUptime,
            boolean confirmationRequested) { return AccessibilityLegacyPipeline.ocrDelayMs(nowUptime, lastCompletionUptime, lastMotionUptime, confirmationRequested); }

    static boolean ocrEligibleForViewport(
            DetectorConfig config,
            boolean textEnabled,
            boolean firstVisualFramePublished,
            boolean accessibilityTextCandidatesPresent) { return AccessibilityLegacyPipeline.ocrEligibleForViewport(config, textEnabled, firstVisualFramePublished, accessibilityTextCandidatesPresent); }

    static boolean sameOcrViewport(
            long requestedMotionGeneration,
            long currentMotionGeneration,
            boolean accessibilityTextCandidatesPresent) { return AccessibilityLegacyPipeline.sameOcrViewport(requestedMotionGeneration, currentMotionGeneration, accessibilityTextCandidatesPresent); }

    static boolean isOcrSnapshotFresh(long nowUptime, long capturedAtUptime) { return AccessibilityLegacyPipeline.isOcrSnapshotFresh(nowUptime, capturedAtUptime); }

    static boolean shouldInvalidateProvisionalDocument(
            int eventType,
            boolean activeProvisional,
            int eventWindowId,
            int activeWindowId) { return AccessibilityLegacyPipeline.shouldInvalidateProvisionalDocument(eventType, activeProvisional, eventWindowId, activeWindowId); }

    static boolean isTextRelevantContentChange(int changeTypes) { return AccessibilityLegacyPipeline.isTextRelevantContentChange(changeTypes); }
    @Override protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter writer, String[] args) {
        if (args != null && args.length == 1 && "native-image-size".equals(args[0])) {
            AccessibilityLegacyPipeline p = pipeline;
            if (p == null) writer.println("SUBHUB_NATIVE_IMAGE_SIZE {\"schema\":1,\"active\":false}");
            else p.dumpNativeImageSize(writer);
            return;
        }
        if (args != null && args.length == 1 && "render-layout".equals(args[0])) {
            AccessibilityLegacyPipeline p = pipeline;
            if (p == null) writer.println("SUBHUB_RENDER_LAYOUT {\"schemaVersion\":1,\"active\":false}");
            else p.dumpRenderLayout(writer);
            return;
        }
        super.dump(fd, writer, args);
    }
    void attachManagedDevice(DeviceAccessibilityAttachment exact) {
        if (pipeline != null || replacementOwner != null || legacyOwner != null)
            throw new SecurityException("Accessibility service still owns an earlier pipeline");
        AccessibilityLegacyPipeline prepared = new AccessibilityLegacyPipeline(this);
        pipeline = prepared;
        prepared.attachManagedDevice(exact);
    }
    private AccessibilityLegacyPipeline exactPipeline(DeviceAccessibilityAttachment exact) {
        AccessibilityLegacyPipeline p = pipeline;
        return p != null && p.managedAttachment == exact ? p : null;
    }
    void activateManagedDevice(DeviceAccessibilityAttachment exact) { AccessibilityLegacyPipeline p = exactPipeline(exact); if (p != null) p.activateManagedDevice(exact); }
    void deliverManagedEvent(DeviceAccessibilityAttachment exact, AccessibilityEvent event) { AccessibilityLegacyPipeline p = exactPipeline(exact); if (p != null) p.deliverManagedEvent(exact, event); }
    void sealManagedDevice(DeviceAccessibilityAttachment exact) { AccessibilityLegacyPipeline p = exactPipeline(exact); if (p != null) p.sealManagedDevice(exact); }
    void beginManagedDeviceClose(DeviceAccessibilityAttachment exact) { AccessibilityLegacyPipeline p = exactPipeline(exact); if (p != null) p.beginManagedDeviceClose(exact); }
    boolean managedDeviceResourcesDrained(DeviceAccessibilityAttachment exact) { AccessibilityLegacyPipeline p = exactPipeline(exact); return p == null || p.managedDeviceResourcesDrained(exact); }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (managedShell) {
            AccessibilityServiceConnection exact = managedConnection;
            try { if (exact != null) exact.event(event); }
            catch (RuntimeException failure) { Log.e(TAG, "Managed Accessibility event failed", failure); }
            return;
        }
        if (Build.VERSION.SDK_INT >= 34 && replacementDevice != null) {
            replacementDevice.onAccessibilityEvent(event);
            return;
        }
        AccessibilityLegacyPipeline p = pipeline; if (p != null) p.onLegacyAccessibilityEvent(event);
    }
    @Override public void onDestroy() {
        managedOsConnected = false;
        AccessibilityLegacyPipeline current = pipeline;
        if (current != null) current.detachLaunchBlocks();
        try {
            if (managedShell) { AccessibilityServiceConnection exact = managedConnection; if (exact != null) exact.disconnect(); }
            else if (Build.VERSION.SDK_INT >= 34 && replacementDevice != null) replacementDevice.retire();
            else retireLegacyDevice();
        } finally {
            if (liveShell == this && managedConnection == null) liveShell = null;
            AccessibilityLegacyPipeline dormant = parkedLegacy;
            parkedLegacy = null;
            try { if (dormant != null) dormant.destroyLegacy(); }
            finally { super.onDestroy(); }
        }
    }
}
