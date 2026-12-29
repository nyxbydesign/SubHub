package com.subhub.app.remote;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.SharedPreferences;
import com.subhub.app.appmode.AppFeatureScopes;
import com.subhub.app.points.PointsShopIconPeer;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@RunWith(AndroidJUnit4.class)
public class RemoteSessionAndroidTest {
    private final Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
    private String domName,subName,generation;
    private File root;
    private RemoteStore dom,sub;
    private PeerTransport dt,st;
    private FixtureHooks dh,sh;
    private ExecutorService server;
    private WireTrace wireTrace;
    private Object phaseOverride, activityOverride;

    @Before public void setup() throws Exception {
        domName="session-dom-"+UUID.randomUUID();subName="session-sub-"+UUID.randomUUID();
        dom=new RemoteStore(context,domName);sub=new RemoteStore(context,subName);
        dt=IrohPeerTransport.open(context,seed(),new String[0],10_000);
        st=IrohPeerTransport.open(context,seed(),new String[0],10_000);
        PairingInvite invite=PairingInvite.create(dt.localIdentity(),dt.inviteRoute(),1000);generation=invite.id;
        TimedPairingFixture.activeDom(dom, invite, st.localIdentity(), "Sub");
        TimedPairingFixture.activeSub(sub, invite, st.localIdentity(), "Dom");
        root=new File(context.getCacheDir(),"remote-session-"+UUID.randomUUID());
        dh=new FixtureHooks(dom,new RemoteAssets(new File(root,"dom")));
        sh=new FixtureHooks(sub,new RemoteAssets(new File(root,"sub")));
        server=Executors.newSingleThreadExecutor();
    }
    @After public void cleanup() throws Exception {
        server.shutdownNow();dt.close();st.close();server.awaitTermination(5,TimeUnit.SECONDS);
        dom.close();sub.close();context.deleteDatabase(domName);context.deleteDatabase(subName);
        if(root.getCanonicalPath().startsWith(context.getCacheDir().getCanonicalPath()+File.separator)) {
            try(java.util.stream.Stream<java.nio.file.Path> paths=Files.walk(root.toPath())) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {try{Files.delete(path);}catch(IOException error){throw new RuntimeException(error);}});
            }
        }
    }

    @Test public void activeSyncUsesCurrentRouteWithoutWaitingForInvitation() throws Exception {
        String route = dt.syncRoute();
        sub.setRoute(dt.localIdentity(), generation, "retained fixture route");
        PeerTransport activeSource = new PeerTransport() {
            @Override public String localIdentity() { return dt.localIdentity(); }
            @Override public String inviteRoute() { throw new AssertionError("Active sync must not wait for invitation readiness"); }
            @Override public String syncRoute() { return route; }
            @Override public Connection connect(String identity, String address, long timeout) throws IOException {
                return dt.connect(identity, address, timeout);
            }
            @Override public Connection accept(long timeout) throws IOException { return dt.accept(timeout); }
            @Override public void close() { /* The fixture owns the underlying transport. */ }
        };
        RemoteSession responder = new RemoteSession(sub, st, sh);
        Future<Void> served = server.submit(() -> {
            try (PeerTransport.Connection connection = st.accept(10_000)) {
                JSONObject hello = RemoteProtocol.read(connection.input());
                assertEquals(route, hello.getString("route"));
                responder.incoming(connection, hello, System.nanoTime() + TimeUnit.SECONDS.toNanos(15));
            }
            return null;
        });
        try (PeerTransport.Connection connection = activeSource.connect(st.localIdentity(), st.inviteRoute(), 10_000)) {
            new RemoteSession(dom, activeSource, dh).outgoing(connection,
                    dom.peer(st.localIdentity(), generation), System.nanoTime() + TimeUnit.SECONDS.toNanos(15));
            served.get(15, TimeUnit.SECONDS);
        }
        assertEquals(route, sub.peer(dt.localIdentity(), generation).route);
    }

    @Test public void backgroundSubCanInitiateBidirectionalAcknowledgedExchange() throws Exception {
        dom.publish(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired",new JSONObject().put("revision",1),false,1000);
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",42),false,1000);
        exchange(false,false);
        assertEquals(42,dom.mirrored(st.localIdentity(),generation,RemoteProtocol.Stream.STATS,"summary").getInt("count"));
        assertEquals(1,sub.mirrored(dt.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired").getInt("revision"));
        assertTrue(dom.nextBatch(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION).changes.isEmpty());
        assertTrue(sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.STATS).changes.isEmpty());
        assertTrue(dom.peer(st.localIdentity(),generation).lastSyncedAt>0);
        assertTrue(sub.peer(dt.localIdentity(),generation).lastSyncedAt>0);
    }

    @Test public void gagNegotiationInvalidatesSnapshotBeforeChangingMetadata() throws Exception {
        GagContractFields.Capability off = GagContractFields.Capability.NONE;
        GagContractFields.Capability on = GagContractFields.Capability.PAIR_OPTIONS;
        RemoteStore.Peer owner = sub.peer(dt.localIdentity(), generation);
        List<GagContractFields.Capability> before = new java.util.ArrayList<>();
        sh.beforeGagChange = () -> {
            assertTrue(Thread.holdsLock(sub));
            before.add(GagContractFields.capability(sub, owner));
        };

        dh.gag = sh.gag = true;
        exchange(true, false);
        assertEquals(on, GagContractFields.capability(sub, owner));
        exchange(false, false);
        assertEquals(List.of(off), before);

        dh.gag = false;
        exchange(false, false);
        assertEquals(off, GagContractFields.capability(sub, owner));
        assertEquals(List.of(off, on), before);
    }

    @Test public void controlsFollowAppliedCoreBeforeHistoricalAndAssetBacklogForEitherInitiator() throws Exception {
        dh.controls=sh.controls=true;
        dom.publish(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired",new JSONObject().put("revision",1),false,1);
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.RUNTIME,"current",new JSONObject().put("running",true),false,1);
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.STATS,"history",new JSONObject().put("count",42),false,1);
        dh.beforeControls=()->{
            assertTrue(dh.events.contains("received_RUNTIME"));
            assertTrue(dom.mirrored(st.localIdentity(),generation,RemoteProtocol.Stream.RUNTIME,"current").optBoolean("running"));
            assertNull(dom.mirrored(st.localIdentity(),generation,RemoteProtocol.Stream.STATS,"history"));
        };
        sh.beforeControls=()->{assertTrue(sh.events.contains("received_CONFIGURATION"));assertEquals(1,sub.mirrored(dt.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired").optInt("revision"));};
        exchange(true,false);
        assertEquals(1,dh.controlCalls);assertEquals(1,sh.controlCalls);
        assertFalse(dh.events.contains("assets"));
        assertFalse(sh.events.contains("assets"));
        assertEquals(42,dom.mirrored(st.localIdentity(),generation,RemoteProtocol.Stream.STATS,"history").getInt("count"));
        dh.beforeControls=()->{};dh.events.clear();sh.events.clear();
        exchange(false,false);
        assertEquals(2,dh.controlCalls);assertEquals(2,sh.controlCalls);
        assertFalse(dh.events.contains("assets"));
        assertFalse(sh.events.contains("assets"));
    }

    @Test public void boundedSessionWireBenchmarkReportsVirtualRttWithoutSleeping() throws Exception { wireBenchmark(true); }
    @Test public void legacySessionWireBenchmarkReportsVirtualRttWithoutSleeping() throws Exception { wireBenchmark(false); }

    @Test public void featureSectionReferencesWorkInBothDirectionsForEitherInitiatorAndIdleSendsNone() throws Exception {
        dh.controls=sh.controls=true;
        JSONObject before=sectionConfiguration();seedSectionBasis(before);
        int revision=0;
        for(boolean initiator:new boolean[]{true,false}) {
            JSONObject next=new JSONObject(before.toString());
            next.getJSONObject("contract").getJSONObject("sections").getJSONObject("limits").put("app_timer_per_app_enabled",initiator);
            JSONObject command=new JSONObject().put("id","section-command-"+(++revision)).put("base",revision-1).put("revision",revision).put("configuration",next);
            dom.publish(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired",command,false,revision+1000);
            sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.BASELINE,"active",next,false,revision+1000);
            wireTrace=new WireTrace();dh.trace=sh.trace=wireTrace;
            exchange(initiator,false);
            assertEquals(2,wireTrace.sectionBatches);assertEquals(0,wireTrace.sectionFallbacks);
            assertEquals(RemoteProtocol.canonical(command),RemoteProtocol.canonical(sub.mirrored(dt.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired")));
            assertEquals(RemoteProtocol.canonical(next),RemoteProtocol.canonical(dom.mirrored(st.localIdentity(),generation,RemoteProtocol.Stream.BASELINE,"active")));
            assertTrue(dom.nextBatch(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION).changes.isEmpty());
            assertTrue(sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.BASELINE).changes.isEmpty());
            System.out.println("WIRE_SECTION_SESSION initiatorDom="+initiator+" wireBytes="+wireTrace.bytes+" sectionBatches="+wireTrace.sectionBatches+" fallbackRoundTrips=0");
            wireTrace=new WireTrace();dh.trace=sh.trace=wireTrace;exchange(initiator,false);
            assertEquals(0,wireTrace.sectionBatches);assertEquals(0,wireTrace.sectionFallbacks);assertEquals(0,wireTrace.dataBatches);
            before=next;
        }
    }

    @Test public void staleSectionBasisFallsBackOnceBeforeCompleteAcknowledgement() throws Exception {
        dh.controls=sh.controls=true;
        JSONObject before=sectionConfiguration();seedSectionBasis(before);
        JSONObject desired=new JSONObject(before.toString());
        desired.getJSONObject("contract").getJSONObject("sections").getJSONObject("limits").put("app_timer_per_app_enabled",true);
        JSONObject changedBasis=new JSONObject(before.toString());
        changedBasis.getJSONObject("contract").getJSONObject("sections").getJSONObject("censor").put("fixture_changed",true);
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.BASELINE,"active",changedBasis,false,2000);
        JSONObject command=new JSONObject().put("id","stale-section-command").put("base",0).put("revision",1).put("configuration",desired);
        dom.publish(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired",command,false,2000);
        wireTrace=new WireTrace();dh.trace=sh.trace=wireTrace;exchange(true,false);
        assertEquals(1,wireTrace.sectionFallbacks);
        assertEquals(RemoteProtocol.canonical(command),RemoteProtocol.canonical(sub.mirrored(dt.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired")));
        assertTrue(dom.nextBatch(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION).changes.isEmpty());
        System.out.println("WIRE_SECTION_FALLBACK wireBytes="+wireTrace.bytes+" fallbackRequests="+wireTrace.sectionFallbacks);
    }

    private void seedSectionBasis(JSONObject doc)throws Exception {
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.BASELINE,"active",doc,false,1000);
        RemoteProtocol.Batch baseline=sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.BASELINE);
        sub.acknowledge(dt.localIdentity(),dom.receive(st.localIdentity(),baseline));
        JSONObject command=new JSONObject().put("id","initial-sections").put("base",0).put("revision",0).put("configuration",doc);
        dom.publish(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired",command,false,1000);
        RemoteProtocol.Batch desired=dom.nextBatch(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION);
        dom.acknowledge(st.localIdentity(),sub.receive(dt.localIdentity(),desired));
    }

    private JSONObject sectionConfiguration()throws Exception {
        JSONObject sections=new JSONObject();
        for(String section:com.subhub.app.configuration.ConfigurationSchema.SECTIONS)
            sections.put(section,com.subhub.app.configuration.ConfigurationSettingCatalog.defaults(section));
        JSONObject metadata=RemoteConfiguration.currentMetadata("00000000-0000-4000-8000-000000000001",
                "00000000-0000-4000-8000-000000000002","Synthetic section transfer",1,1);
        return RemoteConfiguration.fromSections(metadata,sections,new org.json.JSONArray(),
                new JSONObject().put("all",false).put("packages",new org.json.JSONArray()).put("allowances",new JSONObject()),
                new JSONObject().put("duration",-1).put("minimum",3600000).put("maximum",86400000).put("hidden",false));
    }

    private void wireBenchmark(boolean priority) throws Exception {
        dh.controls=sh.controls=true;
        for(String scenario:new String[]{"idle","runtime","contract_media"}) {
            if(!scenario.equals("idle"))sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.RUNTIME,"live",new JSONObject().put("running",true).put("remaining",1800),false,1);
            if(scenario.equals("contract_media")) {
                byte[] bytes=new byte[4*RemoteAssets.CHUNK_BYTES];new Random(2026).nextBytes(bytes);
                String hash=RemoteProtocol.sha256(bytes);dh.assets.reserve(hash,bytes.length);
                for(int offset=0;offset<bytes.length;offset+=RemoteAssets.CHUNK_BYTES)
                    dh.assets.append(hash,offset,java.util.Arrays.copyOfRange(bytes,offset,offset+RemoteAssets.CHUNK_BYTES));
                dh.assets.finish(hash);
                sh.beforeControls=()->assertTrue(sh.assets.isComplete(hash));
                dom.publish(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"fixture",new JSONObject().put("hash",hash).put("length",bytes.length),false,1);
                sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.BASELINE,"active",new JSONObject().put("revision",1),false,1);
                for(int i=0;i<130;i++)sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.DAILY,"day"+i,new JSONObject().put("duration",100+i),false,1);
            }
            wireTrace=new WireTrace();dh.trace=sh.trace=wireTrace;
            exchange(true,false,true,priority);
            assertTrue(wireTrace.controlsAt>0);assertTrue(wireTrace.bytes>0);
            if(scenario.equals("idle"))assertEquals(priority?11:15,wireTrace.frames);
            assertTrue(wireTrace.frames<200);assertTrue(wireTrace.bytes<1024*1024);
            for(int rtt:new int[]{50,150,300})System.out.println("WIRE_SESSION "+wireTrace.report(scenario,rtt,priority));
        }
    }

    @Test public void legacyPhasePlanRetainsDuplexOrdering() throws Exception {
        dh.controls=sh.controls=true;
        exchange(true,false,true,false);
        assertTrue(dh.events.indexOf("assets")<dh.events.indexOf("controls"));
        assertTrue(sh.events.indexOf("assets")<sh.events.indexOf("controls"));
        dh.events.clear();sh.events.clear();exchange(false,false,true,false);
        assertTrue(dh.events.indexOf("assets")<dh.events.indexOf("controls"));
        assertTrue(sh.events.indexOf("assets")<sh.events.indexOf("controls"));
    }

    @Test public void malformedPhasePlanCannotEnterApplicationExchange() throws Exception {
        dh.controls=sh.controls=true;
        dom.publish(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired",new JSONObject().put("revision",1),false,1);
        dh.foregroundPresence = true;
        for(Object value:new Object[]{0,"1",true}) {
            phaseOverride=value;
            assertThrows(IOException.class,()->exchange(true,false));
            assertEquals(0,dh.controlCalls);assertEquals(0,sh.controlCalls);
            assertNull(sub.mirrored(dt.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"desired"));
            assertEquals(0, PeerPresence.read(sub, sub.peer(dt.localIdentity(), generation)).lastOnlineAt);
        }
        phaseOverride=null;
        assertFalse(dom.nextBatch(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION).changes.isEmpty());
    }

    @Test public void appIconsBothNewNegotiateForEitherConnectionInitiator() throws Exception {
        dh.iconVersion=1;sh.iconVersion=1;
        String own=context.getPackageName();
        JSONObject catalog=new JSONObject().put("schema",1).put("package",own).put("label","Own fixture app");
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.APP_CATALOG,own,catalog,false,1000);
        com.subhub.app.remote.icons.AppIconCache domCache=new com.subhub.app.remote.icons.AppIconCache(new File(root,"icons-dom"));
        com.subhub.app.remote.icons.AppIconCache subCache=new com.subhub.app.remote.icons.AppIconCache(new File(root,"icons-sub"));
        FixtureIconAuthority domAuthority=new FixtureIconAuthority(dom,own),subAuthority=new FixtureIconAuthority(sub,own);
        com.subhub.app.remote.icons.AndroidAppIconSource source=new com.subhub.app.remote.icons.AndroidAppIconSource(context,subAuthority);
        RemoteStore.Peer subPeer=sub.peer(dt.localIdentity(),generation);
        byte[] expected=source.rasterize(subPeer,own);assertNotNull(expected);
        dh.realIcons=new com.subhub.app.remote.icons.AppIconExchange(domAuthority,(peer,name)->{throw new AssertionError("Dom must not rasterize");},domCache);
        sh.realIcons=new com.subhub.app.remote.icons.AppIconExchange(subAuthority,source,subCache);
        dh.beforeIcons=()->{
            assertTrue(domAuthority.mirrored(dom.peer(st.localIdentity(),generation),own));
            if(domCache.snapshot().identity(st.localIdentity(),generation,own)==null)
                domCache.publishReferences(Collections.singletonList(new com.subhub.app.util.RemoteAppIcon(st.localIdentity(),generation,own,null)));
        };
        exchange(true,false);
        com.subhub.app.util.RemoteAppIcon received=domCache.snapshot().identity(st.localIdentity(),generation,own);
        assertNotNull(received);assertNotNull(received.descriptor);assertEquals(RemoteProtocol.sha256(expected),received.descriptor.sha256);
        byte[] transferred=domCache.load(received);assertArrayEquals(expected,transferred);received.validatePng(transferred);
        assertEquals(0,dh.iconResumeOffset);assertTrue(sh.iconChunks>0);assertEquals(1,dh.iconsAck);
        android.graphics.Bitmap wanted=android.graphics.BitmapFactory.decodeByteArray(expected,0,expected.length),actual=android.graphics.BitmapFactory.decodeByteArray(transferred,0,transferred.length);
        try{
            assertNotNull(wanted);assertNotNull(actual);assertEquals(128,actual.getWidth());assertEquals(128,actual.getHeight());
            if(!wanted.sameAs(actual)){
                File evidence=new File(context.getCacheDir(),"remote-icon-failure-"+UUID.randomUUID());assertTrue(evidence.mkdirs());
                Files.write(new File(evidence,"expected.png").toPath(),expected);Files.write(new File(evidence,"received.png").toPath(),transferred);
                fail("Decoded pixels differ; retained "+evidence.getAbsolutePath());
            }
        }finally{if(wanted!=null)wanted.recycle();if(actual!=null)actual.recycle();}
        dh.iconResumeOffset=-1;sh.iconChunks=0;dh.iconsAck=0;
        exchange(false,false);
        assertEquals(received,domCache.snapshot().identity(st.localIdentity(),generation,own));
        assertArrayEquals(expected,domCache.load(received));assertEquals(expected.length,dh.iconResumeOffset);assertEquals(0,sh.iconChunks);assertEquals(1,dh.iconsAck);
        assertEquals(1,dom.mirror(st.localIdentity(),generation,RemoteProtocol.Stream.APP_CATALOG).size());
        assertEquals(1,sub.published(dt.localIdentity(),generation,RemoteProtocol.Stream.APP_CATALOG).size());
        assertEquals(RemoteProtocol.canonical(catalog),RemoteProtocol.canonical(dom.mirrored(st.localIdentity(),generation,RemoteProtocol.Stream.APP_CATALOG,own)));
        assertTrue(sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.APP_CATALOG).changes.isEmpty());
        assertEquals(2,dh.iconCalls);assertEquals(2,sh.iconCalls);
        assertTrue(dom.peer(st.localIdentity(),generation).lastSyncedAt>0);
        assertTrue(sub.peer(dt.localIdentity(),generation).lastSyncedAt>0);
    }
    @Test public void appIconsNewDomOldSubSkipsPhaseAndStillAcknowledgesData() throws Exception {
        dh.iconVersion=1;sh.iconVersion=0;
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",19),false,1000);
        exchange(true,false);exchange(false,false);
        assertEquals(0,dh.iconCalls);assertEquals(0,sh.iconCalls);
        assertEquals(19,dom.mirrored(st.localIdentity(),generation,RemoteProtocol.Stream.STATS,"summary").getInt("count"));
        assertTrue(sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.STATS).changes.isEmpty());
    }
    @Test public void appIconsOldDomNewSubSkipsPhaseForEitherConnectionInitiator() throws Exception {
        dh.iconVersion=0;sh.iconVersion=1;
        exchange(true,false);exchange(false,false);
        assertEquals(0,dh.iconCalls);assertEquals(0,sh.iconCalls);
        assertTrue(dom.peer(st.localIdentity(),generation).lastSyncedAt>0);
        assertTrue(sub.peer(dt.localIdentity(),generation).lastSyncedAt>0);
    }

    @Test public void foregroundPresenceUsesAuthenticatedWireAndBackgroundKeepsTransportSeparate() throws Exception {
        dh.foregroundPresence=true;sh.foregroundPresence=true;
        wireTrace = new WireTrace();
        exchange(false,false);
        RemoteStore.Peer domPeer=sub.peer(dt.localIdentity(),generation),subPeer=dom.peer(st.localIdentity(),generation);
        assertTrue(PeerPresence.read(sub,domPeer).online);assertTrue(PeerPresence.read(dom,subPeer).online);
        assertEquals("One piggybacked observation in each direction", 2, wireTrace.presenceFrames);
        long seen=PeerPresence.read(sub,domPeer).lastOnlineAt;
        dh.foregroundPresence=false;sh.foregroundPresence=false;
        exchange(true,false);
        assertFalse(PeerPresence.read(sub,domPeer).online);assertFalse(PeerPresence.read(dom,subPeer).online);
        assertEquals(seen,PeerPresence.read(sub,domPeer).lastOnlineAt);
        assertTrue(sub.lastContactAt(domPeer)>=seen);
        assertEquals(4, wireTrace.presenceFrames);
    }

    @Test public void optedInBackgroundUsesExistingFramesAndKeepsDataIdle() throws Exception {
        dh.foregroundPresence = true;
        dh.backgroundSync = true;
        sh.foregroundPresence = false;
        sh.backgroundSync = false;
        wireTrace = new WireTrace();
        exchange(false, false);
        RemoteStore.Peer peer = sub.peer(dt.localIdentity(), generation);
        long seen = PeerPresence.read(sub, peer).lastOnlineAt;
        assertEquals(PeerPresence.Status.ONLINE, PeerPresence.read(sub, peer).status);
        assertEquals(2, wireTrace.presenceFrames);
        dh.foregroundPresence = false;
        dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "active",
                new JSONObject().put("revision", 2), false, 1);
        exchange(true, false);
        assertEquals(2, sub.mirrored(peer.identity, generation, RemoteProtocol.Stream.CONFIGURATION, "active").getInt("revision"));
        assertEquals(PeerPresence.Status.IDLE, PeerPresence.read(sub, peer).status);
        assertEquals(seen, PeerPresence.read(sub, peer).lastOnlineAt);
        assertEquals(4, wireTrace.presenceFrames);
        // Expire the local lease without waiting, then let an ordinary empty exchange renew it.
        String presenceKey = "foreground_presence_v1";
        JSONObject expired = new JSONObject(sub.metadata(peer.identity, generation, presenceKey, ""));
        sub.putMetadata(peer.identity, generation, presenceKey, expired.put("receivedElapsed", -1).toString());
        assertEquals(PeerPresence.Status.OFFLINE, PeerPresence.read(sub, peer).status);
        exchange(false, false);
        assertEquals(PeerPresence.Status.IDLE, PeerPresence.read(sub, peer).status);
        assertEquals(seen, PeerPresence.read(sub, peer).lastOnlineAt);
        assertEquals(6, wireTrace.presenceFrames);
        dh.onPrepare = () -> dh.backgroundSync = false;
        exchange(true, false);
        assertEquals(PeerPresence.Status.OFFLINE, PeerPresence.read(sub, peer).status);
        assertEquals(seen, PeerPresence.read(sub, peer).lastOnlineAt);
        assertEquals("The changed preference rides one existing checkpoint", 9, wireTrace.presenceFrames);
    }

    @Test public void lateForegroundUsesTheNextExistingCheckpoint() throws Exception {
        dh.foregroundPresence = false;
        sh.foregroundPresence = false;
        dh.onPrepare = () -> dh.foregroundPresence = true;
        wireTrace = new WireTrace();
        exchange(true, false);
        assertTrue(PeerPresence.read(sub, sub.peer(dt.localIdentity(), generation)).online);
        assertFalse(PeerPresence.read(dom, dom.peer(st.localIdentity(), generation)).online);
        assertEquals("Two handshake observations and the changed foreground checkpoint", 3,
                wireTrace.presenceFrames);
    }

    @Test public void contractCheckpointStillRecordsContactWhenLaterCompletionFails() throws Exception {
        String identity=dt.localIdentity();long completed=System.currentTimeMillis()-12*60*60_000L;
        sub.synced(identity,generation,completed);
        dom.publish(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"active",new JSONObject().put("revision",1),false,1);
        wireTrace = new WireTrace();
        sh.failComplete=true;long started=System.currentTimeMillis();
        sh.beforeReceived = () -> {
            PeerPresence.Observation received = PeerPresence.read(sub, sub.peer(identity, generation));
            assertTrue("Online before the checkpoint or optional phases", received.online);
            assertTrue(received.lastOnlineAt >= started);
        };
        assertThrows(IOException.class,()->exchange(false,false));
        RemoteStore.Peer peer=sub.peer(identity,generation);long contact=sub.lastContactAt(peer);
        assertEquals(completed,peer.lastSyncedAt);assertTrue(contact>=started);
        assertTrue(Long.parseLong(sub.metadata(identity,generation,"confirmed_CONFIGURATION","0"))>=started);
        assertEquals(1,sub.mirrored(identity,generation,RemoteProtocol.Stream.CONFIGURATION,"active").getInt("revision"));
        assertTrue(dom.nextBatch(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION).changes.isEmpty());
        PeerPresence.Observation seen = PeerPresence.read(sub, peer);
        assertTrue(seen.online);
        assertTrue(seen.lastOnlineAt >= started);
        assertEquals(1, sh.presenceReceipts);
        sh.beforeReceived = () -> {};
        sh.failComplete=false;exchange(false,false);
        assertTrue(sub.peer(identity,generation).lastSyncedAt>=started);
        assertEquals(1,sub.mirror(identity,generation,RemoteProtocol.Stream.CONFIGURATION).size());
        assertEquals("An empty exchange leaves Last seen alone", seen.lastOnlineAt, PeerPresence.read(sub, peer).lastOnlineAt);
        assertEquals(1, sh.presenceReceipts);
        assertEquals("Data presence needs no presence metadata", 0, wireTrace.presenceFrames);
    }

    @Test public void timestampOnlyLegacyRuntimeSampleStillAcknowledgesWithoutPresence() throws Exception {
        String identity = st.localIdentity();
        var stream = RemoteProtocol.Stream.RUNTIME;
        var original = new RemoteProtocol.Change(1, "current",
                new JSONObject().put("observedAt", 1000).put("running", true).toString(), false, 1000);
        var timestampOnly = new RemoteProtocol.Change(2, "current",
                new JSONObject().put("observedAt", 1001).put("running", true).toString(), false, 1001);
        var first = new RemoteProtocol.Batch(generation, stream, 0, 1, List.of(original));
        var second = new RemoteProtocol.Batch(generation, stream, 1, 2, List.of(timestampOnly));
        assertTrue(dom.receiveBatch(identity, first).acceptedData);
        var receipt = dom.receiveBatch(identity, second);
        assertFalse(receipt.acceptedData);
        assertEquals(2, receipt.ack.through);
        assertEquals(1001, dom.mirrored(identity, generation, stream, "current").getLong("observedAt"));
    }

    @Test public void floatingContractNumbersKeepTheirAcknowledgementDigest() throws Exception {
        JSONObject document=new JSONObject().put("whole",1.0f).put("negativeZero",-0.0).put("fraction",0.2f).put("large",Long.MAX_VALUE);
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.BASELINE,"active",document,false,1);
        exchange(false,false);assertTrue(sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.BASELINE).changes.isEmpty());
        JSONObject received=dom.mirrored(st.localIdentity(),generation,RemoteProtocol.Stream.BASELINE,"active");
        assertEquals(1,received.getInt("whole"));assertEquals(0.2,received.getDouble("fraction"),0.00001);assertEquals(Long.MAX_VALUE,received.getLong("large"));
    }

    @Test public void disconnectAfterCommitBeforeAckReplaysWithoutDuplicatingData() throws Exception {
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",7),false,1000);
        assertThrows(IOException.class, () -> exchange(false,true));
        assertEquals(0,sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.STATS).after);
        assertEquals(1,dom.mirror(st.localIdentity(),generation,RemoteProtocol.Stream.STATS).size());
        RemoteStore.Peer peer = dom.peer(st.localIdentity(), generation);
        long seen = PeerPresence.read(dom, peer).lastOnlineAt;
        assertTrue(seen > 0);
        assertEquals(1, dh.presenceReceipts);
        exchange(false,false);
        assertEquals(seen, PeerPresence.read(dom, peer).lastOnlineAt);
        assertEquals(1, dh.presenceReceipts);
        assertEquals(1,dom.mirror(st.localIdentity(),generation,RemoteProtocol.Stream.STATS).size());
        assertEquals(7,dom.mirrored(st.localIdentity(),generation,RemoteProtocol.Stream.STATS,"summary").getInt("count"));
        assertTrue(sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.STATS).changes.isEmpty());
    }

    @Test public void idleInteractiveUsesBoundedCheckpoints() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        wireTrace = new WireTrace();
        exchange(true, false);
        assertEquals(0, wireTrace.dataBatches);
        assertEquals(7, wireTrace.frames);
        assertTrue("Idle sync control frames should fit in 1400 application bytes", wireTrace.bytes < 1400);
        System.out.println("PAIR_SYNC_IDLE frames=" + wireTrace.frames + " bytes=" + wireTrace.bytes);
    }

    @Test public void settledPairSendsNoRowsUntilEitherPeerChanges() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        String domId = dt.localIdentity();
        String subId = st.localIdentity();
        RemoteProtocol.Stream configuration = RemoteProtocol.Stream.CONFIGURATION;
        RemoteProtocol.Stream runtime = RemoteProtocol.Stream.RUNTIME;
        String fixture = "wire-fixture";
        JSONObject unchanged = new JSONObject().put("armed", true).put("observedAt", 1000);
        long sequence = sub.publish(domId, generation, runtime, "current", unchanged, false, 1000);
        dom.publish(subId, generation, configuration, fixture, new JSONObject().put("value", 1), false, 1000);
        assertFalse(exchange(true, false));
        assertFalse(dom.hasPendingBatch(subId, generation, configuration));
        assertFalse(sub.hasPendingBatch(domId, generation, runtime));

        for (int attempt = 0; attempt < 4; attempt++) {
            long sampledAt = 2000L + attempt * 1000;
            unchanged.put("observedAt", sampledAt);
            assertEquals(sequence, sub.publish(domId, generation, runtime, "current", unchanged, false, sampledAt));
            boolean domInitiates = attempt % 2 == 0;
            wireTrace = new WireTrace();
            long started = System.nanoTime();
            assertFalse("A settled pairing must not request a continuation", exchange(domInitiates, false));
            assertEquals(0, wireTrace.dataBatches);
            assertFalse(dh.bulkRequested);
            assertTrue("Expect an observed, bounded checkpoint", wireTrace.bytes > 0 && wireTrace.bytes < 1400);
            android.util.Log.i("PeerWireFixture", "PAIR_SYNC_SETTLED " + new JSONObject()
                    .put("initiator", domInitiates ? "dom" : "sub").put("sample", attempt + 1)
                    .put("frames", wireTrace.frames).put("bytes", wireTrace.bytes)
                    .put("dataBatches", wireTrace.dataBatches)
                    .put("elapsedMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)));
        }

        dom.publish(subId, generation, configuration, fixture, new JSONObject().put("value", 2), false, 6000);
        sub.publish(domId, generation, runtime, "current",
                new JSONObject().put("armed", false).put("observedAt", 6000), false, 6000);
        wireTrace = new WireTrace();
        long started = System.nanoTime();
        assertFalse(exchange(false, false));
        assertEquals(2, wireTrace.dataBatches);
        assertTrue(wireTrace.streams.containsAll(List.of(configuration.name(), runtime.name())));
        assertEquals(2, sub.mirrored(domId, generation, configuration, fixture).getInt("value"));
        assertFalse(dom.mirrored(subId, generation, runtime, "current").getBoolean("armed"));
        assertFalse(dom.hasPendingBatch(subId, generation, configuration));
        assertFalse(sub.hasPendingBatch(domId, generation, runtime));
        android.util.Log.i("PeerWireFixture", "PAIR_SYNC_BIDIRECTIONAL_EDIT " + new JSONObject().put("frames", wireTrace.frames)
                .put("dataBatches", wireTrace.dataBatches).put("bytes", wireTrace.bytes)
                .put("elapsedMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)));
    }

    @Test public void diagnosticsQueueTracksOnlyUnacknowledgedRowsForActivePairing() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        String authority = dt.localIdentity();
        String scope = authority + ":" + generation;
        String taskScope = authority + "_" + generation;
        sub.publish(authority, generation, RemoteProtocol.Stream.RUNTIME, "live", new JSONObject().put("running", true), false, 1);
        sub.publish(authority, generation, RemoteProtocol.Stream.DAILY, "d1", new JSONObject().put("duration", 1), false, 1);
        sub.publish(authority, generation, RemoteProtocol.Stream.DAILY, "d2", new JSONObject().put("duration", 2), false, 2);
        assertEquals(List.of(new RemoteStore.SyncQueue(scope, taskScope, 0, 1, 2)), sub.syncQueues(RemoteProtocol.Role.SUB));
        assertTrue(sub.syncQueues(RemoteProtocol.Role.DOM).isEmpty());

        exchange(true, false);
        RemoteStore.SyncQueue observed = sub.syncQueues(RemoteProtocol.Role.SUB).get(0);
        assertEquals(scope, observed.scope());
        assertEquals(0, observed.pendingInteractiveRows());
        assertEquals(2, observed.pendingHistoryRows());
        assertTrue(observed.lastSyncAt() > 0);

        RemoteProtocol.Batch history = sub.nextBatch(authority, generation, RemoteProtocol.Stream.DAILY);
        sub.acknowledge(authority, dom.receive(st.localIdentity(), history));
        assertEquals(List.of(new RemoteStore.SyncQueue(scope, taskScope, observed.lastSyncAt(), 0, 0)), sub.syncQueues(RemoteProtocol.Role.SUB));
        sub.revoke(authority, generation);
        assertTrue(sub.syncQueues(RemoteProtocol.Role.SUB).isEmpty());
    }

    @Test public void stalledBulkDoesNotDelayEitherSubAndResumesFromCheckpoint() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.controls = sh.controls = true;
        byte[] chunk = new byte[RemoteAssets.CHUNK_BYTES];
        new Random(31).nextBytes(chunk);
        byte[] data = new byte[chunk.length * 9];
        for (int i = 0; i < 9; i++) System.arraycopy(chunk, 0, data, i * chunk.length, chunk.length);
        String hash = RemoteProtocol.sha256(data);
        dh.assets.reserve(hash, data.length);
        for (int i = 0; i < 9; i++) dh.assets.append(hash, i * (long) chunk.length, chunk);
        dh.assets.finish(hash);
        dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "fixture",
                new JSONObject().put("hash", hash).put("length", data.length), false, 1);
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.STATS, "history", new JSONObject().put("count", 42), false, 1);

        exchange(true, false);
        assertTrue(dh.bulkRequested);
        assertFalse(sh.startsReady);
        assertNull(dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.STATS, "history"));
        assertEquals(0, sh.assets.offset(hash));

        var stalled = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        ExecutorService bulk = Executors.newFixedThreadPool(2);
        String otherDb = "session-sibling-" + UUID.randomUUID();
        try (PeerTransport other = IrohPeerTransport.open(context, seed(), new String[0], 10_000);
                RemoteStore sibling = new RemoteStore(context, otherDb)) {
            PairingInvite invite = PairingInvite.create(dt.localIdentity(), dt.inviteRoute(), 1000);
            TimedPairingFixture.activeDom(dom, invite, other.localIdentity(), "Second Sub");
            TimedPairingFixture.activeSub(sibling, invite, other.localIdentity(), "Dom");
            FixtureHooks siblingHooks = new FixtureHooks(sibling, new RemoteAssets(new File(root, "sibling")));
            siblingHooks.splitLanes = true;
            String siblingId = invite.id;
            FixtureHooks heldBulkHooks = new FixtureHooks(sub, sh.assets);
            heldBulkHooks.splitLanes = true;
            heldBulkHooks.onPrepareBulk = () -> {
                stalled.countDown();
                try { assertTrue(release.await(15, TimeUnit.SECONDS)); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new AssertionError(stopped); }
            };
            WireTrace transfer = new WireTrace();
            Future<Boolean> first = beginBulk(bulk, heldBulkHooks, dt, st, transfer);
            assertTrue(stalled.await(5, TimeUnit.SECONDS));
            try {
                dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "fresh",
                        new JSONObject().put("revision", 2), false, 2);
                dom.publish(other.localIdentity(), siblingId, RemoteProtocol.Stream.CONFIGURATION, "fresh",
                        new JSONObject().put("revision", 3), false, 2);
                exchange(false, false);
                Future<?> served = server.submit(() -> {
                    try (PeerTransport.Connection connection = other.accept(5_000)) {
                        JSONObject hello = RemoteProtocol.read(connection.input());
                        new RemoteSession(sibling, other, siblingHooks).incoming(connection, hello,
                                System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
                    }
                    return null;
                });
                try (PeerTransport.Connection connection = dt.connect(other.localIdentity(), other.inviteRoute(), 5_000)) {
                    new RemoteSession(dom, dt, dh).outgoing(connection, dom.peer(other.localIdentity(), siblingId),
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
                    served.get(10, TimeUnit.SECONDS);
                }
                assertEquals(2, sub.mirrored(dt.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "fresh").getInt("revision"));
                assertEquals(3, sibling.mirrored(dt.localIdentity(), siblingId, RemoteProtocol.Stream.CONFIGURATION, "fresh").getInt("revision"));
                assertNull(sibling.mirrored(dt.localIdentity(), siblingId, RemoteProtocol.Stream.CONFIGURATION, "fixture"));
                assertFalse(first.isDone());
            } finally { release.countDown(); }
            assertTrue(first.get(15, TimeUnit.SECONDS));
            assertEquals(8L * chunk.length, sh.assets.offset(hash));
            assertEquals(42, dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.STATS, "history").getInt("count"));
            assertFalse(beginBulk(bulk, sh, dt, st, transfer).get(15, TimeUnit.SECONDS));
            assertEquals(3, transfer.assetAcks);
            System.out.println("PAIR_SYNC_MEDIA frames=" + transfer.frames + " bytes=" + transfer.bytes
                    + " contractChunkReceipts=" + transfer.assetAcks);
            assertTrue(sh.assets.isComplete(hash));
            assertEquals(hash, RemoteAssets.digest(sh.assets.finish(hash)));
            exchange(true, false);
            assertTrue(sh.startsReady);
        } finally {
            release.countDown();
            bulk.shutdownNow();
            bulk.awaitTermination(5, TimeUnit.SECONDS);
            context.deleteDatabase(otherDb);
        }
    }

    @Test public void separatedMediaCompletesWhileHistoryIsHeld() throws Exception {
        dh.separateMedia = sh.separateMedia = true;
        dh.splitLanes = sh.splitLanes = true;
        dh.controls = sh.controls = true;
        String hash = queueHistoryAndContractAsset(41);
        exchange(true, false);
        assertSeparatedBulkRequested();
        assertFalse("Start must wait for its configuration asset", sh.startsReady);
        assertFalse(sh.assets.isComplete(hash));

        FixtureHooks historyDom = new FixtureHooks(dom, dh.assets);
        FixtureHooks historySub = new FixtureHooks(sub, sh.assets);
        historyDom.splitLanes = historySub.splitLanes = true;
        historyDom.separateMedia = historySub.separateMedia = true;
        CountDownLatch held = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        historyDom.onPrepareBulk = historySub.onPrepareBulk = () -> holdLane(held, release);
        WireTrace historyTrace = new WireTrace();
        WireTrace mediaTrace = new WireTrace();
        ExecutorService workers = Executors.newFixedThreadPool(4);
        try {
            Future<Boolean> history = beginBulk(workers, historyDom, historySub, dt, st,
                    historyTrace, RemoteSession.BulkLane.HISTORY);
            assertTrue("The history socket never reached the hold", held.await(10, TimeUnit.SECONDS));
            assertFalse(beginBulk(workers, dh, sh, dt, st, mediaTrace, RemoteSession.BulkLane.MEDIA)
                    .get(15, TimeUnit.SECONDS));
            assertTrue("Media must finish before the history hold is released", sh.assets.isComplete(hash));
            assertEquals(hash, RemoteAssets.digest(sh.assets.finish(hash)));
            assertNull(dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.STATS, "history-41"));
            assertFalse(history.isDone());
            assertEquals(0, mediaTrace.dataBatches);
            assertTrue(mediaTrace.assetAcks > 0);

            release.countDown();
            assertFalse(history.get(15, TimeUnit.SECONDS));
            assertHistoryAcknowledged(41);
            assertEquals(0, historyTrace.assetAcks);
            exchange(false, false);
            assertTrue("Start can proceed after its configuration asset arrives", sh.startsReady);
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void separatedHistoryCompletesWhileMediaIsHeld() throws Exception {
        dh.separateMedia = sh.separateMedia = true;
        dh.splitLanes = sh.splitLanes = true;
        String hash = queueHistoryAndContractAsset(42);
        exchange(false, false);
        assertSeparatedBulkRequested();

        FixtureHooks mediaDom = new FixtureHooks(dom, dh.assets);
        FixtureHooks mediaSub = new FixtureHooks(sub, sh.assets);
        mediaDom.splitLanes = mediaSub.splitLanes = true;
        mediaDom.separateMedia = mediaSub.separateMedia = true;
        CountDownLatch held = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        mediaDom.onMediaPhase = mediaSub.onMediaPhase = () -> holdLane(held, release);
        WireTrace mediaTrace = new WireTrace();
        WireTrace historyTrace = new WireTrace();
        ExecutorService workers = Executors.newFixedThreadPool(4);
        try {
            Future<Boolean> media = beginBulk(workers, mediaDom, mediaSub, dt, st,
                    mediaTrace, RemoteSession.BulkLane.MEDIA);
            assertTrue("The media socket never reached the hold", held.await(10, TimeUnit.SECONDS));
            assertFalse(beginBulk(workers, dh, sh, dt, st, historyTrace, RemoteSession.BulkLane.HISTORY)
                    .get(15, TimeUnit.SECONDS));
            assertHistoryAcknowledged(42);
            assertFalse(sh.assets.isComplete(hash));
            assertFalse(media.isDone());
            assertEquals(0, historyTrace.assetAcks);

            release.countDown();
            assertFalse(media.get(15, TimeUnit.SECONDS));
            assertTrue(sh.assets.isComplete(hash));
            assertEquals(hash, RemoteAssets.digest(sh.assets.finish(hash)));
            assertEquals(0, mediaTrace.dataBatches);
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void mixedMediaLaneVersionsKeepCombinedBulkForEitherInteractiveInitiator() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            for (boolean domUpgraded : new boolean[]{true, false}) {
                dh.separateMedia = domUpgraded;
                sh.separateMedia = !domUpgraded;
                int sample = domUpgraded ? 43 : 44;
                String hash = queueHistoryAndContractAsset(sample);
                for (boolean domInitiates : new boolean[]{true, false}) {
                    dh.bulkRequested = dh.mediaRequested = false;
                    wireTrace = new WireTrace();
                    exchange(domInitiates, false);
                    assertEquals(domInitiates == domUpgraded, wireTrace.separateMediaOffer);
                    assertFalse(wireTrace.separateMediaReply);
                    assertFalse(RemoteSession.separateMediaNegotiated(dom, dom.peer(st.localIdentity(), generation)));
                    assertFalse(RemoteSession.separateMediaNegotiated(sub, sub.peer(dt.localIdentity(), generation)));
                    assertTrue("Mixed peer must schedule RC4 combined bulk", dh.bulkRequested);
                    assertFalse("Mixed peer must not schedule an independent media socket", dh.mediaRequested);
                }
                WireTrace combined = new WireTrace();
                assertFalse(beginBulk(workers, sh, dt, st, combined).get(15, TimeUnit.SECONDS));
                assertHistoryAcknowledged(sample);
                assertEquals(hash, RemoteAssets.digest(sh.assets.finish(hash)));
                assertTrue(combined.streams.contains(RemoteProtocol.Stream.STATS.name()));
                assertTrue(combined.assetAcks > 0);
            }
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void syncBlocksPreserveReceiptsAndPrioritizeExtraTimeDuringIndependentBulk() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.separateMedia = sh.separateMedia = true;
        dh.syncBlocks = sh.syncBlocks = true;
        dh.interactiveActions = sh.interactiveActions = true;
        dh.controls = sh.controls = true;
        assertFalse(exchange(true, false));

        FixtureHooks historyDom = new FixtureHooks(dom, dh.assets), historySub = new FixtureHooks(sub, sh.assets);
        FixtureHooks mediaDom = new FixtureHooks(dom, dh.assets), mediaSub = new FixtureHooks(sub, sh.assets);
        for (FixtureHooks hook : List.of(historyDom, historySub, mediaDom, mediaSub)) {
            hook.splitLanes = hook.separateMedia = hook.syncBlocks = true;
        }
        CountDownLatch historyHeld = new CountDownLatch(2), mediaHeld = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        historyDom.onPrepareBulk = historySub.onPrepareBulk = () -> holdLane(historyHeld, release);
        mediaDom.onMediaPhase = mediaSub.onMediaPhase = () -> holdLane(mediaHeld, release);
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.STATS, "history-51",
                new JSONObject().put("count", 51), false, 51);
        var plainHistory = new ByteArrayOutputStream();
        RemoteProtocol.writeBulkBatch(plainHistory,
                sub.nextBatch(dt.localIdentity(), generation, RemoteProtocol.Stream.STATS).json());

        ExecutorService workers = Executors.newFixedThreadPool(4);
        try {
            WireTrace historyTrace = new WireTrace(), mediaTrace = new WireTrace();
            Future<Boolean> history = beginBulk(workers, historyDom, historySub, dt, st, historyTrace,
                    RemoteSession.BulkLane.HISTORY);
            assertTrue("History did not enter its hold", historyHeld.await(10, TimeUnit.SECONDS));
            Future<Boolean> media = beginBulk(workers, mediaDom, mediaSub, dt, st, mediaTrace,
                    RemoteSession.BulkLane.MEDIA);
            assertTrue("Media did not enter its hold", mediaHeld.await(10, TimeUnit.SECONDS));

            dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "desired",
                    new JSONObject().put("revision", 51), false, 51);
            var plainSettings = new ByteArrayOutputStream();
            RemoteProtocol.write(plainSettings,
                    dom.nextBatch(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION).json());
            wireTrace = new WireTrace();
            long updateStart = System.nanoTime();
            assertFalse(exchange(false, false));
            long heldUpdateMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - updateStart);
            assertTrue(wireTrace.syncBlockOffer);
            assertTrue(wireTrace.syncBlockReply);
            assertEquals(List.of("CONFIGURATION"), wireTrace.compactStreams);
            assertTrue(wireTrace.compactBytes < plainSettings.size());
            assertEquals(51, sub.mirrored(dt.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION,
                    "desired").getInt("revision"));
            assertFalse(dom.hasPendingBatch(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION));
            assertPhaseOrder(wireTrace, "fixture_controls", "extra_time_complete_ack",
                    "fixture_tasks_block", "fixture_points_block", "fixture_journal_block");
            assertFalse(history.isDone());
            assertFalse(media.isDone());

            release.countDown();
            assertFalse(history.get(15, TimeUnit.SECONDS));
            assertFalse(media.get(15, TimeUnit.SECONDS));
            assertHistoryAcknowledged(51);
            assertTrue(historyTrace.syncBlockOffer);
            assertTrue(historyTrace.syncBlockReply);
            assertEquals(List.of("STATS"), historyTrace.compactStreams);
            assertTrue(historyTrace.compactBytes < plainHistory.size());
            assertFalse(mediaTrace.syncBlockOffer || mediaTrace.syncBlockReply);
            assertTrue(mediaTrace.compactStreams.isEmpty());
            System.out.printf("Local held-bulk Updates wall time %d ms; application frames and bytes "
                            + "Updates %d/%d, History %d/%d, Media %d/%d; compact versus standard record bytes "
                            + "Settings %d/%d, History %d/%d%n",
                    heldUpdateMillis, wireTrace.frames, wireTrace.bytes, historyTrace.frames, historyTrace.bytes,
                    mediaTrace.frames, mediaTrace.bytes, wireTrace.compactBytes, plainSettings.size(),
                    historyTrace.compactBytes, plainHistory.size());

            int revision = 51;
            for (boolean domUpgraded : new boolean[]{true, false}) {
                dh.syncBlocks = domUpgraded;
                sh.syncBlocks = !domUpgraded;
                for (boolean domInitiates : new boolean[]{true, false}) {
                    revision++;
                    dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "desired",
                            new JSONObject().put("revision", revision), false, revision);
                    wireTrace = new WireTrace();
                    assertFalse(exchange(domInitiates, false));
                    assertEquals(domUpgraded == domInitiates, wireTrace.syncBlockOffer);
                    assertFalse(wireTrace.syncBlockReply);
                    assertTrue(wireTrace.compactStreams.isEmpty());
                    assertPhaseOrder(wireTrace, "fixture_controls", "fixture_tasks", "fixture_points",
                            "extra_time_complete_ack", "fixture_journal");
                    assertEquals(revision, sub.mirrored(dt.localIdentity(), generation,
                            RemoteProtocol.Stream.CONFIGURATION, "desired").getInt("revision"));
                }
                sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.STATS, "history-" + revision,
                        new JSONObject().put("count", revision), false, revision);
                WireTrace mixed = new WireTrace();
                assertFalse(beginBulk(workers, dh, sh, dt, st, mixed, RemoteSession.BulkLane.HISTORY)
                        .get(15, TimeUnit.SECONDS));
                assertHistoryAcknowledged(revision);
                assertEquals(domUpgraded, mixed.syncBlockOffer);
                assertFalse(mixed.syncBlockReply);
                assertTrue(mixed.compactStreams.isEmpty());
            }

            dh.syncBlocks = sh.syncBlocks = true;
            queueHistoryAndContractAsset(96);
            wireTrace = new WireTrace();
            assertFalse(exchange(true, false));
            assertFalse(dh.startsReady);
            assertFalse(sh.startsReady);
            assertFalse(wireTrace.actionFrames.contains("extra_time_status"));
            assertPhaseOrder(wireTrace, "fixture_controls", "fixture_tasks_block", "fixture_points_block");
        } finally {
            wireTrace = null;
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static void assertPhaseOrder(WireTrace trace, String... phases) {
        int previous = -1;
        for (String phase : phases) {
            int position = trace.actionFrames.indexOf(phase);
            assertTrue(trace.actionFrames.toString(), position > previous);
            previous = position;
        }
    }

    private String queueHistoryAndContractAsset(int sample) throws Exception {
        byte[] asset = new byte[1024];
        new Random(sample).nextBytes(asset);
        String hash = RemoteProtocol.sha256(asset);
        dh.assets.reserve(hash, asset.length);
        dh.assets.append(hash, 0, asset);
        dh.assets.finish(hash);
        dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "fixture",
                new JSONObject().put("hash", hash).put("length", asset.length), false, sample);
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.STATS, "history-" + sample,
                new JSONObject().put("count", sample), false, sample);
        return hash;
    }

    private void assertSeparatedBulkRequested() {
        assertTrue(RemoteSession.separateMediaNegotiated(dom, dom.peer(st.localIdentity(), generation)));
        assertTrue(RemoteSession.separateMediaNegotiated(sub, sub.peer(dt.localIdentity(), generation)));
        assertTrue("The Dom should schedule queued history", dh.bulkRequested);
        assertTrue("The Dom should separately schedule the missing configuration asset", dh.mediaRequested);
    }

    private void assertHistoryAcknowledged(int sample) throws Exception {
        assertEquals(sample, dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.STATS,
                "history-" + sample).getInt("count"));
        assertFalse("The Sub should durably mark the row acknowledged",
                sub.hasPendingBatch(dt.localIdentity(), generation, RemoteProtocol.Stream.STATS));
    }

    private static void holdLane(CountDownLatch held, CountDownLatch release) {
        held.countDown();
        try {
            assertTrue("Fixture did not release the held lane", release.await(25, TimeUnit.SECONDS));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new AssertionError(stopped);
        }
    }

    @Test public void moreIconsRequeueBulkWithoutAnInteractiveExchange() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.iconVersion = sh.iconVersion = 1;
        dh.iconProgress = true;
        dh.moreBulk = () -> dh.iconCalls == 1;
        ExecutorService bulk = Executors.newFixedThreadPool(2);
        try {
            assertTrue(beginBulk(bulk, sh, dt, st, new WireTrace()).get(15, TimeUnit.SECONDS));
            assertFalse(beginBulk(bulk, sh, dt, st, new WireTrace()).get(15, TimeUnit.SECONDS));
            assertEquals(2, dh.iconCalls);
            assertEquals(2, sh.iconCalls);
            assertEquals(0, dom.peer(st.localIdentity(), generation).lastSyncedAt);
        } finally {
            bulk.shutdownNow();
            bulk.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test public void iconDemandWithoutBulkProgressDoesNotContinue() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.iconVersion = sh.iconVersion = 1;
        dh.moreBulk = () -> true;
        ExecutorService bulk = Executors.newFixedThreadPool(2);
        try {
            assertFalse(beginBulk(bulk, sh, dt, st, new WireTrace()).get(15, TimeUnit.SECONDS));
            assertEquals(1, dh.iconCalls);
            assertEquals(1, sh.iconCalls);
            assertEquals(0, dom.peer(st.localIdentity(), generation).lastSyncedAt);
        } finally {
            bulk.shutdownNow();
            bulk.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test public void pointsShopPreviewsUseBulkOnlyForNegotiatedMissingCatalogs() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.pointsFixture = sh.pointsFixture = true;
        dh.shopIconHead = "a".repeat(64);
        dh.shopIcons = true;
        ExecutorService bulk = Executors.newFixedThreadPool(2);
        try {
            assertFalse(exchange(true, false)); // New Dom and old Sub.
            assertFalse(dh.bulkRequested);
            assertFalse(beginBulk(bulk, sh, dt, st, new WireTrace()).get(15, TimeUnit.SECONDS));
            assertEquals(0, dh.shopIconCalls);
            assertEquals(0, sh.shopIconCalls);

            dh.shopIcons = false;
            sh.shopIcons = true;
            sh.shopIconHead = "b".repeat(64);
            assertFalse(exchange(false, false)); // Old Dom and new Sub with stale cached previews.
            assertEquals("", sh.shopIconHead);
            assertFalse(dh.bulkRequested);
            assertFalse(beginBulk(bulk, sh, dt, st, new WireTrace()).get(15, TimeUnit.SECONDS));
            assertEquals(0, dh.shopIconCalls);
            assertEquals(0, sh.shopIconCalls);

            dh.shopIcons = true;
            assertFalse(exchange(false, false));
            assertTrue(dh.bulkRequested);
            assertEquals(0, dh.shopIconCalls);
            assertEquals(0, sh.shopIconCalls);
            assertFalse(beginBulk(bulk, sh, dt, st, new WireTrace()).get(15, TimeUnit.SECONDS));
            assertEquals(1, dh.shopIconCalls);
            assertEquals(1, sh.shopIconCalls);

            sh.shopIconHead = dh.shopIconHead;
            dh.bulkRequested = false;
            assertFalse(exchange(true, false));
            assertFalse(dh.bulkRequested);
            assertFalse(beginBulk(bulk, sh, dt, st, new WireTrace()).get(15, TimeUnit.SECONDS));
            assertEquals(1, dh.shopIconCalls);
            assertEquals(1, sh.shopIconCalls);
        } finally {
            bulk.shutdownNow();
            bulk.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test public void replacementShopPreviewCommitsBeforeBulkHistoryCanExhaustItsBudget() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.pointsFixture = sh.pointsFixture = true;
        dh.shopIcons = sh.shopIcons = true;
        dh.realShopIcons = sh.realShopIcons = context;
        dh.shopIconCheckpoints = sh.shopIconCheckpoints = true;
        SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        String domIcons = st.localIdentity() + ":" + generation + ":DOM:shop_icons";
        String subIcons = dt.localIdentity() + ":" + generation + ":SUB:shop_icons";
        assertFalse(points.contains(domIcons));
        assertFalse(points.contains(subIcons));
        String item = UUID.randomUUID().toString();
        // Two still, opaque 420 px WebP tiles. The real receiver validates and decodes them.
        String original = "UklGRioAAABXRUJQVlA4TB0AAAAvo8FoAAcQ/Y/+BwQkSf//hxH9z/jPf/7zn//fAwA=";
        String replacement = "UklGRioAAABXRUJQVlA4TB0AAAAvo8FoAAcQ0f/+BwQkSf//hxH9z/jPf/7zn//fAwA=";
        String oldCatalog = packedShopPreview(item, original);
        String newCatalog = packedShopPreview(item, replacement);
        ExecutorService bulk = Executors.newFixedThreadPool(2);
        try {
            for (boolean domFirst : new boolean[]{false, true}) {
                for (boolean subFirst : new boolean[]{false, true}) {
                    dh.shopIconsFirst = domFirst;
                    sh.shopIconsFirst = subFirst;
                    assertTrue(points.edit().putString(domIcons, newCatalog).putString(subIcons, oldCatalog).commit());
                    dh.bulkRequested = false;
                    assertFalse(exchange(true, false));
                    assertTrue(dh.bulkRequested);

                    // Fail at history entry with the same exception the exhausted session would raise.
                    // Let both peers reach history before closing their transports.
                    CountDownLatch receiverAtHistory = new CountDownLatch(1);
                    CountDownLatch senderAtHistory = new CountDownLatch(1);
                    sh.onPrepareBulk = () -> {
                        receiverAtHistory.countDown();
                        assertTrue(senderAtHistory.await(5, TimeUnit.SECONDS));
                        throw new SocketTimeoutException("Fixture bulk history exhausted its budget");
                    };
                    dh.onPrepareBulk = () -> {
                        senderAtHistory.countDown();
                        assertTrue(receiverAtHistory.await(5, TimeUnit.SECONDS));
                        throw new SocketTimeoutException("Fixture bulk history exhausted its budget");
                    };
                    WireTrace trace = new WireTrace();
                    Future<Boolean> transfer = beginBulk(bulk, sh, dt, st, trace);
                    Throwable failure = assertThrows(ExecutionException.class,
                            () -> transfer.get(15, TimeUnit.SECONDS)).getCause();
                    assertEquals(SocketTimeoutException.class, failure.getClass());
                    assertEquals("Fixture bulk history exhausted its budget", failure.getMessage());
                    boolean previewFirst = domFirst && subFirst;
                    assertEquals(Boolean.valueOf(domFirst), trace.shopIconsFirstOffer);
                    assertEquals(Boolean.valueOf(previewFirst), trace.shopIconsFirstReply);
                    assertEquals(previewFirst ? newCatalog : oldCatalog, points.getString(subIcons, ""));
                }
            }
        } finally {
            bulk.shutdownNow();
            bulk.awaitTermination(5, TimeUnit.SECONDS);
            assertTrue(points.edit().remove(domIcons).remove(subIcons).commit());
        }
    }

    @Test public void shopPreviewsResumeByDigestWhileMixedPeersKeepLegacyMediaPages() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.separateMedia = sh.separateMedia = true;
        dh.pointsFixture = sh.pointsFixture = true;
        dh.shopIcons = sh.shopIcons = true;
        dh.realShopIcons = sh.realShopIcons = context;
        dh.shopIconCheckpoints = sh.shopIconCheckpoints = true;
        String old = "UklGRioAAABXRUJQVlA4TB0AAAAvo8FoAAcQ/Y/+BwQkSf//hxH9z/jPf/7zn//fAwA=";
        String changed = "UklGRioAAABXRUJQVlA4TB0AAAAvo8FoAAcQ0f/+BwQkSf//hxH9z/jPf/7zn//fAwA=";
        String packed = packedShopPreviews(Map.of(UUID.randomUUID().toString(), old,
                UUID.randomUUID().toString(), changed));
        SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        String domIcons = st.localIdentity() + ":" + generation + ":DOM:shop_icons";
        String subIcons = dt.localIdentity() + ":" + generation + ":SUB:shop_icons";
        assertFalse(points.contains(domIcons));
        assertFalse(points.contains(subIcons));
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CountDownLatch savedFirst = new CountDownLatch(1);
        SharedPreferences.OnSharedPreferenceChangeListener observer = (store, key) -> {
            if (subIcons.equals(key) && store.contains(key)) savedFirst.countDown();
        };
        points.registerOnSharedPreferenceChangeListener(observer);
        try {
            assertTrue(points.edit().putString(domIcons, packed).commit());
            assertFalse(exchange(false, false));
            assertTrue(dh.mediaRequested);
            assertEquals(0, dh.shopIconCalls);

            WireTrace first = new WireTrace();
            first.corruptSecondShopImage = true;
            Future<Boolean> interrupted = beginBulk(workers, dh, sh, dt, st, first,
                    RemoteSession.BulkLane.MEDIA);
            Throwable failure = assertThrows(ExecutionException.class,
                    () -> interrupted.get(15, TimeUnit.SECONDS)).getCause();
            assertTrue(String.valueOf(failure), failure instanceof IOException);
            assertTrue(first.corruptedShopImage);
            assertTrue("The verified prefix did not commit after the interruption", savedFirst.await(5,
                    TimeUnit.SECONDS));
            assertEquals(2, first.shopImageFrames);
            assertEquals(0, first.shopPageFrames);
            JSONObject initial = new JSONObject(points.getString(subIcons, "").substring(65)).getJSONObject("images");
            assertEquals(1, initial.length());

            WireTrace retry = new WireTrace();
            assertFalse(beginBulk(workers, dh, sh, dt, st, retry, RemoteSession.BulkLane.MEDIA)
                    .get(15, TimeUnit.SECONDS));
            assertEquals(1, retry.shopImageFrames);
            assertEquals(0, retry.shopPageFrames);
            assertEquals(packed.substring(0, 64), points.getString(subIcons, "").substring(0, 64));
            JSONObject expected = new JSONObject(packed.substring(65)).getJSONObject("images");
            assertEquals(expected.length(), retry.shopWanted.size() + initial.length());
            assertFalse(initial.has(retry.shopWanted.get(0)));
            assertEquals(RemoteProtocol.canonical(expected), RemoteProtocol.canonical(
                    new JSONObject(points.getString(subIcons, "").substring(65)).getJSONObject("images")));

            for (boolean domUpgraded : new boolean[]{true, false}) {
                dh.shopIconCheckpoints = domUpgraded;
                sh.shopIconCheckpoints = !domUpgraded;
                assertTrue(points.edit().remove(subIcons).commit());
                WireTrace legacy = new WireTrace();
                assertFalse(beginBulk(workers, dh, sh, dt, st, legacy, RemoteSession.BulkLane.MEDIA)
                        .get(15, TimeUnit.SECONDS));
                assertEquals(packed.substring(0, 64), points.getString(subIcons, "").substring(0, 64));
                assertEquals(1, legacy.shopPageFrames);
                assertEquals(0, legacy.shopImageFrames);
            }
        } finally {
            points.unregisterOnSharedPreferenceChangeListener(observer);
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(points.edit().remove(domIcons).remove(subIcons).commit());
        }
    }

    private static String packedShopPreview(String item, String image) throws Exception {
        return packedShopPreviews(Map.of(item, image));
    }

    private static String packedShopPreviews(Map<String, String> previews) throws Exception {
        JSONObject items = new JSONObject(), images = new JSONObject();
        for (var entry : previews.entrySet()) {
            String digest = RemoteProtocol.sha256(entry.getValue().getBytes(StandardCharsets.UTF_8));
            items.put(entry.getKey(), digest);
            images.put(digest, entry.getValue());
        }
        String head = RemoteProtocol.sha256(RemoteProtocol.canonical(items).getBytes(StandardCharsets.UTF_8));
        return head + "\n" + new JSONObject().put("items", items).put("images", images);
    }

    @Test public void taskMediaMovesAheadOfHistoryOnlyWhenBothPeersAgree() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.bulkTasks = sh.bulkTasks = true;
        dh.bulkJournal = sh.bulkJournal = true;
        dh.iconVersion = sh.iconVersion = 1;
        List<String> legacyOrder = List.of("HISTORY", "MEDIA", "tasks", "journal", "icons", "CONFIRMING");
        List<String> mediaFirst = List.of("MEDIA", "tasks", "HISTORY", "MEDIA", "journal", "icons", "CONFIRMING");
        ExecutorService bulk = Executors.newFixedThreadPool(2);
        try {
            for (boolean domBurst : new boolean[]{false, true}) {
                for (boolean subBurst : new boolean[]{false, true}) {
                    dh.offerTaskMediaBurst = domBurst;
                    sh.offerTaskMediaBurst = subBurst;
                    dh.bulkOrder = new java.util.ArrayList<>();
                    sh.bulkOrder = new java.util.ArrayList<>();
                    WireTrace trace = new WireTrace();
                    assertFalse(beginBulk(bulk, sh, dt, st, trace).get(15, TimeUnit.SECONDS));
                    boolean agreed = domBurst && subBurst;
                    assertEquals(Boolean.valueOf(domBurst), trace.taskMediaBurstOffer);
                    assertEquals(Boolean.valueOf(agreed), trace.taskMediaBurstReply);
                    assertEquals(15, trace.bulkOfferFeatures);
                    assertEquals(trace.bulkOfferFeatures, trace.bulkAcceptedFeatures);
                    assertEquals(agreed, dh.negotiatedTaskMediaBurst);
                    assertEquals(agreed, sh.negotiatedTaskMediaBurst);
                    assertEquals(agreed ? mediaFirst : legacyOrder, dh.bulkOrder);
                    assertEquals(agreed ? mediaFirst : legacyOrder, sh.bulkOrder);
                }
            }
            assertEquals(0, dom.peer(st.localIdentity(), generation).lastSyncedAt);
        } finally {
            bulk.shutdownNow();
            bulk.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test public void busyHistoryStreamsYieldToOtherBulkStreamsInTheFirstRound() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        JSONObject page = new JSONObject().put("payload", String.join("", Collections.nCopies(RemoteProtocol.UPDATE_PAGE_BYTES, "x")));
        RemoteProtocol.Stream[] queued = {RemoteProtocol.Stream.STATS, RemoteProtocol.Stream.APP_CATALOG, RemoteProtocol.Stream.DAILY};
        for (RemoteProtocol.Stream stream : queued)
            for (int i = 0; i < 4; i++) sub.publish(dt.localIdentity(), generation, stream, "history-" + i, page, false, i + 1);
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.APP_USAGE, "live", new JSONObject().put("minutes", 31), false, 1);
        ExecutorService bulk = Executors.newFixedThreadPool(2);
        try {
            WireTrace trace = new WireTrace();
            assertTrue(beginBulk(bulk, sh, dt, st, trace).get(25, TimeUnit.SECONDS));
            assertEquals(List.of("STATS", "APP_CATALOG", "DAILY", "APP_USAGE"), trace.streams.subList(0, 4));
            assertEquals(8, trace.streams.size());
            assertEquals(31, dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.APP_USAGE, "live").getInt("minutes"));
            assertFalse(beginBulk(bulk, sh, dt, st, new WireTrace()).get(25, TimeUnit.SECONDS));
            for (RemoteProtocol.Stream stream : queued)
                assertFalse(sub.hasPendingBatch(dt.localIdentity(), generation, stream));
        } finally {
            bulk.shutdownNow();
            bulk.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test public void nativeBacklogMeasurementDrainsRepresentativePages() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        RemoteProtocol.Stream[] streams = {RemoteProtocol.Stream.APP_CATALOG, RemoteProtocol.Stream.DAILY,
                RemoteProtocol.Stream.APP_USAGE};
        int rowsPerStream = RemoteProtocol.MAX_BATCH_RECORDS * 4;
        for (int i = 0; i < rowsPerStream; i++) {
            String pkg = "com.example.fixture.app" + i;
            sub.publish(dt.localIdentity(), generation, streams[0], pkg,
                    new JSONObject().put("schema", 1).put("package", pkg)
                            .put("label", "Synthetic client suite application " + i), false, i + 1);
            sub.publish(dt.localIdentity(), generation, streams[1], "day-" + i,
                    new JSONObject().put("day", 20900 + i).put("duration", 120000 + i * 1200)
                            .put("foreground", 90000 + i * 200).put("sessionCount", 1 + i % 4), false, i + 1);
            sub.publish(dt.localIdentity(), generation, streams[2], "usage-" + i,
                    new JSONObject().put("package", pkg).put("day", 20900 + i % 16)
                            .put("duration", 750000 + i * 450), false, i + 1);
        }
        WireTrace trace = new WireTrace();
        ExecutorService bulk = Executors.newFixedThreadPool(2);
        try {
            long started = android.os.SystemClock.elapsedRealtimeNanos();
            int exchanges = 0;
            boolean more;
            do {
                assertTrue("Backlog should drain in a bounded number of exchanges", ++exchanges <= 6);
                more = beginBulk(bulk, sh, dt, st, trace).get(25, TimeUnit.SECONDS);
            } while (more);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(android.os.SystemClock.elapsedRealtimeNanos() - started);
            for (RemoteProtocol.Stream stream : streams) {
                assertFalse(sub.hasPendingBatch(dt.localIdentity(), generation, stream));
                assertEquals(rowsPerStream, dom.mirror(st.localIdentity(), generation, stream).size());
            }
            assertTrue("Fixture must contain several large pages", trace.largeDataBatches >= 9);
            System.out.println("PAIR_SYNC_BACKLOG " + new JSONObject()
                    .put("committedRows", rowsPerStream * streams.length).put("exchanges", exchanges)
                    .put("frames", trace.frames).put("wireBytes", trace.bytes).put("batchBytes", trace.dataBytes)
                    .put("largeBatchFrames", trace.largeDataBatches).put("elapsedMillis", elapsedMillis));
        } finally {
            bulk.shutdownNow();
            bulk.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test public void independentAppScopesNegotiateInBothSyncModes() throws Exception {
        dh.appScopes = sh.appScopes = true;
        var censor = new AppFeatureScopes.Scope(false, Set.of("example.chat"));
        var limits = new AppFeatureScopes.Scope(false, Set.of("example.video"));
        JSONObject baseline = AppScopeContractFields.withScopes(RemoteConfigurationAndroidTest.configuration(), censor, limits);
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.BASELINE, "active", baseline, false, 1);
        exchange(true, false);
        assertTrue(AppScopeContractFields.capability(dom, dom.peer(st.localIdentity(), generation)));
        assertTrue(AppScopeContractFields.capability(sub, sub.peer(dt.localIdentity(), generation)));
        assertTrue(AppScopeContractFields.sameScopes(baseline,
                dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.BASELINE, "active")));

        dh.splitLanes = sh.splitLanes = true;
        JSONObject desired = AppScopeContractFields.withScopes(baseline,
                new AppFeatureScopes.Scope(true, censor.selected()), limits);
        dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "desired",
                new JSONObject().put("configuration", desired), false, 2);
        exchange(false, false);
        JSONObject incoming = sub.mirrored(dt.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "desired")
                .getJSONObject("configuration");
        assertTrue(AppScopeContractFields.sameScopes(desired, incoming));
        assertFalse(dom.hasPendingBatch(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION));
    }

    @Test public void taskEditCapabilityIsMutualAndClearsWhenAnOlderPeerReconnects() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.taskCapabilityFixture = sh.taskCapabilityFixture = true;
        dh.taskEditVersion = com.subhub.app.tasks.TaskPeer.EDIT_VERSION;
        String metadata = com.subhub.app.tasks.TaskPeer.EDIT_CAPABILITY;
        exchange(true, false);
        assertEquals("0", dom.metadata(st.localIdentity(), generation, metadata, "0"));
        assertEquals("0", sub.metadata(dt.localIdentity(), generation, metadata, "0"));

        sh.taskEditVersion = com.subhub.app.tasks.TaskPeer.EDIT_VERSION;
        exchange(false, false);
        assertEquals("1", dom.metadata(st.localIdentity(), generation, metadata, "0"));
        assertEquals("1", sub.metadata(dt.localIdentity(), generation, metadata, "0"));
        assertEquals(1, dh.taskEditCapabilityChanges);
        assertEquals(1, sh.taskEditCapabilityChanges);

        dh.taskEditVersion = 0;
        exchange(true, false);
        assertEquals("0", dom.metadata(st.localIdentity(), generation, metadata, "0"));
        assertEquals("0", sub.metadata(dt.localIdentity(), generation, metadata, "0"));
        assertEquals(2, dh.taskEditCapabilityChanges);
        assertEquals(2, sh.taskEditCapabilityChanges);
        assertEquals("1", dom.metadata(st.localIdentity(), generation, "tasks_version", "0"));
        assertEquals("1", sub.metadata(dt.localIdentity(), generation, "tasks_version", "0"));
    }

    @Test public void taskRefusalCostCapabilityRequiresBothTasksAndPointsAndClearsOnDowngrade() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.taskCapabilityFixture = sh.taskCapabilityFixture = true;
        dh.refusalCostVersion = sh.refusalCostVersion = com.subhub.app.tasks.TaskPeer.REFUSAL_COST_VERSION;
        dh.pointsFixture = true;
        exchange(true, false);
        assertFalse(com.subhub.app.tasks.TaskPeer.refusalCostsSupported(dom, dom.peer(st.localIdentity(), generation)));
        assertFalse(com.subhub.app.tasks.TaskPeer.refusalCostsSupported(sub, sub.peer(dt.localIdentity(), generation)));

        sh.pointsFixture = true;
        exchange(false, false);
        assertTrue(com.subhub.app.tasks.TaskPeer.refusalCostsSupported(dom, dom.peer(st.localIdentity(), generation)));
        assertTrue(com.subhub.app.tasks.TaskPeer.refusalCostsSupported(sub, sub.peer(dt.localIdentity(), generation)));

        sh.refusalCostVersion = 0;
        exchange(true, false);
        assertFalse(com.subhub.app.tasks.TaskPeer.refusalCostsSupported(dom, dom.peer(st.localIdentity(), generation)));
        assertFalse(com.subhub.app.tasks.TaskPeer.refusalCostsSupported(sub, sub.peer(dt.localIdentity(), generation)));
        assertEquals("1", dom.metadata(st.localIdentity(), generation, "tasks_version", "0"));
        assertEquals("1", sub.metadata(dt.localIdentity(), generation, com.subhub.app.points.PointsPeer.CAPABILITY, "0"));
    }

    @Test public void taskRevisionNegotiationLeavesLegacyEditsAndOtherStateLive() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        dh.taskCapabilityFixture = sh.taskCapabilityFixture = true;
        dh.taskEditVersion = sh.taskEditVersion = com.subhub.app.tasks.TaskPeer.EDIT_VERSION;
        dh.taskRevisionVersion = com.subhub.app.tasks.TaskPeer.REVISION_VERSION;

        exchange(true, false);
        assertFalse(com.subhub.app.tasks.TaskPeer.revisionsSupported(dom, dom.peer(st.localIdentity(), generation)));
        assertFalse(com.subhub.app.tasks.TaskPeer.revisionsSupported(sub, sub.peer(dt.localIdentity(), generation)));
        assertEquals("1", dom.metadata(st.localIdentity(), generation, com.subhub.app.tasks.TaskPeer.EDIT_CAPABILITY, "0"));

        sh.taskRevisionVersion = com.subhub.app.tasks.TaskPeer.REVISION_VERSION;
        exchange(false, false);
        assertTrue(com.subhub.app.tasks.TaskPeer.revisionsSupported(dom, dom.peer(st.localIdentity(), generation)));
        assertTrue(com.subhub.app.tasks.TaskPeer.revisionsSupported(sub, sub.peer(dt.localIdentity(), generation)));
        assertEquals(1, dh.taskRevisionCapabilityChanges);
        assertEquals(1, sh.taskRevisionCapabilityChanges);

        dh.taskRevisionVersion = 0;
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.RUNTIME, "current",
                new JSONObject().put("fixture", 8), false, 1);
        exchange(true, false);
        assertFalse(com.subhub.app.tasks.TaskPeer.revisionsSupported(dom, dom.peer(st.localIdentity(), generation)));
        assertFalse(com.subhub.app.tasks.TaskPeer.revisionsSupported(sub, sub.peer(dt.localIdentity(), generation)));
        assertEquals(2, dh.taskRevisionCapabilityChanges);
        assertEquals(2, sh.taskRevisionCapabilityChanges);
        assertEquals("1", sub.metadata(dt.localIdentity(), generation, com.subhub.app.tasks.TaskPeer.EDIT_CAPABILITY, "0"));
        assertEquals(8, dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.RUNTIME, "current").getInt("fixture"));
    }

    @Test public void olderLanesV2PeerWithholdsScopedRowsButContinuesCompatibleSync() throws Exception {
        dh.splitLanes = sh.splitLanes = true;
        sh.appScopes = true;
        JSONObject legacy = RemoteConfigurationAndroidTest.configuration();
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.BASELINE, "active", legacy, false, 1);
        exchange(true, false);
        assertTrue(AppScopeContractFields.sameScopes(legacy,
                dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.BASELINE, "active")));
        assertFalse(AppScopeContractFields.capability(sub, sub.peer(dt.localIdentity(), generation)));

        JSONObject rich = AppScopeContractFields.withScopes(legacy, new AppFeatureScopes.Scope(true, Set.of()),
                new AppFeatureScopes.Scope(false, Set.of("example.video")));
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.BASELINE, "active", rich, false, 2);
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.RUNTIME, "current",
                new JSONObject().put("scopeFixture", 7), false, 2);
        JSONObject legacyEdit = new JSONObject(legacy.toString());
        legacyEdit.getJSONObject("contract").put("name", "Older Dom edit");
        dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "desired",
                new JSONObject().put("configuration", legacyEdit), false, 3);

        exchange(false, false);
        JSONObject incoming = sub.mirrored(dt.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "desired")
                .getJSONObject("configuration");
        assertEquals("Older Dom edit", incoming.getJSONObject("contract").getString("name"));
        assertEquals(7, dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.RUNTIME, "current")
                .getInt("scopeFixture"));
        assertFalse(AppScopeContractFields.scoped(dom.mirrored(
                st.localIdentity(), generation, RemoteProtocol.Stream.BASELINE, "active")));
        assertTrue(sub.hasPendingBatch(dt.localIdentity(), generation, RemoteProtocol.Stream.BASELINE));

        dh.appScopes = true;
        exchange(true, false);
        assertTrue(AppScopeContractFields.capability(dom, dom.peer(st.localIdentity(), generation)));
        assertTrue(AppScopeContractFields.sameScopes(rich,
                dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.BASELINE, "active")));
        assertFalse(sub.hasPendingBatch(dt.localIdentity(), generation, RemoteProtocol.Stream.BASELINE));
    }

    @Test public void incompatiblePeerRetainsQueuedStateAndGetsAnUpdateRequiredResponse() throws Exception {
        sh.splitLanes = true;
        dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "desired",
                new JSONObject().put("revision", 1), false, 1);
        Future<?> served = server.submit(() -> {
            try (PeerTransport.Connection connection = st.accept(5_000)) {
                JSONObject hello = RemoteProtocol.read(connection.input());
                assertThrows(RemoteSession.UpdateRequired.class, () -> new RemoteSession(sub, st, sh)
                        .incoming(connection, hello, System.nanoTime() + TimeUnit.SECONDS.toNanos(10)));
            }
            return null;
        });
        try (PeerTransport.Connection connection = dt.connect(st.localIdentity(), st.inviteRoute(), 5_000)) {
            JSONObject hello = new JSONObject().put("type", "hello").put("version", 1)
                    .put("route", dt.syncRoute()).put("generation", generation).put("syncLanesVersion", 1);
            RemoteProtocol.write(connection.output(), hello);
            assertEquals("wire_update_required", RemoteProtocol.read(connection.input()).getString("type"));
            served.get(10, TimeUnit.SECONDS);
        }
        assertNull(sub.mirrored(dt.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION, "desired"));
        assertTrue(dom.hasPendingBatch(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION));
        dh.splitLanes = true;
        exchange(true, false);
        assertFalse(dom.hasPendingBatch(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION));
    }

    private Future<Boolean> beginBulk(ExecutorService executor, FixtureHooks receiver,
            PeerTransport source, PeerTransport destination, WireTrace trace) {
        return beginBulk(executor, dh, receiver, source, destination, trace, RemoteSession.BulkLane.COMBINED);
    }

    private Future<Boolean> beginBulk(ExecutorService executor, FixtureHooks sender, FixtureHooks receiver,
            PeerTransport source, PeerTransport destination, WireTrace trace, RemoteSession.BulkLane lane) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
        Future<?> served = executor.submit(() -> {
            try (PeerTransport.Connection connection = destination.accept(5_000)) {
                PeerTransport.Connection observed = new WireFrames(connection, trace);
                JSONObject hello = RemoteProtocol.read(observed.input());
                assertEquals(lane.greeting, hello.getString("type"));
                RemoteSession session = new RemoteSession(sub, destination, receiver);
                session.incomingBulk(observed, sub.peer(source.localIdentity(), generation), hello, deadline, lane);
            }
            return null;
        });
        return executor.submit(() -> {
            try (PeerTransport.Connection connection = source.connect(destination.localIdentity(), destination.inviteRoute(), 5_000)) {
                PeerTransport.Connection observed = new WireFrames(connection, trace);
                RemoteSession session = new RemoteSession(dom, source, sender);
                boolean more = session.outgoingBulk(observed, dom.peer(destination.localIdentity(), generation),
                        deadline, lane);
                served.get(25, TimeUnit.SECONDS);
                return more;
            }
        });
    }

    @Test public void assetResumeContinuesAfterMetadataWasAlreadyAcknowledged() throws Exception {
        dh.controls=sh.controls=true;
        File source=new File(root,"source.bin");Random random=new Random(17);
        long length=5L*1024*1024;
        try(OutputStream output=new FileOutputStream(source)) {
            byte[] buffer=new byte[RemoteAssets.CHUNK_BYTES];
            for(long left=length;left>0;left-=buffer.length) {random.nextBytes(buffer);output.write(buffer);}
        }
        String hash=RemoteAssets.digest(source);dh.assets.reserve(hash,length);
        sh.beforeControls=()->assertTrue(sh.assets.isComplete(hash));
        try(InputStream input=new FileInputStream(source)) {
            byte[] buffer=new byte[RemoteAssets.CHUNK_BYTES];int count;long offset=0;
            while((count=input.read(buffer))!=-1) {offset=dh.assets.append(hash,offset,java.util.Arrays.copyOf(buffer,count));}
        }
        dh.assets.finish(hash);
        dom.publish(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION,"fixture",new JSONObject().put("hash",hash).put("length",length),false,1000);
        exchange(true,false);
        assertFalse(sh.assets.isComplete(hash));
        // Eighty chunks exceed the sixty-four chunk pass: neither side may enter controls yet.
        assertEquals(0,dh.controlCalls);assertEquals(0,sh.controlCalls);
        assertEquals(4L*1024*1024,sh.assets.offset(hash));
        assertTrue(dom.nextBatch(st.localIdentity(),generation,RemoteProtocol.Stream.CONFIGURATION).changes.isEmpty());
        exchange(true,false);
        assertTrue(sh.assets.isComplete(hash));assertEquals(hash,RemoteAssets.digest(sh.assets.finish(hash)));
        assertEquals(1,dh.controlCalls);assertEquals(1,sh.controlCalls);
    }

    @Test public void offlineRevocationIsDeliveredBeforeAnyApplicationData() throws Exception {
        sub.revoke(dt.localIdentity(),generation);
        exchange(true,false);
        assertEquals(RemoteStore.State.REVOKED,dom.peer(st.localIdentity(),generation).state);
        assertEquals(0,dh.prepares);assertEquals(0,sh.prepares);
    }

    @Test public void revokedDomCanNotifyAnActiveSubWithoutWaitingForItToInitiate() throws Exception {
        dom.revoke(st.localIdentity(),generation);
        Future<?> receive=server.submit(()->{try(PeerTransport.Connection incoming=st.accept(10_000)) {
            JSONObject first=RemoteProtocol.read(incoming.input());new RemoteSession(sub,st,sh).receiveRevocation(incoming,first,System.nanoTime()+TimeUnit.SECONDS.toNanos(20));
        }catch(Exception failure){throw new RuntimeException(failure);}});
        try(PeerTransport.Connection outgoing=dt.connect(st.localIdentity(),st.inviteRoute(),10_000)) {
            new RemoteSession(dom,dt,dh).sendRevocation(outgoing,dom.peer(st.localIdentity(),generation),System.nanoTime()+TimeUnit.SECONDS.toNanos(20));
        }
        receive.get(25,TimeUnit.SECONDS);assertEquals(RemoteStore.State.REVOKED,sub.peer(dt.localIdentity(),generation).state);
        assertEquals("true",dom.metadata(st.localIdentity(),generation,"revocation_delivered","false"));
    }
    @Test public void activityFactsSurviveLostReceiptWithoutDuplicateInboxRows() throws Exception {
        long now=System.currentTimeMillis();com.subhub.app.activity.ActivityEvent event=new com.subhub.app.activity.ActivityEvent("activity_fixture",com.subhub.app.activity.ActivityEvent.Kind.APP_OPENED,now,"com.example.selected",0,"","",0);
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.EVENTS,event.id,RemoteActivityWire.encode(event,"UTC",""),false,now);
        assertThrows(IOException.class,()->exchange(false,true));
        assertEquals(0,sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.EVENTS).after);
        try(android.database.Cursor rows=dom.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM activity_receipts",null)){assertTrue(rows.moveToFirst());assertEquals(1,rows.getInt(0));}
        exchange(false,false);
        assertTrue(sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.EVENTS).changes.isEmpty());
        try(android.database.Cursor rows=dom.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM activity_receipts",null)){assertTrue(rows.moveToFirst());assertEquals(1,rows.getInt(0));}
    }
    @Test public void versionOnePeerRetainsPaidQueueWhileCoreSyncsAndVersionTwoResumes() throws Exception {
        long now = System.currentTimeMillis();
        com.subhub.app.activity.ActivityEvent paid = new com.subhub.app.activity.ActivityEvent("paid_capability_fixture",
                com.subhub.app.activity.ActivityEvent.Kind.TRIBUTE_PAID, now, "", 250, "EUR", "", 0);
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.EVENTS, paid.id,
                RemoteActivityWire.encode(paid, "UTC", ""), false, now);
        RemoteProtocol.Batch pending = sub.nextBatch(dt.localIdentity(), generation, RemoteProtocol.Stream.EVENTS);
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.STATS, "summary", new JSONObject().put("count", 32), false, now);
        activityOverride = 1;
        try { exchange(false, false); } finally { activityOverride = null; }
        assertEquals(32, dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.STATS, "summary").getInt("count"));
        assertTrue(dom.mirror(st.localIdentity(), generation, RemoteProtocol.Stream.EVENTS).isEmpty());
        assertEquals(pending.digest(), sub.nextBatch(dt.localIdentity(), generation, RemoteProtocol.Stream.EVENTS).digest());
        exchange(true, false);
        assertEquals(com.subhub.app.activity.ActivityEvent.Kind.TRIBUTE_PAID, RemoteActivityWire.decode(dom.mirrored(st.localIdentity(), generation,
                RemoteProtocol.Stream.EVENTS, paid.id)).kind);
        assertTrue(sub.nextBatch(dt.localIdentity(), generation, RemoteProtocol.Stream.EVENTS).changes.isEmpty());
        exchange(false, false);
        try (android.database.Cursor rows = dom.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM activity_receipts WHERE event_id=?", new String[]{paid.id})) {
            assertTrue(rows.moveToFirst()); assertEquals(1, rows.getInt(0));
        }
    }
    @Test public void legacyPeerContinuesStatisticsWithoutReceivingOrAcknowledgingEvents() throws Exception {
        long now=System.currentTimeMillis();com.subhub.app.activity.ActivityEvent event=new com.subhub.app.activity.ActivityEvent("activity_fixture",com.subhub.app.activity.ActivityEvent.Kind.APP_OPENED,now,"com.example.selected",0,"","",0);
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.EVENTS,event.id,RemoteActivityWire.encode(event,"UTC",""),false,now);
        sub.publish(dt.localIdentity(),generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",32),false,now);
        exchange(false,false,false);
        assertEquals(32,dom.mirrored(st.localIdentity(),generation,RemoteProtocol.Stream.STATS,"summary").getInt("count"));
        assertTrue(dom.mirror(st.localIdentity(),generation,RemoteProtocol.Stream.EVENTS).isEmpty());
        assertEquals(1,sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.EVENTS).changes.size());
        assertTrue(sub.nextBatch(dt.localIdentity(),generation,RemoteProtocol.Stream.STATS).changes.isEmpty());
    }

    @Test public void unchangedProfileReferencesSaveWireBytesWithoutRefreshingPresence() throws Exception {
        dh.profiles = sh.profiles = true;
        int edge = com.subhub.app.people.ProfileImages.EDGE;
        int[] pixels = new int[edge * edge];
        Random random = new Random(124);
        for (int i = 0; i < pixels.length; i++) pixels[i] = 0xff000000 | random.nextInt(0x1000000);
        android.graphics.Bitmap image = android.graphics.Bitmap.createBitmap(pixels, edge, edge,
                android.graphics.Bitmap.Config.ARGB_8888);
        String avatar;
        try { avatar = com.subhub.app.people.ProfileImages.encode(image); }
        finally { image.recycle(); }
        dh.profile = new com.subhub.app.people.ProfileData("Fixture Dom", "Retained Dom profile", avatar);
        sh.profile = new com.subhub.app.people.ProfileData("Fixture Sub", "Retained Sub profile", avatar);
        RemoteStore.Peer subPeer = dom.peer(st.localIdentity(), generation);

        wireTrace = new WireTrace();
        exchange(true, false);
        long initial = wireTrace.bytes;
        assertEquals(2, wireTrace.fullProfiles);
        assertEquals(0, wireTrace.profileReferences);
        assertTrue(PeerPresence.read(dom, subPeer).online);
        long seen = PeerPresence.read(dom, subPeer).lastOnlineAt;
        int observations = dh.presenceReceipts;

        wireTrace = new WireTrace();
        exchange(false, false);
        long retained = wireTrace.bytes;
        assertEquals(2, wireTrace.profileReferences);
        assertEquals(0, wireTrace.fullProfiles);
        assertTrue("Repeated avatar bytes should disappear from the wire", retained < initial / 3);
        assertEquals(seen, PeerPresence.read(dom, subPeer).lastOnlineAt);
        assertEquals(observations, dh.presenceReceipts);

        wireTrace = new WireTrace();
        wireTrace.legacyProfileOffers = true;
        exchange(true, false);
        assertEquals(2, wireTrace.fullProfiles);
        assertEquals(0, wireTrace.profileReferences);
        assertEquals(observations, dh.presenceReceipts);

        wireTrace = new WireTrace();
        sh.profile = new com.subhub.app.people.ProfileData("Fixture Sub", "Changed profile", "");
        exchange(true, false);
        assertEquals(1, wireTrace.fullProfiles);
        assertEquals(1, wireTrace.profileReferences);
        assertEquals(sh.profile, RemoteProfiles.read(dom, subPeer));
        assertEquals(observations + 1, dh.presenceReceipts);
        android.util.Log.i("PeerWireFixture", "profile fixture bytes initial=" + initial + " retained=" + retained);
    }

    @Test public void pairedProfilesPersistOfflineAndReconnectWithChangedAndRemovedAvatars() throws Exception {
        dh.profiles = true; sh.profiles = true;
        android.graphics.Bitmap image = android.graphics.Bitmap.createBitmap(240, 180, android.graphics.Bitmap.Config.ARGB_8888);
        String avatar;
        try { image.eraseColor(android.graphics.Color.MAGENTA); avatar = com.subhub.app.people.ProfileImages.encode(image); }
        finally { image.recycle(); }
        dh.profile = new com.subhub.app.people.ProfileData("Fixture Dom", "Dom bio", "");
        sh.profile = new com.subhub.app.people.ProfileData("Fixture Sub", "Sub bio", avatar);
        exchange(true, false);
        assertEquals(sh.profile, RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)));
        assertEquals(dh.profile, RemoteProfiles.read(sub, sub.peer(dt.localIdentity(), generation)));
        assertEquals("Fixture Sub", dom.peer(st.localIdentity(), generation).name);
        com.subhub.app.people.ProfileData retained = sh.profile;
        image = android.graphics.Bitmap.createBitmap(180, 240, android.graphics.Bitmap.Config.ARGB_8888);
        try { image.eraseColor(android.graphics.Color.CYAN); avatar = com.subhub.app.people.ProfileImages.encode(image); }
        finally { image.recycle(); }
        sh.profile = new com.subhub.app.people.ProfileData("Updated Sub", "Changed while offline", avatar);
        assertEquals(retained, RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)));
        exchange(false, false);
        assertEquals(sh.profile, RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)));
        assertEquals(dh.profile, RemoteProfiles.read(sub, sub.peer(dt.localIdentity(), generation)));
        sh.profile = new com.subhub.app.people.ProfileData("Updated Sub", "", "");
        exchange(false, false);
        assertEquals("", RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)).avatar);
        assertEquals("", RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)).about);
        dom.close(); dom = new RemoteStore(context, domName);
        assertEquals(sh.profile, RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)));
        RemoteStore.Peer beforeRename = dom.peer(st.localIdentity(), generation);
        dom.updateDisplayName(st.localIdentity(), generation, "Name from a later legacy hello");
        assertEquals("Name from a later legacy hello", RemoteProfiles.read(dom, beforeRename).name);
    }

    @Test public void ownerSwitchNegotiatesIndependentlyInBothDirectionsAndClears() throws Exception {
        dh.profiles = true; sh.profiles = true;
        for (boolean details : new boolean[]{false, true}) {
            dh.details = details; sh.details = details;
            for (boolean supported : new boolean[]{false, true}) {
                dh.roleIdentity = true; sh.roleIdentity = supported;
                dh.profile = new com.subhub.app.people.ProfileData("Switch Dom", "Bio", "", "Woman", 32, true);
                sh.profile = new com.subhub.app.people.ProfileData("Switch Sub", "Bio", "", "Man", 29, true);
                for (boolean outgoingDom : new boolean[]{true, false}) {
                    exchange(outgoingDom, false);
                    assertEquals((details ? 6 : 4) + (supported ? 1 : 0), dh.lastSentFields);
                    assertEquals(dh.lastSentFields, sh.lastSentFields);
                    assertEquals(supported, RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)).isSwitch);
                    assertEquals(supported, RemoteProfiles.read(sub, sub.peer(dt.localIdentity(), generation)).isSwitch);
                    assertEquals(RemoteProtocol.Role.DOM, dom.peer(st.localIdentity(), generation).localRole);
                    assertEquals(RemoteProtocol.Role.SUB, sub.peer(dt.localIdentity(), generation).localRole);
                }
            }
        }
        dom.close(); dom = new RemoteStore(context, domName);
        RemoteStore.Peer peer = dom.peer(st.localIdentity(), generation);
        assertTrue(RemoteProfiles.read(dom, peer).isSwitch);
        dom.updateDisplayName(peer.identity, peer.generation, "Renamed Switch");
        assertTrue(RemoteProfiles.read(dom, peer).isSwitch);
        assertEquals("Renamed Switch", RemoteProfiles.read(dom, peer).name);
        sh.profile = new com.subhub.app.people.ProfileData("Single Sub", "Bio", "", "Man", 29);
        exchange(false, false);
        assertFalse(RemoteProfiles.read(dom, peer).isSwitch);
        JSONObject role = RemoteProfiles.encode(dh.profile, RemoteProtocol.Role.SUB, true, true);
        assertThrows(org.json.JSONException.class, () -> RemoteProfiles.receive(dom, peer, role, true));
        assertEquals("Single Sub", RemoteProfiles.read(dom, peer).name);
        dom.revoke(peer.identity, peer.generation);
        assertThrows(SecurityException.class, () -> RemoteProfiles.receive(dom, peer, role, true, true));
        assertFalse(RemoteProfiles.read(dom, peer).isSwitch);
    }

    @Test public void optionalProfileDetailsNegotiateInBothDirectionsPersistAndClear() throws Exception {
        dh.profiles = true; sh.profiles = true; dh.details = true; sh.details = true;
        dh.profile = new com.subhub.app.people.ProfileData("Fixture Dom", "Dom bio", "", "Woman", 32);
        sh.profile = new com.subhub.app.people.ProfileData("Fixture Sub", "Sub bio", "", "Non-binary", 29);
        exchange(true, false);
        assertEquals(sh.profile, RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)));
        assertEquals(dh.profile, RemoteProfiles.read(sub, sub.peer(dt.localIdentity(), generation)));
        dom.close(); dom = new RemoteStore(context, domName);
        assertEquals(29, RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)).age);
        sh.profile = new com.subhub.app.people.ProfileData("Fixture Sub", "Sub bio", "", "", 0);
        exchange(false, false);
        assertEquals(sh.profile, RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)));
        assertEquals(6, dh.lastSentFields); assertEquals(6, sh.lastSentFields);
    }

    @Test public void optionalDetailsDoNotReachOlderProfilePeersOrRevokedRelationships() throws Exception {
        dh.profiles = true; sh.profiles = true; dh.details = true;
        dh.profile = new com.subhub.app.people.ProfileData("Fixture Dom", "Dom bio", "", "Woman", 32);
        sh.profile = new com.subhub.app.people.ProfileData("Fixture Sub", "Sub bio", "", "Non-binary", 29);
        exchange(true, false);
        assertEquals(4, dh.lastSentFields); assertEquals(4, sh.lastSentFields);
        assertEquals(0, RemoteProfiles.read(sub, sub.peer(dt.localIdentity(), generation)).age);
        assertEquals("", RemoteProfiles.read(dom, dom.peer(st.localIdentity(), generation)).gender);
        sh.details = true; exchange(false, false);
        RemoteStore.Peer peer = dom.peer(st.localIdentity(), generation);
        assertEquals(29, RemoteProfiles.read(dom, peer).age);
        JSONObject value = RemoteProfiles.encode(sh.profile, RemoteProtocol.Role.SUB, true);
        dom.revoke(peer.identity, peer.generation);
        assertEquals("", dom.profile(peer.identity, peer.generation));
        assertThrows(SecurityException.class, () -> RemoteProfiles.receive(dom, peer, value, true));
        assertEquals(0, RemoteProfiles.read(dom, peer).age);
    }

    @Test public void unnegotiatedOptionalFieldsCannotReplaceTheRetainedProfile() throws Exception {
        RemoteStore.Peer peer = dom.peer(st.localIdentity(), generation);
        JSONObject legacy = RemoteProfiles.encode(new com.subhub.app.people.ProfileData("Earlier", "Retained", ""), RemoteProtocol.Role.SUB);
        RemoteProfiles.receive(dom, peer, legacy);
        JSONObject details = RemoteProfiles.encode(new com.subhub.app.people.ProfileData("Injected", "", "", "Woman", 32), RemoteProtocol.Role.SUB, true);
        assertThrows(org.json.JSONException.class, () -> RemoteProfiles.receive(dom, peer, details));
        assertEquals("Earlier", RemoteProfiles.read(dom, peer).name);
    }

    @Test public void profileNegotiationDoesNotSendFieldsToLegacyPeers() throws Exception {
        sh.profiles = true;
        sh.profile = new com.subhub.app.people.ProfileData("Sub", "Unsent profile fields", "");
        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.STATS, "summary",
                new JSONObject().put("count", 32), false, 1000);
        exchange(false, false);
        assertEquals(0, sh.profileCalls); assertEquals(0, dh.profileCalls);
        assertEquals("", dom.profile(st.localIdentity(), generation));
        assertEquals(32, dom.mirrored(st.localIdentity(), generation, RemoteProtocol.Stream.STATS, "summary").getInt("count"));
    }

    @Test public void revokedRelationshipsCannotReadOrReplaceProfileSnapshots() throws Exception {
        RemoteStore.Peer peer = dom.peer(st.localIdentity(), generation);
        JSONObject profile = RemoteProfiles.encode(new com.subhub.app.people.ProfileData("Sub", "Private paired bio", ""), RemoteProtocol.Role.SUB);
        RemoteProfiles.receive(dom, peer, profile);
        dom.revoke(peer.identity, peer.generation);
        assertEquals("", dom.profile(peer.identity, peer.generation));
        assertThrows(SecurityException.class, () -> RemoteProfiles.receive(dom, peer, profile));
        assertEquals("", RemoteProfiles.read(dom, peer).about);
    }
    private boolean exchange(boolean domInitiates,boolean dropAck) throws Exception { return exchange(domInitiates,dropAck,true); }
    private boolean exchange(boolean domInitiates,boolean dropAck,boolean activity) throws Exception {
        return exchange(domInitiates,dropAck,activity,true);
    }
    private boolean exchange(boolean domInitiates,boolean dropAck,boolean activity,boolean priority) throws Exception {
        dh.probed=sh.probed=false;dh.priority=sh.priority=priority;
        PeerTransport source=domInitiates?dt:st,target=domInitiates?st:dt;
        RemoteStore sourceStore=domInitiates?dom:sub,targetStore=domInitiates?sub:dom;
        FixtureHooks sourceHooks=domInitiates?dh:sh,targetHooks=domInitiates?sh:dh;
        RemoteSession outgoing=new RemoteSession(sourceStore,source,sourceHooks),incoming=new RemoteSession(targetStore,target,targetHooks);
        Future<Boolean> serving=server.submit(() -> {
            try(PeerTransport.Connection connection=target.accept(10_000)) {
                PeerTransport.Connection measured=wireTrace==null?connection:new WireFrames(connection,wireTrace);
                PeerTransport.Connection observed=dropAck?new DropAck(measured):measured;
                JSONObject hello=RemoteProtocol.read(observed.input());if(!activity)hello.remove("activityVersion");
                if(activityOverride!=null)hello.put("activityVersion",activityOverride);
                if(!priority)hello.remove("phasePlanVersion");
                if(phaseOverride!=null)hello.put("phasePlanVersion",phaseOverride);
                return incoming.incoming(observed,hello,System.nanoTime()+60_000_000_000L);
            }
        });
        try(PeerTransport.Connection connection=source.connect(target.localIdentity(),target.inviteRoute(),10_000)) {
            try {
                boolean localMore = outgoing.outgoing(wireTrace==null?connection:new WireFrames(connection,wireTrace),sourceStore.peer(target.localIdentity(),generation),System.nanoTime()+60_000_000_000L);
                boolean remoteMore = serving.get(60,TimeUnit.SECONDS);
                return localMore || remoteMore;
            } catch(IOException failure) {
                if(dropAck) {
                    try{serving.get(10,TimeUnit.SECONDS);}catch(java.util.concurrent.ExecutionException expected){assertTrue(expected.getCause() instanceof IOException);}
                }
                throw failure;
            }
        }
    }
    private static byte[] seed(){byte[] value=new byte[32];new SecureRandom().nextBytes(value);return value;}

    private static final class FixtureHooks implements RemoteSession.Hooks {
        boolean gag;
        Runnable beforeGagChange = () -> {};
        @Override public boolean gagRulesSupported() { return gag; }
        @Override public boolean gagPairsSupported() { return gag; }
        @Override public boolean gagPairOptionsSupported() { return gag; }
        @Override public void gagCapabilityChanged(RemoteStore.Peer peer) { beforeGagChange.run(); }
        Boolean foregroundPresence, backgroundSync;
        long presenceSequence;
        int presenceReceipts;
        @Override public JSONObject presence(Boolean previousForeground, Boolean previousBackgroundSync) throws Exception {
            if (foregroundPresence == null || foregroundPresence.equals(previousForeground)
                    && java.util.Objects.equals(backgroundSync, previousBackgroundSync)) return null;
            JSONObject observed = new JSONObject().put("version", 1).put("sequence", ++presenceSequence)
                    .put("foreground", foregroundPresence);
            if (backgroundSync != null) observed.put("backgroundSync", backgroundSync);
            return observed;
        }
        @Override public void presenceReceived(RemoteStore.Peer peer) { presenceReceipts++; }

        interface CheckedAction { void run() throws Exception; }
        final RemoteStore store;final RemoteAssets assets;int prepares;
        final java.util.List<String> events=new java.util.ArrayList<>();
        boolean controls,probed,priority;int controlCalls;CheckedAction beforeControls=()->{};WireTrace trace;
        boolean splitLanes, separateMedia, bulkRequested, mediaRequested, startsReady, syncBlocks, interactiveActions;
        boolean pointsFixture, shopIcons, shopIconsFirst, shopIconCheckpoints;
        Context realShopIcons;
        int shopIconCalls;
        String shopIconHead = "";
        java.util.function.BooleanSupplier moreBulk = () -> false;
        boolean appScopes;
        @Override public boolean appScopesSupported() { return appScopes; }
        @Override public boolean splitLanes() { return splitLanes; }
        @Override public boolean separateMediaLane() { return separateMedia; }
        @Override public int syncBlocksVersion() { return syncBlocks ? 1 : 0; }
        @Override public int pointsVersion() {
            return pointsFixture || interactiveActions ? com.subhub.app.points.PointsPeer.VERSION : 0;
        }
        @Override public boolean points(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                boolean projectionDelta, boolean useBlocks) throws Exception {
            if (interactiveActions) exchangeAction(connection, peer, "fixture_points", useBlocks);
            return false;
        }
        @Override public int extraTimeVersion() { return interactiveActions ? 1 : 0; }
        @Override public void extraTime(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                boolean stateReferences) throws Exception {
            ExtraTimePeer.exchange(new ExtraTimePeer.Endpoint() {
                public JSONObject snapshot() throws Exception { return new JSONObject().put("fixture", true); }
                public void receive(JSONObject snapshot) throws Exception { assertTrue(snapshot.getBoolean("fixture")); }
                public boolean enabled() { return true; }
                public void requireActive() {
                    assertEquals(RemoteStore.State.ACTIVE, store.peer(peer.identity, peer.generation).state);
                }
            }, connection, peer, deadline, stateReferences);
        }
        @Override public boolean pointsShopIconsSupported() { return shopIcons; }
        @Override public boolean pointsShopIconsFirstSupported() { return shopIconsFirst; }
        @Override public boolean pointsShopIconCheckpointsSupported() { return shopIconCheckpoints; }
        @Override public String pointsShopIconsHead(RemoteStore.Peer peer) {
            return realShopIcons == null ? shopIconHead : PointsShopIconPeer.head(realShopIcons, store, peer);
        }
        @Override public void clearLegacyPointsShopIcons(RemoteStore.Peer peer) { shopIconHead = ""; }
        @Override public boolean pointsShopIcons(PeerTransport.Connection connection, RemoteStore.Peer peer,
                long deadline, boolean checkpointImages) throws Exception {
            shopIconCalls++;
            if (realShopIcons != null)
                return PointsShopIconPeer.exchange(realShopIcons, store, connection, peer, deadline, () -> {},
                        checkpointImages);
            exchangeFixturePhase(connection, peer, "fixture_shop_icons");
            return false;
        }
        @Override public boolean bulkNeeded(RemoteStore.Peer peer) { return moreBulk.getAsBoolean(); }
        @Override public void requestBulk(RemoteStore.Peer peer) { bulkRequested = true; }
        @Override public void requestMedia(RemoteStore.Peer peer) { mediaRequested = true; }
        @Override public void sessionControl(PeerTransport.Connection connection, RemoteStore.Peer peer,
                long deadline, boolean ready) throws Exception {
            startsReady = ready;
            sessionControl(connection, peer, deadline);
        }
        public int sessionControlVersion(){return controls?1:0;}
        public void sessionControl(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline)throws Exception{
            events.add("controls");controlCalls++;beforeControls.run();
            JSONObject frame=new JSONObject().put("version",1).put("type","fixture_controls").put("generation",peer.generation);
            if(peer.localRole==RemoteProtocol.Role.DOM){RemoteProtocol.write(connection.output(),frame);assertEquals("fixture_controls",RemoteProtocol.read(connection.input()).getString("type"));}
            else {assertEquals("fixture_controls",RemoteProtocol.read(connection.input()).getString("type"));RemoteProtocol.write(connection.output(),frame);}
            if(trace!=null)trace.controlsComplete();
        }
        int iconVersion,iconCalls;
        int iconChunks,iconsAck;long iconResumeOffset=-1;
        boolean iconProgress, bulkTasks, bulkJournal, offerTaskMediaBurst, negotiatedTaskMediaBurst;
        boolean taskCapabilityFixture;
        int taskEditVersion, taskEditCapabilityChanges, taskRevisionVersion, taskRevisionCapabilityChanges, refusalCostVersion;
        List<String> bulkOrder;
        Runnable onMediaPhase = () -> {};
        com.subhub.app.remote.icons.AppIconExchange realIcons;Runnable beforeIcons=()->{};
        @Override public int tasksVersion() { return bulkTasks || taskCapabilityFixture || interactiveActions ? 1 : 0; }
        @Override public int taskEditVersion() { return taskEditVersion; }
        @Override public void taskEditCapabilityChanged() { taskEditCapabilityChanges++; }
        @Override public int taskRevisionVersion() { return taskRevisionVersion; }
        @Override public void taskRevisionCapabilityChanged() { taskRevisionCapabilityChanges++; }
        @Override public int taskRefusalCostVersion() { return refusalCostVersion; }
        @Override public int journalVersion() { return bulkJournal || interactiveActions ? 1 : 0; }
        @Override public boolean taskMediaBurstSupported() { return offerTaskMediaBurst; }
        @Override public void phase(PeerSyncDiagnostics.Phase phase) {
            if (bulkOrder != null) bulkOrder.add(phase.name());
            if (phase == PeerSyncDiagnostics.Phase.MEDIA) onMediaPhase.run();
        }
        @Override public boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                PeerSyncLane lane, Runnable mediaPending, boolean taskMediaBurst) throws Exception {
            if (taskCapabilityFixture && lane == PeerSyncLane.INTERACTIVE) return false;
            assertEquals(PeerSyncLane.BULK, lane);
            negotiatedTaskMediaBurst = taskMediaBurst;
            bulkOrder.add("tasks");
            exchangeFixturePhase(connection, peer, "fixture_tasks");
            return false;
        }
        @Override public boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                PeerSyncLane lane, Runnable mediaPending) throws Exception {
            if (interactiveActions && lane == PeerSyncLane.INTERACTIVE)
                exchangeAction(connection, peer, "fixture_tasks", false);
            return false;
        }
        @Override public boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                PeerSyncLane lane, Runnable mediaPending, boolean taskMediaBurst, boolean useBlocks) throws Exception {
            if (interactiveActions && lane == PeerSyncLane.INTERACTIVE) {
                exchangeAction(connection, peer, "fixture_tasks", useBlocks);
                return false;
            }
            return tasks(connection, peer, deadline, lane, mediaPending, taskMediaBurst);
        }
        @Override public boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                PeerSyncLane lane, Runnable mediaPending) throws Exception {
            assertEquals(PeerSyncLane.BULK, lane);
            bulkOrder.add("journal");
            exchangeFixturePhase(connection, peer, "fixture_journal");
            return false;
        }
        @Override public boolean journal(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                PeerSyncLane lane, Runnable mediaPending, boolean useBlocks) throws Exception {
            if (interactiveActions && lane == PeerSyncLane.INTERACTIVE) {
                exchangeAction(connection, peer, "fixture_journal", useBlocks);
                return false;
            }
            return journal(connection, peer, deadline, lane, mediaPending);
        }
        public int appIconsVersion(){return iconVersion;}
        @Override public boolean exchangeBulkIcons(PeerTransport.Connection connection, RemoteStore.Peer peer,
                long deadline) throws Exception {
            if (bulkOrder != null) bulkOrder.add("icons");
            appIcons(connection, peer, deadline);
            return iconProgress;
        }
        public void appIcons(PeerTransport.Connection connection,RemoteStore.Peer peer,long deadline)throws Exception{
            iconCalls++;
            if(realIcons!=null){beforeIcons.run();realIcons.exchange(new IconFrames(connection,this),peer,deadline);return;}
            exchangeFixturePhase(connection, peer, "fixture_icons");
        }
        private static void exchangeAction(PeerTransport.Connection connection, RemoteStore.Peer peer,
                String type, boolean useBlocks) throws Exception {
            exchangeFixturePhase(connection, peer, useBlocks ? type + "_block" : type);
        }
        private static void exchangeFixturePhase(PeerTransport.Connection connection, RemoteStore.Peer peer,
                String type) throws Exception {
            JSONObject frame = new JSONObject().put("version", 1).put("type", type).put("generation", peer.generation);
            if (peer.localRole == RemoteProtocol.Role.DOM) {
                RemoteProtocol.write(connection.output(), frame);
                assertEquals(type, RemoteProtocol.read(connection.input()).getString("type"));
            } else {
                assertEquals(type, RemoteProtocol.read(connection.input()).getString("type"));
                RemoteProtocol.write(connection.output(), frame);
            }
        }
        boolean profiles, details, roleIdentity; int profileCalls, lastSentFields;
        com.subhub.app.people.ProfileData profile = com.subhub.app.people.ProfileData.empty("Fixture");
        FixtureHooks(RemoteStore store,RemoteAssets assets){this.store=store;this.assets=assets;}
        public int profileVersion() { return profiles ? 1 : 0; }
        public int profileDetailsVersion() { return details ? 1 : 0; }
        public int profileRoleVersion() { return roleIdentity ? 1 : 0; }
        public String displayName(RemoteStore.Peer peer) { return profiles ? profile.name : ""; }
        public JSONObject profile(RemoteStore.Peer peer) throws Exception {
            profileCalls++; return RemoteProfiles.encode(profile, peer.localRole);
        }
        public JSONObject profile(RemoteStore.Peer peer, boolean includeDetails) throws Exception {
            profileCalls++;
            JSONObject value = RemoteProfiles.encode(profile, peer.localRole, includeDetails);
            lastSentFields = value.length();
            return value;
        }
        public JSONObject profile(RemoteStore.Peer peer, boolean includeDetails, boolean includeRole) throws Exception {
            profileCalls++;
            JSONObject value = RemoteProfiles.encode(profile, peer.localRole, includeDetails, includeRole);
            lastSentFields = value.length();
            return value;
        }
        Runnable onPrepare = () -> {};
        CheckedAction onPrepareBulk = () -> {};
        @Override public void prepareBulk(RemoteStore.Peer peer) throws Exception { onPrepareBulk.run(); }
        public void prepare(RemoteStore.Peer peer){prepares++;onPrepare.run();}
        Runnable beforeReceived = () -> {};
        public void received(RemoteStore.Peer peer,RemoteProtocol.Stream stream) {
            beforeReceived.run();
            events.add("received_"+stream.name());
        }
        public List<RemoteSession.AssetNeed> missingAssets(RemoteStore.Peer peer) throws Exception {
            events.add(priority&&!probed?"asset_probe":"assets");probed=true;
            JSONObject manifest=store.mirrored(peer.identity,peer.generation,RemoteProtocol.Stream.CONFIGURATION,"fixture");
            if(manifest==null)return Collections.emptyList();
            String hash=manifest.getString("hash");long length=manifest.getLong("length");assets.reserve(hash,length);
            return assets.isComplete(hash)?Collections.emptyList():Collections.singletonList(new RemoteSession.AssetNeed(hash,length,assets.offset(hash)));
        }
        public RemoteAssets assets(RemoteStore.Peer peer){return assets;}
        boolean failComplete;
        public void complete(RemoteStore.Peer peer)throws IOException{if(failComplete)throw new IOException("Fixture completion failed");}
    }
    /** Counts actual serialized session frames; virtual delay excludes CPU, bandwidth and route behavior. */
    private static final class WireTrace {
        long bytes,frames,acks,controlsAt,sectionBatches,sectionFallbacks,dataBatches,presenceFrames,fullProfiles,profileReferences;
        long assetAcks, dataBytes, largeDataBatches, shopImageFrames, shopPageFrames;
        final java.util.List<String> streams = new java.util.ArrayList<>();
        final java.util.List<String> compactStreams = new java.util.ArrayList<>();
        final java.util.List<String> actionFrames = new java.util.ArrayList<>();
        long compactBytes;
        boolean syncBlockOffer, syncBlockReply;
        final java.util.List<String> shopWanted = new java.util.ArrayList<>();
        boolean corruptSecondShopImage, corruptedShopImage;
        Boolean taskMediaBurstOffer, taskMediaBurstReply;
        Boolean shopIconsFirstOffer, shopIconsFirstReply;
        boolean separateMediaOffer, separateMediaReply;
        int bulkOfferFeatures, bulkAcceptedFeatures;
        boolean legacyProfileOffers;
        synchronized byte[] sent(byte[] encoded)throws IOException {
            JSONObject frame=RemoteProtocol.read(new ByteArrayInputStream(encoded));
            String kind = frame.optString("type");
            if ("hello".equals(kind) || RemoteSession.HISTORY_HELLO.equals(kind)
                    || RemoteSession.MEDIA_HELLO.equals(kind) || RemoteSession.BULK_HELLO.equals(kind))
                syncBlockOffer = frame.optInt(RemoteSession.SYNC_BLOCKS_VERSION) == 1;
            if ("hello_ack".equals(kind) || "bulk_ack".equals(kind))
                syncBlockReply = frame.optInt(RemoteSession.SYNC_BLOCKS_VERSION) == 1;
            if ("sync_block".equals(kind)) {
                compactStreams.add(frame.optString("stream"));
                compactBytes += encoded.length;
            }
            if (kind.startsWith("fixture_") || kind.startsWith("extra_time_")) actionFrames.add(kind);
            if ("points_shop_icon_image".equals(kind)) {
                if (shopImageFrames == 1 && corruptSecondShopImage) {
                    try {
                        JSONObject image = frame.getJSONObject("payload");
                        image.put(image.keys().next(), "Fixture malformed preview");
                        var malformed = new ByteArrayOutputStream();
                        RemoteProtocol.write(malformed, frame);
                        encoded = malformed.toByteArray();
                        corruptedShopImage = true;
                    } catch (org.json.JSONException invalid) {
                        throw new IOException(invalid);
                    }
                }
                shopImageFrames++;
            }
            if ("points_shop_icons_page".equals(kind)) shopPageFrames++;
            if ("points_shop_icons_want".equals(kind)) {
                var wanted = frame.optJSONObject("payload").optJSONArray("digests");
                for (int i = 0; i < wanted.length(); i++) shopWanted.add(wanted.optString(i));
            }
            if ("hello".equals(kind)) separateMediaOffer = frame.optInt("mediaLaneVersion") == 1;
            if ("hello_ack".equals(kind)) separateMediaReply = frame.optInt("mediaLaneVersion") == 1;
            if (RemoteSession.BULK_HELLO.equals(kind)) {
                taskMediaBurstOffer = frame.optInt("taskMediaBurstVersion") == 1;
                shopIconsFirstOffer = frame.optInt("pointsShopIconsFirstVersion") == 1;
                bulkOfferFeatures = frame.optInt("features");
            } else if ("bulk_ack".equals(kind)) {
                taskMediaBurstReply = frame.optInt("taskMediaBurstVersion") == 1;
                shopIconsFirstReply = frame.optInt("pointsShopIconsFirstVersion") == 1;
                bulkAcceptedFeatures = frame.optInt("features");
            }
            if (legacyProfileOffers && ("hello".equals(kind) || "hello_ack".equals(kind))
                    && frame.remove("profileDigestV1") != null) {
                ByteArrayOutputStream legacy = new ByteArrayOutputStream();
                RemoteProtocol.write(legacy, frame);
                encoded = legacy.toByteArray();
            }
            if ("profile".equals(kind)) {
                if (frame.has("profile")) fullProfiles++;
                if (frame.has("profileDigestV1")) profileReferences++;
            }
            bytes+=encoded.length;frames++;
            if (frame.has("presence")) presenceFrames++;
            String type=frame.optString("type");if(type.equals("ack")||type.endsWith("_ack"))acks++;
            if(type.equals("asset_ack"))assetAcks++;
            if(type.equals("section_batch"))sectionBatches++;
            if(type.equals("section_full"))sectionFallbacks++;
            if(type.equals("batch")||type.equals("section_batch")) {
                dataBatches++;
            dataBytes += encoded.length;
            if (RemoteProtocol.canonical(frame).getBytes(java.nio.charset.StandardCharsets.UTF_8).length >= 16 * 1024) {
                largeDataBatches++;
            }
                streams.add(frame.optString("stream"));
            }
            return encoded;
        }
        synchronized void controlsComplete(){if(controlsAt==0)controlsAt=frames;}
        synchronized JSONObject report(String scenario,int rtt,boolean priority)throws Exception {
            return new JSONObject().put("scenario",scenario).put("phasePlanVersion",priority?1:0).put("rttMs",rtt).put("wireBytes",bytes).put("frames",frames).put("acks",acks)
                    .put("framesThroughControls",controlsAt).put("serialFrameDelayThroughControlsMs",controlsAt*rtt/2)
                    .put("serialFrameDelayTotalMs",frames*rtt/2).put("model","virtual one-way half RTT per serialized frame; no real route claim");
        }
    }
    private static final class WireFrames implements PeerTransport.Connection {
        final PeerTransport.Connection delegate;final OutputStream output;
        WireFrames(PeerTransport.Connection delegate,WireTrace trace){this.delegate=delegate;
            output=new OutputStream(){final ByteArrayOutputStream pending=new ByteArrayOutputStream();
                public void write(int value){pending.write(value);}
                public void write(byte[] value,int offset,int length){pending.write(value,offset,length);}
                public void flush()throws IOException{
                    byte[] encoded=trace.sent(pending.toByteArray());pending.reset();delegate.output().write(encoded);delegate.output().flush();
                }
            };
        }
        public String authenticatedPeerIdentity(){return delegate.authenticatedPeerIdentity();}
        public InputStream input()throws IOException{return delegate.input();}public OutputStream output(){return output;}
        public void setReadTimeoutMillis(long timeout){delegate.setReadTimeoutMillis(timeout);}
        public boolean isDirect(){return delegate.isDirect();}public void close()throws IOException{delegate.close();}
    }

    private static final class FixtureIconAuthority implements com.subhub.app.remote.icons.AppIconExchange.Authority {
        private final RemoteStore store;private final String name;
        FixtureIconAuthority(RemoteStore store,String name){this.store=store;this.name=name;}
        public boolean current(RemoteStore.Peer captured){RemoteStore.Peer actual=store.peer(captured.identity,captured.generation);return actual!=null&&actual.state==RemoteStore.State.ACTIVE&&actual.localRole==captured.localRole;}
        public boolean published(RemoteStore.Peer peer,String packageName){
            if(!current(peer)||peer.localRole!=RemoteProtocol.Role.SUB||!name.equals(packageName))return false;
            for(RemoteProtocol.Change row:store.published(peer.identity,peer.generation,RemoteProtocol.Stream.APP_CATALOG))
                if(!row.deleted&&name.equals(row.key))try{return name.equals(new JSONObject(row.body).getString("package"));}catch(org.json.JSONException invalid){return false;}
            return false;
        }
        public boolean mirrored(RemoteStore.Peer peer,String packageName){
            if(!current(peer)||peer.localRole!=RemoteProtocol.Role.DOM||!name.equals(packageName))return false;
            JSONObject row=store.mirrored(peer.identity,peer.generation,RemoteProtocol.Stream.APP_CATALOG,name);
            return row!=null&&name.equals(row.optString("package"));
        }
        public List<String> wanted(RemoteStore.Peer peer){return mirrored(peer,name)?Collections.singletonList(name):Collections.emptyList();}
    }
    private static final class IconFrames implements PeerTransport.Connection {
        private final PeerTransport.Connection delegate;private final OutputStream output;
        IconFrames(PeerTransport.Connection delegate,FixtureHooks observed){this.delegate=delegate;
            output=new OutputStream(){final ByteArrayOutputStream pending=new ByteArrayOutputStream();
                public void write(int value){pending.write(value);}public void write(byte[] value,int offset,int length){pending.write(value,offset,length);}
                public void flush()throws IOException{
                    byte[] bytes=pending.toByteArray();
                    if(bytes.length>0)try{
                        JSONObject frame=RemoteProtocol.read(new ByteArrayInputStream(bytes));String type=frame.getString("type");
                        if("icon_resume".equals(type))observed.iconResumeOffset=RemoteProtocol.integer(frame,"offset");
                        if("icon_chunk".equals(type))observed.iconChunks++;if("icons_ack".equals(type))observed.iconsAck++;
                    }catch(org.json.JSONException invalid){throw new IOException(invalid);}
                    delegate.output().write(bytes);delegate.output().flush();pending.reset();
                }
            };
        }
        public String authenticatedPeerIdentity(){return delegate.authenticatedPeerIdentity();}
        public InputStream input()throws IOException{return delegate.input();}public OutputStream output(){return output;}
        public void setReadTimeoutMillis(long timeout){delegate.setReadTimeoutMillis(timeout);}public boolean isDirect(){return delegate.isDirect();}public void close()throws IOException{delegate.close();}
    }
    private static final class DropAck implements PeerTransport.Connection {
        final PeerTransport.Connection wrapped;final OutputStream output;
        DropAck(PeerTransport.Connection wrapped){this.wrapped=wrapped;
            output=new OutputStream(){final ByteArrayOutputStream pending=new ByteArrayOutputStream();
                public void write(int value){pending.write(value);}
                public void write(byte[] value,int offset,int length){pending.write(value,offset,length);}
                public void flush() throws IOException{
                    JSONObject frame=RemoteProtocol.read(new ByteArrayInputStream(pending.toByteArray()));
                    if("ack".equals(frame.optString("type")))throw new IOException("Fixture lost acknowledgement");
                    wrapped.output().write(pending.toByteArray());wrapped.output().flush();pending.reset();
                }};
        }
        public String authenticatedPeerIdentity(){return wrapped.authenticatedPeerIdentity();}
        public InputStream input() throws IOException{return wrapped.input();}
        public OutputStream output(){return output;}
        public void setReadTimeoutMillis(long value){wrapped.setReadTimeoutMillis(value);}
        public boolean isDirect(){return wrapped.isDirect();}
        public void close() throws IOException{wrapped.close();}
    }
}
