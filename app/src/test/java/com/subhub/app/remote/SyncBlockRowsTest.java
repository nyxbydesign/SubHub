package com.subhub.app.remote;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

public class SyncBlockRowsTest {
    private static final SyncBlockRows CHANGES = new SyncBlockRows("seq", "key", "body", "deleted", "observedAt");
    private static final SyncBlockRows TASKS = new SyncBlockRows("seq", "action");
    private static final SyncBlockRows JOURNAL = new SyncBlockRows("seq", "change");
    private static final SyncBlockRows SHOP = new SyncBlockRows("id", "title", "description", "price", "icon",
            "effect", "targets", "minutes", "approvalRequired");
    private static final String GENERATION = "34ab5866-4fac-429c-b57d-702cddb1cdcd";

    @Test public void existingBatchAndReceiptDigestsSurvivePackedWireRoundTrip() throws Exception {
        RemoteProtocol.Batch original = new RemoteProtocol.Batch(GENERATION, RemoteProtocol.Stream.EVENTS, 5, 12,
                List.of(new RemoteProtocol.Change(7, "entry-a", "{\"now\":1.0,\"detail\":null,\"text\":\"réveil 🚲\"}", false, 1_800_000_000_000L),
                        new RemoteProtocol.Change(12, "entry-b", "{}", true, 1_800_000_000_100L)));
        JSONObject frame = original.json();
        frame.put("changes", CHANGES.encode(frame.getJSONArray("changes")));
        JSONObject received = RemoteProtocol.read(new ByteArrayInputStream(write(frame, false)));
        received.put("changes", CHANGES.decode(received.getJSONArray("changes"), 2, 256, 512));
        RemoteProtocol.Batch restored = RemoteProtocol.Batch.parse(received);

        assertEquals(RemoteProtocol.canonical(original.json()), RemoteProtocol.canonical(restored.json()));
        assertEquals(new RemoteProtocol.Ack(original).digest, new RemoteProtocol.Ack(restored).digest);
        assertTrue(restored.changes.get(1).deleted);
    }

    @Test public void explicitNullRoundTripsAndUnrecognizedShapesUseObjectRows() throws Exception {
        SyncBlockRows schema = new SyncBlockRows("key", "value");
        JSONArray original = new JSONArray("[{\"value\":null,\"key\":\"task\"}]");
        JSONArray packed = schema.encode(original);
        assertTrue(packed.getJSONArray(0).get(1) == JSONObject.NULL);
        assertEquals(RemoteProtocol.canonical(original), RemoteProtocol.canonical(schema.decode(packed, 1, 100, 102)));
        assertNull(schema.encode(new JSONArray("[{\"key\":\"task\"}]")));
        assertNull(schema.encode(new JSONArray("[{\"key\":\"task\",\"other\":null}]")));
        assertNull(schema.encode(new JSONArray("[{\"key\":\"task\",\"value\":null,\"newField\":true}]")));
        assertNull(schema.encode(new JSONArray("[null]")));
        assertNull(schema.encode(new JSONArray()));
    }

    @Test public void rejectsWrongTupleShapeAndExpandedUtf8Overages() throws Exception {
        SyncBlockRows schema = new SyncBlockRows("id", "données");
        JSONArray rows = new JSONArray("[{\"id\":8,\"données\":\"🚲\\t\"},{\"id\":9,\"données\":[1,null]}]");
        JSONArray packed = schema.encode(rows);
        int maxRow = Math.max(bytes(rows.getJSONObject(0)), bytes(rows.getJSONObject(1)));
        int page = bytes(rows);
        assertEquals(RemoteProtocol.canonical(rows), RemoteProtocol.canonical(schema.decode(packed, 2, maxRow, page)));
        assertThrows(IOException.class, () -> schema.decode(packed, 1, maxRow, page));
        assertThrows(IOException.class, () -> schema.decode(packed, 2, maxRow - 1, page));
        assertThrows(IOException.class, () -> schema.decode(packed, 2, maxRow, page - 1));
        assertThrows(IOException.class, () -> schema.decode(new JSONArray("[[8]]"), 2, maxRow, page));
        assertThrows(IOException.class, () -> schema.decode(new JSONArray("[[8,9,10]]"), 2, maxRow, page));
        assertThrows(IOException.class, () -> schema.decode(rows, 2, maxRow, page));
        assertThrows(IllegalArgumentException.class, () -> new SyncBlockRows("id", "id"));
    }

    @Test public void choosesActualFramedBytesAtTheCompressionBoundary() throws Exception {
        JSONArray actions = new JSONArray().put(new JSONObject().put("seq", 1).put("action",
                new JSONObject().put("text", "repeatable text ".repeat(24))));
        JSONObject full = frame("tasks_actions").put("actions", actions);
        JSONObject packed = frame("tasks_actions").put("actions", TASKS.encode(actions));
        byte[] fullWire = write(full, false), packedWire = write(packed, false);

        assertTrue(bytes(packed) < bytes(full));
        assertEquals(1, fullWire[4]);
        assertEquals(0, packedWire[4]);
        assertTrue(fullWire.length < packedWire.length);
        assertArrayEquals(fullWire, SyncBlockRows.encodeSmallerInteractive(full, packed));
        System.out.printf("sync-block compression crossover full=%d(gzip) packed=%d%n", fullWire.length, packedWire.length);
    }

