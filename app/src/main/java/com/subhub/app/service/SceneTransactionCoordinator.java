package com.subhub.app.service;

import java.util.Objects;

/**
 * Owns presentation authority for the latest completed FAST scene. No image, observation list
 * or detector is retained here. Detail inference has its own source-bound presentation path.
 */
final class SceneTransactionCoordinator {
    enum Mode { ACTIVE_FAST, SETTLED_FAST_ONLY }
    enum Status { COMMITTED, DROPPED_STALE, DROPPED_CLOSED, DROPPED_DUPLICATE }

    record SceneKey(long captureEpoch, long fastSequence, long motionGeneration, long screenshotUptimeMillis) {
        SceneKey {
            screenshotUptimeMillis = Math.max(0L, screenshotUptimeMillis);
        }

        @Override public String toString() {
            return captureEpoch + ":" + fastSequence + ":" + motionGeneration + ":" + screenshotUptimeMillis;
        }
    }

    /** Created at staging. Only completion can grant this exact instance presentation rights. */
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
            this.qualityExpected = qualityExpected;
            this.visibleDeadlineUptimeMillis = visibleDeadlineUptimeMillis;
            this.continuousMotionInference = continuousMotionInference;
        }

        boolean cancelled() { return cancelled; }
    }

    // Retain a cancelled head as the ordering watermark until a newer completion arrives.
    private Scene current;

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
            current.cancelled = true;
        }
        current = scene;
        return Status.COMMITTED;
    }

    synchronized void invalidate(Scene scene) {
        scene.cancelled = true;
    }

    synchronized SceneKey invalidateCurrent() {
        if (current == null || current.cancelled) return null;
        current.cancelled = true;
        return current.key;
    }

    synchronized SceneKey invalidateForMotion() {
        return current != null && current.continuousMotionInference ? null : invalidateCurrent();
    }

    synchronized boolean isPresentationCurrent(Scene scene) {
        return scene != null && current == scene && !scene.cancelled;
    }

    synchronized SceneKey currentKey() { return current == null ? null : current.key; }
}
