package com.subhub.app.detection;

import java.util.ArrayList;
import java.util.List;

/** One exact model input and detached observations. Never shares tracking or scene authority. */
final class ModelInputReuse {
    record Key(DetectionEngine.InputScope scope, Object session, DetectorConfig config,
            String model, String provider, int sourceWidth, int sourceHeight, int inputWidth, int inputHeight) {
        boolean matches(Key other) {
            return other != null && session == other.session && config == other.config
                    && scope.equals(other.scope) && model.equals(other.model) && provider.equals(other.provider)
                    && sourceWidth == other.sourceWidth && sourceHeight == other.sourceHeight
                    && inputWidth == other.inputWidth && inputHeight == other.inputHeight;
        }
    }

    private record Observation(String className, String category, float confidence, BBox box,
            boolean nsfw, boolean exposed) {
        static Observation from(Detection detection) {
            return new Observation(detection.getClassName(), detection.getCategory(),
                    detection.getConfidence(), detection.getBox(), detection.isNsfw(), detection.isExposed());
        }

        Detection newDetection() {
            // These are raw model observations. The consuming frame owns its mutable track IDs.
            return new Detection(className, category, confidence, box, nsfw, exposed);
        }
    }

    private boolean confirmed;
    private long generation;
    private Key key;
    private int[] pixels;
    private List<Observation> observations;

    synchronized long generation() { return generation; }

    /** Null denotes a miss. An empty list is a valid, previously observed negative. */
    synchronized List<Detection> lookup(long expectedGeneration, Key requested, int[] prepared) {
        if (generation != expectedGeneration) return null;
        boolean sameInputMapping = requested.matches(key);
        if (!sameInputMapping || !DetectionEngine.sameModelPixels(pixels, prepared)) {
            // A failed native attempt for this input cannot revive the previous result.
            key = null;
            observations = null;
            if (!sameInputMapping) pixels = null;
            return null;
        }
        if (!confirmed) return null;
        List<Detection> result = new ArrayList<>(observations.size());
        for (Observation observation : observations) result.add(observation.newDetection());
        return List.copyOf(result);
    }

    synchronized void remember(long expectedGeneration, Key accepted, int[] prepared,
            List<Detection> detections) {
        if (generation != expectedGeneration) return;
        List<Observation> next = new ArrayList<>(detections.size());
        for (Detection detection : detections) next.add(Observation.from(detection));
        // Detail crops must reproduce their result natively on two fresh captures.
        // Never let one unconfirmed observation supply its own second look.
        confirmed = !(accepted.scope instanceof DetectionEngine.QualityScope)
                || accepted.matches(key) && DetectionEngine.sameModelPixels(pixels, prepared) && next.equals(observations);
        if (pixels == null || pixels.length != prepared.length) pixels = new int[prepared.length];
        System.arraycopy(prepared, 0, pixels, 0, prepared.length);
        observations = List.copyOf(next);
        key = accepted;
    }

    synchronized void clear() {
        generation++;
        confirmed = false;
        key = null;
        pixels = null;
        observations = null;
    }
}
