package com.subhub.app.overlay;

import org.junit.Test;
import static org.junit.Assert.*;

public final class NativeScrollTrajectoryTest {
    private NativeScrollTrajectory steady(int delay) {
        NativeScrollTrajectory result = new NativeScrollTrajectory(3, .015f);
        result.reset(0, 1000);
        for (int i = 1; i <= 6; i++) result.measure(i * 200, 200, 1000 + i * 100,
                1000 + i * 100 + delay, 2400);
        return result;
    }
    @Test public void acquisitionDoesNotInventAnIntervalOrFling() {
        NativeScrollTrajectory t = new NativeScrollTrajectory(3, .015f);
        t.reset(0, 1000);
        t.measure(200, 200, 1100, 1120, 2400);
        assertEquals(200, t.position(1120), .001f);
        assertEquals(200, t.position(1200), .001f);
        assertFalse(t.isAnimating(1200));
    }
    @Test public void deliveryDelayConsumesForecastRatherThanRestartingIt() {
        NativeScrollTrajectory timely = steady(0), delayed = steady(40);
        assertEquals("same physical clock after correction", timely.position(1700), delayed.position(1700), 1);
        assertEquals(1200, delayed.position(2000), .001f);
        assertFalse(delayed.isAnimating(2000));
    }
    @Test public void continuingCallbacksHaveNoPositionTeleport() {
        NativeScrollTrajectory t = steady(10);
        float before = t.position(1710);
        t.measure(1400, 200, 1700, 1710, 2400);
        assertEquals(before, t.position(1710), .001f);
        assertFalse(t.usesSpline());
    }
    @Test public void lateAndOutOfOrderRecordsCannotRestartPrediction() {
        NativeScrollTrajectory t = steady(0);
        t.measure(1400, 200, 1700, 2000, 2400);
        assertEquals(1400, t.position(2200), .001f);
        assertFalse(t.isAnimating(2200));
        float before = t.position(2200);
        t.measure(1420, 20, 1650, 2200, 2400);
        assertEquals(before, t.position(2200), .001f);
        assertEquals(1420, t.position(2250), .001f);
        assertEquals(0, t.predictionAmplitude(), 0);
        assertFalse(t.isAnimating(2250));
    }
    @Test public void expiredSlowdownCorrectsFromTheDisplayedPositionWithoutRestartingTheFling() {
        for (int sign : new int[]{-1, 1}) {
            ViewportMotion motion = new ViewportMotion();
            motion.reset(0, 0, 900);
            motion.setNativeSpline(true, 3, .015f);
            motion.addDelta(0, sign * 480, 1000, 1344, 2992, true, 1000);
            motion.addDelta(0, sign * 480, 1220, 1344, 2992, true, 1100);
            float before = sign * motion.position(1325).y;
            assertTrue(before > 1080);
            motion.addDelta(0, sign * 120, 1325, 1344, 2992, true, 1200);
            assertEquals(before, sign * motion.position(1325).y, .001f);
            assertEquals(0, motion.predictionAmplitude().y, 0);
            float previous = before;
            for (int age = 1; age <= 32; age++) {
                float current = sign * motion.position(1325 + age).y;
                assertTrue(current <= previous && current >= 1080);
                previous = current;
            }
            assertEquals(1080, previous, 0);
            assertFalse(motion.isAnimating(1357));
            motion.addDelta(0, -sign * 200, 1360, 1344, 2992, true, 1350);
            assertEquals(880, sign * motion.position(1392).y, .001f);
        }
    }

    @Test public void lateShortIntervalUsesRemainingReturnTimeAndYieldsToReversal() {
        for (int sign : new int[]{-1, 1}) {
            NativeScrollTrajectory t = new NativeScrollTrajectory(3, .015f);
            t.reset(0, 900);
            t.measure(sign * 480, sign * 480, 1000, 1000, 2992);
            t.measure(sign * 960, sign * 480, 1100, 1110, 2992);
            float before = sign * t.position(1156);
            assertTrue(before > 1000);
            t.measure(sign * 1000, sign * 40, 1112, 1156, 2992);
            // 44 ms have elapsed out of the 96 ms return. No new forecast is due.
            assertEquals(before, sign * t.position(1156), .001f);
            assertEquals((before + 1000) / 2, sign * t.position(1182), .001f);
            assertTrue(t.isAnimating(1207));
            assertEquals(1000, sign * t.position(1208), .001f);
            assertFalse(t.isAnimating(1208));
            float interrupted = t.position(1172);
            t.measure(sign * 880, -sign * 120, 1160, 1172, 2992);
            assertEquals(interrupted, t.position(1172), .001f);
            assertEquals(880, sign * t.position(1204), .001f);
            assertFalse(t.isAnimating(1204));
        }
    }

