package com.subhub.app.service;

import static com.subhub.app.service.SceneTransactionCoordinator.*;
import static com.subhub.app.service.SceneTransactionCoordinator.Status.*;
import static org.junit.Assert.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public final class SceneTransactionCoordinatorTest {
    private final SceneTransactionCoordinator owner = new SceneTransactionCoordinator();

    private static Scene scene(long epoch, long sequence, Mode mode, boolean continuous) {
        return new Scene(new SceneKey(epoch, sequence, 7, 1000), mode, true, 1280, continuous);
    }

    private static Scene active(long sequence) {
        return scene(4, sequence, Mode.ACTIVE_FAST, true);
    }

    @Test public void onlyCompletedResultsReplaceAvailablePresentation() {
        var first = active(100);
        var next = scene(4, 101, Mode.SETTLED_FAST_ONLY, true);
        assertNull(owner.currentKey());
        assertFalse(owner.isPresentationCurrent(first));
        assertEquals(COMMITTED, owner.submitCompletedFast(first));
        assertEquals(first.key, owner.currentKey());
        assertTrue(owner.isPresentationCurrent(first));
        assertFalse(owner.isPresentationCurrent(next));
        assertEquals(COMMITTED, owner.submitCompletedFast(next));
        assertTrue(first.cancelled());
        assertFalse(owner.isPresentationCurrent(first));
        assertTrue(owner.isPresentationCurrent(next));
    }

    @Test public void replacementOfQueuedFrameCannotRevokeCurrentOrPublishLater() {
        var live = active(1);
        var discarded = active(2);
        owner.submitCompletedFast(live);
        owner.invalidate(discarded);
        assertEquals(DROPPED_CLOSED, owner.submitCompletedFast(discarded));
        assertTrue(owner.isPresentationCurrent(live));
    }

    @Test public void sameKeyDoesNotGrantPresentationOrRevocationRights() {
        var live = active(110);
        var duplicate = active(110);
        assertEquals(COMMITTED, owner.submitCompletedFast(live));
        assertEquals(DROPPED_DUPLICATE, owner.submitCompletedFast(duplicate));
        assertEquals(DROPPED_DUPLICATE, owner.submitCompletedFast(live));
        assertFalse(owner.isPresentationCurrent(duplicate));
        owner.invalidate(duplicate);
        assertTrue(owner.isPresentationCurrent(live));
        assertEquals(DROPPED_STALE, owner.submitCompletedFast(active(109)));
        var changed = new Scene(new SceneKey(4, 110, 8, 1001), Mode.ACTIVE_FAST, false, 1281, true);
        assertEquals(DROPPED_STALE, owner.submitCompletedFast(changed));
        assertTrue(owner.isPresentationCurrent(live));
    }

    @Test public void invalidationKeepsOrderingAcrossRestart() {
        var old = active(999);
        owner.submitCompletedFast(old);
        assertSame(old.key, owner.invalidateCurrent());
        assertNull(owner.invalidateCurrent());
        assertEquals(DROPPED_CLOSED, owner.submitCompletedFast(active(999)));
        assertEquals(DROPPED_STALE, owner.submitCompletedFast(active(998)));
        var restart = scene(5, 1, Mode.SETTLED_FAST_ONLY, false);
        assertEquals(COMMITTED, owner.submitCompletedFast(restart));
        assertEquals(DROPPED_STALE, owner.submitCompletedFast(active(1000)));
        assertTrue(owner.isPresentationCurrent(restart));
        assertEquals("5:1:7:1000", restart.key.toString());
    }

    @Test public void motionOnlyRetainsReprojectableResultsAcrossReversals() {
        long sequence = 0;
        for (Mode mode : Mode.values()) {
            var live = scene(1, ++sequence, mode, true);
            assertEquals(COMMITTED, owner.submitCompletedFast(live));
            for (int i = 0; i < 8; i++) assertNull(owner.invalidateForMotion());
            assertTrue(owner.isPresentationCurrent(live));
            var fixed = scene(1, ++sequence, mode, false);
            owner.submitCompletedFast(fixed);
            assertSame(fixed.key, owner.invalidateForMotion());
            assertFalse(owner.isPresentationCurrent(fixed));
            assertFalse(owner.isPresentationCurrent(live));
            assertNull(owner.invalidateForMotion());
        }
    }

    @Test public void concurrentCompletionsLeaveOnlyNewestScenePresentable() throws Exception {
        var workers = Executors.newFixedThreadPool(2);
        try {
            var gate = new CountDownLatch(1);
            var older = active(1);
            var newer = active(2);
            var a = workers.submit(() -> { gate.await(); return owner.submitCompletedFast(older); });
            var b = workers.submit(() -> { gate.await(); return owner.submitCompletedFast(newer); });
            gate.countDown();
            var result = a.get(5, TimeUnit.SECONDS);
            assertTrue(result == COMMITTED || result == DROPPED_STALE);
            assertEquals(COMMITTED, b.get(5, TimeUnit.SECONDS));
            assertFalse(owner.isPresentationCurrent(older));
            assertTrue(owner.isPresentationCurrent(newer));
        } finally {
            workers.shutdownNow();
        }
    }
}
