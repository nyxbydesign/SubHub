package com.subhub.app.service;

import com.subhub.app.detection.Detection;
import com.subhub.app.detection.text.TextSmutConfig;

import java.util.Collections;
import java.util.List;

/** Text coordinates retain their original capture size and camera through publication. */
final class TextDetectionSnapshot {
    InferenceScrollReprojector.TextSource source() {
        return detections.isEmpty() ? null : new InferenceScrollReprojector.TextSource(
                detections, width, height, scrollX, scrollY);
    }

    static final TextDetectionSnapshot EMPTY = new TextDetectionSnapshot(
            Collections.emptyList(), 1, 1, 0L, 0L, 0L);
    final List<Detection> detections;
    final int width;
    final int height;
    final long scrollX;
    final long scrollY;
    final long capturedAtUptimeMillis;
    final long epoch, sceneGeneration;
    final TextSmutConfig config;

    TextDetectionSnapshot(
            List<Detection> detections,
            int width,
            int height,
            long scrollX,
            long scrollY,
            long capturedAtUptimeMillis) {
        this(detections, width, height, scrollX, scrollY, capturedAtUptimeMillis,
                Long.MIN_VALUE, Long.MIN_VALUE, null);
    }

    TextDetectionSnapshot(
            List<Detection> detections,
            int width,
            int height,
            long scrollX,
            long scrollY,
            long capturedAtUptimeMillis,
            long epoch,
            long sceneGeneration,
            TextSmutConfig config) {
        this.detections = detections == null ? Collections.emptyList() : detections;
        this.width = Math.max(1, width);
        this.height = Math.max(1, height);
        this.scrollX = scrollX;
        this.scrollY = scrollY;
        this.capturedAtUptimeMillis = Math.max(0L, capturedAtUptimeMillis);
        this.epoch = epoch;
        this.sceneGeneration = sceneGeneration;
        this.config = config;
    }
}
