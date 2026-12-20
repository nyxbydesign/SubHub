package com.subhub.app.service;

import org.junit.Test;

import static org.junit.Assert.*;

public final class CaptureCameraTest {
    @Test public void rejectionAndResetCannotUndoAnotherFrameOrAnEvent() {
        CaptureCamera camera = new CaptureCamera();
        var first = camera.moveFrame(10, -180, 0, 100, 110);
        var second = camera.moveFrame(-3, 80, first.generation(), 120, 130);
        camera.move(0, -42, null, 140, 145);
        assertFalse(camera.finishFrame(first.generation(), false));
        assertEquals(3, camera.pose().x());
        assertEquals(-38, camera.pose().y());
        assertTrue(camera.finishFrame(second.generation(), true));
        camera.retirePendingFrames();
        assertEquals(-38, camera.pose().y());
        var pending = camera.moveFrame(0, 20, camera.pose().generation(), 150, 155);
        var reset = camera.reset();
        assertFalse(camera.finishFrame(pending.generation(), false));
        assertEquals(reset, camera.pose());
    }

    @Test public void oppositeUndeliveredShiftsStillFenceIntermediateRequests() {
        CaptureCamera camera = new CaptureCamera();
        var first = camera.moveFrame(0, -180, 0, 100, 110);
        var between = new CaptureCamera.Request(1, 2, 3, 115, first);
        camera.moveFrame(0, 180, first.generation(), 120, 130);
        camera.retirePendingFrames();
        assertEquals(0, camera.pose().y());
        assertNull(camera.resolve(between, CaptureTimeReference.accessibility(true, 115, 118, 120)));
        assertFalse(camera.finishFrame(first.generation(), true));
    }

    @Test public void publicationIncludesOnlyNewlyResolvedMotionWithinTheReceipt() {
        CaptureCamera camera = new CaptureCamera();
        var time = CaptureTimeReference.accessibility(true, 100, 145, 150);
        var tracked = camera.move(0, -180, null, 90, 155);
        camera.move(0, -250, null, 125, 173);
        camera.move(0, 330, null, 160, 181);
        var corrected = camera.backfillOrigin(time, tracked.x(), tracked.y(), tracked.generation());
        assertEquals(new CaptureCamera.Pose(0, 430, 2), corrected);
        assertEquals(new CaptureCamera.Pose(0, 100, 3), camera.pose());
        assertEquals(corrected, camera.backfillOrigin(time, 0, corrected.y(), corrected.generation()));
        camera.reset();
        assertNull(camera.backfillOrigin(time, tracked.x(), tracked.y(), tracked.generation()));
    }

    @Test public void refreshReplaysLateEventsOnlyWithinTheOriginalCamera() {
        CaptureCamera camera = new CaptureCamera();
        var request = new CaptureCamera.Request(4, 7, 12, 100, camera.pose());
        var time = CaptureTimeReference.accessibility(true, 100, 145, 150);
        assertEquals(0, camera.resolve(request, time).scrollY);
        camera.move(15, -700, null, 130, 170);
        camera.move(-15, 700, null, 155, 190);
        var refreshed = camera.resolve(request, time);
        assertEquals(700, refreshed.scrollY);
        assertEquals(-15, refreshed.scrollX);
        assertFalse(refreshed.pixelTimeKnown);
        assertEquals(0, camera.pose().y());
        assertNull(camera.move(0, 10, 0L, 130, 210));
        assertTrue(request.matches(4, 7, 12));
        assertFalse(request.matches(4, 8, 12));
        assertFalse(request.matches(4, 7, 13));
        assertFalse(request.matches(5, 7, 12));
        var origin = camera.reset();
        assertNull(camera.resolve(request, time));
        assertNull(camera.move(0, 10, 2L, 140, 230));
        assertEquals(origin, camera.pose());
    }

