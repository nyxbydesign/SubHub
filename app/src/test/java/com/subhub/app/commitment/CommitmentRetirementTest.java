package com.subhub.app.commitment;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class CommitmentRetirementTest {
    private static final long START = 1_700_000_000_000L;
    private static final long DURATION = 3_600_000L;
    private static final String SESSION = "e7201bc6-8a46-4204-aac1-d9b82c14a4fa";

    @Test public void exactFiniteTimingClosesAtUpdateOrOriginalDeadline() {
        assertEquals(START + 1_500, PactDuration.retirementTime(START, START + DURATION, DURATION,
                START + 1_500, SESSION));
        assertEquals(START + DURATION, PactDuration.retirementTime(START, START + DURATION, DURATION,
                START + 2 * DURATION, SESSION));
    }

    @Test public void backwardWallAndPreUuidPactStillCloseAtKnownOrigin() {
        assertEquals(START, PactDuration.retirementTime(START, START + DURATION, DURATION,
                START - 5_000, ""));
    }

    @Test public void permanentOrUnprovenFiniteRecordsCannotBeClosed() {
        assertEquals(0, PactDuration.retirementTime(START, 0, -1, START + 1_500, ""));
        assertEquals(0, PactDuration.retirementTime(START, START + DURATION + 1, DURATION,
                START + 1_500, SESSION));
        assertEquals(0, PactDuration.retirementTime(START, START + DURATION, DURATION,
                START + 1_500, "unrelated"));
    }
}
