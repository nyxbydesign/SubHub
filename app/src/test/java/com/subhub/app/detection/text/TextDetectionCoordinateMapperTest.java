package com.subhub.app.detection.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

public final class TextDetectionCoordinateMapperTest {
    @Test public void startupTextKeepsBothScreenDimensionsBeforeAnyUsableCapture() {
        BBox caption = new BBox(168, 21, 709, 158);
        Detection text = new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .99f, caption, true, false,
                Detection.ObservationSource.ACCESSIBILITY, Detection.GeometryQuality.EXACT, "caption");
        BBox faceBox = new BBox(302, 632, 162, 139);
        Detection face = new Detection("FACE", "face", .3359375f, faceBox, true, false);

        for (int[] partial : new int[][]{{1, 1}, {1080, 1}, {1, 2400}}) {
            TextDetectionCoordinateMapper.CaptureBasis basis = TextDetectionCoordinateMapper.captureOrScreen(
                    partial[0], partial[1], 1080, 2400);
            assertEquals(1080, basis.width());
            assertEquals(2400, basis.height());
            List<Detection> mapped = TextDetectionCoordinateMapper.screenToCapture(
                    List.of(text), 1080, 2400, basis.width(), basis.height());
            List<Detection> fused = DetectionFusion.merge(List.of(face), mapped);
            assertEquals(2, fused.size());
            assertEquals(faceBox, fused.get(0).getBox());
            assertEquals(caption, fused.get(1).getBox());
            assertEquals("caption", fused.get(1).getAnchorKey());
        }

        TextDetectionCoordinateMapper.CaptureBasis actual = TextDetectionCoordinateMapper.captureOrScreen(
                1080, 2268, 1080, 2400);
        assertEquals(1080, actual.width());
        assertEquals(2268, actual.height());
    }

    @Test public void windowCaptureScaleRoundTripsToOriginalScreenPosition() {
        Detection screenDetection = new Detection(
                "TEXT_SMUT_FETISH", "text_smut", 0.9f,
                new BBox(80, 1200, 920, 64), true, false);

        List<Detection> mapped = TextDetectionCoordinateMapper.screenToCapture(
                Collections.singletonList(screenDetection), 1080, 2400, 1080, 2268);

        BBox capture = mapped.get(0).getBox();
        assertEquals(1134, capture.getY());
        assertEquals(60, capture.getHeight());
        assertEquals(1200, Math.round(capture.getY() * (2400f / 2268f)));
        assertEquals(1263, Math.round(capture.getBottom() * (2400f / 2268f)));
    }

    @Test public void fullDisplayCapturePreservesTextBounds() {
        BBox original = new BBox(80, 900, 920, 64);
        Detection detection = new Detection(
                "TEXT_SMUT_EXPLICIT", "text_smut", 0.9f, original, true, false);

        List<Detection> mapped = TextDetectionCoordinateMapper.screenToCapture(
                Collections.singletonList(detection), 1080, 2400, 1080, 2400);

        assertEquals(original, mapped.get(0).getBox());
    }

    @Test public void mappingPreservesAccessibilityIdentityAndGeometryAuthority() {
        Detection detection = new Detection(
                "TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", 0.91f,
                new BBox(50, 500, 600, 80), true, false,
                Detection.ObservationSource.ACCESSIBILITY,
                Detection.GeometryQuality.EXACT,
                "a11y:id:caption-42");

        Detection mapped = TextDetectionCoordinateMapper.screenToCapture(
                Collections.singletonList(detection), 1080, 2400, 540, 1200).get(0);

        assertSame(Detection.ObservationSource.ACCESSIBILITY, mapped.getSource());
        assertSame(Detection.GeometryQuality.EXACT, mapped.getGeometryQuality());
        assertEquals("a11y:id:caption-42", mapped.getAnchorKey());
    }
}
