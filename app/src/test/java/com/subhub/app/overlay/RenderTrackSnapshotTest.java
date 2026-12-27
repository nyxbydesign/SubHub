package com.subhub.app.overlay;

import static org.junit.Assert.assertEquals;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.ObjectTracker;
import com.subhub.app.detection.RenderSourceReference;

import org.junit.Test;

public final class RenderTrackSnapshotTest {
    private static Detection visual(int x, int y) {
        return new Detection("FEMALE_BREAST_EXPOSED", "breasts", .95f,
                new BBox(x, y, 100, 100), true, true);
    }

    @Test public void projectionMissAndDisplayShareOnePredictionLimitPerTrack() {
        var clock = new com.subhub.app.capture.ImageTime.Clock();
        var tracker = new ObjectTracker(DetectorConfig.builder().velocitySmoothing(1f)
                .trackingSmoothing(1f).motionPrediction(true).maxExtrapolationMs(100f)
                .trackMaxAgeSeconds(.5f).build());
        long start = 80_000_000_000L;
        tracker.update(java.util.List.of(visual(10, 100), visual(300, 300)), start, clock.observe(10_000_000L));
        tracker.update(java.util.List.of(visual(10, 120), visual(300, 280)),
                start + 40_000_000L, clock.observe(50_000_000L));
        var mixed = tracker.update(java.util.List.of(visual(300, 250)),
                start + 100_000_000L, clock.observe(110_000_000L));
        assertEquals(2, mixed.size());
        for (var track : mixed) {
            var drawn = RenderTrackSnapshot.from(track.snapshot());
            if (track.getFramesMissing() == 1) {
                assertEquals(150, drawn.box().getY());
                assertEquals(160, drawn.predict(20, 100).getY());
                assertEquals(170, drawn.predict(100, 100).getY());
                assertEquals(true, drawn.canPredict(39, 100));
                assertEquals(false, drawn.canPredict(40, 100));
            } else {
                assertEquals(250, drawn.box().getY());
                assertEquals(200, drawn.predict(100, 100).getY());
            }
        }
        var missed = tracker.update(java.util.List.of(), start + 180_000_000L, clock.observe(190_000_000L));
        assertEquals(2, missed.size());
        for (var track : missed) {
            var drawn = RenderTrackSnapshot.from(track);
            assertEquals(track.getBox().getX() == 10 ? 170 : 200, drawn.predict(100, 100).getY());
        }
    }

    @Test public void projectionRoundingAndReacquisitionUseTheLastObservation() {
        var clock = new com.subhub.app.capture.ImageTime.Clock();
        var tracker = new ObjectTracker(DetectorConfig.builder().velocitySmoothing(1f)
                .trackingSmoothing(1f).motionPrediction(true).maxExtrapolationMs(10f)
                .trackMaxAgeSeconds(.5f).build());
        long start = 80_000_000_000L;
        tracker.update(java.util.List.of(visual(10, 100)), start, clock.observe(10_000_000L));
        tracker.update(java.util.List.of(visual(10, 105)), start + 10_000_000L, clock.observe(20_000_000L));
        var track = tracker.update(java.util.List.of(), start + 20_000_000L, clock.observe(25_000_000L)).get(0);
        var held = RenderTrackSnapshot.from(track.snapshot());
        assertEquals(108, held.box().getY());
        assertEquals(110, held.predict(5, 10).getY());
        var fresh = tracker.update(java.util.List.of(visual(10, 100)),
                start + 40_000_000L, clock.observe(30_000_000L)).get(0);
        assertEquals(track.getId(), fresh.getId());
        assertEquals(95, RenderTrackSnapshot.from(fresh).predict(10, 10).getY());
        assertEquals(110, held.predict(10, 10).getY());
    }

    @Test public void collidingRowsHaveIndependentLayersRegardlessOfScanOrder() {
        var a = RenderTrackSnapshot.fromWorldTextDetection(new Detection("TEXT_SMUT_OCR_EXPLICIT",
                "text_smut", 1f, new BBox(60, 144, 200, 8), true, false), 0, 0, 320, 480, 320, 480);
        var b = RenderTrackSnapshot.fromWorldTextDetection(new Detection("TEXT_SMUT_OCR_EXPLICIT",
                "text_smut", 1f, new BBox(60, 160, 200, 8), true, false), 0, 0, 320, 480, 320, 480);
        assertEquals(a.id(), b.id());
        var first = new java.util.ArrayList<>(java.util.List.of(a, b));
        var second = new java.util.ArrayList<>(java.util.List.of(b, a));
        assertEquals(2, RenderTrackSnapshot.assignTextIds(first).size());
        assertEquals(2, RenderTrackSnapshot.assignTextIds(second).size());
        assertEquals(a.id(), first.get(0).id());
        assertEquals(first.get(0).id(), second.get(1).id());
        assertEquals(first.get(1).id(), second.get(0).id());
        assertEquals(b.box(), second.get(0).box());
    }

