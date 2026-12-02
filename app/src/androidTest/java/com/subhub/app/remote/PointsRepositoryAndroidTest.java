package com.subhub.app.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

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

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Uses the real repositories and pairing guards. Wire negotiation is covered separately. */
@RunWith(AndroidJUnit4.class)
public final class PointsRepositoryAndroidTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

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

    private void enable(RemoteStore store, RemoteStore.Peer peer, SharedPreferences points, List<String> ownedKeys) {
        FormalRelationshipCoordinator.requireOwnedFixture(store);
        assertEquals(RemoteStore.State.ACTIVE, peer.state);
        String key = peer.identity + ":" + peer.generation + ":" + peer.localRole;
        assertFalse("Only retire Points data created by this fixture", points.contains(key));
        ownedKeys.add(key);
        store.putMetadata(peer.identity, peer.generation, PointsPeer.CAPABILITY, "1");
    }

    private PointsRepository transfer(RemoteExtraTimeUiFixture fixture, RemoteStore dom, RemoteStore.Peer domPeer,
            RemoteStore sub, RemoteStore.Peer subPeer, boolean replay) throws Exception {
        fixture.switchSub();
        JSONObject page = PointsRepository.outgoingPage(context, sub, subPeer);
        fixture.switchDom();
        JSONObject projection = PointsRepository.acceptPage(context, dom, domPeer, page);
        if (replay) projection = PointsRepository.acceptPage(context, dom, domPeer, page);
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
        return state.requests().stream().filter(row -> row.id().equals(id)).findFirst().orElseThrow().status();
    }
}
