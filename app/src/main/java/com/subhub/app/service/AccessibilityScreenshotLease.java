package com.subhub.app.service;

/** A screenshot callback can return before its result buffer leaves the quality lane. */
final class AccessibilityScreenshotLease {
    private final OwnedCaptureLifetime.Ticket ticket;
    private boolean callbackReturned;
    private boolean bufferReleased;

    static AccessibilityScreenshotLease begin(OwnedCaptureLifetime lifetime) {
        OwnedCaptureLifetime.Ticket ticket = lifetime.begin();
        return ticket == null ? null : new AccessibilityScreenshotLease(ticket);
    }

    private AccessibilityScreenshotLease(OwnedCaptureLifetime.Ticket ticket) {
        this.ticket = ticket;
    }

    boolean current() { return ticket.current(); }

    void bufferReleased() {
        boolean done;
        synchronized (this) {
            bufferReleased = true;
            done = callbackReturned;
        }
        if (done) ticket.close();
    }

    void callbackReturned() {
        boolean done;
        synchronized (this) {
            callbackReturned = true;
            done = bufferReleased;
        }
        if (done) ticket.close();
    }
}
