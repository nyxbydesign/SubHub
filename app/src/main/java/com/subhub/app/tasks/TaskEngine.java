package com.subhub.app.tasks;

import com.subhub.app.remote.RemoteProtocol;
import org.json.*;
import java.time.*;
import java.util.*;

/** Pure task projection. The Sub owns deadline outcomes; a timely pending proof never times out. */
public final class TaskEngine {
    public enum Status { SCHEDULED, ACTIVE, PENDING, ACCEPTED, DENIED, TIMED_OUT, REFUSED, SKIPPED, CANCELLED, FORGIVEN }
    public static final class Occurrence {
        public final TaskDefinition task;
        public final LocalDate date;
        public final String id, revisionId;
        public final Status status;
        public final TaskAction submission, review;
        /** First recorded transition into History, or zero while not recorded there. */
        public final long historyEnteredAt;
        /** Recorded time of this outcome. */
        public final long outcomeAt;
        Occurrence(TaskDefinition task, LocalDate date, Status status, TaskAction submission, TaskAction review,
                long historyEnteredAt, long outcomeAt) {
            this(task, date, status, submission, review, historyEnteredAt, outcomeAt, "");
        }
        Occurrence(TaskDefinition task, LocalDate date, Status status, TaskAction submission, TaskAction review,
                long historyEnteredAt, long outcomeAt, String revisionId) {
            this.task = task; this.date = date; id = task.occurrenceId(date); this.status = status;
            this.revisionId = revisionId;
            this.submission = submission; this.review = review;
            this.historyEnteredAt = historyEnteredAt; this.outcomeAt = outcomeAt;
        }
        public boolean canEdit(long now) {
            return (status == Status.SCHEDULED || status == Status.ACTIVE) && now < task.end(date).toEpochMilli();
        }
        public boolean failed() { return status == Status.DENIED || status == Status.TIMED_OUT; }
        public boolean completed() { return status == Status.ACCEPTED || status == Status.FORGIVEN; }
        public boolean inHistory() { return status != Status.SCHEDULED && status != Status.ACTIVE && status != Status.PENDING; }
    }
    /** Each section keeps its own order: History by entry time, open tasks by schedule. */
    public static final Comparator<Occurrence> LIST_ORDER = Comparator.comparingLong((Occurrence row) ->
            row.inHistory() ? row.historyEnteredAt : row.task.start(row.date).toEpochMilli())
            .reversed().thenComparing(row -> row.id);
    private final Map<String, TaskDefinition> tasks = new LinkedHashMap<>();
    private final Map<String, TaskAction> seen = new LinkedHashMap<>();
    private final Map<String, List<TaskAction>> revisions = new HashMap<>();
    private final Map<String, TaskAction> recordedRevisions = new HashMap<>(), cancelledRevisions = new HashMap<>();
    private boolean hasEdits, hasPricedRefusals;
    private final Map<String, Status> states = new HashMap<>();
    private final Map<String, Long> historyEntries = new HashMap<>();
    private final Map<String, TaskAction> submissions = new HashMap<>();
    private final Map<String, TaskAction> reviews = new HashMap<>();
    private final Set<String> refusedSeries = new HashSet<>();
    private final Map<String, Long> cancelledOccurrences = new HashMap<>(), cancelledSeries = new HashMap<>();
    private final Map<String, TaskAttachment> media = new HashMap<>();
    private final List<TaskAction> pointsApprovals = new ArrayList<>();
    private final List<TaskAction> pointsRefusals = new ArrayList<>();
    private final Set<String> failedOccurrences = new HashSet<>();
    private final Map<String, PointsForgiveness> pointsForgiveness = new LinkedHashMap<>();
    private final Set<String> forgivenessRequests = new HashSet<>();

    private record PointsForgiveness(String requestId, long appliedAt) { }

    public static int activeCount(Collection<Occurrence> occurrences) {
        Set<String> active = new HashSet<>();
        for (Occurrence occurrence : occurrences)
            if (occurrence.status == Status.ACTIVE) active.add(occurrence.id);
        return active.size();
    }

