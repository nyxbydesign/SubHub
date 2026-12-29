package com.subhub.app.tasks;

import android.content.Context;
import android.net.Uri;
import com.subhub.app.people.*;
import com.subhub.app.points.PointsPeer;
import com.subhub.app.remote.*;
import com.subhub.app.security.*;
import java.io.*;
import java.time.*;
import java.util.*;

/** Every operation resolves the selected person and live pairing again, including after a picker. */
public final class TaskRepository {
    private final Context context;
    public final PersonId person;
    private final RemoteFeature remote;
    private final RemoteStore authority;
    private final TaskRuntime scopedRuntime;
    private final InternalTaskBackend internal;
    private final String internalGeneration;
    private final long internalController;
    private final boolean internalSubView;
    public TaskRepository(Context context, PersonId person) { this(context, person, false); }
    public TaskRepository(Context context, PersonId person, boolean internalSubView) {
        this(context, person, internalSubView, null, -1);
    }

    /** Keep a Demo Points operation bound to the displayed profile and controller. */
    public TaskRepository(Context context, PersonId person, boolean internalSubView, String expectedGeneration,
            long expectedController) {
        if ((internalSubView || expectedGeneration != null) && !DummySubPreview.ID.equals(person))
            throw new IllegalArgumentException("Internal Tasks target required");
        this.internalSubView = internalSubView;
        this.context = context.getApplicationContext(); this.person = person;
        if (DummySubPreview.ID.equals(person)) {
            if (!DummySubPreview.isEnabled(this.context)) throw new SecurityException("Internal Tasks unavailable");
            internal = InternalTaskBackend.get(this.context);
            internalGeneration = expectedGeneration == null ? InternalSubData.get(this.context).acknowledged().generation
                    : expectedGeneration;
            internalController = expectedGeneration == null ? ControllerPinManager.domWorkspaceRevision() : expectedController;
            internal.current(internalGeneration, internalController);
            remote = null; authority = null; scopedRuntime = null;
        } else {
            internal = null; internalGeneration = null; internalController = -1;
            remote = RemoteFeature.get(context); authority = remote.store; scopedRuntime = null;
        }
    }
    private TaskRepository(Context context, PersonId person, RemoteStore authority, TaskRuntime runtime) {
        this.context = context.getApplicationContext(); this.person = person; remote = null;
        if (DummySubPreview.ID.equals(person)) throw new IllegalArgumentException("Internal Tasks require their explicit backend");
        internal = null; internalGeneration = null; internalController = -1; internalSubView = false;
        this.authority = Objects.requireNonNull(authority); scopedRuntime = Objects.requireNonNull(runtime);
        if (runtime.authorityLock() != authority) throw new IllegalArgumentException("Tasks authority mismatch");
    }
    public boolean internal() { return internal != null; }
    public String name() { return internal != null ? internal.current(internalGeneration, internalController).profile.name
            : target().peer == null ? ProfileNames.get(context, false) : target().peer.name; }
    TaskStore.Observation observe(Runnable changed) { return internal != null ? internal.observe(changed) : runtime().store.observe(changed); }
    private TaskRuntime runtime() { if (internal != null) throw new SecurityException("No physical runtime for internal Tasks"); return scopedRuntime == null ? TaskRuntime.get(context) : scopedRuntime; }
    private RemoteStore.Peer selectedPeer() {
        if (remote != null) return new RemotePersonRepository(context, remote).peer(person);
        for (RemoteStore.Peer peer : authority.peers(true))
            if (RemotePersonRepository.id(peer).equals(person)) return peer;
        throw new IllegalArgumentException("Peer unavailable");
    }
    public static final class Target {
        public final String scope;
        public final RemoteStore.Peer peer;
        Target(String scope, RemoteStore.Peer peer) { this.scope = scope; this.peer = peer; }
    }
    public Target target() {
        if (internal != null) {
            internal.current(internalGeneration, internalController);
            return new Target("internal:" + internalGeneration, null);
        }
        if (person.isLocal()) {
            if (!DeviceRolePreferences.supportsSub(context)) throw new SecurityException("Sub profile unavailable");
            for (RemoteStore.Peer peer : authority.peers(false))
                if (peer.localRole == RemoteProtocol.Role.SUB && peer.state == RemoteStore.State.ACTIVE)
                    return new Target(peer.identity + "_" + peer.generation, peer);
            return new Target("local", null);
        }
        if (!ControllerPinManager.isDomWorkspaceUnlocked() || !DeviceRolePreferences.supportsDom(context))
            throw new SecurityException("Dom access required");
        RemoteStore.Peer peer = selectedPeer();
        if (peer.localRole != RemoteProtocol.Role.DOM || peer.state != RemoteStore.State.ACTIVE)
            throw new SecurityException("Pairing is no longer active");
        return new Target(peer.identity + "_" + peer.generation, peer);
    }
    /** Task presentation follows the selected workspace. */
    static boolean domSession(PersonId person) {
        return person != null && ControllerPinManager.isDomWorkspaceUnlocked();
    }
    public boolean domView() { return internal != null ? !internalSubView : domSession(person); }
    public boolean isDom() { target(); return domView(); }
    public boolean supported() {
        Target target = target();
        return target.peer == null || "1".equals(authority.metadata(target.peer.identity, target.peer.generation, "tasks_version", "0"))
                && runtime().journalSupported(target.scope, cancellationSupported(), editsSupported(target),
                        refusalCostsSupported(target), revisionsSupported(target), pointsSupported(target),
                        noDeadlineSupported(target), lateSubmissionsSupported(target));
    }
    public boolean allowed() {
        if (internal != null) { target(); return true; }
        if (person.isLocal()) return SubFeaturePolicy.allowed(context, "tasks");
        Target target = target();
        return "true".equals(authority.metadata(target.peer.identity, target.peer.generation, "tasks_allowed", "false"));
    }
    public void setAllowed(boolean value) {
        if (!person.isLocal() || DeviceRolePreferences.isDomWorkspace(context)) throw new SecurityException("Local Sub choice required");
        if (!SubFeaturePolicy.setAllowed(context, "tasks", value)) throw new IllegalStateException("Could not save Tasks preference");
        runtime().changed();
    }
    public TaskEngine engine() throws Exception { return internal != null ? internal.engine(internalGeneration, internalController) : runtime().store.load(target().scope); }
    public List<TaskEngine.Occurrence> list(long now) throws Exception {
        return occurrences(sweptEngine(now), now, false);
    }

