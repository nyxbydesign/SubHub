package com.subhub.app.detection.text;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Suppresses one-scan text noise and bridges one missed scan for already confirmed lines. */
public final class TextDetectionStabilizer {
    private final Map<String, Observation> observations = new HashMap<>();
    /** Identity of the native scene across complete scans. No text or pixels are retained here. */
    public record ScanScope(long epoch, long scene, long content, long motion) {}
    private ScanScope previousScope;

    public synchronized List<Detection> update(List<Detection> detections) {
        return updateWithMetrics(detections, true).getStableDetections();
    }

    /**
     * Updates confirmed text regions.
     *
     * @param bridgeConfirmedMiss when true, retain a confirmed line across one missing scan;
     *                            disable during post-scroll reconciliation so departed feed text
     *                            cannot survive as a ghost for another scan interval.
     */
    public synchronized List<Detection> update(
            List<Detection> detections,
            boolean bridgeConfirmedMiss) {
        return updateWithMetrics(detections, bridgeConfirmedMiss).getStableDetections();
    }

    /** Reconciles a complete viewport scan while reporting which candidates still need proof. */
    public synchronized UpdateResult updateWithMetrics(
            List<Detection> detections,
            boolean bridgeConfirmedMiss) {
        return updateWithMetrics(detections, bridgeConfirmedMiss, null);
    }

