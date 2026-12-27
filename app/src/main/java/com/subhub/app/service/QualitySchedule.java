package com.subhub.app.service;

import java.util.function.LongSupplier;

/** Coordinates optional detector timing across the capture, FAST and quality workers. */
final class QualitySchedule {
    static final long MOTION_SETTLE_MS = 130L;
    private static final long REFRESH_MS = 500L;
    private static final long SLOW_REFRESH_MS = 1_000L;
    private static final long SLOW_RUNTIME_MS = 180L;
    private static final long DEFAULT_BUDGET_MS = 160L;
    private static final long EXECUTION_GUARD_MS = 16L;
    private static final long MAX_BUDGET_MS = 600L;
    private static final long RESERVED_TICK_MS = 300L;
    private static final long DISPATCH_GUARD_MS = 48L;

    record Reservation(long until) {}
    record Budget(long available, long required, long lastDuration) {
        boolean fits() { return Math.max(0L, available) >= Math.max(0L, required); }
    }
    private static final Reservation NONE = new Reservation(0L);
    private final LongSupplier document;
    private Reservation reserved = NONE;
    private long completedAt;
    private long duration;

    QualitySchedule(LongSupplier document) {
        this.document = document;
    }

    synchronized void completed(long sourceDocument, long readyAt, long elapsed) {
        if (sourceDocument != document.getAsLong()) return;
        completedAt = readyAt;
        duration = elapsed;
    }

    /** A fresh matching crop advances cadence without shrinking the next native budget. */
    synchronized void reused(long sourceDocument, long readyAt) {
        if (sourceDocument == document.getAsLong()) completedAt = readyAt;
    }

    synchronized void reserve(long sourceDocument, long now) {
        if (sourceDocument != document.getAsLong()) return;
        // The deadline can be identical even when a new offer owns the next turn.
        reserved = new Reservation(Math.max(reserved.until(), now + reservationWindowMs(duration)));
    }

    synchronized Reservation reservation() { return reserved; }

    synchronized void release(Reservation owner) {
        if (reserved == owner) reserved = NONE;
    }

    synchronized void cancelReservation() { reserved = NONE; }

    synchronized void reset() {
        reserved = NONE;
        completedAt = 0L;
        duration = 0L;
    }

    synchronized Budget budget(long lastDispatch, long now) {
        return new Budget(Math.max(availableSlackMs(lastDispatch, now), reserved.until() - now),
                executionBudgetMs(duration), duration);
    }

    // Only serialized quality passes wait for a settled frame and an idle FAST lane.
    synchronized boolean refinementDue(long now, long lastMotion, boolean firstFrameReported,
            boolean fastPending) {
        if (fastPending || lastMotion > 0L && now - lastMotion < MOTION_SETTLE_MS) return false;
        long interval = duration >= SLOW_RUNTIME_MS ? SLOW_REFRESH_MS : REFRESH_MS;
        return !firstFrameReported || now - completedAt >= interval;
    }

    /** Capture is already due, so only the unspent reservation can fund a new detail pass.
     * An admitted pass owns the rest of its window even if its original cost no longer fits. */
    synchronized long captureHoldUntil(long now, long lastMotion, long dutyDelay,
            boolean waiting, boolean textActive, boolean executing) {
        long until = reserved.until();
        if (now >= until || lastMotion > 0L && now - lastMotion < MOTION_SETTLE_MS) return 0L;
        if (executing) return until;
        if (!waiting || textActive) return 0L;
        long remaining = until - now - dutyDelay;
        return new Budget(remaining, executionBudgetMs(duration), duration).fits() ? until : 0L;
    }

    static long availableSlackMs(long lastDispatch, long now) {
        if (lastDispatch <= 0L) return 0L;
        return Math.max(0L, lastDispatch + AccessibilityCaptureScheduler.PLATFORM_INTERVAL_MS - now);
    }

    static long executionBudgetMs(long elapsed) {
        if (elapsed <= 0L) return DEFAULT_BUDGET_MS;
        return Math.max(140L, Math.min(MAX_BUDGET_MS, elapsed + EXECUTION_GUARD_MS));
    }

    static long reservationWindowMs(long elapsed) {
        return Math.max(RESERVED_TICK_MS, executionBudgetMs(elapsed) + DISPATCH_GUARD_MS);
    }

    static boolean submissionCurrent(long sourceGeneration, long currentGeneration,
            long sourceSequence, long currentSequence) {
        return sourceGeneration == currentGeneration && sourceSequence == currentSequence;
    }
}