    TaskEngine sweptEngine(long now) throws Exception {
        Target target = target();
        if (internal != null) internal.sweep(internalGeneration, internalController, now);
        else if (allowed()) runtime().sweep(target);
        return engine();
    }

    static List<TaskEngine.Occurrence> occurrences(TaskEngine engine, long now, boolean retainOverdueOneTime) {
        List<TaskEngine.Occurrence> result = new ArrayList<>(engine.recorded(now));
        Set<String> present = new HashSet<>(); for (TaskEngine.Occurrence row : result) present.add(row.id);
        for (TaskDefinition task : engine.definitions()) {
            if (engine.seriesRefused(task.id) || engine.seriesCancelled(task.id)) continue;
            if (retainOverdueOneTime && !task.recurring()) {
                // The Dom must be able to cancel the task while the Sub's deadline outcome is pending.
                LocalDate date = engine.schedule(task.id).definition().firstStart.toLocalDate();
                TaskEngine.Occurrence row = engine.occurrence(task.id, date, now);
                if (!row.inHistory() && present.add(row.id)) result.add(row);
                continue;
            }
            LocalDate today = Instant.ofEpochMilli(now).atZone(task.zone).toLocalDate();
            // Older terms may still have an open, overlapping occurrence after a schedule edit.
            long duration = engine.hasPublishedReward(engine.schedule(task.id).revisionId())
                    ? TaskDefinition.MAX_DURATION_MILLIS : task.durationMillis;
            long lookback = Duration.ofMillis(duration).toDays() + 1;
            LocalDate first = today.minusDays(lookback);
            if (engine.hasTermsWithoutDeadline()) {
                for (TaskEngine.Occurrence row : engine.activeWithoutDeadlineBefore(task.id, first, now)) {
                    if (present.add(row.id)) result.add(row);
                }
            }
            for (LocalDate date = engine.nextOccurrenceDate(task.id, first); date != null;
                    date = engine.nextOccurrenceDate(task.id, date.plusDays(1))) {
                TaskEngine.Occurrence row = engine.occurrence(task.id, date, now);
                if ((!row.task.isExpired(row.date, now) || row.canSubmit(now)) && present.add(row.id)) result.add(row);
                // Include one upcoming occurrence. The schedule strip can request the following dates.
                if (date.isAfter(today) || row.task.start(row.date).toEpochMilli() > now) break;
            }
        }
        result.sort(TaskEngine.LIST_ORDER);
        return result;
    }
    public ZoneId schedulingZone() {
        Target target = target();
        if (person.isLocal() || internal != null) return ZoneId.systemDefault();
        synchronized (authority) {
            Target live = target();
            String zone = authority.metadata(live.peer.identity, live.peer.generation, "tasks_timezone", "");
            long received;
            try { received = Long.parseLong(authority.metadata(live.peer.identity, live.peer.generation, "tasks_timezone_received", "0")); }
            catch (NumberFormatException invalid) { received = 0; }
            return TaskTimezone.require(zone, received, System.currentTimeMillis());
        }
    }
    public boolean pointsRewardsSupported() {
        Target target = target();
        return internal != null || target.peer != null && target.peer.localRole == RemoteProtocol.Role.DOM
                && pointsSupported(target);
    }