    @Test public void explicitStopAndReverseAreBoundedAndResetClearsState() {
        NativeScrollTrajectory t = steady(0);
        t.measure(1200, 0, 1700, 1710, 2400);
        assertEquals(1200, t.position(1750), .001f);
        assertFalse(t.isAnimating(1750));
        t.measure(1150, -50, 1800, 1810, 2400);
        assertEquals(1150, t.position(1850), .001f);
        t.reset(8, 1900);
        assertEquals(8, t.position(1901), 0);
        assertFalse(t.isAnimating(1901));
    }
    @Test public void viewportBoundsAndQueryOrderArePreserved() {
        NativeScrollTrajectory t = steady(0);
        assertTrue(Math.abs(t.predictionAmplitude()) <= 1080);
        float value = t.position(1660);
        t.position(3000);
        assertEquals(value, t.position(1660), 0);
        assertEquals(1200, t.position(3000), .001f);
    }
    @Test public void recordedSlowdownDoesNotReverseDuringFreshForwardSamples() {
        int[] source = {657, 753, 871, 986, 1088, 1203, 1304, 1420, 1538, 1654, 1755};
        int[] delivered = {678, 769, 881, 1000, 1101, 1215, 1315, 1432, 1547, 1665, 1767};
        int[] delta = {5, 414, 617, 475, 485, 282, 220, 140, 83, 40, 15};
        for (int sign : new int[]{-1, 1}) {
            NativeScrollTrajectory t = new NativeScrollTrajectory(3, .015f);
            t.reset(0, 0);
            float exact = 0;
            for (int i = 0; i < source.length; i++) {
                float before = t.position(delivered[i]);
                exact += sign * delta[i];
                t.measure(exact, sign * delta[i], source[i], delivered[i], 2992);
                if (i >= 2) assertEquals(before, t.position(delivered[i]), .001f);
                int end = i + 1 < source.length ? delivered[i + 1] : delivered[i] + 96;
                float previous = t.position(delivered[i]);
                if (i >= 4) for (int time = delivered[i] + 8; time < end; time += 8) {
                    float current = t.position(time);
                    assertTrue("reversed sample " + i + " at " + time, sign * (current - previous) >= -.01f);
                    previous = current;
                }
            }
            assertEquals(exact, t.position(2500), .001f);
        }
    }
    @Test public void curveChangeWaitsForAnObservationOnEachAxis() {
        for (boolean nativeFirst : new boolean[]{true, false}) {
            for (int sign : new int[]{-1, 1}) {
                ViewportMotion motion = new ViewportMotion();
                ViewportMotion control = new ViewportMotion();
                for (ViewportMotion m : new ViewportMotion[]{motion, control}) {
                    m.reset(0, 0, 1000);
                    m.setNativeSpline(nativeFirst, 1, .015f);
                    for (int i = 1; i <= 2; i++) {
                        m.addReportedDelta(0f, sign * 300f, 1003 + i * 100, 1000, 2000, 1000 + i * 100);
                    }
                }
                assertTrue(Math.abs(motion.position(1256).y - sign * 600) > 100);
                motion.setNativeSpline(!nativeFirst, 1, .015f);
                motion.addReportedDelta(80f, null, 1256, 1000, 2000, 1255);
                for (int time = 1256; time <= 2000; time += 8) {
                    assertEquals(control.position(time).y, motion.position(time).y, .001f);
                }
                assertFalse(motion.isAnimating(2000));
                assertEquals(80, motion.position(2000).x, .001f);
                assertEquals(sign * 600, motion.position(2000).y, .001f);
                motion.addReportedDelta(null, -sign * 200f, 2020, 1000, 2000, 2019);
                assertEquals(sign * 400, motion.position(3000).y, .001f);
            }
        }
    }

    @Test public void nativeStrategyRoutesThroughViewportMotionWithoutChangingCameraAuthority() {
        ViewportMotion t = new ViewportMotion();
        t.reset(0, 0, 1000);
        t.setNativeSpline(true, 3, .015f);
        t.addDelta(0, 200, 1120, 1080, 2400, true, 1100);
        assertEquals(200, t.position(1120).y, .001f);
        t.setNativeSpline(false, 3, .015f);
        assertEquals(200, t.position(1121).y, .001f);
    }
    @Test public void splineNeedsAnIndependentThirdIntervalAndThenTracksItsPhysicalContinuation() {
        NativeScrollTrajectory t = new NativeScrollTrajectory(3, .015f);
        t.reset(0, 0);
        double rate = Math.log(.78) / Math.log(.9);
        double coefficient = 9.80665 * 39.37 * 3 * 160 * .84 * .015;
        double logarithm = Math.log(.35 * 5000 / coefficient);
        float duration = (float) (1000 * Math.exp(logarithm / (rate - 1)));
        float distance = (float) (coefficient * Math.exp(rate / (rate - 1) * logarithm));
        float previous = 0;
        for (int time = 100; time <= 600; time += 100) {
            float measured = distance * AndroidSplineScroll.fraction(time / duration);
            t.measure(measured, measured - previous, time, time + 10, 2400);
            if (time <= 300) assertFalse(t.usesSpline());
            if (time >= 400) assertTrue("validated curve at " + time, t.usesSpline());
            previous = measured;
        }
        assertEquals(distance * AndroidSplineScroll.fraction(680 / duration), t.position(680), 4);
        t.measure(previous + 400, 400, 700, 710, 2400);
        assertFalse("acceleration is not a continuation of the old fling", t.usesSpline());
    }
}
