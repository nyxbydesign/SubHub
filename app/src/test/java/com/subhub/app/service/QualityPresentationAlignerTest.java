package com.subhub.app.service;

import static org.junit.Assert.assertEquals;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.ObjectTracker;
import com.subhub.app.detection.TrackedObject;
import com.subhub.app.detection.RenderSourceReference;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import java.lang.reflect.Constructor;
import java.util.List;

public final class QualityPresentationAlignerTest {
    private static final RenderSourceReference.Origin ORIGIN =
            new RenderSourceReference.Origin(1, 2, 3, 1000, 2000, 4);

    private static final RenderSourceReference UNKNOWN = RenderSourceReference.UNKNOWN;

    private static QualityBackfillCoordinator.BackfillRegion region(int x, int y, int w, int h) {
        return new QualityBackfillCoordinator.BackfillRegion(
                "FACE_FEMALE", "face", .9f, new BBox(x, y, w, h), true, true, "source");
    }

    private static List<Detection> project(List<QualityBackfillCoordinator.BackfillRegion> regions,
            RenderSourceReference reference, List<TrackedObject> live) {
        return QualityPresentationAligner.additional(regions, reference, 0, 0, 1000, 2000, 1000, 2000, live);
    }

    @Test public void cropDifferencesCannotTranslateAnUnmatchedMask() throws Exception {
        var quality = List.of(region(100, 100, 80, 80), region(300, 100, 80, 80),
                region(500, 100, 80, 80), region(700, 100, 80, 80));
        var live = List.of(track(1, 99, 101, 80, 80), track(2, 299, 105, 80, 80),
                track(3, 499, 109, 80, 80));
        var result = project(quality, UNKNOWN, live);
        assertEquals(4, result.size());
        assertEquals(new BBox(697, 97, 86, 86), result.get(3).getBox());
        assertEquals(quality.get(3).worldBox().getCenterY(), result.get(3).getBox().getCenterY());
    }

    @Test public void matchingModelOffsetsCannotMoveOtherObjectsOrFixedChrome() throws Exception {
        var quality = List.of(region(100, 100, 80, 80), region(300, 100, 80, 80),
                region(500, 100, 60, 60));
        for (int sign : new int[]{-1, 1}) {
            var result = project(quality, UNKNOWN, List.of(
                    track(1, 112, 100 + 18 * sign, 80, 80),
                    track(2, 312, 100 + 22 * sign, 80, 80)));
            assertEquals(3, result.size());
            assertEquals(new BBox(497, 97, 66, 66), result.get(2).getBox());
        }
    }

    @Test public void measuredSourceKeepsItsOwnBasisAcrossMixedTargets() throws Exception {
        var old = RenderSourceReference.known(ORIGIN, 10, 0, 10);
        var fresh = RenderSourceReference.known(ORIGIN, 20, 0, 30);
        var foreign = RenderSourceReference.known(
                new RenderSourceReference.Origin(1, 2, 4, 1000, 2000, 4), 20, 0, 10);
        var quality = List.of(region(100, 100, 80, 80), region(300, 100, 80, 80));
        for (var other : List.of(fresh, UNKNOWN, foreign)) {
            var result = project(quality, old, List.of(
                    track(1, detection(100, 120, 80, 80).withRenderSourceReference(fresh)),
                    track(2, detection(300, 120, 80, 80).withRenderSourceReference(other))));
            assertEquals(2, result.size());
            for (Detection addition : result) {
                assertSame(old, addition.getRenderSourceReference());
                assertEquals(20, addition.getRenderSourceReference().correctionY(fresh), 0);
                assertEquals(97, addition.getBox().getY());
                assertEquals("source", addition.getAnchorKey());
                assertEquals(Detection.ObservationSource.QUALITY_VISUAL, addition.getSource());
            }
        }
    }

