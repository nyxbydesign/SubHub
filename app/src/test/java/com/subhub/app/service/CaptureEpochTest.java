package com.subhub.app.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.view.accessibility.AccessibilityEvent;

import com.subhub.app.censor.android.NativeImageSizeOcrReadiness;
import com.subhub.app.diagnostics.CensorLabCensorSession;
import com.subhub.app.detection.DetectionPreset;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.text.TextSmutConfig;

import org.junit.Test;

public final class CaptureEpochTest {
    @Test public void foregroundTransitionRejectsAnInFlightFrame() {
        CaptureEpoch epoch = new CaptureEpoch();
        long inFlight = epoch.token();
        assertTrue(epoch.accepts(inFlight, true, true));

        epoch.invalidate();

        assertFalse(epoch.accepts(inFlight, true, true));
        assertTrue(epoch.accepts(epoch.token(), true, true));
    }

    @Test public void inactiveCaptureNeverAcceptsAResult() {
        CaptureEpoch epoch = new CaptureEpoch();
        assertFalse(epoch.accepts(epoch.token(), false, true));
        assertFalse(epoch.accepts(epoch.token(), true, false));
    }

    @Test public void recordingChangesFenceQueuedCapturesBeforeMainReconciles() {
        var epoch = new CaptureEpoch();
        epoch.beginActivation();
        long normal = epoch.token();
        assertTrue(epoch.allowsNormalEffects(normal));
        long recorded;
        try (var lease = CensorLabCensorSession.acquire()) {
            assertFalse(epoch.accepts(normal, true, true));
            assertFalse(epoch.allowsNormalEffects(normal));
            epoch.invalidate(); // Foreground switches cannot adopt a pending Lab session.
            assertFalse(epoch.recordingCurrent());
            assertFalse(epoch.accepts(epoch.token(), true, true));
            epoch.afterRecordingReset(CensorLabCensorSession.stamp());
            recorded = epoch.token();
            assertTrue(epoch.accepts(recorded, true, true));
            assertFalse(epoch.allowsNormalEffects(recorded));
        }
        assertFalse(epoch.accepts(recorded, true, true));
        assertFalse(epoch.allowsNormalEffects(recorded));
        epoch.afterRecordingReset(CensorLabCensorSession.stamp());
        assertTrue(epoch.accepts(epoch.token(), true, true));
        assertTrue(epoch.allowsNormalEffects(epoch.token()));
        assertFalse(epoch.allowsNormalEffects(normal));
        assertFalse(epoch.allowsNormalEffects(recorded));
    }

    @Test public void recordingThatStartsAndEndsDuringOneReadCannotRestoreOldAuthority() {
        var epoch = new CaptureEpoch();
        long old = epoch.token();
        var before = CensorLabCensorSession.stamp();
        try (var lease = CensorLabCensorSession.acquire()) {
            var connected = new CaptureEpoch();
            assertTrue(connected.accepts(connected.token(), true, true));
            assertFalse(connected.allowsNormalEffects(connected.token()));
        }
        assertFalse(epoch.accepts(old, true, true));
        assertFalse(epoch.allowsNormalEffects(old));
        epoch.afterRecordingReset(before);
        assertFalse(epoch.recordingCurrent());
        assertFalse(epoch.allowsNormalEffects(epoch.token()));
        epoch.afterRecordingReset(CensorLabCensorSession.stamp());
        assertTrue(epoch.allowsNormalEffects(epoch.token()));
    }

    @Test public void captureCadencePreservesForegroundResponsivenessAcrossPresets() {
        DetectorConfig low = DetectionPreset.LOW.applyTo(DetectorConfig.builder()).build();
        DetectorConfig medium = DetectionPreset.MEDIUM.applyTo(DetectorConfig.builder()).build();
        DetectorConfig high = DetectionPreset.HIGH.applyTo(DetectorConfig.builder()).build();

        assertEquals(300L, AccessibilityLegacyPipeline.captureDelayMs(low));
        assertEquals(240L, AccessibilityLegacyPipeline.captureDelayMs(medium));
        assertEquals(180L, AccessibilityLegacyPipeline.captureDelayMs(high));
        assertEquals(334L, AccessibilityCaptureScheduler.PLATFORM_INTERVAL_MS);
    }

