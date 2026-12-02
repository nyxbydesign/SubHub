package com.subhub.app.appmode;

import com.subhub.app.remote.RemoteSessionClock;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class SessionPausesTest {
    @Test public void replayAndRestartUseOnlyRemainingTime() {
        assertEquals(80_000L, SessionPauses.restoreDeadline(
                new RemoteSessionClock.Sample(500L, 70_000L, 12),
                100_000L, 160_000L, 80_000L, 12));
        assertEquals(0L, SessionPauses.restoreDeadline(
                new RemoteSessionClock.Sample(120_000L, 80_000L, 12),
                100_000L, 160_000L, 80_000L, 12));
        assertEquals(40_000L, SessionPauses.restoreDeadline(
                new RemoteSessionClock.Sample(125_000L, 5_000L, 13),
                100_000L, 160_000L, 80_000L, 12));
        assertEquals(0L, SessionPauses.restoreDeadline(
                new RemoteSessionClock.Sample(99_999L, 5_000L, 13),
                100_000L, 160_000L, 80_000L, 12));
    }
}
