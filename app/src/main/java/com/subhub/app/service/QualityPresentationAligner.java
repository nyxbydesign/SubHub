package com.subhub.app.service;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.TrackedObject;
import com.subhub.app.detection.RenderSourceReference;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Project a single captured QUALITY plane from world coordinates into the receiving frame. */
final class QualityPresentationAligner {
    private static final float SAFETY_PAD_RATIO = .04f;
    private static final int MIN_SAFETY_PAD_PX = 3;
    private static final int MAX_SAFETY_PAD_PX = 16;

    private QualityPresentationAligner() {}

    static List<Detection> additional(
            List<QualityBackfillCoordinator.BackfillRegion> regions,
            RenderSourceReference reference, long cameraX, long cameraY,
            int width, int height, int viewportWidth, int viewportHeight, List<TrackedObject> live) {
        return additional(regions, reference, cameraX, cameraY, width, height,
                viewportWidth, viewportHeight, live, Collections.emptyList());
    }

    static List<Detection> additional(
            List<QualityBackfillCoordinator.BackfillRegion> regions,
            RenderSourceReference reference, long cameraX, long cameraY,
            int width, int height, int viewportWidth, int viewportHeight,
            List<TrackedObject> live, List<Detection> cached) {
        if (regions.isEmpty()) return Collections.emptyList();
        List<Detection> additions = new ArrayList<>();
        for (QualityBackfillCoordinator.BackfillRegion region : regions) {
            if (region == null) continue;
            // Different model crops can disagree on a stationary object's center. Only the
            // camera moves world geometry. The renderer applies each original reference once.
            BBox box = ContentSpaceRegionCache.worldToScreen(region.worldBox(), cameraX, cameraY,
                    width, height, viewportWidth, viewportHeight);
            if (box == null || covered(box, reference, live)
                    || coveredByCache(box, region, reference, cached)) continue;
            BBox padded = safetyBox(box, width, height);
            if (padded == null) continue;
            additions.add(new Detection(region.className(), region.category(), region.confidence(),
                    padded, region.nsfw(), region.exposed(), Detection.ObservationSource.QUALITY_VISUAL,
                    Detection.GeometryQuality.MODEL, region.anchorKey()).withRenderSourceReference(reference));
        }
        return Collections.unmodifiableList(additions);
    }

    private static BBox safetyBox(BBox box, int sourceWidth, int sourceHeight) {
        // Do not turn a wholly offscreen region into a new one-pixel censor on the edge.
        if (box.getRight() <= 0 || box.getBottom() <= 0
                || box.getX() >= sourceWidth || box.getY() >= sourceHeight) return null;
        int padX = clamp(Math.round(box.getWidth() * SAFETY_PAD_RATIO),
                MIN_SAFETY_PAD_PX, MAX_SAFETY_PAD_PX);
        int padY = clamp(Math.round(box.getHeight() * SAFETY_PAD_RATIO),
                MIN_SAFETY_PAD_PX, MAX_SAFETY_PAD_PX);
        int left = Math.max(0, box.getX() - padX);
        int top = Math.max(0, box.getY() - padY);
        int right = Math.min(Math.max(1, sourceWidth), box.getRight() + padX);
        int bottom = Math.min(Math.max(1, sourceHeight), box.getBottom() + padY);
        return new BBox(left, top, Math.max(1, right - left), Math.max(1, bottom - top));
    }

    // Both cache planes are projected into this same receiving camera. Do not
    // add temporary safety padding a second time around a confirmed observation.
    private static boolean coveredByCache(BBox inner, QualityBackfillCoordinator.BackfillRegion region,
            RenderSourceReference reference, List<Detection> cached) {
        for (Detection item : cached) {
            if (item.getSource() != Detection.ObservationSource.EXACT_GEOMETRY
                    || !region.category().equals(item.getCategory())
                    || !region.className().equals(item.getClassName())
                    || !reference.sameBasis(item.getRenderSourceReference())) continue;
            if (contains(item.getBox(), inner)) return true;
        }
        return false;
    }

    private static boolean contains(BBox outer, BBox inner) {
        return outer.getX() <= inner.getX() && outer.getY() <= inner.getY()
                && outer.getRight() >= inner.getRight() && outer.getBottom() >= inner.getBottom();
    }

    private static boolean covered(BBox inner, RenderSourceReference reference, List<TrackedObject> live) {
        if (live == null) return false;
        for (TrackedObject track : live) {
            if (track == null || !track.isActive() || !track.isVisible()
                    || !reference.sameBasis(track.getRenderSourceReference())) continue;
            String category = track.getCategory();
            if (category != null && category.startsWith("text_")) continue;
            if (contains(track.getWorldRenderInput(), inner)) return true;
        }
        return false;
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}
