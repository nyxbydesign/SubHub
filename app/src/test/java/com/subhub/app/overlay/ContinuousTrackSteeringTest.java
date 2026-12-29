package com.subhub.app.overlay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.subhub.app.detection.BBox;

import org.junit.Test;

import java.util.Collections;

public final class ContinuousTrackSteeringTest {
    @Test public void lineEditsCoverNewGlyphsImmediatelyFromEitherEdge() {
        var steering = new ContinuousTrackSteering();
        long t = 10;
        for (BBox line : new BBox[]{box(10), new BBox(10, 200, 320, 100),
                new BBox(230, 200, 100, 100), new BBox(10, 200, 320, 100), box(10)}) {
            steering.updateTextTarget(7, line, 1000, 1000, t);
            assertEquals(line, steering.position(7, 1000, 1000, t));
            assertFalse(steering.isAnimating(t));
            t += 16;
        }
    }

    @Test public void centeredEditsSnapAcrossOddWidthsButTranslatedResizesStillSteer() {
        var steering = new ContinuousTrackSteering();
        long t = 10;
        BBox last = null;
        for (int width : new int[]{60, 200, 61, 201, 60}) {
            last = new BBox((320 - width) / 2, 80, width, 36);
            steering.updateTextTarget(7, last, 320, 480, t);
            assertEquals(last, steering.position(7, 320, 480, t));
            assertFalse(steering.isAnimating(t));
            t += 16;
        }
        steering.updateTextTarget(7, new BBox(131, 80, 68, 36), 320, 480, t);
        assertEquals(last, steering.position(7, 320, 480, t));
        assertTrue(steering.isAnimating(t));
    }

    @Test public void lineEditCoversWidthWhileVerticalCorrectionContinues() {
        for (int x : new int[]{100, 40, -20}) {
            var steering = new ContinuousTrackSteering();
            steering.updateTextTarget(7, new BBox(100, 80, 60, 36), 320, 480, 10);
            steering.updateTextTarget(7, new BBox(x, 92, 180, 36), 320, 480, 26);
            assertEquals(new BBox(x, 80, 180, 36), steering.position(7, 320, 480, 26));
            BBox moving = steering.position(7, 320, 480, 42);
            assertTrue(moving.getY() > 80 && moving.getY() < 92);
            assertEquals(x, moving.getX());
            assertEquals(180, moving.getWidth());
            steering.updateTextTarget(7, new BBox(100, 92, 60, 36), 320, 480, 42);
            assertEquals(new BBox(100, moving.getY(), 60, 36), steering.position(7, 320, 480, 42));
            assertEquals(new BBox(100, 92, 60, 36), steering.position(7, 320, 480, 300));
        }
    }

    @Test public void overlappingWrappedCaptionsCoverAllCurrentLinesAndReleaseOldRows() {
        for (int anchor = 0; anchor <= 2; anchor++) {
            var steering = new ContinuousTrackSteering();
            long time = 10;
            for (int height : new int[]{36, 108, 73, 36}) {
                int width = height == 36 ? 200 : 120;
                BBox caption = new BBox(60, 9000 - anchor * height / 2, width, height);
                steering.updateTextTarget(7, caption, 320, 480, time);
                assertEquals(caption, steering.position(7, 320, 480, time));
                assertFalse(steering.isAnimating(time));
                time += 16;
            }
        }
    }

    @Test public void wrappingWhileTranslatingUsesTheLastObservedEdge() {
        var steering = new ContinuousTrackSteering();
        steering.updateTextTarget(7, new BBox(60, 80, 200, 36), 320, 480, 10);
        steering.updateTextTarget(7, new BBox(80, 92, 200, 36), 320, 480, 26);
        BBox moving = steering.position(7, 320, 480, 42);
        assertTrue(moving.getX() > 60 && moving.getX() < 80);
        assertTrue(moving.getY() > 80 && moving.getY() < 92);
        steering.updateTextTarget(7, new BBox(80, 92, 200, 108), 320, 480, 42);
        assertEquals(new BBox(moving.getX(), 92, 200, 108), steering.position(7, 320, 480, 42));
        assertTrue(steering.isAnimating(42));
        assertEquals(new BBox(80, 92, 200, 108), steering.position(7, 320, 480, 300));
    }

