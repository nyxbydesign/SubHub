package com.subhub.app.points;

import android.content.Context;

import com.subhub.app.remote.PeerTransport;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteStore;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** Sends the Sub's durable operations and the Dom's authoritative projection in role order. */
public final class PointsPeer {
    public static final int VERSION = 2;
    public static final int PROJECTION_DELTA_VERSION = 1;
    public static final String CAPABILITY = "points_version";
    public static final String CANCELLATION = "points_cancel_version";
    public static final String TIMED_EFFECTS = "pointsTimedEffectsVersion";
    static final String PROJECTION_HEAD = "projectionHead";
    static final int MAX_OPERATIONS = 10;
    static final int MAX_FRAME_BYTES = 256 * 1024;
    private static final PointsCatalogBlock.Cache CATALOG_BLOCKS = new PointsCatalogBlock.Cache();

    public static boolean timedEffectsSupported(RemoteStore store, RemoteStore.Peer peer) {
        return "1".equals(store.metadata(peer.identity, peer.generation, TIMED_EFFECTS, "0"));
    }

    interface Endpoint {
        JSONObject outgoingPage() throws Exception;
        JSONObject acceptPage(JSONObject page) throws Exception;
        boolean acceptProjection(JSONObject projection) throws Exception;
        default void confirmProjectionHead(String head) throws Exception {
            throw new SecurityException("Points projection reference unavailable");
        }
    }

    private final PeerTransport.Connection connection;
    private final String peerIdentity;
    private final String generation;
    private final long deadline;
    private final Runnable requireActive;
    private final boolean projectionDelta;
    private final PointsCatalogBlock.Cache catalogBlocks;
    private final PointsCatalogBlock.Audience catalogAudience;

    private PointsPeer(PeerTransport.Connection connection, String peerIdentity, String generation,
            long deadline, Runnable requireActive, boolean projectionDelta,
            PointsCatalogBlock.Cache catalogBlocks, boolean timedEffects) {
        this.connection = connection;
        this.peerIdentity = peerIdentity;
        this.generation = generation;
        this.deadline = deadline;
        this.requireActive = requireActive;
        this.projectionDelta = projectionDelta;
        this.catalogBlocks = catalogBlocks;
        this.catalogAudience = new PointsCatalogBlock.Audience(peerIdentity, generation, timedEffects);
    }

    public static boolean exchange(Context context, RemoteStore store, PeerTransport.Connection connection,
            RemoteStore.Peer peer, long deadline, Runnable requireActive) throws Exception {
        return exchange(context, store, connection, peer, deadline, requireActive, false);
    }

    public static boolean exchange(Context context, RemoteStore store, PeerTransport.Connection connection,
            RemoteStore.Peer peer, long deadline, Runnable requireActive, boolean projectionDelta) throws Exception {
        return exchange(context, store, connection, peer, deadline, requireActive, projectionDelta, false);
    }

    public static boolean exchange(Context context, RemoteStore store, PeerTransport.Connection connection,
            RemoteStore.Peer peer, long deadline, Runnable requireActive, boolean projectionDelta, boolean syncBlocks)
            throws Exception {
        Endpoint endpoint = new Endpoint() {
            @Override public JSONObject outgoingPage() throws Exception {
                return PointsRepository.outgoingPage(context, store, peer, projectionDelta);
            }
            @Override public JSONObject acceptPage(JSONObject page) throws Exception {
                return PointsRepository.acceptPage(context, store, peer, page);
            }
            @Override public boolean acceptProjection(JSONObject projection) throws Exception {
                return PointsRepository.acceptProjection(context, store, peer, projection, projectionDelta, syncBlocks);
            }
            @Override public void confirmProjectionHead(String head) throws Exception {
                PointsRepository.confirmProjectionHead(context, store, peer, head);
            }
        };
        return exchange(endpoint, connection, peer.identity, peer.generation, peer.localRole,
                deadline, requireActive, projectionDelta, syncBlocks ? CATALOG_BLOCKS : null,
                syncBlocks && timedEffectsSupported(store, peer));
    }