    @Test public void settledCaptureHonorsMotionAndPlatformGates() {
        assertEquals(130L, AccessibilityLegacyPipeline.settledCaptureDelayMs(
                1_000L, 1_000L, 500L));
        assertEquals(234L, AccessibilityLegacyPipeline.settledCaptureDelayMs(
                1_000L, 700L, 900L));
        assertEquals(0L, AccessibilityLegacyPipeline.settledCaptureDelayMs(
                1_000L, 800L, 600L));
    }

    @Test public void mediumAndHighKeepFastInferenceAliveDuringMotion() {
        DetectorConfig high = DetectorConfig.builder().inferenceThreads(3).build();
        DetectorConfig ultra = DetectorConfig.builder().inferenceThreads(4).build();

        assertFalse(AccessibilityLegacyPipeline.usesContinuousMotionInference(DetectorConfig.builder().inferenceThreads(2).build()));
        assertTrue(AccessibilityLegacyPipeline.usesContinuousMotionInference(high));
        assertTrue(AccessibilityLegacyPipeline.usesContinuousMotionInference(ultra));
    }

    @Test public void ultraKeepsFastFramesCompactBeforeQualityIsReady() {
        DetectorConfig ultra = DetectorConfig.builder()
                .inferenceThreads(4).inferenceResolution(512).build();

        assertEquals(320, AccessibilityLegacyPipeline.fastInferenceFrameResolution(
                ultra, true, false));
        assertEquals(512, AccessibilityLegacyPipeline.fastInferenceFrameResolution(
                ultra, false, false));
        assertEquals(512, AccessibilityLegacyPipeline.fastInferenceFrameResolution(
                ultra, true, true));
    }

    @Test public void qualityBudgetMustFitBeforeTheNextFastCapture() {
        assertEquals(160L, QualitySchedule.executionBudgetMs(0L));
        assertEquals(176L, QualitySchedule.executionBudgetMs(160L));
        assertEquals(516L, QualitySchedule.executionBudgetMs(500L));
        assertEquals(600L, QualitySchedule.executionBudgetMs(1_000L));
        assertEquals(300L, QualitySchedule.reservationWindowMs(0L));
        assertEquals(564L, QualitySchedule.reservationWindowMs(500L));
        assertEquals(648L, QualitySchedule.reservationWindowMs(1_000L));
        assertEquals(134L, QualitySchedule.availableSlackMs(
                1_000L, 1_200L));
        assertEquals(0L, QualitySchedule.availableSlackMs(
                1_000L, 1_700L));
    }

    @Test public void singlePassStillHasADeadlineAndCannotRequestDetail() {
        for (boolean settled : new boolean[]{true, false}) {
            var mode = AccessibilityLegacyPipeline.scenePresentationMode(false, settled);
            assertEquals(SceneTransactionCoordinator.Mode.SINGLE_PASS, mode);
            var fixed = AccessibilityLegacyPipeline.stageScene(1, 42, 3, 140, 100, mode, true, false);
            assertFalse(fixed.qualityExpected);
            assertTrue(fixed.canResumeAfterQuality(150));
            assertFalse(fixed.canResumeAfterQuality(fixed.visibleDeadlineUptimeMillis + 1));
            assertTrue(fixed.acceptsMotion(3));
            assertFalse(fixed.acceptsMotion(4));
            var text = AccessibilityLegacyPipeline.stageScene(1, 43, 3, 140, 100, mode, false, true);
            assertTrue(text.acceptsMotion(4));
            assertFalse(text.qualityExpected);
        }
    }

    @Test public void visibleSceneNeverWaitsForOptionalQuality() {
        assertEquals(SceneTransactionCoordinator.Mode.ACTIVE_FAST,
                AccessibilityLegacyPipeline.scenePresentationMode(true, false));
        assertEquals(SceneTransactionCoordinator.Mode.SETTLED_FAST_ONLY,
                AccessibilityLegacyPipeline.scenePresentationMode(true, true));
    }

    @Test public void stuckQualityOpensABoundedCircuitBreaker() {
        assertFalse(AccessibilityLegacyPipeline.qualityCircuitAllows(1_000L, 31_000L));
        assertTrue(AccessibilityLegacyPipeline.qualityCircuitAllows(31_000L, 31_000L));
    }

