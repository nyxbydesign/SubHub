package com.subhub.app.tasks;

import android.content.Context;
import com.subhub.app.remote.*;
import com.subhub.app.security.SubFeaturePolicy;
import org.json.*;
import java.io.IOException;
import java.util.*;

/** Capability-negotiated task actions and private media share the authenticated pairing connection. */
public final class TaskPeer {
    private static final int MAX_WANTS = 16, MAX_CHUNKS = 64;
    private final TaskRuntime runtime;
    private final TaskRepository.Target target;
    private final PeerTransport.Connection connection;
    private final long deadline;
    private PeerSyncLane lane = PeerSyncLane.COMBINED;
    private Runnable mediaPending = () -> {};
    private TaskPeer(Context context, PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) {
        this(TaskRuntime.get(context), connection, peer, deadline);
    }
    private TaskPeer(TaskRuntime selected, PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) {
        runtime = Objects.requireNonNull(selected); target = new TaskRepository.Target(peer.identity + "_" + peer.generation, peer);
        this.connection = connection; this.deadline = deadline;
        if (!peer.identity.equals(connection.authenticatedPeerIdentity())) throw new SecurityException("Task peer mismatch");
    }
    public static boolean exchange(Context context, PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
        return new TaskPeer(context, connection, peer, deadline).exchange();
    }
    public static boolean exchange(Context context, PeerTransport.Connection connection, RemoteStore.Peer peer,
            long deadline, PeerSyncLane lane, Runnable mediaPending) throws Exception {
        TaskPeer session = new TaskPeer(context, connection, peer, deadline);
        session.lane = lane;
        session.mediaPending = mediaPending;
        return session.exchange();
    }
    private boolean exchange() throws Exception {
        if (lane.updates) runtime.sweep(target);
        TaskEngine projection = runtime.enabled(target) ? runtime.store.load(target.scope) : null;
        boolean localAllowed = projection != null && (!projection.hasCancellations()
                || "1".equals(runtime.authorityLock().metadata(target.peer.identity, target.peer.generation, "tasks_cancel_version", "0")));
        JSONObject status = frame("tasks_status").put("allowed", localAllowed)
                .put("received", localAllowed ? runtime.store.received(target.scope) : 0);
        JSONObject remote;
        boolean dom = target.peer.localRole == RemoteProtocol.Role.DOM;
        if (!dom && lane.updates && localAllowed) status.put("timezone", java.time.ZoneId.systemDefault().getId());
        if (dom) { send(status); remote = read("tasks_status"); }
        else { remote = read("tasks_status"); send(status); }
        boolean remoteAllowed = TaskJson.bool(remote, "allowed");
        if (dom && lane.updates) synchronized (runtime.authorityLock()) {
            runtime.requireActive(target);
            boolean previousAllowed = "true".equals(runtime.authorityLock().metadata(
                    target.peer.identity, target.peer.generation, "tasks_allowed", "false"));
            String previousZone = runtime.authorityLock().metadata(
                    target.peer.identity, target.peer.generation, "tasks_timezone", "");
            boolean previousZoneFresh;
            try {
                TaskTimezone.require(previousZone, Long.parseLong(runtime.authorityLock().metadata(
                        target.peer.identity, target.peer.generation, "tasks_timezone_received", "0")),
                        System.currentTimeMillis());
                previousZoneFresh = true;
            } catch (IllegalStateException | NumberFormatException unavailable) { previousZoneFresh = false; }
            runtime.authorityLock().taskConsentReceived(target.peer.identity, target.peer.generation, remoteAllowed);
            String zone = remote.optString("timezone", "");
            long received = 0;
            if (remoteAllowed) try {
                received = System.currentTimeMillis();
                TaskTimezone.require(zone, received, received);
            } catch (IllegalStateException invalid) { zone = ""; received = 0; }
            runtime.authorityLock().taskTimezoneReceived(target.peer.identity, target.peer.generation, zone, received);
            if (previousAllowed != remoteAllowed || !previousZone.equals(zone) || previousZoneFresh != (received > 0))
                runtime.store.changed();
        }
        boolean enabled = remoteAllowed && localAllowed && runtime.enabled(target);
        if (!enabled) return false; // Neither side reads, writes or acknowledges the private journal while disabled.
        long remoteThrough = RemoteProtocol.integer(remote, "received");
        boolean outgoing, incoming;
        if (dom) { outgoing = push(remoteThrough); incoming = pull(projection); }
        else { incoming = pull(projection); outgoing = push(remoteThrough); }
        if (lane.updates) synchronized (SubFeaturePolicy.LOCK) { check(); runtime.effects(target); }
        return outgoing || incoming;
    }
    private boolean push(long through) throws Exception {
        JSONArray actions;
        synchronized (SubFeaturePolicy.LOCK) {
            check();
            actions = lane.updates ? runtime.store.outgoing(target.scope, through) : new JSONArray();
        }
        if (lane.updates) send(frame("tasks_actions").put("actions", actions));
        if (lane == PeerSyncLane.INTERACTIVE && actions.length() == 0) return false;
        JSONObject receipt = read("tasks_receipt");
        long expected = actions.length() == 0 ? through : RemoteProtocol.integer(actions.getJSONObject(actions.length() - 1), "seq");
        if (RemoteProtocol.integer(receipt, "received") != expected) throw new SecurityException("Unmatched task receipt");
        // The next status repeats this receipt after reconnect, including a lost final acknowledgement.
        JSONArray wants = receipt.getJSONArray("assets");
        if (wants.length() > (lane.media ? MAX_WANTS : 0)) throw new IOException("Unexpected task attachments requested");
        if (!lane.media) return expected > through && runtime.store.hasOutgoingAfter(target.scope, expected);
        if (lane == PeerSyncLane.BULK && wants.length() == 0) return false;
        Map<String, TaskAttachment> references = wants.length() == 0 ? Map.of()
                : TaskMedia.published(runtime.store.load(target.scope), target.peer.localRole == RemoteProtocol.Role.DOM);
        Set<String> selected = new HashSet<>(); int chunks = 0;
        boolean assetsRemaining = false;
        for (int i = 0; i < wants.length(); i++) {
            JSONObject request = wants.getJSONObject(i);
            String hash = TaskJson.text(request, "hash", 64);
            TaskAttachment reference = references.get(hash);
            long offset = RemoteProtocol.integer(request, "offset");
            if (reference == null || !selected.add(hash) || RemoteProtocol.integer(request, "length") != reference.length
                    || offset < 0 || offset >= reference.length) throw new SecurityException("Unreferenced task media request");
            RemoteAssets assets = runtime.assets(target.scope);
            if (!assets.isComplete(hash)) continue;
            while (offset < reference.length && chunks < lane.chunkLimit(MAX_CHUNKS) && remaining() > 1500) {
                byte[] bytes;
                synchronized (SubFeaturePolicy.LOCK) { check(); bytes = assets.chunk(hash, offset); }
                check();
                connection.setReadTimeoutMillis(Math.min(10_000, remaining()));
                PeerMediaFrame.write(connection, frame("tasks_chunk").put("hash", hash).put("offset", offset),
                        bytes, lane == PeerSyncLane.BULK);
                offset += bytes.length;
                chunks++;
                if (lane != PeerSyncLane.BULK || PeerMediaFrame.checkpoint(chunks, offset, reference.length)) {
                    JSONObject ack = read("tasks_chunk_receipt");
                    if (!hash.equals(TaskJson.text(ack, "hash", 64)) || RemoteProtocol.integer(ack, "offset") != offset)
                        throw new SecurityException("Unmatched task attachment receipt");
                }
            }
            assetsRemaining |= offset < reference.length;
        }
        send(frame("tasks_assets_complete")); read("tasks_phase_complete");
        synchronized (SubFeaturePolicy.LOCK) {
            check();
            // A legacy receiver may have more attachments after a full request page.
            return (expected > through && runtime.store.hasOutgoingAfter(target.scope, expected))
                    || (chunks > 0 && (assetsRemaining || wants.length() == MAX_WANTS));
        }
    }
    private boolean pull(TaskEngine projection) throws Exception {
        JSONArray actions = lane.updates ? read("tasks_actions").getJSONArray("actions") : new JSONArray();
        if (lane == PeerSyncLane.INTERACTIVE) return pullInteractive(projection, actions);
        long before, through;
        Map<String, TaskAttachment> needs = new LinkedHashMap<>(); JSONArray wants = new JSONArray();
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (runtime.authorityLock()) {
                check();
                before = runtime.store.received(target.scope);
                through = lane.updates ? runtime.store.receive(target.scope, actions,
                        target.peer.localRole == RemoteProtocol.Role.SUB, target.peer.localRole == RemoteProtocol.Role.DOM) : before;
                for (TaskAttachment attachment : TaskMedia.published(runtime.store.load(target.scope),
                        target.peer.localRole == RemoteProtocol.Role.SUB).values()) {
                    if (needs.size() == MAX_WANTS) break;
                    RemoteAssets assets = runtime.assets(target.scope);
                    assets.reserve(attachment.hash, attachment.length);
                    if (assets.isComplete(attachment.hash)) continue;
                    long offset = assets.offset(attachment.hash);
                    // A process may have stopped after the last chunk, before finish().
                    if (offset == attachment.length) {
                        TaskMedia.requireHeader(assets.finish(attachment.hash), attachment.mime);
                        runtime.store.changed();
                        continue;
                    }
                    needs.put(attachment.hash, attachment);
                    wants.put(new JSONObject().put("hash", attachment.hash).put("length", attachment.length).put("offset", offset));
                }
            }
        }
        send(frame("tasks_receipt").put("received", through).put("assets", wants));
        if (lane == PeerSyncLane.BULK && needs.isEmpty()) return false;
        int chunks = 0, completed = 0;
        while (true) {
            JSONObject message = read(null);
            if ("tasks_assets_complete".equals(message.getString("type"))) break;
            if (!"tasks_chunk".equals(message.getString("type")) || ++chunks > lane.chunkLimit(MAX_CHUNKS)) throw new IOException("Invalid Tasks media phase");
            String hash = TaskJson.text(message, "hash", 64);
            TaskAttachment attachment = needs.get(hash);
            if (attachment == null) throw new SecurityException("Unrequested task attachment");
            byte[] bytes = PeerMediaFrame.read(connection, message, lane == PeerSyncLane.BULK);
            long offset;
            synchronized (SubFeaturePolicy.LOCK) {
                synchronized (runtime.authorityLock()) {
                    check(); RemoteAssets assets = runtime.assets(target.scope);
                    long actual = assets.offset(hash);
                    if (RemoteProtocol.integer(message, "offset") != actual) throw new IOException("Unexpected task media offset");
                    offset = assets.append(hash, actual, bytes);
                    if (offset == attachment.length) {
                        TaskMedia.requireHeader(assets.finish(hash), attachment.mime);
                        completed++;
                        runtime.store.changed();
                    }
                }
            }
            if (lane != PeerSyncLane.BULK || PeerMediaFrame.checkpoint(chunks, offset, attachment.length))
                send(frame("tasks_chunk_receipt").put("hash", hash).put("offset", offset));
        }
        send(frame("tasks_phase_complete"));
        // A full legacy page warrants one probe. An empty or replayed page cannot extend the burst.
        return (through > before && actions.length() == TaskStore.PAGE_SIZE)
                || (chunks > 0 && (completed < needs.size() || needs.size() == MAX_WANTS));
    }

    private boolean pullInteractive(TaskEngine projection, JSONArray actions) throws Exception {
        long before = 0;
        long through = 0;
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (runtime.authorityLock()) {
                check();
                if (actions.length() != 0) {
                    before = runtime.store.received(target.scope);
                    through = runtime.store.receive(target.scope, actions,
                            target.peer.localRole == RemoteProtocol.Role.SUB, target.peer.localRole == RemoteProtocol.Role.DOM);
                }
            }
        }
        // A receipt can survive a lost bulk request. Searching retained files must not hold either authority lock.
        if (through > before || missingPeerMedia(projection)) {
            synchronized (SubFeaturePolicy.LOCK) {
                synchronized (runtime.authorityLock()) {
                    check();
                    mediaPending.run();
                }
            }
        }
        if (actions.length() == 0) return false;
        send(frame("tasks_receipt").put("received", through).put("assets", new JSONArray()));
        return through > before && actions.length() == TaskStore.PAGE_SIZE;
    }

    private boolean missingPeerMedia(TaskEngine projection) throws Exception {
        var attachments = TaskMedia.published(projection,
                target.peer.localRole == RemoteProtocol.Role.SUB);
        if (attachments.isEmpty()) return false;
        try {
            RemoteAssets assets;
            synchronized (SubFeaturePolicy.LOCK) {
                synchronized (runtime.authorityLock()) {
                    check();
                    assets = runtime.assets(target.scope);
                }
            }
            for (TaskAttachment attachment : attachments.values()) {
                if (!assets.isComplete(attachment.hash)) return true;
            }
            return false;
        } catch (IOException unavailable) {
            // Let the bulk lane handle unavailable storage while metadata still syncs.
            return true;
        }
    }

    private void check() {
        runtime.requireActive(target);
        if (!runtime.enabled(target)) throw new SecurityException("Tasks disabled by Sub");
    }
    private JSONObject frame(String type) throws JSONException {
        return new JSONObject().put("version", 1).put("tasksVersion", 1).put("type", type).put("generation", target.peer.generation);
    }
    private void send(JSONObject value) throws Exception {
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (runtime.authorityLock()) {
                runtime.requireActive(target);
                if (!"tasks_status".equals(value.getString("type"))) check();
            }
        }
        connection.setReadTimeoutMillis(Math.min(10_000, remaining()));
        RemoteProtocol.write(connection.output(), value);
    }
    private JSONObject read(String type) throws Exception {
        runtime.requireActive(target); connection.setReadTimeoutMillis(Math.min(10_000, remaining()));
        JSONObject value = RemoteProtocol.read(connection.input());
        if (RemoteProtocol.integer(value, "version") != RemoteProtocol.VERSION
                || RemoteProtocol.integer(value, "tasksVersion") != 1 || !target.peer.generation.equals(value.getString("generation"))
                || (type != null && !type.equals(value.getString("type")))) throw new SecurityException("Invalid task peer frame");
        return value;
    }
    private long remaining() throws IOException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new IOException("Tasks sync deadline expired");
        return Math.max(1, nanos / 1_000_000);
    }
}
