package com.subhub.app.overlay;

import static org.junit.Assert.assertEquals;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.ObjectTracker;
import com.subhub.app.detection.RenderSourceReference;

import org.junit.Test;

public final class RenderTrackSnapshotTest {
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