    /** Count accepted and forgiven occurrences independently of recurring definitions. */
    public static int completedCount(Collection<Occurrence> occurrences) {
        Set<String> completed = new HashSet<>();
        for (Occurrence occurrence : occurrences)
            if (occurrence.completed()) completed.add(occurrence.id);
        return completed.size();
    }

    public List<TaskDefinition> definitions() { return new ArrayList<>(tasks.values()); }
    public boolean seriesRefused(String id) { return refusedSeries.contains(id); }
    public boolean seriesCancelled(String id) { return cancelledSeries.containsKey(id); }
    public boolean cancelled(String id, LocalDate date) {
        return seriesCancelled(id) || date != null && cancelledOccurrences.containsKey(id + ":" + date);
    }
    public boolean hasCancellations() { return !cancelledSeries.isEmpty() || !cancelledOccurrences.isEmpty(); }
    boolean hasEdits() { return hasEdits; }
    boolean hasPricedRefusals() { return hasPricedRefusals; }
    public TaskAction action(String id) { return seen.get(id); }
    public Occurrence occurrence(String id, LocalDate date, long now) {
        TaskAction revision = revisionAt(id, date);
        String key = revision.definition.occurrenceId(date);
        revision = recordedRevisions.getOrDefault(key, cancelledRevisions.getOrDefault(key, revision));
        TaskDefinition task = revision.definition;
        Status state = states.get(key);
        PointsForgiveness forgiveness = pointsForgiveness.get(key);
        if (cancelled(id, date)) state = Status.CANCELLED;
        else if (forgiveness != null && forgiveness.appliedAt > 0) state = Status.FORGIVEN;
        if (state == null) state = refusedSeries.contains(id) ? Status.REFUSED
                : now < task.start(date).toEpochMilli() ? Status.SCHEDULED : Status.ACTIVE;
        TaskAction submission = state == Status.CANCELLED ? null : submissions.get(key);
        long historyEnteredAt = historyEntries.getOrDefault(key, 0L);
        long outcomeAt = state == Status.CANCELLED
                ? cancelledOccurrences.getOrDefault(key, cancelledSeries.get(id))
                : state == Status.FORGIVEN ? forgiveness.appliedAt : historyEnteredAt;
        return new Occurrence(task, date, state, submission,
                submission == null ? null : reviews.get(submission.id), historyEnteredAt, outcomeAt, revision.id);
    }

    /** A series cancellation closes the task without relabelling a settled History entry. */
    Occurrence historyOccurrence(Occurrence row) {
        if (row.status != Status.CANCELLED || !seriesCancelled(row.task.id)) return row;
        Status settled = states.get(row.id);
        if (settled == null || settled == Status.CANCELLED || settled == Status.PENDING) return row;
        long outcomeAt = row.historyEnteredAt;
        PointsForgiveness forgiveness = pointsForgiveness.get(row.id);
        if ((settled == Status.DENIED || settled == Status.TIMED_OUT) && forgiveness != null
                && forgiveness.appliedAt > 0 && forgiveness.appliedAt <= row.outcomeAt) {
            settled = Status.FORGIVEN;
            outcomeAt = forgiveness.appliedAt;
        }
        TaskAction submission = submissions.get(row.id);
        return new Occurrence(row.task, row.date, settled, submission,
                submission == null ? null : reviews.get(submission.id), row.historyEnteredAt, outcomeAt, row.revisionId);
    }

    private TaskAction revisionAt(String taskId, LocalDate date) {
        List<TaskAction> versions = revisions.get(taskId);
        if (versions == null) throw new IllegalArgumentException("Task unavailable");
        for (int i = versions.size() - 1; i > 0; i--) {
            TaskAction edit = versions.get(i);
            if (!date.isBefore(edit.date)) return edit;
        }
        return versions.get(0);
    }

    private TaskAction observedRevision(String taskId, LocalDate date, String revisionId) {
        List<TaskAction> versions = revisions.get(taskId);
        if (versions == null) throw new IllegalArgumentException("Task unavailable");
        if (revisionId.isEmpty()) return versions.get(0);
        TaskAction observed = seen.get(revisionId);
        if (observed == null || !taskId.equals(observed.taskId) || observed.definition == null
                || !observed.definition.occursOn(date) || observed.date != null && date.isBefore(observed.date))
            throw new SecurityException("Unknown task revision");
        return observed;
    }

