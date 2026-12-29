package com.subhub.app.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.ObjectTracker;
import com.subhub.app.detection.RenderSourceReference;

import org.junit.Test;

import java.util.List;

public final class InferenceScrollReprojectorTest {
    @Test public void ocrOnEitherLineKeepsBothNativeRowsAndOneTrackedObservation() {
        var upper = new BBox(60, 80, 200, 36);
        var lower = new BBox(60, 152, 120, 36);
        var rows = new java.util.ArrayList<>(List.of(upper, lower));
        var block = nativeBlock(rows);
        rows.clear();
        var confirmations = new com.subhub.app.detection.text.TextDetectionStabilizer();
        assertEquals(0, confirmations.update(List.of(block), false).size());
        var confirmed = confirmations.update(List.of(block), false);
        assertEquals(1, confirmed.size());
        for (BBox row : List.of(upper, lower)) {
            var ocr = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f, row, true, false);
            var pair = new InferenceScrollReprojector.TextSources(
                    new InferenceScrollReprojector.TextSource(confirmed, 320, 480, 0, 0),
                    new InferenceScrollReprojector.TextSource(List.of(ocr), 320, 480, 0, 0));
            var observations = InferenceScrollReprojector.fuseAtViewport(
                    List.of(), pair, 320, 480, 320, 480, 0, 0, 0, 0);
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            assertEquals(1, observations.size());
            // A partial OCR match does not inherit the whole native block's identity.
            // Its first observation owns an ID but needs confirmation before display.
            assertEquals(0, tracker.update(observations).size());
            int pending = observations.get(0).getTrackId();
            var next = tracker.update(pair.at(320, 480, 320, 480, 0, 0));
            assertEquals(1, next.size());
            assertEquals(pending, next.get(0).getId());
            var layers = pair.forDisplay(320, 480, 320, 480, 0, 0);
            assertEquals(2, layers.size());
            assertEquals(upper, layers.get(0).getBox());
            assertEquals(lower, layers.get(1).getBox());
            org.junit.Assert.assertNotEquals(layers.get(0).getAnchorKey(), layers.get(1).getAnchorKey());
            assertEquals(Detection.ObservationSource.OCR, layers.get(row == upper ? 0 : 1).getSource());
        }
    }

    @Test public void separateRowsRetainTheirOwnExtentsAcrossScalingAndScrollReversal() {
        var block = nativeBlock(List.of(new BBox(60, 80, 200, 36), new BBox(60, 152, 120, 36)));
        var mapped = com.subhub.app.detection.text.TextDetectionCoordinateMapper.screenToCapture(
                List.of(block), 320, 480, 160, 240);
        assertEquals(1, mapped.size());
        var text = new InferenceScrollReprojector.TextSources(
                new InferenceScrollReprojector.TextSource(mapped, 160, 240, 0, 500), null);
        for (int dy : new int[]{0, 140, 0, -340, 0}) {
            var layers = text.forDisplay(320, 480, 320, 480, 0, 500 + dy);
            assertEquals(2, layers.size());
            assertEquals(new BBox(60, 80 - dy, 200, 36), layers.get(0).worldLayerExtent(320, 480));
            assertEquals(new BBox(60, 152 - dy, 120, 36), layers.get(1).worldLayerExtent(320, 480));
            assertEquals(1, text.at(320, 480, 320, 480, 0, 500 + dy).size());
        }
        assertEquals(0, text.forDisplay(320, 480, 320, 480, 0, 700).size());
    }

    @Test public void ocrInTheGapCannotReplaceEitherExactLine() {
        var block = nativeBlock(List.of(new BBox(60, 80, 200, 36), new BBox(60, 152, 120, 36)));
        var middle = new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                new BBox(80, 125, 100, 14), true, false);
        var pair = new InferenceScrollReprojector.TextSources(
                new InferenceScrollReprojector.TextSource(List.of(block), 320, 480, 0, 0),
                new InferenceScrollReprojector.TextSource(List.of(middle), 320, 480, 0, 0));
        var display = pair.forDisplay(320, 480, 320, 480, 0, 0);
        assertEquals(3, display.size());
        assertEquals(block.sourceLines().get(0), display.get(0).getBox());
        assertEquals(block.sourceLines().get(1), display.get(1).getBox());
        assertEquals(middle.getBox(), display.get(2).getBox());
    }

    @Test public void sameOuterBoundsCannotHideAChangedLowerRow() {
        var first = new BBox(60, 80, 200, 36);
        var fingerprints = new java.util.HashSet<String>();
        for (int width : new int[]{120, 160}) {
            var block = nativeBlock(List.of(first, new BBox(60, 152, width, 36)));
            var text = new InferenceScrollReprojector.TextSources(
                    new InferenceScrollReprojector.TextSource(List.of(block), 320, 480, 0, 0), null);
            var lines = text.forDisplay(320, 480, 320, 480, 0, 0);
            fingerprints.add(AccessibilityLegacyPipeline.textLayerFingerprint(lines, 320, 480));
        }
        assertEquals(2, fingerprints.size());
    }

    private static Detection nativeBlock(List<BBox> rows) {
        return new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                new BBox(60, 80, 200, 108), true, false, Detection.ObservationSource.ACCESSIBILITY,
                Detection.GeometryQuality.EXACT, "caption").withSourceLines(rows);
    }

    @Test public void aMatchingVisibleStripCannotHideNewTextGeometry() {
        var line = line(20, Detection.ObservationSource.OCR);
        var clipped = line.project(line.getBox(), 0, -50, 500, 1000);
        var shorter = line.project(new BBox(100, 40, 300, 40), 0, -50, 500, 1000);
        assertEquals(clipped.getBox(), shorter.getBox());
        org.junit.Assert.assertNotEquals(
                AccessibilityLegacyPipeline.textLayerFingerprint(List.of(clipped), 500, 1000),
                AccessibilityLegacyPipeline.textLayerFingerprint(List.of(shorter), 500, 1000));
    }

    @Test public void delayedEdgeObservationsRecoverOnlyTheirOwnSourcePixels() {
        for (var origin : List.of(Detection.ObservationSource.VISUAL,
                Detection.ObservationSource.ACCESSIBILITY, Detection.ObservationSource.OCR)) {
            boolean visual = origin == Detection.ObservationSource.VISUAL;
            Detection input = visual ? detection(new BBox(50, 10, 150, 30)) : line(20, origin);
            var text = visual ? InferenceScrollReprojector.TextSources.EMPTY
                    : new InferenceScrollReprojector.TextSources(
                            origin == Detection.ObservationSource.ACCESSIBILITY
                                    ? new InferenceScrollReprojector.TextSource(List.of(input), 500, 1000, 0, 100) : null,
                            origin == Detection.ObservationSource.OCR
                                    ? new InferenceScrollReprojector.TextSource(List.of(input), 500, 1000, 0, 100) : null);
            Detection edge = InferenceScrollReprojector.fuseAtViewport(
                    visual ? List.of(input) : List.of(), text, 250, 500, 500, 1000,
                    0, visual ? 100 : 700, 0, 150).get(0);
            assertEquals(new BBox(50, 0, 150, 15), edge.getBox());
            var tracker = new ObjectTracker(
                    DetectorConfig.builder().motionPrediction(false).build());
            var track = tracker.update(List.of(edge.withRenderSourceReference(
                    RenderSourceReference.UNKNOWN)), 1_000_000_000L).get(0);
            tracker.offsetActiveTracks(0, 25, 250, 500);
            assertEquals(edge.getBox(), track.getBox());
            var returned = tracker.activeTracks().get(0);
            assertEquals(track.getId(), returned.getId());
            track = returned;
            assertEquals(new BBox(50, 10, 150, 30), track.getBox());
            assertEquals(track.getBox(), track.getRawBox());
            assertEquals(origin, track.getObservationSource());
        }
    }

    @Test public void overlappingCaptionCannotResizeOrTruncateAnImageOnReversal() {
        for (var origin : List.of(Detection.ObservationSource.ACCESSIBILITY, Detection.ObservationSource.OCR)) {
            var reference = RenderSourceReference.known(
                    new RenderSourceReference.Origin(1, 2, 3, 500, 1000, 4), 100, 0, 40);
            var image = detection(new BBox(160, 20, 100, 80)).withRenderSourceReference(reference);
            image.setTrackId(42);
            var caption = new InferenceScrollReprojector.TextSource(
                    List.of(line(20, origin)), 500, 1000, 0, 130);
            var text = origin == Detection.ObservationSource.OCR
                    ? new InferenceScrollReprojector.TextSources(null, caption)
                    : new InferenceScrollReprojector.TextSources(caption, null);

            // The caption has its own layer. Only the image crossed the top of the viewport.
            var result = InferenceScrollReprojector.fuseAtViewport(
                    List.of(image), text, 500, 1000, 500, 1000, 0, 100, 0, 150);
            assertEquals(1, result.size());
            var fused = result.get(0);
            assertEquals(new BBox(160, 0, 100, 50), fused.getBox());
            assertEquals(42, fused.getTrackId());
            assertSame(reference, fused.getRenderSourceReference());
            assertEquals(new BBox(100, 0, 300, 60), text.at(500, 1000, 500, 1000, 0, 150).get(0).getBox());

            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            var track = tracker.update(result, 1_000_000_000L).get(0);
            tracker.offsetActiveTracks(0, 50, 500, 1000);
            assertEquals(fused.getBox(), track.getBox());
            var returned = tracker.activeTracks().get(0);
            assertEquals(track.getId(), returned.getId());
            track = returned;
            assertEquals(image.getBox(), track.getRawBox());
            assertEquals(image.getBox(), track.getBox());
        }
    }

    @Test public void fusedTextReversalRestoresOnlyThePreferredOcrExtent() {
        var nativeLine = line(20, Detection.ObservationSource.ACCESSIBILITY);
        var ocrLine = line(220, Detection.ObservationSource.OCR);
        var text = new InferenceScrollReprojector.TextSources(
                new InferenceScrollReprojector.TextSource(List.of(nativeLine), 500, 1000, 0, 700),
                new InferenceScrollReprojector.TextSource(List.of(ocrLine), 500, 1000, 0, 490));
        var projected = text.at(500, 1000, 500, 1000, 0, 750);
        assertEquals(1, projected.size());
        var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
        var track = tracker.update(projected, 1_000_000_000L).get(0);
        assertEquals(new BBox(100, 0, 300, 20), track.getBox());
        tracker.offsetActiveTracks(0, 50, 500, 1000);
        assertEquals(projected.get(0).getBox(), track.getBox());
        var returned = tracker.activeTracks().get(0);
        assertEquals(track.getId(), returned.getId());
        track = returned;
        assertEquals(new BBox(100, 10, 300, 60), track.getBox());
        assertEquals(Detection.ObservationSource.OCR, track.getObservationSource());
    }

    @Test public void projectionPreservesGeometryIdentityAndRenderReference() {
        RenderSourceReference reference = RenderSourceReference.known(
                new RenderSourceReference.Origin(1, 2, 3, 1080, 2400, 4), 100, 0, 40);
        Detection source = detection(new BBox(200, 800, 300, 400))
                .withRenderSourceReference(reference);
        source.setTrackId(42);
        Detection result = InferenceScrollReprojector.toCurrentViewport(
                List.of(source), 1080, 2400, 1080, 2400, 0, 0, 0, 50).get(0);
        assertEquals(42, result.getTrackId());
        assertSame(reference, result.getRenderSourceReference());
        assertEquals(new BBox(200, 750, 300, 400), result.getBox());
    }

    @Test public void scrollDownMovesOldScreenshotDetectionUpToLivePosition() {
        Detection detection = detection(new BBox(200, 800, 300, 400));

        List<Detection> shifted = InferenceScrollReprojector.toCurrentViewport(
                List.of(detection), 1080, 2400, 1080, 2400,
                100L, 400L, 100L, 580L);

        assertEquals(new BBox(200, 620, 300, 400), shifted.get(0).getBox());
    }

    @Test public void projectionScalesScreenMotionIntoCaptureCoordinates() {
        Detection detection = detection(new BBox(100, 200, 80, 120));

        List<Detection> shifted = InferenceScrollReprojector.toCurrentViewport(
                List.of(detection), 540, 1200, 1080, 2400,
                0L, 0L, 0L, 200L);

        assertEquals(new BBox(100, 100, 80, 120), shifted.get(0).getBox());
    }

    @Test public void offscreenResultsAreDroppedAndVisibleEdgesAreClipped() {
        List<Detection> shifted = InferenceScrollReprojector.toCurrentViewport(
                List.of(
                        detection(new BBox(10, 10, 50, 50)),
                        detection(new BBox(100, 180, 100, 80))),
                300, 240, 300, 240,
                0L, 0L, 0L, 80L);

        assertEquals(1, shifted.size());
        assertEquals(new BBox(100, 100, 100, 80), shifted.get(0).getBox());
    }

    @Test public void unchangedScrollReusesDetectionList() {
        List<Detection> detections = List.of(detection(new BBox(10, 10, 50, 50)));
        assertSame(detections, InferenceScrollReprojector.toCurrentViewport(
                detections, 300, 240, 300, 240,
                10L, 20L, 10L, 20L));
    }

    @Test public void projectionPreservesAccessibilityAnchorAndGeometryAuthority() {
        Detection anchored = new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut",
                0.9f, new BBox(100, 200, 300, 60), true, false,
                Detection.ObservationSource.ACCESSIBILITY,
                Detection.GeometryQuality.EXACT,
                "a11y:id:post-1");

        Detection shifted = InferenceScrollReprojector.toCurrentViewport(
                List.of(anchored), 1080, 2400, 1080, 2400,
                0L, 0L, 0L, 100L).get(0);

        assertEquals(Detection.ObservationSource.ACCESSIBILITY, shifted.getSource());
        assertEquals(Detection.GeometryQuality.EXACT, shifted.getGeometryQuality());
        assertEquals("a11y:id:post-1", shifted.getAnchorKey());
    }

    @Test public void disjointVisualFrameCannotEraseCurrentTextInEitherDirection() {
        for (int previous : new int[] {0, 4000}) {
            Detection line = line(400, Detection.ObservationSource.ACCESSIBILITY);
            line.setTrackId(23);
            var text = new InferenceScrollReprojector.TextSources(
                    new InferenceScrollReprojector.TextSource(List.of(line), 1000, 2000, 0, 2000), null);
            // The old two-step mapping lost this line at the intermediate clip.
            assertEquals(0, text.at(500, 1000, 1000, 2000, 0, previous).size());
            var result = InferenceScrollReprojector.fuseAtViewport(
                    List.of(detection(new BBox(10, 200, 200, 60))), text,
                    500, 1000, 1000, 2000, 0, previous, 0, 2000);
            assertEquals(1, result.size());
            assertEquals(new BBox(50, 200, 150, 30), result.get(0).getBox());
            assertEquals("line", result.get(0).getAnchorKey());
            assertEquals(23, result.get(0).getTrackId());
        }
    }

    @Test public void clippingDoesNotMakeAdjacentLinesDuplicates() {
        var text = new InferenceScrollReprojector.TextSources(
                new InferenceScrollReprojector.TextSource(List.of(nativeRow(100, "upper")), 500, 1000, 0, 0),
                new InferenceScrollReprojector.TextSource(List.of(ocrRow(150)), 500, 1000, 0, 0));
        for (int y : new int[]{0, 155, 0}) {
            var lines = text.at(500, 1000, 500, 1000, 0, y);
            assertEquals(2, lines.size());
            assertEquals(100 - y, lines.get(0).worldLayerExtent(500, 1000).getY());
            assertEquals(150 - y, lines.get(1).worldLayerExtent(500, 1000).getY());
        }
    }

    @Test public void weakOcrOverlapCannotJoinConfirmedRowsDuringTracking() {
        var upper = nativeRow(100, "upper");
        var lower = nativeRow(150, "lower");
        var ocr = ocrRow(129);
        var text = new InferenceScrollReprojector.TextSources(
                new InferenceScrollReprojector.TextSource(List.of(upper, lower), 500, 1000, 0, 0),
                new InferenceScrollReprojector.TextSource(List.of(ocr), 500, 1000, 0, 0));
        var world = text.at(500, 1000, 500, 1000, 0, 0);
        assertEquals(2, world.size());
        for (var visual : List.of(List.<Detection>of(), List.of(detection(new BBox(10, 500, 30, 60))))) {
            var tracked = InferenceScrollReprojector.fuseAtViewport(
                    visual, text, 500, 1000, 500, 1000, 0, 0, 0, 0);
            assertEquals(visual.size() + 2, tracked.size());
        }
    }

    @Test public void ambiguousOcrBridgeCannotReplaceEitherConfirmedRow() {
        var upper = nativeRow(100, "upper");
        var lower = nativeRow(140, "lower");
        var bridge = ocrRow(120);
        for (var order : List.of(List.of(upper, lower), List.of(lower, upper))) {
            var text = new InferenceScrollReprojector.TextSources(
                    new InferenceScrollReprojector.TextSource(order, 500, 1000, 0, 0),
                    new InferenceScrollReprojector.TextSource(List.of(bridge), 500, 1000, 0, 0));
            for (int y : new int[]{0, 130}) {
                var lines = text.at(500, 1000, 500, 1000, 0, y);
                assertEquals(2, lines.size());
                for (int i = 0; i < lines.size(); i++) {
                    var expected = order.get(i);
                    assertEquals(expected.getAnchorKey(), lines.get(i).getAnchorKey());
                    assertEquals(expected.getBox().getY() - y, lines.get(i).worldLayerExtent(500, 1000).getY());
                }
            }
        }
    }

    @Test public void ocrCorrectionFollowsTheMatchingRowAcrossScanOrderAndReversal() {
        var upper = nativeRow(100, "upper");
        var lower = nativeRow(140, "lower");
        var correction = ocrRow(242);
        var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
        var ids = new java.util.HashMap<String, Integer>();
        int previous = 0;
        long now = 1_000_000_000L;
        for (int y : new int[]{0, 40, 0, 40, 0, 40}) {
            var rows = y == 0 ? List.of(upper, lower) : List.of(lower, upper);
            var text = new InferenceScrollReprojector.TextSources(
                    new InferenceScrollReprojector.TextSource(rows, 500, 1000, 0, 100),
                    new InferenceScrollReprojector.TextSource(List.of(correction), 500, 1000, 0, 0));
            var lines = text.at(500, 1000, 500, 1000, 0, 100 + y);
            assertEquals(2, lines.size());
            var top = lines.get(y == 0 ? 0 : 1);
            var bottom = lines.get(y == 0 ? 1 : 0);
            assertEquals(new BBox(100, 100 - y, 300, 60), top.getBox());
            assertEquals(new BBox(100, 142 - y, 300, 60), bottom.getBox());
            assertEquals(Detection.ObservationSource.OCR, bottom.getSource());
            assertEquals("lower", bottom.getAnchorKey());

            var fused = InferenceScrollReprojector.fuseAtViewport(
                    List.of(), text, 500, 1000, 500, 1000, 0, 0, 0, 100 + y);
            tracker.offsetActiveTracks(0, previous - y, 500, 1000);
            var tracks = tracker.update(fused, now);
            assertEquals(2, tracks.size());
            for (var track : tracks) {
                ids.putIfAbsent(track.getAnchorKey(), track.getId());
                assertEquals((int) ids.get(track.getAnchorKey()), track.getId());
                assertEquals(0, track.getFramesMissing());
            }
            previous = y;
            now += 100_000_000L;
        }
        assertEquals(2, ids.size());
    }

    private static Detection nativeRow(int y, String anchor) {
        return line(y, Detection.ObservationSource.ACCESSIBILITY).withObservation(
                Detection.ObservationSource.ACCESSIBILITY, Detection.GeometryQuality.EXACT, anchor);
    }

    private static Detection ocrRow(int y) {
        return line(y, Detection.ObservationSource.OCR).withObservation(
                Detection.ObservationSource.OCR, Detection.GeometryQuality.EXACT, null);
    }

    @Test public void nativeAndOcrFuseAtTheirCommonDestinationWithoutIntermediateClipping() {
        var nativeLine = line(20, Detection.ObservationSource.ACCESSIBILITY);
        var ocrLine = line(220, Detection.ObservationSource.OCR);
        var text = new InferenceScrollReprojector.TextSources(
                new InferenceScrollReprojector.TextSource(List.of(nativeLine), 500, 1000, 0, 700),
                new InferenceScrollReprojector.TextSource(List.of(ocrLine), 500, 1000, 0, 500));
        var result = InferenceScrollReprojector.fuseAtViewport(
                List.of(detection(new BBox(10, 500, 30, 60))), text,
                500, 1000, 500, 1000, 0, 750, 0, 700);
        assertEquals(2, result.size());
        assertEquals(new BBox(10, 550, 30, 60), result.get(0).getBox());
        assertEquals(nativeLine.getBox(), result.get(1).getBox());
        assertEquals(Detection.ObservationSource.OCR, result.get(1).getSource());
        assertEquals(new BBox(100, 0, 300, 30), text.at(500, 1000, 500, 1000, 0, 750).get(0).getBox());
        assertEquals(0, text.at(500, 1000, 500, 1000, 0, 900).size());
    }

    private static Detection line(int y, Detection.ObservationSource source) {
        return new Detection(source == Detection.ObservationSource.OCR
                ? "TEXT_SMUT_OCR_EXPLICIT" : "TEXT_SMUT_ACCESSIBILITY_EXPLICIT",
                "text_smut", .95f, new BBox(100, y, 300, 60), true, false,
                source, Detection.GeometryQuality.EXACT, "line");
    }

    private static Detection detection(BBox box) {
        return new Detection("EXPOSED_TEST", "EXPOSED", 1f, box, true, true);
    }
}
