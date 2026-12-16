package com.subhub.app.fullaccess;

import org.junit.Test;
import static org.junit.Assert.*;

public final class LaunchBlockLedgerTest {
    @Test public void revokingAndRenewingNeverRestoresAnOldBlock() {
        var ledger = new LaunchBlockLedger();
        var owner = new Object();
        var first = new LaunchBlockLedger.Grant("peer", "pair", 1);
        var renewed = new LaunchBlockLedger.Grant("peer", "pair", 2);
        ledger.attach(owner);
        assertTrue(ledger.set(owner, first, "com.example.game", true));
        assertEquals(first, ledger.rule(owner, "com.example.game"));
        ledger.clear();
        assertNull(ledger.rule(owner, "com.example.game"));
        assertTrue(ledger.set(owner, renewed, "com.example.other", true));
        assertNull(ledger.rule(owner, "com.example.game"));
        assertEquals(renewed, ledger.rule(owner, "com.example.other"));
    }

    @Test public void revokedPairCannotAffectOtherGeneration() {
        var ledger = new LaunchBlockLedger();
        var owner = new Object();
        var grant = new LaunchBlockLedger.Grant("peer", "new", 1);
        ledger.attach(owner);
        assertTrue(ledger.set(owner, grant, "com.example.game", true));
        ledger.retirePair("peer", "old");
        assertEquals(grant, ledger.rule(owner, "com.example.game"));
        ledger.retirePair("peer", "new");
        assertNull(ledger.rule(owner, "com.example.game"));
    }

    @Test public void staleRuntimeCannotBlockOrClearSuccessor() {
        var ledger = new LaunchBlockLedger();
        var old = new Object();
        var next = new Object();
        var grant = new LaunchBlockLedger.Grant("peer", "pair", 1);
        ledger.attach(old);
        assertTrue(ledger.set(old, grant, "com.example.game", true));
        ledger.attach(next);
        assertNull(ledger.rule(next, "com.example.game"));
        assertFalse(ledger.set(old, grant, "com.example.game", true));
        assertTrue(ledger.set(next, grant, "com.example.other", true));
        ledger.detach(old);
        assertEquals(grant, ledger.rule(next, "com.example.other"));
        assertTrue(ledger.set(next, grant, "com.example.other", false));
        assertNull(ledger.rule(next, "com.example.other"));
    }
}
