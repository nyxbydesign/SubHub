package com.subhub.app.points;

import com.subhub.app.points.PointsRepository.Entry;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.points.PointsRepository.Status;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The Dom ledger and its bounded Sub projection both use the same validated wire fields. */
final class PointsLedger {
    static final int MAX_ITEMS = 24;
    static final int MAX_OPEN = 20;
    static final int MAX_HISTORY = 24;
    static final int MAX_ENTRIES = 20_000;
    private static final Set<String> ICONS = Set.of("coins", "clock", "pause", "task", "movie", "gift", "star", "shield");

    record Quote(String day, String zone, String target) {
        static final Quote EMPTY = new Quote("", "", "");
        JSONObject json() throws JSONException {
            return new JSONObject().put("day", day).put("zone", zone).put("target", target);
        }
        static Quote from(JSONObject data) throws JSONException {
            return new Quote(string(data, "day", 10), string(data, "zone", 96), string(data, "target", 256));
        }
    }

    record Purchase(String id, Item item, Quote quote, Status status, long at, String detail) {
        Purchase change(Status next, String reason) {
            return new Purchase(id, item, quote, next, at, reason);
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("id", id).put("item", itemJson(item)).put("quote", quote.json())
                    .put("status", status.name()).put("at", at).put("detail", detail);
        }

        static Purchase from(JSONObject data) throws JSONException {
            return new Purchase(PointsLedger.id(data.getString("id")), PointsLedger.item(data.getJSONObject("item")),
                    Quote.from(data.getJSONObject("quote")), Status.valueOf(data.getString("status")),
                    integer(data, "at"), string(data, "detail", 240));
        }

        boolean held() { return status == Status.PENDING || status == Status.APPLYING; }
    }

    final Map<String, Item> items = new LinkedHashMap<>();
    final Map<String, Purchase> purchases = new LinkedHashMap<>();
    final Map<String, Entry> entries = new LinkedHashMap<>();
    final Map<String, String> apps = new LinkedHashMap<>();
    final Map<String, String> features = new LinkedHashMap<>();
    long total;
    long held;

    long available() { return total - held; }

    private long openCount() { return purchases.values().stream().filter(Purchase::held).count(); }

    void credit(String id, int amount, long at, String label, String reason) {
        if (entries.containsKey(id)) return;
        if (entries.size() + openCount() >= MAX_ENTRIES) throw new IllegalStateException("Points history is full.");
        addEntry(id, amount, at, label, reason);
    }

    private void addEntry(String id, int amount, long at, String label, String reason) {
        total = Math.addExact(total, amount);
        entries.put(id, new Entry(at, label, amount, reason));
    }

    void adjust(int amount, String reason, long now) {
        if (amount < 0 && available() < -(long) amount)
            throw new IllegalStateException("There are not enough available points.");
        credit(UUID.randomUUID().toString(), amount, now,
                amount > 0 ? "Points added" : "Points removed", reason);
    }

    void request(String id, Item quoted, Quote quote, long now) {
        if (purchases.containsKey(id)) return;
        if (purchases.size() >= MAX_ENTRIES) throw new IllegalStateException("Request history is full.");
        Item current = items.get(quoted.id());
        String reason = "";
        if (!quoted.equals(current)) reason = "This item changed. Open the shop to try again.";
        else if (available() < quoted.price()) reason = "There are not enough available points.";
        else if (openCount() >= MAX_OPEN)
            reason = "Too many requests are awaiting a decision.";
        else if (entries.size() + openCount() >= MAX_ENTRIES)
            reason = "Points history is full.";
        if (reason.isEmpty()) held += quoted.price();
        purchases.put(id, new Purchase(id, quoted, quote,
                reason.isEmpty() ? Status.PENDING : Status.FAILED, now, reason));
    }

    void decide(String id, boolean approve, long now) {
        Purchase request = purchases.get(id);
        if (request == null || request.status != Status.PENDING)
            throw new IllegalStateException("This request is no longer pending.");
        if (!approve) finish(request, Status.DENIED, now, "");
        else if (request.item.effect() == PointsRepository.Effect.CUSTOM)
            finish(request, Status.APPROVED, now, "");
        else purchases.put(id, request.change(Status.APPLYING, ""));
    }

