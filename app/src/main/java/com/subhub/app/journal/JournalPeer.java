package com.subhub.app.journal;

import com.subhub.app.remote.PeerTransport;
import com.subhub.app.remote.PeerSyncLane;
import com.subhub.app.remote.PeerMediaFrame;
import com.subhub.app.remote.RemoteAssets;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.remote.SyncBlockRows;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** A separate negotiated duplex phase carries only explicitly shared Journal entries and media. */
public final class JournalPeer {
    private static final int MAX_WANTS = 16, MAX_CHUNKS = 64;
    private static final SyncBlockRows CHANGE_ROWS = new SyncBlockRows("seq", "change");
    private final JournalRuntime runtime;
    private final RemoteStore.Peer peer;
    private final PeerTransport.Connection connection;
    private final long deadline;
    private final String scope;
    private boolean titles;
    private boolean syncBlocks;
    private PeerSyncLane lane = PeerSyncLane.COMBINED;
    private Runnable mediaPending = () -> {};

    private JournalPeer(JournalRuntime runtime, PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) {
        this.runtime = runtime; this.connection = connection; this.peer = peer; this.deadline = deadline;
        scope = JournalRuntime.scope(peer);
    }

    public static boolean exchange(JournalRuntime runtime, PeerTransport.Connection connection,
            RemoteStore.Peer peer, long deadline) throws Exception {
        return new JournalPeer(runtime, connection, peer, deadline).exchange();
    }

    public static boolean exchange(JournalRuntime runtime, PeerTransport.Connection connection,
            RemoteStore.Peer peer, long deadline, PeerSyncLane lane, Runnable mediaPending) throws Exception {
        return exchange(runtime, connection, peer, deadline, lane, mediaPending, false);
    }

    public static boolean exchange(JournalRuntime runtime, PeerTransport.Connection connection,
            RemoteStore.Peer peer, long deadline, PeerSyncLane lane, Runnable mediaPending,
            boolean syncBlocks) throws Exception {
        JournalPeer session = new JournalPeer(runtime, connection, peer, deadline);
        session.lane = lane;
        session.mediaPending = mediaPending;
        session.syncBlocks = syncBlocks && lane == PeerSyncLane.INTERACTIVE;
        return session.exchange();
    }

    private boolean exchange() throws Exception {
        boolean dom = peer.localRole == RemoteProtocol.Role.DOM;
        long localThrough, outgoingThrough;
        synchronized (runtime.authority) {
            check();
            titles = "1".equals(runtime.authority.metadata(peer.identity, peer.generation, "journal_titles_version", "0"));
            localThrough = runtime.entries.received(scope);
            outgoingThrough = syncBlocks ? runtime.entries.outgoingThrough(scope) : 0;
        }
        JSONObject status = frame("journal_status").put("received", localThrough);
        if (syncBlocks) status.put("outgoing", outgoingThrough);
        JSONObject remote;
        if (dom) { send(status); remote = read("journal_status"); }
        else { remote = read("journal_status"); send(status); }
        long after = RemoteProtocol.integer(remote, "received");
        long remoteOutgoing = syncBlocks ? RemoteProtocol.integer(remote, "outgoing") : 0;
        if (remoteOutgoing < 0) throw new SecurityException("Invalid journal outgoing checkpoint");
        // A later audience change can replace a row above the sample while both statuses are in flight.
        boolean skipPush = syncBlocks && outgoingThrough <= after;
        boolean skipPull = syncBlocks && remoteOutgoing <= localThrough;
        boolean outgoing, incoming;
        if (dom) { outgoing = push(after, skipPush); incoming = pull(skipPull); }
        else { incoming = pull(skipPull); outgoing = push(after, skipPush); }
        return outgoing || incoming;
    }

