package com.subhub.app.service;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

public final class FastPriorityInferenceGateTest {
    private final ArrayDeque<Runnable> jobs = new ArrayDeque<>();
    private final List<String> events = new ArrayList<>();
    private final LatestFrameBroker<Integer> frames = new LatestFrameBroker<>(jobs::add,
            (frame, deferred) -> events.add(frame + ":" + deferred),
            (frame, reason) -> events.add(frame + ":" + reason), 1, () -> events.add("idle"));

    @Test public void onlyFreshParkedFramesCanResumeAfterQualityReturns() {
        var scene = new SceneTransactionCoordinator.Scene(
                new SceneTransactionCoordinator.SceneKey(4, 42, 3, 413490),
                SceneTransactionCoordinator.Mode.ACTIVE_FAST, false, 413745, true);
        assertTrue(scene.canResumeAfterQuality(413660));
        assertTrue(scene.canResumeAfterQuality(413745));
        assertFalse(scene.canResumeAfterQuality(413746));
        new SceneTransactionCoordinator().invalidate(scene);
        assertFalse(scene.canResumeAfterQuality(413660));
    }

    @Test public void qualityNeedsEnoughDeadlineSlack() {
        assertFalse(new QualitySchedule.Budget(199, 200, 0).fits());
        assertTrue(new QualitySchedule.Budget(200, 200, 0).fits());
    }

    @Test public void queuedFastFramePreventsQualityFromBarging() {
        assertTrue(frames.submit(1));
        assertNull(frames.tryBorrowIdle());
        assertTrue(frames.busy());
        jobs.remove().run();
        assertFalse(frames.busy());
        assertEquals(List.of("1:false", "1:PROCESSED", "idle"), events);
    }

    @Test public void optionalWorkReturnsLaneToOnlyTheNewestWaitingFrame() {
        var loan = frames.tryBorrowIdle();
        assertNotNull(loan);
        assertTrue(frames.borrowedNanos() >= 0);
        assertNull(frames.tryBorrowIdle());
        assertTrue(frames.submit(1));
        assertTrue(frames.submit(2));
        assertEquals(List.of("1:REPLACED"), events);
        assertTrue(jobs.isEmpty());
        loan.close();
        loan.close();
        assertEquals(-1L, frames.borrowedNanos());
        assertEquals(1, jobs.size());
        assertNull(frames.tryBorrowIdle());
        jobs.remove().run();
        assertEquals(List.of("1:REPLACED", "2:true", "2:PROCESSED", "idle"), events);
        assertFalse(frames.busy());
    }

    @Test public void replacementCannotInheritOverlapPermissionFromAQueuedTurn() {
        var loan = frames.tryBorrowIdle();
        assertTrue(frames.submit(1, true));
        assertTrue(frames.submit(2, false));
        jobs.remove().run();
        assertTrue(frames.hasPending());
        assertTrue(jobs.isEmpty());
        assertEquals(List.of("1:REPLACED"), events);
        loan.close();
        jobs.remove().run();
        assertEquals(List.of("1:REPLACED", "2:true", "2:PROCESSED", "idle"), events);
    }

    @Test public void authorizedSplitHardwareDoesNotWaitBehindAnOldReservation() {
        var loan = frames.tryBorrowIdle();
        assertTrue(frames.submit(1, false));
        assertTrue(frames.submit(2, true));
        jobs.remove().run();
        assertFalse(frames.busy());
        assertNull(frames.tryBorrowIdle());
        loan.close();
        assertEquals(List.of("1:REPLACED", "2:false", "2:PROCESSED", "idle"), events);
        assertTrue(jobs.isEmpty());
    }

    @Test public void resetAndCloseRevokePixelsAndLateReturnsCannotResumeAnotherOwner() {
        var first = frames.tryBorrowIdle();
        frames.submit(1);
        frames.discardPending();
        first.close();
        var second = frames.tryBorrowIdle();
        frames.submit(2);
        first.close();
        assertTrue(jobs.isEmpty());
        frames.close();
        second.close();
        assertFalse(frames.submit(3));
        assertTrue(jobs.isEmpty());
        assertNull(frames.tryBorrowIdle());
        assertEquals(List.of("1:DISCARDED", "2:DISCARDED", "3:REJECTED"), events);
    }

    @Test public void rejectedHandoffDisposesExactlyOnceDespiteLateDelivery() {
        var stopped = new LatestFrameBroker<Integer>(action -> {
            jobs.add(action);
            throw new RejectedExecutionException();
        }, value -> fail(), (value, reason) -> events.add(reason.name()), 1, () -> fail());
        var lease = stopped.tryBorrowIdle();
        stopped.submit(1);
        assertThrows(RejectedExecutionException.class, lease::close);
        jobs.remove().run();
        assertEquals(List.of("REJECTED"), events);
        assertFalse(stopped.busy());
    }

    @Test public void waitingDoesNotOccupyTheModelExecutorOrAllowSimultaneousExclusiveWork() throws Exception {
        var lane = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        var queue = new LatestFrameBroker<Integer>(lane, value -> {
            started.countDown();
            try { finish.await(); }
            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        }, value -> {});
        try {
            var lease = queue.tryBorrowIdle();
            queue.submit(7);
            assertEquals(1L, lane.submit(started::getCount).get(2, TimeUnit.SECONDS).longValue());
            lease.close();
            assertTrue(started.await(2, TimeUnit.SECONDS));
            assertNull(queue.tryBorrowIdle());
            finish.countDown();
            assertFalse(lane.submit(queue::busy).get(2, TimeUnit.SECONDS));
        } finally {
            finish.countDown();
            queue.close();
            lane.shutdownNow();
        }
    }
}
