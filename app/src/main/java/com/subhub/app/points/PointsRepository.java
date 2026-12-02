package com.subhub.app.points;

import android.content.Context;
import android.content.SharedPreferences;
import com.subhub.app.appmode.SessionPauses;

import com.subhub.app.people.PersonId;
import com.subhub.app.remote.RemotePersonRepository;
import com.subhub.app.points.PointsLedger.Purchase;
import com.subhub.app.points.PointsLedger.Quote;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemoteProtocol.Role;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.remote.RemoteUi;
import com.subhub.app.remote.RemoteStore.Peer;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.tasks.TaskRuntime;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/** Entry point for the Points workspace and the authenticated Points exchange. */
public final class PointsRepository {
    public enum Effect { CUSTOM, APP_TIME, FEATURE_PAUSE, SESSION_PAUSE, TASK_FORGIVENESS }
    public enum Status { QUEUED, PENDING, APPLYING, APPROVED, DENIED, FAILED }
    public record Item(String id, String title, String description, int price, String icon,
                       Effect effect, List<String> targets, int minutes) {
        public Item { targets = List.copyOf(targets); }
    }
    public record Request(String id, Item item, Status status, long at, String detail) {}
    public record Entry(long at, String label, long points, String detail) {}
    public record ViewState(String name, boolean supported, long available, long held,
                            List<Item> items, List<Request> requests, List<Entry> history,
                            Map<String, String> apps, Map<String, String> features, boolean sessionPauseSupported) {}

    private static final String VERSION = PointsPeer.CAPABILITY;
    private static final int PAGE_SIZE = 10;
    private static final int MAX_TASK_REWARDS = 250;
    private static final Object EFFECT_LOCK = new Object();
    private static final int MAX_OUTBOX = 2 * PointsLedger.MAX_OPEN;
    private static final CopyOnWriteArrayList<Runnable> OBSERVERS = new CopyOnWriteArrayList<>();
    private final Context context;
    private final RemoteStore authority;
    private final SharedPreferences preferences;

    public PointsRepository(Context context) {
        this(context, RemoteFeature.get(context).store);
    }

    private PointsRepository(Context context, RemoteStore authority) {
        this.context = context.getApplicationContext();
        this.authority = authority;
        preferences = this.context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
    }

    public AutoCloseable observe(Runnable listener) {
        OBSERVERS.add(listener);
        AutoCloseable pairing = RemoteUi.observeConfiguration(listener);
        return () -> {
            OBSERVERS.remove(listener);
            pairing.close();
        };
    }

    public List<PersonId> people() {
        requireWorkspace(Role.DOM);
        return authority.peers(false).stream().filter(peer -> peer.localRole == Role.DOM
                && peer.state == RemoteStore.State.ACTIVE).map(RemotePersonRepository::id).collect(java.util.stream.Collectors.toList());
    }

    public String localDay() { return LocalDate.now().toString(); }

    public ViewState state(PersonId person) {
        Peer peer = select(person);
        if (peer == null) return new ViewState("", false, 0, 0, List.of(), List.of(), List.of(), Map.of(), Map.of(), false);
        if (!supported(peer))
            return new ViewState(peer.name, false, 0, 0, List.of(), List.of(), List.of(), Map.of(), Map.of(), false);
        try {
            var credits = peer.localRole == Role.DOM ? TaskRuntime.get(context).approvedPoints(peer) : List.<TaskRuntime.PointsCredit>of();
            synchronized (authority) {
                requireActive(peer, peer.localRole);
                State state = read(peer);
                if (mergeCredits(state.ledger, credits)) write(peer, state);
                return view(peer, state);
            }
        } catch (Exception failure) {
            throw failure(failure);
        }
    }

    public void grant(PersonId person, int points, String reason) { adjust(person, points, reason, false); }

    public void remove(PersonId person, int points, String reason) { adjust(person, points, reason, true); }

    private void adjust(PersonId person, int points, String reason, boolean debit) {
        String note = reason == null ? "" : reason.trim();
        if (points < 1 || points > 1_000_000) throw new IllegalArgumentException("Enter a valid whole-point amount.");
        if (note.isEmpty() || note.length() > 120 || PointsLedger.invalidText(note)) throw new IllegalArgumentException("Enter a reason up to 120 characters.");
        change(person, Role.DOM, state -> state.ledger.adjust(debit ? -points : points, note, now()));
    }