    public synchronized UpdateResult updateWithMetrics(
            List<Detection> detections, boolean bridgeConfirmedMiss, ScanScope scope) {
        boolean canBridge = bridgeConfirmedMiss && java.util.Objects.equals(previousScope, scope);
        previousScope = scope;
        reconcileOcrLines(detections);
        List<Detection> stable = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int pending = 0;
        int confirmedPresent = 0;
        int bridged = 0;
        if (detections != null) {
            for (Detection detection : detections) {
                if (detection == null) continue;
                String key = key(detection);
                if (!seen.add(key)) continue;
                Observation previous = observations.get(key);
                boolean consecutive = previous != null && previous.state != State.BRIDGED;
                // A returning native line may replace its single bridged observation. Geometry
                // buckets alone cannot identify returning OCR text. Require another fresh pair
                // before bridging again so alternating noise cannot keep a mask alive.
                boolean returned = canBridge && previous != null && previous.state == State.BRIDGED
                        && detection.getSource() == Detection.ObservationSource.ACCESSIBILITY
                        && previous.detection.getSource() == detection.getSource()
                        && detection.getAnchorKey() != null && !detection.getAnchorKey().isEmpty()
                        && detection.getBox().equals(previous.detection.getBox());
                State state = consecutive ? State.CONFIRMED : returned ? State.RETURNED : State.PENDING;
                observations.put(key, new Observation(detection, state));
                if (state != State.PENDING) {
                    stable.add(detection);
                    confirmedPresent++;
                } else {
                    pending++;
                }
            }
        }

        Iterator<Map.Entry<String, Observation>> iterator = observations.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Observation> entry = iterator.next();
            if (seen.contains(entry.getKey())) continue;
            Observation value = entry.getValue();
            if (canBridge && value.state == State.CONFIRMED) {
                entry.setValue(new Observation(value.detection, State.BRIDGED));
                stable.add(value.detection);
                bridged++;
            } else {
                iterator.remove();
            }
        }
        return new UpdateResult(stable, pending, confirmedPresent, bridged, 0);
    }

    /**
     * Confirms candidates from a cheap targeted node refresh without treating every unprobed
     * viewport node as missing. Only candidates from the latest complete scan can be promoted.
     */
    public synchronized UpdateResult confirmSubset(List<Detection> detections) {
        int newlyConfirmed = 0;
        if (detections != null) {
            Set<String> confirmed = new HashSet<>();
            for (Detection detection : detections) {
                if (detection == null) continue;
                String key = key(detection);
                if (!confirmed.add(key)) continue;
                Observation previous = observations.get(key);
                if (previous == null || previous.state != State.PENDING) continue;
                observations.put(key, new Observation(detection, State.CONFIRMED));
                newlyConfirmed++;
            }
        }

        List<Detection> stable = new ArrayList<>();
        int pending = 0;
        int bridged = 0;
        for (Observation observation : observations.values()) {
            if (observation.state == State.PENDING) {
                pending++;
                continue;
            }
            if (observation.state == State.BRIDGED) bridged++;
            stable.add(observation.detection);
        }
        return new UpdateResult(stable, pending, stable.size() - bridged, bridged, newlyConfirmed);
    }

    public synchronized void clear() {
        observations.clear();
        previousScope = null;
    }

    private static boolean unanchoredOcr(Detection detection) {
        return detection.getSource() == Detection.ObservationSource.OCR
                && (detection.getAnchorKey() == null || detection.getAnchorKey().isEmpty());
    }

    // Exact geometry wins. A shifted OCR line can inherit only a unique, mutual
    // majority overlap. Collect both directions first so scan order cannot break ties.
    private void reconcileOcrLines(List<Detection> detections) {
        if (detections == null || detections.isEmpty() || observations.isEmpty()) return;
        Map<String, Detection> lines = null;
        for (Detection detection : detections) {
            if (detection == null || !unanchoredOcr(detection)) continue;
            if (lines == null) lines = new HashMap<>();
            lines.put(key(detection), detection);
        }
        if (lines == null) return;
        Map<String, String> predecessor = new HashMap<>();
        Map<String, String> successor = new HashMap<>();
        for (var line : lines.entrySet()) {
            if (observations.containsKey(line.getKey())) continue;
            Detection fresh = line.getValue();
            for (var entry : observations.entrySet()) {
                Observation old = entry.getValue();
                if (old.state == State.BRIDGED || lines.containsKey(entry.getKey())
                        || !unanchoredOcr(old.detection)
                        || !fresh.getClassName().equals(old.detection.getClassName())
                        || fresh.getBox().intersectionOverUnion(old.detection.getBox()) <= .5f) continue;
                predecessor.merge(line.getKey(), entry.getKey(), (a, b) -> "");
                successor.merge(entry.getKey(), line.getKey(), (a, b) -> "");
            }
        }
        for (var match : predecessor.entrySet()) {
            if (match.getKey().equals(successor.get(match.getValue()))) {
                observations.put(match.getKey(), observations.remove(match.getValue()));
            }
        }
    }

    private static String key(Detection detection) {
        String anchor = detection.getAnchorKey();
        if (anchor != null && !anchor.isEmpty()) return detection.getClassName() + '|' + anchor;
        BBox box = detection.getBox();
        if (unanchoredOcr(detection)) {
            return "ocr|" + detection.getClassName() + '|' + box.getX() + '|' + box.getY()
                    + '|' + box.getWidth() + '|' + box.getHeight();
        }
        return detection.getClassName() + '|' + box.getCenterX() / 48 + '|'
                + box.getCenterY() / 32 + '|' + box.getWidth() / 48 + '|'
                + box.getHeight() / 16;
    }

    public static final class UpdateResult {
        private final List<Detection> stableDetections;
        private final int pendingCandidates;
        private final int confirmedPresent;
        private final int bridgedConfirmed;
        private final int newlyConfirmedCandidates;

        private UpdateResult(
                List<Detection> stableDetections,
                int pendingCandidates,
                int confirmedPresent,
                int bridgedConfirmed,
                int newlyConfirmedCandidates) {
            this.stableDetections = Collections.unmodifiableList(
                    new ArrayList<>(stableDetections));
            this.pendingCandidates = pendingCandidates;
            this.confirmedPresent = confirmedPresent;
            this.bridgedConfirmed = bridgedConfirmed;
            this.newlyConfirmedCandidates = newlyConfirmedCandidates;
        }

        public List<Detection> getStableDetections() { return stableDetections; }
        public boolean needsConfirmation() { return pendingCandidates > 0 || bridgedConfirmed > 0; }
        public int getPendingCandidates() { return pendingCandidates; }
        public int getConfirmedPresent() { return confirmedPresent; }
        public int getBridgedConfirmed() { return bridgedConfirmed; }
        public int getNewlyConfirmedCandidates() { return newlyConfirmedCandidates; }
    }

    private enum State { PENDING, CONFIRMED, BRIDGED, RETURNED }

    private record Observation(Detection detection, State state) {}
}
