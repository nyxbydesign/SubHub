package com.subhub.app.service;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public final class CaptureViewportTest {
    @Test public void windowCoordinatesRoundOutwardInTheTrackerBasis() {
        var crop = CaptureViewport.resolve(0, 136, 1344, 2992, 1344, 2856, 1344, 2992);
        BBox face = crop.map(new BBox(240, 720, 140, 180));
        BBox inspected = crop.inspected(new BBox(0, 0, 1344, 2856));
        assertEquals(130, inspected.getY());
        assertEquals(2856, inspected.getBottom());
        assertEquals(240, face.getX());
        assertEquals(140, face.getWidth());
        assertEquals(856, face.getY() * 2992.0 / 2856, 1.05);
        assertEquals(1036, face.getBottom() * 2992.0 / 2856, 1.05);
        assertEquals(2856, crop.map(new BBox(0, 0, 1344, 2856)).getBottom());
    }

    @Test public void onlyDisplaySizedPixelsCanAssumeTheDisplayOrigin() {
        BBox box = new BBox(6, 7, 25, 30);
        assertSame(box, CaptureViewport.resolve(0, 0, 200, 400, 200, 400, 200, 400).map(box));
        assertSame(box, CaptureViewport.resolve(0, 20, 200, 400, 200, 400, 200, 400).map(box));
        assertSame(box, CaptureViewport.resolve(0, 20, 200, 420, 200, 400, 200, 400).map(box));
        assertNull(CaptureViewport.resolve(0, 0, 0, 0, 200, 380, 200, 400));
        assertNull(CaptureViewport.resolve(0, 20, 200, 400, 200, 370, 200, 400));
        assertNull(CaptureViewport.resolve(-10, 20, 190, 400, 200, 380, 200, 400));
        assertNull(CaptureViewport.resolve(0, 30, 200, 410, 200, 380, 200, 400));
    }

    @Test public void sameWindowMotionRequiresTwoObservedPlacements() {
        var before = new ForegroundWindowResolver.Candidate("test", 7, true, true, 0, 20, 120, 320, 520);
        var crop = new CaptureViewport.Basis(300, 400,
                CaptureViewport.resolve(20, 120, 320, 520, 300, 400, 400, 600), before);
        assertFalse(CaptureViewport.Basis.EMPTY.moved(before));
        assertFalse(crop.moved(null));
        assertFalse(crop.moved(new ForegroundWindowResolver.Candidate("test", 7, true, true, 0)));
        assertFalse(crop.moved(new ForegroundWindowResolver.Candidate("test", 7, false, false, 8, 20, 120, 320, 520)));
        assertTrue(crop.moved(new ForegroundWindowResolver.Candidate("test", 7, true, true, 0, 30, 120, 330, 520)));
        assertTrue(crop.moved(new ForegroundWindowResolver.Candidate("test", 7, true, true, 0, 20, 130, 320, 530)));
        assertTrue(crop.moved(new ForegroundWindowResolver.Candidate("test", 7, true, true, 0, 20, 120, 320, 530)));
        assertFalse(crop.moved(new ForegroundWindowResolver.Candidate("test", 9, true, true, 0, 20, 120, 320, 530)));
    }

    @Test public void delayedCropRequiresItsOriginalOwnerAndCurrentPlacement() {
        var owner = new ForegroundWindowResolver.Candidate("test", 7, true, true, 0,
                20, 120, 320, 520);
        assertNull(CaptureViewport.window(owner, 7, "test", 300, 400, 400, 600, () -> false));
        assertNull(CaptureViewport.window(owner, 9, "test", 300, 400, 400, 600, () -> true));
        assertNull(CaptureViewport.window(owner, 7, "other", 300, 400, 400, 600, () -> true));
        assertNull(CaptureViewport.window(owner, 7, "test", 300, 402, 400, 600, () -> true));
        assertEquals(new CaptureViewport(20, 120, 300, 400, 400, 600),
                CaptureViewport.window(owner, 7, "test", 300, 400, 400, 600, () -> true));
        assertSame(CaptureViewport.FULL, CaptureViewport.window(owner, 7, "test", 400, 600, 400, 600,
                () -> { throw new AssertionError("Unexpected extra window query"); }));
    }

    @Test public void offsetSourcePreservesObservationOwnershipAndLeavesOriginalUntouched() {
        var crop = CaptureViewport.resolve(100, 50, 300, 450, 200, 400, 400, 500);
        for (var source : List.of(Detection.ObservationSource.VISUAL,
                Detection.ObservationSource.QUALITY_VISUAL, Detection.ObservationSource.OCR)) {
            var input = new Detection("example", "category", .8f, new BBox(20, 25, 40, 50), true,
                    false, source, Detection.GeometryQuality.EXACT, "anchor");
            input.setTrackId(24);
            var result = crop.map(List.of(input)).get(0);
            assertEquals(60, result.getBox().getX());
            assertEquals(60, result.getBox().getY());
            assertEquals(20, result.getBox().getWidth());
            assertEquals(40, result.getBox().getHeight());
            assertEquals(20, input.getBox().getX());
            assertEquals(source, result.getSource());
            assertEquals(input.getAnchorKey(), result.getAnchorKey());
            assertEquals(input.getTrackId(), result.getTrackId());
            assertSame(input.getRenderSourceReference(), result.getRenderSourceReference());
        }
    }
}
