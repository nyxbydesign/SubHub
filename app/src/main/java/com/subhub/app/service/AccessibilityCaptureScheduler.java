package com.subhub.app.service;

import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Owns Accessibility screenshot dispatch, image admission and the handoff to inference.
 *
 * <p>Completion, settled-content demand and quality release may wake the same deadline. They do
 * not create independent polling phases. The platform spacing belongs to actual API dispatches
 * and survives scene changes and stop/start. Stopping never pretends an outstanding callback
 * completed: its identity must release ownership before another request can start.</p>
 */
final class AccessibilityCaptureScheduler {
    // AOSP enforces a strict >333 ms per-window request interval. Schedule at the first safe
    // millisecond instead of leaving an extra 16 ms idle on every capture.
    static final long PLATFORM_INTERVAL_MS = 334L;

    interface Cancellation { void cancel(); }

    interface Queue {
        /** Enqueue, never invoke inline. The task may still arrive after cancellation. */
        Cancellation schedule(Runnable task, long delayMillis);
    }

    private final LongSupplier clock;
    private final Queue queue;
    private final Runnable admission;
    private final long minimumIntervalMillis;
    private boolean active;
    private long session;
    private long timerVersion;
    private long requestSequence;
    private enum Stage { LOOKUP, DISPATCHED, PREPARING, SUBMITTED, RETIRED }

    private static final class Attempt {
        final long id, session;
        Stage stage = Stage.LOOKUP;
        boolean ownsSettled;
        long sampledAt;

        Attempt(long id, long session) {
            this.id = id;
            this.session = session;
        }
    }

    private Attempt request;
    private boolean settledPending;
    private long lastSubmittedSample = -1L;
    private long lastDispatchMillis = -1L;
    private long retryNotBeforeMillis;
    private long deadline = Long.MAX_VALUE;
    private Cancellation pending;

    AccessibilityCaptureScheduler(LongSupplier clock, Queue queue, Runnable admission,
            long minimumIntervalMillis) {
        if (minimumIntervalMillis <= 0L) throw new IllegalArgumentException("interval");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.queue = Objects.requireNonNull(queue, "queue");
        this.admission = Objects.requireNonNull(admission, "admission");
        this.minimumIntervalMillis = minimumIntervalMillis;
    }

    synchronized boolean startIfInactive() {
        if (active) return false;
        start();
        return true;
    }

    synchronized void start() {
        cancelTimer();
        session++;
        active = true;
        lastSubmittedSample = -1L;
        wakeAt(clock.getAsLong());
    }

    synchronized void stop() {
        active = false;
        session++;
        cancelTimer();
    }

    synchronized boolean inFlight() { return request != null; }

    /** Coalesce motion, but never let an earlier screenshot acknowledge a later change. */
    synchronized void requestSettledFrame() {
        settledPending = true;
        if (request != null) request.ownsSettled = false;
    }

    synchronized boolean needsSettledFrame() { return settledPending; }

    /** Retire the scene without releasing an SDK callback or changing platform spacing. */
    synchronized void resetScene() {
        settledPending = false;
        lastSubmittedSample = -1L;
        if (request != null && request.stage != Stage.LOOKUP) request.stage = Stage.RETIRED;
    }

    synchronized boolean ownsLookup(long requestId) {
        return owns(requestId, Stage.LOOKUP);
    }

    private boolean owns(long id, Stage stage) {
        return active && request != null && request.id == id
                && request.session == session && request.stage == stage;
    }

    /** Motion can share readback only if this screenshot could enter inference. */
    synchronized boolean inferenceDue(long id, long sampledAt, long interval) {
        return owns(id, Stage.DISPATCHED) && (settledPending || lastSubmittedSample < 0L
                || sampledAt - lastSubmittedSample >= interval);
    }

    synchronized boolean beginInference(long id, long sampledAt, long interval) {
        if (!inferenceDue(id, sampledAt, interval)) return false;
        request.stage = Stage.PREPARING;
        request.sampledAt = sampledAt;
        return true;
    }

