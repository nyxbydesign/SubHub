package com.subhub.app.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.people.PersonId;
import com.subhub.app.points.PointsPeer;
import com.subhub.app.points.PointsRepository;
import com.subhub.app.points.PointsRepository.Effect;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.points.PointsRepository.Request;
import com.subhub.app.points.PointsRepository.Status;
import com.subhub.app.points.PointsRepository.ViewState;
import com.subhub.app.tasks.TaskPeer;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Uses the real repositories and pairing guards. Wire negotiation is covered separately. */
@RunWith(AndroidJUnit4.class)
public final class PointsRepositoryAndroidTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test public void manualDebtProjectsToCompatibleSubAndLegacyPeerSeesNoSpendablePoints() throws Exception {
        SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        List<String> ownedKeys = new ArrayList<>();
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            enable(sub, subPeer, points, ownedKeys);
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            enable(dom, domPeer, points, ownedKeys);
            PointsRepository author = new PointsRepository(context);
            author.remove(fixture.subPerson, 7, "Corrected the opening balance");
            assertBalances(author.state(fixture.subPerson), -7, 0);

            PointsRepository legacy = transfer(fixture, dom, domPeer, sub, subPeer, true);
            assertBalances(legacy.state(PersonId.LOCAL), 0, 0);
            assertHistory(legacy.state(PersonId.LOCAL), -7, "Corrected the opening balance");

            JSONObject legacyPage = PointsRepository.outgoingPage(context, sub, subPeer);
            fixture.switchDom();
            enableRefusalCosts(dom, domPeer);
            JSONObject debt = PointsRepository.acceptPage(context, dom, domPeer, legacyPage);
            assertEquals(7, debt.getJSONObject("ledger").getLong("pointsDebt"));
            String debtWire = debt.toString();
            fixture.switchSub();
            assertEquals("Invalid Points debt", assertThrows(org.json.JSONException.class,
                    () -> PointsRepository.acceptProjection(context, sub, subPeer, new JSONObject(debtWire))).getMessage());
            assertBalances(new PointsRepository(context).state(PersonId.LOCAL), 0, 0);

            enableRefusalCosts(sub, subPeer);
            assertFalse(PointsRepository.acceptProjection(context, sub, subPeer, new JSONObject(debtWire)));
            ViewState modern = new PointsRepository(context).state(PersonId.LOCAL);
            assertBalances(modern, -7, 0);
            assertEquals(1, modern.history().size());
            assertEquals(0, modern.spent());

