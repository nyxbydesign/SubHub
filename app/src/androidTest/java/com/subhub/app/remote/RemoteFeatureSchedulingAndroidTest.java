package com.subhub.app.remote;

import static org.junit.Assert.*;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.SystemClock;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.JSONObject;
import org.junit.*;

/** Actual isolated Feature executors and SQLite; no global Feature/provider, native runtime or OS grants. */
public final class RemoteFeatureSchedulingAndroidTest {
    private Context target, context;
    private File directory;
    private String prefix;
    private RemoteStore store;
    private RemoteFeature feature;
    private final CountDownLatch release=new CountDownLatch(1);
    private BlockingTransport transport;
    private AtomicInteger leases;
    private final Set<String> preferenceNames=new HashSet<>();
    private String wrappingAlias;
    private final AtomicInteger serviceStarts=new AtomicInteger();
    private final AtomicInteger serviceStops=new AtomicInteger(),backgroundKicks=new AtomicInteger();
    private final AtomicBoolean failNextChoiceCommit=new AtomicBoolean();
    private volatile boolean backgroundNeeded;
    @Before public void setup() throws Exception {
        target=InstrumentationRegistry.getInstrumentation().getTargetContext();
        prefix="scheduling-"+UUID.randomUUID()+"-";directory=new File(target.getCacheDir(),prefix+"owned");
        context=new ContextWrapper(target) {
            @Override public Context getApplicationContext(){return this;}
            @Override public SharedPreferences getSharedPreferences(String name,int mode){
                synchronized(preferenceNames){preferenceNames.add(name);}
                SharedPreferences selected=target.getSharedPreferences(prefix+name,mode);
                if(!BackgroundSyncPreferences.STORE.equals(name)||!failNextChoiceCommit.get())return selected;
                return (SharedPreferences)Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),new Class<?>[]{SharedPreferences.class},(proxy,method,args)->{
                    if(!method.getName().equals("edit"))return method.invoke(selected,args);
                    SharedPreferences.Editor edit=selected.edit();
                    return Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(),new Class<?>[]{SharedPreferences.Editor.class},(editor,operation,values)->{
                        if(operation.getName().equals("commit")&&failNextChoiceCommit.compareAndSet(true,false)){
                            // Inject the documented commit(false) contract: memory changed although persistence failed.
                            edit.apply();return false;
                        }
                        Object result=operation.invoke(edit,values);return result==edit?editor:result;
                    });
                });
            }
            @Override public File getFilesDir(){return child("files");}
            @Override public File getNoBackupFilesDir(){return child("no-backup");}
            @Override public File getCacheDir(){return child("cache");}
            @Override public android.content.ComponentName startForegroundService(android.content.Intent service){
                assertEquals(PeerSyncForegroundService.class.getName(),service.getComponent().getClassName());serviceStarts.incrementAndGet();return service.getComponent();
            }
            @Override public boolean stopService(android.content.Intent service){
                assertEquals(PeerSyncForegroundService.class.getName(),service.getComponent().getClassName());serviceStops.incrementAndGet();return true;
            }
            private File child(String name){File f=new File(directory,name);if(!f.isDirectory()&&!f.mkdirs())throw new IllegalStateException();return f;}
        };
        assertTrue(com.subhub.app.configuration.LegacyPackMigration.recoverAndMigrate(context));
        store=new RemoteStore(context,prefix+"db");store.getWritableDatabase();
        // Synthetic retained facts exercise scheduling only, never application readiness or authentication.
        for(int i=0;i<87;i++)insert(i,RemoteStore.State.REVOKED);
        for(int i=87;i<90;i++)insert(i,RemoteStore.State.ACTIVE);
        wrappingAlias="subhub.test.scheduling."+UUID.randomUUID();
        feature=new RemoteFeature(context,store,new RemoteSecrets(context,"secrets",wrappingAlias),PairingLifecycleClock.source(context),new RemoteFeature.BackgroundScheduling(){
            public void synchronize(Context ignored,boolean needed){backgroundNeeded=needed;}
            public void kick(Context ignored){backgroundKicks.incrementAndGet();}
        });assertTrue(feature.recoveryReady());
        leases=(AtomicInteger)field("leases");leases.incrementAndGet();
        transport=new BlockingTransport();set("endpoint",transport);
    }
    private void insert(int value,RemoteStore.State state){
        store.getWritableDatabase().execSQL("INSERT INTO peers(peer,generation,name,local_role,state) VALUES(?,?,?,?,?)",
                new Object[]{identity(value),generation(value),"Synthetic","DOM",state.name()});
    }
    private static String identity(int i){return String.format(Locale.ROOT,"%064x",i+1);}
    private static String generation(int i){return new UUID(0,i+1).toString();}
    private Object field(String name)throws Exception{Field f=RemoteFeature.class.getDeclaredField(name);f.setAccessible(true);return f.get(feature);}
    private void set(String name,Object value)throws Exception{Field f=RemoteFeature.class.getDeclaredField(name);f.setAccessible(true);f.set(feature,value);}
    private Object invoke(String name,Class<?>[] types,Object... args)throws Exception{
        Method m=RemoteFeature.class.getDeclaredMethod(name,types);m.setAccessible(true);return m.invoke(feature,args);
    }
    private void finishAttempt(String key, long generation, boolean success, boolean pending) throws Exception {
        invoke("finishAttempt", new Class<?>[]{String.class, long.class, boolean.class, boolean.class,
                        RemoteProtocol.Role.class, RemoteProtocol.Role.class, RemoteProtocol.Role.class},
                key, generation, success, pending, RemoteProtocol.Role.DOM, null, null);
    }
    private static void until(java.util.function.BooleanSupplier ready)throws Exception{
        long end=SystemClock.uptimeMillis()+5000;while(!ready.getAsBoolean()&&SystemClock.uptimeMillis()<end)Thread.sleep(10);assertTrue(ready.getAsBoolean());
    }
    private void blockIgnoringInterrupts(){boolean interrupted=false;for(;;)try{release.await();break;}catch(InterruptedException e){interrupted=true;}if(interrupted)Thread.currentThread().interrupt();}

    @Test public void saturatedSessionWorkersDeferAnAlreadyExpiredPeerDeadline() throws Exception {
        ThreadPoolExecutor executor = (ThreadPoolExecutor) field("sessions");
        CountDownLatch started = new CountDownLatch(2);
        for (int i = 0; i < 2; i++) executor.execute(() -> { started.countDown(); blockIgnoringInterrupts(); });
        assertTrue(started.await(3, TimeUnit.SECONDS));
        @SuppressWarnings("unchecked") Map<String, Long> due = (Map<String, Long>) field("nextAttempt");
        @SuppressWarnings("unchecked") Set<String> busy = (Set<String>) field("busy");
        RemoteStore.Peer peer = store.peer(identity(87), generation(87));
        String key = keyForTest(peer);
        long now = SystemClock.elapsedRealtime();
        due.put(key, now - 1);
        assertTrue(busy.add(key));
        assertNull(invoke("schedulePeer", new Class<?>[]{RemoteStore.Peer.class, long.class},
                peer, System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
        assertFalse(busy.contains(key));
        assertTrue(due.get(key) >= now + 2_000);
    }
    private final class BlockingTransport implements PeerTransport {
        final CountDownLatch revokedEntered=new CountDownLatch(1),activeEntered=new CountDownLatch(1);
        final AtomicInteger revokedCalls=new AtomicInteger(),activeCalls=new AtomicInteger();
        final BlockingQueue<Connection> arrivals=new ArrayBlockingQueue<>(1);
        volatile boolean closed,replyRevocations,failImmediately;
        public String localIdentity(){return identity(200);}
        public String inviteRoute(){return "";}
        public Connection connect(String peer,String route,long timeout)throws IOException{
            assertFalse(Thread.holdsLock(store));assertFalse(Thread.holdsLock(com.subhub.app.security.SubFeaturePolicy.LOCK));assertFalse(Thread.holdsLock(com.subhub.app.appmode.RuntimeSessionIdentity.LOCK));
            if(peer.equals(identity(87))||peer.equals(identity(88))||peer.equals(identity(89))){activeCalls.incrementAndGet();activeEntered.countDown();}else{revokedCalls.incrementAndGet();revokedEntered.countDown();}
            if(failImmediately)throw new IOException("Controlled unavailable transport");
            if(replyRevocations){
                ByteArrayOutputStream frame=new ByteArrayOutputStream();
                try{RemoteProtocol.write(frame,new JSONObject().put("version",1).put("type","revoke_ack").put("generation",generation(0)));}
                catch(org.json.JSONException invalid){throw new IOException(invalid);}
                return new Connection(){
                    final InputStream input=new ByteArrayInputStream(frame.toByteArray());final OutputStream output=new ByteArrayOutputStream();
                    public String authenticatedPeerIdentity(){return peer;}
                    public InputStream input(){return input;}public OutputStream output(){return output;}
                    public void setReadTimeoutMillis(long timeout){}public boolean isDirect(){return true;}public void close(){}
                };
            }
            blockIgnoringInterrupts();throw new IOException("Controlled unavailable transport");
        }
        public Connection accept(long timeout)throws IOException{
            if(closed)throw new IOException("Closed");
            try{Connection c=arrivals.poll(50,TimeUnit.MILLISECONDS);if(c!=null)return c;throw new java.net.SocketTimeoutException();}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
        }
        public void close(){closed=true;}
    }
    @Test public void retainedRevocationsCannotConsumeForegroundIncomingOrCurrentPeerCapacity()throws Exception{
        invoke("tick",new Class<?>[0]);
        assertTrue(transport.revokedEntered.await(5,TimeUnit.SECONDS));assertTrue(transport.activeEntered.await(5,TimeUnit.SECONDS));
        assertEquals("One retained revocation at a time",1,transport.revokedCalls.get());assertEquals("One current worker remains available beside retained delivery",1,transport.activeCalls.get());
        assertEquals("foreground",feature.submit(()->"foreground").get(5,TimeUnit.SECONDS));
        // Exercise the actual reserved inbound executor without touching global WorkManager jobs.
        CountDownLatch incomingProgress=new CountDownLatch(1);
        ((ThreadPoolExecutor)field("incomingSessions")).execute(incomingProgress::countDown);
        assertTrue(incomingProgress.await(5,TimeUnit.SECONDS));
        ThreadPoolExecutor out=(ThreadPoolExecutor)field("sessions"),in=(ThreadPoolExecutor)field("incomingSessions"),ops=(ThreadPoolExecutor)field("operations");
        assertEquals(5,out.getMaximumPoolSize()+in.getMaximumPoolSize()+ops.getMaximumPoolSize());
        ThreadPoolExecutor bulk = (ThreadPoolExecutor) field("bulkOutgoing");
        CountDownLatch occupied = new CountDownLatch(2);
        for (int i = 0; i < 2; i++) bulk.execute(() -> { occupied.countDown(); blockIgnoringInterrupts(); });
        assertTrue(occupied.await(5, TimeUnit.SECONDS));
        CountDownLatch incomingWhileBulkStalls = new CountDownLatch(1);
        in.execute(incomingWhileBulkStalls::countDown);
        assertTrue(incomingWhileBulkStalls.await(5, TimeUnit.SECONDS));
        assertEquals(8, bulk.getQueue().remainingCapacity());

        Class<?>[] lane = {String.class, boolean.class};
        for (boolean inbound : new boolean[]{true, false}) {
            ThreadPoolExecutor screens = (ThreadPoolExecutor) invoke("fullAccessPool", lane, "screen", inbound);
            ThreadPoolExecutor files = (ThreadPoolExecutor) invoke("fullAccessPool", lane, "files", inbound);
            assertNotSame(screens, files);
            CountDownLatch streaming = new CountDownLatch(2);
            for (int i = 0; i < 2; i++) screens.execute(() -> { streaming.countDown(); blockIgnoringInterrupts(); });
            assertTrue(streaming.await(5, TimeUnit.SECONDS));
            assertThrows(RejectedExecutionException.class, () -> screens.execute(() -> {}));
            assertEquals("file while streaming", files.submit(() -> "file while streaming").get(5, TimeUnit.SECONDS));
        }
        assertEquals(0,out.getQueue().size());assertEquals(12,in.getQueue().remainingCapacity()+ops.getQueue().remainingCapacity());
        assertEquals(90,store.peers(true).size());assertEquals("",store.metadata(identity(0),generation(0),"revocation_delivered",""));
        release.countDown();until(()->((Set<?>)unchecked("busy")).isEmpty());until(()->leases.get()==1);
    }
    @Test public void targetedEditKeepsAnotherSubsRetryAndQueuesItsOwnFollowup() throws Exception {
        set("foreground", false);
        RemoteStore.Peer first = store.peer(identity(87), generation(87));
        String firstKey = identity(87) + ":" + generation(87);
        String secondKey = identity(88) + ":" + generation(88);
        Set<String> busy = (Set<String>) field("busy");
        busy.add(firstKey);
        busy.add(secondKey);
        Map<String, Long> next = (Map<String, Long>) field("nextAttempt");
        Map<String, Integer> failures = (Map<String, Integer>) field("consecutiveFailures");
        long retryAt = SystemClock.elapsedRealtime() + 60_000;
        next.put(firstKey, retryAt);
        next.put(secondKey, retryAt);
        failures.put(firstKey, 4);
        failures.put(secondKey, 3);

        invoke("requestPeerSync", new Class<?>[]{RemoteStore.Peer.class, boolean.class}, first, false);
        assertEquals(Long.valueOf(retryAt), next.get(firstKey));
        assertEquals(Integer.valueOf(4), failures.get(firstKey));
        long oldGeneration = (Long) invoke("attemptGeneration", new Class<?>[0]);
        feature.changed(first);
        assertFalse(next.containsKey(firstKey));
        assertFalse(failures.containsKey(firstKey));
        assertEquals(Long.valueOf(retryAt), next.get(secondKey));
        assertEquals(Integer.valueOf(3), failures.get(secondKey));

        finishAttempt(firstKey, oldGeneration, false, false);
        assertFalse(next.containsKey(firstKey));
        assertFalse(failures.containsKey(firstKey));
        long newGeneration = (Long) invoke("attemptGeneration", new Class<?>[0]);
        // A running edit can discover its own endpoint is cooling down before any remote dial.
        set("endpoint", null);
        set("nextEndpointAttempt", retryAt);
        try {
            Class<?>[] attempt = {RemoteStore.Peer.class, long.class, String.class, long.class, boolean.class};
            assertEquals(Boolean.FALSE, invoke("runPeer", attempt, first,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(3), null, newGeneration, false));
            assertFalse(next.containsKey(firstKey));
            assertFalse(failures.containsKey(firstKey));
            assertEquals("", store.metadata(first.identity, first.generation, "connection_error", ""));
        } finally {
            set("endpoint", transport);
            set("nextEndpointAttempt", 0L);
        }
        finishAttempt(firstKey, newGeneration, false, false);
        assertEquals(Integer.valueOf(1), failures.get(firstKey));
        assertTrue(next.get(firstKey) > SystemClock.elapsedRealtime());
        assertEquals(Long.valueOf(retryAt), next.get(secondKey));
        assertEquals(Integer.valueOf(3), failures.get(secondKey));
    }

    @Test public void mediaPromotesQueuedDemandAndRunsWhileHistoryWorkersAreOccupied() throws Exception {
        ThreadPoolExecutor history = (ThreadPoolExecutor) field("bulkOutgoing");
        ThreadPoolExecutor media = (ThreadPoolExecutor) field("mediaOutgoing");
        RemoteFeature.BulkAdmissions claims = (RemoteFeature.BulkAdmissions) field("bulkAdmissions");
        CountDownLatch historyOccupied = new CountDownLatch(2);
        CountDownLatch mediaOccupied = new CountDownLatch(2);
        CountDownLatch letMediaRun = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) {
            history.execute(() -> { historyOccupied.countDown(); blockIgnoringInterrupts(); });
            media.execute(() -> {
                mediaOccupied.countDown();
                try { letMediaRun.await(); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            });
        }
        Class<?>[] historyRequest = {RemoteStore.Peer.class};
        Class<?>[] mediaRequest = {RemoteStore.Peer.class, boolean.class};
        RemoteStore.Peer first = store.peer(identity(87), generation(87));
        RemoteStore.Peer second = store.peer(identity(88), generation(88));
        RemoteStore.Peer legacy = store.peer(identity(89), generation(89));
        try {
            assertTrue(historyOccupied.await(5, TimeUnit.SECONDS));
            assertTrue(mediaOccupied.await(5, TimeUnit.SECONDS));
            store.putMetadata(first.identity, first.generation, RemoteSession.MEDIA_LANE_VERSION, "1");
            store.putMetadata(second.identity, second.generation, RemoteSession.MEDIA_LANE_VERSION, "1");
            assertForegroundMediaRearmsOnlyItsPendingRetry(first);

            invoke("requestBulk", historyRequest, first);
            invoke("requestMedia", mediaRequest, first, false);
            assertTrue(claims.admitted(keyForTest(first), RemoteSession.BulkLane.HISTORY));
            assertTrue(claims.admitted(keyForTest(first), RemoteSession.BulkLane.MEDIA));
            assertFalse(claims.acquire(keyForTest(first), RemoteSession.BulkLane.COMBINED));
            Runnable firstMedia = media.getQueue().peek();
            assertNotNull(firstMedia);
            invoke("requestMedia", mediaRequest, second, false);
            assertSame(firstMedia, media.getQueue().peek());
            invoke("requestMedia", mediaRequest, second, true);
            assertNotSame(firstMedia, media.getQueue().peek());
            assertEquals(2, media.getQueue().size());

            invoke("requestBulk", historyRequest, legacy);
            invoke("requestMedia", mediaRequest, legacy, true);
            assertEquals(2, history.getQueue().size());
            assertEquals(2, media.getQueue().size());
            assertFalse(claims.acquire(keyForTest(legacy), RemoteSession.BulkLane.HISTORY));
            assertFalse(claims.acquire(keyForTest(legacy), RemoteSession.BulkLane.MEDIA));

            letMediaRun.countDown();
            assertTrue(transport.activeEntered.await(5, TimeUnit.SECONDS));
            assertEquals(2, history.getQueue().size());
        } finally {
            set("foreground", false);
            letMediaRun.countDown();
        }
    }

    @SuppressWarnings("unchecked")
    private void assertForegroundMediaRearmsOnlyItsPendingRetry(RemoteStore.Peer peer) throws Exception {
        String scope = keyForTest(peer);
        Object media = field("mediaQueue");
        var retries = (Map<String, RemoteSyncCadence.TransferRetry>) member(media, "backoff");
        var history = (Map<String, RemoteSyncCadence.TransferRetry>) member(field("historyQueue"), "backoff");
        var wakes = (Map<String, ?>) member(media, "wakes");
        var background = (AtomicInteger) field("backgroundWindows");
        var timer = (ScheduledExecutorService) field("timer");
        CountDownLatch clockPaused = new CountDownLatch(1), resumeClock = new CountDownLatch(1);
        timer.execute(() -> {
            clockPaused.countDown();
            try { resumeClock.await(); }
            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        });
        background.incrementAndGet();
        try {
            assertTrue(clockPaused.await(5, TimeUnit.SECONDS));
            long now = SystemClock.elapsedRealtime();
            var failure = RemoteSyncCadence.TransferRetry.failure(now, true, false, 8);
            var historyFailure = RemoteSyncCadence.TransferRetry.failure(now, false, false, 8);
            retries.put(scope, failure);
            history.put(scope, historyFailure);
            Class<?>[] request = {RemoteStore.Peer.class, boolean.class};
            invoke("requestMedia", request, peer, false);
            Object previous = wakes.get(scope);
            assertNotNull(previous);
            assertEquals(failure.due(false), member(previous, "at"));
            invoke("requestMedia", request, peer, false);
            assertSame(previous, wakes.get(scope));

            set("foreground", true);
            invoke("resumeForegroundTransfers", new Class<?>[0]);
            Object shortened = wakes.get(scope);
            assertNotNull(shortened);
            assertNotSame(previous, shortened);
            assertTrue(((Future<?>) member(previous, "future")).isCancelled());
            assertEquals(failure.due(true), member(shortened, "at"));
            assertEquals(failure.due(true), retries.get(scope).due(false));
            assertSame(historyFailure, history.remove(scope));
            invoke("requestMedia", request, peer, false);
            assertSame(shortened, wakes.get(scope));

            var diagnostics = (List<PeerSyncDiagnostics.Peer>) invoke("readSyncDiagnostics",
                    new Class<?>[]{RemoteProtocol.Role.class}, RemoteProtocol.Role.DOM);
            PeerSyncDiagnostics.Lane waiting = diagnostics.stream().map(PeerSyncDiagnostics.Peer::media)
                    .filter(PeerSyncDiagnostics.Lane::requested).findFirst().orElseThrow();
            assertEquals(PeerSyncDiagnostics.Waiting.RETRY, waiting.waiting());
            assertTrue(waiting.retryAfterMillis() > 0 && waiting.retryAfterMillis() <= 15_000);

            retries.put(scope, RemoteSyncCadence.TransferRetry.failure(now - 43_000, true, false, 8));
            invoke("resumeForegroundTransfers", new Class<?>[0]);
            assertNull(wakes.get(scope));
            assertTrue(((Future<?>) member(shortened, "future")).isCancelled());
            assertNotNull(((ThreadPoolExecutor) field("mediaOutgoing")).getQueue().peek());
        } finally {
            resumeClock.countDown();
            background.decrementAndGet();
        }
    }

    private static Object member(Object receiver, String name) throws ReflectiveOperationException {
        Field field = receiver.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(receiver);
    }

    private Object unchecked(String name){try{return field(name);}catch(Exception e){throw new AssertionError(e);}}
    @Test public void cancellationRetainsRunningAdmissionAndRejectedQueuedWorkReleasesOwnership()throws Exception{
        Set<String> busy=(Set<String>)field("busy");RemoteStore.Peer first=store.peer(identity(0),generation(0)),second=store.peer(identity(1),generation(1));
        busy.add(first.identity+":"+first.generation);
        Future<?> running=(Future<?>)invoke("schedulePeer",new Class<?>[]{RemoteStore.Peer.class,long.class},first,System.nanoTime()+TimeUnit.SECONDS.toNanos(30));
        assertNotNull(running);assertTrue(transport.revokedEntered.await(5,TimeUnit.SECONDS));assertTrue(running.cancel(true));
        busy.add(second.identity+":"+second.generation);
        assertNull(invoke("schedulePeer",new Class<?>[]{RemoteStore.Peer.class,long.class},second,System.nanoTime()+TimeUnit.SECONDS.toNanos(30)));
        assertTrue(busy.contains(first.identity+":"+first.generation));assertFalse(busy.contains(second.identity+":"+second.generation));
        CountDownLatch entered=new CountDownLatch(1);CompletableFuture<Void> operation=feature.submit(()->{entered.countDown();blockIgnoringInterrupts();return null;});
        assertTrue(entered.await(5,TimeUnit.SECONDS));List<CompletableFuture<Integer>> queued=new ArrayList<>();
        for(int i=0;i<8;i++)queued.add(feature.submit(()->1));
        CompletableFuture<Integer> rejected=feature.submit(()->2);
        try{rejected.get(5,TimeUnit.SECONDS);fail();}catch(ExecutionException expected){assertTrue(expected.getCause() instanceof IOException);}
        for(CompletableFuture<?> value:queued)assertTrue(value.cancel(false));
        assertEquals(0,((ThreadPoolExecutor)field("operations")).getQueue().size());
        assertTrue(operation.cancel(true));
        assertEquals("Cancelled running operation retains its lease",2,leases.get());
        release.countDown();until(()->busy.isEmpty());until(()->leases.get()==1);
        assertEquals(1,((Semaphore)field("revocations")).availablePermits());
    }
    @Test public void backgroundResponderRetainsWindowAndRespectsFutureDueTimes()throws Exception{
        Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
        for(RemoteStore.Peer peer:store.peers(true))due.put(peer.identity+":"+peer.generation,SystemClock.elapsedRealtime()+60_000);
        ExecutorService worker=Executors.newSingleThreadExecutor();
        try{
            Future<Boolean> result=worker.submit(()->feature.backgroundWindow(500));
            until(()->((AtomicInteger)unchecked("backgroundWindows")).get()==1);
            assertFalse("No outgoing work must not close the responder early",result.isDone());
            assertEquals(2,leases.get());
            assertTrue(result.get(5,TimeUnit.SECONDS));
            assertEquals(0,transport.activeCalls.get());assertEquals(0,transport.revokedCalls.get());
            assertEquals(0,((AtomicInteger)field("backgroundWindows")).get());assertEquals(1,leases.get());
        }finally{worker.shutdownNow();assertTrue(worker.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test public void completedOutgoingDeliveryStillLeavesTheBackgroundResponderAvailable()throws Exception{
        Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
        for(RemoteStore.Peer peer:store.peers(true))due.put(peer.identity+":"+peer.generation,SystemClock.elapsedRealtime()+60_000);
        due.remove(identity(0)+":"+generation(0));transport.replyRevocations=true;
        ExecutorService worker=Executors.newSingleThreadExecutor();
        try{
            Future<Boolean> result=worker.submit(()->feature.backgroundWindow(1500));
            until(()->"true".equals(store.metadata(identity(0),generation(0),"revocation_delivered","")));
            assertFalse("A finished outgoing exchange must leave time for a later inbound peer",result.isDone());
            assertEquals(1,((AtomicInteger)field("backgroundWindows")).get());
            assertTrue(result.get(5,TimeUnit.SECONDS));assertEquals(1,transport.revokedCalls.get());
        }finally{worker.shutdownNow();assertTrue(worker.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test public void stoppedBackgroundWindowReleasesOwnershipWithoutWaitingForDeadline()throws Exception{
        Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
        for(RemoteStore.Peer peer:store.peers(true))due.put(peer.identity+":"+peer.generation,SystemClock.elapsedRealtime()+60_000);
        AtomicBoolean stopped=new AtomicBoolean();ExecutorService worker=Executors.newSingleThreadExecutor();
        try{
            Future<Boolean> result=worker.submit(()->feature.backgroundWindow(55_000,stopped::get));
            until(()->((AtomicInteger)unchecked("backgroundWindows")).get()==1);stopped.set(true);
            try{result.get(5,TimeUnit.SECONDS);fail("Stopped work should abort");}
            catch(ExecutionException expected){assertTrue(expected.getCause() instanceof InterruptedException);}
            assertEquals(0,((AtomicInteger)field("backgroundWindows")).get());assertEquals(1,leases.get());
        }finally{worker.shutdownNow();assertTrue(worker.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test public void failedBackgroundPeerRetriesOnlyAfterItsBackoff()throws Exception{
        Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
        for(RemoteStore.Peer peer:store.peers(true))due.put(peer.identity+":"+peer.generation,SystemClock.elapsedRealtime()+60_000);
        due.remove(identity(87)+":"+generation(87));transport.failImmediately=true;
        assertFalse(feature.backgroundWindow(4200));
        assertEquals("One initial failure and one bounded due retry",2,transport.activeCalls.get());
        assertEquals(0,transport.revokedCalls.get());
    }
    @Test public void preexistingBusyOwnerCanSatisfyWindowWithAnExactCompletedSync()throws Exception{
        Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
        for(RemoteStore.Peer peer:store.peers(true))due.put(peer.identity+":"+peer.generation,SystemClock.elapsedRealtime()+60_000);
        String key=identity(87)+":"+generation(87);due.remove(key);
        Set<String> busy=(Set<String>)field("busy");busy.add(key);ExecutorService worker=Executors.newSingleThreadExecutor();
        AtomicReference<Thread> backgroundThread=new AtomicReference<>();
        try{
            Future<Boolean> result=worker.submit(()->{backgroundThread.set(Thread.currentThread());return feature.backgroundWindow(1500);});
            until(()->((AtomicInteger)unchecked("backgroundWindows")).get()==1);
            until(()->backgroundThread.get()!=null&&backgroundThread.get().getState()==Thread.State.TIMED_WAITING);
            // Simulate the exact durable receipt emitted by a pre-existing foreground/inbound session.
            store.synced(identity(87),generation(87),System.currentTimeMillis());busy.remove(key);
            assertTrue(result.get(5,TimeUnit.SECONDS));assertEquals(0,transport.activeCalls.get());
        }finally{busy.remove(key);worker.shutdownNow();assertTrue(worker.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test public void preexistingBusyOwnerDoesNotHideMutationOrMissingCompletion()throws Exception{
        Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
        for(RemoteStore.Peer peer:store.peers(true))due.put(peer.identity+":"+peer.generation,SystemClock.elapsedRealtime()+60_000);
        String key=identity(87)+":"+generation(87);due.remove(key);
        Set<String> busy=(Set<String>)field("busy");busy.add(key);ExecutorService worker=Executors.newSingleThreadExecutor();
        AtomicReference<Thread> backgroundThread=new AtomicReference<>();
        try{
            Future<Boolean> result=worker.submit(()->{backgroundThread.set(Thread.currentThread());return feature.backgroundWindow(1500);});
            until(()->((AtomicInteger)unchecked("backgroundWindows")).get()==1);
            until(()->backgroundThread.get()!=null&&backgroundThread.get().getState()==Thread.State.TIMED_WAITING);
            synchronized(field("attemptClockLock")){
                invoke("invalidateAttempts",new Class<?>[0]);
                for(RemoteStore.Peer peer:store.peers(true))if(!(peer.identity+":"+peer.generation).equals(key))due.put(peer.identity+":"+peer.generation,SystemClock.elapsedRealtime()+60_000);
                store.synced(identity(87),generation(87),System.currentTimeMillis());
            }
            // The older in-flight snapshot cannot prove that the newly dirty data was included.
            assertFalse(result.get(5,TimeUnit.SECONDS));assertEquals(0,transport.activeCalls.get());
        }finally{busy.remove(key);worker.shutdownNow();assertTrue(worker.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test public void dirtyMutationWhileBusyRemainsDueWhenTheOldExchangeExits()throws Exception{
        RemoteStore.Peer peer=store.peer(identity(87),generation(87));String key=peer.identity+":"+peer.generation;
        Set<String> busy=(Set<String>)field("busy");busy.add(key);
        Future<?> attempt=(Future<?>)invoke("schedulePeer",new Class<?>[]{RemoteStore.Peer.class,long.class},peer,System.nanoTime()+TimeUnit.SECONDS.toNanos(10));
        assertNotNull(attempt);assertTrue(transport.activeEntered.await(5,TimeUnit.SECONDS));
        invoke("invalidateAttempts",new Class<?>[0]);release.countDown();attempt.get(5,TimeUnit.SECONDS);until(()->busy.isEmpty());
        assertFalse("The pre-mutation exchange cannot consume the dirty wake",((Map<?,?>)field("nextAttempt")).containsKey(key));
    }
    @Test public void authenticatedCrossedHelloStaggersOnlyTheActiveForegroundRetry() throws Exception {
        assertCrossedHelloRetry(true, true, 5500);
    }

    @Test public void malformedCrossedHelloDoesNotChangeTheRetry() throws Exception {
        assertCrossedHelloRetry(true, false, 2000);
    }

    @Test public void backgroundCrossedHelloDoesNotChangeTheBoundedWindowRetry() throws Exception {
        assertCrossedHelloRetry(false, true, 2000);
    }

    private void assertCrossedHelloRetry(boolean visible, boolean validRoute, long expectedDelay) throws Exception {
        String identity = identity(87), generation = generation(87), key = identity + ":" + generation;
        store.getWritableDatabase().execSQL("UPDATE peers SET local_role='SUB' WHERE peer=?", new Object[]{identity});
        set("foreground", visible);
        Set<String> busy = (Set<String>)field("busy");
        assertTrue(busy.add(key));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        RemoteStore.Peer peer = store.peer(identity, generation);
        Future<?> outbound = (Future<?>)invoke("schedulePeer", new Class<?>[]{RemoteStore.Peer.class, long.class}, peer, deadline);
        assertNotNull(outbound);
        assertTrue(transport.activeEntered.await(5, TimeUnit.SECONDS));

        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        RemoteProtocol.write(encoded, new JSONObject().put("version", 1).put("type", "hello")
                .put("generation", generation).put("route", validRoute ? "" : JSONObject.NULL));
        ByteArrayInputStream input = new ByteArrayInputStream(encoded.toByteArray());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PeerTransport.Connection inbound = new PeerTransport.Connection() {
            @Override public String authenticatedPeerIdentity() { return identity; }
            @Override public InputStream input() { return input; }
            @Override public OutputStream output() { return output; }
            @Override public void setReadTimeoutMillis(long timeout) { }
            @Override public boolean isDirect() { return true; }
            @Override public void close() { }
        };
        invoke("incoming", new Class<?>[]{PeerTransport.class, PeerTransport.Connection.class, long.class},
                transport, inbound, deadline);
        assertTrue("The outgoing attempt still owns the reservation", busy.contains(key));
        assertFalse("A crossed hello never preempts the running attempt", outbound.isDone());
        assertEquals("Collision handling adds no packet", 0, output.size());

        long before = SystemClock.elapsedRealtime();
        release.countDown();
        assertEquals(Boolean.FALSE, outbound.get(5, TimeUnit.SECONDS));
        long after = SystemClock.elapsedRealtime();
        Map<?,?> due = (Map<?,?>)field("nextAttempt");
        long scheduled = (Long)due.get(key);
        assertTrue(scheduled >= before + expectedDelay);
        assertTrue(scheduled < after + expectedDelay + 1000);
        until(() -> busy.isEmpty());
        assertTrue(((Map<?,?>)field("outboundHellos")).isEmpty());
    }

    @Test public void completionCannotClobberMutationAndFailuresBackOffToABoundedDelay()throws Exception{
        String key=identity(87)+":"+generation(87);Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
        long old=(Long)invoke("attemptGeneration",new Class<?>[0]);
        invoke("invalidateAttempts",new Class<?>[0]);
        finishAttempt(key,old,true,false);
        assertFalse("An old successful snapshot cannot delay new local data",due.containsKey(key));
        long generation=(Long)invoke("attemptGeneration",new Class<?>[0]);
        long prior=0;
        for(int failure=0;failure<8;failure++){
            long before=SystemClock.elapsedRealtime();
            finishAttempt(key,generation,false,false);
            long delay=due.get(key)-before;
            assertTrue(delay>=Math.min(60_000,2_000L<<Math.min(5,failure)));assertTrue(delay<62_000);
            if(failure<4)assertTrue(delay>prior);prior=delay;
        }
        finishAttempt(key,generation,true,false);
        assertFalse(((Map<?,?>)field("consecutiveFailures")).containsKey(key));
    }
    @Test public void connectedServiceLeaseIsSeparateFromPairingAndOldCloseCannotRetireANewOwner()throws Exception{
        AtomicInteger empty=new AtomicInteger();
        RemoteFeature.ConnectedServiceLease first=feature.acquireConnectedService(empty::incrementAndGet).get(5,TimeUnit.SECONDS);
        assertNotNull(first);assertTrue(feature.hasConnectedService());assertTrue(((Map<?,?>)field("pairingLeases")).isEmpty());
        first.close();assertFalse(feature.hasConnectedService());
        RemoteFeature.ConnectedServiceLease second=feature.acquireConnectedService(empty::incrementAndGet).get(5,TimeUnit.SECONDS);
        assertNotNull(second);assertNotSame(first,second);first.close();assertTrue(feature.hasConnectedService());
        second.close();assertFalse(feature.hasConnectedService());assertEquals(0,empty.get());
    }
    @Test public void connectedServiceRefusesPendingOnlyPeersWithoutBorrowingPairingAuthority()throws Exception{
        store.getWritableDatabase().execSQL("UPDATE peers SET state='PENDING'");
        assertNull(feature.acquireConnectedService(()->fail("No active owner was admitted")).get(5,TimeUnit.SECONDS));
        assertFalse(feature.hasConnectedService());assertTrue(((Map<?,?>)field("pairingLeases")).isEmpty());
    }
    @Test public void connectedServiceStartsFromVisibleLifecycleButNotBackgroundNetworkWork()throws Exception{
        set("installed",true);assertFalse((Boolean)field("foreground"));
        invoke("requestConnectedServiceStart",new Class<?>[0]);assertEquals(0,serviceStarts.get());
        set("foreground",true);invoke("requestConnectedServiceStart",new Class<?>[0]);until(()->serviceStarts.get()==1);
        set("foreground",false);feature.requestAutomaticSync();
        ((ScheduledExecutorService)field("timer")).submit(()->{}).get(5,TimeUnit.SECONDS);
        assertEquals("Background recovery cannot restart a foreground service",1,serviceStarts.get());
    }
    @Test public void stableReconnectClearsOfflineBackoffAndCoalescesExistingBackgroundWork()throws Exception{
        ScheduledExecutorService clock=(ScheduledExecutorService)field("timer");
        CountDownLatch entered=new CountDownLatch(1),resume=new CountDownLatch(1);
        clock.execute(()->{entered.countDown();try{resume.await();}catch(InterruptedException stopped){Thread.currentThread().interrupt();}});
        assertTrue(entered.await(5,TimeUnit.SECONDS));
        try{
            Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
            due.put(identity(87)+":"+generation(87),SystemClock.elapsedRealtime()+60_000);
            ((Map<String,Integer>)field("consecutiveFailures")).put(identity(87)+":"+generation(87),6);
            set("nextEndpointAttempt",SystemClock.elapsedRealtime()+60_000);
            ((AtomicInteger)field("endpointFailures")).set(6);
            feature.requestAutomaticSync();
            for(int i=0;i<10;i++)feature.requestStableConnectionSync();
            resume.countDown();clock.submit(()->{}).get(5,TimeUnit.SECONDS);
            assertEquals(0L,field("nextEndpointAttempt"));assertEquals(0,((AtomicInteger)field("endpointFailures")).get());
            assertTrue(due.isEmpty());assertTrue(((Map<?,?>)field("consecutiveFailures")).isEmpty());
            assertEquals(1,backgroundKicks.get());assertEquals(0,serviceStarts.get());
            assertEquals(0,transport.activeCalls.get());assertSame(transport,field("endpoint"));assertFalse(transport.closed);
            assertEquals(90,store.peers(true).size());
        }finally{resume.countDown();}
    }
    @Test public void stableReconnectCannotBypassBackgroundOptOutOrRetiredRuntime()throws Exception{
        assertTrue(feature.setBackgroundSyncEnabled(false));
        feature.requestStableConnectionSync();
        ((ScheduledExecutorService)field("timer")).submit(()->{}).get(5,TimeUnit.SECONDS);
        assertEquals(0,backgroundKicks.get());assertEquals(0,transport.activeCalls.get());assertEquals(0,serviceStarts.get());
        set("stopped",true);
        try{
            set("nextEndpointAttempt",12345L);feature.requestStableConnectionSync();
            ((ScheduledExecutorService)field("timer")).submit(()->{}).get(5,TimeUnit.SECONDS);
            assertEquals(12345L,field("nextEndpointAttempt"));assertEquals(0,backgroundKicks.get());
        }finally{set("stopped",false);}
    }
    @Test public void connectedServiceBackpressureKeepsOneFutureDueWakeInsteadOfSpinning()throws Exception{
        RemoteFeature.ConnectedServiceLease owner=feature.acquireConnectedService(()->{}).get(5,TimeUnit.SECONDS);
        try{
            assertTrue(transport.revokedEntered.await(5,TimeUnit.SECONDS));assertTrue(transport.activeEntered.await(5,TimeUnit.SECONDS));
            until(()->{ScheduledFuture<?> wake=(ScheduledFuture<?>)unchecked("connectedServiceWake");return wake!=null&&wake.getDelay(TimeUnit.MILLISECONDS)>500;});
            assertTrue(((Map<String,Long>)field("nextAttempt")).get(identity(88)+":"+generation(88))>SystemClock.elapsedRealtime());
            assertEquals(1,transport.activeCalls.get());assertEquals(1,transport.revokedCalls.get());
        }finally{if(owner!=null)owner.close();}
    }
    @Test public void backgroundOptOutRetiresOnlyBackgroundOwnersAndForegroundSyncContinues()throws Exception{
        assertTrue(BackgroundSyncPreferences.enabled(context));
        Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
        for(RemoteStore.Peer peer:store.peers(true))due.put(keyForTest(peer),SystemClock.elapsedRealtime()+60_000);
        RemoteFeature.ConnectedServiceLease owner=feature.acquireConnectedService(()->{}).get(5,TimeUnit.SECONDS);
        assertNotNull(owner);assertTrue(feature.hasConnectedService());
        failNextChoiceCommit.set(true);assertFalse("Report the failed save while reconciling its observed memory state",feature.setBackgroundSyncEnabled(false));
        assertFalse(BackgroundSyncPreferences.enabled(context));assertTrue(owner.isClosed());assertFalse(feature.hasConnectedService());
        assertNull(field("connectedServiceWake"));assertFalse(backgroundNeeded);assertEquals(1,serviceStops.get());
        assertEquals(90,store.peers(true).size());assertTrue(((Map<?,?>)field("pairingLeases")).isEmpty());
        feature.changed();feature.requestAutomaticSync();
        ((ScheduledExecutorService)field("timer")).submit(()->{}).get(5,TimeUnit.SECONDS);
        assertEquals(0,backgroundKicks.get());assertTrue(feature.backgroundWindow(1000));
        assertEquals(0,((AtomicInteger)field("backgroundWindows")).get());
        set("foreground",true);feature.kick();
        assertTrue("Opting out cannot disable foreground exchange",transport.activeEntered.await(5,TimeUnit.SECONDS));
        assertSame(transport,field("endpoint"));assertFalse(transport.closed);
        set("foreground",false);assertTrue(feature.setBackgroundSyncEnabled(true));
        ((ScheduledExecutorService)field("timer")).submit(()->{}).get(5,TimeUnit.SECONDS);
        assertTrue(backgroundNeeded);assertTrue(backgroundKicks.get()>0);assertTrue(BackgroundSyncPreferences.enabled(context));
    }
    @Test public void queuedServiceStartAndLeaseAcquisitionCannotOutrunPersistedOptOut()throws Exception{
        CountDownLatch timerEntered=new CountDownLatch(1),timerRelease=new CountDownLatch(1),operationEntered=new CountDownLatch(1);
        ScheduledExecutorService clock=(ScheduledExecutorService)field("timer");
        clock.execute(()->{timerEntered.countDown();try{timerRelease.await();}catch(InterruptedException stopped){Thread.currentThread().interrupt();}});
        assertTrue(timerEntered.await(5,TimeUnit.SECONDS));
        feature.submit(()->{operationEntered.countDown();blockIgnoringInterrupts();return null;});
        assertTrue(operationEntered.await(5,TimeUnit.SECONDS));
        set("installed",true);set("foreground",true);invoke("requestConnectedServiceStart",new Class<?>[0]);
        CompletableFuture<RemoteFeature.ConnectedServiceLease> acquiring=feature.acquireConnectedService(()->{});
        try{
            assertTrue(feature.setBackgroundSyncEnabled(false));
            timerRelease.countDown();clock.submit(()->{}).get(5,TimeUnit.SECONDS);
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            assertEquals(0,serviceStarts.get());assertFalse(feature.hasConnectedService());assertFalse(backgroundNeeded);
            set("foreground",false);set("installed",false);
            assertTrue(feature.setBackgroundSyncEnabled(true));
            Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
            for(RemoteStore.Peer peer:store.peers(true))due.put(keyForTest(peer),SystemClock.elapsedRealtime()+60_000);
            CompletableFuture<RemoteFeature.ConnectedServiceLease> replacement=feature.acquireConnectedService(()->{});
            release.countDown();assertNull("Off/on cannot revive a request admitted under the old choice",acquiring.get(5,TimeUnit.SECONDS));
            RemoteFeature.ConnectedServiceLease first=replacement.get(5,TimeUnit.SECONDS);assertNotNull(first);assertFalse(first.isClosed());
            RemoteFeature.ConnectedServiceLease newest=feature.acquireConnectedService(()->{}).get(5,TimeUnit.SECONDS);
            assertNotNull(newest);assertNotSame(first,newest);assertTrue(first.isClosed());
            first.close();assertTrue(feature.hasConnectedService());assertSame(newest,field("connectedServiceLease"));assertFalse(newest.isClosed());
            newest.close();
        }finally{release.countDown();timerRelease.countDown();}
    }
    @Test public void optOutDrainsOwnedBackgroundWindowWithoutClosingForegroundEndpoint()throws Exception{
        set("foreground",true);
        Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
        for(RemoteStore.Peer peer:store.peers(true))due.put(keyForTest(peer),SystemClock.elapsedRealtime()+60_000);
        ExecutorService worker=Executors.newSingleThreadExecutor();
        try{
            Future<Boolean> result=worker.submit(()->feature.backgroundWindow(55_000));
            until(()->((AtomicInteger)unchecked("backgroundWindows")).get()==1);
            assertTrue(feature.setBackgroundSyncEnabled(false));
            assertTrue(result.get(5,TimeUnit.SECONDS));assertEquals(1,leases.get());
            assertEquals(0,((AtomicInteger)field("backgroundWindows")).get());
            assertSame(transport,field("endpoint"));assertFalse(transport.closed);assertEquals(90,store.peers(true).size());
        }finally{worker.shutdownNow();assertTrue(worker.awaitTermination(5,TimeUnit.SECONDS));}
    }
    /** One owned active peer, with automatic work parked beyond this test's assertions. */
    private RemoteFeature.ConnectedServiceLease quietOwner()throws Exception{
        store.getWritableDatabase().execSQL("DELETE FROM peers WHERE peer<>?",new Object[]{identity(87)});
        ((Map<String,Long>)field("nextAttempt")).put(identity(87)+":"+generation(87),SystemClock.elapsedRealtime()+900_000);
        RemoteFeature.ConnectedServiceLease owner=feature.acquireConnectedService(()->{}).get(5,TimeUnit.SECONDS);
        assertNotNull(owner);((ScheduledExecutorService)field("timer")).submit(()->{}).get(5,TimeUnit.SECONDS);
        assertEquals(0,transport.activeCalls.get());return owner;
    }
    @Test public void quietBackgroundCadenceKeepsNewDataFastWithoutResettingOfflineBackoff()throws Exception{
        try(RemoteFeature.ConnectedServiceLease owner=quietOwner()){
            String key=identity(87)+":"+generation(87);Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
            long generation=(Long)invoke("attemptGeneration",new Class<?>[0]),before=SystemClock.elapsedRealtime();
            finishAttempt(key,generation,true,false);
            assertTrue(due.get(key)>=before+900_000);assertTrue(due.get(key)<SystemClock.elapsedRealtime()+901_000);
            invoke("invalidateChangedAttempts",new Class<?>[0]);assertFalse("New data to a healthy peer stays immediately due",due.containsKey(key));
            generation=(Long)invoke("attemptGeneration",new Class<?>[0]);
            finishAttempt(key,generation,false,false);
            long failedDue=due.get(key);assertTrue(failedDue>=SystemClock.elapsedRealtime()+29_000);
            for(int i=0;i<10;i++)feature.changed();
            ((ScheduledExecutorService)field("timer")).submit(()->{}).get(5,TimeUnit.SECONDS);
            assertEquals(failedDue,due.get(key).longValue());assertEquals(0,transport.activeCalls.get());
            assertEquals(1,((Map<String,Integer>)field("consecutiveFailures")).get(key).intValue());
            // New data during an authenticated successful duplex snapshot still needs another exchange.
            finishAttempt(key,generation,true,false);
            assertFalse(due.containsKey(key));assertFalse(((Map<?,?>)field("consecutiveFailures")).containsKey(key));
            generation=(Long)invoke("attemptGeneration",new Class<?>[0]);set("foreground",true);before=SystemClock.elapsedRealtime();
            finishAttempt(key,generation,true,false);
            assertTrue(due.get(key)>=before+30_000);assertTrue(due.get(key)<SystemClock.elapsedRealtime()+31_000);
            set("foreground",false);before=SystemClock.elapsedRealtime();
            finishAttempt(key,generation,false,true);
            assertTrue("Pairing/revocation remains fast in background",due.get(key)<before+3_100);
            ((AtomicInteger)field("backgroundWindows")).incrementAndGet();
            try{
                ((Map<?,?>)field("consecutiveFailures")).clear();before=SystemClock.elapsedRealtime();
                finishAttempt(key,generation,false,false);
                assertTrue("A bounded window sharing the service retains its short retry",due.get(key)<before+3_100);
            }finally{((AtomicInteger)field("backgroundWindows")).decrementAndGet();}
            due.put(key,SystemClock.elapsedRealtime()+900_000);
            ((Map<String,Integer>)field("consecutiveFailures")).put(key,6);
            // Synthetic durable revocation, then the production notification path: never carry a
            // previously ACTIVE peer's slow backoff into retained revocation delivery.
            store.getWritableDatabase().execSQL("UPDATE peers SET state='REVOKED' WHERE peer=?",new Object[]{identity(87)});
            store.revoke(identity(87),generation(87));
            assertFalse(due.containsKey(key));assertFalse(((Map<?,?>)field("consecutiveFailures")).containsKey(key));
            finishAttempt(key,generation,false,false);
            assertFalse("A late old ACTIVE failure cannot delay revocation",due.containsKey(key));
        }
    }
    @Test public void dirtyBackgroundFailureBacksOffButNetworkResetKeepsRetryDue()throws Exception{
        try(RemoteFeature.ConnectedServiceLease owner=quietOwner()){
            RemoteStore.Peer peer=store.peer(identity(87),generation(87));String key=keyForTest(peer);
            Set<String> busy=(Set<String>)field("busy");busy.add(key);
            Future<?> attempt=(Future<?>)invoke("schedulePeer",new Class<?>[]{RemoteStore.Peer.class,long.class},peer,System.nanoTime()+TimeUnit.SECONDS.toNanos(10));
            assertNotNull(attempt);assertTrue(transport.activeEntered.await(5,TimeUnit.SECONDS));
            invoke("invalidateChangedAttempts",new Class<?>[0]);release.countDown();attempt.get(5,TimeUnit.SECONDS);until(()->busy.isEmpty());
            Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
            assertTrue("A new source event cannot bypass the failed background attempt",due.get(key)>SystemClock.elapsedRealtime()+28_000);
            long old=(Long)invoke("attemptGeneration",new Class<?>[0]);invoke("invalidateAttempts",new Class<?>[0]);
            finishAttempt(key,old,false,false);
            assertFalse("A late offline failure cannot undo explicit network recovery",due.containsKey(key));
            assertTrue(((Map<?,?>)field("consecutiveFailures")).isEmpty());
        }
    }
    @Test public void backgroundHidingPreservesBackoffAndForegroundResetsIt()throws Exception{
        try(RemoteFeature.ConnectedServiceLease owner=quietOwner()){
            String key=identity(87)+":"+generation(87);Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
            long generation=(Long)invoke("attemptGeneration",new Class<?>[0]);
            finishAttempt(key,generation,false,false);
            long failedDue=due.get(key);
            invoke("requestAutomaticSync",new Class<?>[]{boolean.class},false);
            ((ScheduledExecutorService)field("timer")).submit(()->{}).get(5,TimeUnit.SECONDS);
            assertEquals(failedDue,due.get(key).longValue());assertEquals(0,transport.activeCalls.get());
            set("foreground",true);feature.requestAutomaticSync();
            assertTrue(transport.activeEntered.await(5,TimeUnit.SECONDS));
            assertFalse(((Map<?,?>)field("consecutiveFailures")).containsKey(key));
        }
    }
    @Test public void foregroundPollingStopsWhileHiddenAndRestartsOnce()throws Exception{
        assertNull(field("foregroundPoll"));set("foreground",true);
        invoke("refreshForegroundPolling",new Class<?>[0]);ScheduledFuture<?> first=(ScheduledFuture<?>)field("foregroundPoll");assertNotNull(first);
        set("foreground",false);invoke("refreshForegroundPolling",new Class<?>[0]);
        assertTrue(first.isCancelled());assertNull(field("foregroundPoll"));
        set("foreground",true);invoke("refreshForegroundPolling",new Class<?>[0]);
        ScheduledFuture<?> next=(ScheduledFuture<?>)field("foregroundPoll");assertNotNull(next);assertNotSame(first,next);assertFalse(next.isCancelled());
        invoke("refreshForegroundPolling",new Class<?>[0]);assertTrue(next.isCancelled());assertFalse(((ScheduledFuture<?>)field("foregroundPoll")).isCancelled());
        set("foreground",false);invoke("refreshForegroundPolling",new Class<?>[0]);assertNull(field("foregroundPoll"));
    }
    @Test public void pairingPollsStopAtLastLeaseAndRestartForReplacement()throws Exception{
        // No SQL or transport authority is manufactured: closed synthetic leases only exercise timer ownership.
        // Gate timer execution so the test can inspect ownership before any poll body runs.
        CountDownLatch timerEntered=new CountDownLatch(1),deadlineEntered=new CountDownLatch(1),resume=new CountDownLatch(1);
        ScheduledExecutorService timer=(ScheduledExecutorService)field("timer"),deadline=(ScheduledExecutorService)field("pairingDeadlineTimer");
        Runnable block=()->{try{resume.await();}catch(InterruptedException stopped){Thread.currentThread().interrupt();}};
        timer.execute(()->{timerEntered.countDown();block.run();});deadline.execute(()->{deadlineEntered.countDown();block.run();});
        assertTrue(timerEntered.await(5,TimeUnit.SECONDS));assertTrue(deadlineEntered.await(5,TimeUnit.SECONDS));
        Map<String,PairingOperationLease> owners=(Map<String,PairingOperationLease>)field("pairingLeases");
        PairingOperationLease first=new PairingOperationLease(null,"synthetic",null,null,null,ignored->{});first.close();
        PairingOperationLease replacement=new PairingOperationLease(null,"synthetic",null,null,null,ignored->{});replacement.close();
        try{
            owners.put("test",first);invoke("installPairingTimer",new Class<?>[0]);
            ScheduledFuture<?> oldPoll=(ScheduledFuture<?>)field("pairingPollWake"),oldDeadline=(ScheduledFuture<?>)field("pairingDeadlineWake");
            assertNotNull(oldPoll);assertNotNull(oldDeadline);
            owners.remove("test",first);invoke("stopIdlePairingTimers",new Class<?>[0]);
            assertTrue(oldPoll.isCancelled());assertTrue(oldDeadline.isCancelled());assertFalse((Boolean)field("pairingTimerInstalled"));
            owners.put("test",replacement);invoke("installPairingTimer",new Class<?>[0]);
            ScheduledFuture<?> newPoll=(ScheduledFuture<?>)field("pairingPollWake"),newDeadline=(ScheduledFuture<?>)field("pairingDeadlineWake");
            assertNotSame(oldPoll,newPoll);assertNotSame(oldDeadline,newDeadline);
            owners.remove("test",first);invoke("stopIdlePairingTimers",new Class<?>[0]);
            assertFalse("A stale owner cannot cancel its replacement",newPoll.isCancelled());assertFalse(newDeadline.isCancelled());
            owners.remove("test",replacement);invoke("stopIdlePairingTimers",new Class<?>[0]);
            assertTrue(newPoll.isCancelled());assertTrue(newDeadline.isCancelled());assertNull(field("pairingPollWake"));assertNull(field("pairingDeadlineWake"));
        }finally{owners.clear();invoke("stopIdlePairingTimers",new Class<?>[0]);resume.countDown();}
    }
    @Test public void deviceDataWakeIsContextScopedAndOptOutCancelsItsEffect()throws Exception{
        invoke("observeDeviceData",new Class<?>[0]);invoke("observeDeviceData",new Class<?>[0]);
        DeviceDataSyncWake wake=(DeviceDataSyncWake)field("deviceDataWake");
        Field pending=DeviceDataSyncWake.class.getDeclaredField("pending");pending.setAccessible(true);
        RemoteDeviceData.changed(target);assertNull(pending.get(wake));
        RemoteDeviceData.changed(context);assertNull("No Sub source means no timer",pending.get(wake));
        store.getWritableDatabase().execSQL("UPDATE peers SET local_role='SUB' WHERE peer=?",new Object[]{identity(87)});
        feature.activity.refreshSource();
        RemoteDeviceData.changed(context);Object first=pending.get(wake);assertNotNull(first);
        for(int i=0;i<100;i++)RemoteDeviceData.changed(context);
        assertSame("Repeated source writes keep one bounded wake",first,pending.get(wake));
        assertTrue(feature.setBackgroundSyncEnabled(false));
        int kicks=backgroundKicks.get();long generation=(Long)invoke("attemptGeneration",new Class<?>[0]);
        // Invoke the delivery boundary deterministically; the pure scheduler tests qualify its deadline.
        invoke("synchronizeDeviceData",new Class<?>[0]);
        assertEquals(kicks,backgroundKicks.get());assertEquals(generation,invoke("attemptGeneration",new Class<?>[0]));
        assertEquals(0,transport.activeCalls.get());assertEquals(0,serviceStarts.get());
        wake.close();RemoteDeviceData.changed(context);assertNull(pending.get(wake));
    }
    @Test public void deviceDataRequiresAnActiveSubAndPreservesOfflineBackoff()throws Exception{
        try(RemoteFeature.ConnectedServiceLease owner=quietOwner()){
            String key=identity(87)+":"+generation(87);Map<String,Long> due=(Map<String,Long>)field("nextAttempt");
            long generation=(Long)invoke("attemptGeneration",new Class<?>[0]);
            invoke("synchronizeDeviceData",new Class<?>[0]);
            assertEquals("Dom-only local data cannot request a source exchange",generation,invoke("attemptGeneration",new Class<?>[0]));
            store.getWritableDatabase().execSQL("UPDATE peers SET local_role='SUB' WHERE peer=?",new Object[]{identity(87)});
            finishAttempt(key,generation,false,false);
            long failedDue=due.get(key);invoke("synchronizeDeviceData",new Class<?>[0]);
            ((ScheduledExecutorService)field("timer")).submit(()->{}).get(5,TimeUnit.SECONDS);
            assertEquals(failedDue,due.get(key).longValue());assertEquals(0,transport.activeCalls.get());
            assertEquals(1,((Map<String,Integer>)field("consecutiveFailures")).get(key).intValue());
            generation=(Long)invoke("attemptGeneration",new Class<?>[0]);
            store.getWritableDatabase().execSQL("UPDATE peers SET state='REVOKED' WHERE peer=?",new Object[]{identity(87)});
            invoke("synchronizeDeviceData",new Class<?>[0]);assertEquals(generation,invoke("attemptGeneration",new Class<?>[0]));
        }
    }
    @Test public void sourceObserversDoNotCrossContextsAndRetiredObserversCannotWake()throws Exception{
        AtomicInteger signals=new AtomicInteger();
        AutoCloseable observer=RemoteDeviceData.observe(context,signals::incrementAndGet);
        try{
            RemoteDeviceData.changed(target);assertEquals(0,signals.get());
            RemoteDeviceData.changed(context);assertEquals(1,signals.get());
            try(AutoCloseable broken=RemoteDeviceData.observe(context,()->{throw new IllegalStateException("synthetic");})){
                RemoteDeviceData.changed(context);assertEquals(2,signals.get());
            }
        }finally{observer.close();}
        RemoteDeviceData.changed(context);assertEquals(2,signals.get());
        store.getWritableDatabase().execSQL("UPDATE peers SET local_role='SUB' WHERE peer=?",new Object[]{identity(87)});
        feature.activity.refreshSource();
        invoke("observeDeviceData",new Class<?>[0]);RemoteDeviceData.changed(context);
        DeviceDataSyncWake wake=(DeviceDataSyncWake)field("deviceDataWake");
        Field pending=DeviceDataSyncWake.class.getDeclaredField("pending");pending.setAccessible(true);assertNotNull(pending.get(wake));
        set("stopped",true);wake.close();RemoteDeviceData.changed(context);assertNull(pending.get(wake));
        invoke("synchronizeDeviceData",new Class<?>[0]);assertEquals(0,transport.activeCalls.get());assertEquals(0,backgroundKicks.get());
    }
    @Test public void selectedAppActivityPersistsOnceAndQueuesTheExistingSourceWake()throws Exception{
        CountDownLatch entered=new CountDownLatch(1),resume=new CountDownLatch(1);
        ((ScheduledExecutorService)field("timer")).execute(()->{entered.countDown();try{resume.await();}catch(InterruptedException stopped){Thread.currentThread().interrupt();}});
        assertTrue(entered.await(5,TimeUnit.SECONDS));
        try{
        store.getWritableDatabase().execSQL("DELETE FROM peers WHERE peer<>?",new Object[]{identity(87)});
        store.getWritableDatabase().execSQL("UPDATE peers SET local_role='SUB' WHERE peer=?",new Object[]{identity(87)});
        feature.activity.refreshSource();
        long at=System.currentTimeMillis()+1;
        feature.activity.foreground("com.example.home","com.example.selected",true,at);
        Field workerField=RemoteActivityRepository.class.getDeclaredField("worker");workerField.setAccessible(true);
        ExecutorService source=(ExecutorService)workerField.get(feature.activity);source.submit(()->{}).get(5,TimeUnit.SECONDS);
        try(android.database.Cursor rows=store.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM activity_source",null)){
            assertTrue(rows.moveToFirst());assertEquals(1,rows.getInt(0));
        }
        DeviceDataSyncWake wake=(DeviceDataSyncWake)field("deviceDataWake");
        Field pending=DeviceDataSyncWake.class.getDeclaredField("pending");pending.setAccessible(true);assertNotNull(pending.get(wake));
        feature.activity.foreground("com.example.selected","com.example.selected",true,at+1);
        feature.activity.foreground("com.example.selected","com.example.unselected",false,at+2);
        source.submit(()->{}).get(5,TimeUnit.SECONDS);
        try(android.database.Cursor rows=store.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM activity_source",null)){
            assertTrue(rows.moveToFirst());assertEquals(1,rows.getInt(0));
        }
        assertEquals(1,store.published(identity(87),generation(87),RemoteProtocol.Stream.EVENTS).size());
        }finally{resume.countDown();}
    }
    @Test public void recordedUsageAndStatsWakeButRejectedUsageAndTelemetryReadsDoNot()throws Exception{
        // Own both history stores. Never let synthetic accounting modify the application's retained history.
        com.subhub.app.stats.DailyStatsStore originalStats=com.subhub.app.stats.DailyStatsStore.get(target);
        com.subhub.app.stats.DailyAppUsageStore originalUsage=com.subhub.app.stats.DailyAppUsageStore.get(target);
        com.subhub.app.stats.DailyStatsStore.awaitWrites();
        Constructor<com.subhub.app.stats.DailyStatsStore> constructor=com.subhub.app.stats.DailyStatsStore.class.getDeclaredConstructor(Context.class,String.class);
        constructor.setAccessible(true);
        com.subhub.app.stats.DailyStatsStore ownedStats=constructor.newInstance(context,prefix+"stats-db");
        com.subhub.app.stats.DailyAppUsageStore ownedUsage=new com.subhub.app.stats.DailyAppUsageStore(context,prefix+"usage-db");
        Field statsField=com.subhub.app.stats.DailyStatsStore.class.getDeclaredField("instance");statsField.setAccessible(true);
        Field usageField=com.subhub.app.stats.DailyAppUsageStore.class.getDeclaredField("instance");usageField.setAccessible(true);
        synchronized(com.subhub.app.stats.DailyStatsStore.class){statsField.set(null,ownedStats);}
        synchronized(com.subhub.app.stats.DailyAppUsageStore.class){usageField.set(null,ownedUsage);}
        Field sessionLockField=com.subhub.app.stats.StatsRepository.class.getDeclaredField("SESSION_LOCK");sessionLockField.setAccessible(true);
        Object sessionLock=sessionLockField.get(null);Map<Field,Object> sessionState=new LinkedHashMap<>();
        Field deviceStateField=com.subhub.app.stats.StatsRepository.class.getDeclaredField("DEVICE_STATE");deviceStateField.setAccessible(true);
        Object deviceState=deviceStateField.get(null);
        Field seenField=com.subhub.app.stats.StatsRepository.class.getDeclaredField("SEEN_TRACK_IDS");seenField.setAccessible(true);
        Set<Integer> seen;
        synchronized(sessionLock){
            for(String name:List.of("startedAt","blocks","stamp","identity","admittedIdentity")){
                Field field=deviceState.getClass().getDeclaredField(name);field.setAccessible(true);sessionState.put(field,field.get(deviceState));
            }
            seen=new HashSet<>((Set<Integer>)seenField.get(null));
        }
        AtomicInteger signals=new AtomicInteger();
        try(AutoCloseable observer=RemoteDeviceData.observe(context,signals::incrementAndGet)){
            com.subhub.app.appmode.AppTimerManager timers=new com.subhub.app.appmode.AppTimerManager(context);
            String selected="com.example.selected";Set<String> scope=Set.of(selected);long now=System.currentTimeMillis();
            timers.recordUsage(selected,5_000,scope,now);assertEquals(0,signals.get());
            context.getSharedPreferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME,0).edit()
                .putBoolean(com.subhub.app.appmode.AppTimerManager.KEY_PER_APP_ENABLED,true).commit();
            timers.recordUsage("com.example.other",5_000,scope,now);timers.recordUsage(selected,0,scope,now);
            assertEquals(0,signals.get());timers.recordUsage(selected,5_000,scope,now);
            assertEquals(1,signals.get());assertEquals(5_000,timers.snapshot(selected,now).appUsedMillis);
            context.getSharedPreferences(com.subhub.app.security.SubFeaturePolicy.STORE,0).edit().putBoolean("limits",false).commit();
            timers.recordUsage(selected,5_000,scope,now);assertEquals(1,signals.get());
            context.getSharedPreferences(com.subhub.app.security.SubFeaturePolicy.STORE,0).edit().putBoolean("limits",true).commit();
            com.subhub.app.stats.StatsRepository stats=new com.subhub.app.stats.StatsRepository(context);
            stats.recordRequestTributeReceipt("synthetic-source",1,"EUR",null);assertEquals(2,signals.get());
            stats.recordRequestTributeReceipt("synthetic-source",1,"EUR",null);assertEquals(2,signals.get());
            store.getWritableDatabase().execSQL("UPDATE peers SET local_role='SUB' WHERE peer=?",new Object[]{identity(87)});
            RemoteTelemetry telemetry=new RemoteTelemetry(context,store);RemoteStore.Peer peer=store.peer(identity(87),generation(87));
            telemetry.prepare(peer);telemetry.prepare(peer);new com.subhub.app.stats.StatsRepository(context).load();
            assertEquals("Projection and read reconciliation must not feed their own source wake",2,signals.get());
        }finally{
            try{com.subhub.app.stats.DailyStatsStore.awaitWrites();ownedUsage.flush();}
            finally{
                synchronized(sessionLock){
                    for(Map.Entry<Field,Object> entry:sessionState.entrySet())entry.getKey().set(deviceState,entry.getValue());
                    Set<Integer> actual=(Set<Integer>)seenField.get(null);actual.clear();actual.addAll(seen);
                }
                synchronized(com.subhub.app.stats.DailyStatsStore.class){statsField.set(null,originalStats);}
                synchronized(com.subhub.app.stats.DailyAppUsageStore.class){usageField.set(null,originalUsage);}
                try{ownedStats.close();}
                finally{try{ownedUsage.close();}
                    finally{try{assertTrue(target.deleteDatabase(prefix+"stats-db"));}
                        finally{assertTrue(target.deleteDatabase(prefix+"usage-db"));}}}
            }
        }
        assertSame(originalStats,com.subhub.app.stats.DailyStatsStore.get(target));
        assertSame(originalUsage,com.subhub.app.stats.DailyAppUsageStore.get(target));
    }
    private static String keyForTest(RemoteStore.Peer peer){return peer.identity+":"+peer.generation;}
    @After public void cleanup()throws Exception{
        release.countDown();
        if(feature!=null){if(leases!=null)leases.decrementAndGet();feature.shutdownForTest();}
        else if(store!=null)store.close();
        if(feature!=null){
            for(String name:List.of("timer","acceptor","operations","incomingSessions","sessions","pairingDeadlineTimer")){
                ExecutorService worker=(ExecutorService)field(name);assertTrue(name+" must shut down",worker.isShutdown());assertTrue(name+" must terminate",worker.awaitTermination(10,TimeUnit.SECONDS));
            }
            Field activityWorker=RemoteActivityRepository.class.getDeclaredField("worker");activityWorker.setAccessible(true);
            ExecutorService reader=(ExecutorService)activityWorker.get(feature.activity);assertTrue(reader.isShutdown());assertTrue(reader.awaitTermination(10,TimeUnit.SECONDS));
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        if(prefix!=null){assertTrue(target.deleteDatabase(prefix+"db"));for(String name:preferenceNames)target.getSharedPreferences(prefix+name,0).edit().clear().commit();}
        if(wrappingAlias!=null){assertTrue(wrappingAlias.startsWith("subhub.test.scheduling."));java.security.KeyStore keys=java.security.KeyStore.getInstance("AndroidKeyStore");keys.load(null);if(keys.containsAlias(wrappingAlias))keys.deleteEntry(wrappingAlias);}
        if(context!=null){Field ready=com.subhub.app.configuration.LegacyPackMigration.class.getDeclaredField("READY");ready.setAccessible(true);synchronized(com.subhub.app.configuration.LegacyPackMigration.class){((Set<?>)ready.get(null)).remove(context.getFilesDir().getAbsoluteFile());}}
        if(directory!=null&&directory.exists()){
            java.nio.file.Path root=directory.getCanonicalFile().toPath();assertTrue(root.startsWith(target.getCacheDir().getCanonicalFile().toPath()));
            try(java.util.stream.Stream<java.nio.file.Path> paths=java.nio.file.Files.walk(root)){
                for(java.nio.file.Path path:(Iterable<java.nio.file.Path>)paths.sorted(Comparator.reverseOrder())::iterator){assertFalse(java.nio.file.Files.isSymbolicLink(path));assertTrue(path.toRealPath().startsWith(root));java.nio.file.Files.delete(path);}
            }
        }
    }
}