    private boolean pointsSupported(Target target) {
        return target.peer != null && "1".equals(authority.metadata(
                target.peer.identity, target.peer.generation, PointsPeer.CAPABILITY, "0"));
    }

    public boolean refusalCostsSupported() { return refusalCostsSupported(target()); }

    public boolean noDeadlineSupported() { return noDeadlineSupported(target()); }

    private boolean noDeadlineSupported(Target target) {
        return target.peer == null || TaskPeer.noDeadlineSupported(authority, target.peer);
    }

    public boolean lateSubmissionsSupported() { return lateSubmissionsSupported(target()); }

    private boolean lateSubmissionsSupported(Target target) {
        return target.peer == null || TaskPeer.lateSubmissionsSupported(authority, target.peer);
    }

    private boolean refusalCostsSupported(Target target) {
        return internal != null || target.peer != null && TaskPeer.refusalCostsSupported(authority, target.peer);
    }

    public List<TaskRuntime.PointsCredit> approvedPoints() throws Exception {
        Target target = target(); requireDom(target);
        if (internal != null) return TaskRuntime.approvedPoints(engine());
        return target.peer == null ? List.of() : runtime().approvedPoints(target.peer);
    }

    public List<TaskRuntime.PointsRefusal> refusedPoints() throws Exception {
        Target target = target(); requireDom(target);
        if (internal == null) throw new SecurityException("Demo Tasks required");
        return TaskRuntime.refusedPoints(engine());
    }

    public String latestFailedPointsTask() throws Exception {
        Target target = target();
        if (internal == null) return target.peer == null ? "" : runtime().latestFailedPointsTask(target.peer);
        long now = System.currentTimeMillis();
        internal.sweep(internalGeneration, internalController, now);
        return TaskRuntime.latestFailedPointsTask(engine(), now);
    }

    /** Apply an approved Demo Points request through the isolated Tasks and tribute stores. */
    public boolean forgivePointsTask(String occurrenceId, String requestId) throws Exception {
        Target target = target(); requireDom(target);
        if (internal == null) throw new SecurityException("Demo Tasks approval required");
        return internal.forgivePointsTask(internalGeneration, internalController, occurrenceId, requestId);
    }

