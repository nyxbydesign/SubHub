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

    @Test public void lateMotionCannotRewriteTheGenerationThatAdmittedAFixedFrame() {
        for (long effective : new long[]{104, 110, 111}) {
            var camera = new CaptureCamera();
            var request = new CaptureCamera.Request(1, 2, 4, 100, camera.pose());
            var time = CaptureTimeReference.accessibility(true, 100, 110, 113);
            var admitted = camera.resolve(request, time);
            var key = new SceneKey(1, 2, admitted.motionGeneration, time.reportedUptimeMillis);
            var fixed = new Scene(key, Mode.SINGLE_PASS, false, 380, false);
            var moving = new Scene(key, Mode.ACTIVE_FAST, false, 380, true);
            assertTrue(fixed.acceptsMotion(camera.pose().generation()));
            var current = camera.move(0, -230, null, effective, 120);
            var replay = camera.align(request, time, false);
            assertEquals(effective <= 110 ? 230 : 0, replay.source().scrollY);
            assertFalse(fixed.acceptsMotion(current.generation()));
            assertTrue(moving.acceptsMotion(current.generation()));
        }
    }

    @Test public void singlePassAndSplitFramesShareOnePresentationOrder() {
        var first = scene(4, 1, Mode.SINGLE_PASS, false);
        var next = active(2);
        assertEquals(COMMITTED, owner.submitCompletedFast(first));
        assertTrue(owner.markReady(first));
        assertEquals(COMMITTED, owner.submitCompletedFast(next));
        assertTrue(owner.canPresent(first, false, false));
        assertTrue(owner.markReady(next));
        assertFalse(owner.canPresent(first, false, false));
        assertEquals(DROPPED_STALE, owner.submitCompletedFast(scene(4, 1, Mode.SINGLE_PASS, false)));
        assertTrue(owner.canPresent(next, true, false));
    }

    @Test public void onlyDisplayReadyResultsReplaceAvailablePresentation() {
        var first = active(100);
        var next = scene(4, 101, Mode.SETTLED_FAST_ONLY, true);
        assertNull(owner.currentKey());
        assertFalse(owner.canPresent(first, false, false));
        assertEquals(COMMITTED, owner.submitCompletedFast(first));
        assertEquals(first.key, owner.currentKey());
        assertTrue(owner.isCurrentCompletion(first));
        assertFalse(owner.canPresent(first, false, false));
        assertTrue(owner.markReady(first));
        assertTrue(owner.canPresent(first, false, false));
        assertFalse(owner.canPresent(next, false, false));
        assertEquals(COMMITTED, owner.submitCompletedFast(next));
        assertFalse(owner.isCurrentCompletion(first));
        assertTrue(owner.canPresent(first, false, false));
        assertFalse(owner.canPresent(next, false, false));
        assertTrue(owner.markReady(next));
        assertFalse(owner.markReady(next));
        assertTrue(first.cancelled());
        assertFalse(owner.canPresent(first, false, false));
        assertTrue(owner.canPresent(next, false, false));
    }

    @Test public void replacementOfQueuedFrameCannotRevokeCurrentOrPublishLater() {
        var live = active(1);
        var discarded = active(2);
        owner.submitCompletedFast(live);
        assertTrue(owner.markReady(live));
        owner.invalidate(discarded);
        assertEquals(DROPPED_CLOSED, owner.submitCompletedFast(discarded));
        assertTrue(owner.canPresent(live, false, false));
    }

    @Test public void sameKeyDoesNotGrantPresentationOrRevocationRights() {
        var live = active(110);
        var duplicate = active(110);
        assertEquals(COMMITTED, owner.submitCompletedFast(live));
        assertFalse(owner.markReady(duplicate));
        assertTrue(owner.markReady(live));
        assertEquals(DROPPED_DUPLICATE, owner.submitCompletedFast(duplicate));
        assertEquals(DROPPED_DUPLICATE, owner.submitCompletedFast(live));
        assertFalse(owner.canPresent(duplicate, false, false));
        owner.invalidate(duplicate);
        assertTrue(owner.canPresent(live, false, false));
        assertEquals(DROPPED_STALE, owner.submitCompletedFast(active(109)));
        var changed = new Scene(new SceneKey(4, 110, 8, 1001), Mode.ACTIVE_FAST, false, 1281, true);
        assertEquals(DROPPED_STALE, owner.submitCompletedFast(changed));
        assertTrue(owner.canPresent(live, false, false));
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
        assertTrue(owner.markReady(restart));
        assertTrue(owner.canPresent(restart, false, false));
        assertEquals("5:1:7:1000", restart.key.toString());
    }

    @Test public void motionOnlyRetainsReprojectableResultsAcrossReversals() {
        long sequence = 0;
        for (Mode mode : Mode.values()) {
            var live = scene(1, ++sequence, mode, true);
            assertEquals(COMMITTED, owner.submitCompletedFast(live));
            assertTrue(owner.markReady(live));
            for (int i = 0; i < 8; i++) assertNull(owner.invalidateForMotion());
            assertTrue(owner.canPresent(live, false, false));
            var fixed = scene(1, ++sequence, mode, false);
            owner.submitCompletedFast(fixed);
            assertSame(fixed.key, owner.invalidateForMotion());
            assertFalse(owner.canPresent(fixed, false, false));
            assertFalse(owner.markReady(fixed));
            assertTrue(owner.canPresent(live, false, false));
            assertNull(owner.invalidateForMotion());
        }
    }

    @Test public void overtakenFrameCannotEraseEarlierCoverageAfterTheCameraMoves() {
        var queued = active(1);
        var aligning = active(2);
        owner.submitCompletedFast(queued);
        assertTrue(owner.markReady(queued));
        assertTrue(owner.canPresent(queued, true, true));
        owner.submitCompletedFast(aligning);
        assertTrue(owner.canPresent(queued, false, true));
        assertTrue(owner.canPresent(queued, true, false));
        assertFalse(owner.canPresent(queued, true, true));
        assertTrue(owner.markReady(aligning));
        assertFalse(owner.canPresent(queued, false, false));
        assertTrue(owner.canPresent(aligning, true, true));
    }

    @Test public void failedAlignmentKeepsReadyFrameButCannotResurrectAnOlderCompletion() {
        var ready = active(1);
        var failed = active(2);
        owner.submitCompletedFast(ready);
        assertTrue(owner.markReady(ready));
        owner.submitCompletedFast(failed);
        owner.invalidate(failed);
        assertFalse(owner.markReady(failed));
        assertEquals(DROPPED_STALE, owner.submitCompletedFast(active(1)));
        assertTrue(owner.canPresent(ready, false, false));
        assertSame(ready.key, owner.invalidateCurrent());
        assertFalse(owner.canPresent(ready, false, false));
        assertNull(owner.invalidateCurrent());
    }

    @Test public void motionRetiresOnlyFixedScenesAndNavigationRetiresBothStages() {
        var fixed = scene(4, 1, Mode.SETTLED_FAST_ONLY, false);
        var moving = active(2);
        owner.submitCompletedFast(fixed);
        assertTrue(owner.markReady(fixed));
        owner.submitCompletedFast(moving);
        assertSame(fixed.key, owner.invalidateForMotion());
        assertFalse(owner.canPresent(fixed, false, false));
        assertTrue(owner.markReady(moving));
        var pending = active(3);
        owner.submitCompletedFast(pending);
        assertSame(pending.key, owner.invalidateCurrent());
        assertFalse(owner.markReady(pending));
        assertFalse(owner.canPresent(moving, false, false));
        assertTrue(moving.cancelled());
    }

    @Test public void epochChangeRetiresReadyEvenWithAnInterveningCompletion() {
        var ready = active(1);
        owner.submitCompletedFast(ready);
        assertTrue(owner.markReady(ready));
        var second = active(2);
        owner.submitCompletedFast(second);
        var restart = scene(5, 1, Mode.ACTIVE_FAST, true);
        assertEquals(COMMITTED, owner.submitCompletedFast(restart));
        assertTrue(second.cancelled());
        assertTrue(ready.cancelled());
        assertFalse(owner.canPresent(ready, false, false));
        assertTrue(owner.markReady(restart));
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
            assertFalse(owner.markReady(older));
            assertTrue(owner.markReady(newer));
            assertFalse(owner.canPresent(older, false, false));
            assertTrue(owner.canPresent(newer, false, false));
        } finally {
            workers.shutdownNow();
        }
    }
}
