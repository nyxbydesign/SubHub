package com.subhub.app.commitment;

import static org.junit.Assert.assertThrows;
import org.junit.Test;

public final class PactDurationTest {
    @Test public void decodesSupportedLegacyBounds() {
        PactDuration.validate(PactDuration.MIN, PactDuration.MAX);
        PactDuration.validate(PactDuration.MAX, PactDuration.MAX);
    }

    @Test public void refusesInvalidLegacyBounds() {
        assertThrows(IllegalArgumentException.class, () -> PactDuration.validate(PactDuration.MIN - 1, PactDuration.MAX));
        assertThrows(IllegalArgumentException.class, () -> PactDuration.validate(PactDuration.MAX, PactDuration.MIN));
        assertThrows(IllegalArgumentException.class, () -> PactDuration.validate(PactDuration.MIN, PactDuration.MAX + 1));
    }
}
