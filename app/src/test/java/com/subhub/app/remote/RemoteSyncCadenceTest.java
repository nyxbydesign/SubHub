package com.subhub.app.remote;

import static org.junit.Assert.*;
import org.junit.Test;

public final class RemoteSyncCadenceTest {
    @Test public void idleBackgroundChecksAreFifteenMinutesButForegroundKeepsPresenceFresh() {
        assertEquals(900_000, RemoteSyncCadence.delay(true, false, true, 0));
        assertEquals(30_000, RemoteSyncCadence.delay(false, false, true, 0));
    }
    @Test public void healthyForegroundDuplexPeersDoNotRedialAtTheSameDeadline() {
        assertEquals(30_000, RemoteSyncCadence.foregroundIdleDelay(RemoteProtocol.Role.DOM));
        assertEquals(35_000, RemoteSyncCadence.foregroundIdleDelay(RemoteProtocol.Role.SUB));
        assertTrue(RemoteSyncCadence.foregroundIdleDelay(RemoteProtocol.Role.SUB) < PeerPresence.RECENT_CONTACT_MILLIS);
    }
    @Test public void unreachableBackgroundPeerBacksOffToFifteenMinutes() {
        long[] expected = {30_000,60_000,120_000,240_000,480_000,900_000,900_000};
        for (int i=0;i<expected.length;i++) assertEquals(expected[i],RemoteSyncCadence.delay(true,false,false,i+1));
    }
    @Test public void boundedWindowsAndForegroundRetainFastRetries() {
        long[] expected = {2_000,4_000,8_000,16_000,32_000,60_000,60_000};
        for (int i=0;i<expected.length;i++) assertEquals(expected[i],RemoteSyncCadence.delay(false,false,false,i+1));
    }
    @Test public void PendingPairingNeverInheritsBackgroundIdleOrSlowRetryCadence() {
        for (boolean background:new boolean[]{false,true}) {
            assertEquals(2_000,RemoteSyncCadence.delay(background,true,true,6));
            assertEquals(2_000,RemoteSyncCadence.delay(background,true,false,1));
            assertEquals(60_000,RemoteSyncCadence.delay(background,true,false,6));
        }
    }
    @Test public void failureExponentIsBoundedAndSuccessIgnoresFailureCount() {
        assertEquals(30_000,RemoteSyncCadence.delay(true,false,false,0));
        assertEquals(900_000,RemoteSyncCadence.delay(true,false,false,Integer.MAX_VALUE));
        assertEquals(900_000,RemoteSyncCadence.delay(true,false,true,6));
    }

    @Test public void foregroundMediaRetriesQuicklyWithoutChangingOtherTransferCadence() {
        long[] visible = {2_000, 4_000, 8_000, 15_000, 15_000, 15_000, 15_000};
        long[] ordinary = {5_000, 10_000, 20_000, 40_000, 80_000, 160_000, 300_000};
        for (int i = 0; i < visible.length; i++) {
            assertEquals(visible[i], RemoteSyncCadence.transferFailureDelay(true, i + 1));
            assertEquals(ordinary[i], RemoteSyncCadence.transferFailureDelay(false, i + 1));
        }
        assertEquals(2_000, RemoteSyncCadence.transferFailureDelay(true, 0));
        assertEquals(15_000, RemoteSyncCadence.transferFailureDelay(true, Integer.MAX_VALUE));
    }

    @Test public void reopeningMediaUsesTheOriginalFailureTimeAndKeepsFixedDelays() {
        long failedAt = 50_000;
        var sleepingMedia = RemoteSyncCadence.TransferRetry.failure(failedAt, true, false, 8);
        assertEquals(350_000, sleepingMedia.due(false));
        assertEquals(65_000, sleepingMedia.due(true));
        var visibleMedia = RemoteSyncCadence.TransferRetry.failure(failedAt, true, true, 1);
        assertEquals(52_000, visibleMedia.due(false));
        assertEquals(52_000, visibleMedia.due(true));
        var history = RemoteSyncCadence.TransferRetry.failure(failedAt, false, true, 8);
        assertEquals(350_000, history.due(false));
        assertEquals(350_000, history.due(true));
        for (long fixed : new long[]{52_000, 85_000}) {
            assertEquals(fixed, RemoteSyncCadence.TransferRetry.fixed(fixed).due(false));
            assertEquals(fixed, RemoteSyncCadence.TransferRetry.fixed(fixed).due(true));
        }
    }

    @Test public void durableCatchUpUsesFourFastTurnsThenYieldsToOtherWork() {
        for (int turn = 0; turn < RemoteSyncCadence.FAST_CONTINUATIONS; turn++) {
            assertEquals(2_000, RemoteSyncCadence.continuationDelay(true, RemoteProtocol.Role.DOM, turn));
            assertEquals(5_500, RemoteSyncCadence.continuationDelay(false, RemoteProtocol.Role.SUB, turn));
        }
        assertEquals(30_000, RemoteSyncCadence.continuationDelay(true, RemoteProtocol.Role.DOM, 4));
        assertEquals(18_500, RemoteSyncCadence.continuationDelay(false, RemoteProtocol.Role.SUB, 4));
    }

    @Test public void crossedDialRetryKeepsTheFirstSlotAtTheNormalFloorAndSeparatesPolling() {
        long dom = RemoteSyncCadence.crossedDialDelay(RemoteProtocol.Role.DOM, 1);
        long sub = RemoteSyncCadence.crossedDialDelay(RemoteProtocol.Role.SUB, 1);
        assertEquals(RemoteSyncCadence.delay(false, false, false, 1), dom);
        assertTrue("Separate the later slot even after one poll and maximum jitter", sub > dom + 2000 + 999);
        assertEquals(5500, sub);
        assertEquals(8000, RemoteSyncCadence.crossedDialDelay(RemoteProtocol.Role.DOM, 3));
        assertEquals(11500, RemoteSyncCadence.crossedDialDelay(RemoteProtocol.Role.SUB, 3));
        assertEquals(60000, RemoteSyncCadence.crossedDialDelay(RemoteProtocol.Role.SUB, 6));
    }
}