    public void saveItem(PersonId person, Item selected) {
        String id = selected.id().isEmpty() ? newId() : PointsLedger.id(selected.id());
        Item item = PointsLedger.validate(new Item(id, selected.title().trim(), selected.description().trim(),
                selected.price(), selected.icon(), selected.effect(), selected.targets(), selected.minutes()));
        change(person, Role.DOM, state -> {
            PointsLedger ledger = state.ledger;
            if (!selected.id().isEmpty() && !ledger.items.containsKey(id))
                throw new IllegalStateException("This item is no longer in the shop.");
            if (!ledger.items.containsKey(id) && ledger.items.size() >= PointsLedger.MAX_ITEMS)
                throw new IllegalStateException("The shop is full.");
            if (item.effect() == Effect.APP_TIME && !ledger.apps.keySet().containsAll(item.targets())
                    || item.effect() == Effect.FEATURE_PAUSE && !ledger.features.keySet().containsAll(item.targets()))
                throw new IllegalStateException("The selected targets are no longer available.");
            if (item.effect() == Effect.SESSION_PAUSE && !state.sessionPauses)
                throw new IllegalStateException("Session pause is unavailable for this Sub.");
            ledger.items.put(id, item);
        });
    }

    public void archiveItem(PersonId person, String itemId) {
        change(person, Role.DOM, state -> state.ledger.items.remove(PointsLedger.id(itemId)));
    }

    public void request(PersonId person, Item quotedItem, String quotedDay) {
        Peer peer = requirePerson(person, Role.SUB);
        try {
            Quote quote = quote(peer, quotedItem);
            change(person, Role.SUB, state -> {
                requireActive(peer, Role.SUB);
                if (quotedItem.effect() == Effect.APP_TIME
                        && (!quote.day().equals(quotedDay) || !localDay().equals(quotedDay)))
                    throw new IllegalStateException("The local day changed. Open the item again.");
                if (!quotedItem.equals(state.ledger.items.get(quotedItem.id())))
                    throw new IllegalStateException("This item changed. Open the shop to try again.");
                long queued = state.outbox.values().stream().filter(row -> "request".equals(row.optString("kind"))).count();
                if (queued >= PointsLedger.MAX_OPEN || state.outbox.size() >= MAX_OUTBOX)
                    throw new IllegalStateException("Too many requests are awaiting a decision.");
                if (view(peer, state).available() < quotedItem.price())
                    throw new IllegalStateException("There are not enough available points.");
                String id = newId();
                state.outbox.put(id, new JSONObject().put("id", id).put("kind", "request")
                        .put("item", PointsLedger.itemJson(quotedItem)).put("quote", quote.json()).put("at", now()));
            });
        } catch (Exception exception) {
            throw failure(exception);
        }
    }

    public void decide(PersonId person, String requestId, boolean approve) {
        change(person, Role.DOM, state -> state.ledger.decide(PointsLedger.id(requestId), approve, now()));
    }

    private Quote quote(Peer peer, Item item) throws Exception {
        return switch (item.effect()) {
            case CUSTOM -> Quote.EMPTY;
            case APP_TIME -> {
                ZoneId zone = ZoneId.systemDefault();
                yield new Quote(LocalDate.now(zone).toString(), zone.getId(), "");
            }
            case FEATURE_PAUSE -> {
                if (!PointsFeaturePauses.options(context, peer).keySet().containsAll(item.targets()))
                    throw new IllegalStateException("The selected features are unavailable.");
                yield Quote.EMPTY;
            }
            case SESSION_PAUSE -> new Quote("", "", sessionTarget(peer));
            case TASK_FORGIVENESS -> {
                String occurrence = TaskRuntime.get(context).latestFailedPointsTask(peer);
                if (occurrence.isEmpty()) throw new IllegalStateException("There is no failed task to forgive.");
                yield new Quote("", "", occurrence);
            }
        };
    }

    private interface Change { void apply(State state) throws JSONException; }

