package com.subhub.app.points;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;
import com.subhub.app.internal.InternalOwnerDataBroker;
import com.subhub.app.internal.InternalStorageScope;
import com.subhub.app.people.DummySubPreview;
import com.subhub.app.people.InternalRoster;
import com.subhub.app.people.InternalSubData;
import com.subhub.app.tasks.TaskRepository;
import com.subhub.app.appmode.SessionPauses;

import com.subhub.app.people.PersonId;
import com.subhub.app.remote.RemotePersonRepository;
import com.subhub.app.points.PointsLedger.Purchase;
import com.subhub.app.points.PointsLedger.Quote;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteProtocol.Role;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.remote.RemoteUi;
import com.subhub.app.remote.RemoteStore.Peer;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.tasks.TaskPeer;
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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Entry point for the Points workspace and the authenticated Points exchange. */
public final class PointsRepository {
    public enum Effect { CUSTOM, TIMED_EFFECT, APP_TIME, FEATURE_PAUSE, SESSION_PAUSE, TASK_FORGIVENESS }
    public static final int MAX_TIMED_EFFECT_MINUTES = 525_600;
    public enum Status { QUEUED, PENDING, CANCELLING, APPLYING, APPROVED, DENIED, CANCELLED, FAILED }
    public record Item(String id, String title, String description, int price, String icon,
                       Effect effect, List<String> targets, int minutes, boolean approvalRequired) {
        public Item { targets = List.copyOf(targets); }
        public Item(String id, String title, String description, int price, String icon,
                    Effect effect, List<String> targets, int minutes) {
            this(id, title, description, price, icon, effect, targets, minutes, true);
        }
    }
    public record Request(String id, Item item, Status status, long at, String detail, boolean cancelable,
                          boolean itemUse, boolean waitingPurchase) {
        boolean isOpen() {
            return status == Status.QUEUED || status == Status.PENDING
                    || status == Status.CANCELLING || status == Status.APPLYING;
        }
    }
    enum ActivityKind { PURCHASED, PURCHASE_FAILED, USED, USE_DENIED, USE_CANCELLED, USE_FAILED, RETURNED }
    record InventoryEvent(ActivityKind kind, String copyId, String useId, Item item, long expiresAt) {
        InventoryEvent(ActivityKind kind, String copyId, String useId, Item item) {
            this(kind, copyId, useId, item, 0);
        }
    }
    public record Entry(long at, String label, long points, String detail, InventoryEvent inventory) {
        public Entry(long at, String label, long points, String detail) {
            this(at, label, points, detail, null);
        }
    }
    public record InventoryRow(String copyId, Item item, int count, List<Long> expiresAt) {
        public InventoryRow { expiresAt = List.copyOf(expiresAt); }
        public InventoryRow(String copyId, Item item, int count) { this(copyId, item, count, List.of()); }
    }
    public record ViewState(String name, boolean supported, long available, long held, long spent,
                            List<Item> items, List<Request> requests, List<Entry> history,
                            Map<String, String> apps, Map<String, String> features, boolean sessionPauseSupported,
                            boolean internalSub, List<InventoryRow> inventory, Set<String> returnedUses,
                            Map<String, String> shopIcons) {
        public ViewState { shopIcons = Map.copyOf(shopIcons); }
    }
    record Roster(List<PersonId> people, Map<PersonId, Peer> peers, String demoGeneration) {
        String demoGeneration(PersonId id) {
            return PersonId.INTERNAL.equals(id) ? demoGeneration : "";
        }
        boolean matches(Roster current) {
            return people.equals(current.people) && demoGeneration.equals(current.demoGeneration);
        }
    }
    record RosterSummary(String name, boolean supported, long available, long held, List<Request> requests) {}

