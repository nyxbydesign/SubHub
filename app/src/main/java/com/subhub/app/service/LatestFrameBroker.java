package com.subhub.app.service;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Single-flight worker that always processes the newest pending observation and drops stale work. */
final class LatestFrameBroker<T> implements AutoCloseable {
    enum Release { PROCESSED, REPLACED, DISCARDED, REJECTED }

    private final Executor executor;
    private final BiConsumer<T, Boolean> processor;
    private final BiConsumer<T, Release> disposer;
    private final Runnable idle;
    private final int maximumPerDispatch;
    private T pending;
    private boolean pendingDeferred;
    private IdleLease borrowed;
    private Turn turn;
    private boolean closed;
    private long dropped;

    LatestFrameBroker(Executor executor, Consumer<T> processor, Consumer<T> disposer) {
        this(executor, processor, disposer, Integer.MAX_VALUE);
    }

    LatestFrameBroker(Executor executor, Consumer<T> processor, Consumer<T> disposer,
            int maximumPerDispatch) {
        this(executor, processor, (value, reason) -> disposer.accept(value), maximumPerDispatch, () -> {});
    }

    LatestFrameBroker(Executor executor, Consumer<T> processor,
            BiConsumer<T, Release> disposer, int maximumPerDispatch, Runnable idle) {
        this(executor, (value, deferred) -> processor.accept(value), disposer, maximumPerDispatch, idle);
    }

    LatestFrameBroker(Executor executor, BiConsumer<T, Boolean> processor,
            BiConsumer<T, Release> disposer, int maximumPerDispatch, Runnable idle) {
        if (maximumPerDispatch < 1) throw new IllegalArgumentException("positive dispatch limit required");
        this.executor = executor;
        this.processor = processor;
        this.disposer = disposer;
        this.maximumPerDispatch = maximumPerDispatch;
        this.idle = idle;
    }

    /** Takes ownership even on rejection. A queued turn never owns a particular frame. */
    boolean submit(T value) {
        return submit(value, false);
    }

    /** Overlap is a property of this frame only, never of its queued executor turn. */
    boolean submit(T value, boolean mayOverlap) {
        if (value == null) return false;
        T replaced;
        boolean rejected;
        synchronized (this) {
            rejected = closed;
            if (rejected) replaced = null;
            else {
                replaced = pending;
                pending = value;
                pendingDeferred = borrowed != null && !mayOverlap;
                if (replaced != null) dropped++;
            }
        }
        if (rejected) {
            disposer.accept(value, Release.REJECTED);
            return false;
        }
        try {
            if (replaced != null) disposer.accept(replaced, Release.REPLACED);
        } finally {
            schedule();
        }
        return true;
    }

    synchronized long droppedCount() { return dropped; }
    synchronized boolean hasPending() { return pending != null; }
    synchronized boolean busy() { return turn != null || pending != null; }

    /**
     * Optional work can borrow an idle lane. A new frame stays replaceable until the loan
     * ends, without occupying the executor or delaying settings and shutdown barriers.
     */
    synchronized IdleLease tryBorrowIdle() {
        if (closed || busy() || borrowed != null) return null;
        return borrowed = new IdleLease();
    }

    synchronized long borrowedNanos() {
        return borrowed == null ? -1L : Math.max(0L, System.nanoTime() - borrowed.started);
    }

    final class IdleLease implements AutoCloseable {
        private final long started = System.nanoTime();

        private IdleLease() { }

        @Override public void close() {
            synchronized (LatestFrameBroker.this) {
                if (borrowed != this) return;
                borrowed = null;
            }
            schedule();
        }
    }

    private boolean ready() {
        return !closed && pending != null && (!pendingDeferred || borrowed == null);
    }

    private void schedule() {
        Turn next;
        synchronized (this) {
            if (turn != null || !ready()) return;
            turn = next = new Turn();
        }
        try {
            executor.execute(next);
        } catch (RuntimeException | Error failure) {
            T abandoned = null;
            synchronized (this) {
                // A throwing executor may still deliver its callback. Revoke only
                // this unentered turn, never a later submission or a running frame.
                if (turn == next && !next.entered) {
                    turn = null;
                    abandoned = pending;
                    pending = null;
                }
            }
            if (abandoned != null) disposer.accept(abandoned, Release.REJECTED);
            throw failure;
        }
    }

