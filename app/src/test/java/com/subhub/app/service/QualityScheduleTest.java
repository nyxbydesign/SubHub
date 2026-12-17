package com.subhub.app.service;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.*;

public final class QualityScheduleTest {
    @Test public void identicalTileKeepsItsNativeTimeBudget() {
        var schedule = new QualitySchedule(() -> 7L);
        schedule.completed(7, 1000, 250);
        schedule.reused(7, 2000);
        schedule.reused(6, 2500);
        assertEquals(250, schedule.budget(2000, 2100).lastDuration());
        assertFalse(schedule.refinementDue(2999, 0, true, false));
        assertTrue(schedule.refinementDue(3000, 0, true, false));
    }

    @Test public void oldDrainCannotReleaseNewOfferWithIdenticalDeadline() {
        var schedule = new QualitySchedule(() -> 3L);
        schedule.reserve(3, 1000);
        var first = schedule.reservation();
        schedule.reserve(3, 1000);
        var second = schedule.reservation();
        assertNotSame(first, second);
        assertEquals(first.until(), second.until());
        schedule.release(first);
        assertSame(second, schedule.reservation());
        schedule.release(second);
        assertEquals(0, schedule.reservation().until());
    }

    @Test public void completionAfterDocumentResetCannotPostponeFreshQuality() {
        var document = new AtomicLong(7);
        var schedule = new QualitySchedule(document::get);
        schedule.completed(7, 1000, 250);
        schedule.reserve(7, 1050);
        document.incrementAndGet();
        schedule.reset();
        schedule.completed(7, 1100, 500);
        schedule.reserve(7, 1110);
        assertEquals(0, schedule.reservation().until());
        assertTrue(schedule.refinementDue(1200, 1000, true, false));
        assertEquals(new QualitySchedule.Budget(134, 160, 0), schedule.budget(1000, 1200));
        schedule.completed(8, 1200, 500);
        schedule.reserve(8, 1250);
        assertFalse(schedule.refinementDue(2199, 1000, true, false));
        assertEquals(new QualitySchedule.Budget(564, 516, 500), schedule.budget(1200, 1250));
    }

    @Test public void motionCancelsReservedTimeButKeepsMeasuredCost() {
        var schedule = new QualitySchedule(() -> 4L);
        schedule.completed(4, 800, 500);
        schedule.reserve(4, 1000);
        var original = schedule.reservation();
        schedule.completed(4, 1100, 40);
        schedule.reserve(4, 1100);
        assertEquals(original.until(), schedule.reservation().until());
        schedule.cancelReservation();
        assertEquals(new QualitySchedule.Budget(34, 140, 40), schedule.budget(1000, 1300));
        schedule.reserve(4, 1400);
        schedule.release(original);
        assertEquals(1700, schedule.reservation().until());
    }
}