    private void change(PersonId person, Role role, Change change) {
        try {
            synchronized (authority) {
                Peer peer = requirePerson(person, role);
                State state = read(peer);
                change.apply(state);
                write(peer, state);
            }
        } catch (Exception exception) {
            throw failure(exception);
        }
        notifyChanged();
        RemoteFeature.get(context).changed();
    }

    private Peer select(PersonId person) {
        Role role = person.isLocal() ? Role.SUB : Role.DOM;
        requireWorkspace(role);
        for (Peer peer : authority.peers(false)) {
            if (peer.localRole == role && peer.state == RemoteStore.State.ACTIVE
                    && (person.isLocal() || person.equals(RemotePersonRepository.id(peer)))) return peer;
        }
        return null;
    }

    private void requireWorkspace(Role role) {
        boolean dom = DeviceRolePreferences.isDomWorkspace(context);
        if (role == Role.DOM && (!dom || !DeviceRolePreferences.supportsDom(context)
                || !ControllerPinManager.isDomWorkspaceUnlocked())
                || role == Role.SUB && (dom || !DeviceRolePreferences.supportsSub(context)))
            throw new SecurityException("Points workspace unavailable.");
    }

    private Peer requirePerson(PersonId person, Role role) {
        requireWorkspace(role);
        Peer selected = select(person);
        if (selected == null || selected.localRole != role || !supported(selected))
            throw new IllegalStateException("Points is unavailable for this pairing.");
        requireActive(selected, role);
        return selected;
    }

    private boolean supported(Peer peer) {
        return "1".equals(authority.metadata(peer.identity, peer.generation, VERSION, "0"));
    }

    private void requireActive(Peer peer, Role role) {
        Peer current = authority.peer(peer.identity, peer.generation);
        if (current == null || current.localRole != role || current.state != RemoteStore.State.ACTIVE || !supported(current))
            throw new SecurityException("Points pairing changed.");
    }

    /** Read-only reward labels for existing local Tasks after the current pairing is verified. */
    public static Map<String, Integer> taskRewards(Context context, Peer peer) {
        PointsRepository repository = new PointsRepository(context);
        synchronized (repository.authority) {
            if (peer.localRole != Role.SUB || !repository.supported(peer)
                    || !SubFeaturePolicy.allowed(context, "tasks")) return Map.of();
            repository.requireActive(peer, Role.SUB);
            try {
                return Map.copyOf(repository.read(peer).taskRewards);
            } catch (JSONException exception) {
                throw failure(exception);
            }
        }
    }

    public static JSONObject outgoingPage(Context context, RemoteStore authority, Peer peer) throws Exception {
        return new PointsRepository(context, authority).outgoing(peer);
    }

    private JSONObject outgoing(Peer peer) throws Exception {
        Map<String, String> apps = PointsEffects.appOptions(context, peer);
        Map<String, String> features = PointsFeaturePauses.options(context, peer);
        synchronized (authority) {
            requireActive(peer, Role.SUB);
            State state = read(peer);
            JSONArray ops = new JSONArray();
            for (JSONObject row : state.outbox.values()) {
                if (ops.length() == PAGE_SIZE) break;
                ops.put(row);
            }
            return new JSONObject().put("operations", ops).put("more", state.outbox.size() > PAGE_SIZE).put("historyThrough", state.historyThrough)
                    .put("apps", new JSONObject(apps)).put("features", new JSONObject(features))
                    .put("sessionPauses", true);
        }
    }

    public static JSONObject acceptPage(Context context, RemoteStore authority, Peer peer, JSONObject page) throws Exception {
        return new PointsRepository(context, authority).accept(peer, page);
    }

