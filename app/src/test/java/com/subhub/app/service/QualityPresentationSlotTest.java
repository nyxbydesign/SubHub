package com.subhub.app.service;

import static org.junit.Assert.*;
import org.junit.Test;

/** Numeric timelines from Lab109; no page content or pixels. Times are source-clock milliseconds. */
public final class QualityPresentationSlotTest {
    private static QualityPresentationSlot<Object, String> slot() {
        return new QualityPresentationSlot<>(() -> 0L, ignored -> Long.MAX_VALUE,
                (job, delay) -> true, job -> {}, base -> fail("Unexpected wake"));
    }

    private record Source(long captured) {}

    private static final class Timeline {
        final AccessibilityTaskQueues owner = new AccessibilityTaskQueues();
        final java.util.TreeMap<Long, java.util.List<Runnable>> jobs = new java.util.TreeMap<>();
        final java.util.List<String> restored = new java.util.ArrayList<>();
        long now = 1000;
        int scheduled;
        boolean reject;
        final QualityPresentationSlot<Source, String> slot = new QualityPresentationSlot<>(
                () -> now, s -> s.captured() + 2501L, (action, delay) -> {
                    if (reject) return false;
                    scheduled++;
                    return owner.post(relay -> {
                        jobs.computeIfAbsent(now + delay, ignored -> new java.util.ArrayList<>()).add(relay);
                        return true;
                    }, action);
                }, owner::removeCallbacks, restored::add);

        void advance(long target) {
            assertTrue(target >= now);
            while (!jobs.isEmpty() && jobs.firstKey() <= target) {
                var job = jobs.pollFirstEntry();
                now = job.getKey();
                for (Runnable relay : job.getValue()) relay.run();
            }
            now = target;
        }

        void show(Source source, String basis, boolean retain) {
            slot.getAndSet(source);
            assertTrue(slot.acquire(source, retain));
            slot.markDisplayed(source, basis);
        }
    }

    @Test public void pendingReplacementDoesNotRenewDisplayedSourceDuringOutage() {
        var t = new Timeline();
        var old = new Source(1000);
        t.show(old, "old", false);
        t.advance(1400);
        var next = new Source(1400);
        t.slot.getAndSet(next);
        t.advance(3500);
        assertSame(old, t.slot.displayed());
        assertEquals(1, t.owner.outstanding());
        t.advance(3501);
        assertEquals(java.util.List.of("old"), t.restored);
        assertSame(next, t.slot.get());
        assertNull(t.slot.displayed());
        t.advance(3901);
        assertNull(t.slot.get());
        assertEquals(1, t.restored.size());
        assertEquals(0, t.owner.outstanding());
    }

    @Test public void repeatedFramesShareOneWakeAndOnlyRestoreTheLastBasis() {
        var t = new Timeline();
        for (int i = 0; i < 7; i++) {
            t.advance(1000 + i * 350);
            t.show(new Source(t.now), "base" + i, true);
            assertEquals(1, t.owner.outstanding());
        }
        assertEquals(1, t.scheduled);
        t.advance(5600);
        assertTrue(t.restored.isEmpty());
        assertEquals(2, t.scheduled);
        t.advance(5601);
        assertEquals(java.util.List.of("base6"), t.restored);
        assertEquals(0, t.owner.outstanding());
    }

    @Test public void earlierPendingDeadlineCannotEraseDisplayedGeometry() {
        var t = new Timeline();
        t.advance(1600);
        var displayed = new Source(1500);
        t.show(displayed, "display", true);
        t.slot.getAndSet(new Source(1000));
        assertEquals(1, t.owner.outstanding());
        t.advance(3501);
        assertSame(displayed, t.slot.displayed());
        assertNull(t.slot.get());
        assertTrue(t.restored.isEmpty());
        t.advance(4001);
        assertEquals(java.util.List.of("display"), t.restored);
    }

    @Test public void structuralClearReleasesOwnerBeforeDetachedTimerRuns() {
        var t = new Timeline();
        t.show(new Source(1000), "old", true);
        t.slot.getAndSet(null);
        t.slot.clearDisplay();
        t.owner.seal(() -> {});
        assertTrue(t.owner.drained());
        t.advance(8000);
        assertTrue(t.restored.isEmpty());
    }

    @Test public void rejectedReplacementLeavesPreviousDeadlineOwned() {
        var t = new Timeline();
        t.advance(1700);
        var old = new Source(1600);
        t.show(old, "old", true);
        t.reject = true;
        assertThrows(java.util.concurrent.RejectedExecutionException.class,
                () -> t.slot.getAndSet(new Source(1100)));
        assertSame(old, t.slot.get());
        t.advance(4101);
        assertEquals(java.util.List.of("old"), t.restored);
    }