    @Test public void delayedTextLineKeepsWorldExtentAndIdentityThroughBothEdges() {
        for (String type : new String[]{"TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "TEXT_SMUT_OCR_EXPLICIT"}) {
            BBox observed = new BBox(30, 50, 180, 40);
            Detection line = new Detection(type, "text_smut", .95f, observed, true, false);
            var baseline = RenderTrackSnapshot.fromWorldTextDetection(line, 0, 0, 240, 400, 480, 800);
            for (int dy : new int[]{-80, 340}) {
                Detection edge = line.project(observed, 0, dy, 240, 400);
                assertEquals(10, edge.getBox().getHeight());
                var snapshot = RenderTrackSnapshot.fromWorldTextDetection(edge, 0, -dy * 2L,
                        240, 400, 480, 800);
                assertEquals(baseline.box(), snapshot.box());
                assertEquals(baseline.id(), snapshot.id());
                assertEquals(edge.getBox(), RenderTrackSnapshot.fromWorldTextDetection(
                        edge, 0, 0, 480, 800, 480, 800).box());
            }
        }
    }

    @Test public void repeatedEdgeObservationRestoresOnlyTheLatestExtentOnReversal() {
        for (int dx : new int[]{-180, 0, 180}) for (int dy : new int[]{-180, 0, 180}) {
            if (dx == 0 && dy == 0) continue;
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            var first = tracker.update(java.util.List.of(visual(100, 100))).get(0);
            tracker.offsetActiveTracks(dx, dy, 300, 300);
            // Change the visible edge by one pixel and shorten the hidden side.
            BBox observed = new BBox(dx < 0 ? 111 : 101, dy < 0 ? 111 : 101,
                    dx == 0 ? 100 : 90, dy == 0 ? 100 : 90);
            Detection edge = new Detection("FEMALE_BREAST_EXPOSED", "breasts", .95f, observed, true, true)
                    .project(observed, dx, dy, 300, 300);
            var batch = tracker.update(java.util.List.of(edge));
            assertEquals(1, batch.size());
            var live = batch.get(0);
            assertEquals(first.getId(), live.getId());
            assertEquals(edge.getBox(), live.getBox());
            assertEquals(edge.getBox(), live.worldLayerExtent(600, 600));
            assertEquals(observed, RenderTrackSnapshot.fromWorld(
                    live, -dx, -dy, 300, 300, 300, 300).box());
            tracker.offsetActiveTracks(-dx, -dy, 300, 300);
            assertEquals(edge.getBox(), live.getBox());
            var returned = tracker.activeTracks().get(0);
            assertEquals(first.getId(), returned.getId());
            assertEquals(observed, returned.getBox());
            assertEquals(observed, returned.getRawBox());
        }
    }

    @Test public void delayedPartialMaskReversesBetweenDetectorCommits() {
        for (boolean known : new boolean[]{true, false}) {
            RenderSourceReference reference = known ? RenderSourceReference.known(
                    new RenderSourceReference.Origin(1, 2, 3, 320, 480, 4), 100, 0, 0)
                    : RenderSourceReference.UNKNOWN;
            BBox observed = new BBox(100, 160, 120, 100);
            Detection edge = new Detection("FACE", "face", .95f, observed, false, false)
                    .project(observed, 0, -220, 320, 480).withRenderSourceReference(reference);
            ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
            var track = tracker.update(java.util.List.of(edge)).get(0);
            assertEquals(new BBox(100, 0, 120, 40), track.getBox());
            assertEquals(track.getBox(), track.getWorldRenderInput());
            assertEquals(track.getBox(), track.worldLayerExtent(640, 960));
            var snapshot = RenderTrackSnapshot.fromWorld(track, 0, 220, 320, 480, 320, 480);
            assertEquals(observed, ContentSpaceCoordinates.toScreen(
                    snapshot.box(), 0, 0, 320, 480, 320, 480));
        }
    }

    @Test public void unanchoredTextIdentityUsesWorldCoordinates() {
        Detection before = new Detection(
                "TEXT_EXPLICIT", "text_smut", 0.95f,
                new BBox(40, 310, 180, 42), true, true);
        Detection after = new Detection(
                "TEXT_EXPLICIT", "text_smut", 0.95f,
                new BBox(40, 190, 180, 42), true, true);

        RenderTrackSnapshot first = RenderTrackSnapshot.fromWorldTextDetection(
                before, 0L, 300L, 320, 714, 1344, 2992);
        RenderTrackSnapshot second = RenderTrackSnapshot.fromWorldTextDetection(
                after, 0L, 803L, 320, 714, 1344, 2992);

        assertEquals(first.box(), second.box());
        assertEquals(first.id(), second.id());
    }
}
