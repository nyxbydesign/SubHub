package com.subhub.app.detection;

import com.subhub.app.capture.ImageTime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Owns live identities. Each update publishes a detached observation of that frame.
 * Confirmations, motion and expiry advance at most once per identity per update.
 */
public final class ObjectTracker {
    private static final float IOU_THRESHOLD = 0.20f;
    private static final float MAX_VELOCITY_PER_MS = 3f;
    private final Map<Integer, TrackedObject> tracks = new LinkedHashMap<>();
    private DetectorConfig config;
    private int nextId = 1;

    public ObjectTracker(DetectorConfig config) {
        this.config = config;
    }

    public synchronized List<TrackedObject> update(List<Detection> detections) {
        return update(detections, System.nanoTime());
    }

    /** Deterministic-time entry point used by capture timestamps and replay verification. */
    public synchronized List<TrackedObject> update(List<Detection> detections, long nowNanos) {
        return update(detections, nowNanos, null);
    }

    /** Local time expires tracks. Only comparable producer times measure projection motion. */
    public synchronized List<TrackedObject> update(List<Detection> detections, long nowNanos, ImageTime time) {
        for (Detection detection : detections) {
            if (detection.getSource() == Detection.ObservationSource.QUALITY_VISUAL) {
                throw new IllegalArgumentException("Supplemental coverage cannot update live tracks");
            }
        }

        // Source-pose matches take precedence. Clipping at the current viewport can
        // make two different regions look identical, so never compete for them again.
        TrackedObject[] owners = new TrackedObject[detections.size()];
        Set<TrackedObject> claimed = new HashSet<>();
        for (int i = 0; i < owners.length; i++) {
            Detection hit = detections.get(i);
            TrackedObject prior = tracks.get(hit.getTrackId());
            if (canShareIdentity(hit, prior) && claimed.add(prior)) owners[i] = prior;
        }
        matchRemaining(detections, owners, claimed, nowNanos, time);
        for (int i = 0; i < owners.length; i++) {
            if (owners[i] == null) continue;
            Detection hit = detections.get(i);
            observe(owners[i], hit, nowNanos, time);
            hit.setTrackId(owners[i].getId());
        }

        // A region expiring on this very frame cannot consume a new observation.
        // Equal clock readings are possible across updates and do not imply a match.
        tracks.values().removeIf(t -> !claimed.contains(t) && expiredAfterMiss(t, nowNanos, time));
        List<TrackedObject> frame = new ArrayList<>(tracks.size());
        for (TrackedObject track : tracks.values()) {
            if (track.isActive() && track.isVisible()) frame.add(track.snapshot());
        }
        for (int i = 0; i < owners.length; i++) {
            Detection hit = detections.get(i);
            if (owners[i] != null || !(hit.getConfidence() >= config.getConfidenceThreshold())) continue;
            TrackedObject owner = supportOwner(hit, frame);
            if (owner != null) {
                hit.setTrackId(owner.getId());
                owner.includeCoverage(hit);
                continue;
            }
            // Native anchored text has already survived two independent scans.
            boolean visible = !"text_smut".equals(hit.getCategory()) || hit.getAnchorKey() != null;
            int id = nextId++;
            TrackedObject track = new TrackedObject(id, hit, nowNanos, visible);
            track.stampImage(time);
            tracks.put(id, track);
            hit.setTrackId(id);
            if (visible) frame.add(track.snapshot());
        }
        return Collections.unmodifiableList(frame);
    }

    private record Match(int index, TrackedObject track, float score) {}

    private void matchRemaining(List<Detection> detections, TrackedObject[] owners,
            Set<TrackedObject> claimed, long nowNanos, ImageTime time) {
        if (claimed.size() == tracks.size() || claimed.size() == owners.length) return;
        List<Match> matches = new ArrayList<>();
        for (int i = 0; i < owners.length; i++) {
            if (owners[i] != null) continue;
            Detection hit = detections.get(i);
            for (TrackedObject track : tracks.values()) {
                if (claimed.contains(track) || !canShareIdentity(hit, track)) continue;
                float score = matchScore(hit, track, nowNanos, time, config.getMaxExtrapolationMs());
                if (score >= IOU_THRESHOLD) matches.add(new Match(i, track, score));
            }
        }
        matches.sort((a, b) -> Float.compare(b.score, a.score));
        for (Match match : matches) {
            if (owners[match.index] == null && claimed.add(match.track)) owners[match.index] = match.track;
        }
    }