    @Test public void warmFastProviderSelectionFollowsTheTransitionIntoDetail() {
        DetectorConfig low = DetectionPreset.LOW.applyTo(DetectorConfig.builder()).build();
        DetectorConfig medium = DetectionPreset.MEDIUM.applyTo(DetectorConfig.builder()).build();
        DetectorConfig high = DetectionPreset.HIGH.applyTo(DetectorConfig.builder()).build();
        DetectorConfig off = high.toBuilder().enabledCategories(java.util.Collections.emptySet()).build();
        assertTrue(AccessibilityLegacyPipeline.needsCpuForDetail(null, medium, "uninitialized"));
        assertTrue(AccessibilityLegacyPipeline.needsCpuForDetail(low, high, "NNAPI"));
        assertTrue(AccessibilityLegacyPipeline.needsCpuForDetail(low, medium, "XNNPACK"));
        assertTrue(AccessibilityLegacyPipeline.needsCpuForDetail(off, medium, "NNAPI"));
        assertFalse(AccessibilityLegacyPipeline.needsCpuForDetail(low, medium, "CPU"));
        assertFalse(AccessibilityLegacyPipeline.needsCpuForDetail(medium, low, "NNAPI"));
        assertFalse(AccessibilityLegacyPipeline.needsCpuForDetail(medium, off, "NNAPI"));
        // CPU setup failed and the cold fallback selected NNAPI. Reloads must not keep retrying.
        assertFalse(AccessibilityLegacyPipeline.needsCpuForDetail(medium, high, "NNAPI"));
        assertFalse(AccessibilityLegacyPipeline.needsCpuForDetail(high, high.toBuilder().build(), "NNAPI"));
    }

    @Test public void backgroundQualityRequiresTheCpuAndNnapiProviderPair() {
        assertTrue(AccessibilityLegacyPipeline.supportsQualityPair("CPU", "NNAPI"));
        assertFalse(AccessibilityLegacyPipeline.supportsQualityPair("CPU", "CPU"));
        assertFalse(AccessibilityLegacyPipeline.supportsQualityPair("CPU", "XNNPACK"));
        assertFalse(AccessibilityLegacyPipeline.supportsQualityPair("NNAPI", "NNAPI"));
    }

    @Test public void portraitFastInputKeepsLongEdgeAndRoundsShortEdgeToModelStride() {
        int[] portrait = ScreenshotAccessibilityService.rectangularFastInputShape(
                1_344, 2_992, 320);
        int[] landscape = ScreenshotAccessibilityService.rectangularFastInputShape(
                2_992, 1_344, 320);

        assertEquals(160, portrait[0]);
        assertEquals(320, portrait[1]);
        assertEquals(320, landscape[0]);
        assertEquals(160, landscape[1]);
    }

    @Test public void nearSquareFastInputKeepsTheStableSquarePath() {
        assertEquals(null, ScreenshotAccessibilityService.rectangularFastInputShape(
                1_200, 1_000, 320));
    }

    @Test public void lowResolutionFastInputNeverUpscalesToTheUltraShape() {
        int[] low = ScreenshotAccessibilityService.rectangularFastInputShape(
                1_344, 2_992, 224);
        assertEquals(128, low[0]);
        assertEquals(224, low[1]);
        assertTrue((long) low[0] * low[1] < 224L * 224L);
    }

    @Test public void backfillTransformTokenChangesOnlyWithGeometry() {
        long portrait = AccessibilityLegacyPipeline.backfillTransformToken(
                1_344, 2_992, 1_344, 2_992, CaptureViewport.FULL);
        assertEquals(portrait, AccessibilityLegacyPipeline.backfillTransformToken(
                1_344, 2_992, 1_344, 2_992, CaptureViewport.FULL));
        assertFalse(portrait == AccessibilityLegacyPipeline.backfillTransformToken(
                2_992, 1_344, 2_992, 1_344, CaptureViewport.FULL));
        long top = AccessibilityLegacyPipeline.backfillTransformToken(
                1080, 1800, 1080, 2400, new CaptureViewport(0, 0, 1080, 1800, 1080, 2400));
        assertFalse(top == AccessibilityLegacyPipeline.backfillTransformToken(
                1080, 1800, 1080, 2400, new CaptureViewport(0, 400, 1080, 1800, 1080, 2400)));
    }

