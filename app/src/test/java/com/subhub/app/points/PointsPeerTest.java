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
import java.util.Random;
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

    @Test public void matchingSettledProjectionUsesOneSmallReferenceAndConfirmsDurableHead() throws Exception {
        JSONObject projection = settledProjection();
        JSONArray purchases = new JSONArray();
        Random ids = new Random(41);
        for (int i = 0; i < 30; i++) {
            purchases.put(new JSONObject().put("id", new UUID(ids.nextLong(), ids.nextLong()).toString())
                    .put("status", "APPROVED")
                    .put("title", "Movie night").put("detail", "Synthetic reward request"));
        }
        projection.getJSONObject("ledger").put("requests", purchases);
        String head = PointsPeer.settledProjectionHead(projection);
        JSONObject page = page().put(PointsPeer.PROJECTION_HEAD, head);
        PointsPeer.Endpoint author = new Endpoint() {
            @Override public JSONObject acceptPage(JSONObject received) { return projection; }
        };
        Wire ordinary = new Wire(frame("points_operations", page), frame("points_complete", more(false)));
        assertFalse(exchange(author, ordinary, RemoteProtocol.Role.DOM, PEER, ACTIVE));
        Wire compact = new Wire(frame("points_operations", page), frame("points_complete", more(false)));
        assertFalse(exchange(author, compact, RemoteProtocol.Role.DOM, PEER, ACTIVE, true));
        JSONObject reference = RemoteProtocol.read(compact.sent());
        assertEquals(head, reference.getJSONObject("payload").getString(PointsPeer.PROJECTION_HEAD));
        assertEquals(1, reference.getJSONObject("payload").length());
        assertTrue("Unchanged projection should be materially smaller", compact.output.size() < ordinary.output.size() / 2);

        Wire sub = new Wire(reference);
        boolean[] confirmed = { false };
        assertFalse(exchange(new Endpoint() {
            @Override public JSONObject outgoingPage() { return page; }
            @Override public void confirmProjectionHead(String retained) {
                assertEquals(head, retained);
                confirmed[0] = true;
            }
        }, sub, RemoteProtocol.Role.SUB, PEER, ACTIVE, true));
        assertTrue(confirmed[0]);
        ByteArrayInputStream sent = sub.sent();
        assertEquals("points_operations", RemoteProtocol.read(sent).getString("type"));
        assertFalse(RemoteProtocol.read(sent).getJSONObject("payload").getBoolean("more"));

        Wire ordinarySub = new Wire(RemoteProtocol.read(ordinary.sent()));
        assertFalse(exchange(new Endpoint() {
            @Override public JSONObject outgoingPage() throws JSONException { return page(); }
            @Override public boolean acceptProjection(JSONObject received) { return false; }
        }, ordinarySub, RemoteProtocol.Role.SUB, PEER, ACTIVE));
        int baseline = ordinary.output.size() + ordinarySub.output.size();
        int candidate = compact.output.size() + sub.output.size();
        assertTrue("The extra head should still reduce total Points phase traffic", candidate < baseline / 2);
        System.out.println("POINTS_SETTLED_WIRE_BYTES baseline=" + baseline + " candidate=" + candidate
                + " responseBaseline=" + ordinary.output.size() + " responseCandidate=" + compact.output.size());
    }

    @Test public void absentOrOldHeadsAndPendingWorkUseFullProjection() throws Exception {
        JSONObject previous = settledProjection();
        String head = PointsPeer.settledProjectionHead(previous);
        JSONObject changed = settledProjection();
        changed.getJSONObject("ledger").put("total", 12);
        assertFullProjection(page(), previous);
        assertFullProjection(page().put(PointsPeer.PROJECTION_HEAD, head), changed);

        JSONObject history = settledProjection().put("historyPage", new JSONArray().put(new JSONObject().put("id", "event")));
        assertFullProjection(page().put(PointsPeer.PROJECTION_HEAD, head), history);

        JSONObject acknowledged = settledProjection().put("acknowledged", new JSONArray().put(REQUEST));
        assertFullProjection(page(REQUEST).put(PointsPeer.PROJECTION_HEAD, head), acknowledged);
    }

    @Test public void compactResponseCannotAcknowledgeAChangedOrUnretainedState() throws Exception {
        String head = PointsPeer.settledProjectionHead(settledProjection());
        JSONObject retained = page().put(PointsPeer.PROJECTION_HEAD, head);
        JSONObject reference = new JSONObject().put(PointsPeer.PROJECTION_HEAD, head);
        Endpoint endpoint = new Endpoint() {
            @Override public JSONObject outgoingPage() { return retained; }
        };
        // Confirmation rejects the head after the receiver lost or replaced the durable projection.
        Wire lost = new Wire(frame("points_projection", reference));
        assertThrows(SecurityException.class, () -> exchange(endpoint, lost, RemoteProtocol.Role.SUB, PEER, ACTIVE, true));
        assertOperationsOnly(lost);

        Wire legacy = new Wire(frame("points_projection", reference));
        assertThrows(SecurityException.class, () -> exchange(endpoint, legacy, RemoteProtocol.Role.SUB, PEER, ACTIVE));
        assertOperationsOnly(legacy);

        Wire changed = new Wire(frame("points_projection", new JSONObject().put(PointsPeer.PROJECTION_HEAD, "f".repeat(64))));
        assertThrows(SecurityException.class, () -> exchange(endpoint, changed, RemoteProtocol.Role.SUB, PEER, ACTIVE, true));
        assertOperationsOnly(changed);

        Wire forged = new Wire(frame("points_projection", reference.put("acknowledged", new JSONArray().put(REQUEST))));
        assertThrows(SecurityException.class, () -> exchange(endpoint, forged, RemoteProtocol.Role.SUB, PEER, ACTIVE, true));
        assertOperationsOnly(forged);
    }

    @Test public void negotiatedCatalogSendsAnEditAndPreservesTheFullProjection() throws Exception {
        PointsCatalogBlock.Cache cache = new PointsCatalogBlock.Cache();
        JSONArray original = catalogItems(24);
        JSONObject rewards = new JSONObject().put("synthetic-task", 8);
        JSONObject cold = catalogProjection(original, rewards);
        JSONObject coldPage = page();
        Wire initial = catalogOffer(coldPage, cold, cache);
        assertEquals(RemoteProtocol.canonical(cold), RemoteProtocol.canonical(catalogPayload(initial)));

        JSONArray edited = new JSONArray(original.toString());
        edited.getJSONObject(7).put("price", 400);
        JSONObject full = catalogProjection(edited, rewards).put("acknowledged", new JSONArray().put(REQUEST));
        JSONObject request = catalogRequest(original, rewards, REQUEST);
        Wire compact = catalogOffer(request, full, cache);
        Wire legacy = catalogOffer(request, full, null);
        JSONObject compactPayload = catalogPayload(compact);
        JSONObject block = compactPayload.getJSONObject(PointsCatalogBlock.BLOCK);
        assertEquals(1, block.getJSONArray("changes").length());
        assertEquals(400, block.getJSONArray("changes").getJSONObject(0).getInt("price"));
        assertFalse(block.has("order"));
        assertFalse(block.has("taskRewards"));
        assertFalse(compactPayload.getJSONObject("ledger").has("items"));

        Wire compactSub = acceptCatalog(request, compact, original, rewards, full, cache);
        Wire ordinarySub = acceptCatalog(request, legacy, original, rewards, full, null);
        int before = legacy.output.size() + ordinarySub.output.size();
        int after = compact.output.size() + compactSub.output.size();
        assertTrue("Sparse edit should reduce both directions of the framed exchange", after < before / 2);
        System.out.println("POINTS_CATALOG_EDIT_WIRE_BYTES baseline=" + before + " candidate=" + after);
    }

    @Test public void catalogBlocksKeepExplicitReordersAndImplicitRemovalOrder() throws Exception {
        PointsCatalogBlock.Cache cache = new PointsCatalogBlock.Cache();
        JSONArray original = catalogItems(24);
        JSONObject rewards = new JSONObject().put("synthetic-task", 8);
        catalogOffer(page(), catalogProjection(original, rewards), cache);

        JSONArray reordered = new JSONArray().put(original.getJSONObject(23));
        for (int i = 0; i < 23; i++) reordered.put(original.getJSONObject(i));
        JSONObject orderRequest = catalogRequest(original, rewards);
        JSONObject orderProjection = catalogProjection(reordered, rewards);
        Wire order = catalogOffer(orderRequest, orderProjection, cache);
        JSONObject ordered = catalogPayload(order).getJSONObject(PointsCatalogBlock.BLOCK);
        assertEquals(24, ordered.getJSONArray("order").length());
        assertFalse(ordered.has("changes"));
        acceptCatalog(orderRequest, order, original, rewards, orderProjection, cache);

        JSONArray removed = new JSONArray();
        for (int i = 1; i < 24; i++) removed.put(reordered.getJSONObject(i));
        JSONObject newRewards = new JSONObject().put("synthetic-task", 12);
        JSONObject removeRequest = catalogRequest(reordered, rewards);
        JSONObject removalProjection = catalogProjection(removed, newRewards);
        Wire removal = catalogOffer(removeRequest, removalProjection, cache);
        JSONObject compact = catalogPayload(removal).getJSONObject(PointsCatalogBlock.BLOCK);
        assertEquals(reordered.getJSONObject(0).getString("id"), compact.getJSONArray("removed").getString(0));
        assertEquals(12, compact.getJSONObject("taskRewards").getInt("synthetic-task"));
        assertFalse(compact.has("order"));
        assertFalse(compact.has("changes"));
        acceptCatalog(removeRequest, removal, reordered, rewards, removalProjection, cache);
    }

    @Test public void catalogRetriesRetainABasisAndFallBackOnCacheMissOrSizeLoss() throws Exception {
        PointsCatalogBlock.Cache cache = new PointsCatalogBlock.Cache();
        JSONArray original = catalogItems(24);
        JSONObject rewards = new JSONObject();
        JSONObject full = catalogProjection(original, rewards);
        catalogOffer(page(), full, cache);
        JSONArray changed = new JSONArray(original.toString());
        changed.getJSONObject(7).put("price", 400);
        JSONObject next = catalogProjection(changed, rewards);
        JSONObject request = catalogRequest(original, rewards);

        Wire interrupted = new Wire(frame("points_operations", request));
        assertThrows(IOException.class, () -> exchangeCatalog(author(next), interrupted, RemoteProtocol.Role.DOM, cache));
        assertTrue(catalogPayload(interrupted).has(PointsCatalogBlock.BLOCK));
        Wire retry = catalogOffer(request, next, cache);
        assertEquals(RemoteProtocol.canonical(catalogPayload(interrupted)), RemoteProtocol.canonical(catalogPayload(retry)));
        acceptCatalog(request, retry, original, rewards, next, cache);

        Wire restarted = catalogOffer(request, next, new PointsCatalogBlock.Cache());
        assertFalse(catalogPayload(restarted).has(PointsCatalogBlock.BLOCK));
        assertEquals(RemoteProtocol.canonical(next), RemoteProtocol.canonical(catalogPayload(restarted)));
        Wire otherCapability = new Wire(frame("points_operations", request), frame("points_complete", more(false)));
        PointsPeer.exchange(author(next), otherCapability, PEER, GENERATION, RemoteProtocol.Role.DOM,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10), ACTIVE, false, cache, false);
        assertFalse(catalogPayload(otherCapability).has(PointsCatalogBlock.BLOCK));

        JSONArray small = new JSONArray().put(new JSONObject().put("id", REQUEST));
        JSONObject smallFull = catalogProjection(small, rewards);
        catalogOffer(page(), smallFull, cache);
        JSONObject smallChange = catalogProjection(new JSONArray().put(new JSONObject().put("id", REQUEST).put("price", 3)), rewards);
        assertFalse(catalogPayload(catalogOffer(catalogRequest(small, rewards), smallChange, cache))
                .has(PointsCatalogBlock.BLOCK));
    }

    @Test public void catalogRefusesDuplicatesWrongBasesAndUncommittedRestores() throws Exception {
        PointsCatalogBlock.Cache cache = new PointsCatalogBlock.Cache();
        JSONArray original = catalogItems(24);
        JSONObject rewards = new JSONObject();
        catalogOffer(page(), catalogProjection(original, rewards), cache);
        JSONArray changed = new JSONArray(original.toString());
        changed.getJSONObject(7).put("price", 400);
        JSONObject request = catalogRequest(original, rewards);
        JSONObject next = catalogProjection(changed, rewards);
        Wire compact = catalogOffer(request, next, cache);
        JSONObject duplicate = catalogPayload(compact);
        JSONArray changes = duplicate.getJSONObject(PointsCatalogBlock.BLOCK).getJSONArray("changes");
        changes.put(changes.getJSONObject(0));
        assertThrows(JSONException.class, () -> PointsCatalogBlock.restore(duplicate, original, rewards));

        JSONObject foreign = catalogPayload(compact);
        foreign.getJSONObject(PointsCatalogBlock.BLOCK).put("basis", "f".repeat(64));
        Wire wrongBasis = new Wire(frame("points_projection", foreign));
        PointsPeer.Endpoint receiver = new Endpoint() {
            @Override public JSONObject outgoingPage() { return request; }
        };
        assertThrows(JSONException.class, () -> exchangeCatalog(receiver, wrongBasis, RemoteProtocol.Role.SUB, cache));
        assertOperationsOnly(wrongBasis);

        JSONObject wrongResult = catalogPayload(compact);
        wrongResult.getJSONObject(PointsCatalogBlock.BLOCK).put("head", "e".repeat(64));
        assertThrows(JSONException.class, () -> PointsCatalogBlock.restore(wrongResult, original, rewards));
        assertThrows(JSONException.class, () -> PointsCatalogBlock.restore(catalogPayload(compact), changed, rewards));

        Wire unnegotiated = new Wire(frame("points_projection", catalogPayload(compact)));
        assertThrows(SecurityException.class, () -> exchangeCatalog(receiver, unnegotiated, RemoteProtocol.Role.SUB, null));
        assertOperationsOnly(unnegotiated);

        Wire uncommitted = new Wire(frame("points_projection", catalogPayload(compact)));
        assertThrows(IOException.class, () -> exchangeCatalog(new Endpoint() {
            @Override public JSONObject outgoingPage() { return request; }
            @Override public boolean acceptProjection(JSONObject projection) throws Exception {
                PointsCatalogBlock.restore(projection, original, rewards);
                throw new IOException("Synthetic projection commit failure");
            }
        }, uncommitted, RemoteProtocol.Role.SUB, cache));
        assertOperationsOnly(uncommitted);
        acceptCatalog(request, compact, original, rewards, next, cache);
    }

    private static Wire acceptCatalog(JSONObject request, Wire offer, JSONArray original, JSONObject rewards,
            JSONObject expected, PointsCatalogBlock.Cache cache) throws Exception {
        Wire wire = new Wire(frame("points_projection", catalogPayload(offer)));
        assertFalse(exchangeCatalog(new Endpoint() {
            @Override public JSONObject outgoingPage() { return request; }
            @Override public boolean acceptProjection(JSONObject projection) throws Exception {
                if (projection.has(PointsCatalogBlock.BLOCK)) PointsCatalogBlock.restore(projection, original, rewards);
                assertEquals(RemoteProtocol.canonical(expected), RemoteProtocol.canonical(projection));
                return false;
            }
        }, wire, RemoteProtocol.Role.SUB, cache));
        ByteArrayInputStream sent = wire.sent();
        assertEquals("points_operations", RemoteProtocol.read(sent).getString("type"));
        assertEquals("points_complete", RemoteProtocol.read(sent).getString("type"));
        return wire;
    }

    private static JSONObject catalogPayload(Wire offer) throws IOException, JSONException {
        return RemoteProtocol.read(offer.sent()).getJSONObject("payload");
    }

    private static Wire catalogOffer(JSONObject request, JSONObject projection, PointsCatalogBlock.Cache cache)
            throws Exception {
        Wire wire = new Wire(frame("points_operations", request), frame("points_complete", more(false)));
        assertFalse(exchangeCatalog(author(projection), wire, RemoteProtocol.Role.DOM, cache));
        return wire;
    }

    private static PointsPeer.Endpoint author(JSONObject projection) {
        return new Endpoint() {
            @Override public JSONObject acceptPage(JSONObject page) { return projection; }
        };
    }

    private static boolean exchangeCatalog(PointsPeer.Endpoint endpoint, Wire wire, RemoteProtocol.Role role,
            PointsCatalogBlock.Cache cache) throws Exception {
        return PointsPeer.exchange(endpoint, wire, PEER, GENERATION, role,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10), ACTIVE, false, cache, true);
    }

    private static JSONObject catalogRequest(JSONArray items, JSONObject rewards, String... ids) throws JSONException {
        return page(ids).put("more", false).put("historyThrough", 10)
                .put("apps", new JSONObject().put("com.example.reading", "Reading"))
                .put("features", new JSONObject().put("limits", "Time limits"))
                .put("sessionPauses", true).put(PointsCatalogBlock.HEAD, PointsCatalogBlock.head(items, rewards));
    }

    private static JSONObject catalogProjection(JSONArray items, JSONObject rewards) throws JSONException {
        JSONObject result = settledProjection().put("taskRewards", rewards);
        result.getJSONObject("ledger").put("items", items);
        return result;
    }

    private static JSONArray catalogItems(int count) throws JSONException {
        Random ids = new Random(41);
        JSONArray items = new JSONArray();
        for (int i = 0; i < count; i++) {
            String id = new UUID(ids.nextLong(), ids.nextLong()).toString();
            String description = "Synthetic shop item " + i + " " + new UUID(ids.nextLong(), ids.nextLong());
            items.put(PointsLedger.itemJson(new PointsRepository.Item(id, "Shop item " + i, description, 10 + i,
                    "gift", PointsRepository.Effect.CUSTOM, java.util.List.of(), 0, true)));
        }
        return items;
    }

    private static void assertFullProjection(JSONObject page, JSONObject projection) throws Exception {
        Wire wire = new Wire(frame("points_operations", page), frame("points_complete", more(false)));
        assertFalse(exchange(new Endpoint() {
            @Override public JSONObject acceptPage(JSONObject received) { return projection; }
        }, wire, RemoteProtocol.Role.DOM, PEER, ACTIVE, true));
        assertEquals(RemoteProtocol.canonical(projection),
                RemoteProtocol.canonical(RemoteProtocol.read(wire.sent()).getJSONObject("payload")));
    }

    private static void assertOperationsOnly(Wire wire) throws Exception {
        ByteArrayInputStream sent = wire.sent();
        assertEquals("points_operations", RemoteProtocol.read(sent).getString("type"));
        assertEquals(0, sent.available());
    }

    private static JSONObject settledProjection() throws JSONException {
        return projection().put("historyFrom", 10).put("historyPage", new JSONArray())
                .put("historyMore", false).put("ledger", new JSONObject().put("total", 10));
    }

    private static boolean exchange(PointsPeer.Endpoint endpoint, Wire wire, RemoteProtocol.Role role,
            String peer, Runnable requireActive) throws Exception {
        return exchange(endpoint, wire, role, peer, requireActive, false);
    }

    private static boolean exchange(PointsPeer.Endpoint endpoint, Wire wire, RemoteProtocol.Role role,
            String peer, Runnable requireActive, boolean projectionDelta) throws Exception {
        return PointsPeer.exchange(endpoint, wire, peer, GENERATION, role,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10), requireActive, projectionDelta);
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
