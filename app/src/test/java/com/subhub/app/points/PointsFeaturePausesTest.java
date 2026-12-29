package com.subhub.app.points;

import com.subhub.app.remote.RemoteSessionClock;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class PointsFeaturePausesTest {
    @Test public void sameBootUsesRemainingElapsedTimeThroughWallClockCorrections() {
        assertEquals(80_000L, PointsFeaturePauses.restoreDeadline(
                new RemoteSessionClock.Sample(500L, 70_000L, 12),
                100_000L, 160_000L, 80_000L, 12));
        assertEquals(0L, PointsFeaturePauses.restoreDeadline(
                new RemoteSessionClock.Sample(120_000L, 80_000L, 12),
                100_000L, 160_000L, 80_000L, 12));
    }

    @Test public void rebootRestoresOnlyRemainingWallTime() {
        assertEquals(40_000L, PointsFeaturePauses.restoreDeadline(
                new RemoteSessionClock.Sample(125_000L, 5_000L, 13),
                100_000L, 160_000L, 80_000L, 12));
        assertEquals(0L, PointsFeaturePauses.restoreDeadline(
                new RemoteSessionClock.Sample(160_000L, 5_000L, 13),
                100_000L, 160_000L, 80_000L, 12));
        assertEquals(0L, PointsFeaturePauses.restoreDeadline(
                new RemoteSessionClock.Sample(99_999L, 5_000L, 13),
                100_000L, 160_000L, 80_000L, 12));
    }
}