    private JSONObject accept(Peer peer, JSONObject page) throws Exception {
        TaskRuntime tasks = TaskRuntime.get(context);
        var credits = tasks.approvedPoints(peer);
        Map<String, Integer> taskRewards = tasks.pointsRewards(peer);
        JSONObject result;
        boolean changed;
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authority) {
                requireActive(peer, Role.DOM);
                State state = read(peer);
                String before = state.encode(false).toString();
                mergeCredits(state.ledger, credits);
                state.ledger.apps.clear();
                state.ledger.features.clear();
                PointsLedger.readOptions(page.getJSONObject("apps"), state.ledger.apps);
                PointsLedger.readOptions(page.getJSONObject("features"), state.ledger.features);
                state.sessionPauses = page.getBoolean("sessionPauses");
                state.taskRewards.clear();
                state.taskRewards.putAll(taskRewards);
                JSONArray operations = PointsLedger.array(page, "operations", PAGE_SIZE);
                JSONArray acknowledged = new JSONArray();
                for (int i = 0; i < operations.length(); i++) {
                    JSONObject op = operations.getJSONObject(i);
                    String id = PointsLedger.id(op.getString("id"));
                    if ("request".equals(op.getString("kind"))) {
                        Item item = PointsLedger.item(op.getJSONObject("item"));
                        Quote quote = Quote.from(op.getJSONObject("quote"));
                        validateQuote(item, quote);
                        state.ledger.request(id, item, quote, now());
                    } else if ("effect".equals(op.getString("kind"))) {
                        String requestId = PointsLedger.id(op.getString("request"));
                        boolean applied = op.getBoolean("applied");
                        Purchase purchase = state.ledger.purchases.get(requestId);
                        if (purchase != null && purchase.status() == Status.APPLYING && applied
                                && purchase.item().effect() == Effect.TASK_FORGIVENESS
                                && !tasks.forgivePointsTask(peer, purchase.quote().target(), requestId))
                            throw new IllegalStateException("Waiting for the task forgiveness to sync.");
                        state.ledger.receipt(requestId, applied, PointsLedger.string(op, "detail", 240), now());
                    } else {
                        throw new JSONException("Unknown Points operation");
                    }
                    acknowledged.put(id);
                }
                changed = !before.equals(state.encode(false).toString());
                int through = Math.toIntExact(PointsLedger.integer(page, "historyThrough"));
                JSONArray history = state.ledger.history(through, PointsLedger.MAX_HISTORY);
                int next = through + history.length();
                result = state.encode(true).put("acknowledged", acknowledged)
                        .put("historyFrom", through).put("historyPage", history)
                        .put("historyMore", next < state.ledger.entries.size());
                if (changed) write(peer, state);
            }
        }
        if (changed) notifyChanged();
        return result;
    }

    private static void validateQuote(Item item, Quote quote) throws JSONException {
        switch (item.effect()) {
            case APP_TIME -> {
                if (!LocalDate.parse(quote.day()).toString().equals(quote.day()) || !quote.target().isEmpty())
                    throw new JSONException("Invalid app time quote");
                ZoneId.of(quote.zone());
            }
            case TASK_FORGIVENESS, SESSION_PAUSE -> {
                if (quote.target().trim().isEmpty() || !quote.day().isEmpty() || !quote.zone().isEmpty())
                    throw new JSONException("Invalid Points target");
            }
            default -> {
                if (!Quote.EMPTY.equals(quote)) throw new JSONException("Unexpected Points target");
            }
        }
    }

    public static boolean acceptProjection(Context context, RemoteStore authority, Peer peer, JSONObject projection) throws Exception {
        return new PointsRepository(context, authority).receive(peer, projection);
    }

    private boolean receive(Peer peer, JSONObject projection) throws Exception {
        PointsLedger ledger = PointsLedger.decode(projection.getJSONObject("ledger"), true, true);
        Map<String, String> appOptions = PointsEffects.appOptions(context, peer);
        Map<String, String> featureOptions = PointsFeaturePauses.options(context, peer);
        Map<String, Integer> rewards = decodeTaskRewards(projection.optJSONObject("taskRewards"));
        boolean taskRewardsChanged;
        boolean changed;
        synchronized (authority) {
            requireActive(peer, Role.SUB);
            State state = read(peer);
            String before = state.encode(false).toString();
            if (state.historyThrough != PointsLedger.integer(projection, "historyFrom"))
                throw new JSONException("Unexpected Points history position");
            JSONArray historyPage = PointsLedger.array(projection, "historyPage", PointsLedger.MAX_HISTORY);
            var newest = new LinkedHashMap<>(ledger.entries);
            ledger.entries.clear();
            ledger.entries.putAll(state.ledger.entries);
            ledger.readHistory(historyPage, PointsLedger.MAX_HISTORY);
            ledger.entries.putAll(newest);
            state.historyThrough += historyPage.length();
            ledger.apps.putAll(appOptions);
            ledger.features.putAll(featureOptions);
            state.ledger = ledger;
            state.sessionPauses = projection.getBoolean("sessionPauses");
            taskRewardsChanged = !rewards.equals(state.taskRewards);
            state.taskRewards.clear();
            state.taskRewards.putAll(rewards);
            JSONArray acknowledgements = PointsLedger.array(projection, "acknowledged", PAGE_SIZE);
            for (int i = 0; i < acknowledgements.length(); i++) state.outbox.remove(acknowledgements.getString(i));
            changed = !before.equals(state.encode(false).toString());
            if (changed) write(peer, state);
        }
        if (changed) notifyChanged();
        if (taskRewardsChanged) TaskRuntime.get(context).pointsRewardsChanged();
        for (Purchase purchase : ledger.purchases.values()) {
            if (purchase.status() == Status.APPLYING) applyAndAcknowledge(peer, purchase);
        }
        synchronized (authority) {
            requireActive(peer, Role.SUB);
            return projection.getBoolean("historyMore") || !read(peer).outbox.isEmpty();
        }
    }

    private void applyAndAcknowledge(Peer peer, Purchase purchase) throws Exception {
        synchronized (EFFECT_LOCK) {
            synchronized (authority) {
                requireActive(peer, Role.SUB);
                State state = read(peer);
                Purchase current = state.ledger.purchases.get(purchase.id());
                if (current == null || current.status() != Status.APPLYING
                        || state.outbox.values().stream().anyMatch(row -> purchase.id().equals(row.optString("request")))
                        || state.outbox.size() >= MAX_OUTBOX) return;
            }
            PointsEffects.Result result = apply(peer, purchase);
            if (result == PointsEffects.Result.WAITING) return;
            boolean applied = result == PointsEffects.Result.APPLIED;
            synchronized (authority) {
                requireActive(peer, Role.SUB);
                State state = read(peer);
                String id = newId();
                state.outbox.put(id, new JSONObject().put("id", id).put("kind", "effect")
                        .put("request", purchase.id()).put("applied", applied)
                        .put("detail", applied ? "" : "The original reward target is no longer available."));
                write(peer, state);
            }
        }
    }

    private PointsEffects.Result apply(Peer peer, Purchase purchase) throws Exception {
        Item item = purchase.item();
        Quote quote = purchase.quote();
        return switch (item.effect()) {
            case APP_TIME -> PointsEffects.appTime(context, peer, purchase.id(), item.targets(), item.minutes(), quote.day(), quote.zone());
            case FEATURE_PAUSE -> PointsFeaturePauses.apply(context, peer, purchase.id(), item.targets(), item.minutes())
                    ? PointsEffects.Result.APPLIED : PointsEffects.Result.UNAVAILABLE;
            case TASK_FORGIVENESS -> PointsEffects.forgiveTask(context, peer, purchase.id(), quote.target());
            case SESSION_PAUSE -> applySessionPause(peer, purchase);
            case CUSTOM -> throw new JSONException("Custom items cannot apply an effect");
        };
    }

    private String sessionTarget(Peer peer) {
        String target = SessionPauses.target(context, peer);
        if (target.isEmpty()) throw new IllegalStateException("There is no active session to pause.");
        return target;
    }

    private PointsEffects.Result applySessionPause(Peer peer, Purchase purchase) {
        return SessionPauses.apply(context, peer, purchase.id(), purchase.quote().target(), purchase.item().minutes())
                ? PointsEffects.Result.APPLIED : PointsEffects.Result.UNAVAILABLE;
    }

    private static boolean mergeCredits(PointsLedger ledger, List<TaskRuntime.PointsCredit> credits) {
        int before = ledger.entries.size();
        for (var credit : credits) {
            ledger.credit("task:" + credit.occurrenceId(), credit.amount(), credit.at(), credit.title(), "");
        }
        return before != ledger.entries.size();
    }

    private ViewState view(Peer peer, State state) throws JSONException {
        List<Request> requests = new ArrayList<>();
        long provisional = 0;
        Set<String> authoritative = new HashSet<>(state.ledger.purchases.keySet());
        for (Purchase row : state.ledger.purchases.values()) requests.add(viewRequest(row));
        for (JSONObject operation : state.outbox.values()) {
            String id = operation.getString("id");
            if (!"request".equals(operation.getString("kind")) || authoritative.contains(id)) continue;
            Item item = PointsLedger.item(operation.getJSONObject("item"));
            Quote quote = Quote.from(operation.getJSONObject("quote"));
            requests.add(viewRequest(new Purchase(id, item, quote, Status.QUEUED, operation.getLong("at"), "")));
            provisional += item.price();
        }
        requests.sort(Comparator.comparingLong(Request::at).reversed());
        List<Entry> entries = new ArrayList<>(state.ledger.entries.values());
        entries.sort(Comparator.comparingLong(Entry::at).reversed());
        return new ViewState(peer.name, true, Math.max(0, state.ledger.available() - provisional),
                state.ledger.held + provisional, List.copyOf(state.ledger.items.values()), List.copyOf(requests),
                List.copyOf(entries), Map.copyOf(state.ledger.apps), Map.copyOf(state.ledger.features), state.sessionPauses);
    }

    private static Request viewRequest(Purchase row) {
        String detail = row.detail();
        if (detail.isEmpty() && row.item().effect() == Effect.APP_TIME) detail = row.quote().day();
        return new Request(row.id(), row.item(), row.status(), row.at(), detail);
    }

    private static Map<String, Integer> decodeTaskRewards(JSONObject body) throws JSONException {
        Map<String, Integer> result = new LinkedHashMap<>();
        if (body == null) return result;
        if (body.length() > MAX_TASK_REWARDS) throw new JSONException("Too many task rewards");
        var keys = body.keys();
        while (keys.hasNext()) {
            String id = keys.next();
            if (id.isEmpty() || id.length() > 128) throw new JSONException("Invalid task identity");
            int reward = Math.toIntExact(PointsLedger.integer(body, id));
            if (reward < 1) throw new JSONException("Invalid task reward");
            result.put(id, reward);
        }
        return result;
    }

    private static final class State {
        PointsLedger ledger = new PointsLedger();
        final Map<String, Integer> taskRewards = new LinkedHashMap<>();
        final Map<String, JSONObject> outbox = new LinkedHashMap<>();
        boolean sessionPauses;
        int historyThrough;

        JSONObject encode(boolean projection) throws JSONException {
            JSONObject data = new JSONObject().put("ledger", ledger.encode(projection)).put("sessionPauses", sessionPauses)
                    .put("taskRewards", new JSONObject(taskRewards));
            if (!projection) data.put("outbox", new JSONArray(outbox.values())).put("historyThrough", historyThrough);
            return data;
        }
    }

    private State read(Peer peer) throws JSONException {
        State state = new State();
        String stored = preferences.getString(key(peer), "");
        if (stored.isEmpty()) return state;
        JSONObject data = new JSONObject(stored);
        state.sessionPauses = data.getBoolean("sessionPauses");
        state.ledger = PointsLedger.decode(data.getJSONObject("ledger"), peer.localRole == Role.SUB, false);
        state.historyThrough = data.optInt("historyThrough");
        state.taskRewards.putAll(decodeTaskRewards(data.optJSONObject("taskRewards")));
        JSONArray ops = PointsLedger.array(data, "outbox", MAX_OUTBOX);
        for (int i = 0; i < ops.length(); i++) {
            JSONObject op = ops.getJSONObject(i);
            state.outbox.put(op.getString("id"), op);
        }
        return state;
    }

    private void write(Peer peer, State state) throws JSONException {
        if (!preferences.edit().putString(key(peer), state.encode(false).toString()).commit())
            throw new IllegalStateException("Could not save Points.");
    }

    private static String key(Peer peer) { return peer.identity + ":" + peer.generation + ":" + peer.localRole; }
    private static String newId() { return UUID.randomUUID().toString(); }
    private static long now() { return System.currentTimeMillis(); }
    private static RuntimeException failure(Exception exception) {
        if (exception instanceof RuntimeException runtime) return runtime;
        return new IllegalStateException("Could not load or save Points.", exception);
    }
    private static void notifyChanged() {
        for (Runnable listener : OBSERVERS) listener.run();
    }
}
