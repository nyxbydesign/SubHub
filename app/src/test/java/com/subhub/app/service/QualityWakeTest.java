package com.subhub.app.service;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public final class QualityWakeTest {
    private final AtomicBoolean scanning = new AtomicBoolean();
    private final List<Task> tasks = new ArrayList<>();
    private long now;
    private int wakes;
    private boolean reject;
    private final QualityWake retry = new QualityWake((action, delay) -> {
        if (reject) throw new RejectedExecutionException();
        Task task = new Task(now + delay, action);
        tasks.add(task);
        return () -> task.cancelled = true;
    }, () -> wakes++, scanning);

    @Test public void activeScanParksRepeatedTriggersUntilReleaseOrExactExpiry() {
        scanning.set(true);
        long expiry = 547_342 + QualityBackfillCoordinator.DEFAULT_MAX_AGE_MS + 1;
        for (long at : new long[]{547_427, 547_479, 547_542, 547_593, 547_633, 547_649,
                547_715, 547_776, 547_833, 548_061}) {
            now = at;
            assertTrue(retry.defer(now, 0, expiry - now));
        }
        assertEquals(1, tasks.size());
        assertEquals(expiry, tasks.get(0).at);
        now = 548_368;
        retry.textFinished();
        assertFalse(scanning.get());
        assertEquals(1, wakes);
        assertFalse(retry.defer(now, 0, expiry - now));
        assertTrue(tasks.get(0).cancelled);
        tasks.get(0).action.run(); // already dispatched before cancellation
        assertEquals(1, wakes);
    }

    @Test public void stalledScanStillReleasesExpiredSourceAndDoesNotWakeItAgain() {
        scanning.set(true);
        assertTrue(retry.defer(now, 48, 120));
        runAt(120);
        assertFalse(retry.defer(now, 0, 0));
        retry.textFinished();
        assertEquals(1, wakes);
    }

    @Test public void earlierRetryReplacesExpiryAndLateCallbackCannotEraseItsSuccessor() {
        assertTrue(retry.defer(now, 1000, 1000));
        now = 10;
        assertTrue(retry.defer(now, 48, 2000));
        assertTrue(tasks.get(0).cancelled);
        tasks.get(0).action.run();
        assertTrue(retry.defer(now, 500, 2000));
        assertEquals(2, tasks.size());
        assertEquals(0, wakes);
        runAt(58);
        assertEquals(1, wakes);
    }

    @Test public void releaseBeforeRegistrationAndRetirementNeverLoseOrReviveWork() {
        scanning.set(true);
        retry.textFinished();
        assertFalse(retry.defer(now, 0, 300));
        scanning.set(true);
        assertTrue(retry.defer(now, 0, 300));
        retry.cancel();
        retry.textFinished();
        tasks.get(0).action.run();
        assertEquals(0, wakes);
        assertTrue(retry.defer(now, 0, Long.MAX_VALUE));
        assertEquals(1, tasks.size());
    }

    @Test public void rejectedReplacementLeavesOriginalDeadlineOwned() {
        assertTrue(retry.defer(now, 500, 100));
        reject = true;
        assertThrows(RejectedExecutionException.class, () -> retry.defer(now, 10, 100));
        runAt(100);
        assertEquals(1, wakes);
    }

    private void runAt(long time) {
        Task next = tasks.stream().filter(t -> !t.cancelled && !t.ran)
                .min(java.util.Comparator.comparingLong(t -> t.at)).orElseThrow(AssertionError::new);
        assertEquals(time, next.at);
        assertTrue(now <= time);
        now = time;
        next.ran = true;
        next.action.run();
    }

    private static final class Task {
        final long at;
        final Runnable action;
        boolean cancelled, ran;
        Task(long at, Runnable action) { this.at = at; this.action = action; }
    }
}