    private static final String VERSION = PointsPeer.CAPABILITY;
    private static final int PAGE_SIZE = 10;
    private static final int MAX_TASK_REWARDS = 250;
    private static final Object EFFECT_LOCK = new Object();
    private static final int MAX_OUTBOX = 2 * PointsLedger.MAX_OPEN;
    private static final CopyOnWriteArrayList<Runnable> OBSERVERS = new CopyOnWriteArrayList<>();
    private static final String PERSISTENCE_CONFIRMATION = "persistence_confirmation";
    private static final String SHOP_ICONS_SUFFIX = ":shop_icons";
    private static final int MAX_STORED_SHOP_ICONS = 16 * 1024 * 1024;
    private static final Set<SharedPreferences> UNCERTAIN_STORES =
            Collections.newSetFromMap(new WeakHashMap<>());
    private final Context context;
    private final RemoteStore authority;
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
    }

    public static AutoCloseable observe(Runnable listener) {
        OBSERVERS.add(listener);
        AutoCloseable pairing = RemoteUi.observeConfiguration(listener);
        return () -> {
            OBSERVERS.remove(listener);
            pairing.close();
        };
    }

    long peerRevision() {
        return authority == null ? 0 : authority.pointsPresentationRevision();
    }

    public List<PersonId> people() {
        return loadRoster().people();
    }

    Roster loadRoster() {
        requireRosterAccess();
        InternalSubData.loadIfProvisioned(context);
        return currentRoster();
    }

    Roster currentRoster() {
        requireRosterAccess();
        Map<PersonId, Peer> peers = new LinkedHashMap<>();
        for (Peer peer : authority.activePeers(Role.DOM))
            peers.put(RemotePersonRepository.id(peer), peer);
        List<PersonId> people = new ArrayList<>(peers.keySet());
        String generation = InternalRoster.generation(context);
        if (!generation.isEmpty()) people.add(PersonId.INTERNAL);
        return new Roster(List.copyOf(people), Map.copyOf(peers), generation);
    }

    private void requireRosterAccess() {
        requireWorkspace(Role.DOM);
        if (internalSubView) throw new SecurityException("Demo preview cannot list other profiles.");
    }

    public String localDay() { return LocalDate.now().toString(); }

    public ViewState state(PersonId person) {
        return state(person, "");
    }

    ViewState state(PersonId person, String demoGeneration) {
        return state(person, demoGeneration, null, false);
    }

    ViewState homeState(PersonId person, String demoGeneration) {
        return state(person, demoGeneration, null, true);
    }

    ViewState homeState(Roster roster, PersonId person) {
        requireRosterAccess();
        return state(person, roster.demoGeneration(person), roster, true);
    }

    private ViewState state(PersonId person, String demoGeneration, Roster roster, boolean home) {
        if (PersonId.INTERNAL.equals(person))
            return demoState(demoGeneration, (state, access) ->
                    view(access.record().profile.name, state, true, internalSubView, home, !internalSubView));
        Peer peer = roster == null ? select(person) : roster.peers().get(person);
        if (peer == null) return unavailable("");
        if (!supported(peer))
            return unavailable(peer.name);
        try {
            PeerState read = readActive(peer, true);
            return view(read.peer().name, read.state(), false, read.canCancel(), home, peer.localRole == Role.DOM);
        } catch (Exception failure) {
            throw failure(failure);
        }
    }

    RosterSummary rosterSummary(Roster roster, PersonId person) {
        requireRosterAccess();
        if (PersonId.INTERNAL.equals(person))
            return demoState(roster.demoGeneration(person), (state, access) ->
                    rosterSummary(access.record().profile.name, state));
        Peer peer = roster.peers().get(person);
        if (peer == null) return new RosterSummary("", false, 0, 0, List.of());
        if (!supported(peer)) return new RosterSummary(peer.name, false, 0, 0, List.of());
        try {
            PeerState read = readActive(peer, false);
            return rosterSummary(read.peer().name, read.state());
        } catch (Exception failure) {
            throw failure(failure);
        }
    }

    private static RosterSummary rosterSummary(String name, State state) throws JSONException {
        List<Request> pending = new ArrayList<>();
        for (Purchase purchase : state.ledger.purchases.values())
            if (purchase.status() == Status.PENDING) pending.add(viewRequest(purchase, false, Set.of()));
        pending.sort(Comparator.comparingLong(Request::at).reversed());
        long provisional = provisionalHold(state);
        return new RosterSummary(name, true, availableAfterProvisional(state.ledger, provisional),
                state.ledger.held + provisional, List.copyOf(pending));
    }

    private record PeerState(Peer peer, State state, boolean canCancel) {}

    private PeerState readActive(Peer peer, boolean includeShopIcons) throws Exception {
        TaskRuntime.PointsProjection taskPoints = peer.localRole == Role.DOM
                ? TaskRuntime.get(context).pointsProjection(peer) : null;
        synchronized (authority) {
            Peer current = requireActive(peer, peer.localRole);
            State state = read(current);
            if (taskPoints != null && mergeTaskPoints(state.ledger, taskPoints.credits(), taskPoints.refusals()))
                write(current, state);
            if (includeShopIcons) state.shopIcons = readPackedIcons(current);
            return new PeerState(current, state, peer.localRole == Role.SUB && cancellationSupported(current));
        }
    }

    private static ViewState unavailable(String name) {
        return new ViewState(name, false, 0, 0, 0, List.of(), List.of(), List.of(),
                Map.of(), Map.of(), false, false, List.of(), Set.of(), Map.of());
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
        saveItem(person, selected, null);
    }

    /** A null preview preserves the current icon, and an empty string selects the built-in icon. */
    public void saveItem(PersonId person, Item selected, String encodedIcon) {
        if (encodedIcon != null && !encodedIcon.isEmpty() && !PointsIconImage.isValid(encodedIcon))
            throw new IllegalArgumentException("Invalid Points shop icon.");
        String id = selected.id().isEmpty() ? newId() : PointsLedger.id(selected.id());
        Item item = PointsLedger.validate(new Item(id, selected.title().trim(), selected.description().trim(),
                selected.price(), selected.icon(), selected.effect(), selected.targets(), selected.minutes(),
                selected.approvalRequired()));
        change(person, Role.DOM, encodedIcon != null, state -> {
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
            if (encodedIcon != null) state.setShopIcon(id, encodedIcon);
            return true;
        });
    }

    public void archiveItem(PersonId person, String itemId) {
        String id = PointsLedger.id(itemId);
        change(person, Role.DOM, true, state -> {
            boolean changed = state.ledger.items.remove(id) != null;
            if (changed) state.setShopIcon(id, "");
            return changed;
        });
    }

    public void reorderItems(PersonId person, List<String> expectedOrder, List<String> orderedIds) {
        List<String> expected = List.copyOf(expectedOrder);
        List<String> order = List.copyOf(orderedIds);
        change(person, Role.DOM, false, state -> state.ledger.reorderItems(expected, order));
    }

    public void buy(PersonId person, Item quotedItem) {
        if (quotedItem.effect() == Effect.TIMED_EFFECT && quotedItem.approvalRequired())
            throw new IllegalStateException("This effect needs approval.");
        String id = newId();
        change(person, Role.SUB, state -> {
            requireTimedEffectsPeer(person, quotedItem);
            if (!quotedItem.equals(state.ledger.items.get(quotedItem.id())))
                throw new IllegalStateException("This item changed. Open the shop to try again.");
            if (state.ledger.available() - provisionalHold(state) < quotedItem.price())
                throw new IllegalStateException("There are not enough available points.");
            if (PersonId.INTERNAL.equals(person)) {
                state.ledger.buy(id, quotedItem, now());
                return;
            }
            enqueue(state, id, new JSONObject().put("kind", "buy")
                    .put("item", PointsLedger.itemJson(quotedItem)).put("at", now()));
        });
    }

    public void use(PersonId person, InventoryRow row) {
        if (row.item().effect() == Effect.TIMED_EFFECT)
            throw new IllegalStateException("This effect starts when acquired.");
        String id = newId();
        String copy = PointsLedger.id(row.copyId());
        try {
            if (PersonId.INTERNAL.equals(person)) {
                useDemo(id, copy, row.item());
                return;
            }
            Peer peer = requirePerson(person, Role.SUB);
            Quote quote = quote(peer, row.item());
            change(person, Role.SUB, state -> {
                requireActive(peer, Role.SUB);
                requireAvailableCopy(state, copy, row.item());
                enqueue(state, id, new JSONObject().put("kind", "use").put("copy", copy)
                        .put("quote", quote.json()).put("at", now()));
            });
        } catch (Exception problem) {
            throw failure(problem);
        }
    }

    public void returnUse(PersonId person, String useId) {
        String id = PointsLedger.id(useId);
        change(person, Role.DOM, state -> state.ledger.returnUse(id, now()));
    }

    private static void enqueue(State state, String id, JSONObject operation) throws JSONException {
        if (state.outbox.size() >= MAX_OUTBOX) throw new IllegalStateException("Sync Points before trying again.");
        state.outbox.put(id, operation.put("id", id));
    }

    private static void requireAvailableCopy(State state, String copy, Item item) {
        if (item.effect() == Effect.TIMED_EFFECT || !item.equals(state.ledger.boughtItem(copy))
                || state.ledger.unavailableCopies(state.ledger.returnedUses()).contains(copy)
                || state.outbox.values().stream().anyMatch(row -> "use".equals(row.optString("kind"))
                        && copy.equals(row.optString("copy"))))
            throw new IllegalStateException("This copy is no longer available.");
    }

    public void request(PersonId person, Item quotedItem, String quotedDay) {
        if (quotedItem.effect() == Effect.TIMED_EFFECT && !quotedItem.approvalRequired())
            throw new IllegalStateException("This effect can be purchased immediately.");
        if (PersonId.INTERNAL.equals(person)) {
            requestDemo(quotedItem);
            return;
        }
        Peer peer = requirePerson(person, Role.SUB);
        try {
            Quote quote = quote(peer, quotedItem);
            change(person, Role.SUB, state -> {
                requireActive(peer, Role.SUB);
                requireTimedEffectsPeer(person, quotedItem);
                if (quotedItem.effect() == Effect.APP_TIME
                        && (!quote.day().equals(quotedDay) || !localDay().equals(quotedDay)))
                    throw new IllegalStateException("The local day changed. Open the item again.");
                if (!quotedItem.equals(state.ledger.items.get(quotedItem.id())))
                    throw new IllegalStateException("This item changed. Open the shop to try again.");
                long queued = state.outbox.values().stream().filter(row -> "request".equals(row.optString("kind"))).count();
                if (queued >= PointsLedger.MAX_OPEN || state.outbox.size() >= MAX_OUTBOX)
                    throw new IllegalStateException("Too many requests are awaiting a decision.");
                if (state.ledger.available() - provisionalHold(state) < quotedItem.price())
                    throw new IllegalStateException("There are not enough available points.");
                String id = newId();
                state.outbox.put(id, new JSONObject().put("id", id).put("kind", "request")
                        .put("item", PointsLedger.itemJson(quotedItem)).put("quote", quote.json()).put("at", now()));
            });
        } catch (Exception exception) {
            throw failure(exception);
        }
    }

    private void requireTimedEffectsPeer(PersonId person, Item item) {
        if (item.effect() == Effect.TIMED_EFFECT && !PersonId.INTERNAL.equals(person)
                && !PointsPeer.timedEffectsSupported(authority, requirePerson(person, Role.SUB)))
            throw new IllegalStateException("Update both devices to purchase effects.");
    }

    public void decide(PersonId person, String requestId, boolean approve) {
        if (PersonId.INTERNAL.equals(person)) {
            decideDemo(PointsLedger.id(requestId), approve);
            return;
        }
        change(person, Role.DOM, state -> state.ledger.decide(PointsLedger.id(requestId), approve, now()));
    }

    public void cancel(PersonId person, String requestId) {
        String id = PointsLedger.id(requestId);
        change(person, Role.SUB, state -> {
            if (PersonId.INTERNAL.equals(person)) {
                state.ledger.cancel(id, now());
                return;
            }
            Peer peer = requirePerson(person, Role.SUB);
            if (!cancellationSupported(peer)) throw new IllegalStateException("Update both devices to cancel requests.");
            Purchase saved = state.ledger.purchases.get(id);
            JSONObject pending = state.outbox.get(id);
            Item bought = pending == null ? null : state.ledger.boughtItem(pending.optString("copy"));
            boolean queued = pending != null && ("request".equals(pending.optString("kind"))
                    || "use".equals(pending.optString("kind")) && bought != null && bought.approvalRequired());
            if (saved == null ? !queued : saved.status() != Status.PENDING)
                throw new IllegalStateException("This request is no longer pending.");
            if (state.outbox.values().stream().anyMatch(row -> isCancel(row) && id.equals(row.optString("request")))) return;
            if (state.outbox.size() >= MAX_OUTBOX) throw new IllegalStateException("Sync Points before cancelling this request.");
            String operation = newId();
            JSONObject row = new JSONObject().put("id", operation).put("kind", "cancel").put("request", id);
            if (saved != null && saved.item().effect() == Effect.TIMED_EFFECT || timedOperation(pending))
                row.put("timedEffect", true);
            state.outbox.put(operation, row);
        });
    }

    private record DemoTarget(InternalSubData data, String generation) {}

    private DemoTarget requireDemo(Role requested) {
        return requireDemo(requested, "");
    }

    private DemoTarget requireDemo(Role requested, String expectedGeneration) {
        requireWorkspace(Role.DOM);
        if (internalSubView != (requested == Role.SUB) || !DummySubPreview.isEnabled(context))
            throw new SecurityException("Demo Points access changed.");
        InternalSubData data = InternalSubData.get(context);
        String generation = internalSubView ? previewGeneration : expectedGeneration;
        if (generation.isEmpty()) generation = data.acknowledged().generation;
        if ((!expectedGeneration.isEmpty() && !expectedGeneration.equals(generation))
                || !DummySubPreview.current(context, generation, controllerRevision))
            throw new SecurityException("Demo Points access changed.");
        return new DemoTarget(data, generation);
    }

    private TaskRepository demoTasks(DemoTarget demo) {
        return new TaskRepository(context, PersonId.INTERNAL, false, demo.generation(), controllerRevision);
    }

    private static void requireDemoEffect(Effect effect) {
        if (effect != Effect.CUSTOM && effect != Effect.TIMED_EFFECT && effect != Effect.TASK_FORGIVENESS)
            throw new IllegalStateException("This reward is unavailable for Demo Sub.");
    }

    private record DemoRead<T>(T projection, List<Purchase> applying) {}

    private <T> T demoState(String generation, DemoWork<T> project) {
        DemoTarget demo = requireDemo(internalSubView ? Role.SUB : Role.DOM, generation);
        try {
            TaskRepository tasks = demoTasks(demo);
            List<TaskRuntime.PointsCredit> credits = tasks.approvedPoints();
            List<TaskRuntime.PointsRefusal> refusals = tasks.refusedPoints();
            DemoRead<T> read = withDemo(demo, (state, access) -> {
                mergeTaskPoints(state.ledger, credits, refusals);
                List<Purchase> pending = new ArrayList<>();
                for (Purchase purchase : state.ledger.purchases.values()) {
                    if (purchase.status() == Status.APPLYING) pending.add(purchase);
                }
                return new DemoRead<>(pending.isEmpty() ? project.apply(state, access) : null, pending);
            });
            if (read.applying().isEmpty()) return read.projection();
            for (Purchase purchase : read.applying()) {
                try { settleDemo(demo, tasks, purchase); }
                catch (Exception uncertain) {
                    android.util.Log.w("Points", "Demo reward completion is pending");
                }
            }
            return withDemo(demo, project);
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

    private void useDemo(String id, String copy, Item item) throws Exception {
        DemoTarget demo = requireDemo(Role.SUB);
        requireDemoEffect(item.effect());
        TaskRepository tasks = demoTasks(demo);
        Quote quote;
        if (item.effect() == Effect.TASK_FORGIVENESS) {
            String occurrence = tasks.latestFailedPointsTask();
            if (occurrence.isEmpty()) throw new IllegalStateException("There is no failed task to forgive.");
            quote = new Quote("", "", occurrence);
        } else {
            quote = Quote.EMPTY;
        }
        Purchase use = withDemo(demo, (state, access) -> {
            requireAvailableCopy(state, copy, item);
            state.ledger.use(id, copy, quote, now());
            return state.ledger.purchases.get(id);
        });
        notifyChanged();
        if (use.status() == Status.APPLYING) settleDemo(demo, tasks, use);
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
                State state = decode(new String(before, StandardCharsets.UTF_8), false, true);
                String original = state.encodeDemo();
                T value = work.apply(state, access);
                String updated = state.encodeDemo();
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
            case CUSTOM, TIMED_EFFECT -> Quote.EMPTY;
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
    private interface CheckedChange { boolean apply(State state) throws JSONException; }

    private void change(PersonId person, Role role, Change change) {
        change(person, role, false, state -> { change.apply(state); return true; });
    }

    private void change(PersonId person, Role role, boolean changeShopIcons, CheckedChange change) {
        if (PersonId.INTERNAL.equals(person)) {
            DemoTarget demo = requireDemo(role);
            if (withDemo(demo, (state, access) -> change.apply(state))) notifyChanged();
            return;
        }
        Peer updated;
        try {
            synchronized (authority) {
                updated = requirePerson(person, role);
                State state = read(updated);
                if (changeShopIcons) state.shopIcons = readPackedIcons(updated);
                if (!change.apply(state)) return;
                write(updated, state);
            }
        } catch (Exception exception) {
            throw failure(exception);
        }
        notifyChanged();
        RemoteFeature.get(context).changed(updated);
    }

    private Peer select(PersonId person) {
        if (internalSubView) throw new SecurityException("Demo preview cannot open other Points accounts.");
        Role role = person.isLocal() ? Role.SUB : Role.DOM;
        requireWorkspace(role);
        for (Peer peer : authority.activePeers(role))
            if (person.isLocal() || person.equals(RemotePersonRepository.id(peer))) return peer;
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

    private boolean cancellationSupported(Peer peer) {
        return "1".equals(authority.metadata(peer.identity, peer.generation, PointsPeer.CANCELLATION, "0"));
    }

    private static boolean isCancel(JSONObject operation) { return "cancel".equals(operation.optString("kind")); }

    private Peer requireActive(Peer peer, Role role) {
        Peer current = authority.peer(peer.identity, peer.generation);
        if (current == null || current.localRole != role || current.state != RemoteStore.State.ACTIVE || !supported(current))
            throw new SecurityException("Points pairing changed.");
        return current;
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
        return outgoingPage(context, authority, peer, false);
    }

    static JSONObject outgoingPage(Context context, RemoteStore authority, Peer peer, boolean projectionDelta) throws Exception {
        return new PointsRepository(context, authority).outgoing(peer, projectionDelta);
    }

    private static boolean timedOperation(JSONObject row) {
        if (row == null) return false;
        JSONObject item = row.optJSONObject("item");
        return row.optBoolean("timedEffect") || item != null && Effect.TIMED_EFFECT.name().equals(item.optString("effect"));
    }

    private static boolean sendable(JSONObject row, boolean canCancel, boolean effects) {
        return (canCancel || !isCancel(row)) && (effects || !timedOperation(row));
    }

    static int historyThroughForMode(int through, boolean retainedEffects, boolean effects) {
        // A legacy cursor may have passed redacted rows whose effect copies must be hydrated.
        return retainedEffects == effects ? through : 0;
    }

    private JSONObject outgoing(Peer peer, boolean projectionDelta) throws Exception {
        Map<String, String> apps = PointsEffects.appOptions(context, peer);
        Map<String, String> features = PointsFeaturePauses.options(context, peer);
        synchronized (authority) {
            requireActive(peer, Role.SUB);
            State state = read(peer);
            boolean cancel = cancellationSupported(peer);
            boolean effects = PointsPeer.timedEffectsSupported(authority, peer);
            int sendable = 0;
            JSONArray ops = new JSONArray();
            for (JSONObject row : state.outbox.values()) {
                if (!sendable(row, cancel, effects)) continue;
                if (++sendable <= PAGE_SIZE) ops.put(row);
            }
            int through = historyThroughForMode(state.historyThrough, state.historyWithEffects, effects);
            JSONObject page = new JSONObject().put("operations", ops).put("more", sendable > PAGE_SIZE).put("historyThrough", through)
                    .put("apps", new JSONObject(apps)).put("features", new JSONObject(features))
                    .put("sessionPauses", true).put(PointsCatalogBlock.HEAD, PointsCatalogBlock.head(state.ledger.catalog(effects),
                            new JSONObject(state.taskRewards)));
            if (projectionDelta && state.historyWithEffects == effects && !state.projectionHead.isEmpty() && quiescentProjection(state)
                    && state.ledger.apps.equals(apps) && state.ledger.features.equals(features))
                page.put(PointsPeer.PROJECTION_HEAD, state.projectionHead);
            return page;
        }
    }

    public static JSONObject acceptPage(Context context, RemoteStore authority, Peer peer, JSONObject page) throws Exception {
        return new PointsRepository(context, authority).accept(peer, page);
    }

    private JSONObject accept(Peer peer, JSONObject page) throws Exception {
        TaskRuntime tasks = TaskRuntime.get(context);
        TaskRuntime.PointsProjection projection = tasks.pointsProjection(peer);
        Map<String, String> apps = new LinkedHashMap<>();
        Map<String, String> features = new LinkedHashMap<>();
        PointsLedger.readOptions(page.getJSONObject("apps"), apps);
        PointsLedger.readOptions(page.getJSONObject("features"), features);
        boolean sessionPauses = page.getBoolean("sessionPauses");
        JSONObject result;
        boolean changed;
        List<String> newRequests = new ArrayList<>();
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authority) {
                requireActive(peer, Role.DOM);
                State state = read(peer);
                boolean effects = PointsPeer.timedEffectsSupported(authority, peer);
                changed = mergeTaskPoints(state.ledger, projection.credits(), projection.refusals());
                changed |= replaceIfChanged(state.ledger.apps, apps);
                changed |= replaceIfChanged(state.ledger.features, features);
                changed |= replaceIfChanged(state.taskRewards, projection.rewards());
                changed |= state.sessionPauses != sessionPauses;
                state.sessionPauses = sessionPauses;
                JSONArray operations = PointsLedger.array(page, "operations", PAGE_SIZE);
                JSONArray acknowledged = new JSONArray();
                for (int i = 0; i < operations.length(); i++) {
                    JSONObject op = operations.getJSONObject(i);
                    if (!effects && timedOperation(op)) throw new JSONException("Points effects were not negotiated");
                    String id = PointsLedger.id(op.getString("id"));
                    String kind = op.getString("kind");
                    if ("buy".equals(kind)) {
                        changed |= state.ledger.buy(id, PointsLedger.item(op.getJSONObject("item"), effects), now());
                    } else if ("use".equals(kind)) {
                        String copy = PointsLedger.id(op.getString("copy"));
                        Item item = state.ledger.boughtItem(copy);
                        if (item != null && !state.ledger.purchases.containsKey(id)) {
                            Quote quote = Quote.from(op.getJSONObject("quote"));
                            validateQuote(item, quote);
                            boolean used = state.ledger.use(id, copy, quote, now());
                            changed |= used;
                            if (used && state.ledger.purchases.get(id).status() == Status.PENDING) newRequests.add(id);
                        }
                    } else if ("request".equals(kind)) {
                        Item item = PointsLedger.item(op.getJSONObject("item"), effects);
                        Quote quote = Quote.from(op.getJSONObject("quote"));
                        validateQuote(item, quote);
                        boolean fresh = state.ledger.request(id, item, quote, now());
                        changed |= fresh;
                        if (fresh && state.ledger.purchases.get(id).status() == Status.PENDING) newRequests.add(id);
                    } else if (isCancel(op) && cancellationSupported(peer)) {
                        String requestId = PointsLedger.id(op.getString("request"));
                        Purchase target = state.ledger.purchases.get(requestId);
                        if (!effects && target != null && target.item().effect() == Effect.TIMED_EFFECT)
                            throw new JSONException("Points effects were not negotiated");
                        changed |= state.ledger.cancel(requestId, now());
                        newRequests.remove(requestId);
                    } else if ("effect".equals(kind)) {
                        String requestId = PointsLedger.id(op.getString("request"));
                        boolean applied = op.getBoolean("applied");
                        Purchase purchase = state.ledger.purchases.get(requestId);
                        if (purchase != null && purchase.status() == Status.APPLYING && applied
                                && purchase.item().effect() == Effect.TASK_FORGIVENESS
                                && !tasks.forgivePointsTask(peer, purchase.quote().target(), requestId))
                            throw new IllegalStateException("Waiting for the task forgiveness to sync.");
                        state.ledger.receipt(requestId, applied, PointsLedger.string(op, "detail", 240), now());
                        changed |= purchase != state.ledger.purchases.get(requestId);
                    } else {
                        throw new JSONException("Unknown Points operation");
                    }
                    acknowledged.put(id);
                }
                int through = Math.toIntExact(PointsLedger.integer(page, "historyThrough"));
                JSONArray history = state.ledger.history(through, PointsLedger.MAX_HISTORY, effects);
                int next = through + history.length();
                boolean historyMore = next < state.ledger.entries.size();
                // Only a backlog needs a separate preview of entries later than this page.
                result = state.encode(true, cancellationSupported(peer), historyMore,
                        TaskPeer.refusalCostsSupported(authority, peer), effects).put("acknowledged", acknowledged)
                        .put("historyFrom", through).put("historyPage", history).put("historyMore", historyMore);
                JSONObject ledger = result.getJSONObject("ledger");
                String catalog = PointsCatalogBlock.head(ledger.getJSONArray("items"), result.getJSONObject("taskRewards"));
                if (catalog.equals(page.opt(PointsCatalogBlock.HEAD))) {
                    ledger.remove("items");
                    result.remove("taskRewards");
                    result.put(PointsCatalogBlock.HEAD, catalog);
                }
                fitHistoryToFrame(result, state.ledger, through, history, historyMore, effects);
                if (changed) write(peer, state);
            }
        }
        for (String id : newRequests)
            if (activeForNotice(peer)) PointsNotifications.request(context, peer, id);
        if (changed) notifyChanged();
        return result;
    }

    static void fitHistoryToFrame(JSONObject result, PointsLedger ledger, int through, JSONArray page,
            boolean historyMore) throws JSONException {
        fitHistoryToFrame(result, ledger, through, page, historyMore, true);
    }

    private static void fitHistoryToFrame(JSONObject result, PointsLedger ledger, int through, JSONArray page,
            boolean historyMore, boolean effects) throws JSONException {
        if (page.length() == 0) return;
        int limit = PointsPeer.MAX_FRAME_BYTES - 1024;
        if (RemoteProtocol.canonical(result).getBytes(StandardCharsets.UTF_8).length <= limit) return;
        if (historyMore) result.getJSONObject("ledger").put("history", new JSONArray());
        int count = page.length();
        while (count > 1 && RemoteProtocol.canonical(result).getBytes(StandardCharsets.UTF_8).length > limit) {
            count /= 2;
            result.put("historyPage", ledger.history(through, count, effects)).put("historyMore", true);
        }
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
        return acceptProjection(context, authority, peer, projection, false);
    }

    static boolean acceptProjection(Context context, RemoteStore authority, Peer peer, JSONObject projection,
            boolean projectionDelta) throws Exception {
        return acceptProjection(context, authority, peer, projection, projectionDelta, false);
    }

    static boolean acceptProjection(Context context, RemoteStore authority, Peer peer, JSONObject projection,
            boolean projectionDelta, boolean syncBlocks) throws Exception {
        return new PointsRepository(context, authority).receive(peer, projection, projectionDelta, syncBlocks);
    }

    static void confirmProjectionHead(Context context, RemoteStore authority, Peer peer, String head) throws JSONException {
        PointsRepository repository = new PointsRepository(context, authority);
        Map<String, String> appOptions = PointsEffects.appOptions(context, peer);
        Map<String, String> featureOptions = PointsFeaturePauses.options(context, peer);
        synchronized (authority) {
            repository.requireActive(peer, Role.SUB);
            State state = repository.read(peer);
            if (state.historyWithEffects != PointsPeer.timedEffectsSupported(authority, peer)
                    || !head.equals(state.projectionHead) || !quiescentProjection(state)
                    || !state.ledger.apps.equals(appOptions) || !state.ledger.features.equals(featureOptions))
                throw new SecurityException("Points projection changed during sync");
        }
    }

    private static boolean quiescentProjection(State state) {
        return state.outbox.isEmpty() && state.ledger.purchases.values().stream()
                .noneMatch(purchase -> purchase.status() == Status.APPLYING);
    }

    private boolean receive(Peer peer, JSONObject projection, boolean projectionDelta, boolean syncBlocks) throws Exception {
        Map<String, String> appOptions = PointsEffects.appOptions(context, peer);
        Map<String, String> featureOptions = PointsFeaturePauses.options(context, peer);
        PointsLedger ledger;
        boolean taskRewardsChanged;
        boolean changed;
        boolean pending;
        Map<String, Entry> newEntries = new LinkedHashMap<>();
        synchronized (authority) {
            requireActive(peer, Role.SUB);
            State state = read(peer);
            boolean effects = PointsPeer.timedEffectsSupported(authority, peer);
            PointsLedger previous = state.ledger;
            if (projection.has(PointsCatalogBlock.BLOCK)) {
                if (!syncBlocks) throw new SecurityException("Points catalog block was not negotiated");
                PointsCatalogBlock.restore(projection, previous.catalog(effects), new JSONObject(state.taskRewards));
                PointsPeer.requireProjectionBounded(peer.generation, projection);
            }
            // Catalog deltas restore the full projection. The older catalog reference keeps its wire digest.
            String offeredHead = projectionDelta ? PointsPeer.settledProjectionHead(projection) : "";
            JSONObject wireLedger = projection.getJSONObject("ledger");
            JSONObject wireRewards = projection.optJSONObject("taskRewards");
            if (projection.has(PointsCatalogBlock.HEAD)) {
                JSONArray items = previous.catalog(effects);
                JSONObject cachedRewards = new JSONObject(state.taskRewards);
                if (wireLedger.has("items") || wireRewards != null
                        || !PointsCatalogBlock.head(items, cachedRewards).equals(projection.get(PointsCatalogBlock.HEAD)))
                    throw new JSONException("Unexpected Points catalog reference");
                wireLedger.put("items", items);
                wireRewards = cachedRewards;
            }
            ledger = PointsLedger.decode(wireLedger, true, true, TaskPeer.refusalCostsSupported(authority, peer), effects);
            Map<String, Integer> rewards = decodeTaskRewards(wireRewards);
            int through = historyThroughForMode(state.historyThrough, state.historyWithEffects, effects);
            if (through != PointsLedger.integer(projection, "historyFrom"))
                throw new JSONException("Unexpected Points history position");
            JSONArray historyPage = PointsLedger.array(projection, "historyPage", PointsLedger.MAX_HISTORY);
            var newest = new LinkedHashMap<>(ledger.entries);
            ledger.entries.clear();
            ledger.entries.putAll(state.ledger.entries);
            ledger.readHistory(historyPage, PointsLedger.MAX_HISTORY, effects);
            ledger.entries.putAll(newest);
            if (!effects) retainAcquiredEffects(previous, ledger);
            if (state.ledger.entries.size() != ledger.entries.size()) {
                ledger.entries.forEach((id, entry) -> {
                    if (!state.ledger.entries.containsKey(id)) newEntries.put(id, entry);
                });
            }
            boolean historyModeChanged = state.historyWithEffects != effects;
            state.historyWithEffects = effects;
            state.historyThrough = through + historyPage.length();
            ledger.apps.putAll(appOptions);
            ledger.features.putAll(featureOptions);
            boolean sessionPauses = projection.getBoolean("sessionPauses");
            taskRewardsChanged = replaceIfChanged(state.taskRewards, rewards);
            changed = historyModeChanged || taskRewardsChanged || state.sessionPauses != sessionPauses || historyPage.length() > 0
                    || !previous.sameBalanceAndContent(ledger);
            state.ledger = ledger;
            state.sessionPauses = sessionPauses;
            JSONArray acknowledgements = PointsLedger.array(projection, "acknowledged", PAGE_SIZE);
            for (int i = 0; i < acknowledgements.length(); i++)
                changed |= state.outbox.remove(acknowledgements.getString(i)) != null;
            String acceptedHead = quiescentProjection(state) ? offeredHead : "";
            if (changed || !acceptedHead.equals(state.projectionHead)) write(peer, state, acceptedHead);
            boolean cancel = cancellationSupported(peer);
            pending = state.outbox.values().stream().anyMatch(op -> sendable(op, cancel, effects));
        }
        for (var entry : newEntries.entrySet())
            if (entry.getValue().inventory() == null && activeForNotice(peer))
                PointsNotifications.balance(context, peer, entry.getKey(), entry.getValue().points());
        if (changed) notifyChanged();
        if (taskRewardsChanged) TaskRuntime.get(context).pointsRewardsChanged();
        for (Purchase purchase : ledger.purchases.values()) {
            if (purchase.status() == Status.APPLYING) pending |= applyAndAcknowledge(peer, purchase);
        }
        return projection.getBoolean("historyMore") || pending;
    }

    private static void retainAcquiredEffects(PointsLedger previous, PointsLedger incoming) {
        // A mixed-version projection cannot revoke an already received exact acquisition.
        previous.entries.forEach((id, entry) -> {
            Entry redacted = incoming.entries.get(id);
            if (entry.inventory() != null && entry.inventory().expiresAt() != 0 && redacted != null
                    && redacted.inventory() == null && redacted.at() == entry.at() && redacted.points() == entry.points())
                incoming.entries.put(id, entry);
        });
    }

    private boolean activeForNotice(Peer peer) {
        Peer current = authority.peer(peer.identity, peer.generation);
        return current != null && current.state == RemoteStore.State.ACTIVE && current.localRole == peer.localRole;
    }

    private boolean applyAndAcknowledge(Peer peer, Purchase purchase) throws Exception {
        synchronized (EFFECT_LOCK) {
            synchronized (authority) {
                requireActive(peer, Role.SUB);
                State state = read(peer);
                Purchase current = state.ledger.purchases.get(purchase.id());
                if (current == null || current.status() != Status.APPLYING
                        || state.outbox.values().stream().anyMatch(row -> purchase.id().equals(row.optString("request")))
                        || state.outbox.size() >= MAX_OUTBOX) return false;
            }
            PointsEffects.Result result = apply(peer, purchase);
            if (result == PointsEffects.Result.WAITING) return false;
            boolean applied = result == PointsEffects.Result.APPLIED;
            synchronized (authority) {
                requireActive(peer, Role.SUB);
                State state = read(peer);
                String id = newId();
                state.outbox.put(id, new JSONObject().put("id", id).put("kind", "effect")
                        .put("request", purchase.id()).put("applied", applied)
                        .put("detail", applied ? "" : "The original reward target is no longer available."));
                write(peer, state);
                return true;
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
            case CUSTOM, TIMED_EFFECT -> throw new JSONException("Inventory items cannot apply a remote effect");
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

    private static boolean mergeTaskPoints(PointsLedger ledger, List<TaskRuntime.PointsCredit> credits,
                                           List<TaskRuntime.PointsRefusal> refusals) {
        int before = ledger.entries.size();
        for (var credit : credits) {
            ledger.credit("task:" + credit.occurrenceId(), credit.amount(), credit.at(), credit.title(), "");
        }
        for (var refusal : refusals) {
            ledger.chargeTaskRefusal(refusal.occurrenceId(), refusal.amount(), refusal.at(), refusal.title());
        }
        return before != ledger.entries.size();
    }

    private static <T> boolean replaceIfChanged(Map<String, T> current, Map<String, T> incoming) {
        if (current.equals(incoming)) return false;
        current.clear();
        current.putAll(incoming);
        return true;
    }

    private static long provisionalHold(State state) throws JSONException {
        long amount = 0;
        for (JSONObject operation : state.outbox.values()) {
            String kind = operation.optString("kind");
            String id = operation.getString("id");
            if ("request".equals(kind) && !state.ledger.purchases.containsKey(id)
                    || "buy".equals(kind) && !state.ledger.entries.containsKey("buy:" + id))
                amount += PointsLedger.integer(operation.getJSONObject("item"), "price");
        }
        return amount;
    }

    private static final Comparator<Entry> NEWEST_ENTRY = Comparator.comparingLong(Entry::at).reversed();

    private ViewState view(String name, State state, boolean internal, boolean canCancel,
                           boolean home, boolean dom) throws JSONException {
        List<Request> requests = new ArrayList<>();
        long provisional = provisionalHold(state);
        Set<String> authoritative = new HashSet<>(state.ledger.purchases.keySet());
        boolean domHome = home && dom;
        Set<String> returned = domHome ? new HashSet<>() : state.ledger.returnedUses();
        Set<String> reserved = domHome ? new HashSet<>() : state.ledger.unavailableCopies(returned);
        Set<String> cancelling = new HashSet<>();
        if (canCancel) for (JSONObject row : state.outbox.values())
            if (isCancel(row)) cancelling.add(row.optString("request"));
        for (Purchase row : state.ledger.purchases.values()) requests.add(viewRequest(row, canCancel, cancelling));
        for (JSONObject operation : state.outbox.values()) {
            String id = operation.getString("id");
            String kind = operation.getString("kind");
            if (authoritative.contains(id)) continue;
            if ("buy".equals(kind)) {
                if (!state.ledger.entries.containsKey("buy:" + id))
                    requests.add(new Request(id, PointsLedger.item(operation.getJSONObject("item")),
                            Status.QUEUED, operation.getLong("at"), "", false, false, true));
            } else if ("request".equals(kind) || "use".equals(kind)) {
                String copy = operation.optString("copy");
                Item item = copy.isEmpty() ? PointsLedger.item(operation.getJSONObject("item"))
                        : state.ledger.boughtItem(copy);
                if (item == null) continue;
                if (!copy.isEmpty()) reserved.add(copy);
                Quote quote = Quote.from(operation.getJSONObject("quote"));
                requests.add(viewRequest(new Purchase(id, item, quote, Status.QUEUED, operation.getLong("at"), "", copy),
                        canCancel && (copy.isEmpty() || item.approvalRequired()), cancelling));
            }
        }
        requests.sort(Comparator.comparingLong(Request::at).reversed());
        List<Entry> entries;
        List<InventoryRow> inventory;
        long observedAt = now();
        if (home) {
            entries = recentHistory(state.ledger);
            if (domHome) {
                inventory = List.of();
                for (Entry entry : entries) {
                    InventoryEvent event = entry.inventory();
                    if (event != null && event.kind() == ActivityKind.USED && state.ledger.isUseReturned(event.useId())) {
                        returned.add(event.useId());
                    }
                }
            } else {
                List<Entry> purchases = new ArrayList<>();
                for (Entry entry : state.ledger.entries.values())
                    if (entry.inventory() != null && entry.inventory().kind() == ActivityKind.PURCHASED)
                        purchases.add(entry);
                purchases.sort(NEWEST_ENTRY);
                inventory = inventory(purchases, reserved, observedAt);
            }
        } else {
            entries = new ArrayList<>(state.ledger.entries.values());
            entries.sort(NEWEST_ENTRY);
            inventory = inventory(entries, reserved, observedAt);
        }
        entries.replaceAll(entry -> decorateHistory(state.ledger, entry));
        Set<String> iconItems = state.ledger.items.keySet();
        if (domHome) {
            Set<String> shown = new HashSet<>();
            for (Entry entry : entries) {
                InventoryEvent event = entry.inventory();
                if (event != null && event.item() != null) shown.add(event.item().id());
            }
            for (Request request : requests) {
                if (request.isOpen() || request.waitingPurchase()) shown.add(request.item().id());
            }
            shown.retainAll(iconItems);
            iconItems = shown;
        }
        return new ViewState(name, true, availableAfterProvisional(state.ledger, provisional),
                state.ledger.held + provisional, state.ledger.spent, List.copyOf(state.ledger.items.values()),
                List.copyOf(requests), List.copyOf(entries), Map.copyOf(state.ledger.apps),
                Map.copyOf(state.ledger.features), state.sessionPauses, internal, inventory, Set.copyOf(returned),
                state.visibleShopIcons(iconItems));
    }

    private static long availableAfterProvisional(PointsLedger ledger, long provisional) {
        long balance = ledger.available();
        return balance < 0 ? balance : Math.max(0, balance - provisional);
    }

    static boolean visibleHistoryEntry(Entry entry) {
        return entry.inventory() == null || entry.inventory().kind() != ActivityKind.RETURNED;
    }

    private static List<Entry> recentHistory(PointsLedger ledger) {
        List<Entry> recent = new ArrayList<>(4);
        for (Entry entry : ledger.entries.values()) {
            if (!visibleHistoryEntry(entry)) continue;
            int position = 0;
            while (position < recent.size() && NEWEST_ENTRY.compare(recent.get(position), entry) <= 0) position++;
            if (position == 3) continue;
            recent.add(position, entry);
            if (recent.size() > 3) recent.remove(3);
        }
        return recent;
    }

    private static Entry decorateHistory(PointsLedger ledger, Entry entry) {
        InventoryEvent event = entry.inventory();
        if (event == null || event.item() != null || event.useId().isEmpty()) return entry;
        Item item = ledger.boughtItem(event.copyId());
        return new Entry(entry.at(), entry.label(), entry.points(), entry.detail(),
                new InventoryEvent(event.kind(), event.copyId(), event.useId(), item));
    }

    private static final class InventoryGroup {
        final InventoryEvent representative;
        final List<Long> expiries = new ArrayList<>();
        int count;

        InventoryGroup(InventoryEvent representative) { this.representative = representative; }
    }

    static List<InventoryRow> inventory(List<Entry> history, Set<String> reserved, long at) {
        Map<Object, InventoryGroup> available = new LinkedHashMap<>();
        for (Entry entry : history) {
            InventoryEvent event = entry.inventory();
            if (event == null || event.kind() != ActivityKind.PURCHASED || reserved.contains(event.copyId())) continue;
            long expires = event.expiresAt();
            if (expires != 0 && expires <= at) continue;
            // Copies of an edited effect still belong to its original listing, with independent expiries.
            Object key = expires == 0 ? event.item() : event.item().id();
            InventoryGroup group = available.computeIfAbsent(key, missing -> new InventoryGroup(event));
            group.count++;
            if (expires != 0) group.expiries.add(expires);
        }
        List<InventoryRow> rows = new ArrayList<>(available.size());
        for (InventoryGroup group : available.values()) {
            group.expiries.sort(Long::compare);
            rows.add(new InventoryRow(group.representative.copyId(), group.representative.item(), group.count, group.expiries));
        }
        return List.copyOf(rows);
    }

    private static Request viewRequest(Purchase row, boolean canCancel, Set<String> cancelling) {
        String detail = row.detail();
        if (detail.isEmpty() && row.item().effect() == Effect.APP_TIME) detail = row.quote().day();
        boolean pending = row.status() == Status.PENDING || row.status() == Status.QUEUED;
        Status status = pending && cancelling.contains(row.id()) ? Status.CANCELLING : row.status();
        return new Request(row.id(), row.item(), status, row.at(), detail, pending && canCancel
                && status != Status.CANCELLING, row.itemUse(), false);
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
        boolean historyWithEffects;
        String projectionHead = "";
        String shopIcons;

        void setShopIcon(String id, String icon) throws JSONException {
            shopIcons = PointsShopIcons.unpack(shopIcons == null ? "" : shopIcons).set(id, icon).pack();
        }

        Map<String, String> visibleShopIcons(Set<String> itemIds) {
            if (itemIds.isEmpty() || shopIcons == null || shopIcons.isEmpty()) return Map.of();
            try { return PointsShopIcons.unpack(shopIcons).previews(itemIds); }
            catch (JSONException | IllegalArgumentException invalid) { return Map.of(); }
        }

        String encodeDemo() throws JSONException {
            JSONObject data = encode(false);
            if (shopIcons != null && !shopIcons.isEmpty()) data.put("shopIcons", shopIcons);
            return data.toString();
        }

        JSONObject encode(boolean projection) throws JSONException {
            return encode(projection, true, true, false);
        }

        JSONObject encode(boolean projection, boolean canCancel, boolean previewHistory, boolean debtSupported) throws JSONException {
            return encode(projection, canCancel, previewHistory, debtSupported, true);
        }

        JSONObject encode(boolean projection, boolean canCancel, boolean previewHistory, boolean debtSupported,
                boolean effects) throws JSONException {
            JSONObject data = new JSONObject().put("ledger", ledger.encode(projection, canCancel, previewHistory, debtSupported, effects))
                    .put("sessionPauses", sessionPauses)
                    .put("taskRewards", new JSONObject(taskRewards));
            if (!projection) data.put("outbox", new JSONArray(outbox.values())).put("historyThrough", historyThrough);
            if (!projection && historyWithEffects) data.put("historyWithEffects", true);
            return data;
        }
    }

    private State read(Peer peer) throws JSONException {
        SharedPreferences store = preferences();
        String stored;
        synchronized (UNCERTAIN_STORES) {
            requireDurable(store);
            stored = store.getString(key(peer), "");
        }
        return decode(stored, peer.localRole == Role.SUB, false);
    }

    private SharedPreferences preferences() {
        return context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
    }

    public static boolean removeLocalDomScopes(Context context, List<Peer> retired) {
        if (!DeviceRolePreferences.isLocalDomCleanupAuthorized(context)) return false;
        SharedPreferences store = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        synchronized (UNCERTAIN_STORES) {
            SharedPreferences.Editor change = store.edit();
            for (Peer peer : retired) {
                if (peer.localRole != Role.DOM) throw new SecurityException("Dom Points scope required");
                change.remove(key(peer)).remove(shopIconsKey(peer));
            }
            // A retry forces persistence even when a failed commit already removed the cached keys.
            UNCERTAIN_STORES.add(store);
            if (!change.putString(PERSISTENCE_CONFIRMATION, newId()).commit()) return false;
            UNCERTAIN_STORES.remove(store);
            return true;
        }
    }

    private static State decode(String stored, boolean projection, boolean demo) throws JSONException {
        State state = new State();
        if (stored.isEmpty()) return state;
        JSONObject data = new JSONObject(stored);
        if (demo) state.shopIcons = data.optString("shopIcons", "");
        state.sessionPauses = data.getBoolean("sessionPauses");
        state.ledger = PointsLedger.decode(data.getJSONObject("ledger"), projection, false);
        state.historyThrough = data.optInt("historyThrough");
        state.historyWithEffects = data.optBoolean("historyWithEffects");
        if (data.opt(PointsPeer.PROJECTION_HEAD) instanceof String head && head.matches("[0-9a-f]{64}"))
            state.projectionHead = head;
        state.taskRewards.putAll(decodeTaskRewards(data.optJSONObject("taskRewards")));
        JSONArray ops = PointsLedger.array(data, "outbox", MAX_OUTBOX);
        for (int i = 0; i < ops.length(); i++) {
            JSONObject op = ops.getJSONObject(i);
            state.outbox.put(op.getString("id"), op);
        }
        return state;
    }

    private void write(Peer peer, State state) throws JSONException {
        write(peer, state, "");
    }

    private void write(Peer peer, State state, String projectionHead) throws JSONException {
        JSONObject data = state.encode(false);
        // Publish the head in the same commit as the exact accepted ledger. Other mutations omit it.
        if (!projectionHead.isEmpty()) data.put(PointsPeer.PROJECTION_HEAD, projectionHead);
        String encoded = data.toString();
        SharedPreferences store = preferences();
        synchronized (UNCERTAIN_STORES) {
            requireDurable(store);
            SharedPreferences.Editor editor = store.edit().putString(key(peer), encoded);
            if (state.shopIcons != null) putPackedIcons(store, editor, shopIconsKey(peer), state.shopIcons);
            commit(store, editor);
        }
    }

    private String readPackedIcons(Peer peer) {
        SharedPreferences store = preferences();
        synchronized (UNCERTAIN_STORES) {
            requireDurable(store);
            return store.getString(shopIconsKey(peer), "");
        }
    }

    static String shopIconsHead(Context context, RemoteStore authority, Peer peer) {
        return PointsShopIcons.packedHead(shopIconsSnapshot(context, authority, peer));
    }

    static String shopIconsSnapshot(Context context, RemoteStore authority, Peer peer) {
        var repository = new PointsRepository(context, authority);
        synchronized (authority) {
            Peer current = repository.requireActive(peer, peer.localRole);
            String packed = repository.readPackedIcons(current);
            if (packed.isEmpty() || current.localRole != Role.DOM || PointsPeer.timedEffectsSupported(authority, current))
                return packed;
            try {
                Set<String> hidden = new HashSet<>();
                for (Item item : repository.read(current).ledger.items.values())
                    if (item.effect() == Effect.TIMED_EFFECT) hidden.add(item.id());
                return hidden.isEmpty() ? packed : PointsShopIcons.unpack(packed).omit(hidden).pack();
            } catch (JSONException invalid) {
                throw failure(invalid);
            }
        }
    }

    static void acceptShopIcons(Context context, RemoteStore authority, Peer peer, String expected, String packed) {
        var repository = new PointsRepository(context, authority);
        boolean changed;
        synchronized (authority) {
            Peer current = repository.requireActive(peer, Role.SUB);
            changed = repository.replaceShopIcons(current, expected, packed);
        }
        if (changed) notifyChanged();
    }

    private boolean replaceShopIcons(Peer peer, String expected, String packed) {
        SharedPreferences store = preferences();
        String key = shopIconsKey(peer);
        synchronized (UNCERTAIN_STORES) {
            requireDurable(store);
            String previous = store.getString(key, "");
            if (!expected.equals(previous)) throw new IllegalStateException("Points shop icons changed during sync.");
            if (previous.equals(packed)) return false;
            SharedPreferences.Editor editor = store.edit();
            putPackedIcons(store, editor, key, packed);
            commit(store, editor);
            return true;
        }
    }

    public static void retireShopIcons(Context context, String identity, String generation) {
        SharedPreferences store = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
        String prefix = identity + ":" + generation + ":";
        String dom = prefix + Role.DOM + SHOP_ICONS_SUFFIX;
        String sub = prefix + Role.SUB + SHOP_ICONS_SUFFIX;
        synchronized (UNCERTAIN_STORES) {
            if (!store.contains(dom) && !store.contains(sub)) return;
            requireDurable(store);
            commit(store, store.edit().remove(dom).remove(sub));
        }
    }

    private static void putPackedIcons(SharedPreferences store, SharedPreferences.Editor editor,
            String key, String packed) {
        if (packed.isEmpty()) {
            editor.remove(key);
            return;
        }
        if (packed.length() > store.getString(key, "").length()) {
            long total = packed.length();
            for (var entry : store.getAll().entrySet()) {
                if (entry.getKey().endsWith(SHOP_ICONS_SUFFIX) && !entry.getKey().equals(key)
                        && entry.getValue() instanceof String other) total += other.length();
            }
            if (total > MAX_STORED_SHOP_ICONS) throw new IllegalStateException("Points shop icon storage is full.");
        }
        editor.putString(key, packed);
    }

    private static void commit(SharedPreferences store, SharedPreferences.Editor editor) {
        UNCERTAIN_STORES.add(store);
        if (!editor.commit()) throw new IllegalStateException("Could not save Points.");
        UNCERTAIN_STORES.remove(store);
    }

    private static void requireDurable(SharedPreferences store) {
        if (!UNCERTAIN_STORES.contains(store)) return;
        // A failed commit can update the cached map. Force a new disk write of the whole file
        // before any repository can use those rows or acknowledge their operation IDs.
        if (!store.edit().putString(PERSISTENCE_CONFIRMATION, newId()).commit())
            throw new IllegalStateException("Could not save Points.");
        UNCERTAIN_STORES.remove(store);
    }

    private static String key(Peer peer) { return peer.identity + ":" + peer.generation + ":" + peer.localRole; }
    private static String shopIconsKey(Peer peer) { return key(peer) + SHOP_ICONS_SUFFIX; }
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