    private final class Turn implements Runnable {
        private boolean entered;

        @Override public void run() {
            T value;
            boolean deferred;
            synchronized (LatestFrameBroker.this) {
                if (turn != this || entered) return;
                entered = true;
                // An authorized overlapping submission can be replaced before this turn runs.
                // Its successor must satisfy its own admission policy.
                value = ready() ? pending : null;
                deferred = pendingDeferred;
                if (value != null) pending = null;
            }
            try {
                for (int i = 0; value != null; i++) {
                    try { processor.accept(value, deferred); }
                    finally { disposer.accept(value, Release.PROCESSED); }
                    if (i + 1 == maximumPerDispatch) break;
                    synchronized (LatestFrameBroker.this) {
                        if (!ready()) break;
                        value = pending;
                        deferred = pendingDeferred;
                        pending = null;
                    }
                }
            } finally {
                boolean notifyIdle;
                synchronized (LatestFrameBroker.this) {
                    turn = null;
                    notifyIdle = !closed && pending == null;
                }
                if (notifyIdle) idle.run();
                else schedule();
            }
        }
    }

    /** Invalidate queued delivery before a settings or model-lifecycle barrier. */
    void discardPending() { discardTurn(null); }

    /** Cancellation of a posted callback cannot take a later turn or an executing frame. */
    void discardTurn(Runnable scheduled) {
        T discarded;
        synchronized (this) {
            if (scheduled != null && (turn != scheduled || turn.entered)) return;
            discarded = pending;
            pending = null;
            if (turn != null && !turn.entered) turn = null;
        }
        if (discarded != null) disposer.accept(discarded, Release.DISCARDED);
    }

    @Override public void close() {
        synchronized (this) { closed = true; }
        discardPending();
    }

