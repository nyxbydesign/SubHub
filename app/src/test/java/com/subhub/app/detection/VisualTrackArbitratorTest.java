package com.subhub.app.detection;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.List;

public final class VisualTrackArbitratorTest {
    @Test public void identicalEdgeStripsKeepTheContainingExtentWithoutRefreshingAMiss() {
        var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
        var first = tracker.update(List.of(strip(60), strip(160)), 1_000_000_000L);
        assertEquals(2, first.size());
        for (int miss = 0; miss <= 1; miss++) {
            var tracks = miss == 0 ? first : tracker.update(List.of(), 1_100_000_000L);
            var result = VisualTrackArbitrator.arbitrate(tracks);
            assertEquals(1, result.tracks().size());
            var selected = result.tracks().get(0);
            assertEquals(first.get(0).getId(), selected.getId());
            assertEquals(miss, selected.getFramesMissing());
            assertEquals(new BBox(140, -120, 100, 160), selected.worldLayerExtent(480, 480));
            assertEquals(new BBox(140, -20, 100, 60), first.get(0).worldLayerExtent(480, 480));
        }
    }

    @Test public void nestedObservationCanRestoreCoverageWithoutCreatingANewTrack() {
        var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
        var original = tracker.update(List.of(strip(60)), 1_000_000_000L).get(0);
        var small = strip(60);
        small.setTrackId(original.getId());
        var large = strip(160);
        var tracks = tracker.update(List.of(small, large), 1_100_000_000L);
        assertEquals(1, tracks.size());
        assertEquals(original.getId(), large.getTrackId());
        assertEquals(1, original.getFramesTracked());
        assertEquals(2, tracks.get(0).getFramesTracked());
        assertEquals(new BBox(140, 0, 100, 40), original.getBox());
        var render = VisualTrackArbitrator.arbitrate(tracks).tracks();
        assertEquals(1, render.size());
        assertEquals(original.getId(), render.get(0).getId());
        assertEquals(new BBox(140, -120, 100, 160), render.get(0).worldLayerExtent(480, 480));
        tracker.offsetActiveTracks(0, 220, 480, 480);
        assertEquals(new BBox(140, 200, 100, 60), tracker.activeTracks().get(0).getRawBox());
        assertEquals(new BBox(140, 0, 100, 40), original.getRawBox());
        assertEquals(original.getRawBox(), original.getBox());
    }

    @Test public void anotherFrameOrRenderOriginCannotExtendTheWinningStrip() {
        var large = strip(160);
        var shortTrack = new TrackedObject(1, strip(60), 100L);
        for (var other : List.of(
                new TrackedObject(2, large, 99L),
                new TrackedObject(2, large.withRenderSourceReference(RenderSourceReference.unmeasuredFrame()), 100L),
                new TrackedObject(2, large.withRenderSourceReference(RenderSourceReference.known(
                        new RenderSourceReference.Origin(3, 5, 1, 480, 480, 1), 90, 0, 0)), 100L))) {
            var result = VisualTrackArbitrator.arbitrate(List.of(other, shortTrack));
            assertEquals(1, result.tracks().size());
            assertEquals(new BBox(140, -20, 100, 60), result.tracks().get(0).worldLayerExtent(480, 480));
        }
    }

    @Test public void hideOnlyMissesFullyCoveredInTheSameCoordinates() {
        var small = new TrackedObject(1, strip(160), 1L);
        small.miss(null);
        BBox visible = new BBox(100, 0, 200, 140);
        var current = new Detection("FACE_FEMALE", "face", .96f, visible, true, true);
        // The visible strip fits, but on reversal the old observation extends above it.
        assertEquals(2, VisualTrackArbitrator.arbitrate(
                List.of(small, new TrackedObject(2, current, 2L))).tracks().size());
        var inner = tracked(1, new BBox(140, 0, 100, 40), 5);
        inner.miss(null);
        var outer = new TrackedObject(2, current, 2L);
        var result = VisualTrackArbitrator.arbitrate(List.of(inner, outer));
        assertEquals(1, result.tracks().size());
        assertEquals(2, result.tracks().get(0).getId());
        assertEquals(1, result.suppressed());
        var other = current.withRenderSourceReference(RenderSourceReference.unmeasuredFrame());
        assertEquals(2, VisualTrackArbitrator.arbitrate(
                List.of(inner, new TrackedObject(2, other, 2L))).tracks().size());
    }

