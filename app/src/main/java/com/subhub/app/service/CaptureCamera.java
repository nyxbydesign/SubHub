package com.subhub.app.service;

/** Screen-pixel camera and its replay history. Publish each event only after recording it. */
final class CaptureCamera {
    record Pose(long x, long y, long generation) {}

    /** One request retains its original baseline through callback and delayed inference. */
    record Request(long epoch, long document, int window, long admittedAt, Pose baseline) {
        boolean matches(long currentEpoch, long currentDocument, int currentWindow) {
            return epoch == currentEpoch && document == currentDocument
                    && (window < 0 || window == currentWindow);
        }
    }

    record Alignment(CaptureScrollTimeline.Phase source, Pose destination) {}

    // Motion delivered while a frame waits for tracking may predate the screenshot.
    // Reconstruct from the request, never from an already shifted detection.
    synchronized Alignment align(Request request, CaptureTimeReference time, boolean unresolved) {
        CaptureScrollTimeline.Phase source = resolve(request, time);
        return source == null ? null : new Alignment(source.withUnresolvedMotion(unresolved), current);
    }

    private final CaptureScrollTimeline timeline = new CaptureScrollTimeline();
    private volatile Pose current = new Pose(0, 0, 0);
    private long resetGeneration;

    // Image motion commits on the capture worker. Only the main thread can claim
    // the corresponding overlay shift. Event motion already runs there.
    private record Shift(int dx, int dy) {}
    private final java.util.Map<Long, Shift> pendingFrames = new java.util.HashMap<>();

    synchronized Pose moveFrame(int dx, int dy, long expected, long effectiveAt, long receivedAt) {
        Pose next = move(dx, dy, expected, effectiveAt, receivedAt);
        if (next != null) pendingFrames.put(next.generation(), new Shift(dx, dy));
        return next;
    }

    synchronized boolean finishFrame(long generation, boolean deliver) {
        Shift pending = pendingFrames.remove(generation);
        if (pending == null) return false;
        if (!deliver) rebase(current.x() + pending.dx(), current.y() + pending.dy());
        return deliver;
    }

    synchronized void retirePendingFrames() {
        if (pendingFrames.isEmpty()) return;
        long x = current.x(), y = current.y();
        for (Shift pending : pendingFrames.values()) {
            x += pending.dx();
            y += pending.dy();
        }
        pendingFrames.clear();
        // This is a new origin, not a compensating scroll. Old requests may no
        // longer replay across it, even when opposing shifts sum to zero.
        rebase(x, y);
    }

    Pose pose() { return current; }

    synchronized Pose move(int dx, int dy, Long expectedGeneration,
            long effectiveAt, long receivedAt) {
        Pose before = current;
        if ((dx == 0 && dy == 0)
                || expectedGeneration != null && expectedGeneration != before.generation()) return null;
        Pose next = new Pose(before.x() - dx, before.y() - dy, before.generation() + 1);
        timeline.record(effectiveAt, receivedAt, -dx, -dy, next.generation());
        current = next;
        return next;
    }

    synchronized Pose reset() {
        pendingFrames.clear();
        return rebase(0, 0);
    }

    private Pose rebase(long x, long y) {
        timeline.clear();
        resetGeneration = current.generation() + 1;
        current = new Pose(x, y, resetGeneration);
        return current;
    }

    // A surviving suffix cannot reconstruct the original pose, even after a full reversal.
    private boolean canReplay(long generation) {
        return generation >= resetGeneration && generation <= current.generation()
                && timeline.retainsFrom(generation);
    }

    /** Advance only the source estimate, never the live camera or the frame's admission stamp. */
    synchronized Pose backfillOrigin(CaptureTimeReference time, long x, long y, long generation) {
        if (!canReplay(generation)) return null;
        CaptureScrollTimeline.Phase phase = timeline.resolve(time, x, y, generation);
        return phase.phaseUncertain ? null : new Pose(phase.scrollX, phase.scrollY, phase.motionGeneration);
    }

    synchronized CaptureScrollTimeline.Phase resolve(Request request, CaptureTimeReference time) {
        Pose baseline = request.baseline();
        if (!canReplay(baseline.generation())) return null;
        return timeline.resolve(time, baseline.x(), baseline.y(), baseline.generation());
    }
}
