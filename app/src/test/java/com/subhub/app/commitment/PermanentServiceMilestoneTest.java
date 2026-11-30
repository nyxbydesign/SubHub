package com.subhub.app.commitment;

import static org.junit.Assert.assertEquals;

import com.subhub.app.remote.RemoteSessionClock.Sample;
import org.junit.Test;

public final class PermanentServiceMilestoneTest {
    @Test public void matchingBootUsesElapsedTimeAcrossWallCorrections() {
        Sample start = new Sample(10_000, 2_000, 7);
        assertEquals(5_000, PermanentServiceMilestone.elapsedMillis(start, new Sample(8_000, 7_000, 7)));
        assertEquals(0, PermanentServiceMilestone.elapsedMillis(start, new Sample(50_000, 1_000, 7)));
    }

    @Test public void restartOnAnotherOrUnknownBootUsesValidWallTime() {
        Sample start = new Sample(10_000, 2_000, 7);
        assertEquals(6_000, PermanentServiceMilestone.elapsedMillis(start, new Sample(16_000, 500, 8)));
        assertEquals(6_000, PermanentServiceMilestone.elapsedMillis(start, new Sample(16_000, 500, -1)));
        assertEquals(0, PermanentServiceMilestone.elapsedMillis(start, new Sample(8_000, 500, 8)));
        assertEquals(0, PermanentServiceMilestone.elapsedMillis(new Sample(0, 2_000, 7), start));
    }
}
