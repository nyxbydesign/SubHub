package com.subhub.app.remote;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** Local, payload-free observations of active synchronization workers. */
public final class PeerSyncDiagnostics {
    public enum Phase { CONNECTING, NEGOTIATING, SETTINGS, ACTIONS, HISTORY, MEDIA, CONFIRMING }

    public enum Waiting { IDLE, QUEUED, WORKER, CONNECTION, RETRY, PEER, PAUSED, UPDATE_REQUIRED }

    public record Progress(Phase phase, long sentBytes, long receivedBytes) { }

    public record Lane(Progress progress, Waiting waiting, long retryAfterMillis) { }

    /** Task media counts locally observed incomplete downloads; a negative count means unknown. */
    public record Peer(RemoteProtocol.Role remoteRole, long pendingInteractiveRows, long pendingHistoryRows,
            long pendingTaskActions, long pendingTaskMedia, boolean localEditQueued, Lane interactive, Lane bulk,
            long lastInteractiveAt, long lastBulkAt) { }

    private final ConcurrentHashMap<String, Scope> scopes = new ConcurrentHashMap<>();

    Scope scope(String key) { return scopes.get(key); }

    Scope observe(String key) { return scopes.computeIfAbsent(key, unused -> new Scope()); }

    void retire(String key) { scopes.remove(key); }

    static final class Scope {
        volatile Attempt interactive;
        volatile Attempt bulk;
        volatile boolean updateRequired;
        volatile long lastBulkAt;
        private final AtomicReference<BulkHint> hint = new AtomicReference<>(new BulkHint(false));

        BulkHint bulkHint() { return hint.get(); }

        void expectBulk(boolean expected) { hint.set(new BulkHint(expected)); }

        void bulkCompleted(BulkHint observed, boolean continuation) {
            // An interactive exchange can report new work before an older bulk exchange finishes.
            hint.compareAndSet(observed, new BulkHint(continuation));
        }
    }

    record BulkHint(boolean expected) { }

    static final class Attempt {
        volatile Phase phase;
        private volatile long sentBytes;
        private volatile long receivedBytes;

        Attempt(Phase phase) { this.phase = phase; }

        Progress snapshot() { return new Progress(phase, sentBytes, receivedBytes); }

        PeerTransport.Connection observe(PeerTransport.Connection connection) {
            return new PeerTransport.Connection() {
                private InputStream input;
                private OutputStream output;

                @Override public String authenticatedPeerIdentity() { return connection.authenticatedPeerIdentity(); }
                @Override public boolean isDirect() { return connection.isDirect(); }
                @Override public void setReadTimeoutMillis(long timeout) { connection.setReadTimeoutMillis(timeout); }
                @Override public void close() throws IOException { connection.close(); }

                @Override public InputStream input() throws IOException {
                    if (input == null) input = new FilterInputStream(connection.input()) {
                        @Override public int read() throws IOException {
                            int value = in.read();
                            if (value >= 0) receivedBytes++;
                            return value;
                        }

                        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                            int count = in.read(buffer, offset, length);
                            if (count > 0) receivedBytes += count;
                            return count;
                        }
                    };
                    return input;
                }

                @Override public OutputStream output() throws IOException {
                    if (output == null) output = new FilterOutputStream(connection.output()) {
                        @Override public void write(int value) throws IOException {
                            out.write(value);
                            sentBytes++;
                        }

                        @Override public void write(byte[] buffer, int offset, int length) throws IOException {
                            out.write(buffer, offset, length);
                            sentBytes += length;
                        }
                    };
                    return output;
                }
            };
        }
    }
}
