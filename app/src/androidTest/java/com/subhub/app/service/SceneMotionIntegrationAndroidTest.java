package com.subhub.app.service;

import android.os.SystemClock;
import com.subhub.app.censor.android.CensorScreenState;
import com.subhub.app.censor.android.NativeImageSizeSnapshot;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.BBox;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.ObjectTracker;
import com.subhub.app.detection.TrackedObject;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Constructor;
import android.view.accessibility.AccessibilityEvent;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import org.junit.After;
import static org.junit.Assert.*;

/** Exercise the service-to-coordinator wiring, without connecting or starting capture workers. */
public final class SceneMotionIntegrationAndroidTest {
    private final java.util.List<AccessibilityLegacyPipeline> fixtures = new java.util.ArrayList<>();
    private AccessibilityLegacyPipeline freshPipeline() throws Exception {
        AccessibilityLegacyPipeline pipeline = new AccessibilityLegacyPipeline(new ScreenshotAccessibilityService());
        Field active = AccessibilityLegacyPipeline.class.getDeclaredField("recognitionActive");
        active.setAccessible(true); active.setBoolean(pipeline, true); fixtures.add(pipeline);
        AccessibilityPipelineFixture.set(pipeline, "censorScreen",
                new com.subhub.app.censor.android.CensorScreenState(
                        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().getTargetContext()));
        return pipeline;
    }
    @After public void restoreRecognitionScope() throws Exception {
        for (AccessibilityLegacyPipeline pipeline : fixtures) {
            AccessibilityPipelineFixture.set(pipeline, "recognitionActive", false);
            AccessibilityPipelineFixture.set(pipeline, "running", false);
            // These detached fixtures never enter the service teardown that retires expiry callbacks.
            var queue = (AccessibilityTaskQueues) field(pipeline, "pipelineCallbacks");
            queue.removeCallbacks((Runnable) field(pipeline, "staleOcrTextExpiry"));
            queue.removeCallbacks((Runnable) field(pipeline, "staleAccessibilityTextExpiry"));
        }
        fixtures.clear();
    }