    @Test public void ultraNeverRunsCompetingScreenshotMotion() {
        DetectorConfig ultra = DetectorConfig.builder().inferenceThreads(4).build();

        assertFalse(AccessibilityLegacyPipeline.shouldEstimateFrameMotion(
                ultra, 10_000L, 0L));
        assertFalse(AccessibilityLegacyPipeline.shouldEstimateFrameMotion(
                ultra, 10_000L, 9_000L));
    }

    @Test public void slowerPresetUsesFrameMotionOnlyWithoutRecentAccessibilitySignal() {
        DetectorConfig balanced = DetectorConfig.builder().inferenceThreads(3).build();

        assertTrue(AccessibilityLegacyPipeline.shouldEstimateFrameMotion(
                balanced, 10_000L, 0L));
        assertFalse(AccessibilityLegacyPipeline.shouldEstimateFrameMotion(
                balanced, 10_000L, 9_500L));
        assertTrue(AccessibilityLegacyPipeline.shouldEstimateFrameMotion(
                balanced, 10_000L, 9_000L));
    }

    @Test public void textScanMustMatchCurrentMotionGeneration() {
        assertTrue(AccessibilityLegacyPipeline.shouldPublishTextScan(
                12L, 12L, 40L, 80L, 40L, 80L));
        assertFalse(AccessibilityLegacyPipeline.shouldPublishTextScan(
                12L, 13L, 40L, 80L, 40L, 80L));
        assertFalse(AccessibilityLegacyPipeline.shouldPublishTextScan(
                12L, 12L, 40L, 80L, 40L, 120L));
    }

    @Test public void postScrollTextScanDropsMissesAndRetriesAfterSettle() {
        assertFalse(AccessibilityLegacyPipeline.shouldBridgeTextMisses(
                10_500L, 10_000L, 0L));
        assertTrue(AccessibilityLegacyPipeline.shouldBridgeTextMisses(
                10_900L, 10_000L, 0L));
        assertFalse(AccessibilityLegacyPipeline.shouldBridgeTextMisses(
                10_900L, 9_000L, 10_400L));
        assertTrue(AccessibilityLegacyPipeline.shouldBridgeTextMisses(
                10_900L, 9_000L, 9_500L));
        assertEquals(190L,
                AccessibilityLegacyPipeline.textRefreshDelayAfterMotion(10_050L, 10_000L));
        assertEquals(0L,
                AccessibilityLegacyPipeline.textRefreshDelayAfterMotion(10_250L, 10_000L));
        assertEquals(190L, AccessibilityLegacyPipeline.textScanStartDelayMs(
                10_050L, 10_000L, 20_000L, 19_000L));
        assertEquals(80L, AccessibilityLegacyPipeline.textScanStartDelayMs(
                10_250L, 10_000L, 20_000L, 19_960L));
        assertEquals(0L, AccessibilityLegacyPipeline.textScanStartDelayMs(
                10_250L, 10_000L, 20_000L, 19_800L));
    }

    @Test public void textRefreshIgnoresStateOnlyAccessibilityChurn() {
        assertTrue(AccessibilityLegacyPipeline.isTextRelevantContentChange(
                AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED));
        assertTrue(AccessibilityLegacyPipeline.isTextRelevantContentChange(
                AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT));
        assertTrue(AccessibilityLegacyPipeline.isTextRelevantContentChange(
                AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE));
        assertFalse(AccessibilityLegacyPipeline.isTextRelevantContentChange(
                AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION));
        assertFalse(AccessibilityLegacyPipeline.isTextRelevantContentChange(
                AccessibilityEvent.CONTENT_CHANGE_TYPE_ENABLED));
    }

    @Test public void accessibilityTextExpiresOnlyAfterANewerViewportInvalidatesIt() {
        assertTrue(NativeTextEvidence.isFresh(
                5_000L, 1_000L, 0L));
        assertTrue(NativeTextEvidence.isFresh(
                5_000L, 4_500L, 4_800L));
        assertTrue(NativeTextEvidence.isFresh(
                5_800L, 4_500L, 4_800L));
        assertFalse(NativeTextEvidence.isFresh(
                5_801L, 4_500L, 4_800L));
        assertFalse(NativeTextEvidence.isFresh(
                5_000L, 1_000L, 3_999L));
        assertFalse(NativeTextEvidence.isFresh(
                500L, 1_000L, 0L));
    }