    private void observe(TrackedObject track, Detection detection, long nowNanos, ImageTime time) {
        float interval = track.motionInterval(nowNanos, time);
        float elapsedMs = Math.max(1f, interval);
        float measuredX = clamp(
                (detection.getBox().getCenterX() - track.getRawBox().getCenterX()) / elapsedMs,
                -MAX_VELOCITY_PER_MS,
                MAX_VELOCITY_PER_MS);
        float measuredY = clamp(
                (detection.getBox().getCenterY() - track.getRawBox().getCenterY()) / elapsedMs,
                -MAX_VELOCITY_PER_MS,
                MAX_VELOCITY_PER_MS);
        float velocitySmoothing = config.getVelocitySmoothing();
        float dx = track.getVelocityX() * (1f - velocitySmoothing)
                + measuredX * velocitySmoothing;
        float dy = track.getVelocityY() * (1f - velocitySmoothing)
                + measuredY * velocitySmoothing;
        if (time != null && interval == 0f) dx = dy = 0f;
        // Text geometry is already screen-aligned. Smoothing makes a corrected OCR bar trail
        // behind its text and remain visibly displaced for several frames.
        BBox rendered = "text_smut".equals(detection.getCategory())
                ? detection.getBox()
                : config.isMotionPrediction()
                        ? smooth(track.getBox(), detection.getBox(),
                                config.getTrackingSmoothing())
                        : smoothEventOwnedGeometry(track.getBox(), detection,
                                config.getTrackingSmoothing());
        track.update(detection, rendered, dx, dy, nowNanos);
        track.stampImage(time);
    }

    private boolean expiredAfterMiss(TrackedObject track, long nowNanos, ImageTime time) {
        if (time != null && track.motionInterval(nowNanos, time) == 0f) track.resetVelocity();
        BBox predicted = config.isMotionPrediction() && track.getFramesMissing() < 4
                ? track.predict(nowNanos, config.getMaxExtrapolationMs(), time) : null;
        track.miss(predicted, time);
        float ageSeconds = (nowNanos - track.getLastSeenNanos()) / 1_000_000_000f;
        return !track.isVisible() || (track.getFramesMissing() >= config.getMinRemoveFrames()
                && ageSeconds > config.getTrackMaxAgeSeconds());
    }

    /** Detached primary evidence for the next source comparison, excluding display-only regions. */
    public synchronized List<TrackedObject> activeTracks() {
        List<TrackedObject> active = new ArrayList<>();
        for (TrackedObject track : tracks.values()) {
            if (track.isActive() && track.isVisible()) active.add(track.snapshot());
        }
        return Collections.unmodifiableList(active);
    }

    public synchronized void clear() {
        tracks.clear();
        nextId = 1;
    }

    /** Verified native below-minimum layout retires image state without a fake detector miss. */
    public synchronized int clearVisualTracks() {
        int before = tracks.size();
        tracks.entrySet().removeIf(entry -> !"text_smut".equals(entry.getValue().getCategory())
                && !entry.getValue().getCategory().startsWith("text_"));
        return before - tracks.size();
    }

    /** Keeps tracker identity in the same moving screen coordinate space as the overlay. */
    public synchronized void offsetActiveTracks(int dx, int dy, int frameWidth, int frameHeight) {
        offsetActiveTracks(dx, dy, frameWidth, frameHeight, Collections.emptyMap());
    }

    /** Combine independently validated source corrections with event motion before clipping. */
    public synchronized void offsetActiveTracks(int dx, int dy, int frameWidth, int frameHeight,
            Map<Integer, Integer> sourceCorrections) {
        if (dx == 0 && dy == 0 && sourceCorrections.isEmpty()) return;
        for (TrackedObject track : tracks.values()) {
            int extra = sourceCorrections.getOrDefault(track.getId(), 0);
            long combined = (long) dy + extra;
            if (combined < Integer.MIN_VALUE || combined > Integer.MAX_VALUE) combined = dy;
            if (track.isActive() && (dx != 0 || combined != 0)) {
                track.offset(dx, (int) combined, frameWidth, frameHeight);
            }
        }
    }

    public synchronized void setConfig(DetectorConfig config) {
        this.config = config;
    }

    synchronized int retainedTrackCount() {
        return tracks.size();
    }

