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
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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

    @Test public void checkpointedMediaRetriesOnlyMissingDigestsAndReusesBytesAcrossItemIds() throws Exception {
        String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString();
        PointsShopIcons source = PointsShopIcons.EMPTY.set(a, "fixture-red").set(b, "fixture-blue");
        Map<String, String> refs = PointsShopIcons.readManifest(source.manifest());
        List<String> wanted = PointsShopIcons.EMPTY.wanted(refs);
        Wire sender = new Wire(want(wanted));
        assertFalse(sync(sender, RemoteProtocol.Role.DOM, source.pack(), ACTIVE, VALID_FIXTURE,
                PointsShopIconPeerTest::noReceipt, true));
        ByteArrayInputStream sent = sender.sent();
        JSONObject manifest = RemoteProtocol.read(sent);
        JSONObject first = RemoteProtocol.read(sent);
        JSONObject second = RemoteProtocol.read(sent);
        assertEquals("points_shop_icon_image", first.getString("type"));
        assertEquals("points_shop_icon_image", second.getString("type"));
        JSONObject firstImage = first.getJSONObject("payload");
        JSONObject secondImage = second.getJSONObject("payload");
        assertEquals(1, firstImage.length());
        assertTrue(firstImage.has(wanted.get(0)));
        assertEquals(1, secondImage.length());
        assertTrue(secondImage.has(wanted.get(1)));
        assertEquals(0, sent.available());

        AtomicReference<String> stored = new AtomicReference<>("");
        PointsShopIconPeer.Receipt receipt = (expected, accepted) -> {
            assertEquals(expected, stored.get());
            stored.set(accepted);
        };
        Wire interrupted = new Wire(manifest, first);
        assertThrows(IOException.class, () -> sync(interrupted, RemoteProtocol.Role.SUB, "", ACTIVE, VALID_FIXTURE,
                receipt, true));
        String checkpoint = stored.get();
        assertEquals(List.of(wanted.get(1)), PointsShopIcons.unpack(checkpoint).wanted(refs));
        Wire retry = new Wire(manifest, second);
        assertFalse(sync(retry, RemoteProtocol.Role.SUB, checkpoint, ACTIVE, VALID_FIXTURE, receipt, true));
        assertEquals(wanted.get(1), RemoteProtocol.read(retry.sent()).getJSONObject("payload")
                .getJSONArray("digests").getString(0));
        assertEquals(source.head(), PointsShopIcons.packedHead(stored.get()));

        String alias = UUID.randomUUID().toString();
        PointsShopIcons edited = source.set(a, "").set(alias, "fixture-red");
        Wire remap = new Wire(frame("points_shop_icons", edited.manifest()));
        assertFalse(sync(remap, RemoteProtocol.Role.SUB, stored.get(), ACTIVE, VALID_FIXTURE, receipt, true));
        assertEquals(0, RemoteProtocol.read(remap.sent()).getJSONObject("payload").getJSONArray("digests").length());
        assertEquals(Map.of(alias, "fixture-red", b, "fixture-blue"),
                PointsShopIcons.unpack(stored.get()).previews(Set.of(a, b, alias)));
    }

    @Test public void interruptedReplacementKeepsOldPreviewAndCommitsVerifiedPrefixAndAlias() throws Exception {
        String first = UUID.randomUUID().toString(), second = UUID.randomUUID().toString();
        String removed = UUID.randomUUID().toString(), alias = UUID.randomUUID().toString();
        PointsShopIcons source = PointsShopIcons.EMPTY.set(first, "fixture-first")
                .set(second, "fixture-second").set(alias, "fixture-reused");
        Map<String, String> refs = PointsShopIcons.readManifest(source.manifest());
        PointsShopIcons previous = PointsShopIcons.EMPTY.set(removed, "fixture-reused");
        List<String> wanted = previous.wanted(refs);
        assertEquals(2, wanted.size());
        String survivor = refs.get(first).equals(wanted.get(1)) ? first : second;
        String verifiedItem = survivor.equals(first) ? second : first;
        previous = previous.set(survivor, "fixture-previous");
        AtomicReference<String> stored = new AtomicReference<>(previous.pack());
        AtomicInteger saves = new AtomicInteger();
        PointsShopIconPeer.Receipt receipt = (expected, accepted) -> {
            assertEquals(expected, stored.get());
            stored.set(accepted);
            saves.incrementAndGet();
        };
        JSONObject manifest = frame("points_shop_icons", source.manifest());
        Wire interrupted = new Wire(manifest, checkpointFrame(source, wanted.get(0)));
        assertThrows(EOFException.class, () -> sync(interrupted, RemoteProtocol.Role.SUB, stored.get(), ACTIVE,
                VALID_FIXTURE, receipt, true));

        assertEquals(1, saves.get());
        PointsShopIcons retained = PointsShopIcons.unpack(stored.get());
        Set<String> all = Set.of(first, second, removed, alias);
        assertEquals(Map.of(verifiedItem, source.previews(all).get(verifiedItem), survivor, "fixture-previous",
                alias, "fixture-reused"), retained.previews(all));
        assertEquals(List.of(wanted.get(1)), retained.wanted(refs));
        assertFalse(sync(new Wire(manifest, checkpointFrame(source, wanted.get(1))), RemoteProtocol.Role.SUB,
                stored.get(), ACTIVE, VALID_FIXTURE, receipt, true));
        assertEquals(2, saves.get());
        assertEquals(source.previews(all), PointsShopIcons.unpack(stored.get()).previews(all));
        assertFalse(stored.get().contains("fixture-previous"));
    }

    @Test public void fourVerifiedImagesUseOneCompareAndSave() throws Exception {
        PointsShopIcons source = PointsShopIcons.EMPTY;
        for (int i = 0; i < PointsShopIcons.MAX_PAGE; i++) {
            source = source.set(UUID.randomUUID().toString(), "fixture-" + i);
        }
        List<String> wanted = PointsShopIcons.EMPTY.wanted(PointsShopIcons.readManifest(source.manifest()));
        List<JSONObject> frames = new ArrayList<>();
        frames.add(frame("points_shop_icons", source.manifest()));
        for (String hash : wanted) frames.add(checkpointFrame(source, hash));
        AtomicInteger validated = new AtomicInteger();
        AtomicInteger saved = new AtomicInteger();
        String expectedHead = source.head();
        assertFalse(sync(new Wire(frames.toArray(JSONObject[]::new)), RemoteProtocol.Role.SUB, "", ACTIVE, image -> {
            validated.incrementAndGet();
            return VALID_FIXTURE.test(image);
        }, (expected, accepted) -> {
            assertEquals("", expected);
            assertEquals(PointsShopIcons.MAX_PAGE, validated.get());
            assertEquals(expectedHead, PointsShopIcons.packedHead(accepted));
            saved.incrementAndGet();
        }, true));
        assertEquals(1, saved.get());
    }

    @Test public void checkpointFailureDoesNotReplaceTheTransferFailureAndRevocationCannotSave() throws Exception {
        PointsShopIcons source = PointsShopIcons.EMPTY.set(UUID.randomUUID().toString(), "fixture-first")
                .set(UUID.randomUUID().toString(), "fixture-second");
        List<String> wanted = PointsShopIcons.EMPTY.wanted(PointsShopIcons.readManifest(source.manifest()));
        JSONObject manifest = frame("points_shop_icons", source.manifest());
        JSONObject first = checkpointFrame(source, wanted.get(0));
        IOException persistenceFailure = new IOException("Fixture storage failure");
        EOFException disconnected = assertThrows(EOFException.class,
                () -> sync(new Wire(manifest, first), RemoteProtocol.Role.SUB, "", ACTIVE, VALID_FIXTURE,
                        (expected, accepted) -> { throw persistenceFailure; }, true));
        assertEquals(List.of(persistenceFailure), List.of(disconnected.getSuppressed()));

        AtomicBoolean active = new AtomicBoolean(true);
        assertThrows(SecurityException.class,
                () -> sync(new Wire(manifest, first), RemoteProtocol.Role.SUB, "", () -> {
                    if (!active.get()) throw new SecurityException("Pairing revoked");
                }, image -> {
                    active.set(false);
                    return true;
                }, PointsShopIconPeerTest::noReceipt, true));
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
        return sync(wire, role, packed, active, validator, receipt, false);
    }

    private static boolean sync(Wire wire, RemoteProtocol.Role role, String packed, Runnable active,
            Predicate<String> validator, PointsShopIconPeer.Receipt receipt, boolean checkpointImages) throws Exception {
        return PointsShopIconPeer.exchange(wire, PEER, GENERATION, role,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10), active, packed, validator, receipt, checkpointImages);
    }

    private static void noReceipt(String previous, String next) { throw new AssertionError("Unexpected icon commit"); }

    private static JSONObject want(List<String> digests) throws JSONException {
        return frame("points_shop_icons_want", new JSONObject().put("digests", new JSONArray(digests)));
    }

    private static JSONObject checkpointFrame(PointsShopIcons source, String digest) throws JSONException {
        return frame("points_shop_icon_image", source.page(new JSONArray(List.of(digest))));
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
