package com.subhub.app.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.subhub.app.remote.RemotePauseCommands.Request;
import com.subhub.app.remote.RemotePauseCommands.State;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import org.json.JSONException;
import org.junit.Test;

public final class RemotePauseCommandsTest {
    private static final String REQUEST = "ebc52eda-4869-4341-bbdd-fce1e94a56a2";
    private static final String TARGET = "4eca5f7c-8e14-4a63-a5e8-c5eae549d6be";
    private static final long ISSUED = 1_000_000L;
    private static final Request PAUSE = new Request(REQUEST, TARGET, 15, ISSUED, ISSUED + RemotePauseCommands.LIFETIME);

    @Test public void acceptsOnlyAnExactPermanentTargetBoundedDurationAndLifetime() throws Exception {
        assertEquals(PAUSE, Request.parse(PAUSE.json()));
        assertEquals(1, Request.parse(PAUSE.json().put("minutes", 1)).minutes());
        assertEquals(1440, Request.parse(PAUSE.json().put("minutes", 1440)).minutes());
        assertThrows(IllegalArgumentException.class, () -> Request.parse(PAUSE.json().put("minutes", 0)));
        assertThrows(IllegalArgumentException.class, () -> Request.parse(PAUSE.json().put("minutes", 1441)));
        assertThrows(JSONException.class, () -> Request.parse(PAUSE.json().put("minutes", "15")));
        assertThrows(IllegalArgumentException.class, () -> Request.parse(PAUSE.json().put("target", "a".repeat(64))));
        assertThrows(IllegalArgumentException.class, () -> Request.parse(PAUSE.json().put("expiresAt", PAUSE.expiresAt() + 1)));
        assertThrows(IllegalArgumentException.class, () -> Request.parse(PAUSE.json().put("other", "unexpected")));
    }

    @Test public void handlesExpiryAfterDurableRuntimeCommitWithoutNewApplication() throws Exception {
        AtomicInteger applies = new AtomicInteger();
        RemotePauseCommands beforeCommit = command(false, true, applies);
        assertEquals(State.EXPIRED, beforeCommit.apply(null, PAUSE, PAUSE.expiresAt()));
        assertEquals(State.EXPIRED, beforeCommit.apply(null, PAUSE, ISSUED - 30_001));
        assertEquals(0, applies.get());
        assertEquals(State.APPLIED, beforeCommit.apply(null, PAUSE, PAUSE.expiresAt() - 1));
        assertEquals(1, applies.get());

        RemotePauseCommands afterCommit = command(true, true, applies);
        assertEquals(State.APPLIED, afterCommit.apply(null, PAUSE, PAUSE.expiresAt() + 15_000));
        assertEquals(1, applies.get());
    }

    @Test public void staleRuntimeRejectsAndUncertainApplicationPropagates() throws Exception {
        AtomicInteger applies = new AtomicInteger();
        assertEquals(State.REJECTED, command(false, false, applies).apply(null, PAUSE, ISSUED));
        assertEquals(1, applies.get());
        var uncertain = new RemotePauseCommands(null, new RemotePauseCommands.Runtime() {
            @Override public boolean applied(RemoteStore.Peer peer, Request request) { return false; }
            @Override public boolean apply(RemoteStore.Peer peer, Request request) throws IOException {
                throw new IOException("Uncertain durable write");
            }
        });
        assertThrows(IOException.class, () -> uncertain.apply(null, PAUSE, ISSUED));
    }

    @Test public void terminalReceiptMustMatchTheWholeRequest() throws Exception {
        assertEquals(State.APPLIED, RemotePauseCommands.acknowledged(PAUSE, RemotePauseCommands.receipt(PAUSE, State.APPLIED)));
        var changed = new Request(REQUEST, TARGET, 30, ISSUED, PAUSE.expiresAt());
        assertThrows(JSONException.class, () -> RemotePauseCommands.acknowledged(PAUSE,
                RemotePauseCommands.receipt(changed, State.APPLIED)));
        assertThrows(IllegalArgumentException.class, () -> RemotePauseCommands.receipt(PAUSE, State.QUEUED));
        assertEquals(State.NONE, RemotePauseCommands.acknowledged(PAUSE, null));
        assertFalse(new RemotePauseCommands.Snapshot(TARGET, State.WAITING_FOR_RESULT).canPause());
        assertTrue(new RemotePauseCommands.Snapshot(TARGET, State.APPLIED).canPause());
    }

    private static RemotePauseCommands command(boolean applied, boolean accepted, AtomicInteger applies) {
        return new RemotePauseCommands(null, new RemotePauseCommands.Runtime() {
            @Override public boolean applied(RemoteStore.Peer peer, Request request) { return applied; }
            @Override public boolean apply(RemoteStore.Peer peer, Request request) {
                assertEquals(PAUSE, request);
                applies.incrementAndGet();
                return accepted;
            }
        });
    }
}
