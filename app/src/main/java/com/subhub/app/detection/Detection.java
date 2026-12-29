package com.subhub.app.detection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** One decoded detector result in original-frame coordinates. */
public final class Detection {
    public enum ObservationSource {
        VISUAL,
        QUALITY_VISUAL,
        ACCESSIBILITY,
        OCR,
        EXACT_GEOMETRY
    }

    public enum GeometryQuality {
        MODEL,
        ESTIMATED,
        EXACT
    }

    private final String className;
    private final String category;
    private final float confidence;
    private final BBox box;
    private final boolean nsfw;
    private final boolean exposed;
    private final ObservationSource source;
    private final GeometryQuality geometryQuality;
    private final String anchorKey;
    private final RenderSourceReference renderSourceReference;
    record Edge(BBox extent, int width, int height) {}
    private final Edge edge;
    private final List<BBox> sourceLines;
    private int trackId = -1;

    public Detection(
            String className,
            String category,
            float confidence,
            BBox box,
            boolean nsfw,
            boolean exposed) {
        this(className, category, confidence, box, nsfw, exposed,
                inferSource(className), inferGeometryQuality(className), null);
    }

    public Detection(
            String className,
            String category,
            float confidence,
            BBox box,
            boolean nsfw,
            boolean exposed,
            ObservationSource source,
            GeometryQuality geometryQuality,
            String anchorKey) {
        this(className, category, confidence, box, nsfw, exposed, source,
                geometryQuality, anchorKey, RenderSourceReference.UNKNOWN, null, Collections.emptyList());
    }

    private Detection(String className, String category, float confidence, BBox box,
            boolean nsfw, boolean exposed, ObservationSource source,
            GeometryQuality geometryQuality, String anchorKey,
            RenderSourceReference renderSourceReference, Edge edge, List<BBox> sourceLines) {
        this.sourceLines = sourceLines;
        this.edge = edge;
        this.className = Objects.requireNonNull(className);
        this.category = Objects.requireNonNull(category);
        this.confidence = confidence;
        this.box = Objects.requireNonNull(box);
        this.nsfw = nsfw;
        this.exposed = exposed;
        this.source = Objects.requireNonNull(source);
        this.geometryQuality = Objects.requireNonNull(geometryQuality);
        this.anchorKey = anchorKey;
        this.renderSourceReference = Objects.requireNonNull(renderSourceReference);
    }

    public String getClassName() { return className; }
    public String getCategory() { return category; }
    public float getConfidence() { return confidence; }
    public BBox getBox() { return box; }
    public boolean isNsfw() { return nsfw; }
    public boolean isExposed() { return exposed; }
    public ObservationSource getSource() { return source; }
    public GeometryQuality getGeometryQuality() { return geometryQuality; }
    public String getAnchorKey() { return anchorKey; }
    public RenderSourceReference getRenderSourceReference() { return renderSourceReference; }
    public int getTrackId() { return trackId; }
    public void setTrackId(int trackId) { this.trackId = trackId; }

    /** Optional native rows in the source grid, consumed before viewport projection. */
    public List<BBox> sourceLines() { return sourceLines; }

    public Detection withSourceLines(List<BBox> lines) {
        if (source != ObservationSource.ACCESSIBILITY || geometryQuality != GeometryQuality.EXACT
                || !"text_smut".equals(category) || anchorKey == null || edge != null || lines.size() < 2) {
            throw new IllegalArgumentException("Expected an anchored native text block");
        }
        Detection copy = new Detection(className, category, confidence, box, nsfw, exposed,
                source, geometryQuality, anchorKey, renderSourceReference, null,
                Collections.unmodifiableList(new ArrayList<>(lines)));
        copy.trackId = trackId;
        return copy;
    }

    Edge edge() { return edge; }

    /** Only the world renderer can expose the clipped portion again on a reversal. */
    public BBox worldLayerExtent(int width, int height) {
        return edge != null && edge.width == width && edge.height == height ? edge.extent : box;
    }

    /** Keep only observed pixels recoverable when an in-flight result crosses an edge. */
    public Detection project(BBox scaled, int dx, int dy, int width, int height) {
        BBox visible = scaled.shiftedIntersection(dx, dy, width, height);
        if (visible.getArea() == 0) return null;
        Edge clipped = null;
        if (visible.getArea() != scaled.getArea() && scaled.getX() >= 0 && scaled.getY() >= 0
                && scaled.getRight() <= width && scaled.getBottom() <= height) {
            clipped = new Edge(new BBox(scaled.getX() + dx, scaled.getY() + dy,
                    scaled.getWidth(), scaled.getHeight()), width, height);
        }
        Detection copy = new Detection(className, category, confidence, visible, nsfw, exposed,
                source, geometryQuality, anchorKey, renderSourceReference, clipped, Collections.emptyList());
        copy.trackId = trackId;
        return copy;
    }

    /** Merge flags without transferring geometry from the supporting observation. */
    public Detection supportedBy(Detection other) {
        Detection copy = new Detection(className, category, Math.max(confidence, other.confidence), box,
                nsfw || other.nsfw, exposed || other.exposed, source, geometryQuality,
                anchorKey, renderSourceReference, edge, sourceLines);
        copy.trackId = trackId;
        return copy;
    }

    public Detection withObservation(
            ObservationSource valueSource,
            GeometryQuality valueGeometryQuality,
            String valueAnchorKey) {
        Detection copy = new Detection(className, category, confidence, box, nsfw, exposed,
                valueSource, valueGeometryQuality, valueAnchorKey, renderSourceReference, edge,
                source == valueSource && geometryQuality == valueGeometryQuality && valueAnchorKey != null
                        ? sourceLines : List.of());
        copy.trackId = trackId;
        return copy;
    }

    public Detection withRenderSourceReference(RenderSourceReference reference) {
        Detection copy = new Detection(className, category, confidence, box, nsfw, exposed,
                source, geometryQuality, anchorKey, reference, edge, sourceLines);
        copy.trackId = trackId;
        return copy;
    }

    private static ObservationSource inferSource(String className) {
        if (className != null && className.startsWith("TEXT_SMUT_OCR_")) {
            return ObservationSource.OCR;
        }
        if (className != null && className.startsWith("TEXT_SMUT_ACCESSIBILITY_")) {
            return ObservationSource.ACCESSIBILITY;
        }
        return ObservationSource.VISUAL;
    }

    private static GeometryQuality inferGeometryQuality(String className) {
        return className != null && className.startsWith("TEXT_SMUT_OCR_")
                ? GeometryQuality.EXACT : GeometryQuality.MODEL;
    }
}
