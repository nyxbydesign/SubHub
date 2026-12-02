package com.subhub.app.points;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.subhub.app.remote.PeerTransport;
import com.subhub.app.remote.RemoteProtocol;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class PointsPeerTest {
    private static final String PEER = "a".repeat(64);
    private static final String GENERATION = "current-pairing-generation";
    private static final String REQUEST = "ebc52eda-4869-4341-bbdd-fce1e94a56a2";
    private static final Runnable ACTIVE = () -> {};

    @Test public void domAppliesSubPageBeforeAcknowledgingAndReturnsContinuation() throws Exception {
        Wire wire = new Wire(frame("points_operations", page(REQUEST)), frame("points_complete", more(true)));
        PointsPeer.Endpoint endpoint = new Endpoint() {
            @Override public JSONObject acceptPage(JSONObject page) throws Exception {
                assertEquals(REQUEST, page.getJSONArray("operations").getJSONObject(0).getString("id"));
                assertEquals(0, wire.output.size());
                return projection(REQUEST);
            }
        };

        assertTrue(exchange(endpoint, wire, RemoteProtocol.Role.DOM, PEER, ACTIVE));

        JSONObject sent = RemoteProtocol.read(wire.sent());
        assertEquals("points_projection", sent.getString("type"));
        assertEquals(REQUEST, sent.getJSONObject("payload").getJSONArray("acknowledged").getString(0));
    }

    @Test public void subCompletesOnlyAfterReceivingItsAcknowledgement() throws Exception {
        Wire wire = new Wire(frame("points_projection", projection(REQUEST)));
        PointsPeer.Endpoint endpoint = new Endpoint() {
            @Override public JSONObject outgoingPage() throws Exception { return page(REQUEST).put("more", true); }
            @Override public boolean acceptProjection(JSONObject projection) throws Exception {
                assertEquals(REQUEST, projection.getJSONArray("acknowledged").getString(0));
                return false;
            }
        };

        assertTrue(exchange(endpoint, wire, RemoteProtocol.Role.SUB, PEER, ACTIVE));

        ByteArrayInputStream sent = wire.sent();
        assertEquals("points_operations", RemoteProtocol.read(sent).getString("type"));
        JSONObject complete = RemoteProtocol.read(sent);
        assertEquals("points_complete", complete.getString("type"));
        assertTrue(complete.getJSONObject("payload").getBoolean("more"));
    }

    @Test public void rejectsDuplicateOperationsAndAcknowledgementsBeforeApplying() throws Exception {
        Wire duplicateOperation = new Wire(frame("points_operations", page(REQUEST, REQUEST)));
        assertThrows(JSONException.class,
                () -> exchange(new Endpoint(), duplicateOperation, RemoteProtocol.Role.DOM, PEER, ACTIVE));
        assertEquals(0, duplicateOperation.output.size());

        PointsPeer.Endpoint endpoint = new Endpoint() {
            @Override public JSONObject outgoingPage() throws Exception { return page(REQUEST); }
        };
        Wire foreignAcknowledgement = new Wire(frame("points_projection", projection(UUID.randomUUID().toString())));
        assertThrows(JSONException.class,
                () -> exchange(endpoint, foreignAcknowledgement, RemoteProtocol.Role.SUB, PEER, ACTIVE));
        ByteArrayInputStream sent = foreignAcknowledgement.sent();
        assertEquals("points_operations", RemoteProtocol.read(sent).getString("type"));
        assertEquals(0, sent.available());

        Wire duplicateAcknowledgement = new Wire(frame("points_projection", projection(REQUEST, REQUEST)));
        assertThrows(JSONException.class,
                () -> exchange(endpoint, duplicateAcknowledgement, RemoteProtocol.Role.SUB, PEER, ACTIVE));
    }

    @Test public void rejectsWrongPeerRevokedGenerationAndOverlargeFrame() throws Exception {
        Wire wrongPeer = new Wire(frame("points_operations", page(REQUEST)));
        assertThrows(SecurityException.class,
                () -> exchange(new Endpoint(), wrongPeer, RemoteProtocol.Role.DOM, "b".repeat(64), ACTIVE));

        Wire wrongGeneration = new Wire(frame("points_operations", page(REQUEST)).put("generation", "old-pairing"));
        assertThrows(SecurityException.class,
                () -> exchange(new Endpoint(), wrongGeneration, RemoteProtocol.Role.DOM, PEER, ACTIVE));

        Wire revoked = new Wire(frame("points_operations", page(REQUEST)));
        assertThrows(SecurityException.class, () -> exchange(new Endpoint(), revoked, RemoteProtocol.Role.DOM,
                PEER, () -> { throw new SecurityException("Pairing revoked"); }));

        JSONObject oversized = page(REQUEST).put("extra", "x".repeat(PointsPeer.MAX_FRAME_BYTES));
        Wire overlarge = new Wire(frame("points_operations", oversized));
        assertThrows(IOException.class,
                () -> exchange(new Endpoint(), overlarge, RemoteProtocol.Role.DOM, PEER, ACTIVE));
    }

    @Test public void noProgressDoesNotRequestAnotherSyncForTheSamePage() throws Exception {
        Wire wire = new Wire(frame("points_projection", projection()));
        PointsPeer.Endpoint endpoint = new Endpoint() {
            @Override public JSONObject outgoingPage() throws Exception { return page(REQUEST).put("more", true); }
            @Override public boolean acceptProjection(JSONObject projection) { return false; }
        };
        assertFalse(exchange(endpoint, wire, RemoteProtocol.Role.SUB, PEER, ACTIVE));
    }

    private static boolean exchange(PointsPeer.Endpoint endpoint, Wire wire, RemoteProtocol.Role role,
            String peer, Runnable requireActive) throws Exception {
        return PointsPeer.exchange(endpoint, wire, peer, GENERATION, role,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10), requireActive);
    }

    private static JSONObject frame(String type, JSONObject payload) throws JSONException {
        return new JSONObject().put("version", RemoteProtocol.VERSION).put("pointsVersion", PointsPeer.VERSION)
                .put("generation", GENERATION).put("type", type).put("payload", payload);
    }

    private static JSONObject page(String... ids) throws JSONException {
        JSONArray operations = new JSONArray();
        for (String id : ids) operations.put(new JSONObject().put("id", id));
        return new JSONObject().put("operations", operations);
    }

    private static JSONObject projection(String... ids) throws JSONException {
        JSONArray acknowledged = new JSONArray();
        for (String id : ids) acknowledged.put(id);
        return new JSONObject().put("acknowledged", acknowledged);
    }

    private static JSONObject more(boolean value) throws JSONException {
        return new JSONObject().put("more", value);
    }

    private static class Endpoint implements PointsPeer.Endpoint {
        @Override public JSONObject outgoingPage() throws Exception { throw new AssertionError("Unexpected operation read"); }
        @Override public JSONObject acceptPage(JSONObject page) throws Exception { throw new AssertionError("Unexpected operation apply"); }
        @Override public boolean acceptProjection(JSONObject projection) throws Exception { throw new AssertionError("Unexpected projection apply"); }
    }

    private static final class Wire implements PeerTransport.Connection {
        private final ByteArrayInputStream input;
        final ByteArrayOutputStream output = new ByteArrayOutputStream();

        Wire(JSONObject... received) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (JSONObject frame : received) RemoteProtocol.write(bytes, frame);
            input = new ByteArrayInputStream(bytes.toByteArray());
        }

        ByteArrayInputStream sent() { return new ByteArrayInputStream(output.toByteArray()); }
        @Override public String authenticatedPeerIdentity() { return PEER; }
        @Override public ByteArrayInputStream input() { return input; }
        @Override public ByteArrayOutputStream output() { return output; }
        @Override public void setReadTimeoutMillis(long timeoutMillis) { assertTrue(timeoutMillis > 0 && timeoutMillis <= 10_000); }
        @Override public boolean isDirect() { return true; }
        @Override public void close() {}
    }
}
