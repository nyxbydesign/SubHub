package com.subhub.app.service;

import java.util.concurrent.atomic.AtomicBoolean;

/** One replaceable timer for quality admission, with a separate wake on text release. */
final class QualityWake {
    private final AccessibilityCaptureScheduler.Queue queue;
    private final Runnable wake;
    private final AtomicBoolean textActive;
    private Timer pending;
    private boolean waitingForText;

    QualityWake(AccessibilityCaptureScheduler.Queue queue, Runnable wake, AtomicBoolean textActive) {
        this.textActive = textActive;
        this.queue = queue;
        this.wake = wake;
    }

    /** The caller still owns admission. False means it should try the runner now. */
    boolean defer(long now, long retryMillis, long lifetimeMillis) {
        Timer old;
        long delay;
        synchronized (this) {
            if (lifetimeMillis == Long.MAX_VALUE) return true;
            // Registration and release share this monitor. If the scan already finished,
            // read the new state here instead of parking until expiry after a lost wake.
            waitingForText = lifetimeMillis > 0 && textActive.get();
            delay = waitingForText ? lifetimeMillis : Math.min(retryMillis, lifetimeMillis);
            old = pending;
            if (delay > 0) {
                long deadline = now + delay;
                if (old != null && old.deadline <= deadline) return true;
                Timer next = new Timer(deadline);
                next.handle = queue.schedule(next, delay);
                pending = next;
            } else {
                pending = null;
            }
        }
        if (old != null) old.handle.cancel();
        return delay > 0;
    }

    void textFinished() {
        synchronized (this) {
            textActive.set(false);
            if (!waitingForText) return;
            waitingForText = false;
        }
        wake.run();
    }

    void cancel() {
        Timer old;
        synchronized (this) {
            waitingForText = false;
            old = pending;
            pending = null;
        }
        if (old != null) old.handle.cancel();
    }

    private final class Timer implements Runnable {
        final long deadline;
        AccessibilityCaptureScheduler.Cancellation handle;

        Timer(long deadline) { this.deadline = deadline; }

        @Override public void run() {
            synchronized (QualityWake.this) {
                if (pending != this) return;
                pending = null;
            }
            wake.run();
        }
    }
}
