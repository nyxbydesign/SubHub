package com.subhub.app.service;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;

/** Owns pending and displayed evidence with one source-clock expiry on the UI queue. */
final class QualityPresentationSlot<T, B> {
    interface Queue {
        boolean post(Runnable action, long delayMillis);
    }

    private final LongSupplier clock;
    private final ToLongFunction<T> expiresAt;
    private final Queue queue;
    private final Consumer<Runnable> cancel;
    private final Consumer<B> restore;
    private Wake wake;

    QualityPresentationSlot(LongSupplier clock, ToLongFunction<T> expiresAt, Queue queue,
            Consumer<Runnable> cancel, Consumer<B> restore) {
        this.clock = clock;
        this.expiresAt = expiresAt;
        this.queue = queue;
        this.cancel = cancel;
        this.restore = restore;
    }

    enum Stage { STAGED, REPLACED, STALE, REJECTED }

    private long revision;
    private T value;
    // A verified crop can finish before its own FAST tick. That tick still belongs
    // to the preceding source. Later ticks see only the newest staged result.
    private T preceding;
    private long precedingTick;

    synchronized T forFast(long sequence) {
        return preceding != null && sequence == precedingTick ? preceding : value;
    }

    private void clearPending() {
        value = null;
        preceding = null;
    }
    private T displayed;
    private B basis;

    synchronized T get() { return value; }
    synchronized T displayed() { return displayed; }
    synchronized B basis() { return basis; }

    /** A FAST-only display may provide a basis before any optional refinement arrives. */
    synchronized void markDisplayed(T source, B restoreBasis) {
        basis = java.util.Objects.requireNonNull(restoreBasis);
        displayed = source;
        cancelIfEmpty();
    }

    synchronized void clearDisplay() {
        displayed = null;
        basis = null;
        cancelIfEmpty();
    }

    /** Release exactly this source and return only the geometry it actually overlaid. */
    synchronized B expire(T source) {
        if (source == null) return null;
        if (value == source) clearPending();
        if (preceding == source) preceding = null;
        if (displayed != source) {
            cancelIfEmpty();
            return null;
        }
        B restore = basis;
        clearDisplay();
        return restore;
    }

    /** Screen and camera checks can block. No slot lock is held during validation. */
    Stage stage(T source, BooleanSupplier current) {
        return stage(source, current, null, 0);
    }

    Stage stage(T source, BooleanSupplier current, T eligiblePrevious, long consumerSequence) {
        long before;
        synchronized (this) { before = revision; }
        if (!current.getAsBoolean()) return Stage.STALE;
        synchronized (this) {
            if (before != revision) return Stage.STALE;
            if (!arm(expiresAt.applyAsLong(source))) return Stage.REJECTED;
            Stage result = value == null ? Stage.STAGED : Stage.REPLACED;
            preceding = eligiblePrevious == value ? eligiblePrevious : null;
            precedingTick = consumerSequence;
            value = source;
            revision++;
            return result;
        }
    }

    /** Even an empty slot can have a writer validating the previous scene. */
    synchronized T invalidate() {
        revision++;
        T previous = value;
        clearPending();
        cancelIfEmpty();
        return previous;
    }

    /** A consumer dropping one stale result must not revoke a newer source in flight. */
    synchronized boolean discard(T expected) {
        if (preceding != null && preceding == expected) {
            preceding = null;
            return true;
        }
        if (value != expected) return false;
        clearPending();
        cancelIfEmpty();
        return true;
    }

    private void cancelIfEmpty() {
        if (value != null || displayed != null || wake == null) return;
        Wake old = wake;
        wake = null;
        cancel.accept(old);
    }

    // A replacement may move the deadline earlier, never postpone a displayed source.
    // Later replacements share the existing wake without retaining their predecessors.
    private boolean arm(long deadline) {
        Wake old = wake;
        if (old != null && old.deadline <= deadline) return true;
        Wake next = new Wake(deadline);
        if (!queue.post(next, Math.max(1L, deadline - clock.getAsLong()))) return false;
        wake = next;
        if (old != null) cancel.accept(old);
        return true;
    }

    private final class Wake implements Runnable {
        final long deadline;
        Wake(long deadline) { this.deadline = deadline; }

        @Override public void run() {
            synchronized (QualityPresentationSlot.this) {
                if (wake != this) return;
                wake = null;
                long now = clock.getAsLong();
                if (value != null && expiresAt.applyAsLong(value) <= now) clearPending();
                if (preceding != null && expiresAt.applyAsLong(preceding) <= now) preceding = null;
                B base = displayed != null && expiresAt.applyAsLong(displayed) <= now
                        ? expire(displayed) : null;
                if (value != null || displayed != null) {
                    long next = Math.min(value == null ? Long.MAX_VALUE : expiresAt.applyAsLong(value),
                            displayed == null ? Long.MAX_VALUE : expiresAt.applyAsLong(displayed));
                    if (preceding != null) next = Math.min(next, expiresAt.applyAsLong(preceding));
                    if (!arm(next)) {
                        // A closed queue cannot guarantee another expiry. Retire only
                        // supplemental evidence, preserving any FAST-only basis.
                        clearPending();
                        if (displayed != null) base = expire(displayed);
                    }
                }
                if (base != null) restore.accept(base);
            }
        }
    }

    /** Acquisition and display replacement share the caller's slot lock. */
    synchronized boolean acquireForFast(T expected, boolean retain, long sequence) {
        if (expected == null || forFast(sequence) != expected) return false;
        if (expected == preceding) {
            preceding = null;
            return true;
        }
        return acquire(expected, retain);
    }

    synchronized boolean acquire(T expected, boolean retain) {
        if (value != expected) return false;
        if (!retain) clearPending();
        return true;
    }
}
