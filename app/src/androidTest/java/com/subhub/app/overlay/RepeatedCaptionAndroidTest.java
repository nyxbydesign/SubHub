package com.subhub.app.overlay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import android.graphics.Rect;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.detection.Detection;
import com.subhub.app.detection.text.AccessibilityTextSmutDetector;
import com.subhub.app.detection.text.DetectionFusion;
import com.subhub.app.detection.text.TextDetectionStabilizer;
import com.subhub.app.detection.text.TextSmutConfig;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class RepeatedCaptionAndroidTest {
    @Test public void repeatedRowsConfirmIndependentlyAndKeepTheirOwnRenderIds() {
        View host = new View(InstrumentationRegistry.getInstrumentation().getTargetContext());
        Detection upper = caption(host, 7, 400);
        Detection lower = caption(host, 8, 900);
        assertNotEquals(upper.getAnchorKey(), lower.getAnchorKey());
        TextDetectionStabilizer lines = new TextDetectionStabilizer();
        List<Detection> scan = DetectionFusion.merge(Collections.emptyList(),
                Arrays.asList(upper, lower, upper));
        assertEquals(2, lines.updateWithMetrics(scan, false).getPendingCandidates());
        TextDetectionStabilizer.UpdateResult refreshed = lines.confirmSubset(
                Collections.singletonList(caption(host, 8, 900)));
        assertEquals(1, refreshed.getPendingCandidates());
        assertEquals(lower.getAnchorKey(), refreshed.getStableDetections().get(0).getAnchorKey());

        int first = RenderTrackSnapshot.fromTextDetection(upper).id();
        int second = RenderTrackSnapshot.fromTextDetection(lower).id();
        assertNotEquals(first, second);
        for (int scroll : new int[]{200, 0}) {
            List<Detection> stable = lines.update(Arrays.asList(
                    caption(host, 8, 900 - scroll), caption(host, 7, 400 - scroll)), false);
            assertEquals(2, stable.size());
            assertEquals(second, worldId(stable.get(0), scroll));
            assertEquals(first, worldId(stable.get(1), scroll));
        }
        assertEquals(0, lines.update(Collections.singletonList(caption(host, 9, 400)), false).size());
    }

    private static int worldId(Detection line, int scroll) {
        return RenderTrackSnapshot.fromWorldTextDetection(
                line, 0, scroll, 1080, 2400, 1080, 2400).id();
    }

    private static Detection caption(View host, int child, int top) {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain(host, child);
        try {
            node.setClassName("android.widget.TextView");
            node.setViewIdResourceName("example:id/caption");
            node.setVisibleToUser(true);
            node.setText("send nudes");
            node.setBoundsInScreen(new Rect(70, top, 1010, top + 80));
            TextSmutConfig config = new TextSmutConfig(true,
                    TextSmutConfig.SENSITIVITY_BALANCED, TextSmutConfig.DEFAULT_CATEGORIES);
            return new AccessibilityTextSmutDetector().detect(node, config, 1080, 2400).get(0);
        } finally {
            node.recycle();
        }
    }
}
