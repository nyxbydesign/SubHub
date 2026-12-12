package com.subhub.app.tasks;

import com.subhub.app.remote.RemoteProtocol;
import org.json.*;
import java.time.*;
import java.util.*;

/** Pure task projection. The Sub owns deadline outcomes; a timely pending proof never times out. */
public final class TaskEngine {
    private static final int MAX_ACTIONS = 20_000;

    public enum Status { SCHEDULED, ACTIVE, PENDING, ACCEPTED, DENIED, TIMED_OUT, REFUSED, SKIPPED, CANCELLED, FORGIVEN }
    /** The latest authored terms. An open or recorded occurrence can use an earlier revision. */
    public record Schedule(TaskDefinition definition, String revisionId, LocalDate effectiveDate) { }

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
        private final boolean lateSubmissionBlocked;
        Occurrence(TaskDefinition task, LocalDate date, Status status, TaskAction submission, TaskAction review,
                long historyEnteredAt, long outcomeAt) {
            this(task, date, task.occurrenceId(date), status, submission, review, historyEnteredAt, outcomeAt, "", false);
        }
        private Occurrence(TaskDefinition task, LocalDate date, String id, Status status, TaskAction submission, TaskAction review,
                long historyEnteredAt, long outcomeAt, String revisionId, boolean lateSubmissionBlocked) {
            this.task = task; this.date = date; this.id = id; this.status = status;
            this.revisionId = revisionId;
            this.submission = submission; this.review = review;
            this.historyEnteredAt = historyEnteredAt; this.outcomeAt = outcomeAt;
            this.lateSubmissionBlocked = lateSubmissionBlocked;
        }
        public boolean canEdit(long now) {
            return (status == Status.SCHEDULED || status == Status.ACTIVE) && !task.isExpired(date, now);
        }
        public boolean canSubmit(long now) {
            return task.isExpired(date, now) ? lateSubmissionOpen(now)
                    : status == Status.ACTIVE && now >= task.start(date).toEpochMilli();
        }
        public boolean lateSubmissionOpen(long now) {
            return acceptsLateSubmission() && task.isExpired(date, now)
                    && now < task.lateSubmissionCutoff(date).toEpochMilli();
        }
        private boolean canRecordSubmission(long now) {
            if (now < task.start(date).toEpochMilli()) return false;
            return task.isExpired(date, now) ? acceptsLateSubmission() : status == Status.ACTIVE;
        }
        private boolean acceptsLateSubmission() {
            return task.allowLateSubmission && !lateSubmissionBlocked
                    && (status == Status.ACTIVE || status == Status.TIMED_OUT);
        }
        public boolean lateSubmission() {
            return submission != null && task.isExpired(date, submission.at);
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
    private final Map<String, NavigableMap<LocalDate, TaskAction>> revisions = new HashMap<>();
    private final Map<String, TaskAction> recordedRevisions = new HashMap<>(), cancelledRevisions = new HashMap<>();
    private final Set<String> publishedRewardRevisions = new HashSet<>();
    private boolean hasEdits, hasPricedRefusals, hasRevisions, hasPublishedPositiveRewards, hasTermsWithoutDeadline;
    private boolean hasTermsAllowingLateSubmission;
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
    private final Set<String> missedDeadlines = new HashSet<>();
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
    public Schedule schedule(String taskId) {
        TaskAction latest = timeline(taskId).lastEntry().getValue();
        LocalDate effective = latest.definition.recurring() && latest.date != null
                ? latest.date : latest.definition.firstStart.toLocalDate();
        return new Schedule(latest.definition, latest.id, effective);
    }

    public LocalDate nextOccurrenceDate(String taskId, LocalDate from) {
        return nextOccurrenceDate(taskId, from, null);
    }

    /** The sweep can replay finite deadlines without replaying old recurring start notifications. */
    LocalDate nextSweepOccurrenceDate(String taskId, LocalDate from, LocalDate today) {
        return nextOccurrenceDate(taskId, from, today);
    }

    private LocalDate nextOccurrenceDate(String taskId, LocalDate from, LocalDate sweepDay) {
        NavigableMap<LocalDate, TaskAction> timeline = timeline(taskId);
        if (!tasks.get(taskId).recurring()) {
            String key = occurrenceKey(taskId, from);
            TaskAction planned = projectedRevision(key, timeline.lastEntry().getValue());
            LocalDate date = planned.definition.firstStart.toLocalDate();
            return date.isBefore(from) ? null : date;
        }
        Map.Entry<LocalDate, TaskAction> interval = timeline.floorEntry(from);
        LocalDate cursor = from;
        while (interval != null) {
            Map.Entry<LocalDate, TaskAction> next = timeline.higherEntry(interval.getKey());
            TaskDefinition terms = interval.getValue().definition;
            LocalDate first = sweepDay != null && !terms.hasDeadline() && cursor.isBefore(sweepDay)
                    ? sweepDay : cursor;
            LocalDate candidate = terms.nextDate(first);
            if (next == null || candidate != null && candidate.isBefore(next.getKey())) return candidate;
            cursor = next.getKey();
            interval = next;
        }
        return null;
    }

    /** Older open occurrences need no stored outcome to remain available after their scheduled day. */
    public List<Occurrence> activeWithoutDeadlineBefore(String taskId, LocalDate before, long now) {
        if (seriesRefused(taskId) || seriesCancelled(taskId)) return List.of();
        NavigableMap<LocalDate, TaskAction> versions = timeline(taskId);
        TaskDefinition original = tasks.get(taskId);
        if (!original.recurring()) {
            LocalDate scheduled = versions.lastEntry().getValue().definition.firstStart.toLocalDate();
            Occurrence row = occurrence(taskId, scheduled, now);
            return row.date.isBefore(before) && row.status == Status.ACTIVE && !row.task.hasDeadline()
                    ? List.of(row) : List.of();
        }
        LocalDate tomorrow = Instant.ofEpochMilli(now).atZone(original.zone).toLocalDate().plusDays(1);
        LocalDate limit = before.isBefore(tomorrow) ? before : tomorrow;
        List<Occurrence> open = new ArrayList<>();
        for (var interval : versions.headMap(limit, false).entrySet()) {
            TaskDefinition terms = interval.getValue().definition;
            if (terms.hasDeadline()) continue;
            LocalDate nextChange = versions.higherKey(interval.getKey());
            LocalDate stop = nextChange != null && nextChange.isBefore(limit) ? nextChange : limit;
            for (LocalDate date = terms.nextDate(interval.getKey()); date != null && date.isBefore(stop);
                    date = terms.nextDate(date.plusDays(1))) {
                Occurrence row = occurrence(taskId, date, now);
                if (row.status == Status.ACTIVE && !row.task.hasDeadline()) open.add(row);
            }
        }
        return open;
    }

    /** Includes a historical occurrence retained under an earlier schedule. */
    public boolean scheduled(String taskId, LocalDate date) {
        String key = occurrenceKey(taskId, date);
        return projectedRevision(key, revisionAt(taskId, date)).definition.occursOn(date);
    }

    public boolean seriesRefused(String id) { return refusedSeries.contains(id); }
    public boolean seriesCancelled(String id) { return cancelledSeries.containsKey(id); }
    public boolean cancelled(String id, LocalDate date) {
        return seriesCancelled(id) || date != null && cancelledOccurrences.containsKey(occurrenceKey(id, date));
    }
    public boolean hasCancellations() { return !cancelledSeries.isEmpty() || !cancelledOccurrences.isEmpty(); }
    boolean hasEdits() { return hasEdits; }
    public boolean hasRevisions() { return hasRevisions; }
    public boolean hasTermsWithoutDeadline() { return hasTermsWithoutDeadline; }
    public boolean hasTermsAllowingLateSubmission() { return hasTermsAllowingLateSubmission; }
    boolean hasPublishedPositiveRewards() { return hasPublishedPositiveRewards; }
    public boolean hasPublishedReward(String revisionId) { return publishedRewardRevisions.contains(revisionId); }
    boolean publishesReward(TaskAction action) {
        return action.kind == TaskAction.Kind.REVISE
                || action.kind == TaskAction.Kind.EDIT && hasPublishedReward(action.revisionId);
    }
    boolean canAppendAction() { return seen.size() < MAX_ACTIONS; }
    boolean canAutoApprove(Occurrence pending) {
        TaskAction submission = submissions.get(pending.id);
        if (!pending.task.autoApprove || submission == null || submission != pending.submission
                || submission.kind != TaskAction.Kind.SUBMIT || states.get(pending.id) != Status.PENDING
                || cancelled(pending.task.id, pending.date)) return false;
        TaskAction revision = revisionAt(pending.task.id, pending.date);
        TaskDefinition authored = revision.definition;
        return revision.id.equals(pending.revisionId) && authored.autoApprove && authored.occursOn(pending.date)
                && authored.pointsReward == pending.task.pointsReward
                && authored.start(pending.date).equals(pending.task.start(pending.date))
                && authored.durationMillis == pending.task.durationMillis
                && authored.allowLateSubmission == pending.task.allowLateSubmission;
    }
    boolean hasPricedRefusals() { return hasPricedRefusals; }
    public TaskAction action(String id) { return seen.get(id); }

    /** Resolves the occurrence's immutable ledger identity. A one-time date can move before submission. */
    public Occurrence occurrence(String occurrenceId, long now) {
        int separator = occurrenceId.indexOf(':');
        if (separator <= 0) throw new IllegalArgumentException("Invalid task occurrence");
        Occurrence row = occurrence(occurrenceId.substring(0, separator),
                LocalDate.parse(occurrenceId.substring(separator + 1)), now);
        if (!row.id.equals(occurrenceId)) throw new IllegalArgumentException("Invalid task occurrence");
        return row;
    }

    public Occurrence occurrence(String id, LocalDate date, long now) {
        String key = occurrenceKey(id, date);
        TaskDefinition original = tasks.get(id);
        TaskAction revision = revisionAt(id, date);
        TaskAction projected = projectedRevision(key, revision);
        if (!original.recurring()) {
            LocalDate planned = revision.definition.firstStart.toLocalDate();
            LocalDate selected = projected.definition.firstStart.toLocalDate();
            if (!date.equals(planned) && !date.equals(selected) && !date.equals(original.firstStart.toLocalDate()))
                throw new IllegalArgumentException("Not a scheduled task day");
            date = selected;
        }
        return occurrence(key, date, projected, now);
    }

    private Occurrence occurrence(String key, LocalDate date, TaskAction revision, long now) {
        TaskDefinition task = revision.definition;
        if (!task.occursOn(date)) throw new IllegalArgumentException("Not a scheduled task day");
        String id = task.id;
        Status state = states.get(key);
        PointsForgiveness forgiveness = pointsForgiveness.get(key);
        if (seriesCancelled(id) || cancelledOccurrences.containsKey(key)) state = Status.CANCELLED;
        else if (forgiveness != null && forgiveness.appliedAt > 0) state = Status.FORGIVEN;
        if (state == null) state = refusedSeries.contains(id) ? Status.REFUSED
                : now < task.start(date).toEpochMilli() ? Status.SCHEDULED : Status.ACTIVE;
        TaskAction submission = state == Status.CANCELLED ? null : submissions.get(key);
        TaskAction review = submission == null ? null : reviews.get(submission.id);
        long historyEnteredAt = historyEntries.getOrDefault(key, 0L);
        long outcomeAt = switch (state) {
            case CANCELLED -> cancelledOccurrences.getOrDefault(key, cancelledSeries.get(id));
            case FORGIVEN -> forgiveness.appliedAt;
            case PENDING -> 0;
            default -> review == null ? historyEnteredAt : review.at;
        };
        return new Occurrence(task, date, key, state, submission, review, historyEnteredAt, outcomeAt, revision.id,
                forgiveness != null || refusedSeries.contains(id));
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
        TaskAction review = submission == null ? null : reviews.get(submission.id);
        if (settled != Status.FORGIVEN && review != null) outcomeAt = review.at;
        return new Occurrence(row.task, row.date, row.id, settled, submission, review, row.historyEnteredAt,
                outcomeAt, row.revisionId, true);
    }

    private NavigableMap<LocalDate, TaskAction> timeline(String taskId) {
        NavigableMap<LocalDate, TaskAction> versions = revisions.get(taskId);
        if (versions == null) throw new IllegalArgumentException("Task unavailable");
        return versions;
    }

    private TaskAction revisionAt(String taskId, LocalDate date) {
        NavigableMap<LocalDate, TaskAction> versions = timeline(taskId);
        return tasks.get(taskId).recurring() ? versions.floorEntry(date).getValue() : versions.lastEntry().getValue();
    }

    private String occurrenceKey(String taskId, LocalDate date) {
        TaskDefinition original = tasks.get(taskId);
        LocalDate identityDate = original == null || original.recurring() ? date : original.firstStart.toLocalDate();
        return taskId + ":" + identityDate;
    }

    private TaskAction projectedRevision(String occurrenceId, TaskAction planned) {
        return recordedRevisions.getOrDefault(occurrenceId, cancelledRevisions.getOrDefault(occurrenceId, planned));
    }

    private TaskAction observedRevision(String taskId, LocalDate date, String revisionId) {
        NavigableMap<LocalDate, TaskAction> versions = timeline(taskId);
        TaskAction observed = revisionId.isEmpty() ? versions.firstEntry().getValue() : seen.get(revisionId);
        if (observed == null || !taskId.equals(observed.taskId) || observed.definition == null
                || !observed.definition.occursOn(date)
                || observed.definition.recurring() && observed.date != null && date.isBefore(observed.date))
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
        if (edit.kind == TaskAction.Kind.REVISE) {
            if (!validRevision(edit, now) || seriesRefused(edit.taskId))
                throw new IllegalStateException("Task changed; open it again to edit");
            if (!edit.definition.recurring() && !occurrence(edit.taskId, edit.date, now).canEdit(now))
                throw new IllegalStateException("Task changed; open it again to edit");
            return;
        }
        Occurrence current = occurrence(edit.taskId, edit.date, now);
        if (!current.canEdit(now) || !current.revisionId.equals(edit.revisionId))
            throw new IllegalStateException("Task changed; open it again to edit");
    }

    private boolean validRevision(TaskAction edit, long now) {
        Schedule authored = schedule(edit.taskId);
        TaskDefinition previous = authored.definition();
        TaskDefinition replacement = edit.definition;
        if (!authored.revisionId().equals(edit.revisionId) || seriesCancelled(edit.taskId)
                || previous.recurring() != replacement.recurring() || !previous.zone.equals(replacement.zone)
                || previous.allowRefusal != replacement.allowRefusal || previous.failureTribute != replacement.failureTribute
                || previous.pointsRefusalCost != replacement.pointsRefusalCost) return false;
        LocalDate previousDate = previous.firstStart.toLocalDate();
        LocalDate replacementDate = replacement.firstStart.toLocalDate();
        if (previous.recurring()) {
            LocalDate tomorrow = Instant.ofEpochMilli(now).atZone(previous.zone).toLocalDate().plusDays(1);
            return edit.date.equals(tomorrow) && previousDate.equals(replacementDate)
                    && replacement.nextDate(tomorrow) != null;
        }
        return edit.date.equals(previousDate) && !cancelled(edit.taskId, previousDate)
                && !previous.isExpired(previousDate, now)
                && !replacement.isExpired(replacementDate, now)
                && (previousDate.equals(replacementDate) || now <= replacement.start(replacementDate).toEpochMilli());
    }

    private void addRevision(TaskAction action) {
        NavigableMap<LocalDate, TaskAction> versions = timeline(action.taskId);
        // A later author action can replace an already planned future revision. Historical actions
        // and occurrences still refer to the revision they observed, independently of this schedule.
        versions.tailMap(action.date, true).clear();
        versions.put(action.date, action);
        if (publishesReward(action)) {
            publishedRewardRevisions.add(action.id);
            hasPublishedPositiveRewards |= action.definition.pointsReward > 0;
        }
        hasEdits = true;
        hasRevisions |= action.kind == TaskAction.Kind.REVISE;
    }
    private void recordState(String key, Status status, long at) {
        states.put(key, status);
        if (status == Status.DENIED || status == Status.TIMED_OUT) failedOccurrences.add(key);
        if (status == Status.TIMED_OUT) missedDeadlines.add(key);
        if (status != Status.PENDING) historyEntries.putIfAbsent(key, at);
    }

    /** A local Sub cannot create late work for a deadline missed while Tasks were suspended. */
    void requireCompletionPolicy(TaskAction action, long resumeAfter, boolean lateSubmissionsSupported) {
        if (seen.containsKey(action.id) || action.kind != TaskAction.Kind.SUBMIT && action.kind != TaskAction.Kind.OUTSIDE)
            return;
        TaskDefinition task = observedRevision(action.taskId, action.date, action.revisionId).definition;
        if (!task.allowLateSubmission || !task.isExpired(action.date, action.at)) return;
        if (!lateSubmissionsSupported)
            throw new SecurityException("Update both devices to use late submissions");
        if (states.get(occurrenceKey(action.taskId, action.date)) != Status.TIMED_OUT
                && task.end(action.date).toEpochMilli() <= resumeAfter)
            throw new IllegalStateException("Task is not accepting completion requests");
    }
    /** A duplicate exact action is acknowledged without repeating its state transition or effects. */
    public boolean apply(TaskAction action, boolean actorDom) throws JSONException {
        return apply(action, actorDom, false);
    }

    /** The v1 peer journal also carries submissions already recorded under the earlier late policy. */
    boolean applyJournalAction(TaskAction action, boolean actorDom) throws JSONException {
        return apply(action, actorDom, true);
    }

    private boolean apply(TaskAction action, boolean actorDom, boolean reconcileJournal) throws JSONException {
        if (actorDom != action.domAction()) throw new SecurityException("Wrong task author");
        TaskAction previous = seen.get(action.id);
        if (previous != null) {
            if (!RemoteProtocol.canonical(previous.json()).equals(RemoteProtocol.canonical(action.json())))
                throw new SecurityException("Conflicting task retry");
            return false;
        }
        if (!canAppendAction()) throw new IllegalStateException("Task history is full");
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
            NavigableMap<LocalDate, TaskAction> versions = new TreeMap<>();
            versions.put(LocalDate.MIN, action);
            revisions.put(action.taskId, versions);
            hasPricedRefusals |= action.definition.pointsRefusalCost > 0;
        } else if (action.kind == TaskAction.Kind.EDIT) {
            TaskAction preceding = revisionAt(action.taskId, action.date);
            if (!preceding.id.equals(action.revisionId) || !preceding.definition.sameTerms(action.definition)
                    || !preceding.definition.occursOn(action.date)
                    || cancelled(action.taskId, action.date) || preceding.definition.isExpired(action.date, action.at))
                throw new SecurityException("Invalid task edit");
            addRevision(action);
        } else if (action.kind == TaskAction.Kind.REVISE) {
            if (!validRevision(action, action.at)) throw new SecurityException("Invalid task schedule revision");
            // A submission or refusal recorded on the Sub may cross the schedule change in transit.
            // Apply the schedule change on both peers, while the recorded occurrence keeps its terms.
            addRevision(action);
        } else {
            TaskAction observed = TaskAction.bindsSubRevision(action.kind)
                    ? observedRevision(action.taskId, action.date, action.revisionId) : null;
            String key = occurrenceKey(action.taskId, action.date);
            Occurrence occurrence;
            if (observed != null) {
                TaskAction revision = projectedRevision(key, observed);
                LocalDate date = revision.definition.recurring() ? action.date : revision.definition.firstStart.toLocalDate();
                occurrence = occurrence(key, date, revision, action.at);
            } else {
                occurrence = occurrence(action.taskId, action.date, action.at);
                // An older Sub action can pin an earlier date while the Dom cancels the authored plan.
                if (!occurrence.date.equals(action.date) && !(action.kind == TaskAction.Kind.CANCEL_ONCE
                        && !occurrence.task.recurring() && revisionAt(action.taskId, action.date).definition.occursOn(action.date)))
                    throw new SecurityException("Unexpected task occurrence date");
            }
            TaskDefinition task = occurrence.task;
            TaskDefinition quoted = observed == null ? task : observed.definition;
            if (!reconcileJournal && (action.kind == TaskAction.Kind.SUBMIT || action.kind == TaskAction.Kind.OUTSIDE)) {
                Instant cutoff = quoted.lateSubmissionCutoff(action.date);
                if (cutoff != null && action.at >= cutoff.toEpochMilli())
                    throw new IllegalStateException("Task is not accepting completion requests");
            }
            if ((action.kind == TaskAction.Kind.TIMEOUT || action.kind == TaskAction.Kind.SKIP) && !quoted.hasDeadline())
                throw new IllegalStateException("Task has no deadline");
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
                    if (!occurrence.canRecordSubmission(action.at) || !occurrence.revisionId.equals(observed.id))
                        throw new IllegalStateException("Task is not accepting completion requests");
                    if (quoted.isExpired(action.date, action.at)) {
                        // The proof may win the scheduler race. The missed deadline still owns one failure.
                        missedDeadlines.add(key);
                        failedOccurrences.add(key);
                        historyEntries.putIfAbsent(key, quoted.end(action.date).toEpochMilli());
                    }
                    recordState(key, Status.PENDING, action.at); submissions.put(key, action); break;
                case ACCEPT: case DENY:
                    if (occurrence.status != Status.PENDING || occurrence.submission == null
                            || !occurrence.submission.id.equals(action.submissionId))
                        throw new IllegalStateException("Completion request is no longer pending");
                    recordState(key, action.kind == TaskAction.Kind.ACCEPT ? Status.ACCEPTED : Status.DENIED, action.at);
                    reviews.put(action.submissionId, action);
                    if (action.kind == TaskAction.Kind.ACCEPT && task.pointsReward > 0 && !occurrence.lateSubmission())
                        pointsApprovals.add(action);
                    break;
                case REFUSE_ONCE: case REFUSE_SERIES:
                    if (!quoted.allowRefusal) throw new SecurityException("Task refusal is not enabled");
                    if (occurrence.status != Status.ACTIVE && occurrence.status != Status.SCHEDULED)
                        throw new IllegalStateException("Task can no longer be refused");
                    if (quoted.isExpired(action.date, action.at)) throw new IllegalStateException("Task has expired");
                    recordState(key, Status.REFUSED, action.at);
                    if (observed.definition.pointsRefusalCost > 0) pointsRefusals.add(action);
                    if (action.kind == TaskAction.Kind.REFUSE_SERIES) {
                        refusedSeries.add(task.id);
                        // Already submitted work still gets its explicit review; future days cannot reopen.
                    }
                    break;
                case TIMEOUT: case SKIP:
                    if (!quoted.isExpired(action.date, action.at)) throw new IllegalStateException("Deadline has not passed");
                    // An offline refusal or timely proof wins over a later deadline sweep.
                    if (occurrence.status == Status.ACTIVE) recordState(key,
                            action.kind == TaskAction.Kind.SKIP ? Status.SKIPPED : Status.TIMED_OUT, action.at);
                    break;
                default: throw new IllegalArgumentException("Invalid task action");
            }
            if (observed != null && canRecordRevision(action, observed.definition))
                recordedRevisions.putIfAbsent(key, observed);
        }
        hasTermsWithoutDeadline |= action.definition != null && !action.definition.hasDeadline();
        hasTermsAllowingLateSubmission |= action.definition != null && action.definition.allowLateSubmission;
        seen.put(action.id, action);
        for (TaskAttachment attachment : attachments) media.putIfAbsent(attachment.hash, attachment);
        return true;
    }

    private static boolean canRecordRevision(TaskAction action, TaskDefinition task) {
        boolean expired = task.isExpired(action.date, action.at);
        // A valid earlier Sub action can arrive after a Dom cancellation. Preserve its
        // descriptive revision without changing the existing cancellation or its effects.
        return switch (action.kind) {
            case SUBMIT, OUTSIDE -> action.at >= task.start(action.date).toEpochMilli() && (!expired || task.allowLateSubmission);
            case REFUSE_ONCE, REFUSE_SERIES -> task.allowRefusal && !expired;
            case TIMEOUT, SKIP -> expired;
            default -> false;
        };
    }
    public List<Occurrence> recorded(long now) {
        List<Occurrence> result = new ArrayList<>();
        for (String key : states.keySet()) result.add(occurrence(key, now));
        return result;
    }
    List<TaskAction> pointsApprovals() { return Collections.unmodifiableList(pointsApprovals); }
    List<TaskAction> pointsRefusals() { return Collections.unmodifiableList(pointsRefusals); }
    java.util.Collection<TaskAction> actions() { return Collections.unmodifiableCollection(seen.values()); }

    boolean needsFailureAssessment(Occurrence row) {
        return row.task.failureTribute && row.status != Status.FORGIVEN
                && (row.failed() || row.lateSubmission() && missedDeadlines.contains(row.id));
    }

    boolean shouldAssessFailure(Occurrence row, TaskAction source, long resumeAfter) {
        if (!needsFailureAssessment(row) || pointsForgivenessReserved(row.id)) return false;
        // A TIMEOUT or a local late proof already passed the deadline's resume boundary at admission.
        // A later suspension cannot undo the owed tribute while that effect awaits delivery.
        return row.task.allowLateSubmission && missedDeadlines.contains(row.id) || source.at > resumeAfter;
    }

    private Occurrence pointsOccurrence(String occurrenceId, long now) {
        try {
            return occurrence(occurrenceId, now);
        } catch (IllegalArgumentException | java.time.format.DateTimeParseException invalid) {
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
        if (actions.length() > MAX_ACTIONS) throw new JSONException("Task history is full");
        for (int i = 0; i < actions.length(); i++) {
            TaskAction action = TaskAction.parse(actions.getJSONObject(i));
            result.applyJournalAction(action, action.domAction());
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
