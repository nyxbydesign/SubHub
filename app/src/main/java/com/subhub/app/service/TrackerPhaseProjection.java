package com.subhub.app.service;

import com.subhub.app.detection.TrackedObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Identity comparisons must share the screenshot phase, before live tracker motion is consumed. */
final class TrackerPhaseProjection {
    private TrackerPhaseProjection() { }

    static List<TrackedObject> forSource(List<TrackedObject> tracks,
            long trackerCameraX, long trackerCameraY, long sourceCameraX, long sourceCameraY,
            int sourceWidth, int sourceHeight, int viewportWidth, int viewportHeight) {
        InferenceScrollReprojector.ScreenMotion motion = InferenceScrollReprojector.frameMotion(
                trackerCameraX, trackerCameraY, sourceCameraX, sourceCameraY,
                sourceWidth, sourceHeight, viewportWidth, viewportHeight);
        int dx = motion.dx, dy = motion.dy;
        List<TrackedObject> projected = new ArrayList<>(tracks.size());
        for (TrackedObject track : tracks) {
            if (track == null || !track.isActive()) continue;
            TrackedObject snapshot = track.snapshotOffsetToViewport(dx, dy, sourceWidth, sourceHeight);
            if (snapshot.isActive() && snapshot.getBox().getArea() > 0L) projected.add(snapshot);
        }
        return Collections.unmodifiableList(projected);
    }
}
