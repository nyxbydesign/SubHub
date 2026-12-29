package com.subhub.app.remote;

import android.content.Context;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.json.JSONObject;

/** A negotiated, acknowledged phase on the existing authenticated pairing connection. */
final class ExtraTimePeer {
    static final int VERSION = 1;
    static final int STATE_REFERENCE_VERSION = 1;
    static final int MAX_SNAPSHOT_BYTES = 128 * 1024;
    private static final int MIN_REFERENCE_BYTES = 512;
    private static final String RETAINED = "retainedState";
    private static final String REFERENCE = "stateReference";

    interface Endpoint {
        JSONObject snapshot() throws Exception;
        /** The wire projection of locally durable rows, without preparing or changing those rows. */
        default JSONObject retainedSnapshot() throws Exception { return null; }
        /** Returns only after the validated incoming state is durably committed. */
        void receive(JSONObject snapshot) throws Exception;
        boolean enabled();
        void requireActive();
    }

    private final Endpoint endpoint;
    private final PeerTransport.Connection connection;
    private final RemoteStore.Peer peer;
    private final long deadline;
    private final boolean stateReferences;
    private record RetainedState(JSONObject payload, String digest) { }

    private ExtraTimePeer(Endpoint endpoint, PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            boolean stateReferences) {
        this.endpoint = Objects.requireNonNull(endpoint);
        this.connection = Objects.requireNonNull(connection);
        this.peer = Objects.requireNonNull(peer);
        this.deadline = deadline;
        this.stateReferences = stateReferences;
        check(false);
    }

    static void exchange(Context context, RemoteStore store, String localIdentity,
            PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
        exchange(context, store, localIdentity, connection, peer, deadline, false);
    }

    static void exchange(Context context, RemoteStore store, String localIdentity,
            PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline, boolean stateReferences) throws Exception {
        exchange(ExtraTimeRequests.endpoint(context, store, localIdentity, peer), connection, peer, deadline, stateReferences);
    }

    static void exchange(Endpoint endpoint, PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
        exchange(endpoint, connection, peer, deadline, false);
    }

    static void exchange(Endpoint endpoint, PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            boolean stateReferences) throws Exception {
        new ExtraTimePeer(endpoint, connection, peer, deadline, stateReferences).exchange();
    }

    private void exchange() throws Exception {
        boolean localAllowed = endpoint.enabled();
        JSONObject local = frame("extra_time_status").put("allowed", localAllowed);
        if (peer.localRole == RemoteProtocol.Role.DOM) {
            send(local, false);
            JSONObject remote = read("extra_time_status", false);
            if (!allowed(remote) || !localAllowed) return;
            RetainedState retained = retain();
            push(offeredDigest(remote, stateReferences), retained);
            pull(retained, false);
            send(frame("extra_time_complete"), true);
            read("extra_time_complete_ack", true);
        } else {
            JSONObject remote = read("extra_time_status", false);
            boolean exchangeAllowed = allowed(remote) && localAllowed;
            RetainedState retained = exchangeAllowed ? retain() : null;
            // Only advertise retained state after both availability flags are known.
            send(offer(local, retained), exchangeAllowed);
            if (!exchangeAllowed) return;
            String remoteDigest = pull(retained, stateReferences);
            push(remoteDigest, null);
            read("extra_time_complete", true);
            send(frame("extra_time_complete_ack"), true);
        }
    }

    private static boolean allowed(JSONObject status) throws Exception {
        Object value = status.get("allowed");
        if (!(value instanceof Boolean allowed)) throw new SecurityException("Invalid extra-time availability");
        return allowed;
    }

    private RetainedState retain() throws Exception {
        if (!stateReferences) return null;
        check(true);
        JSONObject value = endpoint.retainedSnapshot();
        if (value == null) return null;
        byte[] bytes = RemoteProtocol.canonical(value).getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_REFERENCE_BYTES || bytes.length > MAX_SNAPSHOT_BYTES) return null;
        return new RetainedState(value, RemoteProtocol.sha256(bytes));
    }

    private static JSONObject offer(JSONObject frame, RetainedState retained) throws Exception {
        if (retained != null) frame.put(RETAINED, retained.digest());
        return frame;
    }

    private static String offeredDigest(JSONObject frame, boolean allowed) throws Exception {
        if (!frame.has(RETAINED)) return "";
        if (!allowed || !(frame.get(RETAINED) instanceof String digest) || !digest.matches("[a-f0-9]{64}"))
            throw new SecurityException("Invalid retained extra-time state");
        return digest;
    }

    private void push(String remoteDigest, RetainedState retained) throws Exception {
        check(true);
        JSONObject value = endpoint.snapshot();
        check(true);
        String digest = digest(value);
        JSONObject state = offer(frame("extra_time_state"), retained);
        if (digest.equals(remoteDigest)) state.put(REFERENCE, digest);
        else state.put("state", value);
        send(state, true);
        JSONObject receipt = read("extra_time_receipt", true);
        if (!digest.equals(receipt.getString("digest"))) throw new SecurityException("Unmatched extra-time receipt");
    }

    private String pull(RetainedState retained, boolean canOfferRetained) throws Exception {
        JSONObject state = read("extra_time_state", true);
        String remoteDigest = offeredDigest(state, canOfferRetained);
        JSONObject value;
        String digest;
        if (state.has(REFERENCE)) {
            if (retained == null || state.has("state") || !retained.digest().equals(state.get(REFERENCE)))
                throw new SecurityException("Unknown extra-time state reference");
            value = retained.payload();
            digest = retained.digest();
        } else {
            value = state.getJSONObject("state");
            digest = digest(value);
        }
        check(true);
        endpoint.receive(value);
        check(true);
        send(frame("extra_time_receipt").put("digest", digest), true);
        return remoteDigest;
    }

    private static String digest(JSONObject value) throws Exception {
        byte[] bytes = RemoteProtocol.canonical(Objects.requireNonNull(value)).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_SNAPSHOT_BYTES) throw new IOException("Extra-time state too large");
        return RemoteProtocol.sha256(bytes);
    }

    private JSONObject frame(String type) throws Exception {
        return new JSONObject().put("version", RemoteProtocol.VERSION).put("extraTimeVersion", VERSION)
                .put("type", type).put("generation", peer.generation);
    }

    private void send(JSONObject value, boolean enabled) throws Exception {
        check(enabled);
        connection.setReadTimeoutMillis(remaining());
        RemoteProtocol.write(connection.output(), value);
    }

    private JSONObject read(String type, boolean enabled) throws Exception {
        check(enabled);
        connection.setReadTimeoutMillis(remaining());
        JSONObject value = RemoteProtocol.read(connection.input());
        check(enabled);
        if (RemoteProtocol.integer(value, "version") != RemoteProtocol.VERSION
                || RemoteProtocol.integer(value, "extraTimeVersion") != VERSION
                || !peer.generation.equals(value.getString("generation")) || !type.equals(value.getString("type")))
            throw new SecurityException("Invalid extra-time frame");
        return value;
    }

    private void check(boolean enabled) {
        endpoint.requireActive();
        if (!peer.identity.equals(connection.authenticatedPeerIdentity())) throw new SecurityException("Extra-time peer mismatch");
        if (enabled && !endpoint.enabled()) throw new SecurityException("Extra-time requests unavailable");
    }

    private long remaining() throws IOException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new IOException("Extra-time phase deadline expired");
        return Math.min(10_000L, Math.max(1L, nanos / 1_000_000L));
    }
}
