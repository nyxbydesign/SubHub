package com.subhub.app.security;

import static org.junit.Assert.assertEquals;
import org.junit.Test;

public final class ProtectionStopPolicyTest {
    @Test public void permanentServiceRequiresDom() {
        assertEquals(ProtectionStopPolicy.Decision.REQUIRE_CONTROLLER, ProtectionStopPolicy.evaluate(false, false));
        assertEquals(ProtectionStopPolicy.Decision.ALLOW, ProtectionStopPolicy.evaluate(true, false));
    }

    @Test public void paidPauseRemainsAuthorizedToStop() {
        assertEquals(ProtectionStopPolicy.Decision.ALLOW, ProtectionStopPolicy.evaluate(false, true));
    }
}
