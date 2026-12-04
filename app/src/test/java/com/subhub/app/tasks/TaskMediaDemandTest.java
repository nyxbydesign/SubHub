package com.subhub.app.tasks;

import java.util.List;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public final class TaskMediaDemandTest {
    @Test public void visibleDemandIsScopedAndStalledPassiveProbesAreBounded() {
        TaskMediaDemand demand = new TaskMediaDemand();
        assertTrue(demand.view("peer-a", "first", 100));
        assertFalse(demand.view("peer-a", "first", 2_000));
        assertTrue(demand.view("peer-b", "first", 2_000));
        demand.pageStalled("peer-a", "previous-page", 2_100);
        assertFalse(demand.probeAllowed("peer-a", 2_200));
        assertTrue(demand.probeAllowed("peer-b", 2_200));
        assertFalse(demand.view("peer-a", "first", 10_000));
        assertFalse(demand.probeAllowed("peer-a", 10_000));
        assertTrue(demand.view("peer-a", "second", 10_000));
        assertTrue(demand.probeAllowed("peer-a", 10_000));
        assertEquals(List.of("second", "first"), demand.select("peer-a", 10_000).preferred());
        assertEquals("previous-page", demand.select("peer-a", 10_000).after());
        assertEquals(List.of("first"), demand.select("peer-b", 10_000).preferred());
        assertTrue(demand.select("peer-a", 130_000).preferred().isEmpty());
    }

    @Test public void oldInventoryScanCannotRestoreAnAlreadyCompletedDownload() {
        TaskMediaDemand demand = new TaskMediaDemand();
        assertEquals(-1, demand.pending("peer-a"));
        long version = demand.inventoryVersion("peer-a");
        demand.observeInventory("peer-a", version, Set.of("image"));
        assertEquals(1, demand.pending("peer-a"));
        demand.complete("peer-a", "image");
        assertEquals(0, demand.pending("peer-a"));
        demand.observeInventory("peer-a", version, Set.of("image"));
        assertEquals(0, demand.pending("peer-a"));
        demand.invalidateInventory("peer-a");
        assertEquals(-1, demand.pending("peer-a"));
    }

    @Test public void durableProgressRearmsOnlyItsScopeAfterAStall() {
        TaskMediaDemand demand = new TaskMediaDemand();
        demand.pageStalled("peer-a", "previous-page", 2_000);
        demand.pageStalled("peer-b", "other-page", 2_000);
        demand.progress("peer-a", "proof", new TaskMediaDemand.Progress(100, 1_000,
                TaskMediaDemand.Phase.WAITING, 2_001));
        demand.progress("peer-a", "proof", new TaskMediaDemand.Progress(100, 1_000,
                TaskMediaDemand.Phase.RECEIVING, 2_002));
        assertFalse(demand.probeAllowed("peer-a", 2_002));

        demand.progress("peer-a", "proof", new TaskMediaDemand.Progress(200, 1_000,
                TaskMediaDemand.Phase.RECEIVING, 2_003));
        assertTrue(demand.probeAllowed("peer-a", 2_003));
        assertFalse(demand.probeAllowed("peer-b", 2_003));
        assertEquals("previous-page", demand.select("peer-a", 2_003).after());

        demand.pageStalled("peer-a", "previous-page", 2_004);
        demand.complete("peer-a", "proof");
        assertTrue(demand.probeAllowed("peer-a", 2_004));
    }
}
