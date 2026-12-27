package com.subhub.app.censor.android;

import android.content.Intent;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.Assert.*;

/** Injected platform samples verify fences; these cases do not claim an actual display transition. */
@RunWith(AndroidJUnit4.class)
public final class CensorScreenStateAndroidTest {
    @Test public void eventRefreshReadsOnceAndCannotAuthorizeLaterWork() {
        int[] reads = {0};
        CensorScreenState screen = new CensorScreenState(() -> ++reads[0] <= 2);
        long initial = screen.generation();
        assertTrue(screen.refreshAndCheckEligibility(null));
        assertEquals(2, reads[0]);
        assertFalse(screen.isCurrent(initial));
        assertEquals(3, reads[0]);
        assertFalse(screen.refreshAndCheckEligibility(Intent.ACTION_SCREEN_OFF));
        assertEquals(3, reads[0]);
        assertFalse(screen.refreshAndCheckEligibility(Intent.ACTION_SCREEN_ON));
        assertEquals(4, reads[0]);
    }

    @Test public void startupOffAndWakeLockedCannotAdmitUntilFreshUnlockedSample() {
        AtomicBoolean usable = new AtomicBoolean();
        CensorScreenState screen = new CensorScreenState(usable::get);
        assertFalse(screen.eligible()); long initial = screen.generation();
        screen.refresh(Intent.ACTION_SCREEN_OFF);
        screen.refresh(Intent.ACTION_SCREEN_ON);
        assertFalse(screen.eligible()); assertFalse(screen.isCurrent(initial));
        screen.refresh(Intent.ACTION_USER_PRESENT);
        assertFalse(screen.eligible());
        usable.set(true); screen.refresh(Intent.ACTION_USER_PRESENT);
        assertTrue(screen.eligible()); assertFalse(screen.isCurrent(initial));
    }

    @Test public void offImmediatelyFencesEvenAnOldInteractivePlatformSampleAndRapidWake() {
        CensorScreenState screen = new CensorScreenState(() -> true);
        long before = screen.generation();
        screen.refresh(Intent.ACTION_SCREEN_OFF);
        assertFalse(screen.eligible()); screen.refresh(null); assertFalse(screen.eligible());
        screen.refresh(Intent.ACTION_SCREEN_ON);
        assertTrue(screen.eligible()); assertFalse(screen.isCurrent(before));
    }

    @Test public void sampledLockIsLatchedAndOldStampCannotReviveWithoutRefresh() {
        AtomicBoolean usable = new AtomicBoolean(true);
        CensorScreenState screen = new CensorScreenState(usable::get);
        long before = screen.generation(); usable.set(false);
        assertFalse(screen.isCurrent(before));
        usable.set(true); assertFalse(screen.eligible()); assertFalse(screen.isCurrent(before));
        screen.refresh(null); assertTrue(screen.eligible()); assertFalse(screen.isCurrent(before));
    }

    @Test public void commitDoesNotWaitForRefreshOrReuseRevokedGeneration() throws Exception {
        CountDownLatch started = new CountDownLatch(1), resume = new CountDownLatch(1);
        AtomicBoolean hold = new AtomicBoolean();
        CensorScreenState screen = new CensorScreenState(() -> {
            if (hold.compareAndSet(true, false)) {
                started.countDown();
                try { assertTrue(resume.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException stopped) { throw new AssertionError(stopped); }
            }
            return true;
        });
        long before = screen.generation();
        assertTrue(screen.isCurrent(before));
        assertTrue(screen.acceptsSample(before));
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            hold.set(true);
            Future<Boolean> refresh = workers.submit(() -> screen.refresh(null));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            assertFalse(workers.submit(() -> screen.acceptsSample(before)).get(2, TimeUnit.SECONDS));
            assertFalse(screen.acceptsSample(-1L));
            resume.countDown();
            assertFalse(refresh.get(2, TimeUnit.SECONDS));
            assertTrue(screen.acceptsSample(before));
            screen.refresh(Intent.ACTION_SCREEN_OFF);
            assertFalse(screen.acceptsSample(screen.generation()));
            screen.refresh(Intent.ACTION_SCREEN_ON);
            assertFalse(screen.acceptsSample(before));
        } finally {
            resume.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void delayedPositiveCannotOutliveOffAndWake() throws Exception {
        checkPendingRead(true, true);
    }

    @Test public void delayedNegativeCannotRevokeNewWake() throws Exception {
        checkPendingRead(false, true);
    }

    @Test public void concurrentLockRevokesDelayedPositiveWithoutWaiting() throws Exception {
        checkPendingRead(true, false);
    }

    @Test public void delayedEligibilityCannotHoldOffOrReviveAfterWake() throws Exception {
        checkPendingRead(true, true, true);
        checkPendingRead(false, true, true);
    }

    @Test public void delayedEligibilityCannotOutliveConcurrentLock() throws Exception {
        checkPendingRead(true, false, true);
    }

    private static void checkPendingRead(boolean lateResult, boolean wake) throws Exception {
        checkPendingRead(lateResult, wake, false);
    }

    private static void checkPendingRead(boolean lateResult, boolean wake, boolean unstamped) throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean hold = new AtomicBoolean(), usable = new AtomicBoolean(true);
        CensorScreenState screen = new CensorScreenState(() -> {
            if (!hold.compareAndSet(true, false)) return usable.get();
            started.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Reader timed out");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return false;
            }
            return lateResult;
        });
        long old = screen.generation();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            hold.set(true);
            Future<Boolean> pending = workers.submit(() -> unstamped ? screen.eligible() : screen.isCurrent(old));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            Future<?> change = workers.submit(() -> {
                if (wake) {
                    screen.refresh(Intent.ACTION_SCREEN_OFF);
                    assertFalse(screen.eligible());
                    screen.refresh(Intent.ACTION_SCREEN_ON);
                } else {
                    usable.set(false);
                    assertFalse(screen.isCurrent(old));
                    usable.set(true);
                }
            });
            change.get(5, TimeUnit.SECONDS);
            long current = screen.generation();
            assertNotEquals(old, current);
            release.countDown();
            assertFalse(pending.get(5, TimeUnit.SECONDS));
            assertEquals(current, screen.generation());
            assertEquals(wake, screen.isCurrent(current));
            assertFalse(screen.isCurrent(old));
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void unavailablePlatformFailsClosed() {
        AtomicBoolean available = new AtomicBoolean(true);
        CensorScreenState screen = new CensorScreenState(() -> {
            if (!available.get()) throw new IllegalStateException("Unavailable platform");
            return true;
        });
        available.set(false);
        assertFalse(screen.eligible());
        assertTrue(screen.needsReconciliation());
        screen.refresh(Intent.ACTION_SCREEN_OFF);
        assertFalse(screen.eligible());
        assertFalse(screen.needsReconciliation());
        screen.refresh(Intent.ACTION_SCREEN_ON);
        assertFalse(screen.eligible());
        assertTrue(screen.needsReconciliation());
        available.set(true);
        screen.refresh(null);
        assertTrue(screen.eligible());
        assertFalse(screen.needsReconciliation());
    }
}
