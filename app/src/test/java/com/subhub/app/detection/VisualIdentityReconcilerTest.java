package com.subhub.app.detection;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

import java.util.List;

public final class VisualIdentityReconcilerTest {
    @Test public void strongestOverlapOwnsEachTrackOnceWithoutReorderingObservations() {
        var established = tracked(8, face(new BBox(100, 100, 180, 180)));
        var weaker = face(new BBox(75, 80, 240, 230));
        var exact = face(established.getBox());
        var observations = List.of(weaker, exact);
        assertEquals(1, VisualIdentityReconciler.associate(observations, List.of(established)));
        assertEquals(-1, weaker.getTrackId());
        assertEquals(8, exact.getTrackId());
        assertEquals(new BBox(75, 80, 240, 230), observations.get(0).getBox());
    }

    @Test public void anotherFramesHintCannotOverrideSourceGeometry() {
        var first = tracked(1, face(new BBox(80, 120, 160, 170)));
        var second = tracked(2, face(new BBox(330, 125, 160, 170)));
        var left = face(new BBox(88, 124, 160, 170));
        var right = face(new BBox(338, 128, 160, 170));
        left.setTrackId(2);
        right.setTrackId(2);
        assertEquals(2, VisualIdentityReconciler.associate(List.of(left, right), List.of(first, second)));
        assertEquals(1, left.getTrackId());
        assertEquals(2, right.getTrackId());
        assertEquals(0, VisualIdentityReconciler.associate(List.of(left), List.of()));
        assertEquals(-1, left.getTrackId());
    }

    @Test public void equalScoresKeepDetectorOrder() {
        var box = new BBox(100, 100, 180, 180);
        var detections = List.of(face(box), face(box));
        assertEquals(2, VisualIdentityReconciler.associate(detections,
                List.of(tracked(6, face(box)), tracked(3, face(box)))));
        assertEquals(6, detections.get(0).getTrackId());
        assertEquals(3, detections.get(1).getTrackId());
    }

    @Test public void differentCategoryInsideFaceRemainsIndependent() {
        var box = new BBox(100, 100, 220, 220);
        var eyes = new Detection("EYES_DERIVED", "eyes", .95f, new BBox(125, 125, 170, 70), false, true);
        assertEquals(0, VisualIdentityReconciler.associate(List.of(eyes), List.of(tracked(1, face(box)))));
        assertEquals(-1, eyes.getTrackId());
    }

    @Test public void offsetCoverageStillLinksToEstablishedFace() {
        var established = tracked(1, face(new BBox(100, 100, 180, 180)));
        var offset = qualityFace(new BBox(75, 80, 240, 230));
        assertEquals(1, VisualIdentityReconciler.associate(List.of(offset), List.of(established)));
        assertEquals(1, offset.getTrackId());
    }

    @Test public void crossSourceArbitrationKeepsHalfHeightOverlapButRejectsStackedFaces() {
        var realtime = tracked(1, face(new BBox(100, 100, 180, 180)));
        var offset = tracked(2, qualityFace(new BBox(100, 190, 180, 180)));
        var stacked = tracked(3, qualityFace(new BBox(100, 300, 180, 180)));
        assertTrue(VisualIdentityReconciler.likelySameIdentity(realtime, offset));
        assertFalse(VisualIdentityReconciler.likelySameIdentity(realtime, stacked));
    }

    private static TrackedObject tracked(int id, Detection detection) {
        TrackedObject track = new TrackedObject(id, detection, 1_000_000_000L);
        track.update(detection, detection.getBox(), 0f, 0f, 1_100_000_000L);
        return track;
    }

    private static Detection face(BBox box) {
        return new Detection("FACE_FEMALE", "face", 0.82f, box, false, true);
    }

    private static Detection qualityFace(BBox box) {
        return new Detection("FACE_FEMALE", "face", 0.94f, box, false, true,
                Detection.ObservationSource.QUALITY_VISUAL,
                Detection.GeometryQuality.MODEL, null);
    }
}
