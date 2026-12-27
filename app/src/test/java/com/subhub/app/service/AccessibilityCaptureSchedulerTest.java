package com.subhub.app.service;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.Assert.*;

public final class AccessibilityCaptureSchedulerTest {
    @Test public void passiveAndRetiredRequestsCannotAdoptTheNextActivation() {
        for (boolean crossedCapture : new boolean[]{false, true}) {
            var capture = new java.util.ArrayDeque<Runnable>();
            var inference = new java.util.ArrayDeque<Runnable>();
            var owners = new ArrayList<CaptureEpoch.Startup>();
            CaptureEpoch epoch = new CaptureEpoch();
            epoch.enqueueStartup(capture::add, inference::add, () -> {
                fail("Stale passive work reached the screen service");
                return true;
            }, owners::add);
            if (crossedCapture) capture.remove().run();
            epoch.beginActivation();
            epoch.enqueueStartup(capture::add, inference::add, () -> {
                fail("Retired activation reached the screen service");
                return true;
            }, owners::add);
            while (!capture.isEmpty()) capture.remove().run();
            epoch.endActivation();
            epoch.beginActivation();
            var active = epoch.startup();
            epoch.enqueueStartup(capture::add, inference::add, () -> true, owners::add);
            epoch.invalidate(); // Switching between selected apps only retires the pixels.
            capture.remove().run();
            while (!inference.isEmpty()) inference.remove().run();
            assertEquals(List.of(active), owners);
        }
    }

    @Test public void screenRevocationAndRestartDuringLookupCannotConsumeTheNewWake() {
        var capture = new java.util.ArrayDeque<Runnable>();
        var inference = new java.util.ArrayDeque<Runnable>();
        CaptureEpoch epoch = new CaptureEpoch();
        Harness h = new Harness();
        epoch.beginActivation();
        epoch.enqueueStartup(capture::add, inference::add, () -> false,
                ignored -> fail("Retired screen generation initialized"));
        epoch.enqueueStartup(capture::add, inference::add, () -> {
            epoch.endActivation();
            epoch.beginActivation();
            epoch.enqueueStartup(capture::add, inference::add, () -> true, owner -> {
                assertTrue(epoch.ownsStartup(owner));
                assertTrue(h.scheduler.startIfInactive());
            });
            return true;
        }, ignored -> fail("A late unlocked sample admitted stale work"));
        capture.remove().run();
        capture.remove().run();
        inference.remove().run();
        inference.remove().run();
        assertEquals(0, h.admissions);
        capture.remove().run();
        inference.remove().run();
        h.runAt(0);
        assertEquals(1, h.admissions);
    }

    @Test public void onlySuccessfulHandoffCanDelayAnotherEligibleScreenshot() {
        for (long interval : new long[]{180, 240, 300}) {
            for (boolean accepted : new boolean[]{true, false}) {
                Harness h = new Harness();
                h.scheduler.start();
                h.runAt(0);
                long first = h.dispatch();
                h.scheduler.dispatchReturned(first, 4);
                h.advance(200);
                assertTrue(h.scheduler.inferenceDue(first, h.now, interval));
                assertTrue(h.scheduler.beginInference(first, h.now, interval));
                assertFalse(h.scheduler.beginInference(first, h.now, interval));
                h.advance(280);
                if (accepted) h.scheduler.inferenceSubmitted(first, false);
                assertTrue(h.scheduler.finish(first, h.now));
                assertEquals(338, h.pendingAt());
                h.runAt(338);
                long next = h.dispatch();
                h.scheduler.inferenceSubmitted(first, true);
                h.advance(360);
                assertEquals(!accepted, h.scheduler.inferenceDue(next, h.now, interval));
                assertEquals(!accepted, h.scheduler.beginInference(next, h.now, interval));
                if (accepted) {
                    // Preserve spacing from sampling, even after slow preparation.
                    h.advance(200 + interval);
                    assertTrue(h.scheduler.beginInference(next, h.now, interval));
                }
            }
        }
    }

