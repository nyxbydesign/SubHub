package com.subhub.app.detection.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public final class TextDetectionStabilizerTest {
    @Test public void oneScanFalsePositiveNeverPublishes() {
        TextDetectionStabilizer stabilizer = new TextDetectionStabilizer();
        assertTrue(stabilizer.update(Collections.singletonList(text("line", 10))).isEmpty());
        assertTrue(stabilizer.update(Collections.emptyList()).isEmpty());
    }

    @Test public void repeatedAnchorPublishesAndBridgesOneMiss() {
        TextDetectionStabilizer stabilizer = new TextDetectionStabilizer();
        stabilizer.update(Collections.singletonList(text("line", 10)));
        assertEquals(1, stabilizer.update(
                Collections.singletonList(text("line", 60))).size());
        assertEquals(1, stabilizer.update(Collections.emptyList()).size());
        assertTrue(stabilizer.update(Collections.emptyList()).isEmpty());
    }

    @Test public void postScrollReconciliationDoesNotRetainMissingConfirmedLine() {
        TextDetectionStabilizer stabilizer = new TextDetectionStabilizer();
        stabilizer.update(Collections.singletonList(text("line", 10)), false);
        assertEquals(1, stabilizer.update(
                Collections.singletonList(text("line", 60)), false).size());

        assertTrue(stabilizer.update(Collections.emptyList(), false).isEmpty());
    }

    @Test public void completeScanKeepsKnownAnchorAndStagesOnlyNewAnchor() {
        TextDetectionStabilizer stabilizer = new TextDetectionStabilizer();
        stabilizer.update(Collections.singletonList(text("known", 10)), false);
        stabilizer.update(Collections.singletonList(text("known", 20)), false);

        TextDetectionStabilizer.UpdateResult result = stabilizer.updateWithMetrics(
                Arrays.asList(text("known", 70), text("new", 300)), false);

        assertEquals(1, result.getStableDetections().size());
        assertEquals("known", result.getStableDetections().get(0).getAnchorKey());
        assertEquals(1, result.getPendingCandidates());
        assertEquals(1, result.getConfirmedPresent());
    }

    @Test public void targetedRefreshPromotesPendingWithoutDroppingKnownScene() {
        TextDetectionStabilizer stabilizer = new TextDetectionStabilizer();
        stabilizer.update(Collections.singletonList(text("known", 10)), false);
        stabilizer.update(Collections.singletonList(text("known", 20)), false);
        stabilizer.updateWithMetrics(
                Arrays.asList(text("known", 70), text("new", 300)), false);

        TextDetectionStabilizer.UpdateResult result = stabilizer.confirmSubset(
                Collections.singletonList(text("new", 305)));

        assertEquals(2, result.getStableDetections().size());
        assertEquals(0, result.getPendingCandidates());
        assertEquals(1, result.getNewlyConfirmedCandidates());
    }

    @Test public void targetedRefreshDoesNotRepositionAlreadyConfirmedAnchor() {
        TextDetectionStabilizer stabilizer = new TextDetectionStabilizer();
        stabilizer.update(Collections.singletonList(text("known", 10)), false);
        stabilizer.update(Collections.singletonList(text("known", 20)), false);
        stabilizer.updateWithMetrics(
                Arrays.asList(text("known", 70), text("new", 300)), false);

        TextDetectionStabilizer.UpdateResult result = stabilizer.confirmSubset(
                Arrays.asList(text("known", 900), text("new", 305)));

        Detection known = result.getStableDetections().stream()
                .filter(value -> "known".equals(value.getAnchorKey()))
                .findFirst().orElseThrow(AssertionError::new);
        assertEquals(70, known.getBox().getY());
    }

    @Test public void stationaryReturnUsesFreshGeometryWithoutSpendingASecondMiss() {
        var stabilizer = new TextDetectionStabilizer();
        var line = text("line", 10);
        assertTrue(stabilizer.update(Collections.singletonList(line)).isEmpty());
        stabilizer.confirmSubset(Collections.singletonList(line));
        assertEquals(1, stabilizer.updateWithMetrics(Collections.emptyList(), true).getBridgedConfirmed());
        var fresh = text("line", 10);
        var returned = stabilizer.updateWithMetrics(Collections.singletonList(fresh), true);
        assertEquals(1, returned.getConfirmedPresent());
        assertEquals(0, returned.getPendingCandidates());
        assertEquals(0, returned.getBridgedConfirmed());
        org.junit.Assert.assertSame(fresh, returned.getStableDetections().get(0));
        assertTrue(stabilizer.update(Collections.emptyList()).isEmpty());
    }

    @Test public void disabledBridgeMovementAndLostIdentityAllRequireNewEvidence() {
        for (int scenario = 0; scenario < 6; scenario++) {
            var stabilizer = new TextDetectionStabilizer();
            var line = text(scenario == 4 ? null : "line", 10);
            stabilizer.update(Collections.singletonList(line));
            stabilizer.update(Collections.singletonList(line));
            stabilizer.update(Collections.emptyList(), scenario != 0);
            if (scenario == 5) stabilizer.clear();
            var next = scenario == 2 ? text("line", 500) : scenario == 3 ? text("other", 10) : line;
            assertTrue(stabilizer.update(Collections.singletonList(next), scenario != 1).isEmpty());
        }
    }

    @Test public void aNewLineCannotCancelTheConfirmationOfABridgedMiss() {
        var stabilizer = new TextDetectionStabilizer();
        var old = text("old", 10);
        var next = text("new", 180);
        stabilizer.update(Collections.singletonList(old));
        stabilizer.update(Collections.singletonList(old));
        var mixed = stabilizer.updateWithMetrics(Collections.singletonList(next), true);
        assertEquals(1, mixed.getStableDetections().size());
        assertEquals(1, mixed.getPendingCandidates());
        assertTrue(mixed.needsConfirmation());
        assertEquals(1, mixed.getBridgedConfirmed());
        var checked = stabilizer.confirmSubset(Collections.singletonList(next));
        assertEquals(2, checked.getStableDetections().size());
        assertEquals(1, checked.getConfirmedPresent());
        assertEquals(1, checked.getBridgedConfirmed());
        assertEquals(1, checked.getNewlyConfirmedCandidates());
    }

    @Test public void revisionChangesBreakBridgesButNotConsecutiveSurvivingLines() {
        var scope = new TextDetectionStabilizer.ScanScope(1, 2, 3, 4);
        var line = Collections.singletonList(text("line", 10));
        for (var changed : Arrays.asList(
                new TextDetectionStabilizer.ScanScope(2, 2, 3, 4),
                new TextDetectionStabilizer.ScanScope(1, 3, 3, 4),
                new TextDetectionStabilizer.ScanScope(1, 2, 4, 4),
                new TextDetectionStabilizer.ScanScope(1, 2, 3, 5))) {
            var s = new TextDetectionStabilizer();
            s.updateWithMetrics(line, true, scope);
            s.updateWithMetrics(line, true, scope);
            assertEquals(1, s.updateWithMetrics(Collections.emptyList(), true, scope).getBridgedConfirmed());
            assertEquals(1, s.updateWithMetrics(line, true, changed).getPendingCandidates());
            assertEquals(1, s.updateWithMetrics(line, false, scope).getConfirmedPresent());
            assertEquals(0, s.updateWithMetrics(Collections.emptyList(), true, changed).getBridgedConfirmed());
        }
    }

    @Test public void ocrNeedsFollowUpWhenPendingAndMissingCountsBalance() {
        var s = new TextDetectionStabilizer();
        var a = text(null, 10).withObservation(Detection.ObservationSource.OCR,
                Detection.GeometryQuality.EXACT, null);
        var b = text(null, 150).withObservation(Detection.ObservationSource.OCR,
                Detection.GeometryQuality.EXACT, null);
        s.update(Collections.singletonList(a));
        assertTrue(!s.updateWithMetrics(Collections.singletonList(a), true).needsConfirmation());
        var changed = s.updateWithMetrics(Collections.singletonList(b), true);
        assertEquals(1, changed.getStableDetections().size());
        assertTrue(changed.needsConfirmation());
        var restored = s.updateWithMetrics(Arrays.asList(a, b), true);
        assertEquals(1, restored.getPendingCandidates());
        assertEquals(1, restored.getConfirmedPresent());
        assertTrue(restored.needsConfirmation());
    }

    @Test public void disjointOcrLinesInOneBucketCannotConfirmEachOther() {
        var s = new TextDetectionStabilizer();
        var upper = ocr(86);
        var lower = ocr(110);
        assertTrue(s.update(Collections.singletonList(upper)).isEmpty());
        assertTrue(s.update(Collections.singletonList(lower)).isEmpty());
        assertEquals(1, s.update(Arrays.asList(upper, lower)).size());
        var both = s.update(Arrays.asList(lower, upper));
        assertEquals(2, both.size());
        assertTrue(both.contains(upper));
        assertTrue(both.contains(lower));
    }

    @Test public void pixelJitterAcrossBucketBoundaryKeepsFreshOcrGeometry() {
        var s = new TextDetectionStabilizer();
        var first = ocr(117);
        var next = ocr(118);
        assertTrue(s.update(Arrays.asList(first, first)).isEmpty());
        assertEquals(Collections.singletonList(next), s.update(Collections.singletonList(next)));
        assertEquals(Collections.singletonList(first), s.update(Collections.singletonList(first)));
    }

    @Test public void oneOcrObservationCannotConfirmTwoAmbiguousSuccessors() {
        var s = new TextDetectionStabilizer();
        s.update(Collections.singletonList(ocr(120)));
        assertTrue(s.update(Arrays.asList(ocr(115), ocr(125))).isEmpty());
    }

    private static Detection ocr(int top) {
        return new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
                new BBox(30, top, 180, 20), true, false);
    }

    private static Detection text(String anchor, int top) {
        return new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", 0.9f,
                new BBox(20, top, 300, 40), true, false,
                Detection.ObservationSource.ACCESSIBILITY,
                Detection.GeometryQuality.EXACT, anchor);
    }
}
