package com.subhub.app.service;

import org.junit.Test;

import static com.subhub.app.service.NativeTextDemand.Scan.*;
import static org.junit.Assert.*;

public final class NativeTextDemandTest {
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
}