    void receipt(String id, boolean applied, String reason, long now) {
        Purchase request = purchases.get(id);
        if (request != null && request.status == Status.APPLYING)
            finish(request, applied ? Status.APPROVED : Status.FAILED, now, reason);
    }

    boolean cancel(String id, long now) {
        Purchase request = purchases.get(id);
        if (request == null || request.status() != Status.PENDING) return false;
        finish(request, Status.CANCELLED, now, "");
        return true;
    }

    boolean sameBalanceAndContent(PointsLedger other) {
        return total == other.total && held == other.held && items.equals(other.items)
                && purchases.equals(other.purchases) && entries.equals(other.entries)
                && apps.equals(other.apps) && features.equals(other.features);
    }

    private void finish(Purchase request, Status status, long now, String reason) {
        if (status == Status.APPROVED) addEntry("purchase:" + request.id, -request.item.price(), now, request.item.title(), "");
        held -= request.item.price();
        purchases.put(request.id, request.change(status, reason));
    }

    JSONObject encode(boolean projection) throws JSONException {
        return encode(projection, true, true);
    }

    JSONArray catalog() throws JSONException {
        JSONArray catalog = new JSONArray();
        for (Item item : items.values()) catalog.put(itemJson(item));
        return catalog;
    }

    JSONObject encode(boolean projection, boolean canCancel, boolean previewHistory) throws JSONException {
        JSONArray requests = new JSONArray();

        List<Purchase> sortedPurchases = new ArrayList<>(purchases.values());
        for (int i = 0; i < sortedPurchases.size(); i++) {
            Purchase row = sortedPurchases.get(i);
            if (!projection || row.held() || sortedPurchases.size() - i <= MAX_HISTORY) {
                if (!canCancel && row.status() == Status.CANCELLED) row = row.change(Status.DENIED, "");
                requests.put(row.json());
            }
        }
        int offset = projection ? Math.max(0, entries.size() - MAX_HISTORY) : 0;
        JSONArray history = !projection || previewHistory ? history(offset, projection ? MAX_HISTORY : MAX_ENTRIES) : new JSONArray();
        return new JSONObject().put("total", total).put("held", held).put("items", catalog())
                .put("requests", requests).put("history", history)
                .put("apps", projection ? new JSONObject() : new JSONObject(apps))
                .put("features", projection ? new JSONObject() : new JSONObject(features));
    }

    JSONArray history(int offset, int count) throws JSONException {
        if (offset < 0 || offset > entries.size()) throw new JSONException("Invalid Points history position");
        JSONArray history = new JSONArray();
        if (offset == entries.size()) return history;
        List<Map.Entry<String, Entry>> sorted = new ArrayList<>(entries.entrySet());
        for (int i = offset; i < Math.min(offset + count, sorted.size()); i++) {
            var row = sorted.get(i);
            Entry entry = row.getValue();
            history.put(new JSONObject().put("id", row.getKey()).put("at", entry.at())
                    .put("label", entry.label()).put("points", entry.points()).put("reason", entry.detail()));
        }
        return history;
    }

    void readHistory(JSONArray entries, int max) throws JSONException {
        if (entries.length() > max) throw new JSONException("Too many Points history records");
        for (int i = 0; i < entries.length(); i++) {
            JSONObject row = entries.getJSONObject(i);
            this.entries.put(string(row, "id", 300), new Entry(integer(row, "at"), string(row, "label", 120),
                    integer(row, "points"), string(row, "reason", 240)));
        }
    }