    static boolean exchange(Endpoint endpoint, PeerTransport.Connection connection, String peerIdentity,
            String generation, RemoteProtocol.Role localRole, long deadline, Runnable requireActive) throws Exception {
        return exchange(endpoint, connection, peerIdentity, generation, localRole, deadline, requireActive, false);
    }

    static boolean exchange(Endpoint endpoint, PeerTransport.Connection connection, String peerIdentity,
            String generation, RemoteProtocol.Role localRole, long deadline, Runnable requireActive,
            boolean projectionDelta) throws Exception {
        return exchange(endpoint, connection, peerIdentity, generation, localRole, deadline, requireActive,
                projectionDelta, null, false);
    }

    static boolean exchange(Endpoint endpoint, PeerTransport.Connection connection, String peerIdentity,
            String generation, RemoteProtocol.Role localRole, long deadline, Runnable requireActive,
            boolean projectionDelta, PointsCatalogBlock.Cache catalogBlocks, boolean timedEffects) throws Exception {
        PointsPeer session = new PointsPeer(connection, peerIdentity, generation, deadline, requireActive,
                projectionDelta, catalogBlocks, timedEffects);
        session.check();
        return localRole == RemoteProtocol.Role.DOM ? session.dom(endpoint) : session.sub(endpoint);
    }

    private boolean dom(Endpoint endpoint) throws Exception {
        JSONObject page = read("points_operations");
        Set<String> sent = operations(page);
        String retainedHead = projectionDelta && sent.isEmpty() && !hasMore(page) ? referenceHead(page) : "";
        check();
        JSONObject projection = endpoint.acceptPage(page);
        validateAcknowledgements(projection, sent);
        if (!retainedHead.isEmpty() && retainedHead.equals(settledProjectionHead(projection))) {
            write("points_projection", new JSONObject().put(PROJECTION_HEAD, retainedHead));
        } else {
            writeProjection(page, projection);
        }
        return booleanField(read("points_complete"), "more");
    }

    private boolean sub(Endpoint endpoint) throws Exception {
        JSONObject page = endpoint.outgoingPage();
        Set<String> sent = operations(page);
        String retainedHead = projectionDelta && sent.isEmpty() && !hasMore(page) ? referenceHead(page) : "";
        write("points_operations", page);
        JSONObject projection = read("points_projection");
        if (projection.has(PROJECTION_HEAD)) {
            if (retainedHead.isEmpty() || projection.length() != 1 || !retainedHead.equals(referenceHead(projection)))
                throw new SecurityException("Unexpected Points projection reference");
            check();
            endpoint.confirmProjectionHead(retainedHead);
            write("points_complete", new JSONObject().put("more", false));
            return false;
        }
        int acknowledged = validateAcknowledgements(projection, sent);
        if (projection.has(PointsCatalogBlock.BLOCK)) {
            if (catalogBlocks == null) throw new SecurityException("Points catalog block was not negotiated");
            PointsCatalogBlock.requireAdvertisedBasis(projection, page);
        }
        check();
        boolean more = endpoint.acceptProjection(projection);
        // Continue a full outgoing page only if the remote ledger made measurable progress.
        more |= acknowledged > 0 && hasMore(page);
        write("points_complete", new JSONObject().put("more", more));
        return more;
    }