            fixture.switchDom();
            author = new PointsRepository(context);
            author.grant(fixture.subPerson, 10, "Grant after correction");
            PointsRepository settled = transfer(fixture, dom, domPeer, sub, subPeer, true);
            assertBalances(settled.state(PersonId.LOCAL), 3, 0);
        } finally {
            SharedPreferences.Editor cleanup = points.edit();
            for (String key : ownedKeys) cleanup.remove(key);
            assertTrue(cleanup.commit());
        }
    }

    @Test public void settledProjectionReferenceRequiresDurableAcceptedStateAndRecoversAfterReset() throws Exception {
        SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        List<String> ownedKeys = new ArrayList<>();
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            enable(sub, subPeer, points, ownedKeys);
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            enable(dom, domPeer, points, ownedKeys);
            PointsRepository author = new PointsRepository(context);
            author.grant(fixture.subPerson, 25, "Projection reference credit");
            author.saveItem(fixture.subPerson, new Item("", "Choose a film", "", 7,
                    "movie", Effect.CUSTOM, List.of(), 0));
            transfer(fixture, dom, domPeer, sub, subPeer, false);

            JSONObject initialPage = PointsRepository.outgoingPage(context, sub, subPeer);
            fixture.switchDom();
            JSONObject settled = PointsRepository.acceptPage(context, dom, domPeer, initialPage);
            assertEquals(0, settled.getJSONArray("historyPage").length());
            String head = RemoteProtocol.sha256(RemoteProtocol.canonical(settled).getBytes(StandardCharsets.UTF_8));
            fixture.switchSub();
            PointsWire full = new PointsWire(subPeer, "points_projection", settled);
            assertFalse(full.exchange(context, sub, subPeer));
            assertFalse(full.sentPayload().has("projectionHead"));
            String subKey = ownedKeys.get(0);
            assertEquals(head, new JSONObject(points.getString(subKey, "")).getString("projectionHead"));

            JSONObject reference = new JSONObject().put("projectionHead", head);
            PointsWire confirmed = new PointsWire(subPeer, "points_projection", reference);
            assertFalse(confirmed.exchange(context, sub, subPeer));
            JSONObject retained = confirmed.sentPayload();
            assertEquals(head, retained.getString("projectionHead"));
            fixture.switchDom();
            PointsWire compact = new PointsWire(domPeer, "points_operations", retained);
            assertFalse(compact.exchange(context, dom, domPeer));
            assertEquals(RemoteProtocol.canonical(reference), RemoteProtocol.canonical(compact.sentPayload()));

            fixture.switchSub();
            assertTrue(points.edit().remove(subKey).commit());
            PointsWire stale = new PointsWire(subPeer, "points_projection", reference);
            assertThrows(SecurityException.class, () -> stale.exchange(context, sub, subPeer));
            JSONObject reset = stale.sentPayload();
            assertFalse(reset.has("projectionHead"));
            assertEquals(0, reset.getInt("historyThrough"));
            fixture.switchDom();
            PointsWire restoredProjection = new PointsWire(domPeer, "points_operations", reset);
            assertFalse(restoredProjection.exchange(context, dom, domPeer));
            JSONObject restored = restoredProjection.sentPayload();
            assertFalse(restored.has("projectionHead"));
            assertEquals(1, restored.getJSONArray("historyPage").length());
            fixture.switchSub();
            assertFalse(new PointsWire(subPeer, "points_projection", restored).exchange(context, sub, subPeer));
            assertBalances(new PointsRepository(context).state(PersonId.LOCAL), 25, 0);
        } finally {
            SharedPreferences.Editor cleanup = points.edit();
            for (String key : ownedKeys) cleanup.remove(key);
            assertTrue(cleanup.commit());
        }
    }

    @Test public void compactCatalogPersistsAnEditWithTheExistingPurchaseReceipt() throws Exception {
        SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        List<String> ownedKeys = new ArrayList<>();
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            enable(sub, subPeer, points, ownedKeys);
            JSONObject initialRequest = PointsRepository.outgoingPage(context, sub, subPeer);
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            enable(dom, domPeer, points, ownedKeys);
            PointsRepository author = new PointsRepository(context);
            author.grant(fixture.subPerson, 100, "Catalog fixture credit");
            for (int i = 0; i < 24; i++) {
                author.saveItem(fixture.subPerson, new Item("", "Movie selection " + i,
                        "Synthetic choice " + UUID.randomUUID(), 7 + i,
                        "movie", Effect.CUSTOM, List.of(), 0));
            }
            PointsWire initial = new PointsWire(domPeer, "points_operations", initialRequest);
            assertFalse(initial.exchange(context, dom, domPeer, true));
            JSONObject full = initial.sentPayload();
            assertFalse(full.has("catalogBlock"));

            fixture.switchSub();
            assertFalse(new PointsWire(subPeer, "points_projection", full).exchange(context, sub, subPeer, true));
            PointsRepository buyer = new PointsRepository(context);
            List<Item> retained = buyer.state(PersonId.LOCAL).items();
            buyer.buy(PersonId.LOCAL, retained.get(0));
            JSONObject request = PointsRepository.outgoingPage(context, sub, subPeer);
            String purchase = request.getJSONArray("operations").getJSONObject(0).getString("id");
            String subKey = ownedKeys.get(0);
            String before = points.getString(subKey, "");

            fixture.switchDom();
            Item edited = retained.get(7);
            author.saveItem(fixture.subPerson, new Item(edited.id(), edited.title(), edited.description(), 41,
                    edited.icon(), edited.effect(), edited.targets(), edited.minutes(), edited.approvalRequired()));
            PointsWire response = new PointsWire(domPeer, "points_operations", request);
            assertFalse(response.exchange(context, dom, domPeer, true));
            JSONObject compact = response.sentPayload();
            assertEquals(1, compact.getJSONObject("catalogBlock").getJSONArray("changes").length());
            assertEquals(purchase, compact.getJSONArray("acknowledged").getString(0));
            assertEquals("buy:" + purchase, compact.getJSONArray("historyPage").getJSONObject(0).getString("id"));

            fixture.switchSub();
            PointsWire legacy = new PointsWire(subPeer, "points_projection", compact);
            assertThrows(SecurityException.class, () -> legacy.exchange(context, sub, subPeer));
            assertEquals(before, points.getString(subKey, ""));

            assertFalse(new PointsWire(subPeer, "points_projection", compact).exchange(context, sub, subPeer, true));
            ViewState settled = new PointsRepository(context).state(PersonId.LOCAL);
            assertEquals(edited.id(), settled.items().get(7).id());
            assertEquals(41, settled.items().get(7).price());
            assertEquals(7, settled.spent());
            assertBalances(settled, 93, 0);
            JSONObject stored = new JSONObject(points.getString(subKey, ""));
            assertEquals(0, stored.getJSONArray("outbox").length());
            assertEquals(2, stored.getInt("historyThrough"));
        } finally {
            SharedPreferences.Editor cleanup = points.edit();
            for (String key : ownedKeys) cleanup.remove(key);
            assertTrue(cleanup.commit());
        }
    }

    private static final class PointsWire implements PeerTransport.Connection {
        private final String peerIdentity;
        private final ByteArrayInputStream input;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        PointsWire(RemoteStore.Peer peer, String type, JSONObject payload) throws Exception {
            peerIdentity = peer.identity;
            ByteArrayOutputStream frames = new ByteArrayOutputStream();
            RemoteProtocol.write(frames, frame(peer, type, payload));
            if (peer.localRole == RemoteProtocol.Role.DOM)
                RemoteProtocol.write(frames, frame(peer, "points_complete", new JSONObject().put("more", false)));
            input = new ByteArrayInputStream(frames.toByteArray());
        }

        private static JSONObject frame(RemoteStore.Peer peer, String type, JSONObject payload) throws Exception {
            return new JSONObject().put("version", RemoteProtocol.VERSION).put("pointsVersion", PointsPeer.VERSION)
                    .put("generation", peer.generation).put("type", type).put("payload", payload);
        }

        boolean exchange(Context context, RemoteStore store, RemoteStore.Peer peer) throws Exception {
            return exchange(context, store, peer, false);
        }

        boolean exchange(Context context, RemoteStore store, RemoteStore.Peer peer, boolean syncBlocks) throws Exception {
            return PointsPeer.exchange(context, store, this, peer,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(10), () -> {
                        assertEquals(RemoteStore.State.ACTIVE, store.peer(peer.identity, peer.generation).state);
                    }, true, syncBlocks);
        }

        JSONObject sentPayload() throws Exception {
            return RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray())).getJSONObject("payload");
        }

        @Override public String authenticatedPeerIdentity() { return peerIdentity; }
        @Override public ByteArrayInputStream input() { return input; }
        @Override public ByteArrayOutputStream output() { return output; }
        @Override public void setReadTimeoutMillis(long timeoutMillis) { }
        @Override public boolean isDirect() { return true; }
        @Override public void close() { }
    }

    @Test public void purchaseReplayWaitsForDurablePointsAcrossRepositories() throws Exception {
        SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        String fixtureStore = "points_purchase_replay_" + UUID.randomUUID();
        SharedPreferences backing = context.getSharedPreferences(fixtureStore, Context.MODE_PRIVATE);
        List<String> ownedKeys = new ArrayList<>();
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            enable(sub, subPeer, points, ownedKeys);
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            enable(dom, domPeer, points, ownedKeys);
            PointsRepository author = new PointsRepository(context);
            author.grant(fixture.subPerson, 25, "Replay credit");
            author.saveItem(fixture.subPerson, new Item("", "Choose a film", "", 7,
                    "movie", Effect.CUSTOM, List.of(), 0));
            PointsRepository buyer = transfer(fixture, dom, domPeer, sub, subPeer, false);
            buyer.buy(PersonId.LOCAL, buyer.state(PersonId.LOCAL).items().get(0));
            JSONObject page = PointsRepository.outgoingPage(context, sub, subPeer);
            String purchase = page.getJSONArray("operations").getJSONObject(0).getString("id");
            fixture.switchDom();

            String key = ownedKeys.get(1);
            String before = points.getString(key, "");
            assertFalse(before.isEmpty());
            assertTrue(backing.edit().putString(key, before).commit());
            AtomicBoolean failNext = new AtomicBoolean(true);
            SharedPreferences memory = new MemoryAdvancingPreferences(backing, failNext);
            Context uncertain = new ContextWrapper(context) {
                @Override public Context getApplicationContext() { return this; }
                @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                    return "relationship_points".equals(name) ? memory : super.getSharedPreferences(name, mode);
                }
            };

            assertThrows(IllegalStateException.class, () -> PointsRepository.acceptPage(uncertain, dom, domPeer, page));
            assertFalse(before.equals(memory.getString(key, "")));
            assertEquals(before, backing.getString(key, ""));
            failNext.set(true);
            assertThrows(IllegalStateException.class, () -> PointsRepository.acceptPage(uncertain, dom, domPeer, page));
            assertEquals(before, backing.getString(key, ""));
            var uncertainSnapshot = memory.getAll();

            JSONObject projection = PointsRepository.acceptPage(uncertain, dom, domPeer, page);
            assertEquals(uncertainSnapshot.get(key), backing.getString(key, ""));
            assertFalse(uncertainSnapshot.equals(backing.getAll()));
            JSONObject saved = new JSONObject(backing.getString(key, "")).getJSONObject("ledger");
            assertEquals(purchase, projection.getJSONArray("acknowledged").getString(0));
            assertEquals("buy:" + purchase, projection.getJSONArray("historyPage").getJSONObject(0).getString("id"));
            assertEquals(18, saved.getLong("total"));
            assertEquals(7, saved.getLong("spent"));
            assertEquals(2, saved.getJSONArray("history").length());
            JSONObject replay = PointsRepository.acceptPage(uncertain, dom, domPeer, page);
            assertEquals(purchase, replay.getJSONArray("acknowledged").getString(0));
            assertEquals(saved.toString(), new JSONObject(backing.getString(key, "")).getJSONObject("ledger").toString());
        } finally {
            SharedPreferences.Editor cleanup = points.edit();
            for (String key : ownedKeys) cleanup.remove(key);
            assertTrue(cleanup.commit());
            assertTrue(context.deleteSharedPreferences(fixtureStore));
        }
    }

    @Test public void appTimeGrantDoesNotWaitForTheSessionRuntimeMonitor() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore store = RemoteFeature.get(context).store;
            RemoteStore.Peer peer = store.peers(false).stream().findFirst().orElseThrow();
            String id = UUID.randomUUID().toString();
            String day = java.time.LocalDate.now().toString();
            String zone = java.time.ZoneId.systemDefault().getId();
            java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                    var applied = worker.submit(() -> ExtraTimeRequests.applyPointsGrant(context, peer, id,
                            List.of(fixture.firstPackage, fixture.secondPackage), 5, day, zone));
                    assertTrue(applied.get(6, java.util.concurrent.TimeUnit.SECONDS));
                }
                assertTrue(ExtraTimeRequests.applyPointsGrant(context, peer, id,
                        List.of(fixture.firstPackage, fixture.secondPackage), 5, day, zone));
            } finally { worker.shutdownNow(); }
        }
    }

    @Test public void inventoryBuysUsesAndReturnsSurvivePairedReplayAndStayScoped() throws Exception {
        SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        List<String> ownedKeys = new ArrayList<>();
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            enable(sub, subPeer, points, ownedKeys);
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            enable(dom, domPeer, points, ownedKeys);
            PersonId first = fixture.subPerson;
            PersonId second = addSecondSub(dom, subPeer.identity, points, ownedKeys);
            PointsRepository author = new PointsRepository(context);
            author.grant(first, 120, "Inventory credit");
            author.grant(second, 20, "Separate Sub");
            author.saveItem(first, new Item("", "Movie night", "Choose the film.", 40,
                    "movie", Effect.CUSTOM, List.of(), 0, true));
            author.saveItem(first, new Item("", "Pick dessert", "Choose dessert.", 15,
                    "gift", Effect.CUSTOM, List.of(), 0, false));

            PointsRepository buyer = transfer(fixture, dom, domPeer, sub, subPeer, false);
            ViewState initial = buyer.state(PersonId.LOCAL);
            for (Item item : initial.items()) buyer.buy(PersonId.LOCAL, item);
            assertTrue(buyer.state(PersonId.LOCAL).inventory().isEmpty());
            assertEquals(2L, buyer.state(PersonId.LOCAL).requests().stream().filter(Request::waitingPurchase).count());
            buyer = transfer(fixture, dom, domPeer, sub, subPeer, true);
            ViewState bought = buyer.state(PersonId.LOCAL);
            assertBalances(bought, 65, 0);
            assertEquals(55, bought.spent());
            assertEquals(2, bought.inventory().size());

            var movie = bought.inventory().stream().filter(row -> row.item().approvalRequired()).findFirst().orElseThrow();
            var dessert = bought.inventory().stream().filter(row -> !row.item().approvalRequired()).findFirst().orElseThrow();
            buyer.use(PersonId.LOCAL, movie);
            buyer.use(PersonId.LOCAL, dessert);
            assertTrue(buyer.state(PersonId.LOCAL).inventory().isEmpty());
            PointsRepository busyBuyer = buyer;
            assertThrows(IllegalStateException.class, () -> busyBuyer.use(PersonId.LOCAL, dessert));
            transfer(fixture, dom, domPeer, sub, subPeer, true);
            fixture.switchDom();
            ViewState reviewing = author.state(first);
            Request pending = reviewing.requests().stream().filter(row -> row.status() == Status.PENDING).findFirst().orElseThrow();
            Request consumed = reviewing.requests().stream().filter(row -> row.status() == Status.APPROVED).findFirst().orElseThrow();
            assertTrue(pending.itemUse());
            assertTrue(consumed.itemUse());
            assertBalances(reviewing, 65, 0);
            assertThrows(IllegalStateException.class, () -> author.returnUse(second, consumed.id()));
            author.returnUse(first, consumed.id());
            author.returnUse(first, consumed.id());
            author.decide(first, pending.id(), false);
            assertTrue(author.state(second).inventory().isEmpty());

            buyer = transfer(fixture, dom, domPeer, sub, subPeer, true);
            ViewState restored = buyer.state(PersonId.LOCAL);
            assertEquals(2, restored.inventory().size());
            assertTrue(restored.returnedUses().contains(consumed.id()));
            assertEquals(Status.DENIED, status(restored, pending.id()));
            assertEquals(55, restored.spent());
            assertBalances(restored, 65, 0);
        } finally {
            SharedPreferences.Editor cleanup = points.edit();
            for (String key : ownedKeys) cleanup.remove(key);
            assertTrue(cleanup.commit());
        }
    }

    @Test public void appTimeCanBeBoughtForLaterAndAppliesOnceWithoutApproval() throws Exception {
        SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        List<String> ownedKeys = new ArrayList<>();
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            enable(sub, subPeer, points, ownedKeys);
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            enable(dom, domPeer, points, ownedKeys);
            transfer(fixture, dom, domPeer, sub, subPeer, false);
            fixture.switchDom();
            PointsRepository author = new PointsRepository(context);
            author.grant(fixture.subPerson, 25, "App time fixture");
            author.saveItem(fixture.subPerson, new Item("", "Extra app time", "Add five minutes.", 10,
                    "clock", Effect.APP_TIME, List.of(fixture.firstPackage, fixture.secondPackage), 5, false));
            PointsRepository buyer = transfer(fixture, dom, domPeer, sub, subPeer, false);
            buyer.buy(PersonId.LOCAL, buyer.state(PersonId.LOCAL).items().get(0));
            transfer(fixture, dom, domPeer, sub, subPeer, true);
            var owned = buyer.state(PersonId.LOCAL).inventory().get(0);
            assertTrue(buyer.state(PersonId.LOCAL).requests().isEmpty());
            buyer.use(PersonId.LOCAL, owned);
            JSONObject page = PointsRepository.outgoingPage(context, sub, subPeer);
            fixture.switchDom();
            JSONObject applying = PointsRepository.acceptPage(context, dom, domPeer, page);
            Request use = author.state(fixture.subPerson).requests().get(0);
            assertEquals(Status.APPLYING, use.status());
            assertBalances(author.state(fixture.subPerson), 15, 0);
            fixture.switchSub();
            assertTrue(PointsRepository.acceptProjection(context, sub, subPeer, applying));

            var finished = transfer(fixture, dom, domPeer, sub, subPeer, true).state(PersonId.LOCAL);
            assertEquals(Status.APPROVED, status(finished, use.id()));
            assertTrue(finished.inventory().isEmpty());
            assertEquals(10, finished.spent());
            assertBalances(finished, 15, 0);
            fixture.switchDom();
            assertThrows(IllegalStateException.class, () -> author.returnUse(fixture.subPerson, use.id()));
        } finally {
            SharedPreferences.Editor cleanup = points.edit();
            for (String key : ownedKeys) cleanup.remove(key);
            assertTrue(cleanup.commit());
        }
    }

    @Test public void reasonsAndPurchaseDecisionsSyncWithoutSpendingHeldPointsOrCrossingPairings() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
            List<String> ownedKeys = new ArrayList<>();
            try {
                RemoteStore sub = RemoteFeature.get(context).store;
                RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
                enable(sub, subPeer, points, ownedKeys);

                fixture.switchDom();
                RemoteStore dom = RemoteFeature.get(context).store;
                RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
                enable(dom, domPeer, points, ownedKeys);
                PersonId first = fixture.subPerson;
                PersonId second = addSecondSub(dom, subPeer.identity, points, ownedKeys);
                PointsRepository author = new PointsRepository(context);

                assertThrows(IllegalArgumentException.class, () -> author.grant(first, 100, "  "));
                assertThrows(IllegalArgumentException.class, () -> author.remove(first, 15, ""));
                assertTrue(author.state(first).history().isEmpty());
                author.grant(first, 100, "Helped prepare dinner");
                author.remove(first, 15, "Corrected a prior grant");
                author.grant(second, 12, "Other Sub's separate credit");
                author.saveItem(first, new Item("", "Pick the movie", "Choose the next film.", 40,
                        "movie", Effect.CUSTOM, List.of(), 0));

                PointsRepository buyer = transfer(fixture, dom, domPeer, sub, subPeer, false);
                ViewState initial = buyer.state(PersonId.LOCAL);
                assertBalances(initial, 85, 0);
                assertHistory(initial, 100, "Helped prepare dinner");
                assertHistory(initial, -15, "Corrected a prior grant");
                assertFalse(initial.history().stream().anyMatch(row -> row.detail().contains("Other Sub")));
                Item item = initial.items().get(0);

                buyer.request(PersonId.LOCAL, item, "");
                ViewState queued = buyer.state(PersonId.LOCAL);
                assertBalances(queued, 45, 40);
                Request firstRequest = queued.requests().get(0);
                assertEquals(Status.QUEUED, firstRequest.status());
                buyer = transfer(fixture, dom, domPeer, sub, subPeer, true);
                assertBalances(buyer.state(PersonId.LOCAL), 45, 40);
                assertEquals(Status.PENDING, status(buyer.state(PersonId.LOCAL), firstRequest.id()));
                assertFalse(request(buyer.state(PersonId.LOCAL), firstRequest.id()).cancelable());

                fixture.switchDom();
                assertBalances(author.state(first), 45, 40);
                assertThrows(IllegalStateException.class, () -> author.remove(first, 46, "Would spend the hold"));
                author.remove(first, 45, "Returned unused points");
                assertBalances(author.state(first), 0, 40);
                author.decide(first, firstRequest.id(), false);

                buyer = transfer(fixture, dom, domPeer, sub, subPeer, false);
                assertBalances(buyer.state(PersonId.LOCAL), 40, 0);
                assertEquals(Status.DENIED, status(buyer.state(PersonId.LOCAL), firstRequest.id()));
                buyer.request(PersonId.LOCAL, item, "");
                Request secondRequest = buyer.state(PersonId.LOCAL).requests().stream()
                        .filter(row -> row.status() == Status.QUEUED).findFirst().orElseThrow();
                transfer(fixture, dom, domPeer, sub, subPeer, false);

                fixture.switchDom();
                author.decide(first, secondRequest.id(), true);
                assertThrows(IllegalStateException.class, () -> author.decide(first, secondRequest.id(), true));
                assertBalances(author.state(second), 12, 0);
                assertTrue(author.state(second).requests().isEmpty());
                assertHistory(author.state(second), 12, "Other Sub's separate credit");

                buyer = transfer(fixture, dom, domPeer, sub, subPeer, false);
                ViewState settled = buyer.state(PersonId.LOCAL);
                assertBalances(settled, 0, 0);
                assertEquals(Status.APPROVED, status(settled, secondRequest.id()));
                assertHistory(settled, -45, "Returned unused points");
                assertEquals(1L, settled.history().stream()
                        .filter(row -> row.points() == -40 && row.label().equals("Pick the movie")).count());

                sub.putMetadata(subPeer.identity, subPeer.generation, PointsPeer.CANCELLATION, "1");
                dom.putMetadata(domPeer.identity, domPeer.generation, PointsPeer.CANCELLATION, "1");
                fixture.switchDom();
                author.grant(first, 80, "Cancellation fixture");
                buyer = transfer(fixture, dom, domPeer, sub, subPeer, false);
                for (boolean firstSync : new boolean[]{false, true}) {
                    buyer.request(PersonId.LOCAL, item, "");
                    Request open = buyer.state(PersonId.LOCAL).requests().stream()
                            .filter(row -> row.status() == Status.QUEUED).findFirst().orElseThrow();
                    if (firstSync) buyer = transfer(fixture, dom, domPeer, sub, subPeer, false);
                    assertTrue(request(buyer.state(PersonId.LOCAL), open.id()).cancelable());
                    buyer.cancel(PersonId.LOCAL, open.id());
                    assertEquals(Status.CANCELLING, status(buyer.state(PersonId.LOCAL), open.id()));
                    assertBalances(buyer.state(PersonId.LOCAL), 40, 40);
                    buyer = transfer(fixture, dom, domPeer, sub, subPeer, true);
                    assertEquals(Status.CANCELLED, status(buyer.state(PersonId.LOCAL), open.id()));
                    assertBalances(buyer.state(PersonId.LOCAL), 80, 0);
                }

                buyer.request(PersonId.LOCAL, item, "");
                Request race = buyer.state(PersonId.LOCAL).requests().stream()
                        .filter(row -> row.status() == Status.QUEUED).findFirst().orElseThrow();
                buyer = transfer(fixture, dom, domPeer, sub, subPeer, false);
                fixture.switchDom();
                author.decide(first, race.id(), true);
                fixture.switchSub();
                buyer.cancel(PersonId.LOCAL, race.id());
                buyer = transfer(fixture, dom, domPeer, sub, subPeer, true);
                assertEquals(Status.APPROVED, status(buyer.state(PersonId.LOCAL), race.id()));
                assertBalances(buyer.state(PersonId.LOCAL), 40, 0);
            } finally {
                SharedPreferences.Editor cleanup = points.edit();
                for (String key : ownedKeys) cleanup.remove(key);
                assertTrue(cleanup.commit());
            }
        }
    }

    private PersonId addSecondSub(RemoteStore dom, String domIdentity, SharedPreferences points,
            List<String> ownedKeys) {
        String identity = RemoteProtocol.sha256(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        PairingInvite invite = PairingInvite.create(domIdentity, "fixture", System.currentTimeMillis());
        TimedPairingFixture.activeDom(dom, invite, identity, "Sam");
        RemoteStore.Peer peer = dom.peer(identity, invite.id);
        enable(dom, peer, points, ownedKeys);
        return RemotePersonRepository.id(peer);
    }

    @Test public void pointsNoticesFollowNewBalanceEntriesAndPurchaseRequests() throws Exception {
        org.junit.Assume.assumeTrue("Use the disposable Android notification fixture",
                "true".equals(InstrumentationRegistry.getArguments().getString("points_notification_fixture")));
        NotificationManager notices = context.getSystemService(NotificationManager.class);
        assertTrue("Android notification permission is required", notices.areNotificationsEnabled());
        SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        List<String> ownedKeys = new ArrayList<>();
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            enable(sub, subPeer, points, ownedKeys);
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            enable(dom, domPeer, points, ownedKeys);
            String subTag = "subhub.optional:SUB:POINTS:" + subPeer.identity + ":" + subPeer.generation + ":";
            String domTag = "subhub.optional:DOM:POINTS:" + domPeer.identity + ":" + domPeer.generation + ":";
            try {
                var author = new PointsRepository(context);
                author.grant(fixture.subPerson, 12, "Synthetic grant");
                author.remove(fixture.subPerson, 1, "Synthetic deduction");
                author.saveItem(fixture.subPerson, new Item("", "Choose a movie", "", 4,
                        "movie", Effect.CUSTOM, List.of(), 0));
                PointsRepository buyer = transfer(fixture, dom, domPeer, sub, subPeer, false);
                List<StatusBarNotification> balance = awaitNotices(notices, subTag, 2);
                assertTrue(balance.stream().anyMatch(row -> body(row).equals(context.getResources()
                        .getQuantityString(com.subhub.app.R.plurals.points_notice_received, 12, 12))));
                assertTrue(balance.stream().anyMatch(row -> body(row).equals(context.getResources()
                        .getQuantityString(com.subhub.app.R.plurals.points_notice_deducted, 1, 1))));
                balance.forEach(row -> notices.cancel(row.getTag(), row.getId()));

                buyer.request(PersonId.LOCAL, buyer.state(PersonId.LOCAL).items().get(0), "");
                JSONObject page = PointsRepository.outgoingPage(context, sub, subPeer);
                fixture.switchDom();
                JSONObject projection = PointsRepository.acceptPage(context, dom, domPeer, page);
                StatusBarNotification request = awaitNotices(notices, domTag, 1).get(0);
                assertEquals(context.getString(com.subhub.app.R.string.points_notice_request),
                        request.getNotification().extras.getString(Notification.EXTRA_TITLE));
                notices.cancel(request.getTag(), request.getId());
                PointsRepository.acceptPage(context, dom, domPeer, page);
                fixture.switchSub();
                assertFalse(PointsRepository.acceptProjection(context, sub, subPeer, projection));
                assertTrue(awaitNotices(notices, subTag, 0).isEmpty());
                assertTrue(awaitNotices(notices, domTag, 0).isEmpty());
            } finally {
                activeNotices(notices, subTag).forEach(row -> notices.cancel(row.getTag(), row.getId()));
                activeNotices(notices, domTag).forEach(row -> notices.cancel(row.getTag(), row.getId()));
            }
        } finally {
            SharedPreferences.Editor cleanup = points.edit();
            for (String key : ownedKeys) cleanup.remove(key);
            assertTrue(cleanup.commit());
        }
    }

    private static String body(StatusBarNotification row) {
        return row.getNotification().extras.getString(Notification.EXTRA_TEXT);
    }

    private static List<StatusBarNotification> awaitNotices(NotificationManager manager, String prefix, int count) {
        long end = SystemClock.elapsedRealtime() + 3000;
        List<StatusBarNotification> result;
        do {
            result = activeNotices(manager, prefix);
            if (result.size() == count) return result;
            SystemClock.sleep(30);
        } while (SystemClock.elapsedRealtime() < end);
        throw new AssertionError("Expected " + count + " Points notifications, found " + result.size());
    }

    private static List<StatusBarNotification> activeNotices(NotificationManager manager, String prefix) {
        List<StatusBarNotification> result = new ArrayList<>();
        for (StatusBarNotification row : manager.getActiveNotifications())
            if (row.getTag() != null && row.getTag().startsWith(prefix)) result.add(row);
        return result;
    }

    private void enable(RemoteStore store, RemoteStore.Peer peer, SharedPreferences points, List<String> ownedKeys) {
        FormalRelationshipCoordinator.requireOwnedFixture(store);
        assertEquals(RemoteStore.State.ACTIVE, peer.state);
        String key = peer.identity + ":" + peer.generation + ":" + peer.localRole;
        assertFalse("Only retire Points data created by this fixture", points.contains(key));
        ownedKeys.add(key);
        store.putMetadata(peer.identity, peer.generation, PointsPeer.CAPABILITY, "1");
    }

    private static void enableRefusalCosts(RemoteStore store, RemoteStore.Peer peer) {
        store.putMetadata(peer.identity, peer.generation, "tasks_version", "1");
        store.putMetadata(peer.identity, peer.generation, TaskPeer.REFUSAL_COST_CAPABILITY,
                Integer.toString(TaskPeer.REFUSAL_COST_VERSION));
    }

    private PointsRepository transfer(RemoteExtraTimeUiFixture fixture, RemoteStore dom, RemoteStore.Peer domPeer,
            RemoteStore sub, RemoteStore.Peer subPeer, boolean replay) throws Exception {
        fixture.switchSub();
        JSONObject page = PointsRepository.outgoingPage(context, sub, subPeer);
        fixture.switchDom();
        JSONObject projection = PointsRepository.acceptPage(context, dom, domPeer, page);
        if (replay) projection = PointsRepository.acceptPage(context, dom, domPeer, page);
        if (!projection.getBoolean("historyMore"))
            assertEquals("The complete history tail needs no duplicate preview", 0,
                    projection.getJSONObject("ledger").getJSONArray("history").length());
        fixture.switchSub();
        assertFalse(PointsRepository.acceptProjection(context, sub, subPeer, projection));
        return new PointsRepository(context);
    }

    private static void assertBalances(ViewState state, long available, long held) {
        assertTrue(state.supported());
        assertEquals(available, state.available());
        assertEquals(held, state.held());
    }

    private static void assertHistory(ViewState state, long points, String reason) {
        assertTrue(reason, state.history().stream().anyMatch(row -> row.points() == points && row.detail().equals(reason)));
    }

    private static Status status(ViewState state, String id) {
        return request(state, id).status();
    }

    private static Request request(ViewState state, String id) {
        return state.requests().stream().filter(row -> row.id().equals(id)).findFirst().orElseThrow();
    }
}
