package com.subhub.app.overlay;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.TrackedObject;
import com.subhub.app.detection.RenderSourceReference;

/** Immutable renderer input. Detection workers can keep mutating tracks without tearing a frame. */
final class RenderTrackSnapshot {
    private final int id;
    private final String category;
    private final BBox box;
    private final float velocityXPerMs;
    private final float velocityYPerMs;
    private final boolean cached;
    private final RenderSourceReference reference;
    private final boolean consolidated;
    private final BBox associationBox;
    private final boolean paddingApplied;
    private final int sourceId;
    private final float projectedMillis;

    static RenderTrackSnapshot from(TrackedObject track) {
        return new RenderTrackSnapshot(
                track.getId(),
                track.getCategory(),
                track.getBox(),
                track.getVelocityX(),
                track.getVelocityY(), false, track.getRenderSourceReference(),
                false, track.getBox(), false, track.getId(), track.getProjectedMillis());
    }

    static RenderTrackSnapshot fromWorld(
            TrackedObject track,
            long cameraX,
            long cameraY,
            int sourceWidth,
            int sourceHeight,
            int viewportWidth,
            int viewportHeight) {
        return new RenderTrackSnapshot(
                track.getId(),
                track.getCategory(),
                ContentSpaceCoordinates.toWorld(track.worldLayerExtent(sourceWidth, sourceHeight), cameraX, cameraY,
                        sourceWidth, sourceHeight, viewportWidth, viewportHeight),
                track.getVelocityX(),
                track.getVelocityY(), false, track.getRenderSourceReference());
    }

    static RenderTrackSnapshot fromTextDetection(Detection detection) {
        BBox box = detection.getBox();
        return new RenderTrackSnapshot(
                stableTextId(detection, box), detection.getCategory(), box, 0f, 0f, false,
                detection.getRenderSourceReference());
    }

    static RenderTrackSnapshot fromWorldTextDetection(
            Detection detection,
            long cameraX,
            long cameraY,
            int sourceWidth,
            int sourceHeight,
            int viewportWidth,
            int viewportHeight) {
        BBox world = ContentSpaceCoordinates.toWorld(
                detection.worldLayerExtent(sourceWidth, sourceHeight), cameraX, cameraY,
                sourceWidth, sourceHeight, viewportWidth, viewportHeight);
        return new RenderTrackSnapshot(
                stableTextId(detection, world),
                detection.getCategory(),
                world,
                0f, 0f, false, detection.getRenderSourceReference());
    }

    static RenderTrackSnapshot fromWorldCacheDetection(
            Detection detection,
            long cameraX,
            long cameraY,
            int sourceWidth,
            int sourceHeight,
            int viewportWidth,
            int viewportHeight) {
        BBox world = ContentSpaceCoordinates.toWorld(
                detection.getBox(), cameraX, cameraY,
                sourceWidth, sourceHeight, viewportWidth, viewportHeight);
        return new RenderTrackSnapshot(
                stableCacheId(detection, world), detection.getCategory(), world,
                0f, 0f, true, detection.getRenderSourceReference());
    }

    /** Keep render-memory identities disjoint from positive tracker and text identities. */
    static int stableCacheId(Detection detection, BBox identityBox) {
        int positive = stableTextId(detection, identityBox);
        return positive == Integer.MIN_VALUE ? Integer.MIN_VALUE + 1 : -positive;
    }

    /** A coarse position or an anchor hash can identify more than one visible line.
     * Resolve collisions in reading order without reordering paint or touching tracker IDs. */
    static java.util.Set<Integer> assignTextIds(java.util.List<RenderTrackSnapshot> lines) {
        java.util.Set<Integer> ids = new java.util.HashSet<>();
        for (RenderTrackSnapshot line : lines) ids.add(line.id);
        if (ids.size() == lines.size()) return ids;
        var order = new java.util.ArrayList<Integer>(lines.size());
        for (int i = 0; i < lines.size(); i++) order.add(i);
        order.sort(java.util.Comparator.comparingInt((Integer i) -> lines.get(i).box.getY())
                .thenComparingInt(i -> lines.get(i).box.getX())
                .thenComparingInt(i -> lines.get(i).box.getWidth())
                .thenComparingInt(i -> lines.get(i).box.getHeight()));
        var assigned = new java.util.HashSet<Integer>();
        int available = -1;
        for (int i : order) {
            var line = lines.get(i);
            if (assigned.add(line.id)) continue;
            while (!ids.add(available)) available--;
            lines.set(i, line.withRenderBox(line.box, available--));
        }
        return ids;
    }

    private static int stableTextId(Detection detection, BBox identityBox) {
        String anchor = detection.getAnchorKey();
        String identity = anchor == null || anchor.isEmpty()
                ? detection.getClassName() + '|' + identityBox.getCenterX() / 32 + '|'
                        + identityBox.getCenterY() / 24 + '|' + identityBox.getWidth() / 32
                : anchor;
        return -1 - (identity.hashCode() & 0x3fffffff);
    }

