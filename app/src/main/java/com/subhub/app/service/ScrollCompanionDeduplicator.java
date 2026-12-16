package com.subhub.app.service;

import com.subhub.app.censor.engine.ScrollCompanionTiming;

/** Coalesces a proven absolute/explicit companion pair, never same-producer motion. */
final class ScrollCompanionDeduplicator {
    // A provisional WebView has no trusted cache identity. Only its endpoint can
    // corroborate an exact duplicate from a previously observed delta producer.
    record WebSample(int window, long cameraY, int position, int range) {}
    private WebSample previous;
    private long deltaProducer;
    private boolean pending;
    private long document, surface, producer, sourceTime, receivedTime;
    private int width, height, dx, dy;

    boolean observe(long document, long surface, long producer, int width, int height,
            boolean trustedAbsolute, boolean reusedCompanion,
            AccessibilityScrollMotionResolver.Motion.Evidence evidence,
            int dx, int dy, long sourceTime, long receivedTime) {
        return observe(document, surface, producer, width, height, trustedAbsolute, reusedCompanion,
                evidence, dx, dy, sourceTime, receivedTime, null);
    }

    boolean observe(long document, long surface, long producer, int width, int height,
            boolean trustedAbsolute, boolean reusedCompanion,
            AccessibilityScrollMotionResolver.Motion.Evidence evidence,
            int dx, int dy, long sourceTime, long receivedTime, WebSample web) {
        boolean valid = surface != 0 && producer != 0 && width > 0 && height > 0
                && ScrollCompanionTiming.timely(sourceTime, receivedTime);
        boolean sameScope = this.document == document && this.surface == surface
                && this.width == width && this.height == height;
        boolean sameWeb = sameScope && previous != null && web != null && previous.window == web.window
                && sourceTime >= this.sourceTime && receivedTime >= this.receivedTime
                && receivedTime - this.receivedTime <= ScrollSurfaceHysteresis.MAX_LOW_REUSE_MS;
        boolean delta = web != null && web.range == 0 && web.position == 0 && dx == 0 && dy != 0
                && evidence == AccessibilityScrollMotionResolver.Motion.Evidence.EXPLICIT;
        boolean duplicate = pending && valid && reusedCompanion
                && evidence == AccessibilityScrollMotionResolver.Motion.Evidence.EXPLICIT
                && sameScope && this.producer != producer
                && (previous == null || (sameWeb && delta && producer == deltaProducer
                        && web.cameraY == previous.position))
                && this.dx == dx && this.dy == dy
                && ScrollCompanionTiming.follows(this.sourceTime, this.receivedTime, sourceTime, receivedTime);
        // Require an uninterrupted sequence of delta, position, boundary and matching delta.
        // The camera must already match both absolute observations without any rebasing.
        boolean baseline = sameWeb && previous.range == 0 && deltaProducer != 0
                && producer != deltaProducer && web.range > 0 && web.position > 0 && web.position < web.range
                && dx == 0 && dy == 0 && web.cameraY == web.position
                && previous.cameraY - this.dy == web.cameraY
                && evidence == AccessibilityScrollMotionResolver.Motion.Evidence.NONE;
        boolean boundary = sameWeb && !pending && deltaProducer != 0 && this.producer == producer
                && previous.range > 0 && web.range == previous.range
                && (web.position == 0 || web.position == web.range)
                && web.cameraY == previous.position && web.cameraY - dy == web.position && dx == 0
                && evidence == AccessibilityScrollMotionResolver.Motion.Evidence.ABSOLUTE;
        previous = valid && reusedCompanion && !duplicate && (delta || baseline || boundary) ? web : null;
        if (previous == null) deltaProducer = 0;
        else if (delta) deltaProducer = producer;
        pending = valid && (dx != 0 || dy != 0)
                && evidence == AccessibilityScrollMotionResolver.Motion.Evidence.ABSOLUTE
                && (trustedAbsolute && !reusedCompanion || previous != null && boundary);
        if (pending || previous != null) {
            this.document = document;
            this.surface = surface;
            this.producer = producer;
            this.width = width;
            this.height = height;
            this.dx = dx;
            this.dy = dy;
            this.sourceTime = sourceTime;
            this.receivedTime = receivedTime;
        }
        return duplicate;
    }

    void reset() {
        pending = false;
        previous = null;
        deltaProducer = 0;
    }
}