    private static Set<String> operations(JSONObject page) throws JSONException {
        JSONArray rows = page.getJSONArray("operations");
        if (rows.length() > MAX_OPERATIONS) throw new JSONException("Too many Points operations");
        if (page.has("more")) booleanField(page, "more");
        Set<String> result = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            if (!result.add(operationId(rows.getJSONObject(i).get("id"))))
                throw new JSONException("Duplicate Points operation");
        }
        return result;
    }

    private static boolean hasMore(JSONObject page) throws JSONException {
        return page.has("more") && booleanField(page, "more");
    }

    private static String referenceHead(JSONObject payload) throws JSONException {
        if (!payload.has(PROJECTION_HEAD)) return "";
        Object value = payload.get(PROJECTION_HEAD);
        if (!(value instanceof String head) || !head.matches("[0-9a-f]{64}"))
            throw new JSONException("Invalid Points projection reference");
        return head;
    }

    /** A reference can confirm an unchanged snapshot only. It never carries receipts or history. */
    static String settledProjectionHead(JSONObject projection) throws JSONException {
        if (projection.getJSONArray("acknowledged").length() != 0
                || projection.getJSONArray("historyPage").length() != 0 || booleanField(projection, "historyMore"))
            return "";
        return RemoteProtocol.sha256(RemoteProtocol.canonical(projection).getBytes(StandardCharsets.UTF_8));
    }

    private static int validateAcknowledgements(JSONObject projection, Set<String> sent) throws JSONException {
        JSONArray rows = projection.getJSONArray("acknowledged");
        if (rows.length() > sent.size()) throw new JSONException("Too many Points acknowledgements");
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            String id = operationId(rows.get(i));
            if (!sent.contains(id) || !seen.add(id)) throw new JSONException("Unmatched Points acknowledgement");
        }
        return rows.length();
    }

    private static String operationId(Object value) throws JSONException {
        if (!(value instanceof String)) throw new JSONException("Invalid Points operation ID");
        String id = (String) value;
        if (!id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new JSONException("Invalid Points operation ID");
        return id;
    }

    private static boolean booleanField(JSONObject payload, String field) throws JSONException {
        Object value = payload.get(field);
        if (!(value instanceof Boolean)) throw new JSONException("Invalid Points continuation");
        return (Boolean) value;
    }

    private static JSONObject frame(String type, String generation, JSONObject payload) throws JSONException {
        return new JSONObject().put("version", RemoteProtocol.VERSION).put("pointsVersion", VERSION)
                .put("generation", generation).put("type", type).put("payload", payload);
    }

    private void writeProjection(JSONObject page, JSONObject projection) throws Exception {
        JSONObject block = catalogBlocks == null ? null : catalogBlocks.offer(catalogAudience, page, projection);
        if (block == null) {
            write("points_projection", projection);
            return;
        }
        JSONObject compactFrame = frame("points_projection", generation, block);
        if (!fits(compactFrame)) {
            write("points_projection", projection);
            return;
        }
        JSONObject fullFrame = frame("points_projection", generation, projection);
        requireBounded(fullFrame);
        ByteArrayOutputStream full = encode(fullFrame);
        ByteArrayOutputStream compact = encode(compactFrame);
        connection.setReadTimeoutMillis(check());
        OutputStream output = connection.output();
        (compact.size() < full.size() ? compact : full).writeTo(output);
        output.flush();
    }

    private static ByteArrayOutputStream encode(JSONObject frame) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        RemoteProtocol.write(bytes, frame);
        return bytes;
    }

    private void write(String type, JSONObject payload) throws Exception {
        JSONObject frame = frame(type, generation, payload);
        requireBounded(frame);
        connection.setReadTimeoutMillis(check());
        RemoteProtocol.write(connection.output(), frame);
    }

    private JSONObject read(String type) throws Exception {
        connection.setReadTimeoutMillis(check());
        JSONObject frame = RemoteProtocol.read(connection.input());
        check();
        requireBounded(frame);
        if (RemoteProtocol.integer(frame, "pointsVersion") != VERSION || !type.equals(frame.get("type"))
                || !generation.equals(frame.get("generation"))) throw new SecurityException("Unexpected Points frame");
        return frame.getJSONObject("payload");
    }

    static void requireProjectionBounded(String generation, JSONObject projection) throws IOException, JSONException {
        requireBounded(frame("points_projection", generation, projection));
    }

    private static boolean fits(JSONObject frame) {
        return RemoteProtocol.canonical(frame).getBytes(StandardCharsets.UTF_8).length <= MAX_FRAME_BYTES;
    }

    private static void requireBounded(JSONObject frame) throws IOException {
        if (!fits(frame))
            throw new IOException("Points frame exceeds size limit");
    }

    private long check() throws SocketTimeoutException {
        if (!peerIdentity.equals(connection.authenticatedPeerIdentity())) throw new SecurityException("Points peer mismatch");
        requireActive.run();
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new SocketTimeoutException("Points sync window expired");
        return Math.min(10_000L, Math.max(1L, remaining / 1_000_000L));
    }
}
