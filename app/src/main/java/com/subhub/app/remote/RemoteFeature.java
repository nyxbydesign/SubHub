package com.subhub.app.remote;

import com.subhub.app.points.PointsRepository;
import com.subhub.app.points.PointsShopIconPeer;
import com.subhub.app.remote.RemoteSyncCadence.TransferRetry;

import android.app.*;
import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.people.People;
import com.subhub.app.people.PersonId;
import com.subhub.app.fullaccess.FullAccessGrant;
import com.subhub.app.fullaccess.FullAccessFiles;
import com.subhub.app.security.DeviceRolePreferences;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.net.SocketTimeoutException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Owns one transport endpoint, bounded sessions and durable recovery independently of UI roles. */
public final class RemoteFeature {
    private static volatile RemoteFeature instance;
    public static synchronized RemoteFeature get(Context context){if(instance==null)instance=new RemoteFeature(context);return instance;}
    private final Context context;
    public final RemoteStore store;
    public final RemoteContracts contracts;
    public final RemoteEndCommands endCommands;
    private final RemotePauseCommands pauseCommands;
    public final RemoteKeyholder keyholder;
    public final RemoteActivityRepository activity;
    final RemoteAppIconIntegration appIcons;
    private final RemoteSecrets secrets;
    private final PairingLifecycleClock.Source pairingClock;
    private final RemoteConfigurationWriter writer;
    private final RemoteTelemetry telemetry;
    interface BackgroundScheduling {
        void synchronize(Context context,boolean needed);
        void kick(Context context);
    }
    private final BackgroundScheduling backgroundScheduling;
    private final Object sessionControlLock = new Object();
    private RemoteSessionControlCoordinator sessionControlCoordinator;
    private String sessionControlIdentity = "";
    private final Object endpointLock=new Object();
    private final ScheduledExecutorService timer=newPeerClock();
    // This executor only reads immutable clock bounds and publishes attenuation; it never runs transport/SQL work.
    private final ScheduledExecutorService pairingDeadlineTimer=newPairingDeadlineTimer();
    private final ExecutorService acceptor=Executors.newSingleThreadExecutor(r->new Thread(r,"subhub-peer-accept"));
    // Separate admission, interactive sessions, and bulk transfers so a blocked peer cannot occupy all paths.
    private final ThreadPoolExecutor operations=new ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8),r->new Thread(r,"subhub-peer-operation"),new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor incomingOpeners = incomingOpeners();
    private final ThreadPoolExecutor incomingSessions=new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(4),r->new Thread(r,"subhub-peer-incoming"),new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor sessions=new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,new SynchronousQueue<>(),r->new Thread(r,"subhub-peer-session"),new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor bulkIncoming = bulkWorker("receive", 1, 1);
    private final ThreadPoolExecutor bulkOutgoing = bulkWorker("send", 2, 8);
    private final ThreadPoolExecutor mediaIncoming = bulkWorker("media-receive", 1, 1);
    private final ThreadPoolExecutor mediaOutgoing = mediaWorker(2, 8);
    private final BulkQueue historyQueue = new BulkQueue(bulkOutgoing);
    private final BulkQueue mediaQueue = new BulkQueue(mediaOutgoing);
    private final BulkAdmissions bulkAdmissions = new BulkAdmissions();
    private final java.util.concurrent.atomic.AtomicLong mediaOrder = new java.util.concurrent.atomic.AtomicLong();
    private final PeerSyncDiagnostics syncDiagnostics = new PeerSyncDiagnostics();
    private final Set<String> verifiedIconLanes = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingIconWakes = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingTaskMediaWakes = ConcurrentHashMap.newKeySet();
    private final Set<PeerTransport.Connection> bulkConnections = ConcurrentHashMap.newKeySet();
    private record BulkCheckpoint(long revision, long elapsedAt) { }
    private final Map<String,BulkCheckpoint> bulkCaughtUp = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong telemetryRevision = new java.util.concurrent.atomic.AtomicLong();
    private final Semaphore revocations=new Semaphore(1);
    private final ThreadPoolExecutor fullAccessIncoming = fullAccessWorkers("subhub-full-access-share");
    private final ThreadPoolExecutor fullAccessOutgoing = fullAccessWorkers("subhub-full-access-view");
    private final ThreadPoolExecutor screenShareIncoming = fullAccessWorkers("subhub-screen-share-send");
    private final ThreadPoolExecutor screenShareOutgoing = fullAccessWorkers("subhub-screen-share-open");
    private final ThreadPoolExecutor notificationSignalIncoming = notificationSignalWorker("receive");
    private final ThreadPoolExecutor notificationSignalOutgoing = notificationSignalWorker("send");
    private final NotificationPreviewInbox notificationPreviewInbox = new NotificationPreviewInbox();
    private final Set<PeerTransport.Connection> notificationSignalSockets = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean notificationSignalBusy = new AtomicBoolean();
    private long nextOutgoingNotificationSignal, nextIncomingNotificationSignal;

    private static ThreadPoolExecutor notificationSignalWorker(String name) {
        ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1), task -> new Thread(task, "subhub-notification-signal-" + name),
                new ThreadPoolExecutor.AbortPolicy());
        worker.allowCoreThreadTimeOut(true);
        return worker;
    }

    private static ThreadPoolExecutor bulkWorker(String direction, int workers, int queue) {
        ThreadPoolExecutor worker = new ThreadPoolExecutor(workers, workers, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue), task -> new Thread(task, "subhub-bulk-" + direction),
                new ThreadPoolExecutor.AbortPolicy());
        worker.allowCoreThreadTimeOut(true);
        return worker;
    }

    private static ThreadPoolExecutor mediaWorker(int workers, int capacity) {
        PriorityBlockingQueue<Runnable> priority = new PriorityBlockingQueue<>(capacity,
                Comparator.comparingInt((Runnable task) -> task instanceof MediaJob media && media.urgent ? 0 : 1)
                        .thenComparingLong(task -> task instanceof MediaJob media ? media.order : Long.MAX_VALUE)) {
            @Override public synchronized boolean offer(Runnable work) {
                return size() < capacity && super.offer(work);
            }
            @Override public int remainingCapacity() { return Math.max(0, capacity - size()); }
        };
        ThreadPoolExecutor worker = new ThreadPoolExecutor(workers, workers, 30, TimeUnit.SECONDS, priority,
                task -> new Thread(task, "subhub-media-send"), new ThreadPoolExecutor.AbortPolicy());
        worker.allowCoreThreadTimeOut(true);
        return worker;
    }

    private static final class TransferWake {
        final long at;
        ScheduledFuture<?> future;

        TransferWake(long at) { this.at = at; }
    }

    private static final class BulkQueue {
        final ThreadPoolExecutor outgoing;
        final Map<String,Boolean> requested = new ConcurrentHashMap<>();
        final Map<String,TransferRetry> backoff = new ConcurrentHashMap<>();
        final Map<String,Integer> failures = new ConcurrentHashMap<>();
        final Map<String,TransferWake> wakes = new HashMap<>();

        BulkQueue(ThreadPoolExecutor outgoing) { this.outgoing = outgoing; }

        void request(String scope, boolean urgent) { requested.merge(scope, urgent, (a, b) -> a || b); }

        long due(String scope, boolean foreground) {
            TransferRetry retry = backoff.get(scope);
            return retry == null ? 0 : retry.due(foreground);
        }

        void cancelWake(String scope) {
            synchronized (wakes) {
                TransferWake wake = wakes.remove(scope);
                if (wake != null) wake.future.cancel(false);
            }
        }

        void clear(String scope) {
            requested.remove(scope);
            backoff.remove(scope);
            failures.remove(scope);
            cancelWake(scope);
        }
    }

    /** A legacy connection owns both cursors. Split connections can claim either one independently. */
    static final class BulkAdmissions {
        private final ConcurrentHashMap<String,Integer> claims = new ConcurrentHashMap<>();

        boolean acquire(String scope, RemoteSession.BulkLane lane) {
            AtomicBoolean admitted = new AtomicBoolean();
            claims.compute(scope, (key, owned) -> {
                int current = owned == null ? 0 : owned;
                if ((current & lane.claim) != 0) return owned;
                admitted.set(true);
                return current | lane.claim;
            });
            return admitted.get();
        }

        boolean admitted(String scope, RemoteSession.BulkLane lane) {
            return (claims.getOrDefault(scope, 0) & lane.claim) != 0;
        }

        void release(String scope, RemoteSession.BulkLane lane) {
            claims.computeIfPresent(scope, (key, owned) -> {
                int retained = owned & ~lane.claim;
                return retained == 0 ? null : retained;
            });
        }
    }

    private final Map<PeerTransport.Connection, FullAccessShare> fullAccessShares = new ConcurrentHashMap<>();
    private final Set<FullAccessChannel> fullAccessViews = ConcurrentHashMap.newKeySet();

    private static ThreadPoolExecutor incomingOpeners() {
        ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(4), task -> new Thread(task, "subhub-peer-open"),
                new ThreadPoolExecutor.AbortPolicy());
        workers.allowCoreThreadTimeOut(true);
        return workers;
    }

    private static ThreadPoolExecutor fullAccessWorkers(String name) {
        return new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), runnable -> new Thread(runnable, name),
                new ThreadPoolExecutor.AbortPolicy());
    }
    private ThreadPoolExecutor fullAccessPool(String scope, boolean incoming) {
        if ("screen".equals(scope)) return incoming ? screenShareIncoming : screenShareOutgoing;
        return incoming ? fullAccessIncoming : fullAccessOutgoing;
    }

    private final Set<String> busy=ConcurrentHashMap.newKeySet();
    private final Map<String,OutboundHello> outboundHellos=new ConcurrentHashMap<>();
    private static final class OutboundHello {
        private static final int WAITING=0, CROSSED=1, FINISHED=2;
        final PeerTransport endpoint;
        final RemoteProtocol.Role role;
        private final AtomicInteger state=new AtomicInteger(WAITING);
        OutboundHello(PeerTransport endpoint,RemoteProtocol.Role role){this.endpoint=endpoint;this.role=role;}
        void crossed(){state.compareAndSet(WAITING,CROSSED);}
        void acknowledged(){state.set(FINISHED);}
        boolean finish(){return state.getAndSet(FINISHED)==CROSSED;}
    }
    private final Map<String,Long> nextAttempt=new ConcurrentHashMap<>();
    private final Map<String,Integer> consecutiveFailures=new ConcurrentHashMap<>();
    private final Map<String,Integer> catchUpTurns=new ConcurrentHashMap<>();
    private final Map<String,Long> interactiveDue = new ConcurrentHashMap<>();
    private final Map<String,Long> telemetryDue = new ConcurrentHashMap<>();
    private final Object attemptClockLock=new Object();
    private long dirtyGeneration, globalDirtyGeneration, retryResetGeneration;
    private final Map<PeerTransport.Connection,String> connections=new ConcurrentHashMap<>();
    private final Map<PeerTransport.Connection,ConnectionDeadline> connectionDeadlines=new ConcurrentHashMap<>();
    private final AtomicInteger leases=new AtomicInteger();
    private final java.util.concurrent.atomic.AtomicBoolean warming=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile PeerTransport endpoint;
    private volatile long nextEndpointAttempt;
    private final AtomicInteger endpointFailures=new AtomicInteger();
    private volatile boolean foreground,recovered;
    private final java.util.concurrent.atomic.AtomicBoolean idleCheckPending=new java.util.concurrent.atomic.AtomicBoolean();
    private final Map<String,PairingOperationLease> pairingLeases=new ConcurrentHashMap<>();
    // Retain only the latest incarnation in each direction, including a deadline-closed owner.
    private final Map<PairingLifecycleClock.Direction,PairingOperationLease> pairingDeadlineOwners=new ConcurrentHashMap<>();
    private final Map<String,StartTicket> pairingTickets=new ConcurrentHashMap<>();
    private final Map<String,PairingServiceState> pairingPresentation=new ConcurrentHashMap<>();
    private final Map<PeerTransport.Connection,String> pairingConnections=new ConcurrentHashMap<>();
    private final Map<Future<?>,String> pairingTasks=new ConcurrentHashMap<>();
    private final Map<Future<?>,Long> pairingTaskDeadlines=new ConcurrentHashMap<>();
    private final AtomicInteger backgroundWindows=new AtomicInteger();
    private final java.util.concurrent.atomic.AtomicBoolean pairingPoll=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean pairingTimerInstalled;
    private ScheduledFuture<?> foregroundPoll, pairingPollWake, pairingDeadlineWake;
    private final Object pairingTimerLock=new Object();
    private boolean installed;
    private volatile boolean stopped;
    private final java.util.concurrent.atomic.AtomicLong gagRevision = new java.util.concurrent.atomic.AtomicLong();
    private Application lifecycleApplication;
    private Application.ActivityLifecycleCallbacks lifecycleCallbacks;
    private RemoteConnectivityWake connectivityWake;
    private final DeviceDataSyncWake deviceDataWake;
    private AutoCloseable deviceDataObserver;
    private final LocalAppPresence appPresence;
    private final Map<String,PresenceWake> presenceWakes=new HashMap<>();
    private static final class PresenceWake {
        final PeerPresence.Status status;
        final long expiresElapsed;
        ScheduledFuture<?> task;
        PresenceWake(PeerPresence.Status status, long expiresElapsed) {
            this.status = status;
            this.expiresElapsed = expiresElapsed;
        }
    }
    private final java.util.concurrent.atomic.AtomicBoolean automaticSyncPending = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean automaticResetPending = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean stableConnectionPending = new java.util.concurrent.atomic.AtomicBoolean();
    private boolean librariesRetired;
    private final Object connectedServiceLock=new Object();
    private final Object backgroundPreferenceChangeLock=new Object();
    private volatile ConnectedServiceLease connectedServiceLease;
    private ScheduledFuture<?> connectedServiceWake;
    private long connectedServiceWakeAt;
    private final android.os.Handler serviceMain=new android.os.Handler(android.os.Looper.getMainLooper());

    RemoteFeature(Context context) {this(context,new RemoteStore(context));}
    RemoteFeature(Context context,RemoteStore store) {this(context,store,new RemoteSecrets(context.getApplicationContext()));}
    RemoteFeature(Context context,RemoteStore store,RemoteSecrets secrets) {
        this(context,store,secrets,PairingLifecycleClock.source(context.getApplicationContext()));
    }
    RemoteFeature(Context context,RemoteStore store,RemoteSecrets secrets,PairingLifecycleClock.Source pairingClock) {
        this(context,store,secrets,pairingClock,new BackgroundScheduling(){
            public void synchronize(Context selected,boolean needed){RemoteScheduler.synchronize(selected,needed);}
            public void kick(Context selected){RemoteScheduler.kick(selected);}
        });
    }
    RemoteFeature(Context context,RemoteStore store,RemoteSecrets secrets,PairingLifecycleClock.Source pairingClock,
            BackgroundScheduling backgroundScheduling) {
        this.backgroundScheduling=Objects.requireNonNull(backgroundScheduling);
        this.context=context.getApplicationContext();
        appPresence=new LocalAppPresence(this.context);
        deviceDataWake=new DeviceDataSyncWake((work,delay)->{
            ScheduledFuture<?> future=timer.schedule(work,delay,TimeUnit.MILLISECONDS);
            return ()->future.cancel(false);
        },SystemClock::elapsedRealtime,this::synchronizeDeviceData);
        this.store=store;this.secrets=java.util.Objects.requireNonNull(secrets);
        this.pairingClock=java.util.Objects.requireNonNull(pairingClock);
        if (!Thread.holdsLock(store)) RemoteSessionClock.observeAtStartup(this.context);
        com.subhub.app.security.SubFeaturePolicy.registerHardcoreAuthority(this.context, store);
        keyholder=new RemoteKeyholder(this.context,store,secrets);
        appIcons=new RemoteAppIconIntegration(this.context,store,timer,this::requestAppIconSync);
        activity=new RemoteActivityRepository(this.context,store,()->requestDeviceDataSync(true));
        store.onActivityReceived(activity::received);
        store.onPairingApproval((approved,sampled)->{
            PairingOperationLease lease=pairingDeadlineOwners.get(approved.direction);
            return lease!=null&&lease.matches(approved)?lease.stageApproval(approved,sampled):()->{};
        });
        store.onRevoked((identity, generation) -> {
            String retired = identity + ":" + generation;
            syncDiagnostics.retire(retired);
            historyQueue.clear(retired);
            mediaQueue.clear(retired);
            verifiedIconLanes.remove(retired);
            pendingIconWakes.remove(retired);
            pendingTaskMediaWakes.remove(retired);
            bulkCaughtUp.remove(retired);
            interactiveDue.remove(retired);
            telemetryDue.remove(retired);
            try { timer.execute(() -> {
                for (PeerTransport.Connection connection : bulkConnections)
                    if (retired.equals(connections.get(connection))) close(connection);
            }); } catch (RejectedExecutionException stopped) { /* Endpoint teardown also closes the transfer. */ }
            RemoteStore.Peer revoked = store.peer(identity, generation);
            if (revoked != null && revoked.localRole == RemoteProtocol.Role.SUB) {
                invalidateGag();
                com.subhub.app.points.PointsFeaturePauses.revoked(this.context, identity, generation);
                com.subhub.app.appmode.SessionPauses.revoked(this.context, identity, generation);
                RemoteUi.configurationChanged();
            }
            retireFullAccessPairing(identity, generation);
            invalidateAttempts();
            retirePresence(identity + ":" + generation);
            appIcons.revoked(identity, generation);
            try { PointsRepository.retireShopIcons(this.context, identity, generation); }
            catch (RuntimeException unavailable) { /* The inactive generation cannot expose or transfer these images. */ }
            cleanupRevokedSecrets(identity, generation);
            activity.revoked(revoked);
            scheduleConnectedSync(0);
        });
        store.onActivated(peer->{if(peer.localRole==RemoteProtocol.Role.SUB){invalidateGag();ControllerPinManager.lockNow();RemoteUi.configurationChanged();}activity.refreshSource();requestConnectedServiceStart();scheduleConnectedSync(0);});
        endCommands=new RemoteEndCommands(this.context,store);
        pauseCommands = new RemotePauseCommands(this.context, store);
        writer=new RemoteConfigurationWriter(this.context,store,this::invalidateGag);contracts=new RemoteContracts(this.context,store,writer);telemetry=new RemoteTelemetry(this.context,store);
        sessions.allowCoreThreadTimeOut(true);operations.allowCoreThreadTimeOut(true);incomingSessions.allowCoreThreadTimeOut(true);
        try{writer.recover();writer.prunePrepared();if(com.subhub.app.configuration.LegacyPackMigration.isReady(this.context)){store.retireLibraries();librariesRetired=true;}for(RemoteStore.Peer old:store.peers(true))if(old.state==RemoteStore.State.REVOKED){cleanupRevokedSecrets(old.identity,old.generation);}recovered=true;}catch(Exception unavailable){recovered=false;}
    }
    private void cleanupRevokedSecrets(String identity,String generation){
        store.authorityAccess(()->{
            keyholder.revoked(identity,generation);
            String expected=secrets.pendingLink(generation);
            if(store.ownsPendingSecret(identity,generation,expected))secrets.removePendingIfMatches(generation,expected);
            return null;
        });
    }

    /** Retire only local Dom relationships. No revocation or Journal frame is dispatched. */
    public List<RemoteStore.Peer> removeLocalDomData() {
        RemoteStore.LocalDomRemoval removal = store.removeLocalDomData();
        for (String invitation : removal.invitations()) {
            PairingOperationLease lease = pairingLeases.get(pairingKey(invitation, invitation, true));
            if (lease != null) lease.close();
        }
        for (RemoteStore.Peer peer : removal.peers()) {
            String retired = key(peer);
            for (Map.Entry<PeerTransport.Connection, String> entry : connections.entrySet())
                if (retired.equals(entry.getValue())) close(entry.getKey());
            syncDiagnostics.retire(retired);
            historyQueue.clear(retired);
            mediaQueue.clear(retired);
            retireFullAccessPairing(peer.identity, peer.generation);
            retirePresence(retired);
            appIcons.revoked(peer.identity, peer.generation);
            cleanupRevokedSecrets(peer.identity, peer.generation);
            new ExtraTimeStore(context).removeLocalDomScope(peer);
            activity.removeLocalDomPeer(peer);
        }
        for (RemoteStore.Peer peer : removal.peers()) {
            String retired = key(peer);
            if (busy.contains(retired) || bulkAdmissions.admitted(retired, RemoteSession.BulkLane.COMBINED)
                    || connections.containsValue(retired))
                throw new IllegalStateException("Local Dom connections are still draining");
        }
        // These are installation-created invites. Never select pending secrets from a Sub row.
        for (String invitation : removal.invitations()) secrets.removePending(invitation);
        return removal.peers();
    }
    public boolean recoveryReady(){return recovered&&com.subhub.app.configuration.LegacyPackMigration.isReady(context);}
    public boolean controlsLocal(){try{return !recoveryReady()||store.authorityObservation(store::isRemotelyControlled);}catch(RuntimeException unavailable){return true;}}

    private void invalidateGag() { gagRevision.incrementAndGet(); }
    public long gagRevision() { return gagRevision.get(); }

    /** The keyboard's reader owns scheduling. Keep its local read out of the peer operation queue. */
    public JSONObject readAppliedGag() {
        return store.authorityAccess(() -> {
            if (stopped || !recoveryReady()) throw new IllegalStateException("Gag rules are unavailable");
            return com.subhub.app.people.ProfileStore.mayEdit(context,false) ? observedGag() : null;
        });
    }

    /** Called by the contract projection on its background reader. */
    public JSONObject appliedGag() {
        return store.authorityObservation(this::observedGag);
    }

    private JSONObject observedGag() throws JSONException {
        if (stopped || !recoveryReady() || !DeviceRolePreferences.supportsSub(context)) return null;
        synchronized (store) {
            RemoteStore.Peer peer=uniqueActiveSubPeer();
            return peer==null?null:GagContractFields.applied(store,peer);
        }
    }

    public synchronized void installLifecycle(Application app) {
        if(installed||stopped)return;installed=true;
        timer.execute(()->{try{appIcons.refresh();}catch(Exception unavailable){/* Reconstruct from a later verified sync. */}});
        lifecycleApplication=app;
        observeDeviceData();
        appPresence.install(app);
        lifecycleCallbacks=new Application.ActivityLifecycleCallbacks() {
            private int started;
            private boolean syncOnResume;

            @Override public void onActivityStarted(Activity activity) {
                synchronized (RemoteFeature.this) {
                    if (stopped || ++started != 1) return;
                    foreground = true;
                    syncOnResume = true;
                    RemoteFeature.this.activity.dispatchNotifications();
                }
            }

            @Override public void onActivityResumed(Activity activity) {
                synchronized (RemoteFeature.this) {
                    if (stopped || !syncOnResume) return;
                    syncOnResume = false;
                    // The ordinary first sync can now carry a resumed Activity observation.
                    refreshForegroundPolling();
                    timer.execute(RemoteFeature.this::resumeForegroundTransfers);
                    requestConnectedServiceStart();
                    requestAutomaticSync();
                }
            }

            @Override public void onActivityStopped(Activity activity) {
                synchronized (RemoteFeature.this) {
                    if (stopped || --started != 0) return;
                    foreground = false;
                    syncOnResume = false;
                    refreshForegroundPolling();
                    requestAutomaticSync(false);
                    timer.execute(RemoteFeature.this::suspendIfIdle);
                }
            }
            @Override public void onActivityCreated(Activity a,Bundle b){} @Override public void onActivityDestroyed(Activity a){}
            @Override public void onActivityPaused(Activity a){}
            @Override public void onActivitySaveInstanceState(Activity a,Bundle b){}
        };
        app.registerActivityLifecycleCallbacks(lifecycleCallbacks);
        synchronizeBackground();
        try { connectivityWake=new RemoteConnectivityWake(app,this::requestStableConnectionSync); }
        catch(RuntimeException unavailable){android.util.Log.w("PeerSync","Network observation unavailable");}
    }
    private synchronized void observeDeviceData() {
        if(stopped||deviceDataObserver!=null)return;
        deviceDataObserver=RemoteDeviceData.observe(context,()->requestDeviceDataSync(false));
    }
    private void requestDeviceDataSync(boolean activityEvent) {
        // Source callbacks run under producer locks. Only enqueue; never read peer/runtime state here.
        if(stopped||activity==null||!activity.hasSource()||!foreground&&!BackgroundSyncPreferences.enabled(context))return;
        if(activityEvent)deviceDataWake.activity();else deviceDataWake.telemetry();
    }
    private void synchronizeDeviceData() {
        if(stopped||!foreground&&!BackgroundSyncPreferences.enabled(context))return;
        // A local source wake cannot create a relationship or publish a Dom's local device data.
        if(!com.subhub.app.security.DeviceRolePreferences.supportsSub(context))return;
        for(RemoteStore.Peer peer:store.peers(false))
            if(peer.state==RemoteStore.State.ACTIVE&&peer.localRole==RemoteProtocol.Role.SUB){
                telemetryRevision.incrementAndGet();
                requestPeerSync(peer, false);
                return;
            }
    }
    private synchronized void refreshForegroundPolling() {
        if (foregroundPoll != null) { foregroundPoll.cancel(false); foregroundPoll = null; }
        if (foreground && !stopped) foregroundPoll = timer.scheduleWithFixedDelay(() -> {
            try { if (foreground && !stopped) tick(); }
            catch (RuntimeException unavailable) { android.util.Log.w("PeerSync", "Sync attempt deferred"); }
        }, 2, 2, TimeUnit.SECONDS);
    }
    private void retirePresence(String key) {
        synchronized(presenceWakes){PresenceWake old=presenceWakes.remove(key);if(old!=null&&old.task!=null)old.task.cancel(false);}
        RemoteUi.presenceChanged();
    }
    private void receivedPresence(RemoteStore.Peer peer) {
        updatePresenceWake(peer, null);
    }

    private void updatePresenceWake(RemoteStore.Peer peer, PresenceWake expired) {
        if (stopped) return;
        PeerPresence.Observation observed = PeerPresence.read(store, peer);
        long now = SystemClock.elapsedRealtime();
        long expires = now + observed.expiresInMillis;
        boolean changed;
        String key = key(peer);
        synchronized (presenceWakes) {
            PresenceWake old = presenceWakes.get(key);
            if (expired != null && old != expired) return;
            // Recheck at an already earlier wake rather than replacing it on every accepted batch.
            if (expired == null && old != null && old.status == observed.status && old.expiresElapsed > now
                    && old.expiresElapsed <= expires) return;
            if (old != null) {
                presenceWakes.remove(key);
                if (old != expired && old.task != null) old.task.cancel(false);
            }
            boolean live = observed.status != PeerPresence.Status.OFFLINE;
            changed = old == null ? live : old.status != observed.status
                    || expired == null && old.expiresElapsed <= now;
            if (!stopped && live) {
                PresenceWake wake = new PresenceWake(observed.status, expires);
                presenceWakes.put(key, wake);
                try {
                    wake.task = timer.schedule(() -> updatePresenceWake(peer, wake),
                            observed.expiresInMillis, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException closed) {
                    presenceWakes.remove(key, wake);
                }
            }
        }
        if (changed) RemoteUi.presenceChanged();
    }
    /** Coalesce lifecycle/network returns and preserve WorkManager's existing unique-work ownership. */
    void requestAutomaticSync() { requestAutomaticSync(true); }
    private void requestAutomaticSync(boolean reset) {
        if(stopped)return;
        if(reset)automaticResetPending.set(true);
        if(stopped||!automaticSyncPending.compareAndSet(false,true))return;
        try{timer.execute(()->{
            automaticSyncPending.set(false);if(stopped)return;
            try{
                // A recovered network must not inherit an offline endpoint's reconnect delay.
                // This changes scheduling only: durable commands, receipts and authority stay intact.
                if(stableConnectionPending.getAndSet(false)){endpointFailures.set(0);nextEndpointAttempt=0;}
                if(automaticResetPending.getAndSet(false))invalidateAttempts();else invalidateChangedAttempts(true);
                if(!needsBackground())return;
                if(hasConnectedService())scheduleConnectedSync(0);else if(foreground)tick();else kickBackground();
            }catch(RuntimeException unavailable){android.util.Log.w("PeerSync","Sync attempt deferred");}
        });}catch(RejectedExecutionException closed){automaticSyncPending.set(false);}
    }
    void requestStableConnectionSync() {
        if(stopped)return;
        stableConnectionPending.set(true);requestAutomaticSync();
    }
    /** Admission survives future cancellation until the actual resource-using callable exits. */
    static class AdmittedTask<T> extends FutureTask<T> {
        private final java.util.concurrent.atomic.AtomicBoolean started=new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean released=new java.util.concurrent.atomic.AtomicBoolean();
        private final Runnable release;
        AdmittedTask(Callable<T> work,Runnable release){super(work);this.release=release;}
        private void release(){if(released.compareAndSet(false,true))release.run();}
        @Override public void run(){started.set(true);try{super.run();}finally{release();}}
        @Override protected void done(){if(!started.get())release();}
    }

    private static final class MediaJob extends AdmittedTask<Void> {
        final String scope;
        boolean urgent;
        final long order;

        MediaJob(Callable<Void> work, Runnable release, String scope, boolean urgent, long order) {
            super(work, release);
            this.scope = scope;
            this.urgent = urgent;
            this.order = order;
        }
    }
    public <T> CompletableFuture<T> submit(Callable<T> work) {
        CompletableFuture<T> result=new CompletableFuture<>();
        leases.incrementAndGet();
        AdmittedTask<T> task=new AdmittedTask<T>(() -> store.authorityAccess(work::call),()->{leases.decrementAndGet();deferSuspendIfIdle();}) {
            @Override protected void done(){
                super.done();
                if(isCancelled())operations.remove(this);
                try{result.complete(get());}
                catch(CancellationException cancelled){result.cancel(false);}
                catch(ExecutionException failure){result.completeExceptionally(failure.getCause());}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();result.completeExceptionally(interrupted);}
            }
        };
        result.whenComplete((value,error)->{if(result.isCancelled())task.cancel(true);});
        try{operations.execute(task);}
        catch(RejectedExecutionException full){result.completeExceptionally(new IOException("Sync is busy"));task.cancel(false);}
        return result;
    }
    public enum PairingServiceState { STARTING, RUNNING, STOPPED, UNAVAILABLE }
    public static final class PairingOperation {
        public final String id,generation,direction,state;
        public final boolean asDom,live,active,clockCertain;
        public final long remainingMillis,deadlineWall;
        private PairingOperation(String id,String generation,boolean asDom,String state,boolean live,boolean active,
                boolean clockCertain,long remainingMillis,long deadlineWall){
            this.id=id;this.generation=generation;this.asDom=asDom;direction=asDom?"CREATE":"ACCEPT";this.state=state;
            this.live=live;this.active=active;this.clockCertain=clockCertain;this.remainingMillis=remainingMillis;this.deadlineWall=deadlineWall;
        }
    }
    public static final class PairingStart {
        public final PairingOperation operation;private final String value;
        private PairingStart(PairingOperation operation,String value){this.operation=operation;this.value=value;}
        String ticket(){return value;}
    }
    private static final class StartTicket {
        final PairingOperation operation;final String capability;final FormalRelationshipClock.Sample issued;
        PairingOperationLease acquired;
        StartTicket(PairingOperation operation,String capability,FormalRelationshipClock.Sample issued){this.operation=operation;this.capability=capability;this.issued=issued;}
    }
    private static PairingLifecycleClock.Direction pairingDirection(boolean asDom){return asDom?PairingLifecycleClock.Direction.CREATE:PairingLifecycleClock.Direction.ACCEPT;}
    private static String pairingKey(String id,String generation,boolean asDom){return (asDom?"CREATE:":"ACCEPT:")+RemoteProtocol.identifier(id)+":"+RemoteProtocol.identifier(generation);}
    private static String pairingKey(PairingOperation operation){return pairingKey(operation.id,operation.generation,operation.asDom);}
    private void requirePairingAccess(boolean asDom){if(asDom)requireDomWorkspace();else requireEnrollmentAccess();}
    private PairingOperation pairingSnapshot(String id,String generation,boolean asDom,FormalRelationshipClock.Sample observed){
        String key=pairingKey(id,generation,asDom);PairingLifecycleLedger.Operation operation=store.pairingOperation(id,generation,pairingDirection(asDom));
        RemoteStore.Peer peer=null;
        if(operation!=null&&operation.peer!=null)peer=store.authorityObservation(()->store.peer(operation.peer,generation));
        else for(RemoteStore.Peer selected:store.authorityObservation(()->store.peers(true)))
            if(selected.generation.equals(generation)&&selected.localRole==(asDom?RemoteProtocol.Role.DOM:RemoteProtocol.Role.SUB)){
                if(peer!=null)throw new SecurityException("Ambiguous pairing participant");peer=selected;
            }
        if(peer!=null&&peer.state==RemoteStore.State.ACTIVE){
            PairingOperationLease lease=pairingLeases.get(key);
            long original=Long.MAX_VALUE;boolean owned=false;
            for(Map.Entry<PeerTransport.Connection,String> entry:pairingConnections.entrySet())if(key.equals(entry.getValue())){
                owned=true;original=Math.min(original,connectionDeadlineOrNow(entry.getKey()));
            }
            for(Map.Entry<Future<?>,String> entry:pairingTasks.entrySet())if(key.equals(entry.getValue())&&!entry.getKey().isDone()){
                owned=true;original=Math.min(original,pairingTaskDeadlines.getOrDefault(entry.getKey(),System.nanoTime()));
            }
            boolean draining=lease!=null&&owned&&lease.activeDraining(original);
            return new PairingOperation(id,generation,asDom,"COMPLETE",draining,true,true,0,0);
        }
        if(peer!=null&&peer.state==RemoteStore.State.REVOKED)return new PairingOperation(id,generation,asDom,"CANCELLED",false,false,true,0,0);
        if(operation==null)return store.legacyPendingGeneration(pairingDirection(asDom))!=null
                &&generation.equals(store.legacyPendingGeneration(pairingDirection(asDom)))?new PairingOperation(id,generation,asDom,"UNAVAILABLE",false,false,false,0,0):null;
        FormalRelationshipClock.Sample now=pairingClock.transition(observed);
        PairingLifecycleClock.Verdict verdict=operation.verdict(now);
        long deadline=operation.approval==null?operation.bounds.publicWall:operation.approval.deadlineWall;
        return new PairingOperation(id,generation,asDom,operation.stage.name(),verdict==PairingLifecycleClock.Verdict.LIVE,false,
                verdict!=PairingLifecycleClock.Verdict.UNCERTAIN,operation.remaining(now),deadline);
    }
    public CompletableFuture<PairingOperation> currentPairingOperation(boolean asDom){return submit(()->{
        requirePairingAccess(asDom);FormalRelationshipClock.Sample observed=pairingClock.observe();observed.requireValid();
        PairingLifecycleLedger.Operation current=store.currentPairingOperation(pairingDirection(asDom));
        String generation=current==null?store.legacyPendingGeneration(pairingDirection(asDom)):current.generation;
        return generation==null?null:pairingSnapshot(current==null?generation:current.id,generation,asDom,observed);
    });}
    public CompletableFuture<PairingOperation> pairingStatus(String id,String generation,boolean asDom){return submit(()->{
        FormalRelationshipClock.Sample observed=pairingClock.observe();observed.requireValid();return pairingSnapshot(id,generation,asDom,observed);
    });}
    public CompletableFuture<PairingStart> preparePairingStart(String id,String generation,boolean asDom){return submit(()->{
        requirePairingAccess(asDom);FormalRelationshipClock.Sample observed=pairingClock.observe();observed.requireValid();
        PairingOperation operation=pairingSnapshot(id,generation,asDom,observed);
        if(operation==null||!operation.live||operation.active)throw new SecurityException("Original pairing lifetime unavailable");
        String key=pairingKey(operation);PairingOperationLease incumbent=pairingLeases.get(key);
        String capability=incumbent!=null&&!incumbent.isClosed()?incumbent.cancelCapability():PairingCompletionProof.freshNonce();
        for(Map.Entry<String,StartTicket> entry:pairingTickets.entrySet()){
            StartTicket ticket=entry.getValue();
            if(!PairingLifecycleClock.freshProof(ticket.issued,pairingClock.transition(observed)))pairingTickets.remove(entry.getKey(),ticket);
            else if(pairingKey(ticket.operation).equals(key)
                    &&(ticket.acquired==null||!ticket.acquired.isClosed()))return new PairingStart(operation,entry.getKey());
        }
        if(pairingTickets.size()>=16)throw new SecurityException("Pairing start capacity reached");
        store.authorizePairingStart(id,generation,pairingDirection(asDom),capabilityHash(capability),observed,pairingClock);
        String value=PairingCompletionProof.freshNonce();pairingTickets.put(value,new StartTicket(operation,capability,observed));
        reportPairingServiceState(operation,PairingServiceState.STARTING);return new PairingStart(operation,value);
    });}
    public CompletableFuture<PairingOperationLease> acquirePairingLease(String value){return submit(()->{
        if(value==null||!value.matches("[0-9a-f]{64}"))throw new SecurityException("Pairing start unavailable");
        StartTicket ticket=pairingTickets.get(value);FormalRelationshipClock.Sample observed=pairingClock.observe();observed.requireValid();
        if(ticket==null||!PairingLifecycleClock.freshProof(ticket.issued,pairingClock.transition(observed)))throw new SecurityException("Pairing start expired");
        PairingOperation operation=pairingSnapshot(ticket.operation.id,ticket.operation.generation,ticket.operation.asDom,observed);
        if(operation==null)throw new SecurityException("Pairing start unavailable");
        PairingLifecycleLedger.Operation ledger=store.pairingOperation(operation.id,operation.generation,pairingDirection(operation.asDom));
        if(ticket.acquired!=null){
            if(ticket.acquired.isClosed()||!operation.live||ledger==null||!capabilityHash(ticket.capability).equals(ledger.cancelHash)){
                ticket.acquired.close();throw new SecurityException("Pairing start already consumed or changed");
            }
            ticket.acquired.update(operation);return ticket.acquired;
        }
        if(!operation.live||operation.active||ledger==null||!capabilityHash(ticket.capability).equals(ledger.cancelHash))throw new SecurityException("Pairing start changed");
        String key=pairingKey(operation);PairingOperationLease incumbent=pairingLeases.get(key);
        if(incumbent!=null&&!incumbent.isClosed()){ticket.acquired=incumbent;return incumbent;}
        if(pairingLeases.size()>=2)throw new SecurityException("Pairing listener capacity reached");
        PairingOperationLease lease=new PairingOperationLease(operation,ticket.capability,ledger,observed,pairingClock,closed->releasePairingLease(key,closed));
        ticket.acquired=lease;
        synchronized(pairingTimerLock){pairingLeases.put(key,lease);pairingDeadlineOwners.put(pairingDirection(operation.asDom),lease);}
        try{transport();installPairingTimer();requestPairingPoll();return lease;}
        catch(Exception unavailable){lease.close();throw unavailable;}
    });}
    private static String capabilityHash(String capability){
        if(capability==null||!capability.matches("[0-9a-f]{64}"))throw new SecurityException("Pairing cancellation unavailable");
        return LocalRelationshipAuthority.digest("pairing-cancel-v1:"+capability);
    }
    public CompletableFuture<Boolean> cancelPairingOperation(String id,String generation,boolean asDom,String capability){return submit(()->{
        FormalRelationshipClock.Sample observed=pairingClock.observe();observed.requireValid();
        PairingOperation selected=pairingSnapshot(id,generation,asDom,observed);
        PairingLifecycleLedger.Operation current=store.currentPairingOperation(pairingDirection(asDom));
        if(selected==null||selected.active||"CANCELLED".equals(selected.state)||"COMPLETE".equals(selected.state)
                ||current!=null&&(!id.equals(current.id)||!generation.equals(current.generation)))return false;
        if(capability==null){
            try{requirePairingAccess(asDom);}
            catch(SecurityException changed){
                PairingOperation latest=pairingSnapshot(id,generation,asDom,observed);
                if(latest!=null&&latest.active)return false;throw changed;
            }
        }
        String hash=capability==null?null:capabilityHash(capability);
        boolean cancelled=store.pairingOperation(()->{
            String expected=secrets.pendingLink(generation);
            boolean changed=store.cancelPairingOperation(id,generation,pairingDirection(asDom),hash,observed,pairingClock);
            if(changed)secrets.removePendingIfMatches(generation,expected);return changed;
        });
        if(cancelled){PairingOperationLease lease=pairingLeases.get(pairingKey(id,generation,asDom));if(lease!=null)lease.close();changed();}
        return cancelled;
    });}
    public void reportPairingServiceState(PairingOperation operation,PairingServiceState state){
        Objects.requireNonNull(operation);Objects.requireNonNull(state);String key=pairingKey(operation);
        if(pairingPresentation.size()<128||pairingPresentation.containsKey(key))pairingPresentation.put(key,state);
    }
    public PairingServiceState pairingServiceState(String id,String generation,boolean asDom){return pairingPresentation.getOrDefault(pairingKey(id,generation,asDom),PairingServiceState.STOPPED);}
    private static ScheduledExecutorService newPairingDeadlineTimer(){
        return Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"subhub-pairing-deadline"));
    }
    private static ScheduledFuture<?> startPairingDeadlineChecks(ScheduledExecutorService deadlineOnly,Collection<PairingOperationLease> leases){
        return deadlineOnly.scheduleWithFixedDelay(()->{for(PairingOperationLease lease:leases)lease.checkDeadline();},0,2,TimeUnit.SECONDS);
    }
    private void installPairingTimer(){synchronized(pairingTimerLock){
        if(pairingTimerInstalled || pairingLeases.isEmpty() || stopped)return;pairingTimerInstalled=true;
        pairingDeadlineWake=startPairingDeadlineChecks(pairingDeadlineTimer,pairingLeases.values());
        pairingPollWake=timer.scheduleWithFixedDelay(this::requestPairingPoll,0,2,TimeUnit.SECONDS);
    }}
    private void stopIdlePairingTimers(){synchronized(pairingTimerLock){
        if(!pairingLeases.isEmpty())return;
        if(pairingDeadlineWake!=null)pairingDeadlineWake.cancel(false);
        if(pairingPollWake!=null)pairingPollWake.cancel(false);
        pairingDeadlineWake=null;pairingPollWake=null;pairingTimerInstalled=false;
    }}
    private void requestPairingPoll(){
        if(pairingLeases.isEmpty()||!pairingPoll.compareAndSet(false,true))return;
        submit(()->{pollPairingLeases();return null;}).whenComplete((ignored,failure)->{
            pairingPoll.set(false);
            if(failure!=null)for(PairingOperationLease lease:pairingLeases.values())lease.close();
        });
    }
    private void pollPairingLeases()throws Exception {
        FormalRelationshipClock.Sample observed=pairingClock.observe();observed.requireValid();
        for(Map.Entry<String,PairingOperationLease> entry:pairingLeases.entrySet()){
            PairingOperationLease lease=entry.getValue();if(lease.isClosed())continue;
            PairingOperation previous=lease.operation(),operation=pairingSnapshot(previous.id,previous.generation,previous.asDom,observed);
            if(operation==null){lease.close();continue;}lease.update(operation);
            if(!operation.live){
                if(!operation.active&&operation.clockCertain)store.expirePairingOperation(operation.id,operation.generation,pairingDirection(operation.asDom),observed,pairingClock);
                lease.close();continue;
            }
            if(operation.active)continue; // Existing committed ready/proof drains keep only their original 55-second deadline.
            PairingLifecycleLedger.Operation bounds=store.pairingOperation(operation.id,operation.generation,pairingDirection(operation.asDom));
            if(bounds==null){lease.close();continue;}lease.observeApproval(bounds,observed);
            transport();
            if(!operation.asDom){
                PairingLifecycleLedger.Operation ledger=store.pairingOperation(operation.id,operation.generation,PairingLifecycleClock.Direction.ACCEPT);
                RemoteStore.Peer peer=ledger==null?null:store.peer(ledger.peer,ledger.generation);
                long now=SystemClock.elapsedRealtime();
                if(peer!=null&&peer.state==RemoteStore.State.PENDING&&now>=nextAttempt.getOrDefault(key(peer),0L)&&busy.add(key(peer)))
                    schedulePeer(peer,System.nanoTime()+TimeUnit.SECONDS.toNanos(55),entry.getKey());
            }
        }
    }
    private boolean hasPairingLease(){for(PairingOperationLease lease:pairingLeases.values())if(!lease.isClosed())return true;return false;}
    private void releasePairingLease(String key,PairingOperationLease closed){
        synchronized(pairingTimerLock){pairingLeases.remove(key,closed);stopIdlePairingTimers();}
        try{operations.execute(()->{
            if(pairingLeases.containsKey(key))return; // A new incarnation already owns this operation.
            // Serialize against activation: stopping an old pending owner cannot interrupt an ACTIVE ready drain.
            try{store.pairingOperation(()->{
                PairingOperationLease successor=pairingLeases.get(key);if(successor!=null&&!successor.isClosed())return null;
                String[] parts=key.split(":",3);PairingLifecycleLedger.Operation operation=store.pairingOperation(parts[1],parts[2],PairingLifecycleClock.Direction.valueOf(parts[0]));
                RemoteStore.Peer peer=operation==null||operation.peer==null?null:store.peer(operation.peer,operation.generation);
                if(peer==null||peer.state!=RemoteStore.State.ACTIVE){
                    for(Map.Entry<Future<?>,String> entry:pairingTasks.entrySet())if(key.equals(entry.getValue()))entry.getKey().cancel(true);
                    for(Map.Entry<PeerTransport.Connection,String> entry:pairingConnections.entrySet())if(key.equals(entry.getValue()))close(entry.getKey());
                }return null;
            });}catch(RuntimeException unavailable){/* Original connection deadlines remain the conservative bound. */}
            suspendIfIdle();
        });}catch(RejectedExecutionException stopped){/* Shutdown owns the endpoint and connections. */}
    }

    PairingInvite restoreInvitation(String id)throws Exception {
        requireDomWorkspace();FormalRelationshipClock.Sample observed=pairingClock.observe();observed.requireValid();
        PairingLifecycleLedger.Operation operation=store.currentPairingOperation(PairingLifecycleClock.Direction.CREATE);
        if(operation==null||!operation.id.equals(id)||operation.stage!=PairingLifecycleLedger.Stage.PENDING
                ||operation.verdict(pairingClock.transition(observed))!=PairingLifecycleClock.Verdict.LIVE)return null;
        String saved=secrets.pendingLink(id);if(saved==null)return null;PairingInvite invite=PairingInvite.restore(saved);
        operation.requireToken(invite.tokenHash());
        if(!invite.id.equals(operation.id)||invite.expiresAt!=operation.bounds.publicWall)throw new SecurityException("Original invitation differs");return invite;
    }
    public CompletableFuture<PairingInvite> ensureInvitation(){long revision=ControllerPinManager.domWorkspaceRevision();return submit(()->{
        java.util.List<String> retired=new java.util.ArrayList<>();
        try{
            requireDomWorkspace();if(revision!=ControllerPinManager.domWorkspaceRevision())throw new SecurityException("Dom workspace changed");
            PairingInvite invite=pairing(transport(),revision).ensureInvitation(retired::addAll);kick();changed();return invite;
        }catch(Exception unavailable){logSessionFailure("ensure-invitation",unavailable);throw unavailable;}
        finally{
            // Only a returned, committed retirement can release an old listener or its exact pending work.
            for(String generation:retired){PairingOperationLease lease=pairingLeases.get(pairingKey(generation,generation,true));if(lease!=null)lease.close();}
        }
    });}
    public CompletableFuture<PairingInvite> createInvite() {return submit(()->{if(!com.subhub.app.security.DeviceRolePreferences.supportsDom(context))throw new SecurityException("Dom capability unavailable");requireDomWorkspace();PairingInvite invite=pairing(transport()).create(System.currentTimeMillis());kick();return invite;});}
    public CompletableFuture<String> localIdentity(){return submit(()->{if(ControllerPinManager.isLocalDomWorkspaceUnlocked())requireDomWorkspace();else requireKeyholder();return transport().localIdentity();});}
    public static final class Enrollment {
        private final RemoteFeature owner;private final PairingInvite invitation;private final long expires;
        private final java.util.concurrent.atomic.AtomicBoolean used=new java.util.concurrent.atomic.AtomicBoolean();
        public final String domIdentity,localIdentity,fingerprint;
        private Enrollment(RemoteFeature owner,PairingInvite invite,String identity){this.owner=owner;invitation=invite;domIdentity=invite.domIdentity;localIdentity=identity;fingerprint=PairingInvite.fingerprint(domIdentity,identity,invite.id);expires=SystemClock.elapsedRealtime()+120_000;}
    }
    private void requireEnrollmentAccess(){
        if(!com.subhub.app.security.DeviceRolePreferences.supportsSub(context))throw new SecurityException("Sub capability unavailable");
        if(controlsLocal())throw new SecurityException("A Dom is already assigned or recovery is unavailable");
    }
    public CompletableFuture<Enrollment> prepareEnrollment(String code){return submit(()->{
        requireEnrollmentAccess();PairingInvite invite=PairingInvite.parse(code,System.currentTimeMillis());String identity=transport().localIdentity();
        if(identity.equals(invite.domIdentity))throw new SecurityException("Cannot pair with this device");return new Enrollment(this,invite,identity);
    });}
    public CompletableFuture<Void> confirmEnrollment(Enrollment enrollment){return submit(()->{
        requireEnrollmentAccess();
        if(enrollment==null||enrollment.owner!=this||SystemClock.elapsedRealtime()>enrollment.expires||!enrollment.used.compareAndSet(false,true))throw new SecurityException("Pairing confirmation expired");
        PairingInvite invite=PairingInvite.parse(enrollment.invitation.code(),System.currentTimeMillis());
        if(!transport().localIdentity().equals(enrollment.localIdentity)||!PairingInvite.fingerprint(invite.domIdentity,enrollment.localIdentity,invite.id).equals(enrollment.fingerprint))throw new SecurityException("Pairing identity changed");
        pairing(transport()).acceptConfirmed(invite,"Dom device");changed();return null;
    });}
    public void cancelEnrollment(RemoteStore.Peer peer){
        requireEnrollmentAccess();RemoteStore.Peer current=store.peer(peer.identity,peer.generation);
        if(current==null||current.localRole!=RemoteProtocol.Role.SUB||current.state!=RemoteStore.State.PENDING)throw new SecurityException("Enrollment is not pending");
        String expected=store.authorityAccess(()->secrets.pendingLink(current.generation));
        FormalRelationshipClock.Sample observed=pairingClock.observe();
        if(!store.cancelPairingOperation(current.generation,current.generation,PairingLifecycleClock.Direction.ACCEPT,null,observed,pairingClock))throw new SecurityException("Enrollment is no longer pending");
        store.authorityAccess(()->{secrets.removePendingIfMatches(current.generation,expected);return null;});
        changed();
    }
    public CompletableFuture<Void> acceptInvite(String link,String name) {return submit(()->{
        if(!com.subhub.app.security.DeviceRolePreferences.supportsSub(context))throw new SecurityException("Sub capability unavailable");
        requireKeyholder();
        pairing(transport()).accept(link,name,System.currentTimeMillis());changed();return null;
    });}
    public CompletableFuture<Void> approve(String invitation,String candidate,String fingerprint) {return submit(()->{
        if(!com.subhub.app.security.DeviceRolePreferences.supportsDom(context))throw new SecurityException("Dom capability unavailable");
        requireDomWorkspace();pairing(transport()).approve(invitation,candidate,fingerprint,System.currentTimeMillis());changed();return null;
    });}
    public CompletableFuture<String> endSession(RemoteStore.Peer peer,String expected){return submit(()->{requireDomWorkspace();String id=endCommands.queue(peer,expected,System.currentTimeMillis());changed();return id;});}
    CompletableFuture<RemotePauseCommands.Snapshot> pauseSnapshot(RemoteStore.Peer peer) {
        return submit(() -> {
            requireDomWorkspace();
            return pauseCommands.snapshot(peer, System.currentTimeMillis());
        });
    }
    CompletableFuture<String> pauseSession(RemoteStore.Peer peer, String expected, int minutes) {
        long workspace = ControllerPinManager.domWorkspaceRevision();
        return submit(() -> {
            requireDomWorkspace();
            String id;
            synchronized (store) {
                synchronized (RuntimeSessionIdentity.LOCK) {
                    if (workspace != ControllerPinManager.domWorkspaceRevision()
                            || !ControllerPinManager.isDomWorkspaceUnlocked() || !DeviceRolePreferences.supportsDom(context))
                        throw new SecurityException("Dom workspace changed");
                    id = pauseCommands.queue(peer, expected, minutes, System.currentTimeMillis());
                }
            }
            changed();
            return id;
        });
    }
    public CompletableFuture<RemoteSessionRuntime.Snapshot> sessionSnapshot(RemoteStore.Peer peer) {
        return submit(() -> {
            requireDomWorkspace();
            RemoteStore.Peer current = store.peer(peer.identity, peer.generation);
            if (current == null || current.state != RemoteStore.State.ACTIVE || current.localRole != RemoteProtocol.Role.DOM)
                throw new SecurityException("Current Sub relationship required");
            if (!RemoteSessionRuntime.applicationEnabled()) return RemoteSessionRuntime.Snapshot.unsupported(current);
            return controlCoordinator(transport()).snapshot(current);
        });
    }
    public CompletableFuture<RemoteSessionRuntime.Review> reviewSession(RemoteStore.Peer peer,
            RemoteSessionCommands.Action action) {
        return submit(() -> {
            requireDomWorkspace();
            if (!RemoteSessionRuntime.applicationEnabled()) throw new UnsupportedOperationException("Session control unavailable");
            return controlCoordinator(transport()).review(peer, action);
        });
    }
    public CompletableFuture<String> confirmSession(RemoteSessionRuntime.Review review) {
        return submit(() -> {
            requireDomWorkspace();
            if (!RemoteSessionRuntime.applicationEnabled()) throw new UnsupportedOperationException("Session control unavailable");
            String id = controlCoordinator(transport()).confirm(review); changed(); return id;
        });
    }
    public CompletableFuture<RemoteSessionRuntime.HardcoreReview> reviewHardcoreStart() {
        return submit(() -> {
            if (!recoveryReady()) throw new IllegalStateException("Relationship recovery unavailable");
            if (!com.subhub.app.security.DeviceRolePreferences.supportsSub(context)
                    || com.subhub.app.security.DeviceRolePreferences.isDomWorkspace(context))
                throw new SecurityException("Local Sub review required");
            if (RemoteSessionRuntime.assignedDom(store) == null) return null;
            String self = transport().localIdentity();
            return RemoteSessionRuntime.reviewHardcore(context, store, self, RemoteSessionClock.observe(context));
        });
    }
    public CompletableFuture<Boolean> acceptHardcoreStartReview(RemoteSessionRuntime.HardcoreReview review) {
        return submit(() -> {
            java.util.Objects.requireNonNull(review);
            if (!recoveryReady()) throw new IllegalStateException("Relationship recovery unavailable");
            String self = transport().localIdentity();
            boolean admin = new com.subhub.app.security.HardcoreModeManager(context).isAdminActive();
            RemoteSessionRuntime.SystemObservation observed = new RemoteSessionRuntime.SystemObservation(self, admin,
                    RemoteSessionClock.observe(context));
            return com.subhub.app.security.SubFeaturePolicy.acceptHardcoreStartReview(context, store, review, observed);
        });
    }
    public void cancel(String invitation) {
        requireDomWorkspace();pairingServiceCancel(invitation);changed();
    }
    private void pairingServiceCancel(String invitation){
        FormalRelationshipClock.Sample observed=pairingClock.observe();
        store.pairingOperation(()->{String expected=secrets.pendingLink(invitation);
            if(store.cancelPairingOperation(invitation,invitation,PairingLifecycleClock.Direction.CREATE,null,observed,pairingClock))
                secrets.removePendingIfMatches(invitation,expected);return null;});
        PairingOperationLease lease=pairingLeases.get(pairingKey(invitation,invitation,true));if(lease!=null)lease.close();
    }
    public void revoke(RemoteStore.Peer peer) {
        RemoteStore.Peer selected=store.authorityObservation(()->store.peer(peer.identity,peer.generation));
        if(selected==null||selected.localRole!=peer.localRole)throw new SecurityException("Relationship changed");
        if(selected.localRole==RemoteProtocol.Role.DOM)requireDomWorkspace();else requireKeyholder();
        if(selected.state==RemoteStore.State.PENDING){
            FormalRelationshipClock.Sample observed=pairingClock.observe();
            store.cancelPairingOperation(selected.generation,selected.generation,pairingDirection(selected.localRole==RemoteProtocol.Role.DOM),null,observed,pairingClock);
            PairingOperationLease lease=pairingLeases.get(pairingKey(selected.generation,selected.generation,selected.localRole==RemoteProtocol.Role.DOM));if(lease!=null)lease.close();changed();return;
        }
        long revision=ControllerPinManager.domWorkspaceRevision();
        store.authorityAccess(()->{
            RemoteStore.Peer current=store.peer(selected.identity,selected.generation);
            if(current==null||current.localRole!=selected.localRole||revision!=ControllerPinManager.domWorkspaceRevision())throw new SecurityException("Relationship changed");
            if(current.localRole==RemoteProtocol.Role.DOM)requireDomWorkspace();else requireKeyholder();
            store.revoke(current.identity,current.generation);return null;
        });
        for(Map.Entry<PeerTransport.Connection,String> entry:connections.entrySet())if(key(peer).equals(entry.getValue()))timer.execute(()->close(entry.getKey()));
        changed();
    }
    private void invalidateAttempts(){synchronized(attemptClockLock){retryResetGeneration=globalDirtyGeneration=++dirtyGeneration;nextAttempt.clear();consecutiveFailures.clear();catchUpTurns.clear();}}
    private boolean backgroundConnection(){return !foreground && backgroundWindows.get()==0 && hasConnectedService();}
    private void invalidateChangedAttempts(){invalidateChangedAttempts(false);}
    private void invalidateChangedAttempts(boolean hiding){
        synchronized(attemptClockLock){
            globalDirtyGeneration=++dirtyGeneration;
            // Repeated source events must not turn an offline background peer into a tight dial loop.
            // Healthy peers still send new data promptly; visibility/network recovery resets all backoff.
            if(hasConnectedService() && (hiding || !foreground))nextAttempt.keySet().removeIf(key->!consecutiveFailures.containsKey(key));
            else {nextAttempt.clear();consecutiveFailures.clear();}
        }
    }
    private long attemptGeneration(){synchronized(attemptClockLock){return dirtyGeneration;}}
    private void finishAttempt(String key,long generation,boolean success,boolean pending,RemoteProtocol.Role localRole,
            RemoteProtocol.Role continuationRole,RemoteProtocol.Role crossedRole){
        synchronized(attemptClockLock){
            if (success) {
                interactiveDue.computeIfPresent(key, (scope, admitted) -> admitted <= generation ? null : admitted);
                telemetryDue.computeIfPresent(key, (scope, admitted) -> admitted <= generation ? null : admitted);
            }
            boolean continueSync = success && !pending && continuationRole != null;
            if (!continueSync) catchUpTurns.remove(key);
            // Preserve immediate wakes for fresh local mutations. A known catch-up still observes
            // its per-peer budget, even when receiving data produced another local sync wake.
            boolean freshInteractive = generation < interactiveDue.getOrDefault(key, 0L);
            boolean freshGlobal = generation < globalDirtyGeneration
                    && (success || pending || !backgroundConnection() || generation < retryResetGeneration);
            boolean freshTelemetry = success && generation < telemetryDue.getOrDefault(key, 0L);
            if (!continueSync && (freshInteractive || freshGlobal || freshTelemetry)) {
                if (success || freshInteractive) consecutiveFailures.remove(key);
                nextAttempt.remove(key);
                return;
            }
            int failures=success?0:Math.min(6,consecutiveFailures.getOrDefault(key,0)+1);
            if(success)consecutiveFailures.remove(key);else consecutiveFailures.put(key,failures);
            long delay;
            if (continueSync) {
                int turns = catchUpTurns.getOrDefault(key, 0);
                delay = RemoteSyncCadence.continuationDelay(backgroundConnection(), continuationRole, turns);
                catchUpTurns.put(key, turns == RemoteSyncCadence.FAST_CONTINUATIONS ? 0 : turns + 1);
            } else if(crossedRole!=null && foreground && backgroundWindows.get()==0 && !success && !pending) {
                delay = RemoteSyncCadence.crossedDialDelay(crossedRole, failures);
            } else if (success && !pending && foreground && backgroundWindows.get() == 0) {
                delay = RemoteSyncCadence.foregroundIdleDelay(localRole);
            } else {
                delay = RemoteSyncCadence.delay(backgroundConnection(),pending,success,failures);
            }
            if(!success)delay+=ThreadLocalRandom.current().nextInt(1000);
            nextAttempt.put(key,SystemClock.elapsedRealtime()+delay);
        }
    }
    public void changed(){invalidateChangedAttempts();synchronizeBackground();if(needsBackground()&&!hasConnectedService())kickBackground();kick();}
    public void changed(RemoteStore.Peer peer) {
        requestPeerSync(peer, true);
    }
    private void requestPeerSync(RemoteStore.Peer peer, boolean interactive) {
        String scope = key(peer);
        synchronized (attemptClockLock) {
            (interactive ? interactiveDue : telemetryDue).put(scope, ++dirtyGeneration);
            if (interactive) consecutiveFailures.remove(scope);
            if (!consecutiveFailures.containsKey(scope)) nextAttempt.remove(scope);
        }
        try { timer.execute(() -> {
            synchronizeBackground();
            if (needsBackground() && !hasConnectedService()) kickBackground();
            kick();
        }); } catch (RejectedExecutionException stopped) { /* Durable updates remain queued. */ }
    }
    private void synchronizeBackground(){backgroundScheduling.synchronize(context,BackgroundSyncPreferences.enabled(context)&&needsBackground());}
    private void kickBackground(){if(BackgroundSyncPreferences.enabled(context))backgroundScheduling.kick(context);}
    /** Save a local choice before retiring only the persistent/background synchronization owners. */
    public boolean setBackgroundSyncEnabled(boolean enabled){
        synchronized(backgroundPreferenceChangeLock){
            boolean saved=BackgroundSyncPreferences.set(context,enabled);
            // A failed disk commit can still publish the new in-memory preference. Runtime follows that observation.
            if(!BackgroundSyncPreferences.enabled(context)){
                synchronized(connectedServiceLock){
                    ConnectedServiceLease selected=connectedServiceLease;if(selected!=null)selected.close();
                }
                context.stopService(new android.content.Intent(context,PeerSyncForegroundService.class));
                if (!foreground) for (PeerTransport.Connection connection : bulkConnections) close(connection);
            }
            synchronizeBackground();
            if(BackgroundSyncPreferences.enabled(context)){requestConnectedServiceStart();requestAutomaticSync();}
            else {
                if (foreground) requestAutomaticSync();
                deferSuspendIfIdle();
            }
            return saved;
        }
    }
    public void kick(){if(hasConnectedService()){scheduleConnectedSync(0);return;}try{timer.execute(()->{try{if(foreground)tick();}catch(RuntimeException ignored){android.util.Log.w("PeerSync","Sync attempt deferred");}});}catch(RejectedExecutionException ignored){}}
    public boolean isConnected(RemoteStore.Peer peer){return connections.containsValue(key(peer));}
    private static String key(RemoteStore.Peer peer){return peer.identity+":"+peer.generation;}
    private void requireKeyholder(){store.authorityAccess(()->{if(!ControllerPinManager.isSessionUnlocked())throw new SecurityException("Keyholder access required");return null;});}
    /** Outgoing Dom authority is independent of the incoming Sub's controller availability. */
    void requireDomWorkspace(){
        long revision=ControllerPinManager.domWorkspaceRevision();
        boolean local=ControllerPinManager.isLocalDomWorkspaceUnlocked();
        com.subhub.app.security.KeyholderProvider provider=People.keyholder();
        store.authorityAccess(()->{
            if(revision!=ControllerPinManager.domWorkspaceRevision()||provider!=People.keyholder()
                    ||local!=ControllerPinManager.isLocalDomWorkspaceUnlocked()
                    ||!com.subhub.app.security.DeviceRolePreferences.supportsDom(context)
                    ||!ControllerPinManager.isDomWorkspaceUnlocked())throw new SecurityException("Dom workspace changed");
            return null;
        });
    }
    private PairingService pairing(PeerTransport transport){return pairing(transport,-1);}
    private PairingService pairing(PeerTransport transport,long revision){return new PairingService(store,secrets,transport,keyholder,
            ControllerPinManager::isSessionUnlocked,
            ()->{requireDomWorkspace();if(revision>=0&&revision!=ControllerPinManager.domWorkspaceRevision())throw new SecurityException("Dom workspace changed");return true;},android.os.Build.MODEL,pairingClock);}

    private static final class EndpointDeferred extends IOException {
        EndpointDeferred(Throwable cause) { super("Endpoint reconnect deferred", cause); }
    }

    private PeerTransport transport() throws Exception {
        if(!recoveryReady())throw new IOException("Configuration recovery is pending");
        synchronized(endpointLock) {
            if(!librariesRetired){store.retireLibraries();librariesRetired=true;}
            if(endpoint==null) {
                if (SystemClock.elapsedRealtime() < nextEndpointAttempt) throw new EndpointDeferred(null);
                byte[] seed=secrets.identitySeed();
                try {
                    Set<String> relays=context.getSharedPreferences("subhub_peer_transport",0).getStringSet("relay_urls",null);
                    if(relays!=null && relays.size()>8)throw new IOException("Too many relay endpoints");
                    endpoint=IrohPeerTransport.open(context,seed,relays==null?null:relays.toArray(new String[0]),10_000);
                } catch (Exception unavailable) {
                    deferEndpointAttempt();
                    throw new EndpointDeferred(unavailable);
                } finally { Arrays.fill(seed, (byte) 0); }
                PeerTransport started=endpoint;acceptor.execute(()->accept(started));
            }
            return endpoint;
        }
    }
    private boolean needsBackground() {
        if(!recoveryReady())return false;
        for(RemoteStore.Peer peer:store.peers(true))if(store.canExchange(peer) && (peer.state!=RemoteStore.State.REVOKED || !"true".equals(store.metadata(peer.identity,peer.generation,"revocation_delivered",""))))return true;
        try {
            return liveInvitation();
        } catch (IllegalStateException unavailable) {
            // An unverified linking receipt cannot start background sync or prevent the app from opening.
            return false;
        }
    }
    private boolean liveInvitation(){
        if (!DeviceRolePreferences.supportsDom(context)) return false;
        FormalRelationshipClock.Sample observed=pairingClock.observe();observed.requireValid();
        PairingLifecycleLedger.Operation current=store.currentPairingOperation(PairingLifecycleClock.Direction.CREATE);
        return current!=null&&current.verdict(pairingClock.transition(observed))==PairingLifecycleClock.Verdict.LIVE;
    }
    private void tick() {
        long now=SystemClock.elapsedRealtime();
        if (endpoint == null) {
            if (now < nextEndpointAttempt) return;
            if (needsBackground() && warming.compareAndSet(false, true)) warmTransport();
        }
        for(RemoteStore.Peer peer:outgoingPeers()) {
            if(!store.canExchange(peer) || peer.state==RemoteStore.State.PENDING && peer.localRole==RemoteProtocol.Role.DOM)continue;
            if(peer.state==RemoteStore.State.REVOKED && "true".equals(store.metadata(peer.identity,peer.generation,"revocation_delivered","")))continue;
            if (peer.state == RemoteStore.State.ACTIVE) scheduleTransfers(peer);
            String key=key(peer);if(now<nextAttempt.getOrDefault(key,0L) || !busy.add(key))continue;
            schedulePeer(peer,System.nanoTime()+TimeUnit.SECONDS.toNanos(55));
        }
    }
    private List<RemoteStore.Peer> outgoingPeers() {
        List<RemoteStore.Peer> peers=new ArrayList<>(store.peers(true));
        // Offer retained delivery first; its single permit leaves the other worker for a current peer.
        peers.sort(Comparator.comparingInt((RemoteStore.Peer peer)->peer.state==RemoteStore.State.REVOKED?0:1)
                .thenComparingInt(peer -> interactiveDue.containsKey(key(peer)) ? 0 : 1)
                .thenComparingLong(peer->nextAttempt.getOrDefault(key(peer),0L)));
        return peers;
    }
    private Future<Boolean> schedulePeer(RemoteStore.Peer peer,long deadline){return schedulePeer(peer,deadline,null);}
    private Future<Boolean> schedulePeer(RemoteStore.Peer peer,long deadline,String pairingOwner) {
        String key=key(peer);boolean revoked=peer.state==RemoteStore.State.REVOKED;
        long generation=attemptGeneration();
        if(revoked&&!revocations.tryAcquire()){deferAdmission(key,generation);busy.remove(key);return null;}
        boolean foregroundDial=foreground && backgroundWindows.get()==0 && peer.state==RemoteStore.State.ACTIVE;
        AdmittedTask<Boolean> task=new AdmittedTask<>(()->runPeer(peer,deadline,pairingOwner,generation,foregroundDial),()->{
            if(revoked)revocations.release();busy.remove(key);scheduleConnectedSync(0);
            for(Future<?> finished:pairingTasks.keySet())if(finished.isDone()){pairingTasks.remove(finished);pairingTaskDeadlines.remove(finished);}suspendIfIdle();
        });
        if(pairingOwner!=null){pairingTasks.put(task,pairingOwner);pairingTaskDeadlines.put(task,deadline);}
        try{sessions.execute(task);return task;}catch(RejectedExecutionException full){deferAdmission(key,generation);task.cancel(false);return null;}
    }
    private void deferAdmission(String key,long generation){
        synchronized (attemptClockLock) {
            if (generation < globalDirtyGeneration || generation < interactiveDue.getOrDefault(key, 0L)
                    || generation < telemetryDue.getOrDefault(key, 0L)) return;
            long now = SystemClock.elapsedRealtime();
            if (nextAttempt.getOrDefault(key, 0L) <= now) nextAttempt.put(key, now + 2_000);
        }
    }
    /** Exception messages and causes may contain private wire data; record only bounded code locations. */
    private static void logSessionFailure(String direction,Exception failure) {
        try {
            android.util.Log.w("PeerSync",sessionFailureSummary(direction,failure));
        } catch(RuntimeException ignored) { /* Diagnostics never replace the existing failure path. */ }
    }
    /** Code locations and numeric errno only: exception messages can contain peer data or secrets. */
    static String sessionFailureSummary(String direction,Throwable failure) {
        StringBuilder value=new StringBuilder("Session failure ").append(boundedCodeName(direction));
        Set<Throwable> seen=Collections.newSetFromMap(new IdentityHashMap<Throwable,Boolean>());
        Throwable current=failure;int causes=0;
        while(current!=null&&causes<4) {
            if(!seen.add(current)){value.append(" cause-cycle");break;}
            value.append(causes++==0?" ":" caused-by ").append(boundedCodeName(current.getClass().getName()));
            if(current instanceof android.system.ErrnoException)
                value.append(" errno=").append(((android.system.ErrnoException)current).errno);
            int frames=0,scanned=0;
            for(StackTraceElement frame:current.getStackTrace()) {
                if(++scanned>64)break;
                if(!frame.getClassName().startsWith("com.subhub.app."))continue;
                value.append(" at ").append(boundedCodeName(frame.getClassName())).append('.')
                        .append(boundedCodeName(frame.getMethodName())).append(':').append(frame.getLineNumber());
                if(++frames==6)break;
            }
            if(value.length()>=4000)return value.substring(0,4000)+" truncated";
            current=current.getCause();
        }
        if(current!=null&&causes==4)value.append(" cause-truncated");
        return value.length()>4096?value.substring(0,4096):value.toString();
    }
    private static String boundedCodeName(String name) {
        return name==null?"unknown":name.substring(0,Math.min(160,name.length()));
    }
    private static ScheduledThreadPoolExecutor newPeerClock() {
        ScheduledThreadPoolExecutor clock = new ScheduledThreadPoolExecutor(1,
                runnable -> new Thread(runnable, "subhub-peer-clock"));
        clock.setRemoveOnCancelPolicy(true);
        return clock;
    }

    private static final class ConnectionDeadline {
        final long atNanos;
        volatile ScheduledFuture<?> callback;

        ConnectionDeadline(long atNanos) { this.atNanos = atNanos; }

        void cancel() {
            ScheduledFuture<?> selected = callback;
            if (selected != null) selected.cancel(false);
        }
    }

    private void track(PeerTransport.Connection connection,String key,long deadline) {
        connections.put(connection, key);
        ConnectionDeadline selected = new ConnectionDeadline(deadline);
        ConnectionDeadline previous = connectionDeadlines.put(connection, selected);
        if (previous != null) previous.cancel();
        try {
            selected.callback = timer.schedule(() -> {
                if (connectionDeadlines.remove(connection, selected)) close(connection);
            }, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            // Completion or expiry can win before the future is published.
            if (connectionDeadlines.get(connection) != selected) selected.cancel();
        } catch (RejectedExecutionException stopped) {
            if (connectionDeadlines.get(connection) == selected) close(connection);
        }
    }

    private long connectionDeadlineOrNow(PeerTransport.Connection connection) {
        ConnectionDeadline selected = connectionDeadlines.get(connection);
        return selected == null ? System.nanoTime() : selected.atNanos;
    }

    private void cancelConnectionDeadline(PeerTransport.Connection connection) {
        ConnectionDeadline selected = connectionDeadlines.remove(connection);
        if (selected != null) selected.cancel();
    }

    private void untrack(PeerTransport.Connection connection) {
        connections.remove(connection);
        cancelConnectionDeadline(connection);
        pairingConnections.remove(connection);
    }
    private boolean runPeer(RemoteStore.Peer peer,long deadline,String pairingOwner,long generation,boolean foregroundDial) {
        String key=key(peer);
        PeerSyncDiagnostics.Scope observations = peer.state == RemoteStore.State.ACTIVE ? syncDiagnostics.observe(key) : null;
        PeerSyncDiagnostics.Attempt progress = observations == null ? null
                : new PeerSyncDiagnostics.Attempt(PeerSyncDiagnostics.Phase.CONNECTING);
        if (observations != null) observations.interactive.active = progress;
        boolean success = false, endpointDeferred = false;
        RemoteProtocol.Role continuationRole=null;
        OutboundHello hello=null;
        try (NetworkWake wake=hasConnectedService()?new NetworkWake(context,deadline):null) {
            RemoteStore.Peer requested=peer;
            peer=store.authorityAccess(()->{RemoteStore.Peer current=store.peer(requested.identity,requested.generation);if(current==null||current.localRole!=requested.localRole||!store.canExchange(current))throw new SecurityException("Retained peer changed");return current;});
            remaining(deadline);PeerTransport active=transport();PeerTransport.Connection connection;
            if (foregroundDial && foreground && peer.state==RemoteStore.State.ACTIVE) {
                hello=new OutboundHello(active,peer.localRole);
                outboundHellos.put(key,hello);
            }
            connection = dialWithinDeadline(active, peer.identity, peer.route, deadline);
            noteEndpointProgress(active);
            if(Thread.currentThread().isInterrupted()){close(connection);throw new InterruptedException("Sync work stopped");}
            track(connection,key,deadline);
            if(Thread.currentThread().isInterrupted()){untrack(connection);close(connection);throw new InterruptedException("Sync work stopped");}
            if(peer.state==RemoteStore.State.PENDING&&pairingOwner!=null)pairingConnections.put(connection,pairingOwner);
            try(PeerTransport.Connection selected=connection) {
                if(peer.state==RemoteStore.State.PENDING)success=pairing(active).resume(selected,peer);
                else if(peer.state==RemoteStore.State.REVOKED){session(active).sendRevocation(selected,peer,deadline);success=true;}
                else {
                    PeerTransport.Connection observed = selected;
                    if (progress != null) {
                        progress.phase = PeerSyncDiagnostics.Phase.NEGOTIATING;
                        observed = progress.observe(selected);
                    }
                    if (session(active, progress).outgoing(observed,peer,deadline,hello==null?null:hello::acknowledged))
                        continuationRole=peer.localRole;
                    success=true;
                    if (observations != null) observations.updateRequired = false;
                }
            } finally{untrack(connection);}
            if(success)store.putMetadata(peer.identity,peer.generation,"connection_error","");
        } catch (EndpointDeferred deferred) {
            // An unopened local listener says nothing about the remote peer or its retry schedule.
            endpointDeferred = true;
        } catch(Exception unavailable){
            logSessionFailure(peer.state==RemoteStore.State.ACTIVE?"outgoing-active":peer.state==RemoteStore.State.REVOKED?"outgoing-revoked":"outgoing-pending",unavailable);
            if (observations != null && unavailable instanceof RemoteSession.UpdateRequired) observations.updateRequired = true;
            store.putMetadata(peer.identity,peer.generation,"connection_error", unavailable instanceof RemoteSession.UpdateRequired
                    ? context.getString(com.subhub.app.R.string.remote_sync_update_required) : "Unable to sync");
        }
        finally {
            if (observations != null) {
                if (endpointDeferred) observations.interactive.defer();
                else observations.interactive.finish(success);
            }
            RemoteProtocol.Role crossedRole=null;
            if (hello!=null) {
                if (hello.finish()) crossedRole=hello.role;
                outboundHellos.remove(key,hello);
            }
            if (!endpointDeferred)
                finishAttempt(key,generation,success,peer.state!=RemoteStore.State.ACTIVE,peer.localRole,continuationRole,crossedRole);
        }
        return success;
    }
    private void accept(PeerTransport active) {
        while(endpoint==active) {
            PeerTransport.Connection connection;
            try{connection=active.awaitIncoming(2000);}catch(SocketTimeoutException waiting){continue;}
            catch(IOException unavailable){break;}
            if(endpoint!=active){close(connection);break;}
            noteEndpointProgress(active);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(55);track(connection,"",deadline);
            leases.incrementAndGet();
            AtomicBoolean transferred = new AtomicBoolean();
            AdmittedTask<Void> opener = new AdmittedTask<>(() -> {
                connection.setReadTimeoutMillis(Math.min(8_000, remaining(deadline)));
                JSONObject first = RemoteProtocol.read(connection.input());
                if (FullAccessChannel.OPEN.equals(first.optString("type"))) {
                    transferred.set(admitFullAccess(active, connection, first));
                } else if (RemoteSession.BulkLane.fromGreeting(first.optString("type")) != null) {
                    if (!bulkAllowed()) return null;
                    RemoteSession.BulkLane lane = RemoteSession.BulkLane.fromGreeting(first.optString("type"));
                    AdmittedTask<Void> job = new AdmittedTask<>(() -> {
                        receiveBulk(active, connection, first, deadline, lane);
                        return null;
                    }, () -> releaseIncoming(connection));
                    transferred.set(true);
                    try { (lane == RemoteSession.BulkLane.MEDIA ? mediaIncoming : bulkIncoming).execute(job); }
                    catch (RejectedExecutionException full) { job.cancel(false); }
                } else if (PairedNotificationSignal.OFFER.equals(first.optString("type"))) {
                    AdmittedTask<Void> signal = new AdmittedTask<>(() -> {
                        receivePairedNotificationSignal(connection, first);
                        return null;
                    }, () -> releaseIncoming(connection));
                    transferred.set(true);
                    try { notificationSignalIncoming.execute(signal); }
                    catch (RejectedExecutionException full) { signal.cancel(false); }
                } else {
                    // A full sync must never occupy the workers admitting new interactive views.
                    AdmittedTask<Void> session = new AdmittedTask<>(() -> {
                        incoming(active, connection, first, deadline);
                        return null;
                    }, () -> releaseIncoming(connection));
                    transferred.set(true);
                    try { incomingSessions.execute(session); }
                    catch (RejectedExecutionException full) { session.cancel(false); }
                }
                return null;
            }, () -> {
                if (!transferred.get()) releaseIncoming(connection);
            });
            try { incomingOpeners.execute(opener); }
            catch (RejectedExecutionException full) { opener.cancel(false); }
        }
        boolean failed=false;
        synchronized (endpointLock) {
            if (endpoint == active) {
                endpoint = null;
                deferEndpointAttempt();
                failed = true;
            }
        }
        if (failed) {
            close(active);
            scheduleConnectedSync(Math.max(0, nextEndpointAttempt - SystemClock.elapsedRealtime()));
        }
    }
    private void releaseIncoming(PeerTransport.Connection connection) {
        untrack(connection);
        close(connection);
        leases.decrementAndGet();
        suspendIfIdle();
    }

    private boolean bulkAllowed() {
        return !stopped && (foreground || BackgroundSyncPreferences.enabled(context)
                && (hasConnectedService() || backgroundWindows.get() > 0));
    }

    /** A local read for the Diagnostics screen. It does not initialize or wake the sync runtime. */
    public static List<PeerSyncDiagnostics.Peer> syncDiagnosticsSnapshot(RemoteProtocol.Role role) {
        RemoteFeature active = instance;
        if (active == null || active.stopped || role == null || role != syncDiagnosticsRole(active.context)) return List.of();
        List<PeerSyncDiagnostics.Peer> result = active.readSyncDiagnostics(role);
        return role == syncDiagnosticsRole(active.context) ? result : List.of();
    }

    public static RemoteProtocol.Role syncDiagnosticsRole(Context context) {
        DeviceRolePreferences.Mode mode = DeviceRolePreferences.get(context);
        if (mode != DeviceRolePreferences.Mode.SUB_ONLY && ControllerPinManager.isLocalDomWorkspaceUnlocked()) {
            return RemoteProtocol.Role.DOM;
        }
        return mode == DeviceRolePreferences.Mode.DOM_ONLY ? null : RemoteProtocol.Role.SUB;
    }

    private List<PeerSyncDiagnostics.Peer> readSyncDiagnostics(RemoteProtocol.Role localRole) {
        long now = SystemClock.elapsedRealtime();
        boolean paused = !bulkAllowed();
        boolean waitingForEndpoint = endpoint == null;
        long endpointDelay = Math.max(0, nextEndpointAttempt - now);
        List<PeerSyncDiagnostics.Peer> result = new ArrayList<>();
        RemoteProtocol.Role remoteRole = localRole == RemoteProtocol.Role.DOM ? RemoteProtocol.Role.SUB : RemoteProtocol.Role.DOM;
        for (RemoteStore.SyncQueue queue : store.syncQueues(localRole)) {
            String scope = queue.scope();
            PeerSyncDiagnostics.Scope observations = syncDiagnostics.scope(scope);
            boolean localEdit = interactiveDue.containsKey(scope);
            boolean workerBusy = busy.contains(scope);
            boolean updateRequired = observations != null && observations.updateRequired;
            long taskActions = com.subhub.app.tasks.TaskRuntime.pendingPeerActions(queue.taskScope());
            boolean tasksAllowed = localRole != RemoteProtocol.Role.SUB
                    || com.subhub.app.security.SubFeaturePolicy.allowed(context, "tasks");
            long taskMedia = tasksAllowed ? com.subhub.app.tasks.TaskRuntime.pendingPeerMedia(queue.taskScope()) : -1;
            boolean hasInteractiveWork = localEdit || queue.pendingInteractiveRows() > 0 || taskActions > 0 || workerBusy;
            long interactiveDelay = Math.max(0, nextAttempt.getOrDefault(scope, 0L) - now);
            PeerSyncDiagnostics.Waiting interactiveWaiting;
            if (updateRequired) interactiveWaiting = PeerSyncDiagnostics.Waiting.UPDATE_REQUIRED;
            else if (paused) interactiveWaiting = PeerSyncDiagnostics.Waiting.PAUSED;
            else if (consecutiveFailures.containsKey(scope) && interactiveDelay > 0) interactiveWaiting = PeerSyncDiagnostics.Waiting.RETRY;
            else if (hasInteractiveWork && waitingForEndpoint) interactiveWaiting = PeerSyncDiagnostics.Waiting.CONNECTION;
            else if (workerBusy) interactiveWaiting = PeerSyncDiagnostics.Waiting.WORKER;
            else if (hasInteractiveWork) interactiveWaiting = PeerSyncDiagnostics.Waiting.QUEUED;
            else interactiveWaiting = PeerSyncDiagnostics.Waiting.IDLE;

            boolean bulkWasRequested = historyQueue.requested.containsKey(scope);
            boolean bulkExpected = observations != null && observations.bulkHint().expected();
            boolean mediaWasRequested = mediaQueue.requested.containsKey(scope);
            boolean mediaExpected = observations != null && observations.mediaHint().expected();
            long bulkDelay = Math.max(0, historyQueue.due(scope, foreground) - now);
            long mediaDelay = Math.max(0, mediaQueue.due(scope, foreground) - now);
            boolean bulkAdmitted = bulkAdmissions.admitted(scope, RemoteSession.BulkLane.HISTORY);
            boolean mediaAdmitted = queue.separateMedia() && bulkAdmissions.admitted(scope, RemoteSession.BulkLane.MEDIA);
            PeerSyncDiagnostics.Waiting bulkWaiting = transferWaiting(updateRequired, paused, bulkWasRequested,
                    bulkDelay, waitingForEndpoint, endpointDelay, bulkAdmitted, bulkExpected || queue.pendingHistoryRows() > 0
                            || !queue.separateMedia() && taskMedia > 0);
            PeerSyncDiagnostics.Waiting mediaWaiting = transferWaiting(updateRequired, paused, mediaWasRequested,
                    mediaDelay, waitingForEndpoint, endpointDelay, mediaAdmitted, mediaExpected || taskMedia > 0);
            PeerSyncDiagnostics.LaneState interactive = observations == null ? null : observations.interactive;
            PeerSyncDiagnostics.LaneState bulk = observations == null ? null : observations.bulk;
            PeerSyncDiagnostics.LaneState media = observations == null ? null : observations.media;
            result.add(new PeerSyncDiagnostics.Peer(remoteRole, queue.pendingInteractiveRows(), queue.pendingHistoryRows(), taskActions, taskMedia, localEdit,
                    diagnosticLane(interactive, interactiveWaiting, interactiveDelay, endpointDelay,
                            localEdit || queue.pendingInteractiveRows() > 0 || taskActions > 0, workerBusy, queue.lastSyncAt()),
                    diagnosticLane(bulk, bulkWaiting, bulkDelay, endpointDelay, bulkWasRequested, bulkAdmitted, 0),
                    queue.lastSyncAt(), bulk == null ? 0 : bulk.lastCompletedAt,
                    diagnosticLane(media, mediaWaiting, mediaDelay, endpointDelay, mediaWasRequested, mediaAdmitted, 0),
                    queue.separateMedia()));
        }
        return result;
    }

    private static PeerSyncDiagnostics.Waiting transferWaiting(boolean updateRequired, boolean paused, boolean requested,
            long retryDelay, boolean waitingForEndpoint, long endpointDelay, boolean admitted, boolean peerHasWork) {
        if (updateRequired) return PeerSyncDiagnostics.Waiting.UPDATE_REQUIRED;
        if (paused) return PeerSyncDiagnostics.Waiting.PAUSED;
        if (admitted) return PeerSyncDiagnostics.Waiting.WORKER;
        if (requested && waitingForEndpoint && endpointDelay >= retryDelay) return PeerSyncDiagnostics.Waiting.CONNECTION;
        if (requested && retryDelay > 0) return PeerSyncDiagnostics.Waiting.RETRY;
        if (requested) return PeerSyncDiagnostics.Waiting.QUEUED;
        return peerHasWork ? PeerSyncDiagnostics.Waiting.PEER : PeerSyncDiagnostics.Waiting.IDLE;
    }

    private static PeerSyncDiagnostics.Lane diagnosticLane(PeerSyncDiagnostics.LaneState state,
            PeerSyncDiagnostics.Waiting waiting, long retryDelay, long endpointDelay, boolean requested,
            boolean admitted, long persistedCompletion) {
        long remaining = switch (waiting) {
            case RETRY -> retryDelay;
            case CONNECTION -> endpointDelay;
            default -> 0;
        };
        PeerSyncDiagnostics.Attempt attempt = state == null ? null : state.active;
        return new PeerSyncDiagnostics.Lane(attempt == null ? null : attempt.snapshot(), waiting, remaining,
                requested, admitted, state == null ? persistedCompletion : Math.max(state.lastCompletedAt, persistedCompletion),
                state == null ? 0 : state.lastFailedAt, state == null ? 0 : state.consecutiveFailures,
                state == null ? null : state.last);
    }

    private void requestAppIconSync(com.subhub.app.util.RemoteAppIcon request) {
        String scope = request.peer + ":" + request.generation;
        if (stopped || !pendingIconWakes.add(scope)) return;
        try {
            timer.execute(() -> {
                pendingIconWakes.remove(scope);
                if (stopped) return;
                try {
                    RemoteStore.Peer peer = store.authorityAccess(() -> store.peer(request.peer, request.generation));
                    if (peer == null || peer.state != RemoteStore.State.ACTIVE || !appIcons.pendingDemand(peer)) return;
                    if (RemoteSession.separateMediaNegotiated(store, peer) || verifiedIconLanes.contains(scope))
                        requestMedia(peer, true);
                    else requestPeerSync(peer, false);
                } catch (RuntimeException unavailable) {
                    // A later wake can try the retained, peer-scoped icon demand again.
                }
            });
        } catch (RejectedExecutionException stopped) {
            pendingIconWakes.remove(scope);
        }
    }

    /** A visible attachment can request recovery without resetting peer retry backoff. */
    public void requestTaskMedia(RemoteStore.Peer peer) {
        String scope = key(peer);
        if (stopped || !foreground || !pendingTaskMediaWakes.add(scope)) return;
        try {
            timer.execute(() -> {
                try {
                    if (stopped || !foreground) return;
                    RemoteStore.Peer current = store.authorityObservation(() -> store.peer(peer.identity, peer.generation));
                    if (current == null || current.state != RemoteStore.State.ACTIVE || current.localRole != peer.localRole) return;
                    if (current.localRole == RemoteProtocol.Role.DOM) requestMedia(current, true);
                    else requestPeerSync(current, false);
                } catch (RuntimeException unavailable) {
                    // A later peer exchange can discover the retained attachment reference.
                } finally {
                    pendingTaskMediaWakes.remove(scope);
                }
            });
        } catch (RejectedExecutionException stopped) {
            pendingTaskMediaWakes.remove(scope);
        }
    }

    private void requestBulk(RemoteStore.Peer peer) {
        requestTransfer(peer, historyQueue, false);
    }

    private void requestMedia(RemoteStore.Peer peer, boolean urgent) {
        requestTransfer(peer, RemoteSession.separateMediaNegotiated(store, peer) ? mediaQueue : historyQueue, urgent);
    }

    private void requestTransfer(RemoteStore.Peer peer, BulkQueue queue, boolean urgent) {
        if (stopped || peer.localRole != RemoteProtocol.Role.DOM || peer.state != RemoteStore.State.ACTIVE) return;
        queue.request(key(peer), urgent);
        scheduleTransfer(peer, queue);
    }

    private void scheduleTransfers(RemoteStore.Peer peer) {
        if (peer.localRole != RemoteProtocol.Role.DOM) return;
        scheduleTransfer(peer, mediaQueue);
        scheduleTransfer(peer, historyQueue);
    }

    private void resumeForegroundTransfers() {
        if (!foreground || stopped || mediaQueue.requested.isEmpty()) return;
        for (RemoteStore.Peer peer : store.peers(false)) {
            if (!foreground || stopped) return;
            if (peer.localRole != RemoteProtocol.Role.DOM || peer.state != RemoteStore.State.ACTIVE || !store.canExchange(peer))
                continue;
            String scope = key(peer);
            if (!mediaQueue.requested.containsKey(scope)) continue;
            mediaQueue.backoff.computeIfPresent(scope, (key, retry) -> TransferRetry.fixed(retry.foregroundDue()));
            scheduleTransfer(peer, mediaQueue);
        }
    }

    private void promoteMedia(String scope) {
        BlockingQueue<Runnable> jobs = mediaOutgoing.getQueue();
        synchronized (jobs) {
            for (Runnable work : jobs) {
                if (work instanceof MediaJob job && job.scope.equals(scope)) {
                    // A worker might already have dequeued this job. Only reorder jobs we remove.
                    if (!job.urgent && jobs.remove(job)) {
                        job.urgent = true;
                        jobs.offer(job);
                        if (mediaOutgoing.isShutdown() && jobs.remove(job)) job.cancel(false);
                    }
                    return;
                }
            }
        }
    }

    private void scheduleTransfer(RemoteStore.Peer peer, BulkQueue queue) {
        String scope = key(peer);
        Boolean pending = queue.requested.get(scope);
        if (pending == null || !bulkAllowed()) return;
        boolean separate = RemoteSession.separateMediaNegotiated(store, peer);
        if (queue == mediaQueue && !separate) {
            Boolean retained = queue.requested.remove(scope);
            if (retained != null) {
                queue.backoff.remove(scope);
                queue.failures.remove(scope);
                queue.cancelWake(scope);
                requestTransfer(peer, historyQueue, retained);
            }
            return; // A newly negotiated legacy lane can drain the same durable offsets.
        }
        RemoteSession.BulkLane lane = queue == mediaQueue ? RemoteSession.BulkLane.MEDIA
                : separate ? RemoteSession.BulkLane.HISTORY : RemoteSession.BulkLane.COMBINED;
        if (queue.due(scope, foreground) > SystemClock.elapsedRealtime()) {
            retryTransfer(peer, queue);
            return;
        }
        if (!bulkAdmissions.acquire(scope, lane)) {
            if (queue == mediaQueue && pending) promoteMedia(scope);
            return;
        }
        // A finishing worker can publish a later retry before releasing its claim.
        if (!queue.requested.containsKey(scope) || !bulkAllowed() || queue.due(scope, foreground) > SystemClock.elapsedRealtime()) {
            bulkAdmissions.release(scope, lane);
            retryTransfer(peer, queue);
            return;
        }
        queue.cancelWake(scope);
        leases.incrementAndGet();
        java.util.concurrent.Callable<Void> work = () -> {
            runTransfer(peer, queue, lane);
            return null;
        };
        Runnable release = () -> {
            bulkAdmissions.release(scope, lane);
            leases.decrementAndGet();
            // A legacy claim can block a queue until the selected transfer releases it.
            retryTransfer(peer, queue);
            retryTransfer(peer, queue == mediaQueue ? historyQueue : mediaQueue);
            deferSuspendIfIdle();
        };
        AdmittedTask<Void> job = queue == mediaQueue
                ? new MediaJob(work, release, scope, pending, mediaOrder.getAndIncrement()) : new AdmittedTask<>(work, release);
        try {
            queue.outgoing.execute(job);
            // Catch a request that arrived after the claim and before the executor accepted the job.
            if (queue == mediaQueue && !pending && Boolean.TRUE.equals(queue.requested.get(scope))) promoteMedia(scope);
        }
        catch (RejectedExecutionException full) {
            queue.backoff.put(scope, TransferRetry.fixed(SystemClock.elapsedRealtime() + 2_000));
            job.cancel(false);
        }
    }

    private void retryTransfer(RemoteStore.Peer peer, BulkQueue queue) {
        String scope = key(peer);
        if (!queue.requested.containsKey(scope) || !bulkAllowed()) return;
        synchronized (queue.wakes) {
            if (!queue.requested.containsKey(scope) || !bulkAllowed()) return;
            long now = SystemClock.elapsedRealtime();
            long at = Math.max(now + 250, queue.due(scope, foreground));
            TransferWake previous = queue.wakes.get(scope);
            if (previous != null && previous.at <= at) return;
            TransferWake wake = new TransferWake(at);
            try {
                wake.future = timer.schedule(() -> {
                    synchronized (queue.wakes) {
                        if (!queue.wakes.remove(scope, wake)) return;
                    }
                    scheduleTransfer(peer, queue);
                }, at - now, TimeUnit.MILLISECONDS);
                queue.wakes.put(scope, wake);
                if (previous != null) previous.future.cancel(false);
            } catch (RejectedExecutionException stopped) { /* Endpoint ownership is retiring. */ }
        }
    }

    private void runTransfer(RemoteStore.Peer peer, BulkQueue queue, RemoteSession.BulkLane lane) {
        String scope = key(peer);
        if (!bulkAllowed()) return;
        boolean separate = RemoteSession.separateMediaNegotiated(store, peer);
        if ((lane != RemoteSession.BulkLane.COMBINED) != separate) return; // Re-admit after changing capabilities.
        Boolean requested = queue.requested.remove(scope);
        if (requested == null) return;
        boolean media = lane == RemoteSession.BulkLane.MEDIA;
        PeerSyncDiagnostics.Scope observations = syncDiagnostics.observe(scope);
        PeerSyncDiagnostics.LaneState state = media ? observations.media : observations.bulk;
        PeerSyncDiagnostics.BulkHint hint = media ? observations.mediaHint() : observations.bulkHint();
        PeerSyncDiagnostics.Attempt progress = new PeerSyncDiagnostics.Attempt(PeerSyncDiagnostics.Phase.CONNECTING);
        state.active = progress;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
        boolean succeeded = false, deferred = false;
        try (NetworkWake wake = hasConnectedService() ? new NetworkWake(context, deadline) : null) {
            RemoteStore.Peer current = withActivePeer(peer, () -> store.peer(peer.identity, peer.generation));
            PeerTransport active = transport();
            PeerTransport.Connection connection = dialFullAccess(active, current.identity, current.route);
            bulkConnections.add(connection);
            track(connection, scope, deadline);
            try (PeerTransport.Connection selected = connection) {
                if (!bulkAllowed()) {
                    deferred = true;
                    queue.request(scope, requested);
                    return;
                }
                progress.phase = PeerSyncDiagnostics.Phase.NEGOTIATING;
                boolean continuation = session(active, progress).outgoingBulk(progress.observe(selected), current, deadline, lane);
                if (continuation) queue.request(scope, false); // Yield repeated pages to other requested peers.
                if (media) observations.mediaCompleted(hint, continuation);
                else observations.bulkCompleted(hint, continuation);
                queue.backoff.remove(scope);
                queue.failures.remove(scope);
                succeeded = true;
            } finally {
                bulkConnections.remove(connection);
                untrack(connection);
            }
        } catch (Exception unavailable) {
            try {
                requireActive(peer);
                if (unavailable instanceof EndpointDeferred) {
                    deferred = true;
                    queue.backoff.put(scope, TransferRetry.fixed(nextEndpointAttempt));
                } else {
                    logSessionFailure(media ? "outgoing-media" : "outgoing-bulk", unavailable);
                    int failures = queue.failures.merge(scope, 1, (old, one) -> Math.min(7, old + 1));
                    queue.backoff.put(scope, TransferRetry.failure(SystemClock.elapsedRealtime(), media, foreground, failures));
                    if (lane != RemoteSession.BulkLane.COMBINED && progress.phase == PeerSyncDiagnostics.Phase.NEGOTIATING)
                        requestPeerSync(peer, false); // Only a validated interactive hello may change lane support.
                }
                queue.request(scope, requested);
            } catch (RuntimeException revoked) { /* Retired queues have no transfer authority. */ }
        } finally {
            if (deferred) state.defer();
            else state.finish(succeeded);
        }
    }

    private void receiveBulk(PeerTransport active, PeerTransport.Connection connection, JSONObject hello, long deadline,
            RemoteSession.BulkLane lane) {
        if (!bulkAllowed() || endpoint != active) return;
        try {
            String generation = RemoteProtocol.identifier(hello.getString("generation"));
            String identity = RemoteProtocol.peerId(connection.authenticatedPeerIdentity());
            RemoteStore.Peer peer = store.authorityAccess(() -> store.peer(identity, generation));
            if (peer == null || peer.state != RemoteStore.State.ACTIVE || peer.localRole != RemoteProtocol.Role.SUB)
                throw new SecurityException("Inactive bulk relationship");
            String scope = key(peer);
            if (!bulkAdmissions.acquire(scope, lane)) return; // The initiator retries after its bounded deadline.
            boolean media = lane == RemoteSession.BulkLane.MEDIA;
            long revision = telemetryRevision.get();
            connections.put(connection, scope);
            bulkConnections.add(connection);
            PeerSyncDiagnostics.Scope observations = syncDiagnostics.observe(scope);
            PeerSyncDiagnostics.LaneState state = media ? observations.media : observations.bulk;
            PeerSyncDiagnostics.BulkHint hint = media ? observations.mediaHint() : observations.bulkHint();
            PeerSyncDiagnostics.Attempt progress = new PeerSyncDiagnostics.Attempt(PeerSyncDiagnostics.Phase.NEGOTIATING);
            state.active = progress;
            boolean succeeded = false;
            try (NetworkWake wake = hasConnectedService() ? new NetworkWake(context, deadline) : null) {
                boolean continuation = session(active, progress).incomingBulk(progress.observe(connection), peer, hello,
                        deadline, lane);
                if (media) observations.mediaCompleted(hint, continuation);
                else {
                    observations.bulkCompleted(hint, continuation);
                    if (!continuation) bulkCaughtUp.put(scope, new BulkCheckpoint(revision, SystemClock.elapsedRealtime()));
                }
                succeeded = true;
            } finally {
                state.finish(succeeded);
                bulkConnections.remove(connection);
                bulkAdmissions.release(scope, lane);
            }
        } catch (Exception unavailable) {
            logSessionFailure(lane == RemoteSession.BulkLane.MEDIA ? "incoming-media" : "incoming-bulk", unavailable);
        }
    }

    /** Returns only the current, uniquely paired Dom on the Sub's device. */
    public RemoteStore.Peer fullAccessSubPeer() {
        if (stopped || !DeviceRolePreferences.supportsSub(context)) return null;
        return store.authorityObservation(this::uniqueActiveSubPeer);
    }

    /** Run only under exact current relationship authority; no peer change can race the action. */
    private String withActiveDeviceAccessBlockPeer(String identity, String generation,
            java.util.function.Supplier<String> action) {
        try {
            return store.authorityAccess(() -> {
                if (stopped || !DeviceRolePreferences.supportsSub(context)) return "unavailable";
                RemoteStore.Peer selected = uniqueActiveSubPeer();
                return selected != null && identity.equals(selected.identity)
                        && generation.equals(selected.generation) ? action.get() : "unavailable";
            });
        } catch (RuntimeException unavailable) {
            return "unavailable";
        }
    }

    private RemoteStore.Peer uniqueActiveSubPeer() {
        RemoteStore.Peer found = null;
        for (RemoteStore.Peer peer : store.peers(false)) {
            if (peer.state != RemoteStore.State.ACTIVE || peer.localRole != RemoteProtocol.Role.SUB) continue;
            if (found != null) return null;
            found = peer;
        }
        return found;
    }

    public CompletableFuture<JSONObject> requestFullAccess(RemoteStore.Peer peer, String scope, JSONObject request) {
        if ("files".equals(scope) || "screen".equals(scope))
            return fullAccessRejected("Open a live view");
        return openFullAccess(peer, scope).thenApply(channel -> {
            try (FullAccessChannel selected = channel) { return selected.query(request); }
            catch (IOException unavailable) { throw new CompletionException(unavailable); }
        });
    }

    public CompletableFuture<FullAccessChannel> openFullAccess(RemoteStore.Peer peer, String scope) {
        if (peer == null || !FullAccessExchange.validScope(scope))
            return fullAccessRejected("Invalid Full Access view");
        long workspace = ControllerPinManager.domWorkspaceRevision();
        CompletableFuture<FullAccessChannel> result = new CompletableFuture<>();
        leases.incrementAndGet();
        AtomicBoolean handedOff = new AtomicBoolean();
        AtomicReference<PeerTransport.Connection> openingSocket = new AtomicReference<>();
        AdmittedTask<Void> task = new AdmittedTask<>(() -> {
            openFullAccess(peer, scope, workspace, result, handedOff, openingSocket);
            return null;
        }, () -> {
            if (!handedOff.get()) {
                leases.decrementAndGet();
                deferSuspendIfIdle();
            }
        });
        result.whenComplete((channel, failure) -> {
            if (!result.isCancelled()) return;
            task.cancel(true);
            PeerTransport.Connection pending = openingSocket.getAndSet(null);
            if (pending != null) close(pending);
        });
        try {
            fullAccessPool(scope, false).execute(task);
        } catch (RejectedExecutionException unavailable) {
            result.complete(FullAccessChannel.denied(scope, "busy"));
            task.cancel(false);
        }
        return result;
    }

    private static <T> CompletableFuture<T> fullAccessRejected(String message) {
        CompletableFuture<T> rejected = new CompletableFuture<>();
        rejected.completeExceptionally(new IllegalArgumentException(message));
        return rejected;
    }

    private void openFullAccess(RemoteStore.Peer peer, String scope, long workspace,
            CompletableFuture<FullAccessChannel> result, AtomicBoolean handedOff,
            AtomicReference<PeerTransport.Connection> openingSocket) {
        PeerTransport.Connection connection = null;
        FullAccessChannel channel = null;
        String phase = "authority";
        try {
            requireDomWorkspace();
            if (!currentFullAccessViewer(peer, workspace) || result.isCancelled()) throw new SecurityException();
            String supported = store.metadata(peer.identity, peer.generation, "full_access_version", "");
            if (!"1".equals(supported)) {
                result.complete(FullAccessChannel.denied(scope, "0".equals(supported) ? "update_required" : "unavailable"));
                return;
            }
            RemoteStore.Peer current = withActivePeer(peer, () -> store.peer(peer.identity, peer.generation));
            phase = "dial";
            connection = dialFullAccess(transport(), current.identity, current.route);
            openingSocket.set(connection);
            phase = "open";
            if (result.isCancelled() || !current.identity.equals(connection.authenticatedPeerIdentity())
                    || !currentFullAccessViewer(peer, workspace)) throw new SecurityException();
            connections.put(connection, key(peer));
            connection.setReadTimeoutMillis(8_000);
            RemoteProtocol.write(connection.output(), FullAccessChannel.frame(FullAccessChannel.OPEN)
                    .put("generation", peer.generation).put("scope", scope)
                    .put("screenRequestStates", "screen".equals(scope))
                    .put(com.subhub.app.fullaccess.FullAccessVideo.CAPABILITY, "screen".equals(scope)));
            JSONObject response = RemoteProtocol.read(connection.input());
            FullAccessChannel.require(response, FullAccessChannel.OPENED);
            String status = response.getString("status");
            if (!"ready".equals(status)) {
                result.complete(FullAccessChannel.denied(scope, "disabled".equals(status) || "busy".equals(status)
                        ? status : "unavailable"));
                return;
            }
            if (!currentFullAccessViewer(peer, workspace) || result.isCancelled()) throw new SecurityException();
            PeerTransport.Connection owned = connection;
            AtomicReference<FullAccessChannel> reference = new AtomicReference<>();
            channel = new FullAccessChannel(connection, scope, response, () -> currentFullAccessViewer(peer, workspace),
                    () -> {
                        FullAccessChannel released = reference.get();
                        if (released != null) fullAccessViews.remove(released);
                        untrack(owned);
                        leases.decrementAndGet();
                        deferSuspendIfIdle();
                    });
            reference.set(channel);
            handedOff.set(true);
            fullAccessViews.add(channel);
            if ("files".equals(scope)) channel.keepAlive(timer, fullAccessOutgoing);
            if (!result.complete(channel)) channel.close();
        } catch (Exception unavailable) {
            if (channel != null) channel.close();
            if (!result.isCancelled()) logSessionFailure("blackmail-" + scope + "-" + phase, unavailable);
            result.completeExceptionally(new IOException("Full Access unavailable"));
        } finally {
            if (connection != null) openingSocket.compareAndSet(connection, null);
            if (channel == null && connection != null) {
                untrack(connection);
                close(connection);
            }
        }
    }

    static PeerTransport.Connection dialFullAccess(PeerTransport transport, String identity, String route) throws IOException {
        return dialWithinDeadline(transport, identity, route, System.nanoTime() + TimeUnit.SECONDS.toNanos(8));
    }

    private static PeerTransport.Connection dialWithinDeadline(PeerTransport transport, String identity,
            String route, long deadline) throws IOException {
        long dialDeadline = Math.min(deadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(8));
        if (route.isEmpty()) return transport.connect(identity, "", remaining(dialDeadline));
        try {
            return transport.connect(identity, route, Math.min(3_000, remaining(dialDeadline)));
        } catch (IOException staleRoute) {
            if (Thread.currentThread().isInterrupted()) throw staleRoute;
            return transport.connect(identity, "", remaining(dialDeadline));
        }
    }

    private boolean currentFullAccessViewer(RemoteStore.Peer peer, long workspace) {
        if (stopped || peer.localRole != RemoteProtocol.Role.DOM || !appPresence.foreground()
                || workspace != ControllerPinManager.domWorkspaceRevision()
                || !ControllerPinManager.isDomWorkspaceUnlocked() || !DeviceRolePreferences.supportsDom(context))
            return false;
        try { requireActive(peer); return true; }
        catch (RuntimeException unavailable) { return false; }
    }

    /** Listener events only. Coalesce on a bounded worker and never create durable delivery records. */
    public void sendPairedNotificationSignal(long epoch, long postedAt, String title, String detail) {
        if (stopped || !notificationSignalBusy.compareAndSet(false, true)) return;
        long sourceVersion = notificationPreviewInbox.sourceVersion();
        leases.incrementAndGet();
        AdmittedTask<Void> signal = new AdmittedTask<>(() -> {
            forwardPairedNotificationSignal(epoch, postedAt, title, detail, sourceVersion);
            return null;
        }, () -> {
            notificationSignalBusy.set(false);
            leases.decrementAndGet();
            deferSuspendIfIdle();
        });
        try { notificationSignalOutgoing.execute(signal); }
        catch (RejectedExecutionException full) { signal.cancel(false); }
    }

    private boolean maySendPairedNotificationSignal(RemoteStore.Peer peer, long epoch, long postedAt) {
        String activeRecipient = FullAccessGrant.pairedDomKey(context);
        return !stopped && activeRecipient.equals(key(peer))
                && PairedNotificationSignal.fresh(FullAccessGrant.notificationSignalSince(
                        context, peer.identity, peer.generation, epoch), postedAt, System.currentTimeMillis());
    }

    private void forwardPairedNotificationSignal(long epoch, long postedAt, String title, String detail,
            long sourceVersion) {
        if (SystemClock.elapsedRealtime() < nextOutgoingNotificationSignal) return;
        try {
            RemoteStore.Peer peer = fullAccessSubPeer();
            if (peer == null || !maySendPairedNotificationSignal(peer, epoch, postedAt)) return;
            nextOutgoingNotificationSignal = SystemClock.elapsedRealtime() + 15_000;
            try (PeerTransport.Connection connection = dialFullAccess(transport(), peer.identity, peer.route)) {
                notificationSignalSockets.add(connection);
                try {
                    if (!peer.identity.equals(connection.authenticatedPeerIdentity())
                            || !maySendPairedNotificationSignal(peer, epoch, postedAt)) return;
                    connection.setReadTimeoutMillis(4_000);
                    RemoteProtocol.write(connection.output(), PairedNotificationSignal.frame(
                            PairedNotificationSignal.OFFER, peer.generation));
                    PairedNotificationSignal.require(RemoteProtocol.read(connection.input()),
                            PairedNotificationSignal.READY, peer.generation);
                    if (!maySendPairedNotificationSignal(peer, epoch, postedAt)) return;
                    var scope = new NotificationPreviewInbox.Scope(peer.identity, peer.generation);
                    var envelope = notificationPreviewInbox.seal(scope, epoch, postedAt, title, detail,
                            SystemClock.elapsedRealtime(), sourceVersion);
                    if (envelope != null) scheduleNotificationPreviewExpiry();
                    if (sourceVersion != notificationPreviewInbox.sourceVersion()
                            || !maySendPairedNotificationSignal(peer, epoch, postedAt)) return;
                    RemoteProtocol.write(connection.output(), PairedNotificationSignal.signal(peer.generation, envelope));
                    PairedNotificationSignal.require(RemoteProtocol.read(connection.input()),
                            PairedNotificationSignal.RECEIVED, peer.generation);
                } finally { notificationSignalSockets.remove(connection); }
            }
        } catch (Exception unavailable) {
            // Not delivered: do not retry an event, lower viewer gates, or save it for replay.
        }
    }

    private void receivePairedNotificationSignal(PeerTransport.Connection connection, JSONObject first) {
        if (!DeviceRolePreferences.supportsDom(context)
                || SystemClock.elapsedRealtime() < nextIncomingNotificationSignal) return;
        try {
            String generation = RemoteProtocol.identifier(first.getString("generation"));
            PairedNotificationSignal.require(first, PairedNotificationSignal.OFFER, generation);
            String identity = RemoteProtocol.peerId(connection.authenticatedPeerIdentity());
            RemoteStore.Peer peer = store.authorityObservation(() -> store.peer(identity, generation));
            if (peer == null || peer.state != RemoteStore.State.ACTIVE || peer.localRole != RemoteProtocol.Role.DOM) return;
            connection.setReadTimeoutMillis(4_000);
            RemoteProtocol.write(connection.output(), PairedNotificationSignal.frame(
                    PairedNotificationSignal.READY, generation));
            var envelope = PairedNotificationSignal.readSignal(RemoteProtocol.read(connection.input()), generation);
            if (stopped || !DeviceRolePreferences.supportsDom(context)) return;
            boolean admitted = withActivePeer(peer, () -> {
                if (!DeviceRolePreferences.supportsDom(context)) return false;
                if (envelope != null) {
                    notificationPreviewInbox.keep(new NotificationPreviewInbox.Scope(identity, generation),
                            envelope, SystemClock.elapsedRealtime());
                    scheduleNotificationPreviewExpiry();
                }
                RemoteUi.notificationSignalReceived(RemotePersonRepository.id(peer));
                try { PairedNotificationSignal.display(context, identity, generation); }
                catch (RuntimeException unavailable) { /* A permitted viewer may still refresh. */ }
                return true;
            });
            if (!admitted) return;
            nextIncomingNotificationSignal = SystemClock.elapsedRealtime() + 15_000;
            RemoteProtocol.write(connection.output(), PairedNotificationSignal.frame(
                    PairedNotificationSignal.RECEIVED, generation));
        } catch (Exception invalidOrRevoked) {
            // No source text, identifiers beyond the pair binding, or transport failure in logs.
        }
    }

    private void scheduleNotificationPreviewExpiry() {
        timer.schedule(() -> notificationPreviewInbox.prune(SystemClock.elapsedRealtime()),
                NotificationPreviewInbox.TTL_MS, TimeUnit.MILLISECONDS);
    }

    /** Do not start a transport or read local state from the Android listener disconnect callback. */
    public static void clearNotificationPreviewKeys() {
        RemoteFeature current = instance;
        if (current != null) current.revokeNotificationPreviewKeys();
    }

    private void revokeNotificationPreviewKeys() {
        notificationPreviewInbox.clearSource();
        try {
            timer.execute(() -> {
                for (PeerTransport.Connection connection : notificationSignalSockets) close(connection);
                for (FullAccessShare share : fullAccessShares.values())
                    if ("notifications".equals(share.scope)) share.close();
            });
        } catch (RejectedExecutionException stopped) { /* The owning shutdown closes transport. */ }
    }

    public void closeFullAccessShares() {
        for (FullAccessShare share : fullAccessShares.values()) share.close();
        revokeNotificationPreviewKeys();
    }

    private void retireFullAccessPairing(String identity, String generation) {
        com.subhub.app.fullaccess.LaunchBlocks.retirePair(identity, generation);
        PairedNotificationSignal.clear(context, identity, generation);
        notificationPreviewInbox.remove(new NotificationPreviewInbox.Scope(identity, generation));
        try {
            timer.execute(() -> {
                for (FullAccessShare share : fullAccessShares.values()) {
                    if (identity.equals(share.peer.identity) && generation.equals(share.peer.generation)) share.close();
                }
                FullAccessGrant.relationshipEnded(context, identity, generation);
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private boolean admitFullAccess(PeerTransport active, PeerTransport.Connection connection, JSONObject first) throws Exception {
        FullAccessChannel.require(first, FullAccessChannel.OPEN);
        String scope = FullAccessChannel.text(first, "scope");
        if (!FullAccessExchange.validScope(scope)) return false;
        String generation = RemoteProtocol.identifier(first.getString("generation"));
        String identity = RemoteProtocol.peerId(connection.authenticatedPeerIdentity());
        RemoteStore.Peer peer = store.authorityAccess(() -> store.peer(identity, generation));
        if (peer == null || peer.state != RemoteStore.State.ACTIVE || peer.localRole != RemoteProtocol.Role.SUB)
            return false;
        long epoch = FullAccessGrant.epoch(context, identity, generation);
        FullAccessShare share = new FullAccessShare(active, connection, peer, epoch, scope);
        fullAccessShares.put(connection, share);
        cancelConnectionDeadline(connection);
        connections.put(connection, key(peer));
        try {
            fullAccessPool(scope, true).execute(() -> {
                try {
                    if (epoch >= 0) {
                        ScheduledFuture<?> watch = timer.scheduleWithFixedDelay(() -> {
                            if (!share.current()) share.close();
                        }, 750, 750, TimeUnit.MILLISECONDS);
                        share.watchdog = watch;
                        if (share.closed.get()) watch.cancel(false);
                    }
                    FullAccessExchange.serve(context, connection, scope, share::current, appPresence::foreground,
                            first.optBoolean("screenRequestStates"),
                            Boolean.TRUE.equals(first.opt(com.subhub.app.fullaccess.FullAccessVideo.CAPABILITY)),
                            share::attach, "apps".equals(scope) ? (app, next) ->
                                    withActiveDeviceAccessBlockPeer(peer.identity, peer.generation,
                                            () -> com.subhub.app.fullaccess.LaunchBlocks.state(context, peer.identity,
                                                    peer.generation, epoch, app, next, () -> share.current()
                                                            && com.subhub.app.fullaccess.FullAccessDataSources.isScopeEnabled(context, "apps"))) : null, "notifications".equals(scope) ? previewKeys(share) : null);
                } catch (Exception unavailable) {
                    if (!share.closed.get() && !(unavailable instanceof java.io.EOFException))
                        logSessionFailure("blackmail-" + scope + "-read", unavailable);
                } finally {
                    share.close();
                    fullAccessShares.remove(connection, share);
                    untrack(connection);
                    leases.decrementAndGet();
                    deferSuspendIfIdle();
                }
            });
            return true;
        } catch (RejectedExecutionException unavailable) {
            fullAccessShares.remove(connection, share);
            return false;
        }
    }

    private FullAccessExchange.NotificationPreviewKeys previewKeys(FullAccessShare share) {
        RemoteStore.Peer peer = share.peer;
        var scope = new NotificationPreviewInbox.Scope(peer.identity, peer.generation);
        return new FullAccessExchange.NotificationPreviewKeys() {
            @Override public NotificationPreviewInbox.Released key(String event) {
                try {
                    return store.authorityAccess(() -> {
                        if (!current()) return null;
                        long since = FullAccessGrant.notificationSignalSince(
                                context, peer.identity, peer.generation, share.epoch);
                        return notificationPreviewInbox.key(scope, share.epoch, event, since,
                                SystemClock.elapsedRealtime());
                    });
                } catch (RuntimeException unavailable) { return null; }
            }

            @Override public boolean current() {
                return share.current() && RemoteFeature.key(peer).equals(FullAccessGrant.pairedDomKey(context))
                        && FullAccessGrant.notificationSignalSince(context, peer.identity, peer.generation, share.epoch) > 0;
            }
        };
    }

    public record PairedNotificationPreview(String id, String title, String detail, long expiresElapsed) {}

    /** Worker-only view path. Locked and background code cannot open previews. */
    public List<PairedNotificationPreview> readNotificationPreviews(PersonId target, FullAccessChannel channel) {
        if (target == null || channel == null || !channel.suppliesNotificationPreviewKeys()
                || !channel.isCurrent()) return List.of();
        String identity = channel.authenticatedIdentity();
        try {
            RemoteStore.Peer peer = store.authorityObservation(() -> {
                for (RemoteStore.Peer selected : store.peers(false)) {
                    if (selected.state == RemoteStore.State.ACTIVE && selected.localRole == RemoteProtocol.Role.DOM
                            && identity.equals(selected.identity) && target.equals(RemotePersonRepository.id(selected)))
                        return selected;
                }
                return null;
            });
            if (peer == null) return List.of();
            var scope = new NotificationPreviewInbox.Scope(identity, peer.generation);
            var pending = notificationPreviewInbox.pending(scope, SystemClock.elapsedRealtime());
            List<PairedNotificationPreview> opened = new ArrayList<>();
            for (int i = pending.size() - 1; i >= 0 && opened.size() < 4; i--) {
                var envelope = pending.get(i);
                if (!channel.isCurrent()) return List.of();
                byte[] key = channel.notificationPreviewKey(envelope.id());
                if (key == null) continue;
                try {
                    long deadline = notificationPreviewInbox.deadline(scope, envelope, SystemClock.elapsedRealtime());
                    if (!channel.isCurrent() || deadline <= 0) continue;
                    var preview = NotificationPreviewInbox.open(peer.generation, envelope, key);
                    if (channel.isCurrent() && deadline > SystemClock.elapsedRealtime())
                        opened.add(new PairedNotificationPreview(
                                preview.id(), preview.title(), preview.detail(), deadline));
                } finally { Arrays.fill(key, (byte) 0); }
            }
            return channel.isCurrent() ? List.copyOf(opened) : List.of();
        } catch (Exception unavailable) { return List.of(); }
    }

    private final class FullAccessShare {
        final PeerTransport active;
        final PeerTransport.Connection connection;
        final RemoteStore.Peer peer;
        final long epoch;
        final String scope;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicReference<AutoCloseable> source = new AtomicReference<>();
        volatile ScheduledFuture<?> watchdog;

        FullAccessShare(PeerTransport active, PeerTransport.Connection connection, RemoteStore.Peer peer, long epoch,
                String scope) {
            this.active = active;
            this.connection = connection;
            this.peer = peer;
            this.epoch = epoch;
            this.scope = scope;
        }

        boolean current() {
            if (closed.get() || stopped || endpoint != active || epoch < 0
                    || FullAccessGrant.epoch(context, peer.identity, peer.generation) != epoch) return false;
            try {
                requireActive(peer);
                AutoCloseable selected = source.get();
                return !closed.get() && (!(selected instanceof FullAccessFiles.Session)
                        || ((FullAccessFiles.Session) selected).isStorageGrantCurrent());
            } catch (RuntimeException unavailable) { return false; }
        }

        void attach(AutoCloseable selected) {
            source.set(selected);
            if (closed.get()) RemoteFeature.close(selected);
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            ScheduledFuture<?> watch = watchdog;
            if (watch != null) watch.cancel(false);
            RemoteFeature.close(connection);
            AutoCloseable selected = source.getAndSet(null);
            if (selected != null) RemoteFeature.close(selected);
        }
    }

    private void noteEndpointProgress(PeerTransport active) {
        synchronized (endpointLock) {
            if (endpoint != active) return;
            endpointFailures.set(0);
            nextEndpointAttempt = 0;
        }
    }

    private void deferEndpointAttempt(){
        int failures=endpointFailures.updateAndGet(previous->Math.min(6,previous+1));
        nextEndpointAttempt=SystemClock.elapsedRealtime()+Math.min(60_000,2_000L<<(failures-1));
    }
    private void incoming(PeerTransport active,PeerTransport.Connection connection,JSONObject first,long deadline) {
        String reservation=null;long attempt=attemptGeneration();boolean exchanged=false;
        RemoteProtocol.Role continuationRole=null;
        RemoteStore.Peer admitted = null;
        PeerSyncDiagnostics.Scope observations = null;
        try(PeerTransport.Connection selected=connection) {
            store.authorityAccess(()->null);
            String type=first.optString("type");
            if("pair_request".equals(type)||"pair_recover".equals(type)){
                if(!com.subhub.app.security.DeviceRolePreferences.supportsDom(context))throw new SecurityException("Dom capability unavailable");
                String generation=RemoteProtocol.identifier(first.getString("pair_request".equals(type)?"invite":"generation"));
                String identity=RemoteProtocol.peerId(selected.authenticatedPeerIdentity());
                String owner=pairingKey(generation,generation,true);PairingOperationLease lease=pairingLeases.get(owner);
                if(!foreground&&backgroundWindows.get()==0&&lease!=null&&!lease.isClosed())pairingConnections.put(selected,owner);
                connections.put(selected,identity+":"+generation);
                pairing(active).handle(selected,first,System.currentTimeMillis());synchronizeBackground();return;
            }
            String generation=RemoteProtocol.identifier(first.getString("generation"));RemoteStore.Peer peer=store.authorityAccess(()->store.peer(selected.authenticatedPeerIdentity(),generation));
            if(peer==null || !store.canExchange(peer))throw new SecurityException("Unknown peer");
            reservation=key(peer);
            // Capture the possible owner before checking busy so a late collision cannot mark a successor.
            OutboundHello outgoing=outboundHellos.get(reservation);
            if (!busy.add(reservation)) {
                reservation=null;
                Object route=first.opt("route");
                if (foreground && backgroundWindows.get()==0 && outgoing!=null && outgoing.endpoint==active && endpoint==active
                        && outgoing.role==peer.localRole && peer.state==RemoteStore.State.ACTIVE
                        && "hello".equals(first.opt("type")) && peer.generation.equals(first.opt("generation"))
                        && route instanceof String && ((String)route).length()<=4096)
                    outgoing.crossed();
                return;
            }
            admitted = peer;
            connections.put(selected,reservation);
            try(NetworkWake wake=hasConnectedService()?new NetworkWake(context,deadline):null){
                if("revoke".equals(type))session(active).receiveRevocation(selected,first,deadline);
                else {
                    PeerTransport.Connection observed = selected;
                    PeerSyncDiagnostics.Attempt progress = null;
                    if (peer.state == RemoteStore.State.ACTIVE) {
                        observations = syncDiagnostics.observe(reservation);
                        progress = new PeerSyncDiagnostics.Attempt(PeerSyncDiagnostics.Phase.NEGOTIATING);
                        observations.interactive.active = progress;
                        observed = progress.observe(selected);
                    }
                    if (session(active, progress).incoming(observed,first,deadline)) continuationRole=peer.localRole;
                    if (observations != null) observations.updateRequired = false;
                }
                store.putMetadata(peer.identity,peer.generation,"connection_error","");
                exchanged=peer.state==RemoteStore.State.ACTIVE && !"revoke".equals(type);
            }
        } catch (Exception unavailable) {
            logSessionFailure("incoming", unavailable);
            if (observations != null && unavailable instanceof RemoteSession.UpdateRequired) observations.updateRequired = true;
            if (unavailable instanceof RemoteSession.UpdateRequired && admitted != null)
                store.putMetadata(admitted.identity, admitted.generation, "connection_error",
                        context.getString(com.subhub.app.R.string.remote_sync_update_required));
        }
        finally{if (observations != null) observations.interactive.finish(exchanged);
            untrack(connection);if(reservation!=null){
                // Either side may continue a verified duplex exchange that left eligible work.
                if(exchanged)finishAttempt(reservation,attempt,true,false,admitted.localRole,continuationRole,null);
                busy.remove(reservation);
            }synchronizeBackground();scheduleConnectedSync(0);
            suspendIfIdle();}
    }
    private RemoteSessionControlCoordinator controlCoordinator(PeerTransport active) {
        if (Thread.holdsLock(store) || Thread.holdsLock(com.subhub.app.security.SubFeaturePolicy.LOCK)
                || Thread.holdsLock(com.subhub.app.appmode.RuntimeSessionIdentity.LOCK))
            throw new IllegalStateException("Resolve session identity outside authority locks");
        String identity = RemoteProtocol.peerId(active.localIdentity());
        synchronized (sessionControlLock) {
            if (sessionControlCoordinator == null || !sessionControlIdentity.equals(identity)) {
                sessionControlCoordinator = new RemoteSessionControlCoordinator(context, store, identity);
                sessionControlIdentity = identity;
            }
            return sessionControlCoordinator;
        }
    }
    private RemoteSession session(PeerTransport active) {
        return session(active, null);
    }

    private RemoteSession session(PeerTransport active, PeerSyncDiagnostics.Attempt progress) {
        return new RemoteSession(store,active,new RemoteSession.Hooks() {
            @Override public boolean splitLanes() { return true; }
            @Override public boolean separateMediaLane() { return true; }
            @Override public int syncBlocksVersion() { return 1; }
            @Override public void phase(PeerSyncDiagnostics.Phase phase) {
                if (progress != null) progress.phase = phase;
            }
            @Override public void bulkExpected(RemoteStore.Peer peer, boolean expected) {
                PeerSyncDiagnostics.Scope observations = syncDiagnostics.scope(key(peer));
                if (observations != null) observations.expectBulk(expected);
            }
            @Override public boolean bulkNeeded(RemoteStore.Peer peer) {
                return historyNeeded(peer) || mediaNeeded(peer);
            }
            @Override public boolean historyNeeded(RemoteStore.Peer peer) {
                String scope = key(peer);
                if (peer.localRole == RemoteProtocol.Role.DOM)
                    return historyQueue.requested.containsKey(scope);
                // The publishing Sub requests the initial and periodic history transfers.
                BulkCheckpoint caughtUp = bulkCaughtUp.get(scope);
                return caughtUp == null || caughtUp.revision() < telemetryRevision.get()
                        || SystemClock.elapsedRealtime() - caughtUp.elapsedAt() >= RemoteSyncCadence.BACKGROUND_IDLE_MILLIS;
            }
            @Override public boolean mediaNeeded(RemoteStore.Peer peer) {
                String scope = key(peer);
                if (peer.localRole == RemoteProtocol.Role.DOM)
                    return mediaQueue.requested.containsKey(scope) || appIcons.pendingDemand(peer);
                // Retry media whose journal/cursor was already durable before the last request was lost.
                PeerSyncDiagnostics.Scope observations = syncDiagnostics.scope(scope);
                long completed = observations == null ? 0 : observations.media.lastCompletedAt;
                return RemoteSession.separateMediaNegotiated(store, peer)
                        && System.currentTimeMillis() - completed >= RemoteSyncCadence.BACKGROUND_IDLE_MILLIS;
            }
            @Override public void requestBulk(RemoteStore.Peer peer) { RemoteFeature.this.requestBulk(peer); }
            @Override public void requestMedia(RemoteStore.Peer peer, boolean urgent) {
                RemoteFeature.this.requestMedia(peer, urgent);
            }
            @Override public void mediaExpected(RemoteStore.Peer peer, boolean expected) {
                PeerSyncDiagnostics.Scope observations = syncDiagnostics.scope(key(peer));
                if (observations != null) observations.expectMedia(expected);
            }
            @Override public void historyReceived(RemoteStore.Peer peer, RemoteProtocol.Stream stream) {
                if (peer.localRole == RemoteProtocol.Role.DOM && (stream == RemoteProtocol.Stream.APP_CATALOG
                        || stream == RemoteProtocol.Stream.APP_USAGE || stream == RemoteProtocol.Stream.EVENTS))
                    requestMedia(peer, false);
            }
            @Override public void contractAssetReady(RemoteStore.Peer peer) { changed(peer); }
            @Override public JSONObject presence(Boolean previousForeground, Boolean previousBackgroundSync) throws Exception {
                return appPresence.snapshot(previousForeground, previousBackgroundSync);
            }
            @Override public void presenceReceived(RemoteStore.Peer peer) { receivedPresence(peer); }
            @Override public int appIconsVersion() { return com.subhub.app.remote.icons.AppIconExchange.VERSION; }
            @Override public void appIcons(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline) throws Exception {
                exchangeBulkIcons(connection, peer, deadline);
            }
            @Override public boolean exchangeBulkIcons(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
                requireActive(peer);
                boolean progressed = appIcons.exchange(connection, peer, deadline);
                if (peer.localRole == RemoteProtocol.Role.DOM) {
                    withActivePeer(peer, () -> {
                        verifiedIconLanes.add(key(peer));
                        return null;
                    });
                }
                return progressed;
            }
            @Override public int sessionControlVersion() { return RemoteSessionRuntime.applicationEnabled() ? RemoteSessionCommands.VERSION : 0; }
            @Override public void sessionControl(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
                sessionControl(connection,peer,deadline,true);
            }
            @Override public void sessionControl(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline, boolean startsReady) throws Exception {
                requireActive(peer);
                if (!RemoteSessionRuntime.applicationEnabled()) throw new UnsupportedOperationException("Session control unavailable");
                RemoteSessionControlCoordinator coordinator = controlCoordinator(active);
                new RemoteSessionControlPeer(context, store, active.localIdentity(), coordinator::receiverState).exchange(connection, peer, deadline,startsReady);
            }
            @Override public int journalVersion() { return 1; }
            @Override public int journalTitlesVersion() { return 1; }
            @Override public void journalTitlesUpgraded(RemoteStore.Peer peer) throws Exception {
                com.subhub.app.journal.JournalRuntime runtime = com.subhub.app.journal.JournalRuntime.get(context);
                synchronized (store) {
                    runtime.requireActive(peer);
                    runtime.entries.republishTitles(peer.localRole == RemoteProtocol.Role.DOM,
                            com.subhub.app.journal.JournalRuntime.scope(peer));
                }
            }
            @Override public boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
                requireActive(peer);
                return com.subhub.app.journal.JournalPeer.exchange(com.subhub.app.journal.JournalRuntime.get(context), connection, peer, deadline);
            }
            @Override public boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                    PeerSyncLane lane, Runnable mediaPending) throws Exception {
                return journal(connection, peer, deadline, lane, mediaPending, false);
            }
            @Override public boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                    PeerSyncLane lane, Runnable mediaPending, boolean syncBlocks) throws Exception {
                requireActive(peer);
                return com.subhub.app.journal.JournalPeer.exchange(
                        com.subhub.app.journal.JournalRuntime.get(context), connection, peer, deadline, lane, mediaPending,
                        syncBlocks);
            }
            @Override public int profileVersion() { return 1; }
            @Override public int profileDetailsVersion() { return 1; }
            @Override public int profileRoleVersion() { return 1; }
            @Override public JSONObject profile(RemoteStore.Peer peer) throws Exception {
                return withActivePeer(peer,()->RemoteProfiles.encode(com.subhub.app.people.ProfileStore.load(context,
                        peer.localRole == RemoteProtocol.Role.DOM), peer.localRole));
            }
            @Override public JSONObject profile(RemoteStore.Peer peer, boolean details) throws Exception {
                return withActivePeer(peer,()->RemoteProfiles.encode(com.subhub.app.people.ProfileStore.load(context,
                        peer.localRole == RemoteProtocol.Role.DOM), peer.localRole, details));
            }
            @Override public JSONObject profile(RemoteStore.Peer peer, boolean details, boolean roleIdentity) throws Exception {
                return withActivePeer(peer,()->RemoteProfiles.encode(com.subhub.app.people.ProfileStore.load(context,
                        peer.localRole == RemoteProtocol.Role.DOM), peer.localRole, details, roleIdentity));
            }
            @Override public int tasksVersion() { return 1; }
            @Override public int extraTimeVersion() { return ExtraTimePeer.VERSION; }
            @Override public int extraTimePriorityVersion() { return 1; }
            @Override public int extraTimeStateReferenceVersion() { return ExtraTimePeer.STATE_REFERENCE_VERSION; }
            @Override public boolean appScopesSupported() { return true; }
            @Override public boolean gagRulesSupported() { return true; }
            @Override public boolean gagPairsSupported() { return true; }
            @Override public boolean gagPairOptionsSupported() { return true; }
            @Override public void gagCapabilityChanged(RemoteStore.Peer peer) {
                if (peer.localRole == RemoteProtocol.Role.SUB) invalidateGag();
            }
            @Override public void extraTime(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
                extraTime(connection, peer, deadline, false);
            }
            @Override public void extraTime(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                    boolean stateReferences) throws Exception {
                requireActive(peer);
                ExtraTimePeer.exchange(context, store, active.localIdentity(), connection, peer, deadline, stateReferences);
            }
            @Override public int taskCancelVersion() { return 1; }
            @Override public int taskEditVersion() { return com.subhub.app.tasks.TaskPeer.EDIT_VERSION; }
            @Override public void taskEditCapabilityChanged() { com.subhub.app.tasks.TaskRuntime.get(context).authoringCapabilityChanged(); }
            @Override public int taskRevisionVersion() { return com.subhub.app.tasks.TaskPeer.REVISION_VERSION; }
            @Override public void taskRevisionCapabilityChanged() { com.subhub.app.tasks.TaskRuntime.get(context).authoringCapabilityChanged(); }
            @Override public int taskRefusalCostVersion() { return com.subhub.app.tasks.TaskPeer.REFUSAL_COST_VERSION; }
            @Override public void taskRefusalCostCapabilityChanged() { com.subhub.app.tasks.TaskRuntime.get(context).authoringCapabilityChanged(); }
            @Override public int taskNoDeadlineVersion() { return com.subhub.app.tasks.TaskPeer.NO_DEADLINE_VERSION; }
            @Override public void taskNoDeadlineCapabilityChanged() { com.subhub.app.tasks.TaskRuntime.get(context).authoringCapabilityChanged(); }
            @Override public int taskLateSubmissionVersion() { return com.subhub.app.tasks.TaskPeer.LATE_SUBMISSION_VERSION; }
            @Override public void taskLateSubmissionCapabilityChanged() { com.subhub.app.tasks.TaskRuntime.get(context).authoringCapabilityChanged(); }
            @Override public boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
                requireActive(peer);
                return com.subhub.app.tasks.TaskPeer.exchange(context, connection, peer, deadline);
            }
            @Override public boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                    PeerSyncLane lane, Runnable mediaPending) throws Exception {
                return tasks(connection, peer, deadline, lane, mediaPending, false, false);
            }
            @Override public boolean taskMediaBurstSupported() { return true; }
            @Override public boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                    PeerSyncLane lane, Runnable mediaPending, boolean extendedMediaBurst) throws Exception {
                return tasks(connection, peer, deadline, lane, mediaPending, extendedMediaBurst, false);
            }
            @Override public boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                    PeerSyncLane lane, Runnable mediaPending, boolean extendedMediaBurst, boolean syncBlocks) throws Exception {
                requireActive(peer);
                return com.subhub.app.tasks.TaskPeer.exchange(context, connection, peer, deadline, lane, mediaPending,
                        extendedMediaBurst, syncBlocks);
            }
            @Override public int pointsVersion() { return com.subhub.app.points.PointsPeer.VERSION; }
            @Override public int pointsPriorityVersion() { return 1; }
            @Override public int pointsCancelVersion() { return 1; }
            @Override public int pointsProjectionDeltaVersion() { return com.subhub.app.points.PointsPeer.PROJECTION_DELTA_VERSION; }
            @Override public boolean pointsTimedEffectsSupported() { return true; }
            @Override public boolean pointsShopIconsSupported() { return true; }
            @Override public boolean pointsShopIconsFirstSupported() { return true; }
            @Override public boolean pointsShopIconCheckpointsSupported() { return true; }
            @Override public String pointsShopIconsHead(RemoteStore.Peer peer) {
                return PointsShopIconPeer.head(context, store, peer);
            }
            @Override public void clearLegacyPointsShopIcons(RemoteStore.Peer peer) {
                PointsShopIconPeer.clearLegacyPreview(context, store, peer);
            }
            @Override public boolean pointsShopIcons(PeerTransport.Connection connection, RemoteStore.Peer peer,
                    long deadline) throws Exception {
                return pointsShopIcons(connection, peer, deadline, false);
            }
            @Override public boolean pointsShopIcons(PeerTransport.Connection connection, RemoteStore.Peer peer,
                    long deadline, boolean checkpointImages) throws Exception {
                return PointsShopIconPeer.exchange(context, store, connection, peer, deadline, () -> requireActive(peer),
                        checkpointImages);
            }
            @Override public boolean points(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
                return points(connection, peer, deadline, false);
            }
            @Override public boolean points(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                    boolean projectionDelta) throws Exception {
                return points(connection, peer, deadline, projectionDelta, false);
            }
            @Override public boolean points(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                    boolean projectionDelta, boolean syncBlocks) throws Exception {
                return com.subhub.app.points.PointsPeer.exchange(context, store, connection, peer, deadline,
                        () -> requireActive(peer), projectionDelta, syncBlocks);
            }
            @Override public boolean unpublishedActivity(RemoteStore.Peer peer) { return activity.hasPendingPublication(peer); }
            @Override public String displayName(RemoteStore.Peer peer) {
                return withActivePeer(peer,()->com.subhub.app.people.ProfileNames.get(context,peer.localRole==RemoteProtocol.Role.DOM));
            }
            @Override public void authenticate(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline)throws Exception {
                connection.setReadTimeoutMillis(Math.min(10_000,remaining(deadline)));
                if(peer.localRole==RemoteProtocol.Role.SUB) {
                    String secret=withActivePeer(peer,()->keyholder.provisionSub(peer,active.localIdentity()));
                    JSONObject credential=new JSONObject().put("version",1).put("type","keyholder_credential")
                            .put("generation",peer.generation).put("authVersion",1).put("authSecret",secret);
                    requireActive(peer);
                    RemoteProtocol.write(connection.output(),credential);
                    JSONObject receipt=RemoteProtocol.read(connection.input());requireKeyholderFrame(receipt,"keyholder_receipt",peer);requireActive(peer);
                } else {
                    JSONObject credential=RemoteProtocol.read(connection.input());requireKeyholderFrame(credential,"keyholder_credential",peer);
                    withActivePeer(peer,()->{
                        keyholder.receiveDom(peer,active.localIdentity(),credential.getString("authSecret"));
                        return null;
                    });
                    requireActive(peer);
                    RemoteProtocol.write(connection.output(),new JSONObject().put("version",1).put("type","keyholder_receipt")
                            .put("generation",peer.generation).put("authVersion",1));
                }
            }
            @Override public void prepare(RemoteStore.Peer peer) throws Exception {
                prepareInteractive(peer);
                prepareBulk(peer);
            }
            @Override public void prepareInteractive(RemoteStore.Peer peer) throws Exception {
                withActivePeer(peer,()->{
                endCommands.process(peer,System.currentTimeMillis());
                pauseCommands.process(peer);
                if(peer.localRole==RemoteProtocol.Role.SUB) {
                    boolean available = true;
                    try { telemetry.prepareRuntime(peer); }
                    catch (Exception unavailable) { available = false; }
                    store.putMetadata(peer.identity,peer.generation,"unavailable_RUNTIME",Boolean.toString(!available));
                }
                try {
                    boolean available = contracts.prepare(peer);
                    store.putMetadata(peer.identity, peer.generation, "unavailable_BASELINE", Boolean.toString(!available));
                }
                catch(Exception unavailable){store.putMetadata(peer.identity,peer.generation,"unavailable_BASELINE","true");store.putMetadata(peer.identity,peer.generation,"contract_error","Contract data could not be refreshed");}
                return null;});
            }
            @Override public void prepareBulk(RemoteStore.Peer peer) throws Exception {
                requireActive(peer);
                activity.prepare(peer);
                if (peer.localRole != RemoteProtocol.Role.SUB) return;
                boolean available = true;
                try { telemetry.prepareHistory(peer); }
                catch (Exception unavailable) { available = false; }
                requireActive(peer);
                store.putMetadata(peer.identity, peer.generation, "stats_error", available ? "" : "Statistics could not be refreshed");
                for (RemoteProtocol.Stream stream : new RemoteProtocol.Stream[]{RemoteProtocol.Stream.STATS,
                        RemoteProtocol.Stream.DAILY, RemoteProtocol.Stream.APP_USAGE, RemoteProtocol.Stream.APP_CATALOG})
                    store.putMetadata(peer.identity, peer.generation, "unavailable_" + stream.name(), Boolean.toString(!available));
            }
            @Override public void received(RemoteStore.Peer peer,RemoteProtocol.Stream stream) throws Exception {
                withActivePeer(peer, () -> {
                    long now = System.currentTimeMillis();
                    endCommands.process(peer, now);
                    if (stream == RemoteProtocol.Stream.CONFIGURATION) pauseCommands.process(peer);
                    contracts.process(peer);
                    return null;
                });
                if(stream==RemoteProtocol.Stream.APP_CATALOG||stream==RemoteProtocol.Stream.APP_USAGE||stream==RemoteProtocol.Stream.EVENTS)appIcons.refresh();
            }
            @Override public void runtimeConfirmed(RemoteStore.Peer peer) {
                RemoteUi.runtimeConfirmed(RemotePersonRepository.id(peer));
            }
            @Override public List<RemoteSession.AssetNeed> missingAssets(RemoteStore.Peer peer) throws Exception{return withActivePeer(peer,()->contracts.missing(peer));}
            @Override public RemoteAssets assets(RemoteStore.Peer peer) throws Exception{return withActivePeer(peer,()->contracts.assets(peer));}
            @Override public void complete(RemoteStore.Peer peer) throws Exception{withActivePeer(peer,()->{contracts.process(peer);return null;});}
        });
    }
    private <T>T withActivePeer(RemoteStore.Peer peer,LinkingWitness.CheckedWork<T> work){
        return store.authorityAccess(()->{
            RemoteStore.Peer current=store.peer(peer.identity,peer.generation);
            if(current==null||current.state!=RemoteStore.State.ACTIVE||current.localRole!=peer.localRole||!store.canExchange(current))throw new SecurityException("Pairing is not active");return work.run();
        });
    }
    private void requireActive(RemoteStore.Peer peer){withActivePeer(peer,()->null);}
    private static void requireKeyholderFrame(JSONObject frame,String type,RemoteStore.Peer peer)throws Exception {
        RemoteProtocol.requireVersion(frame);if(!type.equals(frame.getString("type"))||!peer.generation.equals(frame.getString("generation"))||RemoteProtocol.integer(frame,"authVersion")!=1)throw new SecurityException("Keyholder identity mismatch");
    }
    public boolean backgroundWindow() throws Exception {return backgroundWindow(55_000,()->false);}
    boolean backgroundWindow(long durationMillis) throws Exception {return backgroundWindow(durationMillis,()->false);}
    boolean backgroundWindow(long durationMillis,java.util.function.BooleanSupplier cancelled) throws Exception {
        if(stopped||!BackgroundSyncPreferences.enabled(context)||cancelled.getAsBoolean()||!needsBackground())return true;
        if(durationMillis<=0||durationMillis>55_000)throw new IllegalArgumentException("Invalid sync window");
        leases.incrementAndGet();backgroundWindows.incrementAndGet();
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(durationMillis);
        Map<Future<Boolean>,String> attempts=new LinkedHashMap<>();
        Map<String,Boolean> results=new HashMap<>();
        Map<String,Long> completedGeneration=new HashMap<>();
        Map<String,long[]> observedSync=new HashMap<>();
        try {
            if(!BackgroundSyncPreferences.enabled(context)||cancelled.getAsBoolean())return true;
            transport();
            // Retain the listener for the whole bounded window: another phone may wake after our outgoing IO ends.
            long nextRefresh=0,observedGeneration=-1;
            while(!stopped&&BackgroundSyncPreferences.enabled(context)&&!cancelled.getAsBoolean()&&System.nanoTime()<deadline) {
                for(Iterator<Map.Entry<Future<Boolean>,String>> iterator=attempts.entrySet().iterator();iterator.hasNext();) {
                    Map.Entry<Future<Boolean>,String> entry=iterator.next();
                    if(!entry.getKey().isDone())continue;
                    boolean complete=false;
                    try{complete=entry.getKey().get();}catch(ExecutionException|CancellationException unavailable){/* Bounded retry below. */}
                    results.put(entry.getValue(),complete);iterator.remove();
                }
                long now=SystemClock.elapsedRealtime(),generation=attemptGeneration();
                // Poll cancellation cheaply; only refresh SQLite once per second or after a local mutation.
                if(now>=nextRefresh||generation!=observedGeneration){
                    if(!needsBackground())break;
                    nextRefresh=now+1000;observedGeneration=generation;
                    for(RemoteStore.Peer peer:outgoingPeers()) {
                        if(!store.canExchange(peer)||peer.state==RemoteStore.State.PENDING&&peer.localRole==RemoteProtocol.Role.DOM)continue;
                        if (peer.state == RemoteStore.State.ACTIVE) scheduleTransfers(peer);
                        if(peer.state==RemoteStore.State.REVOKED&&"true".equals(store.metadata(peer.identity,peer.generation,"revocation_delivered","")))continue;
                        String key=key(peer);
                        long[] observed=observedSync.get(key);
                        if(observed==null){observed=new long[]{peer.lastSyncedAt,generation};observedSync.put(key,observed);}
                        // An already-running foreground/inbound owner can satisfy this window. A completed
                        // receipt must advance this exact peer/generation, with no intervening local mutation.
                        if (!busy.contains(key)) {
                            if (peer.lastSyncedAt>observed[0] && observed[1]==generation) {
                                results.put(key,true);completedGeneration.put(key,generation);
                            }
                            observed[0]=peer.lastSyncedAt;observed[1]=generation;
                        }
                        // A successful snapshot can still leave a proven continuation in this window.
                        if(Boolean.TRUE.equals(results.get(key))&&Objects.equals(completedGeneration.get(key),generation)
                                &&!catchUpTurns.containsKey(key))continue;
                        if (endpoint == null && now < nextEndpointAttempt) {
                            results.putIfAbsent(key, false);
                            continue;
                        }
                        if(now<nextAttempt.getOrDefault(key,0L))continue;
                        if(!busy.add(key)){results.putIfAbsent(key,false);continue;}
                        Future<Boolean> attempt=schedulePeer(peer,deadline);
                        if(attempt!=null){attempts.put(attempt,key);completedGeneration.put(key,generation);}else results.put(key,false);
                    }
                }
                Thread.sleep(Math.min(100,Math.max(1,TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime()))));
            }
            if(!BackgroundSyncPreferences.enabled(context))return true;
            if(stopped||cancelled.getAsBoolean())throw new InterruptedException("Sync work stopped");
            for(Map.Entry<Future<Boolean>,String> entry:attempts.entrySet()) {
                if(!entry.getKey().isDone())return false;
                try{results.put(entry.getValue(),entry.getKey().get());}
                catch(ExecutionException|CancellationException unavailable){results.put(entry.getValue(),false);}
            }
            long finalGeneration=attemptGeneration();
            // Reconcile an external owner that completed after the last periodic inventory refresh.
            for(RemoteStore.Peer peer:store.peers(true)){
                String key=key(peer);long[] observed=observedSync.get(key);
                if(peer.state==RemoteStore.State.ACTIVE&&catchUpTurns.containsKey(key))return false;
                if(observed!=null&&!busy.contains(key)&&peer.lastSyncedAt>observed[0]&&observed[1]==finalGeneration){
                    results.put(key,true);completedGeneration.put(key,finalGeneration);
                }
            }
            return !results.containsValue(false)&&results.keySet().stream().allMatch(key->Objects.equals(completedGeneration.get(key),finalGeneration))&&!liveInvitation()
                    &&store.peers(false).stream().noneMatch(peer->peer.state==RemoteStore.State.PENDING);
        } finally {
            Set<String> cancelledKeys=new HashSet<>();
            for(Map.Entry<Future<Boolean>,String> entry:attempts.entrySet())if(!entry.getKey().isDone())cancelledKeys.add(entry.getValue());
            // Capture exact handles before cancellation releases admission; never close a successor's connection.
            List<PeerTransport.Connection> cancelledConnections=new ArrayList<>();
            for(Map.Entry<PeerTransport.Connection,String> entry:connections.entrySet())
                if(cancelledKeys.contains(entry.getValue())&&!pairingConnections.containsKey(entry.getKey()))cancelledConnections.add(entry.getKey());
            for(Future<Boolean> attempt:attempts.keySet())if(!attempt.isDone())attempt.cancel(true);
            for(PeerTransport.Connection connection:cancelledConnections)close(connection);
            if(!foreground && !hasConnectedService() && leases.get()==1 && !hasPairingLease())for(PeerTransport.Connection connection:connections.keySet())if(!pairingConnections.containsKey(connection))close(connection);
            backgroundWindows.decrementAndGet();leases.decrementAndGet();suspendIfIdle();
        }
    }
    /** An active-pair connection owner; this never grants invitation or approval lifetime. */
    final class ConnectedServiceLease implements AutoCloseable {
        private final Runnable noPeers;
        private final String admission;
        private final java.util.concurrent.atomic.AtomicBoolean closed=new java.util.concurrent.atomic.AtomicBoolean();
        private ConnectedServiceLease(Runnable noPeers,String admission){this.noPeers=noPeers;this.admission=admission;}
        boolean isClosed(){return closed.get();}
        @Override public void close(){
            if(!closed.compareAndSet(false,true))return;
            synchronized(connectedServiceLock){
                if(connectedServiceLease==this){connectedServiceLease=null;if(connectedServiceWake!=null)connectedServiceWake.cancel(false);connectedServiceWake=null;}
            }
            // Bound in-flight data exchanges retain their existing owner/deadline. No pairing lease is changed.
            deferSuspendIfIdle();
        }
        void noPeers(){
            close();
            // Retained revocations keep their bounded WorkManager delivery after the last active pair leaves.
            boolean needed=needsBackground();synchronizeBackground();
            if(needed)kickBackground();
            noPeers.run();
        }
    }
    CompletableFuture<ConnectedServiceLease> acquireConnectedService(Runnable noPeers){
        String admission=BackgroundSyncPreferences.admission(context);
        if(admission==null)return CompletableFuture.completedFuture(null);
        return submit(()->{
            if(stopped||!hasActivePeers())return null;
            ConnectedServiceLease selected;
            synchronized(connectedServiceLock){
                if(!BackgroundSyncPreferences.admits(context,admission))return null;
                // Each request owns its exact handle. A retired Service's late callback cannot close its successor.
                ConnectedServiceLease previous=connectedServiceLease;
                selected=new ConnectedServiceLease(Objects.requireNonNull(noPeers),admission);
                connectedServiceLease=selected;
                if(previous!=null)previous.close();
            }
            scheduleConnectedSync(0);return selected;
        });
    }
    boolean hasConnectedService(){ConnectedServiceLease selected=connectedServiceLease;return selected!=null&&!selected.isClosed()&&BackgroundSyncPreferences.admits(context,selected.admission);}
    private boolean hasActivePeers(){
        if(!recoveryReady())return false;
        for(RemoteStore.Peer peer:store.peers(false))if(peer.state==RemoteStore.State.ACTIVE)return true;
        return false;
    }
    private void requestConnectedServiceStart(){
        if(!installed||stopped||!BackgroundSyncPreferences.enabled(context)||!foreground&&!hasPairingLease())return;
        try{timer.execute(()->{
            if(stopped||!BackgroundSyncPreferences.enabled(context)||!hasActivePeers())return;
            serviceMain.post(()->{if(!stopped&&BackgroundSyncPreferences.enabled(context)&&(foreground||hasPairingLease()))PeerSyncForegroundService.requestStart(context);});
        });}catch(RejectedExecutionException closed){/* A retired runtime cannot restart service ownership. */}
    }
    /** One scheduled due wake, coalesced with mutations and completions, rather than a background polling loop. */
    private void scheduleConnectedSync(long delayMillis){
        if(stopped||!hasConnectedService())return;
        long due=SystemClock.elapsedRealtime()+Math.max(0,delayMillis);
        synchronized(connectedServiceLock){
            if(stopped||!hasConnectedService())return;
            if(connectedServiceWake!=null&&!connectedServiceWake.isDone()&&connectedServiceWakeAt<=due)return;
            if(connectedServiceWake!=null)connectedServiceWake.cancel(false);
            connectedServiceWakeAt=due;
            try{connectedServiceWake=timer.schedule(()->{
                synchronized(connectedServiceLock){connectedServiceWake=null;}
                connectedSync();
            },Math.max(0,delayMillis),TimeUnit.MILLISECONDS);}
            catch(RejectedExecutionException closed){connectedServiceWake=null;}
        }
    }
    private void connectedSync(){
        ConnectedServiceLease owner=connectedServiceLease;if(owner==null||owner.isClosed()||stopped||!BackgroundSyncPreferences.enabled(context))return;
        try{
            if(!hasActivePeers()){owner.noPeers();return;}
            android.net.ConnectivityManager network=(android.net.ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if(network==null||network.getActiveNetwork()==null){scheduleConnectedSync(backgroundConnection()?RemoteSyncCadence.BACKGROUND_RETRY_MAX_MILLIS:60_000);return;}
            long endpointDelay=nextEndpointAttempt-SystemClock.elapsedRealtime();
            if(endpoint==null&&endpointDelay>0){scheduleConnectedSync(endpointDelay);return;}
            tick();
            long now=SystemClock.elapsedRealtime(),next=now+RemoteSyncCadence.BACKGROUND_RETRY_MAX_MILLIS;
            for(RemoteStore.Peer peer:outgoingPeers()){
                if(peer.state==RemoteStore.State.PENDING&&peer.localRole==RemoteProtocol.Role.DOM)continue;
                if(peer.state==RemoteStore.State.REVOKED&&"true".equals(store.metadata(peer.identity,peer.generation,"revocation_delivered","")))continue;
                if(!busy.contains(key(peer)))next=Math.min(next,nextAttempt.getOrDefault(key(peer),now+1000));
            }
            scheduleConnectedSync(Math.max(250,next-now));
        }catch(RuntimeException unavailable){android.util.Log.w("PeerSync","Connected sync deferred");scheduleConnectedSync(5_000);}
    }
    private void warmTransport(){
        leases.incrementAndGet();
        AdmittedTask<Void> task=new AdmittedTask<>(()->{
            try(NetworkWake wake=hasConnectedService()?new NetworkWake(context,System.nanoTime()+TimeUnit.SECONDS.toNanos(15)):null){transport();}
            return null;
        },()->{leases.decrementAndGet();warming.set(false);scheduleConnectedSync(endpoint==null?5_000:0);deferSuspendIfIdle();});
        try{operations.execute(task);}catch(RejectedExecutionException full){task.cancel(false);}
    }
    /** Holds CPU only for the existing bounded network operation, never for the idle listener. */
    private static final class NetworkWake implements AutoCloseable{
        private final android.os.PowerManager.WakeLock lock;
        NetworkWake(Context context,long deadline){
            android.os.PowerManager power=(android.os.PowerManager)context.getSystemService(Context.POWER_SERVICE);
            if(power==null)throw new IllegalStateException("Power service unavailable");
            lock=power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,"com.subhub.app:peer_exchange");lock.setReferenceCounted(false);
            long remaining=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());lock.acquire(Math.max(1,Math.min(60_000,remaining+1000)));
        }
        @Override public void close(){try{if(lock.isHeld())lock.release();}catch(RuntimeException expired){/* Timeout and completion may race. */}}
    }
    private void deferSuspendIfIdle() {
        if(foreground||hasConnectedService()||hasPairingLease()||leases.get()>0||!busy.isEmpty()||!idleCheckPending.compareAndSet(false,true))return;
        try{timer.execute(()->{idleCheckPending.set(false);suspendIfIdle();});}
        catch(RejectedExecutionException stopped){idleCheckPending.set(false);}
    }
    private void suspendIfIdle() {
        if(foreground || hasConnectedService() || hasPairingLease() || leases.get()>0 || !busy.isEmpty())return;
        synchronized(endpointLock){if(foreground || hasConnectedService() || hasPairingLease() || leases.get()>0 || !busy.isEmpty())return;PeerTransport previous=endpoint;endpoint=null;if(previous!=null)close(previous);}
    }
    synchronized void shutdownForTest() throws Exception {
        stopped=true;
        invalidateGag();
        deviceDataWake.close();
        if(deviceDataObserver!=null){deviceDataObserver.close();deviceDataObserver=null;}
        appPresence.close();
        synchronized(presenceWakes){for(PresenceWake wake:presenceWakes.values())if(wake.task!=null)wake.task.cancel(false);presenceWakes.clear();}
        ConnectedServiceLease connected=connectedServiceLease;if(connected!=null)connected.close();
        if(connectivityWake!=null){connectivityWake.close();connectivityWake=null;}
        if(lifecycleApplication!=null&&lifecycleCallbacks!=null)lifecycleApplication.unregisterActivityLifecycleCallbacks(lifecycleCallbacks);
        lifecycleApplication=null;lifecycleCallbacks=null;
        pairingDeadlineTimer.shutdownNow();
        appIcons.close();
        closeFullAccessShares();
        for (FullAccessChannel view : fullAccessViews) view.close();
        for(PairingOperationLease lease:pairingLeases.values())lease.close();
        foreground=false;timer.shutdownNow();synchronized(endpointLock){PeerTransport previous=endpoint;endpoint=null;if(previous!=null)close(previous);}
        acceptor.shutdownNow();
        for(ThreadPoolExecutor pool:new ThreadPoolExecutor[]{operations,incomingOpeners,incomingSessions,sessions,bulkIncoming,bulkOutgoing,mediaIncoming,mediaOutgoing,fullAccessIncoming,fullAccessOutgoing,screenShareIncoming,screenShareOutgoing,notificationSignalIncoming,notificationSignalOutgoing}) {
            for(Runnable queued:pool.shutdownNow())if(queued instanceof Future<?>)((Future<?>)queued).cancel(false);
        }
        for(ThreadPoolExecutor pool:new ThreadPoolExecutor[]{operations,incomingOpeners,incomingSessions,sessions,bulkIncoming,bulkOutgoing,mediaIncoming,mediaOutgoing,fullAccessIncoming,fullAccessOutgoing,screenShareIncoming,screenShareOutgoing,notificationSignalIncoming,notificationSignalOutgoing})
            if(!pool.awaitTermination(10,TimeUnit.SECONDS))throw new IllegalStateException("Peer work did not stop");
        acceptor.awaitTermination(10,TimeUnit.SECONDS);
        if(!pairingDeadlineTimer.awaitTermination(10,TimeUnit.SECONDS))throw new IllegalStateException("Pairing deadlines did not stop");
        activity.close();
        com.subhub.app.security.SubFeaturePolicy.unregisterHardcoreAuthority(context, store);store.close();
    }
    private static long remaining(long deadline) throws SocketTimeoutException {long millis=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());if(millis<=0)throw new SocketTimeoutException("Sync window expired");return millis;}
    private static void close(AutoCloseable value){try{value.close();}catch(Exception ignored){}}
}