    private static Detection strip(int height) {
        BBox observed = new BBox(140, 260 - height, 100, height);
        return new Detection("FACE_FEMALE", "face", .95f, observed, true, false)
                .project(observed, 0, -220, 480, 480);
    }

    @Test
    public void nearIdenticalNewIdentityCannotRenderBesideEstablishedTrack() {
        TrackedObject established = tracked(1, new BBox(100, 200, 180, 180), 6);
        TrackedObject duplicate = tracked(2, new BBox(106, 204, 178, 182), 1);

        VisualTrackArbitrator.Result result = VisualTrackArbitrator.arbitrate(
                List.of(duplicate, established));

        assertEquals(1, result.tracks().size());
        assertEquals(1, result.tracks().get(0).getId());
        assertEquals(1, result.suppressed());
    }

    @Test
    public void nearbyDistinctFacesRemainIndependent() {
        TrackedObject first = tracked(1, new BBox(100, 200, 180, 180), 5);
        TrackedObject second = tracked(2, new BBox(220, 205, 180, 180), 4);

        VisualTrackArbitrator.Result result = VisualTrackArbitrator.arbitrate(
                List.of(first, second));

        assertEquals(2, result.tracks().size());
        assertEquals(0, result.suppressed());
    }

    @Test
    public void nestedDifferentSizedCoverageIsNotMistakenForDuplicate() {
        TrackedObject outer = tracked(1, new BBox(100, 200, 240, 240), 5);
        TrackedObject inner = tracked(2, new BBox(145, 245, 120, 120), 4);

        VisualTrackArbitrator.Result result = VisualTrackArbitrator.arbitrate(
                List.of(outer, inner));

        assertEquals(2, result.tracks().size());
        assertEquals(0, result.suppressed());
    }

    @Test
    public void freshReacquisitionUsesOldRenderIdentityAcrossHalfHeightOffset() {
        TrackedObject stale = tracked(41, new BBox(100, 200, 180, 180), 7);
        stale.miss(stale.getBox());
        TrackedObject fresh = tracked(82, new BBox(100, 286, 176, 184), 2);

        VisualTrackArbitrator.Result result = VisualTrackArbitrator.arbitrate(
                List.of(stale, fresh));

        assertEquals(1, result.tracks().size());
        assertEquals(41, result.tracks().get(0).getId());
        assertEquals(fresh.getBox(), result.tracks().get(0).getBox());
        assertEquals(1, result.suppressed());
        assertEquals(1, result.handedOff());
    }

    @Test
    public void oneFrameReacquisitionCannotPullEstablishedRenderGeometry() {
        TrackedObject stale = tracked(41, new BBox(100, 200, 180, 180), 7);
        stale.miss(stale.getBox());
        TrackedObject oneFrame = tracked(82, new BBox(100, 286, 176, 184), 1);

        VisualTrackArbitrator.Result result = VisualTrackArbitrator.arbitrate(
                List.of(stale, oneFrame));

        assertEquals(1, result.tracks().size());
        assertEquals(stale.getBox(), result.tracks().get(0).getBox());
        assertEquals(0, result.handedOff());
    }

    @Test
    public void changedCategoryAloneCannotProvePostScrollIdentity() {
        TrackedObject stale = tracked(
                41, "face_female", new BBox(100, 200, 180, 180), 7);
        stale.miss(stale.getBox());
        TrackedObject fresh = tracked(
                82, "EXPOSED", new BBox(100, 286, 176, 184), 2);

        VisualTrackArbitrator.Result result = VisualTrackArbitrator.arbitrate(
                List.of(stale, fresh));

        assertEquals(2, result.tracks().size());
        // A different category at partial overlap is not sufficient correspondence evidence.
        assertEquals(stale.getId(), result.tracks().get(0).getId());
        assertEquals(stale.getBox(), result.tracks().get(0).getBox());
        assertEquals(0, result.suppressed());
        assertEquals(0, result.handedOff());
    }

    private static TrackedObject tracked(int id, BBox box, int observations) {
        return tracked(id, "face", box, observations);
    }

    private static TrackedObject tracked(
            int id, String category, BBox box, int observations) {
        Detection detection = new Detection("FACE_FEMALE", category, 0.90f,
                box, true, true);
        TrackedObject track = new TrackedObject(id, detection, 0L);
        for (int index = 1; index < observations; index++) {
            track.update(detection, box, 0f, 0f, index * 10_000_000L);
        }
        return track;
    }
}