    /**
     * Optional async processor, leaving the original synchronous broker unchanged. Exactly one
     * current frame plus the newest pending frame is retained. Completion owns the last-use body;
     * signal only after real native work, and use a new effect admission for its final publication.
     */
    static <T> Async<T> async(Executor executor, AsyncProcessor<T> processor, Consumer<T> disposer) {
        return new Async<>(executor, processor, disposer);
    }
    interface AsyncProcessor<T> { void process(T frame, Completion completion); }
    interface Completion {
        /** Single use. No frame/resource access may follow this final-use body. */
        void complete(Runnable finalUse);
    }
    static final class Async<T> implements AutoCloseable {
        private final Executor executor;
        private final AsyncProcessor<T> processor;
        private final Consumer<T> disposer;
        private T pending;
        private Work current;
        private boolean scheduled, closed, failed;
        private int dispatches, disposals;
        private long dropped;
        private final java.util.List<T> failedDisposals = new java.util.ArrayList<>();
        Async(Executor executor, AsyncProcessor<T> processor, Consumer<T> disposer) {
            this.executor = java.util.Objects.requireNonNull(executor);
            this.processor = java.util.Objects.requireNonNull(processor);
            this.disposer = java.util.Objects.requireNonNull(disposer);
        }
        void submit(T value) {
            if (value == null) return;
            T replaced;
            synchronized (this) {
                if (closed || failed) replaced = value;
                else { replaced = pending; pending = value; if (replaced != null) dropped++; }
                if (replaced != null) disposals++;
            }
            if (replaced != null) disposePending(replaced);
            schedule();
        }
        synchronized long droppedCount() { return dropped; }
        synchronized boolean failed() { return failed; }
        synchronized boolean managedResourcesDrained() {
            return closed && !failed && pending == null && current == null && !scheduled
                    && dispatches == 0 && disposals == 0;
        }
        private void schedule() {
            Dispatch<T> dispatch;
            synchronized (this) {
                if (closed || failed || scheduled || current != null || pending == null
                        || dispatches != 0 || disposals != 0) return;
                scheduled = true; dispatches++; dispatch = new Dispatch<>(this);
            }
            try { executor.execute(dispatch); }
            catch (RuntimeException | Error uncertain) {
                // Generic execute may enqueue/run then throw. Keep this delivery until actual return.
                synchronized (this) { failed = true; }
                throw uncertain;
            } finally { dispatch.submissionReturned(); }
        }
        /** Detached queue callback: a retained duplicate cannot retain the broker after return. */
        private static final class Dispatch<T> implements Runnable {
            private final AtomicBoolean entered = new AtomicBoolean();
            private Async<T> owner;
            private boolean submitted, returned, retired;
            Dispatch(Async<T> owner) { this.owner = owner; }
            @Override public void run() {
                if (!entered.compareAndSet(false, true)) return;
                Async<T> exact;
                synchronized (this) { exact = owner; }
                try { if (exact != null) exact.process(); }
                finally {
                    exact = null;
                    synchronized (this) { returned = true; }
                    retire();
                }
            }
            void submissionReturned() { synchronized (this) { submitted = true; } retire(); }
            void retire() {
                Async<T> exact;
                synchronized (this) {
                    if (retired || !submitted || !returned) return;
                    retired = true; exact = owner; owner = null;
                }
                if (exact != null) exact.dispatchReturned();
            }
        }
        private void process() {
            Work work;
            synchronized (this) {
                scheduled = false;
                if (closed || failed || pending == null) work = null;
                else { work = new Work(pending); pending = null; current = work; }
            }
            if (work == null) return;
            try { processor.process(work.value, work.completion); }
            catch (RuntimeException | Error uncertain) {
                synchronized (this) { failed = true; }
                throw uncertain;
            } finally {
                synchronized (this) { work.processorReturned = true; }
                work.finish();
            }
        }
        private void dispatchReturned() {
            synchronized (this) { dispatches--; }
            schedule();
        }
        /** One-use completion admission; retained duplicate callbacks have no owner target. */
        private static final class CompletionRelay implements Completion {
            private Consumer<Runnable> target;
            CompletionRelay(Consumer<Runnable> target) { this.target = target; }
            @Override public void complete(Runnable finalUse) {
                java.util.Objects.requireNonNull(finalUse);
                Consumer<Runnable> exact;
                synchronized (this) { exact = target; target = null; }
                if (exact != null) exact.accept(finalUse);
            }
        }
        private final class Work {
            private T value;
            private boolean processorReturned, completionEntered, completionReturned, retiring;
            final Completion completion = new CompletionRelay(this::complete);
            Work(T value) { this.value = value; }
            private void complete(Runnable finalUse) {
                java.util.Objects.requireNonNull(finalUse);
                synchronized (Async.this) {
                    if (completionEntered) return;
                    completionEntered = true;
                }
                try { finalUse.run(); }
                catch (RuntimeException | Error uncertain) {
                    synchronized (Async.this) { failed = true; }
                    throw uncertain;
                } finally {
                    synchronized (Async.this) { completionReturned = true; }
                    finish();
                }
            }
            void finish() {
                T retired;
                synchronized (Async.this) {
                    if (retiring || !processorReturned || !completionReturned) return;
                    retiring = true; disposals++; retired = value;
                }
                boolean returned = false;
                try { disposer.accept(retired); returned = true; }
                catch (RuntimeException | Error uncertain) {
                    synchronized (Async.this) { failed = true; }
                    throw uncertain;
                } finally {
                    synchronized (Async.this) {
                        disposals--;
                        // A failed disposer retains the exact frame and occupancy; never retry it.
                        if (returned) { value = null; if (current == this) current = null; }
                    }
                }
                schedule();
            }
        }
        private void disposePending(T value) {
            try { disposer.accept(value); }
            catch (RuntimeException | Error uncertain) {
                synchronized (this) { failed = true; failedDisposals.add(value); }
                throw uncertain;
            } finally { synchronized (this) { disposals--; } }
        }
        @Override public void close() {
            T retired;
            synchronized (this) {
                if (closed) return;
                closed = true; retired = pending; pending = null;
                if (retired != null) disposals++;
            }
            if (retired != null) disposePending(retired);
            // Current work and accepted dispatch are not cancelled or acknowledged here.
        }
    }
}