    RenderTrackSnapshot(
            int id,
            String category,
            BBox box,
            float velocityXPerMs,
            float velocityYPerMs,
            boolean cached) {
        this(id, category, box, velocityXPerMs, velocityYPerMs, cached, RenderSourceReference.UNKNOWN);
    }

    RenderTrackSnapshot(int id, String category, BBox box, float velocityXPerMs,
            float velocityYPerMs, boolean cached, RenderSourceReference reference) {
        this(id, category, box, velocityXPerMs, velocityYPerMs, cached, reference, false);
    }

    RenderTrackSnapshot(int id, String category, BBox box, float velocityXPerMs,
            float velocityYPerMs, boolean cached, RenderSourceReference reference, boolean consolidated) {
        this(id, category, box, velocityXPerMs, velocityYPerMs, cached, reference,
                consolidated, box, false, id, 0f);
    }

    private RenderTrackSnapshot(int id, String category, BBox box, float velocityXPerMs,
            float velocityYPerMs, boolean cached, RenderSourceReference reference,
            boolean consolidated, BBox associationBox, boolean paddingApplied, int sourceId,
            float projectedMillis) {
        this.projectedMillis = projectedMillis;
        this.id = id;
        this.category = category;
        this.box = box;
        this.velocityXPerMs = velocityXPerMs;
        this.velocityYPerMs = velocityYPerMs;
        this.cached = cached;
        this.reference = java.util.Objects.requireNonNull(reference);
        this.consolidated = consolidated;
        this.associationBox = associationBox;
        this.paddingApplied = paddingApplied;
        this.sourceId = sourceId;
    }

    int id() { return id; }
    String category() { return category; }
    BBox box() { return box; }
    float velocityXPerMs() { return velocityXPerMs; }
    float velocityYPerMs() { return velocityYPerMs; }
    boolean isCached() { return cached; }
    boolean isConsolidated() { return consolidated; }
    RenderSourceReference reference() { return reference; }
    BBox associationBox() { return associationBox; }
    boolean paddingApplied() { return paddingApplied; }
    int sourceId() { return sourceId; }

    RenderTrackSnapshot withPadding(float padding) {
        if (paddingApplied) return this;
        float safe = Float.isFinite(padding) ? Math.max(0f, Math.min(1f, padding)) : 0f;
        int dx = Math.round(box.getWidth() * safe);
        int dy = Math.round(box.getHeight() * safe);
        BBox footprint = new BBox(box.getX() - dx, box.getY() - dy,
                box.getWidth() + 2 * dx, box.getHeight() + 2 * dy);
        return new RenderTrackSnapshot(id, category, footprint, velocityXPerMs,
                velocityYPerMs, cached, reference, consolidated, associationBox, true, sourceId, projectedMillis);
    }

    RenderTrackSnapshot withRenderBox(BBox rendered, int renderId) {
        return new RenderTrackSnapshot(renderId, category, rendered, velocityXPerMs,
                velocityYPerMs, cached, reference, consolidated, associationBox, paddingApplied, sourceId, projectedMillis);
    }

    RenderTrackSnapshot withGroupBox(BBox rendered) {
        return new RenderTrackSnapshot(id, category, rendered, velocityXPerMs,
                velocityYPerMs, cached, reference, true, associationBox, paddingApplied, sourceId, projectedMillis);
    }

    /** A group uses its current footprint, never a corridor to historical smoothed geometry. */
    BBox preserveGroupCoverage(BBox steered) {
        return consolidated ? box : steered;
    }

    BBox predict(float ageMs, float maxExtrapolationMs) {
        // Accessibility/OCR rectangles already follow content through the viewport transform.
        // Extrapolating classifier geometry turns tiny line-bound changes into visible drift.
        if (consolidated || "text_smut".equals(category)) return box;
        if (projectedMillis > 0f && (projectedMillis >= maxExtrapolationMs || ageMs <= 0f)) return box;
        float total = Math.max(0f, Math.min(maxExtrapolationMs, projectedMillis + ageMs));
        // Recover the measured origin before rounding the total movement once.
        // Rounding just the remaining interval can add a pixel at the limit.
        int x = box.getX() - Math.round(velocityXPerMs * projectedMillis);
        int y = box.getY() - Math.round(velocityYPerMs * projectedMillis);
        return new BBox(
                Math.max(0, Math.round(x + velocityXPerMs * total)),
                Math.max(0, Math.round(y + velocityYPerMs * total)),
                box.getWidth(),
                box.getHeight());
    }

    boolean canPredict(float ageMs, float limitMs) {
        return projectedMillis + Math.max(0f, ageMs) < limitMs && isMoving();
    }

    boolean isMoving() {
        return !consolidated && !"text_smut".equals(category)
                && (Math.abs(velocityXPerMs) >= 0.005f
                || Math.abs(velocityYPerMs) >= 0.005f);
    }
}