    @Test public void selectedAppSwitchDuringDetailStartupRetiresPixelsButKeepsTheModel() throws Exception {
        var service = freshPipeline();
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var attach = android.content.ContextWrapper.class.getDeclaredMethod(
                "attachBaseContext", android.content.Context.class);
        attach.setAccessible(true);
        var context = instrumentation.getTargetContext();
        String cache = "detail_startup_" + java.util.UUID.randomUUID();
        attach.invoke(field(service, "host"), new android.content.ContextWrapper(context) {
            @Override public android.content.Context getApplicationContext() { return this; }
            @Override public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences("detector_provider_cache".equals(name) ? cache : name, mode);
            }
        });
        var epoch = (CaptureEpoch) field(service, "captureEpoch");
        var screen = (CensorScreenState) field(service, "censorScreen");
        var config = com.subhub.app.detection.DetectionPreset.MEDIUM.applyTo(DetectorConfig.builder()).build();
        var start = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                "scheduleQualityDetectorInitialization", DetectorConfig.class);
        start.setAccessible(true);
        var capture = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        var quality = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        var release = new java.util.concurrent.CountDownLatch(1);
        var seconds = java.util.concurrent.TimeUnit.SECONDS;
        try {
            AccessibilityPipelineFixture.set(service, "worker", capture);
            AccessibilityPipelineFixture.set(service, "qualityInferenceWorker", quality);
            AccessibilityPipelineFixture.set(service, "detectorConfig", config);
            AccessibilityPipelineFixture.set(service, "censorScreenGeneration", screen.generation());
            AccessibilityPipelineFixture.set(service, "running", true);
            var barrier = quality.submit(() -> release.await(10, seconds));
            var activate = new java.util.concurrent.FutureTask<Long>(() -> {
                epoch.beginActivation();
                start.invoke(service, config);
                return epoch.token();
            });
            instrumentation.runOnMainSync(activate);
            long previous = activate.get();
            // The deferred callback must have passed the capture queue before the switch.
            instrumentation.runOnMainSync(() -> {});
            capture.submit(() -> {}).get(5, seconds);
            instrumentation.runOnMainSync(epoch::invalidate);
            assertFalse(epoch.accepts(previous, true, true));
            assertNull(field(service, "detector"));
            release.countDown();
            assertTrue(barrier.get(5, seconds));
            quality.submit(() -> {}).get(15, seconds);
            var model = (com.subhub.app.detection.DetectionEngine) field(service, "detector");
            assertNotNull(model);
            assertNotEquals("uninitialized", model.getActiveProvider());
            assertEquals(config.getInferenceResolution(), model.getInferenceResolution());
            assertFalse(epoch.accepts(previous, true, true));
        } finally {
            release.countDown();
            AccessibilityPipelineFixture.set(service, "running", false);
            capture.shutdown();
            quality.shutdown();
            assertTrue(capture.awaitTermination(5, seconds));
            assertTrue(quality.awaitTermination(15, seconds));
            var model = (com.subhub.app.detection.DetectionEngine) field(service, "detector");
            if (model != null) model.close();
            context.deleteSharedPreferences(cache);
        }
    }

    @Test public void keyedExpiryAndMotionRemoveOnlyTransientCoverageWithoutNewCaptures() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "activeScrollSurfaceKey", "feed");
        ((java.util.concurrent.atomic.AtomicInteger) field(service, "activeApplicationWindowId")).set(7);
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            try (var overlay = new com.subhub.app.overlay.OverlayController(instrumentation.getTargetContext())) {
                AccessibilityPipelineFixture.set(service, "overlay", overlay);
                AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
                for (String action : List.of("expiry", "motion", "navigation", "document")) {
                    AccessibilityPipelineFixture.set(service, "activeScrollSurfaceKey", "feed");
                    exerciseTemporaryCoverage(service, overlay, action);
                }
            } finally {
                AccessibilityPipelineFixture.set(service, "overlay", null);
            }
            return null;
        });
        instrumentation.runOnMainSync(check);
        check.get();
    }

    @SuppressWarnings("unchecked")
    private static void exerciseTemporaryCoverage(AccessibilityLegacyPipeline service,
            com.subhub.app.overlay.OverlayController overlay, String action) throws Exception {
        var slot = (QualityPresentationSlot<Object, Object>) field(service, "pendingLateQualityPresentation");
        var stamp = new LateQualityPresentationGate.Stamp(2, 0, 1, "feed", 0, 0,
                0, 0, 500, 1000, 500, 1000, 7, false, CaptureViewport.FULL);
        var durable = face(20).withObservation(Detection.ObservationSource.QUALITY_VISUAL,
                Detection.GeometryQuality.MODEL, "confirmed");
        var temporary = face(360).withObservation(Detection.ObservationSource.QUALITY_VISUAL,
                Detection.GeometryQuality.MODEL, "temporary");
        long now = SystemClock.uptimeMillis();
        Object frame = construct("QualityInferenceFrame", null, null, 0L, 0L, 0L, 0L,
                500, 1000, 320, CaptureTimeReference.accessibility(true, now, now, now),
                1L, 1L, "feed", 0L, true, 500, 1000, 7, null, CaptureViewport.FULL,
                new java.util.concurrent.atomic.AtomicReference<>());
        Object source = construct("LateQualityPresentation", frame, List.of(), now);
        Object newer = construct("LateQualityPresentation", frame, List.of(), now);
        Object basis = construct("DisplayedQualityBasis", overlay, stamp, true, List.of(), List.of(durable),
                com.subhub.app.detection.RenderSourceReference.UNKNOWN);
        assertEquals(QualityPresentationSlot.Stage.STAGED, slot.stage(source, () -> true));
        assertTrue(slot.acquire(source, false));
        overlay.updateWorldWithCache(List.of(), List.of(durable, temporary), 500, 1000,
                null, 0, 0, 0, 0, 500, 1000);
        slot.markDisplayed(source, basis);
        assertEquals(2, overlay.admittedCachedRegionCount(List.of(durable, temporary)));
        assertEquals(QualityPresentationSlot.Stage.STAGED, slot.stage(newer, () -> true));
        if (action.equals("document")) {
            var tracker = new ObjectTracker(DetectorConfig.builder().build());
            var live = tracker.update(List.of(face(160)));
            overlay.updateWorldWithCache(live, List.of(durable, temporary), 500, 1000,
                    null, 0, 0, 0, 0, 500, 1000);
            overlay.updateWorldText(List.of(new Detection("TEXT", "text_smut", 1f,
                    new BBox(10, 500, 200, 30), true, false)), 500, 1000, 0, 0, 500, 1000);
            Object view = field(overlay, "view");
            Object text = field(view, "textTracks");
            Object visual = field(view, "liveTracks");
            assertEquals(1, ((List<?>) text).size());
            assertEquals(1, ((List<?>) visual).size());
            assertEquals(2, overlay.admittedCachedRegionCount(List.of(durable, temporary)));
            assertEquals(QualityPresentationSlot.Stage.STALE, slot.stage(source, () -> {
                service.invalidateProvisionalDocument();
                return true;
            }));
            assertNull(slot.get());
            assertNull(slot.basis());
            assertNull(slot.displayed());
            assertEquals(0, overlay.admittedCachedRegionCount(List.of(durable, temporary)));
            assertSame(text, field(view, "textTracks"));
            assertSame(visual, field(view, "liveTracks"));
            assertEquals(1, ((List<?>) field(view, "tracks")).size());
            overlay.updateWorldCache(List.of(temporary), 500, 1000, 0, 0, 500, 1000);
            Method expire = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                    "expireCurrentQualityPresentation", source.getClass());
            expire.setAccessible(true);
            expire.invoke(service, source);
            assertEquals(1, overlay.admittedCachedRegionCount(List.of(temporary)));
            assertEquals(0, overlay.admittedCachedRegionCount(List.of(durable)));
            return;
        }
        if (action.equals("motion")) {
            Method clear = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                    "clearLateQualityPresentation", String.class, boolean.class);
            clear.setAccessible(true);
            clear.invoke(service, "motion", true);
            assertNull(slot.get());
        } else {
            if (action.equals("navigation")) AccessibilityPipelineFixture.set(service, "activeScrollSurfaceKey", "other");
            Method expire = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                    "expireCurrentQualityPresentation", source.getClass());
            expire.setAccessible(true);
            expire.invoke(service, source);
            assertSame(newer, slot.get());
            assertSame(newer, slot.invalidate());
        }
        assertNull(slot.displayed());
        assertNull(slot.basis());
        assertEquals(0, overlay.admittedCachedRegionCount(List.of(temporary)));
        assertEquals(action.equals("navigation") ? 0 : 1, overlay.admittedCachedRegionCount(List.of(durable)));
    }

    private static Object construct(String nested, Object... args) throws Exception {
        Class<?> type = Class.forName(AccessibilityLegacyPipeline.class.getName() + "$" + nested);
        Constructor<?> constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return constructor.newInstance(args);
    }

    private static ScreenshotOcr ocr(AccessibilityLegacyPipeline service) throws Exception {
        return (ScreenshotOcr) field(service, "screenshotOcr");
    }

    private static void seedOcrSnapshot(AccessibilityLegacyPipeline service, TextDetectionSnapshot snapshot)
            throws Exception {
        Field value = ScreenshotOcr.class.getDeclaredField("snapshot");
        value.setAccessible(true);
        value.set(ocr(service), snapshot);
    }

    @Test public void delayedOcrCannotReturnAfterNativeTextAppearsAndDisappears() throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "detectorConfig", DetectorConfig.builder().inferenceThreads(4).build());
        var text = new com.subhub.app.detection.text.TextSmutConfig(true, 1, null);
        AccessibilityPipelineFixture.set(service, "textSmutConfig", text);
        var frame = nativeFrame(service);
        var old = new ScreenshotOcr.Source(ocr(service).bind(frame.epoch(), frame.scene(), text),
                frame.motion(), 0, 0, 500, 1000, CaptureViewport.FULL);
        var line = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                new BBox(30, 120, 180, 20), true, false, Detection.ObservationSource.OCR,
                Detection.GeometryQuality.ESTIMATED, null);
        var nativeLine = new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                line.getBox(), true, false, Detection.ObservationSource.ACCESSIBILITY,
                Detection.GeometryQuality.EXACT, "synthetic");
        long now = SystemClock.uptimeMillis();
        assertTrue(service.acceptOcr(old, List.of(line), now).needsConfirmation());
        var scan = service.acceptNativeScan(frame, frame.content(), List.of(nativeLine), false);
        assertEquals(1, service.confirmNativeScan(scan, List.of(nativeLine)).getConfirmedPresent());
        assertNull(service.acceptOcr(old, List.of(line), now + 1));
        assertNotNull(service.acceptNativeScan(frame, frame.content(), List.of(), false));
        assertFalse(nativeEvidence(service).hasCandidates());
        assertEquals(frame, nativeFrame(service));
        assertNull(service.acceptOcr(old, List.of(line), now + 2));
        var fresh = new ScreenshotOcr.Source(ocr(service).bind(frame.epoch(), frame.scene(), text),
                frame.motion(), 0, 0, 500, 1000, CaptureViewport.FULL);
        assertTrue(service.acceptOcr(fresh, List.of(line), now + 3).needsConfirmation());
        assertEquals(1, service.acceptOcr(fresh, List.of(line), now + 653).getConfirmedPresent());
    }

    @Test public void expiredOcrCannotConfirmOrBridgeIntoAnotherViewport() throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "detectorConfig", DetectorConfig.builder().inferenceThreads(4).build());
        var text = new com.subhub.app.detection.text.TextSmutConfig(true, 1, null);
        AccessibilityPipelineFixture.set(service, "textSmutConfig", text);
        long epoch = ((CaptureEpoch) field(service, "captureEpoch")).token();
        long scene = ((AtomicLong) field(service, "textSceneGeneration")).get();
        long motion = service.scrollSnapshot().generation();
        var original = new ScreenshotOcr.Source(ocr(service).bind(epoch, scene, text), motion,
                0, 0, 500, 1000, CaptureViewport.FULL);
        var resized = new ScreenshotOcr.Source(ocr(service).bind(epoch, scene, text), motion,
                0, 0, 600, 1000, CaptureViewport.FULL);
        var lines = List.of(new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                new BBox(30, 120, 180, 20), true, false, Detection.ObservationSource.OCR,
                Detection.GeometryQuality.EXACT, "line"));
        long start = 1L;
        assertTrue(service.acceptOcr(original, lines, start).needsConfirmation());
        var expired = service.acceptOcr(original, lines, start + 5_001);
        assertTrue(expired.needsConfirmation());
        assertTrue(expired.getStableDetections().isEmpty());
        assertEquals(1, service.acceptOcr(original, lines, start + 10_001).getConfirmedPresent());
        var miss = service.acceptOcr(original, List.of(), start + 15_002);
        assertEquals(0, miss.getBridgedConfirmed());
        assertTrue(miss.getStableDetections().isEmpty());
        assertTrue(service.acceptOcr(original, lines, start + 15_500).needsConfirmation());
        assertTrue(service.acceptOcr(resized, lines, start + 16_200).needsConfirmation());
        assertEquals(1, service.acceptOcr(resized, lines, start + 16_900).getConfirmedPresent());
        assertEquals(1, service.acceptOcr(resized, List.of(), start + 17_600).getBridgedConfirmed());
    }

    private static ForegroundWindowResolver.Candidate chatWindow(int window) {
        return new ForegroundWindowResolver.Candidate("synthetic.chat", window, true, true, 0);
    }

    @Test public void differentWindowInSameAppRetiresNativeTextBeforeNewPublication() throws Exception {
        var service = freshPipeline();
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var context = instrumentation.getTargetContext();
        var attach = android.content.ContextWrapper.class.getDeclaredMethod("attachBaseContext", android.content.Context.class);
        attach.setAccessible(true);
        attach.invoke(field(service, "host"), context);
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "foregroundPackage", "synthetic.chat");
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        AccessibilityPipelineFixture.set(service, "textSmutConfig",
                new com.subhub.app.detection.text.TextSmutConfig(true, 1, null));
        var publish = AccessibilityLegacyPipeline.class.getDeclaredMethod("publishTextLane",
                long.class, String.class, long.class, long.class, long.class);
        publish.setAccessible(true);
        var overlay = new com.subhub.app.overlay.OverlayController(context);
        var lines = List.of(new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                new BBox(30, 120, 180, 20), true, false));
        var evidence = nativeEvidence(service);
        try {
            AccessibilityPipelineFixture.set(service, "overlay", overlay);
            Object view = field(overlay, "view");
            var check = new java.util.concurrent.FutureTask<Void>(() -> {
                service.acceptApplicationWindow(chatWindow(17));
                var old = nativeFrame(service);
                var first = service.acceptNativeScan(old, old.content(), lines, false);
                assertEquals(1, service.confirmNativeScan(first, lines).getNewlyConfirmedCandidates());
                overlay.updateWorldText(lines, 500, 1000, 0, 0, 500, 1000);
                var shown = field(view, "textTracks");
                assertEquals(1, ((List<?>) shown).size());
                var pending = service.acceptNativeScan(old, old.content(), List.of(lines.get(0),
                        new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                                new BBox(30, 300, 180, 20), true, false)), false);
                service.acceptApplicationWindow(chatWindow(17));
                assertTrue(evidence.awaits(pending));
                assertSame(shown, field(view, "textTracks"));
                publish.invoke(service, old.epoch(), "accessibility", old.motion(), old.scene(), old.content());
                service.acceptApplicationWindow(chatWindow(18));
                assertTrue("Previous window caption still displayed", ((List<?>) field(view, "textTracks")).isEmpty());
                assertSame(TextDetectionSnapshot.EMPTY, evidence.snapshot());
                assertNull(service.confirmNativeScan(pending, lines));
                assertNull(service.acceptNativeScan(old, old.content(), lines, false));
                var fresh = nativeFrame(service);
                var next = service.acceptNativeScan(fresh, fresh.content(), lines, false);
                assertTrue(next.result().needsConfirmation());
                assertEquals(1, service.confirmNativeScan(next, lines).getNewlyConfirmedCandidates());
                publish.invoke(service, fresh.epoch(), "accessibility", fresh.motion(), fresh.scene(), fresh.content());
                return null;
            });
            instrumentation.runOnMainSync(check);
            check.get();
            instrumentation.waitForIdleSync();
            assertEquals(1, ((List<?>) field(view, "textTracks")).size());
            assertEquals(nativeFrame(service).scene(), evidence.snapshot().sceneGeneration);
        } finally {
            AccessibilityPipelineFixture.set(service, "overlay", null);
            instrumentation.runOnMainSync(overlay::close);
        }
    }

    @Test public void differentWindowInSameAppRejectsOldOcrEvenWithIdenticalText() throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "foregroundPackage", "synthetic.chat");
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        AccessibilityPipelineFixture.set(service, "detectorConfig", DetectorConfig.builder().inferenceThreads(4).build());
        var config = new com.subhub.app.detection.text.TextSmutConfig(true, 1, null);
        AccessibilityPipelineFixture.set(service, "textSmutConfig", config);
        var lines = List.of(new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                new BBox(30, 120, 180, 20), true, false));
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            service.acceptApplicationWindow(chatWindow(17));
            var old = nativeFrame(service);
            var a = new ScreenshotOcr.Source(ocr(service).bind(old.epoch(), old.scene(), config),
                    old.motion(), 0, 0, 500, 1000, CaptureViewport.FULL);
            long now = SystemClock.uptimeMillis();
            assertTrue(service.acceptOcr(a, lines, now).needsConfirmation());
            service.acceptApplicationWindow(chatWindow(17));
            assertEquals(1, service.acceptOcr(a, lines, now + 1).getConfirmedPresent());
            service.acceptApplicationWindow(chatWindow(18));
            assertNull("OCR from the previous window was accepted", service.acceptOcr(a, lines, now + 2));
            var fresh = nativeFrame(service);
            var b = new ScreenshotOcr.Source(ocr(service).bind(fresh.epoch(), fresh.scene(), config),
                    fresh.motion(), 0, 0, 500, 1000, CaptureViewport.FULL);
            assertTrue(service.acceptOcr(b, lines, now + 3).needsConfirmation());
            assertNull(service.acceptOcr(a, List.of(), now + 4));
            assertEquals(1, service.acceptOcr(b, lines, now + 5).getConfirmedPresent());
            return null;
        });
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync(check);
        check.get();
    }

    @Test public void sameWindowMoveBeforeTheFirstScreenshotRetiresOnlyOldCoordinates() throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "foregroundPackage", "synthetic.chat");
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        AccessibilityPipelineFixture.set(service, "textSmutConfig",
                new com.subhub.app.detection.text.TextSmutConfig(true, 1, null));
        var lines = List.of(new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                new BBox(30, 120, 180, 20), true, false));
        var first = new ForegroundWindowResolver.Candidate("synthetic.chat", 7, true, true, 0,
                20, 80, 320, 480);
        var moved = new ForegroundWindowResolver.Candidate("synthetic.chat", 7, true, true, 0,
                40, 80, 340, 480);
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            service.acceptApplicationWindow(first);
            var prior = nativeFrame(service);
            var pending = service.acceptNativeScan(prior, prior.content(), lines, false);
            service.acceptApplicationWindow(chatWindow(7));
            service.acceptApplicationWindow(first);
            assertTrue(nativeEvidence(service).awaits(pending));
            service.acceptApplicationWindow(moved);
            assertNull(service.confirmNativeScan(pending, lines));
            var recent = nativeFrame(service);
            var fresh = service.acceptNativeScan(recent, recent.content(), lines, false);
            assertEquals(1, service.confirmNativeScan(fresh, lines).getConfirmedPresent());
            service.acceptApplicationWindow(moved);
            assertEquals(recent, nativeFrame(service));
            service.acceptApplicationWindow(first);
            assertNull(service.acceptNativeScan(recent, recent.content(), lines, false));
            assertSame(TextDetectionSnapshot.EMPTY, nativeEvidence(service).snapshot());
            return null;
        });
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync(check);
        check.get();
    }

    @Test public void windowLookupHandsOffOnceAndCannotReopenAReplacedWindow() throws Exception {
        var service = freshPipeline();
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var epoch = (CaptureEpoch) field(service, "captureEpoch");
        var window = (java.util.concurrent.atomic.AtomicInteger) field(service, "activeApplicationWindowId");
        var scheduler = new AccessibilityCaptureScheduler(SystemClock::uptimeMillis,
                (action, delay) -> () -> {}, () -> fail("No platform capture in this fixture"), 334);
        AccessibilityPipelineFixture.set(service, "screenshotScheduler", scheduler);
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "foregroundPackage", "synthetic.chat");
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        var tracker = new ObjectTracker(DetectorConfig.builder().build());
        AccessibilityPipelineFixture.set(service, "tracker", tracker);
        instrumentation.runOnMainSync(() -> service.acceptApplicationWindow(chatWindow(17)));
        tracker.update(List.of(face(40)));
        assertEquals(1, tracker.activeTracks().size());
        service.commitScrollMotion(0, -180, null, 1, 2);
        var old = nativeFrame(service);
        assertEquals(180L, old.y());
        scheduler.start();
        try {
            long request = scheduler.acquire(SystemClock.uptimeMillis());
            assertTrue(request > 0);
            service.handOffWindowChange(request, old.epoch(), chatWindow(18));
            instrumentation.waitForIdleSync();
            assertFalse(scheduler.inFlight());
            assertEquals(-1L, scheduler.lastDispatchMillis());
            assertEquals(18, window.get());
            assertTrue(tracker.activeTracks().isEmpty());
            assertEquals(0L, service.scrollSnapshot().y());
            assertNotEquals(old.epoch(), epoch.token());
            instrumentation.runOnMainSync(() -> service.acceptApplicationWindow(chatWindow(17)));
            var returned = nativeFrame(service);
            tracker.update(List.of(face(60)));
            long delayed = scheduler.acquire(SystemClock.uptimeMillis());
            assertTrue(delayed > request);
            service.handOffWindowChange(delayed, old.epoch(), chatWindow(18));
            instrumentation.waitForIdleSync();
            assertFalse(scheduler.inFlight());
            assertEquals(17, window.get());
            assertEquals(returned, nativeFrame(service));
            assertEquals(1, tracker.activeTracks().size());
        } finally {
            scheduler.stop();
        }
    }

    @Test public void foregroundHandoffReservesLookupAndReleasesWithoutAnArtificialInterval() throws Exception {
        var service = freshPipeline();
        var scheduler = foregroundScheduler(service);
        var epoch = (CaptureEpoch) field(service, "captureEpoch");
        var next = chatWindow(18);
        var accepted = new java.util.ArrayList<String>();
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        long request = scheduler.acquire(SystemClock.uptimeMillis());
        try {
            instrumentation.runOnMainSync(() -> {
                service.handOffWindowChange(request, epoch.token(), next, () -> next, name -> {
                    assertTrue(scheduler.ownsLookup(request));
                    accepted.add(name);
                });
                assertTrue(scheduler.ownsLookup(request));
                assertEquals(0, scheduler.acquire(Long.MAX_VALUE));
            });
            instrumentation.waitForIdleSync();
            assertEquals(List.of(next.packageName), accepted);
            assertFalse(scheduler.inFlight());
            assertEquals(-1L, scheduler.lastDispatchMillis());
            long now = SystemClock.uptimeMillis();
            long fresh = scheduler.acquire(now);
            assertTrue(fresh > request);
            assertTrue(scheduler.dispatched(fresh, now));
            scheduler.dispatchReturned(fresh, now + 10);
            assertTrue(scheduler.finish(fresh, now + 20));
            assertEquals(now + 10 + AccessibilityCaptureScheduler.PLATFORM_INTERVAL_MS,
                    scheduler.nextEligibleMillis());
        } finally {
            scheduler.stop();
        }
    }

    @Test public void delayedForegroundCannotReplaceANewerSceneOrReleaseItsLookup() throws Exception {
        var service = freshPipeline();
        var scheduler = foregroundScheduler(service);
        var epoch = (CaptureEpoch) field(service, "captureEpoch");
        var next = chatWindow(18);
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        try {
            long request = scheduler.acquire(SystemClock.uptimeMillis());
            instrumentation.runOnMainSync(() -> {
                service.handOffWindowChange(request, epoch.token(), next,
                        () -> { throw new AssertionError("Retired lookup read a window"); }, name -> fail());
                epoch.invalidate();
            });
            instrumentation.waitForIdleSync();
            assertFalse(scheduler.inFlight());
            long second = scheduler.acquire(SystemClock.uptimeMillis());
            assertTrue(second > request);
            service.handOffWindowChange(second, epoch.token(), next, () -> {
                epoch.invalidate();
                return next;
            }, name -> fail("Epoch changed during the window read"));
            instrumentation.waitForIdleSync();
            assertFalse(scheduler.inFlight());
            long third = scheduler.acquire(SystemClock.uptimeMillis());
            assertTrue(third > second);
            service.handOffWindowChange(second, epoch.token(), next, () -> next, name -> fail());
            instrumentation.waitForIdleSync();
            assertTrue(scheduler.ownsLookup(third));
        } finally {
            scheduler.stop();
        }
    }

    @Test public void unconfirmedAndRejectedForegroundLookupsKeepTheirBackoff() throws Exception {
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        for (boolean rejected : new boolean[]{false, true}) {
            var service = freshPipeline();
            var scheduler = foregroundScheduler(service);
            var epoch = (CaptureEpoch) field(service, "captureEpoch");
            if (rejected) ((AccessibilityTaskQueues) field(service, "pipelineCallbacks")).seal(() -> {});
            try {
                long before = SystemClock.uptimeMillis();
                long request = scheduler.acquire(before);
                service.handOffWindowChange(request, epoch.token(), chatWindow(18),
                        () -> new ForegroundWindowResolver.Candidate("synthetic.other", 19, true, true, 0),
                        name -> fail("Foreground no longer matches"));
                instrumentation.waitForIdleSync();
                assertFalse(scheduler.inFlight());
                assertEquals(-1, scheduler.lastDispatchMillis());
                assertTrue(scheduler.nextEligibleMillis() >= before + AccessibilityCaptureScheduler.PLATFORM_INTERVAL_MS);
            } finally {
                scheduler.stop();
            }
        }
    }

    private AccessibilityCaptureScheduler foregroundScheduler(AccessibilityLegacyPipeline service)
            throws Exception {
        var scheduler = new AccessibilityCaptureScheduler(SystemClock::uptimeMillis,
                (action, delay) -> () -> {}, () -> fail("No platform capture in this fixture"),
                AccessibilityCaptureScheduler.PLATFORM_INTERVAL_MS);
        AccessibilityPipelineFixture.set(service, "screenshotScheduler", scheduler);
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "foregroundPackage", "synthetic.first");
        scheduler.start();
        return scheduler;
    }

    @Test public void sameWindowReloadRejectsOldOcrAndRequiresFreshConfirmation() throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        AccessibilityPipelineFixture.set(service, "detectorConfig", DetectorConfig.builder().inferenceThreads(4).build());
        var text = new com.subhub.app.detection.text.TextSmutConfig(true, 1, null);
        AccessibilityPipelineFixture.set(service, "textSmutConfig", text);
        var generation = (AtomicLong) field(service, "textSceneGeneration");
        long epoch = ((CaptureEpoch) field(service, "captureEpoch")).token();
        long motion = service.scrollSnapshot().generation();
        var old = new ScreenshotOcr.Source(ocr(service).bind(epoch, generation.get(), text), motion,
                0, 0, 500, 1000, CaptureViewport.FULL);
        var lines = List.of(new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                new BBox(30, 120, 180, 20), true, false));
        assertTrue(service.acceptOcr(old, lines, SystemClock.uptimeMillis()).needsConfirmation());
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            service.invalidateProvisionalDocument();
            return null;
        });
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync(check);
        check.get();
        assertEquals(motion, service.scrollSnapshot().generation());
        assertEquals(old.scope().scene() + 1, generation.get());
        assertNull(service.acceptOcr(old, lines, SystemClock.uptimeMillis()));
        var current = new ScreenshotOcr.Source(ocr(service).bind(epoch, generation.get(), text), motion,
                0, 0, 500, 1000, CaptureViewport.FULL);
        assertTrue(service.acceptOcr(current, lines, SystemClock.uptimeMillis()).getStableDetections().isEmpty());
        assertNull(service.acceptOcr(old, List.of(), SystemClock.uptimeMillis()));
        assertEquals(1, service.acceptOcr(current, lines, SystemClock.uptimeMillis()).getStableDetections().size());
        Object fresh = field(ocr(service), "snapshot");
        assertNull(service.acceptOcr(old, List.of(), SystemClock.uptimeMillis()));
        assertSame(fresh, field(ocr(service), "snapshot"));
        assertEquals(generation.get(), field(fresh, "sceneGeneration"));
        assertEquals(1, ((List<?>) field(fresh, "detections")).size());
    }

    @Test public void labTransitionsResetCameraTrackerAndOverlayTogether() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        AccessibilityPipelineFixture.set(service, "tracker", tracker);
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            try (var overlay = new com.subhub.app.overlay.OverlayController(instrumentation.getTargetContext())) {
                AccessibilityPipelineFixture.set(service, "overlay", overlay);
                Object view = field(overlay, "view");
                for (int dy : new int[]{-2200, 1300}) {
                    long now = SystemClock.uptimeMillis();
                    service.commitScrollMotion(0, dy, null, now, now);
                    overlay.updateWorldText(List.of(new Detection("TEXT", "text_smut", 1f,
                            new BBox(10, 500, 200, 30), true, false)), 500, 1000, 0, 0, 500, 1000);
                    assertEquals(1, ((List<?>) field(view, "textTracks")).size());
                    overlay.offsetContent(0, dy, false, now);
                    tracker.update(List.of(face(40)));
                    var before = service.bindCapture(1, 7, now);
                    assertEquals(-dy, before.baseline().y());
                    assertEquals((float) dy, (float) field(view, "contentOffsetY"), 0f);
                    assertEquals(1, tracker.activeTracks().size());

                    service.resetLabScene();

                    var next = service.bindCapture(1, 7, now + 1);
                    assertFalse(before.matches(next.epoch(), next.document(), next.window()));
                    assertEquals(0, next.baseline().y());
                    assertEquals(next.baseline(), field(service, "trackerPose"));
                    assertTrue(tracker.activeTracks().isEmpty());
                    assertEquals(0f, (float) field(view, "contentOffsetY"), 0f);
                    assertTrue(((List<?>) field(view, "textTracks")).isEmpty());
                }
            } finally {
                AccessibilityPipelineFixture.set(service, "overlay", null);
            }
            return null;
        });
        instrumentation.runOnMainSync(check);
        check.get();
    }

    private static NativeTextEvidence nativeEvidence(AccessibilityLegacyPipeline service) throws Exception {
        return (NativeTextEvidence) field(service, "nativeText");
    }

    private static NativeTextEvidence.Frame nativeFrame(AccessibilityLegacyPipeline service) throws Exception {
        var pose = service.scrollSnapshot();
        return new NativeTextEvidence.Frame(((CaptureEpoch) field(service, "captureEpoch")).token(),
                (com.subhub.app.detection.text.TextSmutConfig) field(service, "textSmutConfig"),
                ((AtomicLong) field(service, "textSceneGeneration")).get(),
                ((AtomicLong) field(service, "textContentGeneration")).get(), pose.generation(),
                ((AtomicLong) field(service, "scrollLookupSequence")).get(), 500, 1000, pose.x(), pose.y());
    }

    // Mixed-source display fixtures inject the two independently timed cache entries directly.
    private static void seedNativeSnapshot(AccessibilityLegacyPipeline service, TextDetectionSnapshot snapshot)
            throws Exception {
        Field value = NativeTextEvidence.class.getDeclaredField("snapshot");
        value.setAccessible(true);
        value.set(nativeEvidence(service), snapshot);
    }

    @Test public void scrollResetRejectsLateNativeTextFromThePreviousCamera() throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        AccessibilityPipelineFixture.set(service, "textSmutConfig",
                new com.subhub.app.detection.text.TextSmutConfig(true, 1, null));
        var lines = List.of(new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                new BBox(30, 500, 180, 20), true, false));
        var evidence = nativeEvidence(service);
        service.commitScrollMotion(0, -2200, null, 1, 2);
        var old = nativeFrame(service);
        var scan = service.acceptNativeScan(old, old.content(), lines, false);
        assertEquals(1, service.confirmNativeScan(scan, lines).getNewlyConfirmedCandidates());
        assertEquals(2200L, evidence.snapshot().scrollY);
        var other = new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                new BBox(30, 200, 180, 20), true, false);
        var pending = service.acceptNativeScan(old, old.content(), List.of(lines.get(0), other), false);
        assertTrue(evidence.awaits(pending));

        var reset = AccessibilityLegacyPipeline.class.getDeclaredMethod("resetScrollCompensation");
        reset.setAccessible(true);
        reset.invoke(service);
        var fresh = nativeFrame(service);
        assertEquals(old.epoch(), fresh.epoch());
        assertEquals(old.scene() + 1, fresh.scene());
        assertSame(TextDetectionSnapshot.EMPTY, evidence.snapshot());
        assertNull(service.confirmNativeScan(pending, List.of(other)));
        assertNull(service.acceptNativeScan(old, old.content(), lines, false));
        assertSame(TextDetectionSnapshot.EMPTY, evidence.snapshot());
        var next = service.acceptNativeScan(fresh, fresh.content(), lines, false);
        assertEquals(1, next.result().getPendingCandidates());
        assertEquals(1, service.confirmNativeScan(next, lines).getNewlyConfirmedCandidates());
        assertEquals(0L, evidence.snapshot().scrollY);
        assertEquals(fresh.scene(), evidence.snapshot().sceneGeneration);
    }

    @Test public void resetDuringWindowDiscoveryCannotBindOldMotionToNewDocument() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        service.commitScrollMotion(0, -2200, null, 1, 2);
        var old = service.bindCapture(1, 7, 3);
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        tracker.update(List.of(face(40)));
        assertEquals(1, tracker.activeTracks().size());
        AccessibilityPipelineFixture.set(service, "tracker", tracker);
        CaptureCamera camera = (CaptureCamera) field(service, "cameraState");
        Method reset = AccessibilityLegacyPipeline.class.getDeclaredMethod("resetScrollCompensation");
        reset.setAccessible(true);
        reset.invoke(service);
        var next = service.bindCapture(1, 7, 4);
        assertFalse(old.matches(next.epoch(), next.document(), next.window()));
        assertEquals(0, next.baseline().y());
        assertTrue(tracker.activeTracks().isEmpty());
        assertEquals(next.baseline(), field(service, "trackerPose"));
        service.commitScrollMotion(0, 76, null, 5, 9);
        var time = CaptureTimeReference.accessibility(true, 4, 6, 8);
        assertNull(camera.resolve(old, time));
        assertEquals(-76, camera.resolve(next, time).scrollY);
    }

    @Test public void mixedTextSourcesKeepOneWorldLineAcrossVisualReversals() throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "running", true);
        var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
        AccessibilityPipelineFixture.set(service, "tracker", tracker);
        var config = new com.subhub.app.detection.text.TextSmutConfig(true, 1, null);
        AccessibilityPipelineFixture.set(service, "textSmutConfig", config);
        var scene = (AtomicLong) field(service, "textSceneGeneration");
        long epoch = ((CaptureEpoch) field(service, "captureEpoch")).token();
        var nativeLine = new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                new BBox(100, 900, 400, 60), true, false, Detection.ObservationSource.ACCESSIBILITY,
                Detection.GeometryQuality.EXACT, "line");
        var ocrLine = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                new BBox(50, 350, 200, 30), true, false, Detection.ObservationSource.OCR,
                Detection.GeometryQuality.EXACT, "line");
        var select = AccessibilityLegacyPipeline.class.getDeclaredMethod("currentTextSources");
        select.setAccessible(true);
        var consume = AccessibilityLegacyPipeline.class.getDeclaredMethod("consumeTrackerMotion",
                int.class, int.class, android.graphics.Rect.class);
        consume.setAccessible(true);
        var viewport = new android.graphics.Rect(0, 0, 1000, 2000);
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            try (var overlay = new com.subhub.app.overlay.OverlayController(instrumentation.getTargetContext())) {
                int id = -1;
                for (int y : new int[]{0, 500, -500, 500, -500, 0}) {
                    long now = SystemClock.uptimeMillis();
                    int dy = (int) service.scrollSnapshot().y() - y;
                    if (dy != 0) service.commitScrollMotion(0, dy, null, now, now);
                    consume.invoke(service, 500, 1000, viewport);
                    assertEquals(y, service.scrollSnapshot().y());
                    seedNativeSnapshot(service, new TextDetectionSnapshot(
                            List.of(nativeLine), 1000, 2000, 0L, 0L, now, epoch, scene.get(), config));
                    seedOcrSnapshot(service, new TextDetectionSnapshot(
                            List.of(ocrLine), 500, 1000, 0L, 200L, now, epoch, scene.get(), config));
                    var sources = (InferenceScrollReprojector.TextSources) select.invoke(service);
                    assertNotNull(sources.accessibility());
                    assertNotNull(sources.ocr());
                    long oldY = y >= 0 ? -2200 : 2200;
                    assertTrue(sources.at(500, 1000, 1000, 2000, 0, oldY).isEmpty());
                    var detections = InferenceScrollReprojector.fuseAtViewport(
                            List.of(face(40)), sources, 500, 1000, 1000, 2000, 0, oldY, 0, y);
                    var tracks = tracker.update(detections);
                    assertEquals(1, tracks.size());
                    var line = tracks.get(0);
                    if (id == -1) id = line.getId();
                    assertEquals(id, line.getId());
                    assertEquals(0, line.getFramesMissing());
                    assertEquals(new BBox(50, 450 - y / 2, 200, 30), line.getBox());
                    assertTrue(com.subhub.app.detection.VisualTrackArbitrator.arbitrate(tracks).tracks().isEmpty());
                    overlay.updateWorldText(sources.at(500, 1000, 1000, 2000, 0, y),
                            500, 1000, 0, y, 1000, 2000);
                    var bars = (List<?>) field(field(overlay, "view"), "textTracks");
                    assertEquals(1, bars.size());
                    assertEquals(new BBox(50, 450, 200, 30), field(bars.get(0), "box"));
                }
                scene.incrementAndGet();
                assertTrue(((InferenceScrollReprojector.TextSources) select.invoke(service)).isEmpty());
            }
            return null;
        });
        instrumentation.runOnMainSync(check);
        check.get();
    }

    @Test public void queuedNativeTextSharesDemandOnlyUntilTheWorkerStarts() throws Exception {
        var service = freshPipeline();
        var demand = (NativeTextDemand) field(service, "textDemand");
        var busy = (AtomicBoolean) field(service, "textRefreshRunning");
        var worker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        var release = new java.util.concurrent.CountDownLatch(1);
        var started = new java.util.concurrent.CountDownLatch(1);
        var claimed = new AtomicBoolean();
        var armed = new AtomicBoolean();
        try {
            AccessibilityPipelineFixture.set(service, "running", true);
            AccessibilityPipelineFixture.set(service, "textWorker", worker);
            AccessibilityPipelineFixture.set(service, "textSmutConfig",
                    new com.subhub.app.detection.text.TextSmutConfig(true, 1, null));
            var constructor = CensorScreenState.class.getDeclaredConstructor(java.util.function.BooleanSupplier.class);
            constructor.setAccessible(true);
            var screen = constructor.newInstance((java.util.function.BooleanSupplier) () -> {
                if (!armed.compareAndSet(true, false)) return true;
                claimed.set(!demand.pending());
                demand.request();
                try { AccessibilityPipelineFixture.set(service, "running", false); }
                catch (Exception failure) { throw new AssertionError(failure); }
                return false;
            });
            AccessibilityPipelineFixture.set(service, "censorScreen", screen);
            worker.submit(() -> {
                started.countDown();
                return release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            });
            assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS));
            // The timer is due even though the page is still changing. A later
            // event before worker admission must not restart the same burst.
            long now = SystemClock.uptimeMillis();
            demand.contentChanged(now - 500L);
            assertEquals(0L, demand.contentChanged(now));
            ((Runnable) field(service, "contentTextRefresh")).run();
            assertTrue(busy.get());
            assertTrue(demand.pending());
            assertEquals(0L, demand.contentChanged(SystemClock.uptimeMillis()));
            armed.set(true);
            release.countDown();
            worker.submit(() -> {}).get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(claimed.get());
            assertFalse(busy.get());
            assertEquals(NativeTextDemand.Scan.FRESH, demand.take(SystemClock.uptimeMillis()));
            assertFalse(demand.pending());
        } finally {
            release.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test public void scrollInvalidatesNativeTextWhileScreenReadIsBlocked() throws Exception {
        blockedNativeRead(false, "invalidate");
        blockedNativeRead(true, "current");
        blockedNativeRead(true, "invalidate");
        blockedNativeRead(true, "content");
        blockedNativeRead(true, "motion");
        blockedNativeRead(true, "lookup");
        blockedNativeRead(true, "reset");
    }

    private void blockedNativeRead(boolean confirm, String change) throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "textSmutConfig",
                new com.subhub.app.detection.text.TextSmutConfig(true, 1, null));
        var evidence = nativeEvidence(service);
        var frame = nativeFrame(service);
        var lines = List.of(new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                new BBox(30, 500, 180, 20), true, false));
        var constructor = CensorScreenState.class.getDeclaredConstructor(java.util.function.BooleanSupplier.class);
        constructor.setAccessible(true);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var block = new AtomicBoolean();
        var screen = constructor.newInstance((java.util.function.BooleanSupplier) () -> {
            assertFalse(Thread.holdsLock(evidence));
            if (block.compareAndSet(true, false)) {
                entered.countDown();
                try { assertTrue(resume.await(5, java.util.concurrent.TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            }
            return true;
        });
        AccessibilityPipelineFixture.set(service, "censorScreen", screen);
        var scan = confirm ? service.acceptNativeScan(frame, frame.content(), lines, false) : null;
        if (confirm) assertTrue(evidence.awaits(scan));
        var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            block.set(true);
            var writer = workers.submit(() -> confirm
                    ? service.confirmNativeScan(scan, lines)
                    : service.acceptNativeScan(frame, frame.content(), lines, false));
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            workers.submit(() -> {
                switch (change) {
                    case "invalidate" -> evidence.invalidate(true);
                    case "content" -> ((AtomicLong) field(service, "textContentGeneration")).incrementAndGet();
                    case "lookup" -> ((AtomicLong) field(service, "scrollLookupSequence")).incrementAndGet();
                    case "motion" -> service.commitScrollMotion(0, -60, null, 1, 1);
                    case "reset" -> evidence.reset();
                }
                return null;
            }).get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(writer.isDone());
            resume.countDown();
            Object result = writer.get(2, java.util.concurrent.TimeUnit.SECONDS);
            if (change.equals("current")) {
                assertNotNull(result);
                assertEquals(lines, evidence.snapshot().detections);
                assertNull(service.confirmNativeScan(scan, lines));
            } else {
                assertNull(change, result);
                assertSame(change, TextDetectionSnapshot.EMPTY, evidence.snapshot());
                if (!confirm || change.equals("reset")) {
                    var next = service.acceptNativeScan(frame, frame.content(), lines, false);
                    assertEquals(1, next.result().getPendingCandidates());
                    assertEquals(1, service.confirmNativeScan(next, lines).getNewlyConfirmedCandidates());
                }
            }
        } finally {
            resume.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test public void textDisplayUsesOneViewportAndRejectsLateSceneCommands() throws Exception {
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var context = instrumentation.getTargetContext();
        Method attach = android.content.ContextWrapper.class.getDeclaredMethod(
                "attachBaseContext", android.content.Context.class);
        attach.setAccessible(true);
        var publish = AccessibilityLegacyPipeline.class.getDeclaredMethod("publishTextLane",
                long.class, String.class, long.class, long.class, long.class);
        publish.setAccessible(true);
        var ctor = CensorScreenState.class.getDeclaredConstructor(java.util.function.BooleanSupplier.class);
        ctor.setAccessible(true);
        for (String change : List.of("current", "scroll", "content", "reset", "off", "retire", "expiry")) {
            var service = freshPipeline();
            var screen = ctor.newInstance((java.util.function.BooleanSupplier) () -> true);
            AccessibilityPipelineFixture.set(service, "censorScreen", screen);
            AccessibilityPipelineFixture.set(service, "running", true);
            AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
            var config = new com.subhub.app.detection.text.TextSmutConfig(true, 1, null);
            AccessibilityPipelineFixture.set(service, "textSmutConfig", config);
            AccessibilityPipelineFixture.set(service, "latestCapture",
                    new CaptureViewport.Basis(500, 1000, CaptureViewport.FULL, null));
            var epoch = (CaptureEpoch) field(service, "captureEpoch");
            var scene = (AtomicLong) field(service, "textSceneGeneration");
            var content = (AtomicLong) field(service, "textContentGeneration");
            var reads = new AtomicLong();
            int delta = context.getResources().getDisplayMetrics().heightPixels / 3;
            attach.invoke(field(service, "host"), new android.content.ContextWrapper(context) {
                @Override public Object getSystemService(String key) {
                    if (WINDOW_SERVICE.equals(key) && reads.incrementAndGet() == 1) {
                        switch (change) {
                            case "scroll", "expiry" -> service.commitScrollMotion(0, -delta, null, 2, 2);
                            case "content" -> content.incrementAndGet();
                            case "reset" -> scene.incrementAndGet();
                            case "retire" -> epoch.invalidate();
                            case "off" -> screen.refresh(android.content.Intent.ACTION_SCREEN_OFF);
                        }
                    }
                    return super.getSystemService(key);
                }
            });
            var create = new java.util.concurrent.FutureTask<>(() ->
                    new com.subhub.app.overlay.OverlayController(context));
            instrumentation.runOnMainSync(create);
            var overlay = create.get();
            try {
                AccessibilityPipelineFixture.set(service, "overlay", overlay);
                long now = SystemClock.uptimeMillis();
                var a = new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                        new BBox(30, 20, 180, 20), true, false, Detection.ObservationSource.ACCESSIBILITY,
                        Detection.GeometryQuality.EXACT, "native");
                var o = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                        new BBox(30, 670, 180, 20), true, false, Detection.ObservationSource.OCR,
                        Detection.GeometryQuality.ESTIMATED, null);
                seedNativeSnapshot(service, new TextDetectionSnapshot(List.of(a), 500, 1000,
                        0, 0, now, epoch.token(), scene.get(), config));
                seedOcrSnapshot(service, new TextDetectionSnapshot(
                        List.of(o), 500, 1000, 0, 0, now, epoch.token(), scene.get(), config));
                boolean expiry = change.equals("expiry");
                publish.invoke(service, epoch.token(), change, expiry ? -1L : service.scrollSnapshot().generation(),
                        expiry ? -1L : scene.get(), expiry ? -1L : content.get());
                // Read on main behind the posted command, including the no-publication cases.
                var read = new java.util.concurrent.FutureTask<>(() ->
                        ((List<?>) field(field(overlay, "view"), "textTracks")).size());
                instrumentation.runOnMainSync(read);
                assertEquals(change, change.equals("current") ? 2 : expiry ? 1 : 0, read.get().intValue());
                assertEquals(change, 1L, reads.get());
                if (expiry) assertEquals(delta, service.scrollSnapshot().y());
                if (!expiry && !change.equals("current")) {
                    assertEquals(change, "", field(service, "lastPublishedTextFingerprint"));
                }
            } finally {
                AccessibilityPipelineFixture.set(service, "running", false);
                AccessibilityPipelineFixture.set(service, "overlay", null);
                instrumentation.runOnMainSync(overlay::close);
            }
        }
    }

    @Test public void idleTextOverlayExpiresNativeAndOcrIndependently() throws Exception {
        var service = freshPipeline();
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var context = instrumentation.getTargetContext();
        Method attach = android.content.ContextWrapper.class.getDeclaredMethod(
                "attachBaseContext", android.content.Context.class);
        attach.setAccessible(true);
        attach.invoke(field(service, "host"), context);
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        AccessibilityPipelineFixture.set(service, "detectorConfig", DetectorConfig.builder().inferenceThreads(4).build());
        var config = new com.subhub.app.detection.text.TextSmutConfig(true, 1, null);
        AccessibilityPipelineFixture.set(service, "textSmutConfig", config);
        long scene = ((AtomicLong) field(service, "textSceneGeneration")).get();
        long epoch = ((CaptureEpoch) field(service, "captureEpoch")).token();
        var origin = new ScreenshotOcr.Source(ocr(service).bind(epoch, scene, config),
                service.scrollSnapshot().generation(), 0, 0, 500, 1000, CaptureViewport.FULL);
        var lines = List.of(new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                new BBox(30, 120, 180, 20), true, false).withObservation(
                        Detection.ObservationSource.OCR, Detection.GeometryQuality.EXACT, "ocr"));
        var create = new java.util.concurrent.FutureTask<>(() ->
                new com.subhub.app.overlay.OverlayController(context));
        instrumentation.runOnMainSync(create);
        var overlay = create.get();
        try {
            AccessibilityPipelineFixture.set(service, "overlay", overlay);
            Object view = field(overlay, "view");
            var nativeLine = new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                    new BBox(30, 500, 180, 20), true, false).withObservation(
                            Detection.ObservationSource.ACCESSIBILITY, Detection.GeometryQuality.EXACT, "native");
            long now = SystemClock.uptimeMillis();
            seedNativeSnapshot(service, new TextDetectionSnapshot(
                    List.of(nativeLine), 500, 1000, 0L, 0L, now, epoch, scene, config));
            assertNotNull(service.acceptOcr(origin, lines, now));
            assertEquals(1, service.acceptOcr(origin, lines, now).getStableDetections().size());
            Method publish = AccessibilityLegacyPipeline.class.getDeclaredMethod("publishTextLane",
                    long.class, String.class);
            publish.setAccessible(true);
            publish.invoke(service, epoch, "fixture");
            awaitTextCount(view, 2, 1500);
            var evidence = nativeEvidence(service);
            evidence.invalidate(false);
            Object first = field(evidence, "invalidatedAt");
            evidence.invalidate(false);
            assertEquals(first, field(evidence, "invalidatedAt"));
            awaitTextCount(view, 1, 2000);
            assertTrue(SystemClock.uptimeMillis() > (long) first + 1000);
            awaitTextCount(view, 0, 5200);
            assertTrue(SystemClock.uptimeMillis() > now + 5000);
        } finally {
            AccessibilityPipelineFixture.set(service, "running", false);
            AccessibilityPipelineFixture.set(service, "overlay", null);
            instrumentation.runOnMainSync(overlay::close);
        }
    }

    private static void awaitTextCount(Object view, int expected, long timeout) throws Exception {
        long end = SystemClock.uptimeMillis() + timeout;
        int count;
        do {
            var read = new java.util.concurrent.FutureTask<>(() -> ((List<?>) field(view, "textTracks")).size());
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync(read);
            count = read.get();
            if (count == expected) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < end);
        assertEquals(expected, count);
    }

    @Test public void trackerConsumesEachPartialWindowDisplacementOnlyOnce() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
        tracker.update(List.of(face(40)));
        AccessibilityPipelineFixture.set(service, "tracker", tracker);
        Method consume = AccessibilityLegacyPipeline.class.getDeclaredMethod("consumeTrackerMotion",
                int.class, int.class, android.graphics.Rect.class);
        consume.setAccessible(true);
        android.graphics.Rect display = new android.graphics.Rect(0, 0, 200, 400);
        for (int dy : new int[]{-60, 0, 60}) {
            if (dy != 0) service.commitScrollMotion(0, dy, null, 1, 1);
            consume.invoke(service, 100, 200, display);
            assertEquals(dy == 60 ? 80 : 50, tracker.activeTracks().get(0).getRawBox().getY());
            assertEquals(service.scrollSnapshot(), field(service, "trackerPose"));
        }
    }

    @Test public void captureAndReplayShareOneMotionCommitAcrossReversal() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        var before = service.scrollSnapshot();
        var image = service.commitScrollMotion(-7, -240, before.generation(), 110, 120);
        assertEquals(image, service.scrollSnapshot());
        assertEquals(7, image.x());
        assertEquals(240, image.y());
        assertEquals(before.generation() + 1, image.generation());
        var reversed = service.commitScrollMotion(3, 80, null, 130, 170);
        assertEquals(4, reversed.x());
        assertEquals(160, reversed.y());
        assertNull(service.commitScrollMotion(0, 900, image.generation(), 135, 180));
        assertEquals(reversed, service.scrollSnapshot());
        assertEquals(0, ((CaptureCamera.Pose) field(service, "trackerPose")).generation());
        CaptureCamera camera = (CaptureCamera) field(service, "cameraState");
        for (var baseline : List.of(before, image)) {
            var phase = camera.resolve(new CaptureCamera.Request(1, 1, 1, 100, baseline),
                    CaptureTimeReference.verifiedPixelTime(100, 115, 120));
            assertEquals(image.x(), phase.scrollX);
            assertEquals(image.y(), phase.scrollY);
            assertEquals(image.generation(), phase.motionGeneration);
        }
        var late = camera.resolve(new CaptureCamera.Request(1, 1, 1, 120, image),
                CaptureTimeReference.accessibility(true, 120, 140, 150));
        assertEquals(reversed.y(), late.scrollY);
        assertEquals(reversed.generation(), late.motionGeneration);
        assertFalse(late.pixelTimeKnown);
    }

    @Test public void textOnlyCommitRechecksBothTextSourcesAfterScreenRead() throws Exception {
        try (var recording = com.subhub.app.diagnostics.CensorLabCensorSession.acquire()) {
            exerciseTextOnlyCommit();
        }
    }

    private void exerciseTextOnlyCommit() throws Exception {
        var ctor = CensorScreenState.class.getDeclaredConstructor(java.util.function.BooleanSupplier.class);
        ctor.setAccessible(true);
        var attach = android.content.ContextWrapper.class.getDeclaredMethod(
                "attachBaseContext", android.content.Context.class);
        attach.setAccessible(true);
        var update = AccessibilityLegacyPipeline.class.getDeclaredMethod("updateBelowMinimumTextTracks",
                NativeImageSizeSnapshot.Source.class, int.class, long.class, int.class, int.class);
        update.setAccessible(true);
        var retire = AccessibilityLegacyPipeline.class.getDeclaredMethod("retireBelowMinimumVisuals",
                NativeImageSizeSnapshot.Source.class, int.class);
        retire.setAccessible(true);
        var text = new com.subhub.app.detection.text.TextSmutConfig(true, 1, null);
        for (String change : List.of("current", "content", "window", "locked", "motion", "activation")) {
            var service = freshPipeline();
            attach.invoke(field(service, "host"),
                    androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().getTargetContext());
            var config = DetectorConfig.builder().motionPrediction(false).build();
            var tracker = new ObjectTracker(config);
            AccessibilityPipelineFixture.set(service, "running", true);
            AccessibilityPipelineFixture.set(service, "nativeImageTextOnly", true);
            AccessibilityPipelineFixture.set(service, "detectorConfig", config);
            AccessibilityPipelineFixture.set(service, "textSmutConfig", text);
            AccessibilityPipelineFixture.set(service, "tracker", tracker);
            var window = (java.util.concurrent.atomic.AtomicInteger) field(service, "activeApplicationWindowId");
            window.set(7);
            var content = (AtomicLong) field(service, "nativeImageContentGeneration");
            var epoch = (CaptureEpoch) field(service, "captureEpoch");
            long scene = ((AtomicLong) field(service, "textSceneGeneration")).get();
            long document = ((AtomicLong) field(service, "visualDocumentEpoch")).get();
            var source = new NativeImageSizeSnapshot.Source(service, config, epoch.token(), document,
                    content.get(), service.scrollSnapshot().generation());
            Object lock = field(service, "sceneLifecycleLock");
            var armed = new AtomicBoolean();
            var reads = new AtomicLong();
            var screen = ctor.newInstance((java.util.function.BooleanSupplier) () -> {
                assertFalse(Thread.holdsLock(lock));
                if (!armed.get()) return true;
                reads.incrementAndGet();
                switch (change) {
                    case "content" -> content.incrementAndGet();
                    case "window" -> window.incrementAndGet();
                    case "locked" -> { return false; }
                    case "activation" -> epoch.invalidate();
                    case "motion" -> service.commitScrollMotion(0, -50, null, 1, 1);
                }
                return true;
            });
            AccessibilityPipelineFixture.set(service, "censorScreen", screen);
            assertEquals(document, retire.invoke(service, source, 7));
            long now = SystemClock.uptimeMillis();
            var nativeLine = new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                    new BBox(30, 120, 160, 20), true, false,
                    Detection.ObservationSource.ACCESSIBILITY, Detection.GeometryQuality.EXACT, "synthetic:line");
            var ocrLine = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .96f,
                    new BBox(30, 500, 160, 20), true, false,
                    Detection.ObservationSource.OCR, Detection.GeometryQuality.ESTIMATED, null);
            seedNativeSnapshot(service, new TextDetectionSnapshot(
                    List.of(nativeLine), 500, 1000, 0L, 0L, now, epoch.token(), scene, text));
            seedOcrSnapshot(service, new TextDetectionSnapshot(
                    List.of(ocrLine), 500, 1000, 0L, 0L, now, epoch.token(), scene, text));
            armed.set(true);
            // Lab-owned input exercises the actual tracker without persisting user effects.
            assertEquals(change, change.equals("current"), update.invoke(service, source, 7, document, 500, 1000));
            assertEquals(change, 1L, reads.get());
            var stored = (java.util.Map<?, ?>) field(tracker, "tracks");
            assertEquals(change, change.equals("current") ? 2 : 0, stored.size());
            if (change.equals("current")) {
                // Only anchored native text is visible on the first observation.
                assertEquals(1, tracker.activeTracks().size());
                assertEquals(Detection.ObservationSource.ACCESSIBILITY,
                        tracker.activeTracks().get(0).getObservationSource());
                assertEquals(true, update.invoke(service, source, 7, document, 500, 1000));
                assertEquals(2L, reads.get());
                assertEquals(2, tracker.activeTracks().size());
                for (var track : tracker.activeTracks()) assertEquals(2, track.getFramesTracked());
                assertTrue(tracker.activeTracks().stream().anyMatch(track ->
                        track.getObservationSource() == Detection.ObservationSource.OCR));

                // Introducing and removing a separate image cannot move or recount a caption.
                var initial = tracker.activeTracks();
                assertEquals(nativeLine.getBox(), initial.get(0).getRawBox());
                assertEquals(ocrLine.getBox(), initial.get(1).getRawBox());
                AccessibilityPipelineFixture.set(service, "nativeImageTextOnly", false);
                var sources = new InferenceScrollReprojector.TextSources(
                        new InferenceScrollReprojector.TextSource(List.of(nativeLine), 500, 1000, 0, 0),
                        new InferenceScrollReprojector.TextSource(List.of(ocrLine), 500, 1000, 0, 0));
                for (int frame = 3; frame <= 5; frame++) {
                    var image = new Detection("FACE_FEMALE", "face", .97f,
                            new BBox(200, 680, 180, 180), false, true);
                    var mixed = tracker.update(InferenceScrollReprojector.fuseAtViewport(
                            List.of(image), sources, 500, 1000, 500, 1000, 0, 0, 0, 0));
                    assertEquals(3, mixed.size());
                    for (int i = 0; i < 2; i++) {
                        assertEquals(initial.get(i).getId(), mixed.get(i).getId());
                        assertEquals(initial.get(i).getRawBox(), mixed.get(i).getRawBox());
                        assertEquals(frame, mixed.get(i).getFramesTracked());
                        assertEquals(frame == 5, mixed.get(i).isConfirmed());
                    }
                }
                long textDocument = (long) retire.invoke(service, source, 7);
                assertTrue(textDocument > document);
                assertEquals(true, update.invoke(service, source, 7, textDocument, 500, 1000));
                var returned = tracker.activeTracks();
                assertEquals(2, returned.size());
                for (int i = 0; i < 2; i++) {
                    assertEquals(initial.get(i).getId(), returned.get(i).getId());
                    assertEquals(initial.get(i).getRawBox(), returned.get(i).getRawBox());
                    assertEquals(6, returned.get(i).getFramesTracked());
                    assertEquals(0, returned.get(i).getFramesMissing());
                    assertTrue(returned.get(i).isConfirmed());
                }
            }
        }
    }

    @Test public void imageSizeRequiresSettledScrollAndFreshOwnershipAcrossScreenRead() throws Exception {
        var service = freshPipeline();
        var config = DetectorConfig.builder().build();
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "detectorConfig", config);
        ((java.util.concurrent.atomic.AtomicInteger) field(service, "activeApplicationWindowId")).set(7);
        var content = (AtomicLong) field(service, "nativeImageContentGeneration");
        var source = new NativeImageSizeSnapshot.Source(service, config,
                ((CaptureEpoch) field(service, "captureEpoch")).token(),
                ((AtomicLong) field(service, "visualDocumentEpoch")).get(), content.get(),
                service.scrollSnapshot().generation());
        var current = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                "nativeImageSourceCurrent", NativeImageSizeSnapshot.Source.class, int.class);
        current.setAccessible(true);
        var constructor = CensorScreenState.class.getDeclaredConstructor(java.util.function.BooleanSupplier.class);
        constructor.setAccessible(true);
        var samples = new AtomicLong();
        var invalidate = new AtomicBoolean();
        var screen = constructor.newInstance((java.util.function.BooleanSupplier) () -> {
            samples.incrementAndGet();
            if (invalidate.get()) content.incrementAndGet();
            return true;
        });
        AccessibilityPipelineFixture.set(service, "censorScreen", screen);
        samples.set(0);
        var worker = new java.util.ArrayDeque<Runnable>();
        var deliveries = new java.util.ArrayDeque<SerialOwnedLookup.Lease>();
        try (SerialOwnedLookup<Integer> queue = new SerialOwnedLookup<>(1, worker::add,
                (value, lease) -> deliveries.add(lease), value -> {}, (value, error) -> fail())) {
            AccessibilityPipelineFixture.set(service, "scrollLookup", queue);
            assertEquals(SerialOwnedLookup.Offer.ACCEPTED, queue.offer(1));
            assertEquals(false, current.invoke(service, source, 7));
            worker.removeFirst().run();
            assertEquals(false, current.invoke(service, source, 7));
            assertEquals(0, samples.get());
            deliveries.removeFirst().release();
            assertEquals(true, current.invoke(service, source, 7));
            assertEquals(1, samples.get());
            invalidate.set(true);
            assertEquals(false, current.invoke(service, source, 7));
            assertEquals(false, current.invoke(service, source, 7));
            assertEquals(2, samples.get());
        }
    }

    @Test public void committedImageShiftCannotBeReplayedByListPositionOrIndex() throws Exception {
        var service = freshPipeline();
        ((java.util.concurrent.atomic.AtomicInteger) field(service, "activeApplicationWindowId")).set(7);
        long epoch = ((CaptureEpoch) field(service, "captureEpoch")).token();
        var history = (AccessibilityLegacyPipeline.ScrollHistory) field(service, "scrollHistory");
        for (boolean indexed : new boolean[]{false, true}) {
            for (int sign : new int[]{1, -1}) {
                history.resolver.reset();
                var event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED);
                try {
                    event.setScrollX(100);
                    event.setScrollY(indexed ? -1 : 600);
                    event.setFromIndex(indexed ? 10 : -1);
                    event.setToIndex(indexed ? 14 : -1);
                    assertFalse(history.resolver.resolve(event, 1080, 2400, "list").moved());
                    var request = service.bindCapture(epoch, 7, 100);
                    long generation = request.baseline().generation();
                    assertNull(service.commitFrameMotion(request, 50, 0, generation + 1, 110, 125));
                    event.setScrollX(140);
                    assertEquals(-40, history.resolver.resolve(event, 1080, 2400, "list").dx);
                    var image = service.commitFrameMotion(request, 0, -480 * sign, generation, 110, 125);
                    assertNotNull(image);
                    event.setScrollY(indexed ? -1 : 600 + 480 * sign);
                    event.setFromIndex(indexed ? 10 + sign : -1);
                    event.setToIndex(indexed ? 14 + sign : -1);
                    assertFalse(history.resolver.resolve(event, 1080, 2400, "list").moved());
                    assertTrue(service.claimFrameShift(request, image.generation(), true));
                    event.setScrollY(indexed ? -1 : 600);
                    event.setFromIndex(indexed ? 10 : -1);
                    event.setToIndex(indexed ? 14 : -1);
                    assertEquals(480 * sign, history.resolver.resolve(event, 1080, 2400, "list").dy);
                    event.setScrollX(180);
                    assertEquals(-40, history.resolver.resolve(event, 1080, 2400, "list").dx);
                } finally {
                    event.recycle();
                }
            }
        }
    }

    @Test public void reloadRetiresOnlyUndeliveredFrameMotion() throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        ((java.util.concurrent.atomic.AtomicInteger) field(service, "activeApplicationWindowId")).set(7);
        long epoch = ((CaptureEpoch) field(service, "captureEpoch")).token();
        var request = service.bindCapture(epoch, 7, 100);
        var shown = service.commitFrameMotion(request, 8, -240, request.baseline().generation(), 110, 125);
        assertTrue(service.claimFrameShift(request, shown.generation(), true));
        var pending = service.commitFrameMotion(request, -4, -180, shown.generation(), 150, 165);
        var reversal = service.commitScrollMotion(0, 70, null, 170, 180);
        assertEquals(350, reversal.y());

        service.invalidateProvisionalDocument();
        var fresh = service.bindCapture(epoch, 7, 200);
        assertEquals(-8, fresh.baseline().x());
        assertEquals(170, fresh.baseline().y());
        assertFalse(service.claimFrameShift(request, pending.generation(), true));
        assertNull(((CaptureCamera) field(service, "cameraState")).resolve(request,
                CaptureTimeReference.accessibility(true, 100, 160, 165)));
        var next = service.commitFrameMotion(fresh, 0, 40, fresh.baseline().generation(), 210, 220);
        assertEquals(130, next.y());
        assertTrue(service.claimFrameShift(fresh, next.generation(), true));
        assertFalse(service.claimFrameShift(fresh, next.generation(), true));
        service.invalidateProvisionalDocument();
        assertEquals(next, service.scrollSnapshot());
    }

    @Test public void reloadWhileFrameWaitsForCameraRejectsOldDisplacement() throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        ((java.util.concurrent.atomic.AtomicInteger) field(service, "activeApplicationWindowId")).set(7);
        long epoch = ((CaptureEpoch) field(service, "captureEpoch")).token();
        var request = service.bindCapture(epoch, 7, 100);
        var before = request.baseline();
        var pending = new java.util.concurrent.FutureTask<>(() ->
                service.commitFrameMotion(request, 0, -180, before.generation(), 110, 125));
        Thread worker = new Thread(pending, "waiting-frame");
        synchronized (field(service, "cameraState")) {
            worker.start();
            long deadline = SystemClock.uptimeMillis() + 2000;
            while (worker.getState() != Thread.State.BLOCKED && !pending.isDone()
                    && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(1);
            assertEquals(Thread.State.BLOCKED, worker.getState());
            service.invalidateProvisionalDocument();
        }
        assertNull(pending.get(2, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(before, service.scrollSnapshot());
        var fresh = service.bindCapture(epoch, 7, 130);
        assertNotEquals(request.document(), fresh.document());
        assertEquals(before.y() - 42,
                service.commitFrameMotion(fresh, 0, 42, before.generation(), 140, 150).y());
    }

    @Test public void unresolvedEventExcludesCompetingImageMotionUntilDelivery() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        var before = service.scrollSnapshot();
        var worker = new java.util.ArrayDeque<Runnable>();
        var deliveries = new java.util.ArrayDeque<SerialOwnedLookup.Lease>();
        try (SerialOwnedLookup<Integer> queue = new SerialOwnedLookup<>(1, worker::add,
                (value, lease) -> deliveries.add(lease), value -> {}, (value, error) -> fail())) {
            AccessibilityPipelineFixture.set(service, "scrollLookup", queue);
            assertEquals(SerialOwnedLookup.Offer.ACCEPTED, queue.offer(1));
            assertNull(service.commitScrollMotion(0, -67, before.generation(), 107072, 107149));
            worker.removeFirst().run();
            assertNull(service.commitScrollMotion(0, -67, before.generation(), 107072, 107270));
            assertEquals(before, service.scrollSnapshot());
            var event = service.commitScrollMotion(0, -250, null, 106026, 107343);
            deliveries.removeFirst().release();
            assertNull(service.commitScrollMotion(0, -67, before.generation(), 107072, 107344));
            assertEquals(250, event.y());
            assertEquals(before, field(service, "trackerPose"));
            var fallback = service.commitScrollMotion(0, 40, event.generation(), 109000, 109020);
            assertEquals(210, fallback.y());
        }
    }

    @Test public void continuousServiceScenesSurviveMotionButNotNavigationOrSupersession() throws Exception {
        for (boolean settled : new boolean[] {false, true}) {
            AccessibilityLegacyPipeline service = freshPipeline();
            long now = SystemClock.uptimeMillis();
            var scene = begin(service, 1, now, settled, true);
            SceneTransactionCoordinator coordinator = coordinator(service);
            for (int reversal = 0; reversal < 8; reversal++) motion(service);
            assertFalse(scene.cancelled());
            assertEquals(SceneTransactionCoordinator.Status.COMMITTED, complete(service, scene));
            motion(service);
            assertFalse(coordinator.canPresent(scene, false, false));
            assertTrue(coordinator.markReady(scene));
            assertTrue(coordinator.canPresent(scene, false, false));
            var replacement = begin(service, 2, now + 2, settled, true);
            // Staging/capture does not supersede available presentation or an executing scene.
            assertFalse(scene.cancelled());
            assertTrue(coordinator.canPresent(scene, false, false));
            assertEquals(SceneTransactionCoordinator.Status.COMMITTED, complete(service, replacement));
            motion(service);
            assertTrue(coordinator.canPresent(scene, false, true));
            assertTrue(coordinator.canPresent(scene, true, false));
            assertFalse(coordinator.canPresent(scene, true, true));
            assertFalse(coordinator.canPresent(replacement, false, false));
            assertTrue(coordinator.markReady(replacement));
            assertTrue(scene.cancelled());
            assertFalse(coordinator.canPresent(scene, false, false));
            assertTrue(coordinator.canPresent(replacement, false, false));
            motion(service);
            assertFalse(replacement.cancelled());
            Method invalidate = AccessibilityLegacyPipeline.class.getDeclaredMethod("invalidateCurrentScene", String.class);
            invalidate.setAccessible(true);
            invalidate.invoke(service, "test-document-change");
            assertTrue(replacement.cancelled());
            assertEquals(SceneTransactionCoordinator.Status.DROPPED_CLOSED,
                    coordinator.submitCompletedFast(replacement));
        }
    }

    @Test public void singlePassRejectsMotionDuringInferenceAndAcceptsAFreshReplacement() throws Exception {
        var service = freshPipeline();
        long now = SystemClock.uptimeMillis();
        activateSceneFixture(service);
        var mode = AccessibilityLegacyPipeline.scenePresentationMode(false, true);
        var old = AccessibilityLegacyPipeline.stageScene(1, 1, service.scrollSnapshot().generation(),
                now, now, mode, false, false);
        var moved = service.commitScrollMotion(0, -230, null, now, now + 1);
        assertNull(complete(service, old));
        assertTrue(old.cancelled());
        var owner = coordinator(service);
        assertNull(owner.currentKey());
        assertFalse(owner.markReady(old));
        var fresh = AccessibilityLegacyPipeline.stageScene(1, 2, moved.generation(),
                now + 2, now + 2, mode, false, false);
        assertEquals(SceneTransactionCoordinator.Status.COMMITTED, complete(service, fresh));
        assertTrue(owner.markReady(fresh));
        assertTrue(owner.canPresent(fresh, false, false));
        motion(service);
        assertFalse(owner.canPresent(fresh, false, false));
    }

    @Test public void nonContinuousServiceSceneStillClosesForMotion() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        long now = SystemClock.uptimeMillis();
        var scene = begin(service, 1, now, false, false);
        assertEquals(SceneTransactionCoordinator.Status.COMMITTED, complete(service, scene));
        motion(service);
        assertTrue(scene.cancelled());
        assertEquals(SceneTransactionCoordinator.Status.DROPPED_CLOSED,
                coordinator(service).submitCompletedFast(scene));
    }

    @Test public void qualityScreenChecksReleaseMotionAndRevalidateBeforePresentation() throws Exception {
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var context = instrumentation.getTargetContext();
        var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            try (var overlay = new com.subhub.app.overlay.OverlayController(context)) {
                for (String surface : List.of("", "feed")) {
                    for (String change : List.of("current", "scroll", "screen", "activation", "window", "size")) {
                        var service = freshPipeline();
                        Method attach = android.content.ContextWrapper.class.getDeclaredMethod(
                                "attachBaseContext", android.content.Context.class);
                        attach.setAccessible(true);
                        attach.invoke(field(service, "host"), context);
                        AccessibilityPipelineFixture.set(service, "overlay", overlay);
                        try {
                            exerciseQualityCommit(service, workers, surface, change);
                        } finally {
                            AccessibilityPipelineFixture.set(service, "overlay", null);
                        }
                    }
                }
            }
            return null;
        });
        try {
            instrumentation.runOnMainSync(check);
            check.get();
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    private static void exerciseQualityCommit(AccessibilityLegacyPipeline service,
            java.util.concurrent.ExecutorService workers, String surface, String change) throws Exception {
        var camera = field(service, "cameraState");
        var cache = field(service, "worldCacheLock");
        var constructor = CensorScreenState.class.getDeclaredConstructor(java.util.function.BooleanSupplier.class);
        constructor.setAccessible(true);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var block = new AtomicBoolean();
        var screen = constructor.newInstance((java.util.function.BooleanSupplier) () -> {
            assertFalse(Thread.holdsLock(camera));
            assertFalse(Thread.holdsLock(cache));
            if (block.compareAndSet(true, false)) {
                entered.countDown();
                try { assertTrue(resume.await(5, java.util.concurrent.TimeUnit.SECONDS)); }
                catch (InterruptedException stopped) { throw new AssertionError(stopped); }
            }
            return true;
        });
        AccessibilityPipelineFixture.set(service, "censorScreen", screen);
        Method bounds = AccessibilityLegacyPipeline.class.getDeclaredMethod("screenBounds");
        bounds.setAccessible(true);
        var viewport = (android.graphics.Rect) bounds.invoke(service);
        int w = viewport.width(), h = viewport.height();
        AccessibilityPipelineFixture.set(service, "activeScrollSurfaceKey", surface);
        AccessibilityPipelineFixture.set(service, "latestCapture",
                new CaptureViewport.Basis(w, h, CaptureViewport.FULL, null));
        ((AtomicLong) field(service, "fastSubmissionSequence")).set(1);
        long now = SystemClock.uptimeMillis();
        var scene = begin(service, 1, now, true, false);
        Object frame = construct("QualityInferenceFrame", null, null, 1L, 0L, 0L, 1L, w, h, 320,
                CaptureTimeReference.accessibility(true, now, now, now), 1L, 1L, surface, 0L, true,
                w, h, 1, scene, CaptureViewport.FULL, new java.util.concurrent.atomic.AtomicReference<>());
        block.set(true);
        var presentation = workers.submit(() -> {
            if (surface.isEmpty()) {
                Method current = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                        "lateQualitySceneIsCurrent", frame.getClass());
                current.setAccessible(true);
                return (Boolean) current.invoke(service, frame);
            }
            Method stamp = AccessibilityLegacyPipeline.class.getDeclaredMethod("backfillStamp", frame.getClass());
            stamp.setAccessible(true);
            Method observe = AccessibilityLegacyPipeline.class.getDeclaredMethod("observeQualityBackfill",
                    frame.getClass(), QualityBackfillCoordinator.BackfillStamp.class, List.class,
                    long.class, boolean.class, QualityTilePlanner.Tile.class);
            observe.setAccessible(true);
            var result = (QualityBackfillCoordinator.ObservationResult) observe.invoke(service, frame,
                    stamp.invoke(service, frame), List.of(face(40)), now, true, QualityTilePlanner.selectContinuous(w, h, 0));
            assertTrue(AccessibilityLegacyPipeline.qualityObservationAccepted(result.status()));
            var slot = (QualityPresentationSlot<?, ?>) field(service, "pendingLateQualityPresentation");
            return slot.invalidate() != null;
        });
        try {
            if (!entered.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
                if (presentation.isDone()) presentation.get();
                fail("No screen sample for " + surface + "/" + change);
            }
            workers.submit(() -> {
                switch (change) {
                    case "scroll" -> assertNotNull(service.commitScrollMotion(0, -50, null, now + 1, now + 1));
                    case "screen" -> {
                        screen.refresh(android.content.Intent.ACTION_SCREEN_OFF);
                        screen.refresh(android.content.Intent.ACTION_SCREEN_ON);
                    }
                    case "activation" -> ((CaptureEpoch) field(service, "captureEpoch")).invalidate();
                    case "window" -> ((java.util.concurrent.atomic.AtomicInteger)
                            field(service, "activeApplicationWindowId")).incrementAndGet();
                    case "size" -> AccessibilityPipelineFixture.set(service, "latestCapture",
                            new CaptureViewport.Basis(w + 1, h, CaptureViewport.FULL, null));
                }
                return null;
            }).get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(presentation.isDone());
        } finally {
            resume.countDown();
        }
        assertEquals(surface + "/" + change, change.equals("current"),
                presentation.get(2, java.util.concurrent.TimeUnit.SECONDS).booleanValue());
    }

    @Test public void blockedFastScreenCheckAllowsScrollAndRejectsRetiredResults() throws Exception {
        var constructor = CensorScreenState.class.getDeclaredConstructor(java.util.function.BooleanSupplier.class);
        constructor.setAccessible(true);
        var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (String change : List.of("scroll", "screen", "activation")) {
                var service = freshPipeline();
                var scene = begin(service, 1, SystemClock.uptimeMillis(), false, false);
                var entered = new java.util.concurrent.CountDownLatch(1);
                var resume = new java.util.concurrent.CountDownLatch(1);
                var block = new AtomicBoolean();
                var screen = constructor.newInstance((java.util.function.BooleanSupplier) () -> {
                    if (block.compareAndSet(true, false)) {
                        entered.countDown();
                        try { assertTrue(resume.await(5, java.util.concurrent.TimeUnit.SECONDS)); }
                        catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                    }
                    return true;
                });
                AccessibilityPipelineFixture.set(service, "censorScreen", screen);
                block.set(true);
                var completion = workers.submit(() -> complete(service, scene));
                try {
                    assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
                    workers.submit(() -> {
                        switch (change) {
                            case "scroll" -> {
                                service.commitScrollMotion(0, -50, null, 1, 1);
                                motion(service);
                            }
                            case "screen" -> {
                                screen.refresh(android.content.Intent.ACTION_SCREEN_OFF);
                                screen.refresh(android.content.Intent.ACTION_SCREEN_ON);
                            }
                            case "activation" -> ((CaptureEpoch) field(service, "captureEpoch")).invalidate();
                        }
                        return null;
                    }).get(2, java.util.concurrent.TimeUnit.SECONDS);
                    assertFalse(completion.isDone());
                } finally {
                    resume.countDown();
                }
                assertNull(change, completion.get(2, java.util.concurrent.TimeUnit.SECONDS));
                assertTrue(change, scene.cancelled());
                assertNull(change, coordinator(service).currentKey());
            }
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test public void completedResultStillRejectsStructuralAndMotionScopeChanges() throws Exception {
        for (String scope : new String[] {"epoch", "document", "window", "motion", "stopped"}) {
            AccessibilityLegacyPipeline service = freshPipeline();
            var scene = begin(service, 1, SystemClock.uptimeMillis(), false, false);
            if (scope.equals("epoch")) ((CaptureEpoch) field(service, "captureEpoch")).invalidate();
            if (scope.equals("document")) ((AtomicLong) field(service, "visualDocumentEpoch")).incrementAndGet();
            if (scope.equals("motion")) service.commitScrollMotion(0, -1, null, 1, 1);
            if (scope.equals("window")) ((java.util.concurrent.atomic.AtomicInteger)
                    field(service, "activeApplicationWindowId")).set(2);
            if (scope.equals("stopped")) {
                Field running = AccessibilityLegacyPipeline.class.getDeclaredField("running");
                running.setAccessible(true);
                running.setBoolean(service, false);
            }
            assertNull(scope, complete(service, scene));
            assertTrue(scope, scene.cancelled());
            assertNull(scope, coordinator(service).currentKey());
        }
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 28)
    @Test public void sameWindowNavigationRetiresScrollOriginsButKeepsNewDeltas() throws Exception {
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
        AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED);
        try {
            var old = ((AccessibilityLegacyPipeline.ScrollHistory) field(service, "scrollHistory")).resolver;
            event.setScrollY(900);
            event.setFromIndex(8);
            event.setToIndex(17);
            assertFalse(old.resolve(event, 600, 1000, "same").moved());
            service.invalidateProvisionalDocument();
            var current = ((AccessibilityLegacyPipeline.ScrollHistory) field(service, "scrollHistory")).resolver;
            assertNotSame(old, current);
            event.setScrollY(100);
            event.setFromIndex(1);
            event.setToIndex(10);
            // Control simulates a late callback still holding the retired history.
            assertEquals(800, old.resolve(event, 600, 1000, "same").dy);
            assertFalse(current.resolve(event, 600, 1000, "same").moved());
            event.setScrollY(120);
            assertEquals(-20, current.resolve(event, 600, 1000, "same").dy);
            event.setFromIndex(2);
            event.setToIndex(11);
            assertEquals(-100, current.resolve(event, 600, 1000, "same").dy);
            service.invalidateProvisionalDocument();
            var next = ((AccessibilityLegacyPipeline.ScrollHistory) field(service, "scrollHistory")).resolver;
            event.setScrollDeltaY(-45);
            assertEquals(45, next.resolve(event, 600, 1000, "same").dy);
        } finally { event.recycle(); }
    }

    @Test public void staleScrollSkipsScreenReadAndLiveScrollRechecksAfterIt() throws Exception {
        var service = freshPipeline();
        begin(service, 1, SystemClock.uptimeMillis(), false, true);
        AccessibilityPipelineFixture.set(service, "foregroundPackage", "fixture");
        var generation = (AtomicLong) field(service, "scrollInputGeneration");
        var reads = new AtomicLong();
        var revoke = new AtomicBoolean();
        var unlocked = new AtomicBoolean(true);
        var constructor = CensorScreenState.class.getDeclaredConstructor(java.util.function.BooleanSupplier.class);
        constructor.setAccessible(true);
        var screen = constructor.newInstance((java.util.function.BooleanSupplier) () -> {
            reads.incrementAndGet();
            if (revoke.getAndSet(false)) generation.incrementAndGet();
            return unlocked.get();
        });
        AccessibilityPipelineFixture.set(service, "censorScreen", screen);
        reads.set(0);
        var scope = new ScrollLookupScope(1, 0, 1, 1, 1, "fixture", false);
        assertFalse(service.scrollLookupExternalCurrent(new ScrollLookupScope(1, 0, 1, 1, 2, "fixture", false)));
        assertFalse(service.scrollLookupExternalCurrent(new ScrollLookupScope(0, 0, 1, 1, 1, "fixture", false)));
        AccessibilityPipelineFixture.set(service, "recognitionActive", false);
        assertFalse(service.scrollLookupExternalCurrent(scope));
        assertEquals(0L, reads.get());
        AccessibilityPipelineFixture.set(service, "recognitionActive", true);
        assertTrue(service.scrollLookupExternalCurrent(scope));
        assertEquals(1L, reads.get());
        revoke.set(true);
        assertFalse(service.scrollLookupExternalCurrent(scope));
        assertFalse(service.scrollLookupExternalCurrent(scope));
        assertEquals(2L, reads.get());
        unlocked.set(false);
        assertFalse(service.scrollLookupExternalCurrent(new ScrollLookupScope(1, 1, 1, 1, 1, "fixture", false)));
        assertEquals(3L, reads.get());
    }

    @Test public void queuedJumpRetiresOnlyItsOwnDocumentAndReleasesDelivery() throws Exception {
        for (boolean changed : new boolean[]{false, true}) {
            var service = freshPipeline();
            long now = SystemClock.uptimeMillis();
            begin(service, 1, now, false, true);
            AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
            AccessibilityPipelineFixture.set(service, "foregroundPackage", "fixture");
            var document = (AtomicLong) field(service, "visualDocumentEpoch");
            Class<?> type = Class.forName(AccessibilityLegacyPipeline.class.getName() + "$PendingScrollEvent");
            var constructor = type.getDeclaredConstructors()[0];
            constructor.setAccessible(true);
            var resolve = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                    "resolveScrollLookup", type, SerialOwnedLookup.Lease.class);
            resolve.setAccessible(true);
            var event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED);
            try {
                Object pending = constructor.newInstance(event, 1L, now, 1L, 1L, 1, "fixture", 0L, false, true);
                Field scope = type.getDeclaredField("scope");
                scope.setAccessible(true);
                scope.set(pending, new ScrollLookupScope(1, 0, 1, 1, 1, "fixture", false));
                var released = new java.util.concurrent.atomic.AtomicInteger();
                var delivery = new java.util.concurrent.CountDownLatch(1);
                var lease = new SerialOwnedLookup.Lease() {
                    public boolean isCurrent() { return true; }
                    public void release() { released.incrementAndGet(); delivery.countDown(); }
                };
                if (changed) document.incrementAndGet();
                resolve.invoke(service, pending, lease);
                assertTrue(delivery.await(3, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(1, released.get());
                assertEquals(2L, document.get());
                assertEquals(changed ? 1L : 2L, service.scrollSnapshot().generation());
                assertEquals(0L, service.scrollSnapshot().y());
            } finally { event.recycle(); }
        }
    }

    @Test public void obsoleteLookupRecoveryCannotResetNewerDocument() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        long now = SystemClock.uptimeMillis();
        begin(service, 1, now, false, true);
        Field packageField = AccessibilityLegacyPipeline.class.getDeclaredField("foregroundPackage");
        packageField.setAccessible(true);
        packageField.set(service, "fixture");
        Class<?> pendingType = Class.forName(AccessibilityLegacyPipeline.class.getName() + "$PendingScrollEvent");
        Constructor<?> constructor = pendingType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED);
        try {
            Object pending = constructor.newInstance(event, 1L, now, 1L, 1L, 1, "fixture", 0L, false, false);
            // Synthetic scope explicitly matches everything except the now-obsolete document.
            Field scope = pendingType.getDeclaredField("scope");
            scope.setAccessible(true);
            scope.set(pending, new ScrollLookupScope(1, 0, 1, 1, 1, "fixture", false));
            ((AtomicLong) field(service, "visualDocumentEpoch")).set(2);
            Method recovery = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                    "recoverScrollLookupGap", pendingType, String.class);
            recovery.setAccessible(true);
            recovery.invoke(service, pending, "queue-age");
            assertEquals(2, ((AtomicLong) field(service, "visualDocumentEpoch")).get());
            assertEquals(1, service.scrollSnapshot().generation());
            assertEquals(0, service.scrollSnapshot().y());
        } finally { event.recycle(); }
    }

    @Test public void completedPresentationIsCoalescedBeforeBlockedMainAndReleasedOnce() throws Exception {
        java.util.ArrayDeque<Runnable> ticks = new java.util.ArrayDeque<>();
        java.util.ArrayList<Integer> presented = new java.util.ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger released = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<Throwable> mainFailure = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.CountDownLatch blocked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch unblock = new java.util.concurrent.CountDownLatch(1);
        var broker = new AccessibilityScenePresenter(new AccessibilityTaskQueues(), ticks::add, null);
        assertTrue(new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            blocked.countDown();
            try {
                if (!unblock.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    mainFailure.set(new AssertionError("Synthetic main block was not released"));
                }
            } catch (InterruptedException error) { mainFailure.set(error); }
        }));
        try {
            assertTrue(blocked.await(5, java.util.concurrent.TimeUnit.SECONDS));
            for (int id = 1; id <= 24; id++) {
                final int sceneId = id;
                broker.submit(new AccessibilityScenePresenter.Frame(() -> {
                    assertEquals(android.os.Looper.getMainLooper(), android.os.Looper.myLooper());
                    presented.add(sceneId);
                    released.incrementAndGet(); // Consumer adopts and releases this synthetic frame.
                }, released::incrementAndGet));
            }
            assertEquals("Only one callback can wait behind main", 1, ticks.size());
            assertEquals("Replaced frames close before main resumes", 23, released.get());
            assertTrue(presented.isEmpty());
            unblock.countDown();
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                    .runOnMainSync(() -> ticks.removeFirst().run());
            assertNull(mainFailure.get());
            assertEquals(List.of(24), presented);
            assertEquals(24, released.get());
            broker.submit(new AccessibilityScenePresenter.Frame(
                    () -> fail("Closed presenter must not publish"), released::incrementAndGet));
            broker.close();
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                    .runOnMainSync(() -> ticks.removeFirst().run());
            assertEquals(25, released.get());
        } finally {
            unblock.countDown();
            broker.close();
        }
    }

    @Test public void workerRequestsTheMainDisplayAndRejectedTurnsReleaseTheirFrames() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var owner = new java.util.concurrent.atomic.AtomicReference<AccessibilityScenePresenter>();
        instrumentation.runOnMainSync(() -> owner.set(service.createScenePresenter()));
        var queues = AccessibilityLegacyPipeline.class.getDeclaredField("pipelineCallbacks");
        queues.setAccessible(true);
        var callbacks = (AccessibilityTaskQueues) queues.get(service);
        var presented = new java.util.concurrent.CountDownLatch(1);
        var released = new java.util.concurrent.atomic.AtomicInteger();
        var onMain = new AtomicBoolean();
        try (var presenter = owner.get()) {
            presenter.submit(new AccessibilityScenePresenter.Frame(() -> {
                onMain.set(android.os.Looper.myLooper() == android.os.Looper.getMainLooper());
                presented.countDown();
            }, released::incrementAndGet));
            assertTrue(presented.await(5, java.util.concurrent.TimeUnit.SECONDS));
            instrumentation.runOnMainSync(() -> {});
            assertTrue(onMain.get());
            assertEquals(0, released.get());
            callbacks.seal(() -> {});
            assertTrue(callbacks.drained());
            presenter.submit(new AccessibilityScenePresenter.Frame(
                    () -> fail("Sealed queue presented pixels"), released::incrementAndGet));
            assertEquals(1, released.get());
        }
        assertEquals(1, released.get());
    }

    @Test public void fastWithdrawalWakesIdleOverlayWithoutAPublication() throws Exception {
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        var service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "running", true);
        AccessibilityPipelineFixture.set(service, "activeScrollSurfaceKey", "test");
        var cache = (ContentSpaceRegionCache) field(service, "contentSpaceRegionCache");
        var old = new ContentSpaceRegionCache.Observation(7, "FACE_FEMALE", "face", 1f,
                new BBox(30, 60, 40, 40), true, false, 2, 0, false);
        long now = SystemClock.uptimeMillis();
        cache.observeCommittedScene(1, "test", now - 900, 0, 0, 100, 200, 100, 200, false, List.of(old));
        cache.observeCommittedScene(1, "test", now - 600, 0, 0, 100, 200, 100, 200, true, List.of());
        var base = cache.queryNearAsScreenDetections(1, "test", now - 300, 0, 0, 100, 200, 100, 200);
        assertEquals(1, base.size());
        var create = new java.util.concurrent.FutureTask<com.subhub.app.overlay.OverlayController>(
                () -> new com.subhub.app.overlay.OverlayController(instrumentation.getTargetContext()));
        instrumentation.runOnMainSync(create);
        var overlay = create.get();
        try {
            AccessibilityPipelineFixture.set(service, "overlay", overlay);
            var view = (android.view.View) field(overlay, "view");
            instrumentation.runOnMainSync(() ->
                    overlay.updateWorldWithCache(List.of(), base, 100, 200, null, 0, 0, 0, 0, 100, 200));
            assertEquals(android.view.View.VISIBLE, view.getVisibility());
            assertEquals(1, ((List<?>) field(view, "cachedTracks")).size());
            assertTrue(updateCache(service, List.of(), service.scrollSnapshot().generation(), true).isEmpty());
            assertEquals(0, cache.size());
            instrumentation.waitForIdleSync();
            // The test never submits the new frame or draws the view.
            assertEquals(android.view.View.INVISIBLE, view.getVisibility());
            assertTrue(((List<?>) field(view, "cachedTracks")).isEmpty());
        } finally {
            AccessibilityPipelineFixture.set(service, "overlay", null);
            instrumentation.runOnMainSync(overlay::close);
        }
    }

    @Test public void withdrawnRegionCannotRideTheNextScrollDraw() throws Exception {
        withReentryViewport((service, shift, cache, overlay, view) -> {
            int w = view.getWidth(), h = view.getHeight(), x = w / 2, y = h / 4;
            int step = 18;
            var old = new ContentSpaceRegionCache.Observation(7, "FACE_FEMALE", "face", 1f,
                    new BBox(x - 40, y - 40, 80, 80), true, false, 2, 0, false);
            var neighbor = new ContentSpaceRegionCache.Observation(8, "FACE_FEMALE", "face", 1f,
                    new BBox(x - 40, 2 * y - 40, 80, 80), true, false, 2, 0, false);
            long now = SystemClock.uptimeMillis();
            cache.observeCommittedScene(1, "feed", now - 900, 0, 0, w, h, w, h, false, List.of(old, neighbor));
            var base = cache.queryNearAsScreenDetections(1, "feed", now - 900, 0, 0, w, h, w, h);
            assertEquals(2, base.size());
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            var person = new Detection("FACE_FEMALE", "face", .99f,
                    new BBox(x - 40, 3 * y - 40, 80, 80), true, false);
            tracker.update(List.of(person));
            var live = tracker.update(List.of(person));
            overlay.updateWorldWithCache(live, base, w, h, null, 0, 0, 0, 0, w, h);
            cache.markDisplayed(base);
            var image = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            try {
                for (int miss = 1; miss <= 2; miss++) {
                    long at = now - (3 - miss) * 300L;
                    var evidence = AccessibilityLegacyPipeline.worldCacheEvidence(
                            SceneTransactionCoordinator.Mode.SETTLED_FAST_ONLY, true, at)
                            .fromCapture(CaptureTimeReference.accessibility(true, at, at, at));
                    // Hold the worker's prepared replacement. The current view can draw
                    // before a queued retirement or any later successful publication.
                    var update = cache.observeCommittedScene(1, "feed", at, 0, 0, w, h, w, h,
                            evidence, List.of(neighbor));
                    assertEquals(miss - 1, update.evicted);
                    assertEquals(3 - miss, cache.queryNearAsScreenDetections(
                            1, "feed", at, 0, 0, w, h, w, h).size());
                    assertEquals(3 - miss, ContentSpaceRegionCache.forDisplay(base).size());
                    if (miss == 2) {
                        assertFalse(cache.needsViewportQuery(1, "feed", 0, step, w, h, w, h));
                        long event = SystemClock.uptimeMillis();
                        shift.invoke(service, 0, -step, false, Integer.MAX_VALUE, event, event);
                        assertEquals(step, service.scrollSnapshot().y());
                    }
                    Method sample = view.getClass().getDeclaredMethod("setRenderTimeForTest", long.class);
                    sample.setAccessible(true);
                    sample.invoke(view, SystemClock.uptimeMillis() + 32L);
                    image.eraseColor(0);
                    view.draw(new android.graphics.Canvas(image));
                    if ("true".equals(androidx.test.platform.app.InstrumentationRegistry.getArguments()
                            .getString("capture_reentry"))) {
                        saveReentryPixels(view.getContext(), image, "withdraw-" + miss);
                    }
                    int dy = miss == 2 ? step : 0;
                    assertReentryPixel(view, image, x, 3 * y - dy, true);
                    assertReentryPixel(view, image, x, 2 * y - dy, true);
                    assertReentryPixel(view, image, x, y - dy, miss == 1);
                }
            } catch (AssertionError failure) {
                try { saveReentryPixels(view.getContext(), image, "withdraw-failed"); }
                catch (Exception problem) { failure.addSuppressed(problem); }
                throw failure;
            } finally { image.recycle(); }
        });
    }

    @Test public void retiredScrollSurfaceWithdrawsOnlyCachedPixelsBeforeTheNextCapture() throws Exception {
        withReentryViewport((service, shift, cache, overlay, view) -> {
            int w = view.getWidth(), h = view.getHeight(), x = w / 2, y = h / 4;
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            var person = new Detection("FACE_FEMALE", "face", .99f,
                    new BBox(x - 40, 3 * y - 40, 80, 80), true, false);
            tracker.update(List.of(person));
            var live = tracker.update(List.of(person));
            var entry = new ContentSpaceRegionCache.Observation(7, "FACE_FEMALE", "face", 1f,
                    new BBox(x - 40, y - 40, 80, 80), true, false, 2, 0, false);
            var feed = scrollOwner("feed");
            var other = scrollOwner("other");
            Method accept = AccessibilityLegacyPipeline.class.getDeclaredMethod("acceptScrollSurface",
                    String.class, feed.getClass(), long.class);
            Method disable = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                    "disableWorldCacheForUnstableSurface", feed.getClass(), String.class);
            Method handle = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                    "handleAccessibilityEvent", AccessibilityEvent.class);
            accept.setAccessible(true);
            disable.setAccessible(true);
            handle.setAccessible(true);
            AccessibilityPipelineFixture.set(service, "foregroundPackage", "fixture");
            var document = (AtomicLong) field(service, "visualDocumentEpoch");
            var image = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            try {
                for (String change : List.of("replacement", "unstable", "invalid")) {
                    long now = SystemClock.uptimeMillis();
                    accept.invoke(service, "feed", feed, now);
                    long current = document.get();
                    cache.observeCommittedScene(current, "feed", now, 0, 0, w, h, w, h, false, List.of(entry));
                    var base = cache.queryNearAsScreenDetections(current, "feed", now, 0, 0, w, h, w, h);
                    assertEquals(1, base.size());
                    overlay.updateWorldWithCache(live, base, w, h, null, 0, 0, 0, 0, w, h);
                    cache.markDisplayed(base);
                    // The same list and a delayed rejection of another list must keep both masks.
                    assertFalse((boolean) accept.invoke(service, "feed", feed, now));
                    disable.invoke(service, null, "other");
                    assertEquals(current, document.get());
                    image.eraseColor(0);
                    view.draw(new android.graphics.Canvas(image));
                    assertReentryPixel(view, image, x, y, true);
                    assertReentryPixel(view, image, x, 3 * y, true);
                    if (change.equals("replacement")) {
                        assertTrue((boolean) accept.invoke(service, "other", other, now));
                    } else if (change.equals("unstable")) {
                        disable.invoke(service, null, "feed");
                    } else {
                        var event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
                        try {
                            event.setPackageName("fixture");
                            event.setContentChangeTypes(AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_INVALID);
                            handle.invoke(service, event);
                        } finally {
                            event.recycle();
                        }
                    }
                    assertEquals(current + 1, document.get());
                    assertEquals(0, cache.size());
                    image.eraseColor(0);
                    view.draw(new android.graphics.Canvas(image));
                    assertReentryPixel(view, image, x, 3 * y, true);
                    assertReentryPixel(view, image, x, y, false);
                }
            } catch (AssertionError failure) {
                try { saveReentryPixels(view.getContext(), image, "surface-retirement-failure"); }
                catch (Exception problem) { failure.addSuppressed(problem); }
                throw failure;
            } finally {
                image.recycle();
            }
        });
    }

    private static AccessibilitySurfaceIdentityResolver.Identity scrollOwner(String id) {
        return new AccessibilitySurfaceIdentityResolver().resolveForNode(7, "fixture",
                new AccessibilitySurfaceIdentityResolver.Node() {
                    public boolean isScrollable() { return true; }
                    public String uniqueId() { return id; }
                    public String viewId() { return null; }
                    public String className() { return "android.widget.ScrollView"; }
                    public AccessibilitySurfaceIdentityResolver.Node parent() { return null; }
                    public void close() {}
                });
    }

    @Test public void shortReversalRestoresConfirmedDetailWithoutAnotherDetection() throws Exception {
        withReentryViewport((service, shift, cache, overlay, view) -> {
            int w = view.getWidth(), h = view.getHeight(), x = w / 2, y = h / 8;
            int departure = y + 40;
            assertTrue(departure < h / 3);
            long now = SystemClock.uptimeMillis();
            var detail = new ContentSpaceRegionCache.Observation(-1, "FACE_FEMALE", "face_female", 1f,
                    new BBox(x - 40, y - 40, 80, 80), true, false, 0, 0, true, null, true);
            cache.observeCommittedScene(1, "feed", now, 0, 0, w, h, w, h, false, List.of(detail));
            var base = cache.queryNearAsScreenDetections(1, "feed", now, 0, 0, w, h, w, h);
            assertTrue(base.isEmpty());
            overlay.updateWorldWithCache(List.of(), base, w, h, null, 0, 0, 0, 0, w, h);
            cache.markDisplayed(base);

            Method sample = view.getClass().getDeclaredMethod("setRenderTimeForTest", long.class);
            sample.setAccessible(true);
            var image = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            try {
                for (int distance : new int[]{departure - 1, departure}) {
                    now = SystemClock.uptimeMillis();
                    shift.invoke(service, 0, -distance, false, Integer.MAX_VALUE, now, now);
                    assertEquals(distance, service.scrollSnapshot().y());
                    now = SystemClock.uptimeMillis();
                    shift.invoke(service, 0, distance, false, Integer.MAX_VALUE, now, now);
                    assertEquals(0, service.scrollSnapshot().y());
                    sample.invoke(view, SystemClock.uptimeMillis() + 16L);
                    image.eraseColor(android.graphics.Color.TRANSPARENT);
                    view.draw(new android.graphics.Canvas(image));
                    if ("true".equals(androidx.test.platform.app.InstrumentationRegistry.getArguments()
                            .getString("capture_reentry"))) {
                        saveReentryPixels(view.getContext(), image,
                                distance == departure ? "full-return" : "partial-return");
                    }
                    assertReentryPixel(view, image, x, y, distance == departure);
                    assertReentryPixel(view, image, x, y + departure, false);
                }
            } catch (AssertionError failure) {
                try { saveReentryPixels(view.getContext(), image, "short-return-failure"); }
                catch (Exception problem) { failure.addSuppressed(problem); }
                throw failure;
            } finally {
                image.recycle();
            }
        });
    }

    @Test public void confirmedNeighborsKeepBothOuterEdgesOnReturn() throws Exception {
        withReentryViewport((service, shift, cache, overlay, view) -> {
            int w = view.getWidth(), h = view.getHeight(), x = w / 2, y = h / 8;
            int departure = y + 50;
            long now = SystemClock.uptimeMillis();
            var left = new ContentSpaceRegionCache.Observation(-1, "FACE_FEMALE", "face", .9f,
                    new BBox(x - 70, y - 50, 100, 100), true, false, 0, 0, true, null, true);
            var right = new ContentSpaceRegionCache.Observation(-1, "FACE_FEMALE", "face", .9f,
                    new BBox(x - 30, y - 50, 100, 100), true, false, 0, 0, true, null, true);
            cache.observeCommittedScene(1, "feed", now, 0, 0, w, h, w, h,
                    ContentSpaceRegionCache.Evidence.quality(now, new BBox(0, 0, w, h)), List.of(right, left));
            var base = cache.queryNearAsScreenDetections(1, "feed", now, 0, 0, w, h, w, h);
            assertTrue(base.isEmpty());
            checkNeighborReturn(service, shift, cache, overlay, view, base, now, departure, 0, "neighbor-return");
        });
    }

    @Test public void returningFastNeighborsLeaveNoMaskAtTheOldEdge() throws Exception {
        withReentryViewport((service, shift, cache, overlay, view) -> {
            int w = view.getWidth(), h = view.getHeight(), x = w / 2, y = h / 8;
            long now = SystemClock.uptimeMillis();
            // The first returning hit overlaps both anchors. The second can reclaim only the right one.
            for (int pass = 0; pass < 2; pass++) {
                int left = x - 70 + pass * 25;
                var first = new ContentSpaceRegionCache.Observation(1 + pass * 2, "FACE_FEMALE", "face", .9f,
                        new BBox(left, y - 50, 100, 100), true, false, 2, 0, false);
                var second = new ContentSpaceRegionCache.Observation(2 + pass * 2, "FACE_FEMALE", "face", .9f,
                        new BBox(left + 40, y - 50, 100, 100), true, false, 2, 0, false);
                cache.observeCommittedScene(1, "feed", now, 0, 0, w, h, w, h,
                        ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST_HIT_ONLY, now - 1 + pass),
                        List.of(first, second));
            }
            var base = cache.queryNearAsScreenDetections(1, "feed", now, 0, 0, w, h, w, h);
            checkNeighborReturn(service, shift, cache, overlay, view, base, now, h / 2, 25, "fast-return");
            assertEquals(2, base.size());
        });
    }

    private void checkNeighborReturn(AccessibilityLegacyPipeline service, Method shift, ContentSpaceRegionCache cache,
            com.subhub.app.overlay.OverlayController overlay, android.view.View view, List<Detection> base,
            long now, int departure, int offset, String name) throws Exception {
        int w = view.getWidth(), h = view.getHeight(), x = w / 2 + offset, y = h / 8;
        overlay.updateWorldWithCache(List.of(), base, w, h, null, 0, 0, 0, 0, w, h);
        cache.markDisplayed(base);

        Method sample = view.getClass().getDeclaredMethod("setRenderTimeForTest", long.class);
        sample.setAccessible(true);
        var image = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        try {
            shift.invoke(service, 0, -departure, false, Integer.MAX_VALUE, now, now);
            assertEquals(departure, service.scrollSnapshot().y());
            now = SystemClock.uptimeMillis();
            shift.invoke(service, 0, departure, false, Integer.MAX_VALUE, now, now);
            assertEquals(0, service.scrollSnapshot().y());
            sample.invoke(view, SystemClock.uptimeMillis() + 16L);
            view.draw(new android.graphics.Canvas(image));
            if ("true".equals(androidx.test.platform.app.InstrumentationRegistry.getArguments()
                    .getString("capture_reentry"))) {
                saveReentryPixels(view.getContext(), image, name);
            }
            // Each outer sample belongs to only one detection. A center check misses a lost neighbor.
            for (int dx : new int[]{-50, 0, 50}) assertReentryPixel(view, image, x + dx, y, true);
            for (int dx : new int[]{-90, 90}) assertReentryPixel(view, image, x + dx, y, false);
            assertReentryPixel(view, image, x, y + departure, false);
        } catch (AssertionError failure) {
            try { saveReentryPixels(view.getContext(), image, name + "-failure"); }
            catch (Exception problem) { failure.addSuppressed(problem); }
            throw failure;
        } finally {
            image.recycle();
        }
    }

    private interface ReentryCheck {
        void run(AccessibilityLegacyPipeline service, Method shift, ContentSpaceRegionCache cache,
                com.subhub.app.overlay.OverlayController overlay, android.view.View view) throws Exception;
    }

    private void withReentryViewport(ReentryCheck scenario) throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        var instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation();
        instrumentation.getUiAutomation();
        var context = instrumentation.getTargetContext();
        Method attach = android.content.ContextWrapper.class.getDeclaredMethod(
                "attachBaseContext", android.content.Context.class);
        attach.setAccessible(true);
        attach.invoke(field(service, "host"), context);
        Method bounds = AccessibilityLegacyPipeline.class.getDeclaredMethod("screenBounds");
        bounds.setAccessible(true);
        Method shift = AccessibilityLegacyPipeline.class.getDeclaredMethod("applyEventMotion",
                int.class, int.class, boolean.class, int.class, long.class, long.class);
        shift.setAccessible(true);
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            var viewport = (android.graphics.Rect) bounds.invoke(service);
            int w = viewport.width(), h = viewport.height();
            AccessibilityPipelineFixture.set(service, "activeScrollSurfaceKey", "feed");
            AccessibilityPipelineFixture.set(service, "latestCapture",
                    new CaptureViewport.Basis(w, h, CaptureViewport.FULL, null));
            AccessibilityPipelineFixture.set(service, "tapTracker", new com.subhub.app.penance.CensorTapTracker());
            var cache = (ContentSpaceRegionCache) field(service, "contentSpaceRegionCache");
            try (var overlay = new com.subhub.app.overlay.OverlayController(context)) {
                AccessibilityPipelineFixture.set(service, "overlay", overlay);
                overlay.setAppearance(new com.subhub.app.settings.CensorAppearance(
                        com.subhub.app.settings.CensorAppearance.Type.BOX, 1, 0f, false, false,
                        com.subhub.app.settings.CensorAppearance.BorderEffect.CLASSIC, false,
                        android.graphics.Color.MAGENTA, List.of(), false, 100, "rectangle", "SubHub", "Blocked"));
                var view = (android.view.View) field(overlay, "view");
                view.measure(android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY));
                view.layout(0, 0, w, h);
                scenario.run(service, shift, cache, overlay, view);
            } finally {
                AccessibilityPipelineFixture.set(service, "overlay", null);
            }
            return null;
        });
        instrumentation.runOnMainSync(check);
        check.get();
    }

    @Test public void discardedQueryCannotHideReturningMaskDuringReversal() throws Exception {
        withReentryViewport((service, shift, cache, overlay, view) -> {
            var context = view.getContext();
            int w = view.getWidth(), h = view.getHeight();
            int x = w / 2, y = h / 2, delta = h / 8;
            long now = SystemClock.uptimeMillis();
            cache.observeCommittedScene(1, "feed", now, 0, 0, w, h, w, h, false,
                    List.of(new ContentSpaceRegionCache.Observation(7, "FACE_FEMALE", "face_female", 1f,
                            new BBox(x - 40, y - 40, 80, 80), true, false, 2, 0, false)));
            overlay.updateWorldWithCache(List.of(), List.of(), w, h, null, 0, 0, 0, 0, w, h);
            shift.invoke(service, 0, -4 * h, false, Integer.MAX_VALUE, now, now);
            assertFalse(cache.needsViewportQuery(1, "feed", 0, 4 * h, w, h, w, h));
            assertTrue(((List<?>) field(view, "cachedTracks")).isEmpty());
            var far = service.scrollSnapshot();
            var delayed = cache.queryNearAsScreenDetections(1, "feed", now, 0, 4 * h, w, h, w, h);
            assertTrue(delayed.isEmpty());
            // A worker prepared this scene, but it never reached the renderer.
            assertEquals(1, cache.queryNearAsScreenDetections(1, "feed", now, 0, 0, w, h, w, h).size());
            now = SystemClock.uptimeMillis();
            shift.invoke(service, 0, 4 * h - delta, false, Integer.MAX_VALUE, now, now);
            assertEquals(delta, service.scrollSnapshot().y());
            assertFalse(cache.needsViewportQuery(1, "feed", 0, delta, w, h, w, h));
            assertEquals(1, ((List<?>) field(view, "cachedTracks")).size());
            var aligned = service.scrollSnapshot();
            var returned = ContentSpaceRegionCache.forDisplay(cache.selectForFast(delayed, far, aligned));
            assertEquals(1, returned.size());
            overlay.updateWorldWithCache(List.of(), returned, w, h, null, 0, 4 * h, 0, 4 * h, w, h);
            cache.markDisplayed(returned);
            assertFalse(cache.needsViewportQuery(1, "feed", 0, delta, w, h, w, h));
            // Admission is immediate. The non-predictive shift interpolates for up to 16 ms.
            Method sample = view.getClass().getDeclaredMethod("setRenderTimeForTest", long.class);
            sample.setAccessible(true);
            sample.invoke(view, SystemClock.uptimeMillis() + 16L);
            var image = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            try {
                view.draw(new android.graphics.Canvas(image));
                assertEquals(android.graphics.Color.BLACK, image.getPixel(x, y - delta));
                assertEquals(0, android.graphics.Color.alpha(image.getPixel(x, y + delta)));

                // Both queries contain one region. The live track must still use the
                // worker camera while the returned mask uses its own two-axis origin.
                int dx = w / 3, liveX = w / 4, liveY = 3 * h / 4;
                var held = cache.queryNearAsScreenDetections(1, "feed", now, 0, delta, w, h, w, h);
                assertEquals(1, held.size());
                var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
                var person = new Detection("FACE_FEMALE", "face", .99f,
                        new BBox(liveX - 40, liveY - 40, 80, 80), true, false);
                tracker.update(List.of(person));
                var live = tracker.update(List.of(person));
                now = SystemClock.uptimeMillis();
                shift.invoke(service, dx, delta, false, Integer.MAX_VALUE, now, now);
                var current = service.scrollSnapshot();
                assertEquals(-dx, current.x());
                assertEquals(0, current.y());
                var selected = ContentSpaceRegionCache.forDisplay(cache.selectForFast(held, aligned, current));
                assertNotSame(held, selected);
                assertEquals(1, selected.size());
                overlay.updateWorldWithCache(live, selected, w, h, null, 0, delta, 0, delta, w, h);
                cache.markDisplayed(selected);
                sample.invoke(view, SystemClock.uptimeMillis() + 16L);
                image.eraseColor(android.graphics.Color.TRANSPARENT);
                view.draw(new android.graphics.Canvas(image));
                assertReentryPixel(view, image, x + dx, y, true);
                assertReentryPixel(view, image, liveX + dx, liveY + delta, true);
                assertReentryPixel(view, image, x + dx, y + delta, false);
                assertReentryPixel(view, image, liveX, liveY, false);
                if ("true".equals(androidx.test.platform.app.InstrumentationRegistry.getArguments()
                        .getString("capture_reentry"))) saveReentryPixels(context, image, "reentry");
                // A small increment does not query again. Another delayed publication
                // must still use the returned snapshot, at its original query camera.
                now = SystemClock.uptimeMillis();
                int stepX = -w / 10, stepY = -h / 10;
                shift.invoke(service, stepX, stepY, false, Integer.MAX_VALUE, now, now);
                var moved = service.scrollSnapshot();
                assertSame(selected, cache.selectForFast(held, aligned, moved));
                overlay.updateWorldWithCache(live, selected, w, h, null, 0, delta, 0, delta, w, h);
                cache.markDisplayed(selected);
                sample.invoke(view, SystemClock.uptimeMillis() + 16L);
                image.eraseColor(android.graphics.Color.TRANSPARENT);
                view.draw(new android.graphics.Canvas(image));
                assertReentryPixel(view, image, x + dx + stepX, y + stepY, true);
                assertReentryPixel(view, image, x + dx, y, false);
                assertReentryPixel(view, image, liveX + dx + stepX, liveY + delta + stepY, true);
                if ("true".equals(androidx.test.platform.app.InstrumentationRegistry.getArguments()
                        .getString("capture_reentry"))) saveReentryPixels(context, image, "reentry-shifted");
                cache.clear();
                overlay.removeRetiredRegions();
                image.eraseColor(android.graphics.Color.TRANSPARENT);
                view.draw(new android.graphics.Canvas(image));
                assertReentryPixel(view, image, x + dx + stepX, y + stepY, false);
                assertReentryPixel(view, image, liveX + dx + stepX, liveY + delta + stepY, true);
            } catch (AssertionError failure) {
                try { saveReentryPixels(context, image, "reentry-failure"); }
                catch (Exception problem) { failure.addSuppressed(problem); }
                throw failure;
            } finally {
                image.recycle();
            }
        });
    }

    private static void assertReentryPixel(android.view.View view, android.graphics.Bitmap image,
            int x, int y, boolean expected) throws Exception {
        assertEquals("pixel " + x + "," + y, expected ? android.graphics.Color.BLACK : 0, image.getPixel(x, y));
        boolean covered = false;
        for (Object value : (List<?>) field(view, "displayedTapRegions")) {
            BBox box = (BBox) value;
            if (box.getX() <= x && box.getRight() > x && box.getY() <= y && box.getBottom() > y) covered = true;
        }
        assertEquals("hit " + x + "," + y, expected, covered);
    }

    private static void saveReentryPixels(android.content.Context context, android.graphics.Bitmap image,
            String name) throws java.io.IOException {
        try (var out = new java.io.FileOutputStream(new java.io.File(context.getCacheDir(), name + ".png"))) {
            if (!image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)) {
                throw new java.io.IOException("Cannot save cache handoff pixels");
            }
        }
    }

    @Test public void uncertainScrollCannotWriteOrContradictConfirmedReentry() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        AccessibilityPipelineFixture.set(service, "activeScrollSurfaceKey", "test");
        long generation = service.scrollSnapshot().generation();
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
        tracker.update(List.of(face(20)));
        List<TrackedObject> tracks = tracker.update(List.of(face(20)));
        assertTrue(updateCache(service, tracks, generation, false).isEmpty());
        var worker = new java.util.ArrayDeque<Runnable>();
        try (SerialOwnedLookup<Integer> queue = new SerialOwnedLookup<>(1, worker::add,
                (value, lease) -> fail(), value -> {}, (value, error) -> fail())) {
            AccessibilityPipelineFixture.set(service, "scrollLookup", queue);
            assertEquals(SerialOwnedLookup.Offer.ACCEPTED, queue.offer(1));
            assertTrue(updateCache(service, tracks, generation, true).isEmpty());
            queue.invalidate();
            worker.removeFirst().run();
            List<Detection> confirmed = updateCache(service, tracks, generation, true);
            assertEquals(1, confirmed.size());
            BBox box = confirmed.get(0).getBox();
            assertEquals(box, updateCache(service, tracker.update(List.of(face(40))),
                    generation, false).get(0).getBox());
            for (int miss = 0; miss < 2; miss++) {
                assertEquals(box, updateCache(service, Collections.emptyList(),
                        generation, false).get(0).getBox());
            }
        }
    }

    @Test public void oldGenerationCanQueryButCannotInsertOrMoveEventCacheEvidence() throws Exception {
        AccessibilityLegacyPipeline service = freshPipeline();
        Field surface = AccessibilityLegacyPipeline.class.getDeclaredField("activeScrollSurfaceKey");
        surface.setAccessible(true);
        surface.set(service, "test");
        for (int i = 0; i < 10; i++) service.commitScrollMotion(0, i % 2 == 0 ? 1 : -1, null, i, i);
        ContentSpaceRegionCache cache = (ContentSpaceRegionCache) field(service, "contentSpaceRegionCache");
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
        tracker.update(List.of(face(20)));
        List<TrackedObject> tracks = tracker.update(List.of(face(20)));
        updateCache(service, tracks, 9);
        assertEquals(0, cache.size());
        updateCache(service, tracks, 10);
        assertEquals(1, cache.size());
        List<Detection> before = cache.queryNearAsScreenDetections(1, "test", SystemClock.uptimeMillis(),
                0, 0, 100, 200, 100, 200);
        assertEquals(1, before.size());
        tracks = tracker.update(List.of(face(40)));
        updateCache(service, tracks, 9);
        List<Detection> after = cache.queryNearAsScreenDetections(1, "test", SystemClock.uptimeMillis(),
                0, 0, 100, 200, 100, 200);
        assertEquals(before.get(0).getBox(), after.get(0).getBox());
    }

    @Test public void sourceIdentitySnapshotDoesNotConsumeMotionOrSwapFastScrollNeighbors() throws Exception {
        for (int scroll : new int[] {400, -400}) {
            AccessibilityLegacyPipeline service = freshPipeline();
            Method attach = android.content.ContextWrapper.class.getDeclaredMethod(
                    "attachBaseContext", android.content.Context.class);
            attach.setAccessible(true);
            attach.invoke(field(service, "host"), androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                    .getTargetContext());
            Method bounds = AccessibilityLegacyPipeline.class.getDeclaredMethod("screenBounds");
            bounds.setAccessible(true);
            android.graphics.Rect viewport = (android.graphics.Rect) bounds.invoke(service);
            assertTrue(viewport.height() > 1600);
            ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            tracker.update(List.of(phaseFace(500), phaseFace(900)), 1_000_000_000L);
            tracker.update(List.of(phaseFace(500), phaseFace(900)), 1_100_000_000L);
            Field trackerField = AccessibilityLegacyPipeline.class.getDeclaredField("tracker");
            trackerField.setAccessible(true);
            trackerField.set(service, tracker);
            service.commitScrollMotion(0, -scroll, null, 1, 1);
            Method snapshot = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                    "identityTracksForSource", int.class, int.class, long.class, long.class, android.graphics.Rect.class);
            snapshot.setAccessible(true);
            @SuppressWarnings("unchecked") List<TrackedObject> sourceTracks = (List<TrackedObject>)
                    snapshot.invoke(service, viewport.width(), viewport.height(), 0L, (long) scroll, viewport);
            List<Detection> observations = List.of(phaseFace(500 - scroll), phaseFace(900 - scroll));
            assertEquals(2, com.subhub.app.detection.VisualIdentityReconciler.associate(observations, sourceTracks));
            assertEquals(1, observations.get(0).getTrackId());
            assertEquals(2, observations.get(1).getTrackId());
            assertEquals(0, ((CaptureCamera.Pose) field(service, "trackerPose")).y());
            assertEquals(scroll, service.scrollSnapshot().y());
            assertEquals(500, tracker.activeTracks().get(0).getRawBox().getY());
            tracker.offsetActiveTracks(0, -scroll, viewport.width(), viewport.height());
            List<TrackedObject> updated = tracker.update(observations, 1_430_000_000L);
            assertEquals(2, updated.size());
            assertEquals(0, updated.get(0).getFramesMissing());
            assertEquals(0, updated.get(1).getFramesMissing());
        }
    }

    private static Detection phaseFace(int y) {
        return new Detection("FACE_FEMALE", "face", .99f, new BBox(160, y, 277, 255), true, false);
    }

    private static Detection face(int x) {
        return new Detection("FACE_FEMALE", "face", .99f, new BBox(x, 80, 20, 20), true, false);
    }
    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
    private static void updateCache(AccessibilityLegacyPipeline service,
            List<TrackedObject> tracks, long generation) throws Exception {
        updateCache(service, tracks, generation, true);
    }

    @SuppressWarnings("unchecked")
    private static List<Detection> updateCache(AccessibilityLegacyPipeline service,
            List<TrackedObject> tracks, long generation, boolean phaseCertain) throws Exception {
        Method update = null;
        for (Method candidate : AccessibilityLegacyPipeline.class.getDeclaredMethods()) {
            if (candidate.getName().equals("updateWorldCache")) update = candidate;
        }
        assertNotNull(update);
        int count = update.getParameterTypes().length;
        assertEquals(13, count);
        assertEquals(ContentSpaceRegionCache.Evidence.class, update.getParameterTypes()[7]);
        assertEquals(long.class, update.getParameterTypes()[11]);
        update.setAccessible(true);
        return (List<Detection>) update.invoke(service, tracks, 0L, 0L, 100, 200, 100, 200,
                ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST,
                        SystemClock.uptimeMillis()), "test", 1L,
                "test", generation, phaseCertain);
    }

    private static void activateSceneFixture(AccessibilityLegacyPipeline service) throws Exception {
        Field running = AccessibilityLegacyPipeline.class.getDeclaredField("running");
        running.setAccessible(true);
        running.setBoolean(service, true);
        CaptureEpoch epoch = (CaptureEpoch) field(service, "captureEpoch");
        if (epoch.token() == 0) epoch.invalidate();
        if (service.scrollSnapshot().generation() == 0) {
            ((CaptureCamera) field(service, "cameraState")).reset();
        }
        ((java.util.concurrent.atomic.AtomicInteger) field(service, "activeApplicationWindowId")).set(1);
    }

    private static SceneTransactionCoordinator.Scene begin(AccessibilityLegacyPipeline service, long sequence, long now,
            boolean settled, boolean continuous) throws Exception {
        activateSceneFixture(service);
        return AccessibilityLegacyPipeline.stageScene(1, sequence, service.scrollSnapshot().generation(),
                now, now, AccessibilityLegacyPipeline.scenePresentationMode(true, settled), false, continuous);
    }

    private static SceneTransactionCoordinator.Status complete(
            AccessibilityLegacyPipeline service, SceneTransactionCoordinator.Scene scene) throws Exception {
        Class<?> frameType = Class.forName(AccessibilityLegacyPipeline.class.getName() + "$InferenceFrame");
        Constructor<?> constructor = frameType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        SceneTransactionCoordinator.SceneKey stamp = scene.key;
        long now = stamp.screenshotUptimeMillis();
        CaptureCamera.Request request = new CaptureCamera.Request(stamp.captureEpoch(), 1, 1, now,
                new CaptureCamera.Pose(0, 0, stamp.motionGeneration()));
        Object frame = constructor.newInstance(null, request, 0L, 0L,
                100, 200, false, CaptureTimeReference.accessibility(false, now, now, now), "",
                scene, CaptureViewport.FULL, null);
        Method method = AccessibilityLegacyPipeline.class.getDeclaredMethod(
                "completeFastScene", frameType);
        method.setAccessible(true);
        return (SceneTransactionCoordinator.Status) method.invoke(service, frame);
    }
    private static void motion(AccessibilityLegacyPipeline service) throws Exception {
        Method method = AccessibilityLegacyPipeline.class.getDeclaredMethod("invalidateNonReprojectableSceneForMotion");
        method.setAccessible(true);
        method.invoke(service);
    }
    private static SceneTransactionCoordinator coordinator(AccessibilityLegacyPipeline service) throws Exception {
        Field field = AccessibilityLegacyPipeline.class.getDeclaredField("sceneCoordinator");
        field.setAccessible(true);
        return (SceneTransactionCoordinator) field.get(service);
    }
}
