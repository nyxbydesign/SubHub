package com.subhub.app.people;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.points.PointsPeer;
import com.subhub.app.points.PointsRepository;
import com.subhub.app.points.PointsRepository.Effect;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.points.PointsRepository.Request;
import com.subhub.app.points.PointsRepository.Status;
import com.subhub.app.points.PointsRepository.ViewState;
import com.subhub.app.remote.DummyPreviewEndpointFixture;
import com.subhub.app.remote.PairingInvite;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemotePersonRepository;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.remote.TimedPairingFixture;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import com.subhub.app.tasks.TaskAction;
import com.subhub.app.tasks.TaskDefinition;
import com.subhub.app.tasks.TaskRepository;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.Test;
import org.junit.runner.RunWith;

/** Exercises the Demo's actual stores and role boundaries with an unrelated, separately owned pairing. */
@RunWith(AndroidJUnit4.class)
public final class DemoPointsRepositoryAndroidTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test public void demoRequestsAndReasonsSurviveHideShowWithoutChangingPairedPoints() throws Exception {
        SharedPreferences settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        Map<String, ?> originalSettings = new LinkedHashMap<>(settings.getAll());
        SharedPreferences pairedPoints = context.getSharedPreferences("relationship_points", 0);
        boolean originalDom = ControllerPinManager.isDomModeActive();
        String identity = RemoteProtocol.sha256(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        PairingInvite invite = PairingInvite.create("a".repeat(64), "fixture", System.currentTimeMillis());
        String pairedKey = identity + ":" + invite.id + ":DOM";
        assertFalse("Only retire Points data created by this fixture", pairedPoints.contains(pairedKey));

        try (InternalSubUiFixture demo = new InternalSubUiFixture(context);
             DummyPreviewEndpointFixture endpoint = new DummyPreviewEndpointFixture(context)) {
            assertTrue(ControllerWorkspaceTestFixture.setPin(context, "2468"));
            assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(context, "2468"));
            assertTrue(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.BOTH));

            RemoteStore store = RemoteFeature.get(context).store;
            TimedPairingFixture.activeDom(store, invite, identity, "Paired fixture");
            enablePoints(store, identity, invite.id);
            PersonId paired = RemotePersonRepository.id(store.peer(identity, invite.id));
            PointsRepository pairedAuthor = new PointsRepository(context, false);
            pairedAuthor.grant(paired, 25, "Paired fixture credit");
            assertTrue(pairedPoints.contains(pairedKey));
            Map<String, ?> pairedBefore = new LinkedHashMap<>(pairedPoints.getAll());

            assertTrue(DummySubPreview.toggle(context));
            String generation = demo.data.acknowledged().generation;
            PointsRepository author = new PointsRepository(context, false);
            assertTrue(author.people().contains(PersonId.INTERNAL));
            PointsRepository buyer = new PointsRepository(context, true);
            PersonId person = PersonId.INTERNAL;
            assertBalances(author.state(person), 0, 0);
            assertThrows(IllegalArgumentException.class, () -> author.grant(person, 120, " "));
            assertThrows(IllegalArgumentException.class, () -> author.remove(person, 10, ""));
            author.grant(person, 120, "Helped prepare dinner");
            author.remove(person, 10, "Corrected the initial grant");
            assertHistory(buyer.state(person), 120, "Helped prepare dinner");
            assertHistory(buyer.state(person), -10, "Corrected the initial grant");

            author.saveItem(person, new Item("", "Pick the movie", "Choose the next film.", 50,
                    "movie", Effect.CUSTOM, List.of(), 0));
            Item item = buyer.state(person).items().get(0);
            buyer.request(person, item, "");
            Request first = pending(author.state(person));
            assertBalances(buyer.state(person), 60, 50);
            author.remove(person, 61, "Correction while purchase is held");
            assertBalances(buyer.state(person), -1, 50);
            author.decide(person, first.id(), false);
            assertBalances(buyer.state(person), 49, 0);
            author.grant(person, 61, "Reinstated the correction");
            assertBalances(buyer.state(person), 110, 0);
            assertEquals(Status.DENIED, request(buyer.state(person), first.id()).status());

