package com.subhub.app.remote;

import com.subhub.app.points.PointsPeer;
import com.subhub.app.points.PointsShopIconPeer;
import com.subhub.app.tasks.TaskPeer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** A bounded duplex exchange; receipt, asset completion and configuration application stay distinct. */
public final class RemoteSession {
    public interface Hooks {
        default JSONObject presence(Boolean previousForeground, Boolean previousBackgroundSync) throws Exception { return null; }
        default void presenceReceived(RemoteStore.Peer peer) { }
        default int appIconsVersion() { return 0; }
        default void appIcons(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
            throw new UnsupportedOperationException("App icons unavailable");
        }
        default boolean exchangeBulkIcons(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
            appIcons(connection, peer, deadline);
            return false;
        }
        default int journalVersion() { return 0; }
        default int journalTitlesVersion() { return 0; }
        default void journalTitlesUpgraded(RemoteStore.Peer peer) throws Exception { }
        default boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception { return false; }
        default boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                PeerSyncLane lane, Runnable mediaPending) throws Exception { return journal(connection, peer, deadline); }
        default boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                PeerSyncLane lane, Runnable mediaPending, boolean syncBlocks) throws Exception {
            return journal(connection, peer, deadline, lane, mediaPending);
        }
        default int sessionControlVersion() { return 0; }
        default void sessionControl(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
            throw new UnsupportedOperationException("Session control unavailable");
        }
        default void sessionControl(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline, boolean startsReady) throws Exception {
            if(startsReady)sessionControl(connection,peer,deadline);
        }
        default int profileVersion() { return 0; }
        default int profileDetailsVersion() { return 0; }
        default int profileRoleVersion() { return 0; }
        default JSONObject profile(RemoteStore.Peer peer) throws Exception { return null; }
        default JSONObject profile(RemoteStore.Peer peer, boolean details) throws Exception { return profile(peer); }
        default JSONObject profile(RemoteStore.Peer peer, boolean details, boolean roleIdentity) throws Exception { return profile(peer, details); }
        default int tasksVersion() { return 0; }
        default int extraTimeVersion() { return 0; }
        default int extraTimePriorityVersion() { return 0; }
        default int extraTimeStateReferenceVersion() { return 0; }
        default boolean appScopesSupported() { return false; }
        default boolean gagRulesSupported() { return false; }
        default boolean gagPairsSupported() { return false; }
        default boolean gagPairOptionsSupported() { return false; }
        /** Invalidate an in-memory rules snapshot without I/O before capability metadata changes. */
        default void gagCapabilityChanged(RemoteStore.Peer peer) { }
        default void extraTime(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception { }
        default void extraTime(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                boolean stateReferences) throws Exception { extraTime(connection, peer, deadline); }
        default int taskCancelVersion() { return 0; }
        default int taskEditVersion() { return 0; }
        default void taskEditCapabilityChanged() { }
        default int taskRevisionVersion() { return 0; }
        default void taskRevisionCapabilityChanged() { }
        default int taskRefusalCostVersion() { return 0; }
        default void taskRefusalCostCapabilityChanged() { }
        default int taskNoDeadlineVersion() { return 0; }
        default void taskNoDeadlineCapabilityChanged() { }
        default int taskLateSubmissionVersion() { return 0; }
        default void taskLateSubmissionCapabilityChanged() { }
        default boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception { return false; }
        default boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                PeerSyncLane lane, Runnable mediaPending) throws Exception { return tasks(connection, peer, deadline); }
        default boolean taskMediaBurstSupported() { return false; }
        default boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                PeerSyncLane lane, Runnable mediaPending, boolean extendedMediaBurst) throws Exception {
            return tasks(connection, peer, deadline, lane, mediaPending);
        }
        default boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                PeerSyncLane lane, Runnable mediaPending, boolean extendedMediaBurst, boolean syncBlocks) throws Exception {
            return tasks(connection, peer, deadline, lane, mediaPending, extendedMediaBurst);
        }
        default int pointsVersion() { return 0; }
        default int pointsPriorityVersion() { return 0; }
        default int pointsCancelVersion() { return 0; }
        default int pointsProjectionDeltaVersion() { return 0; }
        default boolean pointsTimedEffectsSupported() { return false; }
        default boolean points(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception { return false; }
        default boolean points(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                boolean projectionDelta) throws Exception { return points(connection, peer, deadline); }
        default boolean points(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                boolean projectionDelta, boolean syncBlocks) throws Exception {
            return points(connection, peer, deadline, projectionDelta);
        }
        default boolean pointsShopIconsSupported() { return false; }
        default boolean pointsShopIconsFirstSupported() { return false; }
        default boolean pointsShopIconCheckpointsSupported() { return false; }
        default String pointsShopIconsHead(RemoteStore.Peer peer) { return ""; }
        default void clearLegacyPointsShopIcons(RemoteStore.Peer peer) { }
        default boolean pointsShopIcons(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline)
                throws Exception { return false; }
        default boolean pointsShopIcons(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                boolean checkpointImages) throws Exception { return pointsShopIcons(connection, peer, deadline); }
        default boolean unpublishedActivity(RemoteStore.Peer peer) { return false; }
        default String displayName(RemoteStore.Peer peer) { return ""; }
        default void authenticate(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadlineNanos)throws Exception {}
        default boolean splitLanes() { return false; }
        default boolean separateMediaLane() { return false; }
        default int syncBlocksVersion() { return 0; }
        default boolean bulkNeeded(RemoteStore.Peer peer) { return false; }
        default boolean historyNeeded(RemoteStore.Peer peer) { return bulkNeeded(peer); }
        default boolean mediaNeeded(RemoteStore.Peer peer) { return false; }
        default void phase(PeerSyncDiagnostics.Phase phase) { }
        default void bulkExpected(RemoteStore.Peer peer, boolean expected) { }
        default void mediaExpected(RemoteStore.Peer peer, boolean expected) { }
        default void requestBulk(RemoteStore.Peer peer) { }
        default void requestMedia(RemoteStore.Peer peer) { }
        default void requestMedia(RemoteStore.Peer peer, boolean urgent) { requestMedia(peer); }
        default void historyReceived(RemoteStore.Peer peer, RemoteProtocol.Stream stream) { }
        default void prepareInteractive(RemoteStore.Peer peer) throws Exception { prepare(peer); }
        default void prepareBulk(RemoteStore.Peer peer) throws Exception { }
        default void contractAssetReady(RemoteStore.Peer peer) { }
        void prepare(RemoteStore.Peer peer) throws Exception;
        void received(RemoteStore.Peer peer,RemoteProtocol.Stream stream) throws Exception;
        default void runtimeConfirmed(RemoteStore.Peer peer) {}
        List<AssetNeed> missingAssets(RemoteStore.Peer peer) throws Exception;
        RemoteAssets assets(RemoteStore.Peer peer) throws Exception;
        void complete(RemoteStore.Peer peer) throws Exception;
    }
    public static final class AssetNeed {
        public final String hash;
        public final long length,offset;
        public AssetNeed(String hash,long length,long offset) {
            if(hash==null || !hash.matches("[0-9a-f]{64}") || length<=0 || length>RemoteAssets.MAX_ASSET_BYTES || offset<0 || offset>=length) {
                throw new IllegalArgumentException("Invalid asset request");
            }
            this.hash=hash;this.length=length;this.offset=offset;
        }
    }
    private static final int MAX_ASSET_REQUESTS=16,MAX_ASSET_CHUNKS=64,MAX_BATCHES=64;
    private static final int NEEDS_ASSETS=1,BULK_PENDING=2,MEDIA_PENDING=4;
    private static final int BULK_BATCH_LIMIT = 8;
    private static final int BULK_STREAM_BURST = 3;
    private static final String EXTRA_TIME_PRIORITY = "extraTimePriorityVersion";
    private static final String EXTRA_TIME_STATE_REFERENCE = "extraTimeStateReferenceVersion";
    private static final String TASK_NO_DEADLINE_VERSION = "taskNoDeadlineVersion";
    private static final String TASK_LATE_SUBMISSION_VERSION = "taskLateSubmissionVersion";
    private static final String POINTS_PRIORITY = "pointsPriorityVersion";
    private static final String POINTS_PROJECTION_DELTA = "pointsProjectionDeltaVersion";
    private static final String LANES_VERSION = "syncLanesVersion";
    private static final int SPLIT_WIRE_VERSION = 2;
    static final String BULK_HELLO = "bulk_hello";
    static final String HISTORY_HELLO = "history_hello";
    static final String MEDIA_HELLO = "media_hello";
    static final String MEDIA_LANE_VERSION = "mediaLaneVersion";
    static final String SYNC_BLOCKS_VERSION = "syncBlocksVersion";
    private static final String SYNC_BLOCK = "sync_block";
    private static final SyncBlockRows BATCH_ROWS = new SyncBlockRows("seq", "key", "body", "deleted", "observedAt");
    private static final String[] BATCH_HEADER = {"version", "generation", "stream", "after", "through"};
    // The existing body cap excludes the escaped key, timestamps, and envelope fields.
    private static final int MAX_BATCH_ROW_BYTES = RemoteProtocol.MAX_RECORD_BYTES + 4096;
    private static final String TASK_MEDIA_BURST = "taskMediaBurstVersion";
    private static final String POINTS_SHOP_ICONS_FIRST = "pointsShopIconsFirstVersion";
    private static final String POINTS_SHOP_ICON_CHECKPOINTS = "pointsShopIconCheckpointsVersion";
    private static final int BULK_ACTIVITY = 1, BULK_TASKS = 2, BULK_JOURNAL = 4, BULK_ICONS = 8;
    private static final int BULK_PROFILE = 16;
    private static final int ALL_BULK_FEATURES = BULK_ACTIVITY | BULK_TASKS | BULK_JOURNAL | BULK_ICONS | BULK_PROFILE;
    static final class UpdateRequired extends IOException {
        UpdateRequired() { super("Pairing sync protocol update required"); }
    }
    private enum ExtraTimeOrder { UNSUPPORTED, LEGACY, EARLY }
    private enum PointsOrder { UNSUPPORTED, LEGACY, AFTER_TASKS }
    private enum ShopIconsOrder { NONE, AFTER_MEDIA, FIRST }
    enum BulkLane {
        COMBINED(BULK_HELLO, 3), HISTORY(HISTORY_HELLO, 1), MEDIA(MEDIA_HELLO, 2);

        final String greeting;
        // A combined pass uses the same durable cursors as each separate lane.
        final int claim;

        BulkLane(String greeting, int claim) {
            this.greeting = greeting;
            this.claim = claim;
        }

        static BulkLane fromGreeting(String greeting) {
            return switch (greeting) {
                case BULK_HELLO -> COMBINED;
                case HISTORY_HELLO -> HISTORY;
                case MEDIA_HELLO -> MEDIA;
                default -> null;
            };
        }
    }
    private static final String PROFILE_DIGEST = "profileDigestV1";
    private static final String PROFILE_HEAD = "profileHead";
    private static final int MIN_PROFILE_REFERENCE_CHARS = 1024;
    private final RemoteStore store;
    private final PeerTransport transport;
    private final Hooks hooks;
    private Boolean sentForeground, sentBackgroundSync;
    private String presenceLocalIdentity;
    private boolean continuation;
    private boolean bulkExchange;
    private boolean separateMedia;
    private boolean syncBlocks;
    private boolean historyExchange;
    private boolean appScopesNegotiated;
    private boolean extraTimeStateReferences;
    private boolean pointsProjectionDelta;
    private boolean pointsShopIcons;

    public RemoteSession(RemoteStore store,PeerTransport transport,Hooks hooks) {
        this.store=store;this.transport=transport;this.hooks=hooks;
    }

    public boolean outgoing(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadlineNanos) throws Exception {
        return outgoing(connection, peer, deadlineNanos, null);
    }

    boolean outgoing(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadlineNanos,
            Runnable helloAcknowledged) throws Exception {
        sentForeground = null;
        sentBackgroundSync = null;
        continuation = false;
        requirePeer(connection,peer);
        store.putMetadata(peer.identity, peer.generation, "session_control_version", "0");
        // App-time metadata is the last negotiated compatibility for this pairing, not liveness.
        // A failed reconnect must not erase it. The validated hello_ack below still clears it
        // for a legacy peer, and this exchange uses its own freshly negotiated extraTime flag.
        int localSessionControl = hooks.sessionControlVersion();
        int localAppIcons = hooks.appIconsVersion();
        JSONObject hello = message("hello",peer).put("route",transport.syncRoute()).put("authVersion",1).put("activityVersion",2).put("phasePlanVersion",1).put("displayName",hooks.displayName(peer));
        if (hooks.splitLanes()) hello.put(LANES_VERSION, SPLIT_WIRE_VERSION);
        boolean offeredBlocks = hooks.splitLanes() && hooks.syncBlocksVersion() == 1;
        if (offeredBlocks) hello.put(SYNC_BLOCKS_VERSION, 1);
        if (hooks.splitLanes() && hooks.separateMediaLane()) hello.put(MEDIA_LANE_VERSION, 1);
        hello.put("fullAccessVersion", FullAccessChannel.VERSION);
        if (hooks.appScopesSupported()) hello.put(AppScopeContractFields.WIRE_VERSION, 1);
        if (localSessionControl == 1) hello.put("sessionControlVersion", 1);
        if (localAppIcons == 1) hello.put("appIconsVersion", 1);
        if (hooks.extraTimeVersion() == 1) {
            hello.put("extraTimeVersion", 1);
            if (hooks.extraTimePriorityVersion() == 1) hello.put(EXTRA_TIME_PRIORITY, 1);
            if (hooks.extraTimeStateReferenceVersion() == ExtraTimePeer.STATE_REFERENCE_VERSION)
                hello.put(EXTRA_TIME_STATE_REFERENCE, ExtraTimePeer.STATE_REFERENCE_VERSION);
        }
        if (hooks.gagRulesSupported()) {
            hello.put("gagVersion", 1);
            if (hooks.gagPairsSupported()) {
                hello.put("gagPairsVersion", 1);
                if (hooks.gagPairOptionsSupported()) hello.put("gagPairOptionsVersion", 1);
            }
        }
        String retainedProfile = "";
        if (hooks.profileVersion() == 1) {
            hello.put("profileVersion", 1);
            if (hooks.splitLanes()) advertiseProfileHead(hello, peer);
            else retainedProfile = advertiseRetainedProfile(hello, peer);
        }
        if (hooks.profileVersion() == 1 && hooks.profileDetailsVersion() == 1) hello.put("profileDetailsVersion", 1);
        if (hooks.profileVersion() == 1 && hooks.profileRoleVersion() == 1) hello.put("profileRoleVersion", 1);
        if (hooks.journalVersion() == 1) hello.put("journalVersion", 1);
        if (hooks.journalVersion() == 1 && hooks.journalTitlesVersion() == 1) hello.put("journalTitlesVersion", 1);
        if (hooks.tasksVersion() == 1) {
            hello.put("tasksVersion", 1);
            if (hooks.taskCancelVersion() == 1) hello.put("taskCancelVersion", 1);
            if (hooks.taskNoDeadlineVersion() == TaskPeer.NO_DEADLINE_VERSION)
                hello.put(TASK_NO_DEADLINE_VERSION, TaskPeer.NO_DEADLINE_VERSION);
            if (hooks.taskLateSubmissionVersion() == TaskPeer.LATE_SUBMISSION_VERSION)
                hello.put(TASK_LATE_SUBMISSION_VERSION, TaskPeer.LATE_SUBMISSION_VERSION);
            if (hooks.taskEditVersion() == TaskPeer.EDIT_VERSION) {
                hello.put("taskEditVersion", TaskPeer.EDIT_VERSION);
                if (hooks.taskRevisionVersion() == TaskPeer.REVISION_VERSION)
                    hello.put("taskRevisionVersion", TaskPeer.REVISION_VERSION);
            }
        }
        if (hooks.pointsVersion() == PointsPeer.VERSION) {
            hello.put("pointsVersion", PointsPeer.VERSION);
            if (hooks.pointsTimedEffectsSupported()) hello.put(PointsPeer.TIMED_EFFECTS, 1);
            if (hooks.tasksVersion() == 1 && hooks.taskRefusalCostVersion() == TaskPeer.REFUSAL_COST_VERSION)
                hello.put("taskRefusalCostVersion", TaskPeer.REFUSAL_COST_VERSION);
            if (hooks.pointsPriorityVersion() == 1) hello.put(POINTS_PRIORITY, 1);
            if (hooks.pointsCancelVersion() == 1) hello.put("pointsCancelVersion", 1);
            if (hooks.pointsProjectionDeltaVersion() == PointsPeer.PROJECTION_DELTA_VERSION)
                hello.put(POINTS_PROJECTION_DELTA, PointsPeer.PROJECTION_DELTA_VERSION);
            if (hooks.splitLanes() && hooks.pointsShopIconsSupported())
                hello.put(PointsShopIconPeer.CAPABILITY, PointsShopIconPeer.VERSION);
        }
        send(connection,hello,deadlineNanos);
        JSONObject response=read(connection,deadlineNanos);
        if("revoked".equals(response.optString("type")) && peer.generation.equals(response.optString("generation"))) {
            requireType(response,"revoked",peer);store.revokeAuthenticatedPeer(connection,peer);
            send(connection,message("revoked_ack",peer),deadlineNanos);return false;
        }
        if (hooks.splitLanes() && "wire_update_required".equals(response.optString("type"))) {
            requireType(response, "wire_update_required", peer);
            throw new UpdateRequired();
        }
        requireType(response,"hello_ack",peer);
        if (hooks.splitLanes() && !supportsLanes(response)) throw new UpdateRequired();
        syncBlocks = acceptedSyncBlocks(response, offeredBlocks);
        separateMedia = rememberMediaLane(peer, response);
        if (helloAcknowledged != null) helloAcknowledged.run();
        rememberFullAccess(peer, response);
        ExtraTimeOrder extraTime = extraTimeOrder(response);
        extraTimeStateReferences = extraTime != ExtraTimeOrder.UNSUPPORTED && supportsExtraTimeStateReferences(response);
        store.putMetadata(peer.identity, peer.generation, "extra_time_version", extraTime != ExtraTimeOrder.UNSUPPORTED ? "1" : "0");
        rememberGag(peer, response);
        rememberAppScopes(peer, response);
        boolean controls = RemoteSessionCommands.negotiatedVersion(response) == 1 && localSessionControl == 1;
        boolean priority = phasePlanVersion(response) == 1 && controls;
        store.putMetadata(peer.identity, peer.generation, "session_control_version", controls ? "1" : "0");
        boolean journal = journalVersion(response) == 1 && hooks.journalVersion() == 1;
        store.putMetadata(peer.identity, peer.generation, "journal_version", journal ? "1" : "0");
        store.putMetadata(peer.identity, peer.generation, "journal_titles_version",
                journal && journalTitlesVersion(response) == 1 && hooks.journalTitlesVersion() == 1 ? "1" : "0");
        boolean tasks = tasksVersion(response) == 1 && hooks.tasksVersion() == 1;
        store.putMetadata(peer.identity,peer.generation,"tasks_version",tasks ? "1" : "0");
        store.putMetadata(peer.identity,peer.generation,"tasks_cancel_version",
                tasks && cancelVersion(response)==1 && hooks.taskCancelVersion()==1 ? "1" : "0");
        boolean edits = rememberTaskEdits(peer, response, tasks);
        rememberTaskRevisions(peer, response, edits);
        rememberTaskNoDeadline(peer, response, tasks);
        rememberTaskLateSubmission(peer, response, tasks);
        PointsOrder points = rememberPoints(peer, response);
        rememberTaskRefusalCosts(peer, response, tasks && points != PointsOrder.UNSUPPORTED);
        pointsProjectionDelta = points != PointsOrder.UNSUPPORTED && supportsPointsProjectionDelta(response);
        pointsShopIcons = points != PointsOrder.UNSUPPORTED && supportsPointsShopIcons(response);
        receiveDisplayName(response, peer);
        boolean details = profileDetailsVersion(response) == 1 && hooks.profileDetailsVersion() == 1;
        boolean roleIdentity = profileRoleVersion(response) == 1 && hooks.profileRoleVersion() == 1;
        boolean profileSync = profileVersion(response) == 1 && hooks.profileVersion() == 1;
        boolean activity = activityVersion(response) == 2;
        boolean appIcons = appIconsVersion(response) == 1 && localAppIcons == 1;
        boolean authenticate = response.has("authVersion");
        if (authenticate && RemoteProtocol.integer(response, "authVersion") != 1)
            throw new SecurityException("Unsupported keyholder provisioning");
        receivePresence(connection, response);
        if (profileSync && !hooks.splitLanes()) {
            sendProfile(connection, peer, response, details, roleIdentity, deadlineNanos);
            receiveProfile(connection, peer, retainedProfile, details, roleIdentity, deadlineNanos);
        }
        if (authenticate) hooks.authenticate(connection, peer, deadlineNanos);
        return hooks.splitLanes()
                ? exchangeInteractive(connection, peer, deadlineNanos, activity, tasks, journal, controls, extraTime, points,
                        profileSync && profilePending(response, peer))
                : exchange(connection,peer,deadlineNanos,activity,tasks,journal,controls,appIcons,priority,extraTime,points);
    }

    public boolean incoming(PeerTransport.Connection connection,JSONObject hello,long deadlineNanos) throws Exception {
        sentForeground = null;
        sentBackgroundSync = null;
        continuation = false;
        store.authorityAccess(()->null);
        String identity=RemoteProtocol.peerId(connection.authenticatedPeerIdentity());
        String generation=RemoteProtocol.identifier(hello.getString("generation"));
        RemoteStore.Peer peer=store.peer(identity,generation);
        if (peer != null && !store.canExchange(peer)) throw new SecurityException("Relationship unavailable");
        if(peer!=null && peer.state==RemoteStore.State.REVOKED) {
            send(connection,message("revoked",peer),deadlineNanos);
            terminalDrain(connection,"revoked_ack",peer,deadlineNanos);return false;
        }
        requirePeer(connection,peer);requireType(hello,"hello",peer);
        if (hooks.splitLanes() && !supportsLanes(hello)) {
            send(connection, message("wire_update_required", peer), deadlineNanos);
            throw new UpdateRequired();
        }
        // Preserve last-known app-time compatibility until this hello can be negotiated.
        store.putMetadata(peer.identity, peer.generation, "session_control_version", "0");
        boolean controls = RemoteSessionCommands.negotiatedVersion(hello) == 1 && hooks.sessionControlVersion() == 1;
        store.putMetadata(peer.identity, peer.generation, "session_control_version", controls ? "1" : "0");
        store.setRoute(identity,generation,hello.getString("route"));
        receiveDisplayName(hello, peer);
        boolean priority = phasePlanVersion(hello) == 1 && controls;
        JSONObject ready=message("hello_ack",peer).put("displayName",hooks.displayName(peer));
        if (hooks.splitLanes()) ready.put(LANES_VERSION, SPLIT_WIRE_VERSION);
        syncBlocks = hooks.splitLanes() && hooks.syncBlocksVersion() == 1 && supportsSyncBlocks(hello);
        if (syncBlocks) ready.put(SYNC_BLOCKS_VERSION, 1);
        separateMedia = rememberMediaLane(peer, hello);
        if (separateMedia) ready.put(MEDIA_LANE_VERSION, 1);
        rememberFullAccess(peer, hello);
        if (supportsFullAccess(hello)) ready.put("fullAccessVersion", FullAccessChannel.VERSION);
        ExtraTimeOrder extraTime = extraTimeOrder(hello);
        extraTimeStateReferences = extraTime != ExtraTimeOrder.UNSUPPORTED && supportsExtraTimeStateReferences(hello);
        store.putMetadata(peer.identity, peer.generation, "extra_time_version", extraTime != ExtraTimeOrder.UNSUPPORTED ? "1" : "0");
        if (extraTime != ExtraTimeOrder.UNSUPPORTED) ready.put("extraTimeVersion", 1);
        if (extraTime == ExtraTimeOrder.EARLY) ready.put(EXTRA_TIME_PRIORITY, 1);
        if (extraTimeStateReferences) ready.put(EXTRA_TIME_STATE_REFERENCE, ExtraTimePeer.STATE_REFERENCE_VERSION);
        if (rememberAppScopes(peer, hello)) ready.put(AppScopeContractFields.WIRE_VERSION, 1);
        if (rememberGag(peer, hello)) {
            ready.put("gagVersion", 1);
            if (GagContractFields.pairsSupported(store, peer)) ready.put("gagPairsVersion", 1);
            if (GagContractFields.capability(store, peer) == GagContractFields.Capability.PAIR_OPTIONS)
                ready.put("gagPairOptionsVersion", 1);
        }
        if (priority) ready.put("phasePlanVersion",1);
        boolean appIcons=appIconsVersion(hello)==1 && hooks.appIconsVersion()==1;
        if (appIcons) ready.put("appIconsVersion",1);
        if (controls) ready.put("sessionControlVersion", 1);
        boolean profile = profileVersion(hello) == 1 && hooks.profileVersion() == 1;
        boolean details = profile && profileDetailsVersion(hello) == 1 && hooks.profileDetailsVersion() == 1;
        boolean roleIdentity = profile && profileRoleVersion(hello) == 1 && hooks.profileRoleVersion() == 1;
        boolean journal = journalVersion(hello) == 1 && hooks.journalVersion() == 1;
        store.putMetadata(peer.identity, peer.generation, "journal_version", journal ? "1" : "0");
        if (journal) ready.put("journalVersion", 1);
        boolean titles = journal && journalTitlesVersion(hello) == 1 && hooks.journalTitlesVersion() == 1;
        store.putMetadata(peer.identity, peer.generation, "journal_titles_version", titles ? "1" : "0");
        if (titles) ready.put("journalTitlesVersion", 1);
        String retainedProfile = "";
        if (profile) {
            ready.put("profileVersion", 1);
            if (hooks.splitLanes()) advertiseProfileHead(ready, peer);
            else retainedProfile = advertiseRetainedProfile(ready, peer);
        }
        if (details) ready.put("profileDetailsVersion", 1);
        if (roleIdentity) ready.put("profileRoleVersion", 1);
        if(hello.has("authVersion")){if(RemoteProtocol.integer(hello,"authVersion")!=1)throw new SecurityException("Unsupported keyholder provisioning");ready.put("authVersion",1);}
        boolean activity=activityVersion(hello)==2;
        if(activity)ready.put("activityVersion",2);
        boolean tasks = tasksVersion(hello)==1 && hooks.tasksVersion()==1;
        store.putMetadata(peer.identity,peer.generation,"tasks_version",tasks ? "1" : "0");
        if (tasks) ready.put("tasksVersion",1);
        boolean cancellation = tasks && cancelVersion(hello)==1 && hooks.taskCancelVersion()==1;
        store.putMetadata(peer.identity,peer.generation,"tasks_cancel_version",cancellation ? "1" : "0");
        if (cancellation) ready.put("taskCancelVersion",1);
        boolean edits = rememberTaskEdits(peer, hello, tasks);
        if (edits) ready.put("taskEditVersion", TaskPeer.EDIT_VERSION);
        if (rememberTaskRevisions(peer, hello, edits)) ready.put("taskRevisionVersion", TaskPeer.REVISION_VERSION);
        if (rememberTaskNoDeadline(peer, hello, tasks))
            ready.put(TASK_NO_DEADLINE_VERSION, TaskPeer.NO_DEADLINE_VERSION);
        if (rememberTaskLateSubmission(peer, hello, tasks))
            ready.put(TASK_LATE_SUBMISSION_VERSION, TaskPeer.LATE_SUBMISSION_VERSION);
        PointsOrder points = rememberPoints(peer, hello);
        if (rememberTaskRefusalCosts(peer, hello, tasks && points != PointsOrder.UNSUPPORTED))
            ready.put("taskRefusalCostVersion", TaskPeer.REFUSAL_COST_VERSION);
        pointsProjectionDelta = points != PointsOrder.UNSUPPORTED && supportsPointsProjectionDelta(hello);
        pointsShopIcons = points != PointsOrder.UNSUPPORTED && supportsPointsShopIcons(hello);
        if (points != PointsOrder.UNSUPPORTED) {
            ready.put("pointsVersion", PointsPeer.VERSION);
            if (PointsPeer.timedEffectsSupported(store, peer)) ready.put(PointsPeer.TIMED_EFFECTS, 1);
            if (pointsCancellation(hello)) ready.put("pointsCancelVersion", 1);
            if (pointsProjectionDelta) ready.put(POINTS_PROJECTION_DELTA, PointsPeer.PROJECTION_DELTA_VERSION);
            if (pointsShopIcons) ready.put(PointsShopIconPeer.CAPABILITY, PointsShopIconPeer.VERSION);
        }
        if (points == PointsOrder.AFTER_TASKS) ready.put(POINTS_PRIORITY, 1);
        receivePresence(connection, hello);
        send(connection,ready,deadlineNanos);
        if (profile && !hooks.splitLanes()) {
            receiveProfile(connection, peer, retainedProfile, details, roleIdentity, deadlineNanos);
            sendProfile(connection, peer, hello, details, roleIdentity, deadlineNanos);
        }
        if(hello.has("authVersion"))hooks.authenticate(connection,peer,deadlineNanos);
        return hooks.splitLanes()
                ? exchangeInteractive(connection, peer, deadlineNanos, activity, tasks, journal, controls, extraTime, points,
                        profile && profilePending(hello, peer))
                : exchange(connection,peer,deadlineNanos,activity,tasks,journal,controls,appIcons,priority,extraTime,points);
    }

    private static boolean supportsLanes(JSONObject hello) throws JSONException {
        return hello.has(LANES_VERSION) && RemoteProtocol.integer(hello, LANES_VERSION) == SPLIT_WIRE_VERSION;
    }

    private static boolean supportsSyncBlocks(JSONObject frame) throws JSONException {
        return frame.has(SYNC_BLOCKS_VERSION) && RemoteProtocol.integer(frame, SYNC_BLOCKS_VERSION) == 1;
    }

    private static boolean acceptedSyncBlocks(JSONObject ack, boolean offered) throws JSONException {
        if (ack.has(SYNC_BLOCKS_VERSION) && !offered)
            throw new SecurityException("Unexpected sync block capability");
        return offered && supportsSyncBlocks(ack);
    }

    static boolean separateMediaNegotiated(RemoteStore store, RemoteStore.Peer peer) {
        return "1".equals(store.metadata(peer.identity, peer.generation, MEDIA_LANE_VERSION, "0"));
    }

    private boolean rememberMediaLane(RemoteStore.Peer peer, JSONObject frame) throws JSONException {
        boolean supported = hooks.splitLanes() && hooks.separateMediaLane()
                && frame.has(MEDIA_LANE_VERSION) && RemoteProtocol.integer(frame, MEDIA_LANE_VERSION) == 1;
        store.authorityAccess(() -> {
            synchronized (store) {
                RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
                if (current == null || current.state != RemoteStore.State.ACTIVE || current.localRole != peer.localRole
                        || !store.canExchange(current)) throw new SecurityException("Pairing revoked");
                rememberCapability(peer, MEDIA_LANE_VERSION, supported ? "1" : "0");
            }
            return null;
        });
        return supported;
    }

    private boolean exchangeInteractive(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            boolean activity, boolean tasks, boolean journal, boolean controls, ExtraTimeOrder extraTime,
            PointsOrder points, boolean profilePending) throws Exception {
        boolean dom = peer.localRole == RemoteProtocol.Role.DOM;
        int state;
        hooks.phase(PeerSyncDiagnostics.Phase.SETTINGS);
        if (dom) {
            hooks.prepareInteractive(peer);
            state = pushState(connection, peer, deadline, activity, 0);
            state |= pullState(connection, peer, deadline, activity, 0);
        } else {
            state = pullState(connection, peer, deadline, activity, 0);
            hooks.prepareInteractive(peer);
            state |= pushState(connection, peer, deadline, activity, 0, (state & NEEDS_ASSETS) != 0);
        }
        boolean startsReady = (state & NEEDS_ASSETS) == 0;
        hooks.phase(PeerSyncDiagnostics.Phase.ACTIONS);
        if (controls) { checkActive(peer); hooks.sessionControl(connection, peer, deadline, startsReady); }
        boolean[] mediaPending = {false};
        Runnable requestMedia = () -> mediaPending[0] = true;
        boolean exchangeExtraTime = extraTime != ExtraTimeOrder.UNSUPPORTED && startsReady;
        if (syncBlocks && exchangeExtraTime) {
            checkActive(peer);
            hooks.extraTime(connection, peer, deadline, extraTimeStateReferences);
        }
        if (tasks) {
            if (syncBlocks) continuation |= hooks.tasks(connection, peer, deadline, PeerSyncLane.INTERACTIVE,
                    requestMedia, false, true);
            else continuation |= hooks.tasks(connection, peer, deadline, PeerSyncLane.INTERACTIVE, requestMedia);
        }
        if (points != PointsOrder.UNSUPPORTED) {
            checkActive(peer);
            continuation |= hooks.points(connection, peer, deadline, pointsProjectionDelta, syncBlocks);
        }
        if (!syncBlocks && exchangeExtraTime) {
            checkActive(peer);
            hooks.extraTime(connection, peer, deadline, extraTimeStateReferences);
        }
        if (journal) continuation |= journal(connection, peer, deadline, PeerSyncLane.INTERACTIVE, requestMedia);

        boolean bulk = separateMedia ? (state & BULK_PENDING) != 0 || hooks.historyNeeded(peer)
                : state != 0 || mediaPending[0] || profilePending || hooks.bulkNeeded(peer);
        boolean media = separateMedia
                && ((state & MEDIA_PENDING) != 0 || mediaPending[0] || profilePending || hooks.mediaNeeded(peer));
        boolean mediaUrgent = false;
        boolean observedBulk = bulk;
        hooks.phase(PeerSyncDiagnostics.Phase.CONFIRMING);
        if (dom) {
            JSONObject done = message("done", peer).put("bulk", bulk);
            if (separateMedia) done.put("media", media);
            if (pointsShopIcons) done.put(PointsShopIconPeer.HEAD, hooks.pointsShopIconsHead(peer));
            send(connection, done, deadline);
            JSONObject ack = read(connection, deadline);
            requireType(ack, "done_ack", peer);
            bulk |= booleanMember(ack, "bulk");
            if (separateMedia) {
                boolean peerMedia = booleanMember(ack, "media");
                mediaUrgent = peerMedia && ack.has("mediaUrgent") && booleanMember(ack, "mediaUrgent");
                media |= peerMedia;
            }
            observedBulk = bulk;
            receivePresence(connection, ack);
            try { send(connection, message("done_complete", peer), deadline); }
            catch (IOException closedAfterReceipt) { /* The other peer confirmed the updates. */ }
        } else {
            JSONObject done = read(connection, deadline);
            requireType(done, "done", peer);
            if (pointsShopIcons) {
                boolean pendingPreview = !pointsShopIconsHead(done).equals(hooks.pointsShopIconsHead(peer));
                if (separateMedia) {
                    mediaUrgent = pendingPreview;
                    media |= pendingPreview;
                }
                else bulk |= pendingPreview;
            }
            else if (points != PointsOrder.UNSUPPORTED && hooks.pointsShopIconsSupported())
                hooks.clearLegacyPointsShopIcons(peer);
            observedBulk = booleanMember(done, "bulk") || bulk;
            receivePresence(connection, done);
            JSONObject ack = message("done_ack", peer).put("bulk", bulk);
            if (separateMedia) {
                media |= booleanMember(done, "media");
                ack.put("media", media);
                if (mediaUrgent) ack.put("mediaUrgent", true);
            }
            send(connection, ack, deadline);
            terminalDrain(connection, "done_complete", peer, deadline);
        }
        hooks.complete(peer);
        store.synced(peer.identity, peer.generation, System.currentTimeMillis());
        hooks.bulkExpected(peer, observedBulk);
        hooks.mediaExpected(peer, media);
        if (dom && bulk) hooks.requestBulk(peer);
        if (dom && media) hooks.requestMedia(peer, mediaUrgent);
        return continuation;
    }

    private static boolean booleanMember(JSONObject message, String key) throws JSONException {
        Object value = message.get(key);
        if (!(value instanceof Boolean result)) throw new JSONException("Invalid sync lane status");
        return result;
    }

    boolean outgoingBulk(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
        return outgoingBulk(connection, peer, deadline, BulkLane.COMBINED);
    }

    boolean outgoingHistory(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
        return outgoingBulk(connection, peer, deadline, BulkLane.HISTORY);
    }

    boolean outgoingMedia(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
        return outgoingBulk(connection, peer, deadline, BulkLane.MEDIA);
    }

    boolean outgoingBulk(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline, BulkLane lane)
            throws Exception {
        requirePeer(connection, peer);
        requireBulkLane(peer, RemoteProtocol.Role.DOM, lane);
        int offer = bulkCapabilities(lane);
        JSONObject hello = message(lane.greeting, peer).put(LANES_VERSION, SPLIT_WIRE_VERSION).put("features", offer);
        boolean offeredBlocks = lane == BulkLane.HISTORY && hooks.syncBlocksVersion() == 1;
        if (offeredBlocks) hello.put(SYNC_BLOCKS_VERSION, 1);
        boolean offeredTaskBurst = (offer & BULK_TASKS) != 0 && hooks.taskMediaBurstSupported();
        if (offeredTaskBurst) hello.put(TASK_MEDIA_BURST, 1);
        boolean offeredShopIcons = lane != BulkLane.HISTORY && canOfferPointsShopIcons(peer);
        boolean offeredShopIconsFirst = offeredShopIcons && hooks.pointsShopIconsFirstSupported();
        boolean offeredCheckpoints = offeredShopIcons && hooks.pointsShopIconCheckpointsSupported();
        if (offeredShopIcons) hello.put(PointsShopIconPeer.CAPABILITY, PointsShopIconPeer.VERSION)
                .put(PointsShopIconPeer.HEAD, hooks.pointsShopIconsHead(peer));
        if (offeredShopIconsFirst) hello.put(POINTS_SHOP_ICONS_FIRST, 1);
        if (offeredCheckpoints) hello.put(POINTS_SHOP_ICON_CHECKPOINTS, 1);
        String retained = (offer & BULK_PROFILE) != 0 ? advertiseBulkProfile(hello, peer) : "";
        send(connection, hello, deadline);
        JSONObject ack = read(connection, deadline);
        requireType(ack, "bulk_ack", peer);
        syncBlocks = acceptedSyncBlocks(ack, offeredBlocks);
        int accepted = bulkFeatures(ack);
        if ((accepted & offer) != accepted) throw new SecurityException("Unexpected bulk feature");
        boolean taskBurst = supportsTaskMediaBurst(ack);
        if (taskBurst && (!offeredTaskBurst || (accepted & BULK_TASKS) == 0))
            throw new SecurityException("Unexpected Task media capability");
        boolean shopIcons = supportsPointsShopIcons(ack);
        if (shopIcons && !offeredShopIcons) throw new SecurityException("Unexpected Points shop icon capability");
        boolean shopIconsFirst = supportsPointsShopIconsFirst(ack);
        if (shopIconsFirst && (!offeredShopIconsFirst || !shopIcons))
            throw new SecurityException("Unexpected Points shop icon phase order");
        boolean checkpoints = supportsPointsShopIconCheckpoints(ack);
        if (checkpoints && (!offeredCheckpoints || !shopIcons))
            throw new SecurityException("Unexpected Points shop icon checkpoint capability");
        return exchangeBulk(connection, peer, deadline, lane, accepted, ack, retained, taskBurst,
                shopIconsOrder(shopIcons, shopIconsFirst), checkpoints);
    }

    boolean incomingBulk(PeerTransport.Connection connection, RemoteStore.Peer peer, JSONObject hello,
            long deadline) throws Exception {
        return incomingBulk(connection, peer, hello, deadline, BulkLane.COMBINED);
    }

    boolean incomingHistory(PeerTransport.Connection connection, RemoteStore.Peer peer, JSONObject hello,
            long deadline) throws Exception {
        return incomingBulk(connection, peer, hello, deadline, BulkLane.HISTORY);
    }

    boolean incomingMedia(PeerTransport.Connection connection, RemoteStore.Peer peer, JSONObject hello,
            long deadline) throws Exception {
        return incomingBulk(connection, peer, hello, deadline, BulkLane.MEDIA);
    }

    boolean incomingBulk(PeerTransport.Connection connection, RemoteStore.Peer peer, JSONObject hello,
            long deadline, BulkLane lane) throws Exception {
        requirePeer(connection, peer);
        requireType(hello, lane.greeting, peer);
        requireBulkLane(peer, RemoteProtocol.Role.SUB, lane);
        if (lane != BulkLane.HISTORY && hello.has(SYNC_BLOCKS_VERSION))
            throw new SecurityException("Unexpected sync block lane");
        syncBlocks = lane == BulkLane.HISTORY && hooks.syncBlocksVersion() == 1 && supportsSyncBlocks(hello);
        int offered = bulkFeatures(hello);
        if ((offered & laneFeatures(lane)) != offered || lane == BulkLane.HISTORY
                && (hello.has(PointsShopIconPeer.CAPABILITY) || hello.has(POINTS_SHOP_ICON_CHECKPOINTS)))
            throw new SecurityException("Unexpected bulk lane capability");
        int accepted = offered & bulkCapabilities(lane);
        JSONObject ack = message("bulk_ack", peer).put(LANES_VERSION, SPLIT_WIRE_VERSION).put("features", accepted);
        if (syncBlocks) ack.put(SYNC_BLOCKS_VERSION, 1);
        boolean taskBurst = (accepted & BULK_TASKS) != 0 && hooks.taskMediaBurstSupported() && supportsTaskMediaBurst(hello);
        if (taskBurst) ack.put(TASK_MEDIA_BURST, 1);
        boolean shopIcons = lane != BulkLane.HISTORY && canOfferPointsShopIcons(peer) && supportsPointsShopIcons(hello)
                && !pointsShopIconsHead(hello).equals(hooks.pointsShopIconsHead(peer));
        boolean shopIconsFirst = shopIcons && hooks.pointsShopIconsFirstSupported() && supportsPointsShopIconsFirst(hello);
        boolean checkpoints = shopIcons && hooks.pointsShopIconCheckpointsSupported()
                && supportsPointsShopIconCheckpoints(hello);
        if (shopIcons) ack.put(PointsShopIconPeer.CAPABILITY, PointsShopIconPeer.VERSION);
        if (shopIconsFirst) ack.put(POINTS_SHOP_ICONS_FIRST, 1);
        if (checkpoints) ack.put(POINTS_SHOP_ICON_CHECKPOINTS, 1);
        String retained = (accepted & BULK_PROFILE) != 0 ? advertiseBulkProfile(ack, peer) : "";
        send(connection, ack, deadline);
        return exchangeBulk(connection, peer, deadline, lane, accepted, hello, retained, taskBurst,
                shopIconsOrder(shopIcons, shopIconsFirst), checkpoints);
    }

    private void requireBulkLane(RemoteStore.Peer peer, RemoteProtocol.Role role, BulkLane lane) {
        if (!hooks.splitLanes() || peer.localRole != role || lane != BulkLane.COMBINED
                && (!hooks.separateMediaLane() || !separateMediaNegotiated(store, peer)))
            throw new SecurityException("Bulk lane is unavailable");
    }

    private boolean canOfferPointsShopIcons(RemoteStore.Peer peer) {
        return hooks.pointsShopIconsSupported()
                && "1".equals(store.metadata(peer.identity, peer.generation, PointsPeer.CAPABILITY, "0"));
    }

    private boolean supportsPointsShopIcons(JSONObject frame) throws JSONException {
        return hooks.splitLanes() && hooks.pointsShopIconsSupported() && frame.has(PointsShopIconPeer.CAPABILITY)
                && RemoteProtocol.integer(frame, PointsShopIconPeer.CAPABILITY) == PointsShopIconPeer.VERSION;
    }

    private static String pointsShopIconsHead(JSONObject frame) throws JSONException {
        if (!(frame.get(PointsShopIconPeer.HEAD) instanceof String head)
                || !head.isEmpty() && !head.matches("[0-9a-f]{64}"))
            throw new JSONException("Invalid Points shop icon reference");
        return head;
    }

    private static boolean supportsPointsShopIconsFirst(JSONObject frame) throws JSONException {
        return frame.has(POINTS_SHOP_ICONS_FIRST) && RemoteProtocol.integer(frame, POINTS_SHOP_ICONS_FIRST) == 1;
    }

    private static boolean supportsPointsShopIconCheckpoints(JSONObject frame) throws JSONException {
        return frame.has(POINTS_SHOP_ICON_CHECKPOINTS) && RemoteProtocol.integer(frame, POINTS_SHOP_ICON_CHECKPOINTS) == 1;
    }

    private static ShopIconsOrder shopIconsOrder(boolean shopIcons, boolean first) {
        if (!shopIcons) return ShopIconsOrder.NONE;
        return first ? ShopIconsOrder.FIRST : ShopIconsOrder.AFTER_MEDIA;
    }

    private static boolean supportsTaskMediaBurst(JSONObject frame) throws JSONException {
        return frame.has(TASK_MEDIA_BURST) && RemoteProtocol.integer(frame, TASK_MEDIA_BURST) == 1;
    }

    private static int bulkFeatures(JSONObject frame) throws JSONException {
        if (!supportsLanes(frame)) throw new JSONException("Unsupported bulk version");
        long offered = RemoteProtocol.integer(frame, "features");
        if (offered < 0 || offered > ALL_BULK_FEATURES) throw new JSONException("Invalid bulk features");
        return (int) offered;
    }

    private static int laneFeatures(BulkLane lane) {
        return switch (lane) {
            case COMBINED -> ALL_BULK_FEATURES;
            case HISTORY -> BULK_ACTIVITY;
            case MEDIA -> ALL_BULK_FEATURES & ~BULK_ACTIVITY;
        };
    }

    private int bulkCapabilities(BulkLane lane) {
        return laneFeatures(lane) & (BULK_ACTIVITY | (hooks.tasksVersion() == 1 ? BULK_TASKS : 0)
                | (hooks.journalVersion() == 1 ? BULK_JOURNAL : 0)
                | (hooks.appIconsVersion() == 1 ? BULK_ICONS : 0)
                | (hooks.profileVersion() == 1 ? BULK_PROFILE : 0));
    }

    private boolean exchangeBulk(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            BulkLane lane, int features, JSONObject remote, String retainedProfile, boolean taskMediaBurst,
            ShopIconsOrder shopIcons, boolean checkpoints) throws Exception {
        boolean activity = (features & BULK_ACTIVITY) != 0;
        bulkExchange = true;
        switch (lane) {
            case HISTORY -> {
                historyExchange = true;
                exchangeHistory(connection, peer, deadline, activity);
            }
            case MEDIA -> exchangeMedia(connection, peer, deadline, features, remote, retainedProfile,
                    taskMediaBurst, shopIcons, checkpoints);
            case COMBINED -> exchangeCombined(connection, peer, deadline, features, activity, remote,
                    retainedProfile, taskMediaBurst, shopIcons, checkpoints);
        }
        hooks.phase(PeerSyncDiagnostics.Phase.CONFIRMING);
        if (peer.localRole == RemoteProtocol.Role.DOM) {
            send(connection, message("bulk_done", peer), deadline);
            JSONObject ack = read(connection, deadline);
            requireType(ack, "bulk_done_ack", peer);
            boolean more = booleanMember(ack, "more");
            try { send(connection, message("bulk_done_complete", peer), deadline); }
            catch (IOException closedAfterReceipt) { /* The other peer confirmed the transfer. */ }
            return continuation || more;
        }
        requireType(read(connection, deadline), "bulk_done", peer);
        send(connection, message("bulk_done_ack", peer).put("more", continuation), deadline);
        terminalDrain(connection, "bulk_done_complete", peer, deadline);
        return continuation;
    }

    private void exchangeCombined(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            int features, boolean activity, JSONObject remote, String retainedProfile, boolean taskMediaBurst,
            ShopIconsOrder shopIcons, boolean checkpoints) throws Exception {
        // One bounded preview page can complete even if the remaining bulk work uses the session budget.
        if (shopIcons == ShopIconsOrder.FIRST) exchangeShopIcons(connection, peer, deadline, checkpoints);
        if (taskMediaBurst) {
            // Both peers agreed to prioritize Task downloads before optional history preparation.
            hooks.phase(PeerSyncDiagnostics.Phase.MEDIA);
            continuation |= hooks.tasks(connection, peer, deadline, PeerSyncLane.BULK, () -> {}, true);
        }
        if ((features & BULK_PROFILE) != 0) {
            hooks.phase(PeerSyncDiagnostics.Phase.MEDIA);
            exchangeBulkProfiles(connection, peer, deadline, remote, retainedProfile);
        }
        exchangeHistory(connection, peer, deadline, activity);
        exchangeContractAssets(connection, peer, deadline);
        if ((features & BULK_TASKS) != 0 && !taskMediaBurst)
            continuation |= hooks.tasks(connection, peer, deadline, PeerSyncLane.BULK, () -> {}, false);
        exchangeJournalAndAppIcons(connection, peer, deadline, features, false);
        if (shopIcons == ShopIconsOrder.AFTER_MEDIA) exchangeShopIcons(connection, peer, deadline, checkpoints);
    }

    private void exchangeHistory(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            boolean activity) throws Exception {
        hooks.phase(PeerSyncDiagnostics.Phase.HISTORY);
        hooks.prepareBulk(peer);
        if (peer.localRole == RemoteProtocol.Role.DOM) {
            pushState(connection, peer, deadline, activity, 1);
            pullState(connection, peer, deadline, activity, 1);
        } else {
            pullState(connection, peer, deadline, activity, 1);
            pushState(connection, peer, deadline, activity, 1);
        }
    }

    private void exchangeContractAssets(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline)
            throws Exception {
        hooks.phase(PeerSyncDiagnostics.Phase.MEDIA);
        if (peer.localRole == RemoteProtocol.Role.DOM) {
            pushAssets(connection, peer, deadline, false);
            pullAssets(connection, peer, deadline, false);
        } else {
            pullAssets(connection, peer, deadline, false);
            pushAssets(connection, peer, deadline, false);
        }
    }

    private void exchangeMedia(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline, int features,
            JSONObject remote, String retainedProfile, boolean taskMediaBurst, ShopIconsOrder shopIcons,
            boolean checkpoints) throws Exception {
        // Settings assets can unblock protection. Shop previews and visible Task downloads precede incidental media.
        exchangeContractAssets(connection, peer, deadline);
        if (shopIcons != ShopIconsOrder.NONE) exchangeShopIcons(connection, peer, deadline, checkpoints);
        if ((features & BULK_TASKS) != 0)
            continuation |= hooks.tasks(connection, peer, deadline, PeerSyncLane.BULK, () -> {}, taskMediaBurst);
        exchangeJournalAndAppIcons(connection, peer, deadline, features, true);
        if ((features & BULK_PROFILE) != 0)
            exchangeBulkProfiles(connection, peer, deadline, remote, retainedProfile);
    }

    private void exchangeJournalAndAppIcons(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            int features, boolean mediaOnly) throws Exception {
        if ((features & BULK_JOURNAL) != 0)
            continuation |= hooks.journal(connection, peer, deadline, PeerSyncLane.BULK, () -> {});
        if ((features & BULK_ICONS) != 0) {
            checkActive(peer);
            boolean progressed = hooks.exchangeBulkIcons(connection, peer, deadline);
            if (peer.localRole == RemoteProtocol.Role.DOM && progressed
                    && (mediaOnly ? hooks.mediaNeeded(peer) : hooks.bulkNeeded(peer))) continuation = true;
        }
    }

    private void exchangeShopIcons(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            boolean checkpointImages) throws Exception {
        hooks.phase(PeerSyncDiagnostics.Phase.MEDIA);
        checkActive(peer);
        continuation |= hooks.pointsShopIcons(connection, peer, deadline, checkpointImages);
    }

    private void advertiseProfileHead(JSONObject frame, RemoteStore.Peer peer) throws Exception {
        frame.put(PROFILE_HEAD, profileDigest(RemoteProtocol.canonical(hooks.profile(peer,
                hooks.profileDetailsVersion() == 1, hooks.profileRoleVersion() == 1))));
    }

    private boolean profilePending(JSONObject frame, RemoteStore.Peer peer) throws JSONException {
        String digest = frame.getString(PROFILE_HEAD);
        if (!digest.matches("[0-9a-f]{64}")) throw new JSONException("Invalid profile head");
        return !digest.equals(savedProfileDigest(peer));
    }

    private String savedProfileDigest(RemoteStore.Peer peer) {
        try {
            String record = store.profile(peer.identity, peer.generation);
            return record.isEmpty() ? "" : profileDigest(record);
        } catch (IllegalArgumentException | IllegalStateException unreadable) {
            return "";
        }
    }

    private String advertiseBulkProfile(JSONObject frame, RemoteStore.Peer peer) throws JSONException {
        String digest = savedProfileDigest(peer);
        if (!digest.isEmpty()) frame.put(PROFILE_DIGEST, digest);
        if (hooks.profileDetailsVersion() == 1) frame.put("profileDetailsVersion", 1);
        if (hooks.profileRoleVersion() == 1) frame.put("profileRoleVersion", 1);
        return digest;
    }

    private void exchangeBulkProfiles(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            JSONObject remote, String retained) throws Exception {
        boolean details = profileDetailsVersion(remote) == 1 && hooks.profileDetailsVersion() == 1;
        boolean role = profileRoleVersion(remote) == 1 && hooks.profileRoleVersion() == 1;
        if (peer.localRole == RemoteProtocol.Role.SUB) receiveBulkProfile(connection, peer, deadline, retained, details, role);
        checkActive(peer);
        JSONObject profile = hooks.profile(peer, details, role);
        JSONObject frame = message("profile", peer);
        String digest = profileDigest(RemoteProtocol.canonical(profile));
        if (digest.equals(remote.opt(PROFILE_DIGEST))) {
            send(connection, frame.put(PROFILE_DIGEST, digest), deadline);
        } else {
            byte[] image = Base64.getDecoder().decode(profile.getString("avatar"));
            profile.put("avatar", "");
            frame.put("profile", profile);
            if (image.length == 0) send(connection, frame, deadline);
            else {
                connection.setReadTimeoutMillis(Math.min(10_000,remainingMillis(deadline)));
                PeerMediaFrame.write(connection, frame, image, true);
            }
        }
        if (peer.localRole == RemoteProtocol.Role.DOM) receiveBulkProfile(connection, peer, deadline, retained, details, role);
    }

    private void receiveBulkProfile(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            String retained, boolean details, boolean role) throws Exception {
        JSONObject frame = read(connection, deadline);
        requireType(frame, "profile", peer);
        checkActive(peer);
        if (frame.has(PROFILE_DIGEST)) {
            if (retained.isEmpty() || !retained.equals(frame.get(PROFILE_DIGEST)) || !retained.equals(savedProfileDigest(peer))
                    || frame.has("profile") || frame.has("bytes")) throw new JSONException("Unexpected profile reference");
            return;
        }
        JSONObject profile = frame.getJSONObject("profile");
        if (!profile.getString("avatar").isEmpty()) throw new JSONException("Unexpected inline profile image");
        if (frame.has("bytes")) {
            byte[] image = PeerMediaFrame.read(connection, frame, true, com.subhub.app.people.ProfileData.MAX_AVATAR_BYTES);
            profile.put("avatar", Base64.getEncoder().encodeToString(image));
        }
        checkActive(peer);
        RemoteProfiles.receive(store, peer, profile, details, role);
    }

    /** A peer advertising this optional digest can accept an exact reference in its normal profile frame. */
    private String advertiseRetainedProfile(JSONObject frame, RemoteStore.Peer peer) throws JSONException {
        String digest = retainedProfileDigest(peer);
        if (!digest.isEmpty()) frame.put(PROFILE_DIGEST, digest);
        return digest;
    }

    private String retainedProfileDigest(RemoteStore.Peer peer) {
        try {
            String record = store.profile(peer.identity, peer.generation);
            return record.length() >= MIN_PROFILE_REFERENCE_CHARS ? profileDigest(record) : "";
        } catch (IllegalArgumentException | IllegalStateException unreadable) {
            return ""; // A missing or unreadable cache must request the full record.
        }
    }

    private static String profileDigest(String record) {
        return RemoteProtocol.sha256(record.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void sendProfile(PeerTransport.Connection connection, RemoteStore.Peer peer, JSONObject hello,
            boolean details, boolean roleIdentity, long deadline) throws Exception {
        requirePeer(connection, peer);
        JSONObject profile = hooks.profile(peer, details, roleIdentity);
        JSONObject frame = message("profile", peer);
        Object known = hello.opt(PROFILE_DIGEST);
        if (known instanceof String && ((String) known).matches("[0-9a-f]{64}")
                && known.equals(profileDigest(RemoteProtocol.canonical(profile)))) {
            frame.put(PROFILE_DIGEST, known);
        } else {
            frame.put("profile", profile);
        }
        send(connection, frame, deadline);
    }

    private void receiveProfile(PeerTransport.Connection connection, RemoteStore.Peer peer, String advertisedDigest,
            boolean details, boolean roleIdentity, long deadline) throws Exception {
        JSONObject frame = read(connection, deadline);
        requireType(frame, "profile", peer);
        requirePeer(connection, peer);
        if (frame.has(PROFILE_DIGEST)) {
            if (frame.has("profile") || advertisedDigest.isEmpty()
                    || !advertisedDigest.equals(frame.get(PROFILE_DIGEST))
                    || !advertisedDigest.equals(retainedProfileDigest(peer))) {
                throw new JSONException("Unexpected profile reference");
            }
        } else if (RemoteProfiles.receive(store, peer, frame.getJSONObject("profile"), details, roleIdentity)) {
            recordDataPresence(peer);
        }
    }

    public void sendRevocation(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline) throws Exception {
        store.authorityAccess(()->{RemoteStore.Peer current=store.peer(peer.identity,peer.generation);if(current==null||current.state!=RemoteStore.State.REVOKED||current.localRole!=peer.localRole||!store.canExchange(current))throw new SecurityException("Current revocation required");return null;});
        if(peer.state!=RemoteStore.State.REVOKED || !peer.identity.equals(connection.authenticatedPeerIdentity()))throw new SecurityException("Invalid revocation target");
        send(connection,message("revoke",peer),deadline);requireType(read(connection,deadline),"revoke_ack",peer);
        store.putMetadata(peer.identity,peer.generation,"revocation_delivered","true");
        try{send(connection,message("revoke_complete",peer),deadline);}catch(IOException closedAfterReceipt){/* Revocation receipt is already durable. */}
    }
    public void receiveRevocation(PeerTransport.Connection connection,JSONObject frame,long deadline) throws Exception {
        RemoteStore.Peer peer=store.peer(connection.authenticatedPeerIdentity(),RemoteProtocol.identifier(frame.getString("generation")));
        if(peer==null||!store.canExchange(peer))throw new SecurityException("Unknown relationship");requireType(frame,"revoke",peer);
        store.revokeAuthenticatedPeer(connection,peer);store.putMetadata(peer.identity,peer.generation,"revocation_delivered","true");
        send(connection,message("revoke_ack",peer),deadline);terminalDrain(connection,"revoke_complete",peer,deadline);
    }

    private void terminalDrain(PeerTransport.Connection connection,String type,RemoteStore.Peer peer,long deadline)throws Exception {
        // A QUIC connection close can overtake buffered stream bytes. Keep the reply alive until its receipt.
        try{requireType(read(connection,deadline),type,peer);}catch(IOException closedAfterReply){/* The terminal application state is already committed. */}
    }

    private void receiveDisplayName(JSONObject frame, RemoteStore.Peer peer) throws JSONException {
        if (!frame.has("displayName")) return;
        Object raw = frame.get("displayName");
        if (!(raw instanceof String) || ((String) raw).length() > com.subhub.app.people.ProfileNames.MAX_LENGTH)
            throw new JSONException("Invalid display name");
        store.updateDisplayName(peer.identity, peer.generation, (String) raw);
    }

    private static long journalVersion(JSONObject frame) throws JSONException {
        if (!frame.has("journalVersion")) return 0;
        long version = RemoteProtocol.integer(frame, "journalVersion");
        if (version <= 0) throw new JSONException("Invalid Journal capability");
        return version;
    }

    private static long journalTitlesVersion(JSONObject frame) throws JSONException {
        if (!frame.has("journalTitlesVersion")) return 0;
        long version = RemoteProtocol.integer(frame, "journalTitlesVersion");
        if (version <= 0) throw new JSONException("Invalid Journal title capability");
        return version;
    }

    private static long profileRoleVersion(JSONObject frame) throws JSONException {
        if (!frame.has("profileRoleVersion")) return 0;
        long version = RemoteProtocol.integer(frame, "profileRoleVersion");
        if (version <= 0) throw new JSONException("Invalid profile role capability");
        return version;
    }

    private static long profileDetailsVersion(JSONObject frame) throws JSONException {
        if (!frame.has("profileDetailsVersion")) return 0;
        long version = RemoteProtocol.integer(frame, "profileDetailsVersion");
        if (version <= 0) throw new JSONException("Invalid profile details capability");
        return version;
    }

    private static long profileVersion(JSONObject frame) throws JSONException {
        if (!frame.has("profileVersion")) return 0;
        long version = RemoteProtocol.integer(frame, "profileVersion");
        if (version <= 0) throw new JSONException("Invalid profile capability");
        return version;
    }

    private static long activityVersion(JSONObject frame)throws JSONException {
        if(!frame.has("activityVersion"))return 0;
        long version=RemoteProtocol.integer(frame,"activityVersion");
        if(version<=0)throw new SecurityException("Invalid activity capability");return version;
    }

    private static long cancelVersion(JSONObject frame) throws JSONException {
        if (!frame.has("taskCancelVersion")) return 0;
        long value = RemoteProtocol.integer(frame, "taskCancelVersion");
        if (value <= 0) throw new SecurityException("Invalid task cancellation capability");
        return value;
    }

    private static long tasksVersion(JSONObject frame) throws JSONException {
        if (!frame.has("tasksVersion")) return 0;
        long value = RemoteProtocol.integer(frame,"tasksVersion");
        if (value <= 0) throw new SecurityException("Invalid Tasks capability");
        return value;
    }

    private boolean rememberTaskEdits(RemoteStore.Peer peer, JSONObject frame, boolean tasks) throws JSONException {
        long remote = frame.has("taskEditVersion") ? RemoteProtocol.integer(frame, "taskEditVersion") : 0;
        if (frame.has("taskEditVersion") && remote <= 0) throw new SecurityException("Invalid task edit capability");
        boolean edits = tasks && remote == TaskPeer.EDIT_VERSION && hooks.taskEditVersion() == TaskPeer.EDIT_VERSION;
        String version = edits ? Integer.toString(TaskPeer.EDIT_VERSION) : "0";
        synchronized (store) {
            if (version.equals(store.metadata(peer.identity, peer.generation, TaskPeer.EDIT_CAPABILITY, "0"))) return edits;
            store.putMetadata(peer.identity, peer.generation, TaskPeer.EDIT_CAPABILITY, version);
        }
        hooks.taskEditCapabilityChanged();
        return edits;
    }

    private boolean rememberTaskRevisions(RemoteStore.Peer peer, JSONObject frame, boolean edits) throws JSONException {
        long remote = frame.has("taskRevisionVersion") ? RemoteProtocol.integer(frame, "taskRevisionVersion") : 0;
        if (frame.has("taskRevisionVersion") && remote <= 0) throw new SecurityException("Invalid task revision capability");
        boolean revisions = edits && remote == TaskPeer.REVISION_VERSION && hooks.taskRevisionVersion() == TaskPeer.REVISION_VERSION;
        String version = revisions ? Integer.toString(TaskPeer.REVISION_VERSION) : "0";
        boolean changed = store.authorityAccess(() -> {
            synchronized (store) {
                RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
                if (current == null || current.state != RemoteStore.State.ACTIVE || current.localRole != peer.localRole
                        || !store.canExchange(current)) throw new SecurityException("Pairing revoked");
                if (version.equals(store.metadata(peer.identity, peer.generation, TaskPeer.REVISION_CAPABILITY, "0")))
                    return false;
                store.putMetadata(peer.identity, peer.generation, TaskPeer.REVISION_CAPABILITY, version);
                return true;
            }
        });
        if (changed) hooks.taskRevisionCapabilityChanged();
        return revisions;
    }

    private boolean rememberTaskRefusalCosts(RemoteStore.Peer peer, JSONObject frame, boolean taskPoints) throws JSONException {
        long remote = frame.has("taskRefusalCostVersion") ? RemoteProtocol.integer(frame, "taskRefusalCostVersion") : 0;
        if (frame.has("taskRefusalCostVersion") && remote <= 0) throw new SecurityException("Invalid task refusal cost capability");
        boolean support = taskPoints && remote == TaskPeer.REFUSAL_COST_VERSION
                && hooks.taskRefusalCostVersion() == TaskPeer.REFUSAL_COST_VERSION;
        boolean changed = store.authorityAccess(() -> {
            synchronized (store) {
                RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
                if (current == null || current.state != RemoteStore.State.ACTIVE || current.localRole != peer.localRole)
                    throw new SecurityException("Pairing revoked");
                return rememberCapability(peer, TaskPeer.REFUSAL_COST_CAPABILITY,
                        support ? Integer.toString(TaskPeer.REFUSAL_COST_VERSION) : "0");
            }
        });
        if (changed) hooks.taskRefusalCostCapabilityChanged();
        return support;
    }

    static boolean taskNoDeadlineNegotiated(JSONObject frame, boolean tasks, int localVersion) throws JSONException {
        return taskAuthoringCapabilityNegotiated(frame, TASK_NO_DEADLINE_VERSION, tasks, localVersion,
                TaskPeer.NO_DEADLINE_VERSION);
    }

    static boolean taskLateSubmissionNegotiated(JSONObject frame, boolean tasks, int localVersion) throws JSONException {
        return taskAuthoringCapabilityNegotiated(frame, TASK_LATE_SUBMISSION_VERSION, tasks, localVersion,
                TaskPeer.LATE_SUBMISSION_VERSION);
    }

    private static boolean taskAuthoringCapabilityNegotiated(JSONObject frame, String field, boolean tasks,
            int localVersion, int supportedVersion) throws JSONException {
        if (!frame.has(field)) return false;
        long remote = RemoteProtocol.integer(frame, field);
        if (remote <= 0) throw new SecurityException("Invalid task authoring capability");
        return tasks && remote == supportedVersion && localVersion == supportedVersion;
    }

    private boolean rememberTaskNoDeadline(RemoteStore.Peer peer, JSONObject frame, boolean tasks) throws JSONException {
        boolean support = taskNoDeadlineNegotiated(frame, tasks, hooks.taskNoDeadlineVersion());
        return rememberTaskAuthoringCapability(peer, TaskPeer.NO_DEADLINE_CAPABILITY, TaskPeer.NO_DEADLINE_VERSION,
                support, hooks::taskNoDeadlineCapabilityChanged);
    }

    private boolean rememberTaskLateSubmission(RemoteStore.Peer peer, JSONObject frame, boolean tasks)
            throws JSONException {
        boolean support = taskLateSubmissionNegotiated(frame, tasks, hooks.taskLateSubmissionVersion());
        return rememberTaskAuthoringCapability(peer, TaskPeer.LATE_SUBMISSION_CAPABILITY, TaskPeer.LATE_SUBMISSION_VERSION,
                support, hooks::taskLateSubmissionCapabilityChanged);
    }

    private boolean rememberTaskAuthoringCapability(RemoteStore.Peer peer, String capability, int version,
            boolean support, Runnable capabilityChanged) {
        boolean changed = store.authorityAccess(() -> {
            synchronized (store) {
                RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
                if (current == null || current.state != RemoteStore.State.ACTIVE || current.localRole != peer.localRole
                        || !store.canExchange(current)) throw new SecurityException("Pairing revoked");
                return rememberCapability(peer, capability, support ? Integer.toString(version) : "0");
            }
        });
        if (changed) capabilityChanged.run();
        return support;
    }

    private PointsOrder rememberPoints(RemoteStore.Peer peer, JSONObject frame) throws JSONException {
        long remoteVersion = frame.has("pointsVersion") ? RemoteProtocol.integer(frame, "pointsVersion") : 0;
        if (frame.has("pointsVersion") && remoteVersion <= 0) throw new JSONException("Invalid Points capability");
        boolean supported = hooks.pointsVersion() == PointsPeer.VERSION && remoteVersion == PointsPeer.VERSION;
        boolean cancellation = supported && pointsCancellation(frame);
        boolean timedEffects = supported && hooks.pointsTimedEffectsSupported() && frame.has(PointsPeer.TIMED_EFFECTS)
                && RemoteProtocol.integer(frame, PointsPeer.TIMED_EFFECTS) == 1;
        boolean changed = store.authorityAccess(() -> {
            synchronized (store) {
                RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
                if (current == null || current.state != RemoteStore.State.ACTIVE || current.localRole != peer.localRole)
                    throw new SecurityException("Pairing revoked");
                String value = supported ? "1" : "0";
                boolean pointsChanged = rememberCapability(peer, PointsPeer.CAPABILITY, value);
                boolean cancelChanged = rememberCapability(peer, PointsPeer.CANCELLATION, cancellation ? "1" : "0");
                boolean effectsChanged = rememberCapability(peer, PointsPeer.TIMED_EFFECTS, timedEffects ? "1" : "0");
                return pointsChanged || cancelChanged || effectsChanged;
            }
        });
        if (changed) RemoteUi.configurationChanged();
        if (!supported) return PointsOrder.UNSUPPORTED;
        if (hooks.pointsPriorityVersion() != 1 || !frame.has(POINTS_PRIORITY)) return PointsOrder.LEGACY;
        long priorityVersion = RemoteProtocol.integer(frame, POINTS_PRIORITY);
        if (priorityVersion <= 0) throw new JSONException("Invalid Points priority capability");
        return priorityVersion == 1 ? PointsOrder.AFTER_TASKS : PointsOrder.LEGACY;
    }

    private boolean pointsCancellation(JSONObject frame) throws JSONException {
        return hooks.pointsCancelVersion() == 1 && frame.has("pointsCancelVersion")
                && RemoteProtocol.integer(frame, "pointsCancelVersion") == 1;
    }

    private boolean supportsPointsProjectionDelta(JSONObject frame) throws JSONException {
        return hooks.pointsProjectionDeltaVersion() == PointsPeer.PROJECTION_DELTA_VERSION
                && frame.has(POINTS_PROJECTION_DELTA)
                && RemoteProtocol.integer(frame, POINTS_PROJECTION_DELTA) == PointsPeer.PROJECTION_DELTA_VERSION;
    }

    private boolean rememberCapability(RemoteStore.Peer peer, String key, String value) {
        if (value.equals(store.metadata(peer.identity, peer.generation, key, "0"))) return false;
        store.putMetadata(peer.identity, peer.generation, key, value);
        return true;
    }

    private static long extraTimeVersion(JSONObject frame) throws JSONException {
        if (!frame.has("extraTimeVersion")) return 0;
        long value = RemoteProtocol.integer(frame, "extraTimeVersion");
        if (value <= 0) throw new SecurityException("Invalid extra-time capability");
        return value;
    }

    private boolean supportsExtraTimeStateReferences(JSONObject frame) throws JSONException {
        return hooks.extraTimeStateReferenceVersion() == ExtraTimePeer.STATE_REFERENCE_VERSION
                && frame.has(EXTRA_TIME_STATE_REFERENCE)
                && RemoteProtocol.integer(frame, EXTRA_TIME_STATE_REFERENCE) == ExtraTimePeer.STATE_REFERENCE_VERSION;
    }

    private ExtraTimeOrder extraTimeOrder(JSONObject frame) throws JSONException {
        if (extraTimeVersion(frame) != 1 || hooks.extraTimeVersion() != 1) return ExtraTimeOrder.UNSUPPORTED;
        if (hooks.extraTimePriorityVersion() != 1 || !frame.has(EXTRA_TIME_PRIORITY)) return ExtraTimeOrder.LEGACY;
        long version = RemoteProtocol.integer(frame, EXTRA_TIME_PRIORITY);
        if (version <= 0) throw new JSONException("Invalid Extra Time priority capability");
        return version == 1 ? ExtraTimeOrder.EARLY : ExtraTimeOrder.LEGACY;
    }

    private boolean rememberAppScopes(RemoteStore.Peer peer, JSONObject frame) throws JSONException {
        appScopesNegotiated = hooks.appScopesSupported() && frame.has(AppScopeContractFields.WIRE_VERSION)
                && RemoteProtocol.integer(frame, AppScopeContractFields.WIRE_VERSION) == 1;
        if (appScopesNegotiated != AppScopeContractFields.capability(store, peer)) {
            store.putMetadata(peer.identity, peer.generation, AppScopeContractFields.VERSION,
                    appScopesNegotiated ? "1" : "0");
            RemoteUi.configurationChanged();
        }
        return appScopesNegotiated;
    }

    private boolean rememberGag(RemoteStore.Peer peer, JSONObject frame) throws JSONException {
        boolean supported = hooks.gagRulesSupported() && frame.has("gagVersion")
                && RemoteProtocol.integer(frame, "gagVersion") == 1;
        boolean pairs = supported && hooks.gagPairsSupported() && frame.has("gagPairsVersion")
                && RemoteProtocol.integer(frame, "gagPairsVersion") == 1;
        boolean options = pairs && hooks.gagPairOptionsSupported() && frame.has("gagPairOptionsVersion")
                && RemoteProtocol.integer(frame, "gagPairOptionsVersion") == 1;
        String version = supported ? "1" : "0";
        String pairsValue = pairs ? "1" : "0";
        String optionsValue = options ? "1" : "0";
        boolean invalidated = false;
        try {
            synchronized (store) {
                boolean versionChanged = !version.equals(store.metadata(peer.identity, peer.generation, GagContractFields.VERSION, "0"));
                boolean pairsChanged = !pairsValue.equals(store.metadata(peer.identity, peer.generation, GagContractFields.PAIRS_VERSION, "0"));
                boolean optionsChanged = !optionsValue.equals(store.metadata(peer.identity, peer.generation, GagContractFields.PAIR_OPTIONS_VERSION, "0"));
                if (!versionChanged && !pairsChanged && !optionsChanged) return supported;
                hooks.gagCapabilityChanged(peer);
                invalidated = true;
                if (versionChanged) store.putMetadata(peer.identity, peer.generation, GagContractFields.VERSION, version);
                if (pairsChanged) store.putMetadata(peer.identity, peer.generation, GagContractFields.PAIRS_VERSION, pairsValue);
                if (optionsChanged) store.putMetadata(peer.identity, peer.generation, GagContractFields.PAIR_OPTIONS_VERSION, optionsValue);
            }
        } finally {
            if (invalidated) RemoteUi.configurationChanged();
        }
        return supported;
    }

    private static long appIconsVersion(JSONObject frame) throws JSONException {
        if (!frame.has("appIconsVersion")) return 0;
        long value=RemoteProtocol.integer(frame,"appIconsVersion");
        if (value<=0) throw new SecurityException("Invalid app icon capability");
        return value;
    }

    private static boolean supportsFullAccess(JSONObject frame) {
        Object version = frame.opt("fullAccessVersion");
        return version instanceof Integer && ((Integer) version) == FullAccessChannel.VERSION
                || version instanceof Long && ((Long) version) == FullAccessChannel.VERSION;
    }

    private void rememberFullAccess(RemoteStore.Peer peer, JSONObject frame) {
        if (peer.localRole == RemoteProtocol.Role.DOM)
            store.putMetadata(peer.identity, peer.generation, "full_access_version", supportsFullAccess(frame) ? "1" : "0");
    }

    private static long phasePlanVersion(JSONObject frame) throws JSONException {
        if (!frame.has("phasePlanVersion")) return 0;
        long value = RemoteProtocol.integer(frame, "phasePlanVersion");
        if (value <= 0) throw new JSONException("Invalid phase plan capability");
        return value;
    }

    static boolean core(RemoteProtocol.Stream stream) {
        return stream == RemoteProtocol.Stream.CONFIGURATION || stream == RemoteProtocol.Stream.COMMAND_RESULT
                || stream == RemoteProtocol.Stream.RUNTIME || stream == RemoteProtocol.Stream.BASELINE;
    }

    private boolean exchange(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline,boolean activity,boolean tasks,boolean journal,boolean controls,boolean appIcons,boolean priority,ExtraTimeOrder extraTime,PointsOrder points) throws Exception {
        hooks.prepare(peer);
        // Extra Time decisions use the Sub's applied allowance. Both peers observe the same Sub
        // configuration readiness, while the Dom's mirrored assets do not change that allowance.
        boolean phased = priority || extraTime == ExtraTimeOrder.EARLY;
        boolean extraTimePending = extraTime != ExtraTimeOrder.UNSUPPORTED;
        if(peer.localRole==RemoteProtocol.Role.DOM) {
            if (phased) {
                int outgoing=pushState(connection,peer,deadline,activity,0);
                int incoming=pullState(connection,peer,deadline,activity,0);
                // A START for a new revision must not be rejected just because its assets arrived later.
                boolean remoteReady=true,localReady=true;
                if((outgoing&NEEDS_ASSETS)!=0)remoteReady=pushAssets(connection,peer,deadline,true);
                if((incoming&NEEDS_ASSETS)!=0)localReady=pullAssets(connection,peer,deadline,true);
                if (controls) { checkActive(peer); hooks.sessionControl(connection,peer,deadline,remoteReady&&localReady); }
                if (extraTime == ExtraTimeOrder.EARLY && remoteReady) {
                    checkActive(peer);
                    hooks.extraTime(connection, peer, deadline, extraTimeStateReferences);
                    extraTimePending = false;
                }
                if((outgoing&BULK_PENDING)!=0)pushState(connection,peer,deadline,activity,1);
                if((incoming&BULK_PENDING)!=0)pullState(connection,peer,deadline,activity,1);
            } else {
                push(connection,peer,deadline,activity);
                pull(connection,peer,deadline,activity);
            }
            if (tasks) continuation |= hooks.tasks(connection,peer,deadline);
            if (points == PointsOrder.AFTER_TASKS) continuation |= hooks.points(connection, peer, deadline, pointsProjectionDelta);
            if (journal) continuation |= journal(connection,peer,deadline);
            if (controls && !phased) hooks.sessionControl(connection,peer,deadline);
            if (appIcons) { checkActive(peer); hooks.appIcons(connection,peer,deadline); }
            if (extraTimePending) { checkActive(peer); hooks.extraTime(connection,peer,deadline,extraTimeStateReferences); }
            if (points == PointsOrder.LEGACY) continuation |= hooks.points(connection, peer, deadline, pointsProjectionDelta);
            send(connection,message("done",peer),deadline);
            JSONObject doneAck = read(connection, deadline);
            requireType(doneAck, "done_ack", peer);
            receivePresence(connection, doneAck);
            try{send(connection,message("done_complete",peer),deadline);}catch(IOException closedAfterReceipt){/* Both peers have acknowledged the exchange. */}
        } else {
            if (phased) {
                int incoming=pullState(connection,peer,deadline,activity,0);
                hooks.prepare(peer);
                int outgoing=pushState(connection,peer,deadline,activity,0);
                boolean localReady=true,remoteReady=true;
                if((incoming&NEEDS_ASSETS)!=0)localReady=pullAssets(connection,peer,deadline,true);
                if((outgoing&NEEDS_ASSETS)!=0)remoteReady=pushAssets(connection,peer,deadline,true);
                if (controls) { checkActive(peer); hooks.sessionControl(connection,peer,deadline,remoteReady&&localReady); }
                if (extraTime == ExtraTimeOrder.EARLY && localReady) {
                    checkActive(peer);
                    hooks.extraTime(connection, peer, deadline, extraTimeStateReferences);
                    extraTimePending = false;
                }
                if((incoming&BULK_PENDING)!=0)pullState(connection,peer,deadline,activity,1);
                if((outgoing&BULK_PENDING)!=0)pushState(connection,peer,deadline,activity,1);
            } else {
                pull(connection,peer,deadline,activity);
                hooks.prepare(peer);
                push(connection,peer,deadline,activity);
            }
            if (tasks) continuation |= hooks.tasks(connection,peer,deadline);
            if (points == PointsOrder.AFTER_TASKS) continuation |= hooks.points(connection, peer, deadline, pointsProjectionDelta);
            if (journal) continuation |= journal(connection,peer,deadline);
            if (controls && !phased) hooks.sessionControl(connection,peer,deadline);
            if (appIcons) { checkActive(peer); hooks.appIcons(connection,peer,deadline); }
            if (extraTimePending) { checkActive(peer); hooks.extraTime(connection,peer,deadline,extraTimeStateReferences); }
            if (points == PointsOrder.LEGACY) continuation |= hooks.points(connection, peer, deadline, pointsProjectionDelta);
            JSONObject done = read(connection, deadline);
            requireType(done, "done", peer);
            receivePresence(connection, done);
            send(connection,message("done_ack",peer),deadline);
            terminalDrain(connection,"done_complete",peer,deadline);
        }
        hooks.complete(peer);store.synced(peer.identity,peer.generation,System.currentTimeMillis());
        return continuation;
    }

    private boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
        return journal(connection, peer, deadline, PeerSyncLane.COMBINED, () -> {});
    }

    private boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            PeerSyncLane lane, Runnable mediaPending) throws Exception {
        requirePeer(connection, peer);
        store.authorityAccess(() -> {
          synchronized (store) {
            RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
            if (current == null || current.state != RemoteStore.State.ACTIVE || current.localRole != peer.localRole)
                throw new SecurityException("Pairing revoked");
            String projection = store.metadata(peer.identity, peer.generation, "journal_titles_version", "0");
            if (!projection.equals(store.metadata(peer.identity, peer.generation, "journal_titles_projection", "0"))) {
                if ("1".equals(projection)) hooks.journalTitlesUpgraded(peer);
                // Queue first: an interruption before this marker safely coalesces the same audience again.
                store.putMetadata(peer.identity, peer.generation, "journal_titles_projection", projection);
            }
          }
          return null;
        });
        return hooks.journal(connection, peer, deadline, lane, mediaPending, syncBlocks);
    }

    private void push(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline,boolean activity) throws Exception {
        pushState(connection,peer,deadline,activity,-1);
        pushAssets(connection,peer,deadline,false);
    }

    private int pushState(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            boolean activity, int phase) throws Exception {
        return pushState(connection, peer, deadline, activity, phase, false);
    }

    private int pushState(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            boolean activity, int phase, boolean subNeedsAssets) throws Exception {
        int batches=0;
        int limit=bulkExchange?BULK_BATCH_LIMIT:phase==0?16:phase==1?48:MAX_BATCHES;
        Set<RemoteProtocol.Stream> withheld = EnumSet.noneOf(RemoteProtocol.Stream.class);
        Set<RemoteProtocol.Stream> progressed = EnumSet.noneOf(RemoteProtocol.Stream.class);
        // Round-robin low-priority streams before starting media, so a busy stream cannot starve the others.
        int rounds = bulkExchange ? BULK_STREAM_BURST : 1;
        RemoteProtocol.Stream[] streams = {RemoteProtocol.Stream.CONFIGURATION,
                RemoteProtocol.Stream.COMMAND_RESULT,RemoteProtocol.Stream.RUNTIME,RemoteProtocol.Stream.BASELINE,
                RemoteProtocol.Stream.EVENTS,RemoteProtocol.Stream.STATS,RemoteProtocol.Stream.APP_CATALOG,
                RemoteProtocol.Stream.DAILY,RemoteProtocol.Stream.APP_USAGE};
        for (int round = 0; round < rounds; round++) {
            int beforeRound = batches;
            for (RemoteProtocol.Stream stream : streams) {
                if(stream.writer!=peer.localRole) continue;
                if(phase>=0 && core(stream)!=(phase==0)) continue;
                if(stream==RemoteProtocol.Stream.EVENTS&&!activity)continue;
                if (withheld.contains(stream)) continue;
                while (batches < limit) {
                    checkActive(peer);
                    if(!store.hasPendingBatch(peer.identity,peer.generation,stream)) break;
                    RemoteProtocol.Batch batch=store.nextBatch(peer.identity,peer.generation,stream);
                    if(batch.changes.isEmpty()) break;
                    // A later capability handshake can resume these exact rows and their acknowledgments.
                    var required = GagContractFields.requiredByBatch(batch);
                    var capability = GagContractFields.capability(store, peer);
                    if ((required.supports(GagContractFields.Capability.PAIRS) && !capability.supports(required))
                            || (!appScopesNegotiated && AppScopeContractFields.requiredByBatch(batch))) {
                        withheld.add(stream);
                        break;
                    }
                    boolean sectionCandidate=phase==0&&(stream==RemoteProtocol.Stream.CONFIGURATION||stream==RemoteProtocol.Stream.BASELINE);
                    if (sectionCandidate && capability == GagContractFields.Capability.NONE
                            && required != GagContractFields.Capability.NONE) sectionCandidate=false;
                    RemoteSectionTransfer.EncodedOffer encoded=sectionCandidate?RemoteSectionTransfer.encodeOffer(batch,sectionBasis(peer,true)):null;
                    if (syncBlocks) encoded = chooseBatchFrame(batch, encoded);
                    JSONObject offered=encoded==null?batch.json():encoded.frame;
                    if(encoded==null)send(connection,offered,deadline);else sendEncoded(connection,encoded.encoded,deadline);
                    JSONObject receipt=read(connection,deadline);
                    if("section_full".equals(receipt.optString("type"))) {
                        if(!"section_batch".equals(offered.optString("type")))throw new IOException("Unexpected section fallback");
                        RemoteSectionTransfer.requireFullRequest(receipt,batch);
                        checkActive(peer);sendEncoded(connection,encoded.fullEncoded,deadline);
                        receipt=read(connection,deadline);
                    }
                    if (store.acknowledge(peer.identity, RemoteProtocol.Ack.parse(receipt))) progressed.add(stream);
                    store.markSent(peer.identity,batch);
                    batches++;
                    if (bulkExchange) break;
                }
            }
            if (batches == beforeRound || batches == limit) break;
        }
        for (RemoteProtocol.Stream stream : progressed) {
            if (withheld.contains(stream)) continue;
            if (store.hasPendingBatch(peer.identity, peer.generation, stream)
                    || (stream == RemoteProtocol.Stream.EVENTS && hooks.unpublishedActivity(peer))) {
                continuation = true;
                break;
            }
        }
        JSONObject heads = store.outgoingHeads(peer.identity,peer.generation,activity, stream -> inPhase(phase, stream));
        for (RemoteProtocol.Stream stream : withheld) heads.put(stream.name(), -1);
        JSONObject complete=message("state_complete",peer).put("heads",heads);
        boolean bulk=phase==0&&hasBulk(peer,activity);
        if(phase>=0) complete.put("phase",phase);
        if (phase == 0) {
            complete.put("bulkPending", bulk);
            if (hooks.splitLanes() && peer.localRole == RemoteProtocol.Role.SUB)
                complete.put("configurationAssetsPending", subNeedsAssets);
        }
        send(connection,complete,deadline);
        if (hooks.splitLanes()) return bulk ? BULK_PENDING : 0;
        if(phase>=0) {
            JSONObject receipt=read(connection,deadline);requireType(receipt,"state_ack",peer);
            if(RemoteProtocol.integer(receipt,"phase")!=phase)throw new IOException("Unmatched state receipt");
            if(phase==0) {
                Object pending=receipt.get("assetsPending");
                if(!(pending instanceof Boolean))throw new IOException("Invalid asset prerequisite receipt");
                return ((Boolean)pending?NEEDS_ASSETS:0)|(bulk?BULK_PENDING:0);
            }
        }
        return 0;
    }

    private RemoteSectionTransfer.EncodedOffer chooseBatchFrame(RemoteProtocol.Batch batch,
            RemoteSectionTransfer.EncodedOffer section)
            throws IOException, JSONException {
        JSONObject full = section == null ? batch.json() : section.full;
        JSONArray positional = BATCH_ROWS.encode(full.getJSONArray("changes"));
        if (positional == null) return section;
        if (section == null) {
            byte[] baseline = encodeBatchFrame(full);
            section = new RemoteSectionTransfer.EncodedOffer(full, baseline, full, baseline);
        }
        JSONObject compact = new JSONObject(full, BATCH_HEADER);
        compact.put("type", SYNC_BLOCK).put("changes", positional);
        byte[] encoded = encodeBatchFrame(compact);
        return encoded.length < section.encoded.length
                ? new RemoteSectionTransfer.EncodedOffer(compact, encoded, full, section.fullEncoded) : section;
    }

    private byte[] encodeBatchFrame(JSONObject frame) throws IOException {
        var output = new ByteArrayOutputStream();
        if (bulkExchange) RemoteProtocol.writeBulkBatch(output, frame);
        else RemoteProtocol.write(output, frame);
        return output.toByteArray();
    }

    private RemoteProtocol.Batch restoreBatch(JSONObject frame, int phase) throws IOException, JSONException {
        if (!syncBlocks || phase < 0 || phase == 1 && !historyExchange)
            throw new IOException("Sync blocks were not negotiated");
        JSONArray rows = BATCH_ROWS.decode(frame.getJSONArray("changes"), RemoteProtocol.MAX_BATCH_RECORDS,
                MAX_BATCH_ROW_BYTES, RemoteProtocol.MAX_FRAME_BYTES);
        frame.put("type", "batch").put("changes", rows);
        if (RemoteProtocol.canonical(frame).getBytes(StandardCharsets.UTF_8).length > RemoteProtocol.MAX_FRAME_BYTES)
            throw new IOException("Expanded sync block frame too large");
        return RemoteProtocol.Batch.parse(frame);
    }

    private boolean hasBulk(RemoteStore.Peer peer,boolean activity) throws Exception {
        for(RemoteProtocol.Stream stream:RemoteProtocol.Stream.values()) {
            if(stream.writer!=peer.localRole||core(stream)||stream==RemoteProtocol.Stream.CONTRACTS)continue;
            if(stream==RemoteProtocol.Stream.EVENTS&&!activity)continue;
            if(store.hasPendingBatch(peer.identity,peer.generation,stream))return true;
        }
        return false;
    }

    private JSONObject sectionBasis(RemoteStore.Peer peer,boolean sending) throws JSONException {
        // The opposite direction already retains this document under the same peer generation.
        if(sending) {
            if(peer.localRole==RemoteProtocol.Role.DOM)
                return store.mirrored(peer.identity,peer.generation,RemoteProtocol.Stream.BASELINE,"active");
            JSONObject desired=store.mirrored(peer.identity,peer.generation,RemoteProtocol.Stream.CONFIGURATION,"desired");
            return desired==null?null:desired.optJSONObject("configuration");
        }
        RemoteProtocol.Stream stream=peer.localRole==RemoteProtocol.Role.DOM?RemoteProtocol.Stream.CONFIGURATION:RemoteProtocol.Stream.BASELINE;
        String key=stream==RemoteProtocol.Stream.CONFIGURATION?"desired":"active";
        for(RemoteProtocol.Change row:store.published(peer.identity,peer.generation,stream))
            if(key.equals(row.key)&&!row.deleted) {
                JSONObject body=new JSONObject(row.body);
                return stream==RemoteProtocol.Stream.CONFIGURATION?body.optJSONObject("configuration"):body;
            }
        return null;
    }

    private boolean pushAssets(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline,boolean readiness) throws Exception {
        JSONObject wanted=read(connection,deadline);requireType(wanted,"asset_wants",peer);
        JSONArray rows=wanted.getJSONArray("assets");
        if(rows.length()>MAX_ASSET_REQUESTS) throw new IOException("Too many asset requests");
        if (bulkExchange && rows.length() == 0) return true;
        int chunks=0;
        int chunkLimit = bulkExchange ? PeerSyncLane.BULK.chunkLimit(MAX_ASSET_CHUNKS) : MAX_ASSET_CHUNKS;
        boolean deferred = false;
        for(int i=0;i<rows.length();i++) {
            checkActive(peer);
            JSONObject row=rows.getJSONObject(i);
            AssetNeed need=new AssetNeed(row.getString("hash"),RemoteProtocol.integer(row,"length"),RemoteProtocol.integer(row,"offset"));
            RemoteAssets source=hooks.assets(peer);
            if(source==null || !source.isComplete(need.hash) || source.length(need.hash)!=need.length) {
                send(connection,message("asset_unavailable",peer).put("hash",need.hash),deadline);continue;
            }
            long offset=need.offset;
            while(offset<need.length && chunks<chunkLimit && remainingMillis(deadline)>1500) {
                checkActive(peer);
                byte[] bytes=source.chunk(need.hash,offset);
                connection.setReadTimeoutMillis(Math.min(10_000,remainingMillis(deadline)));
                PeerMediaFrame.write(connection, message("asset_chunk",peer).put("hash",need.hash).put("length",need.length)
                        .put("offset",offset), bytes, bulkExchange);
                offset += bytes.length;
                chunks++;
                if (!bulkExchange || PeerMediaFrame.checkpoint(chunks, offset, need.length)) {
                    JSONObject ack = read(connection,deadline);
                    requireType(ack,"asset_ack",peer);
                    if (!need.hash.equals(ack.getString("hash")) || RemoteProtocol.integer(ack,"offset") != offset)
                        throw new IOException("Unmatched asset acknowledgement");
                }
            }
            if(chunks>=chunkLimit || remainingMillis(deadline)<=1500) {
                deferred = offset < need.length || i + 1 < rows.length();
                break;
            }
        }
        send(connection,message("assets_complete",peer),deadline);
        JSONObject receipt=read(connection,deadline);requireType(receipt,"phase_ack",peer);
        continuation |= chunks > 0 && (deferred || rows.length() == MAX_ASSET_REQUESTS);
        if(readiness) {
            Object pending=receipt.get("assetsPending");
            if(!(pending instanceof Boolean))throw new IOException("Invalid asset readiness receipt");
            continuation |= chunks > 0 && (Boolean)pending;
            return !(Boolean)pending;
        }
        return true;
    }

    private void pull(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline,boolean activity) throws Exception {
        pullState(connection,peer,deadline,activity,-1);
        pullAssets(connection,peer,deadline,false);
    }

    private int pullState(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline,boolean activity,int phase) throws Exception {
        int count=0;
        boolean bulk = false, subNeedsAssets = false;
        Set<RemoteProtocol.Stream> progressed = EnumSet.noneOf(RemoteProtocol.Stream.class);
        int limit=bulkExchange?BULK_BATCH_LIMIT:phase==0?16:phase==1?48:MAX_BATCHES;
        while(true) {
            checkActive(peer);
            JSONObject frame=read(connection,deadline);
            if("state_complete".equals(frame.optString("type"))) {
                requireType(frame,"state_complete",peer);
                if(phase>=0 && RemoteProtocol.integer(frame,"phase")!=phase)throw new IOException("Unexpected state phase");
                if(phase==0) {
                    Object queued=frame.get("bulkPending");
                    if(!(queued instanceof Boolean))throw new IOException("Invalid bulk checkpoint");
                    bulk=(Boolean)queued;
                    if (hooks.splitLanes() && peer.localRole == RemoteProtocol.Role.DOM)
                        subNeedsAssets = booleanMember(frame, "configurationAssetsPending");
                }
                Set<RemoteProtocol.Stream> pending = store.confirmHeads(peer.identity,peer.generation,
                        frame.getJSONObject("heads"),activity, stream -> inPhase(phase, stream));
                continuation |= !java.util.Collections.disjoint(progressed, pending);
                if (peer.localRole == RemoteProtocol.Role.DOM && phase <= 0) hooks.runtimeConfirmed(peer);
                if (!bulkExchange) receivePresence(connection, frame);
                break;
            }
            if(++count>limit) throw new IOException("Too many sync batches");
            RemoteProtocol.Batch batch;
            if("section_batch".equals(frame.optString("type"))) {
                if(phase!=0)throw new IOException("Section transfer was not negotiated");
                try{batch=RemoteSectionTransfer.restore(frame,peer.generation,peer.remoteRole(),sectionBasis(peer,false));}
                catch(RemoteSectionTransfer.MissingBasis absent) {
                    send(connection,RemoteSectionTransfer.fullRequest(frame),deadline);
                    checkActive(peer);
                    batch=RemoteSectionTransfer.fullResponse(read(connection,deadline),frame);
                }
            } else if (SYNC_BLOCK.equals(frame.optString("type"))) batch = restoreBatch(frame, phase);
            else batch=RemoteProtocol.Batch.parse(frame);
            if(phase>=0 && core(batch.stream)!=(phase==0))throw new IOException("Unexpected stream phase");
            if(batch.stream==RemoteProtocol.Stream.EVENTS&&!activity)throw new SecurityException("Activity capability was not negotiated");
            if (!peer.generation.equals(batch.generation)) throw new SecurityException("Sync generation changed");
            var required = GagContractFields.requiredByBatch(batch);
            if (required.supports(GagContractFields.Capability.PAIRS)
                    && !GagContractFields.capability(store, peer).supports(required))
                throw new SecurityException(GagContractFields.PAIRS_UPDATE_REQUIRED);
            if (!appScopesNegotiated && AppScopeContractFields.requiredByBatch(batch))
                throw new AppScopeContractFields.UpdateRequired();
            RemoteStore.BatchReceipt receipt = store.receiveBatch(peer.identity, batch);
            if (receipt.advanced) progressed.add(batch.stream);
            if (receipt.acceptedData && !bulkExchange) recordDataPresence(peer);
            send(connection, receipt.ack.json(), deadline);
            if (!bulkExchange) hooks.received(peer,batch.stream);
            else if (historyExchange && receipt.acceptedData) hooks.historyReceived(peer, batch.stream);
        }
        if(phase>=0) {
            // Metadata ACKs precede application. This boundary waits for application hooks too.
            if (!bulkExchange) hooks.received(peer,RemoteProtocol.Stream.CONFIGURATION);
            boolean pending = phase == 0 && !hooks.missingAssets(peer).isEmpty();
            if (hooks.splitLanes()) {
                // A missing Dom-side mirror requests media. Only the Sub's configuration gates Start.
                if (peer.localRole == RemoteProtocol.Role.SUB) subNeedsAssets = pending;
                int queued = bulk ? BULK_PENDING : 0;
                if (pending || subNeedsAssets) queued |= separateMedia ? MEDIA_PENDING : BULK_PENDING;
                return (subNeedsAssets ? NEEDS_ASSETS : 0) | queued;
            }
            send(connection,message("state_ack",peer).put("phase",phase).put("assetsPending",pending),deadline);
            return (pending?NEEDS_ASSETS:0)|(bulk?BULK_PENDING:0);
        }
        return 0;
    }

    private boolean inPhase(int phase, RemoteProtocol.Stream stream) {
        return !hooks.splitLanes() || phase < 0 || core(stream) == (phase == 0);
    }

    private boolean pullAssets(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline,boolean readiness) throws Exception {
        List<AssetNeed> all=hooks.missingAssets(peer);
        List<AssetNeed> needs=all.subList(0,Math.min(all.size(),MAX_ASSET_REQUESTS));
        JSONArray requests=new JSONArray();
        for(AssetNeed need:needs) requests.put(new JSONObject().put("hash",need.hash).put("length",need.length).put("offset",need.offset));
        send(connection,message("asset_wants",peer).put("assets",requests),deadline);
        if (bulkExchange && needs.isEmpty()) return true;
        int chunks=0, completed=0;
        int chunkLimit = bulkExchange ? PeerSyncLane.BULK.chunkLimit(MAX_ASSET_CHUNKS) : MAX_ASSET_CHUNKS;
        while(true) {
            checkActive(peer);
            JSONObject frame=read(connection,deadline);
            String type=frame.getString("type");
            if("assets_complete".equals(type)) { requireType(frame,"assets_complete",peer);break; }
            if("asset_unavailable".equals(type)) {
                requireType(frame,"asset_unavailable",peer);requireRequested(needs,frame.getString("hash"));continue;
            }
            requireType(frame,"asset_chunk",peer);
            if(++chunks>chunkLimit) throw new IOException("Too many asset chunks");
            AssetNeed need=requireRequested(needs,frame.getString("hash"));
            if(RemoteProtocol.integer(frame,"length")!=need.length) throw new IOException("Conflicting asset length");
            byte[] bytes=PeerMediaFrame.read(connection, frame, bulkExchange);
            RemoteAssets assets=hooks.assets(peer);
            if(assets==null) throw new IOException("Asset store unavailable");
            assets.reserve(need.hash,need.length);
            long offset=assets.append(need.hash,RemoteProtocol.integer(frame,"offset"),bytes);
            if(offset==need.length) {
                assets.finish(need.hash);
                completed++;
            }
            if (!bulkExchange || PeerMediaFrame.checkpoint(chunks, offset, need.length))
                send(connection,message("asset_ack",peer).put("hash",need.hash).put("offset",offset),deadline);
        }
        hooks.received(peer,RemoteProtocol.Stream.CONFIGURATION);
        if (bulkExchange && completed > 0) hooks.contractAssetReady(peer);
        // A bounded transfer may stop before configuration assets are complete. Keep commands queued.
        boolean pending=readiness&&!hooks.missingAssets(peer).isEmpty();
        continuation |= chunks > 0 && (readiness ? pending : completed < all.size());
        JSONObject receipt=message("phase_ack",peer);
        if(readiness)receipt.put("assetsPending",pending);
        send(connection,receipt,deadline);
        return !pending;
    }

    private static AssetNeed requireRequested(List<AssetNeed> needs,String hash) throws IOException {
        for(AssetNeed need:needs) if(need.hash.equals(hash)) return need;
        throw new IOException("Unrequested asset");
    }
    private void checkActive(RemoteStore.Peer peer) {
        store.authorityAccess(()->{
            RemoteStore.Peer current=store.peer(peer.identity,peer.generation);
            if(current==null||current.state!=RemoteStore.State.ACTIVE||current.localRole!=peer.localRole
                    || !store.canExchange(current))throw new SecurityException("Pairing revoked");return null;
        });
    }
    private void requirePeer(PeerTransport.Connection connection,RemoteStore.Peer peer) {
        if(peer==null || !peer.identity.equals(connection.authenticatedPeerIdentity())) throw new SecurityException("Unknown peer");
        checkActive(peer);
    }
    private static JSONObject message(String type,RemoteStore.Peer peer) throws JSONException {
        return new JSONObject().put("version",1).put("type",type).put("generation",peer.generation);
    }
    private static void requireType(JSONObject message,String type,RemoteStore.Peer peer) throws JSONException {
        RemoteProtocol.requireVersion(message);
        if(!type.equals(message.getString("type")) || !peer.generation.equals(message.getString("generation"))) {
            throw new JSONException("Unexpected peer message");
        }
    }
    private void send(PeerTransport.Connection connection,JSONObject frame,long deadline) throws IOException {
        String type=frame.optString("type");
        if(!bulkExchange && ("hello".equals(type)||"hello_ack".equals(type)||"state_complete".equals(type)
                ||"done".equals(type)||"done_ack".equals(type))) {
            try {
                JSONObject presence = hooks.presence(sentForeground, sentBackgroundSync);
                if (presence != null) {
                    frame.put("presence", presence);
                    sentForeground = presence.getBoolean("foreground");
                    Object background = presence.opt("backgroundSync");
                    sentBackgroundSync = background instanceof Boolean ? (Boolean) background : null;
                }
            } catch (Exception unavailable) { /* Presence failure must not block durable synchronization. */ }
        }
        connection.setReadTimeoutMillis(Math.min(10_000,remainingMillis(deadline)));
        if (bulkExchange && "batch".equals(type)) RemoteProtocol.writeBulkBatch(connection.output(), frame);
        else RemoteProtocol.write(connection.output(),frame);
    }
    private static void sendEncoded(PeerTransport.Connection connection,byte[] frame,long deadline) throws IOException {
        connection.setReadTimeoutMillis(Math.min(10_000,remainingMillis(deadline)));
        java.io.OutputStream output=connection.output();output.write(frame);output.flush();
    }
    private JSONObject read(PeerTransport.Connection connection,long deadline) throws IOException {
        connection.setReadTimeoutMillis(Math.min(10_000,remainingMillis(deadline)));
        JSONObject frame=RemoteProtocol.read(connection.input());
        return frame;
    }
    private boolean remotePresence(RemoteStore.Peer peer) {
        if (presenceLocalIdentity == null) presenceLocalIdentity = transport.localIdentity();
        return !peer.identity.equals(presenceLocalIdentity);
    }

    private void recordDataPresence(RemoteStore.Peer peer) {
        try {
            if (!remotePresence(peer)) return;
            if (PeerPresence.receiveData(store, peer)) hooks.presenceReceived(peer);
        } catch (RuntimeException unavailable) { /* Presence is independent of the durable receipt. */ }
    }

    private void receivePresence(PeerTransport.Connection connection,JSONObject frame) throws IOException {
        if(!frame.has("presence"))return;
        try {
            RemoteProtocol.requireVersion(frame);
            RemoteStore.Peer peer=store.peer(connection.authenticatedPeerIdentity(),
                    RemoteProtocol.identifier(frame.getString("generation")));
            requirePeer(connection,peer);
            if (!remotePresence(peer)) return;
            if(PeerPresence.receive(store,peer,frame.getJSONObject("presence")))hooks.presenceReceived(peer);
        } catch(JSONException|IllegalArgumentException invalid) { throw new IOException("Invalid peer presence",invalid); }
    }
    private static long remainingMillis(long deadline) throws SocketTimeoutException {
        long left=deadline-System.nanoTime();
        if(left<=0) throw new SocketTimeoutException("Sync window expired");
        return Math.max(1,left/1_000_000);
    }
}
