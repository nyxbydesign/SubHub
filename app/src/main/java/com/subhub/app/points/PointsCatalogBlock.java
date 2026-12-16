package com.subhub.app.points;

import com.subhub.app.remote.RemoteProtocol;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** An optional sparse Shop catalog projection against an exact, durable receiver basis. */
final class PointsCatalogBlock {
    static final String HEAD = "catalogHead";
    static final String BLOCK = "catalogBlock";
    private static final String ITEMS = "items";
    private static final String REWARDS = "taskRewards";
    private static final Set<String> FIELDS = Set.of("basis", "head", "changes", "removed", "order", REWARDS);

    record Audience(String identity, String generation, boolean timedEffects) { }

    private record Key(Audience audience, String head) { }
    private record Basis(Map<String, String> digests, String rewardsDigest) { }

    static final class Cache {
        private static final int MAX_BASES = 64;
        private final LinkedHashMap<Key, Basis> entries = new LinkedHashMap<>(16, 0.75f, true);

        JSONObject offer(Audience audience, JSONObject request, JSONObject projection) throws JSONException {
            JSONObject ledger = projection.optJSONObject("ledger");
            if (ledger == null || !ledger.has(ITEMS)) return null;
            JSONArray offeredItems = ledger.getJSONArray(ITEMS);
            JSONObject offeredRewards = projection.getJSONObject(REWARDS);
            String head = head(offeredItems, offeredRewards);
            String retained = request.optString(HEAD, "");
            if (head.equals(retained)) return null;
            Map<String, JSONObject> items = items(offeredItems);
            Map<String, String> digests = new LinkedHashMap<>();
            items.forEach((id, item) -> digests.put(id, digest(RemoteProtocol.canonical(item))));
            Basis next = new Basis(digests, digest(RemoteProtocol.canonical(offeredRewards)));
            Basis basis = remember(audience, head, retained, next);
            if (basis == null) return null;

            JSONArray changes = new JSONArray();
            List<String> resultingOrder = new ArrayList<>();
            JSONArray removed = new JSONArray();
            for (String id : basis.digests().keySet()) {
                if (items.containsKey(id)) resultingOrder.add(id);
                else removed.put(id);
            }
            for (var entry : items.entrySet()) {
                String id = entry.getKey();
                String earlier = basis.digests().get(id);
                if (!digests.get(id).equals(earlier)) changes.put(entry.getValue());
                if (earlier == null) resultingOrder.add(id);
            }
            JSONObject block = new JSONObject().put("basis", retained).put("head", head);
            if (changes.length() != 0) block.put("changes", changes);
            if (removed.length() != 0) block.put("removed", removed);
            if (!resultingOrder.equals(new ArrayList<>(items.keySet())))
                block.put("order", new JSONArray(items.keySet()));
            if (!next.rewardsDigest().equals(basis.rewardsDigest())) block.put(REWARDS, offeredRewards);
            return copyExcept(projection, "ledger", REWARDS)
                    .put("ledger", copyExcept(ledger, ITEMS)).put(BLOCK, block);
        }

        private synchronized Basis remember(Audience audience, String head, String retained, Basis next) {
            Basis previous = entries.get(new Key(audience, retained));
            entries.put(new Key(audience, head), next);
            if (entries.size() > MAX_BASES) entries.remove(entries.keySet().iterator().next());
            return previous;
        }
    }

    static void requireAdvertisedBasis(JSONObject projection, JSONObject request) throws JSONException {
        String basis = readHead(projection.getJSONObject(BLOCK), "basis");
        if (!basis.equals(request.opt(HEAD))) throw new JSONException("Unexpected Points catalog basis");
    }

    /** Restore before the existing Points decoder validates and commits the projection. */
    static void restore(JSONObject projection, JSONArray retainedItems, JSONObject retainedRewards) throws JSONException {
        JSONObject block = projection.getJSONObject(BLOCK);
        var fields = block.keys();
        while (fields.hasNext()) {
            if (!FIELDS.contains(fields.next())) throw new JSONException("Unknown Points catalog block field");
        }
        JSONObject ledger = projection.getJSONObject("ledger");
        String basis = readHead(block, "basis");
        String result = readHead(block, "head");
        if (basis.equals(result) || !basis.equals(head(retainedItems, retainedRewards)) || projection.has(HEAD)
                || ledger.has(ITEMS) || projection.has(REWARDS))
            throw new JSONException("Unexpected Points catalog block");

        Map<String, JSONObject> next = items(retainedItems);
        Map<String, JSONObject> changes = block.has("changes")
                ? items(block.getJSONArray("changes")) : Map.of();
        if (block.has("removed")) {
            for (String id : ids(block.getJSONArray("removed"))) {
                if (changes.containsKey(id) || next.remove(id) == null)
                    throw new JSONException("Invalid Points catalog removal");
            }
        }
        next.putAll(changes);
        if (next.size() > PointsLedger.MAX_ITEMS) throw new JSONException("Too many Points catalog items");
        Set<String> order = block.has("order") ? ids(block.getJSONArray("order")) : next.keySet();
        if (!order.equals(next.keySet())) throw new JSONException("Invalid Points catalog order");
        JSONArray restoredItems = new JSONArray();
        for (String id : order) restoredItems.put(next.get(id));
        JSONObject restoredRewards = block.has(REWARDS) ? block.getJSONObject(REWARDS) : retainedRewards;
        if (!result.equals(head(restoredItems, restoredRewards))) throw new JSONException("Points catalog digest mismatch");
        ledger.put(ITEMS, restoredItems);
        projection.put(REWARDS, restoredRewards);
        projection.remove(BLOCK);
    }

    static String head(JSONArray items, JSONObject rewards) {
        return digest(RemoteProtocol.canonical(items) + RemoteProtocol.canonical(rewards));
    }

    private static String digest(String value) {
        return RemoteProtocol.sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String readHead(JSONObject object, String field) throws JSONException {
        Object value = object.get(field);
        if (!(value instanceof String text) || !text.matches("[a-f0-9]{64}"))
            throw new JSONException("Invalid Points catalog digest");
        return text;
    }

    private static Map<String, JSONObject> items(JSONArray rows) throws JSONException {
        if (rows.length() > PointsLedger.MAX_ITEMS) throw new JSONException("Too many Points catalog items");
        Map<String, JSONObject> items = new LinkedHashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject item = rows.getJSONObject(i);
            if (items.put(PointsLedger.id(item.getString("id")), item) != null)
                throw new JSONException("Duplicate Points catalog item");
        }
        return items;
    }

    private static Set<String> ids(JSONArray rows) throws JSONException {
        if (rows.length() > PointsLedger.MAX_ITEMS) throw new JSONException("Too many Points catalog identities");
        Set<String> ids = new LinkedHashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            if (!ids.add(PointsLedger.id(rows.getString(i)))) throw new JSONException("Duplicate Points catalog identity");
        }
        return ids;
    }

    private static JSONObject copyExcept(JSONObject source, String... omitted) throws JSONException {
        JSONObject result = new JSONObject();
        Set<String> excluded = Set.of(omitted);
        var keys = source.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!excluded.contains(key)) result.put(key, source.get(key));
        }
        return result;
    }
}
