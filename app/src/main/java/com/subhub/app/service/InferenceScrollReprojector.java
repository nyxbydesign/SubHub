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
            return DetectionFusion.merge(List.of(),
                    project(accessibility, width, height, vw, vh, x, y),
                    project(ocr, width, height, vw, vh, x, y));
        }
    }

    // Clipping text to an older visual frame first can erase a line already in view.
    static List<Detection> fuseAtViewport(List<Detection> visual, TextSources text,
            int width, int height, int vw, int vh, long visualX, long visualY, long x, long y) {
        List<Detection> aligned = toCurrentViewport(visual, width, height, vw, vh, visualX, visualY, x, y);
        return text.isEmpty() ? aligned : DetectionFusion.merge(aligned, text.at(width, height, vw, vh, x, y));
    }

    private static List<Detection> project(TextSource source, int width, int height,
            int vw, int vh, long x, long y) {
        if (source == null) return List.of();
        ScreenMotion shift = frameMotion(source.x, source.y, x, y, width, height, vw, vh);
        float scaleX = width / (float) source.width;
        float scaleY = height / (float) source.height;
        List<Detection> result = new ArrayList<>(source.detections.size());
        for (Detection detection : source.detections) {
            BBox box = detection.getBox();
            int left = Math.round(box.getX() * scaleX) + shift.dx;
            int top = Math.round(box.getY() * scaleY) + shift.dy;
            int right = Math.round(box.getRight() * scaleX) + shift.dx;
            int bottom = Math.round(box.getBottom() * scaleY) + shift.dy;
            if (right <= 0 || bottom <= 0 || left >= width || top >= height) continue;
            left = Math.max(0, left);
            top = Math.max(0, top);
            BBox clipped = new BBox(left, top, Math.max(1, Math.min(width, right) - left),
                    Math.max(1, Math.min(height, bottom) - top));
            result.add(withBox(detection, clipped));
        }
        return result;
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
            BBox box = detection.getBox();
            int left = clamp(box.getX() + dx, 0, frameWidth);
            int top = clamp(box.getY() + dy, 0, frameHeight);
            int right = clamp(box.getRight() + dx, 0, frameWidth);
            int bottom = clamp(box.getBottom() + dy, 0, frameHeight);
            if (right <= left || bottom <= top) continue;
            shifted.add(withBox(detection, new BBox(left, top, right - left, bottom - top)));
        }
        return shifted;
    }

    private static Detection withBox(Detection detection, BBox box) {
        Detection projected = new Detection(detection.getClassName(), detection.getCategory(),
                detection.getConfidence(), box, detection.isNsfw(), detection.isExposed(),
                detection.getSource(), detection.getGeometryQuality(), detection.getAnchorKey())
                .withRenderSourceReference(detection.getRenderSourceReference());
        projected.setTrackId(detection.getTrackId());
        return projected;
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

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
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
