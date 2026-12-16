package com.subhub.app.remote;

import org.junit.Test;
import static org.junit.Assert.*;

public final class PairedNotificationSignalTest {
    @Test public void freshnessRejectsLegacyReplayFutureAndExpiry() {
        long now = 100_000;
        assertFalse(PairedNotificationSignal.fresh(0, now, now));
        assertFalse(PairedNotificationSignal.fresh(90_000, 89_999, now));
        assertFalse(PairedNotificationSignal.fresh(90_000, now + 1, now));
        assertFalse(PairedNotificationSignal.fresh(1, 40_000, now));
        assertTrue(PairedNotificationSignal.fresh(90_000, 90_000, now));
        assertTrue(PairedNotificationSignal.fresh(1, 40_001, now));
    }

    @Test public void syntheticWireRoundTripCarriesOnlyPairBinding() throws Exception {
        String generation = "test-generation";
        for (String phase : new String[]{PairedNotificationSignal.OFFER, PairedNotificationSignal.READY,
                PairedNotificationSignal.SIGNAL, PairedNotificationSignal.RECEIVED}) {
            var output = new java.io.ByteArrayOutputStream();
            RemoteProtocol.write(output, PairedNotificationSignal.frame(phase, generation));
            var frame = RemoteProtocol.read(new java.io.ByteArrayInputStream(output.toByteArray()));
            PairedNotificationSignal.require(frame, phase, generation);
            assertEquals(3, frame.length());
            assertEquals(generation, frame.getString("generation"));
        }
    }

    @Test public void strictNegotiationRejectsExtraFieldsAndOtherGenerations() throws Exception {
        String generation = "test-generation";
        var offer = PairedNotificationSignal.frame(PairedNotificationSignal.OFFER, generation);
        PairedNotificationSignal.require(offer, PairedNotificationSignal.OFFER, generation);
        assertThrows(Exception.class, () -> PairedNotificationSignal.require(offer,
                PairedNotificationSignal.OFFER, "other-generation"));
        assertThrows(Exception.class, () -> PairedNotificationSignal.require(offer,
                PairedNotificationSignal.SIGNAL, generation));
        offer.put("synthetic-content", "must never be accepted");
        assertThrows(Exception.class, () -> PairedNotificationSignal.require(offer,
                PairedNotificationSignal.OFFER, generation));
    }
}