    private boolean push(long after, boolean skipPage) throws Exception {
        JSONArray changes;
        synchronized (runtime.authority) {
            check();
            changes = lane.updates ? runtime.entries.outgoing(scope, after, !skipPage) : new JSONArray();
            if (skipPage) return runtime.entries.hasOutgoingAfter(scope, after);
            if (lane.updates) changes = projectedChanges(changes, titles);
        }
        if (lane.updates) {
            JSONObject full = frame("journal_changes").put("changes", changes);
            JSONArray packed = syncBlocks ? CHANGE_ROWS.encode(changes) : null;
            if (packed == null) send(full);
            else {
                byte[] encoded = SyncBlockRows.encodeSmallerInteractive(full, frame("journal_changes").put("rows", packed));
                prepareIo();
                var output = connection.output();
                output.write(encoded);
                output.flush();
            }
        }
        if (lane == PeerSyncLane.INTERACTIVE && changes.length() == 0) return false;
        JSONObject receipt = read("journal_receipt");
        long through = changes.length() == 0 ? after : RemoteProtocol.integer(changes.getJSONObject(changes.length() - 1), "seq");
        if (RemoteProtocol.integer(receipt, "received") != through) throw new SecurityException("Unmatched journal receipt");
        JSONArray wants = receipt.getJSONArray("assets");
        if (wants.length() > (lane.media ? MAX_WANTS : 0)) throw new IOException("Unexpected journal asset requests");
        if (!lane.media) return through > after && runtime.entries.hasOutgoingAfter(scope, through);
        if (lane == PeerSyncLane.BULK && wants.length() == 0) return false;
        Set<String> selected = new HashSet<>(); int chunks = 0;
        boolean assetsRemaining = false;
        for (int i = 0; i < wants.length(); i++) {
            JSONObject request = wants.getJSONObject(i);
            JournalEntry.keys(request, Set.of("hash", "length", "offset"));
            String hash = JournalEntry.text(request, "hash");
            long offset = RemoteProtocol.integer(request, "offset"), length = RemoteProtocol.integer(request, "length");
            synchronized (runtime.authority) {
                check();
                JournalAttachment reference = runtime.entries.attachment(peer.localRole == RemoteProtocol.Role.DOM,
                        scope, hash, true);
                if (reference == null || reference.length != length || !selected.add(hash) || offset < 0 || offset >= length)
                    throw new SecurityException("Unreferenced journal asset");
            }
            while (offset < length && chunks < lane.chunkLimit(MAX_CHUNKS) && deadline - System.nanoTime() > 1_500_000_000L) {
                byte[] bytes;
                synchronized (runtime.authority) {
                    check();
                    JournalAttachment reference = runtime.entries.attachment(peer.localRole == RemoteProtocol.Role.DOM,
                            scope, hash, true);
                    if (reference == null || reference.length != length) throw new SecurityException("Journal sharing changed");
                    bytes = runtime.ownAssets(peer).chunk(hash, offset);
                }
                prepareIo();
                PeerMediaFrame.write(connection, frame("journal_asset").put("hash", hash).put("offset", offset),
                        bytes, lane == PeerSyncLane.BULK);
                offset += bytes.length; chunks++;
            }
            assetsRemaining |= offset < length;
        }
        send(frame("journal_assets_end"));
        synchronized (runtime.authority) {
            check();
            // The session uses this result only after the peer has finished reading and persisting this phase.
            // A full legacy request page can hide more attachments even when this page finished.
            return (through > after && runtime.entries.hasOutgoingAfter(scope, through))
                    || (chunks > 0 && (assetsRemaining || wants.length() == MAX_WANTS));
        }
    }

    static JSONArray projectedChanges(JSONArray rows, boolean titles) throws Exception {
        if (titles) return rows;
        JSONArray copy = new JSONArray(rows.toString());
        for (int i = 0; i < copy.length(); i++) {
            JSONObject change = copy.getJSONObject(i).getJSONObject("change");
            if (!change.getBoolean("deleted")) change.getJSONObject("entry").remove("title");
        }
        return copy;
    }

    private boolean pull(boolean skipPage) throws Exception {
        if (skipPage) return false;
        JSONArray changes = lane.updates ? readChanges() : new JSONArray();
        if (lane == PeerSyncLane.INTERACTIVE && changes.length() == 0) return false;
        JSONArray wants = new JSONArray(); Map<String, JournalAttachment> needed = new LinkedHashMap<>();
        long before, through;
        synchronized (runtime.authority) {
            check();
            before = runtime.entries.received(scope);
            through = lane.updates ? runtime.entries.receive(scope, changes) : before;
            if (!lane.media && through > before) mediaPending.run();
        }
        if (lane.media) collectMedia(needed, wants);
        send(frame("journal_receipt").put("received", through).put("assets", wants));
        if (!lane.media) return through > before && changes.length() == JournalStore.SYNC_PAGE;
        if (lane == PeerSyncLane.BULK && needed.isEmpty()) {
            pruneUnshared();
            return false;
        }
        int chunks = 0, completed = 0;
        while (true) {
            JSONObject message = read(null);
            if ("journal_assets_end".equals(message.getString("type"))) break;
            if (!"journal_asset".equals(message.getString("type")) || ++chunks > lane.chunkLimit(MAX_CHUNKS))
                throw new SecurityException("Invalid journal media phase");
            String hash = JournalEntry.text(message, "hash");
            if (!needed.containsKey(hash)) throw new SecurityException("Unrequested journal media");
            byte[] bytes = PeerMediaFrame.read(connection, message, lane == PeerSyncLane.BULK);
            synchronized (runtime.authority) {
                check();
                JournalAttachment current = runtime.entries.attachment(false, scope, hash, false);
                if (current == null || current.length != needed.get(hash).length)
                    throw new SecurityException("Journal sharing changed");
                RemoteAssets assets = runtime.assets(peer);
                long offset = RemoteProtocol.integer(message, "offset");
                if (offset != assets.offset(hash)) throw new SecurityException("Journal media offset mismatch");
                long complete = assets.append(hash, offset, bytes);
                if (complete == needed.get(hash).length) {
                    assets.finish(hash);
                    completed++;
                }
            }
        }
        pruneUnshared();
        return (through > before && changes.length() == JournalStore.SYNC_PAGE)
                || (chunks > 0 && (completed < needed.size() || needed.size() == MAX_WANTS));
    }