    @Test public void fusionPairsLateSourceCorrectionWithOnlySubsequentLiveMovement() {
        var camera = new CaptureCamera();
        var request = new CaptureCamera.Request(4, 7, 12, 355292, camera.pose());
        var time = CaptureTimeReference.accessibility(true, 355292, 355354, 355368);
        var ready = camera.resolve(request, time);
        camera.move(0, 845, null, 355277, 355622);
        var pair = camera.align(request, time, true);
        assertEquals(845, ready.scrollY - pair.destination().y());
        assertEquals(-845, pair.source().scrollY);
        assertEquals(pair.destination().y(), pair.source().scrollY);
        assertTrue(pair.source().phaseUncertain);
        assertFalse(pair.source().pixelTimeKnown);

        // A reversal sourced after the screenshot applies to its visuals exactly once.
        camera.move(0, -200, null, 355595, 355763);
        var reversed = camera.align(request, time, false);
        assertEquals(-845, pair.destination().y());
        assertEquals(-645, reversed.destination().y());
        var visual = new com.subhub.app.detection.Detection("FACE_FEMALE", "face", .95f,
                new com.subhub.app.detection.BBox(10, 300, 30, 40), true, false);
        var line = new com.subhub.app.detection.Detection("TEXT", "text_smut", .95f,
                new com.subhub.app.detection.BBox(10, 400, 200, 30), true, false);
        var text = new InferenceScrollReprojector.TextSources(
                new InferenceScrollReprojector.TextSource(java.util.List.of(line), 500, 1000, 0, -645), null);
        var result = InferenceScrollReprojector.fuseAtViewport(java.util.List.of(visual), text,
                500, 1000, 500, 1000, 0, reversed.source().scrollY, 0, reversed.destination().y());
        assertEquals(2, result.size());
        assertEquals(100, result.get(0).getBox().getY());
        assertEquals(line.getBox(), result.get(1).getBox());
        camera.reset();
        assertNull(camera.align(request, time, false));
    }

    @Test public void delayedCaptureNeedsEveryStepSinceItsOwnBaseline() {
        CaptureCamera camera = new CaptureCamera();
        var original = new CaptureCamera.Request(4, 7, 12, 100, camera.pose());
        var time = CaptureTimeReference.accessibility(true, 100, 4100, 4120);
        for (int i = 1; i <= 8; i++) camera.move(0, -100, null, 100 + i * 20, 100 + i * 20);
        var later = new CaptureCamera.Request(4, 7, 12, 260, camera.pose());
        var laterTime = CaptureTimeReference.accessibility(true, 260, 4100, 4120);
        for (int i = 9; i <= 200; i++) {
            long at = 100 + i * 20;
            camera.move(0, i <= 100 ? -100 : 100, null, at, at);
            if (i == 192) assertEquals(800, camera.resolve(original, time).scrollY);
            if (i == 193) assertNull(camera.resolve(original, time));
        }
        assertEquals(0, camera.pose().y());
        assertNull(camera.resolve(original, time));
        assertNull(camera.backfillOrigin(time, 0, 0, 0));
        assertEquals(0, camera.resolve(later, laterTime).scrollY);
        assertEquals(0, camera.backfillOrigin(laterTime, 0, 800, 8).y());
        var midpoint = CaptureTimeReference.verifiedPixelTime(260, 2100, 4120);
        assertEquals(10000, camera.resolve(later, midpoint).scrollY);
        assertEquals(0, camera.pose().y());
    }

    @Test public void longPartialWindowScrollAndReversalHaveNoRoundingDrift() {
        long x = 0, y = 0;
        int sumX = 0, sumY = 0;
        for (int i = 0; i < 1024; i++) {
            int direction = i < 512 ? 1 : -1;
            long nextX = x + direction * 11, nextY = y + direction * 113;
            var step = InferenceScrollReprojector.frameMotion(
                    x, y, nextX, nextY, 540, 1937, 1080, 2400);
            sumX += step.dx;
            sumY += step.dy;
            x = nextX;
            y = nextY;
            assertEquals(-Math.round(x * .5), sumX);
            assertEquals(-Math.round(y * 1937.0 / 2400), sumY);
        }
        assertEquals(0, sumX);
        assertEquals(0, sumY);
    }
}
