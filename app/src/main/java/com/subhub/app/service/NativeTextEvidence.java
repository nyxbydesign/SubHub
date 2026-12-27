package com.subhub.app.service;

import com.subhub.app.detection.Detection;
import com.subhub.app.detection.text.TextDetectionStabilizer;
import com.subhub.app.detection.text.TextSmutConfig;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** One writer for native caption confirmation, display coordinates and expiry. */
final class NativeTextEvidence {
    static final long STALE_TTL_MS = 1_000L;

    record Frame(long epoch, TextSmutConfig config, long scene, long content, long motion, long lookup,
                 int width, int height, long x, long y) {
        boolean sameScene(Frame other) {
            return other != null && epoch == other.epoch && scene == other.scene && config == other.config;
        }
    }

    /** Targeted refresh may only confirm its exact full scan, once. */
    record Scan(Frame frame, TextDetectionStabilizer.UpdateResult result, int number) {}

    private final TextDetectionStabilizer lines = new TextDetectionStabilizer();
    private final LongSupplier uptime;
    private final Runnable armExpiry;
    private final Runnable cancelExpiry;
    private final Runnable retireOcr;
    private volatile TextDetectionSnapshot snapshot = TextDetectionSnapshot.EMPTY;
    // OCR reads this without taking the native lock, including from its own commit lock.
    private volatile boolean candidates;
    private Frame previous;
    private Scan pending;
    private int scans;
    private long revision;
    private long invalidatedAt;

    NativeTextEvidence(LongSupplier uptime, Runnable armExpiry, Runnable cancelExpiry, Runnable retireOcr) {
        this.uptime = uptime;
        this.armExpiry = armExpiry;
        this.cancelExpiry = cancelExpiry;
        this.retireOcr = retireOcr;
    }

    boolean hasCandidates() { return candidates; }
    TextDetectionSnapshot snapshot() { return snapshot; }
    synchronized long revision() { return revision; }

    /** Caller samples the platform before entry. The final check reads local state only. */
    synchronized Scan scan(long observedRevision, Frame frame, List<Detection> mapped,
            boolean bridge, BooleanSupplier current) {
        if (revision != observedRevision || !current.getAsBoolean()) return null;
        if (!frame.sameScene(previous)) {
            lines.clear();
            scans = 0;
        }
        var result = lines.updateWithMetrics(mapped, bridge, new TextDetectionStabilizer.ScanScope(
                frame.epoch, frame.scene, frame.content, frame.motion));
        previous = frame;
        revision++;
        var scan = new Scan(frame, result, ++scans);
        candidates = !mapped.isEmpty();
        if (candidates) retireOcr.run();
        // Keep the last complete coordinates until new candidates are resolved.
        pending = result.getPendingCandidates() == 0 ? null : scan;
        if (pending == null) publish(frame, result);
        return scan;
    }

    synchronized boolean awaits(Scan scan) {
        return scan != null && pending == scan;
    }

    synchronized TextDetectionStabilizer.UpdateResult confirm(
            Scan scan, List<Detection> mapped, BooleanSupplier current) {
        if (!awaits(scan) || !current.getAsBoolean()) return null;
        pending = null;
        revision++;
        var result = lines.confirmSubset(mapped);
        publish(scan.frame, result);
        return result;
    }

    private void publish(Frame frame, TextDetectionStabilizer.UpdateResult result) {
        snapshot = new TextDetectionSnapshot(result.getStableDetections(), frame.width, frame.height,
                frame.x, frame.y, uptime.getAsLong(), frame.epoch, frame.scene, frame.config);
        invalidatedAt = 0;
        cancelExpiry.run();
    }

    synchronized void invalidate(boolean moved) {
        revision++;
        pending = null;
        if (moved) {
            scans = 0;
            candidates = false;
        }
        if (snapshot.detections.isEmpty() || invalidatedAt != 0) return;
        invalidatedAt = uptime.getAsLong();
        armExpiry.run();
    }

    synchronized void reset() {
        revision++;
        previous = null;
        pending = null;
        scans = 0;
        candidates = false;
        lines.clear();
        snapshot = TextDetectionSnapshot.EMPTY;
        invalidatedAt = 0;
        cancelExpiry.run();
    }

    synchronized InferenceScrollReprojector.TextSource source(
            TextDetectionSnapshot observed, long epoch, long scene, TextSmutConfig config, long now) {
        TextDetectionSnapshot live = snapshot;
        if (config == null || observed.epoch != epoch || observed.sceneGeneration != scene
                || observed.config != config || live.epoch != epoch || live.sceneGeneration != scene
                || live.config != config || !isFresh(now, live.capturedAtUptimeMillis, invalidatedAt)) return null;
        return live.source();
    }

    static boolean isFresh(long now, long captured, long invalidated) {
        if (captured <= 0L || now < captured) return false;
        if (invalidated < captured) return true;
        return now >= invalidated && now - invalidated <= STALE_TTL_MS;
    }
}