    @Test public void textReflowSnapsButOverlappingCorrectionsStillSteer() {
        var steering = new ContinuousTrackSteering();
        steering.updateTextTarget(7, box(10), 1000, 1000, 10);
        steering.updateTextTarget(7, box(50), 1000, 1000, 20);
        assertEquals(box(10), steering.position(7, 1000, 1000, 20));
        assertTrue(steering.isAnimating(20));
        steering.updateTextTarget(7, box(300), 1000, 1000, 35);
        assertEquals(box(300), steering.position(7, 1000, 1000, 35));
        assertFalse(steering.isAnimating(35));
    }

    @Test
    public void retargetStartsFromDisplayedPositionAndAdvancesEveryDisplayFrame() {
        ContinuousTrackSteering steering = new ContinuousTrackSteering();
        steering.updateTarget(1, box(100), 1000, 1000, 0L, false);
        steering.updateTarget(1, box(220), 1000, 1000, 100L, false);

        assertEquals(100, steering.position(1, 1000, 1000, 100L).getX());
        int atEightMs = steering.position(1, 1000, 1000, 108L).getX();
        int atSixteenMs = steering.position(1, 1000, 1000, 116L).getX();
        int atThirtyTwoMs = steering.position(1, 1000, 1000, 132L).getX();

        assertTrue(atEightMs > 100);
        assertTrue(atSixteenMs > atEightMs);
        assertTrue(atThirtyTwoMs > atSixteenMs);
        assertTrue(atThirtyTwoMs < 220);
        assertTrue(steering.isAnimating(132L));
    }

    @Test
    public void courseCorrectionNeverJumpsAtRetargetTime() {
        ContinuousTrackSteering steering = new ContinuousTrackSteering();
        steering.updateTarget(1, box(100), 1000, 1000, 0L, false);
        steering.updateTarget(1, box(300), 1000, 1000, 100L, false);
        int beforeCorrection = steering.position(1, 1000, 1000, 150L).getX();

        steering.updateTarget(1, box(40), 1000, 1000, 150L, false);
        assertEquals(beforeCorrection,
                steering.position(1, 1000, 1000, 150L).getX());
        int afterCorrection = steering.position(1, 1000, 1000, 166L).getX();
        assertTrue(afterCorrection < beforeCorrection);
        assertTrue(afterCorrection > 40);
    }

    @Test
    public void measuredCorrectionConvergesWithoutASecondPredictivePass() {
        ContinuousTrackSteering steering = new ContinuousTrackSteering();
        steering.updateTarget(1, box(0), 1000, 1000, 0L, true);
        steering.updateTarget(1, box(100), 1000, 1000, 100L, true);
        int first = steering.position(1, 1000, 1000, 116L).getX();
        int second = steering.position(1, 1000, 1000, 132L).getX();
        int third = steering.position(1, 1000, 1000, 164L).getX();
        int settled = steering.position(1, 1000, 1000, 300L).getX();

        assertTrue(first > 0);
        assertTrue(second > first);
        assertTrue(third > second);
        assertTrue(third <= 100);
        assertEquals(100, settled);
        assertFalse(steering.isAnimating(300L));
    }

    @Test
    public void detectorCorrectionNeverOvershootsItsMeasuredTarget() {
        ContinuousTrackSteering steering = new ContinuousTrackSteering();
        steering.updateTarget(1, box(100), 1000, 1000, 0L, true);
        steering.updateTarget(1, box(400), 1000, 1000, 100L, true);

        int previous = 100;
        for (long now = 108L; now <= 260L; now += 8L) {
            int current = steering.position(1, 1000, 1000, now).getX();
            assertTrue(current >= previous);
            assertTrue(current <= 400);
            previous = current;
        }
    }

    @Test
    public void viewportOriginRebasePreservesScreenPosition() {
        ContinuousTrackSteering steering = new ContinuousTrackSteering();
        steering.updateTarget(1, box(300), 1000, 1000, 0L, false);
        int oldScreenX = steering.position(1, 1000, 1000, 0L).getX() - 200;

        steering.offsetAll(-0.2f, 0f, 10L);
        int newScreenX = steering.position(1, 1000, 1000, 10L).getX();

        assertEquals(oldScreenX, newScreenX);
    }

    @Test
    public void removedIdentitiesDoNotLeaveSteeringState() {
        ContinuousTrackSteering steering = new ContinuousTrackSteering();
        steering.updateTarget(1, box(100), 1000, 1000, 0L, false);
        steering.retain(Collections.emptySet());

        assertEquals(0, steering.size());
        assertFalse(steering.isAnimating(100L));
    }

    private static BBox box(int x) {
        return new BBox(x, 200, 100, 100);
    }
}