    private static boolean canShareIdentity(Detection detection, TrackedObject track) {
        // The renderer routes a track by its original category. Sharing an identity across
        // text and images would keep matched observations in the wrong rendering path.
        return track != null && track.isActive()
                && ("text_smut".equals(detection.getCategory())
                == "text_smut".equals(track.getCategory()));
    }

    private static float matchScore(
            Detection detection,
            TrackedObject track,
            long nowNanos, ImageTime time,
            float maxExtrapolationMs) {
        if (detection.getAnchorKey() != null
                && detection.getAnchorKey().equals(track.getAnchorKey())) return 2f;
        BBox detectionBox = detection.getBox();
        float iou = detectionBox.intersectionOverUnion(track.getBox());
        BBox predicted = track.predict(nowNanos, maxExtrapolationMs, time);
        iou = Math.max(iou, detectionBox.intersectionOverUnion(predicted));
        float dx = detectionBox.getCenterX() - track.getBox().getCenterX();
        float dy = detectionBox.getCenterY() - track.getBox().getCenterY();
        float distance = (float) Math.sqrt(dx * dx + dy * dy);
        float limit = Math.min(
                Math.max(
                        Math.max(detectionBox.getWidth(), detectionBox.getHeight()),
                        Math.max(track.getBox().getWidth(), track.getBox().getHeight())) * 2f,
                200f);
        if (distance < limit) iou = Math.max(iou, (1f - distance / limit) * 0.5f);
        return iou;
    }

    private static TrackedObject supportOwner(Detection detection, Iterable<TrackedObject> frame) {
        if (detection.getTrackId() >= 0) {
            for (TrackedObject track : frame) {
                if (track.getId() == detection.getTrackId() && canShareIdentity(detection, track)) return track;
            }
        }
        BBox candidate = detection.getBox();
        for (TrackedObject track : frame) {
            if (!canShareIdentity(detection, track) || track.getFramesTracked() < 2) continue;
            BBox existing = track.getBox();
            int left = Math.max(candidate.getX(), existing.getX());
            int top = Math.max(candidate.getY(), existing.getY());
            int right = Math.min(candidate.getRight(), existing.getRight());
            int bottom = Math.min(candidate.getBottom(), existing.getBottom());
            if (right <= left || bottom <= top) continue;
            long intersection = (long) (right - left) * (bottom - top);
            // A missed image has no pixels from this frame. It can guard against
            // recursive hits inside its mask, but cannot stand in for a larger one.
            if (track.getFramesMissing() > 0 && !"text_smut".equals(track.getCategory())
                    && intersection < candidate.getArea()) continue;
            long smaller = Math.min(candidate.getArea(), existing.getArea());
            float containment = smaller > 0 ? (float) intersection / smaller : 0f;
            if (containment >= 0.70f || candidate.intersectionOverUnion(existing) >= 0.45f) {
                return track;
            }
        }
        return null;
    }

    private static BBox smooth(BBox current, BBox target, float alpha) {
        return new BBox(
                (int) (current.getX() + (target.getX() - current.getX()) * alpha),
                (int) (current.getY() + (target.getY() - current.getY()) * alpha),
                (int) (current.getWidth() + (target.getWidth() - current.getWidth()) * alpha),
                (int) (current.getHeight() + (target.getHeight() - current.getHeight()) * alpha));
    }

    /**
     * Accessibility already supplies real viewport motion. Ignore sub-box detector wobble while
     * still following a genuinely moving/resizing subject once it exits a proportional dead zone.
     */
    private static BBox smoothEventOwnedGeometry(BBox current, Detection observation, float alpha) {
        BBox target = observation.getBox();
        // Two similar visible strips can hide very different observed extents.
        // Keep the new intersection paired with its source for a scroll reversal.
        if (observation.edge() != null) return target;
        int minimumDimension = Math.max(1,
                Math.min(current.getWidth(), current.getHeight()));
        int centerTolerance = Math.max(3, Math.round(minimumDimension * 0.035f));
        int sizeTolerance = Math.max(4, Math.round(minimumDimension * 0.05f));
        int centerDelta = Math.max(
                Math.abs(current.getCenterX() - target.getCenterX()),
                Math.abs(current.getCenterY() - target.getCenterY()));
        int sizeDelta = Math.max(
                Math.abs(current.getWidth() - target.getWidth()),
                Math.abs(current.getHeight() - target.getHeight()));
        if (centerDelta <= centerTolerance && sizeDelta <= sizeTolerance) return current;
        return smooth(current, target, alpha);
    }

    private static float clamp(float value, float minimum, float maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}