    @Test public void measuresApplicationWireSizeWithExistingCompression() throws Exception {
        Random ids = new Random(13521);
        JSONArray tasks = new JSONArray(), journal = new JSONArray(), shop = new JSONArray();
        List<RemoteProtocol.Change> history = new ArrayList<>();
        for (int i = 0; i < 96; i++) {
            String id = uuid(ids);
            long at = 1_800_000_000_000L + i * 7_000L;
            if (i < 24) {
                tasks.put(new JSONObject().put("seq", i + 1).put("action", new JSONObject()
                        .put("id", id).put("task", uuid(ids)).put("kind", "SUBMIT").put("date", "2026-12-07")
                        .put("at", at).put("text", "Finished the checklist and emptied container " + i)
                        .put("submission", uuid(ids)).put("attachments", new JSONArray()).put("definition", JSONObject.NULL)));
                shop.put(new JSONObject().put("id", id).put("title", "Extra time " + i)
                        .put("description", "Redeem after finishing your scheduled work for the day")
                        .put("price", 10 + i).put("icon", "timer").put("effect", "APP_TIME")
                        .put("targets", new JSONArray().put("com.example.app" + i)).put("minutes", 15 + i)
                        .put("approvalRequired", i % 2 == 0));
            }
            if (i < 16) journal.put(new JSONObject().put("seq", 10 + i * 3).put("change", new JSONObject()
                    .put("id", id).put("entry", new JSONObject().put("title", "Evening check-in " + i)
                            .put("body", "Here is what changed today. I worked on the next step and made time for a walk.")
                            .put("updated", at))));
            JSONObject payload = new JSONObject().put("eventId", id).put("app", "com.example.history" + i % 12)
                    .put("label", "App time used on the current session").put("elapsedMillis", (i + 1) * 30231L)
                    .put("startedAt", at - 3000).put("endedAt", at).put("kind", "APP_USAGE");
            history.add(new RemoteProtocol.Change(150 + i, id, payload.toString(), false, at));
        }

        assertTrue(compare(TASKS, frame("tasks_actions").put("actions", new JSONArray().put(tasks.get(0))), "actions", false));
        compare(TASKS, frame("tasks_actions").put("actions", tasks), "actions", false);
        compare(JOURNAL, frame("journal_changes").put("changes", journal), "changes", false);
        compare(SHOP, frame("points_projection").put("items", shop), "items", false);
        compare(CHANGES, new RemoteProtocol.Batch(GENERATION, RemoteProtocol.Stream.EVENTS, 149, 245, history).json(), "changes", true);
    }

    private static boolean compare(SyncBlockRows schema, JSONObject full, String field, boolean bulk) throws Exception {
        JSONArray rows = full.getJSONArray(field);
        JSONObject packed = new JSONObject(RemoteProtocol.canonical(full)).put(field, schema.encode(rows));
        byte[] fullWire = write(full, bulk);
        byte[] packedWire = write(packed, bulk);
        JSONObject read = RemoteProtocol.read(new ByteArrayInputStream(packedWire));
        read.put(field, schema.decode(read.getJSONArray(field), rows.length(), RemoteProtocol.MAX_RECORD_BYTES,
                RemoteProtocol.MAX_FRAME_BYTES));
        assertEquals(RemoteProtocol.canonical(full), RemoteProtocol.canonical(read));
        assertTrue(bytes(packed) < bytes(full));
        if (!bulk) assertArrayEquals(packedWire.length < fullWire.length ? packedWire : fullWire,
                SyncBlockRows.encodeSmallerInteractive(full, packed));
        System.out.printf("sync-block rows=%s/%d full=%d%s packed=%d%s%n", full.getString("type"), rows.length(),
                fullWire.length, fullWire[4] == 1 ? "(gzip)" : "", packedWire.length, packedWire[4] == 1 ? "(gzip)" : "");
        return packedWire.length < fullWire.length;
    }

    private static JSONObject frame(String type) throws Exception {
        return new JSONObject().put("version", 1).put("generation", GENERATION).put("type", type);
    }

    private static byte[] write(JSONObject frame, boolean bulk) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (bulk) RemoteProtocol.writeBulkBatch(bytes, frame);
        else RemoteProtocol.write(bytes, frame);
        return bytes.toByteArray();
    }

    private static int bytes(Object value) {
        return RemoteProtocol.canonical(value).getBytes(StandardCharsets.UTF_8).length;
    }

    private static String uuid(Random random) {
        return new UUID(random.nextLong(), random.nextLong()).toString();
    }
}