    /** The original definition is implicit on the v1 wire. */
    String subActionRevision(String taskId, LocalDate date, String displayedRevision, long now) {
        TaskAction revision = observedRevision(taskId, date, displayedRevision == null
                ? occurrence(taskId, date, now).revisionId : displayedRevision);
        return revision.kind == TaskAction.Kind.CREATE ? "" : revision.id;
    }

    void requireEditable(TaskAction edit, long now) {
        Occurrence current = occurrence(edit.taskId, edit.date, now);
        if (!current.canEdit(now) || !current.revisionId.equals(edit.revisionId))
            throw new IllegalStateException("Task changed; open it again to edit");
    }
    private void recordState(String key, Status status, long at) {
        states.put(key, status);
        if (status == Status.DENIED || status == Status.TIMED_OUT) failedOccurrences.add(key);
        if (status != Status.PENDING) historyEntries.putIfAbsent(key, at);
    }
    /** A duplicate exact action is acknowledged without repeating its state transition or effects. */
    public boolean apply(TaskAction action, boolean actorDom) throws JSONException {
        if (actorDom != action.domAction()) throw new SecurityException("Wrong task author");
        TaskAction previous = seen.get(action.id);
        if (previous != null) {
            if (!RemoteProtocol.canonical(previous.json()).equals(RemoteProtocol.canonical(action.json())))
                throw new SecurityException("Conflicting task retry");
            return false;
        }
        if (seen.size() >= 20_000) throw new IllegalStateException("Task history is full");
        List<TaskAttachment> attachments = new ArrayList<>(action.attachments);
        if (action.definition != null && action.definition.attachment != null) attachments.add(action.definition.attachment);
        for (TaskAttachment attachment : attachments) {
            TaskAttachment previousMedia = media.get(attachment.hash);
            if (previousMedia != null && !previousMedia.compatible(attachment))
                throw new SecurityException("Conflicting task attachment");
        }
        if (action.kind == TaskAction.Kind.CREATE) {
            if (tasks.containsKey(action.taskId)) throw new SecurityException("Task identity already exists");
            if (tasks.size() >= 250) throw new IllegalStateException("Task limit reached");
            tasks.put(action.taskId, action.definition);
            revisions.put(action.taskId, new ArrayList<>(List.of(action)));
            hasPricedRefusals |= action.definition.pointsRefusalCost > 0;
        } else if (action.kind == TaskAction.Kind.EDIT) {
            TaskAction preceding = revisionAt(action.taskId, action.date);
            if (!preceding.id.equals(action.revisionId) || !preceding.definition.sameTerms(action.definition)
                    || cancelled(action.taskId, action.date) || action.at >= preceding.definition.end(action.date).toEpochMilli())
                throw new SecurityException("Invalid task edit");
            // A prior Sub action may have crossed this edit in transit. Retain the edit so
            // both peers use the same author revision on later, unrecorded occurrences.
            revisions.get(action.taskId).add(action);
            hasEdits = true;
        } else {
            Occurrence occurrence = occurrence(action.taskId, action.date, action.at);
            TaskDefinition task = occurrence.task;
            String key = occurrence.id;
            TaskAction observed = TaskAction.bindsSubRevision(action.kind)
                    ? observedRevision(action.taskId, action.date, action.revisionId) : null;
            if (action.cancellation()) {
                if (action.kind == TaskAction.Kind.CANCEL_SERIES) {
                    cancelledSeries.putIfAbsent(task.id, action.at);
                    // Pending work on other dates enters History too; finished entries keep their place.
                    for (String recorded : states.keySet()) if (recorded.startsWith(task.id + ":"))
                        historyEntries.putIfAbsent(recorded, action.at);
                    // The series flag supplies cancellation authority even when this date already has a state.
                    if (!states.containsKey(key)) recordState(key, Status.CANCELLED, action.at);
                } else if (!seriesCancelled(task.id)) {
                    cancelledOccurrences.putIfAbsent(key, action.at);
                    cancelledRevisions.putIfAbsent(key, revisionAt(action.taskId, action.date));
                    recordState(key, Status.CANCELLED, action.at);
                } else if (!states.containsKey(key)) {
                    recordState(key, Status.CANCELLED, action.at);
                }
            } else if (!cancelled(task.id, action.date)) switch (action.kind) {
                case SUBMIT: case OUTSIDE:
                    if (occurrence.status != Status.ACTIVE || action.at >= task.end(action.date).toEpochMilli())
                        throw new IllegalStateException("Task is not accepting completion requests");
                    recordState(key, Status.PENDING, action.at); submissions.put(key, action); break;
                case ACCEPT: case DENY:
                    if (occurrence.status != Status.PENDING || occurrence.submission == null
                            || !occurrence.submission.id.equals(action.submissionId))
                        throw new IllegalStateException("Completion request is no longer pending");
                    recordState(key, action.kind == TaskAction.Kind.ACCEPT ? Status.ACCEPTED : Status.DENIED, action.at);
                    reviews.put(action.submissionId, action);
                    if (action.kind == TaskAction.Kind.ACCEPT && task.pointsReward > 0) pointsApprovals.add(action);
                    break;
                case REFUSE_ONCE: case REFUSE_SERIES:
                    if (!task.allowRefusal) throw new SecurityException("Task refusal is not enabled");
                    if (occurrence.status != Status.ACTIVE && occurrence.status != Status.SCHEDULED)
                        throw new IllegalStateException("Task can no longer be refused");
                    if (action.at >= task.end(action.date).toEpochMilli()) throw new IllegalStateException("Task has expired");
                    recordState(key, Status.REFUSED, action.at);
                    if (observed.definition.pointsRefusalCost > 0) pointsRefusals.add(action);
                    if (action.kind == TaskAction.Kind.REFUSE_SERIES) {
                        refusedSeries.add(task.id);
                        // Already submitted work still gets its explicit review; future days cannot reopen.
                    }
                    break;
                case TIMEOUT: case SKIP:
                    if (action.at < task.end(action.date).toEpochMilli()) throw new IllegalStateException("Deadline has not passed");
                    // An offline refusal or timely proof wins over a later deadline sweep.
                    if (occurrence.status == Status.ACTIVE) recordState(key,
                            action.kind == TaskAction.Kind.SKIP ? Status.SKIPPED : Status.TIMED_OUT, action.at);
                    break;
                default: throw new IllegalArgumentException("Invalid task action");
            }
            if (observed != null && canRecordRevision(action, observed.definition))
                recordedRevisions.putIfAbsent(key, observed);
        }
        seen.put(action.id, action);
        for (TaskAttachment attachment : attachments) media.putIfAbsent(attachment.hash, attachment);
        return true;
    }

