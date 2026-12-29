package com.subhub.app.service;

import org.junit.Test;

import static com.subhub.app.service.NativeTextDemand.Scan.*;
import static org.junit.Assert.*;

public final class NativeTextDemandTest {
    @Test public void onlyTheSelectedApplicationWindowCanSupplyNativeText() {
        assertTrue(NativeTextDemand.ownsRoot("chat", 0, new StringBuilder("chat"), 0));
        assertFalse(NativeTextDemand.ownsRoot("chat", 7, "chat", 8));
        assertFalse(NativeTextDemand.ownsRoot("chat", 7, "overlay", 7));
        assertFalse(NativeTextDemand.ownsRoot("chat", -1, "chat", -1));
        assertFalse(NativeTextDemand.ownsRoot("chat", 7, null, 7));
        assertFalse(NativeTextDemand.ownsRoot("", 7, "", 7));
    }

    @Test public void contentDeadlineSurvivesTimerDeliveryAndAQueuedWorker() {
        NativeTextDemand demand = new NativeTextDemand();
        assertEquals(80L, demand.contentChanged(10_000L));
        for (long now = 10_010L; now < 10_500L; now += 10L) {
            assertEquals(Math.min(80L, 10_500L - now), demand.contentChanged(now));
            assertNull(demand.take(now));
        }
        assertEquals(0L, demand.delay(10_500L));
        assertEquals(0L, demand.contentChanged(10_520L));
        assertEquals(FRESH, demand.take(10_521L));
        assertEquals(10_520L, demand.lastContentChange());
        assertNull(demand.take(10_522L));

        assertEquals(80L, demand.contentChanged(10_530L));
        assertNull(demand.take(10_609L));
        assertEquals(FRESH, demand.take(10_610L));
    }

    @Test public void contentSupersedesRootRetryAndResetDropsTheOldDeadline() {
        NativeTextDemand demand = new NativeTextDemand();
        demand.missingRoot(demand.take(1), 200);
        assertEquals(80L, demand.contentChanged(10));
        assertEquals(FRESH, demand.take(90));
        demand.contentChanged(100);
        demand.resetContent();
        assertEquals(0L, demand.lastContentChange());
        assertEquals(0L, demand.delay(110));
        assertEquals(80L, demand.contentChanged(590));
        assertNull(demand.take(600));
        assertEquals(FRESH, demand.take(690));
    }

    @Test public void oneMissingRootKeepsDemandWithoutAnotherEvent() {
        NativeTextDemand demand = new NativeTextDemand();
        demand.missingRoot(demand.take(10), 130);
        assertTrue(demand.pending());
        assertEquals(120, demand.delay(10));
        assertNull(demand.take(129));
        assertEquals(ROOT_RETRY, demand.take(130));
        assertFalse(demand.pending());
    }

    @Test public void repeatedMissingRootCannotPollForever() {
        NativeTextDemand demand = new NativeTextDemand();
        demand.missingRoot(demand.take(10), 130);
        demand.missingRoot(demand.take(130), 250);
        assertFalse(demand.pending());
        assertNull(demand.take(250));
        demand.request();
        assertEquals(FRESH, demand.take(251));
    }

    @Test public void replacementWinsOnEitherSideOfMissingRoot() {
        for (boolean before : new boolean[]{true, false}) {
            NativeTextDemand demand = new NativeTextDemand();
            NativeTextDemand.Scan old = demand.take(0);
            if (before) demand.request();
            demand.missingRoot(old, 120);
            if (!before) demand.request();
            assertEquals(0, demand.delay(1));
            assertEquals(FRESH, demand.take(1));
            assertNull(demand.take(120));
        }
    }

    @Test public void scrollDuringConfirmationReplacesOldScanOnceEvenAfterLookupDrains() {
        NativeTextDemand demand = new NativeTextDemand();
        assertEquals(FRESH, demand.take(10));
        assertFalse(demand.scrollInterrupted(7, 7));
        assertFalse(demand.pending());

        // The outstanding count may already be zero when the refreshed node returns.
        assertTrue(demand.scrollInterrupted(7, 8));
        assertTrue(demand.scrollInterrupted(7, 9));
        assertEquals(FRESH, demand.take(11));
        assertFalse(demand.scrollInterrupted(9, 9));
        assertNull(demand.take(12));
    }
}
