package com.subhub.app.remote;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Transport identity is established by cryptography, independently of display names or UI roles. */
public interface PeerTransport extends AutoCloseable {
    String localIdentity();
    String inviteRoute() throws IOException;
    /** Snapshot a route for an established exchange without waiting for invitation readiness. */
    default String syncRoute() throws IOException { return inviteRoute(); }
    Connection connect(String expectedPeerIdentity, String route, long timeoutMillis) throws IOException;
    Connection accept(long timeoutMillis) throws IOException;
    /** Wait for an arrival while open only if closing the transport releases the wait. */
    default Connection awaitIncoming(long handshakeTimeoutMillis) throws IOException {
        return accept(handshakeTimeoutMillis);
    }
    @Override void close() throws IOException;

    interface Connection extends AutoCloseable {
        String authenticatedPeerIdentity();
        InputStream input() throws IOException;
        OutputStream output() throws IOException;
        /** Starts an absolute frame deadline, including every partial read and write. */
        void setReadTimeoutMillis(long timeoutMillis);
        boolean isDirect();
        @Override void close() throws IOException;
    }
}
