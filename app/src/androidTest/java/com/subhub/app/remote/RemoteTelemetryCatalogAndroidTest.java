package com.subhub.app.remote;

import static org.junit.Assert.*;

import android.content.ContentValues;
import android.content.Context;
import android.os.Debug;
import android.os.Trace;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class RemoteTelemetryCatalogAndroidTest {
    private static final RemoteProtocol.Stream CATALOG = RemoteProtocol.Stream.APP_CATALOG;
    private static final String DOM = "a".repeat(64);
    private static final String REFERENCE_SUB = "b".repeat(64);
    private static final String CANDIDATE_SUB = "c".repeat(64);
    private static final int CATALOG_SIZE = 96;
    private static final int QUIET_PASSES = 6;
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test public void unchangedCatalogSkipsPublicationAndPreservesOrderedGenerationDeltas() throws Exception {
        String generation = UUID.randomUUID().toString();
        String replacement = UUID.randomUUID().toString();
        String prefix = "catalog-projection-" + UUID.randomUUID();
        List<String> databases = List.of(prefix + "-reference", prefix + "-candidate", prefix + "-receiver");
        try (RemoteStore reference = new RemoteStore(context, databases.get(0));
             RemoteStore candidate = new RemoteStore(context, databases.get(1));
             RemoteStore receiver = new RemoteStore(context, databases.get(2))) {
            RemoteStore.Peer priorPeer = seed(candidate, DOM, generation, RemoteProtocol.Role.SUB);
            RemoteStore.Peer referencePeer = seed(reference, DOM, generation, RemoteProtocol.Role.SUB);
            seed(receiver, REFERENCE_SUB, generation, RemoteProtocol.Role.DOM);
            seed(receiver, CANDIDATE_SUB, generation, RemoteProtocol.Role.DOM);

            Map<String, String> labels = new LinkedHashMap<>();
            for (int i = 0; i < CATALOG_SIZE; i++) labels.put(packageName(i), "App " + i);
            labels.put(packageName(0), "Galer\u00eda");
            labels.put(packageName(1), "Biblioth\u00e8que");
            publishReleased(reference, referencePeer, labels);
            candidate.publishAppCatalog(priorPeer, labels);
            assertEquals(new ArrayList<>(labels.keySet()), drain(candidate, receiver, CANDIDATE_SUB, generation));
            assertEquals(new ArrayList<>(labels.keySet()), drain(reference, receiver, REFERENCE_SUB, generation));
            List<RemoteProtocol.Change> published = candidate.published(DOM, generation, CATALOG);
            assertSameRows(reference.published(DOM, generation, CATALOG), published, false);

            // Warm both paths against identical, already acknowledged synthetic catalogs.
            publishReleased(reference, referencePeer, labels);
            candidate.publishAppCatalog(priorPeer, labels);
            long releasedCpu = 0, candidateCpu = 0;
            for (int i = 0; i < QUIET_PASSES; i++) {
                if (i % 2 == 0) {
                    releasedCpu += measure("SubHubCatalogReleasedUnchanged", () -> publishReleased(reference, referencePeer, labels));
                    candidateCpu += measure("SubHubCatalogCandidateUnchanged", () -> candidate.publishAppCatalog(priorPeer, labels));
                } else {
                    candidateCpu += measure("SubHubCatalogCandidateUnchanged", () -> candidate.publishAppCatalog(priorPeer, labels));
                    releasedCpu += measure("SubHubCatalogReleasedUnchanged", () -> publishReleased(reference, referencePeer, labels));
                }
            }
            assertSameRows(published, candidate.published(DOM, generation, CATALOG), true);
            assertTrue(candidate.nextBatch(DOM, generation, CATALOG).changes.isEmpty());
            assertTrue(reference.nextBatch(DOM, generation, CATALOG).changes.isEmpty());
            Log.i("SubHubCatalogCompare", "apps=" + CATALOG_SIZE + " quietPasses=" + QUIET_PASSES
                    + " releasedThreadCpuNs=" + releasedCpu + " candidateThreadCpuNs=" + candidateCpu);

            labels.remove(packageName(0));
            labels.put(packageName(1), "M\u00e9diath\u00e8que");
            labels.put(packageName(CATALOG_SIZE), "New app");
            publishReleased(reference, referencePeer, labels);
            candidate.publishAppCatalog(priorPeer, labels);
            List<String> delta = List.of(packageName(1), packageName(CATALOG_SIZE), packageName(0));
            assertEquals(delta, drain(candidate, receiver, CANDIDATE_SUB, generation));
            assertEquals(delta, drain(reference, receiver, REFERENCE_SUB, generation));
            assertNull(receiver.mirrored(CANDIDATE_SUB, generation, CATALOG, packageName(0)));
            assertEquals(labels.get(packageName(1)), receiver.mirrored(CANDIDATE_SUB, generation, CATALOG,
                    packageName(1)).getString("label"));
            assertSameRows(reference.published(DOM, generation, CATALOG), candidate.published(DOM, generation, CATALOG), false);

            labels.put(packageName(0), "Galer\u00eda restaurada");
            candidate.publishAppCatalog(priorPeer, labels);
            assertEquals(List.of(packageName(0)), drain(candidate, receiver, CANDIDATE_SUB, generation));
            assertEquals(labels.get(packageName(0)), receiver.mirrored(CANDIDATE_SUB, generation, CATALOG,
                    packageName(0)).getString("label"));
            List<RemoteProtocol.Change> retiredCatalog = candidate.published(DOM, generation, CATALOG);

            retire(candidate, DOM, generation);
            retire(receiver, CANDIDATE_SUB, generation);
            RemoteStore.Peer freshPeer = seed(candidate, DOM, replacement, RemoteProtocol.Role.SUB);
            seed(receiver, CANDIDATE_SUB, replacement, RemoteProtocol.Role.DOM);
            assertThrows(SecurityException.class, () -> candidate.publishAppCatalog(priorPeer, labels));
            candidate.publishAppCatalog(freshPeer, labels);
            assertEquals(new ArrayList<>(labels.keySet()), drain(candidate, receiver, CANDIDATE_SUB, replacement));
            assertTrue(candidate.nextBatch(DOM, replacement, CATALOG).changes.isEmpty());
            assertSameRows(retiredCatalog, candidate.published(DOM, generation, CATALOG), true);
        } finally {
            for (String database : databases) context.deleteDatabase(database);
        }
    }

    /** Released f20949ff catalog projection loop, using the fixture's ordered synthetic labels. */
    private static void publishReleased(RemoteStore store, RemoteStore.Peer peer, Map<String, String> labels) throws Exception {
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            JSONObject body = new JSONObject().put("schema", 1).put("package", entry.getKey()).put("label", entry.getValue());
            store.publish(peer.identity, peer.generation, CATALOG, entry.getKey(), body, false, System.currentTimeMillis());
        }
        for (RemoteProtocol.Change old : store.published(peer.identity, peer.generation, CATALOG))
            if (!old.deleted && !labels.containsKey(old.key))
                store.publish(peer.identity, peer.generation, CATALOG, old.key, new JSONObject(), true,
                        System.currentTimeMillis());
    }

    private static List<String> drain(RemoteStore source, RemoteStore receiver, String sub, String generation) {
        List<String> sent = new ArrayList<>();
        RemoteProtocol.Batch batch = source.nextBatch(DOM, generation, CATALOG);
        while (!batch.changes.isEmpty()) {
            for (RemoteProtocol.Change row : batch.changes) sent.add(row.key);
            assertTrue(source.acknowledge(DOM, receiver.receive(sub, batch)));
            batch = source.nextBatch(DOM, generation, CATALOG);
        }
        return sent;
    }

    private static void assertSameRows(List<RemoteProtocol.Change> expected, List<RemoteProtocol.Change> actual,
                                       boolean includeObservation) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            RemoteProtocol.Change first = expected.get(i), second = actual.get(i);
            assertEquals(first.sequence, second.sequence);
            assertEquals(first.key, second.key);
            assertEquals(first.body, second.body);
            assertEquals(first.deleted, second.deleted);
            if (includeObservation) assertEquals(first.observedAt, second.observedAt);
        }
    }

    private static RemoteStore.Peer seed(RemoteStore store, String identity, String generation, RemoteProtocol.Role role) {
        ContentValues row = new ContentValues();
        row.put("peer", identity);
        row.put("generation", generation);
        row.put("name", "Synthetic catalog peer");
        row.put("local_role", role.name());
        row.put("state", "ACTIVE");
        store.getWritableDatabase().insertOrThrow("peers", null, row);
        return store.peer(identity, generation);
    }

    private static void retire(RemoteStore store, String identity, String generation) {
        store.getWritableDatabase().execSQL("UPDATE peers SET state='REVOKED' WHERE peer=? AND generation=?",
                new Object[]{identity, generation});
    }

    private static String packageName(int i) { return String.format(Locale.ROOT, "com.example.catalog.app%d", i); }

    private interface Projection { void run() throws Exception; }
    private static long measure(String section, Projection projection) throws Exception {
        Trace.beginSection(section);
        try {
            long started = Debug.threadCpuTimeNanos();
            projection.run();
            return Debug.threadCpuTimeNanos() - started;
        } finally {
            Trace.endSection();
        }
    }
}