    private JSONArray readChanges() throws Exception {
        JSONObject page = read("journal_changes");
        if (!page.has("rows")) return page.getJSONArray("changes");
        JSONObject fullEnvelope = frame("journal_changes").put("role", peer.remoteRole().name()).put("changes", new JSONArray());
        int envelopeBytes = RemoteProtocol.canonical(fullEnvelope).getBytes(StandardCharsets.UTF_8).length - 2;
        return CHANGE_ROWS.decode(page.getJSONArray("rows"), JournalStore.SYNC_PAGE,
                RemoteProtocol.MAX_FRAME_BYTES - RemoteProtocol.UPDATE_PAGE_BYTES,
                RemoteProtocol.MAX_FRAME_BYTES - envelopeBytes);
    }

    private void pruneUnshared() throws Exception {
        synchronized (runtime.authority) {
            check();
            runtime.pruneRemote(peer);
        }
    }

    private void collectMedia(Map<String, JournalAttachment> needed, JSONArray wants) throws Exception {
        RemoteAssets assets = runtime.assets(peer);
        for (int offset = 0; offset < JournalStore.MAX_ENTRIES && needed.size() < MAX_WANTS; offset += JournalStore.PAGE_SIZE) {
            synchronized (runtime.authority) {
                check();
                List<JournalEntry> entries = runtime.entries.shared(scope, offset);
                for (int i = 0; i < Math.min(entries.size(), JournalStore.PAGE_SIZE) && needed.size() < MAX_WANTS; i++)
                    for (JournalAttachment file : entries.get(i).media()) {
                        if (needed.size() >= MAX_WANTS || needed.containsKey(file.hash)) continue;
                        assets.reserve(file.hash, file.length);
                        if (!assets.isComplete(file.hash) && assets.offset(file.hash) == file.length) assets.finish(file.hash);
                        if (!assets.isComplete(file.hash)) needed.put(file.hash, file);
                    }
                if (entries.size() <= JournalStore.PAGE_SIZE) break;
            }
        }
        for (JournalAttachment file : needed.values()) wants.put(new JSONObject().put("hash", file.hash)
                .put("length", file.length).put("offset", assets.offset(file.hash)));
    }

    private JSONObject frame(String type) throws Exception {
        return new JSONObject().put("version", RemoteProtocol.VERSION).put("type", type)
                .put("generation", peer.generation).put("role", peer.localRole.name());
    }
    private void check() throws Exception {
        if (System.nanoTime() >= deadline) throw new IOException("Journal session expired");
        if (!peer.identity.equals(connection.authenticatedPeerIdentity())) throw new SecurityException("Journal peer mismatch");
        runtime.requireActive(peer);
    }
    private void prepareIo() throws Exception {
        synchronized (runtime.authority) { check(); }
        connection.setReadTimeoutMillis((int) Math.max(1,
                Math.min(8000, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))));
    }
    private void send(JSONObject frame) throws Exception {
        prepareIo();
        RemoteProtocol.write(connection.output(), frame);
    }
    private JSONObject read(String type) throws Exception {
        synchronized (runtime.authority) { check(); }
        connection.setReadTimeoutMillis((int) Math.max(1, Math.min(8000, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))));
        JSONObject frame = RemoteProtocol.read(connection.input());
        synchronized (runtime.authority) {
            check();
            if (RemoteProtocol.integer(frame, "version") != RemoteProtocol.VERSION)
                throw new SecurityException("Unsupported journal protocol");
            String actual = JournalEntry.text(frame, "type");
            if (!peer.generation.equals(JournalEntry.text(frame, "generation")) || !peer.remoteRole().name().equals(JournalEntry.text(frame, "role"))
                    || type != null && !type.equals(actual)) throw new SecurityException("Journal frame mismatch");
            Set<String> fields = new HashSet<>(Set.of("version", "type", "generation", "role"));
            switch (actual) {
                case "journal_status":
                    fields.add("received");
                    if (syncBlocks) fields.add("outgoing");
                    break;
                case "journal_changes": fields.add(syncBlocks && frame.has("rows") ? "rows" : "changes"); break;
                case "journal_receipt": fields.addAll(Set.of("received", "assets")); break;
                case "journal_asset": fields.addAll(Set.of("hash", "offset", lane == PeerSyncLane.BULK ? "bytes" : "data")); break;
                case "journal_assets_end": break;
                default: throw new SecurityException("Unknown journal frame");
            }
            JournalEntry.keys(frame, fields);
        }
        return frame;
    }
}