            buyer.request(person, item, "");
            Request second = pending(author.state(person));
            author.decide(person, second.id(), true);
            assertThrows(IllegalStateException.class, () -> author.decide(person, second.id(), true));
            assertBalances(buyer.state(person), 60, 0);
            assertEquals(Status.APPROVED, request(buyer.state(person), second.id()).status());

            TaskRepository taskAuthor = new TaskRepository(context, person);
            var zone = taskAuthor.schedulingZone();
            LocalDateTime start = LocalDateTime.now(zone).plusHours(1).withSecond(0).withNano(0);
            TaskDefinition task = new TaskDefinition(UUID.randomUUID().toString(), "Optional paid refusal", "",
                    start, zone, 60_000L, Set.of(start.getDayOfWeek()), true, false, null, 0, 80);
            taskAuthor.create(task);
            new TaskRepository(context, person, true).act(task.id, start.toLocalDate(),
                    TaskAction.Kind.REFUSE_SERIES, "", List.of(), "");
            assertBalances(author.state(person), -20, 0);
            assertHistory(buyer.state(person), -80, "Task refused");

            assertFalse(DummySubPreview.toggle(context));
            assertFalse(new PointsRepository(context, false).people().contains(person));
            assertTrue(DummySubPreview.toggle(context));
            assertNotEquals(generation, demo.data.acknowledged().generation);
            ViewState restored = new PointsRepository(context, true).state(person);
            assertBalances(restored, -20, 0);
            assertEquals(item, restored.items().get(0));
            assertEquals(Status.DENIED, request(restored, first.id()).status());
            assertEquals(Status.APPROVED, request(restored, second.id()).status());
            assertEquals(1L, restored.history().stream().filter(entry -> entry.points() == -50).count());
            assertEquals(1L, restored.history().stream().filter(entry -> entry.points() == -80).count());
            assertEquals(50, restored.spent());
            new PointsRepository(context, false).grant(person, 25, "Points after refusal");
            assertBalances(new PointsRepository(context, true).state(person), 5, 0);
            assertEquals(pairedBefore, pairedPoints.getAll());
            ViewState pairedAfter = pairedAuthor.state(paired);
            assertBalances(pairedAfter, 25, 0);
            assertHistory(pairedAfter, 25, "Paired fixture credit");
        } finally {
            OwnedFixtureCleanup cleanup = new OwnedFixtureCleanup();
            cleanup.attempt(() -> assertTrue(pairedPoints.edit().remove(pairedKey).commit()));
            cleanup.attempt(() -> SharedPreferenceTestRestore.restore(settings, originalSettings));
            cleanup.attempt(() -> {
                if (originalDom) ControllerWorkspaceTestFixture.selectDom();
                else ControllerPinManager.enterSubMode();
            });
            cleanup.finish();
        }
    }

    private static void enablePoints(RemoteStore store, String identity, String generation) throws Exception {
        var metadata = RemoteStore.class.getDeclaredMethod("putMetadata", String.class, String.class, String.class, String.class);
        metadata.setAccessible(true);
        metadata.invoke(store, identity, generation, PointsPeer.CAPABILITY, "1");
    }

    private static Request pending(ViewState state) {
        return state.requests().stream().filter(row -> row.status() == Status.PENDING).findFirst().orElseThrow();
    }

    private static Request request(ViewState state, String id) {
        return state.requests().stream().filter(row -> row.id().equals(id)).findFirst().orElseThrow();
    }

    private static void assertBalances(ViewState state, long available, long held) {
        assertTrue(state.supported());
        assertEquals(available, state.available());
        assertEquals(held, state.held());
    }

    private static void assertHistory(ViewState state, long points, String reason) {
        assertTrue(reason, state.history().stream().anyMatch(row -> row.points() == points && row.detail().equals(reason)));
    }
}