    @Test public void cameraReprojectsEveryMemberExactlyOnceAcrossReversals() {
        var world = List.of(region(200, 300, 160, 160), region(600, 300, 160, 160));
        for (int dy : new int[]{0, 40, -40, 0}) {
            var additions = QualityPresentationAligner.additional(
                    world, UNKNOWN, 24, 100 + dy, 500, 1000, 1000, 2000, List.of());
            assertEquals(2, additions.size());
            assertEquals(new BBox(85, 97 - dy / 2, 86, 86), additions.get(0).getBox());
            assertEquals(new BBox(285, 97 - dy / 2, 86, 86), additions.get(1).getBox());
        }
    }

    @Test public void translatedOffscreenQualityCannotSnapOntoEitherScreenEdge() {
        var world = List.of(region(30, 80, 50, 20), region(30, 2100, 50, 20),
                region(-50, 300, 50, 20), region(1000, 300, 50, 20));
        assertEquals(0, QualityPresentationAligner.additional(world, UNKNOWN,
                0, 100, 1000, 2000, 1000, 2000, List.of()).size());
    }

    @Test public void safetyCoverageIsSmallAndClamped() {
        var result = project(List.of(region(1, 2, 100, 50)), UNKNOWN, List.of());
        assertEquals(new BBox(0, 0, 105, 55), result.get(0).getBox());
    }

    private static TrackedObject track(int id, Detection detection) throws Exception {
        Constructor<TrackedObject> constructor = TrackedObject.class.getDeclaredConstructor(
                int.class, Detection.class, long.class);
        constructor.setAccessible(true);
        return constructor.newInstance(id, detection, 0L);
    }

    @Test public void worldCoverageUsesTheBoxSelectedForPresentation() {
        for (RenderSourceReference basis : List.of(RenderSourceReference.UNKNOWN,
                RenderSourceReference.known(ORIGIN, 50, 0, 0))) {
            for (int direction : new int[]{-1, 1}) {
                ObjectTracker tracker = new ObjectTracker(
                        DetectorConfig.builder().trackingSmoothing(.5f).build());
                tracker.update(List.of(fast(100, basis)), 1_000_000_000L);
                int raw = 100 + direction * 40;
                int smoothed = 100 + direction * 20;
                List<TrackedObject> live = tracker.update(
                        List.of(fast(raw, basis)), 1_050_000_000L);
                assertEquals(1, live.size());
                assertEquals(raw, live.get(0).getRawBox().getY());
                assertEquals(smoothed, live.get(0).getBox().getY());

                var retained = project(List.of(region(100, raw, 100, 100),
                        region(100, smoothed, 100, 100), region(110, 145, 40, 10)), basis, live);
                assertEquals(1, retained.size());
                assertEquals((basis.isKnown() ? smoothed : raw) - 4, retained.get(0).getBox().getY());
                assertSame(basis, retained.get(0).getRenderSourceReference());
            }
        }
    }

    private static Detection fast(int y, RenderSourceReference basis) {
        return new Detection("FACE_FEMALE", "face", .9f,
                new BBox(100, y, 100, 100), true, true).withRenderSourceReference(basis);
    }

