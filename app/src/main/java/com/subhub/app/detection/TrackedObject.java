package com.subhub.app.detection;

import com.subhub.app.capture.ImageTime;

/** Mutable temporal state for one censored object. */
public final class TrackedObject {
    private static final int CONFIRMATION_OBSERVATIONS = 5;
    private final int id;
    private final String category;
    private final String className;
    private BBox box;
    private BBox rawBox;
    // Keep the observed extent only while a live track straddles the viewport.
    // Matching and presentation still see the intersection at the current pose.
    private record Partial(BBox rendered, BBox raw, BBox prediction, long dx, long dy,
            int width, int height) {}
    private Partial partial;
    // Only the detached frame may carry additional coverage from that same image.
    private BBox displayBox;
    private Detection.Edge displayEdge;
    private float confidence;
    private long lastSeenNanos;
    private ImageTime imageTime;
    private float projectedMillis;
    private int framesTracked;
    private int framesMissing;
    /** Screen-space velocity in pixels per millisecond. */
    private float velocityX;
    private float velocityY;
    private boolean active = true;
    private boolean visible;
    private int supportingObservations = 1;
    private BBox predictionOriginBox;
    private String anchorKey;
    private Detection.ObservationSource observationSource;
    /** Provenance of rawBox, carried opaquely without affecting tracker decisions. */
    private RenderSourceReference renderSourceReference;

    TrackedObject(int id, Detection detection, long nowNanos) {
        this(id, detection, nowNanos, true);
    }

    TrackedObject(int id, Detection detection, long nowNanos, boolean visibleImmediately) {
        this.id = id;
        category = detection.getCategory();
        className = detection.getClassName();
        box = detection.getBox();
        rawBox = detection.getBox();
        renderSourceReference = detection.getRenderSourceReference();
        predictionOriginBox = box;
        partial = observedPartial(detection, box);
        confidence = detection.getConfidence();
        lastSeenNanos = nowNanos;
        framesTracked = 1;
        visible = visibleImmediately;
        anchorKey = detection.getAnchorKey();
        observationSource = detection.getSource();
    }

    private TrackedObject(TrackedObject source) {
        id = source.id;
        category = source.category;
        className = source.className;
        box = source.box;
        rawBox = source.rawBox;
        partial = source.partial;
        displayBox = source.displayBox;
        displayEdge = source.displayEdge;
        renderSourceReference = source.renderSourceReference;
        confidence = source.confidence;
        lastSeenNanos = source.lastSeenNanos;
        imageTime = source.imageTime;
        projectedMillis = source.projectedMillis;
        framesTracked = source.framesTracked;
        framesMissing = source.framesMissing;
        velocityX = source.velocityX;
        velocityY = source.velocityY;
        active = source.active;
        visible = source.visible;
        supportingObservations = source.supportingObservations;
        predictionOriginBox = source.predictionOriginBox;
        anchorKey = source.anchorKey;
        observationSource = source.observationSource;
    }

    public int getId() { return id; }
    public String getCategory() { return category; }
    public String getClassName() { return className; }
    public BBox getBox() { return box; }
    public BBox getRawBox() { return rawBox; }

    /** Additional coverage has no independent velocity or confirmation evidence. */
    public boolean hasAdditionalCoverage() { return displayBox != null; }
    public BBox getDisplayBox() { return displayBox == null ? box : displayBox; }

    /** Source pixels used by both world projection and coverage checks before projection. */
    public BBox getWorldRenderInput() {
        if (displayBox != null) return displayBox;
        return renderSourceReference.isKnown() ? rawBox : box;
    }

    /** World layers move between detector commits. Clip at draw time so a reversal
     * can reveal the rest of the same observation without changing tracker bounds. */
    public BBox worldLayerExtent(int width, int height) {
        if (displayBox != null) {
            return displayEdge != null && displayEdge.width() == width && displayEdge.height() == height
                    ? displayEdge.extent() : displayBox;
        }
        BBox visibleBox = getWorldRenderInput();
        if (!active || partial == null || partial.width != width || partial.height != height
                || visibleBox.getArea() == 0) return visibleBox;
        BBox observed = renderSourceReference.isKnown() ? partial.raw : partial.rendered;
        return new BBox((int) (observed.getX() + partial.dx), (int) (observed.getY() + partial.dy),
                observed.getWidth(), observed.getHeight());
    }

    public RenderSourceReference getRenderSourceReference() { return renderSourceReference; }
    public float getConfidence() { return confidence; }
    public long getLastSeenNanos() { return lastSeenNanos; }
    public int getFramesTracked() { return framesTracked; }
    public int getFramesMissing() { return framesMissing; }
    public float getVelocityX() { return velocityX; }
    public float getVelocityY() { return velocityY; }

    /** Source time already predicted into this box, or infinity if the tracker stopped predicting. */
    public float getProjectedMillis() { return projectedMillis; }
    public boolean isActive() { return active; }
    public boolean isVisible() { return visible; }
    public boolean isConfirmed() { return supportingObservations >= CONFIRMATION_OBSERVATIONS; }
    public String getAnchorKey() { return anchorKey; }
    public Detection.ObservationSource getObservationSource() { return observationSource; }

