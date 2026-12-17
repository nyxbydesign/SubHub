package com.subhub.app.service;

import java.util.concurrent.atomic.AtomicLong;

/** Invalidates asynchronous screenshot results whenever the foreground capture cycle changes. */
final class CaptureEpoch {
    private final AtomicLong value = new AtomicLong();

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

    long token() {
        return value.get();
    }

    void invalidate() {
        value.incrementAndGet();
    }

    boolean accepts(long token, boolean serviceRunning, boolean recognitionActive) {
        return serviceRunning && recognitionActive && token == value.get();
    }
}
