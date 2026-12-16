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

    @Test public void translatedQualityTakesCommonRawTargetBasis() throws Exception {
        RenderSourceReference old = RenderSourceReference.known(ORIGIN, 10, 0, 10);
        RenderSourceReference fresh = RenderSourceReference.known(ORIGIN, 20, 0, 30);
        List<Detection> quality = List.of(detection(100, 100, 80, 80).withRenderSourceReference(old),
                detection(300, 100, 80, 80).withRenderSourceReference(old));
        List<TrackedObject> live = List.of(track(1, detection(100, 120, 80, 80)
                .withRenderSourceReference(fresh)), track(2, detection(300, 120, 80, 80)
                .withRenderSourceReference(fresh)));
        QualityPresentationAligner.Result result = QualityPresentationAligner.align(quality, live, 1000, 2000);
        assertEquals(20, result.dy());
        for (Detection value : result.detections()) assertSame(fresh, value.getRenderSourceReference());
        assertSame(fresh, QualityPresentationAligner.addSafetyCoverage(result.detections(), 1000, 2000)
                .get(0).getRenderSourceReference());
    }

    @Test public void mixedTargetBasesDoNotRelabelQuality() throws Exception {
        RenderSourceReference old = RenderSourceReference.known(ORIGIN, 10, 0, 10);
        RenderSourceReference fresh = RenderSourceReference.known(ORIGIN, 20, 0, 30);
        List<Detection> quality = List.of(detection(100, 100, 80, 80).withRenderSourceReference(old),
                detection(300, 100, 80, 80).withRenderSourceReference(old));
        QualityPresentationAligner.Result result = QualityPresentationAligner.align(quality,
                List.of(track(1, detection(100, 120, 80, 80).withRenderSourceReference(fresh)),
                        track(2, detection(300, 120, 80, 80))), 1000, 2000);
        assertEquals(0, result.matched());
        assertEquals(0, result.dy());
        assertSame(old, result.detections().get(0).getRenderSourceReference());
    }

    @Test public void opposingLandmarksCannotShiftAnUnmatchedMaskOrRelabelItsSource() throws Exception {
        RenderSourceReference old = RenderSourceReference.known(ORIGIN, 10, 0, 0);
        RenderSourceReference fresh = RenderSourceReference.known(ORIGIN, 20, 0, 3);
        List<Detection> quality = List.of(detection(100, 100, 80, 80).withRenderSourceReference(old),
                detection(300, 100, 80, 80).withRenderSourceReference(old),
                detection(500, 100, 80, 80).withRenderSourceReference(old));
        List<TrackedObject> live = List.of(
                track(1, detection(100, 94, 80, 80).withRenderSourceReference(fresh)),
                track(2, detection(300, 112, 80, 80).withRenderSourceReference(fresh)));
        var result = QualityPresentationAligner.align(quality, live, 1000, 2000);
        assertEquals(2, result.matched());
        assertEquals(9, result.medianResidualPx());
        assertEquals(0, result.dy());
        assertEquals(3, result.detections().size());
        for (int i = 0; i < quality.size(); i++) assertSame(quality.get(i), result.detections().get(i));
    }

    @Test public void unrelatedOrUnmeasuredBasisCannotBorrowTheLiveOrigin() throws Exception {
        var fresh = RenderSourceReference.known(ORIGIN, 30, 0, 10);
        var other = RenderSourceReference.known(
                new RenderSourceReference.Origin(1, 2, 4, 1000, 2000, 4), 20, 0, 10);
        var live = List.of(track(1, detection(100, 110, 80, 80).withRenderSourceReference(fresh)),
                track(2, detection(300, 110, 80, 80).withRenderSourceReference(fresh)));
        for (var foreign : List.of(other, RenderSourceReference.UNKNOWN)) {
            for (var matched : List.of(fresh, foreign)) {
                var quality = List.of(detection(100, 100, 80, 80).withRenderSourceReference(matched),
                        detection(300, 100, 80, 80).withRenderSourceReference(matched),
                        detection(500, 100, 80, 80).withRenderSourceReference(foreign));
                var result = QualityPresentationAligner.align(quality, live, 1000, 2000);
                assertEquals(0, result.dy());
                assertSame(foreign, result.detections().get(2).getRenderSourceReference());
                assertSame(quality.get(2), result.detections().get(2));
            }
        }
    }

    @Test public void coherentTranslationSurvivesSmallDisagreementInBothDirections() throws Exception {
        for (int sign : new int[]{-1, 1}) {
            var result = QualityPresentationAligner.align(
                    List.of(detection(100, 100, 80, 80), detection(300, 100, 80, 80)),
                    List.of(track(1, 100, 100 + sign * 18, 80, 80),
                            track(2, 300, 100 + sign * 22, 80, 80)), 1000, 2000);
            assertEquals(20 * sign, result.dy());
            assertEquals(2, result.medianResidualPx());
        }
    }

    @Test public void zeroShiftRetainsOffscreenGeometry() throws Exception {
        QualityPresentationAligner.Result result = QualityPresentationAligner.align(
                List.of(detection(100, 100, 80, 80), detection(300, 100, 80, 80),
                        detection(-300, 100, 80, 80)),
                List.of(track(1, 100, 100, 80, 80), track(2, 300, 100, 80, 80)), 1000, 2000);
        assertEquals(-300, result.detections().get(2).getBox().getX());
    }

    private static TrackedObject track(int id, Detection detection) throws Exception {
        Constructor<TrackedObject> constructor = TrackedObject.class.getDeclaredConstructor(
                int.class, Detection.class, long.class);
        constructor.setAccessible(true);
        return constructor.newInstance(id, detection, 0L);
    }

    @Test public void twoLandmarksTranslateTheWholeQualityPlane() throws Exception {
        List<Detection> quality = List.of(
                detection(100, 100, 80, 80),
                detection(300, 100, 80, 80),
                detection(500, 100, 60, 60));
        List<TrackedObject> live = List.of(
                track(1, 112, 92, 80, 80),
                track(2, 312, 92, 80, 80));

        QualityPresentationAligner.Result result = QualityPresentationAligner.align(
                quality, live, 1_000, 2_000);

        assertEquals(2, result.matched());
        assertEquals(12, result.dx());
        assertEquals(-8, result.dy());
        assertEquals(new BBox(512, 92, 60, 60),
                result.detections().get(2).getBox());
    }

    @Test public void oneAmbiguousLandmarkCannotMoveThePlane() throws Exception {
        QualityPresentationAligner.Result result = QualityPresentationAligner.align(
                List.of(detection(100, 100, 80, 80)),
                List.of(track(1, 130, 100, 80, 80)), 1_000, 2_000);

        assertEquals(1, result.matched());
        assertEquals(0, result.dx());
        assertEquals(new BBox(100, 100, 80, 80),
                result.detections().get(0).getBox());
    }

    @Test public void safetyCoverageIsSmallAndClamped() {
        List<Detection> expanded = QualityPresentationAligner.addSafetyCoverage(
                List.of(detection(1, 2, 100, 50)), 1_000, 2_000);

        assertEquals(new BBox(0, 0, 105, 55), expanded.get(0).getBox());
    }

    @Test public void translatedOffscreenQualityDoesNotSnapOntoScreenEdge() throws Exception {
        QualityPresentationAligner.Result result = QualityPresentationAligner.align(
                List.of(detection(100, 100, 80, 80), detection(300, 100, 80, 80),
                        detection(-300, 100, 80, 80)),
                List.of(track(1, 112, 100, 80, 80), track(2, 312, 100, 80, 80)), 1000, 2000);
        assertEquals(-288, result.detections().get(2).getBox().getX());
        assertEquals(2, QualityPresentationAligner.addSafetyCoverage(
                result.detections(), 1000, 2000).size());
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

                Detection rawOnly = detection(100, raw, 100, 100).withRenderSourceReference(basis);
                Detection smoothedOnly = detection(100, smoothed, 100, 100)
                        .withRenderSourceReference(basis);
                Detection shared = detection(110, 145, 40, 10).withRenderSourceReference(basis);
                List<Detection> retained = QualityPresentationAligner.uncovered(
                        List.of(rawOnly, smoothedOnly, shared), live);
                assertEquals(1, retained.size());
                assertSame(basis.isKnown() ? smoothedOnly : rawOnly, retained.get(0));
            }
        }
    }

    private static Detection fast(int y, RenderSourceReference basis) {
        return new Detection("FACE_FEMALE", "face", .9f,
                new BBox(100, y, 100, 100), true, true).withRenderSourceReference(basis);
    }

    @Test public void partialOverlapCannotDiscardAdditionalQualityCoverage() throws Exception {
        Detection extra = detection(100, 100, 150, 150);
        List<Detection> result = QualityPresentationAligner.uncovered(List.of(extra),
                List.of(track(1, 100, 100, 80, 80)));
        assertEquals(1, result.size());
        assertSame(extra, result.get(0));
    }

    @Test public void fullyCoveredSameBasisQualityDoesNotDuplicateLiveRegion() throws Exception {
        assertEquals(0, QualityPresentationAligner.uncovered(
                List.of(detection(110, 110, 50, 50)),
                List.of(track(1, 100, 100, 80, 80))).size());
    }

    @Test public void unrelatedRenderBasisCannotClaimQualityIsCovered() throws Exception {
        Detection extra = detection(100, 100, 80, 80).withRenderSourceReference(
                RenderSourceReference.known(ORIGIN, 10, 0, 10));
        assertEquals(1, QualityPresentationAligner.uncovered(List.of(extra),
                List.of(track(1, 100, 100, 80, 80))).size());
    }

    private static Detection detection(int x, int y, int width, int height) {
        return new Detection("FACE_FEMALE", "face", .9f,
                new BBox(x, y, width, height), true, true,
                Detection.ObservationSource.QUALITY_VISUAL,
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