    /** Immutable-by-convention renderer handoff detached from subsequent tracker mutation. */
    public TrackedObject snapshot() { return new TrackedObject(this); }

    /** Detached identity evidence in another viewport; never moves the owned tracker. */
    public TrackedObject snapshotOffsetToViewport(int dx, int dy, int width, int height) {
        TrackedObject projected = new TrackedObject(this);
        projected.offset(dx, dy, width, height);
        return projected;
    }

    /**
     * Preserves this stable identity while presenting geometry from a freshly reacquired track.
     * Used only by render arbitration; tracker state and detection bookkeeping remain untouched.
     */
    TrackedObject renderSnapshotWithGeometryFrom(TrackedObject geometrySource) {
        TrackedObject rendered = new TrackedObject(this);
        if (geometrySource == null) return rendered;
        rendered.box = geometrySource.box;
        rendered.rawBox = geometrySource.rawBox;
        rendered.partial = geometrySource.partial;
        rendered.displayBox = geometrySource.displayBox;
        rendered.displayEdge = geometrySource.displayEdge;
        rendered.renderSourceReference = geometrySource.renderSourceReference;
        rendered.predictionOriginBox = geometrySource.predictionOriginBox;
        rendered.confidence = Math.max(confidence, geometrySource.confidence);
        rendered.lastSeenNanos = geometrySource.lastSeenNanos;
        rendered.imageTime = geometrySource.imageTime;
        rendered.projectedMillis = geometrySource.projectedMillis;
        rendered.framesMissing = 0;
        rendered.velocityX = geometrySource.velocityX;
        rendered.velocityY = geometrySource.velocityY;
        rendered.visible = true;
        rendered.active = true;
        if (geometrySource.anchorKey != null) rendered.anchorKey = geometrySource.anchorKey;
        if (geometrySource.observationSource != null) {
            rendered.observationSource = geometrySource.observationSource;
        }
        return rendered;
    }

    void update(Detection detection, BBox renderedBox, float dx, float dy, long nowNanos) {
        rawBox = detection.getBox();
        renderSourceReference = detection.getRenderSourceReference();
        partial = observedPartial(detection, renderedBox);
        box = renderedBox;
        predictionOriginBox = renderedBox;
        confidence = detection.getConfidence();
        lastSeenNanos = nowNanos;
        imageTime = null;
        projectedMillis = 0f;
        framesTracked++;
        framesMissing = 0;
        active = true;
        visible = true;
        velocityX = dx;
        velocityY = dy;
        // A recycled row can replace its caption at exactly the same coordinates.
        // Keep the region ID for accounting, but require evidence for the new text.
        // Unanchored OCR can support the row without erasing its last known anchor.
        String nextAnchor = detection.getAnchorKey();
        boolean text = "text_smut".equals(category);
        if (text && "".equals(nextAnchor)) nextAnchor = null;
        if (text && nextAnchor != null && anchorKey != null
                && !anchorKey.isEmpty() && !anchorKey.equals(nextAnchor)) {
            supportingObservations = 1;
        } else if (!isConfirmed()) {
            supportingObservations++;
        }
        if (nextAnchor != null) anchorKey = nextAnchor;
        observationSource = detection.getSource();
    }

    void miss(BBox predicted) { miss(predicted, null); }

    void miss(BBox predicted, ImageTime time) {
        // Consecutive misses are each projected from the last observation, never from one another.
        projectedMillis = time == null ? 0f : predicted == null ? Float.POSITIVE_INFINITY
                : time.elapsedSince(imageTime) / 1_000_000f;
        framesMissing++;
        if (predicted != null && !predicted.equals(box)) {
            partial = null;
            box = predicted;
        }
    }

    void stampImage(ImageTime time) { imageTime = time; }

    float motionInterval(long nowNanos, ImageTime time) {
        if (time != null) return time.elapsedSince(imageTime) / 1_000_000f;
        return imageTime == null ? Math.max(0f, (nowNanos - lastSeenNanos) / 1_000_000f) : 0f;
    }

    void resetVelocity() { velocityX = velocityY = 0f; }

    BBox predict(long nowNanos, float maxExtrapolationMs) {
        return predict(nowNanos, maxExtrapolationMs, null);
    }

    BBox predict(long nowNanos, float maxExtrapolationMs, ImageTime time) {
        if (!active || maxExtrapolationMs <= 0f) return box;
        float elapsedMs = motionInterval(nowNanos, time);
        if (time != null && elapsedMs == 0f) return box;
        float predictionMs = Math.min(elapsedMs, maxExtrapolationMs);
        return new BBox(
                Math.max(0, Math.round(predictionOriginBox.getX() + velocityX * predictionMs)),
                Math.max(0, Math.round(predictionOriginBox.getY() + velocityY * predictionMs)),
                predictionOriginBox.getWidth(),
                predictionOriginBox.getHeight());
    }

