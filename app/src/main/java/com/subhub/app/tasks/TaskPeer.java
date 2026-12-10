package com.subhub.app.tasks;

import android.content.Context;
import android.os.SystemClock;
import com.subhub.app.points.PointsPeer;
import com.subhub.app.remote.*;
import com.subhub.app.security.SubFeaturePolicy;
import org.json.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Capability-negotiated task actions and private media share the authenticated pairing connection. */
public final class TaskPeer {
    public static final int EDIT_VERSION = 1;
    public static final String EDIT_CAPABILITY = "tasks_edit_version";
    public static final int REVISION_VERSION = 1;
    public static final String REVISION_CAPABILITY = "tasks_revision_version";
    public static final int REFUSAL_COST_VERSION = 1;
    public static final String REFUSAL_COST_CAPABILITY = "tasks_refusal_cost_version";
    public static final int NO_DEADLINE_VERSION = 1;
    public static final String NO_DEADLINE_CAPABILITY = "tasks_no_deadline_version";
    public static final int LATE_SUBMISSION_VERSION = 1;
    public static final String LATE_SUBMISSION_CAPABILITY = "tasks_late_submission_version";
    private static final int MAX_WANTS = 16, MAX_CHUNKS = 64;
    private static final long EXTENDED_BULK_BYTES = RemoteAssets.MAX_ASSET_BYTES;
    private static final int EXTENDED_BULK_CHUNKS = (int) (EXTENDED_BULK_BYTES / RemoteAssets.CHUNK_BYTES) + MAX_WANTS;
    private static final long SEND_SLICE_NANOS = TimeUnit.SECONDS.toNanos(12);
    private static final long LEASE_TAIL_NANOS = TimeUnit.SECONDS.toNanos(8);
    private static final SyncBlockRows ACTION_ROWS = new SyncBlockRows("seq", "action");
    private final TaskRuntime runtime;
    private final TaskRepository.Target target;
    private final PeerTransport.Connection connection;
    private final long deadline;
    private PeerSyncLane lane = PeerSyncLane.COMBINED;
    private Runnable mediaPending = () -> {};
    private boolean extendedMediaBurst;
    private boolean syncBlocks;
    private boolean edits, refusalCosts, revisions, pointsRewards, noDeadline, lateSubmissions;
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
        return exchange(context, connection, peer, deadline, lane, mediaPending, false);
    }

    public static boolean exchange(Context context, PeerTransport.Connection connection, RemoteStore.Peer peer,
            long deadline, PeerSyncLane lane, Runnable mediaPending, boolean extendedMediaBurst) throws Exception {
        return exchange(context, connection, peer, deadline, lane, mediaPending, extendedMediaBurst, false);
    }

    public static boolean exchange(Context context, PeerTransport.Connection connection, RemoteStore.Peer peer,
            long deadline, PeerSyncLane lane, Runnable mediaPending, boolean extendedMediaBurst,
            boolean syncBlocks) throws Exception {
        TaskPeer session = new TaskPeer(context, connection, peer, deadline);
        session.lane = lane;
        session.mediaPending = mediaPending;
        session.extendedMediaBurst = extendedMediaBurst;
        session.syncBlocks = syncBlocks && lane == PeerSyncLane.INTERACTIVE;
        return session.exchange();
    }

    private int chunkLimit() {
        return extendedBulk() ? EXTENDED_BULK_CHUNKS : lane.chunkLimit(MAX_CHUNKS);
    }

    private boolean extendedBulk() { return lane == PeerSyncLane.BULK && extendedMediaBurst; }
    static boolean editsSupported(RemoteStore store, RemoteStore.Peer peer) {
        return Integer.toString(EDIT_VERSION).equals(store.metadata(peer.identity, peer.generation, EDIT_CAPABILITY, "0"));
    }

    public static boolean revisionsSupported(RemoteStore store, RemoteStore.Peer peer) {
        if (peer == null || peer.state != RemoteStore.State.ACTIVE) return false;
        synchronized (store) {
            if (!Integer.toString(REVISION_VERSION).equals(store.metadata(peer.identity, peer.generation, REVISION_CAPABILITY, "0"))
                    || !"1".equals(store.metadata(peer.identity, peer.generation, "tasks_version", "0"))
                    || !editsSupported(store, peer)) return false;
            RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
            return current != null && current.state == RemoteStore.State.ACTIVE && current.localRole == peer.localRole;
        }
    }

    public static boolean refusalCostsSupported(RemoteStore store, RemoteStore.Peer peer) {
        if (peer == null || peer.state != RemoteStore.State.ACTIVE) return false;
        synchronized (store) {
            if (!Integer.toString(REFUSAL_COST_VERSION).equals(store.metadata(peer.identity, peer.generation, REFUSAL_COST_CAPABILITY, "0"))
                    || !"1".equals(store.metadata(peer.identity, peer.generation, "tasks_version", "0"))
                    || !"1".equals(store.metadata(peer.identity, peer.generation, PointsPeer.CAPABILITY, "0"))) return false;
            RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
            return current != null && current.state == RemoteStore.State.ACTIVE && current.localRole == peer.localRole;
        }
    }

    public static boolean noDeadlineSupported(RemoteStore store, RemoteStore.Peer peer) {
        return authoringCapabilitySupported(store, peer, NO_DEADLINE_CAPABILITY, NO_DEADLINE_VERSION);
    }

    public static boolean lateSubmissionsSupported(RemoteStore store, RemoteStore.Peer peer) {
        return authoringCapabilitySupported(store, peer, LATE_SUBMISSION_CAPABILITY, LATE_SUBMISSION_VERSION);
    }

    private static boolean authoringCapabilitySupported(RemoteStore store, RemoteStore.Peer peer,
            String capability, int version) {
        if (peer == null || peer.state != RemoteStore.State.ACTIVE) return false;
        synchronized (store) {
            if (!Integer.toString(version).equals(store.metadata(peer.identity, peer.generation, capability, "0"))
                    || !"1".equals(store.metadata(peer.identity, peer.generation, "tasks_version", "0"))) return false;
            RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
            return current != null && current.state == RemoteStore.State.ACTIVE && current.localRole == peer.localRole;
        }
    }

    private boolean exchange() throws Exception {
        boolean dom = target.peer.localRole == RemoteProtocol.Role.DOM;
        JSONObject remote = syncBlocks && dom ? read("tasks_status") : null;
        if (remote != null && remote.has("outgoing"))
            throw new SecurityException("Task outgoing checkpoint precedes consent");
        if (lane.updates) runtime.sweep(target);
        TaskEngine projection = runtime.enabled(target) ? runtime.store.load(target.scope) : null;
        edits = editsSupported(runtime.authorityLock(), target.peer);
        refusalCosts = refusalCostsSupported(runtime.authorityLock(), target.peer);
        revisions = revisionsSupported(runtime.authorityLock(), target.peer);
        noDeadline = noDeadlineSupported(runtime.authorityLock(), target.peer);
        lateSubmissions = lateSubmissionsSupported(runtime.authorityLock(), target.peer);
        pointsRewards = "1".equals(runtime.authorityLock().metadata(target.peer.identity, target.peer.generation,
                PointsPeer.CAPABILITY, "0"));
        boolean localAllowed = projection != null && (!projection.hasCancellations()
                || "1".equals(runtime.authorityLock().metadata(target.peer.identity, target.peer.generation, "tasks_cancel_version", "0")))
                && (edits || !projection.hasEdits()) && (refusalCosts || !projection.hasPricedRefusals())
                && (revisions || !projection.hasRevisions()) && (pointsRewards || !projection.hasPublishedPositiveRewards())
                && (noDeadline || !projection.hasTermsWithoutDeadline())
                && (lateSubmissions || !projection.hasTermsAllowingLateSubmission());
        long localThrough = localAllowed ? runtime.store.received(target.scope) : 0;
        JSONObject status = frame("tasks_status").put("allowed", localAllowed).put("received", localThrough);
        long outgoingThrough = 0;
        if (!dom && lane.updates && localAllowed) status.put("timezone", java.time.ZoneId.systemDefault().getId());
        if (syncBlocks && dom) {
            // The Sub speaks first without exposing its queue. Only the consenting reply can announce work.
            if (localAllowed && TaskJson.bool(remote, "allowed")) {
                outgoingThrough = runtime.store.outgoingThrough(target.scope);
                status.put("outgoing", outgoingThrough);
            }
            send(status);
        } else if (dom || syncBlocks) {
            send(status);
            remote = read("tasks_status");
        } else {
            remote = read("tasks_status");
            send(status);
        }
        boolean remoteAllowed = TaskJson.bool(remote, "allowed");
        if (syncBlocks && !dom && remote.has("outgoing") && (!localAllowed || !remoteAllowed))
            throw new SecurityException("Task outgoing checkpoint precedes consent");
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
        if (!enabled) {
            runtime.mediaDemand.invalidateInventory(target.scope);
            return false; // Neither side reads, writes or acknowledges the private journal while disabled.
        }
        long remoteThrough = RemoteProtocol.integer(remote, "received");
        long remoteOutgoing = syncBlocks && !dom ? RemoteProtocol.integer(remote, "outgoing") : 0;
        if (remoteOutgoing < 0) throw new SecurityException("Invalid task outgoing checkpoint");
        // The authorized Dom sample may suppress its empty page. New actions stay queued for the next turn.
        boolean skipPush = syncBlocks && dom && outgoingThrough <= remoteThrough;
        boolean skipPull = syncBlocks && !dom && remoteOutgoing <= localThrough;
        boolean outgoing, incoming;
        if (dom) { outgoing = push(remoteThrough, skipPush); incoming = pull(projection, skipPull); }
        else { incoming = pull(projection, skipPull); outgoing = push(remoteThrough, skipPush); }
        if (lane.updates) synchronized (SubFeaturePolicy.LOCK) { check(); runtime.effects(target); }
        return outgoing || incoming;
    }
    private boolean push(long through, boolean skipPage) throws Exception {
        JSONArray actions;
        synchronized (SubFeaturePolicy.LOCK) {
            check();
            actions = lane.updates ? runtime.store.outgoing(target.scope, through, refusalCosts, !skipPage,
                    revisions, pointsRewards, noDeadline, lateSubmissions) : new JSONArray();
            if (skipPage) return runtime.store.hasOutgoingAfter(target.scope, through);
        }
        if (lane.updates) {
            JSONObject full = frame("tasks_actions").put("actions", actions);
            JSONArray packed = syncBlocks ? ACTION_ROWS.encode(actions) : null;
            if (packed == null) send(full);
            else {
                byte[] encoded = SyncBlockRows.encodeSmallerInteractive(full, frame("tasks_actions").put("rows", packed));
                prepareSend(false);
                var output = connection.output();
                output.write(encoded);
                output.flush();
            }
        }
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
        long sentBytes = 0;
        long sendUntil = Math.min(System.nanoTime() + SEND_SLICE_NANOS, deadline - LEASE_TAIL_NANOS);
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
            while (offset < reference.length && chunks < chunkLimit() && remaining() > 1500) {
                long nextBytes = Math.min(RemoteAssets.CHUNK_BYTES, reference.length - offset);
                if (extendedBulk() && (System.nanoTime() >= sendUntil || nextBytes > EXTENDED_BULK_BYTES - sentBytes)) break;
                byte[] bytes;
                synchronized (SubFeaturePolicy.LOCK) { check(); bytes = assets.chunk(hash, offset); }
                if (extendedBulk() && bytes.length != nextBytes) throw new IOException("Stored task attachment length changed");
                check();
                connection.setReadTimeoutMillis(Math.min(10_000, remaining()));
                PeerMediaFrame.write(connection, frame("tasks_chunk").put("hash", hash).put("offset", offset),
                        bytes, lane == PeerSyncLane.BULK);
                offset += bytes.length;
                sentBytes += bytes.length;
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
    private boolean pull(TaskEngine projection, boolean skipPage) throws Exception {
        JSONArray actions = lane.updates && !skipPage ? readActions() : new JSONArray();
        if (lane == PeerSyncLane.INTERACTIVE) return pullInteractive(projection, actions);
        ReceiveProgress receipt;
        String lastOrdinaryWant = null;
        var demand = lane == PeerSyncLane.BULK ? runtime.mediaDemand.select(target.scope, SystemClock.elapsedRealtime())
                : new TaskMediaDemand.Selection(List.of(), null);
        Map<String, TaskAttachment> needs = new LinkedHashMap<>();
        Map<String, Long> retained = new HashMap<>();
        JSONArray wants = new JSONArray();
        Map<String, TaskAttachment> published;
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (runtime.authorityLock()) {
                check();
                receipt = receivePage(actions);
                published = TaskMedia.published(runtime.store.load(target.scope),
                        target.peer.localRole == RemoteProtocol.Role.SUB);
            }
        }
        RemoteAssets assets = published.isEmpty() ? null : runtime.assets(target.scope);
        for (TaskAttachment attachment : requestOrder(published, demand)) {
            if (needs.size() == MAX_WANTS) break;
            long offset;
            try {
                if (assets.isComplete(attachment.hash)) continue;
                offset = assets.retainedOffset(attachment.hash, attachment.length);
                // A process may have stopped after the last chunk, before finish().
                if (offset == attachment.length) {
                    synchronized (SubFeaturePolicy.LOCK) {
                        synchronized (runtime.authorityLock()) {
                            check();
                            TaskMedia.requireHeader(assets.finish(attachment.hash), attachment.mime);
                            runtime.mediaDemand.complete(target.scope, attachment.hash);
                            runtime.store.changed();
                        }
                    }
                    continue;
                }
            } catch (IOException unavailable) {
                // One broken local entry cannot block unrelated downloads in this pairing.
                continue;
            }
            if (!demand.preferred().contains(attachment.hash)) lastOrdinaryWant = attachment.hash;
            needs.put(attachment.hash, attachment);
            retained.put(attachment.hash, offset);
            wants.put(new JSONObject().put("hash", attachment.hash).put("length", attachment.length).put("offset", offset));
        }
        send(frame("tasks_receipt").put("received", receipt.through()).put("assets", wants));
        if (lane == PeerSyncLane.BULK && needs.isEmpty()) return false;
        int chunks = 0, completed = 0;
        long receivedBytes = 0;
        Set<String> advanced = new HashSet<>();
        boolean finishedPage = false;
        try {
            while (true) {
                JSONObject message = read(null);
                if ("tasks_assets_complete".equals(message.getString("type"))) break;
                if (!"tasks_chunk".equals(message.getString("type")) || ++chunks > chunkLimit()) throw new IOException("Invalid Tasks media phase");
                String hash = TaskJson.text(message, "hash", 64);
                TaskAttachment attachment = needs.get(hash);
                if (attachment == null) throw new SecurityException("Unrequested task attachment");
                byte[] bytes = PeerMediaFrame.read(connection, message, lane == PeerSyncLane.BULK);
                receivedBytes += bytes.length;
                if (extendedBulk() && receivedBytes > EXTENDED_BULK_BYTES) throw new IOException("Tasks media byte budget exceeded");
                long offset;
                synchronized (SubFeaturePolicy.LOCK) {
                    synchronized (runtime.authorityLock()) {
                        check();
                        long actual = assets.retainedOffset(hash, attachment.length);
                        if (RemoteProtocol.integer(message, "offset") != actual) throw new IOException("Unexpected task media offset");
                        if (actual == 0) assets.reserve(hash, attachment.length);
                        offset = assets.append(hash, actual, bytes);
                        if (offset == attachment.length) {
                            TaskMedia.requireHeader(assets.finish(hash), attachment.mime);
                            runtime.mediaDemand.complete(target.scope, hash);
                            completed++;
                            retained.remove(hash);
                            runtime.store.changed();
                        } else {
                            retained.put(hash, offset);
                            advanced.add(hash);
                            observeProgress(attachment, offset, TaskMediaDemand.Phase.RECEIVING);
                        }
                    }
                }
                if (lane != PeerSyncLane.BULK || PeerMediaFrame.checkpoint(chunks, offset, attachment.length))
                    send(frame("tasks_chunk_receipt").put("hash", hash).put("offset", offset));
            }
            finishedPage = true;
            send(frame("tasks_phase_complete"));
        } finally {
            TaskMediaDemand.Phase finalPhase = finishedPage && chunks == 0 ? TaskMediaDemand.Phase.STALLED
                    : TaskMediaDemand.Phase.WAITING;
            for (var entry : retained.entrySet()) {
                // A productive burst yields to other work before continuing. Keep the recent
                // receiving indication until the view's inactivity deadline for that prefix.
                if (!finishedPage || !advanced.contains(entry.getKey()))
                    observeProgress(needs.get(entry.getKey()), entry.getValue(), finalPhase);
            }
        }
        if (lane == PeerSyncLane.BULK && chunks == 0)
            runtime.mediaDemand.pageStalled(target.scope, needs.size() == MAX_WANTS ? lastOrdinaryWant : null,
                    SystemClock.elapsedRealtime());
        // A full legacy page warrants one probe. An empty or replayed page cannot extend the burst.
        return receipt.queuedReply() || (receipt.advanced() && actions.length() == TaskStore.PAGE_SIZE)
                || (chunks > 0 && (completed < needs.size() || needs.size() == MAX_WANTS));
    }

    private void observeProgress(TaskAttachment attachment, long offset, TaskMediaDemand.Phase phase) {
        runtime.mediaDemand.progress(target.scope, attachment.hash,
                new TaskMediaDemand.Progress(offset, attachment.length, phase, SystemClock.elapsedRealtime()));
    }

    private static List<TaskAttachment> requestOrder(Map<String, TaskAttachment> published,
            TaskMediaDemand.Selection demand) {
        var order = new ArrayList<>(published.values());
        if (demand.after() != null) {
            int after = order.indexOf(published.get(demand.after()));
            if (after >= 0) Collections.rotate(order, -(after + 1));
        }
        if (demand.preferred().isEmpty()) return order;
        var prioritized = new ArrayList<TaskAttachment>(published.size());
        for (String hash : demand.preferred()) {
            TaskAttachment attachment = published.get(hash);
            if (attachment != null) prioritized.add(attachment);
        }
        for (TaskAttachment attachment : order)
            if (!demand.preferred().contains(attachment.hash)) prioritized.add(attachment);
        return prioritized;
    }

    private JSONArray readActions() throws Exception {
        JSONObject page = read("tasks_actions");
        if (!page.has("rows")) return page.getJSONArray("actions");
        if (!syncBlocks || page.length() != 5) throw new SecurityException("Unexpected compact task page");
        JSONObject fullEnvelope = frame("tasks_actions").put("actions", new JSONArray());
        int envelopeBytes = RemoteProtocol.canonical(fullEnvelope).getBytes(StandardCharsets.UTF_8).length - 2;
        return ACTION_ROWS.decode(page.getJSONArray("rows"), TaskStore.PAGE_SIZE,
                RemoteProtocol.MAX_FRAME_BYTES - RemoteProtocol.UPDATE_PAGE_BYTES,
                RemoteProtocol.MAX_FRAME_BYTES - envelopeBytes);
    }

    private boolean pullInteractive(TaskEngine projection, JSONArray actions) throws Exception {
        ReceiveProgress receipt = new ReceiveProgress(0, 0, false);
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (runtime.authorityLock()) {
                check();
                if (actions.length() != 0) {
                    receipt = receivePage(actions);
                    if (receipt.advanced()) {
                        projection = runtime.store.load(target.scope);
                        runtime.mediaDemand.invalidateInventory(target.scope);
                    }
                }
            }
        }
        // A receipt can survive a lost bulk request. Searching retained files must not hold either authority lock.
        if ((receipt.advanced() || runtime.mediaDemand.probeAllowed(target.scope, SystemClock.elapsedRealtime()))
                && missingPeerMedia(projection)) {
            synchronized (SubFeaturePolicy.LOCK) {
                synchronized (runtime.authorityLock()) {
                    check();
                    mediaPending.run();
                }
            }
        }
        if (actions.length() == 0) return false;
        send(frame("tasks_receipt").put("received", receipt.through()).put("assets", new JSONArray()));
        return receipt.queuedReply() || (receipt.advanced() && actions.length() == TaskStore.PAGE_SIZE);
    }

    private record ReceiveProgress(long before, long through, boolean queuedReply) {
        boolean advanced() { return through > before; }
    }

    /** Called under current Tasks and pairing authority, before sending a durable page receipt. */
    private ReceiveProgress receivePage(JSONArray actions) throws JSONException {
        long before = runtime.store.received(target.scope);
        if (!lane.updates) return new ReceiveProgress(before, before, false);
        boolean localDom = target.peer.localRole == RemoteProtocol.Role.DOM;
        boolean mayQueueReply = localDom && actions.length() != 0;
        long outgoingBefore = mayQueueReply ? runtime.store.outgoingThrough(target.scope) : 0;
        long through = localDom
                ? runtime.receiveDomPage(target, actions, edits, refusalCosts, revisions, pointsRewards, noDeadline, lateSubmissions)
                : runtime.store.receive(target.scope, actions, true, false, edits, refusalCosts, revisions,
                        pointsRewards, noDeadline, lateSubmissions);
        // The Dom sent its page before consuming Sub work. A new review must not wait for the slow poll.
        boolean queuedReply = mayQueueReply && through > before && runtime.store.hasOutgoingAfter(target.scope, outgoingBefore);
        return new ReceiveProgress(before, through, queuedReply);
    }

    private boolean missingPeerMedia(TaskEngine projection) throws Exception {
        var attachments = TaskMedia.published(projection,
                target.peer.localRole == RemoteProtocol.Role.SUB);
        long version = runtime.mediaDemand.inventoryVersion(target.scope);
        if (attachments.isEmpty()) {
            runtime.mediaDemand.observeInventory(target.scope, version, Set.of());
            return false;
        }
        try {
            RemoteAssets assets;
            synchronized (SubFeaturePolicy.LOCK) {
                synchronized (runtime.authorityLock()) {
                    check();
                    assets = runtime.assets(target.scope);
                }
            }
            Set<String> missing = new HashSet<>();
            for (TaskAttachment attachment : attachments.values())
                if (!assets.isComplete(attachment.hash)) missing.add(attachment.hash);
            runtime.mediaDemand.observeInventory(target.scope, version, missing);
            return !missing.isEmpty();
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
        prepareSend("tasks_status".equals(value.getString("type")) && !value.has("outgoing"));
        RemoteProtocol.write(connection.output(), value);
    }
    private void prepareSend(boolean statusOnly) throws Exception {
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (runtime.authorityLock()) {
                runtime.requireActive(target);
                if (!statusOnly) check();
            }
        }
        connection.setReadTimeoutMillis(Math.min(10_000, remaining()));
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
