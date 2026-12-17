package com.subhub.app.service;

import org.junit.Test;

import static org.junit.Assert.*;

public final class CaptureCameraTest {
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