    @Test public void sameTickInvalidationAndOcrExpireAfterTheirLastFreshMillisecond() {
        assertTrue(NativeTextEvidence.isFresh(2_000, 1_000, 1_000));
        assertFalse(NativeTextEvidence.isFresh(2_001, 1_000, 1_000));
        assertTrue(NativeTextEvidence.isFresh(5_000, 1_000, 999));
        assertTrue(ScreenshotOcr.fresh(6_000, 1_000));
        assertFalse(ScreenshotOcr.fresh(6_001, 1_000));
    }

    @Test public void semanticTextAndOcrAreGatedByPresetCost() {
        DetectorConfig medium = DetectorConfig.builder().inferenceThreads(2).build();
        DetectorConfig high = DetectorConfig.builder().inferenceThreads(3).build();
        DetectorConfig ultra = DetectorConfig.builder().inferenceThreads(4).build();

        assertFalse(AccessibilityLegacyPipeline.usesSemanticTextModel(medium));
        assertTrue(AccessibilityLegacyPipeline.usesSemanticTextModel(high));
        assertTrue(AccessibilityLegacyPipeline.usesSemanticTextModel(ultra));
        assertFalse(AccessibilityLegacyPipeline.usesScreenshotOcr(medium));
        assertFalse(AccessibilityLegacyPipeline.usesScreenshotOcr(high));
        assertTrue(AccessibilityLegacyPipeline.usesScreenshotOcr(ultra));
    }

    @Test public void warmOnlyModelsThatCanClassifyTheSelectedText() {
        var disabled = new TextSmutConfig(false, 1, null);
        var all = new TextSmutConfig(true, 1, null);
        var rules = new TextSmutConfig(true, 1, java.util.Set.of(TextSmutConfig.CATEGORY_FETISH));
        for (int threads = 1; threads <= 4; threads++) {
            var preset = DetectorConfig.builder().inferenceThreads(threads).build();
            assertFalse(AccessibilityLegacyPipeline.warmSemanticText(preset, disabled));
            assertFalse(AccessibilityLegacyPipeline.warmScreenshotOcr(preset, disabled));
            assertFalse(AccessibilityLegacyPipeline.warmSemanticText(preset, rules));
            assertEquals(threads >= 4, AccessibilityLegacyPipeline.warmScreenshotOcr(preset, rules));
            assertEquals(threads >= 3, AccessibilityLegacyPipeline.warmSemanticText(preset, all));
            assertEquals(threads >= 4, AccessibilityLegacyPipeline.warmScreenshotOcr(preset, all));
        }
    }

    @Test public void ocrWaitsForMotionAndUsesShortConfirmationBursts() {
        assertEquals(0L, ScreenshotOcr.delayMs(
                10_000L, 0L, 0L, false));
        assertEquals(3_000L, ScreenshotOcr.delayMs(
                10_000L, 10_000L, 0L, false));
        assertEquals(650L, ScreenshotOcr.delayMs(
                10_000L, 10_000L, 0L, true));
        assertEquals(600L, ScreenshotOcr.delayMs(
                10_000L, 0L, 10_000L, false));
    }

    @Test public void accessibilityTextOwnsNativeCaptionsBeforeOcr() {
        DetectorConfig ultra = DetectorConfig.builder().inferenceThreads(4).build();

        boolean enabled = AccessibilityLegacyPipeline.usesScreenshotOcr(ultra);
        assertFalse(NativeImageSizeOcrReadiness.allowOcr(enabled, true, false, false, false));
        assertTrue(NativeImageSizeOcrReadiness.allowOcr(enabled, true, true, false, false));
        assertTrue(NativeImageSizeOcrReadiness.allowOcr(enabled, true, false, true, false));
        assertFalse(NativeImageSizeOcrReadiness.allowOcr(enabled, true, true, false, true));
        assertFalse(NativeImageSizeOcrReadiness.allowOcr(enabled, true, false, true, true));
        assertFalse(AccessibilityLegacyPipeline.sameOcrViewport(4L, 5L, false));
        assertFalse(AccessibilityLegacyPipeline.sameOcrViewport(5L, 5L, true));
        assertTrue(AccessibilityLegacyPipeline.sameOcrViewport(5L, 5L, false));
    }

    @Test public void ocrSnapshotsExpireInsteadOfFlashingLongAfterTheirViewport() {
        assertTrue(ScreenshotOcr.fresh(5_000L, 1_000L));
        assertFalse(ScreenshotOcr.fresh(6_001L, 1_000L));
        assertFalse(ScreenshotOcr.fresh(500L, 1_000L));
    }

