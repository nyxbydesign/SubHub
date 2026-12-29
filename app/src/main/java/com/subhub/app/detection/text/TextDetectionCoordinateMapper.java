package com.subhub.app.detection.text;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Maps screen-space Accessibility text boxes into the current screenshot frame. */
public final class TextDetectionCoordinateMapper {
    private TextDetectionCoordinateMapper() {}

    public record CaptureBasis(int width, int height) { }

    /** Until the first capture provides both dimensions, native text stays in screen space. */
    public static CaptureBasis captureOrScreen(int captureWidth, int captureHeight, int screenWidth, int screenHeight) {
        return hasCaptureBasis(captureWidth, captureHeight)
                ? new CaptureBasis(captureWidth, captureHeight) : new CaptureBasis(screenWidth, screenHeight);
    }

    public static boolean hasCaptureBasis(int width, int height) { return width > 1 && height > 1; }

    public static List<Detection> screenToCapture(
            List<Detection> source,
            int screenWidth,
            int screenHeight,
            int captureWidth,
            int captureHeight) {
        if (source == null || source.isEmpty() || screenWidth <= 0 || screenHeight <= 0
                || captureWidth <= 0 || captureHeight <= 0) return Collections.emptyList();
        List<Detection> mapped = new ArrayList<>(source.size());
        for (Detection detection : source) {
            if (detection == null) continue;
            BBox box = scale(detection.getBox(), screenWidth, screenHeight, captureWidth, captureHeight);
            Detection target = new Detection(detection.getClassName(), detection.getCategory(),
                    detection.getConfidence(), box, detection.isNsfw(), detection.isExposed(),
                    detection.getSource(), detection.getGeometryQuality(), detection.getAnchorKey());
            if (!detection.sourceLines().isEmpty()) {
                List<BBox> rows = new ArrayList<>(detection.sourceLines().size());
                for (BBox row : detection.sourceLines()) {
                    rows.add(scale(row, screenWidth, screenHeight, captureWidth, captureHeight));
                }
                target = target.withSourceLines(rows);
            }
            mapped.add(target);
        }
        return Collections.unmodifiableList(mapped);
    }

    private static BBox scale(BBox box, int screenWidth, int screenHeight, int captureWidth, int captureHeight) {
        int left = clamp(scaleEdge(box.getX(), screenWidth, captureWidth), 0, captureWidth - 1);
        int top = clamp(scaleEdge(box.getY(), screenHeight, captureHeight), 0, captureHeight - 1);
        int right = clamp(scaleEdge(box.getRight(), screenWidth, captureWidth), left + 1, captureWidth);
        int bottom = clamp(scaleEdge(box.getBottom(), screenHeight, captureHeight), top + 1, captureHeight);
        return new BBox(left, top, right - left, bottom - top);
    }

    private static int scaleEdge(int value, int sourceExtent, int targetExtent) {
        return Math.round(value * (targetExtent / (float) sourceExtent));
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}
