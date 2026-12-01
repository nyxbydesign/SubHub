package com.subhub.app.fullaccess;

import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class FullAccessSetupTest {
    @Test public void existingGrantCanBeRevokedDuringInterruptedSetup() {
        assertTrue(FullAccessSetup.canChangeGrant(true, true, true, false));
        assertTrue(FullAccessSetup.canChangeGrant(true, false, true, false));
    }

    @Test public void interruptedSetupCannotEnableAnOldGrantOrDuplicateAWrite() {
        assertFalse(FullAccessSetup.canChangeGrant(false, true, true, false));
        assertFalse(FullAccessSetup.canChangeGrant(true, true, true, true));
        assertFalse(FullAccessSetup.canChangeGrant(false, false, false, false));
        assertTrue(FullAccessSetup.canChangeGrant(false, true, false, false));
    }
}
