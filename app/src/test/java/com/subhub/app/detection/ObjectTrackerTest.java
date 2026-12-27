package com.subhub.app.detection;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

public final class ObjectTrackerTest {
    @Test public void partialScrollReversalRestoresObservedExtentWithoutNewDetection() {
        for (boolean text : new boolean[]{false, true}) {
            BBox source = new BBox(30, 60, 100, 120);
            ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder()
                    .motionPrediction(false).build());
            if (text) {
                assertTrue(tracker.update(List.of(textDetection(source)), 950_000_000L).isEmpty());
            }
            TrackedObject track = tracker.update(List.of(text ? textDetection(source) : detection(source)),
                    1_000_000_000L).get(0);
            tracker.offsetActiveTracks(-100, -160, 200, 300);
            assertEquals(source, track.getBox());
            int id = track.getId();
            track = tracker.activeTracks().get(0);
            BBox strip = new BBox(0, 0, 30, 20);
            assertEquals(strip, track.getBox());
            TrackedObject evidence = track.snapshotOffsetToViewport(100, 160, 200, 300);
            assertEquals(source, evidence.getRawBox());
            assertEquals(strip, track.getBox());
            tracker.update(List.of(), 1_020_000_000L);
            tracker.offsetActiveTracks(50, 80, 200, 300);
            track = tracker.activeTracks().get(0);
            assertEquals(new BBox(0, 0, 80, 100), track.getBox());
            tracker.offsetActiveTracks(50, 80, 200, 300);
            track = tracker.activeTracks().get(0);
            assertEquals(source, track.getBox());
            assertEquals(source, track.getRawBox());
            assertEquals(source, track.predict(1_030_000_000L, 50f));
            assertEquals(1, track.getFramesMissing());
            assertEquals(1_000_000_000L, track.getLastSeenNanos());
            assertEquals(id, track.getId());
        }
    }

    @Test public void clippedGeometryDoesNotOutliveItsObservationOrViewport() {
        BBox source = new BBox(40, 100, 100, 120);
        TrackedObject track = new TrackedObject(1, detection(source), 1L);
        track.offset(130, 170, 200, 300);
        TrackedObject original = track.snapshot();
        assertEquals(new BBox(170, 270, 30, 30), track.getBox());
        BBox replacement = new BBox(165, 265, 35, 35);
        track.update(detection(replacement), replacement, 0, 0, 2L);
        track.offset(-130, -170, 200, 300);
        assertEquals(new BBox(35, 95, 35, 35), track.getRawBox());
        TrackedObject resized = original.snapshotOffsetToViewport(-130, -170, 400, 600);
        assertEquals(new BBox(40, 100, 30, 30), resized.getBox());
        original.offset(-130, -170, 200, 300);
        assertEquals(source, original.getBox());
        original.offset(0, -220, 200, 300);
        assertFalse(original.isActive());
        assertFalse(original.snapshotOffsetToViewport(0, 220, 200, 300).isActive());
    }

    @Test public void projectionVelocityAndMissPredictionIgnoreCompletionJitter() {
        for (long latency : new long[]{1_000_000L, 300_000_000L}) {
            var clock = new com.subhub.app.capture.ImageTime.Clock();
            var tracker = new ObjectTracker(DetectorConfig.builder().velocitySmoothing(1f)
                    .trackingSmoothing(1f).motionPrediction(true).maxExtrapolationMs(100f)
                    .minRemoveFrames(1).trackMaxAgeSeconds(.5f).build());
            long start = 80_000_000_000L;
            tracker.update(List.of(detection(new BBox(10, 100, 100, 100))), start, clock.observe(10_000_000L));
            clock.observe(30_000_000L); // Captured but replaced before inference.
            long ready = start + latency;
            var moved = tracker.update(List.of(detection(new BBox(10, 120, 100, 100))),
                    ready, clock.observe(50_000_000L)).get(0);
            assertEquals(.5f, moved.getVelocityY(), .0001f);
            assertEquals(ready, moved.getLastSeenNanos());
            var miss = tracker.update(List.of(), ready + 400_000_000L, clock.observe(70_000_000L));
            assertEquals(130, miss.get(0).getBox().getY());
            var reversed = tracker.update(List.of(detection(new BBox(10, 100, 100, 100))),
                    ready + 410_000_000L, clock.observe(90_000_000L)).get(0);
            assertEquals(-.5f, reversed.getVelocityY(), .0001f);
            assertTrue(tracker.update(List.of(), ready + 1_000_000_000L, clock.observe(91_000_000L)).isEmpty());
        }
    }

    @Test public void readerChangeAndDroppedClockRegressionBreakPredictionWithoutLosingIdentity() {
        var clock = new com.subhub.app.capture.ImageTime.Clock();
        var tracker = new ObjectTracker(DetectorConfig.builder().velocitySmoothing(1f).build());
        var first = tracker.update(List.of(detection(new BBox(0, 30, 80, 80))), 1L, clock.observe(10_000_000L)).get(0);
        var moved = tracker.update(List.of(detection(new BBox(0, 40, 80, 80))), 2L, clock.observe(20_000_000L)).get(0);
        assertEquals(first.getId(), moved.getId());
        assertEquals(1f, moved.getVelocityY(), 0f);
        clock.observe(2L);
        var missed = tracker.update(List.of(), 3L, clock.observe(30_000_000L)).get(0);
        assertEquals(first.getId(), missed.getId());
        assertEquals(0f, missed.getVelocityY(), 0f);
        assertEquals(40, missed.getBox().getY());
        assertEquals(1f, moved.getVelocityY(), 0f);
        assertEquals(30, first.getBox().getY());
        long local = 4;
        for (var time : List.of(clock.observe(35_000_000L), clock.observe(35_000_000L),
                clock.observe(0), clock.observe(80_000_000L),
                new com.subhub.app.capture.ImageTime.Clock().observe(100_000_000L))) {
            var next = tracker.update(List.of(detection(new BBox(0, (int) local * 2 + 40, 80, 80))),
                    local++, time);
            assertEquals(1, next.size());
            assertEquals(first.getId(), next.get(0).getId());
            assertEquals(0f, next.get(0).getVelocityY(), 0f);
        }
    }

    @Test public void visualRetirementPreservesExactTextTrackIdentityAndAge() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        Detection visual = detection(new BBox(10, 10, 50, 50));
        Detection text = new Detection("explicit_language", "text_smut", 0.99f,
                new BBox(120, 150, 120, 20), false, false).withObservation(
                        Detection.ObservationSource.ACCESSIBILITY, Detection.GeometryQuality.EXACT,
                        "synthetic:paragraph");
        List<TrackedObject> tracks = tracker.update(java.util.Arrays.asList(visual, text), 1_000_000_000L);
        TrackedObject originalText = tracks.stream().filter(track -> "text_smut".equals(track.getCategory()))
                .findFirst().get();
        int id = originalText.getId();
        assertEquals(1, tracker.clearVisualTracks());
        assertEquals(1, tracker.activeTracks().size());
        assertTrue(originalText != tracker.activeTracks().get(0));
        assertEquals(id, tracker.activeTracks().get(0).getId());
        assertEquals(1_000_000_000L, tracker.activeTracks().get(0).getLastSeenNanos());
        assertEquals(0, tracker.clearVisualTracks());
    }

    @Test
    public void nearbyDetectionsRetainTrackIdentity() {
        DetectorConfig config = DetectorConfig.builder().trackingSmoothing(0.5f).build();
        ObjectTracker tracker = new ObjectTracker(config);
        Detection first = detection(new BBox(10, 10, 50, 50));
        List<TrackedObject> initial = tracker.update(Collections.singletonList(first), 1_000_000_000L);
        Detection moved = detection(new BBox(20, 10, 50, 50));
        List<TrackedObject> next = tracker.update(Collections.singletonList(moved), 1_050_000_000L);

        assertEquals(initial.get(0).getId(), next.get(0).getId());
        assertEquals(initial.get(0).getId(), moved.getTrackId());
        assertEquals(new BBox(15, 10, 50, 50), next.get(0).getBox());
    }

    @Test
    public void staleTrackExpiresAfterAgeAndMissingFrameThresholds() {
        DetectorConfig config = DetectorConfig.builder()
                .trackMaxAgeSeconds(0.2f)
                .minRemoveFrames(2)
                .build();
        ObjectTracker tracker = new ObjectTracker(config);
        tracker.update(Collections.singletonList(detection(new BBox(10, 10, 50, 50))), 1_000_000_000L);
        tracker.update(Collections.emptyList(), 1_100_000_000L);
        List<TrackedObject> result = tracker.update(Collections.emptyList(), 1_300_000_000L);

        assertTrue(result.isEmpty());
        assertEquals(0, tracker.retainedTrackCount());
    }

    @Test
    public void repeatedExpiryDoesNotGrowRetainedTrackerState() {
        DetectorConfig config = DetectorConfig.builder()
                .trackMaxAgeSeconds(0.01f)
                .minRemoveFrames(1)
                .build();
        ObjectTracker tracker = new ObjectTracker(config);

        for (int cycle = 0; cycle < 100; cycle++) {
            long seenAt = 1_000_000_000L + cycle * 100_000_000L;
            tracker.update(Collections.singletonList(
                    detection(new BBox(cycle, cycle, 50, 50))), seenAt);
            tracker.update(Collections.emptyList(), seenAt + 20_000_000L);
        }

        assertEquals(0, tracker.retainedTrackCount());
    }

    @Test
    public void classificationFlickerRetainsSpatialIdentity() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        Detection first = detection(new BBox(10, 10, 50, 50));
        int id = tracker.update(Collections.singletonList(first), 1_000_000_000L).get(0).getId();
        Detection relabeled = new Detection("FEMALE_BREAST_COVERED", "breasts_covered",
                0.88f, new BBox(12, 11, 51, 49), true, true);

        List<TrackedObject> result = tracker.update(
                Collections.singletonList(relabeled), 1_100_000_000L);

        assertEquals(id, result.get(0).getId());
        assertEquals(id, relabeled.getTrackId());
    }

    @Test
    public void imageReplacingTextPublishesOnTheFirstVisualObservation() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        BBox box = new BBox(90, 175, 100, 45);
        tracker.update(List.of(textDetection(box)), 1_000_000_000L);
        int textId = tracker.update(List.of(textDetection(box)), 1_100_000_000L)
                .get(0).getId();

        Detection face = new Detection("FACE_FEMALE", "face", 0.95f, box, false, true);
        List<TrackedObject> tracks = tracker.update(List.of(face), 1_200_000_000L);
        List<TrackedObject> visual = VisualTrackArbitrator.arbitrate(tracks).tracks();

        assertEquals(1, visual.size());
        assertEquals("face", visual.get(0).getCategory());
        assertEquals(face.getTrackId(), visual.get(0).getId());
        assertTrue(face.getTrackId() != textId);
    }

    @Test public void anEnclosingHitSupportsOnlyThisDisplayWithoutConfirmingAnotherIdentity() {
        var small = new BBox(160, 200, 60, 60);
        var large = new BBox(70, 90, 280, 320);
        for (boolean reverse : new boolean[]{true, false}) {
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            for (int i = 0; i < 3; i++) tracker.update(List.of(detection(small)), i);
            var anchor = detection(small);
            var enclosing = new Detection("FACE_FEMALE", "face", .97f, large, false, true);
            var batch = reverse ? List.of(enclosing, anchor) : List.of(anchor, enclosing);
            assertEquals(1, VisualIdentityReconciler.associate(batch, tracker.activeTracks()));
            var tracks = tracker.update(batch, 4L);
            assertEquals(1, tracks.size());
            var frame = tracks.get(0);
            assertEquals(enclosing.getTrackId(), frame.getId());
            assertEquals(anchor.getTrackId(), frame.getId());
            assertEquals(4, frame.getFramesTracked());
            assertFalse(frame.isConfirmed());
            assertEquals("breasts", frame.getCategory());
            assertEquals(small, frame.getRawBox());
            assertEquals(small, frame.getBox());
            assertEquals(large, frame.getDisplayBox());
            assertEquals(large, frame.worldLayerExtent(500, 600));
            assertEquals(small, tracker.activeTracks().get(0).getDisplayBox());

            var next = tracker.update(List.of(detection(small)), 5L).get(0);
            assertEquals(frame.getId(), next.getId());
            assertTrue(next.isConfirmed());
            assertEquals(small, next.getDisplayBox());
            assertEquals(small, next.worldLayerExtent(500, 600));
            assertFalse(frame.isConfirmed());
            assertEquals(large, frame.getDisplayBox());
        }
    }

    @Test public void anotherOriginOrAnIncompleteOverlapCannotStretchAFrame() {
        var small = new BBox(160, 200, 60, 60);
        var large = new BBox(70, 90, 280, 320);
        for (Detection extra : List.of(
                detection(large).withRenderSourceReference(RenderSourceReference.unmeasuredFrame()),
                detection(new BBox(170, 90, 280, 320)), detection(.01f, large))) {
            var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false).build());
            tracker.update(List.of(detection(small)), 1L);
            var tracks = tracker.update(List.of(detection(small), extra), 2L);
            assertEquals(1, tracks.size());
            assertEquals(small, tracks.get(0).getDisplayBox());
            assertEquals(small, tracks.get(0).worldLayerExtent(500, 600));
        }
    }

    @Test public void equalClockReadingsStillCountMissesAndAnExpiringMaskCannotSwallowANewHit() {
        var tracker = new ObjectTracker(DetectorConfig.builder().motionPrediction(false)
                .trackMaxAgeSeconds(.5f).minRemoveFrames(2).build());
        var small = new BBox(160, 200, 60, 60);
        for (int i = 0; i < 5; i++) tracker.update(List.of(detection(small)), 1L);
        var previous = tracker.update(List.of(), 1L).get(0);
        assertEquals(1, previous.getFramesMissing());
        assertTrue(previous.isConfirmed());
        var large = new BBox(150, 190, 420, 420);
        var hit = detection(large);
        var result = tracker.update(List.of(hit), 600_000_001L);
        assertEquals(1, result.size());
        var current = result.get(0);
        assertEquals(large, current.getBox());
        assertEquals(current.getId(), hit.getTrackId());
        assertTrue(previous.getId() != current.getId());
        assertFalse(current.isConfirmed());
        assertEquals(1, current.getFramesTracked());
    }

    @Test
    public void nestedOverlayDetectionDoesNotCreateRecursiveTrack() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        Detection original = detection(new BBox(20, 20, 100, 100));
        tracker.update(Collections.singletonList(original), 1_000_000_000L);
        tracker.update(Collections.singletonList(
                detection(new BBox(20, 20, 100, 100))), 1_100_000_000L);
        Detection nested = detection(new BBox(45, 45, 40, 40));

        List<TrackedObject> result = tracker.update(
                java.util.Arrays.asList(detection(new BBox(20, 20, 100, 100)), nested),
                1_200_000_000L);

        assertEquals(1, result.size());
        assertEquals(result.get(0).getId(), nested.getTrackId());
    }

    @Test
    public void scrollMotionMovesTrackerWithoutCreatingAStackedIdentity() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder()
                .trackingSmoothing(1f).build());
        Detection original = detection(new BBox(80, 420, 140, 160));
        int id = tracker.update(Collections.singletonList(original), 1_000_000_000L)
                .get(0).getId();

        tracker.offsetActiveTracks(0, -180, 1080, 2400);
        Detection afterScroll = detection(new BBox(80, 240, 140, 160));
        List<TrackedObject> result = tracker.update(
                Collections.singletonList(afterScroll), 1_100_000_000L);

        assertEquals(1, result.size());
        assertEquals(id, result.get(0).getId());
        assertEquals(id, afterScroll.getTrackId());
    }

    @Test
    public void correctedTextGeometrySnapsWithoutVisualSmoothingLag() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder()
                .trackingSmoothing(0.1f).build());
        Detection estimate = textDetection(new BBox(60, 240, 500, 42));
        tracker.update(Collections.singletonList(estimate), 1_000_000_000L);
        int id = tracker.update(Collections.singletonList(
                textDetection(new BBox(60, 240, 500, 42))), 1_050_000_000L)
                .get(0).getId();
        Detection precise = textDetection(new BBox(76, 190, 470, 42));

        List<TrackedObject> result = tracker.update(
                Collections.singletonList(precise), 1_150_000_000L);

        assertEquals(id, result.get(0).getId());
        assertEquals(precise.getBox(), result.get(0).getBox());
    }

    @Test
    public void visualDetectionIsVisibleOnItsFirstQualifiedObservation() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder()
                .confidenceThreshold(0.30f)
                .build());
        Detection first = detection(0.40f, new BBox(30, 40, 80, 90));

        List<TrackedObject> visible = tracker.update(
                Collections.singletonList(first), 1_000_000_000L);

        assertEquals(1, visible.size());
        assertTrue(visible.get(0).isVisible());
    }

    @Test
    public void oneFrameTextDetectionNeverBecomesVisible() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder()
                .confidenceThreshold(0.30f)
                .build());

        assertTrue(tracker.update(Collections.singletonList(
                textDetection(new BBox(30, 40, 80, 90))), 1_000_000_000L).isEmpty());
        assertTrue(tracker.update(Collections.emptyList(), 1_050_000_000L).isEmpty());
        assertEquals(0, tracker.retainedTrackCount());
    }

    @Test
    public void textDetectionAppearsAfterSecondConsistentObservation() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        Detection first = textDetection(new BBox(30, 40, 80, 24));

        assertTrue(tracker.update(Collections.singletonList(first), 1_000_000_000L).isEmpty());
        Detection repeated = textDetection(new BBox(31, 40, 80, 24));
        List<TrackedObject> visible = tracker.update(
                Collections.singletonList(repeated), 1_050_000_000L);

        assertEquals(1, visible.size());
        assertEquals(first.getTrackId(), repeated.getTrackId());
    }

    @Test
    public void stabilizedAnchoredTextIsVisibleWithoutAThirdObservation() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        Detection stabilized = textDetection(new BBox(30, 40, 180, 24)).withObservation(
                Detection.ObservationSource.ACCESSIBILITY,
                Detection.GeometryQuality.EXACT,
                "feed:post-42:line-1");

        List<TrackedObject> visible = tracker.update(
                Collections.singletonList(stabilized), 1_000_000_000L);

        assertEquals(1, visible.size());
        assertTrue(visible.get(0).isVisible());
    }

    @Test
    public void velocityIsNormalizedByElapsedTime() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder()
                .trackingSmoothing(1f)
                .velocitySmoothing(1f)
                .build());
        tracker.update(Collections.singletonList(
                detection(new BBox(10, 10, 50, 50))), 1_000_000_000L);
        List<TrackedObject> moved = tracker.update(Collections.singletonList(
                detection(new BBox(30, 20, 50, 50))), 1_100_000_000L);

        assertEquals(0.2f, moved.get(0).getVelocityX(), 0.0001f);
        assertEquals(0.1f, moved.get(0).getVelocityY(), 0.0001f);
        assertEquals(new BBox(40, 25, 50, 50),
                moved.get(0).predict(1_150_000_000L, 50f));
        assertFalse(moved.get(0).isConfirmed());
    }

    @Test
    public void accessibilityOwnedMotionIgnoresSmallDetectorWobble() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder()
                .trackingSmoothing(1f)
                .motionPrediction(false)
                .velocitySmoothing(0f)
                .maxExtrapolationMs(0f)
                .build());
        BBox original = new BBox(100, 100, 200, 200);
        tracker.update(Collections.singletonList(detection(original)), 1_000_000_000L);

        List<TrackedObject> jittered = tracker.update(Collections.singletonList(
                detection(new BBox(104, 103, 204, 198))), 1_100_000_000L);

        assertEquals(original, jittered.get(0).getBox());
        assertEquals(0f, jittered.get(0).getVelocityX(), 0.0001f);
        assertEquals(0f, jittered.get(0).getVelocityY(), 0.0001f);
    }

    @Test
    public void accessibilityOwnedMotionStillFollowsMeaningfulSubjectMovement() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder()
                .trackingSmoothing(1f)
                .motionPrediction(false)
                .velocitySmoothing(0f)
                .maxExtrapolationMs(0f)
                .build());
        tracker.update(Collections.singletonList(
                detection(new BBox(100, 100, 200, 200))), 1_000_000_000L);
        BBox moved = new BBox(135, 100, 200, 200);

        List<TrackedObject> result = tracker.update(
                Collections.singletonList(detection(moved)), 1_100_000_000L);

        assertEquals(moved, result.get(0).getBox());
    }

    @Test public void delayedDetailCannotCreateAnIdentityOrMutateAnyLiveTrack() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        BBox original = new BBox(100, 100, 180, 180);
        Detection detail = qualityDetection(original);
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> tracker.update(List.of(detail), 1_000_000_000L));
        assertEquals(0, tracker.retainedTrackCount());
        Detection live = detection(original);
        TrackedObject first = tracker.update(List.of(live), 1_100_000_000L).get(0);
        Detection replacement = detection(new BBox(120, 110, 180, 180));
        detail.setTrackId(first.getId());
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> tracker.update(List.of(replacement, detail), 4_000_000_000L));
        assertEquals(-1, replacement.getTrackId());
        assertEquals(1, tracker.activeTracks().size());
        assertEquals(original, first.getBox());
        assertEquals(1, first.getFramesTracked());
        assertEquals(0, first.getFramesMissing());
        assertEquals(1_100_000_000L, first.getLastSeenNanos());
    }

    @Test
    public void duplicateSupportForConsumedHintDoesNotCreateSecondTrack() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        Detection original = new Detection("FACE_FEMALE", "face", 0.9f,
                new BBox(100, 100, 180, 180), false, true);
        int id = tracker.update(Collections.singletonList(original), 1_000_000_000L)
                .get(0).getId();
        Detection realtime = new Detection("FACE_FEMALE", "face", 0.9f,
                new BBox(104, 102, 180, 180), false, true);
        realtime.setTrackId(id);
        Detection support = new Detection("FACE_FEMALE", "face", 0.95f,
                new BBox(72, 78, 245, 235), false, true);
        support.setTrackId(id);

        List<TrackedObject> tracks = tracker.update(
                java.util.Arrays.asList(realtime, support), 1_100_000_000L);

        assertEquals(1, tracks.size());
        assertEquals(id, support.getTrackId());
    }

    @Test
    public void semanticAnchorRetainsIdentityAcrossALargeGeometryCorrection() {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder()
                .trackingSmoothing(1f)
                .build());
        Detection first = detection(new BBox(20, 700, 400, 50)).withObservation(
                Detection.ObservationSource.ACCESSIBILITY,
                Detection.GeometryQuality.EXACT,
                "feed:post-42:line-1");
        int id = tracker.update(Collections.singletonList(first), 1_000_000_000L)
                .get(0).getId();
        Detection afterScroll = detection(new BBox(20, 100, 400, 50)).withObservation(
                Detection.ObservationSource.ACCESSIBILITY,
                Detection.GeometryQuality.EXACT,
                "feed:post-42:line-1");

        List<TrackedObject> tracks = tracker.update(
                Collections.singletonList(afterScroll), 1_100_000_000L);

        assertEquals(1, tracks.size());
        assertEquals(id, tracks.get(0).getId());
        assertEquals(id, afterScroll.getTrackId());
    }

    private static Detection detection(BBox box) {
        return detection(0.9f, box);
    }

    private static Detection detection(float confidence, BBox box) {
        return new Detection("FEMALE_BREAST_EXPOSED", "breasts", confidence, box, true, true);
    }

    private static Detection textDetection(BBox box) {
        return new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut",
                0.9f, box, true, false);
    }

    private static Detection qualityDetection(BBox box) {
        return new Detection("FACE_FEMALE", "face", 0.95f,
                box, false, true, Detection.ObservationSource.QUALITY_VISUAL,
                Detection.GeometryQuality.MODEL, null);
    }
}
