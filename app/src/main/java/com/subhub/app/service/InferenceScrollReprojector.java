package com.subhub.app.service;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.text.DetectionFusion;

import java.util.ArrayList;
import java.util.List;

/** Reprojects detector results from their screenshot scroll position to the live viewport. */
final class InferenceScrollReprojector {
    private InferenceScrollReprojector() {}

    record TextSource(List<Detection> detections, int width, int height, long x, long y) {}

    record TextSources(TextSource accessibility, TextSource ocr) {
        static final TextSources EMPTY = new TextSources(null, null);

        boolean isEmpty() { return accessibility == null && ocr == null; }

        List<Detection> at(int width, int height, int vw, int vh, long x, long y) {
            return resolve(width, height, vw, vh, x, y, false);
        }

        List<Detection> forDisplay(int width, int height, int vw, int vh, long x, long y) {
            return resolve(width, height, vw, vh, x, y, true);
        }

        private List<Detection> resolve(int width, int height, int vw, int vh, long x, long y, boolean display) {
            return DetectionFusion.mergeConfirmedText(
                    project(accessibility, width, height, vw, vh, x, y, display),
                    project(ocr, width, height, vw, vh, x, y, false), width, height);
        }
    }

    // Clipping text to an older visual frame first can erase a line already in view.
    static List<Detection> fuseAtViewport(List<Detection> visual, TextSources text,
            int width, int height, int vw, int vh, long visualX, long visualY, long x, long y) {
        List<Detection> aligned = toCurrentViewport(visual, width, height, vw, vh, visualX, visualY, x, y);
        return text.isEmpty() ? aligned : DetectionFusion.mergeWithImages(
                aligned, text.at(width, height, vw, vh, x, y));
    }

    private static List<Detection> project(TextSource source, int width, int height,
            int vw, int vh, long x, long y, boolean displayLines) {
        if (source == null) return List.of();
        ScreenMotion shift = frameMotion(source.x, source.y, x, y, width, height, vw, vh);
        float scaleX = width / (float) source.width;
        float scaleY = height / (float) source.height;
        List<Detection> result = new ArrayList<>(source.detections.size());
        for (Detection detection : source.detections) {
            BBox box = detection.getBox();
            if ((long) Math.round(box.getRight() * scaleX) + shift.dx <= 0
                    || (long) Math.round(box.getBottom() * scaleY) + shift.dy <= 0) continue;
            BBox scaled = scale(box, scaleX, scaleY);
            Detection projected = detection.project(scaled, shift.dx, shift.dy, width, height);
            if (projected == null) continue;
            if (!displayLines || detection.sourceLines().isEmpty()) {
                result.add(projected);
                continue;
            }
            // Keep every observed row while the block intersects the viewport. The world
            // renderer clips at draw time so a reversal can restore a row without another scan.
            int index = 0;
            for (BBox row : detection.sourceLines()) {
                BBox line = scale(row, scaleX, scaleY);
                BBox extent = new BBox(line.getX() + shift.dx, line.getY() + shift.dy,
                        line.getWidth(), line.getHeight());
                result.add(new Detection(detection.getClassName(), detection.getCategory(),
                        detection.getConfidence(), extent, detection.isNsfw(), detection.isExposed(),
                        detection.getSource(), detection.getGeometryQuality(),
                        detection.getAnchorKey() + "/line/" + index++)
                        .withRenderSourceReference(detection.getRenderSourceReference()));
            }
        }
        return result;
    }

    private static BBox scale(BBox box, float x, float y) {
        int left = Math.round(box.getX() * x), top = Math.round(box.getY() * y);
        return new BBox(left, top, Math.max(1, Math.round(box.getRight() * x) - left),
                Math.max(1, Math.round(box.getBottom() * y) - top));
    }

    static List<Detection> toCurrentViewport(
            List<Detection> detections,
            int frameWidth,
            int frameHeight,
            int viewportWidth,
            int viewportHeight,
            long requestedScrollX,
            long requestedScrollY,
            long currentScrollX,
            long currentScrollY) {
        ScreenMotion motion = frameMotion(requestedScrollX, requestedScrollY,
                currentScrollX, currentScrollY, frameWidth, frameHeight, viewportWidth, viewportHeight);
        if (!motion.moved() || detections.isEmpty()) return detections;
        int dx = motion.dx, dy = motion.dy;
        List<Detection> shifted = new ArrayList<>(detections.size());
        for (Detection detection : detections) {
            Detection projected = detection.project(detection.getBox(), dx, dy, frameWidth, frameHeight);
            if (projected != null) shifted.add(projected);
        }
        return shifted;
    }

    /** Difference of projected positions avoids accumulating rounding error on long reversals. */
    static ScreenMotion frameMotion(long fromX, long fromY, long toX, long toY,
            int width, int height, int viewportWidth, int viewportHeight) {
        return new ScreenMotion(frameDelta(fromX, toX, width, viewportWidth),
                frameDelta(fromY, toY, height, viewportHeight));
    }

    private static int frameDelta(long from, long to, int size, int viewport) {
        if (from == to) return 0;
        double scale = size / (double) Math.max(1, viewport);
        return saturatingInt(Math.round(from * scale) - Math.round(to * scale));
    }

    static ScreenMotion screenMotion(
            long requestedScrollX,
            long requestedScrollY,
            long currentScrollX,
            long currentScrollY) {
        return new ScreenMotion(
                saturatingInt(-(currentScrollX - requestedScrollX)),
                saturatingInt(-(currentScrollY - requestedScrollY)));
    }

    private static int saturatingInt(long value) {
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, value));
    }

    static final class ScreenMotion {
        final int dx;
        final int dy;

        ScreenMotion(int dx, int dy) {
            this.dx = dx;
            this.dy = dy;
        }

        boolean moved() { return dx != 0 || dy != 0; }
    }
}