    public void create(TaskDefinition definition) throws Exception {
        Target target = target(); requireDom(target);
        requireDeadlineSupport(target, definition);
        requirePointsTerms(target, definition);
        long now = System.currentTimeMillis();
        if (definition.start(definition.nextDate(definition.firstStart.toLocalDate())).toEpochMilli() < now - 60_000)
            throw new IllegalArgumentException("Choose a future start time");
        requireMedia(target, definition.attachment == null ? List.of() : List.of(definition.attachment));
        TaskAction action = new TaskAction(UUID.randomUUID().toString(), definition.id, TaskAction.Kind.CREATE, null,
                now, "", "", List.of(), definition);
        try {
            append(target, action, true);
        } catch (Exception failure) {
            // The ledger commit can succeed before notification delivery or a sync wake fails.
            boolean committed = false;
            try {
                committed = reconcileCreate(target, definition);
            } catch (Exception unavailable) {
                if (failure != unavailable) failure.addSuppressed(unavailable);
            }
            if (!committed) throw failure;
        }
    }
    public void act(String taskId, LocalDate date, TaskAction.Kind kind, String text,
            List<TaskAttachment> media, String submissionId) throws Exception {
        act(taskId, date, kind, text, media, submissionId, null);
    }

    public void act(String taskId, LocalDate date, TaskAction.Kind kind, String text,
            List<TaskAttachment> media, String submissionId, String observedRevisionId) throws Exception {
        Target target = target();
        boolean dom = kind == TaskAction.Kind.ACCEPT || kind == TaskAction.Kind.DENY;
        if (kind == TaskAction.Kind.CANCEL_ONCE || kind == TaskAction.Kind.CANCEL_SERIES) throw new SecurityException("Use task cancellation");
        if (kind == TaskAction.Kind.CREATE || kind == TaskAction.Kind.EDIT || kind == TaskAction.Kind.REVISE
                || kind == TaskAction.Kind.TIMEOUT || kind == TaskAction.Kind.SKIP)
            throw new SecurityException("Invalid user action");
        if (dom) requireDom(target); else requireSub(target);
        requireMedia(target, media);
        long now = System.currentTimeMillis();
        String revision = TaskAction.bindsSubRevision(kind)
                ? engine().subActionRevision(taskId, date, observedRevisionId, now) : "";
        append(target, new TaskAction(UUID.randomUUID().toString(), taskId, kind, date,
                now, text, submissionId, media, null, revision), dom);
    }

    public boolean editsSupported() { return editsSupported(target()); }

    private boolean editsSupported(Target target) {
        return target.peer == null || TaskPeer.editsSupported(authority, target.peer);
    }

    public boolean revisionsSupported() { return revisionsSupported(target()); }

    private boolean revisionsSupported(Target target) {
        return target.peer == null || TaskPeer.revisionsSupported(authority, target.peer);
    }

    /** Revise the displayed author's terms. The effective date is resolved in the task's own zone. */
    public void revise(String taskId, String expectedRevisionId, TaskDefinition replacement) throws Exception {
        Target target = target(); requireDom(target);
        if (!revisionsSupported(target)) throw new IllegalStateException("Update both devices to change task schedules");
        if (!taskId.equals(replacement.id)) throw new IllegalArgumentException("Invalid task identity");
        requireDeadlineSupport(target, replacement);
        requirePointsTerms(target, replacement);
        requireMedia(target, replacement.attachment == null ? List.of() : List.of(replacement.attachment));
        TaskDefinition previous = engine().schedule(taskId).definition();
        long now = System.currentTimeMillis();
        LocalDate effectiveDate = previous.recurring()
                ? Instant.ofEpochMilli(now).atZone(previous.zone).toLocalDate().plusDays(1)
                : previous.firstStart.toLocalDate();
        TaskAction action = new TaskAction(UUID.randomUUID().toString(), taskId, TaskAction.Kind.REVISE,
                effectiveDate, now, "", "", List.of(), replacement, expectedRevisionId);
        try {
            append(target, action, true);
        } catch (Exception failure) {
            // A committed revision remains successful if the following notification or wake fails.
            if (!reconcileEdit(target, action, failure)) throw failure;
        }
    }

