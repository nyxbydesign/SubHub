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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

public final class PointsShopIconPeerTest {
    private static final String PEER = "a".repeat(64);
    private static final String GENERATION = "current-pairing-generation";
    private static final Runnable ACTIVE = () -> {};
    private static final Predicate<String> VALID_FIXTURE = text -> text.startsWith("fixture-");

    @Test public void onlyMissingDigestsTradeInPagesAndDuplicateIconsShareOneAsset() throws Exception {
        List<String> ids = new ArrayList<>();
        PointsShopIcons offered = PointsShopIcons.EMPTY;
        for (int i = 0; i < 6; i++) {
            String id = UUID.randomUUID().toString();
            ids.add(id);
            offered = offered.set(id, "fixture-" + Math.min(i, 4));
        }
        var stored = new AtomicReference<>("");
        assertTrue(receive(offered, stored, ACTIVE, VALID_FIXTURE));
        assertFalse(stored.get().isEmpty());
        assertFalse(offered.head().equals(PointsShopIcons.packedHead(stored.get())));
        assertFalse(receive(offered, stored, ACTIVE, VALID_FIXTURE));
        PointsShopIcons received = PointsShopIcons.unpack(stored.get());
        assertEquals(offered.head(), received.head());
        assertEquals("fixture-4", received.previews(Set.of(ids.get(5))).get(ids.get(5)));
        assertEquals(6, received.previews(Set.copyOf(ids)).size());
        assertEquals(0, received.wanted(PointsShopIcons.readManifest(offered.manifest())).size());
        assertEquals(5, new JSONObject(stored.get().substring(65)).getJSONObject("images").length());

        String old = stored.get();
        assertFalse(receive(offered, stored, ACTIVE, VALID_FIXTURE));
        assertEquals(old, stored.get());
    }

    @Test public void iconRemovalUsesNoImageBytesAndDoesNotShowAnArchivedItem() throws Exception {
        String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString();
        PointsShopIcons original = PointsShopIcons.EMPTY.set(a, "fixture-red").set(b, "fixture-blue");
        PointsShopIcons edited = original.set(a, "");
        var stored = new AtomicReference<>(original.pack());
        assertEquals(Map.of(b, "fixture-blue"), original.previews(Set.of(b)));
        assertFalse(receive(edited, stored, ACTIVE, VALID_FIXTURE));
        assertEquals(Map.of(b, "fixture-blue"), PointsShopIcons.unpack(stored.get()).previews(Set.of(a, b)));
        assertFalse(receive(PointsShopIcons.EMPTY, stored, ACTIVE, VALID_FIXTURE));
        assertEquals("", stored.get());
    }

    @Test public void malformedBytesWrongGenerationAndRevocationCannotCommit() throws Exception {
        PointsShopIcons source = PointsShopIcons.EMPTY.set(UUID.randomUUID().toString(), "fixture-asset");
        List<String> wanted = PointsShopIcons.EMPTY.wanted(PointsShopIcons.readManifest(source.manifest()));
        JSONObject wrong = new JSONObject().put(wanted.get(0), "fixture-tampered");
        Wire malformed = new Wire(frame("points_shop_icons", source.manifest()), frame("points_shop_icons_page", wrong));
        assertThrows(JSONException.class,
                () -> sync(malformed, RemoteProtocol.Role.SUB, "", ACTIVE, VALID_FIXTURE, PointsShopIconPeerTest::noReceipt));

        Wire unrelated = new Wire(frame("points_shop_icons", source.manifest()).put("generation", "retired"));
        assertThrows(SecurityException.class,
                () -> sync(unrelated, RemoteProtocol.Role.SUB, "", ACTIVE, VALID_FIXTURE, PointsShopIconPeerTest::noReceipt));

        var active = new AtomicBoolean(true);
        var stored = new AtomicReference<>("");
        assertThrows(SecurityException.class, () -> receive(source, stored, () -> {
            if (!active.get()) throw new SecurityException("Pairing revoked");
        }, image -> { active.set(false); return true; }));
        assertEquals("", stored.get());
    }

    @Test public void senderRejectsDuplicateUnknownOrOversizedRequests() throws Exception {
        PointsShopIcons source = PointsShopIcons.EMPTY.set(UUID.randomUUID().toString(), "fixture-asset");
        String known = PointsShopIcons.EMPTY.wanted(PointsShopIcons.readManifest(source.manifest())).get(0);
        for (List<String> requested : List.of(List.of(known, known), List.of("b".repeat(64)),
                List.of(known, known, known, known, known))) {
            Wire wire = new Wire(want(requested));
            assertThrows(JSONException.class, () -> sync(wire, RemoteProtocol.Role.DOM, source.pack(), ACTIVE,
                    VALID_FIXTURE, PointsShopIconPeerTest::noReceipt));
            ByteArrayInputStream sent = wire.sent();
            assertEquals("points_shop_icons", RemoteProtocol.read(sent).getString("type"));
            assertEquals(0, sent.available());
        }
    }

    private static boolean receive(PointsShopIcons source, AtomicReference<String> stored, Runnable active,
            Predicate<String> validator) throws Exception {
        List<String> missing = PointsShopIcons.unpack(stored.get()).wanted(PointsShopIcons.readManifest(source.manifest()));
        Wire dom = new Wire(want(missing));
        assertFalse(sync(dom, RemoteProtocol.Role.DOM, source.pack(), ACTIVE,
                VALID_FIXTURE, PointsShopIconPeerTest::noReceipt));
        ByteArrayInputStream frames = dom.sent();
        JSONObject manifest = RemoteProtocol.read(frames);
        JSONObject page = RemoteProtocol.read(frames);
        assertEquals(missing.size(), page.getJSONObject("payload").length());
        assertEquals(0, frames.available());
        Wire sub = new Wire(manifest, page);
        boolean more = sync(sub, RemoteProtocol.Role.SUB, stored.get(), active, validator, (previous, next) -> {
            assertEquals(previous, stored.get());
            stored.set(next);
        });
        JSONArray wanted = RemoteProtocol.read(sub.sent()).getJSONObject("payload").getJSONArray("digests");
        assertTrue(wanted.length() <= PointsShopIcons.MAX_PAGE);
        assertEquals(missing.size(), wanted.length());
        return more;
    }

    private static boolean sync(Wire wire, RemoteProtocol.Role role, String packed, Runnable active,
            Predicate<String> validator, PointsShopIconPeer.Receipt receipt) throws Exception {
        return PointsShopIconPeer.exchange(wire, PEER, GENERATION, role,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10), active, packed, validator, receipt);
    }

    private static void noReceipt(String previous, String next) { throw new AssertionError("Unexpected icon commit"); }

    private static JSONObject want(List<String> digests) throws JSONException {
        return frame("points_shop_icons_want", new JSONObject().put("digests", new JSONArray(digests)));
    }

    private static JSONObject frame(String type, JSONObject payload) throws JSONException {
        return new JSONObject().put("version", RemoteProtocol.VERSION).put("type", type)
                .put("generation", GENERATION).put("payload", payload);
    }

    private static final class Wire implements PeerTransport.Connection {
        private final ByteArrayInputStream input;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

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