    @Test public void failedRearmCannotStrandUnboundedSupplementalRegions() {
        var t = new Timeline();
        t.show(new Source(1000), "old", true);
        t.advance(1600);
        t.show(new Source(1600), "new", false);
        t.reject = true;
        t.advance(3501);
        assertEquals(java.util.List.of("new"), t.restored);
        assertNull(t.slot.get());
        assertNull(t.slot.displayed());
        assertEquals(0, t.owner.outstanding());
    }

    private static LateQualityPresentationGate.Stamp stamp(long sequence, int window, long motion) {
        return new LateQualityPresentationGate.Stamp(sequence, 1, 2, "", 0, motion,
                0, 0, 1344, 2992, 1344, 2992, window, true, CaptureViewport.FULL);
    }

    private static boolean acquire(QualityPresentationSlot<Object, String> slot, Object source,
            long sequence, long consumerSequence, long capturedAt, long now) {
        return LateQualityPresentationGate.decide(stamp(sequence, 3, 896),
                stamp(consumerSequence, 3, 896), true, capturedAt, now, 2500)
                == LateQualityPresentationGate.Decision.MATCH && slot.acquire(source, true);
    }

    @Test public void allThreeRecordedSecondFastTicksRetainCurrentQuality() {
        // source sequence/capture, first and second fast publication observed uptimes.
        long[][] timeline = {{1169, 348610244, 348611037, 348611354},
                {1177, 348613633, 348614438, 348614822},
                {1180, 348614998, 348615806, 348616157}};
        for (long[] row : timeline) {
            QualityPresentationSlot<Object, String> slot = slot();
            Object quality = new Object();
            slot.getAndSet(quality);
            assertTrue(acquire(slot, quality, row[0], row[0] + 1, row[1], row[2]));
            assertTrue(acquire(slot, quality, row[0], row[0] + 2, row[1], row[3]));
            assertSame(quality, slot.get());
        }
    }

    private static LateQualityPresentationGate.Stamp keyed(long sequence, long generation, long y) {
        return new LateQualityPresentationGate.Stamp(sequence, 1, 2, "feed", 9, generation,
                0, y, 1344, 2856, 1344, 2992, 3, false, CaptureViewport.FULL);
    }

    @Test public void heldKeyedHandoffCannotPublishAfterReversalOrOutage() {
        var slot = slot();
        Object quality = new Object();
        slot.getAndSet(quality);
        Object held = slot.get();
        var source = keyed(79, 142, 8637);
        var next = keyed(80, 142, 8637);
        assertEquals(LateQualityPresentationGate.Decision.MATCH,
                LateQualityPresentationGate.decide(source, next, true, 1000, 1100, 2500));
        for (var moved : new LateQualityPresentationGate.Stamp[]{
                keyed(80, 143, 8800), keyed(81, 144, 8637), keyed(82, 142, 8638)}) {
            assertEquals(LateQualityPresentationGate.Decision.STALE,
                    LateQualityPresentationGate.decide(source, moved, true, 1000, 1200, 2500));
        }
        assertEquals(LateQualityPresentationGate.Decision.STALE,
                LateQualityPresentationGate.decide(source, next, false, 1000, 1200, 2500));
        assertEquals(LateQualityPresentationGate.Decision.STALE,
                LateQualityPresentationGate.decide(source, next, true, 1000, 6005, 2500));
        slot.getAndSet(null);
        assertFalse(slot.acquire(held, false));
        assertNull(slot.displayed());
    }

    @Test public void keyedExpiryRetiresOnlyItsOwnDisplayWhenThereIsNoNextScreenshot() {
        var slot = slot();
        Object first = new Object(), later = new Object();
        slot.getAndSet(first);
        assertTrue(slot.acquire(first, false));
        slot.markDisplayed(first, "first basis");
        assertNull(slot.get());
        assertSame(first, slot.displayed());
        slot.getAndSet(later);
        assertEquals("first basis", slot.expire(first));
        assertNull(slot.displayed());
        assertSame(later, slot.get());
        assertTrue(slot.acquire(later, false));
        slot.markDisplayed(later, "later basis");
        assertNull(slot.expire(first));
        assertEquals("later basis", slot.basis());
        assertSame(later, slot.displayed());
    }

    @Test public void worldCacheHandoffIsStillSingleUse() {
        QualityPresentationSlot<Object, String> slot = slot();
        Object quality = new Object();
        slot.getAndSet(quality);
        assertTrue(slot.acquire(quality, false));
        assertNull(slot.get());
        assertFalse(slot.acquire(quality, false));
    }

