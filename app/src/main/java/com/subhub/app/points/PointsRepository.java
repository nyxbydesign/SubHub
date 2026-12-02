package com.subhub.app.points;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;
import com.subhub.app.internal.InternalOwnerDataBroker;
import com.subhub.app.internal.InternalStorageScope;
import com.subhub.app.people.DummySubPreview;
import com.subhub.app.people.InternalSubData;
import com.subhub.app.tasks.TaskRepository;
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

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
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
                            Map<String, String> apps, Map<String, String> features, boolean sessionPauseSupported,
                            boolean internalSub) {}

    private static final String VERSION = PointsPeer.CAPABILITY;
    private static final int PAGE_SIZE = 10;
    private static final int MAX_TASK_REWARDS = 250;
    private static final Object EFFECT_LOCK = new Object();
    private static final int MAX_OUTBOX = 2 * PointsLedger.MAX_OPEN;
    private static final CopyOnWriteArrayList<Runnable> OBSERVERS = new CopyOnWriteArrayList<>();
    private final Context context;
    private final RemoteStore authority;
    private final SharedPreferences preferences;
    private final boolean internalSubView;
    private final long controllerRevision;
    private final String previewGeneration;

    public PointsRepository(Context context) {
        this(context, false);
    }

    public PointsRepository(Context context, boolean internalSubView) {
        this(context, internalSubView ? null : RemoteFeature.get(context).store, internalSubView);
    }

    private PointsRepository(Context context, RemoteStore authority) {
        this(context, authority, false);
    }

    private PointsRepository(Context context, RemoteStore authority, boolean internalSubView) {
        this.context = context.getApplicationContext();
        this.authority = authority;
        this.internalSubView = internalSubView;
        controllerRevision = ControllerPinManager.domWorkspaceRevision();
        if (internalSubView && !DummySubPreview.isEnabled(this.context))
            throw new SecurityException("Demo Points is unavailable.");
        previewGeneration = internalSubView ? InternalSubData.get(this.context).acknowledged().generation : "";
        preferences = authority == null ? null
                : this.context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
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
        if (internalSubView) throw new SecurityException("Demo preview cannot list other profiles.");
        List<PersonId> people = new ArrayList<>();
        for (Peer peer : authority.peers(false))
            if (peer.localRole == Role.DOM && peer.state == RemoteStore.State.ACTIVE)
                people.add(RemotePersonRepository.id(peer));
        if (DummySubPreview.isEnabled(context)) people.add(PersonId.INTERNAL);
        return List.copyOf(people);
    }

    public String localDay() { return LocalDate.now().toString(); }

    public ViewState state(PersonId person) {
        if (PersonId.INTERNAL.equals(person)) return demoState();
        Peer peer = select(person);
        if (peer == null) return new ViewState("", false, 0, 0, List.of(), List.of(), List.of(), Map.of(), Map.of(), false, false);
        if (!supported(peer))
            return new ViewState(peer.name, false, 0, 0, List.of(), List.of(), List.of(), Map.of(), Map.of(), false, false);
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
            if (PersonId.INTERNAL.equals(person)) requireDemoEffect(item.effect());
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
        if (PersonId.INTERNAL.equals(person)) {
            requestDemo(quotedItem);
            return;
        }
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
        if (PersonId.INTERNAL.equals(person)) {
            decideDemo(PointsLedger.id(requestId), approve);
            return;
        }
        change(person, Role.DOM, state -> state.ledger.decide(PointsLedger.id(requestId), approve, now()));
    }

    private record DemoTarget(InternalSubData data, String generation) {}

    private DemoTarget requireDemo(Role requested) {
        requireWorkspace(Role.DOM);
        if (internalSubView != (requested == Role.SUB) || !DummySubPreview.isEnabled(context))
            throw new SecurityException("Demo Points access changed.");
        InternalSubData data = InternalSubData.get(context);
        String generation = internalSubView ? previewGeneration : data.acknowledged().generation;
        if (!DummySubPreview.current(context, generation, controllerRevision))
            throw new SecurityException("Demo Points access changed.");
        return new DemoTarget(data, generation);
    }

    private TaskRepository demoTasks(DemoTarget demo) {
        return new TaskRepository(context, PersonId.INTERNAL, false, demo.generation(), controllerRevision);
    }

    private static void requireDemoEffect(Effect effect) {
        if (effect != Effect.CUSTOM && effect != Effect.TASK_FORGIVENESS)
            throw new IllegalStateException("This reward is unavailable for Demo Sub.");
    }

    private ViewState demoState() {
        DemoTarget demo = requireDemo(internalSubView ? Role.SUB : Role.DOM);
        try {
            TaskRepository tasks = demoTasks(demo);
            List<TaskRuntime.PointsCredit> credits = tasks.approvedPoints();
            List<Purchase> applying = withDemo(demo, (state, access) -> {
                mergeCredits(state.ledger, credits);
                List<Purchase> pending = new ArrayList<>();
                for (Purchase purchase : state.ledger.purchases.values()) {
                    if (purchase.status() == Status.APPLYING) pending.add(purchase);
                }
                return pending;
            });
            for (Purchase purchase : applying) {
                try { settleDemo(demo, tasks, purchase); }
                catch (Exception uncertain) {
                    android.util.Log.w("Points", "Demo reward completion is pending");
                }
            }
            return withDemo(demo, (state, access) -> view(access.record().profile.name, state, true));
        } catch (Exception problem) {
            throw failure(problem);
        }
    }

    private void requestDemo(Item item) {
        DemoTarget demo = requireDemo(Role.SUB);
        requireDemoEffect(item.effect());
        try {
            Quote quote = Quote.EMPTY;
            if (item.effect() == Effect.TASK_FORGIVENESS) {
                String occurrence = demoTasks(demo).latestFailedPointsTask();
                if (occurrence.isEmpty()) throw new IllegalStateException("There is no failed task to forgive.");
                quote = new Quote("", "", occurrence);
            }
            Quote selected = quote;
            withDemo(demo, (state, access) -> {
                if (!item.equals(state.ledger.items.get(item.id())))
                    throw new IllegalStateException("This item changed. Open the shop to try again.");
                if (state.ledger.available() < item.price())
                    throw new IllegalStateException("There are not enough available points.");
                state.ledger.request(newId(), item, selected, now());
                return null;
            });
            notifyChanged();
        } catch (Exception problem) {
            throw failure(problem);
        }
    }

    private void decideDemo(String id, boolean approve) {
        DemoTarget demo = requireDemo(Role.DOM);
        try {
            Purchase applying = withDemo(demo, (state, access) -> {
                state.ledger.decide(id, approve, now());
                return state.ledger.purchases.get(id);
            });
            notifyChanged();
            if (applying.status() == Status.APPLYING) settleDemo(demo, demoTasks(demo), applying);
        } catch (Exception problem) {
            throw failure(problem);
        }
    }

    private void settleDemo(DemoTarget demo, TaskRepository tasks, Purchase purchase) throws Exception {
        requireDemoEffect(purchase.item().effect());
        boolean applied = purchase.item().effect() == Effect.TASK_FORGIVENESS
                && tasks.forgivePointsTask(purchase.quote().target(), purchase.id());
        withDemo(demo, (state, access) -> {
            String detail = applied ? "" : "The original reward target is no longer available.";
            state.ledger.receipt(purchase.id(), applied, detail, now());
            return null;
        });
        notifyChanged();
    }

    private interface DemoWork<T> {
        T apply(State state, InternalOwnerDataBroker.EditorAccess access) throws Exception;
    }

    /** Demo Points live inside the existing owner namespace and use its serial editor admission. */
    private <T> T withDemo(DemoTarget target, DemoWork<T> work) {
        T result = target.data().await(target.data().ownerData().submitEditor(target.generation(), controllerRevision, access -> {
            try {
                InternalStorageScope storage = access.storage();
                File base = storage.file(InternalStorageScope.Area.POINTS, "ledger.json");
                File backup = storage.file(InternalStorageScope.Area.POINTS, "ledger.json.bak");
                storage.file(InternalStorageScope.Area.POINTS, "ledger.json.new");
                AtomicFile file = new AtomicFile(base);
                byte[] before = readDemo(file, base, backup);
                State state = decode(new String(before, StandardCharsets.UTF_8), false);
                String original = state.encode(false).toString();
                T value = work.apply(state, access);
                String updated = state.encode(false).toString();
                if (!original.equals(updated)) writeDemo(file, updated.getBytes(StandardCharsets.UTF_8), access);
                access.requireCurrent();
                return value;
            } catch (Exception problem) {
                throw failure(problem);
            }
        }));
        if (!DummySubPreview.current(context, target.generation(), controllerRevision))
            throw new SecurityException("Demo Points access changed.");
        return result;
    }

    private static byte[] readDemo(AtomicFile file, File base, File backup) throws IOException {
        try { return file.readFully(); }
        catch (FileNotFoundException missing) {
            if (base.exists() || backup.exists()) throw missing;
            return new byte[0];
        }
    }

    private static void writeDemo(AtomicFile file, byte[] bytes, InternalOwnerDataBroker.EditorAccess access) throws IOException {
        access.requireCurrent();
        FileOutputStream output = file.startWrite();
        try {
            output.write(bytes);
            output.getFD().sync();
            access.requireCurrent();
        } catch (IOException | RuntimeException problem) {
            file.failWrite(output);
            throw problem;
        }
        file.finishWrite(output);
        if (!Arrays.equals(bytes, file.readFully())) throw new IOException("Demo Points write was not acknowledged");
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
        if (PersonId.INTERNAL.equals(person)) {
            DemoTarget demo = requireDemo(role);
            withDemo(demo, (state, access) -> { change.apply(state); return null; });
            notifyChanged();
            return;
        }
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
        if (internalSubView) throw new SecurityException("Demo preview cannot open other Points accounts.");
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
        List<String> newRequests = new ArrayList<>();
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
                        boolean fresh = !state.ledger.purchases.containsKey(id);
                        state.ledger.request(id, item, quote, now());
                        if (fresh && state.ledger.purchases.get(id).status() == Status.PENDING) newRequests.add(id);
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
        if (!newRequests.isEmpty()) synchronized (authority) {
            if (activeForNotice(peer)) for (String id : newRequests) PointsNotifications.request(context, peer, id);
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
        Map<String, Entry> newEntries = new LinkedHashMap<>();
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
            if (state.ledger.entries.size() != ledger.entries.size()) {
                ledger.entries.forEach((id, entry) -> {
                    if (!state.ledger.entries.containsKey(id)) newEntries.put(id, entry);
                });
            }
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
        if (!newEntries.isEmpty()) synchronized (authority) {
            if (activeForNotice(peer)) newEntries.forEach(
                    (id, entry) -> PointsNotifications.balance(context, peer, id, entry.points()));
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

    private boolean activeForNotice(Peer peer) {
        Peer current = authority.peer(peer.identity, peer.generation);
        return current != null && current.state == RemoteStore.State.ACTIVE && current.localRole == peer.localRole;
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
        return view(peer.name, state, false);
    }

    private ViewState view(String name, State state, boolean internal) throws JSONException {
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
        return new ViewState(name, true, Math.max(0, state.ledger.available() - provisional),
                state.ledger.held + provisional, List.copyOf(state.ledger.items.values()), List.copyOf(requests),
                List.copyOf(entries), Map.copyOf(state.ledger.apps), Map.copyOf(state.ledger.features), state.sessionPauses, internal);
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
        return decode(preferences.getString(key(peer), ""), peer.localRole == Role.SUB);
    }

    private static State decode(String stored, boolean projection) throws JSONException {
        State state = new State();
        if (stored.isEmpty()) return state;
        JSONObject data = new JSONObject(stored);
        state.sessionPauses = data.getBoolean("sessionPauses");
        state.ledger = PointsLedger.decode(data.getJSONObject("ledger"), projection, false);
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
