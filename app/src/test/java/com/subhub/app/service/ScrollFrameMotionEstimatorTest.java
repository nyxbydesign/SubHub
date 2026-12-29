package com.subhub.app.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class ScrollFrameMotionEstimatorTest {
    private static final int WIDTH = 48;
    private static final int HEIGHT = 80;

    @Test public void findsGlobalVerticalFeedMotion() {
        int[] previous = patternedFrame();
        int[] current = translated(previous, 0, -7);

        ScrollFrameMotionEstimator.SampleMotion motion =
                ScrollFrameMotionEstimator.estimate(previous, current, WIDTH, HEIGHT);

        assertTrue(motion.moved);
        assertEquals(0, motion.dx);
        assertEquals(-7, motion.dy);
    }

    @Test public void stationaryFrameDoesNotMoveCensors() {
        int[] frame = patternedFrame();
        ScrollFrameMotionEstimator.SampleMotion motion =
                ScrollFrameMotionEstimator.estimate(frame, frame.clone(), WIDTH, HEIGHT);
        assertFalse(motion.moved);
    }

    @Test public void localAnimationDoesNotPretendTheWholeFeedScrolled() {
        int[] previous = patternedFrame();
        int[] current = previous.clone();
        for (int y = 28; y < 44; y++) {
            for (int x = 14; x < 30; x++) current[y * WIDTH + x] = (x * y * 17) & 0xff;
        }
        ScrollFrameMotionEstimator.SampleMotion motion =
                ScrollFrameMotionEstimator.estimate(previous, current, WIDTH, HEIGHT);
        assertFalse(motion.moved);
    }

    @Test public void changingEdgeBannerCannotMoveStationaryRepeatedRows() {
        for (int period : new int[]{8, 16, 24, 30}) {
            int[] still = repeatedRows(period, 0, false);
            for (int edge : new int[]{-18, 18}) {
                int[] banner = still.clone();
                var noise = new java.util.Random(37);
                for (int i = 0; i < banner.length; i++) {
                    if (edge > 0 ? i / 54 < edge : i / 54 >= 96 + edge) banner[i] = 255 - banner[i];
                    banner[i] = Math.max(0, Math.min(255, banner[i] + noise.nextInt(7) - 3));
                }
                assertFalse(ScrollFrameMotionEstimator.estimate(still, banner, 54, 96).moved);
                assertFalse(ScrollFrameMotionEstimator.estimate(banner, still, 54, 96).moved);
            }
        }
    }

    @Test public void repeatingFeedCannotChooseBetweenOppositeTranslations() {
        for (int period : new int[]{8, 11, 24, 31, 48, 60}) {
            int[] first = repeatedRows(period, 0, false);
            for (int dy = 1; dy <= 30; dy++) {
                if (dy >= period || period - dy > 30) continue;
                int[] next = repeatedRows(period, dy, false);
                org.junit.Assert.assertArrayEquals(next, repeatedRows(period, dy - period, false));
                assertFalse(ScrollFrameMotionEstimator.estimate(first, next, 54, 96).moved);
                assertFalse(ScrollFrameMotionEstimator.estimate(next, first, 54, 96).moved);
            }
        }
    }

    @Test public void distinguishingRowBeatsRepeatedPatternEvenAtAnOddOffset() {
        int[] first = repeatedRows(11, 0, true);
        int[] next = repeatedRows(11, 3, true);
        assertEquals(3, ScrollFrameMotionEstimator.estimate(first, next, 54, 96).dy);
        assertEquals(-3, ScrollFrameMotionEstimator.estimate(next, first, 54, 96).dy);
    }

    @Test public void halfRowMotionStillHasOnePeak() {
        int[] first = repeatedRows(128, 0, false);
        int[] next = repeatedRows(128, 5, false);
        int[] adjacent = repeatedRows(128, 6, false);
        // Keep the blended row below the absolute error ceiling on both sides.
        for (int i = 0; i < next.length; i++) {
            first[i] /= 2;
            next[i] = (next[i] + adjacent[i]) / 4;
        }
        var motion = ScrollFrameMotionEstimator.estimate(first, next, 54, 96);
        assertEquals(0, motion.dx);
        assertTrue(motion.dy == 5 || motion.dy == 6);
    }

    @Test public void movingDistinctRowDisambiguatesRepeatedFeedAcrossReversal() {
        int[] first = repeatedRows(24, 0, true);
        for (int dy : new int[]{-30, -7, 7, 30}) {
            int[] second = repeatedRows(24, dy, true);
            assertEquals(dy, ScrollFrameMotionEstimator.estimate(first, second, 54, 96).dy);
            assertEquals(-dy, ScrollFrameMotionEstimator.estimate(second, first, 54, 96).dy);
        }
    }

    private static int[] repeatedRows(int period, int displacement, boolean marker) {
        int[] values = new int[54 * 96];
        for (int i = 0; i < values.length; i++) {
            int x = i % 54, row = i / 54 - displacement, y = Math.floorMod(row, period);
            int value = (x * 37 + y * 17 + x * y * 3 + (x ^ y) * 11) & 255;
            values[i] = marker && row >= 40 && row < 48 ? 255 - value : value;
        }
        return values;
    }

    @Test public void thinRowsResolveOddDisplacementsOnTheFullGrid() {
        int[] first = new int[54 * 96];
        var random = new java.util.Random(0);
        for (int y = 4; y < 94; y += 8) {
            for (int word = 0; word < 4; word++) {
                int x = random.nextInt(45) + 4;
                for (int k = 0; k < 4; k++) {
                    int start = (y + k) * 54 + x;
                    java.util.Arrays.fill(first, start, start + 5, 180);
                }
            }
        }
        for (int step = 3; step <= 17; step += 2) {
            int[] second = new int[first.length];
            System.arraycopy(first, step * 54, second, 0, first.length - step * 54);
            assertEquals(-step, ScrollFrameMotionEstimator.estimate(first, second, 54, 96).dy);
        }
    }

    @Test public void resetDuringReadbackRequiresTwoFreshSamples() {
        ScrollFrameMotionEstimator estimator = new ScrollFrameMotionEstimator();
        long stale = estimator.sampleEpoch();
        estimator.reset();
        long fresh = estimator.sampleEpoch();
        assertFalse(estimator.acceptPixels(rgbFrame(0), SOURCE, 100, stale).moved());
        assertFalse(estimator.acceptPixels(rgbFrame(7), SOURCE, 500, fresh).moved());
        assertEquals(-70, estimator.acceptPixels(rgbFrame(14), SOURCE, 900, fresh).dy);
        assertEquals(70, estimator.acceptPixels(rgbFrame(7), SOURCE, 1300, fresh).dy);
        estimator.reset();
        assertFalse(estimator.acceptPixels(rgbFrame(21), SOURCE, 1700, estimator.sampleEpoch()).moved());
    }

    private static final CaptureTimeReference.Kind WINDOW = CaptureTimeReference.Kind.WINDOW_CLIENT_RECEIPT;
    private static final ScrollFrameMotionEstimator.Source SOURCE = new ScrollFrameMotionEstimator.Source(
            1, 2, 3, CaptureViewport.FULL, 540, 960, WINDOW);

    @Test public void changedSourceNeedsItsOwnPairBeforeMovingAndReversing() {
        var crop = new CaptureViewport(0, 40, 540, 960, 540, 1000);
        for (var next : new ScrollFrameMotionEstimator.Source[] {
                new ScrollFrameMotionEstimator.Source(2, 2, 3, CaptureViewport.FULL, 540, 960, WINDOW),
                new ScrollFrameMotionEstimator.Source(1, 3, 3, CaptureViewport.FULL, 540, 960, WINDOW),
                new ScrollFrameMotionEstimator.Source(1, 2, 4, CaptureViewport.FULL, 540, 960, WINDOW),
                new ScrollFrameMotionEstimator.Source(1, 2, 3, crop, 540, 960, WINDOW),
                new ScrollFrameMotionEstimator.Source(1, 2, 3, CaptureViewport.FULL, 540, 1920, WINDOW),
                new ScrollFrameMotionEstimator.Source(1, 2, 3, CaptureViewport.FULL, 1080, 960, WINDOW),
                new ScrollFrameMotionEstimator.Source(1, 2, 3, CaptureViewport.FULL, 540, 960,
                        CaptureTimeReference.Kind.DISPLAY_SERVER_COMPLETION)}) {
            var estimator = new ScrollFrameMotionEstimator();
            long epoch = estimator.sampleEpoch();
            assertFalse(estimator.acceptPixels(rgbFrame(0), SOURCE, 100, epoch).moved());
            assertFalse(estimator.acceptPixels(rgbFrame(7), next, 500, epoch).moved());
            assertFalse(estimator.acceptPixels(rgbFrame(0), next, 500, epoch).moved());
            assertFalse(estimator.acceptPixels(rgbFrame(0), next, 300, epoch).moved());
            int step = 7 * next.height() / 96;
            assertEquals(-step, estimator.acceptPixels(rgbFrame(14), next, 900, epoch).dy);
            assertEquals(step, estimator.acceptPixels(rgbFrame(7), next, 1300, epoch).dy);
        }
    }

    private static int[] rgbFrame(int offset) {
        int[] pixels = new int[54 * 96];
        for (int i = 0; i < pixels.length; i++) {
            int x = i % 54, y = i / 54 + offset;
            int value = (x * 37 + y * 17 + x * y * 3 + (x ^ y) * 11) & 255;
            pixels[i] = 0xff000000 | value * 0x010101;
        }
        return pixels;
    }

    private static int[] patternedFrame() {
        int[] values = new int[WIDTH * HEIGHT];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                int stripe = ((y / 7) % 2) * 70;
                int irregular = (x * 37 + y * 17 + x * y * 3 + (x ^ y) * 11) & 0x7f;
                values[y * WIDTH + x] = Math.min(255, 20 + stripe + irregular);
            }
        }
        return values;
    }

    private static int[] translated(int[] source, int dx, int dy) {
        int[] target = new int[source.length];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                int targetX = x + dx;
                int targetY = y + dy;
                if (targetX >= 0 && targetX < WIDTH && targetY >= 0 && targetY < HEIGHT) {
                    target[targetY * WIDTH + targetX] = source[y * WIDTH + x];
                }
            }
        }
        return target;
    }
}