    public void edit(String occurrenceId, String expectedRevisionId, TaskDefinition replacement) throws Exception {
        Target target = target(); requireDom(target);
        if (!editsSupported(target)) throw new IllegalStateException("Update both devices to edit tasks");
        requireDeadlineSupport(target, replacement);
        if (replacement.pointsRefusalCost > 0 && !refusalCostsSupported(target))
            throw new SecurityException("Update both devices to use task refusal points");
        int separator = occurrenceId.lastIndexOf(':');
        if (separator <= 0 || !replacement.id.equals(occurrenceId.substring(0, separator)))
            throw new IllegalArgumentException("Invalid task occurrence");
        long now = System.currentTimeMillis();
        TaskEngine.Occurrence occurrence = engine().occurrence(occurrenceId, now);
        LocalDate date = occurrence.date;
        if (!replacement.occursOn(date)) throw new IllegalArgumentException("Invalid task occurrence");
        requireMedia(target, replacement.attachment == null ? List.of() : List.of(replacement.attachment));
        TaskAction action = new TaskAction(UUID.randomUUID().toString(), replacement.id, TaskAction.Kind.EDIT,
                date, now, "", "", List.of(), replacement, expectedRevisionId);
        try {
            append(target, action, true);
        } catch (Exception failure) {
            // SQLite can commit before the post-commit effects or wake returns.
            if (!reconcileEdit(target, action, failure)) throw failure;
        }
    }
    public boolean cancellationSupported() {
        Target target = target();
        return target.peer == null || "1".equals(authority.metadata(target.peer.identity,
                target.peer.generation, "tasks_cancel_version", "0"));
    }
    public void cancel(String taskId, LocalDate date, boolean series) throws Exception {
        if (internal != null) {
            Target target = target(); requireDom(target);
            TaskEngine engine = engine();
            TaskEngine.Occurrence occurrence = engine.occurrence(taskId, date, System.currentTimeMillis());
            if (series && !occurrence.task.recurring()) series = false;
            if (series ? engine.seriesCancelled(taskId) : engine.cancelled(taskId, date)) return;
            append(target, new TaskAction(UUID.randomUUID().toString(), taskId,
                    series ? TaskAction.Kind.CANCEL_SERIES : TaskAction.Kind.CANCEL_ONCE,
                    date, System.currentTimeMillis(), "", "", List.of(), null), true);
            return;
        }
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authority) {
                Target target = target(); requireDom(target);
                if (!cancellationSupported()) throw new IllegalStateException("Update both devices to cancel tasks");
                TaskEngine engine = runtime().store.load(target.scope);
                TaskEngine.Occurrence occurrence = engine.occurrence(taskId, date, System.currentTimeMillis());
                if (series && !occurrence.task.recurring()) series = false;
                if (series ? engine.seriesCancelled(taskId) : engine.cancelled(taskId, date)) return;
                TaskAction action = new TaskAction(UUID.randomUUID().toString(), taskId,
                        series ? TaskAction.Kind.CANCEL_SERIES : TaskAction.Kind.CANCEL_ONCE,
                        date, System.currentTimeMillis(), "", "", List.of(), null);
                append(target, action, true);
            }
        }
    }

    private void append(Target target, TaskAction action, boolean dom) throws Exception {
        if (internal != null) {
            if (!target.scope.equals(target().scope) || dom != isDom()) throw new SecurityException("Internal task role changed");
            if (dom) requireDom(target); else requireSub(target);
            if (action.kind == TaskAction.Kind.CREATE && !schedulingZone().equals(action.definition.zone))
                throw new IllegalStateException("Timezone changed; reload the schedule");
            internal.append(internalGeneration, internalController, action, dom); return;
        }
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authority) {
                Target live = target();
                if (!live.scope.equals(target.scope) || !allowed() && !action.cancellation()) throw new SecurityException("Tasks are unavailable");
                if (dom) requireDom(live); else requireSub(live);
                if (action.definition != null) requireDeadlineSupport(live, action.definition);
                TaskRuntime runtime = runtime();
                if (action.kind == TaskAction.Kind.CREATE) {
                    requirePointsTerms(live, action.definition);
                    if (containsExactCreate(runtime.store.load(target.scope), action.definition)) return;
                    if (!schedulingZone().equals(action.definition.zone))
                        throw new IllegalStateException("Sub timezone changed; reload the schedule");
                }
                if (action.kind == TaskAction.Kind.EDIT && !editsSupported(live))
                    throw new IllegalStateException("Update both devices to edit tasks");
                if (action.kind == TaskAction.Kind.REVISE) {
                    if (!revisionsSupported(live))
                        throw new IllegalStateException("Update both devices to change task schedules");
                    requirePointsTerms(live, action.definition);
                }
                boolean pricedEdit = action.kind == TaskAction.Kind.EDIT && action.definition.pointsRefusalCost > 0;
                if ((pricedEdit || action.refusal()) && !refusalCostsSupported(live)
                        && (pricedEdit || runtime.store.load(live.scope)
                                .occurrence(action.taskId, action.date, action.at).task.pointsRefusalCost > 0))
                    throw new SecurityException("Update both devices to use task refusal points");
                long resumeAfter = context.getSharedPreferences(SubFeaturePolicy.STORE, 0).getLong("tasks_resume_after", 0);
                runtime.store.append(target.scope, action, dom, target.peer == null && !dom,
                        resumeAfter, lateSubmissionsSupported(live));
                runtime.effects(target); runtime.changed(target.peer);
            }
        }
    }

    private boolean reconcileEdit(Target expected, TaskAction action, Exception failure) {
        try {
            if (internal != null) {
                requireDom(target());
                return containsExactEdit(engine(), action);
            }
            synchronized (SubFeaturePolicy.LOCK) {
                synchronized (authority) {
                    Target current = target();
                    if (!expected.scope.equals(current.scope) || !allowed()) return false;
                    requireDom(current);
                    TaskRuntime taskRuntime = runtime();
                    if (!containsExactEdit(taskRuntime.store.load(current.scope), action)) return false;
                    try { taskRuntime.changed(current.peer); }
                    catch (RuntimeException unavailable) { android.util.Log.w("Tasks", "Edited task saved; post-commit work deferred"); }
                    return true;
                }
            }
        } catch (Exception unavailable) {
            if (unavailable != failure) failure.addSuppressed(unavailable);
            return false;
        }
    }

    private static boolean containsExactEdit(TaskEngine engine, TaskAction action) throws org.json.JSONException {
        TaskAction saved = engine.action(action.id);
        return saved != null && RemoteProtocol.canonical(saved.json()).equals(RemoteProtocol.canonical(action.json()));
    }

    private boolean reconcileCreate(Target expected, TaskDefinition definition) throws Exception {
        if (internal != null) {
            requireCreateScope(expected, definition);
            return containsExactCreate(engine(), definition);
        }
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authority) {
                Target current = requireCreateScope(expected, definition);
                TaskRuntime runtime = runtime();
                if (!containsExactCreate(runtime.store.load(current.scope), definition)) return false;
                try {
                    // Pending effects are already durable. Wake them without resubmitting CREATE.
                    runtime.changed(current.peer);
                } catch (RuntimeException unavailable) {
                    android.util.Log.w("Tasks", "Created task saved; post-commit work deferred");
                }
                return true;
            }
        }
    }

    private Target requireCreateScope(Target expected, TaskDefinition definition) {
        Target current = target();
        if (!expected.scope.equals(current.scope) || !allowed()) throw new SecurityException("Tasks are unavailable");
        requireDom(current);
        requirePointsTerms(current, definition);
        return current;
    }

    private void requireDeadlineSupport(Target target, TaskDefinition definition) {
        if (!definition.hasDeadline() && !noDeadlineSupported(target))
            throw new SecurityException("Update both devices to use tasks without a deadline");
        if (definition.allowLateSubmission && !lateSubmissionsSupported(target))
            throw new SecurityException("Update both devices to use late submissions");
    }

    private void requirePointsTerms(Target target, TaskDefinition definition) {
        if (definition.pointsReward > 0 && !pointsRewardsSupported())
            throw new SecurityException("Update both paired devices to use Points");
        if (definition.pointsRefusalCost > 0 && !refusalCostsSupported(target))
            throw new SecurityException("Update both devices to use task refusal points");
    }

    private static boolean containsExactCreate(TaskEngine engine, TaskDefinition expected) throws org.json.JSONException {
        for (TaskDefinition existing : engine.definitions()) {
            if (!existing.id.equals(expected.id)) continue;
            if (!RemoteProtocol.canonical(existing.json()).equals(RemoteProtocol.canonical(expected.json())))
                throw new SecurityException("Conflicting task retry");
            return true;
        }
        return false;
    }

    private void requireDom(Target target) {
        if (internal != null && internalSubView) throw new SecurityException("Internal author view required");
        if (!supported()) throw new SecurityException("Update both paired devices to use Tasks");
        if (!domSession(person)
                || (target.peer != null && target.peer.localRole != RemoteProtocol.Role.DOM)
                || (person.isLocal() && !PersonRoutes.canEditLocal(context, person)))
            throw new SecurityException("Task author access required");
    }
    private void requireSub(Target target) {
        if (internal != null) {
            target();
            if (!internalSubView) throw new SecurityException("Internal Sub view required");
            return;
        }
        if (!person.isLocal() || DeviceRolePreferences.isDomWorkspace(context)
                || (target.peer != null && target.peer.localRole != RemoteProtocol.Role.SUB))
            throw new SecurityException("Sub access required");
    }
    private void requireMedia(Target target, List<TaskAttachment> attachments) throws Exception {
        RemoteAssets assets = internal != null ? internal.assets(internalGeneration, internalController) : runtime().assets(target.scope);
        for (TaskAttachment attachment : attachments) {
            if (!assets.isComplete(attachment.hash) || assets.length(attachment.hash) != attachment.length)
                throw new IllegalArgumentException("Attachment is not ready");
            if (internal != null) internal.seal(attachment, internalGeneration, internalController);
        }
    }
    public TaskAttachment importMedia(Uri uri) throws Exception {
        Target target = target();
        if (isDom()) requireDom(target); else requireSub(target);
        if (!allowed()) throw new SecurityException("Tasks are disabled");
        if (internal != null) {
            TaskAttachment imported = TaskMedia.importMedia(context, uri, internal.assets(internalGeneration, internalController), internal.temporaryDirectory());
            internal.seal(imported, internalGeneration, internalController); target(); return imported;
        }
        return TaskMedia.importMedia(context, uri, runtime().assets(target.scope));
    }
    public InputStream openMedia(TaskAttachment attachment) throws Exception {
        Target target = target();
        if (!allowed()) throw new SecurityException("Tasks are disabled");
        // A caller must name an attachment actually visible in this relationship's projection.
        if (!TaskMedia.references(engine()).containsKey(attachment.hash)) throw new SecurityException("Unreferenced task attachment");
        return (internal != null ? internal.assets(internalGeneration, internalController) : runtime().assets(target.scope)).open(attachment.hash);
    }
    public File mediaFile(TaskAttachment attachment) throws Exception {
        Target target = target();
        try (InputStream ignored = openMedia(attachment)) {
            return (internal != null ? internal.assets(internalGeneration, internalController) : runtime().assets(target.scope)).finish(attachment.hash);
        }
    }

    TaskMediaDemand mediaDemand() { return runtime().mediaDemand; }

    long retainedPeerMedia(Target target, TaskAttachment attachment) throws Exception {
        return runtime().assets(target.scope).retainedOffset(attachment.hash, attachment.length);
    }

    /** Called only for a missing attachment from the peer's published history. */
    void prioritizePeerMedia(Target expected, String hash, boolean dom) {
        boolean wake;
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authority) {
                Target current = target();
                if (current.peer == null || !expected.scope.equals(current.scope) || dom != domView() || !allowed())
                    throw new SecurityException("Attachment access changed");
                runtime().requireActive(current);
                wake = runtime().mediaDemand.view(current.scope, hash, android.os.SystemClock.elapsedRealtime());
            }
        }
        // The network runtime checks the same generation at admission and keeps its normal backoff.
        if (wake && remote != null) remote.requestTaskMedia(expected.peer);
    }
}
