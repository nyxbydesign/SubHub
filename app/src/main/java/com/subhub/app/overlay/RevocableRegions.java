package com.subhub.app.overlay;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;

import java.util.List;
import java.util.function.BooleanSupplier;

/** A cache handoff whose individual masks may retire after the renderer copies their geometry. */
public interface RevocableRegions extends List<Detection> {
    /** Cached coordinates can come from a later scroll than the live tracks in this frame. */
    interface Origin {
        long x();
        long y();

        /** Diagnostics serialize both layers in the live track camera. */
        default BBox atCamera(BBox box, long cameraX, long cameraY, int sourceWidth,
                int sourceHeight, int viewportWidth, int viewportHeight) {
            if (cameraX == x() && cameraY == y()) return box;
            BBox world = ContentSpaceCoordinates.toWorld(box, x(), y(),
                    sourceWidth, sourceHeight, viewportWidth, viewportHeight);
            return ContentSpaceCoordinates.toScreen(world, cameraX, cameraY,
                    sourceWidth, sourceHeight, viewportWidth, viewportHeight);
        }
    }

    default Origin origin() { return null; }

    /** Null for temporary coverage with its own expiry. The signal never retains source pixels. */
    BooleanSupplier retirement(int index);
}
