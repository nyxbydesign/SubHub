package com.subhub.app.remote;

import static org.junit.Assert.*;

import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteException;
import android.os.Debug;
import android.os.Trace;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class RemoteTelemetryHistoryAndroidTest {
    private static final RemoteProtocol.Stream DAILY = RemoteProtocol.Stream.DAILY;
    private static final RemoteProtocol.Stream USAGE = RemoteProtocol.Stream.APP_USAGE;
    private static final String DOM = "a".repeat(64), RELEASED_SUB = "b".repeat(64), CANDIDATE_SUB = "c".repeat(64);
    private static final int PASSES = 6;
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test public void stableHistorySkipsWritesAndRetriesTheExactCommittedPrefix() throws Exception {
        String generation = UUID.randomUUID().toString();
        String replacement = UUID.randomUUID().toString();
        String prefix = "history-projection-" + UUID.randomUUID();
        List<String> names = List.of(prefix + "-released", prefix + "-candidate", prefix + "-receiver");
        List<RemoteStore.HistoryRow> daily = new ArrayList<>(), usage = new ArrayList<>();
        long epoch = 0;
        for (int i = 0; i < 30; i++) {
            String day = LocalDate.of(2026, 3, 1).plusDays(i).toString();
            daily.add(dailyRow(day, i + 2));
            addUsage(usage, new UUID(0, ++epoch).toString(), day, "Europe/Berlin");
            if (i == 5) addUsage(usage, new UUID(0, ++epoch).toString(), day, "America/Los_Angeles");
        }
        List<RemoteStore.HistoryRow> correctedUsage = List.of(increaseUsage(usage.get(0)), increaseUsage(usage.get(1)),
                increaseUsage(usage.get(2)));
        RemoteStore.HistoryRow retained = dailyRow("2026-02-28", 1);

        try (RemoteStore released = new RemoteStore(context, names.get(0));
             RemoteStore receiver = new RemoteStore(context, names.get(2))) {
            RemoteStore.Peer releasedPeer = seed(released, DOM, generation, RemoteProtocol.Role.SUB);
            seed(receiver, RELEASED_SUB, generation, RemoteProtocol.Role.DOM);
            seed(receiver, CANDIDATE_SUB, generation, RemoteProtocol.Role.DOM);
            try (RemoteStore candidate = new RemoteStore(context, names.get(1))) {
                RemoteStore.Peer peer = seed(candidate, DOM, generation, RemoteProtocol.Role.SUB);
                publishReleased(released, releasedPeer, DAILY, List.of(retained));
                publishCandidate(candidate, peer, DAILY, List.of(retained));
                assertThrows(IllegalArgumentException.class, () -> candidate.publishHistoryBatch(peer, USAGE, usage));
                project(released, releasedPeer, daily, usage, false);
                project(candidate, peer, daily, usage, true);
                assertEquals(drain(released, receiver, RELEASED_SUB, generation, DAILY),
                        drain(candidate, receiver, CANDIDATE_SUB, generation, DAILY));
                assertEquals(keys(usage), drain(released, receiver, RELEASED_SUB, generation, USAGE));
                assertEquals(keys(usage), drain(candidate, receiver, CANDIDATE_SUB, generation, USAGE));
                List<RemoteProtocol.Change> originalDaily = candidate.published(DOM, generation, DAILY);
                List<RemoteProtocol.Change> originalUsage = candidate.published(DOM, generation, USAGE);
                compareRows(released.published(DOM, generation, DAILY), originalDaily, false);
                compareRows(released.published(DOM, generation, USAGE), originalUsage, false);

                // Match the publisher-only hot path after both databases have durable, acknowledged history.
                project(released, releasedPeer, daily, usage, false);
                project(candidate, peer, daily, usage, true);
                long releasedCpu = 0, candidateCpu = 0;
                for (int i = 0; i < PASSES; i++) {
                    Projection old = () -> project(released, releasedPeer, daily, usage, false);
                    Projection next = () -> project(candidate, peer, daily, usage, true);
                    if (i % 2 == 0) {
                        releasedCpu += measure("SubHubHistoryReleasedUnchanged", old);
                        candidateCpu += measure("SubHubHistoryCandidateUnchanged", next);
                    } else {
                        candidateCpu += measure("SubHubHistoryCandidateUnchanged", next);
                        releasedCpu += measure("SubHubHistoryReleasedUnchanged", old);
                    }
                }
                compareRows(originalDaily, candidate.published(DOM, generation, DAILY), true);
                compareRows(originalUsage, candidate.published(DOM, generation, USAGE), true);
                assertTrue(candidate.nextBatch(DOM, generation, DAILY).changes.isEmpty());
                assertTrue(candidate.nextBatch(DOM, generation, USAGE).changes.isEmpty());
                Log.i("SubHubHistoryCompare", "dailyRows=" + daily.size() + " usageRows=" + usage.size()
                        + " quietPasses=" + PASSES + " releasedThreadCpuNs=" + releasedCpu
                        + " candidateThreadCpuNs=" + candidateCpu);

                RemoteStore.HistoryRow correctedDay = dailyRow(daily.get(0).key(), 73);
                List<RemoteStore.HistoryRow> dayChanges = List.of(correctedDay, correctedDay,
                        dailyRow(daily.get(1).key(), 74), dailyRow(daily.get(0).key(), 75));
                publishReleased(released, releasedPeer, DAILY, dayChanges);
                publishCandidate(candidate, peer, DAILY, dayChanges);
                assertEquals(List.of(daily.get(1).key(), daily.get(0).key()),
                        drain(candidate, receiver, CANDIDATE_SUB, generation, DAILY));
                assertEquals(List.of(daily.get(1).key(), daily.get(0).key()),
                        drain(released, receiver, RELEASED_SUB, generation, DAILY));
                compareRows(released.published(DOM, generation, DAILY), candidate.published(DOM, generation, DAILY), false);
                assertNotNull(candidate.publishedObject(DOM, generation, DAILY, retained.key()));

                // Fail the second changed row after its local copy is staged. Its transaction must roll
                // back, leaving the first change deliverable and the second ready to retry after reopening.
                candidate.getWritableDatabase().execSQL("CREATE TRIGGER owned_history_failure BEFORE INSERT ON outbox"
                        + " WHEN NEW.stream='APP_USAGE' AND NEW.item='" + correctedUsage.get(1).key() + "'"
                        + " BEGIN SELECT RAISE(ABORT,'owned history failure'); END");
                SQLiteException failure = assertThrows(SQLiteException.class,
                        () -> publishCandidate(candidate, peer, USAGE, correctedUsage));
                assertTrue(failure.getMessage().contains("owned history failure"));
                assertEquals(99, candidate.publishedObject(DOM, generation, USAGE, usage.get(0).key()).getLong("millis"));
                assertEquals(2, candidate.publishedObject(DOM, generation, USAGE, usage.get(1).key()).getLong("millis"));
                assertEquals(3, candidate.publishedObject(DOM, generation, USAGE, usage.get(2).key()).getLong("millis"));
                assertEquals(List.of(usage.get(0).key()), drain(candidate, receiver, CANDIDATE_SUB, generation, USAGE));
            }

            try (RemoteStore reopened = new RemoteStore(context, names.get(1))) {
                RemoteStore.Peer oldPeer = reopened.peer(DOM, generation);
                reopened.getWritableDatabase().execSQL("DROP TRIGGER owned_history_failure");
                publishCandidate(reopened, oldPeer, USAGE, correctedUsage);
                assertEquals(List.of(usage.get(1).key(), usage.get(2).key()),
                        drain(reopened, receiver, CANDIDATE_SUB, generation, USAGE));
                publishReleased(released, releasedPeer, USAGE, correctedUsage);
                drain(released, receiver, RELEASED_SUB, generation, USAGE);
                List<RemoteProtocol.Change> retiredUsage = reopened.published(DOM, generation, USAGE);
                compareRows(released.published(DOM, generation, USAGE), retiredUsage, false);

                retire(reopened, DOM, generation);
                retire(receiver, CANDIDATE_SUB, generation);
                RemoteStore.Peer fresh = seed(reopened, DOM, replacement, RemoteProtocol.Role.SUB);
                seed(receiver, CANDIDATE_SUB, replacement, RemoteProtocol.Role.DOM);
                assertThrows(SecurityException.class, () -> publishCandidate(reopened, oldPeer, USAGE, correctedUsage));
                List<RemoteStore.HistoryRow> currentDaily = new ArrayList<>(daily);
                currentDaily.set(0, dailyRow(daily.get(0).key(), 75));
                currentDaily.set(1, dailyRow(daily.get(1).key(), 74));
                List<RemoteStore.HistoryRow> currentUsage = new ArrayList<>(usage);
                for (int i = 0; i < correctedUsage.size(); i++) currentUsage.set(i, correctedUsage.get(i));
                project(reopened, fresh, currentDaily, currentUsage, true);
                assertEquals(keys(daily), drain(reopened, receiver, CANDIDATE_SUB, replacement, DAILY));
                assertEquals(keys(usage), drain(reopened, receiver, CANDIDATE_SUB, replacement, USAGE));
                assertEquals(99, receiver.mirrored(CANDIDATE_SUB, replacement, USAGE, usage.get(0).key()).getLong("millis"));
                compareRows(retiredUsage, reopened.published(DOM, generation, USAGE), true);
            }
        } finally {
            for (String name : names) context.deleteDatabase(name);
        }
    }

    private static void project(RemoteStore store, RemoteStore.Peer peer, List<RemoteStore.HistoryRow> daily,
                                List<RemoteStore.HistoryRow> usage, boolean candidate) throws Exception {
        if (candidate) {
            publishCandidate(store, peer, DAILY, daily);
            publishCandidate(store, peer, USAGE, usage);
        } else {
            publishReleased(store, peer, DAILY, daily);
            publishReleased(store, peer, USAGE, usage);
        }
    }

    /** The released publisher's per-row operation, fed the same ordered synthetic source. */
    private static void publishReleased(RemoteStore store, RemoteStore.Peer peer, RemoteProtocol.Stream stream,
                                        List<RemoteStore.HistoryRow> rows) throws Exception {
        for (RemoteStore.HistoryRow row : rows)
            store.publish(peer.identity, peer.generation, stream, row.key(), row.payload().run(), false, System.currentTimeMillis());
    }

    private static void publishCandidate(RemoteStore store, RemoteStore.Peer peer, RemoteProtocol.Stream stream,
                                         List<RemoteStore.HistoryRow> rows) throws Exception {
        for (int start = 0; start < rows.size(); start += RemoteProtocol.MAX_BATCH_RECORDS)
            store.publishHistoryBatch(peer, stream, rows.subList(start, Math.min(start + RemoteProtocol.MAX_BATCH_RECORDS, rows.size())));
    }

    private static List<String> drain(RemoteStore source, RemoteStore receiver, String sub, String generation,
                                      RemoteProtocol.Stream stream) {
        List<String> sent = new ArrayList<>();
        RemoteProtocol.Batch batch = source.nextBatch(DOM, generation, stream);
        while (!batch.changes.isEmpty()) {
            for (RemoteProtocol.Change row : batch.changes) sent.add(row.key);
            assertTrue(source.acknowledge(DOM, receiver.receive(sub, batch)));
            batch = source.nextBatch(DOM, generation, stream);
        }
        return sent;
    }

    private static void compareRows(List<RemoteProtocol.Change> expected, List<RemoteProtocol.Change> actual,
                                    boolean sameObservation) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            RemoteProtocol.Change first = expected.get(i), second = actual.get(i);
            assertEquals(first.sequence, second.sequence);
            assertEquals(first.key, second.key);
            assertEquals(first.body, second.body);
            assertEquals(first.deleted, second.deleted);
            if (sameObservation) assertEquals(first.observedAt, second.observedAt);
        }
    }

    private static List<String> keys(List<RemoteStore.HistoryRow> rows) {
        List<String> keys = new ArrayList<>();
        for (RemoteStore.HistoryRow row : rows) keys.add(row.key());
        return keys;
    }

    private static RemoteStore.HistoryRow dailyRow(String day, long count) {
        return new RemoteStore.HistoryRow(day, () -> new JSONObject().put("schema", 1).put("day", day)
                .put("zone", JSONObject.NULL).put("metrics", new JSONObject().put("censors", count)));
    }

    private static void addUsage(List<RemoteStore.HistoryRow> usage, String epoch, String day, String zone) {
        List<String> apps = List.of("", "com.example.a", "com.example.b", "com.example.c", "com.example.d");
        for (int i = 0; i < apps.size(); i++) {
            String app = apps.get(i);
            long millis = i + 1;
            String key = RemoteProtocol.sha256((epoch + ":" + app).getBytes(StandardCharsets.UTF_8));
            usage.add(new RemoteStore.HistoryRow(key, () -> new JSONObject().put("schema", 1).put("epoch", epoch)
                    .put("day", day).put("zone", zone).put("package", app).put("millis", millis)));
        }
    }

    private static RemoteStore.HistoryRow increaseUsage(RemoteStore.HistoryRow row) {
        return new RemoteStore.HistoryRow(row.key(), () -> row.payload().run().put("millis", 99));
    }

    private static RemoteStore.Peer seed(RemoteStore store, String identity, String generation, RemoteProtocol.Role role) {
        ContentValues row = new ContentValues();
        row.put("peer", identity);
        row.put("generation", generation);
        row.put("name", "Synthetic usage peer");
        row.put("local_role", role.name());
        row.put("state", "ACTIVE");
        store.getWritableDatabase().insertOrThrow("peers", null, row);
        return store.peer(identity, generation);
    }

    private static void retire(RemoteStore store, String identity, String generation) {
        store.getWritableDatabase().execSQL("UPDATE peers SET state='REVOKED' WHERE peer=? AND generation=?",
                new Object[]{identity, generation});
    }

    private interface Projection { void run() throws Exception; }
    private static long measure(String section, Projection projection) throws Exception {
        Trace.beginSection(section);
        try {
            long start = Debug.threadCpuTimeNanos();
            projection.run();
            return Debug.threadCpuTimeNanos() - start;
        } finally {
            Trace.endSection();
        }
    }
}