    @Test public void realtimeDetectorKeepsQualitySettingsAtA320PixelInput() {
        DetectorConfig quality = DetectorConfig.builder()
                .inferenceResolution(512)
                .confidenceThreshold(0.18f)
                .inferenceThreads(4)
                .detectionIntervalMs(90L)
                .build();

        DetectorConfig fast = AccessibilityLegacyPipeline.fastDetectorConfig(quality);

        assertEquals(320, fast.getInferenceResolution());
        assertEquals(0L, fast.getDetectionIntervalMs());
        assertEquals(4, fast.getInferenceThreads());
        assertEquals(0.18f, fast.getConfidenceThreshold(), 0.001f);
        assertEquals(512, quality.getInferenceResolution());
    }

    @Test public void accessibilityTrackerDisablesCompetingVelocityPrediction() {
        DetectorConfig configured = DetectionPreset.HIGH.applyTo(
                DetectorConfig.builder()).build();

        DetectorConfig tracker = AccessibilityLegacyPipeline.accessibilityTrackerConfig(configured);

        assertFalse(tracker.isMotionPrediction());
        assertEquals(0f, tracker.getVelocitySmoothing(), 0f);
        assertEquals(0f, tracker.getMaxExtrapolationMs(), 0f);
        assertEquals(configured.getTrackingSmoothing(),
                tracker.getTrackingSmoothing(), 0f);
    }

    @Test public void detailInferenceIsReservedForDistinctHighResolutionPresets() {
        DetectorConfig low = DetectionPreset.LOW.applyTo(DetectorConfig.builder()).build();
        DetectorConfig medium = DetectionPreset.MEDIUM.applyTo(DetectorConfig.builder()).build();
        DetectorConfig high = DetectionPreset.HIGH.applyTo(DetectorConfig.builder()).build();

        assertFalse(AccessibilityLegacyPipeline.supportsDetailInference(low));
        assertFalse(AccessibilityLegacyPipeline.usesContinuousMotionInference(low));
        assertTrue(AccessibilityLegacyPipeline.usesContinuousMotionInference(medium));
        assertTrue(AccessibilityLegacyPipeline.usesContinuousMotionInference(high));
        assertTrue(AccessibilityLegacyPipeline.supportsDetailInference(medium));
        assertTrue(AccessibilityLegacyPipeline.supportsDetailInference(high));
        assertEquals(320, AccessibilityLegacyPipeline.fastInferenceFrameResolution(
                high, true, false));
    }

    @Test public void onlyOrdinaryTextScenesWithoutPixelConsumersCanOmitTheFastBitmap() {
        for (DetectionPreset preset : new DetectionPreset[]{DetectionPreset.LOW, DetectionPreset.MEDIUM, DetectionPreset.HIGH}) {
            DetectorConfig media = preset.applyTo(DetectorConfig.builder()).build();
            DetectorConfig text = media.toBuilder().enabledCategories(java.util.Collections.emptySet()).build();
            assertFalse(AccessibilityLegacyPipeline.requiresFastBitmap(text, false, true, false));
            assertFalse(AccessibilityLegacyPipeline.supportsDetailInference(text));
            assertTrue(AccessibilityLegacyPipeline.requiresFastBitmap(media, false, true, false));
            assertTrue(AccessibilityLegacyPipeline.requiresFastBitmap(text, true, true, false));
            assertTrue(AccessibilityLegacyPipeline.requiresFastBitmap(text, false, false, false));
            assertTrue(AccessibilityLegacyPipeline.requiresFastBitmap(text, false, true, true));
        }
        assertTrue(AccessibilityLegacyPipeline.requiresFastBitmap(null, false, true, false));
    }

    @Test public void qualityRefinementUsesTheFirstPlatformSafeSettledCapture() {
        var schedule = new QualitySchedule(() -> 1L);
        assertFalse(schedule.refinementDue(10_129L, 10_000L, true, false));
        assertTrue(schedule.refinementDue(10_130L, 10_000L, true, false));
        assertTrue(schedule.refinementDue(100L, 0L, false, false));
        assertFalse(schedule.refinementDue(100L, 0L, false, true));
        schedule.completed(1L, 11_000L, 179L);
        assertFalse(schedule.refinementDue(11_499L, 10_000L, true, false));
        assertTrue(schedule.refinementDue(11_500L, 10_000L, true, false));
        schedule.completed(1L, 11_000L, 180L);
        assertFalse(schedule.refinementDue(11_999L, 10_000L, true, false));
        assertTrue(schedule.refinementDue(12_000L, 10_000L, true, false));
        assertFalse(schedule.refinementDue(20_000L, 0L, false, true));
    }