    @Test public void detailOverTextDoesNotAgeLiveTracksOrCreateASecondIdentity() {
        var tracker = new ObjectTracker(DetectorConfig.builder().build());
        Detection text = new Detection("TEXT", "text_smut", 1f, new BBox(400, 100, 100, 100),
                true, false, Detection.ObservationSource.ACCESSIBILITY, Detection.GeometryQuality.EXACT, "line");
        var first = fast(100, UNKNOWN);
        var live = tracker.update(List.of(first, text), 1_000_000_000L);
        assertEquals(2, live.size());
        var details = List.of(region(105, 105, 80, 80), region(410, 110, 60, 60));
        for (int pass = 0; pass < 3; pass++) {
            var additions = project(details, UNKNOWN, live);
            assertEquals(1, additions.size());
            assertEquals(new BBox(407, 107, 66, 66), additions.get(0).getBox());
            assertEquals(-1, additions.get(0).getTrackId());
            assertEquals(2, tracker.activeTracks().size());
            for (var track : live) {
                assertEquals(1, track.getFramesTracked());
                assertEquals(0, track.getFramesMissing());
                assertEquals(1_000_000_000L, track.getLastSeenNanos());
            }
            assertEquals(first.getBox(), live.get(0).getBox());
        }
        // Only a new live observation creates an identity. Its coverage replaces the addition.
        var face = new Detection("FACE_FEMALE", "face", .9f, text.getBox(), true, true);
        var refreshed = tracker.update(List.of(fast(100, UNKNOWN), text, face), 1_200_000_000L);
        assertEquals(3, refreshed.size());
        org.junit.Assert.assertNotEquals(text.getTrackId(), face.getTrackId());
        assertEquals(0, project(details, UNKNOWN, refreshed).size());
    }

    @Test public void partialOverlapCannotDiscardAdditionalQualityCoverage() throws Exception {
        var result = project(List.of(region(100, 100, 150, 150)), UNKNOWN,
                List.of(track(1, 100, 100, 80, 80)));
        assertEquals(1, result.size());
        assertEquals(new BBox(94, 94, 162, 162), result.get(0).getBox());
    }

    @Test public void fullyCoveredSameBasisQualityDoesNotDuplicateLiveRegion() throws Exception {
        assertEquals(0, project(List.of(region(110, 110, 50, 50)), UNKNOWN,
                List.of(track(1, 100, 100, 80, 80))).size());
    }

    @Test public void onlyExactCachedCoverageOnTheSameBasisCanReplaceTemporaryPadding() {
        var basis = RenderSourceReference.known(ORIGIN, 100, 0, 0);
        var other = RenderSourceReference.known(ORIGIN, 101, 0, 15);
        var cached = new Detection("FACE_FEMALE", "face", .9f, new BBox(100, 50, 80, 80),
                true, true, Detection.ObservationSource.EXACT_GEOMETRY,
                Detection.GeometryQuality.EXACT, "source").withRenderSourceReference(basis);
        var exact = List.of(region(100, 100, 80, 80));
        assertEquals(0, QualityPresentationAligner.additional(exact, basis, 0, 50,
                1000, 2000, 1000, 2000, List.of(), List.of(cached)).size());
        assertEquals(1, QualityPresentationAligner.additional(exact, other, 0, 50,
                1000, 2000, 1000, 2000, List.of(), List.of(cached)).size());
        assertEquals(1, QualityPresentationAligner.additional(exact, basis, 0, 49,
                1000, 2000, 1000, 2000, List.of(), List.of(cached)).size());
        assertEquals(1, QualityPresentationAligner.additional(exact, basis, 0, 50,
                1000, 2000, 1000, 2000, List.of(), List.of(fast(50, basis))).size());
    }

    @Test public void unrelatedRenderBasisCannotClaimQualityIsCovered() throws Exception {
        var old = RenderSourceReference.known(ORIGIN, 10, 0, 10);
        assertEquals(1, project(List.of(region(100, 100, 80, 80)), old,
                List.of(track(1, 100, 100, 80, 80))).size());
    }

    private static Detection detection(int x, int y, int width, int height) {
        return new Detection("FACE_FEMALE", "face", .9f,
                new BBox(x, y, width, height), true, true,
                Detection.ObservationSource.VISUAL,
                Detection.GeometryQuality.MODEL, null);
    }

    private static TrackedObject track(
            int id, int x, int y, int width, int height) throws Exception {
        Constructor<TrackedObject> constructor = TrackedObject.class.getDeclaredConstructor(
                int.class, Detection.class, long.class);
        constructor.setAccessible(true);
        return constructor.newInstance(id, detection(x, y, width, height), 0L);
    }
}
