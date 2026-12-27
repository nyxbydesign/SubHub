package com.subhub.app.service;

import com.subhub.app.diagnostics.CensorLabCensorSession;

import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Invalidates asynchronous screenshot results whenever the foreground capture cycle changes. */
final class CaptureEpoch {
    // Foreground changes may advance the token, but only a completed scene reset
    // can adopt another recording owner. Publish both in one volatile write.
    private record Cycle(long token, CensorLabCensorSession.Stamp recording) {}
    private volatile Cycle cycle = new Cycle(0L, CensorLabCensorSession.stamp());

    // Only the main thread begins or ends recognition. A selected-to-selected
    // foreground change fences pixels but must not strand the model's ready callback.
    private long sequence;
    private volatile long activation;

    void beginActivation() {
        invalidate();
        activation = ++sequence;
    }

    void endActivation() {
        activation = 0;
        invalidate();
    }

    long activation() { return activation; }

    record Startup(long session, long frame) {}

    Startup startup() { return new Startup(activation, token()); }

    boolean ownsStartup(Startup startup) {
        return startup.session == activation && (startup.session != 0 || startup.frame == token());
    }

    /** Preserve retirement order across both queues without rebinding delayed work to a new activation. */
    void enqueueStartup(Executor capture, Executor inference, BooleanSupplier screenCurrent,
            Consumer<Startup> initialize) {
        Startup owner = startup();
        capture.execute(() -> {
            if (!ownsStartup(owner)) return;
            inference.execute(() -> {
                // Screen eligibility can block while recognition is stopped and restarted.
                if (ownsStartup(owner) && screenCurrent.getAsBoolean() && ownsStartup(owner)) {
                    initialize.accept(owner);
                }
            });
        });
    }

    long token() { return cycle.token; }

    synchronized void invalidate() {
        cycle = new Cycle(cycle.token + 1L, cycle.recording);
    }

    boolean recordingCurrent() { return cycle.recording.isCurrent(); }

    synchronized void afterRecordingReset(CensorLabCensorSession.Stamp recording) {
        cycle = new Cycle(cycle.token + 1L, recording);
    }

    boolean accepts(long token, boolean serviceRunning, boolean recognitionActive) {
        Cycle current = cycle;
        return serviceRunning && recognitionActive && token == current.token
                && current.recording.isCurrent();
    }

    boolean allowsNormalEffects(long token) {
        Cycle current = cycle;
        return token == current.token && current.recording.isCurrent()
                && CensorLabCensorSession.allowsNormalCensorEffects(current.recording.active);
    }
}