    /** Failed preparation or refused submissions consume neither time nor settled demand. */
    synchronized void inferenceSubmitted(long id, boolean settled) {
        if (!owns(id, Stage.PREPARING)) return;
        request.stage = Stage.SUBMITTED;
        lastSubmittedSample = request.sampledAt;
        if (settled && request.ownsSettled) settledPending = false;
    }

    synchronized long lastDispatchMillis() { return lastDispatchMillis; }

    synchronized long retryNotBeforeMillis() { return retryNotBeforeMillis; }

    synchronized long nextEligibleMillis() {
        long platformDeadline = lastDispatchMillis < 0L ? 0L
                : addSaturated(lastDispatchMillis, minimumIntervalMillis);
        return Math.max(platformDeadline, retryNotBeforeMillis);
    }

    /** Coalesce requests, preserving an already earlier wake-up. Admission rechecks all gates. */
    synchronized void wakeAt(long requestedDeadline) {
        if (!active || request != null) return;
        long now = Math.max(0L, clock.getAsLong());
        long target = Math.max(now, Math.max(requestedDeadline, nextEligibleMillis()));
        if (pending != null && deadline <= target) return;
        cancelTimer();
        final long expectedSession = session;
        final long expectedTimer = timerVersion;
        deadline = target;
        try {
            pending = queue.schedule(() -> fire(expectedSession, expectedTimer), target - now);
        } catch (RuntimeException failure) {
            deadline = Long.MAX_VALUE;
            pending = null;
            timerVersion++;
            throw failure;
        }
    }

    /** Returns zero when stopped, too early, or still awaiting the previous callback. */
    synchronized long acquire(long now) {
        if (!active || request != null) return 0L;
        if (now < nextEligibleMillis()) {
            wakeAt(nextEligibleMillis());
            return 0L;
        }
        cancelTimer();
        request = new Attempt(++requestSequence, session);
        return request.id;
    }

    /** Call immediately before the platform API, not before foreground-window resolution. */
    synchronized boolean dispatched(long requestId, long now) {
        if (!owns(requestId, Stage.LOOKUP) || now < nextEligibleMillis()) return false;
        request.stage = Stage.DISPATCHED;
        request.ownsSettled = settledPending;
        lastDispatchMillis = now;
        return true;
    }

    /** The API may spend time in Binder. Its return is a conservative end of dispatch, not pixels. */
    synchronized void dispatchReturned(long requestId, long now) {
        if (request != null && requestId == request.id && request.stage != Stage.LOOKUP) {
            lastDispatchMillis = Math.max(lastDispatchMillis, now);
        }
    }

    /** An old/duplicate callback cannot release or reschedule a different request. */
    synchronized boolean finish(long requestId, long notBeforeMillis) {
        if (request == null || request.id != requestId) return false;
        request = null;
        // Unlike a quality reservation's soft timer, recovery backoff cannot be shortened by
        // scroll/quality wake-ups when a pre-dispatch failure produced no platform timestamp.
        retryNotBeforeMillis = Math.max(retryNotBeforeMillis, notBeforeMillis);
        if (active) wakeAt(notBeforeMillis);
        return true;
    }

    private void fire(long expectedSession, long expectedTimer) {
        synchronized (this) {
            if (!active || session != expectedSession || timerVersion != expectedTimer) return;
            pending = null;
            deadline = Long.MAX_VALUE;
            timerVersion++;
        }
        // The caller checks recognition/epoch again; never hold our lock across platform work.
        admission.run();
    }

    private void cancelTimer() {
        timerVersion++;
        Cancellation old = pending;
        pending = null;
        deadline = Long.MAX_VALUE;
        if (old != null) old.cancel();
    }

    private static long addSaturated(long value, long increment) {
        return value > Long.MAX_VALUE - increment ? Long.MAX_VALUE : value + increment;
    }
}