    private static boolean canRecordRevision(TaskAction action, TaskDefinition task) {
        long end = task.end(action.date).toEpochMilli();
        // A valid earlier Sub action can arrive after a Dom cancellation. Preserve its
        // descriptive revision without changing the existing cancellation or its effects.
        return switch (action.kind) {
            case SUBMIT, OUTSIDE -> action.at >= task.start(action.date).toEpochMilli() && action.at < end;
            case REFUSE_ONCE, REFUSE_SERIES -> task.allowRefusal && action.at < end;
            case TIMEOUT, SKIP -> action.at >= end;
            default -> false;
        };
    }
    public List<Occurrence> recorded(long now) {
        List<Occurrence> result = new ArrayList<>();
        for (String key : states.keySet()) {
            int split = key.indexOf(':');
            result.add(occurrence(key.substring(0, split), LocalDate.parse(key.substring(split + 1)), now));
        }
        return result;
    }
    List<TaskAction> pointsApprovals() { return Collections.unmodifiableList(pointsApprovals); }
    List<TaskAction> pointsRefusals() { return Collections.unmodifiableList(pointsRefusals); }
    java.util.Collection<TaskAction> actions() { return Collections.unmodifiableCollection(seen.values()); }

    private Occurrence pointsOccurrence(String occurrenceId, long now) {
        int split = occurrenceId.indexOf(':');
        if (split < 1) return null;
        String taskId = occurrenceId.substring(0, split);
        TaskDefinition task = tasks.get(taskId);
        if (task == null) return null;
        try {
            LocalDate date = LocalDate.parse(occurrenceId.substring(split + 1));
            return task.occursOn(date) && task.occurrenceId(date).equals(occurrenceId) ? occurrence(taskId, date, now) : null;
        } catch (java.time.format.DateTimeParseException invalid) {
            return null;
        }
    }

