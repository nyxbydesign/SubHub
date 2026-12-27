package com.subhub.app.service;

import java.util.Objects;

/**
 * Orders FAST results separately from display handoff. A completed inference can still fail
 * camera alignment. Only the presenter holds queued pixels, never this coordinator.
 */
final class SceneTransactionCoordinator {
    // Single-pass frames share display ordering without qualifying as settled detail evidence.
    enum Mode { SINGLE_PASS, ACTIVE_FAST, SETTLED_FAST_ONLY }
    enum Status { COMMITTED, DROPPED_STALE, DROPPED_CLOSED, DROPPED_DUPLICATE }

    record SceneKey(long captureEpoch, long fastSequence, long motionGeneration, long screenshotUptimeMillis) {
        SceneKey {
            screenshotUptimeMillis = Math.max(0L, screenshotUptimeMillis);
        }

        @Override public String toString() {
            return captureEpoch + ":" + fastSequence + ":" + motionGeneration + ":" + screenshotUptimeMillis;
        }
    }

    /** Created at staging. Completion and display rights both require this exact instance. */
    static final class Scene {
        final SceneKey key;
        final Mode mode;
        final boolean qualityExpected;
        final long visibleDeadlineUptimeMillis;
        final boolean continuousMotionInference;
        private volatile boolean cancelled;

        Scene(SceneKey key, Mode mode, boolean qualityExpected, long visibleDeadlineUptimeMillis,
                boolean continuousMotionInference) {
            this.key = Objects.requireNonNull(key);
            this.mode = Objects.requireNonNull(mode);
            this.qualityExpected = mode != Mode.SINGLE_PASS && qualityExpected;
            this.visibleDeadlineUptimeMillis = visibleDeadlineUptimeMillis;
            this.continuousMotionInference = continuousMotionInference;
        }

        boolean cancelled() { return cancelled; }

        // Replaying a late event can advance the estimated source pose. It cannot change
        // the motion generation at which a fixed frame entered the detector.
        boolean acceptsMotion(long generation) {
            return continuousMotionInference || key.motionGeneration() == generation;
        }

        /** Only work parked behind optional inference needs fresh admission on release. */
        boolean canResumeAfterQuality(long now) {
            return !cancelled && now <= visibleDeadlineUptimeMillis;
        }
    }

    // Retain a cancelled head as the ordering watermark until a newer completion arrives.
    private Scene current;
    private Scene ready;

    synchronized Status submitCompletedFast(Scene scene) {
        if (scene.cancelled) return Status.DROPPED_CLOSED;
        if (current != null) {
            SceneKey key = scene.key;
            SceneKey previous = current.key;
            if (previous.equals(key)) {
                return current.cancelled ? Status.DROPPED_CLOSED : Status.DROPPED_DUPLICATE;
            }
            if (key.captureEpoch() < previous.captureEpoch()
                    || key.captureEpoch() == previous.captureEpoch()
                    && key.fastSequence() <= previous.fastSequence()) {
                return Status.DROPPED_STALE;
            }
            if (current != ready) current.cancelled = true;
            if (key.captureEpoch() != previous.captureEpoch()) retireReady();
        }
        current = scene;
        return Status.COMMITTED;
    }

    synchronized boolean isCurrentCompletion(Scene scene) {
        return scene != null && scene == current && !scene.cancelled;
    }

    /** Called by the serial FAST worker only once the full presentation is ready to queue. */
    synchronized boolean markReady(Scene scene) {
        if (!isCurrentCompletion(scene) || ready == scene) return false;
        retireReady();
        ready = scene;
        return true;
    }

    private void retireReady() {
        if (ready != null) {
            ready.cancelled = true;
            ready = null;
        }
    }

    synchronized void invalidate(Scene scene) {
        scene.cancelled = true;
        if (ready == scene) ready = null;
    }

    synchronized SceneKey invalidateCurrent() { return invalidateScenes(false); }

    synchronized SceneKey invalidateForMotion() { return invalidateScenes(true); }

    private SceneKey invalidateScenes(boolean motionOnly) {
        SceneKey invalidated = null;
        if (current != null && !current.cancelled && (!motionOnly || !current.continuousMotionInference)) {
            current.cancelled = true;
            invalidated = current.key;
        }
        if (ready != null && (!motionOnly || !ready.continuousMotionInference)) {
            if (invalidated == null) invalidated = ready.key;
            retireReady();
        }
        return invalidated;
    }

    synchronized boolean canPresent(Scene scene, boolean alreadyPublished, boolean movedSinceTracking) {
        if (scene == null || ready != scene) return false;
        // An overtaken frame was clipped at its tracking viewport. On reversal
        // it could erase returning regions still covered by the previous display.
        return current == scene || !alreadyPublished || !movedSinceTracking;
    }

    synchronized SceneKey currentKey() { return current == null ? null : current.key; }
}
