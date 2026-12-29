package com.subhub.app.journal;

import static org.junit.Assert.*;
import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.people.PersonId;
import com.subhub.app.remote.IrohPeerTransport;
import com.subhub.app.remote.PairingInvite;
import com.subhub.app.remote.PeerTransport;
import com.subhub.app.remote.PeerSyncLane;
import com.subhub.app.remote.RemoteAssets;
import com.subhub.app.remote.RemotePersonRepository;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteSession;
import com.subhub.app.remote.RemoteStore;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class JournalPeerAndroidTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private PeerTransport dt, st;
    private RemoteStore dom, sub;
    private JournalRuntime dr, sr;
    private RemoteStore.Peer dp, sp;
    private File root;
    private String dn, sn, dj, sj, generation;
    private ExecutorService serving;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger completions = new AtomicInteger();
    @Before public void setup() throws Exception {
        String suffix = UUID.randomUUID().toString();
        dn = "journal-dom-peer-" + suffix; sn = "journal-sub-peer-" + suffix;
        dj = "journal-dom-data-" + suffix; sj = "journal-sub-data-" + suffix;
        root = new File(context.getCacheDir(), "journal-peer-" + suffix); assertTrue(root.mkdir());
        dom = new RemoteStore(context, dn); sub = new RemoteStore(context, sn);
        dt = IrohPeerTransport.open(context, seed(), new String[0], 10_000);
        st = IrohPeerTransport.open(context, seed(), new String[0], 10_000);
        dr = new JournalRuntime(context, dom, dj, new File(root, "dom"));
        sr = new JournalRuntime(context, sub, sj, new File(root, "sub"));
        pair(); serving = Executors.newSingleThreadExecutor();
    }
    private static byte[] seed() { byte[] seed = new byte[32]; new SecureRandom().nextBytes(seed); return seed; }
    private void pair() throws Exception {
        PairingInvite invite = PairingInvite.create(dt.localIdentity(), dt.inviteRoute(), System.currentTimeMillis());
        generation = invite.id;
        dom.getWritableDatabase().execSQL("INSERT INTO peers(peer,generation,name,local_role,state,route) VALUES(?,?,?,'DOM','ACTIVE',?)",
                new Object[]{st.localIdentity(), generation, "Synthetic Sub", st.inviteRoute()});
        sub.getWritableDatabase().execSQL("INSERT INTO peers(peer,generation,name,local_role,state,route) VALUES(?,?,?,'SUB','ACTIVE',?)",
                new Object[]{dt.localIdentity(), generation, "Synthetic Dom", dt.inviteRoute()});
        dp = dom.peer(st.localIdentity(), generation); sp = sub.peer(dt.localIdentity(), generation);
    }
    private static JournalEntry entry(String text, JournalAttachment attachment) {
        return new JournalEntry(UUID.randomUUID().toString().replace("-", ""), 100, 101, text, null,
                attachment == null ? List.of() : List.of(attachment));
    }
    private JournalAttachment media(long length) throws Exception { return media(length, dr, dp); }
    private JournalAttachment media(long length, JournalRuntime sender, RemoteStore.Peer peer) throws Exception {
        File source = new File(root, "source.bin"); Random random = new Random(42);
        try (FileOutputStream output = new FileOutputStream(source)) {
            byte[] buffer = new byte[8192]; long left = length;
            while (left > 0) { random.nextBytes(buffer); int count = (int) Math.min(left, buffer.length); output.write(buffer, 0, count); left -= count; }
        }
        String hash = RemoteAssets.digest(source); RemoteAssets assets = sender.ownAssets(peer); assets.reserve(hash, length);
        try (RandomAccessFile input = new RandomAccessFile(source, "r")) {
            long offset = 0;
            while (offset < length) { byte[] buffer = new byte[(int) Math.min(RemoteAssets.CHUNK_BYTES, length - offset)];
                input.readFully(buffer); offset = assets.append(hash, offset, buffer); }
        }
        assets.finish(hash); return new JournalAttachment(hash, "Synthetic.bin", "application/octet-stream", length);
    }
    private RemoteSession.Hooks hooks(JournalRuntime runtime, boolean supported) throws Exception {
        return hooks(runtime, supported, true, false);
    }
    private RemoteSession.Hooks hooks(JournalRuntime runtime, boolean supported, boolean titles, boolean strictLegacy) throws Exception {
        return hooks(runtime, supported, titles, strictLegacy, true);
    }
    private RemoteSession.Hooks hooks(JournalRuntime runtime, boolean supported, boolean titles, boolean strictLegacy,
            boolean reportContinuation) throws Exception {
        RemoteAssets empty = new RemoteAssets(new File(root, runtime == dr ? "empty-dom" : "empty-sub"));
        return new RemoteSession.Hooks() {
            public int profileVersion() { return 1; }
            public int profileDetailsVersion() { return 1; }
            public JSONObject profile(RemoteStore.Peer peer, boolean details) throws Exception {
                return com.subhub.app.remote.RemoteProfiles.encode(new com.subhub.app.people.ProfileData(
                        peer.localRole == RemoteProtocol.Role.DOM ? "Fixture Dom" : "Fixture Sub", "", "", "Self-entered", 32), peer.localRole, details);
            }
            public int journalVersion() { return supported ? 1 : 0; }
            public int journalTitlesVersion() { return titles ? 1 : 0; }
            public void journalTitlesUpgraded(RemoteStore.Peer peer) throws Exception {
                runtime.requireActive(peer);
                runtime.entries.republishTitles(peer.localRole == RemoteProtocol.Role.DOM, JournalRuntime.scope(peer));
            }
            public boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
                calls.incrementAndGet();
                if (!strictLegacy) {
                    boolean continuation = JournalPeer.exchange(runtime, connection, peer, deadline);
                    return reportContinuation && continuation;
                }
                legacySubJournal(connection, peer);
                return false;
            }
            public void prepare(RemoteStore.Peer peer) { }
            public void received(RemoteStore.Peer peer, RemoteProtocol.Stream stream) { }
            public List<RemoteSession.AssetNeed> missingAssets(RemoteStore.Peer peer) { return List.of(); }
            public RemoteAssets assets(RemoteStore.Peer peer) { return empty; }
            public void complete(RemoteStore.Peer peer) { completions.incrementAndGet(); }
        };
    }
    private boolean[] session(boolean supported) throws Exception {
        return session(supported, true, false);
    }
    private boolean[] session(boolean supported, boolean titles, boolean strictLegacy) throws Exception {
        RemoteSession.Hooks dh = hooks(dr, true), sh = hooks(sr, supported, titles, strictLegacy);
        Future<Boolean> receiver = serving.submit(() -> {
            try (PeerTransport.Connection connection = st.accept(10_000)) {
                JSONObject hello = RemoteProtocol.read(connection.input());
                assertEquals(dt.localIdentity(), connection.authenticatedPeerIdentity());
                return new RemoteSession(sub, st, sh).incoming(connection, hello, System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
            } catch (Exception failure) { throw new RuntimeException(failure); }
        });
        try (PeerTransport.Connection connection = dt.connect(st.localIdentity(), st.inviteRoute(), 10_000)) {
            boolean outbound = new RemoteSession(dom, dt, dh).outgoing(connection, dp, System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
            return new boolean[]{outbound, receiver.get(35, TimeUnit.SECONDS)};
        }
    }

    private boolean sendingWithLegacyReceiver(boolean domSends) throws Exception {
        PeerTransport source = domSends ? dt : st, destination = domSends ? st : dt;
        RemoteStore sourceStore = domSends ? dom : sub, destinationStore = domSends ? sub : dom;
        RemoteStore.Peer sender = domSends ? dp : sp;
        RemoteSession.Hooks sourceHooks = hooks(domSends ? dr : sr, true);
        RemoteSession.Hooks destinationHooks = hooks(domSends ? sr : dr, true, false, false, false);
        // Use loopback TCP for this receipt regression. The Iroh test below covers encrypted media transport.
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket client = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
             Socket server = listener.accept()) {
            PeerTransport.Connection send = socket(client, destination.localIdentity());
            PeerTransport.Connection receive = socket(server, source.localIdentity());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            Future<Boolean> remote = serving.submit(() -> new RemoteSession(destinationStore, destination, destinationHooks)
                    .incoming(receive, RemoteProtocol.read(receive.input()), deadline));
            boolean continuation = new RemoteSession(sourceStore, source, sourceHooks).outgoing(send, sender, deadline);
            assertFalse("The legacy receiver cannot request continuation", remote.get(35, TimeUnit.SECONDS));
            return continuation;
        }
    }

    private static PeerTransport.Connection socket(Socket socket, String remoteIdentity) {
        return socket(socket, remoteIdentity, null, () -> {});
    }

    private static PeerTransport.Connection socket(Socket socket, String remoteIdentity, List<String> frames, Runnable afterStatus) {
        return new PeerTransport.Connection() {
            public String authenticatedPeerIdentity() { return remoteIdentity; }
            public InputStream input() throws IOException { return socket.getInputStream(); }
            public OutputStream output() throws IOException {
                OutputStream wire = socket.getOutputStream();
                if (frames == null) return wire;
                return new ByteArrayOutputStream() {
                    @Override public void flush() throws IOException {
                        byte[] bytes = toByteArray();
                        reset();
                        JSONObject frame = RemoteProtocol.read(new ByteArrayInputStream(bytes));
                        String type = frame.optString("type");
                        frames.add(type + (frame.has("outgoing") || frame.has("rows") ? ":compact" : ""));
                        if ("journal_status".equals(type)) afterStatus.run();
                        wire.write(bytes);
                        wire.flush();
                    }
                };
            }
            public void setReadTimeoutMillis(long timeout) {
                try { socket.setSoTimeout((int) timeout); }
                catch (IOException failure) { throw new IllegalStateException(failure); }
            }
            public boolean isDirect() { return true; }
            public void close() throws IOException { socket.close(); }
        };
    }

    private JSONObject legacyFrame(String type, RemoteStore.Peer peer) throws Exception {
        return new JSONObject().put("version", RemoteProtocol.VERSION).put("type", type)
                .put("generation", peer.generation).put("role", peer.localRole.name());
    }
    /** Pre-title receiver validates the exact old entry fields before committing or acknowledging. */
    private void legacySubJournal(PeerTransport.Connection connection, RemoteStore.Peer peer) throws Exception {
        String scope = JournalRuntime.scope(peer);
        JSONObject status = RemoteProtocol.read(connection.input()); assertEquals("journal_status", status.getString("type"));
        RemoteProtocol.write(connection.output(), legacyFrame("journal_status", peer).put("received", sr.entries.received(scope)));
        JSONObject changes = RemoteProtocol.read(connection.input()); assertEquals("journal_changes", changes.getString("type"));
        org.json.JSONArray rows = changes.getJSONArray("changes");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject change = rows.getJSONObject(i).getJSONObject("change");
            if (!change.getBoolean("deleted")) JournalEntry.keys(change.getJSONObject("entry"),
                    Set.of("schema", "id", "created", "updated", "text", "audio", "attachments"));
        }
        long received = sr.entries.receive(scope, rows);
        RemoteProtocol.write(connection.output(), legacyFrame("journal_receipt", peer).put("received", received).put("assets", new org.json.JSONArray()));
        assertEquals("journal_assets_end", RemoteProtocol.read(connection.input()).getString("type"));
        org.json.JSONArray outgoing = sr.entries.outgoing(scope, RemoteProtocol.integer(status, "received"));
        RemoteProtocol.write(connection.output(), legacyFrame("journal_changes", peer).put("changes", outgoing));
        JSONObject receipt = RemoteProtocol.read(connection.input()); assertEquals("journal_receipt", receipt.getString("type"));
        assertEquals(0, receipt.getJSONArray("assets").length());
        RemoteProtocol.write(connection.output(), legacyFrame("journal_assets_end", peer));
    }

    @Test public void titledEntriesReachStrictLegacyThenUpgradeOnceWithoutSharingPrivateEntriesOrResettingCursors() throws Exception {
        JournalEntry original = entry("Body survives legacy delivery", null);
        JournalEntry titled = new JournalEntry(original.id, original.created, original.updated, "A shared title", original.text, null, List.of());
        JournalEntry privateEntry = new JournalEntry(UUID.randomUUID().toString().replace("-", ""), 100, 101, "Private title", "Private body", null, List.of());
        JournalEntry withdrawn = new JournalEntry(UUID.randomUUID().toString().replace("-", ""), 100, 101, "Withdrawn title", "Withdrawn body", null, List.of());
        dr.entries.save(true, titled, Set.of(JournalRuntime.scope(dp)));
        dr.entries.save(true, privateEntry, Set.of());
        dr.entries.save(true, withdrawn, Set.of(JournalRuntime.scope(dp)));
        session(true, false, true);
        assertEquals(2, completions.get());
        JournalEntry received = sr.entries.entry(false, JournalRuntime.scope(sp), titled.id);
        assertEquals("", received.title); assertEquals(titled.text, received.text);
        assertEquals(titled.title, dr.entries.entry(true, null, titled.id).title);
        long legacyCursor = sr.entries.received(JournalRuntime.scope(sp)); assertTrue(legacyCursor > 0);
        dr.entries.save(true, withdrawn, Set.of());
        JournalEntry fromSub = new JournalEntry(UUID.randomUUID().toString().replace("-", ""), 100, 101,
                "Sub reflection", "Sub body", null, List.of());
        sr.entries.save(false, fromSub, Set.of(JournalRuntime.scope(sp)));
        session(true, true, false);
        received = sr.entries.entry(false, JournalRuntime.scope(sp), titled.id);
        assertEquals(titled.title, received.title); assertEquals(titled.text, received.text);
        assertEquals(titled.updated, received.updated); assertEquals(titled.created, received.created);
        assertEquals(fromSub.title, dr.entries.entry(true, JournalRuntime.scope(dp), fromSub.id).title);
        long upgraded = sr.entries.received(JournalRuntime.scope(sp)); assertTrue(upgraded > legacyCursor);
        session(true, true, false);
        assertEquals(upgraded, sr.entries.received(JournalRuntime.scope(sp)));
        assertEquals(6, completions.get());
        assertNull(sr.entries.entry(false, JournalRuntime.scope(sp), privateEntry.id));
        assertNull(sr.entries.entry(false, JournalRuntime.scope(sp), withdrawn.id));
        assertEquals(Set.of(JournalRuntime.scope(dp)), dr.entries.audience(true, titled.id));
        assertEquals("1", dom.metadata(dp.identity, generation, "journal_titles_version", ""));
    }
    @Test public void realIrohNegotiationSkipsLegacyAndCarriesOnlyExplicitlySharedEntriesBidirectionally() throws Exception {
        JournalEntry privateEntry = entry("Private Dom entry", null), published = entry("Shared Dom entry", null), fromSub = entry("Shared Sub entry", null);
        dr.entries.save(true, privateEntry, Set.of()); dr.entries.save(true, published, Set.of(JournalRuntime.scope(dp)));
        sr.entries.save(false, fromSub, Set.of(JournalRuntime.scope(sp)));
        session(false); assertEquals(0, calls.get()); assertTrue(sr.entries.shared(JournalRuntime.scope(sp), 0).isEmpty());
        session(true); session(true);
        assertEquals(1, sr.entries.shared(JournalRuntime.scope(sp), 0).size());
        assertEquals(published.id, sr.entries.shared(JournalRuntime.scope(sp), 0).get(0).id);
        assertEquals(fromSub.id, dr.entries.shared(JournalRuntime.scope(dp), 0).get(0).id);
        assertNull(sr.entries.entry(false, JournalRuntime.scope(sp), privateEntry.id));
        assertEquals("1", dom.metadata(dp.identity, generation, "journal_version", ""));
        assertEquals(0, sub.mirror(sp.identity, generation, RemoteProtocol.Stream.EVENTS).size());
    }
    @Test public void journalContinuesAnIncomingLegacyPageAndStopsAtTheDurableHead() throws Exception {
        for (int i = 0; i < JournalStore.SYNC_PAGE + 1; i++)
            sr.entries.save(false, entry("Shared Sub entry " + i, null), Set.of(JournalRuntime.scope(sp)));

        assertArrayEquals(new boolean[]{true, false}, session(true, false, true));
        assertEquals(JournalStore.SYNC_PAGE, dr.entries.shared(JournalRuntime.scope(dp), 0).size());
        assertArrayEquals(new boolean[]{false, false}, session(true, false, true));
        assertEquals(JournalStore.SYNC_PAGE + 1, dr.entries.shared(JournalRuntime.scope(dp), 0).size());
        assertArrayEquals(new boolean[]{false, false}, session(true, false, true));
    }

    @Test public void senderContinuesMediaOnlyBacklogForALegacyReceiverInEitherDirection() throws Exception {
        for (boolean domSends : new boolean[]{true, false}) {
            JournalRuntime source = domSends ? dr : sr, destination = domSends ? sr : dr;
            RemoteStore.Peer sender = domSends ? dp : sp, receiver = domSends ? sp : dp;
            String sourceScope = JournalRuntime.scope(sender), destinationScope = JournalRuntime.scope(receiver);
            long pageBytes = 64L * RemoteAssets.CHUNK_BYTES;
            JournalAttachment file = media(pageBytes + 123, source, sender);
            JournalEntry entry = entry("Already acknowledged metadata", file);
            source.entries.save(domSends, entry, Set.of(sourceScope));
            long after = destination.entries.received(destinationScope);
            long head = destination.entries.receive(destinationScope, source.entries.outgoing(sourceScope, after));
            assertTrue(head > after);

            assertTrue(sendingWithLegacyReceiver(domSends));
            RemoteAssets assets = destination.assets(receiver);
            assertFalse(assets.isComplete(file.hash));
            assertEquals(pageBytes, assets.offset(file.hash));
            assertEquals(head, destination.entries.received(destinationScope));

            assertFalse(sendingWithLegacyReceiver(domSends));
            assertTrue(assets.isComplete(file.hash));
            assertEquals(file.hash, RemoteAssets.digest(assets.finish(file.hash)));
            assertEquals(head, destination.entries.received(destinationScope));
        }
    }

    @Test public void senderContinuesAfterAFullCompletedLegacyAssetPage() throws Exception {
        String sourceScope = JournalRuntime.scope(dp), destinationScope = JournalRuntime.scope(sp);
        int requestLimit = 16;
        List<JournalAttachment> files = new ArrayList<>();
        for (int i = 0; i <= requestLimit; i++) {
            JournalAttachment file = media(32L + i);
            files.add(file);
            dr.entries.save(true, entry("Shared attachment " + i, file), Set.of(sourceScope));
        }
        long first = sr.entries.receive(destinationScope, dr.entries.outgoing(sourceScope, 0));
        long head = sr.entries.receive(destinationScope, dr.entries.outgoing(sourceScope, first));
        assertEquals(requestLimit + 1, head);
        assertFalse(dr.entries.hasOutgoingAfter(sourceScope, head));

        RemoteAssets received = sr.assets(sp);
        assertTrue(sendingWithLegacyReceiver(true));
        int completed = 0;
        for (JournalAttachment file : files) if (received.isComplete(file.hash)) completed++;
        assertEquals(requestLimit, completed);
        assertFalse(sendingWithLegacyReceiver(true));
        for (JournalAttachment file : files) assertTrue(received.isComplete(file.hash));
        assertEquals(head, sr.entries.received(destinationScope));
        assertFalse(sendingWithLegacyReceiver(true));
    }

    @Test public void splitJournalResumesMediaAndPrunesWithdrawnAttachmentOnAnEmptyPass() throws Exception {
        JournalAttachment file = media(8L * RemoteAssets.CHUNK_BYTES + 123);
        JournalEntry entry = entry("Shared file", file);
        dr.entries.save(true, entry, Set.of(JournalRuntime.scope(dp)));
        journalLane(PeerSyncLane.INTERACTIVE);
        assertEquals(entry.id, sr.entries.shared(JournalRuntime.scope(sp), 0).get(0).id);
        assertFalse(sr.assets(sp).isComplete(file.hash));
        assertArrayEquals(new boolean[]{true, true}, journalLane(PeerSyncLane.BULK));
        assertEquals(8L * RemoteAssets.CHUNK_BYTES, sr.assets(sp).offset(file.hash));
        assertArrayEquals(new boolean[]{false, false}, journalLane(PeerSyncLane.BULK));
        assertEquals(file.hash, RemoteAssets.digest(sr.assets(sp).finish(file.hash)));
        dr.entries.save(true, entry, Set.of());
        journalLane(PeerSyncLane.INTERACTIVE);
        assertTrue(sr.entries.shared(JournalRuntime.scope(sp), 0).isEmpty());
        assertArrayEquals(new boolean[]{false, false}, journalLane(PeerSyncLane.BULK));
        assertFalse(sr.assets(sp).isComplete(file.hash));
        assertArrayEquals(new boolean[]{false, false}, journalLane(PeerSyncLane.INTERACTIVE));
    }

    private boolean[] journalLane(PeerSyncLane lane) throws Exception {
        return journalLane(lane, false, null, () -> {});
    }

    private boolean[] journalLane(PeerSyncLane lane, boolean syncBlocks, List<String> frames, Runnable afterDomStatus) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Socket domSocket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
                Socket subSocket = server.accept()) {
            Future<Boolean> remote = serving.submit(() -> JournalPeer.exchange(sr,
                    socket(subSocket, dt.localIdentity(), frames, () -> {}), sp, deadline, lane, () -> {}, syncBlocks));
            boolean outbound = JournalPeer.exchange(dr, socket(domSocket, st.localIdentity(), frames, afterDomStatus),
                    dp, deadline, lane, () -> {}, syncBlocks);
            return new boolean[]{outbound, remote.get(18, TimeUnit.SECONDS)};
        }
    }

    @Test public void compactJournalPagesKeepLateCoalescedWritesAndWithdrawalsAcrossReconnect() throws Exception {
        List<String> frames = Collections.synchronizedList(new ArrayList<>());
        String source = JournalRuntime.scope(dp), destination = JournalRuntime.scope(sp);
        JournalEntry original = entry("Shared body", null);
        assertArrayEquals(new boolean[]{true, false}, journalLane(PeerSyncLane.INTERACTIVE, true, frames, () -> {
            try {
                dr.entries.save(true, original, Set.of(source));
                dr.entries.save(true, new JournalEntry(original.id, original.created, original.updated + 1,
                        "Latest body", null, List.of()), Set.of(source));
            } catch (org.json.JSONException invalid) { throw new AssertionError(invalid); }
        }));
        assertEquals(List.of("journal_status:compact", "journal_status:compact"), frames);
        assertEquals(0, sr.entries.received(destination));

        frames.clear();
        assertArrayEquals(new boolean[]{false, false}, journalLane(PeerSyncLane.INTERACTIVE, true, frames, () -> {}));
        assertEquals(List.of("journal_status:compact", "journal_status:compact", "journal_changes:compact", "journal_receipt"), frames);
        assertEquals(2, sr.entries.received(destination));
        assertEquals("Latest body", sr.entries.entry(false, destination, original.id).text);

        dr.entries.save(true, original, Set.of());
        for (int i = 0; i < JournalStore.SYNC_PAGE; i++)
            dr.entries.save(true, entry("Shared journal entry " + i, null), Set.of(source));
        assertArrayEquals(new boolean[]{true, true}, journalLane(PeerSyncLane.INTERACTIVE, true, null, () -> {}));
        assertNull(sr.entries.entry(false, destination, original.id));
        sr.entries.close();
        sr = new JournalRuntime(context, sub, sj, new File(root, "sub"));
        assertArrayEquals(new boolean[]{false, false}, journalLane(PeerSyncLane.INTERACTIVE, true, null, () -> {}));
        assertEquals(3L + JournalStore.SYNC_PAGE, sr.entries.received(destination));
        assertEquals(JournalStore.SYNC_PAGE, sr.entries.shared(destination, 0).size());
        assertNull(sr.entries.entry(false, destination, original.id));

        frames.clear();
        assertArrayEquals(new boolean[]{false, false}, journalLane(PeerSyncLane.INTERACTIVE, true, frames, () -> {}));
        assertEquals(List.of("journal_status:compact", "journal_status:compact"), frames);
        frames.clear();
        assertArrayEquals(new boolean[]{false, false}, journalLane(PeerSyncLane.INTERACTIVE, false, frames, () -> {}));
        assertEquals(List.of("journal_status", "journal_status", "journal_changes", "journal_changes"), frames);
    }

    @Test public void journalSequenceIndexUpgradesExistingScopesWithoutChangingReceiptsOrWithdrawals() throws Exception {
        String source = JournalRuntime.scope(dp), destination = JournalRuntime.scope(sp);
        String otherScope = "b".repeat(64) + "_unrelated";
        JournalEntry withdrawn = entry("Originally shared", null), incoming = entry("Shared by the Sub", null);
        dr.entries.save(true, withdrawn, Set.of(source));
        assertEquals(1, sr.entries.receive(destination, dr.entries.outgoing(source, 0)));
        sr.entries.save(false, incoming, Set.of(destination));
        var receivedPage = sr.entries.outgoing(destination, 0);
        assertEquals(1, dr.entries.receive(source, receivedPage));
        dr.entries.save(true, withdrawn, Set.of());
        dr.entries.save(true, entry("Other generation", null), Set.of(otherScope));

        var fresh = dr.entries.getWritableDatabase();
        assertEquals(2, fresh.getVersion());
        assertTrue(usesOutgoingIndex(fresh, "SELECT MAX(seq) FROM outgoing WHERE scope=?", source));
        fresh.execSQL("DROP INDEX journal_outgoing_scope_seq");
        fresh.setVersion(1);
        assertFalse(usesOutgoingIndex(fresh, "SELECT MAX(seq) FROM outgoing WHERE scope=?", source));
        dr.entries.close();
        dr = new JournalRuntime(context, dom, dj, new File(root, "dom"));

        var upgraded = dr.entries.getReadableDatabase();
        assertEquals(2, upgraded.getVersion());
        assertTrue(usesOutgoingIndex(upgraded, "SELECT MAX(seq) FROM outgoing WHERE scope=?", source));
        assertTrue(usesOutgoingIndex(upgraded, "SELECT 1 FROM outgoing WHERE scope=? AND seq>? LIMIT 1", source, "2"));
        assertEquals(2, dr.entries.outgoingThrough(source));
        assertEquals(3, dr.entries.outgoingThrough(otherScope));
        assertTrue(dr.entries.hasOutgoingAfter(source, 1));
        assertFalse(dr.entries.hasOutgoingAfter(source, 2));
        assertThrows(SecurityException.class, () -> dr.entries.outgoing(source, 2));
        assertEquals(1, dr.entries.received(source));
        assertEquals(1, dr.entries.receive(source, receivedPage));
        assertEquals(incoming.id, dr.entries.entry(true, source, incoming.id).id);
        assertEquals(2, sr.entries.receive(destination, dr.entries.outgoing(source, 1)));
        assertNull(sr.entries.entry(false, destination, withdrawn.id));
    }

    private static boolean usesOutgoingIndex(android.database.sqlite.SQLiteDatabase db, String select, String... args) {
        try (var plan = db.rawQuery("EXPLAIN QUERY PLAN " + select, args)) {
            while (plan.moveToNext())
                if (plan.getString(3).contains("COVERING INDEX journal_outgoing_scope_seq")) return true;
        }
        return false;
    }

    @Test public void mediaResumesAcrossBoundedSessionsAndWithdrawalRemovesRemoteReferenceAndBytes() throws Exception {
        JournalAttachment file = media(64L * RemoteAssets.CHUNK_BYTES + 123);
        JournalEntry entry = entry("Shared file", file); dr.entries.save(true, entry, Set.of(JournalRuntime.scope(dp)));
        assertArrayEquals(new boolean[]{true, true}, session(true));
        assertFalse(sr.assets(sp).isComplete(file.hash)); assertEquals(64L * RemoteAssets.CHUNK_BYTES, sr.assets(sp).offset(file.hash));
        assertArrayEquals(new boolean[]{false, false}, session(true));
        assertTrue(sr.assets(sp).isComplete(file.hash)); assertEquals(file.hash, RemoteAssets.digest(sr.assets(sp).finish(file.hash)));
        dr.entries.save(true, entry, Set.of()); session(true);
        assertTrue(sr.entries.shared(JournalRuntime.scope(sp), 0).isEmpty());
        assertFalse(new File(root, "sub/" + JournalRuntime.scope(sp) + "/" + file.hash + ".blob").exists());
    }
    @Test public void completePartialFileIsVerifiedBeforeConstructingAResumeRequest() throws Exception {
        JournalAttachment file = media(1234); JournalEntry entry = entry("Shared file", file);
        dr.entries.save(true, entry, Set.of(JournalRuntime.scope(dp)));
        RemoteAssets source = dr.ownAssets(dp), destination = sr.assets(sp);
        destination.reserve(file.hash, file.length); destination.append(file.hash, 0, source.chunk(file.hash, 0));
        assertFalse(destination.isComplete(file.hash)); session(true); assertTrue(destination.isComplete(file.hash));
    }
    @Test public void revocationAndRepairCannotInheritPreviousJournalAudienceOrCachedView() throws Exception {
        JournalEntry entry = entry("Old generation only", null); dr.entries.save(true, entry, Set.of(JournalRuntime.scope(dp)));
        session(true); PersonId oldTarget = RemotePersonRepository.id(sp);
        dom.getWritableDatabase().execSQL("UPDATE peers SET state='REVOKED' WHERE generation=?", new Object[]{generation});
        sub.getWritableDatabase().execSQL("UPDATE peers SET state='REVOKED' WHERE generation=?", new Object[]{generation});
        assertThrows(SecurityException.class, () -> sr.peer(oldTarget, false));
        pair(); session(true);
        assertTrue(sr.entries.shared(JournalRuntime.scope(sp), 0).isEmpty());
        assertEquals(0, dr.entries.outgoing(JournalRuntime.scope(dp), 0).length());
    }
    @After public void cleanup() throws Exception {
        if (serving != null) serving.shutdownNow();
        if (dt != null) dt.close(); if (st != null) st.close();
        if (serving != null) serving.awaitTermination(5, TimeUnit.SECONDS);
        if (dr != null) dr.entries.close(); if (sr != null) sr.entries.close();
        if (dom != null) dom.close(); if (sub != null) sub.close();
        for (String database : new String[]{dn, sn, dj, sj}) if (database != null) context.deleteDatabase(database);
        if (root != null && root.exists()) {
            assertTrue(root.getCanonicalPath().startsWith(context.getCacheDir().getCanonicalPath() + File.separator));
            try (java.util.stream.Stream<java.nio.file.Path> paths = Files.walk(root.toPath())) {
                for (java.nio.file.Path path : paths.sorted(Comparator.reverseOrder()).toArray(java.nio.file.Path[]::new)) {
                    assertFalse(Files.isSymbolicLink(path)); Files.delete(path);
                }
            }
        }
    }
}