    // Two masks can expose the same strip at an edge. Only an observed,
    // fully containing extent can replace it. Never synthesize a union.
    private boolean canExtendStrip(BBox strip, BBox extent, int width, int height) {
        if (partial == null || partial.width != width || partial.height != height
                || !box.equals(strip) || !rawBox.equals(strip)) return false;
        BBox current = worldLayerExtent(width, height);
        return extent.getArea() > current.getArea() && contains(extent, current);
    }

    /**
     * A second, independently qualified hit may enclose the primary observation.
     * Preserve the actual observed extent for this frame alone. Never infer a
     * bounding union or transfer the primary identity's history to this region.
     */
    void includeCoverage(Detection extra) {
        if (framesMissing != 0 || observationSource != Detection.ObservationSource.VISUAL
                || extra.getSource() != observationSource || category.startsWith("text_")
                || extra.getCategory().startsWith("text_")
                || renderSourceReference != extra.getRenderSourceReference()) return;
        BBox visible = extra.getBox();
        Detection.Edge edge = extra.edge();
        BBox current = getWorldRenderInput();
        if (!contains(visible, current) || !contains(visible, box) || !contains(visible, rawBox)) return;
        // Do not infer cross-category correspondence from matching clipped strips.
        if (current.equals(visible) && !category.equals(extra.getCategory())) return;
        if (displayEdge != null && edge != null
                && (edge.width() != displayEdge.width() || edge.height() != displayEdge.height())) return;
        if (edge != null && partial != null
                && (edge.width() != partial.width || edge.height() != partial.height)) return;
        BBox prior = observedExtent();
        BBox extent = edge == null ? visible : edge.extent();
        if (extent.getArea() <= prior.getArea() || !contains(extent, prior)) return;
        displayBox = visible;
        displayEdge = edge;
    }

    /** Visible strips alone do not prove containment if the user scrolls back. */
    boolean coversMiss(TrackedObject missed) {
        return framesMissing == 0 && missed.framesMissing > 0
                && renderSourceReference == missed.renderSourceReference
                && contains(getWorldRenderInput(), missed.getWorldRenderInput())
                && contains(observedExtent(), missed.observedExtent());
    }

    private BBox observedExtent() {
        if (displayBox != null) return displayEdge == null ? displayBox : displayEdge.extent();
        return partial == null ? getWorldRenderInput() : worldLayerExtent(partial.width, partial.height);
    }

    private static boolean contains(BBox outer, BBox inner) {
        return outer.getX() <= inner.getX() && outer.getY() <= inner.getY()
                && outer.getRight() >= inner.getRight() && outer.getBottom() >= inner.getBottom();
    }

    /** Render-only duplicate selection must preserve the winning track's age and identity. */
    TrackedObject withCoveredEdge(TrackedObject extra) {
        Partial edge = extra.partial;
        if (edge == null || lastSeenNanos != extra.lastSeenNanos || framesMissing != extra.framesMissing
                || renderSourceReference != extra.renderSourceReference || !category.equals(extra.category)
                || !canExtendStrip(extra.getWorldRenderInput(), extra.worldLayerExtent(edge.width, edge.height),
                        edge.width, edge.height)) return this;
        TrackedObject rendered = snapshot();
        rendered.partial = edge;
        rendered.displayBox = null;
        rendered.displayEdge = null;
        return rendered;
    }

    private static Partial observedPartial(Detection detection, BBox rendered) {
        Detection.Edge edge = detection.edge();
        if (edge == null) return null;
        // A smoothed or separately retained rectangle owns its own geometry.
        BBox extent = rendered.equals(detection.getBox()) ? edge.extent() : rendered;
        return new Partial(extent, edge.extent(), extent, 0, 0, edge.width(), edge.height());
    }

    void offset(int dx, int dy, int frameWidth, int frameHeight) {
        displayBox = null;
        displayEdge = null;
        Partial prior = partial;
        if (prior != null && (prior.width != frameWidth || prior.height != frameHeight)) prior = null;
        BBox rendered = prior == null ? box : prior.rendered;
        BBox raw = prior == null ? rawBox : prior.raw;
        BBox prediction = prior == null ? predictionOriginBox : prior.prediction;
        long x = prior == null ? dx : prior.dx + dx;
        long y = prior == null ? dy : prior.dy + dy;
        box = rendered.shiftedIntersection(x, y, frameWidth, frameHeight);
        rawBox = raw == rendered ? box : raw.shiftedIntersection(x, y, frameWidth, frameHeight);
        predictionOriginBox = prediction == rendered ? box : prediction.shiftedIntersection(x, y, frameWidth, frameHeight);
        if (box.getArea() == 0) active = false;
        partial = active && (box.getArea() != rendered.getArea() || rawBox.getArea() != raw.getArea()
                || predictionOriginBox.getArea() != prediction.getArea())
                ? new Partial(rendered, raw, prediction, x, y, frameWidth, frameHeight) : null;
    }

    void deactivate() {
        active = false;
        visible = false;
    }
}
