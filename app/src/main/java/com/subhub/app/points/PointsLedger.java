package com.subhub.app.points;

import com.subhub.app.points.PointsRepository.ActivityKind;
import com.subhub.app.points.PointsRepository.Entry;
import com.subhub.app.points.PointsRepository.Effect;
import com.subhub.app.points.PointsRepository.InventoryEvent;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.points.PointsRepository.Status;
import com.subhub.app.tasks.TaskDefinition;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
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
    private static final long MAX_DEBT = (long) MAX_ENTRIES * TaskDefinition.MAX_POINTS_REFUSAL_COST;
    private static final String DEBT = "pointsDebt";
    private static final int MAX_HISTORY_LABEL = 120;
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

    record Purchase(String id, Item item, Quote quote, Status status, long at, String detail, String copyId) {
        Purchase(String id, Item item, Quote quote, Status status, long at, String detail) {
            this(id, item, quote, status, at, detail, "");
        }

        Purchase change(Status next, String reason) {
            return new Purchase(id, item, quote, next, at, reason, copyId);
        }

        JSONObject json() throws JSONException {
            JSONObject row = new JSONObject().put("id", id).put("item", itemJson(item)).put("quote", quote.json())
                    .put("status", status.name()).put("at", at).put("detail", detail);
            if (itemUse()) row.put("copy", copyId);
            return row;
        }

        static Purchase from(JSONObject data) throws JSONException {
            return new Purchase(PointsLedger.id(data.getString("id")), PointsLedger.item(data.getJSONObject("item")),
                    Quote.from(data.getJSONObject("quote")), Status.valueOf(data.getString("status")),
                    integer(data, "at"), string(data, "detail", 240),
                    data.has("copy") ? PointsLedger.id(data.getString("copy")) : "");
        }

        boolean held() { return status == Status.PENDING || status == Status.APPLYING; }
        boolean itemUse() { return !copyId.isEmpty(); }
    }

    final Map<String, Item> items = new LinkedHashMap<>();
    final Map<String, Purchase> purchases = new LinkedHashMap<>();
    final Map<String, Entry> entries = new LinkedHashMap<>();
    final Map<String, String> apps = new LinkedHashMap<>();
    final Map<String, String> features = new LinkedHashMap<>();
    long total;
    long held;
    long spent;
    private long debt;

    long available() { return total - held - debt; }

    private long openCount() { return purchases.values().stream().filter(Purchase::held).count(); }

    void credit(String id, int amount, long at, String label, String reason) {
        if (amount < 0) throw new IllegalArgumentException("Invalid Points credit.");
        if (canPost(id)) addEntry(id, amount, at, label, reason);
    }

    void chargeTaskRefusal(String occurrenceId, int amount, long at, String title) {
        debit("task-refusal:" + occurrenceId, amount, at,
                title.length() > MAX_HISTORY_LABEL ? shortHistoryLabel(title) : title, "Task refused");
    }

    private void debit(String id, int amount, long at, String label, String reason) {
        if (amount <= 0 || amount > TaskDefinition.MAX_POINTS_REFUSAL_COST)
            throw new IllegalArgumentException("Invalid Points debit.");
        if (!canPost(id)) return;
        long fromAvailable = Math.min(amount, total - held);
        long nextDebt = debt + amount - fromAvailable;
        if (nextDebt > MAX_DEBT) throw new IllegalStateException("Points debt exceeds its limit.");
        total -= fromAvailable;
        debt = nextDebt;
        entries.put(id, new Entry(at, label, -amount, reason));
    }

    private boolean canPost(String id) {
        if (entries.containsKey(id)) return false;
        if (entries.size() + openCount() >= MAX_ENTRIES) throw new IllegalStateException("Points history is full.");
        return true;
    }

    /** Settle only free funds, after a reserved purchase has been charged or released. */
    private void settleDebt() {
        long payment = Math.min(debt, total - held);
        debt -= payment;
        total -= payment;
    }

    private void addEntry(String id, int amount, long at, String label, String reason) {
        addEntry(id, amount, at, label, reason, null);
    }

    private void addEntry(String id, int amount, long at, String label, String reason, InventoryEvent event) {
        total = Math.addExact(total, amount);
        if (amount > 0) settleDebt();
        if (amount < 0 && (id.startsWith("purchase:") || id.startsWith("buy:")))
            spent = Math.subtractExact(spent, amount);
        entries.put(id, new Entry(at, label, amount, reason, event));
    }

    boolean buy(String id, Item quoted, long now) {
        String key = "buy:" + id;
        if (entries.containsKey(key) || purchases.containsKey(id)) return false;
        if (entries.size() + openCount() >= MAX_ENTRIES) throw new IllegalStateException("Points history is full.");
        String reason = "";
        if (!quoted.equals(items.get(quoted.id()))) reason = "This item changed. Open the shop to try again.";
        else if (quoted.effect() == Effect.TIMED_EFFECT && quoted.approvalRequired()) reason = "This effect needs approval.";
        else if (available() < quoted.price()) reason = "There are not enough available points.";
        boolean purchased = reason.isEmpty();
        InventoryEvent event = purchased ? acquired(id, quoted, now)
                : new InventoryEvent(ActivityKind.PURCHASE_FAILED, id, "", null);
        addEntry(key, purchased ? -quoted.price() : 0, now, quoted.title(), reason, event);
        return true;
    }

    private static InventoryEvent acquired(String id, Item item, long at) {
        long expiry = item.effect() == Effect.TIMED_EFFECT ? expiresAt(item, at) : 0;
        return new InventoryEvent(ActivityKind.PURCHASED, id, "", item, expiry);
    }

    private static long expiresAt(Item item, long at) {
        return Math.addExact(at, item.minutes() * 60_000L);
    }

    Item boughtItem(String copyId) {
        Entry entry = entries.get("buy:" + copyId);
        return entry == null || entry.inventory() == null ? null : entry.inventory().item();
    }

    boolean isUseReturned(String useId) {
        Entry entry = entries.get("return:" + useId);
        return entry != null && entry.inventory() != null && entry.inventory().kind() == ActivityKind.RETURNED;
    }

    Set<String> returnedUses() {
        Set<String> returned = new HashSet<>();
        for (Entry entry : entries.values()) {
            InventoryEvent event = entry.inventory();
            if (event != null && event.kind() == ActivityKind.RETURNED) returned.add(event.useId());
        }
        return returned;
    }

    Set<String> unavailableCopies(Set<String> returned) {
        Set<String> unavailable = new HashSet<>();
        for (Entry entry : entries.values()) {
            InventoryEvent event = entry.inventory();
            if (event != null && event.kind() == ActivityKind.USED && !returned.contains(event.useId()))
                unavailable.add(event.copyId());
        }
        for (Purchase row : purchases.values()) {
            if (row.itemUse() && row.held()) unavailable.add(row.copyId());
        }
        return unavailable;
    }

    boolean use(String id, String copyId, Quote quote, long now) {
        if (purchases.containsKey(id)) return false;
        Item item = boughtItem(copyId);
        if (item == null || item.effect() == Effect.TIMED_EFFECT) return false;
        if (purchases.size() >= MAX_ENTRIES) throw new IllegalStateException("Request history is full.");
        String reason = "";
        if (unavailableCopies(returnedUses()).contains(copyId)) reason = "This copy is no longer available.";
        else if (openCount() >= MAX_OPEN) reason = "Too many item uses are in progress.";
        else if (entries.size() + openCount() >= MAX_ENTRIES) reason = "Points history is full.";
        Status status = !reason.isEmpty() ? Status.FAILED
                : item.approvalRequired() ? Status.PENDING : Status.APPLYING;
        Purchase request = new Purchase(id, item, quote, status, now, reason, copyId);
        if (status == Status.APPLYING && item.effect() == Effect.CUSTOM) finish(request, Status.APPROVED, now, "");
        else if (status == Status.FAILED && entries.size() + openCount() < MAX_ENTRIES)
            finish(request, Status.FAILED, now, reason);
        else purchases.put(id, request);
        return true;
    }

    boolean returnUse(String id, long now) {
        Entry usage = entries.get("use:" + id);
        if (usage == null || usage.inventory().kind() != ActivityKind.USED)
            throw new IllegalStateException("This item use is unavailable.");
        InventoryEvent used = usage.inventory();
        Item item = boughtItem(used.copyId());
        if (item == null || item.effect() != Effect.CUSTOM)
            throw new IllegalStateException("Only a completed custom item can be returned.");
        String key = "return:" + id;
        if (entries.containsKey(key)) return false;
        if (entries.size() + openCount() >= MAX_ENTRIES) throw new IllegalStateException("Points history is full.");
        addEntry(key, 0, now, item.title(), "", new InventoryEvent(ActivityKind.RETURNED, used.copyId(), id, null));
        return true;
    }

    void adjust(int amount, String reason, long now) {
        String id = UUID.randomUUID().toString();
        if (amount < 0) debit(id, Math.negateExact(amount), now, "Points removed", reason);
        else credit(id, amount, now, "Points added", reason);
    }

    boolean request(String id, Item quoted, Quote quote, long now) {
        if (purchases.containsKey(id) || entries.containsKey("buy:" + id)) return false;
        if (purchases.size() >= MAX_ENTRIES) throw new IllegalStateException("Request history is full.");
        Item current = items.get(quoted.id());
        String reason = "";
        if (!quoted.equals(current)) reason = "This item changed. Open the shop to try again.";
        else if (quoted.effect() == Effect.TIMED_EFFECT && !quoted.approvalRequired())
            reason = "This effect can be purchased immediately.";
        else if (available() < quoted.price()) reason = "There are not enough available points.";
        else if (openCount() >= MAX_OPEN)
            reason = "Too many requests are awaiting a decision.";
        else if (entries.size() + openCount() >= MAX_ENTRIES)
            reason = "Points history is full.";
        if (reason.isEmpty()) held += quoted.price();
        purchases.put(id, new Purchase(id, quoted, quote,
                reason.isEmpty() ? Status.PENDING : Status.FAILED, now, reason));
        return true;
    }

    void decide(String id, boolean approve, long now) {
        Purchase request = purchases.get(id);
        if (request == null || request.status != Status.PENDING)
            throw new IllegalStateException("This request is no longer pending.");
        if (!approve) finish(request, Status.DENIED, now, "");
        else if (request.item.effect() == Effect.CUSTOM || request.item.effect() == Effect.TIMED_EFFECT)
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
        return total == other.total && held == other.held && spent == other.spent && debt == other.debt && items.equals(other.items)
                && List.copyOf(items.keySet()).equals(List.copyOf(other.items.keySet()))
                && purchases.equals(other.purchases) && entries.equals(other.entries)
                && apps.equals(other.apps) && features.equals(other.features);
    }

    private void finish(Purchase request, Status status, long now, String reason) {
        if (request.itemUse()) {
            ActivityKind event = switch (status) {
                case APPROVED -> ActivityKind.USED;
                case DENIED -> ActivityKind.USE_DENIED;
                case CANCELLED -> ActivityKind.USE_CANCELLED;
                case FAILED -> ActivityKind.USE_FAILED;
                default -> throw new IllegalArgumentException("Expected a finished item use");
            };
            addEntry("use:" + request.id, 0, now, request.item.title(), reason,
                    new InventoryEvent(event, request.copyId(), request.id(), null));
        } else {
            if (status == Status.APPROVED) {
                Item item = request.item();
                if (item.effect() == Effect.TIMED_EFFECT)
                    addEntry("buy:" + request.id(), -item.price(), now, item.title(), "", acquired(request.id(), item, now));
                else addEntry("purchase:" + request.id(), -item.price(), now, item.title(), "");
            }
            held -= request.item.price();
            settleDebt();
        }
        purchases.put(request.id, request.change(status, reason));
    }

    JSONObject encode(boolean projection) throws JSONException {
        return encode(projection, true, true);
    }

    JSONArray catalog() throws JSONException {
        return catalog(true);
    }

    JSONArray catalog(boolean effects) throws JSONException {
        JSONArray catalog = new JSONArray();
        for (Item item : items.values()) {
            if (effects || item.effect() != Effect.TIMED_EFFECT) catalog.put(itemJson(item));
        }
        return catalog;
    }

    boolean reorderItems(List<String> expected, List<String> order) {
        if (!expected.equals(new ArrayList<>(items.keySet())))
            throw new IllegalStateException("The shop changed. Open the shop to try again.");
        if (order.size() != items.size() || !new HashSet<>(order).equals(items.keySet()))
            throw new IllegalArgumentException("The shop order must include each item once.");
        if (expected.equals(order)) return false;
        Map<String, Item> reordered = new LinkedHashMap<>();
        for (String id : order) reordered.put(id, items.get(id));
        items.clear();
        items.putAll(reordered);
        return true;
    }

    JSONObject encode(boolean projection, boolean canCancel, boolean previewHistory) throws JSONException {
        return encode(projection, canCancel, previewHistory, false);
    }

    JSONObject encode(boolean projection, boolean canCancel, boolean previewHistory, boolean debtSupported) throws JSONException {
        return encode(projection, canCancel, previewHistory, debtSupported, true);
    }

    JSONObject encode(boolean projection, boolean canCancel, boolean previewHistory, boolean debtSupported,
            boolean effects) throws JSONException {
        JSONArray requests = new JSONArray();

        List<Purchase> sortedPurchases = new ArrayList<>(purchases.values());
        for (int i = 0; i < sortedPurchases.size(); i++) {
            Purchase row = sortedPurchases.get(i);
            if (!effects && row.item().effect() == Effect.TIMED_EFFECT) continue;
            if (!projection || row.held() || sortedPurchases.size() - i <= MAX_HISTORY) {
                if (!canCancel && row.status() == Status.CANCELLED) row = row.change(Status.DENIED, "");
                requests.put(row.json());
            }
        }
        int offset = projection ? Math.max(0, entries.size() - MAX_HISTORY) : 0;
        JSONArray history = !projection || previewHistory ? history(offset, projection ? MAX_HISTORY : MAX_ENTRIES, effects) : new JSONArray();
        JSONObject data = new JSONObject().put("total", total).put("held", held).put("spent", spent).put("items", catalog(effects))
                .put("requests", requests).put("history", history)
                .put("apps", projection ? new JSONObject() : new JSONObject(apps))
                .put("features", projection ? new JSONObject() : new JSONObject(features));
        // While debt is outstanding, total equals held, so legacy peers see zero spendable points.
        if (debt != 0 && (!projection || debtSupported)) data.put(DEBT, debt);
        return data;
    }

    JSONArray history(int offset, int count) throws JSONException {
        return history(offset, count, true);
    }

    JSONArray history(int offset, int count, boolean effects) throws JSONException {
        if (offset < 0 || offset > entries.size()) throw new JSONException("Invalid Points history position");
        JSONArray history = new JSONArray();
        if (offset == entries.size()) return history;
        List<Map.Entry<String, Entry>> sorted = new ArrayList<>(entries.entrySet());
        for (int i = offset; i < Math.min(offset + count, sorted.size()); i++) {
            var row = sorted.get(i);
            Entry entry = row.getValue();
            JSONObject data = new JSONObject().put("id", row.getKey()).put("at", entry.at())
                    .put("label", entry.label()).put("points", entry.points()).put("reason", entry.detail());
            InventoryEvent event = entry.inventory();
            if (isTaskCredit(row.getKey(), entry.points(), event) && entry.label().length() > MAX_HISTORY_LABEL) {
                // Older Points peers still read the bounded label and ignore the full title.
                data.put("label", shortHistoryLabel(entry.label())).put("taskTitle", entry.label());
            }
            // Legacy peers retain the debit and cursor position without interpreting the effect copy.
            if (event != null && (effects || event.expiresAt() == 0)) {
                data.put("event", event.kind().name()).put("copy", event.copyId());
                if (!event.useId().isEmpty()) data.put("use", event.useId());
                if (event.item() != null) data.put("item", itemJson(event.item()));
                if (event.expiresAt() != 0) data.put("expiresAt", event.expiresAt());
            }
            history.put(data);
        }
        return history;
    }

    void readHistory(JSONArray entries, int max) throws JSONException {
        readHistory(entries, max, true);
    }

    void readHistory(JSONArray entries, int max, boolean effects) throws JSONException {
        if (entries.length() > max) throw new JSONException("Too many Points history records");
        for (int i = 0; i < entries.length(); i++) {
            JSONObject row = entries.getJSONObject(i);
            String key = string(row, "id", 300);
            long points = integer(row, "points");
            long at = integer(row, "at");
            InventoryEvent event = row.has("event") ? event(row, key, points, at, effects) : null;
            if (event == null && row.has("expiresAt")) throw new JSONException("Unexpected Points copy expiry");
            boolean taskCredit = isTaskCredit(key, points, event);
            // Existing local ledgers can contain a full title in the original label field.
            String label = string(row, "label", taskCredit ? TaskDefinition.MAX_TITLE_LENGTH : MAX_HISTORY_LABEL);
            if (row.has("taskTitle")) {
                String title = string(row, "taskTitle", TaskDefinition.MAX_TITLE_LENGTH);
                if (!taskCredit || title.length() <= MAX_HISTORY_LABEL || !label.equals(shortHistoryLabel(title)))
                    throw new JSONException("Invalid Points task title");
                label = title;
            }
            this.entries.put(key, new Entry(at, label, points, string(row, "reason", 240), event));
        }
    }

    private static boolean isTaskCredit(String id, long points, InventoryEvent event) {
        return id.startsWith("task:") && points > 0 && event == null;
    }

    private static String shortHistoryLabel(String title) {
        int end = MAX_HISTORY_LABEL;
        if (Character.isSurrogatePair(title.charAt(end - 1), title.charAt(end))) end--;
        return title.substring(0, end);
    }

    private static InventoryEvent event(JSONObject row, String key, long points, long at, boolean effects) throws JSONException {
        ActivityKind kind = ActivityKind.valueOf(row.getString("event"));
        String copy = id(row.getString("copy"));
        String use = row.has("use") ? id(row.getString("use")) : "";
        Item snapshot = row.has("item") ? item(row.getJSONObject("item"), effects) : null;
        boolean timed = snapshot != null && snapshot.effect() == Effect.TIMED_EFFECT;
        long expires = row.has("expiresAt") ? integer(row, "expiresAt") : 0;
        if (timed ? expires <= 0 || expires != expiresAt(snapshot, at) : row.has("expiresAt"))
            throw new JSONException("Invalid Points copy expiry");
        boolean valid = switch (kind) {
            case PURCHASED -> key.equals("buy:" + copy) && use.isEmpty() && snapshot != null
                    && points == -snapshot.price();
            case PURCHASE_FAILED -> key.equals("buy:" + copy) && use.isEmpty() && snapshot == null && points == 0;
            case USED, USE_DENIED, USE_CANCELLED, USE_FAILED ->
                    !use.isEmpty() && key.equals("use:" + use) && snapshot == null && points == 0;
            case RETURNED -> !use.isEmpty() && key.equals("return:" + use) && snapshot == null && points == 0;
        };
        if (!valid) throw new JSONException("Invalid Points inventory event");
        return new InventoryEvent(kind, copy, use, snapshot, expires);
    }

    static PointsLedger decode(JSONObject data, boolean projection, boolean wire) throws JSONException {
        return decode(data, projection, wire, false);
    }

    static PointsLedger decode(JSONObject data, boolean projection, boolean wire, boolean debtSupported) throws JSONException {
        return decode(data, projection, wire, debtSupported, true);
    }

    static PointsLedger decode(JSONObject data, boolean projection, boolean wire, boolean debtSupported,
            boolean effects) throws JSONException {
        PointsLedger ledger = new PointsLedger();
        if (data.length() == 0) return ledger;
        ledger.total = integer(data, "total");
        ledger.held = integer(data, "held");
        if (ledger.held < 0 || ledger.total < ledger.held) throw new JSONException("Invalid points balance");
        if (data.has(DEBT)) {
            ledger.debt = integer(data, DEBT);
            if ((wire && !debtSupported) || ledger.debt <= 0 || ledger.debt > MAX_DEBT || ledger.total != ledger.held)
                throw new JSONException("Invalid Points debt");
        }
        JSONArray items = array(data, "items", MAX_ITEMS);
        for (int i = 0; i < items.length(); i++) {
            Item item = item(items.getJSONObject(i), effects);
            ledger.items.put(item.id(), item);
        }
        JSONArray purchases = array(data, "requests", projection ? MAX_OPEN + MAX_HISTORY : MAX_ENTRIES);
        for (int i = 0; i < purchases.length(); i++) {
            Purchase purchase = Purchase.from(purchases.getJSONObject(i));
            if (purchase.item().effect() == Effect.TIMED_EFFECT
                    && (!effects || purchase.itemUse() || purchase.status() == Status.APPLYING))
                throw new JSONException("Invalid Points effect request");
            ledger.purchases.put(purchase.id, purchase);
        }
        ledger.readHistory(data.getJSONArray("history"), wire ? MAX_HISTORY : MAX_ENTRIES, effects);
        ledger.spent = data.has("spent") ? integer(data, "spent") : ledger.entries.entrySet().stream()
                .filter(row -> (row.getKey().startsWith("purchase:") || row.getKey().startsWith("buy:"))
                        && row.getValue().points() < 0)
                .mapToLong(row -> -row.getValue().points()).sum();
        if (ledger.spent < 0) throw new JSONException("Invalid Points spent total");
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
                .put("effect", item.effect().name()).put("targets", new JSONArray(item.targets())).put("minutes", item.minutes())
                .put("approvalRequired", item.approvalRequired());
    }

    static Item item(JSONObject data) throws JSONException {
        return item(data, true);
    }

    static Item item(JSONObject data, boolean effects) throws JSONException {
        JSONArray targets = array(data, "targets", 8);
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < targets.length(); i++) keys.add(targets.getString(i));
        Object approval = data.has("approvalRequired") ? data.get("approvalRequired") : Boolean.TRUE;
        if (!(approval instanceof Boolean required)) throw new JSONException("Invalid Points approval setting");
        Effect effect = Effect.valueOf(data.getString("effect"));
        if (effect == Effect.TIMED_EFFECT && !effects) throw new JSONException("Points effects were not negotiated");
        return validate(new Item(id(data.getString("id")), string(data, "title", 80),
                string(data, "description", 240), Math.toIntExact(integer(data, "price")),
                string(data, "icon", 16), effect, keys,
                Math.toIntExact(integer(data, "minutes")), required));
    }

    static Item validate(Item item) {
        if (item.title().trim().isEmpty() || item.title().length() > 80 || item.description().length() > 240
                || invalidText(item.title()) || invalidText(item.description())
                || item.price() <= 0 || item.price() > 1_000_000 || !ICONS.contains(item.icon()))
            throw new IllegalArgumentException("Enter a title, valid price and icon.");
        int maxMinutes = switch (item.effect()) {
            case APP_TIME, FEATURE_PAUSE, SESSION_PAUSE -> 1440;
            case TIMED_EFFECT -> PointsRepository.MAX_TIMED_EFFECT_MINUTES;
            default -> 0;
        };
        boolean targeted = item.effect() == PointsRepository.Effect.APP_TIME
                || item.effect() == PointsRepository.Effect.FEATURE_PAUSE;
        if ((maxMinutes > 0 ? item.minutes() < 1 || item.minutes() > maxMinutes : item.minutes() != 0)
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
