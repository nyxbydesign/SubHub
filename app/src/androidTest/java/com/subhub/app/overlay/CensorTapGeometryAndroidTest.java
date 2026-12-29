package com.subhub.app.overlay;

import static org.junit.Assert.*;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RenderNode;
import android.os.SystemClock;
import android.view.View;
import android.widget.FrameLayout;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.DetectionPostProcessor;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.ObjectTracker;
import com.subhub.app.detection.TrackedObject;
import com.subhub.app.detection.VisualTrackArbitrator;
import com.subhub.app.detection.PersonBox;
import com.subhub.app.detection.RenderSourceReference;
import com.subhub.app.detection.text.DetectionFusion;
import com.subhub.app.diagnostics.CensorLabCensorSession;
import com.subhub.app.penance.CensorTapTracker;
import com.subhub.app.settings.CensorAppearance;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 29)
public final class CensorTapGeometryAndroidTest {
    private static final int WIDTH = 320, HEIGHT = 480;

    @Test public void ocrCorrectionLeavesTheOtherCaptionVisibleAfterReversal() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            view.setMaxExtrapolationMs(0f);
            var upper = new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                    new BBox(60, 100, 200, 60), true, false, Detection.ObservationSource.ACCESSIBILITY,
                    Detection.GeometryQuality.EXACT, "upper");
            var lower = new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                    new BBox(60, 140, 200, 60), true, false, Detection.ObservationSource.ACCESSIBILITY,
                    Detection.GeometryQuality.EXACT, "lower");
            var correction = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                    new BBox(60, 12, 200, 60), true, false);
            var rows = DetectionFusion.mergeConfirmedText(List.of(
                    upper.project(upper.getBox(), 0, -130, WIDTH, HEIGHT),
                    lower.project(lower.getBox(), 0, -130, WIDTH, HEIGHT)),
                    List.of(correction), WIDTH, HEIGHT);
            view.offsetContent(0, -130, false);
            view.setWorldTextDetections(rows, WIDTH, HEIGHT, 0, 130, WIDTH, HEIGHT);
        }, new Rect(135, 112, 175, 128), true, view -> view.offsetContent(0, 130, false), true);
    }

    @Test public void twoUnanchoredOcrLinesInOneBucketBothRemainVisible() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            view.setMaxExtrapolationMs(0f);
            var upper = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                    new BBox(60, 144, 200, 8), true, false);
            var lower = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                    new BBox(60, 160, 200, 8), true, false);
            view.setWorldTextDetections(List.of(upper, lower), WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
            view.setRenderTimeForTest(SystemClock.uptimeMillis() + 1000);
        }, new Rect(135, 146, 175, 150));
    }

    @Test public void lineEditsCoverTheCurrentWordOnTheFirstDraw() throws Exception {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            CensorOverlayView view = new CensorOverlayView(instrumentation.getTargetContext());
            Bitmap pixels = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
            try {
                view.setAppearance(new CensorAppearance(CensorAppearance.Type.BOX, 100, 0f,
                        false, false, CensorAppearance.BorderEffect.CLASSIC, false, Color.MAGENTA,
                        List.of(), false, 100, "rectangle", "SubHub", "Blocked"));
                view.setMaxExtrapolationMs(0f);
                view.layout(0, 0, WIDTH, HEIGHT);
                Canvas canvas = new Canvas(pixels);
                for (int width : new int[]{60, 200, 60}) {
                    view.setRenderTimeForTest(SystemClock.uptimeMillis());
                    view.setWorldTextDetections(List.of(region(new BBox(60, 80, width, 36), "text_smut", "line")),
                            WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
                    pixels.eraseColor(Color.WHITE);
                    view.draw(canvas);
                    assertEquals(Color.BLACK, pixels.getPixel(90, 98));
                    assertEquals("suffix width " + width, width == 200 ? Color.BLACK : Color.WHITE,
                            pixels.getPixel(225, 98));
                    assertEquals(Color.WHITE, pixels.getPixel(280, 98));
                }
                for (int width : new int[]{60, 200, 61}) {
                    view.setRenderTimeForTest(SystemClock.uptimeMillis());
                    BBox line = new BBox((WIDTH - width) / 2, 80, width, 36);
                    view.setWorldTextDetections(List.of(region(line, "text_smut", "line")),
                            WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
                    pixels.eraseColor(Color.WHITE);
                    view.draw(canvas);
                    assertEquals(Color.BLACK, pixels.getPixel(160, 98));
                    int ends = width == 200 ? Color.BLACK : Color.WHITE;
                    assertEquals("centered left " + width, ends, pixels.getPixel(90, 98));
                    assertEquals("centered right " + width, ends, pixels.getPixel(225, 98));
                }
                view.setRenderTimeForTest(SystemClock.uptimeMillis());
                view.setWorldTextDetections(List.of(region(new BBox(60, 92, 200, 36), "text_smut", "line")),
                        WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
                pixels.eraseColor(Color.WHITE);
                view.draw(canvas);
                assertEquals(Color.BLACK, pixels.getPixel(90, 98));
                assertEquals(Color.BLACK, pixels.getPixel(225, 98));
                assertEquals(Color.WHITE, pixels.getPixel(280, 98));
            } finally { view.release(); pixels.recycle(); }
            return null;
        });
        instrumentation.runOnMainSync(check);
        check.get();
    }

    @Test public void wrappingAndUnwrappingUpdateTheFirstDrawAndTapRegionTogether() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        for (boolean wrap : new boolean[]{true, false}) {
            withView(0f, view -> {
                view.setMaxExtrapolationMs(0f);
                view.setWorldTextDetections(List.of(caption(wrap ? 36 : 108)),
                        WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
            }, new Rect(135, 150, 175, 170), wrap, view -> {
                // Freeze evaluation at publication so a later animation cannot hide an exposed line.
                view.setRenderTimeForTest(SystemClock.uptimeMillis());
                view.setWorldTextDetections(List.of(caption(wrap ? 108 : 36)),
                        WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
            }, true, wrap);
        }
    }

    @Test public void ocrOnFirstLinePreservesSecondLinePixelsAndLeavesGapUntappable() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        BBox first = new BBox(60, 80, 200, 36);
        BBox second = new BBox(60, 152, 120, 36);
        var block = caption(108).withSourceLines(List.of(first, second));
        var ocr = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f, first, true, false);
        var rows = com.subhub.app.service.AccessibilityPipelineFixture.displayText(block, ocr, WIDTH, HEIGHT);
        Setup show = view -> {
            view.setMaxExtrapolationMs(0f);
            view.setWorldTextDetections(rows, WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
        };
        withView(0f, show, new Rect(90, 160, 130, 180));
        var nativeOnly = com.subhub.app.service.AccessibilityPipelineFixture.displayText(block, null, WIDTH, HEIGHT);
        withView(0f, view -> {
            view.setMaxExtrapolationMs(0f);
            view.setWorldTextDetections(nativeOnly, WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
        }, new Rect(90, 126, 130, 142), false, null, false, false);
    }

    private static Detection caption(int height) {
        return new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                new BBox(60, 80, 200, height), true, false, Detection.ObservationSource.ACCESSIBILITY,
                Detection.GeometryQuality.EXACT, "caption");
    }

    @Test public void reflowReplacesRowBeforeAnyAnimationCallback() throws Exception {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            CensorOverlayView view = new CensorOverlayView(instrumentation.getTargetContext());
            Bitmap pixels = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
            try {
                view.setAppearance(new CensorAppearance(CensorAppearance.Type.BOX, 100, 0f,
                        false, false, CensorAppearance.BorderEffect.CLASSIC, false, Color.MAGENTA,
                        List.of(), false, 100, "rectangle", "SubHub", "Blocked"));
                view.setMaxExtrapolationMs(0f);
                view.layout(0, 0, WIDTH, HEIGHT);
                Canvas canvas = new Canvas(pixels);
                for (int y : new int[]{80, 320, 80}) {
                    view.setRenderTimeForTest(SystemClock.uptimeMillis());
                    view.setWorldTextDetections(List.of(region(new BBox(60, y, 200, 36), "text_smut", "line")),
                            WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
                    pixels.eraseColor(Color.WHITE);
                    view.draw(canvas);
                    assertEquals("new row " + y, Color.BLACK, pixels.getPixel(155, y + 18));
                    assertEquals(Color.WHITE, pixels.getPixel(155, 400 - y + 18));
                    assertEquals(Color.WHITE, pixels.getPixel(155, 210));
                }
            } finally { view.release(); pixels.recycle(); }
            return null;
        });
        instrumentation.runOnMainSync(check);
        check.get();
    }

    @Test public void displayedReflowedTextMatchesItsNewTapTarget() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            view.setMaxExtrapolationMs(0f);
            view.setWorldTextDetections(List.of(region(new BBox(60, 80, 200, 36), "text_smut", "line")),
                    WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
        }, new Rect(135, 328, 175, 348), true, view -> {
            view.setWorldTextDetections(List.of(region(new BBox(60, 320, 200, 36), "text_smut", "line")),
                    WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
            view.setRenderTimeForTest(SystemClock.uptimeMillis());
        }, true);
    }

    @Test public void delayedWorldTextReversesBeforeAnotherScan() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        for (String type : new String[]{"TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "TEXT_SMUT_OCR_EXPLICIT"}) {
            withView(0f, view -> {
                view.setMaxExtrapolationMs(0f);
                BBox observed = new BBox(60, 160, 200, 60);
                Detection line = new Detection(type, "text_smut", .95f, observed, true, false);
                Detection edge = line.project(observed, 0, -200, WIDTH, HEIGHT);
                assertEquals(new BBox(60, 0, 200, 20), edge.getBox());
                view.offsetContent(0, -200, false);
                view.setWorldTextDetections(List.of(edge), WIDTH, HEIGHT, 0, 200, WIDTH, HEIGHT);
            }, new Rect(135, 167, 175, 187), true, view -> view.offsetContent(0, 200, false), true);
        }
    }

    @Test public void repeatedPartialMaskRestoresPixelsAndHitsOnReversal() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            var first = tracker.update(List.of(region(new BBox(100, 160, 120, 100), "face", null))).get(0);
            tracker.offsetActiveTracks(0, -220, WIDTH, HEIGHT);
            BBox observed = new BBox(101, 161, 120, 100);
            Detection edge = region(observed, "face", null).project(observed, 0, -220, WIDTH, HEIGHT);
            var tracks = tracker.update(List.of(edge));
            assertEquals(1, tracks.size());
            assertEquals(first.getId(), tracks.get(0).getId());
            view.offsetContent(0, -220, false);
            view.setWorldTracksAndCache(tracks, List.of(), WIDTH, HEIGHT, null,
                    0, 220, 0, 0, WIDTH, HEIGHT, null);
        }, new Rect(135, 175, 175, 195), true, view -> view.offsetContent(0, 220, false), true);
    }

    @Test public void captionOverlapRestoresOnlyImagePixelsAndHitsOnReversal() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            BBox observed = new BBox(100, 160, 120, 100);
            Detection edge = region(observed, "face", null).project(observed, 0, -220, WIDTH, HEIGHT);
            Detection caption = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                    new BBox(40, 0, 240, 40), true, false);
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            var tracks = tracker.update(DetectionFusion.merge(List.of(edge), List.of(caption)));
            assertEquals(1, tracks.size());
            view.offsetContent(0, -220, false);
            view.setWorldTracksAndCache(tracks, List.of(), WIDTH, HEIGHT, null,
                    0, 220, 0, 0, WIDTH, HEIGHT, null);
            view.setWorldTextDetections(List.of(caption), WIDTH, HEIGHT, 0, 220, WIDTH, HEIGHT);
        }, new Rect(135, 175, 175, 195), true, view -> view.offsetContent(0, 220, false), true);
    }

    @Test public void nestedImageRevealsItsFullMaskAndTapAreaOnReversal() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            BBox small = new BBox(130, 200, 60, 60);
            BBox large = new BBox(60, 80, 200, 240);
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            var first = tracker.update(List.of(region(small, "face", null))).get(0);
            tracker.offsetActiveTracks(0, -180, WIDTH, HEIGHT);
            var masks = tracker.update(List.of(
                    region(small, "face", null).project(small, 0, -180, WIDTH, HEIGHT),
                    region(large, "face", null).project(large, 0, -180, WIDTH, HEIGHT)));
            assertEquals(1, masks.size());
            assertEquals(first.getId(), masks.get(0).getId());
            assertEquals(new BBox(130, 20, 60, 60), masks.get(0).getRawBox());
            view.offsetContent(0, -180, false);
            view.setWorldTracksAndCache(VisualTrackArbitrator.arbitrate(masks).tracks(), List.of(),
                    WIDTH, HEIGHT, null, 0, 180, 0, 0, WIDTH, HEIGHT, null);
        }, new Rect(135, 105, 175, 125), true, view -> view.offsetContent(0, 180, false), true);
    }

    @Test public void projectionUsesOnlyTheEnclosingHitFromItsOwnQueuedFrame() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            BBox small = new BBox(130, 200, 60, 60);
            BBox large = new BBox(60, 80, 200, 240);
            var tracker = new ObjectTracker(DetectorConfig.builder().build());
            tracker.update(List.of(region(small, "face", null)));
            var queued = tracker.update(List.of(region(small, "face", null), region(large, "face", null)));
            var next = tracker.update(List.of(region(small, "face", null)));
            assertEquals(1, queued.size());
            assertEquals(small, next.get(0).getDisplayBox());
            view.setTracks(queued, WIDTH, HEIGHT, null);
        }, new Rect(135, 105, 175, 125));
    }

    @Test public void heldMaskKeepsItsOriginAfterOneSuppressedPublication() {
        checkCrossing(Crossing.HELD);
    }

    @Test public void suppressedMaskHasNoPixelsOrTapTarget() {
        checkCrossing(Crossing.SUPPRESSED);
    }

    @Test public void reacquiredMaskUsesItsNewOrigin() {
        checkCrossing(Crossing.REACQUIRED);
    }

    private enum Crossing { SUPPRESSED, HELD, REACQUIRED }

    private static void checkCrossing(Crossing state) {
        boolean reacquire = state == Crossing.REACQUIRED;
        boolean expected = state != Crossing.SUPPRESSED;
        int targetY = reacquire ? 130 : 370;
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
        var origin = RenderSourceReference.unmeasuredFrame();
        var unknown = RenderSourceReference.UNKNOWN;
        withView(0f, view -> {
            view.setMaxExtrapolationMs(0f);
            for (int i = 1; i <= 2; i++) {
                tracker.update(List.of(faceAt(300), faceAt(390)), i * 300_000_000L);
            }
            var corrected = tracker.update(List.of(faceAt(300).withRenderSourceReference(origin)),
                    900_000_000L);
            // Only the newly observed face includes the late scroll. Its world Y is 500.
            view.offsetContent(0, -200, false);
            view.setWorldTracksAndCache(VisualTrackArbitrator.arbitrate(corrected).tracks(),
                    List.of(), WIDTH, HEIGHT, null, 0, 0, 0, 200, WIDTH, HEIGHT, null, origin);
        }, new Rect(135, targetY - 10, 165, targetY + 10), expected, view -> {
            tracker.offsetActiveTracks(0, -200, WIDTH, HEIGHT);
            var crossing = tracker.update(List.of(faceAt(150)), 1_200_000_000L);
            var selected = VisualTrackArbitrator.arbitrate(crossing);
            assertEquals(1, selected.suppressed());
            assertSame(origin, crossing.get(0).getRenderSourceReference());
            assertEquals(2, selected.tracks().get(0).getId());
            view.setWorldTracksAndCache(selected.tracks(), List.of(), WIDTH, HEIGHT, null,
                    0, 200, 0, 200, WIDTH, HEIGHT, null, unknown);
            if (expected) {
                tracker.offsetActiveTracks(0, 40, WIDTH, HEIGHT);
                view.offsetContent(0, 40, false);
                var fresh = RenderSourceReference.unmeasuredFrame();
                var returning = tracker.update(reacquire
                        ? List.of(faceAt(110).withRenderSourceReference(fresh)) : List.of(),
                        1_500_000_000L);
                var masks = VisualTrackArbitrator.arbitrate(returning).tracks();
                assertEquals(2, masks.size());
                var first = masks.stream().filter(t -> t.getId() == 1).findFirst().get();
                assertEquals(reacquire ? 0 : 2, first.getFramesMissing());
                assertSame(reacquire ? fresh : origin, first.getRenderSourceReference());
                assertEquals(reacquire ? 110 : 140, first.getBox().getY());
                view.setWorldTracksAndCache(masks, List.of(), WIDTH, HEIGHT, null,
                        0, 160, 0, 160, WIDTH, HEIGHT, null, reacquire ? fresh : unknown);
            }
            view.setRenderTimeForTest(SystemClock.uptimeMillis() + 1000L);
        }, true, expected);
    }

    private static Detection faceAt(int y) {
        return region(new BBox(110, y, 80, 80), "face", null);
    }

    @Test public void decodedEdgeRestoresObservedPixelsAndHitsOnReversal() {
        checkDecodedEdge(false, 12, true);
    }

    @Test public void decodedEdgeNeverExtendsItsHitAreaPastTheObservation() {
        checkDecodedEdge(false, 52, false);
    }

    @Test public void decodedEdgeLeavesItsNeighborVisibleAndTappable() {
        checkDecodedEdge(true, 72, true);
    }

    private static void checkDecodedEdge(boolean neighbor, int y, boolean expected) {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            var config = DetectorConfig.builder().enabledCategories(java.util.Set.of("face"))
                    .motionPrediction(false).build();
            int count = neighbor ? 2 : 1;
            var output = java.nio.FloatBuffer.allocate(DetectionPostProcessor.OUTPUT_FEATURES * count);
            for (int i = 0; i < count; i++) {
                output.put(i, 150);
                output.put(count + i, i == 0 ? 10 : 52);
                output.put(2 * count + i, 56);
                output.put(3 * count + i, 56);
                output.put(5 * count + i, .9f - .1f * i);
            }
            var observations = new DetectionPostProcessor().decode(output,
                    DetectionPostProcessor.OUTPUT_FEATURES, count, WIDTH, HEIGHT, WIDTH, HEIGHT, config);
            var shifted = new java.util.ArrayList<Detection>();
            for (var hit : observations) {
                shifted.add(hit.project(hit.getBox(), 0, -25, WIDTH, HEIGHT));
            }
            var tracks = new ObjectTracker(config).update(shifted);
            var masks = VisualTrackArbitrator.arbitrate(tracks).tracks();
            view.offsetContent(0, -25, false);
            view.setWorldTracksAndCache(masks, List.of(), WIDTH, HEIGHT, null,
                    0, 25, 0, 0, WIDTH, HEIGHT, null);
        }, new Rect(143, y - 4, 157, y + 4), expected,
                view -> view.offsetContent(0, 25, false), true, expected);
    }

    @Test public void identicalEdgeStripsRevealTheLargerObservationOnReversal() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            BBox shorter = new BBox(100, 200, 120, 60);
            BBox taller = new BBox(100, 100, 120, 160);
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            var tracks = tracker.update(List.of(
                    region(shorter, "face", null).project(shorter, 0, -220, WIDTH, HEIGHT),
                    region(taller, "face", null).project(taller, 0, -220, WIDTH, HEIGHT)));
            var masks = VisualTrackArbitrator.arbitrate(tracks).tracks();
            assertEquals(1, masks.size());
            view.offsetContent(0, -220, false);
            view.setWorldTracksAndCache(masks, List.of(), WIDTH, HEIGHT, null,
                    0, 220, 0, 0, WIDTH, HEIGHT, null);
        }, new Rect(135, 125, 175, 145), true, view -> view.offsetContent(0, 220, false), true);
    }

    @Test public void delayedPartialWorldMaskRestoresPixelsAndHitsBeforeAnotherInference() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            BBox observed = new BBox(100, 160, 120, 100);
            var reference = RenderSourceReference.known(
                    new RenderSourceReference.Origin(1, 2, 3, WIDTH, HEIGHT, 4), 100, 0, 0);
            Detection edge = region(observed, "face", null)
                    .project(observed, 0, -220, WIDTH, HEIGHT).withRenderSourceReference(reference);
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            var tracks = tracker.update(List.of(edge));
            assertEquals(new BBox(100, 0, 120, 40), tracks.get(0).getBox());
            view.offsetContent(0, -220, false);
            view.setWorldTracksAndCache(tracks, List.of(), WIDTH, HEIGHT, null,
                    0, 220, 0, 0, WIDTH, HEIGHT, null, reference);
        }, new Rect(135, 175, 175, 195), true, view -> view.offsetContent(0, 220, false), true);
    }

    @Test public void worldMaskKeepsItsStraightEdgeWhenPartiallyScrolled() {
        assertClippedLayer(false);
    }

    @Test public void worldTextKeepsItsStraightEdgeWhenPartiallyScrolled() {
        assertClippedLayer(true);
    }

    private static void assertClippedLayer(boolean text) {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        BBox box = new BBox(100, 160, 120, 100);
        withView(0f, view -> {
            if (text) {
                view.setWorldTextDetections(List.of(region(box, "text_smut", null)),
                        WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
            } else {
                view.setWorldTracksAndCache(tracks(box), List.of(), WIDTH, HEIGHT,
                        null, 0, 0, 0, 0, WIDTH, HEIGHT, null);
            }
        }, new Rect(102, 2, 104, 4), true, view -> {
            // The top corners are now 60 pixels outside the viewport. The visible
            // strip starts on the straight section of the original rounded shape.
            view.offsetContent(0, -220, false);
        }, true);
    }

    @Test public void solidWorldLayersSurviveClippingExitAndReversal() throws Exception {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            CensorOverlayView view = new CensorOverlayView(instrumentation.getTargetContext());
            try {
                view.setAppearance(new CensorAppearance(CensorAppearance.Type.BOX, 100, 0f,
                        false, false, CensorAppearance.BorderEffect.CLASSIC, false, Color.MAGENTA,
                        List.of(), false, 100, "rectangle", "SubHub", "Blocked"));
                view.layout(0, 0, WIDTH, HEIGHT);
                view.setWorldTracksAndCache(tracks(new BBox(30, 160, 100, 100)), List.of(),
                        WIDTH, HEIGHT, null, 0, 0, 0, 0, WIDTH, HEIGHT, null);
                view.setWorldTextDetections(List.of(region(new BBox(170, 160, 100, 100), "text_smut", null)),
                        WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
                var field = CensorOverlayView.class.getDeclaredField("solidRenderLayers");
                field.setAccessible(true);
                var node = new android.graphics.RenderNode("edge fixture");
                java.util.Map<?, ?> first = null;
                for (int dy : new int[]{0, -180, -40, -80, 80, 40, 180}) {
                    if (dy != 0) view.offsetContent(0, dy, false);
                    view.setRenderTimeForTest(SystemClock.uptimeMillis() + 1000L);
                    Canvas canvas = node.beginRecording(WIDTH, HEIGHT);
                    try { view.draw(canvas); } finally { node.endRecording(); }
                    var layers = (java.util.Map<?, ?>) field.get(view);
                    assertEquals(2, layers.size());
                    if (first == null) first = new java.util.HashMap<>(layers);
                    for (var entry : first.entrySet()) assertSame(entry.getValue(), layers.get(entry.getKey()));
                }
                assertEquals("hardware-layers", lastDrawPath(view));
                node.discardDisplayList();
            } finally {
                view.release();
            }
            return null;
        });
        instrumentation.runOnMainSync(check);
        check.get();
    }

    private static String lastDrawPath(CensorOverlayView view) throws Exception {
        var dump = new java.io.StringWriter();
        view.dumpRenderLayout(new java.io.PrintWriter(dump));
        String prefix = "SUBHUB_RENDER_LAYOUT ";
        String record = dump.toString().trim();
        assertTrue(record.startsWith(prefix));
        return new org.json.JSONObject(record.substring(prefix.length())).getString("lastDrawPath");
    }

    @Test public void softwareWorldMasksClipTheOriginalImageAndTextShapes() throws Exception {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        var check = new java.util.concurrent.FutureTask<Void>(() -> {
            var view = new CensorOverlayView(instrumentation.getTargetContext());
            Bitmap pixels = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
            try {
                view.setAppearance(new CensorAppearance(CensorAppearance.Type.BOX, 100, 0f,
                        false, false, CensorAppearance.BorderEffect.CLASSIC, false, Color.MAGENTA,
                        List.of(), false, 100, "rectangle", "SubHub", "Blocked"));
                view.layout(0, 0, WIDTH, HEIGHT);
                view.setWorldTracksAndCache(tracks(new BBox(30, 160, 100, 100)), List.of(),
                        WIDTH, HEIGHT, null, 0, 0, 0, 0, WIDTH, HEIGHT, null);
                view.setWorldTextDetections(List.of(region(new BBox(170, 160, 100, 100), "text_smut", null)),
                        WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
                assertEquals("none", lastDrawPath(view));
                Canvas canvas = new Canvas(pixels);
                view.draw(canvas);
                assertEquals("software", lastDrawPath(view));
                int[] original = new int[WIDTH * 40];
                pixels.getPixels(original, 0, WIDTH, 0, 220, WIDTH, 40);
                assertEquals(Color.BLACK, original[33]);
                assertEquals(Color.BLACK, original[173]);
                view.offsetContent(0, -220, false);
                view.setRenderTimeForTest(SystemClock.uptimeMillis() + 1000L);
                pixels.eraseColor(Color.TRANSPARENT);
                view.draw(canvas);
                int[] clipped = new int[WIDTH * 40];
                pixels.getPixels(clipped, 0, WIDTH, 0, 0, WIDTH, 40);
                assertArrayEquals(original, clipped);
                assertEquals(Color.TRANSPARENT, pixels.getPixel(70, 40));
            } finally {
                pixels.recycle();
                view.release();
            }
            return null;
        });
        instrumentation.runOnMainSync(check);
        check.get();
    }

    @Test public void visibleTextOnlyCensorIsATapTarget() {
        withView(0f, view -> {
            view.setWorldTextDetections(List.of(region(new BBox(100, 160, 120, 100), "text_smut", null)),
                    WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT);
        }, new Rect(130, 190, 170, 230));
    }

    @Test public void visiblePaddingIsATapTargetOutsideTheRawDetection() {
        withView(.5f, view -> {
            List<TrackedObject> tracks = tracks(new BBox(100, 160, 120, 100));
            view.setTracks(tracks, WIDTH, HEIGHT, null);
        }, new Rect(65, 185, 85, 215));
    }

    @Test public void visibleCachedCensorIsATapTargetWithoutALiveTrack() {
        withView(0f, view -> {
            view.setWorldTracksAndCache(List.of(),
                    List.of(region(new BBox(100, 160, 120, 100), "face", "world-cache:fixture")),
                    WIDTH, HEIGHT, null, 0, 0, 0, 0, WIDTH, HEIGHT, null);
        }, new Rect(130, 190, 170, 230));
    }

    @Test public void visibleWholePersonCoverageIsATapTargetOutsideRawParts() {
        withView(0f, view -> {
            Detection chest = region(new BBox(65, 80, 70, 45), "breasts", null);
            Detection head = region(new BBox(80, 20, 40, 40), "face", null);
            view.setTracks(new ObjectTracker(DetectorConfig.builder().build()).update(List.of(chest)),
                    WIDTH, HEIGHT, null);
            long token = view.beginPersonCoverage(List.of(chest), List.of(head, chest),
                    SystemClock.uptimeMillis(), 0, 0, WIDTH, HEIGHT, RenderSourceReference.UNKNOWN);
            assertTrue(view.refinePersonCoverage(token,
                    List.of(new PersonBox(new BBox(60, 10, 90, 190), .9f))));
        }, new Rect(90, 155, 110, 180));
    }

    @Test public void projectionMissKeepsThePredictedMaskAndTapWithinOneHorizon() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> {
            var clock = new com.subhub.app.capture.ImageTime.Clock();
            var tracker = new ObjectTracker(DetectorConfig.builder().trackingSmoothing(1f)
                    .velocitySmoothing(1f).motionPrediction(true).maxExtrapolationMs(100f).build());
            long start = System.nanoTime();
            tracker.update(List.of(region(new BBox(100, 100, 120, 100), "face", null)),
                    start, clock.observe(10_000_000L));
            tracker.update(List.of(region(new BBox(100, 120, 120, 100), "face", null)),
                    start + 40_000_000L, clock.observe(50_000_000L));
            var held = tracker.update(List.of(), start + 100_000_000L, clock.observe(110_000_000L));
            assertEquals(150, held.get(0).getBox().getY());
            view.setMaxExtrapolationMs(100f);
            view.setTracks(held, WIDTH, HEIGHT, null);
            view.setRenderTimeForTest(SystemClock.uptimeMillis() + 150);
        }, new Rect(150, 178, 170, 192));
    }

    @Test public void predictedStillDisplayedMaskRemainsTappable() {
        withView(0f, view -> {
            ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
            tracker.update(List.of(region(new BBox(100, 160, 120, 100), "face", null)));
            List<TrackedObject> predicted = tracker.update(List.of());
            assertTrue(predicted.get(0).getFramesMissing() > 0);
            view.setTracks(predicted, WIDTH, HEIGHT, null);
        }, new Rect(130, 190, 170, 230));
    }

    @Test public void repeatedVisibleDrawsShareOneTrackedRefresh() throws Exception {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        var loader = java.util.concurrent.Executors.newSingleThreadExecutor();
        var taps = new CensorTapTracker();
        var reference = new AtomicReference<CensorOverlayView>();
        var dependencies = new AtomicReference<LegacyRenderDependencies>();
        var pending = LegacyRenderDependencies.Callbacks.class.getDeclaredField("pending");
        pending.setAccessible(true);
        try (var scenario = ActivityScenario.launch(CensorTapFixtureActivity.class)) {
            scenario.onActivity(activity -> {
                var renderer = LegacyRenderDependencies.accessibility(activity,
                        new com.subhub.app.settings.SettingsRepository(activity),
                        new com.subhub.app.capture.CustomImageManager(activity), taps, loader);
                dependencies.set(renderer);
                var view = new CensorOverlayView(activity, renderer);
                reference.set(view);
                view.setAppearance(new CensorAppearance(CensorAppearance.Type.BOX, 100, 0f,
                        false, false, CensorAppearance.BorderEffect.CLASSIC, false, Color.MAGENTA,
                        List.of(), false, 100, "rectangle", "SubHub", "Blocked"));
                ((FrameLayout) activity.findViewById(android.R.id.content)).addView(view,
                        new FrameLayout.LayoutParams(WIDTH, HEIGHT));
                view.setTracks(tracks(new BBox(100, 160, 120, 100)), WIDTH, HEIGHT, null);
            });
            awaitCommittedFrame(scenario);
            scenario.onActivity(activity -> {
                var view = reference.get();
                var renderer = dependencies.get();
                var image = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
                try {
                    var canvas = new Canvas(image);
                    var tasks = (java.util.Set<?>) pending.get(renderer.callbacks);
                    int before = tasks.size();
                    for (int frame = 0; frame < 64; frame++) view.draw(canvas);
                    assertEquals(Color.BLACK, image.getPixel(150, 210));
                    int[] xy = new int[2];
                    view.getLocationOnScreen(xy);
                    assertTrue(taps.matchesPoint(xy[0] + 150, xy[1] + 210, WIDTH, HEIGHT,
                            SystemClock.uptimeMillis()));
                    assertTrue("Extra tracked wakes: " + (tasks.size() - before),
                            tasks.size() <= before + 1);
                    view.clearContent();
                    assertFalse(taps.matchesPoint(xy[0] + 150, xy[1] + 210, WIDTH, HEIGHT,
                            SystemClock.uptimeMillis()));
                } catch (IllegalAccessException error) { throw new AssertionError(error); }
                finally { image.recycle(); }
            });
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                if (reference.get() != null) reference.get().release();
            });
            loader.shutdownNow();
        }
    }

    @Test public void stationaryVisibleDrawRefreshesWithoutAnotherInference() {
        withView(0f, view -> view.setTracks(tracks(new BBox(100, 160, 120, 100)),
                WIDTH, HEIGHT, null), new Rect(130, 190, 170, 230), true,
                view -> SystemClock.sleep(CensorTapTracker.MAX_DISPLAY_AGE_MILLIS + 250L), false);
    }

    @Test public void discardedSolidLayerRestoresPixelsAndHitsAtTheNewPosition() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        withView(0f, view -> view.setTracks(tracks(new BBox(100, 160, 120, 100)),
                WIDTH, HEIGHT, null), new Rect(130, 110, 170, 150), true, view -> {
            // Simulate the renderer reclaiming an offscreen display list without evicting the track.
            try {
                var cache = CensorOverlayView.class.getDeclaredField("solidRenderLayers");
                cache.setAccessible(true);
                var layers = (java.util.Map<?, ?>) cache.get(view);
                assertEquals(1, layers.size());
                Object layer = layers.values().iterator().next();
                var field = layer.getClass().getDeclaredField("node");
                field.setAccessible(true);
                RenderNode node = (RenderNode) field.get(layer);
                assertTrue(node.hasDisplayList());
                node.discardDisplayList();
                assertFalse(node.hasDisplayList());
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
            view.offsetContent(0, -80, true);
        }, true);
    }

    @Test public void displayedMotionMatchesNewPixelsAndRejectsOldLocation() {
        withView(0f, view -> view.setTracks(tracks(new BBox(100, 160, 120, 100)),
                WIDTH, HEIGHT, null), new Rect(130, 110, 170, 150), true,
                view -> view.offsetContent(0, -80, true), true);
    }

    @Test public void labOwnedDisplayDoesNotBecomeBillableAfterRecordingStops() {
        withView(0f, view -> {
            view.setTapSourceLabOwned(true);
            view.setTracks(tracks(new BBox(100, 160, 120, 100)), WIDTH, HEIGHT, null);
            view.setTapSourceLabOwned(false); // Closing a recording cannot relabel retained pixels.
        }, new Rect(130, 190, 170, 230), false, null, false);
    }

    @Test public void activeLabCannotBillANormalScene() {
        try (CensorLabCensorSession.Lease ignored = CensorLabCensorSession.acquire()) {
            withView(0f, view -> {
                view.setTapSourceLabOwned(false);
                view.setTracks(tracks(new BBox(100, 160, 120, 100)), WIDTH, HEIGHT, null);
            }, new Rect(130, 190, 170, 230), false, null, false);
        }
    }

    @Test public void hiddenOrDetachedViewImmediatelyInvalidatesDisplayedHits() {
        withView(0f, view -> view.setTracks(tracks(new BBox(100, 160, 120, 100)),
                WIDTH, HEIGHT, null), new Rect(130, 190, 170, 230), false,
                view -> view.setVisibility(View.INVISIBLE), true);
    }

    @Test public void offscreenRenderedMaskCannotBillItsFormerLocation() {
        withView(0f, view -> view.setTracks(tracks(new BBox(100, 160, 120, 100)),
                WIDTH, HEIGHT, null), new Rect(130, 190, 170, 230), false,
                view -> view.offsetContent(0, -600, true), true, false);
    }

    @Test public void removingTheNativeViewInvalidatesHitsBeforeAnotherFrame() {
        withView(0f, view -> view.setTracks(tracks(new BBox(100, 160, 120, 100)),
                WIDTH, HEIGHT, null), new Rect(130, 190, 170, 230), false,
                view -> {
                    int[] location = new int[2];
                    view.getLocationOnScreen(location);
                    ((FrameLayout) view.getParent()).removeView(view);
                    assertFalse(view.isAttachedToWindow());
                    assertFalse("Detach must invalidate hits synchronously, without another draw",
                            CensorTapTracker.shared().matchesClick(130 + location[0], 190 + location[1],
                                    170 + location[0], 230 + location[1], WIDTH, HEIGHT,
                                    SystemClock.uptimeMillis()));
                }, true, false);
    }

    @Test public void replacedScopeCannotRearmFromALateDisplayedPacket() {
        withView(0f, view -> view.setTracks(tracks(new BBox(100, 160, 120, 100)),
                WIDTH, HEIGHT, null), new Rect(130, 190, 170, 230), false, view -> {
            long oldScope = CensorTapTracker.shared().scope();
            CensorTapTracker.shared().clear();
            view.setTapSource(false, oldScope);
            view.setTracks(tracks(new BBox(100, 160, 120, 100)), WIDTH, HEIGHT, null);
        }, true);
    }

    @Test public void imageExportCannotArmLiveTapBilling() {
        CensorTapTracker.shared().clear();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            CensorOverlayView view = new CensorOverlayView(
                    InstrumentationRegistry.getInstrumentation().getTargetContext());
            Bitmap image = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
            try {
                view.setAppearance(new CensorAppearance(CensorAppearance.Type.BOX, 100, 0f,
                        false, false, CensorAppearance.BorderEffect.CLASSIC, false, Color.MAGENTA,
                        List.of(), false, 100, "rectangle", "SubHub", "Blocked"));
                view.setTracks(tracks(new BBox(100, 160, 120, 100)), WIDTH, HEIGHT, null);
                view.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
                view.layout(0, 0, WIDTH, HEIGHT);
                view.draw(new Canvas(image));
                assertEquals(Color.BLACK, image.getPixel(150, 210));
                assertFalse(CensorTapTracker.shared().matchesClick(130, 190, 170, 230,
                        WIDTH, HEIGHT, SystemClock.uptimeMillis()));
            } finally { view.release(); image.recycle(); }
        });
    }

    private static void withView(float padding, Setup setup, Rect target) {
        withView(padding, setup, target, true, null, false);
    }

    private static void withView(float padding, Setup setup, Rect target, boolean expected,
            Setup afterDraw, boolean changeOnMain) {
        withView(padding, setup, target, expected, afterDraw, changeOnMain, true);
    }

    private static void withView(float padding, Setup setup, Rect target, boolean expected,
            Setup afterDraw, boolean changeOnMain, boolean expectCensorPixel) {
        CensorTapTracker.shared().clear();
        AtomicReference<CensorOverlayView> reference = new AtomicReference<>();
        try (ActivityScenario<CensorTapFixtureActivity> scenario =
                     ActivityScenario.launch(CensorTapFixtureActivity.class)) {
            scenario.onActivity(activity -> {
                CensorOverlayView view = new CensorOverlayView(activity);
                view.setAppearance(new CensorAppearance(CensorAppearance.Type.BOX, 100, padding,
                        false, false, CensorAppearance.BorderEffect.CLASSIC, false, Color.MAGENTA,
                        List.of(), false, 100, "rectangle", "SubHub", "Blocked"));
                ((FrameLayout) activity.findViewById(android.R.id.content)).addView(view,
                        new FrameLayout.LayoutParams(WIDTH, HEIGHT));
                reference.set(view);
                setup.accept(view);
                assertFalse("Undrawn content must never arm a tap target",
                        CensorTapTracker.shared().matchesClick(0, 0, WIDTH, HEIGHT,
                                WIDTH, HEIGHT, SystemClock.uptimeMillis()));
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            awaitCommittedFrame(scenario);
            SystemClock.sleep(150L);
            int[] displayedLocation = new int[2];
            scenario.onActivity(activity -> reference.get().getLocationOnScreen(displayedLocation));
            if (afterDraw != null) {
                if (changeOnMain) scenario.onActivity(activity -> afterDraw.accept(reference.get()));
                else afterDraw.accept(reference.get());
                InstrumentationRegistry.getInstrumentation().waitForIdleSync();
                awaitCommittedFrame(scenario);
                SystemClock.sleep(150L);
            }
            AtomicReference<Rect> screenTarget = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CensorOverlayView view = reference.get();
                if (expected || expectCensorPixel) assertTrue(view.isAttachedToWindow());
                if (expected) assertTrue(view.isShown());
                assertEquals(WIDTH, view.getWidth());
                int[] location = new int[2];
                if (view.isAttachedToWindow()) view.getLocationOnScreen(location);
                else { location[0] = displayedLocation[0]; location[1] = displayedLocation[1]; }
                Rect translated = new Rect(target);
                translated.offset(location[0], location[1]);
                screenTarget.set(translated);
            });
            Bitmap nativePixels = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
            try {
                Rect clicked = screenTarget.get();
                if ("true".equals(InstrumentationRegistry.getArguments().getString("tap_fixture_capture"))) {
                    java.io.File directory = new java.io.File(
                            InstrumentationRegistry.getInstrumentation().getTargetContext()
                                    .getExternalFilesDir(null), "censor-tap-fixtures-20261011");
                    assertTrue(directory.isDirectory() || directory.mkdirs());
                    try (java.io.FileOutputStream output = new java.io.FileOutputStream(
                            new java.io.File(directory, "native-mask-" + SystemClock.elapsedRealtimeNanos() + ".png"))) {
                        assertTrue(nativePixels.compress(Bitmap.CompressFormat.PNG, 100, output));
                    } catch (java.io.IOException failed) { throw new AssertionError(failed); }
                }
                if (expectCensorPixel && reference.get().getVisibility() == View.VISIBLE) {
                    assertEquals("The fixture must prove the target is actually censored", Color.BLACK,
                            nativePixels.getPixel(clicked.centerX(), clicked.centerY()));
                } else if (!expectCensorPixel) {
                    int background = nativePixels.getPixel(clicked.centerX(), clicked.centerY());
                    // Native composition can quantize this white fixture by one channel level.
                    assertTrue("Offscreen/detached coverage must not be displayed: pixel="
                                    + Integer.toHexString(background) + " target=" + clicked
                                    + " hit=" + CensorTapTracker.shared().matchesClick(clicked.left, clicked.top,
                                    clicked.right, clicked.bottom, nativePixels.getWidth(), nativePixels.getHeight(),
                                    SystemClock.uptimeMillis()),
                            Color.alpha(background) == 255 && Color.red(background) >= 254
                                    && Color.green(background) >= 254 && Color.blue(background) >= 254);
                }
                assertEquals("Displayed censor attribution differs from its eligibility", expected,
                        CensorTapTracker.shared().matchesClick(clicked.left, clicked.top,
                                clicked.right, clicked.bottom, nativePixels.getWidth(), nativePixels.getHeight(),
                                SystemClock.uptimeMillis()));
                if (target.top == 110) assertFalse("Motion must not retain the previous hit region",
                        CensorTapTracker.shared().matchesClick(clicked.left, clicked.top + 80,
                                clicked.right, clicked.bottom + 80, nativePixels.getWidth(),
                                nativePixels.getHeight(), SystemClock.uptimeMillis()));
            } finally { nativePixels.recycle(); }
        } finally { CensorTapTracker.shared().clear(); }
    }

    private static void awaitCommittedFrame(ActivityScenario<CensorTapFixtureActivity> scenario) {
        java.util.concurrent.CountDownLatch committed = new java.util.concurrent.CountDownLatch(1);
        scenario.onActivity(activity -> {
            View content = activity.findViewById(android.R.id.content);
            assertTrue("Native pixel fixtures require hardware rendering", content.isHardwareAccelerated());
            content.getViewTreeObserver().registerFrameCommitCallback(committed::countDown);
            content.invalidate();
        });
        try { assertTrue("A new hardware frame was not committed",
                committed.await(5, java.util.concurrent.TimeUnit.SECONDS)); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new AssertionError(interrupted);
        }
        // Commit is an actual hardware-frame fence, not a claim of compositor/pixel-clock identity.
    }

    private static List<TrackedObject> tracks(BBox box) {
        return new ObjectTracker(DetectorConfig.builder().build()).update(
                List.of(region(box, "face", null)));
    }

    private static Detection region(BBox box, String category, String anchor) {
        return new Detection("TEST", category, 1f, box, true, false,
                Detection.ObservationSource.VISUAL, Detection.GeometryQuality.MODEL, anchor);
    }

    private interface Setup { void accept(CensorOverlayView view); }
}