    @Test public void resetCannotLetAnOldCompletionThrottleTheFirstNewImage() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long old = h.dispatch();
        h.advance(330);
        assertTrue(h.scheduler.beginInference(old, h.now, 240));
        h.scheduler.resetScene();
        h.scheduler.inferenceSubmitted(old, true);
        assertEquals(0, h.scheduler.acquire(334));
        h.advance(400);
        assertTrue(h.scheduler.finish(old, h.now));
        h.runAt(400);
        long fresh = h.dispatch();
        assertTrue(h.scheduler.beginInference(fresh, h.now, 240));
    }

    @Test public void aLookupCannotStartInferenceOrClaimASecondDispatch() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long id = h.scheduler.acquire(0);
        assertFalse(h.scheduler.beginInference(id, 0, 240));
        assertTrue(h.scheduler.dispatched(id, 0));
        h.advance(400);
        assertFalse(h.scheduler.dispatched(id, h.now));
        assertTrue(h.scheduler.beginInference(id, h.now, 240));
        h.scheduler.inferenceSubmitted(id, false);
        assertFalse(h.scheduler.beginInference(id, 800, 240));
    }

    @Test public void lateMotionCannotBeConsumedByAnOlderSettledFrame() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        h.scheduler.requestSettledFrame();
        long first = h.dispatch();
        assertTrue(h.scheduler.beginInference(first, h.now, 240));
        h.scheduler.requestSettledFrame();
        h.scheduler.inferenceSubmitted(first, true);
        assertTrue(h.scheduler.needsSettledFrame());
        assertTrue(h.scheduler.finish(first, 0));
        h.runAt(334);
        long next = h.dispatch();
        assertTrue(h.scheduler.beginInference(next, h.now, 240));
        h.scheduler.inferenceSubmitted(first, true);
        assertTrue(h.scheduler.needsSettledFrame());
        h.scheduler.inferenceSubmitted(next, true);
        assertFalse(h.scheduler.needsSettledFrame());
    }

    @Test public void refusedFrameAndStoppedSessionLeaveFreshDemandIntact() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        h.scheduler.requestSettledFrame();
        long rejected = h.dispatch();
        assertTrue(h.scheduler.beginInference(rejected, h.now, 240));
        assertTrue(h.scheduler.finish(rejected, 0));
        assertTrue(h.scheduler.needsSettledFrame());
        h.runAt(334);
        long old = h.dispatch();
        assertTrue(h.scheduler.beginInference(old, h.now, 240));
        h.scheduler.stop();
        h.scheduler.start();
        h.scheduler.inferenceSubmitted(old, true);
        assertTrue(h.scheduler.needsSettledFrame());
        assertTrue(h.scheduler.finish(old, 334));
        h.runAt(668);
        long current = h.dispatch();
        assertTrue(h.scheduler.beginInference(current, h.now, 240));
        h.scheduler.resetScene();
        h.scheduler.requestSettledFrame();
        h.scheduler.inferenceSubmitted(current, true);
        assertTrue(h.scheduler.needsSettledFrame());
    }

    @Test public void callbackJustAfterOldPollWakesImmediatelyInsteadOfWaitingAnotherInterval() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long first = h.dispatch();
        h.advance(335);
        assertEquals(1, h.admissions);
        assertTrue(h.scheduler.finish(first, h.now));
        h.runAt(335);
        assertEquals(2, h.admissions);
        assertEquals(335, h.now);
        // The old fixed poll would skip334 while busy, then wait until668.
        assertEquals(333, 668 - h.now);
    }

    @Test public void offPhaseRequestContinuesAtItsOwnNextEligibleDeadline() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long first = h.dispatch();
        h.advance(400);
        h.scheduler.finish(first, 500); // An explicit reservation still owns400..500.
        h.runAt(500);
        long second = h.dispatch();
        h.advance(520);
        h.scheduler.finish(second, h.now);
        h.scheduler.wakeAt(668); // Old polling phase cannot break the334ms gate.
        assertEquals(834, h.pendingAt());
        h.runAt(834);
        assertEquals(3, h.admissions);
        assertEquals(168, 1002 - h.now);
    }

    @Test public void actualDispatchNotWindowLookupStartOwnsPlatformSpacing() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long id = h.scheduler.acquire(h.now);
        h.advance(90); // Foreground lookup cost, not platform capture time.
        assertTrue(h.scheduler.dispatched(id, h.now));
        h.advance(120);
        h.scheduler.finish(id, h.now);
        assertEquals(424, h.pendingAt());
    }

    @Test public void textBlockedQualityCannotHoldAnEligibleCapture() {
        Harness h = new Harness();
        h.advance(303_529);
        h.scheduler.start();
        h.runAt(303_529);
        long first = h.dispatch();
        h.advance(303_896);
        assertTrue(h.scheduler.finish(first, h.now));
        h.runAt(303_896);
        h.advance(303_938);
        var schedule = new QualitySchedule(() -> 1);
        schedule.completed(1, 303_800, 595);
        schedule.reserve(1, 303_896);
        assertEquals(304_544, schedule.captureHoldUntil(h.now, 0, 0, true, false, false));
        assertEquals(304_544, schedule.captureHoldUntil(h.now, 0, 0, false, true, true));
        assertEquals(0, schedule.captureHoldUntil(h.now, 0, 0, true, true, false));
        long next = h.dispatch();
        assertTrue(next > first);
        assertEquals(304_272, h.scheduler.nextEligibleMillis());
        assertEquals(0L, h.scheduler.acquire(h.now));
    }

    @Test public void qualityBudgetUsesSameDispatchBoundaryAsCapture() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long id = h.scheduler.acquire(h.now);
        h.advance(90);
        assertTrue(h.scheduler.dispatched(id, h.now));
        assertEquals(174, QualitySchedule.availableSlackMs(
                h.scheduler.lastDispatchMillis(), 250));
        assertEquals(424, h.scheduler.nextEligibleMillis());
    }

    @Test public void slowPlatformCallRetainsSpacingFromReturnEvenAcrossStop() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long id = h.dispatch();
        h.scheduler.stop();
        h.advance(20);
        h.scheduler.dispatchReturned(id, h.now);
        h.scheduler.start();
        h.scheduler.finish(id, h.now);
        assertEquals(354, h.pendingAt());
        h.scheduler.dispatchReturned(id + 1, 200);
        assertEquals(354, h.scheduler.nextEligibleMillis());
    }

    @Test public void multipleWakeSourcesCoalesceWithoutPostponingEarlierWork() {
        Harness h = new Harness();
        h.scheduler.start();
        h.scheduler.wakeAt(100);
        h.scheduler.wakeAt(200);
        assertEquals(1, h.liveTasks());
        h.runAt(0);
        h.scheduler.wakeAt(700);
        h.scheduler.wakeAt(600);
        h.scheduler.wakeAt(650);
        assertEquals(600, h.pendingAt());
        assertEquals(1, h.liveTasks());
    }

    @Test public void reservationCanEndEarlyWithoutWaitingForItsOldDeadline() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        h.scheduler.wakeAt(600);
        h.advance(200);
        h.scheduler.wakeAt(h.now);
        h.runAt(200);
        assertEquals(2, h.admissions);
    }

    @Test public void intentionalCaptureGapHasAnExplicitEndWake() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        h.scheduler.wakeAt(5_000);
        h.advance(4_999);
        assertEquals(1, h.admissions);
        h.runAt(5_000);
        assertEquals(2, h.admissions);
    }

    @Test public void modelReadinessDoesNotRestartCaptureDuringForegroundLookup() {
        Harness h = new Harness();
        assertTrue(h.scheduler.startIfInactive());
        h.runAt(0);
        long first = h.scheduler.acquire(h.now);
        h.advance(100);
        assertFalse(h.scheduler.startIfInactive());
        assertTrue(h.scheduler.dispatched(first, h.now));
        assertEquals(1, h.admissions);
        assertEquals(0, h.liveTasks());
        assertTrue(h.scheduler.finish(first, h.now));
        assertEquals(434, h.pendingAt());
        assertFalse(h.scheduler.startIfInactive());
        assertEquals(434, h.pendingAt());
        h.scheduler.stop();
        assertTrue(h.scheduler.startIfInactive());
        assertEquals(434, h.pendingAt());
    }

    @Test public void inFlightRequestDoesNotBusyPollOrOverlap() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long id = h.dispatch();
        for (int n = 0; n < 100; n++) {
            h.advance(h.now + 20);
            h.scheduler.wakeAt(h.now);
            assertEquals(0, h.scheduler.acquire(h.now));
        }
        assertTrue(h.scheduler.inFlight());
        assertEquals(0, h.liveTasks());
        assertTrue(h.scheduler.finish(id, h.now));
        assertEquals(1, h.liveTasks());
    }

    @Test public void cancelledRunnableCannotFireAfterReplacementOrRestart() {
        Harness h = new Harness();
        h.scheduler.start();
        Task old = h.tasks.get(0);
        h.scheduler.stop();
        h.scheduler.start();
        old.action.run(); // cancel(false) need not prevent delivery.
        assertEquals(0, h.admissions);
        h.runAt(0);
        assertEquals(1, h.admissions);
    }

    @Test public void stopKeepsOwnershipUntilCallbackAndDoesNotWakeStoppedSession() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long id = h.dispatch();
        h.scheduler.stop();
        h.advance(400);
        assertTrue(h.scheduler.inFlight());
        assertTrue(h.scheduler.finish(id, h.now));
        assertEquals(0, h.liveTasks());
    }

    @Test public void restartWaitsForOldOwnerAndRetainsActualDispatchSpacing() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long first = h.dispatch();
        h.scheduler.stop();
        h.advance(50);
        h.scheduler.start();
        assertEquals(0, h.liveTasks());
        h.scheduler.finish(first, h.now);
        assertEquals(334, h.pendingAt());
        h.runAt(334);
        long second = h.dispatch();
        assertFalse(h.scheduler.finish(first, h.now));
        assertTrue(h.scheduler.inFlight());
        assertTrue(h.scheduler.finish(second, h.now));
    }

    @Test public void oldSessionCannotDispatchAfterForegroundResolutionReturns() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long first = h.scheduler.acquire(h.now);
        h.scheduler.stop();
        h.scheduler.start();
        assertFalse(h.scheduler.dispatched(first, h.now));
        assertTrue(h.scheduler.finish(first, h.now));
        h.runAt(0);
        assertEquals(2, h.admissions);
    }

    @Test public void platformFailureStillRetainsDispatchSpacing() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long id = h.dispatch();
        h.scheduler.finish(id, h.now);
        assertEquals(334, h.pendingAt());
    }

    @Test public void externalWakeCannotErasePredispatchFailureBackoff() {
        Harness h = new Harness();
        h.scheduler.start();
        h.runAt(0);
        long id = h.scheduler.acquire(h.now);
        h.scheduler.finish(id, 334);
        h.scheduler.wakeAt(0); // Scroll or quality release during a Binder/foreground failure.
        assertEquals(334, h.pendingAt());
        h.scheduler.stop();
        h.scheduler.start();
        assertEquals(334, h.pendingAt());
        assertEquals(0, h.scheduler.acquire(100));
    }

    @Test public void rejectedQueueDoesNotLeavePhantomPendingTask() {
        Harness h = new Harness();
        h.reject = true;
        try { h.scheduler.start(); fail("Expected rejected queue"); }
        catch (RejectedExecutionException expected) { /* Real executor shutdown. */ }
        h.reject = false;
        h.scheduler.wakeAt(0);
        h.runAt(0);
        assertEquals(1, h.admissions);
    }

    @Test public void selectedAppSwitchBeforeFirstWakeKeepsStartupButRejectsOldPixels() {
        Harness h = new Harness();
        CaptureEpoch epoch = new CaptureEpoch();
        var passive = epoch.startup();
        epoch.beginActivation();
        assertFalse(epoch.ownsStartup(passive));
        var pending = epoch.startup();
        long firstFrame = epoch.token();
        epoch.invalidate();
        assertFalse(epoch.accepts(firstFrame, true, true));
        assertTrue(epoch.ownsStartup(pending));
        if (epoch.ownsStartup(pending)) h.scheduler.startIfInactive();
        h.runAt(0);
        assertEquals(1, h.admissions);
        long request = h.dispatch();
        assertFalse(h.scheduler.startIfInactive());
        assertTrue(h.scheduler.finish(request, h.now));
        assertEquals(334, h.pendingAt());
        h.scheduler.stop();
        epoch.endActivation();
        assertFalse(epoch.ownsStartup(pending));
        var idle = epoch.startup();
        epoch.invalidate();
        assertFalse(epoch.ownsStartup(idle));
        epoch.beginActivation();
        assertFalse(epoch.ownsStartup(pending));
        assertTrue(epoch.ownsStartup(epoch.startup()));
    }

    private static final class Harness {
        long now;
        int admissions;
        boolean reject;
        final List<Task> tasks = new ArrayList<>();
        final AccessibilityCaptureScheduler scheduler = new AccessibilityCaptureScheduler(
                () -> now, (action, delay) -> {
                    if (reject) throw new RejectedExecutionException();
                    Task task = new Task(now + delay, action);
                    tasks.add(task);
                    return () -> task.cancelled = true;
                }, () -> admissions++, 334L);

        long dispatch() {
            long id = scheduler.acquire(now);
            assertNotEquals(0, id);
            assertTrue(scheduler.dispatched(id, now));
            return id;
        }

        void advance(long time) { assertTrue(time >= now); now = time; }

        long pendingAt() {
            return tasks.stream().filter(t -> !t.cancelled && !t.ran)
                    .mapToLong(t -> t.at).min().orElse(Long.MAX_VALUE);
        }

        int liveTasks() {
            return (int) tasks.stream().filter(t -> !t.cancelled && !t.ran).count();
        }

        void runAt(long time) {
            assertEquals(time, pendingAt());
            advance(time);
            Task task = tasks.stream().filter(t -> !t.cancelled && !t.ran && t.at == time)
                    .findFirst().orElseThrow(AssertionError::new);
            task.ran = true;
            task.action.run();
        }
    }

    private static final class Task {
        final long at;
        final Runnable action;
        boolean cancelled, ran;
        Task(long at, Runnable action) { this.at = at; this.action = action; }
    }
}
