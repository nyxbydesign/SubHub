package com.subhub.app.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

public final class LatestFrameBrokerTest {
    @Test
    public void replacesPendingFramesAndDisposesEveryOwnedValue() {
        ManualExecutor executor = new ManualExecutor();
        List<Integer> processed = new ArrayList<>();
        List<Integer> disposed = new ArrayList<>();
        LatestFrameBroker<Integer> broker = new LatestFrameBroker<>(
                executor, processed::add, disposed::add);

        broker.submit(1);
        broker.submit(2);
        broker.submit(3);
        executor.runAll();

        assertEquals(List.of(3), processed);
        assertEquals(List.of(1, 2, 3), disposed);
    }

    @Test
    public void submissionDuringProcessingIsDrainedWithoutStartingAParallelWorker() {
        ManualExecutor executor = new ManualExecutor();
        List<Integer> processed = new ArrayList<>();
        AtomicReference<LatestFrameBroker<Integer>> holder = new AtomicReference<>();
        holder.set(new LatestFrameBroker<>(executor, value -> {
            processed.add(value);
            if (value == 1) holder.get().submit(2);
        }, ignored -> {}));

        holder.get().submit(1);
        executor.runAll();

        assertEquals(List.of(1, 2), processed);
        assertEquals(0, executor.pendingCount());
    }

    @Test public void blockedMainAdmissionRetainsOneCallbackAndOneCompletedFrame() {
        ManualExecutor main = new ManualExecutor();
        List<Integer> processed = new ArrayList<>(), disposed = new ArrayList<>();
        LatestFrameBroker<Integer> broker = new LatestFrameBroker<>(
                main, processed::add, disposed::add, 1);
        for (int value = 1; value <= 24; value++) broker.submit(value);
        assertEquals(1, main.pendingCount());
        assertEquals(23, disposed.size());
        assertEquals(List.of(), processed);
        main.runAll();
        assertEquals(List.of(24), processed);
        assertEquals(24, disposed.size());
    }

    @Test public void displayDispatchYieldsEvenWhenAnotherFrameArrivesWhilePresenting() {
        ManualExecutor main = new ManualExecutor();
        List<Integer> processed = new ArrayList<>();
        AtomicReference<LatestFrameBroker<Integer>> holder = new AtomicReference<>();
        holder.set(new LatestFrameBroker<>(main, value -> {
            processed.add(value);
            if (value == 1) holder.get().submit(2);
        }, ignored -> {}, 1));
        holder.get().submit(1);
        main.runOne();
        assertEquals(List.of(1), processed);
        assertEquals(1, main.pendingCount());
        main.runOne();
        assertEquals(List.of(1, 2), processed);
    }

    @Test public void closingWithQueuedDisplayCallbackDisposesOnceWithoutPresentation() {
        ManualExecutor main = new ManualExecutor();
        List<Integer> processed = new ArrayList<>(), disposed = new ArrayList<>();
        LatestFrameBroker<Integer> broker = new LatestFrameBroker<>(
                main, processed::add, disposed::add, 1);
        broker.submit(1);
        broker.close();
        broker.submit(2);
        main.runAll();
        broker.close();
        assertEquals(List.of(), processed);
        assertEquals(List.of(1, 2), disposed);
    }

    @Test public void executorRejectionDoesNotStrandAnOwnedPendingFrame() {
        List<Integer> disposed = new ArrayList<>();
        LatestFrameBroker<Integer> broker = new LatestFrameBroker<>(
                task -> { throw new RejectedExecutionException(); }, ignored -> {}, disposed::add, 1);
        assertThrows(RejectedExecutionException.class, () -> broker.submit(1));
        assertThrows(RejectedExecutionException.class, () -> broker.submit(2));
        broker.close();
        assertEquals(List.of(1, 2), disposed);
    }

    @Test public void fastTurnYieldsToModelControlAndReleasesBeforeQualityWake() {
        ManualExecutor lane = new ManualExecutor();
        List<String> events = new ArrayList<>();
        AtomicReference<LatestFrameBroker<Integer>> owner = new AtomicReference<>();
        AtomicReference<String> settings = new AtomicReference<>("A");
        owner.set(new LatestFrameBroker<>(lane, frame -> {
            events.add("infer " + frame + settings.get());
            if (frame == 1) {
                lane.execute(() -> settings.set("B"));
                owner.get().submit(2);
                owner.get().submit(3);
            }
        }, (frame, reason) -> events.add(reason + " " + frame), 1, () -> {
            assertEquals(false, owner.get().busy());
            events.add("idle");
        }));
        owner.get().submit(1);
        lane.runOne();
        assertEquals(List.of("infer 1A", "REPLACED 2", "PROCESSED 1"), events);
        assertEquals(true, owner.get().hasPending());
        lane.runAll();
        assertEquals(List.of("infer 1A", "REPLACED 2", "PROCESSED 1",
                "infer 3B", "PROCESSED 3", "idle"), events);
        assertEquals(1, owner.get().droppedCount());
    }

