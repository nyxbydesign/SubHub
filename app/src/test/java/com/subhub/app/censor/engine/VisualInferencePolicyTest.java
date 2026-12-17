package com.subhub.app.censor.engine;

import static org.junit.Assert.*;

import com.subhub.app.detection.CensorCoverage;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.DetectionPreset;
import java.util.Arrays;
import java.util.LinkedHashSet;
import org.junit.Test;

public final class VisualInferencePolicyTest {
    @Test public void fastAndQualityPreserveModelAndCategoryThresholdControls() {
        DetectorConfig source = DetectorConfig.builder().inferenceResolution(512).modelFilename("512n_fp16.onnx")
                .confidenceThreshold(.47f).boxPadding(.1f).minDetectionSize(19).detectCovered(true)
                .enabledCategories(new LinkedHashSet<>(Arrays.asList("face", "breasts_covered")))
                .censorCoverage(CensorCoverage.WHOLE_PERSON).inferenceThreads(4).detectionIntervalMs(80).build();
        DetectorConfig fast = VisualInferencePolicy.fast(source), quality = VisualInferencePolicy.quality(source);
        assertEquals(320, fast.getInferenceResolution()); assertEquals(0, fast.getDetectionIntervalMs());
        assertEquals(512, quality.getInferenceResolution()); assertEquals(80, quality.getDetectionIntervalMs());
        for (DetectorConfig config : Arrays.asList(fast, quality)) {
            assertEquals(source.getModelFilename(), config.getModelFilename());
            assertEquals(source.getEnabledCategories(), config.getEnabledCategories());
            assertEquals(.47f, config.getConfidenceThreshold(), 0); assertEquals(.1f, config.getBoxPadding(), 0);
            assertEquals(19, config.getMinDetectionSize()); assertTrue(config.isDetectCovered());
            assertEquals(4, config.getInferenceThreads());
        }
        assertEquals(CensorCoverage.WHOLE_PERSON, fast.getCensorCoverage());
        assertEquals(CensorCoverage.DETECTED_AREAS, quality.getCensorCoverage());
    }

    @Test public void rectangularInputMatchesExistingStrideAndSquareCutoff() {
        assertArrayEquals(new int[]{160, 320}, VisualInferencePolicy.rectangularInput(1080, 2400, 320));
        assertArrayEquals(new int[]{320, 160}, VisualInferencePolicy.rectangularInput(2400, 1080, 320));
        assertNull(VisualInferencePolicy.rectangularInput(1000, 1000, 320));
        assertNull(VisualInferencePolicy.rectangularInput(0, 2400, 320));
        assertNull(VisualInferencePolicy.rectangularInput(1080, 2400, 16));
    }

    @Test public void settledDetailPreservesColdMotionAndTensorBudget() {
        var high = DetectionPreset.HIGH.applyTo(DetectorConfig.builder()).build();
        var small = high.toBuilder().inferenceResolution(384).build();
        assertArrayEquals(new int[]{224, 448},
                VisualInferencePolicy.settledInput(1344, 2856, high, true, true, true));
        assertArrayEquals(new int[]{448, 224},
                VisualInferencePolicy.settledInput(2992, 1344, high, true, true, true));
        assertNull(VisualInferencePolicy.settledInput(1344, 2856, high, false, true, true));
        assertNull(VisualInferencePolicy.settledInput(1344, 2856, high, true, false, true));
        assertNull(VisualInferencePolicy.settledInput(1344, 2856, high, true, true, false));
        assertNull(VisualInferencePolicy.settledInput(1344, 2856, small, true, true, true));
        assertNull(VisualInferencePolicy.settledInput(160, 320, high, true, true, true));
        assertNull(VisualInferencePolicy.settledInput(1600, 2560, high, true, true, true));
    }

    @Test public void mediumRecoversSmallFacesOnlyOnConfirmedSettledFrames() {
        var medium = DetectionPreset.MEDIUM.applyTo(DetectorConfig.builder()).build();
        assertArrayEquals(new int[]{192, 416},
                VisualInferencePolicy.settledInput(1344, 2992, medium, true, true, true));
        assertArrayEquals(new int[]{416, 192},
                VisualInferencePolicy.settledInput(2992, 1344, medium, true, true, true));
        assertNull(VisualInferencePolicy.settledInput(1344, 2992, medium, false, true, true));
        assertNull(VisualInferencePolicy.settledInput(1344, 2992, medium, true, false, true));
        assertArrayEquals(new int[]{192, 416},
                VisualInferencePolicy.settledInput(1344, 2992, medium, true, true, false));
        assertNull(VisualInferencePolicy.settledInput(1344, 2992, medium, false, true, false));
        assertNull(VisualInferencePolicy.settledInput(1344, 2992, medium, true, false, false));
        assertNull(VisualInferencePolicy.settledInput(1600, 2560, medium, true, true, true));
        for (var unsupported : Arrays.asList(
                medium.toBuilder().inferenceResolution(512).build(),
                medium.toBuilder().inferenceThreads(4).inferenceResolution(320).build(),
                medium.toBuilder().enabledCategories(java.util.Collections.emptySet()).build(),
                DetectionPreset.LOW.applyTo(DetectorConfig.builder()).build())) {
            assertNull(VisualInferencePolicy.settledInput(1344, 2992, unsupported, true, true, true));
        }
    }

    @Test public void qualityCropsPreserveWholeTopBottomControlsAndNativeDetail() {
        crop(VisualInferencePolicy.qualityCrop(1080, 2400, 0), 0, 0, 1080, 2400);
        crop(VisualInferencePolicy.qualityCrop(1080, 2400, 1), 0, 0, 1080, 1968);
        crop(VisualInferencePolicy.qualityCrop(1080, 2400, 2), 0, 432, 1080, 1968);
        crop(VisualInferencePolicy.qualityCrop(2400, 1080, 1), 0, 0, 1968, 1080);
        crop(VisualInferencePolicy.qualityCrop(2400, 1080, 2), 432, 0, 1968, 1080);
        crop(VisualInferencePolicy.qualityCrop(1000, 1000, 2), 0, 0, 1000, 1000);
        assertThrows(IllegalArgumentException.class, () -> VisualInferencePolicy.qualityCrop(0, 100, 0));
    }

    @Test public void inspectionInventoryIncludesOnlyEnabledModelCategories() {
        DetectorConfig config = DetectorConfig.builder().enabledCategories(new LinkedHashSet<>(
                Arrays.asList("face", "eyes", "breasts_covered", "smutWords", "unsupported"))).build();
        assertEquals(new LinkedHashSet<>(Arrays.asList("face", "breasts_covered", "eyes")),
                VisualInferencePolicy.inspectedCategories(config));
        assertTrue(VisualInferencePolicy.inspectedCategories(DetectorConfig.builder()
                .enabledCategories(new LinkedHashSet<>(Arrays.asList("eyes"))).build()).isEmpty());
    }

    private static void crop(VisualInferencePolicy.Crop crop, int left, int top, int width, int height) {
        assertEquals(left, crop.left); assertEquals(top, crop.top); assertEquals(width, crop.width); assertEquals(height, crop.height);
    }
}
