package com.subhub.app.appmode;

import com.subhub.app.remote.RemoteSessionClock;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class SessionPausesTest {
    @Test public void unreadablePauseStoreBlocksUntilRecoveryAndExpiry() {
        SessionPauses.Recovery recovery = new SessionPauses.Recovery();
        assertFalse(recovery.blocksPayment(false, false));
        assertTrue(recovery.blocksPayment(true, false));

        assertThrows(IllegalStateException.class, () -> recovery.load(() -> {
            throw new IllegalStateException("Synthetic unavailable database");
        }));
        assertTrue(recovery.blocksPayment(true, false));
        assertTrue(recovery.blocksPayment(false, false));

        long[] activeUntil = {0L};
        recovery.load(() -> activeUntil[0] = 60_000L);
        assertTrue(recovery.blocksPayment(true, 59_999L < activeUntil[0]));
        assertFalse(recovery.blocksPayment(true, 60_000L < activeUntil[0]));
    }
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