    @Test public void staleCallbackCannotTakeReboundFrameAheadOfInitialization() {
        ManualExecutor lane = new ManualExecutor();
        List<String> events = new ArrayList<>();
        LatestFrameBroker<Integer> broker = new LatestFrameBroker<>(lane,
                value -> events.add("infer " + value),
                (value, reason) -> events.add(reason + " " + value), 1, () -> {});
        broker.submit(1);
        broker.discardPending();
        lane.execute(() -> events.add("init"));
        broker.submit(2);
        lane.runAll();
        assertEquals(List.of("DISCARDED 1", "init", "infer 2", "PROCESSED 2"), events);
    }

    @Test public void acceptedThenThrowingDispatcherCannotStealLaterPayload() {
        ManualExecutor lane = new ManualExecutor();
        List<String> events = new ArrayList<>();
        LatestFrameBroker<Integer> broker = new LatestFrameBroker<>(action -> {
            lane.execute(action);
            if (lane.pendingCount() == 1) throw new RejectedExecutionException();
        }, value -> events.add("infer " + value),
                (value, reason) -> events.add(reason + " " + value), 1, () -> {});
        assertThrows(RejectedExecutionException.class, () -> broker.submit(1));
        broker.submit(2);
        lane.runOne();
        assertEquals(List.of("REJECTED 1"), events);
        lane.runAll();
        assertEquals(List.of("REJECTED 1", "infer 2", "PROCESSED 2"), events);
    }

    @Test public void closeDuringInferenceDiscardsOnlyWaitingFrameUntilWorkerReturns() {
        ManualExecutor lane = new ManualExecutor();
        List<String> events = new ArrayList<>();
        AtomicReference<LatestFrameBroker<Integer>> owner = new AtomicReference<>();
        owner.set(new LatestFrameBroker<>(lane, value -> {
            owner.get().submit(2);
            owner.get().close();
            assertEquals(true, owner.get().busy());
            assertEquals(false, owner.get().submit(3));
            events.add("returned");
        }, (value, reason) -> events.add(reason + " " + value), 1, () -> events.add("idle")));
        owner.get().submit(1);
        lane.runAll();
        assertEquals(List.of("DISCARDED 2", "REJECTED 3", "returned", "PROCESSED 1"), events);
        assertEquals(false, owner.get().busy());
    }

    @Test public void delayedCancellationCannotDropResumedOrInProgressPresentation() {
        var callbacks = new ArrayDeque<Runnable>();
        List<String> events = new ArrayList<>();
        var owner = new AtomicReference<LatestFrameBroker<Integer>>();
        var current = new AtomicReference<Runnable>();
        var broker = new LatestFrameBroker<Integer>(callbacks::add, value -> {
            if (value == 2) {
                owner.get().submit(3);
                owner.get().discardTurn(current.get());
            }
            events.add("show " + value);
        }, (value, reason) -> events.add(reason + " " + value), 1, () -> {});
        owner.set(broker);
        broker.submit(1);
        Runnable obsolete = callbacks.remove();
        broker.discardPending();
        broker.submit(2);
        broker.discardTurn(obsolete);
        obsolete.run();
        current.set(callbacks.remove());
        current.get().run();
        callbacks.remove().run();
        broker.submit(4);
        Runnable denied = callbacks.remove();
        broker.discardTurn(denied);
        denied.run();
        assertEquals(List.of("DISCARDED 1", "show 2", "PROCESSED 2", "show 3", "PROCESSED 3",
                "DISCARDED 4"), events);
        assertEquals(false, broker.busy());
    }

    private static final class ManualExecutor implements Executor {
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

        @Override public void execute(Runnable command) { tasks.addLast(command); }

        void runOne() { tasks.removeFirst().run(); }

        void runAll() {
            while (!tasks.isEmpty()) tasks.removeFirst().run();
        }

        int pendingCount() { return tasks.size(); }
    }
}