    @Test public void replacementIncludingEmptyEvidenceInvalidatesQueuedReaders() {
        QualityPresentationSlot<Object, String> slot = slot();
        Object old = new Object(), empty = new Object();
        slot.getAndSet(old);
        assertTrue(slot.acquire(old, true));
        assertSame(old, slot.getAndSet(empty));
        assertFalse(slot.acquire(old, true));
        assertFalse(slot.compareAndSet(old, null)); // delayed old expiry cannot erase new evidence
        assertSame(empty, slot.get());
    }

    @Test public void clearInvalidatesAnAlreadyAcquiredReader() {
        QualityPresentationSlot<Object, String> slot = slot();
        Object old = new Object();
        slot.getAndSet(old);
        assertTrue(slot.acquire(old, true));
        slot.getAndSet(null);
        assertFalse(slot.acquire(old, true));
    }

    @Test public void expiryRemovesOldDisplayEvenWhenNewPendingResultNeverPublishes() {
        QualityPresentationSlot<Object, String> slot = slot();
        Object old = new Object(), newer = new Object();
        slot.getAndSet(old);
        slot.markDisplayed(old, "old basis");
        slot.getAndSet(newer);
        assertFalse(slot.compareAndSet(old, null));
        assertEquals("old basis", slot.expire(old));
        assertSame(newer, slot.get());
        assertNull(slot.expire(old));
    }

    @Test public void oldExpiryCannotEraseANewerDisplay() {
        QualityPresentationSlot<Object, String> slot = slot();
        Object old = new Object(), newer = new Object();
        slot.markDisplayed(old, "old basis");
        slot.markDisplayed(newer, "newer basis");
        assertNull(slot.expire(old));
        assertEquals("newer basis", slot.expire(newer));
    }

    @Test public void expiryStillRemovesDisplayAfterWorkerDiscardsExpiredPendingSource() {
        QualityPresentationSlot<Object, String> slot = slot();
        Object old = new Object();
        slot.getAndSet(old);
        slot.markDisplayed(old, "old basis");
        assertTrue(slot.compareAndSet(old, null));
        assertEquals("old basis", slot.expire(old));
    }

    @Test public void cacheReentryReleasesBothDisplayReferencesWithoutConsumingTheNextSource() {
        var slot = slot();
        Object old = new Object(), next = new Object();
        slot.markDisplayed(old, "before scroll");
        slot.getAndSet(next);
        slot.clearDisplay();
        assertNull(slot.displayed());
        assertNull(slot.basis());
        assertNull(slot.expire(old));
        assertSame(next, slot.get());
    }

    @Test public void pendingExpiryCannotTakeTheCurrentFastOnlyBasis() {
        var slot = slot();
        Object pending = new Object();
        slot.markDisplayed(null, "current fast");
        slot.getAndSet(pending);
        assertNull(slot.expire(pending));
        assertNull(slot.get());
        assertEquals("current fast", slot.basis());
        slot.clearDisplay();
        assertNull(slot.basis());
    }

    @Test public void repeatedReadsNeverRenewCaptureAge() {
        QualityPresentationSlot<Object, String> slot = slot();
        Object quality = new Object();
        slot.getAndSet(quality);
        for (long now : new long[]{1200, 1500, 2000, 3000, 3500}) {
            assertTrue(acquire(slot, quality, 10, 11, 1000, now));
        }
        assertFalse(acquire(slot, quality, 10, 12, 1000, 3501));
    }

    @Test public void publicationFenceRejectsMotionWindowPhaseClockAndExpiryChanges() {
        LateQualityPresentationGate.Stamp source = stamp(10, 3, 896);
        for (LateQualityPresentationGate.Stamp consumer : new LateQualityPresentationGate.Stamp[]{
                stamp(11, 4, 896), stamp(11, 3, 897)}) {
            assertEquals(LateQualityPresentationGate.Decision.STALE,
                    LateQualityPresentationGate.decide(source, consumer, true, 1000, 1200, 2500));
        }
        assertEquals(LateQualityPresentationGate.Decision.STALE,
                LateQualityPresentationGate.decide(source, stamp(11, 3, 896), false, 1000, 1200, 2500));
        assertEquals(LateQualityPresentationGate.Decision.STALE,
                LateQualityPresentationGate.decide(source, stamp(11, 3, 896), true, 1000, 999, 2500));
        assertEquals(LateQualityPresentationGate.Decision.STALE,
                LateQualityPresentationGate.decide(source, stamp(11, 3, 896), true, 1000, 3501, 2500));
    }
}
