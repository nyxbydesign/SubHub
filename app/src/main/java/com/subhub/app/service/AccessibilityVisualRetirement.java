package com.subhub.app.service;

import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Serializes final visual-model disposal after the last producer can offer a frame. */
final class AccessibilityVisualRetirement {
    private final OwnedCaptureLifetime work = new OwnedCaptureLifetime();
    private volatile boolean failed;

    void start(Executor producer, Runnable discardPending,
               Executor fast, Runnable retireFast, Executor quality, Runnable retireQuality,
               Consumer<Throwable> reportFailure) {
        OwnedCaptureLifetime.Ticket submissions = work.begin();
        work.seal(() -> {});
        dispatch(submissions, producer, () -> {
            try {
                discardPending.run();
            } catch (RuntimeException | Error failure) {
                failed = true;
                reportFailure.accept(failure);
            } finally {
                try {
                    dispatch(submissions, fast, retireFast, reportFailure);
                    dispatch(submissions, quality, retireQuality, reportFailure);
                } finally {
                    submissions.close();
                }
            }
        }, reportFailure);
    }

    boolean drained() {
        return work.drained() && !failed;
    }

    private void dispatch(OwnedCaptureLifetime.Ticket submissions, Executor lane, Runnable action,
                          Consumer<Throwable> reportFailure) {
        try {
            work.dispatchContinuation(submissions, callback -> {
                if (lane == null) callback.run(); else lane.execute(callback);
                return true;
            }, () -> {
                try {
                    action.run();
                } catch (RuntimeException | Error failure) {
                    failed = true;
                    reportFailure.accept(failure);
                }
            });
        } catch (RuntimeException | Error uncertain) {
            failed = true;
            reportFailure.accept(uncertain);
        }
    }
}
