package com.subhub.app.service;

import android.widget.Toast;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.annotation.RequiresApi;

import com.subhub.app.BuildConfig;
import com.subhub.app.censor.android.CensorProductSession;
import com.subhub.app.censor.android.ProductCensorQualification;
import com.subhub.app.censor.android.AccessibilityWindowReader;
import com.subhub.app.censor.engine.SceneEngine;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.AppModePolicy;
import com.subhub.app.detection.BBox;
import com.subhub.app.detection.CensorCoverage;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.DetectionEngine;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.FastVisualGate;
import com.subhub.app.detection.ObjectTracker;
import com.subhub.app.detection.RenderSourceReference;
import com.subhub.app.detection.TrackedObject;
import com.subhub.app.detection.VisualIdentityReconciler;
import com.subhub.app.detection.VisualTrackArbitrator;
import com.subhub.app.censor.android.NativeImageSizeSnapshot;
import com.subhub.app.censor.android.NativeImageSizeSnapshotReader;
import com.subhub.app.censor.android.NativeImageSizePolicy;
import com.subhub.app.censor.engine.VisualInferencePolicy;
import com.subhub.app.censor.android.NativeImageRasterWitness;
import com.subhub.app.censor.android.NativeImageSizeOcrReadiness;
import com.subhub.app.detection.text.AccessibilityTextSmutDetector;
import com.subhub.app.detection.text.DetectionFusion;
import com.subhub.app.detection.text.OcrTextSmutDetector;
import com.subhub.app.detection.text.SmutTextClassifier;
import com.subhub.app.detection.text.TextDetectionCoordinateMapper;
import com.subhub.app.detection.text.TextDetectionStabilizer;
import com.subhub.app.detection.text.TextSmutConfig;
import com.subhub.app.diagnostics.CensorLabLog;
import com.subhub.app.diagnostics.CensorLabCensorSession;
import com.subhub.app.diagnostics.CensorLabRecorder;
import com.subhub.app.diagnostics.DiagnosticsRepository;
import com.subhub.app.overlay.OverlayController;
import com.subhub.app.penance.CensorTapTracker;
import com.subhub.app.penance.DwellInfractionTracker;
import com.subhub.app.penance.PenanceChargeNotifier;
import com.subhub.app.penance.PenanceInfraction;
import com.subhub.app.penance.PenanceManager;
import com.subhub.app.popup.PopupStormManager;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.HardcoreSettingsGuard;
import com.subhub.app.settings.CensorAppearance;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.AchievementManager;
import com.subhub.app.stats.StatsRepository;
import com.subhub.app.subliminal.SubliminalOverlayController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** User-enabled screenshot capture mode backed by Android's accessibility consent screen. */
final class AccessibilityLegacyPipeline {
    private final ScreenshotAccessibilityService host;
    private final InternalAccessibilityInputs internal;
    private final android.os.Handler osMain = new android.os.Handler(android.os.Looper.getMainLooper());
    AccessibilityLegacyPipeline(ScreenshotAccessibilityService host) { this(host, null); }
    AccessibilityLegacyPipeline(ScreenshotAccessibilityService host, InternalAccessibilityInputs internal) {
        this.host = java.util.Objects.requireNonNull(host);
        this.internal = internal;
        if (internal != null) internal.requireHost(host);
    }
    private DetectionEngine createDetector(DetectorConfig configuration, boolean latencyPriority) {
        DetectionEngine model = internal == null ? new DetectionEngine(host, configuration, latencyPriority)
                : internal.detector(host, configuration, latencyPriority);
        model.requireStrictResourceCleanup();
        return model;
    }
    /** Android's existing DUMP permission protects this explicit, read-only shell diagnostic. */
    void dumpRenderLayout(java.io.PrintWriter writer) {
        if (overlay == null) writer.println("SUBHUB_RENDER_LAYOUT {\"schemaVersion\":1,\"active\":false}");
        else overlay.dumpRenderLayout(writer);
    }
    private static final String TAG = "ScreenshotA11y";
    private final Object nativeImageSizeLock = new Object();
    private volatile NativeImageSizeSnapshotReader nativeImageSizeReader;
    private boolean nativeImageSizeClosed;
    private volatile boolean nativeImageMetadataFlagsActive;
    private final AtomicLong nativeImageContentGeneration = new AtomicLong();
    private final AtomicLong nativeImageDecisions = new AtomicLong();
    private volatile NativeImageSizePolicy.Result nativeImageDecision;
    private volatile boolean nativeImageTextOnly;
    private final NativeImageSizeOcrReadiness nativeImageOcrReadiness = new NativeImageSizeOcrReadiness();
    private final AtomicLong nativeImageRetiredVisual = new AtomicLong();
    private static volatile java.util.function.Consumer<Map<String, Object>> nativeImageQualityOutputHook;

    static void setNativeImageQualityOutputHookForTest(java.util.function.Consumer<Map<String, Object>> hook) {
        if (!BuildConfig.DEBUG) throw new SecurityException("Debug qualification only");
        nativeImageQualityOutputHook = hook;
    }

    static Map<String, Object> nativeImageSizeDiagnostics() {
        return buildNativeImageSizeDiagnostics(censorInstance);
    }

    /** Called only for the exact pipeline currently owned by the OS service shell. */
    void dumpNativeImageSize(java.io.PrintWriter writer) {
        writer.println("SUBHUB_NATIVE_IMAGE_SIZE "
                + new org.json.JSONObject(buildNativeImageSizeDiagnostics(this)));
    }

    private static Map<String, Object> buildNativeImageSizeDiagnostics(AccessibilityLegacyPipeline selected) {
        Map<String, Object> values = new java.util.LinkedHashMap<>();
        boolean candidate = selected != null && selected.recognitionActive && Build.VERSION.SDK_INT >= 34
                && !selected.foregroundPackage.isEmpty();
        values.put("schema", 1); values.put("active", candidate);
        if (selected == null) return Collections.unmodifiableMap(values);
        NativeImageSizePolicy.Result decision = candidate ? selected.nativeImageDecision : null;
        values.put("decisions", selected.nativeImageDecisions.get());
        values.put("decision", decision == null ? "NONE" : decision.decision.name());
        values.put("reason", decision == null ? "NOT_OBSERVED" : decision.reason.name());
        values.put("layoutReason", decision == null ? "NOT_OBSERVED" : decision.layoutReason);
        values.put("imageCount", decision == null ? -1 : decision.imageCount);
        values.put("minimumSourceSide", decision == null ? -1 : decision.minimumSourceSide);
        values.put("textOnly", candidate && selected.nativeImageTextOnly);
        values.put("firstVisualFramePublished", selected.hasPublishedVisual());
        values.put("textOnlySourceReady", candidate && selected.nativeImageTextOnly
                && selected.nativeImageOcrReadiness.ready(selected, selected.detectorConfig,
                        selected.captureEpoch.token(), selected.visualDocumentEpoch.get(),
                        selected.nativeImageContentGeneration.get(), selected.cameraState.pose().generation(),
                        selected.fastSubmissionSequence.get(), selected.activeApplicationWindowId.get()));
        values.put("epoch", selected.captureEpoch.token());
        values.put("document", selected.visualDocumentEpoch.get());
        values.put("fastSequence", selected.fastSubmissionSequence.get());
        values.put("legacyFastNativeRuns", selected.legacyFastNativeRuns.get());
        values.put("legacyFastReuses", selected.legacyFastReuses.get());
        values.put("sharedSrgbHardwareCopies", selected.sharedSrgbHardwareCopies.get());
        values.put("sharedSrgbReuses", selected.sharedSrgbReuses.get());
        values.put("sharedSrgbAliasCopies", selected.sharedSrgbAliasCopies.get());
        values.put("retiredVisual", selected.nativeImageRetiredVisual.get());
        int visual = 0, text = 0;
        List<Integer> textTrackIds = new ArrayList<>();
        ObjectTracker current = selected.tracker;
        if (current != null) for (TrackedObject track : current.activeTracks()) {
            if (isTextTrack(track)) { text++; textTrackIds.add(track.getId()); } else visual++;
        }
        values.put("visualTracks", visual); values.put("textTracks", text);
        values.put("textTrackIds", Collections.unmodifiableList(textTrackIds));
        return Collections.unmodifiableMap(values);
    }

    private static boolean isTextTrack(TrackedObject track) {
        return "text_smut".equals(track.getCategory()) || track.getCategory().startsWith("text_");
    }

    private boolean nativeImageScopeMatches(NativeImageSizeSnapshot.Source source, int windowId, long document) {
        return !hasPendingScrollLookup() && !screenRetirementFailed
                && captureEpoch.accepts(source.captureEpoch, running, recognitionActive)
                && source.identity == this && source.configuration == detectorConfig
                && document == visualDocumentEpoch.get()
                && source.contentGeneration == nativeImageContentGeneration.get()
                && source.motionGeneration == cameraState.pose().generation()
                && windowId >= 0 && windowId == activeApplicationWindowId.get();
    }

    private boolean nativeImageSourceCurrent(NativeImageSizeSnapshot.Source source, int windowId) {
        return source != null && nativeImageScopeCurrent(source, windowId, source.documentEpoch);
    }

    // A queued scroll has no authoritative pose yet. Recheck ownership across the blocking screen sample.
    private boolean nativeImageScopeCurrent(NativeImageSizeSnapshot.Source source, int windowId, long document) {
        return nativeImageScopeMatches(source, windowId, document) && isCurrentCapture(source.captureEpoch)
                && nativeImageScopeMatches(source, windowId, document);
    }

    @RequiresApi(34)
    private NativeImageSizeSnapshot readNativeImageSize(NativeImageSizeSnapshot.Source source,
            String packageName, int windowId) {
        if (packageName == null || !packageName.equals(foregroundPackage)
                || !nativeImageSourceCurrent(source, windowId)) return null;
        NativeImageSizeSnapshotReader reader;
        synchronized (nativeImageSizeLock) {
            if (nativeImageSizeClosed || !packageName.equals(foregroundPackage)
                    || !nativeImageScopeMatches(source, windowId, source.documentEpoch)) return null;
            if (nativeImageSizeReader == null) nativeImageSizeReader = new NativeImageSizeSnapshotReader(host);
            reader = nativeImageSizeReader;
        }
        return reader.read(source, packageName, windowId,
                () -> nativeImageSourceCurrent(source, windowId),
                SystemClock.uptimeMillis() + NativeImageSizeSnapshotReader.MAXIMUM_READ_MS);
    }

    private static NativeImageRasterWitness.Raster nativeImageRaster(
            Bitmap source, InferenceBitmapPreparer.SharedSrgbReadback shared) {
        InferenceBitmapPreparer.Prepared prepared = null;
        try {
            prepared = InferenceBitmapPreparer.prepare(
                    source, NativeImageRasterWitness.MAXIMUM_SIDE, false, shared);
            if (prepared == null) return null;
            Bitmap bitmap = prepared.bitmap;
            int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
            bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
            return new NativeImageRasterWitness.Raster(pixels, bitmap.getWidth(), bitmap.getHeight(),
                    source.getWidth(), source.getHeight());
        } catch (RuntimeException unsupported) { return null; }
        finally { if (prepared != null && prepared.bitmap != source && !prepared.bitmap.isRecycled()) prepared.bitmap.recycle(); }
    }

    @RequiresApi(34)
    private void closeNativeImageSizeReader() {
        nativeImageOcrReadiness.clear();
        synchronized (nativeImageSizeLock) {
            nativeImageSizeClosed = true;
            if (nativeImageSizeReader != null) nativeImageSizeReader.close();
        }
    }

    /** Retire visual authority explicitly; a size decision is never a detector-negative observation. */
    private long retireBelowMinimumVisuals(NativeImageSizeSnapshot.Source source, int windowId) {
        final long document, sequence;
        final int retired;
        final List<TrackedObject> kept;
        if (source == null || !nativeImageScopeMatches(source, windowId, source.documentEpoch)) return -1L;
        long screenGeneration = sampleCaptureScreen(source.captureEpoch);
        synchronized (sceneLifecycleLock) {
            if (!captureSampleMatches(source.captureEpoch, screenGeneration)
                    || !nativeImageScopeMatches(source, windowId, source.documentEpoch)) return -1L;
            if (nativeImageTextOnly) return visualDocumentEpoch.get();
            nativeImageTextOnly = true;
            nativeImageOcrReadiness.clear();
            document = advanceVisualDocument();
            sequence = fastSubmissionSequence.incrementAndGet();
            invalidateCurrentScene("below-minimum-image");
            retired = tracker == null ? 0 : tracker.clearVisualTracks();
            kept = tracker == null ? Collections.emptyList() : new ArrayList<>(tracker.activeTracks());
        }
        nativeImageRetiredVisual.addAndGet(retired);
        discardPendingInference();
        clearQualityBackfill();
        synchronized (worldCacheLock) {
            contentSpaceRegionCache.clear();
            qualityBackfillCoordinator.clear();
        }
        clearVisualGeometryHistory();
        CensorLabLog.i(TAG, "NATIVE_IMAGE_TRANSITION schema=1 epoch=" + source.captureEpoch
                + " document=" + document + " sequence=" + sequence + " retiredVisual=" + retired
                + " keptText=" + kept.size());
        return document;
    }

    /** Text observations keep their normal tracker/ledger lifecycle while visual models are omitted. */
    private boolean updateBelowMinimumTextTracks(NativeImageSizeSnapshot.Source source, int windowId,
            long document, int sourceWidth, int sourceHeight,
            boolean labOwnedSource) {
        int width, height;
        List<TrackedObject> tracks;
        if (!nativeImageTextOnly || !nativeImageScopeMatches(source, windowId, document)) return false;
        // Read platform state before taking the scene lock. A nested screen check
        // while loading text could otherwise revoke the capture after its last guard.
        Rect viewport = screenBounds();
        long screenGeneration = sampleCaptureScreen(source.captureEpoch);
        synchronized (sceneLifecycleLock) {
            if (tracker == null || !belowMinimumTextCurrent(source, windowId, document, screenGeneration)) return false;
            int resolution = fastInferenceFrameResolution(detectorConfig, fastDetector != null, overlayNeedsSourceFrame);
            int[] size = InferenceBitmapPreparer.targetDimensions(sourceWidth, sourceHeight, resolution);
            width = size[0]; height = size[1];
            TextSmutConfig text = textSmutConfig;
            TextDetectionSnapshot observed = cachedAccessibilityText;
            var sources = text != null && text.isEnabled()
                    ? cachedTextSources(observed, !textCleanupFailed && observed.epoch == source.captureEpoch
                            && observed.config == text)
                    : InferenceScrollReprojector.TextSources.EMPTY;
            ScrollPosition alignment = consumeTrackerMotion(width, height, viewport);
            List<Detection> detections = sources.isEmpty() ? Collections.emptyList()
                    : sources.at(width, height, viewport.width(), viewport.height(), alignment.scrollX, alignment.scrollY);
            if (text != textSmutConfig
                    || !belowMinimumTextCurrent(source, windowId, document, screenGeneration)) return false;
            tracks = tracker.update(detections);
        }
        recordSupplementedTrackState(tracks, width, height, labOwnedSource);
        return true;
    }

    private boolean belowMinimumTextCurrent(NativeImageSizeSnapshot.Source source, int windowId,
            long document, long screenGeneration) {
        return nativeImageTextOnly && captureSampleMatches(source.captureEpoch, screenGeneration)
                && nativeImageScopeMatches(source, windowId, document);
    }

    /** Effects still receive current captured pixels even when both visual models are omitted. */
    private void publishBelowMinimumFrame(NativeImageSizeSnapshot.Source source, int windowId, long document,
            Bitmap pixels, int width, int height, long sourceScrollX, long sourceScrollY,
            long capturedAt, boolean phaseCertain, boolean labOwned) {
        Runnable recycle = () -> { if (pixels != null && !pixels.isRecycled()) pixels.recycle(); };
        boolean handoffAttempted = false;
        try {
            final long sequence = fastSubmissionSequence.get();
            CaptureCamera.Pose current = trackerPose;
            Rect viewport = screenBounds();
            RenderSourceReference reference = resolveRenderReference(source.captureEpoch, document, windowId,
                    viewport.width(), viewport.height(), capturedAt, sourceScrollX, sourceScrollY, phaseCertain);
            AccessibilityScenePresenter.Frame presentation = presentationFrame("below-minimum:" + sequence, () -> {
                if (!isCurrentCapture(source.captureEpoch) || !nativeImageTextOnly || overlay == null
                        || visualDocumentEpoch.get() != document || fastSubmissionSequence.get() != sequence
                        || nativeImageContentGeneration.get() != source.contentGeneration
                        || cameraState.pose().generation() != source.motionGeneration
                        || activeApplicationWindowId.get() != windowId) {
                    recycle.run();
                    return;
                }
                overlay.clearPersonCoverage();
                overlay.setTapSourceLabOwned(labOwned);
                // Native/OCR text is already owned by the independent text lane.
                overlay.updateWorldWithCache(Collections.emptyList(), Collections.emptyList(), width, height, pixels,
                        current.x(), current.y(), sourceScrollX, sourceScrollY,
                        viewport.width(), viewport.height(), reference);
                nativeImageOcrReadiness.published(source, document, sequence, windowId);
            }, recycle);
            // A throwing dispatcher can have accepted its callback; never recycle beneath that owner.
            handoffAttempted = true;
            if (!main.post(presentation::present, presentation::dispose)) presentation.dispose();
        } finally {
            if (!handoffAttempted) recycle.run();
        }
    }
    // Managed shell is neutral until an exact reserved attachment is delivered. Never reuse this
    // service instance for another owner, even after the selected attachment retires.
    
    
    
    
    DeviceAccessibilityAttachment managedAttachment;
    private boolean managedModulesOnly;
    private PopupStormManager.ServiceParticipation managedPopups;
    private volatile PopupStormManager.ServiceParticipation legacyPopups;
    private final java.util.List<OverlayController> retiredOverlays = new java.util.ArrayList<>();
    private final java.util.List<OcrTextSmutDetector> retiredOcr = new java.util.ArrayList<>();
    private final java.util.List<ScheduledExecutorService> ownedWorkerLanes = new java.util.ArrayList<>();
    private volatile boolean managedCloseStarted, managedBackStarted, managedBackReturned;
    private boolean managedCallbacksSealed;
    // Compatibility teardown has no whole-resource drain proof. Retain bootstrap occupancy for
    // this process instead of closing it on onDestroy/shutdownNow and admitting a false successor.
    
    private static final String DIAGNOSTICS_MODE = "Accessibility screenshot";
    private volatile boolean running;
    private boolean legacyParked, legacyCaptureWindowAttempted;
    private boolean legacySettingsChangedWhileParked;
    private volatile boolean recognitionActive;
    private static final long MIN_TEXT_REFRESH_MS = 120L;
    private static final long TEXT_CANDIDATE_CONFIRM_MS = 48L;
    private static final long ACCESSIBILITY_TEXT_STALE_TTL_MS = 1_000L;
    // Short pauses inside a fling regularly exceed the visual 130 ms settle gate. Text traversal
    // is much more expensive than moving the existing overlay, so wait through those micro-pauses
    // instead of launching work that the next Accessibility scroll event immediately invalidates.
    private static final long SETTLED_SCROLL_REFRESH_MS = 240L;
    private static final long POST_SCROLL_TEXT_RECONCILE_MS = 900L;
    private static final long MOTION_SETTLE_MS = QualitySchedule.MOTION_SETTLE_MS;
    private static final int CALIBRATION_MAX_LIVE_BOXES = 16;
    private static final int CALIBRATION_MAX_TOTAL_BOXES = 24;
    private static final long OCR_INTERVAL_MS = 3_000L;
    private static final long OCR_CONFIRM_INTERVAL_MS = 650L;
    private static final long OCR_MOTION_SETTLE_MS = 600L;
    private static final long OCR_VISUAL_IDLE_RETRY_MS = 24L;
    private static final long OCR_VISUAL_IDLE_TIMEOUT_MS = 600L;
    private static final long OCR_RESULT_TTL_MS = 5_000L;
    private static final int OCR_MAX_DIMENSION = 1_024;
    private static final int FAST_INFERENCE_RESOLUTION = VisualInferencePolicy.FAST_RESOLUTION;
    private static final long QUALITY_RETRY_MS = 48L;
    private static final long FAST_GATE_MAX_WAIT_MS = 0L;
    private static final long QUALITY_CIRCUIT_BREAKER_MS = 30_000L;
    private static final AutoCloseable CONCURRENT_QUALITY_PERMIT = () -> {};
    /** Admission-to-publication budget for latency diagnostics. */
    private static final long SCENE_VISIBLE_DEADLINE_MS = 280L;

    private final AccessibilityCaptureScheduler screenshotScheduler =
            new AccessibilityCaptureScheduler(SystemClock::uptimeMillis,
                    this::scheduleCaptureTask, () -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) requestScreenshot();
                    },
                    AccessibilityCaptureScheduler.PLATFORM_INTERVAL_MS);
    private final LatestFrameBroker<InferenceFrame> fastFrames = new LatestFrameBroker<>(
            this::dispatchFastTurn, this::processInferenceFrame, this::releaseInferenceFrame,
            1, this::scheduleQualityInference);
    private final AtomicBoolean qualityInferenceDraining = new AtomicBoolean();
    private final AtomicBoolean qualityInferenceExecuting = new AtomicBoolean();
    private final AtomicLong droppedInferenceFrames = new AtomicLong();
    private final AtomicLong droppedQualityInferenceFrames = new AtomicLong();
    private final AtomicLong staleQualityInferenceFrames = new AtomicLong();
    private final AtomicLong qualityInferencePreemptions = new AtomicLong();
    private final AtomicLong qualityInferenceCancelledRuns = new AtomicLong();
    private volatile QualityContention qualityContention = QualityContention.CLEAR;
    private final QualityPresentationSlot<LateQualityPresentation, DisplayedQualityBasis> pendingLateQualityPresentation =
            new QualityPresentationSlot<>(SystemClock::uptimeMillis,
                    source -> source.capturedAtUptime + QualityBackfillCoordinator.DEFAULT_MAX_AGE_MS + 1L,
                    (action, delay) -> this.main.postDelayed(action, delay),
                    action -> this.main.removeCallbacks(action), this::restoreQualityBasis);
    private final AtomicBoolean immediateQualityScheduled = new AtomicBoolean();
    private final AtomicLong fastSubmissionSequence = new AtomicLong();
    private final InferenceBitmapPreparer.ModelRaster fastRaster = new InferenceBitmapPreparer.ModelRaster();
    private final InferenceBitmapPreparer.ModelRaster qualityRaster = new InferenceBitmapPreparer.ModelRaster();
    private final QualityTilePlanner.Cadence qualityTiles = new QualityTilePlanner.Cadence();
    private final SceneTransactionCoordinator sceneCoordinator = new SceneTransactionCoordinator();
    private final Object sceneLifecycleLock = new Object();
    private volatile AccessibilityScenePresenter scenePresenter;
    private final CaptureCamera cameraState = new CaptureCamera();
    // Only scene commits advance the tracker. Unconsumed motion is the difference of two poses.
    private volatile CaptureCamera.Pose trackerPose = cameraState.pose();
    private final AtomicLong textSceneGeneration = new AtomicLong();
    private final AtomicLong textContentGeneration = new AtomicLong();
    private final AtomicBoolean initializing = new AtomicBoolean();
    private final AtomicBoolean qualityInitializing = new AtomicBoolean();
    private final FastPriorityInferenceGate inferenceGate = new FastPriorityInferenceGate();
    // Person work shares the fast executor; this lock additionally excludes NNAPI quality.
    private final java.util.concurrent.locks.ReentrantLock optionalInferenceLock =
            new java.util.concurrent.locks.ReentrantLock();
    private final QualityConcurrencyGovernor qualityConcurrencyGovernor =
            new QualityConcurrencyGovernor();
    private final AtomicBoolean rectangularFastInputDisabled = new AtomicBoolean();
    private final AtomicBoolean rectangularFastInputReported = new AtomicBoolean();
    private final AtomicBoolean hardcoreGuardRefreshQueued = new AtomicBoolean();
    private final NativeTextDemand textDemand = new NativeTextDemand();
    private final AtomicBoolean textRefreshRunning = new AtomicBoolean();
    private final QualityWake qualityWake = new QualityWake(
            this::scheduleQualityTimer, this::scheduleQualityInference, textRefreshRunning);
    private final Object textSubmissionLock = new Object();
    private volatile boolean textCleanupFailed;
    private final AtomicBoolean contentTextRefreshScheduled = new AtomicBoolean();
    private final AtomicInteger textContentEvents = new AtomicInteger();
    private final AtomicInteger textContentChangeTypes = new AtomicInteger();
    private final AtomicInteger textContentStaleRetries = new AtomicInteger();
    private final AtomicInteger accessibilityCandidateScans = new AtomicInteger();
    private final AtomicReference<AccessibilityTextSmutDetector.ScanResult>
            pendingTextConfirmation = new AtomicReference<>();
    private final AtomicBoolean ocrRunning = new AtomicBoolean();
    private final AtomicBoolean ocrConfirmationRequested = new AtomicBoolean();
    private final AtomicReference<Bitmap> activeOcrBitmap = new AtomicReference<>();
    private final CaptureEpoch captureEpoch = new CaptureEpoch();
    static final class ScrollHistory {
        final AccessibilityScrollMotionResolver resolver = new AccessibilityScrollMotionResolver();
        final ScrollCompanionDeduplicator companions = new ScrollCompanionDeduplicator();
        final ScrollDeltaStabilizer direction = new ScrollDeltaStabilizer();
    }
    private volatile ScrollHistory scrollHistory = new ScrollHistory();
    private final AccessibilitySurfaceIdentityResolver scrollSurfaceIdentityResolver =
            new AccessibilitySurfaceIdentityResolver();
    private final RenderSourceTimeline renderSourceTimeline = new RenderSourceTimeline();
    private final AtomicReference<RenderSourceReference.Origin> renderSourceOrigin = new AtomicReference<>();
    private final ContentSpaceRegionCache contentSpaceRegionCache =
            new ContentSpaceRegionCache();
    private final QualityBackfillCoordinator<QualityInferenceFrame> qualityBackfillCoordinator =
            new QualityBackfillCoordinator<>();
    /** One owned quality source; motion is intentionally not a fence for this mailbox. */
    private final QualityBackfillRunner<QualityInferenceFrame> qualityBackfillRunner =
            new QualityBackfillRunner<>(
                    qualityBackfillCoordinator, QualityBackfillRunner.Policy.defaults());
    private final Object worldCacheLock = new Object();
    private final AtomicLong visualDocumentEpoch = new AtomicLong(1L);
    private final QualitySchedule qualitySchedule = new QualitySchedule(visualDocumentEpoch::get);
    private final AtomicInteger activeApplicationWindowId = new AtomicInteger(-1);
    private volatile String activeScrollSurfaceKey = "";
    private volatile int activeScrollSurfaceWindowId = -1;
    private volatile long activeScrollTelemetryToken;
    private volatile boolean activeScrollSurfaceProvisional;
    private volatile byte activeScrollSurfaceConfidence =
            AccessibilitySurfaceIdentityResolver.CONFIDENCE_LOW;
    private volatile long activeScrollSurfaceLastTrustedUptime;
    private volatile int activeScrollSurfaceLowReuseCount;
    
    private AccessibilityTaskQueues pipelineCallbacks = new AccessibilityTaskQueues();
    private final OwnedCaptureLifetime nativeScreenshotRequests = new OwnedCaptureLifetime();
    private final OwnedCaptureLifetime screenshotOcrRequests = new OwnedCaptureLifetime();
    private boolean legacyCloseStarted;
    private boolean legacyCallbacksSealed;
    private volatile boolean legacyCloseFailed, legacyCaptureCleanupReturned;
    private final AtomicLong legacyFastNativeRuns = new AtomicLong();
    private final AtomicLong legacyFastReuses = new AtomicLong();
    private volatile StableFastInput stableFastInput;

    // The CPU detector verifies its entire prepared input and mapping before reuse.
    // Only consecutive settled observations can corroborate an unchanged view.
    record InputScope(long epoch, long document, int window, CaptureViewport projection) {}

    record StableFastInput(long first, long sequence, long generation, CaptureTimeReference capture,
            InputScope scope) {
        static StableFastInput next(StableFastInput previous, long sequence, long generation,
                CaptureTimeReference capture, boolean reused, InputScope scope) {
            boolean same = reused && previous != null && previous.sequence + 1 == sequence
                    && scope.equals(previous.scope)
                    && previous.generation == generation
                    && previous.capture.reportedUptimeMillis < capture.reportedUptimeMillis;
            return new StableFastInput(same ? previous.first : sequence, sequence, generation, capture, scope);
        }
    }
    private final AtomicReference<Bitmap> qualityReadback = new AtomicReference<>();
    private final InferenceBitmapPreparer.WindowReadback windowReadback =
            new InferenceBitmapPreparer.WindowReadback();
    private final AtomicLong sharedSrgbHardwareCopies = new AtomicLong();
    private final AtomicLong sharedSrgbReuses = new AtomicLong();
    private final AtomicLong sharedSrgbAliasCopies = new AtomicLong();
    private final PipelineMain main = new PipelineMain();
    private final class PipelineMain {
        boolean post(Runnable action) { return post(action, () -> {}); }
        boolean post(Runnable action, Runnable discarded) { return postDelayed(action, discarded, 0L); }
        boolean postDelayed(Runnable action, long delayMillis) { return postDelayed(action, () -> {}, delayMillis); }
        private boolean postDelayed(Runnable action, Runnable discarded, long delayMillis) {
            DeviceAccessibilityAttachment exact = managedAttachment;
            AccessibilityTaskQueues queues = pipelineCallbacks;
            return queues.post(callback -> osMain.postDelayed(callback, delayMillis), action,
                    exact == null ? action : () -> exact.postNormal(action, discarded));
        }
        void removeCallbacks(Runnable action) { pipelineCallbacks.removeCallbacks(action); }
        void removeMainThreadCallbacks(Runnable action) {
            pipelineCallbacks.removeCallbacks(action, osMain::removeCallbacks);
        }
        android.os.Looper getLooper() { return osMain.getLooper(); }
    }

    private final com.subhub.app.detection.PipelineIdlePolicy idlePolicy = new com.subhub.app.detection.PipelineIdlePolicy();
    private Runnable idleRetirement;
    private volatile long idleGeneration;
    private boolean powerReceiverRegistered;
    private android.content.BroadcastReceiver managedPowerReceiver;
    private android.content.SharedPreferences.OnSharedPreferenceChangeListener managedPreferences;
    private boolean managedPowerAttempted, managedPreferencesAttempted;
    private final java.util.Queue<DetectionEngine> failedVisualModels = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AccessibilityVisualRetirement visualRetirement = new AccessibilityVisualRetirement();
    private static volatile AccessibilityLegacyPipeline censorInstance;
    private com.subhub.app.censor.android.CensorScreenState censorScreen;
    private boolean screenSuspended;
    private long censorScreenGeneration;
    private volatile boolean screenRetirementFailed;
    private final android.content.BroadcastReceiver powerReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
            String action = intent.getAction();
            if (android.content.Intent.ACTION_SCREEN_OFF.equals(action)
                    || android.content.Intent.ACTION_SCREEN_ON.equals(action)
                    || android.content.Intent.ACTION_USER_PRESENT.equals(action)) {
                if (legacyParked) {
                    // Track the real power signal across a Demo handoff without resuming effects.
                    censorScreen.refresh(action);
                    return;
                }
                refreshCensorScreen(action);
                if (running) {
                    if (!productQualificationRoute && censorScreen.eligible()) syncForegroundFromActiveRoot(System.currentTimeMillis());
                    reevaluateRecognition();
                }
                return;
            }
            if (!android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(action) || !running) return;
            if (productQualificationRoute && Build.VERSION.SDK_INT >= 34) {
                if (productSession != null) productSession.powerPolicyChanged();
            } else {
                scheduleIdleRetirement();
                refreshDetectorPowerPolicy(inferenceWorker, true, false);
                refreshDetectorPowerPolicy(qualityInferenceWorker, false, false);
            }
        }
    };
    private boolean productQualificationRoute;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener listener =
            (preferences, key) -> {
                if (legacyParked) { legacySettingsChangedWhileParked = true; return; }
                if (DiagnosticsRepository.PREF_OVERLAY.equals(key)) {
                    refreshDiagnosticsOverlay();
                    return;
                }
                if (com.subhub.app.points.PointsFeaturePauses.REFRESH_KEY.equals(key)
                        || com.subhub.app.points.PointsFeaturePauses.CENSOR_REFRESH_KEY.equals(key)) {
                    if (productQualificationRoute
                            && com.subhub.app.points.PointsFeaturePauses.CENSOR_REFRESH_KEY.equals(key))
                        reloadProductSettings(key);
                    else main.post(() -> {
                        if (!running) return;
                        reevaluateRecognition();
                        reevaluateSubliminals();
                    });
                    return;
                }
                if (productQualificationRoute) reloadProductSettings(key);
                else reloadSettings();
            };
    private CensorLabCensorSession.Subscription labCensorSubscription;
    private int qualificationBoundPid = -1;
    private CensorProductSession productSession;
    private ScheduledExecutorService worker;
    private final RowMotionObserver rowMotionObserver = new RowMotionObserver();
    private CaptureGapProbe captureGapProbe;
    private java.io.File captureGapArmFile;
    private final VisualCameraShadow visualCameraShadow = new VisualCameraShadow();
    private PreparedFrameRecorder preparedFrameRecorder;
    private ChromeGeometryProbe chromeGeometryProbe;
    private boolean rowMotionShadow;
    private ScheduledExecutorService inferenceWorker;
    private ScheduledExecutorService qualityInferenceWorker;
    private ScheduledExecutorService textWorker;
    private ScheduledExecutorService ocrWorker;
    private ScheduledExecutorService scrollLookupWorker;
    private SerialOwnedLookup<PendingScrollEvent> scrollLookup;
    private final AtomicLong scrollLookupSequence = new AtomicLong();
    private final AtomicLong scrollInputGeneration = new AtomicLong();
    private static final int SCROLL_LOOKUP_CAPACITY = 32;
    private static final long SCROLL_LOOKUP_MAX_WAIT_MS = 1_500L;
    private volatile AsyncViewportAnchorSampler experimentalAnchorSampler;
    private LatestFrameBroker<AnchorPresentation> anchorPresenter;
    private final AtomicLong anchorSession = new AtomicLong();
    private long lastAnchorTelemetryUptime;
    private long anchorPresented, anchorDeliveryDrops;
    private volatile int anchorFrameIntervalMillis = 16;
    private final Runnable anchorTelemetry = new Runnable() {
        @Override public void run() {
            AsyncViewportAnchorSampler sampler = experimentalAnchorSampler;
            if (sampler == null) return;
            AsyncViewportAnchorSampler.Stats stats = sampler.stats();
            Log.i(TAG, "ANCHOR_ASYNC_STATS reads=" + stats.reads + " accepted=" + stats.accepted
                    + " slowDrops=" + stats.slowDrops + " invalidDrops=" + stats.invalidDrops
                    + " resets=" + stats.resets + " maxReadMs=" + stats.maxReadMs
                    + " rejectionCounts=" + stats.rejectionCounts
                    + " singleNodeBudgetDrops=" + stats.singleNodeBudgetDrops
                    + " aggregateBudgetDrops=" + stats.aggregateBudgetDrops
                    + " discoveryBudgetDrops=" + stats.discoveryBudgetDrops
                    + " maxNodeMs=" + stats.maxNodeMs
                    + " presented=" + anchorPresented + " deliveryDrops=" + anchorDeliveryDrops
                    + " mailboxDrops=" + (anchorPresenter == null ? 0 : anchorPresenter.droppedCount()));
            main.postDelayed(this, 1000L);
        }
    };
    private SettingsRepository settings;
    private StatsRepository stats;
    private volatile DetectionEngine detector;
    private volatile DetectionEngine fastDetector;
    // Accessed only by the serial FAST executor, alongside the session it describes.
    private DetectorConfig installedFastConfig;
    private volatile ObjectTracker tracker;
    private SmutTextClassifier smutTextClassifier;
    private AccessibilityTextSmutDetector accessibilityText;
    private volatile OcrTextSmutDetector screenshotText;
    private final TextDetectionStabilizer accessibilityTextStabilizer =
            new TextDetectionStabilizer();
    private final TextDetectionStabilizer ocrTextStabilizer = new TextDetectionStabilizer();
    private OcrSource ocrEvidenceSource; // Guarded by ocrTextStabilizer.
    private volatile OverlayController overlay;
    private volatile DetectorConfig detectorConfig;
    private volatile TextSmutConfig textSmutConfig;
    private volatile TextDetectionSnapshot cachedAccessibilityText = TextDetectionSnapshot.EMPTY;
    private volatile TextDetectionSnapshot cachedOcrText = TextDetectionSnapshot.EMPTY;
    private volatile boolean accessibilityTextCandidatesPresent;
    private volatile int latestCaptureWidth = 1;
    private volatile int latestCaptureHeight = 1;
    private volatile CaptureViewport latestProjection = CaptureViewport.FULL;
    private volatile long lastTextRefreshMillis;
    private final Object nativeTextCacheLock = new Object();
    private long nativeTextCacheRevision;
    private long accessibilityTextInvalidatedAtUptime;
    private volatile long lastOcrCompletionUptime;
    private volatile long lastMotionUptime;
    private volatile long lastInferenceUptime;
    private record PassiveWarmup(long screenGeneration, DetectorConfig config) {}
    private volatile PassiveWarmup passiveWarmup;
    private volatile long lastFastOverlayGeneration = Long.MIN_VALUE;
    private volatile long lastScrollDiagnosticUptime;
    private volatile long scrollTraceId;
    private volatile long scrollTraceStartedUptime;
    private volatile long lastScrollTraceEventUptime;
    private volatile long touchTraceId;
    private volatile long touchTraceStartedUptime;
    private volatile boolean touchInteractionActive;
    private String lastPublishedTextFingerprint = "";
    private long skippedUnchangedTextPublishes;
    private final Map<Integer, BBox> lastPublishedVisualBoxes = new HashMap<>();
    private volatile boolean overlayNeedsSourceFrame;
    private volatile String foregroundPackage = "";
    private volatile String guardForegroundPackage = "";
    private AccessibilityAppLimits limits;
    private PenanceManager penance;
    private final DwellInfractionTracker dwellTracker = new DwellInfractionTracker();
    // An OS accessibility connection is not authority to construct another owner's data.
    private CensorTapTracker tapTracker;
    private boolean deviceInitialized;
    private AccessibilityCensoredTaps censoredTaps;
    private String lastLaunchBlockedPackage = "";
    private long lastLaunchBlockedUptime;
    private HardcoreSettingsGuard hardcoreSettingsGuard;
    private ScrollFrameMotionEstimator motionEstimator;
    private SubliminalOverlayController subliminalOverlay;
    private final Runnable settledHardcoreGuardRefresh = () -> {
        hardcoreGuardRefreshQueued.set(false);
        refreshHardcoreSettingsGuard();
    };
    private final Runnable settledTextRefresh = this::requestTextRefresh;
    private final Runnable contentTextRefresh = () -> {
        contentTextRefreshScheduled.set(false);
        requestTextRefresh();
    };
    private final Runnable staleAccessibilityTextExpiry = () ->
            publishTextLane(captureEpoch.token(), "accessibility-expiry");
    private final Runnable staleOcrTextExpiry = () ->
            publishTextLane(captureEpoch.token(), "ocr-expiry");
    private final Runnable settledScrollTrace = () -> {
        long now = SystemClock.uptimeMillis();
        long idleMs = now - lastScrollTraceEventUptime;
        if (lastScrollTraceEventUptime > 0L && idleMs >= MOTION_SETTLE_MS && CensorLabLog.motionTracing()) {
            CensorLabLog.i(TAG, "SCROLL_IDLE id=" + scrollTraceId + " afterLastEventMs=" + idleMs
                    + " durationMs=" + (now - scrollTraceStartedUptime));
        }
    };
    // Main-confined. A managed continuation can outlive cancellation of its original Handler
    // relay, so a callback must still be the current one before it can touch the pipeline.
    private Runnable pendingTimerTick;
    private boolean timerTickExecuting, timerScreenEligible;
    private long timerTickRuns;

    private boolean timerTickEligible() {
        DeviceAccessibilityAttachment exact = managedAttachment;
        return running && !legacyParked && (exact == null || exact.active())
                && (timerScreenEligible || censorScreen.needsReconciliation());
    }

    private void scheduleTimerTick(long delayMillis) {
        if (pendingTimerTick != null || timerTickExecuting || !timerTickEligible()) return;
        Runnable callback = new Runnable() {
            @Override public void run() {
                if (BuildConfig.DEBUG) timerTickRuns++;
                if (pendingTimerTick != this) return;
                pendingTimerTick = null;
                timerTick();
            }
        };
        pendingTimerTick = callback;
        if (!main.postDelayed(callback, delayMillis)) pendingTimerTick = null;
    }

    private void cancelTimerTick() {
        Runnable callback = pendingTimerTick;
        pendingTimerTick = null;
        if (callback != null) main.removeMainThreadCallbacks(callback);
    }

    private void timerTick() {
        timerTickExecuting = true;
        try {
            if (!timerTickEligible()) return;
            if (!timerScreenEligible || !censorScreen.eligible()) {
                // The lock can change before its broadcast is handled. Retire the existing
                // screen effects at the observed boundary as well.
                refreshCensorScreen(null);
                if (!timerScreenEligible) return;
            }
            updateForegroundOnTick(System.currentTimeMillis());
            reevaluateSubliminals();
            refreshHardcoreSettingsGuard();
        } catch (RuntimeException error) {
            DiagnosticsRepository.fail(DIAGNOSTICS_MODE, error);
            Log.e(TAG, "Accessibility service tick failed", error);
        } finally {
            timerTickExecuting = false;
            scheduleTimerTick(1_000L);
        }
    }

    public static boolean isRunning() { AccessibilityLegacyPipeline p = censorInstance; return p != null && p.running; }
    public static boolean isRecognitionActive() { AccessibilityLegacyPipeline p = censorInstance; return p != null && p.recognitionActive; }
    public static boolean isCensorRuntimeActive() {
        AccessibilityLegacyPipeline service = censorInstance;
        return service != null && service.running && service.recognitionActive && !service.screenRetirementFailed
                && service.censorScreen != null && service.censorScreen.eligible();
    }
    static String observedCensorForeground() {
        AccessibilityLegacyPipeline service = censorInstance;
        if (service == null || !service.running || service.censorScreen == null || !service.censorScreen.eligible()) return "";
        try {
            ForegroundWindowResolver.Candidate observed = service.resolveLiveApplicationWindow();
            return observed == null ? "" : observed.packageName;
        } catch (RuntimeException unavailable) { return ""; }
    }

    private void refreshCensorScreen(String action) {
        if (censorScreen == null) return;
        boolean eligible = censorScreen.refreshAndCheckEligibility(action);
        timerScreenEligible = eligible;
        long generation = censorScreen.generation();
        boolean changed = censorScreenGeneration != generation;
        censorScreenGeneration = generation;
        if (!eligible || changed || action != null) {
            if (limits != null) limits.resetUsage();
        }
        // Capture the observed boundary before cancellation or native retirement can delay it.
        if (changed || action != null) durationChanged();
        if (!eligible) {
            if (!censorScreen.needsReconciliation()) cancelTimerTick();
            syncPopupParticipation( false);
            if (subliminalOverlay != null) subliminalOverlay.setEligible(false);
        }
        if (productQualificationRoute && Build.VERSION.SDK_INT >= 34 && productSession != null) productSession.screenStateChanged(action);
        if ((!eligible || changed) && !screenSuspended) {
            screenSuspended = true;
            deactivateRecognition();
            retireScreenWorkers();
        }
        if (eligible) {
            screenSuspended = false;
            scheduleTimerTick(0L);
        } else if (censorScreen.needsReconciliation()) {
            scheduleTimerTick(1_000L);
        }
    }
    private void durationChanged() {
        long wall = System.currentTimeMillis(), elapsed = SystemClock.elapsedRealtime();
        DeviceAccessibilityAttachment exact = managedAttachment;
        if (exact == null) {
            com.subhub.app.stats.DailyDurationRecorder.changed(wall, elapsed);
            return;
        }
        // Startup/end clock transitions belong to the backend lifecycle. NORMAL snapshots use
        // its immutable session stamp and statistics identity, never a later global DEVICE owner.
        if (!exact.active()) return;
        if (!exact.component.durationChanged(wall, elapsed)) {
            exact.postNormal(() -> {
                if (!exact.component.durationChanged(wall, elapsed))
                    throw new IllegalStateException("Nested DEVICE duration admission refused");
            }, () -> {});
        }
    }

    private void schedulePipelineInitialization() {
        schedulePipelineInitialization(false);
    }

    private void schedulePipelineInitialization(boolean keepTextTracks) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        long generation = censorScreen.generation();
        captureEpoch.enqueueStartup(worker, inferenceWorker,
                () -> running && !screenRetirementFailed && censorScreen.isCurrent(generation),
                startup -> initializePipeline(startup, generation, keepTextTracks));
    }

    private void retireScreenWorkers() {
        if (productQualificationRoute || worker == null || worker.isShutdown()) return;
        idleGeneration++;
        if (idleRetirement != null) main.removeCallbacks(idleRetirement);
        OcrTextSmutDetector retiredText = screenshotText; screenshotText = null;
        closeOcrDetector(retiredText); // Its lease defers SDK close until callbacks release pixels.
        // The capture barrier precedes each lane's retirement and any later wake initialization.
        worker.execute(() -> {
            inferenceWorker.execute(() -> retireScreenDetector(true));
            qualityInferenceWorker.execute(() -> retireScreenDetector(false));
        });
    }
    private void closeOcrDetector(OcrTextSmutDetector retired) {
        retiredOcr.removeIf(OcrTextSmutDetector::managedResourcesDrained);
        if (retired == null) return;
        retiredOcr.add(retired);
        retired.close();
    }
    private DetectionEngine detachVisualDetector(boolean fast) {
        DetectionEngine retired = fast ? fastDetector : detector;
        if (fast) {
            fastDetector = null;
            installedFastConfig = null;
            fastRaster.clear();
        } else {
            detector = null;
            qualityRaster.clear();
        }
        return retired;
    }

    private void closeVisualDetector(DetectionEngine retired) {
        if (retired == null) return;
        try { retired.close(); }
        catch (RuntimeException | Error failure) {
            failedVisualModels.add(retired);
            throw failure;
        }
    }

    private void retireScreenDetector(boolean fast) {
        try { closeVisualDetector(detachVisualDetector(fast)); }
        catch (RuntimeException | Error failure) { failVisualRetirement(failure); }
    }

    private void quarantineVisualDetector(DetectionEngine model, Throwable failure) {
        if (model != null) failedVisualModels.add(model);
        failVisualRetirement(failure);
    }

    private void failVisualRetirement(Throwable failure) {
        screenRetirementFailed = true;
        if (managedAttachment != null) managedAttachment.fail();
        DiagnosticsRepository.fail(DIAGNOSTICS_MODE, failure);
        Log.e(TAG, "Accessibility visual resources could not retire", failure);
        if (running) main.post(this::deactivateRecognition);
    }

    private void retireVisualWorkers() {
        DeviceAccessibilityAttachment exact = managedAttachment;
        visualRetirement.start(worker, () -> {
            // A screenshot callback may have passed its stale fence before running became false.
            // This barrier is before payload drain, since QUALITY may still own that payload.
            fastFrames.close();
            clearQualityBackfill();
        }, inferenceWorker, () -> closeVisualLane(exact, true),
                qualityInferenceWorker, () -> closeVisualLane(exact, false), this::failVisualRetirement);
    }

    private void closeVisualLane(DeviceAccessibilityAttachment exact, boolean fast) {
        Runnable close = () -> {
            try {
                if (!fast) qualityBackfillRunner.close();
            } finally {
                closeVisualDetector(detachVisualDetector(fast));
            }
        };
        try {
            if (exact == null) close.run(); else exact.cleanup(close);
        } finally {
            ScheduledExecutorService lane = fast ? inferenceWorker : qualityInferenceWorker;
            if (exact == null && lane != null) lane.shutdown();
        }
    }

    

    

    

    private void registerRuntimePreferences() {
        if (managedAttachment == null) { settings.preferences().registerOnSharedPreferenceChangeListener(listener); return; }
        DeviceAccessibilityAttachment exact = managedAttachment;
        managedPreferences = (preferences, key) -> exact.postNormal(
                () -> listener.onSharedPreferenceChanged(preferences, key), () -> {});
        managedPreferencesAttempted = true;
        settings.preferences().registerOnSharedPreferenceChangeListener(managedPreferences);
    }
    private CensorLabCensorSession.Subscription observeLab(Runnable action) {
        DeviceAccessibilityAttachment exact = managedAttachment;
        return exact == null ? CensorLabCensorSession.observe(() -> main.post(action))
                : CensorLabCensorSession.observe(() -> exact.postNormal(action, () -> {}));
    }

    private PopupStormManager popupManager() {
        PopupStormManager.ServiceParticipation exact = managedPopups == null ? legacyPopups : managedPopups;
        return exact == null ? null : exact.manager();
    }

    private void updatePopupTracks(List<TrackedObject> tracks, int width, int height) {
        PopupStormManager owner = popupManager();
        if (owner != null) owner.updateTrackedObjects(tracks, width, height);
    }

    private void clearPopupDetections() {
        PopupStormManager owner = popupManager();
        if (owner != null) owner.updateDetections(Collections.emptyList());
    }

    private void reloadPopupSettings() {
        PopupStormManager owner = popupManager();
        if (owner != null) owner.reloadSettings(host);
    }
    private void syncPopupParticipation(boolean eligible) {
        if (managedPopups != null) {
            managedPopups.setEligible(eligible);
            return;
        }
        if (legacyPopups != null && legacyPopups.independentResourcesDrained()) legacyPopups = null;
        if (settings.loadCaptureMethod() == com.subhub.app.settings.CaptureMethod.SCREEN_RECORDING
                && ScreenCaptureService.isRunning()) eligible = false;
        if (eligible && running && legacyPopups == null) {
            legacyPopups = PopupStormManager.get().startIndependentService(host, this);
        } else if (!eligible && legacyPopups != null) {
            PopupStormManager.get().retireIndependentService(legacyPopups);
        }
    }

    
    void attachManagedDevice(DeviceAccessibilityAttachment exact) {
        if (managedAttachment != null && managedAttachment != exact || deviceInitialized)
            throw new SecurityException("Accessibility service still owns an earlier pipeline");
        if (exact.request().plan.capturesPixels() && Build.VERSION.SDK_INT < 30
                || exact.request().connection.accessibility().service() != host)
            throw new SecurityException("Wrong screenshot source");
        managedAttachment = exact;
        managedModulesOnly = !exact.request().plan.capturesPixels();
        initializeDeviceRuntime();
    }
    void activateManagedDevice(DeviceAccessibilityAttachment exact) {
        if (managedAttachment != exact || exact.sealed()) return;
        if (exact.active() && launchBlockRuntimeCurrent()) com.subhub.app.fullaccess.LaunchBlocks.attach(this);
        reevaluateRecognition(); reevaluateSubliminals();
    }
    void detachLaunchBlocks() {
        com.subhub.app.fullaccess.LaunchBlocks.detach(this);
    }

    private boolean launchBlockRuntimeCurrent() {
        return running && host.isLaunchBlockConnectionActive() && !CensorLabCensorSession.isActive()
                && !com.subhub.app.security.DeviceRolePreferences.isDomWorkspace(host);
    }

    private boolean maybeEnforceLaunchBlock(AccessibilityEvent event) {
        if (event == null || !launchBlockRuntimeCurrent()) {
            detachLaunchBlocks();
            return false;
        }
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOWS_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return false;
        com.subhub.app.fullaccess.LaunchBlocks.attach(this);
        if (!com.subhub.app.fullaccess.LaunchBlocks.hasRules(this)) return false;
        String input = new AppModeManager(host).inputMethodPackage();
        String selected = limits.resolveUsageForegroundPackage(input);
        if (selected.isEmpty()) return false;
        long now = SystemClock.uptimeMillis();
        if (selected.equals(lastLaunchBlockedPackage) && now - lastLaunchBlockedUptime < 500) return false;
        lastLaunchBlockedPackage = "";
        boolean sent = com.subhub.app.fullaccess.LaunchBlocks.enforce(host, this, selected,
                () -> running && host.isLaunchBlockConnectionActive()
                        && (managedAttachment == null || managedAttachment.active())
                        && selected.equals(limits.resolveUsageForegroundPackage(input))
                        && host.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME));
        if (sent) {
            lastLaunchBlockedPackage = selected;
            lastLaunchBlockedUptime = now;
            Toast.makeText(host, com.subhub.app.R.string.full_access_app_launch_blocked,
                    Toast.LENGTH_SHORT).show();
        }
        return sent;
    }

    void deliverManagedEvent(DeviceAccessibilityAttachment exact, AccessibilityEvent event) {
        if (managedAttachment != exact || exact.sealed() || !deviceInitialized) return;
        if (maybeEnforceLaunchBlock(event)) return;
        refreshCensorScreen(null); handleAccessibilityEvent(event);
    }
    void sealManagedDevice(DeviceAccessibilityAttachment exact) {
        if (managedAttachment != exact) return;
        detachLaunchBlocks();
        running = false; recognitionActive = false; captureEpoch.endActivation();
        clearModelInputs();
        if (managedPopups != null) managedPopups.seal();
        if (hardcoreSettingsGuard != null) hardcoreSettingsGuard.seal();
    }

    void beginManagedDeviceClose(DeviceAccessibilityAttachment exact) {
        if (managedAttachment != exact) return; // Preparation-only attachment created no resources.
        if (managedCloseStarted) return;
        managedCloseStarted = true;
        if (censorInstance == this) censorInstance = null;
        screenshotScheduler.stop();
        nativeScreenshotRequests.seal(() -> { });
        screenshotOcrRequests.seal(() -> { });
        cancelTimerTick(); main.removeCallbacks(anchorTelemetry);
        main.removeCallbacks(settledHardcoreGuardRefresh); main.removeCallbacks(settledTextRefresh);
        main.removeCallbacks(contentTextRefresh); main.removeCallbacks(staleAccessibilityTextExpiry);
        main.removeCallbacks(staleOcrTextExpiry);
        main.removeCallbacks(settledScrollTrace);
        if (idleRetirement != null) main.removeCallbacks(idleRetirement);
        if (managedPowerAttempted) {
            host.getApplicationContext().unregisterReceiver(managedPowerReceiver); managedPowerAttempted = false;
        }
        if (managedPreferencesAttempted) {
            settings.preferences().unregisterOnSharedPreferenceChangeListener(managedPreferences); managedPreferencesAttempted = false;
        }
        if (labCensorSubscription != null) { labCensorSubscription.close(); labCensorSubscription = null; }
        nativeImageQualityOutputHook = null;
        if (Build.VERSION.SDK_INT >= 34) closeNativeImageSizeReader();
        if (scrollLookup != null) scrollLookup.close();
        stopExperimentalAnchorSampler();
        discardPendingInference(); clearQualityBackfill(); retireTextWorker();
        retireVisualWorkers();
        AccessibilityScenePresenter presenter = scenePresenter; scenePresenter = null;
        if (presenter != null) presenter.close();
        if (overlay != null) { retireOverlay(overlay); overlay = null; }
        if (productSession != null) {
            if (Build.VERSION.SDK_INT >= 30) productSession.close();
            else { exact.fail(); throw new IllegalStateException("Product resource on unsupported SDK"); }
        }
        OcrTextSmutDetector ocr = screenshotText; screenshotText = null; closeOcrDetector(ocr);
        if (managedPopups != null) managedPopups.closeFromFreshMainQueue();
        if (hardcoreSettingsGuard != null) hardcoreSettingsGuard.closeFromFreshMainQueue();
        if (subliminalOverlay != null) subliminalOverlay.close();
    }

    boolean managedDeviceResourcesDrained(DeviceAccessibilityAttachment exact) {
        // An attachment rejected before it became this service's owner constructed no resources.
        // Do not adopt or wait on another attachment's (or the compatibility pipeline's) state.
        if (managedAttachment != exact) return true;
        if (!managedCloseStarted || pipelineCallbacks.failed() || !visualRetirement.drained() || !textWorkerRetired()
                || screenRetirementFailed || !failedVisualModels.isEmpty()) return false;
        if (!retiredOverlaysDrained()) return false;
        for (OcrTextSmutDetector retired : retiredOcr) if (!retired.managedResourcesDrained()) return false;
        if (!nativeScreenshotRequests.drained() || !screenshotOcrRequests.drained()
                || pipelineCallbacks.outstanding() != 0) return false;
        if (scrollLookup != null && !scrollLookup.drained()) return false;
        if (Build.VERSION.SDK_INT >= 34 && nativeImageSizeReader != null
                && !nativeImageSizeReader.managedResourcesDrained()) return false;
        if (managedPopups != null && !managedPopups.managedResourcesDrained()) return false;
        if (hardcoreSettingsGuard != null && !hardcoreSettingsGuard.managedResourcesDrained()) return false;
        if (subliminalOverlay != null && !subliminalOverlay.managedResourcesDrained()) return false;
        if (productSession != null) {
            if (Build.VERSION.SDK_INT < 30) { exact.fail(); return false; }
            if (!productSession.managedResourcesDrained()) return false;
        }
        if (!managedBackStarted) {
            managedBackStarted = true;
            Runnable dispose = () -> {
              try { exact.cleanup(() -> {
                if (motionEstimator != null) { motionEstimator.close(); motionEstimator = null; }
                windowReadback.clear();
                fastRaster.clear();
                if (preparedFrameRecorder != null) { preparedFrameRecorder.close(); preparedFrameRecorder = null; }
                if (chromeGeometryProbe != null) { chromeGeometryProbe.close(); chromeGeometryProbe = null; }
                managedBackReturned = true;
              }); } catch (RuntimeException | Error uncertain) {
                exact.fail(); // FutureTask may swallow the exception; failed retirement stays owned.
                throw uncertain;
              }
            };
            // Close the frame readers on the capture worker after their borrowers return.
            if (worker == null) dispose.run(); else worker.execute(dispose);
            return false;
        }
        if (!managedBackReturned || !diagnosticCaptureRetired() || pipelineCallbacks.outstanding() != 0) return false;
        if (!managedCallbacksSealed) {
            managedCallbacksSealed = true; pipelineCallbacks.seal(() -> {});
            for (ScheduledExecutorService lane : ownedWorkerLanes) lane.shutdown();
        }
        if (!pipelineCallbacks.drained()) return false;
        for (ScheduledExecutorService lane : ownedWorkerLanes) if (!lane.isTerminated()) return false;
        return true;
    }

    /** Inactive integration seam: the future gateway selects this DEVICE path explicitly. */
    void initializeDeviceRuntime() {
        if (internal != null) throw new SecurityException("Owned pipeline cannot initialize DEVICE dependencies");
        if (deviceInitialized) return;
        if (!managedModulesOnly && Build.VERSION.SDK_INT < 30)
            throw new IllegalStateException("Screenshot capture requires API30");
        // Keep partial construction owned by this branch, never fall through into INTERNAL.
        deviceInitialized = true;
        tapTracker = CensorTapTracker.shared();
        MainThreadSampler.startIfArmed(host);
        settings = new SettingsRepository(host);
        censorScreen = new com.subhub.app.censor.android.CensorScreenState(host);
        timerScreenEligible = censorScreen.eligible();
        censorScreenGeneration = censorScreen.generation();
        censorInstance = this;
        android.content.IntentFilter powerFilter = new android.content.IntentFilter(
                android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        powerFilter.addAction(android.content.Intent.ACTION_SCREEN_OFF);
        powerFilter.addAction(android.content.Intent.ACTION_SCREEN_ON);
        powerFilter.addAction(android.content.Intent.ACTION_USER_PRESENT);
        if (managedAttachment == null) {
            androidx.core.content.ContextCompat.registerReceiver(host, powerReceiver, powerFilter,
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
            powerReceiverRegistered = true;
        } else {
            DeviceAccessibilityAttachment exact = managedAttachment;
            managedPowerReceiver = new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
                    String action = intent == null ? null : intent.getAction();
                    exact.postNormal(() -> powerReceiver.onReceive(host,
                            new android.content.Intent(action)), () -> {});
                }
            };
            managedPowerAttempted = true;
            androidx.core.content.ContextCompat.registerReceiver(host.getApplicationContext(), managedPowerReceiver, powerFilter,
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
        }
        stats = new StatsRepository(host);
        penance = new PenanceManager(host);
        censoredTaps = new AccessibilityCensoredTaps(host, penance, tapTracker);
        productQualificationRoute = managedAttachment != null && !managedModulesOnly && ProductCensorQualification.enabled(host);
        limits = new AccessibilityAppLimits(host, stats, this::suspendForAppLimit, !productQualificationRoute);
        if (managedAttachment == null) {
            hardcoreSettingsGuard = HardcoreSettingsGuard.forDeviceOwner(host);
            subliminalOverlay = new SubliminalOverlayController(host);
        } else {
            DeviceAccessibilityAttachment exact = managedAttachment;
            managedPopups = PopupStormManager.managedDevice(host, exact.request(), exact.component);
            hardcoreSettingsGuard = HardcoreSettingsGuard.managedDevice(host, exact.request(), exact.component);
            subliminalOverlay = new SubliminalOverlayController(host,
                    new com.subhub.app.subliminal.SubliminalSettingsRepository(host),
                    new SubliminalOverlayController.Effects() {
                        @Override public boolean run(Runnable effect) { return exact.component.normal(effect); }
                        @Override public void recordImpression() {
                            stats.recordSubliminalImpression(); new AchievementManager(host).checkAchievements(stats.load());
                        }
                        @Override public boolean revoked() { return exact.sealed(); }
                        @Override public void failed() { exact.fail(); }
                    });
        }
        configureAccessibilityCadence(settings.loadDetectorConfig());
        if (managedModulesOnly) {
            registerRuntimePreferences();
            running = true; durationChanged(); scheduleTimerTick(0L);
            return; // API26+ source modules only: no pixel/model/OCR/capture worker construction.
        }
        if (productQualificationRoute && Build.VERSION.SDK_INT >= 34) {
            qualificationBoundPid = Process.myPid();
            registerRuntimePreferences();
            running = true;
            connectProductQualification();
            durationChanged();
            scheduleTimerTick(0L);
            return; // No legacy model, text, motion, capture or lookup worker is initialized.
        }
        smutTextClassifier = new SmutTextClassifier(host);
        accessibilityText = new AccessibilityTextSmutDetector(smutTextClassifier);
        screenshotText = censorScreen.eligible() ? new OcrTextSmutDetector(smutTextClassifier) : null;
        motionEstimator = new ScrollFrameMotionEstimator();
        registerRuntimePreferences();
        running = true;
        durationChanged();

        worker = newScheduledWorker("SubHub-capture", Process.THREAD_PRIORITY_DISPLAY);
        rowMotionShadow = BuildConfig.DEBUG && host.getSharedPreferences("row_motion_experiment", android.content.Context.MODE_PRIVATE)
                .getBoolean("enabled", false);
        if (rowMotionShadow) preparedFrameRecorder = PreparedFrameRecorder.startIfArmed(host);
        captureGapProbe = null;
        captureGapArmFile = null;
        if (BuildConfig.DEBUG && (Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"))
                && host.getSharedPreferences("capture_gap_experiment", android.content.Context.MODE_PRIVATE).getBoolean("enabled", false)) {
            captureGapProbe = new CaptureGapProbe();
            captureGapArmFile = new java.io.File(host.getCacheDir(), "capture-gap-arm");
        }
        inferenceWorker = newScheduledWorker(
                "SubHub-fast-inference", Process.THREAD_PRIORITY_DISPLAY);
        qualityInferenceWorker = newScheduledWorker(
                "SubHub-quality-inference", Process.THREAD_PRIORITY_DEFAULT);
        textWorker = newScheduledWorker("SubHub-text", Process.THREAD_PRIORITY_BACKGROUND);
        ocrWorker = newScheduledWorker("SubHub-ocr", Process.THREAD_PRIORITY_BACKGROUND);
        scrollLookupWorker = newScheduledWorker("SubHub-scroll-owner", Process.THREAD_PRIORITY_DEFAULT);
        scrollLookup = new SerialOwnedLookup<>(SCROLL_LOOKUP_CAPACITY, scrollLookupWorker,
                this::resolveScrollLookup, pending -> {
                    traceScrollLookup(pending, "released", 0L);
                    pending.event.recycle();
                }, (pending, error) -> main.post(() -> recoverScrollLookupGap(pending, "lookup-failure")));
        if (censorScreen.eligible()) schedulePipelineInitialization();
        main.post(this::reevaluateRecognition);
        main.post(this::scheduleIdleRetirement);
        main.post(this::reevaluateSubliminals);
        labCensorSubscription = observeLab(() -> {
            if (!running || labCensorSubscription == null) return;
            // Detach usage at the session boundary; Lab must not count as normal Limits time.
            limits.resetUsage();
            resetLabScene();
            reevaluateRecognition();
            reevaluateSubliminals();
            dwellTracker.clear();
            tapTracker.clear();
        });
        scheduleTimerTick(0L);
        chromeGeometryProbe = ChromeGeometryProbe.startIfArmed(host);
    }

    @RequiresApi(34)
    private void connectProductQualification() {
        final long connection = com.subhub.app.diagnostics.ReplacementEngineTelemetry.nextConnection();
        productSession = ProductCensorQualification.connect(host, tapTracker, new CensorProductSession.Observer() {
            @Override public void nativeReadCostStarted(com.subhub.app.censor.engine.NativeReadCost.Start value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.nativeCostStart(connection, value));
            }
            @Override public void nativeReadCost(com.subhub.app.censor.engine.NativeReadCost value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.nativeCost(connection, value));
            }
            @Override public void nativeTextAccepted(com.subhub.app.censor.engine.NativeTextFrame value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.nativeRead(connection, value));
            }
            @Override public void trace(com.subhub.app.censor.engine.CensorEngine.Trace value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.trace(connection, value));
            }
            @Override public void scrollReceived(com.subhub.app.censor.engine.ScrollMotionLedger.Receipt value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.scroll(connection, value));
            }
            @Override public void posted(com.subhub.app.censor.android.SnapshotCensorSurface.Post value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.post(connection, value));
            }
            @Override public void foreground(AccessibilityWindowReader.Window window) {
                String packageName = window == null ? "" : window.packageName;
                acceptForegroundPackage(packageName, System.currentTimeMillis());
                activeApplicationWindowId.set(window == null ? -1 : window.id);
                guardForegroundPackage = packageName;
                syncProductParticipation();
            }
            @Override public void activeChanged(boolean active) {
                if (active && !limits.effectsAllowed()) {
                    if (productSession != null) productSession.stop();
                    return;
                }
                recognitionActive = active;
                durationChanged();
                if (active) DiagnosticsRepository.begin(DIAGNOSTICS_MODE, settings.loadDetectorConfig().getInferenceResolution());
                else DiagnosticsRepository.stop(DIAGNOSTICS_MODE);
            }
            @Override public void providerReady(SceneEngine.Lane lane, String provider, long millis) {
                if (lane == SceneEngine.Lane.FAST) {
                    DetectorConfig config = settings.loadDetectorConfig();
                    DiagnosticsRepository.ready(DIAGNOSTICS_MODE, provider, config.getModelFilename(), Math.min(320, config.getInferenceResolution()));
                }
            }
            @Override public void modelUnavailable(SceneEngine.Lane lane) {
                DiagnosticsRepository.fail(DIAGNOSTICS_MODE, new IllegalStateException("Replacement " + lane + " model unavailable"));
            }
            @Override public void sessionFailure(Throwable failure) { DiagnosticsRepository.fail(DIAGNOSTICS_MODE, failure); }
            @Override public void accounting(CensorProductSession.AccountingResult result) {
                if (result.status == CensorProductSession.AccountingStatus.UNACKNOWLEDGED
                        || result.status == CensorProductSession.AccountingStatus.UNCERTAIN) {
                    Log.w(TAG, "Replacement accounting quarantined phase=" + result.phase.name());
                }
            }
            @Override public void dwell(CensorProductSession.DwellResult result) {
                if (result.status == CensorProductSession.AccountingStatus.UNCERTAIN) {
                    Log.w(TAG, "Replacement dwell accounting quarantined");
                }
            }
        });
        labCensorSubscription = observeLab(() -> {
            if (!running || productSession == null) return;
            limits.resetUsage();
            dwellTracker.clear(); tapTracker.clear();
            productSession.ownershipChanged();
            syncProductParticipation(); reevaluateSubliminals();
        });
        productSession.request();
    }

    private void syncProductParticipation() {
        AppModeManager mode = new AppModeManager(host);
        syncPopupParticipation(
                foregroundEffectsEligible() && limits.effectsAllowed() && !HardcoreSettingsGuard.isSettingsPackage(foregroundPackage) && mode.shouldShowPopups(foregroundPackage));
    }

    /** Read-only native qualification assertion; field construction does not mean a legacy runtime started. */
    public boolean legacyCensorRuntimeAbsentForQualification() {
        return productQualificationRoute && worker == null && inferenceWorker == null && qualityInferenceWorker == null
                && textWorker == null && ocrWorker == null && scrollLookupWorker == null && scrollLookup == null
                && detector == null && fastDetector == null && tracker == null && smutTextClassifier == null
                && accessibilityText == null && screenshotText == null && motionEstimator == null && overlay == null
                && scenePresenter == null && experimentalAnchorSampler == null;
    }
    public int qualificationBoundPid() { return productQualificationRoute ? qualificationBoundPid : -1; }

    @RequiresApi(Build.VERSION_CODES.R)
    private void initializePipeline(CaptureEpoch.Startup startup, long screenGeneration,
            boolean keepTextTracks) {
        if (!startupCurrent(startup, screenGeneration)
                || !initializing.compareAndSet(false, true)) return;
        try {
            DetectorConfig config = settings.loadDetectorConfig();
            boolean mediaEnabled = !config.getEnabledCategories().isEmpty();
            if (!recognitionActive && (!mediaEnabled || config.getInferenceThreads() < 4 || powerSaveEnabled())) return;
            DetectorConfig fastConfig = fastDetectorConfig(config);
            TextSmutConfig text = settings.loadTextSmutConfig();
            if (!startupCurrent(startup, screenGeneration)) return;
            detectorConfig = config;
            textSmutConfig = text;
            // The new object revokes scans already queued during passive warmup.
            textDemand.request();
            warmTextModels(config);
            if (!startupEligible(startup, screenGeneration)) return;
            qualityConcurrencyGovernor.reset();
            DetectorConfig trackerConfig = accessibilityTrackerConfig(config);
            if (tracker == null) tracker = new ObjectTracker(trackerConfig);
            else tracker.setConfig(trackerConfig);
            if (!keepTextTracks) tracker.clear();
            // The serial inference worker owns startup and consumes the latest prepared frame
            // only after initialization returns. The capture worker can acquire it meanwhile.
            boolean earlyCapture = mediaEnabled && recognitionActive && !keepTextTracks;
            if (mediaEnabled && !recognitionActive && !keepTextTracks) {
                passiveWarmup = new PassiveWarmup(screenGeneration, config);
            }
            if (earlyCapture) {
                if (managedAttachment != null) {
                    // Managed publication requires a main-thread NORMAL grant.
                    main.post(() -> {
                        if (startupReady(startup, screenGeneration)) beginVisualCapture(config);
                    });
                } else if (startupReady(startup, screenGeneration)) {
                    // Window attachment already committed. Do not wait for the UI thread's
                    // first surface traversal before dispatching to the capture worker.
                    synchronized (screenshotScheduler) {
                        // A stop can race the blocking lock-screen sample above. Recheck
                        // ownership under the same monitor that stops the scheduler.
                        if (running && recognitionActive && !screenRetirementFailed
                                && captureEpoch.ownsStartup(startup)
                                && censorScreen.generation() == screenGeneration) beginVisualCapture(config);
                    }
                }
            }
            if (!startupCurrent(startup, screenGeneration)) return;
            if (mediaEnabled) initializeFastModel(config, fastConfig, startup.session());
            if (!startupEligible(startup, screenGeneration)) return;
            if (!recognitionActive) {
                Log.i(TAG, "Fast detector prewarmed; capture remains asleep");
                return;
            }
            String provider = mediaEnabled ? fastDetector.getActiveProvider() : "",
                    model = mediaEnabled ? fastDetector.getActiveModel() : "";
            main.post(() -> {
                if (!startupReady(startup, screenGeneration)) return;
                if (!earlyCapture) DiagnosticsRepository.begin(DIAGNOSTICS_MODE, config.getInferenceResolution());
                DiagnosticsRepository.ready(DIAGNOSTICS_MODE, provider, model, fastConfig.getInferenceResolution());
                if (!earlyCapture) screenshotScheduler.start();
            });
        } catch (Exception | Error error) {
            if (error instanceof Error || DetectionEngine.resourceCleanupFailed(error)) {
                quarantineVisualDetector(detachVisualDetector(true), error);
            } else {
                retireScreenDetector(true);
            }
            tracker = null;
            if (recognitionActive) DiagnosticsRepository.fail(DIAGNOSTICS_MODE, error);
            Log.e(TAG, "Could not initialize accessibility capture", error);
            main.post(() -> {
                if (startupReady(startup, screenGeneration)) deactivateRecognition();
            });
        } finally {
            passiveWarmup = null;
            initializing.set(false);
        }
    }

    private boolean startupCurrent(CaptureEpoch.Startup startup, long screenGeneration) {
        return running && !screenRetirementFailed && captureEpoch.ownsStartup(startup)
                && censorScreen.generation() == screenGeneration;
    }

    private boolean startupEligible(CaptureEpoch.Startup startup, long screenGeneration) {
        return startupCurrent(startup, screenGeneration) && censorScreen.isCurrent(screenGeneration)
                && startupCurrent(startup, screenGeneration);
    }

    private boolean startupReady(CaptureEpoch.Startup startup, long screenGeneration) {
        return recognitionActive && startupEligible(startup, screenGeneration);
    }

    // Activation and model readiness can race. Only one can start the scheduler,
    // preserving an in-flight foreground lookup or dispatch.
    private void beginVisualCapture(DetectorConfig config) {
        if (screenshotScheduler.startIfInactive()) {
            DiagnosticsRepository.begin(DIAGNOSTICS_MODE, config.getInferenceResolution());
        }
    }

    private void initializeFastModel(DetectorConfig config, DetectorConfig fastConfig, long startupSession)
            throws Exception {
        long fastInitStarted = SystemClock.uptimeMillis();
        Log.i(TAG, "STARTUP session=" + startupSession
                + " phase=fast-init-begin uptimeMs=" + fastInitStarted);
        if (fastDetector == null) {
            fastDetector = createDetector(fastConfig, true);
            if (usesAtomicScenePipeline(config)) {
                try {
                    // The CPU fast lane leaves the 512px quality lane free to use NNAPI.
                    fastDetector.initializeForProvider("CPU");
                } catch (Exception cpuUnavailable) {
                    if (DetectionEngine.resourceCleanupFailed(cpuUnavailable)) throw cpuUnavailable;
                    Log.w(TAG, "Dedicated CPU fast topology unavailable; benchmarking fallback", cpuUnavailable);
                    fastDetector.initialize();
                }
            } else {
                fastDetector.initialize();
            }
        } else {
            fastDetector.setConfig(fastConfig);
        }
        fastDetector.refreshPowerPolicy();
        installedFastConfig = config;
        Log.i(TAG, "STARTUP session=" + startupSession + " phase=fast-init-end durationMs="
                + (SystemClock.uptimeMillis() - fastInitStarted)
                + " uptimeMs=" + SystemClock.uptimeMillis() + " provider=" + fastDetector.getActiveProvider());
    }

    private void scheduleQualityDetectorInitialization(DetectorConfig requestedConfig) {
        ScheduledExecutorService qualityWorker = qualityInferenceWorker;
        if (!running || screenRetirementFailed || !censorScreen.eligible() || requestedConfig == null || !usesAtomicScenePipeline(requestedConfig)
                || qualityWorker == null
                || qualityWorker.isShutdown()
                || !qualityInitializing.compareAndSet(false, true)) return;
        try {
            long generation = censorScreen.generation();
            long epoch = captureEpoch.token();
            worker.execute(() -> qualityWorker.execute(() -> {
                if (censorScreen.isCurrent(generation) && isCurrentCapture(epoch)) {
                    initializeQualityDetector(requestedConfig, epoch);
                }
                else qualityInitializing.set(false);
            }));
        } catch (RejectedExecutionException rejected) {
            qualityInitializing.set(false);
            Log.i(TAG, "QUALITY_ENGINE_SKIP reason=executor-shutdown");
        }
    }

    /** Warms optional refinement without holding time-to-first-censor behind provider setup. */
    private void initializeQualityDetector(DetectorConfig requestedConfig, long epoch) {
        if (screenRetirementFailed || !isCurrentCapture(epoch)) { qualityInitializing.set(false); return; }
        if (!usesAtomicScenePipeline(detectorConfig)) { qualityInitializing.set(false); return; }
        long screenGeneration = censorScreen.generation();
        optionalInferenceLock.lock();
        DetectionEngine candidate = null;
        long startupSession = captureEpoch.activation();
        long started = SystemClock.uptimeMillis();
        Log.i(TAG, "STARTUP session=" + startupSession
                + " phase=quality-init-begin uptimeMs=" + started);
        try {
            DetectionEngine current = detector;
            if (current != null) {
                current.setConfig(qualityDetectorConfig(requestedConfig));
                Log.i(TAG, "STARTUP session=" + startupSession
                        + " phase=quality-init-end durationMs="
                        + (SystemClock.uptimeMillis() - started)
                        + " uptimeMs=" + SystemClock.uptimeMillis() + " reused=true");
                return;
            }
            candidate = createDetector(qualityDetectorConfig(requestedConfig), false);
            DetectionEngine realtime = fastDetector;
            candidate.initializeWithoutBenchmark(
                    realtime == null ? "CPU" : realtime.getActiveProvider());
            if (screenRetirementFailed || !isCurrentCapture(epoch)
                    || !censorScreen.isCurrent(screenGeneration)) return;
            DetectorConfig latestConfig = detectorConfig;
            if (!running || !censorScreen.isCurrent(screenGeneration) || !usesAtomicScenePipeline(latestConfig)) return;
            candidate.setConfig(qualityDetectorConfig(latestConfig));
            detector = candidate;
            candidate = null;
            qualityConcurrencyGovernor.reset();
            qualityBackfillRunner.resetPolicyState();
            Log.i(TAG, "QUALITY_ENGINE_READY provider=" + detector.getActiveProvider()
                    + " model=" + detector.getActiveModel()
                    + " fastFrames=" + fastSubmissionSequence.get()
                    + " initMs=" + (SystemClock.uptimeMillis() - started));
            Log.i(TAG, "STARTUP session=" + startupSession
                    + " phase=quality-init-end durationMs="
                    + (SystemClock.uptimeMillis() - started)
                    + " uptimeMs=" + SystemClock.uptimeMillis());
        } catch (Exception | Error error) {
            if (error instanceof Error || DetectionEngine.resourceCleanupFailed(error)) {
                quarantineVisualDetector(candidate != null ? candidate : detachVisualDetector(false), error);
                candidate = null;
            }
            Log.w(TAG, "Quality refinement will remain unavailable", error);
        } finally {
            try {
                closeVisualDetector(candidate);
            } catch (RuntimeException | Error failure) {
                failVisualRetirement(failure);
            } finally {
                qualityInitializing.set(false);
                releaseOptionalInferenceResource();
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private void requestScreenshot() {
        if (!running || !recognitionActive || !censorScreen.eligible()) return;
        long requestUptime = SystemClock.uptimeMillis();
        if (captureGapProbe != null) {
            boolean armed = captureGapProbe.awaitingArm() && !screenshotScheduler.inFlight()
                    && captureGapArmFile.isFile() && captureGapArmFile.delete();
            CaptureGapProbe.Action action = captureGapProbe.poll(requestUptime, armed);
            if (action == CaptureGapProbe.Action.START || action == CaptureGapProbe.Action.END) {
                CensorLabLog.i(TAG, "CAPTURE_GAP phase="
                        + (action == CaptureGapProbe.Action.START ? "start" : "end")
                        + " nowMs=" + requestUptime + " untilMs=" + captureGapProbe.deadline());
            }
            if (action == CaptureGapProbe.Action.START || action == CaptureGapProbe.Action.WAIT) {
                traceCaptureAdmission("defer", 0L, "intentional-gap");
                wakeCaptureAt(captureGapProbe.deadline());
                return;
            }
        }
        if (requestUptime < screenshotScheduler.nextEligibleMillis()) {
            traceCaptureAdmission("defer", 0L,
                    requestUptime < screenshotScheduler.retryNotBeforeMillis()
                            ? "retry-backoff" : "platform-spacing");
            wakeCaptureAt(screenshotScheduler.nextEligibleMillis());
            return;
        }
        boolean concurrentQuality = concurrentQualityAllowed(requestUptime);
        long reservedUntil = qualitySchedule.reservation().until();
        if (!concurrentQuality && qualityBackfillRunner.circuitAllows(requestUptime)
                && QualitySchedule.shouldReserveQualityTick(
                requestUptime, lastMotionUptime, reservedUntil,
                qualityBackfillRunner.pendingCount() > 0 || qualityInferenceDraining.get(),
                textRefreshRunning.get(), qualityInferenceExecuting.get())) {
            CensorLabLog.i(TAG, "QUALITY_WINDOW action=reserve-quality activeMs=0"
                    + " remainingMs=" + Math.max(0L,
                            reservedUntil - requestUptime)
                    + " pending=" + qualityBackfillRunner.pendingCount());
            scheduleQualityInference();
            traceCaptureAdmission("defer", 0L, "quality-reservation");
            wakeCaptureAt(qualitySchedule.reservation().until());
            return;
        }
        long qualityActiveMs = inferenceGate.qualityActiveMs(System.nanoTime());
        if (!concurrentQuality
                && shouldPreemptQualityForCapture(inferenceGate.isQualityActive())) {
            Log.i(TAG, "QUALITY_WINDOW action=yield-quality activeMs=" + qualityActiveMs);
            preemptQualityInference("fast-capture-due");
        }
        long requestId = screenshotScheduler.acquire(requestUptime);
        if (requestId == 0L) {
            traceCaptureAdmission("busy", 0L, "in-flight-or-stopped");
            return;
        }
        traceCaptureStage(requestUptime, "accepted");
        DeviceAccessibilityAttachment requestAttachment = managedAttachment;
        boolean sdkInvocationAttempted = false;
        try {
            long requestedEpoch = captureEpoch.token();
            boolean requestedLabCensor = CensorLabCensorSession.isActive();
            ForegroundWindowResolver.Candidate liveWindow = resolveLiveApplicationWindow();
            int activeWindowId = liveWindow == null ? -1 : liveWindow.windowId;
            String livePackage = liveWindow == null ? "" : liveWindow.packageName;
            if (activeWindowId >= 0 && livePackage.equals(foregroundPackage)) {
                acceptApplicationWindow(activeWindowId);
                ensureProvisionalScrollSurface(livePackage, activeWindowId);
            }
            AppModeManager mode = new AppModeManager(host);
            if (AppModePolicy.shouldAcceptLiveForegroundPackage(
                    livePackage, mode.inputMethodPackage())
                    && !livePackage.equals(foregroundPackage)) {
                String confirmedPackage = livePackage;
                main.post(() -> acceptForegroundPackage(
                        confirmedPackage, System.currentTimeMillis()));
                traceCaptureAdmission("defer", requestId, "foreground-change");
                finishScreenshotRequest(requestId,
                        SystemClock.uptimeMillis() + AccessibilityCaptureScheduler.PLATFORM_INTERVAL_MS);
                return;
            }
            CaptureCamera.Request request = bindCapture(requestedEpoch, activeWindowId, requestUptime);
            long requestedDocumentEpoch = request.document();
            boolean captureWindow = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && activeWindowId >= 0;
            DetectorConfig currentConfig = detectorConfig;
            boolean imageCandidate = captureWindow && Build.VERSION.SDK_INT >= 34
                    && !livePackage.isEmpty() && currentConfig != null && !currentConfig.getEnabledCategories().isEmpty();
            NativeImageSizeSnapshot.Source imageSource = imageCandidate ? new NativeImageSizeSnapshot.Source(
                    this, currentConfig, requestedEpoch, requestedDocumentEpoch,
                    nativeImageContentGeneration.get(), request.baseline().generation()) : null;
            NativeImageSizeSnapshot imageBefore = imageSource != null && Build.VERSION.SDK_INT >= 34
                    ? readNativeImageSize(imageSource, livePackage, activeWindowId) : null;
            long imageDispatchMs = imageSource == null ? 0L : SystemClock.uptimeMillis();
            if (!running || !recognitionActive || !isCurrentCapture(requestedEpoch)
                    || !request.matches(captureEpoch.token(), visualDocumentEpoch.get(), activeApplicationWindowId.get())
                    || !screenshotScheduler.dispatched(requestId, SystemClock.uptimeMillis())) {
                finishScreenshotRequest(requestId);
                return;
            }
            AccessibilityScreenshotLease lease = AccessibilityScreenshotLease.begin(nativeScreenshotRequests);
            if (lease == null) {
                finishScreenshotRequest(requestId);
                return;
            }
            java.util.function.Consumer<HardwareBuffer> releaseBuffer = value -> {
                value.close();
                lease.bufferReleased();
            };
            AccessibilityService.TakeScreenshotCallback callback = new AccessibilityService.TakeScreenshotCallback() {
                @Override
                public void onSuccess(AccessibilityService.ScreenshotResult result) {
                    traceCaptureStage(requestUptime, "callback-success");
                    try {
                        // A late native result belongs to this captured attachment, never whatever
                        // owner the still-bound OS service may select next. Discard the SDK resource
                        // only after its actual close returns; terminal accounting stays in finally.
                        if (!lease.current() || requestAttachment != null && requestAttachment.sealed()) {
                            try { releaseBuffer.accept(result.getHardwareBuffer()); }
                            catch (RuntimeException | Error uncertain) {
                                if (requestAttachment != null) requestAttachment.fail();
                                throw uncertain;
                            }
                            return;
                        }
                        process(result, captureWindow, releaseBuffer, request, requestId, requestedLabCensor,
                                liveWindow, imageSource, imageBefore, imageDispatchMs,
                                imageSource == null ? 0L : SystemClock.uptimeMillis());
                    } finally {
                        traceCaptureStage(requestUptime, "callback-exit");
                        lease.callbackReturned();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    try {
                    if (!lease.current() || requestAttachment != null && requestAttachment.sealed()) return;
                    traceCaptureStage(requestUptime, "callback-failure-" + errorCode);
                    if (errorCode != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        DiagnosticsRepository.failCode(
                                DIAGNOSTICS_MODE, "Screenshot error", errorCode);
                        Log.w(TAG, "Accessibility screenshot failed with code " + errorCode);
                    }
                    traceCaptureAdmission("failure", requestId, "platform-" + errorCode);
                    finishScreenshotRequest(requestId);
                    } finally {
                        lease.bufferReleased(); // The platform returned a failure without a result buffer.
                        lease.callbackReturned();
                    }
                }
            };
            // Android 14+ can capture the foreground app window directly. Unlike a display capture,
            // this excludes SubHub's own accessibility overlay, so a censor stays continuously visible
            // without becoming part of the next detector input.
            java.util.concurrent.Executor callbackWorker = worker;
            // Keep the original queue and lifetime. Record SDK submission separately from
            // worker entry, including failures where no screenshot timestamp is available.
            java.util.concurrent.Executor delivery = BuildConfig.DEBUG ? task -> {
                long submitted = SystemClock.uptimeMillis();
                callbackWorker.execute(() -> {
                    try { traceCaptureStage(requestUptime, "callback-submitted", submitted); }
                    finally { task.run(); }
                });
            } : callbackWorker;
            traceCaptureStage(requestUptime, "dispatch");
            // An ambiguous SDK throw cannot discharge the lease. Only the actual callback and
            // buffer close can release it, including a payload transferred to QUALITY.
            sdkInvocationAttempted = true;
            try {
                if (captureWindow && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    host.takeScreenshotOfWindow(activeWindowId, delivery, callback);
                } else {
                    host.takeScreenshot(Display.DEFAULT_DISPLAY, delivery, callback);
                }
            } finally {
                // Callbacks use this same queued worker, so ownership is still held here. Retain
                // spacing from the API return even if Binder was slow or the call threw synchronously.
                screenshotScheduler.dispatchReturned(requestId, SystemClock.uptimeMillis());
                traceCaptureAdmission("dispatch", requestId, "api-return");
            }
        } catch (RuntimeException error) {
            if (requestAttachment != null && sdkInvocationAttempted) {
                // Binder may have accepted this request before throwing. Neither a scheduler reset
                // nor another capture can prove that old SDK callback/resource was never admitted.
                // Seal and retain the exact request until a real terminal callback; no blind retry.
                requestAttachment.requestStopAfterUncertainCapture();
                Log.w(TAG, "Accessibility screenshot dispatch outcome uncertain", error);
                return;
            }
            // Preserve compatibility recovery for legacy dispatch and proved pre-invocation failure.
            DiagnosticsRepository.fail(DIAGNOSTICS_MODE, error);
            Log.w(TAG, "Could not dispatch accessibility screenshot", error);
            traceCaptureAdmission("failure", requestId, "dispatch-exception");
            finishScreenshotRequest(requestId,
                    SystemClock.uptimeMillis() + AccessibilityCaptureScheduler.PLATFORM_INTERVAL_MS);
        }
    }

    private static void traceCaptureStage(long requestUptime, String stage) {
        if (BuildConfig.DEBUG) traceCaptureStage(requestUptime, stage, SystemClock.uptimeMillis());
    }

    private static void traceCaptureStage(long requestUptime, String stage, long now) {
        CensorLabLog.i(TAG, "CAPTURE_SPAN id=" + requestUptime + " stage=" + stage
                + " uptimeMs=" + now + " requestAgeMs=" + (now - requestUptime));
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private void process(
            AccessibilityService.ScreenshotResult result,
            boolean captureWindow,
            java.util.function.Consumer<HardwareBuffer> releaseBuffer,
            CaptureCamera.Request request,
            long screenshotRequestId,
            boolean requestedLabCensor,
            ForegroundWindowResolver.Candidate captureOwner,
            NativeImageSizeSnapshot.Source imageSource,
            NativeImageSizeSnapshot imageBefore,
            long imageDispatchMs,
            long imageCallbackMs) {
        Bitmap wrapped = null;
        Bitmap frame = null;
        long requestedEpoch = request.epoch();
        long requestedDocumentEpoch = request.document();
        // Bind before checking the document. Visual-only retirement may change the visual
        // epoch without invalidating the text in this screenshot.
        long requestedTextScene = textSceneGeneration.get();
        int requestedWindowId = request.window();
        long requestedAtUptimeMillis = request.admittedAt();
        Bitmap textOnlyFrame = null;
        InferenceBitmapPreparer.SharedSrgbReadback sharedReadback = null;
        HardwareBuffer buffer = result.getHardwareBuffer();
        boolean releaseLocally = true;
        try {
            if (!isCurrentCapture(requestedEpoch)
                    || !request.matches(captureEpoch.token(), visualDocumentEpoch.get(), activeApplicationWindowId.get())) return;
            if (buffer == null) return;
            int pixelWidth = buffer.getWidth(), pixelHeight = buffer.getHeight();
            CaptureTimeReference captureTime = CaptureTimeReference.accessibility(captureWindow,
                    requestedAtUptimeMillis, result.getTimestamp(), SystemClock.uptimeMillis());
            if (BuildConfig.DEBUG) {
                CensorLabLog.i(TAG, "CAPTURE_TIME id=" + requestedAtUptimeMillis
                        + " kind=" + captureTime.kind
                        + " requestMs=" + captureTime.requestUptimeMillis
                        + " reportedMs=" + captureTime.reportedUptimeMillis
                        + " callbackMs=" + captureTime.callbackUptimeMillis
                        + " valid=" + captureTime.valid
                        + " pixelTimeKnown=" + captureTime.pixelTimeKnown());
            }
            CaptureScrollTimeline.Phase capturePhase = resolveCapturePhase(request, captureTime);
            if (capturePhase == null) return;
            long sourceScrollX = capturePhase.scrollX;
            long sourceScrollY = capturePhase.scrollY;
            CaptureViewport projection = CaptureViewport.FULL;
            if (captureWindow && Build.VERSION.SDK_INT >= 34) {
                Rect display = screenBounds();
                projection = CaptureViewport.window(captureOwner, requestedWindowId, foregroundPackage,
                        pixelWidth, pixelHeight, display.width(), display.height(),
                        () -> AccessibilityDeviceWindows.samePlacement(host, captureOwner));
                if (projection == null || !request.matches(captureEpoch.token(),
                        visualDocumentEpoch.get(), activeApplicationWindowId.get())) {
                    // The callback still owns the buffer. Its finally block returns the lease
                    // and schedules the next eligible acquisition without moving old geometry.
                    CensorLabLog.i(TAG, "Discarded screenshot with unconfirmed window placement");
                    return;
                }
            }
            synchronized (cameraState) {
                latestCaptureWidth = pixelWidth;
                latestCaptureHeight = pixelHeight;
                latestProjection = projection;
            }
            DetectorConfig currentConfig = detectorConfig;
            if (imageSource != null && currentConfig != null && !currentConfig.getEnabledCategories().isEmpty()) {
                NativeImageSizePolicy.Capture imageCapture = new NativeImageSizePolicy.Capture(
                        imageBefore == null ? null : imageBefore.scope, screenshotRequestId,
                        imageDispatchMs, imageCallbackMs, pixelWidth, pixelHeight,
                        captureWindow, imageBefore != null && imageBefore.completeReportedTree()
                                && nativeImageSourceCurrent(imageSource, requestedWindowId));
                NativeImageSizePolicy.Result imageAdmission =
                        NativeImageSizePolicy.analysisRequiredBeforeConfirmation(imageBefore, imageCapture, 1000L);
                NativeImageSizeSnapshot imageAfter = null;
                if (imageAdmission == null) {
                    if (captureWindow && Build.VERSION.SDK_INT >= 34) {
                        imageAfter = readNativeImageSize(imageSource, foregroundPackage, requestedWindowId);
                    }
                    imageAdmission = NativeImageSizePolicy.evaluate(imageBefore, imageCapture, imageAfter, 1000L);
                }
                if (imageAdmission.reason == NativeImageSizePolicy.Reason.RASTER_UNKNOWN
                        || !imageAdmission.requiresImageAnalysis()) {
                    wrapped = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                    if (wrapped == null) return;
                }
                if (imageAdmission.reason == NativeImageSizePolicy.Reason.RASTER_UNKNOWN) {
                    if (captureWindow && captureTime.valid && !requestedLabCensor
                            && mayShareCpuReadback(imageSource, requestedWindowId)) {
                        sharedReadback = InferenceBitmapPreparer.shareSrgbReadback(wrapped);
                    }
                    NativeImageRasterWitness.Raster raster = nativeImageRaster(wrapped, sharedReadback);
                    imageAdmission = NativeImageSizePolicy.evaluate(imageBefore,
                            new NativeImageSizePolicy.Capture(imageBefore == null ? null : imageBefore.scope, screenshotRequestId,
                                    imageDispatchMs, imageCallbackMs, pixelWidth, pixelHeight,
                                    captureWindow, nativeImageSourceCurrent(imageSource, requestedWindowId)),
                            imageAfter, 1000L, raster);
                }
                nativeImageDecision = imageAdmission;
                nativeImageDecisions.incrementAndGet();
                CensorLabLog.i(TAG, "NATIVE_IMAGE_SIZE schema=1 request=" + screenshotRequestId
                        + " epoch=" + requestedEpoch + " decision=" + imageAdmission.decision
                        + " reason=" + imageAdmission.reason + " images=" + imageAdmission.imageCount
                        + " minimum=" + imageAdmission.minimumSourceSide
                        + " before=" + (imageBefore == null ? 0 : imageBefore.readId)
                        + " after=" + (imageAfter == null ? 0 : imageAfter.readId)
                        + " beforeStatus=" + (imageBefore == null ? "ABSENT" : imageBefore.status)
                        + " afterStatus=" + (imageAfter == null ? "ABSENT" : imageAfter.status)
                        + " content=" + imageSource.contentGeneration);
                if (!imageAdmission.requiresImageAnalysis()) {
                    if (overlayNeedsSourceFrame) {
                        InferenceBitmapPreparer.Prepared textPrepared = InferenceBitmapPreparer.prepare(wrapped,
                                fastInferenceFrameResolution(currentConfig, fastDetector != null, true), true,
                                sharedReadback != null && mayShareCpuReadback(imageSource, requestedWindowId)
                                        ? sharedReadback : null);
                        if (textPrepared != null) textOnlyFrame = textPrepared.bitmap;
                    }
                    long textDocument = !overlayNeedsSourceFrame || textOnlyFrame != null
                            ? retireBelowMinimumVisuals(imageSource, requestedWindowId) : -1L;
                    if (textDocument >= 0L) {
                        if (!updateBelowMinimumTextTracks(imageSource, requestedWindowId, textDocument,
                                pixelWidth, pixelHeight, requestedLabCensor)) return;
                        Bitmap textPixels = textOnlyFrame;
                        textOnlyFrame = null; // Publisher owns pixels before attempting a queued handoff.
                        publishBelowMinimumFrame(imageSource, requestedWindowId, textDocument,
                                projection.alignEffect(textPixels),
                                pixelWidth, pixelHeight, sourceScrollX, sourceScrollY,
                                capturePhase.screenshotUptimeMillis, !capturePhase.phaseUncertain, requestedLabCensor);
                        maybeRequestOcr(wrapped, sharedReadback, requestedAtUptimeMillis,
                                requestedEpoch, requestedTextScene, sourceScrollX, sourceScrollY,
                                imageSource.motionGeneration, currentConfig, projection,
                                nativeImageOcrReadiness.ready(imageSource, fastSubmissionSequence.get(), requestedWindowId));
                        requestTextRefresh();
                        publishTextLane(requestedEpoch, "below-minimum-image", imageSource.motionGeneration, requestedTextScene);
                        return;
                    }
                    // Metadata changed between evaluation and the retirement lock: analyze normally.
                }
            }
            if (nativeImageTextOnly) {
                nativeImageTextOnly = false;
                nativeImageOcrReadiness.clear();
            }
            boolean continuousMotionInference = usesContinuousMotionInference(currentConfig);
            long sampledGeneration = capturePhase.motionGeneration;
            long motionSampledAt = SystemClock.uptimeMillis();
            CensorLabLog.i(TAG, "CAPTURE_PHASE requestToCaptureMs="
                    + Math.max(0L, capturePhase.screenshotUptimeMillis
                    - requestedAtUptimeMillis)
                    + " callbackDelayMs=" + Math.max(0L,
                    motionSampledAt - capturePhase.screenshotUptimeMillis)
                    + " requestScroll=" + request.baseline().x() + ',' + request.baseline().y()
                    + " captureScroll=" + sourceScrollX + ',' + sourceScrollY
                    + " requestGeneration=" + request.baseline().generation()
                    + " captureGeneration=" + sampledGeneration
                    + " timelineResolved=" + capturePhase.resolvedFromMotion
                    + " phaseUncertain=" + capturePhase.phaseUncertain
                    + " eventDeliveryDelayMs=" + capturePhase.maximumDeliveryDelayMs);
            // The last applied event can look old while newer deltas await owner resolution.
            // Reset the image baseline across that interval instead of measuring it twice.
            long sampleEpoch = motionEstimator == null ? 0L : motionEstimator.sampleEpoch();
            boolean estimateFrameMotion = captureTime.valid && !capturePhase.phaseUncertain
                    && !hasPendingScrollLookup()
                    && sampledGeneration == cameraState.pose().generation() && shouldEstimateFrameMotion(
                    currentConfig, motionSampledAt, lastScrollTraceEventUptime);
            // Continuous inference can use the same full-resolution window copy for the
            // motion thumbnail and FAST. A motion-only callback must not reserve a copy.
            boolean readForMotion = estimateFrameMotion && motionEstimator != null
                    && continuousMotionInference && captureWindow && !requestedLabCensor
                    && sharedReadback == null && wrapped == null && qualityReadback.get() == null
                    && (screenshotScheduler.needsSettledFrame()
                    || motionSampledAt - lastInferenceUptime >= captureDelayMs(currentConfig));
            if (readForMotion && Build.VERSION.SDK_INT >= 34) {
                sharedReadback = windowReadback.forWindow(buffer, result.getColorSpace());
            }
            Bitmap motionSource = readForMotion && sharedReadback != null ? sharedReadback.source() : wrapped;
            if (estimateFrameMotion && motionEstimator != null && motionSource == null) {
                wrapped = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                if (wrapped == null) return;
                motionSource = wrapped;
            }
            long sampleStart = BuildConfig.DEBUG && readForMotion && sharedReadback != null
                    ? System.nanoTime() : 0L;
            ScrollFrameMotionEstimator.Motion motion = motionEstimator == null
                    || !estimateFrameMotion
                    ? ScrollFrameMotionEstimator.Motion.NONE : motionEstimator.update(
                            motionSource, sampleEpoch, request, projection, captureTime);
            long sampleUs = sampleStart == 0L ? -1L : (System.nanoTime() - sampleStart) / 1000L;
            if (!estimateFrameMotion && motionEstimator != null) motionEstimator.reset();
            if (motion.moved()) {
                CaptureCamera.Pose applied = applyFrameMotion(request,
                        motion.dx, motion.dy, sampledGeneration,
                        capturePhase.screenshotUptimeMillis, motionSampledAt);
                CensorLabLog.i(TAG, "FRAME_MOTION dx=" + motion.dx + " dy=" + motion.dy
                        + " applied=" + (applied != null)
                        + " afterAccessibilityMs=" + (lastScrollTraceEventUptime <= 0L
                                ? 0L : motionSampledAt - lastScrollTraceEventUptime));
                if (!continuousMotionInference) return;
                // Screenshot-estimated motion happened before this frame was captured, so the
                // frame itself already represents the newly updated scroll position.
                if (applied != null) {
                    // Newer events may already be live. This image owns only its own commit.
                    sourceScrollX = applied.x();
                    sourceScrollY = applied.y();
                    sampledGeneration = applied.generation();
                }
            }
            if (!continuousMotionInference
                    && sampledGeneration != cameraState.pose().generation()) return;
            long nowUptime = SystemClock.uptimeMillis();
            if (!continuousMotionInference
                    && nowUptime - lastMotionUptime < MOTION_SETTLE_MS) return;
            boolean priorityFrame = screenshotScheduler.needsSettledFrame();
            if (!priorityFrame
                    && nowUptime - lastInferenceUptime < captureDelayMs(detectorConfig)) return;
            lastInferenceUptime = nowUptime;
            boolean motionSettled = !hasPendingScrollLookup() && (lastMotionUptime <= 0L
                    || nowUptime - lastMotionUptime >= MOTION_SETTLE_MS);
            long inferenceMotionGeneration = sampledGeneration;
            long inferenceDocumentEpoch = requestedDocumentEpoch;
            String inferenceSurfaceKey = activeScrollSurfaceKey;
            long inferenceSurfaceTelemetryToken = activeScrollTelemetryToken;
            if (!isCurrentCapture(requestedEpoch)) return;
            int inferenceResolution = currentConfig == null
                    ? FAST_INFERENCE_RESOLUTION : currentConfig.getInferenceResolution();
            boolean warming = initializing.get();
            DetectionEngine readyFast = warming ? null : fastDetector;
            DetectionEngine readyQuality = detector;
            boolean streamingFast = usesAtomicScenePipeline(currentConfig) && (readyFast != null || warming);
            boolean streamingQualityReady = streamingFast && readyFast != null
                    && readyQuality != null
                    && usesSplitHardwareQuality(readyFast.getActiveProvider(), readyQuality.getActiveProvider());
            AccessibilityScenePresenter presenter = scenePresenter;
            boolean reported = presenter != null && presenter.hasProcessed();
            boolean concurrentQuality = streamingQualityReady
                    && concurrentQualityAllowed(nowUptime);
            // Once motion settles both engines may observe this exact screenshot, but only the
            // fast lane owns presentation. Quality is opportunistic shadow/cache evidence and
            // cannot delay tracking or create a later visible scene wave.
            // The QUALITY stamp keeps its original phase even if FAST later resolves more
            // motion. An uncertain stamp can never pass the backfill worker's source check.
            boolean qualityRefine = streamingFast && streamingQualityReady && !capturePhase.phaseUncertain
                    && !textRefreshRunning.get()
                    && qualityBackfillRunner.circuitAllows(nowUptime)
                    && qualityCircuitAllows(
                    nowUptime, qualityContention.until())
                    && (concurrentQuality || motionSettled && qualitySchedule.refinementDue(
                    nowUptime, lastMotionUptime, reported, fastFrames.hasPending()));
            int fastFrameResolution = fastInferenceFrameResolution(
                    currentConfig, streamingFast, overlayNeedsSourceFrame);
            // Bind the tensor shape to these pixels before enqueue. A later scroll can
            // change publication geometry, but must never resample this frame a second time.
            // Capture can beat CPU initialization. Prepare the first settled Medium
            // input without waiting. detectFastFrame still checks the actual provider.
            int[] settledInput = captureWindow && captureTime.valid && !requestedLabCensor
                    && !overlayNeedsSourceFrame && streamingFast
                    && (warming && !reported || readyFast != null && "CPU".equals(readyFast.getActiveProvider()))
                    && !rectangularFastInputDisabled.get()
                    ? VisualInferencePolicy.settledInput(pixelWidth, pixelHeight, currentConfig,
                            motionSettled, !capturePhase.phaseUncertain, reported) : null;
            if (settledInput != null) fastFrameResolution = Math.max(settledInput[0], settledInput[1]);
            traceCaptureStage(requestedAtUptimeMillis, "prepare-start");
            // Only the original source may back quality crops. FAST keeps model-sized pixels.
            boolean shareQuality = qualityRefine && qualityReadback.get() == null;
            // Readiness can change during FAST preparation. Retain the source through the
            // callback when OCR is configured, and decide admission only after FAST enqueue.
            TextSmutConfig text = textSmutConfig;
            boolean shareOcr = usesScreenshotOcr(currentConfig) && text != null && text.isEnabled()
                    && Math.max(pixelWidth, pixelHeight) > fastFrameResolution;
            // FAST and OCR may still read directly while a deferred crop owns the first copy.
            boolean directCandidate = !readForMotion && (!qualityRefine || shareQuality)
                    && sharedReadback == null && captureWindow
                    && captureTime.valid;
            if (directCandidate && Build.VERSION.SDK_INT >= 34) {
                sharedReadback = windowReadback.forWindow(buffer, result.getColorSpace(),
                        qualityRefine ? null : qualityReadback.get());
            }
            // Wrapping a hardware buffer also registers its allocation with Android.
            // Direct window reads already own the callback pixels needed by FAST and OCR.
            if (wrapped == null && sharedReadback == null) {
                wrapped = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                if (wrapped == null) return;
            }
            boolean shareFast = shareQuality || (sharedReadback == null
                    ? shareOcr : sharedReadback.direct() || mayShareCpuReadback(imageSource, requestedWindowId));
            if (shareFast && sharedReadback == null) {
                sharedReadback = InferenceBitmapPreparer.shareSrgbReadback(wrapped);
            }
            Bitmap fastSource = sharedReadback == null ? wrapped : sharedReadback.source();
            InferenceBitmapPreparer.Prepared prepared = InferenceBitmapPreparer.prepare(
                    fastSource, fastFrameResolution, overlayNeedsSourceFrame, shareFast ? sharedReadback : null,
                    fastRaster);
            if (prepared == null) return;
            frame = prepared.bitmap;
            if (BuildConfig.DEBUG) {
                CensorLabLog.i(TAG, "CAPTURE_PREPARE id=" + requestedAtUptimeMillis
                        + " scaleUs=" + prepared.scaleNanos / 1_000L
                        + " readbackUs=" + prepared.readbackNanos / 1_000L
                        + " hardwareReadback=" + prepared.hardwareReadback
                        + " directWindow=" + (sharedReadback != null && sharedReadback.direct())
                        + (sampleUs >= 0L && shareFast && motionSource == fastSource
                                ? " motionSharedUs=" + sampleUs : "")
                        + " source=" + prepared.sourceWidth + 'x' + prepared.sourceHeight
                        + " output=" + prepared.bitmap.getWidth() + 'x'
                        + prepared.bitmap.getHeight());
            }
            traceCaptureStage(requestedAtUptimeMillis, "prepare-end");
            if (rowMotionShadow) {
                long rowStarted = SystemClock.uptimeMillis();
                long rowCpuStarted = android.os.Debug.threadCpuTimeNanos();
                if (capturePhase.phaseUncertain) {
                    rowMotionObserver.clear();
                    // The armed emulator recorder can witness detector input even when its
                    // camera is unresolved. Never feed these pixels into motion estimation.
                    if (preparedFrameRecorder != null && isCurrentCapture(requestedEpoch)
                            && request.matches(captureEpoch.token(), visualDocumentEpoch.get(),
                                    activeApplicationWindowId.get())) {
                        preparedFrameRecorder.offerPrepared(frame, capturePhase.screenshotUptimeMillis);
                    }
                } else {
                    int fw=frame.getWidth(), fh=frame.getHeight();
                    int[] rowPixels=new int[fw*fh];
                    frame.getPixels(rowPixels,0,fw,0,0,fw,fh);
                    RowMotionObserver.Sample rowSample=rowMotionObserver.observe(rowPixels,fw,fh,
                            fh/5,fh*19/20,new RowMotionObserver.Scope(requestedEpoch,
                            requestedDocumentEpoch,requestedWindowId,prepared.sourceWidth,prepared.sourceHeight),
                            capturePhase.screenshotUptimeMillis,
                            lastScrollTraceEventUptime>0 && SystemClock.uptimeMillis()-lastScrollTraceEventUptime<750);
                    CensorLabLog.i(TAG,"ROW_MOTION accepted="+rowSample.accepted
                            +" previousMs="+rowSample.previousTime+" currentMs="+rowSample.currentTime
                            +" dyMilliPx="+Math.round(rowSample.dy*1000)+" bands="+rowSample.bands
                            +" preparedHeight="+fh+" sourceHeight="+prepared.sourceHeight
                            +" costMs="+(SystemClock.uptimeMillis()-rowStarted)
                            +" cpuUs="+(android.os.Debug.threadCpuTimeNanos()-rowCpuStarted)/1000);
                    VisualCameraShadow.Result cameraSample = visualCameraShadow.observe(
                            new RowMotionObserver.Scope(requestedEpoch, requestedDocumentEpoch,
                                    requestedWindowId, prepared.sourceWidth, prepared.sourceHeight),
                            rowSample, fh, sourceScrollY, captureTime);
                    CensorLabLog.i(TAG, "ROW_CAMERA previousMs=" + rowSample.previousTime
                            + " currentMs=" + rowSample.currentTime
                            + " scopeValid=" + cameraSample.scopeValid
                            + " accepted=" + cameraSample.accepted
                            + " uncertain=" + cameraSample.uncertain
                            + " horizontal=" + cameraSample.horizontal
                            + " pixelTimeKnown=" + cameraSample.pixelTimeKnown
                            + " frameMilliY=" + Math.round(cameraSample.frameY * 1000)
                            + " eventFrameMilliY=" + sourceScrollY * 1000L
                            + " correctionMilliY=" + Math.round(cameraSample.correctionY * 1000)
                            + " cameraMilliY=" + Math.round(cameraSample.cameraY * 1000));
                    if (preparedFrameRecorder != null) {
                        preparedFrameRecorder.offer(rowPixels, fw, fh, rowSample.currentTime);
                    }
                }
            }
            if (!request.matches(captureEpoch.token(), visualDocumentEpoch.get(), activeApplicationWindowId.get())) return;
            long submissionSequence;
            synchronized (cameraState) {
                submissionSequence = fastSubmissionSequence.incrementAndGet();
            }
            SceneTransactionCoordinator.Scene scene = streamingFast
                    ? stageScene(requestedEpoch, submissionSequence,
                            inferenceMotionGeneration, capturePhase.screenshotUptimeMillis,
                            requestedAtUptimeMillis,
                            motionSettled, qualityRefine, continuousMotionInference)
                    : null;
            traceCaptureStage(requestedAtUptimeMillis, "scene-staged");
            InferenceFrame inferenceFrame = new InferenceFrame(
                    frame, request, sourceScrollX,
                    sourceScrollY, inferenceMotionGeneration,
                    prepared.sourceWidth, prepared.sourceHeight,
                    prepared.retainedSourceFrame, continuousMotionInference,
                    captureTime, inferenceSurfaceKey, submissionSequence, scene, projection, settledInput);
            frame = null; // enqueueInference takes ownership, including on refusal.
            long submittedFastSequence = enqueueInference(inferenceFrame);
            if (priorityFrame && motionSettled && submittedFastSequence != Long.MIN_VALUE) {
                screenshotScheduler.settledFrameSubmitted(screenshotRequestId);
            }
            maybeRequestOcr(fastSource, sharedReadback, requestedAtUptimeMillis,
                    requestedEpoch, requestedTextScene, sourceScrollX, sourceScrollY,
                    inferenceMotionGeneration, currentConfig, projection, false);
            // Transfer just one source. With software pixels, callback cleanup
            // still owns the hardware wrapper and the native screenshot lease.
            if (submittedFastSequence != Long.MIN_VALUE
                    && streamingQualityReady && qualityRefine && scene != null) {
                Rect captureViewport = screenBounds();
                Bitmap qualitySource = wrapped;
                var software = sharedReadback == null ? null : sharedReadback.transferToQuality(qualityReadback);
                Runnable releaseQuality;
                if (software != null) {
                    qualitySource = software.pixels;
                    releaseQuality = software::close;
                } else {
                    if (wrapped == null) {
                        wrapped = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                        if (wrapped == null) return;
                        qualitySource = wrapped;
                    }
                    Bitmap hardware = wrapped;
                    releaseQuality = () -> {
                        try { hardware.recycle(); }
                        finally { releaseBuffer.accept(buffer); }
                    };
                    wrapped = null;
                    releaseLocally = false;
                }
                QualityInferenceFrame qualityFrame = new QualityInferenceFrame(
                        qualitySource, releaseQuality, requestedEpoch, sourceScrollX, sourceScrollY,
                        inferenceMotionGeneration, pixelWidth, pixelHeight,
                        inferenceResolution, captureTime,
                        submittedFastSequence, inferenceDocumentEpoch, inferenceSurfaceKey,
                        inferenceSurfaceTelemetryToken, !capturePhase.phaseUncertain,
                        captureViewport.width(), captureViewport.height(), requestedWindowId, scene, projection,
                        inferenceFrame.inputWitness);
                enqueueQualityInference(qualityFrame);
            }
        } catch (Exception error) {
            DiagnosticsRepository.fail(DIAGNOSTICS_MODE, error);
            Log.w(TAG, "Could not process accessibility screenshot", error);
        } finally {
            try {
                if (sharedReadback != null) {
                    sharedSrgbHardwareCopies.addAndGet(sharedReadback.hardwareCopies());
                    sharedSrgbReuses.addAndGet(sharedReadback.reuses());
                    sharedSrgbAliasCopies.addAndGet(sharedReadback.aliasCopies());
                    sharedReadback.close();
                }
            } finally {
                if (textOnlyFrame != null && !textOnlyFrame.isRecycled()) textOnlyFrame.recycle();
                try {
                    if (frame != null) fastRaster.release(frame);
                } finally {
                    if (wrapped != null && !wrapped.isRecycled()) wrapped.recycle();
                    if (releaseLocally && buffer != null) releaseBuffer.accept(buffer);
                    finishScreenshotRequest(screenshotRequestId);
                }
            }
        }
    }

    private boolean mayShareCpuReadback(NativeImageSizeSnapshot.Source source, int windowId) {
        DetectionEngine realtime = fastDetector;
        return !initializing.get() && realtime != null && "CPU".equals(realtime.getActiveProvider())
                && nativeImageSourceCurrent(source, windowId);
    }

    private void dispatchFastTurn(Runnable action) {
        inferenceWorker.execute(action);
    }

    private long enqueueInference(InferenceFrame candidate) {
        boolean transferred = false;
        try {
            if (!running || inferenceWorker == null || inferenceWorker.isShutdown()) return Long.MIN_VALUE;
            if (!concurrentQualityAllowed(SystemClock.uptimeMillis())) {
                candidate.fastDemand = inferenceGate.registerFastDemand();
                preemptQualityInference("fast-arrived");
            }
            transferred = true;
            return fastFrames.submit(candidate) ? candidate.fastSubmissionSequence : Long.MIN_VALUE;
        } catch (RejectedExecutionException stopped) {
            return Long.MIN_VALUE;
        } finally {
            if (!transferred) releaseInferenceFrame(candidate, LatestFrameBroker.Release.REJECTED);
        }
    }

    private void releaseInferenceFrame(InferenceFrame candidate, LatestFrameBroker.Release reason) {
        try {
            switch (reason) {
                case REPLACED:
                    droppedInferenceFrames.incrementAndGet();
                    invalidateScene(candidate.scene, "fast-pending-replaced");
                    break;
                case DISCARDED:
                    invalidateScene(candidate.scene, "fast-pending-discarded");
                    break;
                case REJECTED:
                    invalidateScene(candidate.scene, "fast-executor-rejected");
                    break;
                case PROCESSED:
                    break;
            }
        } finally {
            try { candidate.recycle(fastRaster); }
            catch (RuntimeException | Error failure) { failVisualRetirement(failure); }
        }
    }

    private SceneTransactionCoordinator.Scene stageScene(
            long epoch,
            long fastSequence,
            long generation,
            long screenshotUptimeMillis,
            long requestedAtUptimeMillis,
            boolean motionSettled,
            boolean qualityExpected,
            boolean continuousMotionInference) {
        SceneTransactionCoordinator.SceneKey key =
                new SceneTransactionCoordinator.SceneKey(
                        epoch, fastSequence, generation, screenshotUptimeMillis);
        SceneTransactionCoordinator.Mode mode = scenePresentationMode(motionSettled);
        long visibleDeadline = Math.max(
                screenshotUptimeMillis,
                requestedAtUptimeMillis + SCENE_VISIBLE_DEADLINE_MS);
        // A queued image owns its resources, not the visible transaction. Admission happens
        // when its fast result completes, so sparse capture cannot repeatedly cancel ONNX work.
        return new SceneTransactionCoordinator.Scene(key, mode, qualityExpected, visibleDeadline,
                continuousMotionInference);
    }

    private SceneTransactionCoordinator.Status completeFastScene(
            InferenceFrame candidate, long inferenceGeneration) {
        SceneTransactionCoordinator.Scene scene = candidate.scene;
        // A platform read must not stall scroll invalidation or a newer capture.
        // Recheck local ownership under the scene lock before accepting the result.
        long screenGeneration = scene.cancelled() ? -1L : sampleCaptureScreen(candidate.epoch);
        synchronized (sceneLifecycleLock) {
            if (scene.cancelled() || !captureSampleMatches(candidate.epoch, screenGeneration)
                    || !isCurrentVisualDocument(candidate.visualDocumentEpoch, candidate.scrollSurfaceKey)
                    || candidate.captureWindowId >= 0
                    && candidate.captureWindowId != activeApplicationWindowId.get()
                    || !candidate.continuousMotionInference
                    && inferenceGeneration != cameraState.pose().generation()) {
                // Keep structural invalidation separate from ordinary pending-frame replacement.
                sceneCoordinator.invalidate(scene);
                return null;
            }
            SceneTransactionCoordinator.SceneKey previousKey = sceneCoordinator.currentKey();
            SceneTransactionCoordinator.Status status = sceneCoordinator.submitCompletedFast(scene);
            if (status == SceneTransactionCoordinator.Status.COMMITTED) {
                CensorLabLog.i(TAG, "SCENE_BEGIN id=" + scene.key
                        + " mode=" + scene.mode.name()
                        + " qualityObserved=" + scene.qualityExpected
                        + " qualityJoinExpected=false joinDeadlineUptimeMs=0"
                        + " visibleDeadlineUptimeMs=" + scene.visibleDeadlineUptimeMillis
                        + " superseded=" + (previousKey == null ? "none" : previousKey.toString()));
            }
            return status;
        }
    }

    static SceneTransactionCoordinator.Mode scenePresentationMode(boolean motionSettled) {
        return motionSettled
                ? SceneTransactionCoordinator.Mode.SETTLED_FAST_ONLY
                : SceneTransactionCoordinator.Mode.ACTIVE_FAST;
    }

    static boolean shouldScheduleQualityNow(boolean fastDemand, boolean fastDraining) {
        return !fastDemand && !fastDraining;
    }

    static boolean qualityCircuitAllows(long nowUptime, long openUntilUptime) {
        return nowUptime >= openUntilUptime;
    }

    static boolean usesSplitHardwareQuality(String fastProvider, String qualityProvider) {
        return "CPU".equals(fastProvider) && "NNAPI".equals(qualityProvider);
    }

    private boolean concurrentQualityConfigured() {
        if (initializing.get()) return false;
        DetectionEngine fast = fastDetector;
        DetectionEngine quality = detector;
        return fast != null && quality != null && fast != quality
                && usesSplitHardwareQuality(
                fast.getActiveProvider(), quality.getActiveProvider());
    }

    private boolean concurrentQualityAllowed(long nowUptimeMillis) {
        return concurrentQualityConfigured()
                && qualityCircuitAllows(
                nowUptimeMillis, qualityContention.until())
                && qualityConcurrencyGovernor.allows(nowUptimeMillis);
    }

    /** Records every completed fast native run, including scenes superseded before publication. */
    private void observeFastConcurrency(long document, long runtimeMs, boolean qualityOverlapped) {
        QualityConcurrencyGovernor.Decision decision =
                qualityConcurrencyGovernor.recordFast(
                        runtimeMs, qualityOverlapped, SystemClock.uptimeMillis());
        if (decision != QualityConcurrencyGovernor.Decision.PAUSE_CONCURRENT_QUALITY) return;
        CensorLabLog.i(TAG, "QUALITY_CONCURRENCY action=pause"
                + " fastRuntimeMs=" + runtimeMs
                + " idleRuntimeEmaMs="
                + Math.round(qualityConcurrencyGovernor.idleRuntimeEmaMs())
                + " pauseUntilUptimeMs="
                + qualityConcurrencyGovernor.pausedUntilUptimeMillis());
        qualitySchedule.reserve(document, SystemClock.uptimeMillis());
        preemptQualityInference("concurrency-governor");
    }

    private void invalidateScene(SceneTransactionCoordinator.Scene scene, String reason) {
        if (scene == null) return;
        synchronized (sceneLifecycleLock) {
            sceneCoordinator.invalidate(scene);
        }
        CensorLabLog.i(TAG, "SCENE_INVALIDATE id=" + scene.key + " reason=" + reason);
    }

    private void invalidateCurrentScene(String reason) {
        clearModelInputs();
        SceneTransactionCoordinator.SceneKey invalidated;
        synchronized (sceneLifecycleLock) {
            invalidated = sceneCoordinator.invalidateCurrent();
        }
        if (invalidated != null) {
            CensorLabLog.i(TAG, "SCENE_INVALIDATE id=" + invalidated + " reason=" + reason);
        }
    }

    private void clearModelInputs() {
        DetectionEngine realtime = fastDetector;
        if (realtime != null) realtime.invalidateModelInputs();
        clearDetailInputs();
    }

    private void invalidateNonReprojectableSceneForMotion() {
        // Continuous fast scenes already reproject at publication. Motion is not a structural
        // fence.
        SceneTransactionCoordinator.SceneKey invalidated;
        synchronized (sceneLifecycleLock) {
            invalidated = sceneCoordinator.invalidateForMotion();
        }
        if (invalidated != null) {
            CensorLabLog.i(TAG, "SCENE_INVALIDATE id=" + invalidated + " reason=motion");
        }
    }

    private void enqueueQualityInference(QualityInferenceFrame candidate) {
        if (!running || qualityInferenceWorker == null || qualityInferenceWorker.isShutdown()) {
            candidate.releasePixels();
            CensorLabLog.i(TAG, "QUALITY_BACKFILL_DROP reason=worker-unavailable"
                    + " running=" + running
                    + " workerPresent=" + (qualityInferenceWorker != null)
                    + " workerShutdown=" + (qualityInferenceWorker != null
                            && qualityInferenceWorker.isShutdown())
                    + " sourceFastSequence=" + candidate.fastSubmissionSequence);
            return;
        }
        QualityBackfillCoordinator.BackfillStamp stamp;
        try { stamp = backfillStamp(candidate); }
        catch (RuntimeException | Error rejected) { candidate.releasePixels(); throw rejected; }
        if (stamp == null) {
            candidate.releasePixels();
            CensorLabLog.i(TAG, "QUALITY_BACKFILL_DROP reason=invalid-stamp"
                    + " documentEpoch=" + candidate.visualDocumentEpoch
                    + " surfaceEmpty=" + (candidate.scrollSurfaceKey == null
                            || candidate.scrollSurfaceKey.isEmpty())
                    + " surfaceToken=" + candidate.surfaceTelemetryToken
                    + " geometry=" + candidate.sourceWidth + 'x' + candidate.sourceHeight
                    + " viewport=" + candidate.viewportWidth + 'x' + candidate.viewportHeight
                    + " sourceFastSequence=" + candidate.fastSubmissionSequence);
            staleQualityInferenceFrames.incrementAndGet();
            return;
        }
        QualityBackfillCoordinator.BackfillFrame<QualityInferenceFrame> source =
                new QualityBackfillCoordinator.BackfillFrame<>(
                        candidate, stamp, QualityInferenceFrame::releasePixels);
        QualityBackfillCoordinator.OfferResult offered = qualityBackfillRunner.offer(
                source, SystemClock.uptimeMillis());
        if (!offered.accepted()) {
            droppedQualityInferenceFrames.incrementAndGet();
        } else if (offered.status()
                == QualityBackfillCoordinator.OfferStatus.ACCEPTED_REPLACED_OLDER) {
            droppedQualityInferenceFrames.incrementAndGet();
        }
        CensorLabLog.i(TAG, "QUALITY_BACKFILL_OFFER status=" + offered.status().name()
                + " captureAgeMs=" + Math.max(0L, SystemClock.uptimeMillis()
                        - candidate.capturedAtUptimeMillis)
                + " sourceGeneration=" + candidate.motionGeneration
                + " sourceFastSequence=" + candidate.fastSubmissionSequence
                + " pending=" + qualityBackfillRunner.pendingCount());
        long offeredAt = SystemClock.uptimeMillis();
        if ((offered.accepted() || qualityBackfillRunner.pendingCount() > 0)
                && qualityBackfillRunner.circuitAllows(offeredAt)) {
            qualitySchedule.reserve(candidate.visualDocumentEpoch, offeredAt);
        }
        // Fast demand is registered before this same-capture quality source is offered. Leave the
        // latest source parked until the FAST worker releases the fast lease; otherwise the
        // quality worker would immediately reject and discard every useful settled observation.
        if (concurrentQualityAllowed(SystemClock.uptimeMillis())
                || shouldScheduleQualityNow(
                inferenceGate.hasFastDemand(), fastFrames.busy())) {
            scheduleQualityInference();
        }
    }

    /** Wake the quality worker without bypassing FAST priority or text admission. */
    private void scheduleQualityInference() {
        scheduleQualityInference(0L);
    }

    private AccessibilityCaptureScheduler.Cancellation scheduleQualityTimer(Runnable task, long delay) {
        ScheduledFuture<?> timer = qualityInferenceWorker.schedule(task, delay, TimeUnit.MILLISECONDS);
        return () -> timer.cancel(false);
    }

    private void scheduleQualityInference(long delayMillis) {
        if (!running || qualityInferenceWorker == null || qualityInferenceWorker.isShutdown()) return;
        long now = SystemClock.uptimeMillis();
        long lifetime = qualityBackfillCoordinator.pendingLifetimeMillis(now);
        try {
            if (qualityWake.defer(now, delayMillis, lifetime)) return;
        } catch (RejectedExecutionException stopped) {
            return;
        }
        if (qualityInferenceDraining.compareAndSet(false, true)) {
            try {
                qualityInferenceWorker.execute(this::drainQualityInferenceQueue);
            } catch (RejectedExecutionException rejected) {
                qualityInferenceDraining.set(false);
                qualityBackfillRunner.clear();
                qualitySchedule.cancelReservation();
                wakeCaptureAt(SystemClock.uptimeMillis());
            }
        }
    }

    /** Only the runner may claim and release the pending source. */
    private void drainQualityInferenceQueue() {
        QualityBackfillRunner.RunResult lastResult = null;
        QualitySchedule.Reservation reservation = qualitySchedule.reservation();
        try {
            while (running) {
                reservation = qualitySchedule.reservation();
                QualityBackfillRunner.RunResult result = qualityBackfillRunner.runOne(
                        currentBackfillContext(), SystemClock::uptimeMillis, this::tryAcquireQualityBackfillPermit,
                        this::runQualityBackfillSource);
                lastResult = result;
                CensorLabLog.i(TAG, "QUALITY_BACKFILL_DISPATCH status="
                        + result.status().name()
                        + " durationMs=" + result.durationMillis()
                        + " retryAfterMs=" + result.retryAfterMillis()
                        + " pending=" + qualityBackfillRunner.pendingCount()
                        + " activeLane=" + inferenceGate.activeLane().name().toLowerCase()
                        + " fastDemand=" + inferenceGate.hasFastDemand());
                if (result.status() == QualityBackfillRunner.RunStatus.FAILED
                        && result.failure() != null) {
                    DiagnosticsRepository.fail(DIAGNOSTICS_MODE, result.failure());
                    Log.w(TAG, "Could not process quality backfill source", result.failure());
                }
                if (!result.ran()) return;
                if (qualityBackfillRunner.pendingCount() == 0) return;
            }
        } finally {
            qualityInferenceDraining.set(false);
            long now = SystemClock.uptimeMillis();
            if (lastResult == null || !lastResult.deferred()
                    || lastResult.status()
                    == QualityBackfillRunner.RunStatus.DEFERRED_CIRCUIT) {
                qualitySchedule.release(reservation);
                wakeCaptureAt(now);
            }
            if (running && qualityBackfillRunner.pendingCount() > 0) {
                long delay = qualityBackfillRunner.nextWakeDelay(lastResult, now,
                        qualitySchedule.reservation().until(), QUALITY_RETRY_MS);
                if (delay != Long.MAX_VALUE) scheduleQualityInference(delay);
            }
        }
    }

    private void releaseOptionalInferenceResource() {
        optionalInferenceLock.unlock();
    }

    private AutoCloseable tryAcquireQualityBackfillPermit() {
        if (!optionalInferenceLock.tryLock()) return null;
        AutoCloseable permit;
        try {
            permit = tryAcquireQualityBackfillGatePermit();
        } catch (RuntimeException failure) {
            releaseOptionalInferenceResource();
            throw failure;
        }
        if (permit == null) {
            releaseOptionalInferenceResource();
            return null;
        }
        return () -> {
            try { permit.close(); }
            finally { releaseOptionalInferenceResource(); }
        };
    }

    private AutoCloseable tryAcquireQualityBackfillGatePermit() {
        long now = SystemClock.uptimeMillis();
        DetectionEngine fast = fastDetector;
        DetectionEngine quality = detector;
        boolean splitHardware = fast != null && quality != null
                && usesSplitHardwareQuality(
                fast.getActiveProvider(), quality.getActiveProvider());
        if (textRefreshRunning.get()
                || !qualityCircuitAllows(now, qualityContention.until())
                || !splitHardware) {
            return null;
        }
        if (qualityConcurrencyGovernor.allows(now)) return CONCURRENT_QUALITY_PERMIT;
        if (inferenceGate.hasFastDemand() || fastFrames.busy()) return null;
        FastPriorityInferenceGate.QualityAdmission admission = tryAcquireQualityGate();
        return admission.admitted() ? admission.lease() : null;
    }

    private QualityBackfillCoordinator.BackfillStamp backfillStamp(
            QualityInferenceFrame candidate) {
        if (candidate == null) return null;
        try {
            long transform = backfillTransformToken(candidate.sourceWidth, candidate.sourceHeight,
                    candidate.viewportWidth, candidate.viewportHeight, candidate.projection);
            if (candidate.scrollSurfaceKey.isEmpty()) {
                return QualityBackfillCoordinator.BackfillStamp.currentOnly(
                        candidate.epoch, candidate.visualDocumentEpoch, candidate.captureWindowId,
                        transform,
                        candidate.surfaceTelemetryToken, candidate.phaseCertain,
                        candidate.capturedAtUptimeMillis, candidate.motionGeneration,
                        candidate.scrollX, candidate.scrollY, candidate.fastSubmissionSequence);
            }
            return new QualityBackfillCoordinator.BackfillStamp(
                    candidate.epoch,
                    candidate.visualDocumentEpoch,
                    candidate.scrollSurfaceKey,
                    transform,
                    candidate.surfaceTelemetryToken,
                    candidate.phaseCertain,
                    candidate.capturedAtUptimeMillis,
                    candidate.motionGeneration,
                    candidate.fastSubmissionSequence);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private QualityBackfillCoordinator.BackfillContext currentBackfillContext() {
        Rect viewport = screenBounds();
        synchronized (cameraState) {
          synchronized (worldCacheLock) {
            String surface = activeScrollSurfaceKey;
            try {
                long transform = backfillTransformToken(latestCaptureWidth, latestCaptureHeight,
                        viewport.width(), viewport.height(), latestProjection);
                if (surface == null || surface.isEmpty()) {
                    return QualityBackfillCoordinator.BackfillContext.currentOnly(
                            captureEpoch.token(), visualDocumentEpoch.get(),
                            activeApplicationWindowId.get(), transform, activeScrollTelemetryToken,
                            true, cameraState.pose().generation(), cameraState.pose().x(),
                            cameraState.pose().y(), fastSubmissionSequence.get());
                }
                return new QualityBackfillCoordinator.BackfillContext(
                    captureEpoch.token(),
                    visualDocumentEpoch.get(),
                    surface,
                    transform,
                    activeScrollTelemetryToken,
                    true);
            } catch (IllegalArgumentException invalid) {
                return null;
            }
          }
        }
    }

    private boolean isOldQualityFrame(QualityInferenceFrame candidate) {
        return candidate == null || candidate.scene == null
                || !QualitySchedule.submissionCurrent(candidate.motionGeneration, cameraState.pose().generation(),
                        candidate.fastSubmissionSequence, fastSubmissionSequence.get());
    }

    private void runQualityBackfillSource(
            QualityInferenceFrame candidate,
            QualityBackfillCoordinator.BackfillStamp sourceStamp) throws Exception {
        qualityInferenceExecuting.set(true);
        try {
            runStreamingQualityInference(candidate, sourceStamp);
        } catch (Exception | Error failure) {
            if (failure instanceof Error || DetectionEngine.resourceCleanupFailed(failure)) {
                quarantineVisualDetector(detachVisualDetector(false), failure);
            }
            throw failure;
        } finally {
            qualityInferenceExecuting.set(false);
        }
    }

    private boolean qualityBackfillCancellationRequested(
            QualityInferenceFrame candidate,
            QualityBackfillCoordinator.BackfillStamp sourceStamp) {
        if (candidate == null || sourceStamp == null
                || !qualityBackfillCoordinator.isFresh(sourceStamp, SystemClock.uptimeMillis())) return true;
        QualityBackfillCoordinator.BackfillContext current = currentBackfillContext();
        if (current == null || !current.accepts(sourceStamp) || !isCurrentCapture(candidate.epoch)) return true;
        long now = SystemClock.uptimeMillis();
        boolean concurrentQuality = concurrentQualityAllowed(now);
        return !qualityBackfillCoordinator.isFresh(sourceStamp, now)
                || !qualityBackfillRunner.circuitAllows(now)
                || !concurrentQuality && inferenceGate.hasFastDemand()
                || !concurrentQuality && fastFrames.busy()
                || !qualityCircuitAllows(now, qualityContention.until());
    }

    /**
     * Runs one quality source while the caller-held gate lease is active. Old sources deliberately
     * skip motion/fast-sequence/scene fences and only feed the world-space cache accumulator.
     */
    private void runStreamingQualityInference(
            QualityInferenceFrame candidate,
            QualityBackfillCoordinator.BackfillStamp sourceStamp) throws Exception {
        DetectionEngine quality = detector;
        SceneTransactionCoordinator.Scene scene = candidate == null ? null : candidate.scene;
        long currentGeneration = cameraState.pose().generation();
        boolean oldFrame = isOldQualityFrame(candidate);
        if (quality == null || candidate == null || sourceStamp == null
                || !isCurrentCapture(candidate.epoch)
                || (!oldFrame && scene == null)) return;
        if (textRefreshRunning.get()) {
            logStreamingQualityDrop("text-active-before", candidate, currentGeneration);
            return;
        }
        if (!oldFrame && candidate.fastSubmissionSequence != fastSubmissionSequence.get()) {
            logStreamingQualityDrop("fast-sequence-before", candidate, currentGeneration);
            return;
        }
        if (!oldFrame && !concurrentQualityAllowed(SystemClock.uptimeMillis())
                && (candidate.motionGeneration != currentGeneration
                || (lastMotionUptime > 0L
                && SystemClock.uptimeMillis() - lastMotionUptime < MOTION_SETTLE_MS))) {
            logStreamingQualityDrop("motion-generation-before", candidate, currentGeneration);
            return;
        }
        if (oldFrame && qualityBackfillCancellationRequested(candidate, sourceStamp)) {
            logStreamingQualityDrop("backfill-fence-before", candidate, currentGeneration);
            return;
        }
        if (!qualityBackfillCoordinator.isFresh(sourceStamp, SystemClock.uptimeMillis())) {
            logStreamingQualityDrop("expired-before-prepare", candidate, currentGeneration);
            return;
        }
        List<Detection> detected;
        long bitmapPrepareMs;
        QualityTilePlanner.Tile qualityTile = qualityTiles.next(
                candidate.sourceWidth, candidate.sourceHeight, sourceStamp, candidate.captureWindowId,
                !oldFrame && scene.mode == SceneTransactionCoordinator.Mode.SETTLED_FAST_ONLY
                        && !hasPendingScrollLookup());
        long prepareStarted = SystemClock.elapsedRealtimeNanos();
        Log.i(TAG, "QUALITY_PREPARE_BEGIN sourceFastSequence="
                + candidate.fastSubmissionSequence
                + " generation=" + candidate.motionGeneration
                + " oldFrame=" + oldFrame
                + " uptimeNanos=" + prepareStarted);
        InferenceBitmapPreparer.Prepared prepared = qualityRaster.prepare(
                candidate.sourceFrame, qualityTile, candidate.inferenceResolution);
        long prepareEnded = SystemClock.elapsedRealtimeNanos();
        bitmapPrepareMs = Math.max(0L, Math.round(
                (prepareEnded - prepareStarted) / 1_000_000d));
        Log.i(TAG, "QUALITY_PREPARE_END sourceFastSequence="
                + candidate.fastSubmissionSequence
                + " generation=" + candidate.motionGeneration
                + " oldFrame=" + oldFrame
                + " durationMs=" + bitmapPrepareMs
                + " uptimeNanos=" + prepareEnded);
        if (prepared == null) return;
        // A no-op resize can alias the source. In that case the mailbox remains its
        // sole owner through inference. Otherwise the next capture can reuse the
        // cleared window buffer as soon as the independent crop is ready.
        boolean independent = prepared.bitmap != candidate.sourceFrame;
        try {
            if (independent) candidate.releasePixels();
            boolean cancelled = qualityBackfillCancellationRequested(candidate, sourceStamp);
            if (cancelled) {
                logStreamingQualityDrop(
                        oldFrame ? "backfill-fence-after-prepare"
                                : "fast-sequence-after-prepare",
                        candidate, cameraState.pose().generation());
                return;
            }
            BooleanSupplier cancel = () -> qualityBackfillCancellationRequested(candidate, sourceStamp);
            if (!oldFrame && candidate.phaseCertain && candidate.captureTime.valid
                    && candidate.captureTime.kind == CaptureTimeReference.Kind.WINDOW_CLIENT_RECEIPT
                    && scene.mode == SceneTransactionCoordinator.Mode.SETTLED_FAST_ONLY
                    && !CensorLabCensorSession.isActive()) {
                var scope = new DetectionEngine.QualityScope(candidate.epoch, candidate.visualDocumentEpoch,
                        candidate.captureWindowId, candidate.motionGeneration, candidate.sourceWidth,
                        candidate.sourceHeight, qualityTile.left(), qualityTile.top());
                detected = quality.detectQualityCrop(prepared.bitmap, qualityTile.width(), qualityTile.height(),
                        cancel, scope, () -> detector == quality && !nativeImageTextOnly
                                && !isOldQualityFrame(candidate) && !hasPendingScrollLookup()
                                && candidate.captureWindowId == activeApplicationWindowId.get()
                                && isCurrentVisualDocument(candidate.visualDocumentEpoch, candidate.scrollSurfaceKey)
                                && !CensorLabCensorSession.isActive() && !cancel.getAsBoolean());
            } else {
                quality.invalidateModelInputs();
                detected = quality.detect(prepared.bitmap, qualityTile.width(), qualityTile.height(), cancel);
            }
            detected = QualityTilePlanner.toFullFrame(
                    detected, qualityTile, candidate.sourceWidth, candidate.sourceHeight);
            detected = candidate.projection.map(detected);
        } finally {
            if (independent) qualityRaster.release(prepared.bitmap);
        }
        if (quality.wasLastRunCancelled()) {
            logQualityCancellation(oldFrame ? "backfill-preempted" : "stream-fast-preempted", quality);
            return;
        }
        int rawVisualCount = detected.size();
        java.util.function.Consumer<Map<String, Object>> outputHook = nativeImageQualityOutputHook;
        if (BuildConfig.DEBUG && outputHook != null) {
            Map<String, Object> facts = new java.util.LinkedHashMap<>();
            facts.put("schema", 1); facts.put("epoch", candidate.epoch);
            facts.put("document", candidate.visualDocumentEpoch);
            facts.put("fastSequence", candidate.fastSubmissionSequence);
            facts.put("window", candidate.captureWindowId); facts.put("positiveCount", rawVisualCount);
            outputHook.accept(Collections.unmodifiableMap(facts));
        }
        if (!isCurrentCapture(candidate.epoch) || nativeImageTextOnly
                || !isCurrentVisualDocument(candidate.visualDocumentEpoch, candidate.scrollSurfaceKey)
                || candidate.captureWindowId != activeApplicationWindowId.get()) {
            CensorLabLog.i(TAG, "NATIVE_IMAGE_QUALITY_DROP schema=1 epoch=" + candidate.epoch
                    + " document=" + candidate.visualDocumentEpoch
                    + " fastSequence=" + candidate.fastSubmissionSequence
                    + " window=" + candidate.captureWindowId + " positiveCount=" + rawVisualCount
                    + " currentDocument=" + visualDocumentEpoch.get() + " textOnly=" + nativeImageTextOnly
                    + " reason=" + (nativeImageTextOnly ? "BELOW_MINIMUM"
                    : !isCurrentCapture(candidate.epoch) ? "SOURCE_CHANGED" : "VISUAL_SCOPE_CHANGED"));
            return;
        }
        // A current observation may supplement a compatible later FAST scene once
        // admitted for display. Only repeated evidence earns durable world coverage.
        // Keep the configured quality thresholds for both paths.
        List<Detection> coverage = markQualityCoverage(detected);
        candidate.renderReference = resolveRenderReference(candidate.epoch,
                candidate.visualDocumentEpoch, candidate.captureWindowId,
                candidate.viewportWidth, candidate.viewportHeight,
                candidate.capturedAtUptimeMillis, candidate.scrollX, candidate.scrollY,
                candidate.phaseCertain);
        long readyAt = SystemClock.uptimeMillis();
        // Re-evaluate after inference: motion may have made a once-current source historical.
        // Historical results are valid world backfill; still-current results are aligned and
        // admitted only by a later fast publication.
        boolean currentOnly = sourceStamp.sourceMode()
                == QualityBackfillCoordinator.SourceMode.CURRENT_ONLY;
        boolean visibleLateQuality = currentOnly
                ? lateQualitySceneIsCurrent(candidate) : !isOldQualityFrame(candidate);
        QualityBackfillCoordinator.ObservationResult backfill =
                currentOnly ? null : observeQualityBackfill(
                        candidate, sourceStamp, coverage, readyAt, visibleLateQuality, qualityTile);
        if (currentOnly && visibleLateQuality
                && !qualityBackfillCancellationRequested(candidate, sourceStamp)) {
            stageLateQualityPresentation(candidate, currentOnlyRegions(candidate, coverage), readyAt,
                    quality.wasLastRunReused());
        }
        if (quality.wasLastRunReused()) {
            qualitySchedule.reused(candidate.visualDocumentEpoch, readyAt);
        } else {
            qualitySchedule.completed(candidate.visualDocumentEpoch, readyAt,
                    quality.getLastInferenceMs() + bitmapPrepareMs);
        }
        String sceneId = scene == null
                ? "backfill:" + candidate.fastSubmissionSequence : scene.key.toString();
        CensorLabLog.i(TAG, "QUALITY_READY id=" + sceneId
                + " scrollId=" + scrollTraceId
                + " captureAgeMs=" + (readyAt - candidate.capturedAtUptimeMillis)
                + " bitmapPrepareMs=" + bitmapPrepareMs
                + " inferenceMs=" + quality.getLastInferenceMs()
                + " preprocessMs=" + quality.getLastPreprocessMs()
                + " runtimeMs=" + quality.getLastRuntimeMs()
                + " postprocessMs=" + quality.getLastPostprocessMs()
                + " afterMotionMs=" + (lastMotionUptime <= 0L
                        ? 0L : readyAt - lastMotionUptime)
                + " rawVisual=" + rawVisualCount
                + " acceptedVisual=" + coverage.size()
                + " tile=" + qualityTile.index() + '/' + qualityTile.count()
                + " tileBounds=" + qualityTile.left() + ',' + qualityTile.top() + ','
                + qualityTile.right() + ',' + qualityTile.bottom()
                + " renderAuthority=none"
                + " backfillStatus=" + (currentOnly ? "CURRENT_ONLY" : backfill.status().name())
                + " backfillMatched=" + (backfill == null ? 0 : backfill.matched())
                + " backfillInserted=" + (backfill == null ? 0 : backfill.inserted())
                + " backfillPromoted=" + (backfill == null ? 0 : backfill.newlyPromoted())
                + " backfillRefined=" + (backfill == null ? 0 : backfill.refined())
                + " oldFrame=" + oldFrame
                + " sourceGeneration=" + candidate.motionGeneration
                + " sourceFastSequence=" + candidate.fastSubmissionSequence
                + " currentFastSequence=" + fastSubmissionSequence.get()
                + " dropped=" + droppedQualityInferenceFrames.get()
                + " staleDropped=" + staleQualityInferenceFrames.get()
                + " preemptions=" + qualityInferencePreemptions.get()
                + " cancelledRuns=" + qualityInferenceCancelledRuns.get());
    }

    /** Pure coordinate conversion only: CURRENT_ONLY never enters cache observation APIs. */
    private static List<QualityBackfillCoordinator.BackfillRegion> currentOnlyRegions(
            QualityInferenceFrame candidate, List<Detection> detections) {
        List<QualityBackfillCoordinator.BackfillRegion> result = new ArrayList<>();
        for (Detection detection : detections) {
            if (detection == null) continue;
            BBox world = ContentSpaceRegionCache.screenToWorld(detection.getBox(),
                    candidate.scrollX, candidate.scrollY, candidate.sourceWidth,
                    candidate.sourceHeight, candidate.viewportWidth, candidate.viewportHeight);
            if (world != null && world.getArea() > 0L) {
                result.add(new QualityBackfillCoordinator.BackfillRegion(detection.getClassName(),
                        detection.getCategory(), detection.getConfidence(), world,
                        detection.isNsfw(), detection.isExposed(), detection.getAnchorKey()));
            }
        }
        return result;
    }

    private QualityBackfillCoordinator.ObservationResult observeQualityBackfill(
            QualityInferenceFrame candidate,
            QualityBackfillCoordinator.BackfillStamp stamp,
            List<Detection> detections,
            long readyAtUptime,
            boolean visibleLateQuality,
            QualityTilePlanner.Tile inspectedTile) {
        if (candidate == null || stamp == null) {
            return qualityBackfillCoordinator.observe(
                    (QualityBackfillCoordinator.BackfillStamp) null,
                    null, readyAtUptime, Collections.emptyList());
        }

        QualityBackfillCoordinator.BackfillContext current = currentBackfillContext();
        if (current == null) {
            return qualityBackfillCoordinator.observe(
                    stamp, null, readyAtUptime, Collections.emptyList());
        }

        // Events can arrive after the screenshot callback but belong to its source interval.
        // Only historical world matching uses this correction. The original generation still
        // fences presentation, contradictions and durable cache writes below.
        CaptureCamera.Pose origin = cameraState.backfillOrigin(candidate.captureTime,
                candidate.scrollX, candidate.scrollY, candidate.motionGeneration);
        if (origin == null) {
            return qualityBackfillCoordinator.observe(stamp, null, readyAtUptime, Collections.emptyList());
        }
        List<QualityBackfillCoordinator.BackfillRegion> regions = new ArrayList<>();
        if (detections != null) {
            for (Detection detection : detections) {
                if (detection == null) continue;
                BBox worldBox = ContentSpaceRegionCache.screenToWorld(
                        detection.getBox(), origin.x(), origin.y(),
                        candidate.sourceWidth, candidate.sourceHeight,
                        candidate.viewportWidth, candidate.viewportHeight);
                if (worldBox == null || worldBox.getArea() <= 0L) continue;
                regions.add(new QualityBackfillCoordinator.BackfillRegion(
                        detection.getClassName(), detection.getCategory(),
                        detection.getConfidence(), worldBox,
                        detection.isNsfw(), detection.isExposed(),
                        detection.getAnchorKey()));
            }
        }
        QualityBackfillCoordinator.ObservationResult result =
                qualityBackfillCoordinator.observe(stamp, current, readyAtUptime, regions);
        if (!qualityObservationAccepted(result.status())) return result;
        // Historical observations do not request presentation. For a live hit, finish
        // the platform read before reserving either the camera or the world cache.
        boolean checkPresentation = visibleLateQuality && !regions.isEmpty() && candidate.scene != null;
        long screenGeneration = checkPresentation ? sampleCaptureScreen(candidate.epoch) : -1L;

        ContentSpaceRegionCache.Update update;
        List<QualityBackfillCoordinator.BackfillRegion> presentationRegions =
                Collections.emptyList();
        boolean commitVisibleLateQuality;
        boolean cacheGenerationAccepted;
        Rect commitViewport = screenBounds();
        synchronized (cameraState) {
            synchronized (worldCacheLock) {
                if (!isCurrentVisualDocument(candidate.visualDocumentEpoch, candidate.scrollSurfaceKey)
                        || candidate.surfaceTelemetryToken != activeScrollTelemetryToken
                        || !candidate.projection.equals(latestProjection)
                        || (checkPresentation && !captureSampleMatches(candidate.epoch, screenGeneration))) {
                    return result;
                }
                commitVisibleLateQuality = checkPresentation
                        && lateQualitySceneIsCurrentLocked(candidate, commitViewport);
                if (commitVisibleLateQuality) {
                    presentationRegions = Collections.unmodifiableList(new ArrayList<>(regions));
                }
                cacheGenerationAccepted = isQualityCacheGenerationCurrent(
                        candidate.motionGeneration, cameraState.pose().generation());
                List<ContentSpaceRegionCache.Observation> observations = new ArrayList<>();
                // Only the coordinator's two-capture ready set may enter the long-lived cache.
                // A one-hit current result can cover compatible fast publications below, but must
                // never inherit qualityConfirmed's long TTL and contradiction grace.
                if (cacheGenerationAccepted) {
                    // Even a hit awaiting independent confirmation is evidence against a
                    // miss of an existing region. It cannot create/refresh durable coverage.
                    for (QualityBackfillCoordinator.BackfillRegion region : regions) {
                        BBox screenBox = ContentSpaceRegionCache.worldToScreen(
                                region.worldBox(), candidate.scrollX, candidate.scrollY,
                                candidate.sourceWidth, candidate.sourceHeight,
                                candidate.viewportWidth, candidate.viewportHeight);
                        observations.add(new ContentSpaceRegionCache.Observation(
                                -1, region.className(), region.category(), region.confidence(),
                                screenBox, region.nsfw(), region.exposed(), 0, 0, false,
                                region.anchorKey(), !commitVisibleLateQuality, candidate.renderReference));
                    }
                    for (QualityBackfillCoordinator.BackfillRegion region : result.readyRegions()) {
                        BBox screenBox = ContentSpaceRegionCache.worldToScreen(
                                region.worldBox(), candidate.scrollX, candidate.scrollY,
                                candidate.sourceWidth, candidate.sourceHeight,
                                candidate.viewportWidth, candidate.viewportHeight);
                        observations.add(new ContentSpaceRegionCache.Observation(
                                -1, region.className(), region.category(), region.confidence(),
                                screenBox, region.nsfw(), region.exposed(), 0, 0, true,
                                region.anchorKey(), !commitVisibleLateQuality, candidate.renderReference));
                    }
                }
                StableFastInput input = candidate.inputWitness.get();
                long sameInput = input != null && input.capture() == candidate.captureTime
                        && input.sequence() == candidate.fastSubmissionSequence
                        && input.generation() == candidate.motionGeneration
                        && input.scope().equals(new InputScope(candidate.epoch, candidate.visualDocumentEpoch,
                                candidate.captureWindowId, candidate.projection)) ? input.first() : 0;
                update = cacheGenerationAccepted ? contentSpaceRegionCache.observeCommittedScene(
                        candidate.visualDocumentEpoch,
                        candidate.scrollSurfaceKey,
                        readyAtUptime,
                        candidate.scrollX,
                        candidate.scrollY,
                        candidate.sourceWidth,
                        candidate.sourceHeight,
                        candidate.viewportWidth,
                        candidate.viewportHeight,
                        ContentSpaceRegionCache.Evidence.quality(candidate.capturedAtUptimeMillis,
                                new BBox(inspectedTile.left(), inspectedTile.top(),
                                        inspectedTile.width(), inspectedTile.height()), sameInput).inWindow(candidate.projection)
                                .fromCapture(candidate.captureTime),
                        observations) : ContentSpaceRegionCache.Update.EMPTY;
                // Confirm a new crop-only observation before the next scale change.
                // Repeated FAST input only chooses the crop. It never counts as a hit.
                if (commitVisibleLateQuality && !update.viewportReset && result.inserted() > 0
                        && sameInput > 0 && sameInput < candidate.fastSubmissionSequence) {
                    qualityTiles.requestConfirmation(inspectedTile, stamp, candidate.captureWindowId);
                }
                if (update.viewportReset) qualityBackfillCoordinator.clear();
                if (update.viewportReset) presentationRegions = Collections.emptyList();
            }
        }
        CensorLabLog.i(TAG, "QUALITY_BACKFILL_COMMIT sourceFastSequence="
                + candidate.fastSubmissionSequence
                + " promoted=" + result.newlyPromoted()
                + " refined=" + result.refined()
                + " cacheInserted=" + update.inserted
                + " cacheUpdated=" + update.updated
                + " cacheEvicted=" + update.evicted
                + " latePresentationCandidates=" + presentationRegions.size()
                + " cacheGenerationAccepted=" + cacheGenerationAccepted
                + " sourceGeneration=" + candidate.motionGeneration
                + " currentGeneration=" + cameraState.pose().generation());
        if (update.evicted > 0) {
            OverlayController owner = overlay;
            if (owner != null) main.post(() -> {
                if (running && recognitionActive && overlay == owner) owner.removeRetiredRegions();
            });
        }
        if (commitVisibleLateQuality && !presentationRegions.isEmpty()) {
            stageLateQualityPresentation(candidate, presentationRegions, readyAtUptime, false);
        }
        return result;
    }

    static boolean qualityObservationAccepted(
            QualityBackfillCoordinator.ObservationStatus status) {
        return status == QualityBackfillCoordinator.ObservationStatus.ACCEPTED
                || status == QualityBackfillCoordinator.ObservationStatus.PROMOTED
                || status == QualityBackfillCoordinator.ObservationStatus.REFINED;
    }

    private boolean lateQualitySceneIsCurrent(QualityInferenceFrame candidate) {
        if (candidate == null || candidate.scene == null) return false;
        long screenGeneration = sampleCaptureScreen(candidate.epoch);
        if (screenGeneration < 0) return false;
        Rect viewport = screenBounds();
        synchronized (cameraState) {
            synchronized (worldCacheLock) {
                return captureSampleMatches(candidate.epoch, screenGeneration)
                        && lateQualitySceneIsCurrentLocked(candidate, viewport);
            }
        }
    }

    /** Caller has revalidated the screen sample under cameraState then worldCacheLock. */
    private boolean lateQualitySceneIsCurrentLocked(
            QualityInferenceFrame candidate,
            Rect viewport) {
        long currentFastSequence = fastSubmissionSequence.get();
        return overlay != null
                && currentFastSequence >= candidate.fastSubmissionSequence
                && (candidate.scrollSurfaceKey.isEmpty()
                    || currentFastSequence - candidate.fastSubmissionSequence <= 1L)
                && candidate.captureWindowId >= 0
                && candidate.captureWindowId == activeApplicationWindowId.get()
                && SystemClock.uptimeMillis() >= candidate.capturedAtUptimeMillis
                && SystemClock.uptimeMillis() - candidate.capturedAtUptimeMillis
                        <= QualityBackfillCoordinator.DEFAULT_MAX_AGE_MS
                && candidate.motionGeneration == cameraState.pose().generation()
                && candidate.visualDocumentEpoch == visualDocumentEpoch.get()
                && candidate.surfaceTelemetryToken == activeScrollTelemetryToken
                && candidate.scrollSurfaceKey.equals(activeScrollSurfaceKey)
                && candidate.projection.equals(latestProjection)
                && latestCaptureWidth == candidate.sourceWidth
                && latestCaptureHeight == candidate.sourceHeight
                && viewport != null
                && viewport.width() == candidate.viewportWidth
                && viewport.height() == candidate.viewportHeight
                && cameraState.pose().x() == candidate.scrollX
                && cameraState.pose().y() == candidate.scrollY;
    }

    private void stageLateQualityPresentation(
            QualityInferenceFrame candidate,
            List<QualityBackfillCoordinator.BackfillRegion> worldRegions,
            long readyAtUptime, boolean repeatedCrop) {
        if (candidate == null || worldRegions == null) return;
        LateQualityPresentation staged = new LateQualityPresentation(
                candidate, worldRegions, readyAtUptime);
        LateQualityPresentation previous = pendingLateQualityPresentation.get();
        boolean preserve = repeatedCrop && !BuildConfig.IMMEDIATE_QUALITY_EXPERIMENT && previous != null
                && !previous.worldRegions.isEmpty() && !staged.worldRegions.isEmpty()
                && previous.phaseCertain && staged.phaseCertain
                && LateQualityPresentationGate.canPrecede(previous.stamp(), staged.stamp());
        QualityPresentationSlot.Stage result = pendingLateQualityPresentation.stage(
                staged, () -> lateQualitySceneIsCurrent(candidate),
                preserve ? previous : null, staged.fastSubmissionSequence);
        if (result == QualityPresentationSlot.Stage.STALE || result == QualityPresentationSlot.Stage.REJECTED) {
            CensorLabLog.i(TAG, "QUALITY_LATE_DROP reason="
                    + (result == QualityPresentationSlot.Stage.STALE ? "stale-before-stage" : "expiry-unavailable")
                    + " sourceFastSequence=" + candidate.fastSubmissionSequence
                    + " sourceGeneration=" + candidate.motionGeneration);
            return;
        }
        CensorLabLog.i(TAG, "QUALITY_LATE_STAGE sourceFastSequence="
                + candidate.fastSubmissionSequence
                + " sourceGeneration=" + candidate.motionGeneration
                + " regions=" + worldRegions.size()
                + " replaced=" + (result == QualityPresentationSlot.Stage.REPLACED)
                + " captureAgeMs=" + Math.max(0L,
                        readyAtUptime - candidate.capturedAtUptimeMillis));
        scheduleImmediateQualityRefresh();
    }

    private void expireCurrentQualityPresentation(LateQualityPresentation source) {
        synchronized (pendingLateQualityPresentation) {
            restoreQualityBasis(pendingLateQualityPresentation.expire(source));
        }
    }

    private void restoreQualityBasis(DisplayedQualityBasis displayed) {
        if (displayed == null || !running || !recognitionActive || overlay == null
                || displayed.owner != overlay) return;
        boolean sameDocument = isCurrentVisualDocument(
                displayed.stamp.documentEpoch, displayed.stamp.surfaceKey)
                && displayed.stamp.captureEpoch == captureEpoch.token()
                && displayed.stamp.applicationWindowId == activeApplicationWindowId.get()
                && displayed.stamp.surfaceToken == activeScrollTelemetryToken;
        // Restore the base of this exact display. Its geometry belongs to the original
        // camera even when a new motion event is about to offset the overlay.
        LateQualityPresentationGate.Stamp basis = displayed.stamp;
        overlay.updateWorldCache(sameDocument ? ContentSpaceRegionCache.forDisplay(displayed.baseRegions) : Collections.emptyList(),
                basis.sourceWidth, basis.sourceHeight,
                basis.cameraX, basis.cameraY, basis.viewportWidth, basis.viewportHeight);
    }

    /**
     * Experiment: refine only the currently displayed capture, never inventing scroll alignment.
     */
    private void scheduleImmediateQualityRefresh() {
        if (!BuildConfig.IMMEDIATE_QUALITY_EXPERIMENT
                || !immediateQualityScheduled.compareAndSet(false, true)) return;
        main.post(() -> postPipelineFrame(() -> {
            immediateQualityScheduled.set(false);
            LateQualityPresentation source = pendingLateQualityPresentation.get();
            DisplayedQualityBasis displayed = pendingLateQualityPresentation.basis();
            if (source == null || displayed == null || displayed.owner != overlay || !running || !recognitionActive
                    || overlay == null
                    || source.immediatelyPresented.get()
                    || !source.renderReference.sameBasis(displayed.renderReference)) return;
            synchronized (cameraState) {
                synchronized (worldCacheLock) {
                    Rect viewport = screenBounds();
                    LateQualityPresentationGate.Stamp current = new LateQualityPresentationGate.Stamp(
                            fastSubmissionSequence.get(), captureEpoch.token(), visualDocumentEpoch.get(),
                            activeScrollSurfaceKey, activeScrollTelemetryToken, cameraState.pose().generation(),
                            cameraState.pose().x(), cameraState.pose().y(), latestCaptureWidth,
                            latestCaptureHeight, viewport.width(), viewport.height(),
                            activeApplicationWindowId.get(), activeScrollSurfaceKey.isEmpty(), latestProjection);
                    long now = SystemClock.uptimeMillis();
                    if (!ImmediateQualityPresentationGate.allows(source.stamp(), displayed.stamp,
                            current, source.phaseCertain && displayed.phaseCertain,
                            source.capturedAtUptime, now, QualityBackfillCoordinator.DEFAULT_MAX_AGE_MS)) return;
                    List<Detection> additions = source.additionalCoverage(
                            source.scrollX, source.scrollY, displayed.tracks, Collections.emptyList());
                    synchronized (pendingLateQualityPresentation) {
                        if (pendingLateQualityPresentation.get() != source
                                || pendingLateQualityPresentation.basis() != displayed
                                || !source.immediatelyPresented.compareAndSet(false, true)) return;
                        // Keep the normal FAST handoff until another observation confirms this one.
                        List<Detection> combined = ContentSpaceRegionCache.forDisplay(
                                ContentSpaceRegionCache.withAdditions(displayed.baseRegions, additions));
                        overlay.updateWorldCache(combined, source.sourceWidth, source.sourceHeight,
                                source.scrollX, source.scrollY, source.viewportWidth, source.viewportHeight);
                        pendingLateQualityPresentation.markDisplayed(source, displayed);
                        CensorLabLog.i(TAG, "QUALITY_IMMEDIATE_PRESENT"
                                + " sourceFastSequence=" + source.fastSubmissionSequence
                                + " regions=" + additions.size()
                                + " readyToPresentMs=" + Math.max(0L, now - source.readyAtUptime)
                                + " captureAgeMs=" + Math.max(0L, now - source.capturedAtUptime));
                    }
                }
            }
        }));
    }

    /**
     * A worker may prepare coverage, but only the UI can consume a pending source.
     */
    private LateQualityPresentation peekLateQualityForFast(
            long consumerFastSequence,
            long consumerEpoch,
            long consumerDocumentEpoch,
            String consumerSurfaceKey,
            long consumerMotionGeneration,
            long consumerCameraX,
            long consumerCameraY,
            int sourceWidth,
            int sourceHeight,
            int viewportWidth,
            int viewportHeight,
            int consumerWindowId,
            CaptureViewport consumerProjection) {
        while (true) {
            LateQualityPresentation staged = pendingLateQualityPresentation.forFast(consumerFastSequence);
            if (staged == null) return null;
            LateQualityPresentation.Match match = staged.matchFast(
                    consumerFastSequence,
                    consumerEpoch,
                    consumerDocumentEpoch,
                    consumerSurfaceKey,
                    activeScrollTelemetryToken,
                    consumerMotionGeneration,
                    consumerCameraX,
                    consumerCameraY,
                    sourceWidth,
                    sourceHeight,
                    viewportWidth,
                    viewportHeight,
                    consumerWindowId, consumerProjection);
            if (match == LateQualityPresentation.Match.WAIT_FOR_NEXT_FAST) return null;
            if (match != LateQualityPresentation.Match.MATCH) {
                if (!pendingLateQualityPresentation.discard(staged)) continue;
                CensorLabLog.i(TAG, "QUALITY_LATE_DROP reason="
                        + "fast-fence"
                        + " sourceFastSequence=" + staged.fastSubmissionSequence
                        + " consumerFastSequence=" + consumerFastSequence
                        + " sourceGeneration=" + staged.motionGeneration
                        + " consumerGeneration=" + consumerMotionGeneration);
                return null;
            }
            return staged;
        }
    }

    private void clearLateQualityPresentation(String reason, boolean restoreBase) {
        LateQualityPresentation removed;
        LateQualityPresentation displayed;
        synchronized (pendingLateQualityPresentation) {
            removed = pendingLateQualityPresentation.invalidate();
            displayed = pendingLateQualityPresentation.displayed();
            if (!restoreBase || displayed == null) pendingLateQualityPresentation.clearDisplay();
        }
        if (displayed != null && restoreBase) {
            if (Looper.myLooper() == main.getLooper()) expireCurrentQualityPresentation(displayed);
            else main.post(() -> expireCurrentQualityPresentation(displayed));
        }
        if (removed != null) {
            CensorLabLog.i(TAG, "QUALITY_LATE_DROP reason=" + reason
                    + " sourceFastSequence=" + removed.fastSubmissionSequence
                    + " sourceGeneration=" + removed.motionGeneration);
        }
    }

    static long backfillTransformToken(
            int sourceWidth, int sourceHeight, int viewportWidth, int viewportHeight,
            CaptureViewport projection) {
        long value = 0xcbf29ce484222325L;
        value = (value ^ Math.max(1, sourceWidth)) * 0x100000001b3L;
        value = (value ^ Math.max(1, sourceHeight)) * 0x100000001b3L;
        value = (value ^ Math.max(1, viewportWidth)) * 0x100000001b3L;
        value = (value ^ Math.max(1, viewportHeight)) * 0x100000001b3L;
        // Quality boxes have already been mapped to display coordinates. Moving a
        // split-screen window changes their origin without changing either size.
        value = (value ^ projection.left()) * 0x100000001b3L;
        return (value ^ projection.top()) * 0x100000001b3L;
    }

    private void preemptQualityInference(String reason) {
        DetectionEngine quality = detector;
        if (quality == null || !quality.cancelActiveInference()) return;
        long count = qualityInferencePreemptions.incrementAndGet();
        Log.i(TAG, "QUALITY_PREEMPT reason=" + reason
                + " count=" + count
                + " fastPending=" + (fastFrames.hasPending())
                + " qualityActive=" + qualityInferenceDraining.get());
    }

    private void logQualityCancellation(String reason, DetectionEngine quality) {
        long count = qualityInferenceCancelledRuns.incrementAndGet();
        Log.i(TAG, "QUALITY_DROP reason=" + reason
                + " cancellationMs=" + quality.getLastCancellationMs()
                + " cancelledRuns=" + count
                + " preemptions=" + qualityInferencePreemptions.get());
    }

    private void logStreamingQualityDrop(
            String reason, QualityInferenceFrame candidate, long currentGeneration) {
        long dropped = staleQualityInferenceFrames.incrementAndGet();
        Log.i(TAG, "QUALITY_STREAM_DROP reason=" + reason
                + " sourceGeneration=" + candidate.motionGeneration
                + " currentGeneration=" + currentGeneration
                + " sourceFastSequence=" + candidate.fastSubmissionSequence
                + " currentFastSequence=" + fastSubmissionSequence.get()
                + " staleDropped=" + dropped);
    }

    private FastPriorityInferenceGate.QualityAdmission tryAcquireQualityGate() {
        QualitySchedule.Budget budget = qualitySchedule.budget(
                screenshotScheduler.lastDispatchMillis(), SystemClock.uptimeMillis());
        FastPriorityInferenceGate.QualityAdmission admission = inferenceGate.tryAcquireQuality(
                budget.available(), budget.required());
        if (!admission.admitted()) {
            logQualityGateSkip(admission.rejection(), fastSubmissionSequence.get(), budget);
        }
        return admission;
    }

    private void logQualityGateSkip(FastPriorityInferenceGate.QualityRejection rejection,
            long sourceFastSequence, QualitySchedule.Budget budget) {
        Log.i(TAG, "QUALITY_GATE_SKIP reason=" + rejection.name().toLowerCase()
                + " fastDemand=" + inferenceGate.hasFastDemand()
                + " activeLane=" + inferenceGate.activeLane().name().toLowerCase()
                + " availableSlackMs=" + budget.available()
                + " requiredBudgetMs=" + budget.required()
                + " lastSuccessfulQualityMs=" + budget.lastDuration()
                + " sourceFastSequence=" + sourceFastSequence
                + " currentFastSequence=" + fastSubmissionSequence.get());
    }

    static boolean isFastSubmissionCurrent(
            long sourceFastSequence,
            long currentFastSequence) {
        return sourceFastSequence == currentFastSequence;
    }

    /** Return after one frame so queued model changes run before the next admission. */
    private void processInferenceFrame(InferenceFrame candidate) {
        try {
            if (!isCurrentCapture(candidate.epoch)
                    || (!candidate.continuousMotionInference
                    && candidate.motionGeneration != cameraState.pose().generation())) return;
            runInference(candidate);
        } catch (Exception | Error error) {
            if (error instanceof Error || DetectionEngine.resourceCleanupFailed(error)) {
                quarantineVisualDetector(detachVisualDetector(true), error);
            }
            DiagnosticsRepository.fail(DIAGNOSTICS_MODE, error);
            Log.w(TAG, "Could not process detector frame", error);
        }
    }

    private void runInference(InferenceFrame candidate) throws Exception {
        DetectorConfig config = detectorConfig;
        if (config != null && config.getEnabledCategories().isEmpty()) {
            processFastFrame(candidate, null, config);
            return;
        }
        DetectionEngine realtime = fastDetector;
        if (realtime == null) {
            invalidateScene(candidate.scene, "fast-model-unavailable");
            return;
        }
        FastPriorityInferenceGate.FastDemand fastDemand = candidate.fastDemand;
        if (fastDemand == null) {
            // CPU fast and NNAPI quality own distinct sessions/providers. They may execute at the
            // same time; the measured governor below can temporarily pause new quality work, but
            // fast never waits for or cancels an already-running quality invocation.
            processFastFrame(candidate, realtime, config);
            return;
        }
        FastPriorityInferenceGate.Lease lease = fastDemand.tryAcquire(FAST_GATE_MAX_WAIT_MS);
        if (lease == null) {
            preemptQualityInference("fast-gate-timeout");
            qualityContention = new QualityContention(SystemClock.uptimeMillis() + QUALITY_CIRCUIT_BREAKER_MS,
                    candidate.epoch, candidate.visualDocumentEpoch, cameraState.pose().generation());
            screenshotScheduler.requestSettledFrame();
            queueSettledCapture();
            Log.w(TAG, "FAST_DROP reason=quality-gate-timeout waitBudgetMs="
                    + FAST_GATE_MAX_WAIT_MS + " sequence=" + candidate.fastSubmissionSequence);
            return;
        }
        try (FastPriorityInferenceGate.Lease acquired = lease) {
            if (!isFastSubmissionCurrent(
                    candidate.fastSubmissionSequence, fastSubmissionSequence.get())) {
                Log.i(TAG, "FAST_DROP reason=superseded-after-gate sourceSequence="
                        + candidate.fastSubmissionSequence + " currentSequence="
                        + fastSubmissionSequence.get() + " waitMs=" + acquired.waitMs());
                return;
            }
            if (acquired.waitMs() > 0L) {
                Log.i(TAG, "INFERENCE_GATE lane=fast waitMs=" + acquired.waitMs()
                        + " sequence=" + candidate.fastSubmissionSequence);
            }
            // The fast lane is the sole presentation authority, including source-frame effects.
            // Optional quality runs only through runStreamingQualityInference's cache-only path.
            if (!isCurrentCapture(candidate.epoch)) return;
            processFastFrame(candidate, realtime, config);
        }
    }

    private List<Detection> detectFastFrame(DetectionEngine engine, InferenceFrame candidate) throws Exception {
        Bitmap frame = candidate.frame;
        int sourceWidth = candidate.sourceWidth, sourceHeight = candidate.sourceHeight;
        boolean legacyFast = engine == fastDetector && !candidate.labCensorFrame;
        int[] inputShape = legacyFast && candidate.settledInput != null
                ? candidate.settledInput
                : rectangularFastInputShape(sourceWidth, sourceHeight, engine.getInferenceResolution());
        DetectionEngine.LegacyFastScope scope = legacyFast
                ? new DetectionEngine.LegacyFastScope(candidate.epoch, candidate.visualDocumentEpoch,
                        candidate.captureWindowId) : null;
        BooleanSupplier scopeCurrent = () -> engine == fastDetector
                && candidate.captureTime.valid
                && candidate.captureTime.kind == CaptureTimeReference.Kind.WINDOW_CLIENT_RECEIPT
                && isCurrentCapture(candidate.epoch)
                && candidate.captureWindowId == activeApplicationWindowId.get()
                && isCurrentVisualDocument(candidate.visualDocumentEpoch, candidate.scrollSurfaceKey)
                && !CensorLabCensorSession.isActive();
        long nativeBefore = legacyFast ? engine.legacyFastNativeRuns() : 0L;
        long reusedBefore = legacyFast ? engine.legacyFastReuses() : 0L;
        if (!legacyFast) engine.invalidateModelInputs();
        try {
            if (inputShape != null && "CPU".equals(engine.getActiveProvider())
                    && !rectangularFastInputDisabled.get()) {
                try {
                    List<Detection> result = legacyFast
                            ? engine.detectLegacyFast(frame, sourceWidth, sourceHeight, inputShape, scope, scopeCurrent)
                            : engine.detectRectangular(frame, sourceWidth, sourceHeight, inputShape[0], inputShape[1]);
                    if (rectangularFastInputReported.compareAndSet(false, true)) {
                        Log.i(TAG, "FAST_INPUT mode=rectangular provider=CPU shape="
                                + inputShape[0] + 'x' + inputShape[1]
                                + " source=" + sourceWidth + 'x' + sourceHeight);
                    }
                    return result;
                } catch (RuntimeException | ai.onnxruntime.OrtException failure) {
                    if (DetectionEngine.resourceCleanupFailed(failure)) throw failure;
                    rectangularFastInputDisabled.set(true);
                    Log.w(TAG, "Rectangular fast input rejected; keeping square fallback", failure);
                }
            }
            return legacyFast
                    ? engine.detectLegacyFast(frame, sourceWidth, sourceHeight, null, scope, scopeCurrent)
                    : engine.detect(frame, sourceWidth, sourceHeight);
        } finally {
            if (legacyFast) {
                legacyFastNativeRuns.addAndGet(engine.legacyFastNativeRuns() - nativeBefore);
                legacyFastReuses.addAndGet(engine.legacyFastReuses() - reusedBefore);
            }
        }
    }

    public static int[] rectangularFastInputShape(
            int sourceWidth, int sourceHeight, int longEdge) {
        return VisualInferencePolicy.rectangularInput(sourceWidth, sourceHeight, longEdge);
    }

    private void processFastFrame(InferenceFrame candidate, DetectionEngine engine,
            DetectorConfig config) throws Exception {
        // A restart while inference is running must not let an old completion
        // displace a pending scene in the next activation's queue.
        AccessibilityScenePresenter destination = scenePresenter;
        if (!isCurrentVisualDocument(candidate.visualDocumentEpoch,
                candidate.scrollSurfaceKey)) {
            invalidateScene(candidate.scene, "visual-document-changed-before-inference");
            return;
        }
        long requestedEpoch = candidate.epoch;
        int width = candidate.sourceWidth;
        int height = candidate.sourceHeight;
        // The settings callback can publish its new document before its queued
        // configuration task runs. Apply that exact snapshot on the model owner.
        if (engine != null && installedFastConfig != config) {
            engine.setConfig(fastDetectorConfig(config));
            engine.refreshPowerPolicy();
            installedFastConfig = config;
            if (detectorConfig != config || !isCurrentCapture(requestedEpoch)
                    || !isCurrentVisualDocument(candidate.visualDocumentEpoch, candidate.scrollSurfaceKey)) {
                invalidateScene(candidate.scene, "fast-settings-changed");
                return;
            }
        }
        boolean qualityActiveAtFastStart = qualityInferenceExecuting.get();
        List<Detection> visualDetections = engine == null ? Collections.emptyList()
                : candidate.projection.map(detectFastFrame(engine, candidate));
        boolean concurrentQualityOverlap = concurrentQualityConfigured()
                && (qualityActiveAtFastStart || qualityInferenceExecuting.get());
        if (engine != null && !engine.wasLastRunReused()) {
            observeFastConcurrency(candidate.visualDocumentEpoch, engine.getLastRuntimeMs(), concurrentQualityOverlap);
        }
        if (detectorConfig != config || !isCurrentVisualDocument(candidate.visualDocumentEpoch,
                candidate.scrollSurfaceKey)) {
            invalidateScene(candidate.scene, "visual-document-changed-during-inference");
            return;
        }
        CaptureScrollTimeline.Phase phase = resolveCapturePhase(candidate.request, candidate.captureTime);
        if (phase == null) {
            invalidateScene(candidate.scene, "camera-history-unavailable");
            return;
        }
        int rawVisualCount = visualDetections.size();
        int qualityOnlyCount = 0;
        visualDetections = FastVisualGate.filter(visualDetections, config);
        int acceptedFastCount = visualDetections.size();
        StableFastInput input = candidate.settledInput != null && candidate.captureWindowId >= 0
                && !phase.phaseUncertain && acceptedFastCount > 0 && engine != null
                && engine == fastDetector && !candidate.labCensorFrame
                && "CPU".equals(engine.getActiveProvider()) && !rectangularFastInputDisabled.get()
                && candidate.motionGeneration == phase.motionGeneration
                ? StableFastInput.next(stableFastInput, candidate.fastSubmissionSequence,
                        phase.motionGeneration, candidate.captureTime, engine.wasLastRunReused(),
                        new InputScope(candidate.epoch, candidate.visualDocumentEpoch,
                                candidate.captureWindowId, candidate.projection))
                : null;
        stableFastInput = input;
        candidate.inputWitness.set(input);
        SceneTransactionCoordinator.Scene scene = candidate.scene;
        if (scene != null) {
            long fastReadyAt = SystemClock.uptimeMillis();
            traceCaptureStage(candidate.capturedAtUptimeMillis, "fast-ready");
            SceneTransactionCoordinator.Status status = completeFastScene(candidate, phase.motionGeneration);
            if (status == null) {
                CensorLabLog.i(TAG, "FAST_DROP reason=completed-scope-changed id=" + scene.key
                        + " sourceSequence=" + candidate.fastSubmissionSequence
                        + " currentSequence=" + fastSubmissionSequence.get());
                return;
            }
            CensorLabLog.i(TAG, "FAST_READY id=" + scene.key
                    + " captureAgeMs="
                    + (fastReadyAt - candidate.capturedAtUptimeMillis)
                    + " rawVisual=" + rawVisualCount
                    + " acceptedVisual=" + visualDetections.size()
                    + " transactionStatus=" + status.name());
            if (status != SceneTransactionCoordinator.Status.COMMITTED) {
                CensorLabLog.i(TAG, "FAST_DROP reason=scene-closed id=" + scene.key
                        + " sourceSequence=" + candidate.fastSubmissionSequence
                        + " currentSequence=" + fastSubmissionSequence.get());
                return;
            }
            // Only the serial FAST worker changes contention state. A committed frame
            // after a new scroll can reopen ordinary admission for the next source.
            // Model failures and the concurrency governor have independent gates.
            QualityContention pause = qualityContention;
            if (pause != QualityContention.CLEAR && pause.recovered(SystemClock.uptimeMillis(),
                    candidate.epoch, candidate.visualDocumentEpoch, candidate.motionGeneration,
                    cameraState.pose().generation(), scene.mode == SceneTransactionCoordinator.Mode.SETTLED_FAST_ONLY,
                    phase.phaseUncertain || hasPendingScrollLookup())
                    && isCurrentCapture(candidate.epoch)
                    && isCurrentVisualDocument(candidate.visualDocumentEpoch, candidate.scrollSurfaceKey)
                    && candidate.fastSubmissionSequence == fastSubmissionSequence.get()) {
                qualityContention = QualityContention.CLEAR;
                CensorLabLog.i(TAG, "QUALITY_CONTENTION_RECOVERED sequence=" + candidate.fastSubmissionSequence);
            }
        }
        TextSmutConfig currentTextConfig = textSmutConfig;
        boolean includeText = currentTextConfig != null && currentTextConfig.isEnabled();
        var textSources = includeText ? currentTextSources() : InferenceScrollReprojector.TextSources.EMPTY;
        if (includeText) requestTextRefresh();
        if (!isCurrentCapture(requestedEpoch)
                || (!candidate.continuousMotionInference
                && phase.motionGeneration != cameraState.pose().generation())) return;
        Rect viewport = screenBounds();
        CaptureCamera.Alignment cameras = cameraState.align(candidate.request, candidate.captureTime,
                phase.phaseUncertain || hasPendingScrollLookup());
        if (cameras == null) {
            invalidateScene(candidate.scene, "camera-history-unavailable");
            return;
        }
        long requestedScrollX = cameras.source().scrollX;
        long requestedScrollY = cameras.source().scrollY;
        long inferenceMotionGeneration = cameras.source().motionGeneration;
        // A late correction changes placement only. It cannot certify cache evidence.
        boolean capturePhaseUncertain = cameras.source().phaseUncertain
                || phase.motionGeneration != inferenceMotionGeneration;
        long captureEventDeliveryDelayMs = cameras.source().maximumDeliveryDelayMs;
        if (requestedScrollX != candidate.scrollX || requestedScrollY != candidate.scrollY
                || inferenceMotionGeneration != candidate.motionGeneration) {
            CensorLabLog.i(TAG, "CAPTURE_PHASE_REFRESH sourceScroll="
                    + candidate.scrollX + ',' + candidate.scrollY
                    + " refreshedScroll=" + requestedScrollX + ',' + requestedScrollY
                    + " sourceGeneration=" + candidate.motionGeneration
                    + " refreshedGeneration=" + inferenceMotionGeneration
                    + " phaseUncertain=" + capturePhaseUncertain
                    + " eventDeliveryDelayMs=" + captureEventDeliveryDelayMs);
        }
        int linkedVisuals = visualDetections.isEmpty() ? 0 : VisualIdentityReconciler.associate(
                visualDetections, identityTracksForSource(width, height, requestedScrollX, requestedScrollY, viewport));
        for (Detection detection : visualDetections) {
            if (detection != null && detection.getSource()
                    == Detection.ObservationSource.QUALITY_VISUAL) {
                qualityOnlyCount++;
            }
        }
        RenderSourceReference measuredReference = resolveRenderReference(
                requestedEpoch, candidate.visualDocumentEpoch, candidate.captureWindowId,
                viewport.width(), viewport.height(), candidate.screenshotUptimeMillis,
                requestedScrollX, requestedScrollY, !capturePhaseUncertain);
        // Only a visual batch still at its own source pose can be corrected at publication.
        // A reprojected or measured batch already has a distinct coordinate basis.
        RenderSourceReference frameRenderReference = capturePhaseUncertain && !measuredReference.isKnown()
                && candidate.captureTime.kind == CaptureTimeReference.Kind.WINDOW_CLIENT_RECEIPT
                && candidate.captureWindowId >= 0 && candidate.continuousMotionInference
                && requestedScrollX == cameras.destination().x() && requestedScrollY == cameras.destination().y()
                ? RenderSourceReference.unmeasuredFrame() : measuredReference;
        ScrollPosition alignment;
        List<TrackedObject> tracks;
        List<Detection> referenced;
        synchronized (sceneLifecycleLock) {
            // A capture can pass its entry guard immediately before a calibration fence.
            // Recheck under the same lock as that fence, including non-transactional scenes.
            if (!isCurrentVisualDocument(candidate.visualDocumentEpoch, candidate.scrollSurfaceKey)) return;
            if (scene != null && !sceneCoordinator.isPresentationCurrent(scene)) {
                CensorLabLog.i(TAG, "SCENE_LATE_DROP id=" + scene.key
                        + " lane=commit reason=not-current-before-tracker");
                return;
            }
            // Non-continuous presets must still reject any motion since FAST admission.
            if (!candidate.continuousMotionInference
                    && phase.motionGeneration != cameraState.pose().generation()) return;
            alignment = consumeTrackerMotion(width, height, viewport, cameras.destination());
            List<Detection> detections = InferenceScrollReprojector.fuseAtViewport(
                    visualDetections, textSources, width, height, viewport.width(), viewport.height(),
                    requestedScrollX, requestedScrollY, alignment.scrollX, alignment.scrollY);
            // Opaque provenance follows raw observations; tracking never consumes its values.
            referenced = new ArrayList<>(detections.size());
            for (Detection detection : detections) {
                referenced.add(detection.getSource() == Detection.ObservationSource.VISUAL
                        && !"text_smut".equals(detection.getCategory())
                        && !detection.getCategory().startsWith("text_")
                        ? detection.withRenderSourceReference(frameRenderReference) : detection);
            }
            tracks = tracker.update(referenced);
        }
        VisualTrackArbitrator.Result renderArbitration = VisualTrackArbitrator.arbitrate(tracks, referenced);
        List<TrackedObject> renderTracks = renderArbitration.tracks();
        Rect cacheViewport = viewport;
        LateQualityPresentation lateQualityForScene = peekLateQualityForFast(
                candidate.fastSubmissionSequence,
                requestedEpoch,
                candidate.visualDocumentEpoch,
                candidate.scrollSurfaceKey,
                inferenceMotionGeneration,
                alignment.scrollX,
                alignment.scrollY,
                width,
                height,
                cacheViewport.width(),
                cacheViewport.height(),
                candidate.captureWindowId, candidate.projection);
        List<Detection> cachedRenderRegions = updateWorldCache(
                renderTracks, alignment.scrollX, alignment.scrollY,
                width, height, cacheViewport.width(), cacheViewport.height(),
                worldCacheEvidence(scene == null ? null : scene.mode,
                        inferenceMotionGeneration == cameraState.pose().generation(), candidate.screenshotUptimeMillis)
                        .withFastInput(input == null ? 0 : input.first())
                        .inWindow(candidate.projection).fromCapture(candidate.captureTime),
                scene == null ? "legacy-fast" : scene.mode.name(),
                candidate.visualDocumentEpoch, candidate.scrollSurfaceKey,
                inferenceMotionGeneration, !capturePhaseUncertain);
        List<Detection> lateQualityRegions = lateQualityForScene == null
                ? Collections.emptyList()
                : lateQualityForScene.additionalCoverage(alignment.scrollX, alignment.scrollY, renderTracks, cachedRenderRegions);
        List<Detection> presentationRenderRegions = ContentSpaceRegionCache.withAdditions(
                cachedRenderRegions, lateQualityRegions);
        int qualityOnlyTrackCount = 0;
        traceCaptureStage(candidate.capturedAtUptimeMillis, "geometry-ready");
        for (TrackedObject track : tracks) {
            if (track != null && track.getObservationSource() == Detection.ObservationSource.QUALITY_VISUAL) {
                qualityOnlyTrackCount++;
            }
        }
        recordSupplementedTrackState(tracks, width, height, candidate.labCensorFrame);
        long inferenceMs = engine == null ? 0 : engine.getLastInferenceMs();
        long preprocessMs = engine == null ? 0 : engine.getLastPreprocessMs();
        long runtimeMs = engine == null ? 0 : engine.getLastRuntimeMs();
        long postprocessMs = engine == null ? 0 : engine.getLastPostprocessMs();
        boolean visualFrame = engine != null;
        if (destination != null && destination.markProcessed() && visualFrame) {
            Log.i(TAG, "First accessibility fast frame processed in "
                    + inferenceMs + " ms at " + width + "x" + height);
        }
        Bitmap overlayFrame = candidate.retainedSourceFrame
                ? candidate.detachFrame() : null;
        DiagnosticsRepository.Snapshot diagnostics = DiagnosticsRepository.recordFrame(
                DIAGNOSTICS_MODE, inferenceMs, preprocessMs, runtimeMs, postprocessMs,
                SystemClock.uptimeMillis() - candidate.capturedAtUptimeMillis,
                droppedInferenceFrames.get(), tracks.size(), width, height);
        String diagnosticText = diagnosticsOverlayText(diagnostics);
        int publishedQualityOnlyCount = qualityOnlyCount;
        int publishedQualityOnlyTrackCount = qualityOnlyTrackCount;
        int publishedVisibleRenderTrackCount = visibleRenderTrackCount(
                renderTracks, width, height);
        InferenceScrollReprojector.ScreenMotion sourceFrameMotion =
                InferenceScrollReprojector.screenMotion(
                        requestedScrollX, requestedScrollY,
                        alignment.scrollX, alignment.scrollY);
        String faceGeometry = captureGapProbe == null
                ? null : FaceGeometryTrace.encode(visualDetections, renderTracks);
        Rect publicationViewport = cacheViewport;
        traceCaptureStage(candidate.capturedAtUptimeMillis, "publication-post");
        Runnable publication = () -> {
            traceCaptureStage(candidate.capturedAtUptimeMillis, "publication-main");
            traceCaptureStage(candidate.capturedAtUptimeMillis, "publication-tick");
            if (isCurrentCapture(requestedEpoch) && destination == scenePresenter && overlay != null
                    && isCurrentVisualDocument(candidate.visualDocumentEpoch,
                            candidate.scrollSurfaceKey)
                    && (candidate.continuousMotionInference
                    || inferenceMotionGeneration == cameraState.pose().generation())
                    && (scene == null
                    || sceneCoordinator.isPresentationCurrent(scene))) {
                ScrollPosition current = currentScrollPosition();
                InferenceScrollReprojector.ScreenMotion liveMotion =
                        InferenceScrollReprojector.screenMotion(
                                alignment.scrollX, alignment.scrollY,
                                current.scrollX, current.scrollY);
                long publishedAt = SystemClock.uptimeMillis();
                if (faceGeometry != null) CensorLabLog.i(TAG, "FACE_GEOMETRY v=2 id="
                        + candidate.capturedAtUptimeMillis + " source=" + width + 'x' + height
                        + " viewport=" + publicationViewport.width() + 'x' + publicationViewport.height()
                        + " cameras=" + requestedScrollX + ',' + requestedScrollY + ','
                        + alignment.scrollX + ',' + alignment.scrollY + ',' + current.scrollX + ',' + current.scrollY
                        + " " + faceGeometry + " spatial=-");
                publishDiagnostics(diagnosticText);
                if (overlay.ensureShown()) {
                    CensorLabLog.i(TAG, "OVERLAY_REATTACH reason=missing-window"
                            + " sourceFastSequence=" + candidate.fastSubmissionSequence
                            + " tracks=" + renderTracks.size()
                            + " cached=" + cachedRenderRegions.size());
                }
                List<Detection> regionsForView;
                boolean lateQualityPublished;
                long firstOverlayAt;
                Rect liveViewport = lateQualityForScene == null ? null : screenBounds();
                // A resolved event can reach main after tracking but predate this screenshot.
                // Replay only that source's suffix. Never advance the display camera a second time.
                CaptureCamera.Pose origin = frameRenderReference.isUnmeasuredFrame()
                        && candidate.captureWindowId == activeApplicationWindowId.get()
                        && cameraState.pose().generation() != inferenceMotionGeneration
                        ? cameraState.backfillOrigin(candidate.captureTime,
                                requestedScrollX, requestedScrollY, inferenceMotionGeneration) : null;
                synchronized (pendingLateQualityPresentation) {
                    CaptureCamera.Pose pose = cameraState.pose();
                    lateQualityPublished = lateQualityForScene != null && !capturePhaseUncertain
                            && lateQualityForScene.matchFast(candidate.fastSubmissionSequence,
                                    captureEpoch.token(), visualDocumentEpoch.get(), activeScrollSurfaceKey,
                                    activeScrollTelemetryToken, pose.generation(), pose.x(), pose.y(),
                                    latestCaptureWidth, latestCaptureHeight, liveViewport.width(),
                                    liveViewport.height(), activeApplicationWindowId.get(), latestProjection)
                                    == LateQualityPresentation.Match.MATCH
                            && pendingLateQualityPresentation.acquireForFast(
                                    lateQualityForScene, lateQualityForScene.surfaceKey.isEmpty(),
                                    candidate.fastSubmissionSequence);
                    regionsForView = ContentSpaceRegionCache.forDisplay(
                            lateQualityPublished ? presentationRenderRegions : cachedRenderRegions);
                    overlay.setTapSourceLabOwned(candidate.labCensorFrame);
                    overlay.updateWorldWithCache(
                            renderTracks, regionsForView, width, height, overlayFrame,
                            alignment.scrollX, alignment.scrollY,
                            origin == null ? requestedScrollX : origin.x(),
                            origin == null ? requestedScrollY : origin.y(),
                            publicationViewport.width(), publicationViewport.height(), frameRenderReference);
                    firstOverlayAt = destination.overlayAccepted(visualFrame) ? SystemClock.uptimeMillis() : -1L;
                    contentSpaceRegionCache.markDisplayed(regionsForView);
                    boolean added = lateQualityPublished && !lateQualityRegions.isEmpty();
                    if (BuildConfig.IMMEDIATE_QUALITY_EXPERIMENT || added) {
                        DisplayedQualityBasis basis = new DisplayedQualityBasis(overlay,
                                new LateQualityPresentationGate.Stamp(candidate.fastSubmissionSequence,
                                        requestedEpoch, candidate.visualDocumentEpoch, candidate.scrollSurfaceKey,
                                        activeScrollTelemetryToken, inferenceMotionGeneration,
                                        alignment.scrollX, alignment.scrollY, width, height,
                                        publicationViewport.width(), publicationViewport.height(),
                                        candidate.captureWindowId, candidate.scrollSurfaceKey.isEmpty(), candidate.projection),
                                !capturePhaseUncertain, BuildConfig.IMMEDIATE_QUALITY_EXPERIMENT
                                        ? renderTracks : Collections.emptyList(), cachedRenderRegions, frameRenderReference);
                        pendingLateQualityPresentation.markDisplayed(added ? lateQualityForScene : null, basis);
                        scheduleImmediateQualityRefresh();
                    } else {
                        pendingLateQualityPresentation.clearDisplay();
                    }
                }
                traceCalibrationScene(
                        scene == null ? "legacy"
                                : scene.key.toString(),
                        renderTracks, regionsForView,
                        width, height, alignment.scrollX, alignment.scrollY,
                        current.scrollX, current.scrollY);
                if (lateQualityPublished && lateQualityForScene.fastPresented.compareAndSet(false, true)) {
                    CensorLabLog.i(TAG, "QUALITY_LATE_PRESENT sourceFastSequence="
                            + lateQualityForScene.fastSubmissionSequence
                            + " consumerFastSequence=" + candidate.fastSubmissionSequence
                            + " sourceGeneration=" + lateQualityForScene.motionGeneration
                            + " regions=" + lateQualityRegions.size()
                            + " readyToPresentMs=" + Math.max(0L,
                                    publishedAt - lateQualityForScene.readyAtUptime));
                } else if (lateQualityPublished) {
                    CensorLabLog.i(TAG, "QUALITY_RETAINED_PRESENT sourceFastSequence="
                            + lateQualityForScene.fastSubmissionSequence
                            + " consumerFastSequence=" + candidate.fastSubmissionSequence
                            + " regions=" + lateQualityRegions.size()
                            + " captureAgeMs=" + Math.max(0L,
                                    publishedAt - lateQualityForScene.capturedAtUptime));
                }
                lastFastOverlayGeneration = cameraState.pose().generation();
                long publishDelay = publishedAt - candidate.capturedAtUptimeMillis;
                if (scene != null) {
                    CensorLabLog.i(TAG, "SCENE_COMMIT id=" + scene.key
                            + " kind=" + scene.mode.name()
                            + " captureAgeMs=" + publishDelay
                            + " fast=" + acceptedFastCount + " quality=0"
                            + " renderTracks=" + renderTracks.size()
                            + " visibleDeadlineMiss=" + (publishedAt > scene.visibleDeadlineUptimeMillis));
                }
                if (firstOverlayAt >= 0L) {
                    Log.i(TAG, "STARTUP session=" + captureEpoch.activation()
                            + " phase=first-fast-overlay uptimeMs=" + firstOverlayAt);
                    // The presenter runs inside the display tick. Let this traversal
                    // finish before optional provider startup competes with the first draw.
                    main.post(() -> {
                        if (isCurrentCapture(requestedEpoch)) {
                            scheduleQualityDetectorInitialization(detectorConfig);
                        }
                    });
                }
                VisualGeometryDelta geometry = recordVisualGeometry(renderTracks);
                DiagnosticsRepository.recordPublishDelay(DIAGNOSTICS_MODE, publishDelay);
                CensorLabLog.i(TAG, "OVERLAY_PUBLISH pass=fast"
                        + " scrollId=" + scrollTraceId
                        + " captureAgeMs=" + publishDelay
                        + " inferenceMs=" + inferenceMs
                        + " preprocessMs=" + preprocessMs
                        + " runtimeMs=" + runtimeMs
                        + " postprocessMs=" + postprocessMs
                        + " afterMotionMs=" + (lastMotionUptime <= 0L
                                ? 0L : publishedAt - lastMotionUptime)
                        + " sourceScroll=" + requestedScrollX + ',' + requestedScrollY
                        + " alignedScroll=" + alignment.scrollX + ',' + alignment.scrollY
                        + " currentScroll=" + current.scrollX + ',' + current.scrollY
                        + " sourceReproject=" + sourceFrameMotion.dx + ','
                        + sourceFrameMotion.dy
                        + " liveReproject=" + liveMotion.dx + ',' + liveMotion.dy
                        + " captureGeneration=" + inferenceMotionGeneration
                        + " capturePhaseUncertain=" + capturePhaseUncertain
                        + " captureEventDelayMs=" + captureEventDeliveryDelayMs
                        + " currentGeneration=" + cameraState.pose().generation()
                        + " tracks=" + tracks.size()
                        + " rawVisual=" + rawVisualCount
                        + " cachedQuality=0"
                        + " qualityOnly=" + publishedQualityOnlyCount
                        + " identityRealtimeLinked=" + linkedVisuals
                        + " identityQualityLinked=0 identityFused=0 identityCarriedQuality=0 identityUnlinkedQuality=0"
                        + " geometryMatched=" + geometry.matched
                        + " geometryChanged=" + geometry.changed
                        + " maxCenterDeltaPx=" + geometry.maxCenterDeltaPx
                        + " maxSizeDeltaPx=" + geometry.maxSizeDeltaPx
                        + " dropped=" + droppedInferenceFrames.get()
                        + " duplicatesSuppressed=" + renderArbitration.suppressed()
                        + " renderHandOffs=" + renderArbitration.handedOff()
                        + " qualityOnlyTracks=" + publishedQualityOnlyTrackCount
                        + " renderTracks=" + renderTracks.size()
                        + " visibleRenderTracks=" + publishedVisibleRenderTrackCount
                        + " qualityActive=" + qualityInferenceDraining.get()
                        + " qualityConcurrent=" + concurrentQualityOverlap
                        + " qualityPreemptions=" + qualityInferencePreemptions.get()
                        + " qualityCancelledRuns=" + qualityInferenceCancelledRuns.get()
                        + " renderSourceKnown=" + frameRenderReference.isKnown()
                        + " renderSourceTime=" + frameRenderReference.sourceUptimeMillis()
                        + " renderSourceBias=" + Math.round(frameRenderReference.biasX())
                        + ',' + Math.round(frameRenderReference.biasY()));
            } else if (overlayFrame != null) {
                overlayFrame.recycle();
            }
        };
        String presentationId = scene == null
                ? "legacy-" + candidate.fastSubmissionSequence
                : scene.key.toString();
        AccessibilityScenePresenter.Frame presentation = presentationFrame(presentationId, publication, () -> {
            if (overlayFrame != null && !overlayFrame.isRecycled()) {
                overlayFrame.recycle();
            }
        });
        if (destination == null) presentation.dispose();
        else destination.submit(presentation);
    }

    /** Numeric-only teacher record used to mask/score censors against the recorded pixels. */
    private void traceCalibrationScene(
            String sceneId,
            List<TrackedObject> live,
            List<Detection> cached,
            int width,
            int height,
            long trackCameraX,
            long trackCameraY,
            long currentCameraX,
            long currentCameraY) {
        if (!CensorLabRecorder.isActive()) return;
        StringBuilder liveBoxes = new StringBuilder(512);
        StringBuilder cachedBoxes = new StringBuilder(256);
        int liveCount = appendCalibrationTrackBoxes(
                liveBoxes, live, CALIBRATION_MAX_LIVE_BOXES);
        int cachedCount = appendCalibrationDetectionBoxes(cachedBoxes, cached,
                Math.max(0, CALIBRATION_MAX_TOTAL_BOXES - liveCount));
        CensorLabLog.i(TAG, "CALIBRATION_SCENE id=" + sceneId
                + " size=" + width + 'x' + height
                + " trackCamera=" + trackCameraX + ',' + trackCameraY
                + " currentCamera=" + currentCameraX + ',' + currentCameraY
                + " liveCount=" + (live == null ? 0 : live.size())
                + " cachedCount=" + (cached == null ? 0 : cached.size())
                + " encodedLive=" + liveCount
                + " encodedCached=" + cachedCount
                + " liveBoxes=" + liveBoxes
                + " cachedBoxes=" + cachedBoxes);
    }

    private static int appendCalibrationTrackBoxes(
            StringBuilder output, List<TrackedObject> tracks, int limit) {
        int written = 0;
        if (tracks == null || limit <= 0) return written;
        for (TrackedObject track : tracks) {
            if (track == null || written >= limit) break;
            if (written > 0) output.append(';');
            appendCalibrationBox(output, track.getBox());
            output.append(',').append(track.getId());
            written++;
        }
        return written;
    }

    private static int appendCalibrationDetectionBoxes(
            StringBuilder output, List<Detection> detections, int limit) {
        int written = 0;
        if (detections == null || limit <= 0) return written;
        for (Detection detection : detections) {
            if (detection == null || written >= limit) break;
            if (written > 0) output.append(';');
            appendCalibrationBox(output, detection.getBox());
            written++;
        }
        return written;
    }

    private static void appendCalibrationBox(StringBuilder output, BBox box) {
        if (box == null) {
            output.append("0,0,0,0");
            return;
        }
        output.append(box.getX()).append(',').append(box.getY()).append(',')
                .append(box.getWidth()).append(',').append(box.getHeight());
    }

    private CaptureScrollTimeline.Phase resolveCapturePhase(
            CaptureCamera.Request request, CaptureTimeReference time) {
        CaptureScrollTimeline.Phase phase = cameraState.resolve(request, time);
        return phase == null ? null : phase.withUnresolvedMotion(hasPendingScrollLookup());
    }

    /** Shared confirmed-track bookkeeping for fast, supplemented quality and text-only captures. */
    private void recordSupplementedTrackState(
            List<TrackedObject> tracks,
            int width,
            int height,
            boolean labOwnedSource) {
        if (!CensorLabCensorSession.allowsNormalCensorEffects(labOwnedSource)) return;
        DetectorConfig currentConfig = detectorConfig;
        int recordedBlocks = stats.recordTracks(tracks, currentConfig == null
                ? null : currentConfig.getEnabledCategories());
        long now = System.currentTimeMillis();
        if (recordedBlocks > 0) {
            int charged = penance.recordInfraction(
                    PenanceInfraction.NEW_DETECTION, recordedBlocks, now);
            PenanceChargeNotifier.show(host, penance,
                    PenanceInfraction.NEW_DETECTION, charged, now);
            new AchievementManager(host).checkAchievements(stats.load());
        }
        int dwellInfractions = dwellTracker.update(
                tracks, now, penance.getDwellSeconds() * 1_000L, false);
        if (dwellInfractions > 0) {
            int charged = penance.recordInfraction(
                    PenanceInfraction.CENSORED_DWELL, dwellInfractions, now);
            PenanceChargeNotifier.show(host, penance,
                    PenanceInfraction.CENSORED_DWELL, charged, now);
        }
        updatePopupTracks(tracks, width, height);
    }

    static long captureDelayMs(DetectorConfig config) {
        int threads = config == null ? 2 : config.getInferenceThreads();
        long floor;
        if (threads <= 1) floor = 450L;
        else if (threads == 2) floor = 300L;
        else if (threads == 3) floor = 240L;
        else floor = 180L;
        return Math.max(floor, config == null ? 0L : config.getDetectionIntervalMs());
    }

    static DetectorConfig fastDetectorConfig(DetectorConfig quality) {
        DetectorConfig source = quality == null ? DetectorConfig.builder().build() : quality;
        return VisualInferencePolicy.fast(source);
    }

    static DetectorConfig qualityDetectorConfig(DetectorConfig source) {
        return VisualInferencePolicy.quality(source);
    }

    static DetectorConfig accessibilityTrackerConfig(DetectorConfig configured) {
        DetectorConfig source = configured == null
                ? DetectorConfig.builder().build() : configured;
        return source.toBuilder()
                .motionPrediction(false)
                .velocitySmoothing(0f)
                .maxExtrapolationMs(0f)
                .build();
    }

    static boolean usesContinuousMotionInference(DetectorConfig config) {
        return config != null && config.getInferenceThreads() >= 3;
    }

    /** Medium and High support independent FAST and detail observations. */
    static boolean usesAtomicScenePipeline(DetectorConfig config) {
        return config != null && !config.getEnabledCategories().isEmpty() && config.getInferenceThreads() >= 3
                && config.getInferenceResolution() > FAST_INFERENCE_RESOLUTION;
    }

    static boolean shouldPreemptQualityForCapture(boolean qualityActive) {
        return qualityActive;
    }

    static int fastInferenceFrameResolution(
            DetectorConfig config,
            boolean fastDetectorReady,
            boolean sourceFrameRequired) {
        int configured = config == null
                ? FAST_INFERENCE_RESOLUTION : config.getInferenceResolution();
        return fastDetectorReady && !sourceFrameRequired
                && usesAtomicScenePipeline(config)
                ? FAST_INFERENCE_RESOLUTION : configured;
    }

    private ScheduledExecutorService newScheduledWorker(
            String name, int androidPriority) {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(() -> {
                Process.setThreadPriority(androidPriority);
                runnable.run();
            }, name);
            thread.setDaemon(true);
            return thread;
        });
        ScheduledExecutorService lane = pipelineCallbacks.wrap(executor);
        ownedWorkerLanes.removeIf(ScheduledExecutorService::isTerminated);
        ownedWorkerLanes.add(lane);
        return lane;
    }

    static boolean shouldEstimateFrameMotion(
            DetectorConfig config,
            long nowUptime,
            long lastAccessibilityScrollUptime) {
        // Ultra continuously classifies each accepted Accessibility frame. A second global-motion
        // estimator can only double-apply movement already represented by scroll events and the
        // next detector frame. Retain the estimator solely as a conservative fallback for slower
        // presets/apps that expose no usable Accessibility scroll events.
        if (config != null && config.getInferenceThreads() >= 4) return false;
        return lastAccessibilityScrollUptime <= 0L
                || nowUptime - lastAccessibilityScrollUptime >= 750L;
    }

    static boolean usesSemanticTextModel(DetectorConfig config) {
        return config != null && config.getInferenceThreads() >= 3;
    }

    static boolean usesScreenshotOcr(DetectorConfig config) {
        return config != null && config.getInferenceThreads() >= 4;
    }

    private boolean acceptScrollSurface(
            String surfaceKey,
            AccessibilitySurfaceIdentityResolver.Identity identity,
            long trustedAtUptime) {
        String safe = surfaceKey == null ? "" : surfaceKey.trim();
        if (safe.isEmpty()) return false;
        int removed;
        long document;
        boolean changed;
        boolean producerChanged;
        synchronized (cameraState) {
            synchronized (worldCacheLock) {
                changed = !safe.equals(activeScrollSurfaceKey);
                int nextWindowId = identity == null ? -1 : identity.windowId;
                long nextTelemetryToken = identity == null ? 0L : identity.telemetryToken();
                producerChanged = !changed && (activeScrollSurfaceWindowId != nextWindowId
                        || activeScrollTelemetryToken != nextTelemetryToken);
                boolean confirmingProvisional = activeScrollSurfaceProvisional
                        && activeScrollSurfaceWindowId == nextWindowId
                        && identity != null && identity.isCacheable();
                if (producerChanged || changed && !confirmingProvisional) fenceScrollInputs("owner-change");
                removed = changed ? contentSpaceRegionCache.clear() : 0;
                if (changed || producerChanged) qualityBackfillCoordinator.clear();
                activeScrollSurfaceKey = safe;
                activeScrollSurfaceWindowId = nextWindowId;
                activeScrollTelemetryToken = nextTelemetryToken;
                activeScrollSurfaceProvisional = false;
                activeScrollSurfaceConfidence = identity == null
                        ? AccessibilitySurfaceIdentityResolver.CONFIDENCE_LOW
                        : identity.confidence;
                activeScrollSurfaceLastTrustedUptime = Math.max(0L, trustedAtUptime);
                activeScrollSurfaceLowReuseCount = 0;
                document = changed ? advanceVisualDocument()
                        : visualDocumentEpoch.get();
            }
        }
        if (producerChanged) {
            qualityWake.cancel();
            qualityBackfillRunner.resetPolicyState();
            CensorLabLog.i(TAG, "QUALITY_BACKFILL_RESET reason=producer-change documentEpoch="
                    + document);
        }
        if (changed && !producerChanged) {
            qualityWake.cancel();
            qualityBackfillRunner.resetPolicyState();
        }
        if (!changed) return false;
        // A freshly identified surface must earn its own committed observations. Seeding it with
        // tracks from the previous surface is precisely how nested lists inherit stale boxes.
        invalidateCurrentScene("world-surface-change");
        CensorLabLog.i(TAG, "WORLD_CACHE_INVALIDATE reason=surface-change removed="
                + removed + " documentEpoch=" + document);
        return true;
    }

    private void disableWorldCacheForUnstableSurface(
            AccessibilitySurfaceIdentityResolver.Identity identity,
            String expectedActiveSurface) {
        int removed;
        long document;
        synchronized (cameraState) {
            synchronized (worldCacheLock) {
                if (!Objects.equals(activeScrollSurfaceKey, expectedActiveSurface)) return;
                if (activeScrollSurfaceKey == null || activeScrollSurfaceKey.isEmpty()) return;
                fenceScrollInputs("unstable-owner");
                removed = contentSpaceRegionCache.clear();
                qualityBackfillCoordinator.clear();
                activeScrollSurfaceKey = "";
                activeScrollSurfaceWindowId = -1;
                activeScrollTelemetryToken = 0L;
                activeScrollSurfaceProvisional = false;
                activeScrollSurfaceConfidence = AccessibilitySurfaceIdentityResolver.CONFIDENCE_LOW;
                activeScrollSurfaceLastTrustedUptime = 0L;
                activeScrollSurfaceLowReuseCount = 0;
                document = advanceVisualDocument();
            }
        }
        invalidateCurrentScene("world-surface-low-confidence");
        qualityWake.cancel();
        qualityBackfillRunner.resetPolicyState();
        CensorLabLog.i(TAG, "WORLD_CACHE_INVALIDATE reason=surface-low-confidence removed="
                + removed + " documentEpoch=" + document
                + " confidence=" + (identity == null ? -1 : identity.confidence));
    }

    private static String cacheSurfaceKey(
            AccessibilitySurfaceIdentityResolver.Identity identity) {
        if (identity == null || !identity.isCacheable()) return "";
        return "h:" + Long.toUnsignedString(identity.tokenHi, 16)
                + ':' + Long.toUnsignedString(identity.tokenLo, 16);
    }

    private void invalidateWorldCache(String reason) {
        tapTracker.clear();
        main.post(() -> { if (overlay != null) overlay.clearPersonCoverage(); });
        int removed;
        long document;
        synchronized (cameraState) {
            synchronized (worldCacheLock) {
                fenceScrollInputs("document-change");
                removed = contentSpaceRegionCache.clear();
                qualityBackfillCoordinator.clear();
                activeScrollSurfaceKey = "";
                activeScrollSurfaceWindowId = -1;
                activeScrollTelemetryToken = 0L;
                activeScrollSurfaceProvisional = false;
                activeScrollSurfaceConfidence = AccessibilitySurfaceIdentityResolver.CONFIDENCE_LOW;
                activeScrollSurfaceLastTrustedUptime = 0L;
                activeScrollSurfaceLowReuseCount = 0;
                document = advanceVisualDocument();
            }
        }
        // A structural reset starts a new document even if Android reuses the same application
        // window. Let the next screenshot establish a fresh document-scoped provisional surface;
        // low-confidence event rejection still keeps its non-structural no-reseed behavior.
        lastScrollTraceEventUptime = 0L;
        qualityWake.cancel();
        qualityBackfillRunner.resetPolicyState();
        invalidateCurrentScene("world-cache-" + reason);
        CensorLabLog.i(TAG, "WORLD_CACHE_INVALIDATE reason=" + reason
                + " removed=" + removed + " documentEpoch=" + document);
    }

    private long advanceVisualDocument() {
        synchronized (cameraState) {
            synchronized (worldCacheLock) {
                cameraState.retirePendingFrames();
                return visualDocumentEpoch.incrementAndGet();
            }
        }
    }

    private void fenceScrollInputs(String reason) {
        // Android can reuse the same node and window across documents. Retire all three
        // histories together so an in-flight callback can only update its old state.
        scrollHistory = new ScrollHistory();
        scrollInputGeneration.incrementAndGet();
        if (scrollLookup != null) {
            if (scrollLookup.outstanding() > 1) traceScrollGap(reason);
            scrollLookup.invalidate();
        }
    }

    private boolean isCurrentVisualDocument(long documentEpoch, String surfaceKey) {
        String currentSurface = activeScrollSurfaceKey;
        return documentEpoch == visualDocumentEpoch.get()
                && (surfaceKey == null ? "" : surfaceKey).equals(
                currentSurface == null ? "" : currentSurface);
    }

    static ContentSpaceRegionCache.Evidence worldCacheEvidence(
            SceneTransactionCoordinator.Mode kind, boolean motionCurrent, long capturedAtUptime) {
        int lane = !motionCurrent || kind == null || kind == SceneTransactionCoordinator.Mode.ACTIVE_FAST
                ? ContentSpaceRegionCache.Evidence.NONE
                : ContentSpaceRegionCache.Evidence.FAST;
        return ContentSpaceRegionCache.Evidence.full(lane, capturedAtUptime);
    }

    private List<Detection> updateWorldCache(
            List<TrackedObject> liveTracks,
            long cameraX,
            long cameraY,
            int sourceWidth,
            int sourceHeight,
            int viewportWidth,
            int viewportHeight,
            ContentSpaceRegionCache.Evidence evidence,
            String source,
            long expectedDocument,
            String expectedSurface,
            long expectedMotionGeneration,
            boolean phaseCertain) {
        String surface = expectedSurface == null ? "" : expectedSurface;
        if (surface.isEmpty()) return Collections.emptyList();
        List<ContentSpaceRegionCache.Observation> observations = new ArrayList<>();
        if (liveTracks != null) {
            for (TrackedObject track : liveTracks) {
                if (track == null || !track.isActive() || !track.isVisible()) continue;
                observations.add(new ContentSpaceRegionCache.Observation(
                        track.getId(), track.getClassName(), track.getCategory(),
                        track.getConfidence(), track.getRawBox(), true, false,
                        track.getFramesTracked(), track.getFramesMissing(),
                        false, null, false, track.getRenderSourceReference()));
            }
        }
        long now = SystemClock.uptimeMillis();
        ContentSpaceRegionCache.Update update;
        List<Detection> cached;
        int entries;
        boolean cacheWriteAccepted;
        synchronized (worldCacheLock) {
            if (!isCurrentVisualDocument(expectedDocument, surface)) {
                return Collections.emptyList();
            }
            // A queued event has not advanced the camera yet. Matching generations alone
            // cannot authorize saving or contradicting a region at an unresolved position.
            cacheWriteAccepted = phaseCertain && !hasPendingScrollLookup()
                    && expectedMotionGeneration == cameraState.pose().generation();
            update = cacheWriteAccepted ? contentSpaceRegionCache.observeCommittedScene(
                    expectedDocument, surface, now, cameraX, cameraY,
                    sourceWidth, sourceHeight, viewportWidth, viewportHeight,
                    evidence, observations) : ContentSpaceRegionCache.Update.EMPTY;
            if (update.viewportReset) qualityBackfillCoordinator.clear();
            cached = contentSpaceRegionCache.queryNearAsScreenDetections(
                    expectedDocument, surface, now, cameraX, cameraY,
                    sourceWidth, sourceHeight, viewportWidth, viewportHeight);
            entries = contentSpaceRegionCache.size();
        }
        CensorLabLog.i(TAG, "WORLD_CACHE_QUERY source=" + source
                + " entries=" + entries
                + " inserted=" + update.inserted
                + " updated=" + update.updated
                + " evicted=" + update.evicted
                + " viewportReset=" + update.viewportReset
                + " candidates=" + cached.size()
                + " camera=" + cameraX + ',' + cameraY
                + " documentEpoch=" + expectedDocument
                + " cacheWriteAccepted=" + cacheWriteAccepted
                + " sourceGeneration=" + expectedMotionGeneration);
        return cached;
    }

    CaptureCamera.Pose scrollSnapshot() { return cameraState.pose(); }

    // Window discovery may block across a document reset. Bind only after discovery,
    // under the same ownership boundary as reset, without holding it during platform I/O.
    CaptureCamera.Request bindCapture(long epoch, int window, long admittedAt) {
        synchronized (sceneLifecycleLock) {
            synchronized (cameraState) {
                return new CaptureCamera.Request(epoch, visualDocumentEpoch.get(), window,
                        admittedAt, cameraState.pose());
            }
        }
    }

    CaptureCamera.Pose commitScrollMotion(int dx, int dy, Long expectedGeneration,
            long effectiveAt, long receivedAt) {
        synchronized (cameraState) {
            if (expectedGeneration != null && hasPendingScrollLookup()) return null;
            return cameraState.move(dx, dy, expectedGeneration, effectiveAt, receivedAt);
        }
    }

    CaptureCamera.Pose commitFrameMotion(CaptureCamera.Request request,
            int dx, int dy, long expectedGeneration, long effectiveAt, long receivedAt) {
        // A same-window reload can advance the document without moving the camera.
        // Match inference lock order and release both before scheduling presentation.
        synchronized (cameraState) {
            synchronized (worldCacheLock) {
                if (!request.matches(captureEpoch.token(), visualDocumentEpoch.get(),
                        activeApplicationWindowId.get())) return null;
                if (hasPendingScrollLookup()) return null;
                CaptureCamera.Pose moved = cameraState.moveFrame(
                        dx, dy, expectedGeneration, effectiveAt, receivedAt);
                if (moved != null) scrollHistory.resolver.frameShift(dx, dy);
                return moved;
            }
        }
    }

    private CaptureCamera.Pose applyFrameMotion(CaptureCamera.Request request,
            int dx, int dy, long expectedGeneration, long effectiveAt, long receivedAt) {
        OverlayController target = overlay;
        CaptureCamera.Pose applied = commitFrameMotion(request, dx, dy, expectedGeneration, effectiveAt, receivedAt);
        if (applied == null) return null;
        boolean handedOff = false;
        try {
            handedOff = applyScrollMotion(dx, dy, request, target, false, Integer.MAX_VALUE,
                    effectiveAt, receivedAt, applied.generation());
            return handedOff ? applied : null;
        } finally {
            if (!handedOff) cameraState.finishFrame(applied.generation(), false);
        }
    }

    private void applyEventMotion(int dx, int dy, boolean allowPrediction, int remainingY,
            long effectiveAt, long receivedAt) {
        CaptureCamera.Pose applied = commitScrollMotion(dx, dy, null, effectiveAt, receivedAt);
        if (applied == null) return;
        // The next screenshot must not measure the event displacement a second time.
        if (motionEstimator != null) motionEstimator.reset();
        applyScrollMotion(dx, dy, null, overlay, allowPrediction, remainingY, effectiveAt, receivedAt, applied.generation());
    }

    private void traceScrollEvent(
            long nowUptime,
            long sourceUptime,
            long eventAgeMs,
            int rawDx,
            int rawDy,
            int dx,
            int dy,
            String source,
            String evidence,
            int adjustedPixels,
            boolean amplified,
            long surfaceTelemetryToken,
            byte surfaceConfidence,
            boolean surfaceCacheable,
            byte observedSurfaceConfidence,
            ScrollSurfaceHysteresis.Decision surfaceDecision,
            long motionProducerToken) {
        long gap = lastScrollTraceEventUptime <= 0L
                ? Long.MAX_VALUE : nowUptime - lastScrollTraceEventUptime;
        // The fallback estimator needs the event clock even without a trace.
        lastScrollTraceEventUptime = nowUptime;
        if (gap > 250L) {
            scrollTraceId++;
            scrollTraceStartedUptime = nowUptime;
        }
        if (!CensorLabLog.motionTracing()) return;
        if (gap > 250L) {
            CensorLabLog.i(TAG, "SCROLL_START id=" + scrollTraceId + " source=" + source);
        }
        CensorLabLog.i(TAG, "SCROLL_EVENT id=" + scrollTraceId + " source=" + source
                + " gapMs=" + (gap == Long.MAX_VALUE ? 0L : gap)
                + " eventAgeMs=" + eventAgeMs
                + " rawDx=" + rawDx + " rawDy=" + rawDy
                + " dx=" + dx + " dy=" + dy
                + " evidence=" + evidence
                + " adjustedPx=" + adjustedPixels
                + " amplified=" + amplified
                + " sourceUptimeMs=" + sourceUptime
                + " receivedUptimeMs=" + nowUptime
                + " surfaceToken=" + Long.toUnsignedString(surfaceTelemetryToken, 16)
                + " surfaceConfidence=" + surfaceConfidence
                + " surfaceCacheable=" + surfaceCacheable
                + " observedSurfaceConfidence=" + observedSurfaceConfidence
                + " surfaceDecision=" + (surfaceDecision == null
                        ? "UNKNOWN" : surfaceDecision.name())
                + " surfaceReuseAgeMs=" + (activeScrollSurfaceLastTrustedUptime <= 0L
                        ? -1L : Math.max(0L,
                                nowUptime - activeScrollSurfaceLastTrustedUptime))
                + " surfaceReuseCount=" + activeScrollSurfaceLowReuseCount
                + " motionToken=" + Long.toUnsignedString(motionProducerToken, 16)
                + " touchId=" + touchTraceId
                + " touchActive=" + touchInteractionActive
                + " sinceTouchStartMs=" + (touchInteractionActive
                        ? Math.max(0L, nowUptime - touchTraceStartedUptime) : -1L)
                + " documentEpoch=" + visualDocumentEpoch.get());
        main.removeCallbacks(settledScrollTrace);
        main.postDelayed(settledScrollTrace, MOTION_SETTLE_MS);
    }

    private void traceTouchInteraction(AccessibilityEvent event, boolean started) {
        long now = SystemClock.uptimeMillis();
        long source = event == null ? now : event.getEventTime();
        if (source <= 0L || source > now) source = now;
        if (started) {
            touchTraceId++;
            touchTraceStartedUptime = now;
            touchInteractionActive = true;
        }
        long duration = touchTraceStartedUptime <= 0L
                ? 0L : Math.max(0L, now - touchTraceStartedUptime);
        CensorLabLog.i(TAG, "CALIBRATION_TOUCH id=" + touchTraceId
                + " phase=" + (started ? "start" : "end")
                + " sourceUptimeMs=" + source
                + " receivedUptimeMs=" + now
                + " eventAgeMs=" + Math.max(0L, now - source)
                + " durationMs=" + duration);
        if (!started) touchInteractionActive = false;
    }

    private boolean applyScrollMotion(
            int dx,
            int dy,
            CaptureCamera.Request frameRequest,
            OverlayController target,
            boolean allowPrediction,
            int remainingY,
            long effectiveUptimeMillis,
            long receivedUptimeMillis,
            long expectedMotionGeneration) {
        qualitySchedule.cancelReservation();
        wakeCaptureAt(SystemClock.uptimeMillis());
        // Continuous fast observations are reprojected before tracking and presentation. Closing
        // their transaction here discards useful work even when no newer capture exists.
        invalidateNonReprojectableSceneForMotion();
        clearDetailInputs();
        clearLateQualityPresentation("motion", true);
        discardPendingQualityInference();
        resetTextConfirmationForMotion();
        long receivedAt = Math.max(0L, receivedUptimeMillis);
        long effectiveAt = Math.max(0L, Math.min(effectiveUptimeMillis, receivedAt));
        lastMotionUptime = receivedAt;
        screenshotScheduler.requestSettledFrame();
        offsetVisualGeometryHistory(dx, dy);
        if (!usesContinuousMotionInference(detectorConfig)) discardPendingInference();
        dwellTracker.onScroll();
        textDemand.request();
        invalidateAccessibilityTextSnapshot();
        invalidateOcrForMotion();
        main.removeCallbacks(settledTextRefresh);
        main.postDelayed(settledTextRefresh, SETTLED_SCROLL_REFRESH_MS);
        queueSettledCapture();
        String cacheSurface = activeScrollSurfaceKey;
        long cacheDocument = visualDocumentEpoch.get();
        int cacheSourceWidth = latestCaptureWidth;
        int cacheSourceHeight = latestCaptureHeight;
        ScrollPosition cacheCamera = currentScrollPosition();
        // An incremental shift needs no display query. A cache replacement always uses fresh
        // metrics and rechecks the camera threshold under the same lock as the region query.
        boolean hasSurface = cacheSurface != null && !cacheSurface.isEmpty()
                && cacheSourceWidth > 0 && cacheSourceHeight > 0;
        boolean checkViewport = hasSurface && (frameRequest != null || target == null
                || target != overlay || !target.matchesLaidOutViewport(cacheSourceWidth, cacheSourceHeight)
                || contentSpaceRegionCache.needsViewportQuery(cacheDocument, cacheSurface,
                        cacheCamera.scrollX, cacheCamera.scrollY, cacheSourceWidth, cacheSourceHeight,
                        cacheSourceWidth, cacheSourceHeight));
        Rect cacheViewport = checkViewport ? screenBounds() : null;
        List<Detection> reentryRegions = Collections.emptyList();
        boolean refreshedCacheWindow = false;
        if (cacheViewport != null) {
            synchronized (worldCacheLock) {
                if (isCurrentVisualDocument(cacheDocument, cacheSurface)
                        && contentSpaceRegionCache.needsViewportQuery(cacheDocument, cacheSurface,
                        cacheCamera.scrollX, cacheCamera.scrollY, cacheSourceWidth, cacheSourceHeight,
                        cacheViewport.width(), cacheViewport.height())) {
                    reentryRegions = contentSpaceRegionCache.queryNearAsScreenDetections(
                            cacheDocument, cacheSurface, SystemClock.uptimeMillis(),
                            cacheCamera.scrollX, cacheCamera.scrollY,
                            cacheSourceWidth, cacheSourceHeight,
                            cacheViewport.width(), cacheViewport.height());
                    refreshedCacheWindow = true;
                }
            }
        }
        List<Detection> cachedForFrame = reentryRegions;
        boolean publishCacheWindow = refreshedCacheWindow;
        Runnable moveOverlay = () -> {
            // A newer delta in this document does not supersede an earlier incremental shift.
            // A new document or overlay must never inherit an old frame's queued offset.
            boolean active = recognitionActive && target != null && target == overlay;
            if (frameRequest != null && !claimFrameShift(frameRequest, expectedMotionGeneration, active)) return;
            if (active) {
                OverlayController.MotionSource source = frameRequest == null
                        ? OverlayController.MotionSource.EVENT : OverlayController.MotionSource.FRAME;
                if (publishCacheWindow
                        && cameraState.pose().generation() == expectedMotionGeneration
                        && isCurrentVisualDocument(cacheDocument, cacheSurface)) {
                    // Shift and replace the cache together before the next draw.
                    // This cache query supersedes the last temporary addition and its expiry.
                    pendingLateQualityPresentation.clearDisplay();
                    target.offsetContentWithWorldCache(
                            dx, dy, allowPrediction, effectiveAt, remainingY, source, ContentSpaceRegionCache.forDisplay(cachedForFrame),
                            cacheSourceWidth, cacheSourceHeight,
                            cacheCamera.scrollX, cacheCamera.scrollY,
                            cacheViewport.width(), cacheViewport.height());
                    contentSpaceRegionCache.markDisplayed(cachedForFrame);
                    if (CensorLabLog.motionTracing()) CensorLabLog.i(TAG, "WORLD_CACHE_REENTRY candidates=" + cachedForFrame.size()
                            + " generation=" + expectedMotionGeneration
                            + " camera=" + cacheCamera.scrollX + ',' + cacheCamera.scrollY
                            + " documentEpoch=" + cacheDocument);
                } else {
                    target.offsetContent(dx, dy, allowPrediction, effectiveAt, remainingY, source);
                }
            }
        };
        if (frameRequest != null && Looper.myLooper() != main.getLooper()) return main.post(moveOverlay);
        moveOverlay.run();
        return true;
    }

    boolean claimFrameShift(CaptureCamera.Request request, long generation, boolean active) {
        synchronized (cameraState) {
            boolean current = active && request.matches(captureEpoch.token(),
                    visualDocumentEpoch.get(), activeApplicationWindowId.get());
            return cameraState.finishFrame(generation, current);
        }
    }

    private void resetTextConfirmationForMotion() {
        accessibilityCandidateScans.set(0);
        cancelPendingTextConfirmation();
    }

    private void cancelPendingTextConfirmation() {
        closeTextScan(pendingTextConfirmation.getAndSet(null));
    }

    private void closeTextScan(AccessibilityTextSmutDetector.ScanResult scan) {
        if (scan == null) return;
        try { scan.close(); }
        catch (RuntimeException | Error failure) { failTextCleanup(failure); }
    }

    private void failTextCleanup(Throwable failure) {
        textCleanupFailed = true;
        if (managedAttachment != null) managedAttachment.fail();
        Log.e(TAG, "Accessibility text resources could not retire", failure);
    }

    private void retireTextWorker() {
        synchronized (textSubmissionLock) {
            if (textWorker != null) textWorker.shutdown();
        }
        cancelPendingTextConfirmation();
    }

    private boolean textWorkerRetired() {
        return (textWorker == null || textWorker.isTerminated())
                && !textRefreshRunning.get() && pendingTextConfirmation.get() == null && !textCleanupFailed;
    }

    private boolean submitTextWork(Runnable action, long delayMillis) {
        synchronized (textSubmissionLock) {
            if (!running || textCleanupFailed || textWorker == null || textWorker.isShutdown()) return false;
            textWorker.schedule(action, delayMillis, TimeUnit.MILLISECONDS);
            return true;
        }
    }

    private boolean isCurrentTextRequest(long epoch, TextSmutConfig config) {
        return !textCleanupFailed && isCurrentCapture(epoch) && config == textSmutConfig;
    }

    private void invalidateAccessibilityTextSnapshot() {
        synchronized (nativeTextCacheLock) {
            // Even an empty cache can have a writer waiting for the screen check.
            nativeTextCacheRevision++;
            if (cachedAccessibilityText.detections.isEmpty() || accessibilityTextInvalidatedAtUptime != 0L) return;
            accessibilityTextInvalidatedAtUptime = SystemClock.uptimeMillis();
            main.removeCallbacks(staleAccessibilityTextExpiry);
            main.postDelayed(staleAccessibilityTextExpiry, ACCESSIBILITY_TEXT_STALE_TTL_MS + 1L);
        }
    }

    private void cacheAccessibilityText(TextDetectionSnapshot snapshot) {
        long revision;
        synchronized (nativeTextCacheLock) { revision = nativeTextCacheRevision; }
        // Keyguard and power checks can block. Neither scroll delivery nor a cache
        // reset may wait for them, and a late writer must not cancel a newer expiry.
        if (snapshot != TextDetectionSnapshot.EMPTY && !isCurrentTextRequest(snapshot.epoch, snapshot.config)) return;
        synchronized (nativeTextCacheLock) {
            if (snapshot != TextDetectionSnapshot.EMPTY
                    && (revision != nativeTextCacheRevision || !matchesNativeTextScope(snapshot))) return;
            nativeTextCacheRevision++;
            cachedAccessibilityText = snapshot;
            accessibilityTextInvalidatedAtUptime = 0L;
            main.removeCallbacks(staleAccessibilityTextExpiry);
        }
    }

    private boolean matchesNativeTextScope(TextDetectionSnapshot snapshot) {
        return snapshot.config != null && snapshot.config == textSmutConfig
                && snapshot.epoch == captureEpoch.token() && snapshot.sceneGeneration == textSceneGeneration.get();
    }

    /** Capture geometry and its consumed camera together; pending motion is not applied here. */
    private List<TrackedObject> identityTracksForSource(
            int width, int height, long sourceCameraX, long sourceCameraY, Rect viewport) {
        ObjectTracker currentTracker = tracker;
        if (currentTracker == null) return Collections.emptyList();
        synchronized (currentTracker) {
            CaptureCamera.Pose tracked = trackerPose;
            return TrackerPhaseProjection.forSource(currentTracker.activeTracks(),
                    tracked.x(), tracked.y(), sourceCameraX, sourceCameraY,
                    width, height, viewport.width(), viewport.height());
        }
    }

    private ScrollPosition consumeTrackerMotion(int width, int height, Rect viewport) {
        return consumeTrackerMotion(width, height, viewport, cameraState.pose());
    }

    private ScrollPosition consumeTrackerMotion(int width, int height, Rect viewport, CaptureCamera.Pose to) {
        CaptureCamera.Pose from = trackerPose;
        long scrollX = to.x(), scrollY = to.y();
        InferenceScrollReprojector.ScreenMotion shift = InferenceScrollReprojector.frameMotion(
                from.x(), from.y(), scrollX, scrollY, width, height, viewport.width(), viewport.height());
        int dx = shift.dx, dy = shift.dy;
        if (tracker != null) {
            synchronized (tracker) {
                tracker.offsetActiveTracks(dx, dy, width, height);
                trackerPose = to;
            }
        } else {
            trackerPose = to;
        }
        return new ScrollPosition(scrollX, scrollY);
    }

    private ScrollPosition currentScrollPosition() {
        CaptureCamera.Pose pose = cameraState.pose();
        return new ScrollPosition(pose.x(), pose.y());
    }

    private void discardPendingInference() {
        fastFrames.discardPending();
    }

    private void discardPendingQualityInference() {
        // With a CPU-fast + NNAPI-quality split, motion turns the result into world-space backfill;
        // it does not cancel useful work. Serialized fallback devices still yield to fast.
        if (!concurrentQualityAllowed(SystemClock.uptimeMillis())) {
            preemptQualityInference("quality-invalidated");
        }
    }

    private void clearDetailInputs() {
        DetectionEngine detail = detector;
        if (detail != null) detail.invalidateModelInputs();
    }

    private void clearQualityBackfill() {
        clearDetailInputs();
        qualityWake.cancel();
        qualityBackfillRunner.clear();
        qualityBackfillRunner.resetPolicyState();
        qualityTiles.reset();
        qualitySchedule.cancelReservation();
        wakeCaptureAt(SystemClock.uptimeMillis());
        clearLateQualityPresentation("structural-clear", false);
        preemptQualityInference("quality-cleared");
    }

    /** Coalesces movement into the earliest screenshot Android's platform gate will accept. */
    private void queueSettledCapture() {
        ScheduledExecutorService captureWorker = worker;
        if (!running || !recognitionActive || captureWorker == null
                || captureWorker.isShutdown()) return;
        // A settled request shares admission with regular capture; it cannot shift a poll phase.
        long now = SystemClock.uptimeMillis();
        wakeCaptureAt(now + settledCaptureDelayMs(now, lastMotionUptime,
                Math.max(0L, screenshotScheduler.lastDispatchMillis())));
    }

    static long settledCaptureDelayMs(
            long nowUptime, long lastMotionUptime, long lastRequestUptime) {
        long motionWait = MOTION_SETTLE_MS - (nowUptime - lastMotionUptime);
        long platformWait = AccessibilityCaptureScheduler.PLATFORM_INTERVAL_MS
                - (nowUptime - lastRequestUptime);
        return Math.max(0L, Math.max(motionWait, platformWait));
    }

    private Rect screenBounds() {
        WindowManager manager = host.getSystemService(WindowManager.class);
        if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Rect bounds = manager.getMaximumWindowMetrics().getBounds();
            if (!bounds.isEmpty()) return new Rect(0, 0, bounds.width(), bounds.height());
        }
        android.util.DisplayMetrics metrics = host.getResources().getDisplayMetrics();
        return new Rect(0, 0, Math.max(1, metrics.widthPixels), Math.max(1, metrics.heightPixels));
    }

    private AccessibilityCaptureScheduler.Cancellation scheduleCaptureTask(
            Runnable task, long delayMillis) {
        ScheduledExecutorService captureWorker = worker;
        if (captureWorker == null || captureWorker.isShutdown()) {
            throw new RejectedExecutionException("Accessibility capture worker stopped");
        }
        ScheduledFuture<?> scheduled = captureWorker.schedule(task, delayMillis,
                TimeUnit.MILLISECONDS);
        return () -> scheduled.cancel(false);
    }

    private void wakeCaptureAt(long deadline) {
        if (!running || !recognitionActive) return;
        try {
            screenshotScheduler.wakeAt(deadline);
        } catch (RejectedExecutionException stopped) {
            Log.i(TAG, "CAPTURE_SCHEDULE_SKIP reason=worker-stopped");
        }
    }

    private void finishScreenshotRequest(long requestId) {
        finishScreenshotRequest(requestId, SystemClock.uptimeMillis());
    }

    private void finishScreenshotRequest(long requestId, long notBeforeMillis) {
        try {
            if (screenshotScheduler.finish(requestId, notBeforeMillis)) {
                traceCaptureAdmission("complete", requestId, "released");
            }
        } catch (RejectedExecutionException stopped) {
            Log.i(TAG, "CAPTURE_SCHEDULE_SKIP reason=worker-stopped");
        }
    }

    private void traceCaptureAdmission(String action, long requestId, String reason) {
        long observedUptime = "dispatch".equals(action)
                ? screenshotScheduler.lastDispatchMillis() : SystemClock.uptimeMillis();
        CensorLabLog.i(TAG, "CAPTURE_ADMISSION v=1 action=" + action
                + " requestId=" + requestId + " uptimeMs=" + observedUptime
                + " eligibleMs=" + screenshotScheduler.nextEligibleMillis()
                + " inFlight=" + screenshotScheduler.inFlight() + " reason=" + reason);
    }

    private void resumeTextAfterLookup() {
        if (running && recognitionActive && !textCleanupFailed && textDemand.pending()) {
            main.post(settledTextRefresh);
        }
    }

    private void requestTextRefresh() {
        TextSmutConfig config = textSmutConfig;
        if (!running || !recognitionActive || textCleanupFailed || textWorker == null || config == null
                || !config.isEnabled() || !textDemand.pending()) return;
        // The last applied generation can still look settled while newer events
        // are waiting for provider identity. Keep demand until their final release.
        if (scrollLookup != null && scrollLookup.deferUntilIdle(this::resumeTextAfterLookup)) return;
        long nowUptime = SystemClock.uptimeMillis();
        long wait = Math.max(textDemand.delay(nowUptime), textScanStartDelayMs(
                nowUptime, lastMotionUptime,
                System.currentTimeMillis(), lastTextRefreshMillis));
        if (wait > 0L) {
            main.removeCallbacks(settledTextRefresh);
            main.postDelayed(settledTextRefresh, wait);
            return;
        }
        if (!textRefreshRunning.compareAndSet(false, true)) return;
        cancelPendingTextConfirmation();
        long epoch = captureEpoch.token();
        Runnable work = () -> {
            // Reserve the lane at submission, but claim demand only when the worker
            // can read. Requests during the queue wait share this scan. Requests
            // after the claim remain pending even if the screen check blocks.
            long admitted = SystemClock.uptimeMillis();
            NativeTextDemand.Scan demand = textDemand.take(admitted);
            if (demand == null) {
                finishTextRefresh();
                return;
            }
            if (!isCurrentTextRequest(epoch, config)) {
                if (epoch != captureEpoch.token() || config != textSmutConfig) textDemand.request();
                finishTextRefresh();
                return;
            }
            long scanStartedUptime = SystemClock.uptimeMillis();
            if (textRefreshDelayAfterMotion(scanStartedUptime, lastMotionUptime) > 0L) {
                textDemand.request();
                finishTextRefresh();
                return;
            }
            int captureWidthAtRequest = latestCaptureWidth;
            int captureHeightAtRequest = latestCaptureHeight;
            long scanLookup = scrollLookupSequence.get();
            long scanMotionGeneration = cameraState.pose().generation();
            long scanSceneGeneration = textSceneGeneration.get();
            long scanContentGeneration = textContentGeneration.get();
            int contentEventsAtStart = textContentEvents.getAndSet(0);
            int contentTypesAtStart = textContentChangeTypes.getAndSet(0);
            long contentChangedAtStart = textDemand.lastContentChange();
            ScrollPosition scanScroll = currentScrollPosition();
            AccessibilityNodeInfo root = null;
            AccessibilityTextSmutDetector.ScanResult scan = null;
            try {
                java.util.function.BooleanSupplier interrupted = () ->
                        scrollLookupSequence.get() != scanLookup
                                || cameraState.pose().generation() != scanMotionGeneration
                                || textSceneGeneration.get() != scanSceneGeneration
                                || captureEpoch.token() != epoch || config != textSmutConfig
                                || !running || !recognitionActive || textCleanupFailed;
                if (hasPendingScrollLookup() || interrupted.getAsBoolean()) {
                    textDemand.request();
                    return;
                }
                if (!isCurrentTextRequest(epoch, config)) return;
                root = accessibilityTextRoot();
                long rootReadyUptime = SystemClock.uptimeMillis();
                if (!isCurrentTextRequest(epoch, config)) return;
                if (root == null) {
                    textDemand.missingRoot(demand, rootReadyUptime + MIN_TEXT_REFRESH_MS);
                    return;
                }
                Rect screen = screenBounds();
                TextDetectionCoordinateMapper.CaptureBasis basis = TextDetectionCoordinateMapper.captureOrScreen(
                        captureWidthAtRequest, captureHeightAtRequest, screen.width(), screen.height());
                int captureWidth = basis.width(), captureHeight = basis.height();
                scan = accessibilityText.detectWithMetrics(
                        root, config, screen.width(), screen.height(),
                        usesSemanticTextModel(detectorConfig),
                        usesScreenshotOcr(detectorConfig),
                        () -> interrupted.getAsBoolean() || !isCurrentTextRequest(epoch, config),
                        interrupted);
                long detectionCompleteUptime = SystemClock.uptimeMillis();
                List<Detection> mapped = TextDetectionCoordinateMapper.screenToCapture(
                        scan.getDetections(), screen.width(), screen.height(),
                        captureWidth, captureHeight);
                long mappedUptime = SystemClock.uptimeMillis();
                if (!isCurrentTextRequest(epoch, config)) return;
                long currentMotionGeneration = cameraState.pose().generation();
                long currentContentGeneration = textContentGeneration.get();
                ScrollPosition currentScroll = currentScrollPosition();
                if (scan.isCancelled() || interrupted.getAsBoolean() || !shouldPublishTextScan(
                        scanMotionGeneration, currentMotionGeneration,
                        scanScroll.scrollX, scanScroll.scrollY,
                        currentScroll.scrollX, currentScroll.scrollY)
                        || textSceneGeneration.get() != scanSceneGeneration) {
                    textDemand.request();
                    CensorLabLog.i(TAG, "TEXT_SCAN discarded=stale candidates=" + mapped.size()
                            + " durationMs=" + (mappedUptime - scanStartedUptime)
                            + " rootMs=" + (rootReadyUptime - scanStartedUptime)
                            + " detectMs=" + (detectionCompleteUptime - rootReadyUptime)
                            + " mapMs=" + (mappedUptime - detectionCompleteUptime)
                            + " visited=" + scan.getVisitedNodes()
                            + " textNodes=" + scan.getTextNodes()
                            + " classified=" + scan.getClassifiedNodes()
                            + " cancelled=" + scan.isCancelled()
                            + " generation=" + scanMotionGeneration + "->"
                            + currentMotionGeneration
                            + " sceneGeneration=" + scanSceneGeneration + "->"
                            + textSceneGeneration.get()
                            + " contentEvents=" + contentEventsAtStart
                            + " contentTypes=" + contentTypesAtStart);
                    return;
                }
                long contentQuietMs = Math.max(0L,
                        mappedUptime - textDemand.lastContentChange());
                boolean contentChangedDuringScan =
                        currentContentGeneration != scanContentGeneration;
                if (contentChangedDuringScan
                        && contentQuietMs < NativeTextDemand.CONTENT_QUIET_MS
                        && textContentStaleRetries.getAndIncrement() < 1) {
                    textDemand.request();
                    CensorLabLog.i(TAG, "TEXT_SCAN discarded=content-active candidates=" + mapped.size()
                            + " durationMs=" + (mappedUptime - scanStartedUptime)
                            + " contentGeneration=" + scanContentGeneration + "->"
                            + currentContentGeneration
                            + " contentQuietMs=" + contentQuietMs);
                    return;
                }
                textContentStaleRetries.set(0);
                boolean bestEffortContentSnapshot = contentChangedDuringScan;
                boolean bridgeConfirmedMiss = shouldBridgeTextMisses(
                        scanStartedUptime, lastMotionUptime,
                        Math.max(contentChangedAtStart, textDemand.lastContentChange()))
                        && !bestEffortContentSnapshot;
                TextDetectionStabilizer.UpdateResult scene;
                int candidateScan;
                synchronized (accessibilityTextStabilizer) {
                    if (!isCurrentTextRequest(epoch, config)
                            || cameraState.pose().generation() != scanMotionGeneration
                            || textSceneGeneration.get() != scanSceneGeneration) return;
                    if (textDemand.scrollInterrupted(scanLookup, scrollLookupSequence.get())) return;
                    scene = accessibilityTextStabilizer.updateWithMetrics(mapped, bridgeConfirmedMiss,
                            new TextDetectionStabilizer.ScanScope(epoch, scanSceneGeneration,
                                    scanContentGeneration, scanMotionGeneration));
                    candidateScan = accessibilityCandidateScans.incrementAndGet();
                    accessibilityTextCandidatesPresent = !mapped.isEmpty();
                    if (accessibilityTextCandidatesPresent) clearCachedOcr();
                }
                DiagnosticsRepository.recordAccessibilityText(
                        DIAGNOSTICS_MODE, mapped.size(),
                        scene.getStableDetections().size());
                CensorLabLog.i(TAG, "TEXT_SCAN accepted candidates=" + mapped.size()
                        + " stable=" + scene.getStableDetections().size()
                        + " pending=" + scene.getPendingCandidates()
                        + " present=" + scene.getConfirmedPresent()
                        + " bridged=" + scene.getBridgedConfirmed()
                        + " bridgeMiss=" + bridgeConfirmedMiss
                        + " durationMs=" + (mappedUptime - scanStartedUptime)
                        + " rootMs=" + (rootReadyUptime - scanStartedUptime)
                        + " detectMs=" + (detectionCompleteUptime - rootReadyUptime)
                        + " mapMs=" + (mappedUptime - detectionCompleteUptime)
                        + " visited=" + scan.getVisitedNodes()
                        + " textNodes=" + scan.getTextNodes()
                        + " classified=" + scan.getClassifiedNodes()
                        + " probes=" + scan.getConfirmationProbeCount()
                        + " contentGeneration=" + scanContentGeneration + "->"
                        + currentContentGeneration
                        + " contentQuietMs=" + contentQuietMs
                        + " bestEffort=" + bestEffortContentSnapshot
                        + " contentEvents=" + contentEventsAtStart
                        + " contentTypes=" + contentTypesAtStart);
                lastTextRefreshMillis = System.currentTimeMillis();
                boolean targetedConfirmation = scene.getPendingCandidates() > 0
                        && scan.getConfirmationProbeCount() > 0
                        && !bestEffortContentSnapshot;
                if (targetedConfirmation) {
                    scheduleTextCandidateConfirmation(scan, config, epoch, scanLookup,
                            screen.width(), screen.height(), captureWidth, captureHeight,
                            scanMotionGeneration, scanSceneGeneration,
                            scanContentGeneration, scanScroll);
                    scan = null;
                } else if (scene.getPendingCandidates() == 0) {
                    cacheAccessibilityText(new TextDetectionSnapshot(
                            scene.getStableDetections(), captureWidth, captureHeight,
                            scanScroll.scrollX, scanScroll.scrollY, SystemClock.uptimeMillis(),
                            epoch, scanSceneGeneration, config));
                    publishTextLane(epoch, "accessibility",
                            scanMotionGeneration, scanSceneGeneration,
                            currentContentGeneration);
                }
                if (isCurrentTextRequest(epoch, config) && !targetedConfirmation && scene.getPendingCandidates() > 0
                        && (candidateScan < 2 || bestEffortContentSnapshot)) {
                    textDemand.request();
                    main.postDelayed(settledTextRefresh, MIN_TEXT_REFRESH_MS);
                }
            } catch (AccessibilityTextSmutDetector.NodeCleanupFailure | Error failure) {
                failTextCleanup(failure);
            } finally {
                try { if (root != null) root.recycle(); }
                catch (RuntimeException | Error failure) { failTextCleanup(failure); }
                closeTextScan(scan);
                finishTextRefresh();
            }
        };
        try {
            if (!submitTextWork(work, 0L)) qualityWake.textFinished();
        } catch (RuntimeException | Error uncertain) {
            // A throwing dispatcher may already have accepted the exact task.
            failTextCleanup(uncertain);
            textRefreshRunning.set(false);
        }
    }

    private void finishTextRefresh() {
        if (textCleanupFailed) textRefreshRunning.set(false);
        else qualityWake.textFinished();
        // A stale worker cannot publish, but it may have occupied the lane when
        // the next scope requested a scan. The callback reads fresh authority.
        if (!running || !recognitionActive || textCleanupFailed || !textDemand.pending()) return;
        long now = SystemClock.uptimeMillis();
        long delay = Math.max(textDemand.delay(now), textRefreshDelayAfterMotion(now, lastMotionUptime));
        main.removeCallbacks(settledTextRefresh);
        main.postDelayed(settledTextRefresh, delay);
    }

    private void scheduleTextCandidateConfirmation(
            AccessibilityTextSmutDetector.ScanResult scan,
            TextSmutConfig config,
            long epoch,
            long scanLookup,
            int screenWidth,
            int screenHeight,
            int captureWidth,
            int captureHeight,
            long scanMotionGeneration,
            long scanSceneGeneration,
            long scanContentGeneration,
            ScrollPosition scanScroll) {
        if (!isCurrentTextRequest(epoch, config) || textSceneGeneration.get() != scanSceneGeneration) {
            closeTextScan(scan);
            return;
        }
        AccessibilityTextSmutDetector.ScanResult replaced =
                pendingTextConfirmation.getAndSet(scan);
        if (replaced != scan) closeTextScan(replaced);
        try {
            boolean queued = submitTextWork(() -> {
                if (!pendingTextConfirmation.compareAndSet(scan, null)) return;
                if (!isCurrentTextRequest(epoch, config)) {
                    closeTextScan(scan);
                    return;
                }
                if (!textRefreshRunning.compareAndSet(false, true)) {
                    closeTextScan(scan);
                    if (isCurrentTextRequest(epoch, config)) {
                        textDemand.request();
                        main.post(settledTextRefresh);
                    }
                    return;
                }
                long startedUptime = SystemClock.uptimeMillis();
                try {
                    if (hasPendingScrollLookup() || scrollLookupSequence.get() != scanLookup) {
                        textDemand.request();
                        return;
                    }
                    ScrollPosition currentScroll = currentScrollPosition();
                    if (!isCurrentTextRequest(epoch, config)
                            || textSceneGeneration.get() != scanSceneGeneration
                            || textContentGeneration.get() != scanContentGeneration
                            || !shouldPublishTextScan(
                            scanMotionGeneration, cameraState.pose().generation(),
                            scanScroll.scrollX, scanScroll.scrollY,
                            currentScroll.scrollX, currentScroll.scrollY)) {
                        return;
                    }
                    java.util.function.BooleanSupplier cancelled = () ->
                            !isCurrentTextRequest(epoch, config)
                                    || textDemand.scrollInterrupted(scanLookup, scrollLookupSequence.get())
                                    || cameraState.pose().generation() != scanMotionGeneration
                                    || textContentGeneration.get() != scanContentGeneration
                                    || textSceneGeneration.get() != scanSceneGeneration;
                    if (textDemand.scrollInterrupted(scanLookup, scrollLookupSequence.get())) return;
                    AccessibilityTextSmutDetector.ConfirmResult confirmation =
                            accessibilityText.confirmCandidates(
                                    scan, config, screenWidth, screenHeight,
                                    usesSemanticTextModel(detectorConfig),
                                    usesScreenshotOcr(detectorConfig), cancelled);
                    if (confirmation.isCancelled() || cancelled.getAsBoolean()) return;
                    List<Detection> mapped = TextDetectionCoordinateMapper.screenToCapture(
                            confirmation.getDetections(), screenWidth, screenHeight,
                            captureWidth, captureHeight);
                    currentScroll = currentScrollPosition();
                    if (cancelled.getAsBoolean() || !shouldPublishTextScan(
                            scanMotionGeneration, cameraState.pose().generation(),
                            scanScroll.scrollX, scanScroll.scrollY,
                            currentScroll.scrollX, currentScroll.scrollY)) return;
                    TextDetectionStabilizer.UpdateResult scene;
                    synchronized (accessibilityTextStabilizer) {
                        if (cancelled.getAsBoolean()) return;
                        scene = accessibilityTextStabilizer.confirmSubset(mapped);
                    }
                    cacheAccessibilityText(new TextDetectionSnapshot(
                            scene.getStableDetections(), captureWidth, captureHeight,
                            scanScroll.scrollX, scanScroll.scrollY, SystemClock.uptimeMillis(),
                            epoch, scanSceneGeneration, config));
                    DiagnosticsRepository.recordAccessibilityText(
                            DIAGNOSTICS_MODE, confirmation.getConfirmedNodes(),
                            scene.getStableDetections().size());
                    Log.i(TAG, "TEXT_CONFIRM targeted confirmed="
                            + confirmation.getConfirmedNodes()
                            + " promoted=" + scene.getNewlyConfirmedCandidates()
                            + " stable=" + scene.getStableDetections().size()
                            + " pending=" + scene.getPendingCandidates()
                            + " attempted=" + confirmation.getAttemptedNodes()
                            + " refreshed=" + confirmation.getRefreshedNodes()
                            + " durationMs="
                            + (SystemClock.uptimeMillis() - startedUptime));
                    publishTextLane(epoch, "accessibility-targeted",
                            scanMotionGeneration, scanSceneGeneration,
                            scanContentGeneration);
                    lastTextRefreshMillis = System.currentTimeMillis();
                    if (scene.getPendingCandidates() > 0
                            && accessibilityCandidateScans.get() < 2) {
                        textDemand.request();
                    }
                } catch (AccessibilityTextSmutDetector.NodeCleanupFailure | Error failure) {
                    failTextCleanup(failure);
                } finally {
                    closeTextScan(scan);
                    finishTextRefresh();
                }
            }, TEXT_CANDIDATE_CONFIRM_MS);
            if (!queued && pendingTextConfirmation.compareAndSet(scan, null)) closeTextScan(scan);
        } catch (RuntimeException | Error uncertain) {
            failTextCleanup(uncertain);
            if (pendingTextConfirmation.compareAndSet(scan, null)) closeTextScan(scan);
        }
    }

    static boolean shouldPublishTextScan(
            long sampledMotionGeneration,
            long currentMotionGeneration,
            long sampledScrollX,
            long sampledScrollY,
            long currentScrollX,
            long currentScrollY) {
        return sampledMotionGeneration == currentMotionGeneration
                && sampledScrollX == currentScrollX
                && sampledScrollY == currentScrollY;
    }

    static boolean shouldBridgeTextMisses(
            long scanStartedUptime,
            long lastMotionUptime,
            long lastContentChangeUptime) {
        boolean motionSettled = lastMotionUptime <= 0L
                || scanStartedUptime - lastMotionUptime >= POST_SCROLL_TEXT_RECONCILE_MS;
        boolean contentSettled = lastContentChangeUptime <= 0L
                || scanStartedUptime - lastContentChangeUptime >= POST_SCROLL_TEXT_RECONCILE_MS;
        return motionSettled && contentSettled;
    }

    private AccessibilityNodeInfo accessibilityTextRoot() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return host.getRootInActiveWindow(
                    AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_BREADTH_FIRST);
        }
        return host.getRootInActiveWindow();
    }

    static long textRefreshDelayAfterMotion(long nowUptime, long lastMotionUptime) {
        if (lastMotionUptime <= 0L) return 0L;
        return Math.max(0L,
                SETTLED_SCROLL_REFRESH_MS - (nowUptime - lastMotionUptime));
    }

    static long textScanStartDelayMs(
            long nowUptime,
            long lastMotionUptime,
            long nowMillis,
            long lastRefreshMillis) {
        long motionDelay = textRefreshDelayAfterMotion(nowUptime, lastMotionUptime);
        long cadenceDelay = Math.max(0L,
                MIN_TEXT_REFRESH_MS - (nowMillis - lastRefreshMillis));
        return Math.max(motionDelay, cadenceDelay);
    }

    static boolean isAccessibilityTextSnapshotFresh(
            long nowUptime,
            long capturedAtUptime,
            long invalidatedAtUptime) {
        if (capturedAtUptime <= 0L || nowUptime < capturedAtUptime) return false;
        if (invalidatedAtUptime < capturedAtUptime) return true;
        return nowUptime >= invalidatedAtUptime
                && nowUptime - invalidatedAtUptime <= ACCESSIBILITY_TEXT_STALE_TTL_MS;
    }

    private List<Detection> cachedTextForFrame(
            int width, int height, long requestedScrollX, long requestedScrollY) {
        var sources = currentTextSources();
        if (sources.isEmpty()) return Collections.emptyList();
        Rect viewport = screenBounds();
        return sources.at(width, height, viewport.width(), viewport.height(), requestedScrollX, requestedScrollY);
    }

    private InferenceScrollReprojector.TextSources currentTextSources() {
        TextDetectionSnapshot observed = cachedAccessibilityText;
        boolean eligible = observed.config != null && isCurrentTextRequest(observed.epoch, observed.config);
        return cachedTextSources(observed, eligible);
    }

    private InferenceScrollReprojector.TextSources cachedTextSources(TextDetectionSnapshot observed, boolean eligible) {
        long nowUptime = SystemClock.uptimeMillis();
        TextDetectionSnapshot nativeText;
        synchronized (nativeTextCacheLock) {
            nativeText = cachedAccessibilityText;
            if (!eligible || observed.epoch != nativeText.epoch || observed.config != nativeText.config
                    || observed.sceneGeneration != nativeText.sceneGeneration
                    || !matchesNativeTextScope(nativeText) || !isAccessibilityTextSnapshotFresh(
                            nowUptime, nativeText.capturedAtUptimeMillis, accessibilityTextInvalidatedAtUptime)) {
                nativeText = TextDetectionSnapshot.EMPTY;
            }
        }
        TextDetectionSnapshot ocr = cachedOcrText;
        return new InferenceScrollReprojector.TextSources(
                nativeText.source(),
                ocr.sceneGeneration == textSceneGeneration.get() && ocr.epoch == captureEpoch.token()
                        && ocr.config == textSmutConfig && isOcrSnapshotFresh(nowUptime, ocr.capturedAtUptimeMillis)
                        ? ocr.source() : null);
    }

    static boolean isQualityCacheGenerationCurrent(
            long cacheMotionGeneration,
            long currentMotionGeneration) {
        return cacheMotionGeneration == currentMotionGeneration;
    }

    private static int visibleRenderTrackCount(
            List<TrackedObject> tracks,
            int width,
            int height) {
        if (tracks == null || tracks.isEmpty()) return 0;
        int safeWidth = Math.max(1, width);
        int safeHeight = Math.max(1, height);
        int visible = 0;
        for (TrackedObject track : tracks) {
            if (track == null || track.getRawBox() == null) continue;
            BBox box = track.getRawBox();
            if (box.getRight() > 0 && box.getBottom() > 0
                    && box.getX() < safeWidth && box.getY() < safeHeight) {
                visible++;
            }
        }
        return visible;
    }

    private static List<Detection> markQualityCoverage(List<Detection> detections) {
        if (detections == null || detections.isEmpty()) return Collections.emptyList();
        List<Detection> marked = new ArrayList<>(detections.size());
        for (Detection detection : detections) {
            if (detection == null) continue;
            marked.add(detection.withObservation(
                    Detection.ObservationSource.QUALITY_VISUAL,
                    detection.getGeometryQuality(),
                    detection.getAnchorKey()));
        }
        return Collections.unmodifiableList(marked);
    }

    private void publishTextLane(long epoch, String source) {
        publishTextLane(epoch, source, -1L, -1L, -1L);
    }

    private void publishTextLane(
            long epoch,
            String source,
            long expectedMotionGeneration,
            long expectedSceneGeneration) {
        publishTextLane(epoch, source, expectedMotionGeneration, expectedSceneGeneration, -1L);
    }

    private void publishTextLane(
            long epoch,
            String source,
            long expectedMotionGeneration,
            long expectedSceneGeneration,
            long expectedContentGeneration) {
        long sourceTapScope = tapTracker.scope();
        main.post(() -> {
            if (!isCurrentCapture(epoch) || overlay == null) return;
            if ((expectedMotionGeneration >= 0L
                    && cameraState.pose().generation() != expectedMotionGeneration)
                    || (expectedSceneGeneration >= 0L
                    && textSceneGeneration.get() != expectedSceneGeneration)
                    || (expectedContentGeneration >= 0L
                    && textContentGeneration.get() != expectedContentGeneration)) {
                CensorLabLog.i(TAG, "TEXT_PUBLISH skipped=stale source=" + source);
                return;
            }
            int width = latestCaptureWidth;
            int height = latestCaptureHeight;
            Rect viewport = null;
            if (!TextDetectionCoordinateMapper.hasCaptureBasis(width, height)) {
                viewport = screenBounds();
                width = viewport.width();
                height = viewport.height();
            }
            ScrollPosition current = currentScrollPosition();
            List<Detection> detections = cachedTextForFrame(
                    width, height, current.scrollX, current.scrollY);
            String fingerprint = width + "x" + height + '@'
                    + current.scrollX + ',' + current.scrollY + '|'
                    + textLayerFingerprint(detections, width, height);
            if (fingerprint.equals(lastPublishedTextFingerprint)) {
                skippedUnchangedTextPublishes++;
                return;
            }
            lastPublishedTextFingerprint = fingerprint;
            if (viewport == null) viewport = screenBounds();
            overlay.setTapSource(CensorLabCensorSession.isActive(), sourceTapScope);
            overlay.updateWorldText(detections, width, height,
                    current.scrollX, current.scrollY,
                    viewport.width(), viewport.height());
            long now = SystemClock.uptimeMillis();
            CensorLabLog.i(TAG, "TEXT_PUBLISH source=" + source + " regions=" + detections.size()
                    + " unchangedSkipped=" + skippedUnchangedTextPublishes
                    + " afterMotionMs=" + (lastMotionUptime <= 0L
                            ? 0L : now - lastMotionUptime));
            skippedUnchangedTextPublishes = 0L;
        });
    }

    static String textLayerFingerprint(List<Detection> detections, int width, int height) {
        if (detections == null || detections.isEmpty()) return "empty";
        List<String> parts = new ArrayList<>(detections.size());
        for (Detection detection : detections) {
            if (detection == null) continue;
            // Two identical visible strips can reveal different lines when the camera reverses.
            BBox box = detection.worldLayerExtent(width, height);
            String anchor = detection.getAnchorKey();
            parts.add(detection.getClassName() + '@' + (anchor == null ? "" : anchor)
                    + ':' + box.getX() + ',' + box.getY() + ',' + box.getWidth() + ',' + box.getHeight());
        }
        Collections.sort(parts);
        return String.join(";", parts);
    }

    private synchronized VisualGeometryDelta recordVisualGeometry(
            List<TrackedObject> tracks) {
        int matched = 0;
        int changed = 0;
        int maxCenterDeltaPx = 0;
        int maxSizeDeltaPx = 0;
        Map<Integer, BBox> current = new HashMap<>();
        if (tracks != null) {
            for (TrackedObject track : tracks) {
                if (track == null) continue;
                BBox box = track.getBox();
                current.put(track.getId(), box);
                BBox previous = lastPublishedVisualBoxes.get(track.getId());
                if (previous == null) continue;
                matched++;
                int centerDelta = Math.max(
                        Math.abs(box.getCenterX() - previous.getCenterX()),
                        Math.abs(box.getCenterY() - previous.getCenterY()));
                int sizeDelta = Math.max(
                        Math.abs(box.getWidth() - previous.getWidth()),
                        Math.abs(box.getHeight() - previous.getHeight()));
                maxCenterDeltaPx = Math.max(maxCenterDeltaPx, centerDelta);
                maxSizeDeltaPx = Math.max(maxSizeDeltaPx, sizeDelta);
                if (centerDelta > 1 || sizeDelta > 1) changed++;
            }
        }
        lastPublishedVisualBoxes.clear();
        lastPublishedVisualBoxes.putAll(current);
        return new VisualGeometryDelta(
                matched, changed, maxCenterDeltaPx, maxSizeDeltaPx);
    }

    private synchronized void clearVisualGeometryHistory() {
        lastPublishedVisualBoxes.clear();
    }

    private synchronized void offsetVisualGeometryHistory(int dx, int dy) {
        if (dx == 0 && dy == 0 || lastPublishedVisualBoxes.isEmpty()) return;
        for (Map.Entry<Integer, BBox> entry : lastPublishedVisualBoxes.entrySet()) {
            BBox box = entry.getValue();
            entry.setValue(new BBox(
                    box.getX() + dx,
                    box.getY() + dy,
                    box.getWidth(),
                    box.getHeight()));
        }
    }

    private void maybeRequestOcr(
            Bitmap source, InferenceBitmapPreparer.SharedSrgbReadback shared, long requestUptime,
            long epoch, long requestedTextScene, long scrollX, long scrollY, long requestedMotionGeneration,
            DetectorConfig config, CaptureViewport projection, boolean textOnlySourcePublished) {
        TextSmutConfig currentTextConfig = textSmutConfig;
        OcrTextSmutDetector selected = screenshotText;
        ScheduledExecutorService callbackExecutor = ocrWorker;
        long now = SystemClock.uptimeMillis();
        if (requestedTextScene != textSceneGeneration.get()
                || !NativeImageSizeOcrReadiness.allowOcr(usesScreenshotOcr(config),
                    currentTextConfig != null && currentTextConfig.isEnabled(),
                    hasPublishedScene(), textOnlySourcePublished, accessibilityTextCandidatesPresent)
                || selected == null
                || callbackExecutor == null || callbackExecutor.isShutdown()
                || ocrDelayMs(now, lastOcrCompletionUptime, lastMotionUptime,
                        ocrConfirmationRequested.get()) > 0L
                || !ocrRunning.compareAndSet(false, true)) return;
        OwnedCaptureLifetime.Ticket request = screenshotOcrRequests.begin();
        if (request == null) {
            ocrRunning.set(false);
            return;
        }
        InferenceBitmapPreparer.Prepared prepared;
        Bitmap ocrBitmap;
        try {
            // Resize from the original screenshot. The worker must never borrow the callback's
            // backing, even if a no-op scale would return that same bitmap.
            int before = shared == null ? 0 : shared.reuses();
            prepared = InferenceBitmapPreparer.prepare(source, OCR_MAX_DIMENSION, false, shared);
            if (prepared != null) traceCaptureStage(requestUptime, shared != null && shared.reuses() > before
                    ? "ocr-reused" : "ocr-independent");
            // A no-scale software preparation may return the capture lane's borrowed bitmap.
            ocrBitmap = prepared == null ? null : prepared.bitmap == source
                    ? source.copy(Bitmap.Config.ARGB_8888, false) : prepared.bitmap;
        } catch (RuntimeException | Error preparationFailure) {
            ocrRunning.set(false);
            request.close();
            throw preparationFailure;
        }
        if (ocrBitmap == null) {
            ocrRunning.set(false);
            request.close();
            return;
        }
        activeOcrBitmap.set(ocrBitmap);
        OcrSource origin = new OcrSource(epoch, requestedTextScene, requestedMotionGeneration,
                currentTextConfig, scrollX, scrollY, prepared.sourceWidth, prepared.sourceHeight, projection);
        try {
            callbackExecutor.execute(() -> startOcrWhenVisualIdle(
                    ocrBitmap, origin, callbackExecutor, selected, request, now));
        } catch (RejectedExecutionException stopped) {
            finishOcr(ocrBitmap, request, SystemClock.uptimeMillis());
        }
    }

    record OcrSource(long epoch, long scene, long motion, TextSmutConfig config,
            long scrollX, long scrollY, int width, int height, CaptureViewport projection) {}

    private void startOcrWhenVisualIdle(
            Bitmap ocrBitmap, OcrSource origin,
            ScheduledExecutorService callbackExecutor,
            OcrTextSmutDetector selected,
            OwnedCaptureLifetime.Ticket request,
            long queuedAtUptime) {
        long now = SystemClock.uptimeMillis();
        if (!request.current() || selected != screenshotText
                || !isOcrRequestCurrent(origin)) {
            finishOcr(ocrBitmap, request, now);
            return;
        }
        if (fastFrames.busy()) {
            if (now - queuedAtUptime >= OCR_VISUAL_IDLE_TIMEOUT_MS) {
                finishOcr(ocrBitmap, request, now);
            } else {
                try {
                    callbackExecutor.schedule(() -> startOcrWhenVisualIdle(
                                    ocrBitmap, origin, callbackExecutor, selected, request, queuedAtUptime),
                            OCR_VISUAL_IDLE_RETRY_MS, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException stopped) {
                    finishOcr(ocrBitmap, request, SystemClock.uptimeMillis());
                }
            }
            return;
        }
        long startedAtUptime = now;
        try {
            selected.detect(ocrBitmap, origin.config,
                    origin.width, origin.height, callbackExecutor,
                    new OcrTextSmutDetector.Callback() {
                        @Override public void onRecognitionFinished() {
                            releaseOcrBitmap(ocrBitmap);
                        }

                        @Override public void onComplete(List<Detection> detections) {
                            long completedAt = SystemClock.uptimeMillis();
                            boolean stale = true;
                            int stableCount = 0;
                            try {
                                if (!request.current() || selected != screenshotText) return;
                                var scene = acceptOcr(origin, detections, completedAt);
                                if (scene == null) return;
                                stale = false;
                                stableCount = scene.getStableDetections().size();
                                publishTextLane(origin.epoch, "ocr", origin.motion, origin.scene);
                            } finally {
                                try {
                                    DiagnosticsRepository.recordOcr(DIAGNOSTICS_MODE,
                                            completedAt - startedAtUptime, stale, stableCount);
                                } finally {
                                    finishOcr(ocrBitmap, request, completedAt);
                                }
                            }
                        }

                        @Override public void onFailure(Exception error) {
                            long completedAt = SystemClock.uptimeMillis();
                            try { Log.w(TAG, "Ultra screenshot OCR failed", error); }
                            finally { finishOcr(ocrBitmap, request, completedAt); }
                        }
                    });
        } catch (RuntimeException error) {
            // A thrown SDK call or listener registration may still own this request.
            Log.w(TAG, "Ultra screenshot OCR submission or delivery failed", error);
        }
    }

    private boolean matchesOcrSource(OcrSource origin) {
        return captureEpoch.accepts(origin.epoch, running, recognitionActive)
                && origin.scene == textSceneGeneration.get()
                && sameOcrViewport(origin.motion, cameraState.pose().generation(),
                        accessibilityTextCandidatesPresent)
                && usesScreenshotOcr(detectorConfig)
                && origin.config == textSmutConfig;
    }

    private boolean isOcrRequestCurrent(OcrSource origin) {
        return matchesOcrSource(origin) && isCurrentCapture(origin.epoch) && matchesOcrSource(origin);
    }

    TextDetectionStabilizer.UpdateResult acceptOcr(OcrSource origin, List<Detection> detections, long completedAt) {
        if (!isOcrRequestCurrent(origin)) return null;
        synchronized (ocrTextStabilizer) {
            // A late completion owns only its own resources, never a newer scene's cache.
            if (!matchesOcrSource(origin)) return null;
            // Display expiry alone leaves pending and confirmed lines in the stabilizer.
            // Neither can corroborate a new observation after a gap or coordinate change.
            if (!origin.equals(ocrEvidenceSource)
                    || !isOcrSnapshotFresh(completedAt, cachedOcrText.capturedAtUptimeMillis)) {
                ocrTextStabilizer.clear();
            }
            var scene = ocrTextStabilizer.updateWithMetrics(origin.projection.map(detections), true);
            ocrEvidenceSource = origin;
            cachedOcrText = new TextDetectionSnapshot(scene.getStableDetections(), origin.width, origin.height,
                    origin.scrollX, origin.scrollY, completedAt, origin.epoch, origin.scene, origin.config);
            // An unchanged result extends the displayed bar even when publication
            // skips a duplicate. Expiry re-reads both sources if OCR stops responding.
            if (!cachedOcrText.detections.isEmpty()) {
                main.removeCallbacks(staleOcrTextExpiry);
                long elapsed = Math.max(0L, SystemClock.uptimeMillis() - completedAt);
                main.postDelayed(staleOcrTextExpiry, Math.max(0L, OCR_RESULT_TTL_MS + 1L - elapsed));
            }
            ocrConfirmationRequested.set(scene.needsConfirmation());
            return scene;
        }
    }

    private void finishOcr(Bitmap bitmap, OwnedCaptureLifetime.Ticket request, long completedAtUptime) {
        lastOcrCompletionUptime = completedAtUptime;
        releaseOcrBitmap(bitmap);
        ocrRunning.set(false);
        request.close();
    }

    static long ocrDelayMs(
            long nowUptime,
            long lastCompletionUptime,
            long lastMotionUptime,
            boolean confirmationRequested) {
        long interval = confirmationRequested
                ? OCR_CONFIRM_INTERVAL_MS : OCR_INTERVAL_MS;
        long cadenceWait = lastCompletionUptime <= 0L ? 0L
                : interval - (nowUptime - lastCompletionUptime);
        long motionWait = lastMotionUptime <= 0L ? 0L
                : OCR_MOTION_SETTLE_MS - (nowUptime - lastMotionUptime);
        return Math.max(0L, Math.max(cadenceWait, motionWait));
    }

    static boolean sameOcrViewport(
            long requestedMotionGeneration,
            long currentMotionGeneration,
            boolean accessibilityTextCandidatesPresent) {
        return requestedMotionGeneration == currentMotionGeneration
                && !accessibilityTextCandidatesPresent;
    }

    static boolean isOcrSnapshotFresh(long nowUptime, long capturedAtUptime) {
        return capturedAtUptime > 0L && nowUptime >= capturedAtUptime
                && nowUptime - capturedAtUptime <= OCR_RESULT_TTL_MS;
    }

    private void clearCachedOcr() {
        synchronized (ocrTextStabilizer) {
            cachedOcrText = TextDetectionSnapshot.EMPTY;
            ocrEvidenceSource = null;
            ocrTextStabilizer.clear();
            ocrConfirmationRequested.set(false);
        }
    }

    private void invalidateOcrForMotion() {
        clearCachedOcr();
        accessibilityTextCandidatesPresent = false;
        DiagnosticsRepository.recordAccessibilityText(DIAGNOSTICS_MODE, 0, 0);
    }

    private void releaseOcrBitmap(Bitmap bitmap) {
        if (bitmap != null && activeOcrBitmap.compareAndSet(bitmap, null)
                && !bitmap.isRecycled()) bitmap.recycle();
    }

    private boolean captureScopeMatches(long requestedEpoch) {
        return !screenRetirementFailed && captureEpoch.accepts(requestedEpoch, running, recognitionActive);
    }

    private boolean captureSampleMatches(long requestedEpoch, long screenGeneration) {
        return screenGeneration >= 0 && censorScreen.acceptsSample(screenGeneration)
                && captureScopeMatches(requestedEpoch);
    }

    private boolean isCurrentCapture(long requestedEpoch) {
        // Screen sampling can block in another process. A stale request needs no system read,
        // and a successful sample cannot authorize a session retired while it was blocked.
        return sampleCaptureScreen(requestedEpoch) >= 0L;
    }

    private long sampleCaptureScreen(long requestedEpoch) {
        if (!captureScopeMatches(requestedEpoch) || censorScreen == null) return -1L;
        long generation = censorScreen.generation();
        return censorScreen.isCurrent(generation) && captureScopeMatches(requestedEpoch) ? generation : -1L;
    }

    private void reloadSettings() {
        if (settings == null) return;
        if (managedModulesOnly) {
            reloadPopupSettings();
            if (subliminalOverlay != null) subliminalOverlay.updateSettings();
            reevaluateRecognition(); reevaluateSubliminals(); durationChanged(); return;
        }
        if (productQualificationRoute) {
            reloadProductSettings(null);
            return;
        }
        main.post(() -> {
            if (overlay != null) {
                CensorAppearance appearance = settings.loadAppearance();
                overlayNeedsSourceFrame = appearance.requiresSourceFrame();
                overlay.setAppearance(appearance);
                publishDiagnostics(diagnosticsOverlayText());
            }
        });
        DetectorConfig previousConfig = detectorConfig;
        DetectorConfig config = settings.loadDetectorConfig();
        detectorConfig = config;
        invalidateWorldCache("settings-reload");
        if (previousConfig != null && !previousConfig.getEnabledCategories().isEmpty()
                && config.getEnabledCategories().isEmpty()) {
            // Discard visual identities from the previous settings without resetting live text tracks.
            if (tracker != null) tracker.clearVisualTracks();
            discardPendingInference();
            clearQualityBackfill();
            clearVisualGeometryHistory();
        }
        main.post(() -> {
            if (overlay != null) {
                // Accessibility deltas already move every box at event cadence. Detector
                // velocity in this mode is geometry noise, not missing viewport motion.
                overlay.setMaxExtrapolationMs(0f);
            }
        });
        configureAccessibilityCadence(config);
        textSmutConfig = settings.loadTextSmutConfig();
        textSceneGeneration.incrementAndGet();
        accessibilityCandidateScans.set(0);
        cancelPendingTextConfirmation();
        warmTextModels(config);
        clearCachedOcr();
        textDemand.request();
        if (recognitionActive && fastDetector == null && previousConfig != null
                && previousConfig.getEnabledCategories().isEmpty() && !config.getEnabledCategories().isEmpty())
            schedulePipelineInitialization(true);
        refreshDetectorPowerPolicy(inferenceWorker, true, true);
        refreshDetectorPowerPolicy(qualityInferenceWorker, false, true);
        if (usesAtomicScenePipeline(config) && detector == null
                && hasPublishedScene()) {
            scheduleQualityDetectorInitialization(config);
        }
        if (tracker != null) tracker.setConfig(accessibilityTrackerConfig(config));
        reloadPopupSettings();
        main.post(() -> {
            if (subliminalOverlay != null) subliminalOverlay.updateSettings();
            reevaluateRecognition();
            reevaluateSubliminals();
            scheduleIdleRetirement();
            durationChanged();
        });
    }

    static boolean warmSemanticText(DetectorConfig config, TextSmutConfig text) {
        return usesSemanticTextModel(config) && text != null && text.isEnabled()
                && text.getEnabledCategories().contains(TextSmutConfig.CATEGORY_EXPLICIT);
    }

    static boolean warmScreenshotOcr(DetectorConfig config, TextSmutConfig text) {
        return usesScreenshotOcr(config) && text != null && text.isEnabled();
    }

    private void warmTextModels(DetectorConfig config) {
        TextSmutConfig text = textSmutConfig;
        if (censorScreen == null || !censorScreen.eligible()) return;
        long generation = censorScreen.generation();
        if (warmSemanticText(config, text) && smutTextClassifier != null) {
            try {
                submitTextWork(() -> {
                    if (running && !textCleanupFailed && text == textSmutConfig
                            && config == detectorConfig && censorScreen.isCurrent(generation)) {
                        smutTextClassifier.warmSemanticModel();
                    }
                }, 0L);
            } catch (RuntimeException | Error uncertain) { failTextCleanup(uncertain); }
        }
        ScheduledExecutorService currentOcrWorker = ocrWorker;
        OcrTextSmutDetector selected = screenshotText;
        if (currentOcrWorker != null && !currentOcrWorker.isShutdown()
                && warmScreenshotOcr(config, text) && selected != null) {
            currentOcrWorker.execute(() -> {
                if (running && selected == screenshotText && text == textSmutConfig
                        && config == detectorConfig && censorScreen.isCurrent(generation)) {
                    selected.warmUp(currentOcrWorker);
                }
            });
        }
    }

    private void reloadProductSettings(String key) {
        main.post(() -> {
            if (Build.VERSION.SDK_INT < 34 || !running || productSession == null) return;
            configureAccessibilityCadence(settings.loadDetectorConfig());
            if (key == null) productSession.ownershipChanged(); else productSession.settingsChanged(key);
            reloadPopupSettings();
            if (subliminalOverlay != null) subliminalOverlay.updateSettings();
            syncProductParticipation(); reevaluateSubliminals();
            durationChanged();
        });
    }

    void onLegacyAccessibilityEvent(AccessibilityEvent event) {
        if (!deviceInitialized || legacyParked) return;
        try {
            if (maybeEnforceLaunchBlock(event)) return;
            refreshCensorScreen(null);
            handleAccessibilityEvent(event);
        } catch (RuntimeException error) {
            DiagnosticsRepository.fail(DIAGNOSTICS_MODE, error);
            Log.e(TAG, "Accessibility event failed", error);
        }
    }

    private boolean hasPendingScrollLookup() {
        SerialOwnedLookup<PendingScrollEvent> queue = scrollLookup;
        return queue != null && queue.outstanding() > 0;
    }

    private void queueScrollLookup(AccessibilityEvent event, String packageName) {
        long started = System.nanoTime();
        long received = SystemClock.uptimeMillis();
        SerialOwnedLookup<PendingScrollEvent> queue = scrollLookup;
        if (queue == null) return;
        var admission = AccessibilityScrollMotionResolver.admission(
                event, latestCaptureWidth, latestCaptureHeight, queue.outstanding() != 0);
        boolean directReset = admission == AccessibilityScrollMotionResolver.Admission.RESET;
        PendingScrollEvent pending = new PendingScrollEvent(directReset ? event : AccessibilityEvent.obtain(event),
                scrollLookupSequence.incrementAndGet(), received, captureEpoch.token(),
                visualDocumentEpoch.get(), activeApplicationWindowId.get(), packageName,
                scrollInputGeneration.get(), activeScrollSurfaceProvisional,
                admission == AccessibilityScrollMotionResolver.Admission.QUEUED_RESET);
        if (directReset) {
            recoverScrollLookupGap(pending, "explicit-discontinuity");
            return;
        }
        SerialOwnedLookup.Offer offered = queue.offer(pending);
        traceScrollLookup(pending, offered == SerialOwnedLookup.Offer.ACCEPTED
                ? "queued" : "rejected", (System.nanoTime() - started) / 1_000L);
        if (offered != SerialOwnedLookup.Offer.ACCEPTED) {
            recoverScrollLookupGap(pending, offered.name().toLowerCase(java.util.Locale.ROOT));
        }
    }

    private boolean scrollScopeMatches(ScrollLookupScope scope) {
        return scope.externalMatches(captureEpoch.token(), scrollInputGeneration.get(),
                activeApplicationWindowId.get(), foregroundPackage);
    }

    boolean scrollLookupExternalCurrent(ScrollLookupScope scope) {
        return scrollScopeMatches(scope) && isCurrentCapture(scope.captureEpoch) && scrollScopeMatches(scope);
    }

    private boolean scrollDocumentCurrent(ScrollLookupScope scope,
            AccessibilitySurfaceIdentityResolver.Identity identity) {
        long document = visualDocumentEpoch.get();
        boolean confirmedSameOwner = scope.provisional && scope.documentEpoch < document
                && identity.isCacheable() && identity.windowId == activeApplicationWindowId.get()
                && !activeScrollSurfaceProvisional
                && cacheSurfaceKey(identity).equals(activeScrollSurfaceKey);
        return scope.mayApply(captureEpoch.token(), scrollInputGeneration.get(),
                activeApplicationWindowId.get(), foregroundPackage, visualDocumentEpoch.get(), confirmedSameOwner);
    }

    private void resolveScrollLookup(PendingScrollEvent pending, SerialOwnedLookup.Lease lease) {
        pending.startedUptime = SystemClock.uptimeMillis();
        if (!lease.isCurrent() || !scrollLookupExternalCurrent(pending.scope)) {
            traceScrollLookup(pending, "stale", 0L);
            lease.release();
            return;
        }
        if (pending.startedUptime - pending.receivedUptime > SCROLL_LOOKUP_MAX_WAIT_MS) {
            traceScrollLookup(pending, "expired", 0L);
            lease.release();
            main.post(() -> recoverScrollLookupGap(pending, "queue-age"));
            return;
        }
        // The FIFO still owns this delivery and its event copy. A reset needs
        // exact document authority but no node, parent walk or producer history.
        AccessibilitySurfaceIdentityResolver.Identity identity = pending.resetOnly ? null
                : scrollSurfaceIdentityResolver.resolve(pending.event, lease);
        pending.resolvedUptime = SystemClock.uptimeMillis();
        if (!main.post(() -> {
            pending.appliedUptime = SystemClock.uptimeMillis();
            try {
                if (pending.resetOnly) {
                    if (lease.isCurrent()) recoverScrollLookupGap(pending, "queued-discontinuity");
                    else traceScrollLookup(pending, "stale", 0L);
                    return;
                }
                boolean current = scrollLookupExternalCurrent(pending.scope);
                if (!current || identity == null || !lease.isCurrent()
                        || !scrollDocumentCurrent(pending.scope, identity)) {
                    traceScrollLookup(pending, "stale", 0L);
                    if (current && pending.documentEpoch != visualDocumentEpoch.get()) {
                        traceScrollGap("unresolved-document");
                    }
                    screenshotScheduler.requestSettledFrame();
                    queueSettledCapture();
                    return;
                }
                applyResolvedScrollEvent(pending, identity);
                traceScrollLookup(pending, "applied", 0L);
            } catch (RuntimeException error) {
                DiagnosticsRepository.fail(DIAGNOSTICS_MODE, error);
                traceScrollLookup(pending, "failed", 0L);
                recoverScrollLookupGap(pending, "apply-failure");
            } finally {
                lease.release();
            }
        }, lease::release)) lease.release();
    }

    private void traceScrollGap(String reason) {
        if (CensorLabLog.motionTracing()) CensorLabLog.i(TAG, "SCROLL_LOOKUP_GAP reason=" + reason);
    }

    private void recoverScrollLookupGap(PendingScrollEvent origin, String reason) {
        if (!running || !recognitionActive || !scrollLookupExternalCurrent(origin.scope)) return;
        // Missing unknown-producer deltas cannot be coalesced or silently treated as zero motion.
        // Reset document/camera evidence and require a fresh capture rather than replaying a hole.
        synchronized (sceneLifecycleLock) {
            // Match inference commit order. Reset reenters both locks while retiring the document.
            synchronized (cameraState) {
                synchronized (worldCacheLock) {
                    if (!running || !recognitionActive || screenRetirementFailed
                            || !origin.scope.externalMatches(captureEpoch.token(), scrollInputGeneration.get(),
                                    activeApplicationWindowId.get(), foregroundPackage)
                            || origin.documentEpoch != visualDocumentEpoch.get()) {
                        if ("explicit-discontinuity".equals(reason)) {
                            traceScrollGap("stale-direct-reset");
                        } else {
                            traceScrollLookup(origin, "stale", 0L);
                        }
                        return;
                    }
                    if (!"queued-discontinuity".equals(reason)) traceScrollGap(reason);
                    resetScrollCompensation();
                }
            }
        }
        if (overlay != null) overlay.clear();
        screenshotScheduler.requestSettledFrame();
        queueSettledCapture();
        if ("queued-discontinuity".equals(reason)) traceScrollLookup(origin, "reset", 0L);
    }

    private void traceScrollLookup(PendingScrollEvent pending, String status, long callbackUs) {
        if (!CensorLabLog.motionTracing()) return;
        // Queue admission can race the worker. Its record describes admission, not a partial
        // sample of concurrently changing completion clocks.
        boolean admission = status.equals("queued") || status.equals("rejected");
        CensorLabLog.i(TAG, "SCROLL_LOOKUP v=1 id=" + pending.sequence + " status=" + status
                + " sourceUptimeMs=" + pending.sourceUptime + " receivedUptimeMs=" + pending.receivedUptime
                + " startedUptimeMs=" + (admission ? 0L : pending.startedUptime)
                + " resolvedUptimeMs=" + (admission ? 0L : pending.resolvedUptime)
                + " appliedUptimeMs=" + (admission ? 0L : pending.appliedUptime) + " callbackUs=" + callbackUs
                + " outstanding=" + (scrollLookup == null ? 0 : scrollLookup.outstanding()));
    }

    private void applyResolvedScrollEvent(PendingScrollEvent pending,
            AccessibilitySurfaceIdentityResolver.Identity surfaceIdentity) {
        AccessibilityEvent event = pending.event;
        String packageName = pending.packageName;
        long scrollNow = pending.receivedUptime;
        long appliedNow = SystemClock.uptimeMillis();
        String cacheSurface = cacheSurfaceKey(surfaceIdentity);
        long surfaceTelemetryToken = surfaceIdentity.telemetryToken();
        byte surfaceConfidence = surfaceIdentity.confidence;
        boolean surfaceCacheable = surfaceIdentity.isCacheable();
        ScrollSurfaceHysteresis.Decision surfaceDecision =
                ScrollSurfaceHysteresis.Decision.DISABLE;
        String reusableSurface = "";
        String decisionActiveSurface;
        long reusableToken = 0L;
        byte reusableConfidence = AccessibilitySurfaceIdentityResolver.CONFIDENCE_LOW;
        synchronized (worldCacheLock) {
            decisionActiveSurface = activeScrollSurfaceKey;
            surfaceDecision = ScrollSurfaceHysteresis.decide(
                    surfaceIdentity.isCacheable(), surfaceIdentity.windowId,
                    activeScrollSurfaceKey != null
                            && !activeScrollSurfaceKey.isEmpty(),
                    activeScrollSurfaceWindowId, activeScrollSurfaceProvisional, scrollNow,
                    activeScrollSurfaceLastTrustedUptime,
                    activeScrollSurfaceLowReuseCount);
            if (surfaceDecision == ScrollSurfaceHysteresis.Decision.REUSE_ACTIVE) {
                activeScrollSurfaceLowReuseCount++;
                reusableSurface = activeScrollSurfaceKey;
                reusableToken = activeScrollTelemetryToken;
                reusableConfidence = activeScrollSurfaceConfidence;
            }
        }
        if (surfaceDecision == ScrollSurfaceHysteresis.Decision.USE_OBSERVED) {
            if (acceptScrollSurface(cacheSurface, surfaceIdentity, scrollNow)) {
                CensorLabLog.i(TAG, "WORLD_CACHE_SURFACE token="
                        + Long.toUnsignedString(surfaceIdentity.telemetryToken(), 16)
                        + " confidence=" + surfaceIdentity.confidence
                        + " cacheable=true");
            }
        } else if (surfaceDecision == ScrollSurfaceHysteresis.Decision.REUSE_ACTIVE) {
            // Chrome/WebView can alternate a stable scroll-owner event with a virtual
            // companion event whose source cannot be resolved. Keep the proven surface
            // instead of clearing history every other callback.
            cacheSurface = reusableSurface;
            surfaceTelemetryToken = reusableToken;
            surfaceConfidence = reusableConfidence;
            surfaceCacheable = true;
        } else {
            disableWorldCacheForUnstableSurface(
                    surfaceIdentity, decisionActiveSurface);
        }
        // Cache identity intentionally stays sticky across Chromium's companion nodes,
        // but their scroll coordinate systems are not interchangeable. Keep motion keyed
        // to the actually observed producer so an explicit-delta callback cannot overwrite
        // another node's absolute-position baseline and manufacture multi-viewport jumps.
        long observedMotionToken = surfaceIdentity.telemetryToken();
        if (CensorLabLog.motionTracing()) {
            CensorLabLog.i(TAG, ScrollMetadataTrace.encode(event.getEventTime(), observedMotionToken,
                    ScrollMetadataTrace.classKind(event.getClassName()), event.getScrollX(), event.getScrollY(),
                    event.getMaxScrollX(), event.getMaxScrollY(), event.getFromIndex(), event.getToIndex(),
                    event.getItemCount(), Build.VERSION.SDK_INT >= 28 ? event.getScrollDeltaX() : -1,
                    Build.VERSION.SDK_INT >= 28 ? event.getScrollDeltaY() : -1, surfaceIdentity));
        }
        String motionSurface = observedMotionToken == 0L
                ? AccessibilityScrollMotionResolver.surfaceKey(event)
                : "event:" + Long.toUnsignedString(observedMotionToken, 16);
        int viewportWidth = latestCaptureWidth;
        int viewportHeight = latestCaptureHeight;
        if (viewportWidth <= 1 || viewportHeight <= 1) {
            android.util.DisplayMetrics metrics = host.getResources().getDisplayMetrics();
            viewportWidth = Math.max(1, metrics.widthPixels);
            viewportHeight = Math.max(1, metrics.heightPixels);
        }
        ScrollHistory history = scrollHistory;
        AccessibilityScrollMotionResolver.Motion rawMotion = history.resolver.resolve(
                event, viewportWidth, viewportHeight, motionSurface,
                surfaceDecision == ScrollSurfaceHysteresis.Decision.USE_OBSERVED
                        && surfaceIdentity.ownerDepth == 0 && surfaceIdentity.isCacheable()
                        && surfaceIdentity.windowId == activeApplicationWindowId.get()
                        && observedMotionToken != 0L && event.getEventTime() <= scrollNow
                        ? visualDocumentEpoch.get() : -1L,
                cameraState.pose().y());
        if (rawMotion == AccessibilityScrollMotionResolver.Motion.DISCONTINUITY) {
            recoverScrollLookupGap(pending, "scroll-discontinuity");
            return;
        }
        long sourceTime = event.getEventTime();
        if (sourceTime <= 0L || sourceTime > scrollNow) sourceTime = scrollNow;
        long eventAgeMs = Math.max(0L, scrollNow - sourceTime);
        ScrollCompanionDeduplicator.WebSample web = activeScrollSurfaceProvisional
                && surfaceDecision == ScrollSurfaceHysteresis.Decision.REUSE_ACTIVE
                ? AccessibilityScrollMotionResolver.webSample(event, surfaceIdentity, activeApplicationWindowId.get(),
                        sourceTime, cameraState.pose().y(), rawMotion.dy) : null;
        boolean companionDuplicate = history.companions.observe(
                visualDocumentEpoch.get(), surfaceTelemetryToken, observedMotionToken,
                viewportWidth, viewportHeight,
                surfaceCacheable && surfaceDecision == ScrollSurfaceHysteresis.Decision.USE_OBSERVED,
                surfaceDecision == ScrollSurfaceHysteresis.Decision.REUSE_ACTIVE,
                rawMotion.evidence, rawMotion.dx, rawMotion.dy, sourceTime, scrollNow, web);
        if (companionDuplicate) {
            // The preceding absolute event already applied this exact displacement.
            // Do not mutate the camera, restart prediction, or trigger screenshot
            // fallback for rejected motion.
            traceScrollEvent(scrollNow, sourceTime, eventAgeMs,
                    rawMotion.dx, rawMotion.dy, 0, 0, "companion-duplicate",
                    rawMotion.evidence.name(), Math.abs(rawMotion.dx) + Math.abs(rawMotion.dy),
                    false, surfaceTelemetryToken, surfaceConfidence, surfaceCacheable,
                    surfaceIdentity.confidence, surfaceDecision, observedMotionToken);
            return;
        }
        ScrollDeltaStabilizer.Result filteredMotion = history.direction.filter(
                rawMotion.dx, rawMotion.dy, sourceTime, viewportWidth, viewportHeight,
                rawMotion.authoritative());
        // Trace adjustment totals remain relative to Android's original producer delta,
        // not to the stabilizer output. The trace schema is unchanged.
        ScrollDeltaStabilizer.Result motion = new ScrollDeltaStabilizer.Result(
                rawMotion.dx, rawMotion.dy, filteredMotion.dx, filteredMotion.dy,
                filteredMotion.rapidReversal, filteredMotion.authoritative);
        if (BuildConfig.DEBUG && scrollNow - lastScrollDiagnosticUptime >= 250L) {
            lastScrollDiagnosticUptime = scrollNow;
            Log.d(TAG, "Scroll event screen motion raw=" + rawMotion.dx + ','
                    + rawMotion.dy + " filtered=" + motion.dx + ',' + motion.dy);
        }
        traceScrollEvent(scrollNow, sourceTime, eventAgeMs,
                rawMotion.dx, rawMotion.dy,
                motion.dx, motion.dy,
                motion.authoritative ? "accessibility-authoritative"
                        : motion.rapidReversal ? "rapid-reversal"
                        : rawMotion.moved() && !motion.moved()
                        ? "direction-suppressed" : "accessibility",
                rawMotion.evidence.name(), motion.adjustedPixels(), motion.amplified(),
                surfaceTelemetryToken, surfaceConfidence, surfaceCacheable,
                surfaceIdentity.confidence, surfaceDecision, observedMotionToken);
        if (motion.moved()) {
            if (overlay != null) overlay.setNativeScrollSpline(
                    NativeScrollCurvePolicy.supports(packageName, event.getClassName()));
            if (rowMotionShadow) {
                visualCameraShadow.event(new RowMotionObserver.Scope(captureEpoch.token(),
                                visualDocumentEpoch.get(), activeApplicationWindowId.get(),
                                latestCaptureWidth, latestCaptureHeight), observedMotionToken,
                        sourceTime, motion.dx, motion.dy, cameraState.pose().y());
            }
            applyEventMotion(motion.dx, motion.dy, motion.authoritative && rawMotion.allowPrediction,
                    motion.dy == rawMotion.dy ? rawMotion.remainingY : Integer.MAX_VALUE, sourceTime, appliedNow);
        } else {
            if (rawMotion.moved() && motionEstimator != null) {
                // Prevent screenshot phase-correlation from applying a rejected producer
                // correction while Accessibility direction is being confirmed.
                motionEstimator.reset();
            }
            dwellTracker.onScroll();
            // Keep screenshot motion as a fallback for custom views which omit deltas.
            lastMotionUptime = SystemClock.uptimeMillis();
            screenshotScheduler.requestSettledFrame();
            textDemand.request();
            main.removeCallbacks(settledTextRefresh);
            main.postDelayed(settledTextRefresh, SETTLED_SCROLL_REFRESH_MS);
        }
    }

    private void handleAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (managedModulesOnly) {
            long now = System.currentTimeMillis();
            syncForegroundFromActiveRoot(now); accountForegroundUsage(now); enforceForegroundLimit(now);
            reevaluateRecognition(); reevaluateSubliminals(); refreshHardcoreSettingsGuard();
            if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED) recordCensoredTap(event, foregroundPackage);
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || event.getEventType() == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // Event packages can describe notification overlays or stale windows. Only a live
            // focused-window snapshot may change the independently owned usage session.
            accountForegroundUsage(System.currentTimeMillis());
        }
        if (productQualificationRoute) { handleProductAccessibilityEvent(event); return; }
        int eventType = event.getEventType();
        if (eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START
                || eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_END) {
            traceTouchInteraction(
                    event, eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START);
            return;
        }
        String packageName = event.getPackageName() == null
                ? "" : event.getPackageName().toString();
        if (packageName.equals(foregroundPackage) && !packageName.isEmpty()) {
            nativeImageContentGeneration.incrementAndGet();
        }
        if (!packageName.isEmpty()) guardForegroundPackage = packageName;
        boolean settingsEvent = HardcoreSettingsGuard.isSettingsPackage(packageName);
        boolean windowTransition = event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || event.getEventType() == AccessibilityEvent.TYPE_WINDOWS_CHANGED;
        if (settingsEvent && (windowTransition
                || event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                || event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED)) {
            queueHardcoreSettingsGuardRefresh(windowTransition ? 0L : 32L);
        } else if (windowTransition && hardcoreSettingsGuard != null) {
            // Adding the accessibility badge itself emits a window event from our package. A
            // live-root refresh distinguishes that feedback from actually leaving Settings and
            // prevents the guard from clearing/re-adding (the visible flash users reported).
            queueHardcoreSettingsGuardRefresh(0L);
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            if (recognitionActive && packageName.equals(foregroundPackage)) {
                queueScrollLookup(event, packageName);
            }
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                && recognitionActive && packageName.equals(foregroundPackage)) {
            int contentTypes = event.getContentChangeTypes();
            if ((contentTypes & AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_INVALID) != 0) {
                invalidateWorldCache("content-invalid");
            }
            if (!isTextRelevantContentChange(contentTypes)) return;
            long contentChangedAt = SystemClock.uptimeMillis();
            textContentGeneration.incrementAndGet();
            textContentEvents.incrementAndGet();
            textContentChangeTypes.updateAndGet(previous -> previous | contentTypes);
            long refreshDelay = textDemand.contentChanged(contentChangedAt);
            invalidateAccessibilityTextSnapshot();
            if (refreshDelay > 0L) {
                main.removeCallbacks(contentTextRefresh);
                contentTextRefreshScheduled.set(true);
                main.postDelayed(contentTextRefresh, refreshDelay);
            } else if (contentTextRefreshScheduled.compareAndSet(false, true)) {
                main.post(contentTextRefresh);
            }
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                && !packageName.equals(foregroundPackage)
                && syncForegroundFromActiveRoot(System.currentTimeMillis())) {
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            recordCensoredTap(event, packageName);
            return;
        }
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && event.getEventType() != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return;
        String className = event.getClassName() == null ? "" : event.getClassName().toString();
        AppModeManager mode = new AppModeManager(host);
        if (!AppModePolicy.shouldAcceptForegroundEvent(packageName, className, host.getPackageName(),
                mode.inputMethodPackage())) return;
        ForegroundWindowResolver.Candidate liveWindow = resolveLiveApplicationWindow();
        String confirmedPackage = liveWindow == null || liveWindow.packageName.isEmpty()
                ? packageName : liveWindow.packageName;
        if (confirmedPackage.equals(foregroundPackage)) {
            int confirmedWindowId = liveWindow == null
                    ? event.getWindowId() : liveWindow.windowId;
            if (shouldInvalidateProvisionalDocument(
                    event.getEventType(), activeScrollSurfaceProvisional,
                    confirmedWindowId, activeScrollSurfaceWindowId)) {
                invalidateProvisionalDocument();
            }
            if (liveWindow != null) acceptApplicationWindow(liveWindow.windowId);
            if (!packageName.equals(confirmedPackage)) {
                Log.i(TAG, "FOREGROUND_HOLD eventPackage=" + packageName
                        + " protectedPackage=" + confirmedPackage);
            }
            // A service/package update can reconnect while the already-foreground app never
            // produces a package transition. Re-evaluate on its window-state signal instead of
            // leaving recognition asleep until the user switches apps twice.
            reevaluateRecognition();
            return;
        }
        acceptForegroundPackage(confirmedPackage, System.currentTimeMillis());
        if (liveWindow != null) activeApplicationWindowId.set(liveWindow.windowId);
    }

    private void handleProductAccessibilityEvent(AccessibilityEvent event) {
        CensorProductSession session = productSession;
        if (Build.VERSION.SDK_INT < 34 || !running || session == null) return;
        int type = event.getEventType();
        String packageName = event.getPackageName() == null ? "" : event.getPackageName().toString();
        boolean window = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED;
        String route = window ? "FOREGROUND" : type == AccessibilityEvent.TYPE_VIEW_SCROLLED && packageName.equals(foregroundPackage) ? "SCROLL"
                : type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ? (packageName.equals(foregroundPackage) ? "CONTENT" : "REQUEST")
                : type == AccessibilityEvent.TYPE_VIEW_CLICKED ? "CLICK" : "NONE";
        long receivedAt = SystemClock.uptimeMillis();
        ProductCensorQualification.observeFixtureInput(session, type, event.getContentChangeTypes(), event.getWindowId(),
                event.getEventTime(), receivedAt, route, false);
        try {
            if (!packageName.isEmpty()) guardForegroundPackage = packageName;
            if (window || (HardcoreSettingsGuard.isSettingsPackage(packageName)
                    && (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || type == AccessibilityEvent.TYPE_VIEW_CLICKED))) {
                queueHardcoreSettingsGuardRefresh(window ? 0L : 32L);
            }
            if (window) {
                String className = event.getClassName() == null ? "" : event.getClassName().toString();
                session.foregroundEvent(packageName, className, event.getWindowId(), type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
            } else if ((type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || type == AccessibilityEvent.TYPE_VIEW_SCROLLED)
                    && packageName.equals(foregroundPackage)) {
                if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED) session.scrolled(event);
                else session.contentChanged(event.getWindowId(), event.getContentChangeTypes());
            } else if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && !packageName.equals(foregroundPackage)) {
                session.request();
            } else if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) recordCensoredTap(event, packageName);
            // No event/receipt timestamp is promoted to measured image motion or source pixel time.
        } finally {
            ProductCensorQualification.observeFixtureInput(session, type, event.getContentChangeTypes(), event.getWindowId(),
                    event.getEventTime(), receivedAt, route, true);
        }
    }

    private void acceptApplicationWindow(int windowId) {
        if (windowId < 0) return;
        int previous = activeApplicationWindowId.getAndSet(windowId);
        if (previous >= 0 && previous != windowId) {
            invalidateWorldCache("application-window-change");
            lastScrollTraceEventUptime = 0L;
        }
    }

    // The window event runs on main. Retire the displayed copy before a new document can
    // publish, without clearing live tracks, text, or the retained effect frame.
    void invalidateProvisionalDocument() {
        invalidateWorldCache("provisional-window-state-change");
        clearLateQualityPresentation("provisional-window-state-change", false);
        if (overlay != null) overlay.clearWorldCache();
        qualityConcurrencyGovernor.resetForDocument();
        resetTextEvidence();
        // Keep displayed text until the next scan, bounded by the ordinary stale-text expiry.
        if (overlay != null) main.postDelayed(staleAccessibilityTextExpiry, ACCESSIBILITY_TEXT_STALE_TTL_MS);
        requestTextRefresh();
    }

    static boolean shouldInvalidateProvisionalDocument(
            int eventType,
            boolean activeProvisional,
            int eventWindowId,
            int activeWindowId) {
        return activeProvisional
                && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && eventWindowId >= 0
                && activeWindowId >= 0
                && eventWindowId == activeWindowId;
    }

    /**
     * Starts current-view quality before the first scroll callback. A proven Accessibility scroll
     * owner replaces this low-confidence window identity atomically on its first event. Once an
     * unstable scroll event disables a surface, the nonzero scroll timestamp prevents this
     * provisional identity from being recreated for that same window.
     */
    private void ensureProvisionalScrollSurface(String packageName, int windowId) {
        if (lastScrollTraceEventUptime > 0L) return;
        ProvisionalScrollSurface.Identity provisional =
                ProvisionalScrollSurface.forWindow(packageName, windowId);
        if (!provisional.valid()) return;
        int removed;
        long document;
        synchronized (cameraState) {
            synchronized (worldCacheLock) {
                if (activeScrollSurfaceKey != null && !activeScrollSurfaceKey.isEmpty()) return;
                removed = contentSpaceRegionCache.clear();
                qualityBackfillCoordinator.clear();
                activeScrollSurfaceKey = provisional.key();
                activeScrollSurfaceWindowId = provisional.windowId();
                activeScrollTelemetryToken = provisional.telemetryToken();
                activeScrollSurfaceProvisional = true;
                activeScrollSurfaceConfidence = AccessibilitySurfaceIdentityResolver.CONFIDENCE_LOW;
                activeScrollSurfaceLastTrustedUptime = 0L;
                activeScrollSurfaceLowReuseCount = 0;
                document = advanceVisualDocument();
            }
        }
        invalidateCurrentScene("world-surface-provisional");
        qualityWake.cancel();
        qualityBackfillRunner.resetPolicyState();
        CensorLabLog.i(TAG, "WORLD_SURFACE_PROVISIONAL removed=" + removed
                + " documentEpoch=" + document
                + " windowId=" + provisional.windowId()
                + " token=" + Long.toUnsignedString(
                        provisional.telemetryToken(), 16));
    }

    static boolean isTextRelevantContentChange(int changeTypes) {
        if (changeTypes == AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED) return true;
        int relevant = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
                | AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION
                | AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
                | AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_INVALID
                | AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED
                | AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED;
        return (changeTypes & relevant) != 0;
    }

    private void updateForegroundOnTick(long now) {
        if (!productQualificationRoute) {
            // With timers off, an unchanged app needs only one window read. The call
            // can block, so recheck screen and timer state before consuming it.
            boolean idle = !managedModulesOnly && settings != null && !limits.usageActive(now);
            if (idle) refreshCensorScreen(null);
            long screen = censorScreen.generation();
            ForegroundWindowResolver.Candidate live = resolveLiveApplicationWindow();
            if (idle && live != null && live.packageName.equals(foregroundPackage)
                    && !limits.usageActive(now) && censorScreen.isCurrent(screen)) {
                limits.resetInactive();
                applyRecognitionDecision(live);
                return;
            }
            syncForeground(live, now);
        }
        accountForegroundUsage(now);
        boolean limited = enforceForegroundLimit(now);
        if (!productQualificationRoute || !limited) reevaluateRecognition();
    }

    private boolean syncForegroundFromActiveRoot(long nowMillis) {
        return syncForeground(resolveLiveApplicationWindow(), nowMillis);
    }

    private boolean syncForeground(ForegroundWindowResolver.Candidate liveWindow, long nowMillis) {
        String livePackage = liveWindow == null ? "" : liveWindow.packageName;
        if (livePackage.isEmpty() || livePackage.equals(foregroundPackage)) return false;
        acceptForegroundPackage(livePackage, nowMillis);
        return true;
    }

    private ForegroundWindowResolver.Candidate resolveLiveApplicationWindow() {
        return censorScreen == null || !censorScreen.eligible() ? null
                : AccessibilityDeviceWindows.application(host, recognitionActive ? foregroundPackage : "");
    }

    private void acceptForegroundPackage(String packageName, long now) {
        if (packageName == null || (!productQualificationRoute && packageName.isEmpty())
                || packageName.equals(foregroundPackage)) return;
        accountForegroundUsage(now);
        limits.foregroundChanged(packageName);
        if (!productQualificationRoute) captureEpoch.invalidate();
        activeApplicationWindowId.set(-1);
        String activityPreviousPackage = foregroundPackage;
        foregroundPackage = packageName;
        if (!productQualificationRoute && Build.VERSION.SDK_INT >= 34
                && (nativeImageMetadataFlagsActive || !packageName.isEmpty())) {
            configureAccessibilityCadence(detectorConfig);
        }
        com.subhub.app.appmode.ForegroundAppState.update(packageName);
        durationChanged();
        if (!productQualificationRoute) resetScrollCompensation();
        if (!productQualificationRoute && !CensorLabCensorSession.isActive()) {
            boolean eligible = new AppModeManager(host).isActivityApp(packageName);
            com.subhub.app.remote.RemoteActivityRecorder.foreground(activityPreviousPackage, packageName, eligible, now);
        }
        dwellTracker.clear();
        tapTracker.clear();
        if (overlay != null) overlay.clear();
        reevaluateSubliminals();
        clearPopupDetections();
        if (enforceForegroundLimit(System.currentTimeMillis())) return;
        if (!productQualificationRoute) reevaluateRecognition();
    }

    // The owner clears or retires its own window synchronously. Posting another
    // empty text layer here can hide the next window or overwrite its first result.
    private void resetTextEvidence() {
        textSceneGeneration.incrementAndGet();
        textContentGeneration.incrementAndGet();
        textContentEvents.set(0);
        textContentChangeTypes.set(0);
        textContentStaleRetries.set(0);
        textDemand.resetContent();
        main.removeCallbacks(contentTextRefresh);
        main.removeCallbacks(staleAccessibilityTextExpiry);
        contentTextRefreshScheduled.set(false);
        cancelPendingTextConfirmation();
        cacheAccessibilityText(TextDetectionSnapshot.EMPTY);
        clearCachedOcr();
        accessibilityTextStabilizer.clear();
        accessibilityCandidateScans.set(0);
        lastPublishedTextFingerprint = "";
        skippedUnchangedTextPublishes = 0L;
        clearVisualGeometryHistory();
        accessibilityTextCandidatesPresent = false;
        textDemand.request();
    }

    private void recordCensoredTap(AccessibilityEvent event, String packageName) {
        if (censoredTaps != null) {
            censoredTaps.record(event, packageName, foregroundPackage, activeApplicationWindowId.get(), recognitionActive);
        }
    }

    private void accountForegroundUsage(long nowMillis) {
        if (limits != null) limits.account(nowMillis);
    }

    private boolean enforceForegroundLimit(long nowMillis) {
        return limits.enforce(foregroundPackage, nowMillis);
    }

    private void suspendForAppLimit() {
        deactivateRecognition();
        reevaluateSubliminals();
        syncPopupParticipation(false);
    }

    private void reevaluateRecognition() {
        if (!running || settings == null) return;
        refreshCensorScreen(null);
        if (managedModulesOnly) {
            boolean eligible = foregroundEffectsEligible() && limits.effectsAllowed()
                    && !HardcoreSettingsGuard.isSettingsPackage(foregroundPackage)
                    && new AppModeManager(host).shouldShowPopups(foregroundPackage);
            syncPopupParticipation(eligible); return;
        }
        if (!censorScreen.eligible()) {
            syncPopupParticipation( false);
            if (subliminalOverlay != null) subliminalOverlay.setEligible(false);
            return;
        }
        if (productQualificationRoute) {
            if (Build.VERSION.SDK_INT >= 34 && productSession != null) {
                if (limits.effectsAllowed()) productSession.request(); else productSession.stop();
            }
            syncProductParticipation();
            return;
        }
        applyRecognitionDecision(resolveLiveApplicationWindow());
    }

    private void applyRecognitionDecision(ForegroundWindowResolver.Candidate live) {
        // Android Settings is handled by the lightweight Hardcore guard. Running the detector
        // there competes for the same accessibility overlay channel and wastes capture/ML work.
        boolean settingsPackage = HardcoreSettingsGuard.isSettingsPackage(foregroundPackage);
        AppModeManager appMode = new AppModeManager(host);
        FeatureModuleManager modules = new FeatureModuleManager(host);
        boolean shouldRun = live != null && live.packageName.equals(foregroundPackage)
                && limits.effectsAllowed() && !settingsPackage && appMode.shouldRecognize(foregroundPackage);
        Log.i(TAG, "RECOGNITION_DECISION package=" + foregroundPackage
                + " active=" + recognitionActive
                + " shouldRun=" + shouldRun
                + " armed=" + appMode.isArmed()
                + " censorEnabled=" + modules.isCensorEnabled()
                + " captureMethod=" + settings.loadCaptureMethod().name()
                + " selected="
                + appMode.isCensorPackage(foregroundPackage)
                + " settingsPackage=" + settingsPackage);
        if (shouldRun && !recognitionActive) activateRecognition();
        else if (!shouldRun && recognitionActive) deactivateRecognition();
        syncPopupParticipation(
                live != null && live.packageName.equals(foregroundPackage) && censorScreen.eligible()
                        && limits.effectsAllowed() && !settingsPackage && appMode.shouldShowPopups(foregroundPackage));
    }

    private boolean foregroundEffectsEligible() {
        return censorScreen != null && censorScreen.eligible() && !foregroundPackage.isEmpty()
                && foregroundPackage.equals(observedCensorForeground());
    }

    private void reevaluateSubliminals() {
        if (!running || subliminalOverlay == null) return;
        // Resolving the live foreground can block on another app's window roots.
        // Only effects that could run need that final check on the main thread.
        boolean shouldRun = limits.effectsAllowed()
                && !HardcoreSettingsGuard.isSettingsPackage(foregroundPackage)
                && new AppModeManager(host).shouldShowSubliminal(foregroundPackage)
                && foregroundEffectsEligible();
        subliminalOverlay.setEligible(shouldRun);
    }

    private void refreshHardcoreSettingsGuard() {
        AccessibilityDeviceWindows.refreshHardcoreGuard(host, hardcoreSettingsGuard, guardForegroundPackage);
    }

    private void queueHardcoreSettingsGuardRefresh(long delayMillis) {
        if (!hardcoreGuardRefreshQueued.compareAndSet(false, true)) return;
        main.postDelayed(settledHardcoreGuardRefresh, Math.max(0L, delayMillis));
    }

    private RenderSourceReference resolveRenderReference(long epoch, long document, int window,
            int width, int height, long sourceTime, long cameraX, long cameraY, boolean certain) {
        RenderSourceReference.Origin origin = renderSourceOrigin.get();
        if (!certain || origin == null || origin.captureEpoch != epoch
                || origin.documentEpoch != document || origin.windowId != window
                || origin.viewportWidth != width || origin.viewportHeight != height) {
            return RenderSourceReference.UNKNOWN;
        }
        return renderSourceTimeline.resolve(origin, sourceTime, cameraX, cameraY);
    }

    private AsyncViewportAnchorSampler.State anchorState() {
        android.util.DisplayMetrics metrics = host.getResources().getDisplayMetrics();
        ScrollPosition camera = currentScrollPosition();
        return new AsyncViewportAnchorSampler.State(recognitionActive,
                visualDocumentEpoch.get(), activeApplicationWindowId.get(),
                metrics.widthPixels, metrics.heightPixels, -camera.scrollX, -camera.scrollY,
                lastMotionUptime, anchorFrameIntervalMillis);
    }

    private void startExperimentalAnchorSampler() {
        if (!BuildConfig.DEBUG || !host.getSharedPreferences("anchor_motion_experiment", android.content.Context.MODE_PRIVATE)
                .getBoolean("enabled", false)) return;
        stopExperimentalAnchorSampler();
        WindowManager displayManager = (WindowManager) host.getSystemService(android.content.Context.WINDOW_SERVICE);
        Display anchorDisplay = displayManager == null ? null : displayManager.getDefaultDisplay();
        float refresh = anchorDisplay == null ? 60f : anchorDisplay.getRefreshRate();
        anchorFrameIntervalMillis = (int) Math.ceil(1000f / Math.max(30f, refresh));
        final long session = anchorSession.incrementAndGet();
        final long anchorCaptureEpoch = captureEpoch.token();
        ScheduledExecutorService executor = newScheduledWorker("SubHub-anchor-position",
                Process.THREAD_PRIORITY_BACKGROUND);
        LatestFrameBroker<AnchorPresentation> presenter = new LatestFrameBroker<>(
                command -> main.post(command), observation -> {
                    long now = SystemClock.uptimeMillis();
                    AsyncViewportAnchorSampler.State current = anchorState();
                    if (session != anchorSession.get() || !observation.reference.sameStructure(current)
                            || now < observation.result.readEndUptimeMs
                            || now - observation.result.readStartUptimeMs > 32L || overlay == null) {
                        anchorDeliveryDrops++;
                        return;
                    }
                    boolean shown = overlay.measureViewport((float) observation.result.measuredX,
                            (float) observation.result.measuredY, observation.result.readStartUptimeMs,
                            observation.result.readEndUptimeMs, observation.origin);
                    if (shown) anchorPresented++; else anchorDeliveryDrops++;
                    if (now - lastAnchorTelemetryUptime >= 100L) {
                        lastAnchorTelemetryUptime = now;
                        Log.i(TAG, "ANCHOR_ASYNC_PRESENT shown=" + shown
                                + " baseline=" + observation.result.baselineIdentity
                                + " ageMs=" + (now - observation.result.readStartUptimeMs)
                                + " readMs=" + (observation.result.readEndUptimeMs
                                - observation.result.readStartUptimeMs)
                                + " screen=" + Math.round(observation.result.measuredX)
                                + ',' + Math.round(observation.result.measuredY)
                                + " authority=" + current.cameraX + ',' + current.cameraY);
                    }
                }, ignored -> { });
        anchorPresenter = presenter;
        AsyncViewportAnchorSampler sampler = new AsyncViewportAnchorSampler(
                SystemClock::uptimeMillis, new AsyncViewportAnchorSampler.Worker() {
                    @Override public void execute(Runnable task) { executor.execute(task); }
                    @Override public void schedule(Runnable task, long delayMs) {
                        executor.schedule(task, delayMs, TimeUnit.MILLISECONDS);
                    }
                    @Override public void shutdown() { executor.shutdown(); }
                }, new AsyncViewportAnchorSampler.Source() {
                    @Override public AsyncViewportAnchorSampler.State state() { return anchorState(); }
                    @Override public List<AsyncViewportAnchorSampler.Anchor> acquire(
                            AsyncViewportAnchorSampler.State expected) {
                        if (fastFrames.busy() || textRefreshRunning.get()) {
                            return Collections.emptyList();
                        }
                        AccessibilityNodeInfo root = host.getRootInActiveWindow();
                        if (root == null) return Collections.emptyList();
                        return AndroidViewportAnchors.collect(root, foregroundPackage,
                                expected.windowId, expected.width, expected.height);
                    }
                }, (result, reference) -> {
                    RenderSourceReference.Origin origin = new RenderSourceReference.Origin(
                            anchorCaptureEpoch, reference.epoch, reference.windowId,
                            reference.width, reference.height, result.baselineIdentity);
                    synchronized (renderSourceTimeline) {
                        if (session != anchorSession.get() || anchorCaptureEpoch != captureEpoch.token()
                                || !reference.sameStructure(anchorState())) return;
                        renderSourceTimeline.record(origin, result.readStartUptimeMs,
                                result.readEndUptimeMs, result.measuredX, result.measuredY);
                        renderSourceOrigin.set(origin);
                    }
                    presenter.submit(new AnchorPresentation(result, reference, origin));
                });
        experimentalAnchorSampler = sampler;
        anchorPresented = 0; anchorDeliveryDrops = 0;
        sampler.start();
        main.post(anchorTelemetry);
        Log.i(TAG, "ANCHOR_ASYNC_START experimental=true renderAuthority=presentation-only");
    }

    private void stopExperimentalAnchorSampler() {
        anchorSession.incrementAndGet();
        synchronized (renderSourceTimeline) {
            renderSourceOrigin.set(null);
            renderSourceTimeline.clear();
        }
        main.removeCallbacks(anchorTelemetry);
        LatestFrameBroker<AnchorPresentation> presenter = anchorPresenter;
        anchorPresenter = null;
        if (presenter != null) presenter.close();
        AsyncViewportAnchorSampler sampler = experimentalAnchorSampler;
        experimentalAnchorSampler = null;
        if (sampler != null) {
            try { sampler.close(); }
            catch (RuntimeException | Error failure) {
                if (managedAttachment != null) managedAttachment.fail();
                else legacyCloseFailed = true;
                Log.w(TAG, "ANCHOR_ASYNC_CLOSE_FAILED", failure);
            }
        }
        if ((sampler != null || presenter != null) && overlay != null) overlay.clearMeasuredViewport();
    }

    private static final class AnchorPresentation {
        final ViewportAnchorGeometry.Result result;
        final AsyncViewportAnchorSampler.State reference;
        final RenderSourceReference.Origin origin;
        AnchorPresentation(ViewportAnchorGeometry.Result result, AsyncViewportAnchorSampler.State reference,
                RenderSourceReference.Origin origin) {
            this.result = result; this.reference = reference; this.origin = origin;
        }
    }

    private void activateRecognition() {
        if (recognitionActive || !running || screenRetirementFailed || worker == null || !censorScreen.eligible()) return;
        retiredOverlaysDrained(); // Discard only controllers with both real terminal receipts.
        captureEpoch.beginActivation();
        Log.i(TAG, "STARTUP session=" + captureEpoch.activation()
                + " phase=activation uptimeMs=" + SystemClock.uptimeMillis());
        try {
            droppedInferenceFrames.set(0L);
            lastFastOverlayGeneration = Long.MIN_VALUE;
            resetScrollCompensation();
            if (managedAttachment == null) {
                legacyCaptureWindowAttempted = true;
                ScheduledExecutorService artwork = newScheduledWorker("SubHub-censor-artwork", Process.THREAD_PRIORITY_BACKGROUND);
                overlay = OverlayController.accessibility(host, settings,
                        new com.subhub.app.capture.CustomImageManager(host), tapTracker, artwork);
            } else {
                DeviceAccessibilityAttachment exact = managedAttachment;
                ScheduledExecutorService artwork = newScheduledWorker("SubHub-censor-artwork", Process.THREAD_PRIORITY_BACKGROUND);
                com.subhub.app.overlay.LegacyRenderDependencies dependencies =
                        com.subhub.app.overlay.LegacyRenderDependencies.managedDevice(exact.request(), exact.component,
                                settings, new com.subhub.app.capture.CustomImageManager(host), tapTracker, artwork);
                overlay = OverlayController.managedDevice(host, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, dependencies);
            }
            CensorAppearance appearance = settings.loadAppearance();
            overlayNeedsSourceFrame = appearance.requiresSourceFrame();
            overlay.setAppearance(appearance);
            DetectorConfig config = settings.loadDetectorConfig();
            overlay.setMaxExtrapolationMs(0f);
            publishDiagnostics(diagnosticsOverlayText());
            // A normal empty window can complete its first transparent traversal while
            // the detector starts. Reverse mode would fill the screen without any holes.
            if (appearance.isReverseMode()) overlay.clear();
            overlay.show();
            AccessibilityScenePresenter oldPresenter = scenePresenter;
            if (oldPresenter != null) oldPresenter.close();
            scenePresenter = createScenePresenter();
            // Publish active only after every synchronous authority surface exists. A failed
            // overlay/window setup must remain retryable on the next foreground window event.
            recognitionActive = true;
            if (screenshotText == null) screenshotText = new OcrTextSmutDetector(smutTextClassifier);
            durationChanged();
            scheduleIdleRetirement();
            Log.i(TAG, "Recognition activated for foreground package " + foregroundPackage);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Queue active initialization before admitting a frame. Both use the
                // capture worker to enqueue onto the same serial inference worker.
                schedulePipelineInitialization();
                PassiveWarmup warmup = passiveWarmup;
                if (warmup != null && warmup.config() == detectorConfig
                        && censorScreen.isCurrent(warmup.screenGeneration())
                        && !config.getEnabledCategories().isEmpty()
                        && running && recognitionActive && !screenRetirementFailed) {
                    beginVisualCapture(config);
                }
            }
            try {
                startExperimentalAnchorSampler();
            } catch (RuntimeException diagnosticFailure) {
                stopExperimentalAnchorSampler();
                Log.w(TAG, "ANCHOR_ASYNC_START_FAILED", diagnosticFailure);
            }
        } catch (RuntimeException failure) {
            recognitionActive = false;
            captureEpoch.endActivation();
            durationChanged();
            AccessibilityScenePresenter presenter = scenePresenter;
            scenePresenter = null;
            if (presenter != null) presenter.close();
            if (overlay != null) retireOverlay(overlay);
            overlay = null;
            DiagnosticsRepository.fail(DIAGNOSTICS_MODE, failure);
            Log.e(TAG, "Recognition activation failed", failure);
        }
    }

    private void retireOverlay(OverlayController retired) {
        retiredOverlaysDrained();
        retiredOverlays.add(retired); // Retain before a native attempt can throw.
        try { retired.closeFromFreshMainQueue(); }
        catch (RuntimeException | Error failure) {
            if (managedAttachment != null) throw failure;
            DiagnosticsRepository.fail(DIAGNOSTICS_MODE, failure);
            Log.e(TAG, "Could not request Accessibility window retirement", failure);
        }
    }

    private boolean retiredOverlaysDrained() {
        retiredOverlays.removeIf(retired -> retired.nativeResourcesRetired() && retired.managedResourcesDrained());
        return retiredOverlays.isEmpty();
    }

    private void deactivateRecognition() {
        if (productQualificationRoute) {
            if (Build.VERSION.SDK_INT >= 34 && productSession != null) productSession.stop();
            recognitionActive = false;
            clearPopupDetections();
            durationChanged();
            dwellTracker.clear(); tapTracker.clear();
            return;
        }
        if (!recognitionActive && overlay == null) return;
        recognitionActive = false;
        windowReadback.clear();
        fastRaster.clear();
        stopExperimentalAnchorSampler();
        durationChanged();
        captureEpoch.endActivation();
        invalidateCurrentScene("recognition-deactivated");
        Log.i(TAG, "Recognition suspended for foreground package " + foregroundPackage);
        screenshotScheduler.stop();
        discardPendingInference();
        clearQualityBackfill();
        AccessibilityScenePresenter presenter = scenePresenter;
        scenePresenter = null;
        if (presenter != null) presenter.close();
        DiagnosticsRepository.stop(DIAGNOSTICS_MODE);
        if (overlay != null) retireOverlay(overlay);
        overlay = null;
        clearPopupDetections();
        dwellTracker.clear();
        tapTracker.clear();
        resetScrollCompensation();
        scheduleIdleRetirement();
    }

    private boolean powerSaveEnabled() {
        android.os.PowerManager manager = host.getSystemService(android.os.PowerManager.class);
        return manager != null && manager.isPowerSaveMode();
    }

    private void refreshDetectorPowerPolicy(ScheduledExecutorService executor, boolean fast,
                                            boolean reloadConfig) {
        if (!running || screenRetirementFailed || (!recognitionActive && !reloadConfig)
                || executor == null || executor.isShutdown()) return;
        try {
            executor.execute(() -> {
                if (!running || screenRetirementFailed) return;
                DetectionEngine selected = fast ? fastDetector : detector;
                if (selected == null) return;
                try {
                    if (reloadConfig) {
                        DetectorConfig latest = detectorConfig;
                        if (!fast || installedFastConfig != latest) {
                            selected.setConfig(fast ? fastDetectorConfig(latest) : qualityDetectorConfig(latest));
                            if (fast) installedFastConfig = latest;
                        }
                    }
                    if (recognitionActive) selected.refreshPowerPolicy();
                } catch (Exception | Error failure) {
                    if (failure instanceof Error || DetectionEngine.resourceCleanupFailed(failure)) {
                        quarantineVisualDetector(detachVisualDetector(fast), failure);
                    } else {
                        Log.e(TAG, "Could not configure Accessibility detector", failure);
                        main.post(this::deactivateRecognition);
                    }
                }
            });
        } catch (RejectedExecutionException stopping) {
            if (running) throw stopping;
        }
    }

    private void scheduleIdleRetirement() {
        if (idleRetirement != null) main.removeCallbacks(idleRetirement);
        long generation = ++idleGeneration;
        if (!running || productQualificationRoute || settings == null) return;
        long delay = idlePolicy.delayMillis(recognitionActive, censorScreen.eligible() && settings.loadDetectorConfig().getInferenceThreads() >= 4,
                powerSaveEnabled(), SystemClock.uptimeMillis());
        if (delay < 0) return;
        idleRetirement = () -> {
            if (!running || recognitionActive || idleGeneration != generation || worker == null || worker.isShutdown()) return;
            worker.execute(() -> {
                if (!running || recognitionActive || idleGeneration != generation) return;
                inferenceWorker.execute(() -> {
                    if (!running || recognitionActive || idleGeneration != generation) return;
                    retireScreenDetector(true);
                });
                qualityInferenceWorker.execute(() -> {
                    if (!running || recognitionActive || idleGeneration != generation) return;
                    retireScreenDetector(false);
                });
            });
        };
        main.postDelayed(idleRetirement, delay);
    }

    void resetLabScene() {
        // Recognition can stay active across a Lab transition. Clear the camera and
        // tracker with the overlay so the next scene starts from one shared origin.
        captureEpoch.invalidate();
        resetScrollCompensation("lab-boundary");
        if (overlay != null) overlay.clear();
    }

    private void resetScrollCompensation() {
        resetScrollCompensation("scroll-state-reset");
    }

    private void resetScrollCompensation(String reason) {
        nativeImageDecision = null;
        nativeImageTextOnly = false;
        nativeImageOcrReadiness.clear();
        qualityConcurrencyGovernor.resetForDocument();
        invalidateCurrentScene(reason);
        synchronized (sceneLifecycleLock) {
            CaptureCamera.Pose origin = cameraState.reset();
            ObjectTracker current = tracker;
            if (current == null) {
                trackerPose = origin;
            } else {
                synchronized (current) {
                    current.clear();
                    trackerPose = origin;
                }
            }
            invalidateWorldCache(reason);
        }
        // A scroll discontinuity can reset the camera within the same capture
        // epoch. Revoke completed scans that have not yet written their old pose.
        resetTextEvidence();
        screenshotScheduler.clearSettledFrame();
        discardPendingInference();
        clearQualityBackfill();
        lastMotionUptime = 0L;
        lastInferenceUptime = 0L;
        qualitySchedule.reset();
        // screenshotScheduler retains actual dispatch spacing across logical scene changes.
        lastOcrCompletionUptime = 0L;
        if (motionEstimator != null) motionEstimator.reset();
        main.removeCallbacks(settledScrollTrace);
        lastScrollTraceEventUptime = 0L;
        touchInteractionActive = false;
        touchTraceStartedUptime = 0L;
        main.removeCallbacks(settledTextRefresh);
    }

    private void configureAccessibilityCadence(DetectorConfig config) {
        android.accessibilityservice.AccessibilityServiceInfo info = host.getServiceInfo();
        if (info == null) return;
        boolean ultra = config != null && config.getInferenceThreads() >= 4;
        info.notificationTimeout = ultra ? 0L : 16L;
        boolean clientMetadata = Build.VERSION.SDK_INT >= 34
                && !foregroundPackage.isEmpty();
        if (ultra || clientMetadata) info.flags |= android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        else info.flags &= ~android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        if (clientMetadata) info.flags |= android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        host.setServiceInfo(info);
        nativeImageMetadataFlagsActive = clientMetadata;
    }

    

    private void refreshDiagnosticsOverlay() {
        main.post(() -> { if (overlay != null) publishDiagnostics(diagnosticsOverlayText()); });
    }

    /** A delayed frame must not restore diagnostics after visibility was switched off. */
    private void publishDiagnostics(String value) {
        if (overlay != null) overlay.setDiagnostics(settings != null && settings.preferences()
                .getBoolean(DiagnosticsRepository.PREF_OVERLAY, false) ? value : "");
    }

    private String diagnosticsOverlayText() {
        return diagnosticsOverlayText(DiagnosticsRepository.snapshot());
    }

    private String diagnosticsOverlayText(DiagnosticsRepository.Snapshot snapshot) {
        return settings != null && settings.preferences().getBoolean(
                DiagnosticsRepository.PREF_OVERLAY, false)
                ? DiagnosticsRepository.overlayText(snapshot) : "";
    }

    private boolean postPipelineFrame(Runnable action) {
        return pipelineCallbacks.post(callback -> {
            Choreographer.getInstance().postFrameCallback(frameTimeNanos -> callback.run());
            return true;
        }, action);
    }

    private static AccessibilityScenePresenter.Frame presentationFrame(
            String sceneId, Runnable publish, Runnable release) {
        return new AccessibilityScenePresenter.Frame(publish, () -> {
            release.run();
            CensorLabLog.i(TAG, "SCENE_QUEUE_DROP id=" + sceneId + " reason=superseded");
        });
    }

    boolean hasPublishedVisual() {
        AccessibilityScenePresenter owner = scenePresenter;
        return owner != null && owner.hasPublishedVisual();
    }

    private boolean hasPublishedScene() {
        AccessibilityScenePresenter owner = scenePresenter;
        return owner != null && owner.hasPublished();
    }

    AccessibilityScenePresenter createScenePresenter() {
        // Bind to the overlay's looper at activation. A worker can request its display
        // tick directly; only the main callback can adopt and present the pixels.
        if (Looper.myLooper() != main.getLooper()) throw new IllegalStateException("Main display required");
        Choreographer display = Choreographer.getInstance();
        return new AccessibilityScenePresenter(pipelineCallbacks, callback -> {
            display.postFrameCallback(frameTimeNanos -> callback.run());
            return true;
        }, managedAttachment == null ? null : main::post);
    }

    /** Bridges the pure scene state machine to the two inference workers without UI authority. */
    private static final class PendingScrollEvent {
        final AccessibilityEvent event;
        final long sequence, receivedUptime, sourceUptime, captureEpoch, documentEpoch;
        final int windowId;
        final String packageName;
        final ScrollLookupScope scope;
        final boolean resetOnly;
        volatile long startedUptime, resolvedUptime, appliedUptime;
        PendingScrollEvent(AccessibilityEvent event, long sequence, long receivedUptime,
                long captureEpoch, long documentEpoch, int windowId, String packageName,
                long inputGeneration, boolean provisional, boolean resetOnly) {
            this.resetOnly = resetOnly;
            this.event = event;
            this.sequence = sequence;
            this.receivedUptime = receivedUptime;
            long source = event.getEventTime();
            this.sourceUptime = source > 0 && source <= receivedUptime ? source : receivedUptime;
            this.captureEpoch = captureEpoch;
            this.documentEpoch = documentEpoch;
            this.windowId = windowId;
            this.packageName = packageName;
            this.scope = new ScrollLookupScope(captureEpoch, inputGeneration, documentEpoch,
                    windowId, event.getWindowId(), packageName, provisional);
        }
    }

    private static final class QualityInferenceFrame {
        private final CaptureViewport projection;
        private final CaptureTimeReference captureTime;
        private RenderSourceReference renderReference = RenderSourceReference.UNKNOWN;
        private Bitmap sourceFrame;
        private Runnable releaseSource;
        private final long epoch;
        private final long scrollX;
        private final long scrollY;
        private final long motionGeneration;
        private final int sourceWidth;
        private final int sourceHeight;
        private final int inferenceResolution;
        private final long capturedAtUptimeMillis;
        private final long fastSubmissionSequence;
        private final long visualDocumentEpoch;
        private final String scrollSurfaceKey;
        private final long surfaceTelemetryToken;
        private final boolean phaseCertain;
        private final int viewportWidth;
        private final int viewportHeight;
        private final int captureWindowId;
        private final SceneTransactionCoordinator.Scene scene;
        private final AtomicReference<StableFastInput> inputWitness;

        private QualityInferenceFrame(
                Bitmap sourceFrame,
                Runnable releaseSource,
                long epoch,
                long scrollX,
                long scrollY,
                long motionGeneration,
                int sourceWidth,
                int sourceHeight,
                int inferenceResolution,
                CaptureTimeReference captureTime,
                long fastSubmissionSequence,
                long visualDocumentEpoch,
                String scrollSurfaceKey,
                long surfaceTelemetryToken,
                boolean phaseCertain,
                int viewportWidth,
                int viewportHeight,
                int captureWindowId,
                SceneTransactionCoordinator.Scene scene, CaptureViewport projection,
                AtomicReference<StableFastInput> inputWitness) {
            this.inputWitness = inputWitness;
            this.projection = projection;
            this.sourceFrame = sourceFrame;
            this.releaseSource = releaseSource;
            this.epoch = epoch;
            this.scrollX = scrollX;
            this.scrollY = scrollY;
            this.motionGeneration = motionGeneration;
            this.sourceWidth = sourceWidth;
            this.sourceHeight = sourceHeight;
            this.inferenceResolution = inferenceResolution;
            this.captureTime = captureTime;
            this.capturedAtUptimeMillis = captureTime.reportedUptimeMillis;
            this.fastSubmissionSequence = fastSubmissionSequence;
            this.visualDocumentEpoch = visualDocumentEpoch;
            this.scrollSurfaceKey = scrollSurfaceKey == null ? "" : scrollSurfaceKey;
            this.surfaceTelemetryToken = surfaceTelemetryToken;
            this.phaseCertain = phaseCertain;
            this.viewportWidth = Math.max(1, viewportWidth);
            this.viewportHeight = Math.max(1, viewportHeight);
            this.captureWindowId = captureWindowId;
            this.scene = scene;
        }

        private void releasePixels() {
            Runnable retiringSource = releaseSource;
            sourceFrame = null;
            releaseSource = null;
            if (retiringSource != null) retiringSource.run();
        }
    }

    private static final class InferenceFrame {
        // A slower quality pass needs this screenshot's verification even after
        // the next FAST completion. Share no bitmap or track state across workers.
        private final AtomicReference<StableFastInput> inputWitness = new AtomicReference<>();
        private final int[] settledInput;
        private final CaptureViewport projection;
        private Bitmap frame;
        private final long epoch;
        private final long scrollX;
        private final long scrollY;
        private final long motionGeneration;
        private final int sourceWidth;
        private final int sourceHeight;
        private final boolean retainedSourceFrame;
        private final boolean continuousMotionInference;
        /** Request-time ownership, assigned before admission to the inference worker. */
        private boolean labCensorFrame;
        /** Request start retained for legacy metrics; not the pixel-capture or receipt time. */
        private final long capturedAtUptimeMillis;
        private final CaptureCamera.Request request;
        private final long screenshotUptimeMillis;
        private final CaptureTimeReference captureTime;
        private final long visualDocumentEpoch;
        private final String scrollSurfaceKey;
        private final long fastSubmissionSequence;
        private final int captureWindowId;
        private final SceneTransactionCoordinator.Scene scene;
        private FastPriorityInferenceGate.FastDemand fastDemand;

        private InferenceFrame(
                Bitmap frame,
                CaptureCamera.Request request,
                long scrollX,
                long scrollY,
                long motionGeneration,
                int sourceWidth,
                int sourceHeight,
                boolean retainedSourceFrame,
                boolean continuousMotionInference,
                CaptureTimeReference captureTime,
                String scrollSurfaceKey,
                long fastSubmissionSequence,
                SceneTransactionCoordinator.Scene scene, CaptureViewport projection, int[] settledInput) {
            this.settledInput = settledInput;
            this.projection = projection;
            this.frame = frame;
            this.request = request;
            this.epoch = request.epoch();
            this.scrollX = scrollX;
            this.scrollY = scrollY;
            this.motionGeneration = motionGeneration;
            this.sourceWidth = sourceWidth;
            this.sourceHeight = sourceHeight;
            this.retainedSourceFrame = retainedSourceFrame;
            this.continuousMotionInference = continuousMotionInference;
            this.capturedAtUptimeMillis = request.admittedAt();
            this.captureTime = captureTime;
            this.screenshotUptimeMillis = captureTime.reportedUptimeMillis;
            this.visualDocumentEpoch = request.document();
            this.scrollSurfaceKey = scrollSurfaceKey == null ? "" : scrollSurfaceKey;
            this.fastSubmissionSequence = fastSubmissionSequence;
            this.captureWindowId = request.window();
            this.scene = scene;
        }

        private Bitmap detachFrame() {
            Bitmap detached = frame;
            frame = null;
            return projection.alignEffect(detached);
        }

        private void recycle(InferenceBitmapPreparer.ModelRaster raster) {
            try {
                if (fastDemand != null) fastDemand.close();
            } finally {
                fastDemand = null;
                Bitmap owned = frame;
                frame = null;
                if (owned != null) raster.release(owned);
            }
        }
    }

    /** Main-thread display metadata only: deliberately owns no pixels or live tracker objects. */
    private static final class DisplayedQualityBasis {
        final LateQualityPresentationGate.Stamp stamp;
        final boolean phaseCertain;
        final List<TrackedObject> tracks;
        final List<Detection> baseRegions;
        final RenderSourceReference renderReference;
        final OverlayController owner;

        DisplayedQualityBasis(OverlayController owner, LateQualityPresentationGate.Stamp stamp, boolean phaseCertain,
                List<TrackedObject> tracks, List<Detection> baseRegions,
                RenderSourceReference renderReference) {
            this.owner = owner;
            this.stamp = stamp;
            this.phaseCertain = phaseCertain;
            this.renderReference = renderReference;
            List<TrackedObject> copies = new ArrayList<>();
            for (TrackedObject track : tracks) copies.add(track.snapshot());
            this.tracks = Collections.unmodifiableList(copies);
            this.baseRegions = ContentSpaceRegionCache.retainSnapshot(baseRegions);
        }
    }

    /** Immutable world-space quality evidence waiting for any compatible later fast publication. */
    private static final class LateQualityPresentation {
        private final AtomicBoolean immediatelyPresented = new AtomicBoolean();
        private final AtomicBoolean fastPresented = new AtomicBoolean();
        private final List<QualityBackfillCoordinator.BackfillRegion> worldRegions;
        private final long captureEpoch;
        private final long documentEpoch;
        private final String surfaceKey;
        private final long surfaceTelemetryToken;
        private final long motionGeneration;
        private final long fastSubmissionSequence;
        private final long scrollX;
        private final long scrollY;
        private final int sourceWidth;
        private final int sourceHeight;
        private final int viewportWidth;
        private final int viewportHeight;
        private final long readyAtUptime;
        private final RenderSourceReference renderReference;
        private final long capturedAtUptime;
        private final int captureWindowId;

        private final CaptureViewport projection;

        private LateQualityPresentation(
                QualityInferenceFrame source,
                List<QualityBackfillCoordinator.BackfillRegion> worldRegions,
                long readyAtUptime) {
            this.projection = source.projection;
            this.worldRegions = Collections.unmodifiableList(new ArrayList<>(worldRegions));
            captureEpoch = source.epoch;
            documentEpoch = source.visualDocumentEpoch;
            surfaceKey = source.scrollSurfaceKey;
            surfaceTelemetryToken = source.surfaceTelemetryToken;
            motionGeneration = source.motionGeneration;
            fastSubmissionSequence = source.fastSubmissionSequence;
            scrollX = source.scrollX;
            scrollY = source.scrollY;
            sourceWidth = source.sourceWidth;
            sourceHeight = source.sourceHeight;
            viewportWidth = source.viewportWidth;
            viewportHeight = source.viewportHeight;
            this.readyAtUptime = Math.max(0L, readyAtUptime);
            this.renderReference = source.renderReference;
            this.capturedAtUptime = source.capturedAtUptimeMillis;
            this.captureWindowId = source.captureWindowId;
            this.phaseCertain = source.phaseCertain;
        }

        private final boolean phaseCertain;

        private LateQualityPresentationGate.Stamp stamp() {
            return new LateQualityPresentationGate.Stamp(fastSubmissionSequence, captureEpoch,
                    documentEpoch, surfaceKey, surfaceTelemetryToken, motionGeneration,
                    scrollX, scrollY, sourceWidth, sourceHeight, viewportWidth, viewportHeight,
                    captureWindowId, surfaceKey.isEmpty(), projection);
        }

        private List<Detection> additionalCoverage(long cameraX, long cameraY, List<TrackedObject> live,
                List<Detection> cached) {
            // The admission gate already matched the receiver's source and viewport dimensions.
            return QualityPresentationAligner.additional(worldRegions, renderReference, cameraX, cameraY,
                    sourceWidth, sourceHeight, viewportWidth, viewportHeight, live, cached);
        }

        private Match matchFast(
                long consumerFastSequence,
                long consumerEpoch,
                long consumerDocumentEpoch,
                String consumerSurfaceKey,
                long consumerSurfaceTelemetryToken,
                long consumerMotionGeneration,
                long consumerCameraX,
                long consumerCameraY,
                int consumerSourceWidth,
                int consumerSourceHeight,
                int consumerViewportWidth,
                int consumerViewportHeight,
                int consumerWindowId, CaptureViewport consumerProjection) {
            LateQualityPresentationGate.Decision decision =
                    LateQualityPresentationGate.decide(
                            stamp(),
                            new LateQualityPresentationGate.Stamp(
                                    consumerFastSequence, consumerEpoch, consumerDocumentEpoch,
                                    consumerSurfaceKey, consumerSurfaceTelemetryToken,
                                    consumerMotionGeneration, consumerCameraX, consumerCameraY,
                                    consumerSourceWidth, consumerSourceHeight,
                                    consumerViewportWidth, consumerViewportHeight, consumerWindowId,
                                    consumerSurfaceKey == null || consumerSurfaceKey.isEmpty(), consumerProjection),
                            phaseCertain, capturedAtUptime, SystemClock.uptimeMillis(),
                            QualityBackfillCoordinator.DEFAULT_MAX_AGE_MS);
            if (decision == LateQualityPresentationGate.Decision.MATCH) return Match.MATCH;
            if (decision == LateQualityPresentationGate.Decision.WAIT_FOR_NEXT_FAST) {
                return Match.WAIT_FOR_NEXT_FAST;
            }
            return Match.STALE;
        }

        private enum Match { MATCH, WAIT_FOR_NEXT_FAST, STALE }
    }

    private static final class VisualGeometryDelta {
        private final int matched;
        private final int changed;
        private final int maxCenterDeltaPx;
        private final int maxSizeDeltaPx;

        private VisualGeometryDelta(
                int matched,
                int changed,
                int maxCenterDeltaPx,
                int maxSizeDeltaPx) {
            this.matched = matched;
            this.changed = changed;
            this.maxCenterDeltaPx = maxCenterDeltaPx;
            this.maxSizeDeltaPx = maxSizeDeltaPx;
        }
    }

    private static final class ScrollPosition {
        final long scrollX;
        final long scrollY;

        ScrollPosition(long scrollX, long scrollY) {
            this.scrollX = scrollX;
            this.scrollY = scrollY;
        }
    }

    private static final class TextDetectionSnapshot {
        InferenceScrollReprojector.TextSource source() {
            return detections.isEmpty() ? null : new InferenceScrollReprojector.TextSource(
                    detections, width, height, scrollX, scrollY);
        }

        private static final TextDetectionSnapshot EMPTY = new TextDetectionSnapshot(
                Collections.emptyList(), 1, 1, 0L, 0L, 0L);
        private final List<Detection> detections;
        private final int width;
        private final int height;
        private final long scrollX;
        private final long scrollY;
        private final long capturedAtUptimeMillis;
        private final long epoch, sceneGeneration;
        private final TextSmutConfig config;

        private TextDetectionSnapshot(
                List<Detection> detections,
                int width,
                int height,
                long scrollX,
                long scrollY,
                long capturedAtUptimeMillis) {
            this(detections, width, height, scrollX, scrollY, capturedAtUptimeMillis,
                    Long.MIN_VALUE, Long.MIN_VALUE, null);
        }

        private TextDetectionSnapshot(
                List<Detection> detections,
                int width,
                int height,
                long scrollX,
                long scrollY,
                long capturedAtUptimeMillis,
                long epoch,
                long sceneGeneration,
                TextSmutConfig config) {
            this.detections = detections == null ? Collections.emptyList() : detections;
            this.width = Math.max(1, width);
            this.height = Math.max(1, height);
            this.scrollX = scrollX;
            this.scrollY = scrollY;
            this.capturedAtUptimeMillis = Math.max(0L, capturedAtUptimeMillis);
            this.epoch = epoch;
            this.sceneGeneration = sceneGeneration;
            this.config = config;
        }
    }

    /** Park only a legacy shell with no native window history and no accepted effect left. */
    ScreenshotAccessibilityService.LegacyParking parkLegacy() {
        if (!running || legacyParked || managedAttachment != null || productQualificationRoute
                || recognitionActive || legacyCaptureWindowAttempted || overlay != null
                || pipelineCallbacks.failed()
                || hardcoreSettingsGuard == null || !hardcoreSettingsGuard.canParkLegacy()
                || subliminalOverlay == null || !subliminalOverlay.canParkLegacy()
                || PopupStormManager.physicalResourcesOccupied())
            return ScreenshotAccessibilityService.LegacyParking.BLOCKED;
        cancelTimerTick();
        if (idleRetirement != null) main.removeCallbacks(idleRetirement);
        if (nativeScreenshotRequests.outstanding() != 0 || screenshotOcrRequests.outstanding() != 0
                || pipelineCallbacks.outstanding() != 0 || hasPendingScrollLookup()) {
            scheduleTimerTick(1_000L);
            return ScreenshotAccessibilityService.LegacyParking.BUSY;
        }
        detachLaunchBlocks();
        legacyParked = true;
        running = false;
        return ScreenshotAccessibilityService.LegacyParking.PARKED;
    }

    void resumeParkedLegacy() {
        if (!legacyParked) return;
        legacyParked = false;
        running = true;
        if (legacySettingsChangedWhileParked) {
            legacySettingsChangedWhileParked = false;
            reloadSettings();
        }
        refreshCensorScreen(null);
    }

    void destroyLegacy() {
        detachLaunchBlocks();
        requireLegacyCleanupMain();
        if (legacyCloseStarted) return;
        legacyCloseStarted = true;
        if (!deviceInitialized) return;
        running = false;
        captureEpoch.endActivation();
        if (censorInstance == this) censorInstance = null;
        if (hardcoreSettingsGuard != null) hardcoreSettingsGuard.seal();

        idleGeneration++;
        if (idleRetirement != null) main.removeCallbacks(idleRetirement);
        if (powerReceiverRegistered) disposeLegacy(() -> {
            host.unregisterReceiver(powerReceiver);
            powerReceiverRegistered = false;
        });
        if (labCensorSubscription != null) disposeLegacy(() -> {
            labCensorSubscription.close();
            labCensorSubscription = null;
        });
        if (settings != null) disposeLegacy(() ->
                settings.preferences().unregisterOnSharedPreferenceChangeListener(listener));
        if (!legacyParked) {
            com.subhub.app.appmode.ForegroundAppState.clear();
            disposeLegacy(() -> accountForegroundUsage(System.currentTimeMillis()));
            disposeLegacy(this::durationChanged);
        }
        nativeImageQualityOutputHook = null;
        if (Build.VERSION.SDK_INT >= 34) closeNativeImageSizeReader();

        disposeLegacy(screenshotScheduler::stop);
        if (scrollLookup != null) disposeLegacy(scrollLookup::close);
        if (scrollLookupWorker != null) disposeLegacy(scrollLookupWorker::shutdown);
        cancelTimerTick();
        disposeLegacy(this::deactivateRecognition);
        disposeLegacy(this::stopExperimentalAnchorSampler);
        if (scenePresenter != null) {
            AccessibilityScenePresenter retired = scenePresenter;
            scenePresenter = null;
            disposeLegacy(retired::close);
        }
        if (overlay != null) {
            OverlayController retired = overlay;
            overlay = null;
            disposeLegacy(() -> retireOverlay(retired));
        }
        disposeLegacy(() -> syncPopupParticipation(false));

        disposeLegacy(this::retireTextWorker);
        // End the last visual producer before dropping frame mailboxes. The accepted screenshot
        // callback/bitmap releases keep their lane until Android and QUALITY have returned.
        disposeLegacy(this::retireVisualWorkers);
        disposeLegacy(() -> nativeScreenshotRequests.seal(this::retireLegacyCaptureWorker));
        disposeLegacy(() -> screenshotOcrRequests.seal(() -> {
            if (ocrWorker != null) ocrWorker.shutdown();
        }));
        OcrTextSmutDetector ocr = screenshotText;
        screenshotText = null;
        disposeLegacy(() -> closeOcrDetector(ocr));

        if (hardcoreSettingsGuard != null) disposeLegacy(() -> {
            if (!main.post(() -> disposeLegacy(hardcoreSettingsGuard::closeFromFreshMainQueue)))
                throw new IllegalStateException("Hardcore window cleanup dispatch refused");
        });
        if (subliminalOverlay != null) disposeLegacy(subliminalOverlay::close);
        main.removeCallbacks(settledHardcoreGuardRefresh);
        main.removeCallbacks(settledTextRefresh);
        main.removeCallbacks(contentTextRefresh);
        main.removeCallbacks(staleAccessibilityTextExpiry);
        main.removeCallbacks(staleOcrTextExpiry);
        main.removeCallbacks(settledScrollTrace);
        hardcoreGuardRefreshQueued.set(false);
        contentTextRefreshScheduled.set(false);
        dwellTracker.clear();
        if (!legacyParked) tapTracker.clear();
        recognitionActive = false;
    }

    /** Actual return of the ordinary Accessibility pipeline and its owned effects. */
    boolean legacyCoreResourcesDrained() {
        requireLegacyCleanupMain();
        if (!legacyCloseStarted) return false;
        if (!deviceInitialized) return true;
        if (legacyCloseFailed || screenRetirementFailed || pipelineCallbacks.failed()
                || !legacyCaptureCleanupReturned || !visualRetirement.drained() || !textWorkerRetired()
                || (Build.VERSION.SDK_INT >= 34 && nativeImageSizeReader != null && !nativeImageSizeReader.managedResourcesDrained())
                || !nativeScreenshotRequests.drained() || !screenshotOcrRequests.drained()
                || (scrollLookup != null && !scrollLookup.drained())) return false;
        if (!diagnosticCaptureRetired()) return false;
        if (!retiredOverlaysDrained()) return false;
        for (OcrTextSmutDetector retired : retiredOcr) if (!retired.managedResourcesDrained()) return false;
        if (hardcoreSettingsGuard != null && !hardcoreSettingsGuard.managedResourcesDrained()) return false;
        if (subliminalOverlay != null && !subliminalOverlay.managedResourcesDrained()) return false;
        if (legacyPopups != null && !legacyPopups.independentResourcesDrained()) return false;
        for (ScheduledExecutorService lane : ownedWorkerLanes) if (!lane.isTerminated()) return false;
        if (!legacyCallbacksSealed) {
            // No worker may need to post a last cleanup continuation after this point.
            if (pipelineCallbacks.outstanding() != 0) return false;
            legacyCallbacksSealed = true;
            pipelineCallbacks.seal(() -> {});
        }
        return pipelineCallbacks.drained() && !legacyCloseFailed;
    }

    private boolean diagnosticCaptureRetired() {
        return (preparedFrameRecorder == null || preparedFrameRecorder.terminated())
                && (chromeGeometryProbe == null || chromeGeometryProbe.terminated());
    }

    private void retireLegacyCaptureWorker() {
        ScheduledExecutorService capture = worker;
        Runnable release = () -> {
            try {
                disposeLegacy(() -> {
                    if (motionEstimator != null) motionEstimator.close();
                    motionEstimator = null;
                });
                disposeLegacy(windowReadback::clear);
                disposeLegacy(fastRaster::clear);
                if (preparedFrameRecorder != null) disposeLegacy(preparedFrameRecorder::close);
                if (chromeGeometryProbe != null) disposeLegacy(chromeGeometryProbe::close);
                legacyCaptureCleanupReturned = true;
            } finally {
                if (capture != null) disposeLegacy(capture::shutdown);
            }
        };
        if (capture == null) release.run(); else capture.execute(release);
    }

    private void disposeLegacy(Runnable cleanup) {
        try { cleanup.run(); }
        catch (RuntimeException | Error failure) {
            legacyCloseFailed = true;
            DiagnosticsRepository.fail(DIAGNOSTICS_MODE, failure);
            Log.e(TAG, "Legacy Accessibility cleanup could not be confirmed", failure);
        }
    }

    private static void requireLegacyCleanupMain() {
        if (Looper.myLooper() != Looper.getMainLooper())
            throw new IllegalStateException("Legacy Accessibility cleanup requires main");
    }
}