    @Test public void qualityReservationYieldsOnlyAnIdleOrdinaryTick() {
        var schedule = new QualitySchedule(() -> 7);
        schedule.reserve(7, 900);
        assertEquals(1200, schedule.captureHoldUntil(1000, 0, 0, true, false, false));
        assertEquals(1200, schedule.captureHoldUntil(1000, 800, 0, false, false, true));
        assertEquals(0, schedule.captureHoldUntil(1000, 950, 0, true, false, false));
        assertEquals(0, schedule.captureHoldUntil(1200, 0, 0, true, false, false));
        assertEquals(0, schedule.captureHoldUntil(1000, 0, 0, false, false, false));
    }

    @Test public void currentQualityMayRideNextFastAfterOneAcceptedObservation() {
        assertTrue(AccessibilityLegacyPipeline.qualityObservationAccepted(
                QualityBackfillCoordinator.ObservationStatus.ACCEPTED));
        assertTrue(AccessibilityLegacyPipeline.qualityObservationAccepted(
                QualityBackfillCoordinator.ObservationStatus.PROMOTED));
        assertTrue(AccessibilityLegacyPipeline.qualityObservationAccepted(
                QualityBackfillCoordinator.ObservationStatus.REFINED));
        assertFalse(AccessibilityLegacyPipeline.qualityObservationAccepted(
                QualityBackfillCoordinator.ObservationStatus.REJECTED_STALE));
        assertFalse(AccessibilityLegacyPipeline.qualityObservationAccepted(
                QualityBackfillCoordinator.ObservationStatus.REJECTED_FENCE));
        assertFalse(AccessibilityLegacyPipeline.qualityObservationAccepted(
                QualityBackfillCoordinator.ObservationStatus.REJECTED_CLOSED));
    }

    @Test public void sameWindowStateTransitionFencesAProvisionalDocument() {
        assertTrue(AccessibilityLegacyPipeline.shouldInvalidateProvisionalDocument(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, true, 7, 7));
        assertFalse(AccessibilityLegacyPipeline.shouldInvalidateProvisionalDocument(
                AccessibilityEvent.TYPE_WINDOWS_CHANGED, true, 7, 7));
        assertFalse(AccessibilityLegacyPipeline.shouldInvalidateProvisionalDocument(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, false, 7, 7));
        assertFalse(AccessibilityLegacyPipeline.shouldInvalidateProvisionalDocument(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, true, 8, 7));
    }

    @Test public void qualityCacheCannotCrossAMotionGeneration() {
        assertTrue(AccessibilityLegacyPipeline.isQualityCacheGenerationCurrent(12L, 12L));
        assertFalse(AccessibilityLegacyPipeline.isQualityCacheGenerationCurrent(12L, 13L));
        assertFalse(AccessibilityLegacyPipeline.isQualityCacheGenerationCurrent(13L, 12L));
    }

    @Test public void qualityCommitCannotCrossANewerFastSubmission() {
        assertTrue(QualitySchedule.submissionCurrent(
                12L, 12L, 40L, 40L));
        assertFalse(QualitySchedule.submissionCurrent(
                12L, 12L, 40L, 41L));
        assertFalse(QualitySchedule.submissionCurrent(
                12L, 13L, 40L, 40L));
    }

    @Test public void repeatedQualityStillRespectsMotionFastWorkAndTheRealRefreshInterval() {
        var schedule = new QualitySchedule(() -> 1L);
        schedule.completed(1L, 11_000L, 100L);
        assertFalse(schedule.refinementDue(11_129L, 11_000L, true, false));
        assertFalse(schedule.refinementDue(11_250L, 10_000L, true, false));
        assertFalse(schedule.refinementDue(11_500L, 11_400L, true, false));
        assertFalse(schedule.refinementDue(11_500L, 10_000L, true, true));
        assertTrue(schedule.refinementDue(11_500L, 10_000L, true, false));
    }
}
