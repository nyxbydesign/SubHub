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
