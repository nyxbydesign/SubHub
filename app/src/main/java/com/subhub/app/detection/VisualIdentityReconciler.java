package com.subhub.app.detection;

import java.util.ArrayList;
import java.util.List;

/** Matches a single detector frame to track geometry projected to that frame's source. */
public final class VisualIdentityReconciler {
    private static final float MIN_IOU = 0.20f;
    private static final float MIN_CONTAINMENT = 0.55f;
    private static final float MIN_AREA_RATIO = 0.35f;
    private static final float MAX_CENTER_DELTA_RATIO = 0.65f;

    private VisualIdentityReconciler() {}

    private record Match(int detection, int track, float score) {}

    /** Only the frame-owned observations are mutated. The projected track list has unique IDs. */
    public static int associate(List<Detection> detections, List<TrackedObject> tracks) {
        if (detections.isEmpty()) return 0;
        List<Match> matches = new ArrayList<>();
        for (int i = 0; i < detections.size(); i++) {
            Detection detection = detections.get(i);
            // Identity is local to this source pose, including when model pixels were reused.
            detection.setTrackId(-1);
            for (int j = 0; j < tracks.size(); j++) {
                TrackedObject track = tracks.get(j);
                if (!track.isActive()) continue;
                float score = identityScore(detection, track);
                if (score > 0f) matches.add(new Match(i, j, score));
            }
        }
        if (matches.isEmpty()) return 0;
        // Stable ordering preserves detector and tracker order for equal geometry scores.
        matches.sort((a, b) -> Float.compare(b.score, a.score));
        boolean[] claimed = new boolean[tracks.size()];
        int linked = 0;
        for (Match match : matches) {
            Detection detection = detections.get(match.detection);
            if (detection.getTrackId() >= 0 || claimed[match.track]) continue;
            detection.setTrackId(tracks.get(match.track).getId());
            claimed[match.track] = true;
            linked++;
        }
        return linked;
    }

    private static float identityScore(Detection detection, TrackedObject track) {
        if (!compatibleFamily(detection, track)) return 0f;
        return geometryScore(detection.getBox(), track.getBox());
    }

    static float geometryScore(BBox first, BBox second) {
        if (first == null || second == null || first.getArea() <= 0L || second.getArea() <= 0L) {
            return 0f;
        }
        float centerX = Math.abs(first.getCenterX() - second.getCenterX())
                / (float) Math.max(1, Math.min(first.getWidth(), second.getWidth()));
        float centerY = Math.abs(first.getCenterY() - second.getCenterY())
                / (float) Math.max(1, Math.min(first.getHeight(), second.getHeight()));
        if (centerX > MAX_CENTER_DELTA_RATIO || centerY > MAX_CENTER_DELTA_RATIO) return 0f;
        long intersection = intersection(first, second);
        long smaller = Math.min(first.getArea(), second.getArea());
        long larger = Math.max(first.getArea(), second.getArea());
        float containment = smaller <= 0L ? 0f : intersection / (float) smaller;
        float areaRatio = larger <= 0L ? 0f : smaller / (float) larger;
        float iou = first.intersectionOverUnion(second);
        if (iou < MIN_IOU && (containment < MIN_CONTAINMENT || areaRatio < MIN_AREA_RATIO)) {
            return 0f;
        }
        return iou * 4f + containment * 2f + areaRatio - centerX - centerY;
    }

    static boolean likelySameIdentity(TrackedObject first, TrackedObject second) {
        return first != null && second != null
                && compatibleFamily(first, second)
                && geometryScore(first.getBox(), second.getBox()) > 0f;
    }

    private static boolean compatibleFamily(Detection detection, TrackedObject track) {
        return detection != null && track != null
                && (detection.getCategory().equals(track.getCategory())
                || bothFaces(detection.getClassName(), track.getClassName()));
    }

    private static boolean compatibleFamily(TrackedObject first, TrackedObject second) {
        return first.getCategory().equals(second.getCategory())
                || bothFaces(first.getClassName(), second.getClassName());
    }

    private static boolean bothFaces(String first, String second) {
        return first != null && second != null
                && first.startsWith("FACE_") && second.startsWith("FACE_");
    }

    private static long intersection(BBox first, BBox second) {
        int left = Math.max(first.getX(), second.getX());
        int top = Math.max(first.getY(), second.getY());
        int right = Math.min(first.getRight(), second.getRight());
        int bottom = Math.min(first.getBottom(), second.getBottom());
        return right <= left || bottom <= top ? 0L : (long) (right - left) * (bottom - top);
    }
}
