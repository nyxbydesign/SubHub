package com.subhub.app.service;

import com.subhub.app.detection.Detection;
import com.subhub.app.detection.text.TextDetectionStabilizer;
import com.subhub.app.detection.text.TextSmutConfig;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** Owns screenshot text from capture admission through recognition, confirmation and expiry. */
final class ScreenshotOcr {
    private static final long INTERVAL_MS = 3_000L;
    private static final long CONFIRM_INTERVAL_MS = 650L;
    private static final long MOTION_SETTLE_MS = 600L;
    static final long RESULT_TTL_MS = 5_000L;

    record Scope(long epoch, long scene, TextSmutConfig config, long revision) {}
    record Source(Scope scope, long motion, long scrollX, long scrollY,
                  int width, int height, CaptureViewport projection) {}

    final OwnedCaptureLifetime lifetime = new OwnedCaptureLifetime();
    private final TextDetectionStabilizer lines = new TextDetectionStabilizer();
    private final LongConsumer armExpiry;
    private volatile long revision;
    private Work active;
    private long cadenceFrom;
    private boolean confirmation;
    private Source previous;
    private volatile TextDetectionSnapshot snapshot = TextDetectionSnapshot.EMPTY;

    ScreenshotOcr(LongConsumer armExpiry) { this.armExpiry = armExpiry; }

    Scope bind(long epoch, long scene, TextSmutConfig config) {
        return new Scope(epoch, scene, config, revision);
    }

    boolean owns(Scope scope) { return scope.revision == revision; }

    synchronized Work begin(Scope scope, long now, long lastMotion) {
        if (active != null || !owns(scope) || delayMs(now, cadenceFrom, lastMotion, confirmation) > 0) {
            return null;
        }
        var ticket = lifetime.begin();
        if (ticket == null) return null;
        active = new Work(scope, ticket, now);
        return active;
    }

    /** Revocation invalidates results immediately. Only an SDK receipt can release submitted pixels. */
    final class Work {
        private final Scope scope;
        private final OwnedCaptureLifetime.Ticket ticket;
        private final long admittedAt;
        private Runnable release;

        private Work(Scope scope, OwnedCaptureLifetime.Ticket ticket, long admittedAt) {
            this.admittedAt = admittedAt;
            this.scope = scope;
            this.ticket = ticket;
        }

        boolean current() { return owns(scope) && ticket.current(); }

        synchronized void ownPixels(Runnable release) {
            if (this.release != null) throw new IllegalStateException("OCR input already owned");
            this.release = release;
        }

        synchronized void releasePixels() {
            if (release == null) return;
            release.run();
            release = null;
        }

        void finish(long completedAt) {
            releasePixels();
            synchronized (ScreenshotOcr.this) {
                if (active != this) return;
                // A retired call must not start a cooldown in the next scene.
                if (owns(scope) && completedAt > 0) cadenceFrom = completedAt;
                active = null;
            }
            ticket.close();
        }
    }

    /** A platform screen sample must already have completed. Only local ownership is checked here. */
    synchronized TextDetectionStabilizer.UpdateResult accept(
            Source origin, List<Detection> detections, long completedAt, BooleanSupplier current) {
        if (!owns(origin.scope) || !current.getAsBoolean()) return null;
        if (!origin.equals(previous) || !fresh(completedAt, snapshot.capturedAtUptimeMillis)) lines.clear();
        var result = lines.updateWithMetrics(origin.projection.map(detections), true);
        previous = origin;
        confirmation = result.needsConfirmation();
        snapshot = new TextDetectionSnapshot(result.getStableDetections(), origin.width, origin.height,
                origin.scrollX, origin.scrollY, completedAt, origin.scope.epoch, origin.scope.scene, origin.scope.config);
        if (!snapshot.detections.isEmpty()) armExpiry.accept(completedAt);
        return result;
    }

    InferenceScrollReprojector.TextSource source(long epoch, long scene, TextSmutConfig config, long now) {
        var current = snapshot;
        return current.epoch == epoch && current.sceneGeneration == scene && current.config == config
                && fresh(now, current.capturedAtUptimeMillis) ? current.source() : null;
    }

    synchronized boolean textChanged() {
        // Typing may replace a caption every frame. Preserve the normal request
        // interval from admission without extending it on a stale callback.
        if (active != null && owns(active.scope)) cadenceFrom = active.admittedAt;
        return invalidate();
    }

    synchronized boolean invalidate() {
        boolean displayed = !snapshot.detections.isEmpty();
        revision++;
        snapshot = TextDetectionSnapshot.EMPTY;
        previous = null;
        lines.clear();
        confirmation = false;
        return displayed;
    }

    synchronized void reset() {
        invalidate();
        cadenceFrom = 0;
    }

    static long delayMs(long now, long completed, long motion, boolean confirming) {
        long interval = confirming ? CONFIRM_INTERVAL_MS : INTERVAL_MS;
        long cadenceWait = completed <= 0L ? 0L : interval - (now - completed);
        long motionWait = motion <= 0L ? 0L : MOTION_SETTLE_MS - (now - motion);
        return Math.max(0L, Math.max(cadenceWait, motionWait));
    }

    static boolean fresh(long now, long captured) {
        return captured > 0L && now >= captured && now - captured <= RESULT_TTL_MS;
    }
}