    static PointsLedger decode(JSONObject data, boolean projection, boolean wire) throws JSONException {
        PointsLedger ledger = new PointsLedger();
        if (data.length() == 0) return ledger;
        ledger.total = integer(data, "total");
        ledger.held = integer(data, "held");
        if (ledger.held < 0 || ledger.total < ledger.held) throw new JSONException("Invalid points balance");
        JSONArray items = array(data, "items", MAX_ITEMS);
        for (int i = 0; i < items.length(); i++) {
            Item item = item(items.getJSONObject(i));
            ledger.items.put(item.id(), item);
        }
        JSONArray purchases = array(data, "requests", projection ? MAX_OPEN + MAX_HISTORY : MAX_ENTRIES);
        for (int i = 0; i < purchases.length(); i++) {
            Purchase purchase = Purchase.from(purchases.getJSONObject(i));
            ledger.purchases.put(purchase.id, purchase);
        }
        ledger.readHistory(data.getJSONArray("history"), wire ? MAX_HISTORY : MAX_ENTRIES);
        readOptions(data.getJSONObject("apps"), ledger.apps);
        readOptions(data.getJSONObject("features"), ledger.features);
        return ledger;
    }

    static void readOptions(JSONObject data, Map<String, String> target) throws JSONException {
        if (data.length() > 512) throw new JSONException("Too many reward options");
        var keys = data.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!key.matches("[A-Za-z0-9._-]{1,150}")) throw new JSONException("Invalid reward target");
            target.put(key, string(data, key, 100));
        }
    }

    static JSONObject itemJson(Item item) throws JSONException {
        return new JSONObject().put("id", item.id()).put("title", item.title())
                .put("description", item.description()).put("price", item.price()).put("icon", item.icon())
                .put("effect", item.effect().name()).put("targets", new JSONArray(item.targets())).put("minutes", item.minutes());
    }

    static Item item(JSONObject data) throws JSONException {
        JSONArray targets = array(data, "targets", 8);
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < targets.length(); i++) keys.add(targets.getString(i));
        return validate(new Item(id(data.getString("id")), string(data, "title", 80),
                string(data, "description", 240), Math.toIntExact(integer(data, "price")),
                string(data, "icon", 16), PointsRepository.Effect.valueOf(data.getString("effect")), keys,
                Math.toIntExact(integer(data, "minutes"))));
    }

    static Item validate(Item item) {
        if (item.title().trim().isEmpty() || item.title().length() > 80 || item.description().length() > 240
                || invalidText(item.title()) || invalidText(item.description())
                || item.price() <= 0 || item.price() > 1_000_000 || !ICONS.contains(item.icon()))
            throw new IllegalArgumentException("Enter a title, valid price and icon.");
        boolean timed = item.effect() == PointsRepository.Effect.APP_TIME
                || item.effect() == PointsRepository.Effect.FEATURE_PAUSE
                || item.effect() == PointsRepository.Effect.SESSION_PAUSE;
        boolean targeted = item.effect() == PointsRepository.Effect.APP_TIME
                || item.effect() == PointsRepository.Effect.FEATURE_PAUSE;
        if ((timed ? item.minutes() < 1 || item.minutes() > 1440 : item.minutes() != 0)
                || (targeted ? item.targets().isEmpty() || item.targets().size() > 8 : !item.targets().isEmpty())
                || item.targets().stream().anyMatch(key -> !key.matches("[A-Za-z0-9._-]{1,150}"))
                || item.targets().stream().distinct().count() != item.targets().size())
            throw new IllegalArgumentException("Choose valid reward targets and a duration.");
        return item;
    }

    static boolean invalidText(String text) {
        return text.chars().anyMatch(symbol -> Character.isISOControl(symbol) && symbol != '\n');
    }

    static String id(String value) {
        if (!UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException("Invalid Points identity");
        return value;
    }

    static String string(JSONObject row, String field, int max) throws JSONException {
        Object value = row.get(field);
        if (!(value instanceof String text) || text.length() > max)
            throw new JSONException("Invalid Points field " + field);
        return text;
    }

    static long integer(JSONObject row, String field) throws JSONException {
        Object value = row.get(field);
        if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
        throw new JSONException("Invalid Points number " + field);
    }

    static JSONArray array(JSONObject data, String field, int max) throws JSONException {
        JSONArray rows = data.getJSONArray(field);
        if (rows.length() > max) throw new JSONException("Too many Points records");
        return rows;
    }
}
