package com.subhub.app.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.subhub.app.detection.BBox;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class QualityBackfillRunnerTest {
    @Test public void motionChangeKeepsCapturedSourceAndClosesItOnce() {
        AtomicInteger released = new AtomicInteger();
        QualityBackfillRunner<Payload> runner = newRunner(
                QualityBackfillRunner.Policy.unbounded());
        Payload source = new Payload(731L);
        QualityBackfillCoordinator.BackfillFrame<Payload> frame = frame(
                source, 100L, 17L, 1L, released);
        assertTrue(runner.offer(frame, 100L).accepted());

        AtomicInteger permitsClosed = new AtomicInteger();
        AtomicLong observedMotion = new AtomicLong();
        QualityBackfillRunner.RunResult result = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 250L,
                () -> new Permit(permitsClosed),
                (value, stamp) -> {
                    assertSame(source, value);
                    assertEquals(731L, value.capturedCamera);
                    // A changed motion generation is intentionally not part of BackfillContext.
                    observedMotion.set(stamp.motionGeneration());
                });

        assertTrue(result.ran());
        assertEquals(17L, observedMotion.get());
        assertEquals(1, released.get());
        assertEquals(1, permitsClosed.get());
        assertEquals(0, runner.pendingCount());
    }

    @Test public void delayedPermitCannotLaunchAnExpiredFrameOrLeakEitherOwner() {
        for (long claimedAt : new long[]{301339, 301340, 301356}) {
            AtomicLong uptime = new AtomicLong(300883);
            AtomicInteger releases = new AtomicInteger(), permits = new AtomicInteger(), runs = new AtomicInteger();
            var runner = newRunner(QualityBackfillRunner.Policy.unbounded());
            runner.offer(frame(new Payload(37), 298839, 26, 37, releases), 299000);
            var outcome = runner.runOne(QualityBackfillRunnerTest::context, uptime::get, () -> {
                uptime.set(claimedAt);
                return new Permit(permits);
            }, (value, stamp) -> runs.incrementAndGet());
            boolean fresh = claimedAt == 301339;
            assertEquals(fresh ? QualityBackfillRunner.RunStatus.RAN : QualityBackfillRunner.RunStatus.EXPIRED,
                    outcome.status());
            assertEquals(fresh ? 1 : 0, runs.get());
            assertEquals(1, releases.get());
            assertEquals(1, permits.get());
            assertEquals(0, runner.pendingCount());
            assertTrue(runner.circuitAllows(claimedAt));
        }
    }

    @Test public void dutyCannotKeepAnExpiredSourceOrClaimItsReplacement() {
        var mailbox = new QualityBackfillCoordinator<Payload>();
        AtomicLong clock = new AtomicLong(1000);
        var runner = new QualityBackfillRunner<>(mailbox,
                new QualityBackfillRunner.Policy(0, 5000, 100, 100, 0), clock::get);
        AtomicInteger releases = new AtomicInteger(), permits = new AtomicInteger();
        runner.offer(frame(new Payload(1), 1000, 1, 1, releases), 1000);
        runner.runOne(QualityBackfillRunnerTest::context, clock::get, () -> new Permit(permits),
                (value, stamp) -> clock.set(1100));
        runner.offer(frame(new Payload(2), 1200, 2, 2, releases), 1200);
        var deferred = runner.runOne(() -> { throw new AssertionError("policy must run first"); },
                () -> 1500, () -> new Permit(permits),
                (value, stamp) -> { throw new AssertionError(); });
        assertEquals(QualityBackfillRunner.RunStatus.DEFERRED_DUTY, deferred.status());
        assertEquals(2201, runner.nextWakeDelay(deferred, 1500, 1700, 48));
        assertTrue(deferred.retryAfterMillis() > mailbox.pendingLifetimeMillis(1500));
        assertEquals(1, mailbox.pendingLifetimeMillis(3700));
        assertEquals(1, releases.get());
        var expired = runner.runOne(() -> { throw new AssertionError("expired source"); },
                () -> 3701, () -> new Permit(permits),
                (value, stamp) -> { throw new AssertionError(); });
        assertEquals(QualityBackfillRunner.RunStatus.EXPIRED, expired.status());
        assertEquals(Long.MAX_VALUE, runner.nextWakeDelay(expired, 3701, 0, 48));
        assertEquals(2, releases.get());
        assertEquals(1, permits.get());
        assertEquals(0, runner.pendingCount());
        runner.offer(frame(new Payload(3), 3800, 3, 3, releases), 3800);
        assertEquals(0, runner.nextWakeDelay(expired, 3800, 0, 48));
        assertEquals(QualityBackfillRunner.RunStatus.DEFERRED_DUTY, runner.runOne(QualityBackfillRunnerTest::context,
                () -> 3701, () -> new Permit(permits), (value, stamp) -> { throw new AssertionError(); }).status());
        assertEquals(1, runner.pendingCount());
        runner.resetPolicyState();
        assertTrue(runner.runOne(QualityBackfillRunnerTest::context, () -> 3801, () -> new Permit(permits),
                (value, stamp) -> assertEquals(3L, value.capturedCamera)).ran());
        assertEquals(3, releases.get());
    }

    @Test public void replacementAndFastCompletionShareOneBudgetWake() {
        var clock = new AtomicLong(1000);
        var releases = new AtomicInteger();
        var mailbox = new QualityBackfillCoordinator<Payload>();
        var runner = new QualityBackfillRunner<>(mailbox,
                new QualityBackfillRunner.Policy(0, 1000, 200, 200, 0), clock::get);
        assertEquals(0, runner.dutyDelayMillis(500));
        runner.offer(frame(new Payload(1), 1000, 1, 1, releases), 1000);
        assertTrue(runner.runOne(QualityBackfillRunnerTest::context, clock::get,
                () -> (AutoCloseable) () -> {}, (value, stamp) -> clock.set(1200)).ran());

        var wakeCount = new AtomicInteger();
        var scheduled = new AtomicReference<Runnable>();
        var wake = new QualityWake((action, delay) -> {
            assertEquals(2000L, clock.get() + delay);
            assertTrue(scheduled.compareAndSet(null, action));
            return () -> { throw new AssertionError("budget wake was replaced"); };
        }, wakeCount::incrementAndGet, new java.util.concurrent.atomic.AtomicBoolean());
        for (long at : new long[]{1500, 1511, 1896, 1909}) {
            clock.set(at);
            if (at == 1500 || at == 1896) runner.offer(frame(new Payload(at), at, 1, at, releases), at);
            assertTrue(wake.defer(at, runner.dutyDelayMillis(at), mailbox.pendingLifetimeMillis(at)));
        }
        assertEquals(0, wakeCount.get());
        assertEquals(2, releases.get());
        clock.set(2000);
        scheduled.getAndSet(null).run();
        assertEquals(1, wakeCount.get());
        assertEquals(0, runner.dutyDelayMillis(2000));
        assertTrue(runner.runOne(QualityBackfillRunnerTest::context, clock::get,
                () -> (AutoCloseable) () -> {}, (value, stamp) -> assertEquals(1896, value.capturedCamera)).ran());
        assertEquals(3, releases.get());
    }

    @Test public void denialAtExpiryRechecksTheActualPendingOwner() {
        for (boolean replace : new boolean[]{false, true}) {
            var runner = newRunner(QualityBackfillRunner.Policy.unbounded());
            AtomicInteger releases = new AtomicInteger();
            AtomicLong now = new AtomicLong(2600);
            runner.offer(frame(new Payload(1), 100, 1, 1, releases), 100);
            var outcome = runner.runOne(QualityBackfillRunnerTest::context, now::get, () -> {
                now.incrementAndGet();
                if (replace) runner.offer(frame(new Payload(2), now.get(), 2, 2, releases), now.get());
                return null;
            }, (value, stamp) -> { throw new AssertionError(); });
            assertEquals(replace ? QualityBackfillRunner.RunStatus.DEFERRED_ADMISSION
                    : QualityBackfillRunner.RunStatus.EXPIRED, outcome.status());
            assertEquals(1, releases.get());
            assertEquals(replace ? 1 : 0, runner.pendingCount());
            runner.close();
            assertEquals(replace ? 2 : 1, releases.get());
        }
    }

    @Test public void deniedPermitLeavesOneSourcePendingForLaterAttempt() {
        AtomicInteger released = new AtomicInteger();
        QualityBackfillRunner<Payload> runner = newRunner(
                QualityBackfillRunner.Policy.unbounded());
        QualityBackfillCoordinator.BackfillFrame<Payload> frame = frame(
                new Payload(11L), 100L, 1L, 1L, released);
        runner.offer(frame, 100L);

        QualityBackfillRunner.RunResult denied = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 150L, () -> null,
                (value, stamp) -> { throw new AssertionError("denied source ran"); });
        assertEquals(QualityBackfillRunner.RunStatus.DEFERRED_ADMISSION, denied.status());
        assertEquals(48, runner.nextWakeDelay(denied, 150, 500, 48));
        assertEquals(10, runner.nextWakeDelay(denied, 150, 160, 48));
        assertEquals(2451, runner.nextWakeDelay(denied, 150, 0, 48));
        assertEquals(1, runner.pendingCount());
        assertEquals(0, released.get());

        QualityBackfillRunner.RunResult admitted = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 200L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> assertEquals(11L, value.capturedCamera));
        assertEquals(QualityBackfillRunner.RunStatus.RAN, admitted.status());
        assertEquals(1, released.get());
    }

    @Test public void cadenceAndDutyBoundedBeforePermitOrPoll() {
        AtomicLong clock = new AtomicLong(1_000L);
        QualityBackfillRunner<Payload> runner = new QualityBackfillRunner<>(
                new QualityBackfillCoordinator<>(),
                new QualityBackfillRunner.Policy(100L, 1_000L, 200L, 100L, 0L),
                clock::get);
        AtomicInteger released = new AtomicInteger();
        AtomicInteger runs = new AtomicInteger();

        runner.offer(frame(new Payload(1L), 1_000L, 1L, 1L, released), 1_000L);
        QualityBackfillRunner.RunResult first = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 1_000L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> {
                    runs.incrementAndGet();
                    clock.set(1_100L);
                });
        assertEquals(QualityBackfillRunner.RunStatus.RAN, first.status());

        runner.offer(frame(new Payload(2L), 1_200L, 2L, 2L, released), 1_200L);
        QualityBackfillRunner.RunResult second = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 1_150L,
                () -> { throw new AssertionError("cadence must not acquire permit"); },
                (value, stamp) -> runs.incrementAndGet());
        assertEquals(QualityBackfillRunner.RunStatus.DEFERRED_CADENCE, second.status());
        assertEquals(50L, second.retryAfterMillis());
        assertEquals(1, runner.pendingCount());

        QualityBackfillRunner.RunResult third = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 1_200L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> {
                    runs.incrementAndGet();
                    clock.set(1_300L);
                });
        assertEquals(QualityBackfillRunner.RunStatus.RAN, third.status());

        runner.offer(frame(new Payload(3L), 1_400L, 3L, 3L, released), 1_400L);
        QualityBackfillRunner.RunResult duty = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 1_500L,
                () -> { throw new AssertionError("duty limit must not acquire permit"); },
                (value, stamp) -> runs.incrementAndGet());
        assertEquals(QualityBackfillRunner.RunStatus.DEFERRED_DUTY, duty.status());
        assertEquals(500L, duty.retryAfterMillis());
        assertEquals(2, runs.get());
        assertEquals(1, runner.pendingCount());

        // The completed duty window is reusable; the pending source remains the only source.
        QualityBackfillRunner.RunResult afterWindow = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 2_000L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> runs.incrementAndGet());
        assertEquals(QualityBackfillRunner.RunStatus.RAN, afterWindow.status());
        assertEquals(0, runner.pendingCount());
        assertEquals(3, runs.get());
        assertEquals(3, released.get());
    }

    @Test public void callbackFailureTripsCircuitButDoesNotRetainPixels() {
        AtomicLong clock = new AtomicLong(1_000L);
        QualityBackfillRunner<Payload> runner = new QualityBackfillRunner<>(
                new QualityBackfillCoordinator<>(),
                new QualityBackfillRunner.Policy(0L, 10_000L, 0L, 0L, 500L),
                clock::get);
        AtomicInteger released = new AtomicInteger();
        runner.offer(frame(new Payload(1L), 1_000L, 1L, 1L, released), 1_000L);

        QualityBackfillRunner.RunResult failed = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 1_000L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> { throw new IllegalStateException("synthetic failure"); });
        assertEquals(QualityBackfillRunner.RunStatus.FAILED, failed.status());
        assertEquals(1, released.get());

        runner.offer(frame(new Payload(2L), 1_100L, 2L, 2L, released), 1_100L);
        QualityBackfillRunner.RunResult blocked = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 1_200L,
                () -> { throw new AssertionError("circuit must not acquire permit"); },
                (value, stamp) -> { throw new AssertionError("circuit must not run"); });
        assertEquals(QualityBackfillRunner.RunStatus.DEFERRED_CIRCUIT, blocked.status());
        assertEquals(300L, blocked.retryAfterMillis());
        assertTrue(!runner.circuitAllows(1_200L));
        assertEquals(300L, runner.circuitRetryAfterMillis(1_200L));
        assertEquals(1, runner.pendingCount());

        QualityBackfillRunner.RunResult recovered = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 1_500L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> assertEquals(2L, value.capturedCamera));
        assertEquals(QualityBackfillRunner.RunStatus.RAN, recovered.status());
        assertEquals(2, released.get());
    }

    @Test public void policyResetClearsCircuitAndDutyWithoutDiscardingPendingSource() {
        AtomicLong clock = new AtomicLong(1_000L);
        QualityBackfillRunner<Payload> runner = new QualityBackfillRunner<>(
                new QualityBackfillCoordinator<>(),
                new QualityBackfillRunner.Policy(0L, 10_000L, 100L, 100L, 500L),
                clock::get);
        AtomicInteger released = new AtomicInteger();
        runner.offer(frame(new Payload(1L), 1_000L, 1L, 1L, released), 1_000L);
        assertEquals(QualityBackfillRunner.RunStatus.FAILED, runner.runOne(
                QualityBackfillRunnerTest::context, () -> 1_000L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> { throw new IllegalStateException("synthetic"); }).status());

        runner.offer(frame(new Payload(2L), 1_100L, 2L, 2L, released), 1_100L);
        assertTrue(!runner.circuitAllows(1_200L));
        runner.resetPolicyState();
        assertTrue(runner.circuitAllows(1_200L));
        assertEquals(0L, runner.circuitRetryAfterMillis(1_200L));
        assertEquals(1, runner.pendingCount());

        assertEquals(QualityBackfillRunner.RunStatus.RAN, runner.runOne(
                QualityBackfillRunnerTest::context, () -> 1_200L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> assertEquals(2L, value.capturedCamera)).status());
        assertEquals(2, released.get());
    }

    @Test public void fenceMismatchReleasesClaimedSourceExactlyOnce() {
        AtomicInteger released = new AtomicInteger();
        QualityBackfillRunner<Payload> runner = newRunner(
                QualityBackfillRunner.Policy.unbounded());
        runner.offer(frame(new Payload(1L), 100L, 1L, 1L, released), 100L);

        QualityBackfillCoordinator.BackfillContext otherSurface = new QualityBackfillCoordinator.BackfillContext(
                1L, 1L, "other-surface", 1L, 1L, true);
        QualityBackfillRunner.RunResult result = runner.runOne(
                () -> otherSurface, () -> 150L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> { throw new AssertionError("fence mismatch ran"); });

        assertEquals(QualityBackfillRunner.RunStatus.FENCE_MISMATCH, result.status());
        assertEquals(1, released.get());
        assertEquals(0, runner.pendingCount());
    }

    @Test public void reentrantDrainCannotRunASecondSourceWhileFirstIsActive() {
        AtomicInteger released = new AtomicInteger();
        QualityBackfillRunner<Payload> runner = newRunner(
                QualityBackfillRunner.Policy.unbounded());
        AtomicReference<QualityBackfillRunner.RunResult> nested = new AtomicReference<>();
        runner.offer(frame(new Payload(1L), 100L, 1L, 1L, released), 100L);

        QualityBackfillRunner.RunResult first = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 150L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> {
                    runner.offer(frame(new Payload(2L), 120L, 2L, 2L, released), 150L);
                    nested.set(runner.runOne(
                            QualityBackfillRunnerTest::context, () -> 150L,
                            () -> { throw new AssertionError("busy drain acquired permit"); },
                            (second, secondStamp) -> {
                                throw new AssertionError("busy drain ran source");
                            }));
                });
        assertEquals(QualityBackfillRunner.RunStatus.RAN, first.status());
        assertEquals(QualityBackfillRunner.RunStatus.BUSY, nested.get().status());
        assertEquals(1, runner.pendingCount());

        QualityBackfillRunner.RunResult second = runner.runOne(
                QualityBackfillRunnerTest::context, () -> 450L,
                () -> new Permit(new AtomicInteger()),
                (value, stamp) -> assertEquals(2L, value.capturedCamera));
        assertEquals(QualityBackfillRunner.RunStatus.RAN, second.status());
        assertEquals(2, released.get());
    }

    @Test public void throwingSourceReleaserCannotStrandPermitOrRunner() {
        QualityBackfillRunner<Payload> runner = newRunner(
                QualityBackfillRunner.Policy.unbounded());
        AtomicInteger permitCloses = new AtomicInteger();
        runner.offer(new QualityBackfillCoordinator.BackfillFrame<>(
                new Payload(1L), stamp(100L, 1L, 1L), ignored -> {
                    throw new IllegalStateException("release");
                }), 100L);

        assertTrue(runner.runOne(
                QualityBackfillRunnerTest::context, () -> 120L, () -> new Permit(permitCloses),
                (value, stamp) -> {}).ran());

        assertEquals(1, permitCloses.get());
        assertTrue(!runner.isRunning());
        AtomicInteger released = new AtomicInteger();
        runner.offer(frame(new Payload(2L), 140L, 2L, 2L, released), 140L);
        assertTrue(runner.runOne(
                QualityBackfillRunnerTest::context, () -> 160L, () -> new Permit(permitCloses),
                (value, stamp) -> {}).ran());
        assertEquals(1, released.get());
        assertEquals(2, permitCloses.get());
    }

    @Test public void textWakeRechecksTheLatestSourceAndStillExpiresWithoutAPermit() {
        for (boolean releaseText : new boolean[]{true, false}) {
            var mailbox = new QualityBackfillCoordinator<Payload>();
            var clock = new AtomicLong(100);
            var runner = new QualityBackfillRunner<>(mailbox,
                    QualityBackfillRunner.Policy.unbounded(), clock::get);
            var released = new AtomicInteger();
            var permits = new AtomicInteger();
            var observed = new AtomicLong();
            var scanning = new java.util.concurrent.atomic.AtomicBoolean(true);
            var timer = new AtomicReference<Runnable>();
            var deadline = new AtomicLong();
            var wake = new AtomicReference<QualityWake>();
            Runnable attempt = () -> {
                long now = clock.get();
                if (wake.get().defer(now, 0, mailbox.pendingLifetimeMillis(now))) return;
                runner.runOne(QualityBackfillRunnerTest::context, clock::get, () -> {
                    assertTrue(!scanning.get());
                    return new Permit(permits);
                }, (value, stamp) -> observed.set(value.capturedCamera));
            };
            wake.set(new QualityWake((action, delay) -> {
                assertTrue(timer.compareAndSet(null, action));
                deadline.set(clock.get() + delay);
                return () -> timer.compareAndSet(action, null);
            }, attempt, scanning));

            runner.offer(frame(new Payload(10), 100, 1, 1, released), 100);
            attempt.run();
            clock.set(400);
            runner.offer(frame(new Payload(20), 400, 1, 2, released), 400);
            attempt.run();
            assertEquals(1, released.get());
            assertEquals(2601, deadline.get());
            clock.set(deadline.get());
            timer.getAndSet(null).run();
            assertEquals(2901, deadline.get());
            assertEquals(1, runner.pendingCount());
            if (releaseText) {
                clock.set(2700);
                wake.get().textFinished();
            } else {
                clock.set(deadline.get());
                timer.getAndSet(null).run();
                wake.get().textFinished();
            }
            assertEquals(releaseText ? 20 : 0, observed.get());
            assertEquals(releaseText ? 1 : 0, permits.get());
            assertEquals(2, released.get());
            assertEquals(0, runner.pendingCount());
            assertSame(null, timer.get());
        }
    }

    private static QualityBackfillRunner<Payload> newRunner(
            QualityBackfillRunner.Policy policy) {
        return new QualityBackfillRunner<>(new QualityBackfillCoordinator<>(), policy);
    }

    private static QualityBackfillCoordinator.BackfillFrame<Payload> frame(
            Payload payload,
            long capturedAt,
            long motionGeneration,
            long sequence,
            AtomicInteger released) {
        return new QualityBackfillCoordinator.BackfillFrame<>(
                payload, stamp(capturedAt, motionGeneration, sequence),
                ignored -> released.incrementAndGet());
    }

    private static QualityBackfillCoordinator.BackfillStamp stamp(
            long capturedAt,
            long motionGeneration,
            long sequence) {
        return new QualityBackfillCoordinator.BackfillStamp(
                1L, 1L, "surface", 1L, 1L, true,
                capturedAt, motionGeneration, sequence);
    }

    private static QualityBackfillCoordinator.BackfillContext context() {
        return new QualityBackfillCoordinator.BackfillContext(
                1L, 1L, "surface", 1L, 1L, true);
    }

    private static final class Payload {
        private final long capturedCamera;

        private Payload(long capturedCamera) {
            this.capturedCamera = capturedCamera;
        }
    }

    private static final class Permit implements AutoCloseable {
        private final AtomicInteger closed;

        private Permit(AtomicInteger closed) {
            this.closed = closed;
        }

        @Override
        public void close() {
            closed.incrementAndGet();
        }
    }
}
