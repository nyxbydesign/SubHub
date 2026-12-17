package com.subhub.app.service;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class LateQualityPresentationGateTest {
    @Test public void equalDimensionsDoNotProveTheWindowStayedInPlace() {
        var original = new CaptureViewport(0, 0, 800, 1800, 1080, 2400);
        for (boolean currentOnly : new boolean[]{true, false}) {
            var source = placed(10, original, currentOnly);
            var same = placed(11, new CaptureViewport(0, 0, 800, 1800, 1080, 2400), currentOnly);
            assertEquals(LateQualityPresentationGate.Decision.MATCH,
                    LateQualityPresentationGate.decide(source, same, true, 100, 200, 500));
            for (var moved : java.util.List.of(new CaptureViewport(0, 400, 800, 1800, 1080, 2400),
                    new CaptureViewport(200, 0, 800, 1800, 1080, 2400))) {
                var consumer = placed(11, moved, currentOnly);
                assertEquals(LateQualityPresentationGate.Decision.STALE,
                        LateQualityPresentationGate.decide(source, consumer, true, 100, 200, 500));
                org.junit.Assert.assertFalse(ImmediateQualityPresentationGate.allows(
                        source, source, consumer, true, 100, 200, 500));
                org.junit.Assert.assertFalse(ImmediateQualityPresentationGate.allows(
                        source, placed(10, moved, currentOnly), same, true, 100, 200, 500));
            }
        }
    }

    private static LateQualityPresentationGate.Stamp placed(long sequence, CaptureViewport viewport,
            boolean currentOnly) {
        return new LateQualityPresentationGate.Stamp(sequence, 1, 2, currentOnly ? "" : "feed", 0,
                3, 0, 0, 800, 1800, 1080, 2400, 7, currentOnly, viewport);
    }

    @Test public void nextFastTickConsumesMatchingQuality() {
        assertEquals(LateQualityPresentationGate.Decision.MATCH,
                LateQualityPresentationGate.decide(stamp(10, 3, 500), stamp(11, 3, 500)));
    }

    @Test public void qualityMayWaitAnyNumberOfFastTicks() {
        assertEquals(LateQualityPresentationGate.Decision.MATCH,
                LateQualityPresentationGate.decide(stamp(10, 3, 500), stamp(12, 3, 500)));
        assertEquals(LateQualityPresentationGate.Decision.MATCH,
                LateQualityPresentationGate.decide(stamp(10, 3, 500), stamp(10_000, 3, 500)));
    }

    @Test public void sourceFastTickNeverConsumesItsOwnLateSnapshot() {
        assertEquals(LateQualityPresentationGate.Decision.WAIT_FOR_NEXT_FAST,
                LateQualityPresentationGate.decide(stamp(10, 3, 500), stamp(10, 3, 500)));
    }

    @Test public void cameraMotionIsReprojectableButSurfaceChangeIsStale() {
        assertEquals(LateQualityPresentationGate.Decision.MATCH,
                LateQualityPresentationGate.decide(stamp(10, 3, 500), stamp(11, 4, 500)));
        assertEquals(LateQualityPresentationGate.Decision.MATCH,
                LateQualityPresentationGate.decide(stamp(10, 3, 500), stamp(11, 3, 501)));
        LateQualityPresentationGate.Stamp otherSurface = new LateQualityPresentationGate.Stamp(
                11, 1, 2, "other", 4, 3,
                0, 501, 320, 714, 1_344, 2_992, -1, false, CaptureViewport.FULL);
        assertEquals(LateQualityPresentationGate.Decision.STALE,
                LateQualityPresentationGate.decide(stamp(10, 3, 500), otherSurface));
    }

    private static LateQualityPresentationGate.Stamp stamp(
            long sequence, long generation, long cameraY) {
        return new LateQualityPresentationGate.Stamp(
                sequence, 1, 2, "surface", 4, generation,
                0, cameraY, 320, 714, 1_344, 2_992, -1, false, CaptureViewport.FULL);
    }
}
