package com.subhub.app.remote;

import android.content.Context;

import com.subhub.app.appmode.SessionPauses;
import com.subhub.app.points.PointsPeer;
import com.subhub.app.security.SubFeaturePolicy;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** One direct pause command and its receipt per pairing use the existing protected sync streams. */
final class RemotePauseCommands {
    static final String REQUEST = "session_pause_request";
    static final String RESULT = "session_pause_result";
    static final long LIFETIME = 120_000L;
    private static final long MAX_CURRENT_AGE = 90_000L;
    private static final long MAX_CLOCK_LEAD = 30_000L;

    enum State {
        NONE, QUEUED, WAITING_FOR_RESULT, APPLIED, REJECTED, EXPIRED;

        boolean pending() { return this == QUEUED || this == WAITING_FOR_RESULT; }
        boolean terminal() { return this == APPLIED || this == REJECTED || this == EXPIRED; }
    }

    record Snapshot(String target, State state) {
        static final Snapshot EMPTY = new Snapshot("", State.NONE);
        boolean canPause() { return !target.isEmpty() && !state.pending(); }
    }

    record Request(String id, String target, int minutes, long issuedAt, long expiresAt) {
        Request {
            if (!validIdentity(id) || !validIdentity(target) || minutes < 1 || minutes > 1440
                    || issuedAt <= 0 || expiresAt <= issuedAt || expiresAt - issuedAt > LIFETIME)
                throw new IllegalArgumentException("Invalid session pause request");
        }

        static Request parse(JSONObject body) throws JSONException {
            RemoteConfiguration.keys(body, "schema", "id", "target", "minutes", "issuedAt", "expiresAt");
            if (RemoteProtocol.integer(body, "schema") != 1) throw new JSONException("Invalid session pause schema");
            Object id = body.get("id"), target = body.get("target");
            if (!(id instanceof String) || !(target instanceof String)) throw new JSONException("Invalid session pause identity");
            return new Request((String) id, (String) target, Math.toIntExact(RemoteProtocol.integer(body, "minutes")),
                    RemoteProtocol.integer(body, "issuedAt"), RemoteProtocol.integer(body, "expiresAt"));
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("schema", 1).put("id", id).put("target", target).put("minutes", minutes)
                    .put("issuedAt", issuedAt).put("expiresAt", expiresAt);
        }

        boolean expiresBeforeApplication(long now) {
            return now < issuedAt - MAX_CLOCK_LEAD || now >= expiresAt;
        }

        String digest() throws JSONException {
            return RemoteProtocol.sha256(RemoteProtocol.canonical(json()).getBytes(StandardCharsets.UTF_8));
        }
    }

    interface Runtime {
        boolean applied(RemoteStore.Peer peer, Request request) throws Exception;
        boolean apply(RemoteStore.Peer peer, Request request) throws Exception;
    }

    private final RemoteStore store;
    private final Runtime runtime;

    RemotePauseCommands(Context context, RemoteStore store) {
        this(store, new Runtime() {
            @Override public boolean applied(RemoteStore.Peer peer, Request request) {
                return SessionPauses.appliedRemote(context, peer, request.id, request.target, request.minutes);
            }
            @Override public boolean apply(RemoteStore.Peer peer, Request request) {
                return SessionPauses.applyRemote(context, peer, request.id, request.target, request.minutes);
            }
        });
    }

    RemotePauseCommands(RemoteStore store, Runtime runtime) {
        this.store = store;
        this.runtime = runtime;
    }

    static boolean supports(RemoteStore store, RemoteStore.Peer peer) {
        return "1".equals(store.metadata(peer.identity, peer.generation, PointsPeer.CAPABILITY, "0"));
    }

    String queue(RemoteStore.Peer peer, String expected, int minutes, long now) throws JSONException {
        synchronized (store) {
            Snapshot observed = snapshot(peer, now);
            if (!observed.canPause() || !observed.target.equals(expected))
                throw new IllegalStateException("The session or pause request changed");
            Request request = new Request(UUID.randomUUID().toString(), expected, minutes, now, Math.addExact(now, LIFETIME));
            store.publish(peer.identity, peer.generation, RemoteProtocol.Stream.CONFIGURATION, REQUEST, request.json(), false, now);
            return request.id;
        }
    }

