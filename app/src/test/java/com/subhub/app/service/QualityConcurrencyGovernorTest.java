package com.subhub.app.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class QualityConcurrencyGovernorTest {
    @Test public void activityOutsideTheMeasuredRuntimeCannotTriggerAPause() {
        var detail = new com.subhub.app.detection.DetectionEngine.SerialActivity();
        var governor = new QualityConcurrencyGovernor();
        for (long time : new long[]{100, 200, 300}) governor.recordFast(122, false, time);
        governor.recordFast(375, true, 1200);
        // Detail occupied FAST preparation, then released before the model began.
        detail.begin();
        detail.end();
        long start = detail.sample();
        boolean overlapped = detail.overlapped(start);
        detail.begin(); // Next job starts during postprocessing.
        assertFalse(overlapped);
        assertEquals(QualityConcurrencyGovernor.Decision.NONE, governor.recordFast(255, overlapped, 1500));
        assertTrue(governor.allows(1501));
        detail.end();
    }

    @Test public void fullyNestedWorkContributesToTheContentionWindow() {
        var detail = new com.subhub.app.detection.DetectionEngine.SerialActivity();
        var governor = new QualityConcurrencyGovernor();
        for (long time : new long[]{100, 200, 300}) governor.recordFast(95, false, time);
        governor.recordFast(220, true, 1200);
        long start = detail.sample();
        detail.begin();
        detail.end();
        assertFalse(detail.active());
        assertTrue(detail.overlapped(start));
        assertEquals(QualityConcurrencyGovernor.Decision.PAUSE_CONCURRENT_QUALITY,
                governor.recordFast(232, detail.overlapped(start), 1500));
        assertFalse(governor.allows(11499));
        assertTrue(governor.allows(11500));
    }

    @Test public void eachBoundaryAndRepeatedJobsCountOnlyForTheirOwnInterval() {
        var detail = new com.subhub.app.detection.DetectionEngine.SerialActivity();
        long idle = detail.sample();
        assertFalse(detail.overlapped(idle));
        detail.begin();
        assertTrue(detail.overlapped(idle));
        long active = detail.sample();
        assertTrue(detail.overlapped(active));
        detail.end();
        assertTrue(detail.overlapped(active));
        long between = detail.sample();
        for (int i = 0; i < 3; i++) {
            detail.begin();
            detail.end();
        }
        assertTrue(detail.overlapped(between));
        assertFalse(detail.overlapped(detail.sample()));
    }

    @Test public void ordinaryOverlapNeverPausesQuality() {
        QualityConcurrencyGovernor governor = new QualityConcurrencyGovernor(1_000L);
        governor.recordFast(40L, false, 100L);
        governor.recordFast(42L, false, 200L);
        governor.recordFast(38L, false, 300L);

        for (int index = 0; index < 10; index++) {
            assertEquals(QualityConcurrencyGovernor.Decision.NONE,
                    governor.recordFast(58L, true, 400L + index));
        }
        assertTrue(governor.allows(500L));
    }

    @Test public void twoMaterialRegressionsInWindowPauseThenRecover() {
        QualityConcurrencyGovernor governor = new QualityConcurrencyGovernor(1_000L);
        governor.recordFast(40L, false, 100L);
        governor.recordFast(40L, false, 200L);
        governor.recordFast(40L, false, 300L);

        assertEquals(QualityConcurrencyGovernor.Decision.NONE,
                governor.recordFast(90L, true, 400L));
        assertEquals(QualityConcurrencyGovernor.Decision.PAUSE_CONCURRENT_QUALITY,
                governor.recordFast(100L, true, 600L));
        assertFalse(governor.allows(1_599L));
        assertTrue(governor.allows(1_600L));
    }

    @Test public void slowSamplesOutsideWindowDoNotTripCircuit() {
        QualityConcurrencyGovernor governor = new QualityConcurrencyGovernor(1_000L);
        governor.recordFast(45L, false, 100L);
        governor.recordFast(45L, false, 200L);
        governor.recordFast(45L, false, 300L);
        governor.recordFast(120L, true, 400L);
        governor.recordFast(55L, true, 500L);
        governor.recordFast(120L, true,
                400L + QualityConcurrencyGovernor.SLOW_SAMPLE_WINDOW_MS + 1L);
        assertTrue(governor.allows(16_000L));
    }

    @Test public void normalFrameBetweenTailRegressionsDoesNotHideTheTail() {
        QualityConcurrencyGovernor governor = new QualityConcurrencyGovernor(1_000L);
        governor.recordFast(40L, false, 100L);
        governor.recordFast(40L, false, 200L);
        governor.recordFast(40L, false, 300L);

        assertEquals(QualityConcurrencyGovernor.Decision.NONE,
                governor.recordFast(100L, true, 400L));
        assertEquals(QualityConcurrencyGovernor.Decision.NONE,
                governor.recordFast(45L, true, 500L));
        assertEquals(QualityConcurrencyGovernor.Decision.PAUSE_CONCURRENT_QUALITY,
                governor.recordFast(95L, true, 600L));
    }

    @Test public void rollingIdleBaselineAdaptsToARealWorkloadStep() {
        QualityConcurrencyGovernor governor = new QualityConcurrencyGovernor(1_000L);
        governor.recordFast(40L, false, 100L);
        governor.recordFast(42L, false, 200L);
        governor.recordFast(38L, false, 300L);
        for (int index = 0; index < 9; index++) {
            governor.recordFast(100L + index, false, 400L + index);
        }

        assertTrue(governor.idleRuntimeEmaMs() >= 100f);
        assertEquals(QualityConcurrencyGovernor.Decision.NONE,
                governor.recordFast(110L, true, 600L));
        assertEquals(QualityConcurrencyGovernor.Decision.NONE,
                governor.recordFast(115L, true, 700L));
    }

    @Test public void changingDocumentsCannotCancelOrExtendAnActivePause() {
        var governor = new QualityConcurrencyGovernor();
        for (long time : new long[]{370000, 371000, 372000}) {
            governor.recordFast(177, false, time);
        }
        governor.recordFast(400, true, 373000);
        assertEquals(QualityConcurrencyGovernor.Decision.PAUSE_CONCURRENT_QUALITY,
                governor.recordFast(406, true, 374998));

        governor.resetForDocument();
        assertEquals(0f, governor.idleRuntimeEmaMs(), .01f);
        assertFalse(governor.allows(380355));
        governor.resetForDocument();
        assertFalse(governor.allows(384997));
        assertTrue(governor.allows(384998));
    }

    @Test public void resetDropsOldTopologyBaselineAndPause() {
        QualityConcurrencyGovernor governor = new QualityConcurrencyGovernor(1_000L);
        governor.recordFast(40L, false, 100L);
        governor.recordFast(40L, false, 200L);
        governor.recordFast(40L, false, 300L);
        governor.recordFast(100L, true, 400L);
        governor.recordFast(100L, true, 500L);
        assertFalse(governor.allows(1_000L));

        governor.reset();
        assertTrue(governor.allows(1_000L));
        assertEquals(0f, governor.idleRuntimeEmaMs(), .01f);
    }
}