    boolean pointsForgivenessReserved(String occurrenceId) {
        return pointsForgiveness.containsKey(occurrenceId);
    }

    boolean pointsForgivenessPrepared(String occurrenceId, String requestId) {
        PointsForgiveness existing = pointsForgiveness.get(occurrenceId);
        return existing != null && existing.requestId.equals(requestId);
    }

    boolean pointsForgivenessApplied(String occurrenceId, String requestId) {
        PointsForgiveness existing = pointsForgiveness.get(occurrenceId);
        return existing != null && existing.requestId.equals(requestId) && existing.appliedAt > 0;
    }

    /** Local projection only. The authenticated Points request owns the preparation and effect receipt. */
    boolean recordPointsForgiveness(String occurrenceId, String requestId, long now, boolean apply, boolean domReceipt) {
        RemoteProtocol.identifier(requestId);
        Occurrence occurrence = pointsOccurrence(occurrenceId, now);
        if (occurrence == null) return false;
        PointsForgiveness existing = pointsForgiveness.get(occurrenceId);
        if (existing != null && !existing.requestId.equals(requestId)) return false;
        if (existing == null) {
            if (forgivenessRequests.contains(requestId)) return false;
            if (!occurrence.failed() && !(domReceipt && occurrence.status == Status.CANCELLED)) return false;
            forgivenessRequests.add(requestId);
        }
        if (existing == null || apply && existing.appliedAt == 0)
            pointsForgiveness.put(occurrenceId, new PointsForgiveness(requestId, apply ? now : 0));
        return true;
    }

    public JSONObject json() throws JSONException {
        JSONArray actions = new JSONArray(); for (TaskAction action : seen.values()) actions.put(action.json());
        JSONObject value = new JSONObject().put("actions", actions);
        if (!pointsForgiveness.isEmpty()) {
            JSONArray rows = new JSONArray();
            for (Map.Entry<String, PointsForgiveness> entry : pointsForgiveness.entrySet())
                rows.put(new JSONObject().put("occurrence", entry.getKey())
                        .put("request", entry.getValue().requestId).put("appliedAt", entry.getValue().appliedAt));
            value.put("pointsForgiveness", rows);
        }
        return value;
    }
    public static TaskEngine parse(JSONObject value) throws JSONException {
        TaskEngine result = new TaskEngine(); JSONArray actions = value.getJSONArray("actions");
        if (actions.length() > 20_000) throw new JSONException("Task history is full");
        for (int i = 0; i < actions.length(); i++) {
            TaskAction action = TaskAction.parse(actions.getJSONObject(i)); result.apply(action, action.domAction());
        }
        if (value.has("pointsForgiveness")) {
            JSONArray rows = value.getJSONArray("pointsForgiveness");
            if (rows.length() > 20_000) throw new JSONException("Task forgiveness history is full");
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                TaskJson.keys(row, Set.of("occurrence", "request", "appliedAt"));
                String occurrenceId = TaskJson.text(row, "occurrence", 139);
                String requestId = RemoteProtocol.identifier(TaskJson.text(row, "request", 128));
                long appliedAt = RemoteProtocol.integer(row, "appliedAt");
                Occurrence occurrence = result.pointsOccurrence(occurrenceId, appliedAt);
                if (appliedAt < 0 || occurrence == null || (!result.failedOccurrences.contains(occurrenceId)
                        && occurrence.status != Status.CANCELLED)
                        || !result.forgivenessRequests.add(requestId)
                        || result.pointsForgiveness.putIfAbsent(occurrenceId,
                                new PointsForgiveness(requestId, appliedAt)) != null)
                    throw new JSONException("Invalid task forgiveness receipt");
            }
        }
        return result;
    }
}