    Snapshot snapshot(RemoteStore.Peer peer, long now) throws JSONException {
        synchronized (store) {
            checkPeer(peer, RemoteProtocol.Role.DOM);
            if (!supports(store, peer)) return Snapshot.EMPTY;
            JSONObject raw = store.publishedObject(peer.identity, peer.generation, RemoteProtocol.Stream.CONFIGURATION, REQUEST);
            State status = State.NONE;
            if (raw != null) {
                Request request = Request.parse(raw);
                JSONObject receipt = store.mirrored(peer.identity, peer.generation, RemoteProtocol.Stream.RUNTIME, RESULT);
                status = acknowledged(request, receipt);
                if (!status.terminal()) status = now < request.expiresAt ? State.QUEUED : State.WAITING_FOR_RESULT;
            }
            JSONObject observation = store.mirrored(peer.identity, peer.generation, RemoteProtocol.Stream.RUNTIME, "current");
            long confirmed = Long.parseLong(store.metadata(peer.identity, peer.generation, "confirmed_RUNTIME", "0"));
            String target = "";
            if (confirmed > 0 && now >= confirmed && now - confirmed < MAX_CURRENT_AGE
                    && RemoteTelemetry.validRuntime(observation) && observation.getBoolean("serviceActive")) {
                target = observation.optString("pauseTarget");
                if (!validIdentity(target)) target = "";
            }
            return new Snapshot(target, status);
        }
    }

    void process(RemoteStore.Peer peer) throws JSONException {
        if (peer.localRole != RemoteProtocol.Role.SUB) return;
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (store) {
                checkPeer(peer, RemoteProtocol.Role.SUB);
                if (!supports(store, peer)) return;
                JSONObject raw = store.mirrored(peer.identity, peer.generation, RemoteProtocol.Stream.CONFIGURATION, REQUEST);
                if (raw == null) return;
                Request request;
                try { request = Request.parse(raw); }
                catch (JSONException | IllegalArgumentException | ArithmeticException invalid) { return; }
                JSONObject previous = store.publishedObject(peer.identity, peer.generation, RemoteProtocol.Stream.RUNTIME, RESULT);
                if (acknowledged(request, previous).terminal()) return;
                State state;
                try { state = apply(peer, request, System.currentTimeMillis()); }
                catch (Exception uncertain) {
                    android.util.Log.w("PeerSync", "Session pause completion is pending");
                    return;
                }
                store.publish(peer.identity, peer.generation, RemoteProtocol.Stream.RUNTIME, RESULT,
                        receipt(request, state), false, System.currentTimeMillis());
            }
        }
    }

    State apply(RemoteStore.Peer peer, Request request, long now) throws Exception {
        if (runtime.applied(peer, request)) return State.APPLIED;
        if (request.expiresBeforeApplication(now)) return State.EXPIRED;
        return runtime.apply(peer, request) ? State.APPLIED : State.REJECTED;
    }

    static JSONObject receipt(Request request, State state) throws JSONException {
        if (!state.terminal()) throw new IllegalArgumentException("Terminal session pause result required");
        return new JSONObject().put("schema", 1).put("id", request.id).put("digest", request.digest())
                .put("state", state.name());
    }

    static State acknowledged(Request request, JSONObject receipt) throws JSONException {
        if (receipt == null || !request.id.equals(receipt.opt("id"))) return State.NONE;
        RemoteConfiguration.keys(receipt, "schema", "id", "digest", "state");
        State state = State.valueOf(receipt.getString("state"));
        if (RemoteProtocol.integer(receipt, "schema") != 1 || !state.terminal()
                || !request.digest().equals(receipt.opt("digest"))) throw new JSONException("Invalid session pause result");
        return state;
    }

    private void checkPeer(RemoteStore.Peer peer, RemoteProtocol.Role role) {
        RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
        if (current == null || current.state != RemoteStore.State.ACTIVE || current.localRole != role)
            throw new SecurityException("Session pause pairing changed");
    }

    static boolean validIdentity(String value) {
        return value != null && value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }
}
