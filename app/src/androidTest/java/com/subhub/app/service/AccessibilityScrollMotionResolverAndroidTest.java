package com.subhub.app.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.subhub.app.service.AccessibilityScrollMotionResolver.Admission;
import android.view.accessibility.AccessibilityEvent;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class AccessibilityScrollMotionResolverAndroidTest {
    @Test public void recordedAbsoluteAndVirtualCompanionShareOneDisplacement() {
        AccessibilityScrollMotionResolver resolver = new AccessibilityScrollMotionResolver();
        ScrollCompanionDeduplicator deduplicator = new ScrollCompanionDeduplicator();
        AccessibilityEvent baseline = scrollEvent();
        baseline.setScrollY(1519);
        resolver.resolve(baseline, 1344, 2992, "absolute");
        AccessibilityEvent absolute = scrollEvent();
        absolute.setScrollY(1238);
        AccessibilityScrollMotionResolver.Motion first = resolver.resolve(absolute, 1344, 2992, "absolute");
        assertEquals(281, first.dy);
        assertFalse(deduplicator.observe(23, 10, 10, 1344, 2992, true, false,
                first.evidence, first.dx, first.dy, 336559725, 336559727));
        AccessibilityEvent companion = scrollEvent();
        companion.setScrollY(0);
        companion.setScrollDeltaY(-281);
        AccessibilityScrollMotionResolver.Motion second = resolver.resolve(companion, 1344, 2992, "virtual");
        assertEquals(281, second.dy);
        assertTrue(deduplicator.observe(23, 10, 20, 1344, 2992, false, true,
                second.evidence, second.dx, second.dy, 336559737, 336559739));
        baseline.recycle();
        absolute.recycle();
        companion.recycle();
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 28)
    @Test public void provisionalWebViewBoundaryKeepsOneStepThenReverses() {
        var resolver = new AccessibilityScrollMotionResolver();
        var identities = new AccessibilitySurfaceIdentityResolver();
        var rule = new ScrollCompanionDeduplicator();
        long camera = 22966;
        // source, receipt, absolute position (or -1 for a companion), content delta, camera after
        int[][] steps = {
                {455096, 455126, -1, 400, 23366},
                {455512, 455531, 23366, -1, 23366},
                {455650, 455658, 23606, -1, 23606},
                {455670, 455684, -1, 240, 23606},
                {456550, 456669, -1, -145, 23461}
        };
        for (int[] step : steps) {
            boolean position = step[2] >= 0;
            String name = position ? "android.webkit.WebView" : "android.view.View";
            var identity = identities.resolveForNode(7, "com.example.feed",
                    new AccessibilitySurfaceIdentityResolver.Node() {
                        public boolean isScrollable() { return position; }
                        public String uniqueId() { return null; }
                        public String viewId() { return null; }
                        public String className() { return name; }
                        public AccessibilitySurfaceIdentityResolver.Node parent() { return null; }
                        public void close() { }
                    });
            AccessibilityEvent event = scrollEvent();
            try {
                event.setClassName(name);
                event.setEventTime(step[0]);
                event.setScrollX(0);
                event.setMaxScrollX(0);
                event.setScrollY(position ? step[2] : 0);
                event.setMaxScrollY(position ? 23606 : 0);
                event.setScrollDeltaX(position ? -1 : 0);
                event.setScrollDeltaY(step[3]);
                event.setItemCount(position ? 0 : -1);
                long producer = identity.telemetryToken();
                var motion = resolver.resolve(event, 1344, 2992, Long.toString(producer));
                var sample = AccessibilityScrollMotionResolver.webSample(event, identity, 7, step[0], camera, motion.dy);
                org.junit.Assert.assertNotNull(sample);
                org.junit.Assert.assertNull(AccessibilityScrollMotionResolver.webSample(
                        event, identity, 8, step[0], camera, motion.dy));
                boolean duplicate = rule.observe(4, 17, producer, 1344, 2992, false, true,
                        motion.evidence, motion.dx, motion.dy, step[0], step[1], sample);
                assertEquals(step[0] == 455670, duplicate);
                if (!duplicate) camera -= motion.dy;
                assertEquals(step[4], camera);
            } finally { event.recycle(); }
        }
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 28)
    @Test public void explicitJumpsRetireTheOriginInsteadOfPredictingFromClippedDistance() {
        var resolver = new AccessibilityScrollMotionResolver();
        AccessibilityEvent event = scrollEvent();
        try {
            event.setScrollY(22239);
            event.setScrollDeltaY(-5984);
            assertEquals(Admission.LOOKUP, AccessibilityScrollMotionResolver.admission(event, 1344, 2992, false));
            assertEquals(Admission.LOOKUP, AccessibilityScrollMotionResolver.admission(event, 1344, 2992, true));
            assertEquals(5984, resolver.resolve(event, 1344, 2992).dy);
            for (int jump : new int[]{-6302, -7457, -22239, -16271, 5985, Integer.MIN_VALUE}) {
                event.setScrollDeltaY(jump);
                assertEquals(Admission.RESET, AccessibilityScrollMotionResolver.admission(event, 1344, 2992, false));
                assertEquals(Admission.QUEUED_RESET, AccessibilityScrollMotionResolver.admission(event, 1344, 2992, true));
                assertEquals(Admission.LOOKUP, AccessibilityScrollMotionResolver.admission(event, 1, 2992, false));
                assertEquals(Admission.LOOKUP, AccessibilityScrollMotionResolver.admission(event, 1344, 1, false));
                assertEquals(AccessibilityScrollMotionResolver.Motion.DISCONTINUITY,
                        resolver.resolve(event, 1344, 2992));
            }
            event.setScrollDeltaY(-1);
            event.setScrollY(22000);
            assertFalse(resolver.resolve(event, 1344, 2992).moved());
            event.setScrollY(22032);
            assertEquals(-32, resolver.resolve(event, 1344, 2992).dy);
            event.setScrollDeltaY(100);
            var child = android.view.accessibility.AccessibilityRecord.obtain();
            child.setScrollDeltaX(-2689);
            event.appendRecord(child);
            assertEquals(Admission.RESET, AccessibilityScrollMotionResolver.admission(event, 1344, 2992, false));
            assertEquals(AccessibilityScrollMotionResolver.Motion.DISCONTINUITY,
                    resolver.resolve(event, 1344, 2992));
        } finally { event.recycle(); }
    }

    @Test public void explicitContentDeltaBecomesOppositeScreenMotion() {
        AccessibilityScrollMotionResolver resolver = new AccessibilityScrollMotionResolver();
        AccessibilityEvent event = scrollEvent();
        event.setScrollDeltaY(180);

        AccessibilityScrollMotionResolver.Motion motion = resolver.resolve(event, 1080, 2400);

        assertTrue(motion.moved());
        assertEquals(0, motion.dx);
        assertEquals(-180, motion.dy);
        event.recycle();
    }

    @Test public void absoluteScrollPositionIsUsedWhenDeltaIsMissing() {
        AccessibilityScrollMotionResolver resolver = new AccessibilityScrollMotionResolver();
        AccessibilityEvent first = scrollEvent();
        first.setScrollY(100);
        assertFalse(resolver.resolve(first, 1080, 2400).moved());

        AccessibilityEvent second = scrollEvent();
        second.setScrollY(164);
        AccessibilityScrollMotionResolver.Motion motion = resolver.resolve(second, 1080, 2400);

        assertTrue(motion.moved());
        assertEquals(-64, motion.dy);
        first.recycle();
        second.recycle();
    }

    @Test public void resetPreventsCrossPagePositionJump() {
        AccessibilityScrollMotionResolver resolver = new AccessibilityScrollMotionResolver();
        AccessibilityEvent first = scrollEvent();
        first.setScrollY(800);
        resolver.resolve(first, 1080, 2400);
        resolver.reset();

        AccessibilityEvent replacement = scrollEvent();
        replacement.setScrollY(10);
        assertFalse(resolver.resolve(replacement, 1080, 2400).moved());
        first.recycle();
        replacement.recycle();
    }

    @Test public void alternatingProducerCannotOverwriteAnotherAbsoluteBaseline() {
        AccessibilityScrollMotionResolver resolver = new AccessibilityScrollMotionResolver();
        AccessibilityEvent absoluteStart = scrollEvent();
        absoluteStart.setScrollY(100);
        assertFalse(resolver.resolve(absoluteStart, 1080, 2400, "absolute-node").moved());

        AccessibilityEvent explicitCompanion = scrollEvent();
        explicitCompanion.setScrollY(4_000);
        explicitCompanion.setScrollDeltaY(80);
        AccessibilityScrollMotionResolver.Motion explicit = resolver.resolve(
                explicitCompanion, 1080, 2400, "explicit-node");
        assertEquals(-80, explicit.dy);

        AccessibilityEvent absoluteReturn = scrollEvent();
        absoluteReturn.setScrollY(160);
        assertFalse(resolver.resolve(
                absoluteReturn, 1080, 2400, "absolute-node").moved());

        AccessibilityEvent absoluteFollowUp = scrollEvent();
        absoluteFollowUp.setScrollY(200);
        AccessibilityScrollMotionResolver.Motion absolute = resolver.resolve(
                absoluteFollowUp, 1080, 2400, "absolute-node");
        assertEquals(-40, absolute.dy);

        absoluteStart.recycle();
        explicitCompanion.recycle();
        absoluteReturn.recycle();
        absoluteFollowUp.recycle();
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 28)
    @Test public void switchingEvidenceDoesNotReplayTravelOnTheReturnTrip() {
        for (int direction : new int[]{1, -1}) {
            int move = 480 * direction;
            var resolver = new AccessibilityScrollMotionResolver();
            assertEquals(0, feedStep(resolver, 600, -1, 0));
            assertEquals(-move, feedStep(resolver, -1, -1, move));
            assertEquals(0, feedStep(resolver, 600 + move, -1, 0));
            assertEquals(move, feedStep(resolver, 600, -1, 0));

            resolver.reset();
            assertEquals(0, feedStep(resolver, -1, 10, 0));
            assertEquals(-move, feedStep(resolver, -1, -1, move));
            assertEquals(0, feedStep(resolver, -1, 10 + direction, 0));
            assertEquals(move, feedStep(resolver, -1, 10, 0));

            resolver.reset();
            assertEquals(0, feedStep(resolver, 600, 10, 0));
            assertEquals(-move, feedStep(resolver, 600 + move, -1, 0));
            assertEquals(0, feedStep(resolver, -1, 10 + direction, 0));
            assertEquals(move, feedStep(resolver, -1, 10, 0));

            resolver.reset();
            assertEquals(0, feedStep(resolver, 600, 10, 0));
            assertEquals(-move, feedStep(resolver, -1, 10 + direction, 0));
            assertEquals(0, feedStep(resolver, 600 + move, -1, 0));
            assertEquals(move, feedStep(resolver, 600, -1, 0));
        }
    }

    @androidx.annotation.RequiresApi(28)
    private static int feedStep(AccessibilityScrollMotionResolver resolver, int position,
            int index, int delta) {
        AccessibilityEvent event = scrollEvent();
        try {
            event.setScrollX(-1);
            event.setScrollY(position);
            event.setFromIndex(index);
            event.setToIndex(index < 0 ? -1 : index + 4);
            event.setScrollDeltaY(delta);
            return resolver.resolve(event, 1080, 2400, "list").dy;
        } finally {
            event.recycle();
        }
    }

    @Test public void visibleItemIndexProvidesLastResortFeedMotion() {
        AccessibilityScrollMotionResolver resolver = new AccessibilityScrollMotionResolver();
        AccessibilityEvent first = scrollEvent();
        first.setFromIndex(10);
        first.setToIndex(14);
        assertFalse(resolver.resolve(first, 1080, 2400).moved());

        AccessibilityEvent second = scrollEvent();
        second.setFromIndex(11);
        second.setToIndex(15);
        AccessibilityScrollMotionResolver.Motion motion = resolver.resolve(second, 1080, 2400);

        assertTrue(motion.moved());
        assertEquals(-480, motion.dy);
        first.recycle();
        second.recycle();
    }

    @Test public void verifiedOwnerReturnsToItsOwnOriginThroughSkippedSamplesAndReversals() {
        AccessibilityScrollMotionResolver resolver = new AccessibilityScrollMotionResolver();
        // Nonzero initial position and camera. Never assign the absolute offset to the camera.
        long camera = 900;
        long time = 100;
        int previous = 2323;
        for (int[] sample : new int[][]{{2569, 246}, {2812, 243}, {5052, 247}, {5649, -246},
                {5122, -276}, {4388, 2}, {2400, -250}, {0, -64}, {2323, 246}}) {
            var motion = nativeMove(resolver, time, sample[0], sample[1], 7, camera);
            assertEquals(previous - sample[0], motion.dy);
            assertTrue(motion.authoritative());
            assertEquals(sample[0] - previous == sample[1], motion.allowPrediction);
            camera -= motion.dy;
            previous = sample[0];
            time += 120;
        }
        assertEquals(900, camera);
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 28)
    public void nearEdgeForecastUsesProducerTravelWithBiasedCamera() {
        for (int sign : new int[]{1, -1}) {
            var resolver = new AccessibilityScrollMotionResolver();
            var viewport = new com.subhub.app.overlay.ViewportMotion();
            viewport.reset(0, 0, 1000);
            int endpoint = sign > 0 ? 0 : 6400;
            long camera = 900L * sign;
            for (int i = 0; i < 3; i++) {
                int remaining = 602 - 250 * i;
                int source = 1100 + i * 116;
                var step = nativeMove(resolver, source, endpoint + sign * remaining, -250 * sign, 7, camera);
                assertEquals(250 * sign, step.dy);
                assertEquals(remaining, step.remainingY);
                camera -= step.dy;
                viewport.addDelta(0, step.dy, source + 20, 720, 1600,
                        step.allowPrediction, source, step.remainingY);
            }
            float peak = 0;
            for (int t = 1352; t <= 1700; t++) peak = Math.max(peak, sign * viewport.position(t).y);
            assertEquals(852, peak, .1f);
            assertEquals(750, sign * viewport.position(1700).y, .01f);
            assertEquals(Integer.MAX_VALUE, nativeMove(resolver, 1710, endpoint + sign * 50,
                    -52 * sign, -1, camera).remainingY);
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 28)
    public void verifiedEndpointsStopWithoutForecastAndReleaseOnReversal() {
        for (int sign : new int[]{1, -1}) {
            var resolver = new AccessibilityScrollMotionResolver();
            var viewport = new com.subhub.app.overlay.ViewportMotion();
            viewport.reset(0, 0, 100400);
            int endpoint = sign > 0 ? 0 : 6400;
            long camera = 1406L * sign;
            // Delayed native positions and callbacks, mirrored to test both endpoints.
            int[][] steps = {
                    {100540, 100733, 1146, -260},
                    {100656, 100788, 909, -237},
                    {100772, 100864, 657, -252},
                    {100889, 101123, 410, -247},
                    {101008, 101204, 160, -250},
                    {101120, 101252, 0, -160}
            };
            for (int[] step : steps) {
                var motion = nativeMove(resolver, step[0], endpoint + sign * step[2],
                        sign * step[3], 7, camera);
                assertEquals(AccessibilityScrollMotionResolver.Motion.Evidence.EXPLICIT, motion.evidence);
                assertEquals(-sign * step[3], motion.dy);
                assertTrue(motion.authoritative());
                assertEquals(step[2] != 0, motion.allowPrediction);
                camera -= motion.dy;
                viewport.addDelta(0, motion.dy, step[1], 720, 1600, motion.allowPrediction, step[0]);
            }
            assertEquals(0, camera);
            for (int age = 16; age <= 320; age += 8) {
                assertEquals(1406, sign * viewport.position(101252 + age).y, .01f);
            }
            var back = nativeMove(resolver, 101264, endpoint + sign * 200, sign * 200, 7, camera);
            assertTrue(back.allowPrediction);
            assertEquals(-200 * sign, back.dy);
            viewport.addDelta(0, back.dy, 101270, 720, 1600, back.allowPrediction, 101264);
            assertEquals(1206, sign * viewport.position(101600).y, .01f);

            var unverified = nativeMove(resolver, 101390, endpoint, -sign * 200, -1, 200L * sign);
            assertTrue(unverified.allowPrediction);
        }
    }

    @Test public void positionAccountsForMotionAlreadyAppliedAndRejectsLateSamples() {
        var resolver = new AccessibilityScrollMotionResolver();
        nativeMove(resolver, 100, 800, 100, 7, 0);
        // An intervening image has already contributed 40 pixels of the next 90.
        resolver.frameShift(0, -40);
        assertEquals(-50, nativeMove(resolver, 200, 890, 90, 7, 140).dy);
        assertFalse(nativeMove(resolver, 150, 830, 30, 7, 190).moved());
        assertFalse(nativeMove(resolver, 300, 890, 20, 7, 190).moved());
        assertEquals(90, nativeMove(resolver, 400, 800, -90, 7, 190).dy);
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 28)
    public void verifiedOriginSurvivesDeltaOnlyReportAndInterveningImageMotion() {
        for (int sign : new int[]{1, -1}) {
            for (int image : new int[]{160, 360, 480}) {
                var resolver = new AccessibilityScrollMotionResolver();
                var camera = new CaptureCamera();
                int start = 2820;
                var first = nativeMove(resolver, 100, start, 200 * sign, 7, camera.pose().y());
                camera.move(0, first.dy, null, 100, 110);
                var step = nativeMove(resolver, 200, -1, 180 * sign, 7, camera.pose().y());
                assertEquals(-180 * sign, step.dy);
                camera.move(0, step.dy, null, 200, 210);
                assertFalse(nativeMove(resolver, 150, start, 90 * sign, 7, camera.pose().y()).moved());

                var frame = camera.moveFrame(0, -image * sign, camera.pose().generation(), 1300, 1310);
                resolver.frameShift(0, -image * sign);
                assertTrue(camera.finishFrame(frame.generation(), true));
                var resumed = nativeMove(resolver, 1600, start + 540 * sign, 360 * sign, 7, camera.pose().y());
                assertEquals((image - 360) * sign, resumed.dy);
                assertFalse(resumed.allowPrediction);
                camera.move(0, resumed.dy, null, 1600, 1610);
                var reverse = nativeMove(resolver, 1720, start, -260 * sign, 7, camera.pose().y());
                camera.move(0, reverse.dy, null, 1720, 1730);
                assertEquals(200L * sign, camera.pose().y());
            }
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 28)
    public void missingPositionCannotBridgeAnUnverifiedOwnerOrCreateAnOrigin() {
        for (long gapDocument : new long[]{-1, 8}) {
            var resolver = new AccessibilityScrollMotionResolver();
            nativeMove(resolver, 100, 2820, 200, 7, 0);
            assertEquals(-180, nativeMove(resolver, 200, -1, 180, gapDocument, 200).dy);
            assertEquals(-60, nativeMove(resolver, 300, 540, 60, 7, 380).dy);
        }
        var fresh = new AccessibilityScrollMotionResolver();
        assertEquals(-180, nativeMove(fresh, 100, -1, 180, 7, 0).dy);
        assertEquals(-60, nativeMove(fresh, 200, 540, 60, 7, 180).dy);
    }

    @Test public void ownerBoundariesAndOversizedGapsCannotCarryAnOldOrigin() {
        var resolver = new AccessibilityScrollMotionResolver();
        nativeMove(resolver, 100, 1400, 150, 7, 0);
        assertEquals(-30, nativeMove(resolver, 200, 450, 30, 8, 150).dy);
        assertEquals(-40, nativeMove(resolver, 300, 920, 40, -1, 180).dy);
        assertEquals(-50, nativeMove(resolver, 400, 1260, 50, 8, 220).dy);
        assertTrue(nativeMove(resolver, 500, 6000, 55, 8, 270)
                == AccessibilityScrollMotionResolver.Motion.DISCONTINUITY);
        assertEquals(20, nativeMove(resolver, 600, 5800, -20, 8, 0).dy);
    }

    private static AccessibilityScrollMotionResolver.Motion nativeMove(
            AccessibilityScrollMotionResolver resolver, long time, int y, int delta,
            long document, long camera) {
        AccessibilityEvent event = scrollEvent();
        try {
            event.setClassName("android.widget.ScrollView");
            event.setEventTime(time);
            event.setScrollX(0);
            event.setMaxScrollX(0);
            event.setScrollY(y);
            event.setMaxScrollY(6400);
            event.setScrollDeltaY(delta);
            return resolver.resolve(event, 720, 1600, "native", document, camera);
        } finally {
            event.recycle();
        }
    }

    private static AccessibilityEvent scrollEvent() {
        AccessibilityEvent event = AccessibilityEvent.obtain(
                AccessibilityEvent.TYPE_VIEW_SCROLLED);
        event.setPackageName("com.example.feed");
        event.setClassName("androidx.recyclerview.widget.RecyclerView");
        return event;
    }
}
