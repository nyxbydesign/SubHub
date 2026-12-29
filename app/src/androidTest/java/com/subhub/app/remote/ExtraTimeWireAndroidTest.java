package com.subhub.app.remote;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.points.PointsPeer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Real encrypted duplex transport proves negotiation and phase ordering, not just JSON encoding. */
@RunWith(AndroidJUnit4.class)
public final class ExtraTimeWireAndroidTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private String domDatabase, subDatabase, generation;
    private RemoteStore dom, sub;
    private PeerTransport dt, st;
    private ExecutorService server;
    private Hooks dh, sh;
    private final List<String> frames = Collections.synchronizedList(new ArrayList<>());
    private final AtomicLong extraTimeBytes = new AtomicLong();
    private final AtomicInteger references = new AtomicInteger(), retainedOffers = new AtomicInteger();
    private volatile boolean dropReceipt, revokeBeforeSubReceive, corruptReference;
    private volatile String dropHandshake;
    private volatile boolean malformedHello, omitControlPlan;

    @Before public void setup() throws Exception {
        domDatabase = "extra-time-wire-dom-" + UUID.randomUUID();
        subDatabase = "extra-time-wire-sub-" + UUID.randomUUID();
        dom = new RemoteStore(context, domDatabase); sub = new RemoteStore(context, subDatabase);
        dt = IrohPeerTransport.open(context, seed(), new String[0], 10_000);
        st = IrohPeerTransport.open(context, seed(), new String[0], 10_000);
        PairingInvite invite = PairingInvite.create(dt.localIdentity(), dt.inviteRoute(), 1000);
        generation = invite.id;
        TimedPairingFixture.activeDom(dom, invite, st.localIdentity(), "Synthetic Sub");
        TimedPairingFixture.activeSub(sub, invite, st.localIdentity(), "Synthetic Dom");
        dh = new Hooks(dom, st.localIdentity(), RemoteProtocol.Role.DOM, "approved-request");
        sh = new Hooks(sub, dt.localIdentity(), RemoteProtocol.Role.SUB, "new-request");
        server = Executors.newSingleThreadExecutor();
    }

    @After public void cleanup() throws Exception {
        if (dt != null) dt.close();
        if (st != null) st.close();
        if (server != null) { server.shutdownNow(); assertTrue(server.awaitTermination(10, TimeUnit.SECONDS)); }
        if (dom != null) dom.close();
        if (sub != null) sub.close();
        if (domDatabase != null) context.deleteDatabase(domDatabase);
        if (subDatabase != null) context.deleteDatabase(subDatabase);
    }

    @Test public void negotiatedPhaseRunsBeforeDrainForBothInitiatorsAndPhasePlans() throws Exception {
        for (boolean priority : new boolean[]{false, true}) for (boolean domInitiates : new boolean[]{false, true}) {
            dh.priority = sh.priority = priority; frames.clear();
            exchange(domInitiates).success(); versions("1");
            assertEquals(Set.of("new-request"), dh.endpoint.applied);
            assertEquals(Set.of("approved-request"), sh.endpoint.applied);
            assertEquals(2, Collections.frequency(frames, "extra_time_state"));
            assertEquals(2, Collections.frequency(frames, "extra_time_receipt"));
            assertTrue(frames.indexOf("extra_time_complete_ack") < frames.indexOf("done"));
        }
    }

    @Test public void pointsFollowsExtraTimeAndLegacyPeerSkipsThePhase() throws Exception {
        dh.pointsVersion = sh.pointsVersion = PointsPeer.VERSION;
        dh.timedEffects = true;
        for (boolean domInitiates : new boolean[]{true, false}) {
            sh.timedEffects = true;
            assertPointsPhase(domInitiates, "1");
            sh.timedEffects = false;
            assertPointsPhase(domInitiates, "0");
        }

        sh.pointsVersion = 0;
        for (boolean domInitiates : new boolean[]{true, false}) {
            frames.clear();
            exchange(domInitiates).success();
            assertEquals("0", dom.metadata(st.localIdentity(), generation, "points_version", "0"));
            assertEquals("0", sub.metadata(dt.localIdentity(), generation, "points_version", "0"));
            assertFalse(frames.contains("points:DOM"));
            assertFalse(frames.contains("points:SUB"));
            assertTrue(frames.contains("done_ack"));
        }
    }

    private void assertPointsPhase(boolean domInitiates, String timedEffects) throws Exception {
        frames.clear();
        exchange(domInitiates).success();
        assertEquals("1", dom.metadata(st.localIdentity(), generation, PointsPeer.CAPABILITY, "missing"));
        assertEquals("1", sub.metadata(dt.localIdentity(), generation, PointsPeer.CAPABILITY, "missing"));
        assertEquals(timedEffects, dom.metadata(st.localIdentity(), generation, PointsPeer.TIMED_EFFECTS, "missing"));
        assertEquals(timedEffects, sub.metadata(dt.localIdentity(), generation, PointsPeer.TIMED_EFFECTS, "missing"));
        int extraTime = frames.indexOf("extra_time_complete_ack");
        assertTrue(extraTime >= 0);
        assertTrue(extraTime < frames.indexOf("points:DOM"));
        assertTrue(extraTime < frames.indexOf("points:SUB"));
        assertTrue(frames.indexOf("points:DOM") < frames.indexOf("done"));
        assertTrue(frames.indexOf("points:SUB") < frames.indexOf("done_ack"));
    }

    @Test public void earlyPhaseKeepsCoreFirstAndPreservesLegacyOrderForEitherInitiator() throws Exception {
        int revision = 0;
        for (int controlPlan = 0; controlPlan < 3; controlPlan++) {
            dh.priority = sh.priority = controlPlan != 0;
            omitControlPlan = controlPlan == 1;
            for (boolean domInitiates : new boolean[]{false, true}) {
                for (boolean domSupports : new boolean[]{false, true}) {
                    for (boolean subSupports : new boolean[]{false, true}) {
                        dh.earlyVersion = domSupports ? 1 : 0;
                        sh.earlyVersion = subSupports ? 1 : 0;
                        revision++;
                        dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION,
                                "desired", new JSONObject().put("revision", revision), false, revision);
                        sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.STATS,
                                "history", new JSONObject().put("count", revision), false, revision);
                        frames.clear();
                        exchange(domInitiates).success();
                        versions("1");
                        int core = frames.indexOf("batch:CONFIGURATION");
                        int bulk = frames.indexOf("batch:STATS");
                        int extraStart = frames.indexOf("extra_time_status");
                        int extraEnd = frames.indexOf("extra_time_complete_ack");
                        assertTrue(frames.toString(), core >= 0 && bulk >= 0 && extraStart >= 0 && extraEnd >= 0);
                        assertTrue(frames.toString(), core < extraStart);
                        boolean early = domSupports && subSupports;
                        if (early) assertTrue(frames.toString(), extraEnd < bulk);
                        else assertTrue(frames.toString(), bulk < extraStart);
                        for (RemoteProtocol.Role role : RemoteProtocol.Role.values()) {
                            int control = frames.indexOf("control:" + role.name());
                            if (controlPlan == 0) assertEquals(-1, control);
                            else {
                                assertTrue(frames.toString(), core < control && control < extraEnd);
                                if (early || controlPlan == 2) assertTrue(frames.toString(), control < bulk);
                                else assertTrue(frames.toString(), bulk < control);
                            }
                        }
                        assertEquals(2, Collections.frequency(frames, "extra_time_receipt"));
                    }
                }
            }
        }
    }

    @Test public void onlyPendingSubConfigurationKeepsExtraTimeAfterBulk() throws Exception {
        dh.earlyVersion = sh.earlyVersion = 1;
        int revision = 0;
        for (boolean domInitiates : new boolean[]{false, true}) {
            for (boolean subMissing : new boolean[]{false, true}) {
                sh.missingReadinessAsset = subMissing;
                dh.missingReadinessAsset = !subMissing;
                dom.publish(st.localIdentity(), generation, RemoteProtocol.Stream.CONFIGURATION,
                        "desired", new JSONObject().put("revision", ++revision), false, revision);
                sub.publish(dt.localIdentity(), generation, RemoteProtocol.Stream.STATS,
                        "history", new JSONObject().put("count", revision), false, revision);
                frames.clear();
                exchange(domInitiates).success();
                int asset = frames.indexOf("asset_unavailable");
                int bulk = frames.indexOf("batch:STATS");
                int extra = frames.indexOf("extra_time_status");
                assertTrue(frames.toString(), asset >= 0 && bulk >= 0 && extra > asset);
                if (subMissing) assertTrue(frames.toString(), bulk < extra);
                else assertTrue(frames.toString(), extra < bulk);
            }
        }
    }

    @Test public void legacyPeerSkipsPhaseInBothDirectionsAndClearsOldCapability() throws Exception {
        dh.earlyVersion = sh.earlyVersion = 1;
        for (boolean domSupports : new boolean[]{false, true}) for (boolean domInitiates : new boolean[]{false, true}) {
            dh.version = domSupports ? 1 : 0; sh.version = domSupports ? 0 : 1;
            dom.putMetadata(st.localIdentity(), generation, "extra_time_version", "1");
            sub.putMetadata(dt.localIdentity(), generation, "extra_time_version", "1");
            frames.clear(); exchange(domInitiates).success(); versions("0");
            assertEquals(0, dh.calls); assertEquals(0, sh.calls);
            for (String frame : frames) assertFalse(frame.startsWith("extra_time_"));
        }
    }

    @Test public void failedHandshakePreservesOnlyPreviouslyNegotiatedCapability() throws Exception {
        // A failed first contact must never invent support for an unknown peer.
        versions("missing");
        dropHandshake = "hello";
        for (boolean domInitiates : new boolean[]{false, true}) {
            frames.clear();
            Outcome failed = exchange(domInitiates);
            assertNotNull(failed.client); assertNotNull(failed.server);
            versions("missing");
            for (String frame : frames) assertFalse(frame.startsWith("extra_time_"));
        }
        dropHandshake = null;
        exchange(true).success(); versions("1");

        // Retry failures are connection failures, not evidence that either app lost support.
        for (String handshake : new String[]{"hello", "hello_ack"}) {
            dropHandshake = handshake;
            for (boolean domInitiates : new boolean[]{false, true}) {
                int previousDomCalls = dh.calls, previousSubCalls = sh.calls;
                frames.clear();
                Outcome failed = exchange(domInitiates);
                assertNotNull(failed.client); assertNotNull(failed.server);
                versions("1");
                assertEquals(previousDomCalls, dh.calls); assertEquals(previousSubCalls, sh.calls);
                for (String frame : frames) assertFalse(frame.startsWith("extra_time_"));
            }
        }
        dropHandshake = null;
        // A valid authenticated envelope with an invalid capability fails inside incoming()
        // before assignment. It must not erase compatibility from a prior valid negotiation.
        malformedHello = true;
        for (boolean domInitiates : new boolean[]{false, true}) {
            int previousDomCalls = dh.calls, previousSubCalls = sh.calls;
            frames.clear();
            Outcome failed = exchange(domInitiates);
            assertNotNull(failed.client); assertNotNull(failed.server);
            versions("1");
            assertEquals(previousDomCalls, dh.calls); assertEquals(previousSubCalls, sh.calls);
            for (String frame : frames) assertFalse(frame.startsWith("extra_time_"));
        }
        malformedHello = false;
        dh.version = 0;
        frames.clear(); exchange(false).success(); versions("0");
        for (String frame : frames) assertFalse(frame.startsWith("extra_time_"));
        dh.version = 1;
        frames.clear(); exchange(true).success(); versions("1");
        assertTrue(frames.contains("extra_time_state"));
    }

    @Test public void lostReceiptReconnectDoesNotRepeatCommittedApplication() throws Exception {
        dropReceipt = true;
        Outcome first = exchange(true);
        assertNotNull(first.client); assertNotNull(first.server);
        assertEquals(Set.of("approved-request"), sh.endpoint.applied);
        assertEquals(1, sh.endpoint.applications);
        dropReceipt = false; frames.clear();
        exchange(false).success();
        assertEquals(1, sh.endpoint.applications);
        assertEquals(1, dh.endpoint.applications);
    }

    @Test public void failedDurabilityIsNotAcknowledgedOrMarkedApplied() throws Exception {
        sh.endpoint.failCommit = true;
        Outcome result = exchange(true);
        assertNotNull(result.client); assertNotNull(result.server);
        assertTrue(sh.endpoint.applied.isEmpty());
        assertFalse(frames.contains("extra_time_receipt"));
        assertFalse(frames.contains("done"));
    }

    @Test public void revokedPairCannotApplyInFlightDecision() throws Exception {
        revokeBeforeSubReceive = true;
        Outcome result = exchange(true);
        assertNotNull(result.client); assertNotNull(result.server);
        assertEquals(RemoteStore.State.REVOKED, sub.peer(dt.localIdentity(), generation).state);
        assertTrue(sh.endpoint.applied.isEmpty());
        assertFalse(frames.contains("extra_time_receipt"));
    }

    @Test public void subDisabledAvailabilityExchangesNoPrivateRequestState() throws Exception {
        configureReferenceFixture();
        exchange(true).success();
        resetWire();
        sh.endpoint.allowed = false;
        exchange(false).success();
        assertFalse(frames.contains("extra_time_state"));
        assertEquals(0, retainedOffers.get());
        assertEquals(1, dh.endpoint.applications);
        assertEquals(1, sh.endpoint.applications);

        resetWire();
        sh.endpoint.allowed = true;
        dh.endpoint.allowed = false;
        exchange(true).success();
        assertFalse(frames.contains("extra_time_state"));
        assertEquals(0, retainedOffers.get());
        assertEquals(1, dh.endpoint.applications);
        assertEquals(1, sh.endpoint.applications);
    }

    @Test public void retainedStateCutsIdleBytesAndKeepsChangedOrLegacySnapshots() throws Exception {
        configureReferenceFixture();
        exchange(true).success(); // Neither endpoint has retained the other's exact snapshot.
        long fullBytes = extraTimeBytes.get();
        assertEquals(0, references.get());
        assertEquals(2, Collections.frequency(frames, "extra_time_receipt"));

        resetWire();
        exchange(false).success();
        long unchangedBytes = extraTimeBytes.get();
        assertEquals(2, references.get());
        assertEquals(2, retainedOffers.get());
        assertEquals(2, Collections.frequency(frames, "extra_time_receipt"));
        assertTrue("Actual framed Extra Time bytes " + unchangedBytes + " vs " + fullBytes, unchangedBytes * 3 < fullBytes * 2);
        android.util.Log.i("ExtraTimeWire", "fullBytes=" + fullBytes + " unchangedBytes=" + unchangedBytes);

        resetWire();
        dh.endpoint.record = "approved-request-edited";
        exchange(true).success();
        assertEquals(1, references.get()); // Only the unchanged Sub state can be a reference.
        assertEquals(Set.of("approved-request", "approved-request-edited"), sh.endpoint.applied);

        resetWire();
        sh.endpoint.retained = null; // No reproducible local basis after reset or pruning.
        exchange(false).success();
        assertEquals(1, references.get());
        assertEquals(2, sh.endpoint.applications);

        for (boolean domInitiates : new boolean[]{true, false}) {
            resetWire();
            sh.referenceVersion = 0;
            exchange(domInitiates).success();
            assertEquals(0, retainedOffers.get());
            assertEquals(0, references.get());
            assertEquals(2, Collections.frequency(frames, "extra_time_receipt"));
        }
    }

    @Test public void referenceStillRequiresValidationAndDurableReceipt() throws Exception {
        configureReferenceFixture();
        exchange(true).success();
        resetWire();
        corruptReference = true;
        Outcome unknown = exchange(true);
        assertNotNull(unknown.client);
        assertNotNull(unknown.server);
        assertFalse(frames.contains("extra_time_receipt"));
        assertEquals(1, sh.endpoint.receives);

        resetWire();
        corruptReference = false;
        sh.endpoint.failCommit = true;
        Outcome failed = exchange(false);
        assertNotNull(failed.client);
        assertNotNull(failed.server);
        assertFalse(frames.contains("extra_time_receipt"));
        assertEquals(2, sh.endpoint.receives);

        resetWire();
        sh.endpoint.failCommit = false;
        dropReceipt = true;
        Outcome lost = exchange(true);
        assertNotNull(lost.client);
        assertNotNull(lost.server);
        assertEquals(1, sh.endpoint.applications);

        resetWire();
        dropReceipt = false;
        exchange(false).success();
        assertEquals(2, references.get());
        assertEquals(1, sh.endpoint.applications);
        assertEquals(1, dh.endpoint.applications);
    }

    @Test public void retainedProjectionReadsCurrentDayAndSkipsUnchangedPreferenceCommits() throws Exception {
        String scope = ExtraTimeRequests.scope(dom.peer(st.localIdentity(), generation));
        SharedPreferences stored = context.getSharedPreferences(ExtraTimeStore.PREFS, 0);
        try {
            long now = System.currentTimeMillis();
            int utcHour = Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC).getHour();
            ZoneOffset zone = ZoneOffset.ofHours(utcHour < 12 ? 8 : -8);
            ExtraTimeStore.Row old = pendingRow("old", now - 86_400_000L, zone);
            ExtraTimeStore.Row current = pendingRow("current", now, zone);
            new ExtraTimeStore(context).save(scope, List.of(old, current));

            AtomicInteger edits = new AtomicInteger();
            SharedPreferences observed = (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
                    new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> {
                        if ("edit".equals(method.getName())) edits.incrementAndGet();
                        return method.invoke(stored, args);
                    });
            Context observingContext = new ContextWrapper(context) {
                @Override public Context getApplicationContext() { return this; }
                @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                    return ExtraTimeStore.PREFS.equals(name) ? observed : super.getSharedPreferences(name, mode);
                }
            };
            ExtraTimePeer.Endpoint endpoint = ExtraTimeRequests.endpoint(observingContext, dom, dt.localIdentity(),
                    dom.peer(st.localIdentity(), generation));
            JSONObject retained = endpoint.retainedSnapshot();
            assertEquals(1, retained.getJSONArray("rows").length());
            assertEquals("current", retained.getJSONArray("rows").getJSONObject(0).getString("id"));
            assertEquals(RemoteProtocol.canonical(endpoint.snapshot()), RemoteProtocol.canonical(retained));
            endpoint.receive(retained);
            assertEquals(0, edits.get());

            JSONObject expired = new JSONObject().put("schema", 1).put("rows",
                    new JSONArray().put(current.state("EXPIRED", 0, 0).json(false)));
            endpoint.receive(expired);
            endpoint.receive(expired);
            assertEquals(1, edits.get());
            assertEquals("EXPIRED", new ExtraTimeStore(context).load(scope).get(1).state);
        } finally {
            assertTrue(stored.edit().remove(scope).commit());
        }
    }

    private static ExtraTimeStore.Row pendingRow(String id, long at, ZoneOffset zone) {
        return new ExtraTimeStore.Row(id, "com.example.reader", "Reader",
                Instant.ofEpochMilli(at).atOffset(zone).toLocalDate().toString(), zone.getId(), "a".repeat(64),
                at, 60_000L, 15, "PENDING", 0, 0, 100, "EUR");
    }

    private void configureReferenceFixture() {
        dh.referenceVersion = sh.referenceVersion = ExtraTimePeer.STATE_REFERENCE_VERSION;
        dh.splitLanes = sh.splitLanes = true;
        dh.endpoint.largeSnapshot = sh.endpoint.largeSnapshot = true;
    }

    private void resetWire() {
        frames.clear();
        extraTimeBytes.set(0);
        references.set(0);
        retainedOffers.set(0);
    }

    private final class Hooks implements RemoteSession.Hooks {
        final Endpoint endpoint;
        int version = 1, earlyVersion, referenceVersion, calls, pointsVersion;
        boolean priority, missingReadinessAsset, splitLanes, timedEffects;
        Hooks(RemoteStore store, String remote, RemoteProtocol.Role role, String record) {
            endpoint = new Endpoint(store, remote, role, record);
        }
        public int extraTimeVersion() { return version; }
        public int extraTimePriorityVersion() { return earlyVersion; }
        public int extraTimeStateReferenceVersion() { return referenceVersion; }
        public boolean splitLanes() { return splitLanes; }
        public int sessionControlVersion() { return priority ? 1 : 0; }
        public void sessionControl(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline, boolean ready) {
            sessionControl(connection, peer, deadline);
        }
        public void sessionControl(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) {
            frames.add("control:" + peer.localRole.name());
        }
        public void extraTime(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
                boolean stateReferences) throws Exception {
            calls++; ExtraTimePeer.exchange(endpoint, connection, peer, deadline, stateReferences);
        }
        public int pointsVersion() { return pointsVersion; }
        @Override public boolean pointsTimedEffectsSupported() { return timedEffects; }
        public boolean points(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) {
            frames.add("points:" + peer.localRole.name());
            return false;
        }
        public void prepare(RemoteStore.Peer peer) { }
        public void received(RemoteStore.Peer peer, RemoteProtocol.Stream stream) { }
        public List<RemoteSession.AssetNeed> missingAssets(RemoteStore.Peer peer) {
            return missingReadinessAsset
                    ? List.of(new RemoteSession.AssetNeed("a".repeat(64), 123, 0))
                    : Collections.emptyList();
        }
        public RemoteAssets assets(RemoteStore.Peer peer) { return null; }
        public void complete(RemoteStore.Peer peer) { }
    }

    private final class Endpoint implements ExtraTimePeer.Endpoint {
        final RemoteStore authority;
        final String remote;
        String record;
        final RemoteProtocol.Role role;
        final Set<String> applied = new HashSet<>();
        JSONObject retained;
        int applications, receives;
        boolean allowed = true, failCommit, largeSnapshot;
        Endpoint(RemoteStore authority, String remote, RemoteProtocol.Role role, String record) {
            this.authority = authority; this.remote = remote; this.role = role; this.record = record;
        }
        public JSONObject snapshot() throws Exception {
            requireActive();
            JSONObject snapshot = new JSONObject().put("id", record);
            if (largeSnapshot) {
                JSONArray rows = new JSONArray();
                for (int i = 0; i < 12; i++) {
                    String identity = RemoteProtocol.sha256((record + i).getBytes(StandardCharsets.UTF_8));
                    rows.put(new JSONObject().put("id", identity.substring(0, 32)).put("config", identity)
                            .put("package", "com.example.fixture" + i).put("state", "APPROVED").put("minutes", 15));
                }
                snapshot.put("rows", rows);
            }
            return snapshot;
        }
        public JSONObject retainedSnapshot() { return retained; }
        public void receive(JSONObject value) throws Exception {
            requireActive();
            receives++;
            if (failCommit) throw new IOException("Synthetic failed durable write");
            retained = value;
            if (applied.add(value.getString("id"))) applications++;
        }
        public boolean enabled() { return allowed; }
        public void requireActive() {
            RemoteStore.Peer current = authority.peer(remote, generation);
            if (current == null || current.state != RemoteStore.State.ACTIVE || current.localRole != role)
                throw new SecurityException("Synthetic pairing revoked");
        }
    }

    private static final class Outcome {
        Exception client, server;
        void success() { assertNull(String.valueOf(client), client); assertNull(String.valueOf(server), server); }
    }

    private Outcome exchange(boolean domInitiates) throws Exception {
        PeerTransport source = domInitiates ? dt : st, target = domInitiates ? st : dt;
        RemoteStore sourceStore = domInitiates ? dom : sub, targetStore = domInitiates ? sub : dom;
        Hooks sourceHooks = domInitiates ? dh : sh, targetHooks = domInitiates ? sh : dh;
        RemoteSession outgoing = new RemoteSession(sourceStore, source, sourceHooks);
        RemoteSession incoming = new RemoteSession(targetStore, target, targetHooks);
        Outcome outcome = new Outcome();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        Future<?> serving = server.submit(() -> {
            try (PeerTransport.Connection raw = target.accept(10_000)) {
                PeerTransport.Connection observed = new Observe(raw);
                incoming.incoming(observed, RemoteProtocol.read(observed.input()), deadline);
            } catch (Exception failure) { outcome.server = failure; }
        });
        try (PeerTransport.Connection raw = source.connect(target.localIdentity(), target.inviteRoute(), 10_000)) {
            outgoing.outgoing(new Observe(raw), sourceStore.peer(target.localIdentity(), generation), deadline);
        } catch (Exception failure) { outcome.client = failure; }
        serving.get(25, TimeUnit.SECONDS);
        return outcome;
    }

    private final class Observe implements PeerTransport.Connection {
        final PeerTransport.Connection wrapped;
        final OutputStream output;
        Observe(PeerTransport.Connection wrapped) {
            this.wrapped = wrapped;
            output = new OutputStream() {
                final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                public void write(int value) { buffer.write(value); }
                public void write(byte[] bytes, int offset, int length) { buffer.write(bytes, offset, length); }
                public void flush() throws IOException {
                    JSONObject value = RemoteProtocol.read(new ByteArrayInputStream(buffer.toByteArray()));
                    String type = value.optString("type");
                    frames.add("batch".equals(type) ? "batch:" + value.optString("stream") : type);
                    if (type.startsWith("extra_time_")) {
                        extraTimeBytes.addAndGet(buffer.size());
                        if (value.has("retainedState")) retainedOffers.incrementAndGet();
                        if (value.has("stateReference")) {
                            references.incrementAndGet();
                            if (corruptReference) try { value.put("stateReference", "0".repeat(64)); }
                            catch (org.json.JSONException invalid) { throw new IOException(invalid); }
                        }
                    }
                    if (type.equals(dropHandshake)) throw new IOException("Synthetic lost handshake");
                    if (omitControlPlan && "hello".equals(type)) value.remove("phasePlanVersion");
                    if (malformedHello && "hello".equals(type)) {
                        try { value.put("extraTimeVersion", 0); }
                        catch (org.json.JSONException invalid) { throw new IOException(invalid); }
                    }
                    if (dropReceipt && "extra_time_receipt".equals(type)) throw new IOException("Synthetic lost receipt");
                    if (revokeBeforeSubReceive && "extra_time_state".equals(type)) {
                        revokeBeforeSubReceive = false; sub.revoke(dt.localIdentity(), generation);
                    }
                    RemoteProtocol.write(wrapped.output(), value); buffer.reset();
                }
            };
        }
        public String authenticatedPeerIdentity() { return wrapped.authenticatedPeerIdentity(); }
        public InputStream input() throws IOException { return wrapped.input(); }
        public OutputStream output() { return output; }
        public void setReadTimeoutMillis(long timeout) { wrapped.setReadTimeoutMillis(timeout); }
        public boolean isDirect() { return wrapped.isDirect(); }
        public void close() throws IOException { wrapped.close(); }
    }

    private void versions(String expected) {
        assertEquals(expected, dom.metadata(st.localIdentity(), generation, "extra_time_version", "missing"));
        assertEquals(expected, sub.metadata(dt.localIdentity(), generation, "extra_time_version", "missing"));
    }
    private static byte[] seed() { byte[] seed = new byte[32]; new SecureRandom().nextBytes(seed); return seed; }
}
