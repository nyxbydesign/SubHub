package com.subhub.app.detection.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Rect;
import android.os.Build;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.List;

@RunWith(AndroidJUnit4.class)
public final class AccessibilityTextSmutDetectorTest {
    @Test public void visibleNativeTextProducesOneAlignedLineDetection() {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        try {
            node.setVisibleToUser(true);
            node.setText("ordinary first line that is safe touch yourself like a needy pet");
            node.setBoundsInScreen(new Rect(70, 700, 1010, 810));

            List<Detection> detections = new AccessibilityTextSmutDetector().detect(
                    node, balanced(), 1080, 2400);

            assertEquals(1, detections.size());
            BBox box = detections.get(0).getBox();
            assertTrue("Expected the matched lower line: " + box, box.getY() >= 748);
            assertTrue("Expected line-height geometry: " + box, box.getHeight() <= 65);
        } finally {
            node.recycle();
        }
    }

    @Test public void returningNativeLineKeepsItsTrackAfterOneSettledMiss() {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        try {
            node.setVisibleToUser(true);
            node.setText("ordinary first line that is safe touch yourself like a needy pet");
            node.setBoundsInScreen(new Rect(70, 700, 1010, 810));
            var detector = new AccessibilityTextSmutDetector();
            var stabilizer = new TextDetectionStabilizer();
            var tracker = new com.subhub.app.detection.ObjectTracker(
                    com.subhub.app.detection.DetectorConfig.builder().build());
            var scope = new TextDetectionStabilizer.ScanScope(1, 2, 3, 4);
            int id = -1;
            for (int scan = 0; scan < 6; scan++) {
                node.setVisibleToUser(scan != 2 && scan != 5);
                var observations = detector.detect(node, balanced(), 1080, 2400);
                assertEquals(scan == 2 || scan == 5 ? 0 : 1, observations.size());
                var scene = stabilizer.updateWithMetrics(observations, true, scope);
                if (scan == 0) {
                    assertTrue(scene.getStableDetections().isEmpty());
                    continue;
                }
                assertEquals(1, scene.getStableDetections().size());
                assertEquals(scan == 2 || scan == 5 ? 1 : 0, scene.getBridgedConfirmed());
                var tracks = tracker.update(scene.getStableDetections(), 1_000_000_000L + scan * 100_000_000L);
                assertEquals(1, tracks.size());
                if (scan == 1) id = tracks.get(0).getId();
                assertEquals(id, tracks.get(0).getId());
            }
        } finally { node.recycle(); }
    }

    @Test public void explicitLeafDescriptionRemainsSupportedWithoutOcr() {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        try {
            node.setVisibleToUser(true);
            node.setContentDescription("life is just rapeslop");
            node.setBoundsInScreen(new Rect(70, 900, 1010, 980));

            List<Detection> detections = new AccessibilityTextSmutDetector().detect(
                    node, balanced(), 1080, 2400);

            assertEquals(1, detections.size());
            assertTrue(detections.get(0).getBox().getHeight() <= 84);
        } finally {
            node.recycle();
        }
    }

    @Test public void ultraRejectsPostSizedAccessibilityEstimateInFavorOfOcr() {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        try {
            node.setVisibleToUser(true);
            node.setContentDescription("send nudes from this post container");
            node.setBoundsInScreen(new Rect(40, 220, 1040, 1_500));

            List<Detection> detections = new AccessibilityTextSmutDetector().detect(
                    node, balanced(), 1080, 2400, true, true);

            assertTrue(detections.isEmpty());
        } finally {
            node.recycle();
        }
    }

    @Test public void longDescriptionOnTinyActionControlIsIgnored() {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        try {
            node.setVisibleToUser(true);
            node.setContentDescription(
                    "send nudes and touch yourself like a needy pet from this repeated post action");
            node.setBoundsInScreen(new Rect(900, 1_200, 960, 1_260));

            List<Detection> detections = new AccessibilityTextSmutDetector().detect(
                    node, balanced(), 1080, 2400, true, false);

            assertTrue(detections.isEmpty());
        } finally {
            node.recycle();
        }
    }

    @Test public void cancelledTraversalDoesNotPublishPartialText() {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        try {
            node.setVisibleToUser(true);
            node.setText("send nudes");
            node.setBoundsInScreen(new Rect(70, 700, 1010, 810));

            List<Detection> detections = new AccessibilityTextSmutDetector().detect(
                    node, balanced(), 1080, 2400, true, false, () -> true);

            assertTrue(detections.isEmpty());
        } finally {
            node.recycle();
        }
    }

    @Test public void matchedNodesCarryDisposableTargetedConfirmationProbes() {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        try {
            node.setVisibleToUser(true);
            node.setText("send nudes");
            node.setBoundsInScreen(new Rect(70, 700, 1010, 810));
            AccessibilityTextSmutDetector.ScanResult scan =
                    new AccessibilityTextSmutDetector().detectWithMetrics(
                            node, balanced(), 1080, 2400, false, false, () -> false);
            assertEquals(1, scan.getConfirmationProbeCount());
            scan.close();
            assertEquals(0, scan.getConfirmationProbeCount());
        } finally {
            node.recycle();
        }
    }

    @Test public void recycledUniqueNodeDoesNotInheritDifferentTextIdentity() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        AccessibilityNodeInfo first = AccessibilityNodeInfo.obtain();
        AccessibilityNodeInfo second = AccessibilityNodeInfo.obtain();
        try {
            first.setVisibleToUser(true);
            first.setUniqueId("recycled-feed-cell");
            first.setText("send nudes");
            first.setBoundsInScreen(new Rect(70, 700, 1010, 810));
            second.setVisibleToUser(true);
            second.setUniqueId("recycled-feed-cell");
            second.setText("touch yourself");
            second.setBoundsInScreen(new Rect(70, 700, 1010, 810));

            Detection firstDetection = new AccessibilityTextSmutDetector().detect(
                    first, balanced(), 1080, 2400).get(0);
            Detection secondDetection = new AccessibilityTextSmutDetector().detect(
                    second, balanced(), 1080, 2400).get(0);

            assertNotEquals(firstDetection.getAnchorKey(), secondDetection.getAnchorKey());
        } finally {
            first.recycle();
            second.recycle();
        }
    }

    @Test public void menuLabelDoesNotMaskTheControlOrExemptLongerCaptions() {
        SmutTextClassifier classifier = new SmutTextClassifier(
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().getTargetContext());
        AccessibilityTextSmutDetector detector = new AccessibilityTextSmutDetector(classifier);
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        try {
            node.setVisibleToUser(true);
            node.setClickable(true);
            node.setText("Hauptmenü");
            node.setBoundsInScreen(new Rect(0, 304, 180, 496));
            assertTrue(detector.detect(node, balanced(), 1344, 2992, true, true).isEmpty());
            node.setText("Hauptmenü: send nudes");
            assertEquals(1, detector.detect(node, balanced(), 1344, 2992, true, true).size());
            node.setText("Hauptmenü");
            node.setContentDescription("send nudes");
            assertEquals(1, detector.detect(node, balanced(), 1344, 2992, true, true).size());
        } finally {
            node.recycle();
        }
    }

    private static TextSmutConfig balanced() {
        return new TextSmutConfig(true, TextSmutConfig.SENSITIVITY_BALANCED,
                TextSmutConfig.DEFAULT_CATEGORIES);
    }
}
