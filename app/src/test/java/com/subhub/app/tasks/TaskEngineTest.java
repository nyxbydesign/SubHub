package com.subhub.app.tasks;

import com.subhub.app.remote.RemoteProtocol;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;

import static com.subhub.app.tasks.TaskAction.Kind.*;
import static com.subhub.app.tasks.TaskEngine.Status.*;
import static org.junit.Assert.*;

public class TaskEngineTest {
    private static final LocalDate DATE = LocalDate.of(2026, 10, 19);

    private static TaskDefinition definition(boolean refusal, boolean tribute) {
        return new TaskDefinition("task-a", "Task", "Instructions", DATE.atTime(9, 0),
                ZoneId.of("Europe/Berlin"), 3_600_000, EnumSet.allOf(DayOfWeek.class),
                refusal, tribute, null);
    }

    private static TaskAction create(TaskDefinition task) {
        return new TaskAction("create-a", task.id, CREATE, null,
                task.start(DATE).toEpochMilli() - 60_000, "", "", Collections.emptyList(), task);
    }

    private static TaskEngine engine(TaskDefinition task) throws Exception {
        TaskEngine engine = new TaskEngine();
        assertTrue(engine.apply(create(task), true));
        return engine;
    }

    private static TaskAction action(String id, TaskDefinition task, TaskAction.Kind kind,
            LocalDate date, long at, String submission) {
        return new TaskAction(id, task.id, kind, date, at, kind == SUBMIT ? "Done" : "",
                submission, Collections.emptyList(), null);
    }

    private static TaskAction action(String id, TaskDefinition task, TaskAction.Kind kind, long at) {
        return action(id, task, kind, DATE, at, "");
    }

    private static TaskEngine replay(TaskEngine engine) throws Exception {
        return TaskEngine.parse(new JSONObject(engine.json().toString()));
    }

    private static TaskDefinition retitle(TaskDefinition task, String title, TaskAttachment attachment) {
        return new TaskDefinition(task.id, title, "Revised instructions", task.firstStart, task.zone,
                task.durationMillis, task.weekdays, task.allowRefusal, task.failureTribute, attachment,
                task.pointsReward, task.pointsRefusalCost);
    }

    private static TaskAction edit(String id, TaskDefinition replacement, LocalDate date, long at, String preceding) {
        return new TaskAction(id, replacement.id, EDIT, date, at, "", "", Collections.emptyList(), replacement, preceding);
    }

    @Test public void recurringEditAppliesFromTheSelectedDateAndKeepsTheRevisionShownWithProof() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        LocalDate anchor = DATE.plusDays(1), after = anchor.plusDays(1);
        long start = task.start(anchor).toEpochMilli();
        TaskAttachment revised = new TaskAttachment("a".repeat(64), "image/png", 100);
        TaskAction changed = edit("edit-first", retitle(task, "Updated task", revised), anchor, start - 60_000, "create-a");
        engine.requireEditable(changed, start - 60_000);
        assertTrue(engine.apply(changed, true));
        assertFalse(engine.apply(TaskAction.parse(changed.json()), true));
        assertEquals("Task", engine.occurrence(task.id, DATE, start).task.title);
        assertEquals("Updated task", engine.occurrence(task.id, anchor, start).task.title);
        assertEquals("Updated task", engine.occurrence(task.id, after, start).task.title);
        assertEquals(revised.hash, TaskMedia.published(engine, true).get(revised.hash).hash);
        assertEquals(revised.hash, TaskMedia.references(engine).get(revised.hash).hash);

        String viewed = engine.subActionRevision(task.id, anchor, changed.id, start);
        TaskAction proof = new TaskAction("proof-edited", task.id, SUBMIT, anchor, start, "Done", "",
                Collections.emptyList(), null, viewed);
        assertEquals(changed.id, TaskAction.parse(proof.wireJson()).revisionId);
        assertTrue(engine.apply(proof, false));
        assertTrue(engine.apply(action("approved", task, ACCEPT, anchor, start + 1, proof.id), true));

        TaskAction later = edit("edit-later", retitle(task, "New next task", null), after, start + 2, changed.id);
        engine.requireEditable(later, start + 2);
        assertTrue(engine.apply(later, true));
        TaskEngine restored = replay(engine);
        TaskEngine.Occurrence history = restored.occurrence(task.id, anchor, start);
        assertEquals(ACCEPTED, history.status);
        assertEquals(changed.id, history.revisionId);
        assertEquals("Updated task", history.task.title);
        assertEquals(revised.hash, history.task.attachment.hash);
        assertEquals("New next task", restored.occurrence(task.id, after, start).task.title);
        assertEquals(task.end(anchor), history.task.end(anchor));
        assertTrue(history.task.failureTribute);
    }

    @Test public void offlineOriginalProofAndTimeoutConvergeWithAnEditInEitherArrivalOrder() throws Exception {
        TaskDefinition base = definition(true, true);
        TaskDefinition task = new TaskDefinition(base.id, base.title, base.text, base.firstStart, base.zone,
                base.durationMillis, base.weekdays, base.allowRefusal, base.failureTribute, null, 25);
        long start = task.start(DATE).toEpochMilli(), end = task.end(DATE).toEpochMilli();
        TaskAction revised = edit("edit-offline", retitle(task, "Ahead on the Dom", null), DATE, start - 1, "create-a");
        for (TaskAction.Kind subKind : Arrays.asList(SUBMIT, TIMEOUT)) {
            long at = subKind == SUBMIT ? start : end;
            TaskAction old = action("old-action", task, subKind, at);
            assertFalse(old.wireJson().has("revision"));
            for (boolean editFirst : Arrays.asList(true, false)) {
                TaskEngine engine = engine(task);
                if (editFirst) {
                    assertTrue(engine.apply(revised, true));
                    assertEquals(revised.id, engine.occurrence(task.id, DATE, at).revisionId);
                    assertTrue(engine.apply(old, false));
                } else {
                    assertTrue(engine.apply(old, false));
                    assertTrue(engine.apply(revised, true));
                }
                if (subKind == SUBMIT)
                    assertTrue(engine.apply(action("approved", task, ACCEPT, DATE, start + 1, old.id), true));
                TaskEngine restored = replay(engine);
                TaskEngine.Occurrence original = restored.occurrence(task.id, DATE, at);
                assertEquals("create-a", original.revisionId);
                assertEquals("Task", original.task.title);
                assertEquals(25, original.task.pointsReward);
                assertEquals(subKind == SUBMIT ? ACCEPTED : TIMED_OUT, original.status);
                assertEquals(subKind == SUBMIT ? 1 : 0, restored.pointsApprovals().size());
                assertEquals(revised.id, restored.occurrence(task.id, DATE.plusDays(1), at).revisionId);
                assertEquals(0, TaskAction.parse(revised.wireJson()).definition.pointsReward);
            }
        }
    }

    @Test public void staleWrongRoleAndChangedTermsCannotEditTheTask() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        long start = task.start(DATE).toEpochMilli(), end = task.end(DATE).toEpochMilli();
        TaskAction first = edit("edit-first", retitle(task, "Another title", null), DATE, start, "create-a");
        assertThrows(SecurityException.class, () -> engine.apply(first, false));
        assertTrue(engine.apply(first, true));
        TaskAction back = edit("edit-back", task, DATE, start + 1, first.id);
        assertTrue(engine.apply(back, true));
        TaskAction stale = edit("edit-stale", retitle(task, "Stale editor", null), DATE, start + 1, "create-a");
        assertThrows(IllegalStateException.class, () -> engine.requireEditable(stale, start + 1));
        assertThrows(SecurityException.class, () -> engine.apply(stale, true));
        TaskAction expired = edit("edit-expired", task, DATE, end, back.id);
        assertThrows(IllegalStateException.class, () -> engine.requireEditable(expired, end));
        assertThrows(SecurityException.class, () -> engine.apply(expired, true));
        TaskDefinition changedTerms = new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone,
                task.durationMillis + 60_000, task.weekdays, task.allowRefusal, task.failureTribute, null);
        TaskAction different = edit("changed-deadline", changedTerms, DATE, start + 2, back.id);
        assertThrows(SecurityException.class, () -> engine.apply(different, true));
        TaskAction forgedProof = new TaskAction("false-proof", task.id, SUBMIT, DATE, start + 3, "Done", "",
                Collections.emptyList(), null, "unseen-revision");
        assertThrows(SecurityException.class, () -> engine.apply(forgedProof, false));
        assertEquals(back.id, engine.occurrence(task.id, DATE, start + 2).revisionId);
        assertEquals(ACTIVE, engine.occurrence(task.id, DATE, start + 2).status);
    }

    @Test public void pricedSeriesRefusalDebitsOnlyTheSelectedOccurrenceOnEitherReplayOrder() throws Exception {
        TaskDefinition base = definition(true, true);
        TaskDefinition priced = new TaskDefinition(base.id, base.title, base.text, base.firstStart, base.zone,
                base.durationMillis, base.weekdays, true, true, null, 40, 17);
        LocalDate anchor = DATE.plusDays(1), next = anchor.plusDays(1);
        long start = priced.start(anchor).toEpochMilli();
        TaskAction changed = edit("new-wording", retitle(priced, "New wording", null), anchor, start - 60_000, "create-a");
        TaskAction refusal = action("series-refusal", priced, REFUSE_SERIES, anchor, start + 1, "");
        for (boolean editFirst : Arrays.asList(true, false)) {
            TaskEngine engine = engine(priced);
            assertTrue(engine.apply(editFirst ? changed : refusal, editFirst));
            assertTrue(engine.apply(editFirst ? refusal : changed, !editFirst));
            assertFalse(engine.apply(refusal, false));
            assertEquals(REFUSED, engine.occurrence(priced.id, next, start).status);
            assertTrue(engine.apply(action("later-sweep", priced, TIMEOUT, next, priced.end(next).toEpochMilli(), ""), false));
            engine.apply(action("cancel-refused", priced, CANCEL_ONCE, anchor, start + 2, ""), true);
            TaskEngine restored = replay(engine);
            assertEquals(1, restored.pointsRefusals().size());
            assertEquals(refusal.id, restored.pointsRefusals().get(0).id);
            assertEquals("Task", restored.occurrence(priced.id, anchor, start).task.title);
            assertEquals(17, restored.occurrence(priced.id, anchor, start).task.pointsRefusalCost);
            assertEquals(CANCELLED, restored.occurrence(priced.id, anchor, start).status);
        }
    }

    @Test public void freeTimeoutAndCancelledRefusalsDoNotCreateAPointsDebit() throws Exception {
        TaskDefinition free = definition(true, false);
        long start = free.start(DATE).toEpochMilli();
        TaskEngine freeEngine = engine(free);
        assertTrue(freeEngine.apply(action("free", free, REFUSE_ONCE, start), false));
        assertTrue(freeEngine.pointsRefusals().isEmpty());

        TaskDefinition priced = new TaskDefinition(free.id, free.title, free.text, free.firstStart, free.zone,
                free.durationMillis, free.weekdays, true, false, null, 0, 9);
        TaskEngine pricedEngine = engine(priced);
        long end = priced.end(DATE).toEpochMilli();
        TaskAction changeCost = edit("change-cost", free, DATE, start - 1, "create-a");
        assertThrows(SecurityException.class, () -> pricedEngine.apply(changeCost, true));
        assertTrue(pricedEngine.apply(action("timeout", priced, TIMEOUT, end), false));
        LocalDate next = DATE.plusDays(1);
        assertTrue(pricedEngine.apply(action("cancel", priced, CANCEL_ONCE, next, end + 1, ""), true));
        assertTrue(pricedEngine.apply(action("cancelled-refusal", priced, REFUSE_ONCE, next, end + 2, ""), false));
        assertTrue(replay(pricedEngine).pointsRefusals().isEmpty());
    }

    @Test public void reviewsStayWithTheirOwnSubmissionAcrossOccurrencesAndReplay() throws Exception {
        TaskDefinition task = definition(true, false);
        TaskEngine engine = engine(task);
        LocalDate next = DATE.plusDays(1);
        long firstStart = task.start(DATE).toEpochMilli(), nextStart = task.start(next).toEpochMilli();
        TaskAction first = action("proof-first", task, SUBMIT, DATE, firstStart, "");
        TaskAction second = action("proof-second", task, SUBMIT, next, nextStart, "");
        TaskAction denied = action("review-first", task, DENY, DATE, firstStart + 1, first.id);
        engine.apply(first, false);
        assertNull(engine.occurrence(task.id, DATE, firstStart).review);
        engine.apply(denied, true);
        engine.apply(second, false);
        assertNull(engine.occurrence(task.id, next, nextStart).review);
        TaskAction wrong = action("wrong-review", task, ACCEPT, next, nextStart + 1, first.id);
        assertThrows(IllegalStateException.class, () -> engine.apply(wrong, true));
        assertNull(engine.occurrence(task.id, next, nextStart).review);
        TaskAction approved = action("review-second", task, ACCEPT, next, nextStart + 2, second.id);
        engine.apply(approved, true);
        assertFalse(engine.apply(approved, true));
        TaskEngine restored = replay(engine);
        TaskEngine.Occurrence firstResult = restored.occurrence(task.id, DATE, firstStart);
        TaskEngine.Occurrence secondResult = restored.occurrence(task.id, next, nextStart);
        assertEquals(DENIED, firstResult.status);
        assertEquals(denied.id, firstResult.review.id);
        assertEquals(first.id, firstResult.review.submissionId);
        assertEquals(ACCEPTED, secondResult.status);
        assertEquals(approved.id, secondResult.review.id);
        assertEquals(second.id, secondResult.review.submissionId);
        assertEquals(1, restored.json().length());
        assertTrue(restored.json().has("actions"));
        assertEquals(RemoteProtocol.canonical(engine.json()), RemoteProtocol.canonical(restored.json()));
    }

    @Test public void pointsCreditsKeepOrdinaryApprovalsAcrossCancellationAndReplay() throws Exception {
        TaskDefinition base = definition(true, true);
        TaskDefinition paidTask = new TaskDefinition(base.id, base.title, base.text, base.firstStart, base.zone,
                base.durationMillis, base.weekdays, true, true, null, 25);
        TaskEngine engine = engine(paidTask);
        LocalDate second = DATE.plusDays(1);
        for (LocalDate day : Arrays.asList(DATE, second)) {
            long start = paidTask.start(day).toEpochMilli();
            TaskAction proof = action("proof-" + day, paidTask, OUTSIDE, day, start, "");
            TaskAction approval = action("approval-" + day, paidTask, ACCEPT, day, start + 1, proof.id);
            engine.apply(proof, false);
            assertTrue(engine.apply(approval, true));
            assertFalse(engine.apply(approval, true));
        }
        engine.apply(action("cancel-series", paidTask, CANCEL_SERIES, paidTask.end(second).toEpochMilli()), true);

        TaskEngine restored = replay(engine);
        assertEquals(2, restored.pointsApprovals().size());
        assertEquals(DATE, restored.pointsApprovals().get(0).date);
        assertEquals(second, restored.pointsApprovals().get(1).date);
        assertEquals(25, restored.definitions().get(0).pointsReward);
        assertEquals(CANCELLED, restored.occurrence(paidTask.id, DATE, 0).status);
        assertEquals(RemoteProtocol.canonical(create(base).json()), RemoteProtocol.canonical(create(paidTask).wireJson()));
        assertEquals(0, TaskAction.parse(create(paidTask).wireJson()).definition.pointsReward);
    }

    @Test public void pointsForgivenessPreservesFailureAndOnlyCompletesTheBoundOccurrence() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        LocalDate later = DATE.plusDays(1);
        long firstEnd = task.end(DATE).toEpochMilli(), laterStart = task.start(later).toEpochMilli();
        engine.apply(action("timed-out", task, TIMEOUT, firstEnd), false);
        TaskAction proof = action("proof", task, OUTSIDE, later, laterStart, "");
        TaskAction denied = action("deny", task, DENY, later, laterStart + 1, proof.id);
        engine.apply(proof, false);
        engine.apply(denied, true);
        String target = task.occurrenceId(later);

        assertTrue(engine.recordPointsForgiveness(target, "points-request", laterStart + 2, false, false));
        TaskEngine prepared = replay(engine);
        assertEquals(DENIED, prepared.occurrence(task.id, later, laterStart + 2).status);
        assertTrue(prepared.pointsForgivenessReserved(target));
        assertFalse(prepared.recordPointsForgiveness(task.id + ":invalid", "invalid-date", laterStart + 3, true, false));
        assertFalse(prepared.recordPointsForgiveness(target, "different-request", laterStart + 3, true, false));
        assertFalse(prepared.recordPointsForgiveness(task.occurrenceId(DATE), "points-request", laterStart + 3, true, false));
        assertTrue(prepared.recordPointsForgiveness(target, "points-request", laterStart + 3, true, false));

        TaskEngine restored = replay(prepared);
        TaskEngine.Occurrence forgiven = restored.occurrence(task.id, later, laterStart + 4);
        assertEquals(FORGIVEN, forgiven.status);
        assertEquals(denied.id, forgiven.review.id);
        assertEquals(laterStart + 1, forgiven.historyEnteredAt);
        assertEquals(laterStart + 3, forgiven.outcomeAt);
        assertEquals(TIMED_OUT, restored.occurrence(task.id, DATE, laterStart).status);
        assertTrue(restored.pointsForgivenessApplied(target, "points-request"));
        assertTrue(restored.pointsApprovals().isEmpty());
        assertEquals(1, TaskEngine.completedCount(restored.recorded(laterStart + 4)));
    }

    @Test public void preparedPointsForgivenessCanFinishAfterCancellationAndRestart() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        long end = task.end(DATE).toEpochMilli();
        String occurrenceId = task.occurrenceId(DATE);
        engine.apply(action("timeout", task, TIMEOUT, end), false);
        assertTrue(engine.recordPointsForgiveness(occurrenceId, "points-request", end + 1, false, false));
        engine.apply(action("cancel", task, CANCEL_ONCE, end + 2), true);
        TaskEngine restored = replay(engine);
        assertTrue(restored.recordPointsForgiveness(occurrenceId, "points-request", end + 3, true, false));
        assertTrue(replay(restored).pointsForgivenessApplied(occurrenceId, "points-request"));
        assertEquals(CANCELLED, restored.occurrence(task.id, DATE, end + 3).status);
    }

    @Test public void scheduleBoundariesRequireAnExplicitSubTimeout() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        long start = task.start(DATE).toEpochMilli();
        long end = task.end(DATE).toEpochMilli();
        assertEquals(SCHEDULED, engine.occurrence(task.id, DATE, start - 1).status);
        assertEquals(ACTIVE, engine.occurrence(task.id, DATE, start).status);
        assertEquals(ACTIVE, engine.occurrence(task.id, DATE, end + 86_400_000).status);
        TaskAction early = action("early", task, TIMEOUT, end - 1);
        assertThrows(IllegalStateException.class, () -> engine.apply(early, false));
        TaskAction timeout = action("timeout", task, TIMEOUT, end);
        assertThrows(SecurityException.class, () -> engine.apply(timeout, true));
        assertEquals(ACTIVE, engine.occurrence(task.id, DATE, end).status);
        assertTrue(engine.apply(timeout, false));
        assertEquals(TIMED_OUT, engine.occurrence(task.id, DATE, end).status);
        assertTrue(engine.occurrence(task.id, DATE, end).failed());
        assertFalse(engine.apply(TaskAction.parse(new JSONObject(timeout.json().toString())), false));
        assertEquals(TIMED_OUT, replay(engine).occurrence(task.id, DATE, end).status);
    }

    @Test public void proofAndOutsideRequireExplicitReviewOfTheExactPendingRequest() throws Exception {
        for (TaskAction.Kind request : Arrays.asList(SUBMIT, OUTSIDE)) {
            for (TaskAction.Kind review : Arrays.asList(ACCEPT, DENY)) {
                TaskDefinition task = definition(true, true);
                TaskEngine engine = engine(task);
                long start = task.start(DATE).toEpochMilli();
                TaskAction submission = action("request", task, request, start);
                assertTrue(engine.apply(submission, false));
                TaskEngine.Occurrence pending = engine.occurrence(task.id, DATE, start);
                assertEquals(PENDING, pending.status);
                assertFalse(pending.failed());
                assertEquals(submission.id, pending.submission.id);
                TaskAction wrongRequest = action("wrong-review", task, review, DATE, start + 1, "other-request");
                assertThrows(IllegalStateException.class, () -> engine.apply(wrongRequest, true));
                assertEquals(PENDING, engine.occurrence(task.id, DATE, start).status);
                TaskAction decision = action("review", task, review, DATE, start + 2, submission.id);
                assertTrue(engine.apply(decision, true));
                TaskEngine.Status expected = review == ACCEPT ? ACCEPTED : DENIED;
                assertEquals(expected, engine.occurrence(task.id, DATE, start).status);
                assertEquals(review == DENY, engine.occurrence(task.id, DATE, start).failed());
                assertFalse(engine.apply(TaskAction.parse(new JSONObject(decision.json().toString())), true));
                TaskAction opposite = action("second-review", task, review == ACCEPT ? DENY : ACCEPT,
                        DATE, start + 3, submission.id);
                assertThrows(IllegalStateException.class, () -> engine.apply(opposite, true));
                TaskEngine restored = replay(engine);
                assertEquals(expected, restored.occurrence(task.id, DATE, start).status);
                assertEquals(submission.id, restored.occurrence(task.id, DATE, start).submission.id);
            }
        }
    }

    @Test public void proofWithMediaIsPendingRatherThanAutomaticallyAccepted() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        long start = task.start(DATE).toEpochMilli();
        TaskAttachment photo = new TaskAttachment(String.join("", Collections.nCopies(64, "a")),
                "image/jpeg", 123);
        TaskAction proof = new TaskAction("photo-proof", task.id, SUBMIT, DATE, start, "", "",
                Collections.singletonList(photo), null);
        assertTrue(engine.apply(proof, false));
        TaskEngine.Occurrence result = replay(engine).occurrence(task.id, DATE, start);
        assertEquals(PENDING, result.status);
        assertEquals(1, result.submission.attachments.size());
        assertEquals(photo.hash, result.submission.attachments.get(0).hash);
    }

    @Test public void conflictingProofMetadataLeavesSeenActionsAndOccurrenceUnchanged() throws Exception {
        String hash = String.join("", Collections.nCopies(64, "a"));
        TaskAttachment assignment = new TaskAttachment(hash, "image/png", 100);
        for (TaskAttachment conflicting : Arrays.asList(new TaskAttachment(hash, "image/jpeg", 100),
                new TaskAttachment(hash, "image/png", 101))) {
            TaskDefinition base = definition(true, true);
            TaskDefinition task = new TaskDefinition(base.id, base.title, base.text, base.firstStart,
                    base.zone, base.durationMillis, base.weekdays, base.allowRefusal, base.failureTribute, assignment);
            TaskEngine engine = engine(task);
            long at = task.start(DATE).toEpochMilli();
            String before = RemoteProtocol.canonical(engine.json());
            TaskAction invalid = new TaskAction("proof", task.id, SUBMIT, DATE, at,
                    "", "", Collections.singletonList(conflicting), null);
            assertThrows(SecurityException.class, () -> engine.apply(invalid, false));
            assertEquals(before, RemoteProtocol.canonical(engine.json()));
            assertEquals(before, RemoteProtocol.canonical(replay(engine).json()));
            assertEquals(ACTIVE, engine.occurrence(task.id, DATE, at).status);
            assertNull(engine.occurrence(task.id, DATE, at).submission);
            TaskAction corrected = new TaskAction("proof", task.id, SUBMIT, DATE, at,
                    "", "", Collections.singletonList(assignment), null);
            assertTrue(engine.apply(corrected, false));
            assertEquals(PENDING, replay(engine).occurrence(task.id, DATE, at).status);
            assertFalse(engine.apply(corrected, false));
        }
    }

    @Test public void rejectedTransitionDoesNotReserveItsMediaMetadata() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        long start = task.start(DATE).toEpochMilli();
        String hash = String.join("", Collections.nCopies(64, "b"));
        String before = RemoteProtocol.canonical(engine.json());
        TaskAction early = new TaskAction("proof", task.id, SUBMIT, DATE, start - 1,
                "", "", Collections.singletonList(new TaskAttachment(hash, "image/png", 100)), null);
        assertThrows(IllegalStateException.class, () -> engine.apply(early, false));
        assertEquals(before, RemoteProtocol.canonical(engine.json()));
        TaskAction valid = new TaskAction("proof", task.id, SUBMIT, DATE, start,
                "", "", Collections.singletonList(new TaskAttachment(hash, "image/jpeg", 200)), null);
        assertTrue(engine.apply(valid, false));
        TaskEngine restored = replay(engine);
        assertEquals(PENDING, restored.occurrence(task.id, DATE, start).status);
        assertEquals("image/jpeg", restored.occurrence(task.id, DATE, start).submission.attachments.get(0).mime);
        assertEquals(200, restored.occurrence(task.id, DATE, start).submission.attachments.get(0).length);
    }

    @Test public void timelyOfflineRequestsRemainPendingAfterDeadlineAndReplay() throws Exception {
        for (TaskAction.Kind request : Arrays.asList(SUBMIT, OUTSIDE)) {
            TaskDefinition task = definition(true, true);
            TaskEngine engine = engine(task);
            long end = task.end(DATE).toEpochMilli();
            TaskAction proof = action("offline-proof", task, request, end - 1);
            assertTrue(engine.apply(TaskAction.parse(new JSONObject(proof.json().toString())), false));
            long later = end + 7 * 86_400_000L;
            assertEquals(PENDING, engine.occurrence(task.id, DATE, later).status);
            engine.apply(action("sweep", task, TIMEOUT, later), false);
            TaskEngine restored = replay(engine);
            assertEquals(PENDING, restored.occurrence(task.id, DATE, later).status);
            assertFalse(restored.occurrence(task.id, DATE, later).failed());
            assertEquals(proof.id, restored.occurrence(task.id, DATE, later).submission.id);
            restored.apply(action("accept-offline", task, ACCEPT, DATE, later + 1, proof.id), true);
            assertEquals(ACCEPTED, restored.occurrence(task.id, DATE, later).status);
        }
    }

    @Test public void completionBeforeStartAndAtOrAfterDeadlineIsRejected() throws Exception {
        for (TaskAction.Kind request : Arrays.asList(SUBMIT, OUTSIDE)) {
            TaskDefinition task = definition(true, true);
            TaskEngine engine = engine(task);
            for (long at : new long[] {task.start(DATE).toEpochMilli() - 1,
                    task.end(DATE).toEpochMilli(), task.end(DATE).toEpochMilli() + 1}) {
                TaskAction invalid = action("invalid-request", task, request, at);
                assertThrows(IllegalStateException.class, () -> engine.apply(invalid, false));
            }
            assertEquals(1, engine.json().getJSONArray("actions").length());
        }
    }

    @Test public void wrongWriterIsRejectedForEveryActionIncludingExactRetries() throws Exception {
        for (TaskAction.Kind kind : TaskAction.Kind.values()) {
            TaskDefinition task = definition(true, true);
            TaskEngine engine = engine(task);
            long at = task.start(DATE).toEpochMilli();
            TaskAction attempt = switch (kind) {
                case CREATE -> create(task);
                case EDIT -> edit("wrong-writer", task, DATE, at, "create-a");
                default -> action("wrong-writer", task, kind, DATE, at,
                        kind == ACCEPT || kind == DENY ? "request" : "");
            };
            String before = RemoteProtocol.canonical(engine.json());
            assertThrows(kind.name(), SecurityException.class,
                    () -> engine.apply(attempt, !attempt.domAction()));
            assertEquals(before, RemoteProtocol.canonical(engine.json()));
        }
    }

    @Test public void disabledRefusalRejectsBothScopesWithoutRecordingAnAction() throws Exception {
        TaskDefinition task = definition(false, true);
        TaskEngine engine = engine(task);
        for (TaskAction.Kind kind : Arrays.asList(REFUSE_ONCE, REFUSE_SERIES)) {
            TaskAction refusal = action("refusal", task, kind, task.start(DATE).toEpochMilli());
            assertThrows(SecurityException.class, () -> engine.apply(refusal, false));
        }
        assertEquals(1, engine.json().getJSONArray("actions").length());
        assertFalse(engine.seriesRefused(task.id));
        assertEquals(ACTIVE, engine.occurrence(task.id, DATE, task.start(DATE).toEpochMilli()).status);
    }

    @Test public void refusalOnceLeavesLaterOccurrencesActive() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        long at = task.start(DATE).toEpochMilli() - 1;
        engine.apply(action("refuse-once", task, REFUSE_ONCE, at), false);
        engine.apply(action("sweep", task, TIMEOUT, task.end(DATE).toEpochMilli()), false);
        TaskEngine restored = replay(engine);
        assertEquals(REFUSED, restored.occurrence(task.id, DATE, at).status);
        assertFalse(restored.occurrence(task.id, DATE, at).failed());
        assertFalse(restored.seriesRefused(task.id));
        LocalDate tomorrow = DATE.plusDays(1);
        assertEquals(ACTIVE, restored.occurrence(task.id, tomorrow,
                task.start(tomorrow).toEpochMilli()).status);
    }

    @Test public void refusalOfWholeSeriesSurvivesReplayAndPreventsFutureTimeouts() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        engine.apply(action("refuse-series", task, REFUSE_SERIES, task.start(DATE).toEpochMilli()), false);
        TaskEngine restored = replay(engine);
        assertTrue(restored.seriesRefused(task.id));
        for (LocalDate date : Arrays.asList(DATE, DATE.plusDays(1), DATE.plusMonths(6))) {
            long deadline = task.end(date).toEpochMilli();
            assertEquals(REFUSED, restored.occurrence(task.id, date, deadline).status);
            restored.apply(action("sweep-" + date, task, TIMEOUT, date, deadline, ""), false);
            assertEquals(REFUSED, restored.occurrence(task.id, date, deadline).status);
            assertFalse(restored.occurrence(task.id, date, deadline).failed());
            TaskAction proof = action("proof-" + date, task, SUBMIT, date,
                    task.start(date).toEpochMilli(), "");
            assertThrows(IllegalStateException.class, () -> restored.apply(proof, false));
        }
        TaskEngine again = replay(restored);
        assertTrue(again.seriesRefused(task.id));
        assertEquals(REFUSED, again.occurrence(task.id, DATE.plusYears(1),
                task.start(DATE.plusYears(1)).toEpochMilli()).status);
    }

    @Test public void seriesRefusalPreservesEarlierPendingWorkForExplicitReview() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        engine.apply(action("pending", task, SUBMIT, task.start(DATE).toEpochMilli()), false);
        LocalDate tomorrow = DATE.plusDays(1);
        long at = task.start(tomorrow).toEpochMilli();
        engine.apply(action("refuse-series", task, REFUSE_SERIES, tomorrow, at, ""), false);
        TaskEngine restored = replay(engine);
        assertEquals(PENDING, restored.occurrence(task.id, DATE, at).status);
        restored.apply(action("review", task, ACCEPT, DATE, at, "pending"), true);
        assertEquals(ACCEPTED, restored.occurrence(task.id, DATE, at).status);
        assertEquals(REFUSED, restored.occurrence(task.id, tomorrow.plusDays(1), at).status);
    }

    @Test public void offlineSeriesRefusalAndDomReviewCommuteForExistingPendingRequests() throws Exception {
        for (TaskAction.Kind request : Arrays.asList(SUBMIT, OUTSIDE)) {
            for (TaskAction.Kind decision : Arrays.asList(ACCEPT, DENY)) {
                for (boolean refusalFirst : new boolean[] {false, true}) {
                    TaskDefinition task = definition(true, true);
                    TaskEngine engine = engine(task);
                    long start = task.start(DATE).toEpochMilli();
                    engine.apply(action("pending", task, request, start), false);
                    LocalDate tomorrow = DATE.plusDays(1);
                    long nextStart = task.start(tomorrow).toEpochMilli();
                    TaskAction refusal = action("refuse-series", task, REFUSE_SERIES,
                            tomorrow, nextStart, "");
                    TaskAction review = action("dom-review", task, decision, DATE, nextStart, "pending");
                    engine.apply(refusalFirst ? refusal : review, !refusalFirst);
                    engine = replay(engine);
                    if (refusalFirst) {
                        assertEquals(PENDING, engine.occurrence(task.id, DATE, nextStart).status);
                        assertEquals("pending", engine.occurrence(task.id, DATE, nextStart).submission.id);
                    }
                    engine.apply(refusalFirst ? review : refusal, refusalFirst);
                    TaskEngine restored = replay(engine);
                    assertEquals(decision == ACCEPT ? ACCEPTED : DENIED,
                            restored.occurrence(task.id, DATE, nextStart).status);
                    assertEquals("pending", restored.occurrence(task.id, DATE, nextStart).submission.id);
                    assertTrue(restored.seriesRefused(task.id));
                    assertEquals(REFUSED, restored.occurrence(task.id, tomorrow, nextStart).status);
                    assertEquals(REFUSED, restored.occurrence(task.id, tomorrow.plusDays(1), nextStart).status);
                }
            }
        }
    }

    @Test public void timeoutAfterAnyRecordedNonactiveStateIsADurableIdempotentNoop() throws Exception {
        for (TaskEngine.Status status : Arrays.asList(PENDING, ACCEPTED, DENIED, TIMED_OUT, REFUSED, SKIPPED)) {
            TaskDefinition task = definition(true, true);
            TaskEngine engine = engine(task);
            long start = task.start(DATE).toEpochMilli();
            long end = task.end(DATE).toEpochMilli();
            if (status == REFUSED) {
                engine.apply(action("refusal", task, REFUSE_ONCE, start), false);
            } else if (status == TIMED_OUT) {
                engine.apply(action("original-timeout", task, TIMEOUT, end), false);
            } else if (status == SKIPPED) {
                engine.apply(action("skip-disabled", task, SKIP, end), false);
            } else {
                engine.apply(action("pending", task, SUBMIT, start), false);
                if (status != PENDING) engine.apply(action("review", task,
                        status == ACCEPTED ? ACCEPT : DENY, DATE, start + 1, "pending"), true);
            }
            int before = engine.json().getJSONArray("actions").length();
            TaskAction timeout = action("late-timeout", task, TIMEOUT, end + 1);
            assertTrue(engine.apply(timeout, false));
            assertEquals(status, engine.occurrence(task.id, DATE, end + 1).status);
            TaskEngine restored = replay(engine);
            assertEquals(before + 1, restored.json().getJSONArray("actions").length());
            assertEquals(status, restored.occurrence(task.id, DATE, end + 1).status);
            assertFalse(restored.apply(TaskAction.parse(new JSONObject(timeout.json().toString())), false));
            assertEquals(before + 1, restored.json().getJSONArray("actions").length());
            TaskAction conflict = action("late-timeout", task, TIMEOUT, end + 2);
            assertThrows(SecurityException.class, () -> restored.apply(conflict, false));
            assertEquals(status, restored.occurrence(task.id, DATE, end + 2).status);
            if (status == PENDING || status == ACCEPTED || status == DENIED)
                assertEquals("pending", restored.occurrence(task.id, DATE, end + 2).submission.id);
        }
    }

    @Test public void skippedDisabledOccurrenceSurvivesReplayWithoutFailureOrLaterTimeoutPenalty() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        long end = task.end(DATE).toEpochMilli();
        TaskAction early = action("skip-early", task, SKIP, end - 1);
        assertThrows(IllegalStateException.class, () -> engine.apply(early, false));
        TaskAction skip = action("skip-disabled", task, SKIP, end);
        assertFalse(skip.domAction());
        assertThrows(SecurityException.class, () -> engine.apply(skip, true));
        assertTrue(engine.apply(TaskAction.parse(new JSONObject(skip.json().toString())), false));
        TaskEngine restored = replay(engine);
        assertEquals(SKIPPED, restored.occurrence(task.id, DATE, end).status);
        assertFalse(restored.occurrence(task.id, DATE, end).failed());
        assertFalse(restored.occurrence(task.id, DATE, end).task.failureTribute
                && restored.occurrence(task.id, DATE, end).failed());
        assertFalse(restored.apply(TaskAction.parse(new JSONObject(skip.json().toString())), false));
        assertTrue(restored.apply(action("later-timeout", task, TIMEOUT, end + 86_400_000), false));
        TaskEngine afterTimeout = replay(restored);
        assertEquals(SKIPPED, afterTimeout.occurrence(task.id, DATE, end + 86_400_000).status);
        assertFalse(afterTimeout.occurrence(task.id, DATE, end + 86_400_000).failed());
        LocalDate next = DATE.plusDays(1);
        assertEquals(ACTIVE, afterTimeout.occurrence(task.id, next, task.start(next).toEpochMilli()).status);
        assertFalse(afterTimeout.seriesRefused(task.id));
    }

    @Test public void lateOrPendingRefusalCannotReplaceAnExistingOutcome() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        long start = task.start(DATE).toEpochMilli();
        long end = task.end(DATE).toEpochMilli();
        TaskAction late = action("late", task, REFUSE_SERIES, end);
        assertThrows(IllegalStateException.class, () -> engine.apply(late, false));
        engine.apply(action("proof", task, SUBMIT, start), false);
        TaskAction pending = action("pending-refusal", task, REFUSE_ONCE, start + 1);
        assertThrows(IllegalStateException.class, () -> engine.apply(pending, false));
        assertEquals(PENDING, engine.occurrence(task.id, DATE, end).status);
        assertFalse(engine.seriesRefused(task.id));
    }

    @Test public void exactRetryAfterReplayIsIdempotentButReusedIdentityCannotChangePayload() throws Exception {
        TaskDefinition task = definition(true, true);
        TaskEngine engine = engine(task);
        long at = task.start(DATE).toEpochMilli();
        TaskAction proof = action("proof", task, SUBMIT, at);
        engine.apply(proof, false);
        TaskEngine restored = replay(engine);
        String before = RemoteProtocol.canonical(restored.json());
        assertFalse(restored.apply(TaskAction.parse(new JSONObject(proof.json().toString())), false));
        assertEquals(before, RemoteProtocol.canonical(restored.json()));
        for (String field : Arrays.asList("text", "at", "date", "kind")) {
            JSONObject changed = new JSONObject(proof.json().toString());
            if (field.equals("text")) changed.put(field, "Different proof");
            if (field.equals("at")) changed.put(field, at + 1);
            if (field.equals("date")) changed.put(field, DATE.plusDays(1).toString());
            if (field.equals("kind")) { changed.put(field, OUTSIDE.name()); changed.put("text", ""); }
            TaskAction conflict = TaskAction.parse(changed);
            assertThrows(field, SecurityException.class, () -> restored.apply(conflict, false));
            assertEquals(before, RemoteProtocol.canonical(restored.json()));
        }
        TaskAction duplicateTask = new TaskAction("another-create", task.id, CREATE, null,
                at, "", "", Collections.emptyList(), task);
        assertThrows(SecurityException.class, () -> restored.apply(duplicateTask, true));
        assertEquals(before, RemoteProtocol.canonical(restored.json()));
    }

    @Test public void onlyDeniedAndTimeoutAreFailuresAndTributeStillRequiresTheFlag() throws Exception {
        for (boolean tribute : new boolean[] {false, true}) {
            for (TaskEngine.Status expected : TaskEngine.Status.values()) {
                TaskDefinition task = definition(true, tribute);
                TaskEngine engine = engine(task);
                long start = task.start(DATE).toEpochMilli();
                long now = expected == SCHEDULED ? start - 1 : start;
                if (expected == PENDING || expected == ACCEPTED || expected == DENIED) {
                    engine.apply(action("proof", task, SUBMIT, start), false);
                    if (expected != PENDING) engine.apply(action("review", task,
                            expected == ACCEPTED ? ACCEPT : DENY, DATE, start + 1, "proof"), true);
                } else if (expected == REFUSED) {
                    engine.apply(action("refused", task, REFUSE_ONCE, start), false);
                } else if (expected == TIMED_OUT || expected == FORGIVEN) {
                    long end = task.end(DATE).toEpochMilli();
                    engine.apply(action("timeout", task, TIMEOUT, end), false);
                    if (expected == FORGIVEN)
                        assertTrue(engine.recordPointsForgiveness(task.occurrenceId(DATE), "points-request", end + 1, true, true));
                } else if (expected == SKIPPED) {
                    engine.apply(action("skip-disabled", task, SKIP, task.end(DATE).toEpochMilli()), false);
                } else if (expected == CANCELLED) {
                    engine.apply(action("cancelled", task, CANCEL_ONCE, start), true);
                }
                TaskEngine.Occurrence occurrence = replay(engine).occurrence(task.id, DATE, now);
                boolean failed = expected == DENIED || expected == TIMED_OUT;
                assertEquals(expected, occurrence.status);
                assertEquals(failed, occurrence.failed());
                assertEquals(tribute && failed, occurrence.task.failureTribute && occurrence.failed());
            }
        }
    }

    @Test public void replayRejectsUnknownTasksBadReviewReferencesAndConflictingRetries() throws Exception {
        TaskDefinition task = definition(true, true);
        long at = task.start(DATE).toEpochMilli();
        JSONObject create = create(task).json();
        JSONObject submit = action("proof", task, SUBMIT, at).json();
        JSONObject wrongReview = action("review", task, ACCEPT, DATE, at + 1, "other-proof").json();
        JSONObject conflict = new JSONObject(submit.toString()).put("text", "changed");
        for (JSONArray actions : Arrays.asList(new JSONArray().put(submit),
                new JSONArray().put(create).put(submit).put(wrongReview),
                new JSONArray().put(create).put(submit).put(conflict))) {
            assertThrows(RuntimeException.class, () -> TaskEngine.parse(new JSONObject().put("actions", actions)));
        }
        TaskEngine replayed = TaskEngine.parse(new JSONObject().put("actions",
                new JSONArray().put(create).put(submit).put(new JSONObject(submit.toString()))));
        assertEquals(2, replayed.json().getJSONArray("actions").length());
        assertEquals(PENDING, replayed.occurrence(task.id, DATE, at).status);
    }
    @Test public void activeCountUsesCurrentProjectionAndDistinctOccurrenceIdentity() throws Exception {
        TaskEngine engine = new TaskEngine();
        java.util.List<TaskEngine.Occurrence> rows = new java.util.ArrayList<>();
        long at = definition(true, false).start(DATE).toEpochMilli() + 1000;
        for (String name : java.util.List.of("active", "pending", "accepted", "denied", "refused", "failed", "skipped", "cancelled", "scheduled")) {
            TaskDefinition base = definition(true, false);
            TaskDefinition task = new TaskDefinition(name, name, "", "scheduled".equals(name)
                    ? DATE.plusDays(1).atTime(9, 0) : base.firstStart, base.zone, base.durationMillis, base.weekdays, true, false, null);
            TaskAction first = new TaskAction("create-" + name, task.id, CREATE, null,
                    task.start(task.firstStart.toLocalDate()).toEpochMilli() - 1000, "", "", java.util.List.of(), task);
            assertTrue(engine.apply(first, true)); assertFalse(engine.apply(first, true));
            if (java.util.Set.of("pending", "accepted", "denied").contains(name)) {
                TaskAction request = action(name + "-proof", task, OUTSIDE, at);
                assertTrue(engine.apply(request, false));
                if (!"pending".equals(name)) engine.apply(action(name + "-review", task,
                        "accepted".equals(name) ? ACCEPT : DENY, DATE, at + 1, request.id), true);
            } else if ("refused".equals(name)) engine.apply(action(name + "-refusal", task, REFUSE_ONCE, at), false);
            else if ("failed".equals(name) || "skipped".equals(name)) engine.apply(action(name + "-expiry", task,
                    "failed".equals(name) ? TIMEOUT : SKIP, task.end(DATE).toEpochMilli()), false);
            else if ("cancelled".equals(name)) engine.apply(action(name + "-cancel", task, CANCEL_ONCE, at), true);
            rows.add(engine.occurrence(task.id, task.firstStart.toLocalDate(), at));
        }
        rows.add(rows.get(0));
        rows.add(rows.get(2)); // Duplicate accepted occurrence must not inflate Completed.
        assertEquals(1, TaskEngine.activeCount(rows));
        assertEquals(1, TaskEngine.completedCount(rows));
        TaskEngine restored = replay(engine);
        rows.clear();
        for (TaskDefinition task : restored.definitions()) rows.add(restored.occurrence(task.id, task.firstStart.toLocalDate(), at));
        assertEquals(1, TaskEngine.activeCount(rows));
        assertEquals(1, TaskEngine.completedCount(rows));
    }

    @Test public void completedCountTracksAcceptedRecurringOccurrencesAcrossReplayRefusalAndCancellation() throws Exception {
        TaskDefinition task = definition(true, false);
        TaskEngine engine = engine(task);
        assertEquals(0, TaskEngine.completedCount(engine.recorded(task.start(DATE).toEpochMilli())));
        int acceptedDays = 38;
        for (int day = 0; day <= acceptedDays; day++) {
            LocalDate date = DATE.plusDays(day);
            long at = task.start(date).toEpochMilli();
            TaskAction proof = action("proof-" + day, task, SUBMIT, date, at, "");
            assertTrue(engine.apply(proof, false));
            assertFalse(engine.apply(proof, false));
            if (day < acceptedDays) {
                TaskAction acceptance = action("accept-" + day, task, ACCEPT, date, at + 1, proof.id);
                assertTrue(engine.apply(acceptance, true));
                assertFalse(engine.apply(acceptance, true));
            }
        }
        LocalDate next = DATE.plusDays(acceptedDays + 1L);
        long now = task.start(next).toEpochMilli();
        assertEquals(acceptedDays, TaskEngine.completedCount(replay(engine).recorded(now)));
        engine.apply(action("refuse-future", task, REFUSE_SERIES, next, now, ""), false);
        assertEquals(acceptedDays, TaskEngine.completedCount(replay(engine).recorded(now)));
        engine.apply(action("accept-pending", task, ACCEPT, next.minusDays(1), now + 1, "proof-" + acceptedDays), true);
        assertEquals(acceptedDays + 1, TaskEngine.completedCount(replay(engine).recorded(now)));
        engine.apply(action("cancel-one", task, CANCEL_ONCE, DATE, now + 2, ""), true);
        assertEquals(acceptedDays, TaskEngine.completedCount(replay(engine).recorded(now)));
        engine.apply(action("cancel-series", task, CANCEL_SERIES, next, now + 3, ""), true);
        TaskEngine restored = replay(engine);
        List<TaskEngine.Occurrence> canonical = restored.recorded(now + 3);
        assertEquals(0, TaskEngine.completedCount(canonical));
        assertEquals(acceptedDays, TaskEngine.completedCount(canonical.stream().map(restored::historyOccurrence).toList()));
    }

    @Test public void occurrenceAndSeriesCancellationRetainAuditAndSurviveReplay() throws Exception {
        TaskDefinition task = definition(true, true); TaskEngine engine = engine(task);
        TaskAction one = action("cancel-one", task, CANCEL_ONCE, DATE, task.start(DATE).toEpochMilli() + 1, "");
        assertTrue(engine.apply(one, true)); assertFalse(engine.apply(one, true));
        assertEquals(CANCELLED, engine.occurrence(task.id, DATE, one.at).status);
        assertFalse(engine.occurrence(task.id, DATE, one.at).failed());
        LocalDate next = DATE.plusDays(1);
        assertEquals(ACTIVE, engine.occurrence(task.id, next, task.start(next).toEpochMilli()).status);
        assertTrue(engine.apply(action("cancel-series", task, CANCEL_SERIES, next, task.start(next).toEpochMilli(), ""), true));
        TaskEngine restored = replay(engine);
        assertTrue(restored.seriesCancelled(task.id));
        assertEquals(CANCELLED, restored.occurrence(task.id, next.plusDays(4), task.start(next.plusDays(4)).toEpochMilli()).status);
        assertEquals(3, restored.json().getJSONArray("actions").length());
    }

    @Test public void cancellationDominatesOfflineProofExpiryAndStaleReviewInEitherArrivalOrder() throws Exception {
        TaskDefinition task = definition(true, true); long at = task.start(DATE).toEpochMilli() + 1000;
        TaskAction proof = action("offline-proof", task, OUTSIDE, at);
        TaskAction cancel = action("dom-cancel", task, CANCEL_SERIES, at + 1);
        for (boolean proofFirst : new boolean[]{false, true}) {
            TaskEngine engine = engine(task);
            if (proofFirst) engine.apply(proof, false);
            engine.apply(cancel, true);
            if (!proofFirst) engine.apply(proof, false);
            engine.apply(action("offline-timeout", task, TIMEOUT, task.end(DATE).toEpochMilli()), false);
            engine.apply(action("stale-review", task, DENY, DATE, at + 2, proof.id), true);
            TaskEngine restored = replay(engine); TaskEngine.Occurrence row = restored.occurrence(task.id, DATE, at + 3);
            assertEquals(CANCELLED, row.status); assertNull(row.submission); assertFalse(row.failed());
            assertEquals(0, TaskEngine.activeCount(java.util.List.of(row)));
            assertEquals(5, restored.json().getJSONArray("actions").length());
        }
    }

    @Test public void cancellationRequiresDomAndConflictingRetryCannotRewriteIt() throws Exception {
        TaskDefinition task = definition(true, false); TaskEngine engine = engine(task);
        TaskAction cancel = action("cancel", task, CANCEL_ONCE, task.start(DATE).toEpochMilli() + 1);
        assertThrows(SecurityException.class, () -> engine.apply(cancel, false));
        assertTrue(engine.apply(cancel, true)); assertFalse(engine.apply(cancel, true));
        assertThrows(SecurityException.class, () -> engine.apply(action("cancel", task, CANCEL_ONCE, cancel.at + 1), true));
        assertEquals(CANCELLED, replay(engine).occurrence(task.id, DATE, cancel.at).status);
    }

    @Test public void historyUsesTheFirstEffectiveOutcomeNotRetriesSweepsOrLaterCancellation() throws Exception {
        for (TaskAction.Kind kind : Arrays.asList(ACCEPT, DENY, REFUSE_ONCE, REFUSE_SERIES,
                TIMEOUT, SKIP, CANCEL_ONCE, CANCEL_SERIES)) {
            TaskDefinition task = definition(true, false);
            TaskEngine engine = engine(task);
            long start = task.start(DATE).toEpochMilli(), end = task.end(DATE).toEpochMilli();
            assertEquals(0, engine.occurrence(task.id, DATE, end + 1000).historyEnteredAt);
            boolean review = kind == ACCEPT || kind == DENY;
            if (review) {
                engine.apply(action("proof", task, OUTSIDE, start), false);
                engine.apply(action("ignored-pending-timeout", task, TIMEOUT, end + 50), false);
                assertEquals(0, engine.occurrence(task.id, DATE, end + 1000).historyEnteredAt);
            }
            long entered = kind == TIMEOUT || kind == SKIP ? end + 100 : start + 100;
            TaskAction outcome = action("outcome", task, kind, DATE, entered, review ? "proof" : "");
            engine.apply(outcome, outcome.domAction());
            assertFalse(engine.apply(outcome, outcome.domAction()));
            engine.apply(action("ignored-timeout", task, TIMEOUT, end + 200), false);
            TaskEngine.Occurrence original = replay(engine).occurrence(task.id, DATE, end + 1000);
            assertEquals(kind.name(), entered, original.historyEnteredAt);
            assertEquals(kind.name(), entered, original.outcomeAt);
            // Cancellation may change the outcome, but a backdated action must not rewrite its first entry.
            engine.apply(action("cancel-after-outcome", task, CANCEL_ONCE, start + 1), true);
            engine.apply(action("ignored-offline-proof", task, OUTSIDE, start + 2), false);
            TaskEngine.Occurrence restored = replay(engine).occurrence(task.id, DATE, end + 1000);
            assertEquals(CANCELLED, restored.status);
            assertEquals(entered, restored.historyEnteredAt);
            assertEquals(outcome.cancellation() ? entered : start + 1, restored.outcomeAt);
            assertNull(restored.submission);
            assertEquals(1, engine.json().length());
        }
    }

    @Test public void historyOrderIgnoresScheduleRequestCreationAndIndependentLedgerArrivalOrder() throws Exception {
        long start = definition(true, false).start(DATE).toEpochMilli();
        for (boolean reverse : new boolean[]{false, true}) {
            TaskEngine engine = new TaskEngine();
            java.util.List<String> names = new java.util.ArrayList<>(Arrays.asList("a-tie", "b-tie", "old-schedule"));
            if (reverse) Collections.reverse(names);
            for (String name : names) {
                boolean older = name.equals("old-schedule");
                TaskDefinition task = new TaskDefinition(name, name, "", DATE.atTime(older ? 8 : 9, 0),
                        ZoneId.of("Europe/Berlin"), 86_400_000, Collections.emptySet(), true, false, null);
                engine.apply(new TaskAction("create-" + name, task.id, CREATE, null,
                        start + (older ? 500 : 1000), "", "", Collections.emptyList(), task), true);
                if (older) {
                    engine.apply(action("proof", task, SUBMIT, start - 1000), false);
                    engine.apply(action("review", task, ACCEPT, DATE, start + 3000, "proof"), true);
                } else engine.apply(action("cancel-" + name, task, CANCEL_ONCE, start + 2000), true);
            }
            TaskEngine restored = replay(engine);
            java.util.List<TaskEngine.Occurrence> rows = restored.recorded(start + 20_000);
            rows.sort(TaskEngine.LIST_ORDER);
            assertEquals(Arrays.asList("old-schedule", "a-tie", "b-tie"), Arrays.asList(
                    rows.get(0).task.id, rows.get(1).task.id, rows.get(2).task.id));
            assertEquals(start - 1000, rows.get(0).submission.at);
            assertEquals(start + 3000, rows.get(0).historyEnteredAt);
        }
    }

    @Test public void seriesCancellationArchivesRecordedPendingWorkWithoutMovingFinishedEntries() throws Exception {
        TaskDefinition task = definition(true, false);
        TaskEngine engine = engine(task);
        long start = task.start(DATE).toEpochMilli();
        LocalDate pending = DATE.plusDays(1), cancelDate = DATE.plusDays(2);
        engine.apply(action("finished-proof", task, OUTSIDE, start), false);
        engine.apply(action("finished-review", task, ACCEPT, DATE, start + 10, "finished-proof"), true);
        engine.apply(action("pending-proof", task, SUBMIT, pending, task.start(pending).toEpochMilli(), ""), false);
        long cancelled = task.start(cancelDate).toEpochMilli();
        engine.apply(action("cancel-series", task, CANCEL_SERIES, cancelDate, cancelled, ""), true);
        engine.apply(action("repeat-series", task, CANCEL_SERIES, cancelDate, cancelled + 100, ""), true);
        TaskEngine restored = replay(engine);
        assertEquals(3, restored.recorded(cancelled + 1000).size());
        assertEquals(start + 10, restored.occurrence(task.id, DATE, cancelled).historyEnteredAt);
        TaskEngine.Occurrence finished = restored.historyOccurrence(restored.occurrence(task.id, DATE, cancelled));
        assertEquals(ACCEPTED, finished.status);
        assertEquals(start + 10, finished.outcomeAt);
        assertEquals("finished-proof", finished.submission.id);
        assertEquals("finished-review", finished.review.id);
        for (LocalDate date : Arrays.asList(pending, cancelDate)) {
            TaskEngine.Occurrence row = restored.occurrence(task.id, date, cancelled);
            assertEquals(CANCELLED, row.status);
            assertEquals(cancelled, row.historyEnteredAt);
            assertEquals(cancelled, row.outcomeAt);
            assertNull(row.submission);
            assertSame(row, restored.historyOccurrence(row));
        }
        // A suppressed future date has no History card until an action actually records that date.
        LocalDate unrecorded = cancelDate.plusDays(1);
        assertEquals(0, restored.occurrence(task.id, unrecorded, cancelled).historyEnteredAt);
        restored.apply(action("record-another-date", task, CANCEL_ONCE, unrecorded, cancelled + 200, ""), true);
        assertEquals(cancelled + 200, replay(restored).occurrence(task.id, unrecorded, cancelled).historyEnteredAt);
    }

    @Test public void seriesCancellationPreservesEarlierOutcomesAndTheSelectedApprovedDateInHistory() throws Exception {
        TaskDefinition base = definition(true, true);
        TaskDefinition task = new TaskDefinition(base.id, base.title, base.text, base.firstStart, base.zone,
                base.durationMillis, base.weekdays, base.allowRefusal, base.failureTribute, null, 25);
        TaskEngine engine = engine(task);
        TaskAction.Kind[] outcomes = {DENY, TIMEOUT, SKIP, REFUSE_ONCE, ACCEPT, ACCEPT};
        TaskEngine.Status[] displayed = {DENIED, TIMED_OUT, SKIPPED, REFUSED, CANCELLED, ACCEPTED};
        TaskAction[] recorded = new TaskAction[outcomes.length];
        LocalDate cancelledDate = DATE.plusDays(outcomes.length - 1);
        TaskAttachment attachment = new TaskAttachment("a".repeat(64), "image/png", 100);
        TaskDefinition revised = retitle(task, "Last revision", null);
        String revisionId = "last-revision";
        for (int i = 0; i < outcomes.length; i++) {
            LocalDate date = DATE.plusDays(i);
            long start = task.start(date).toEpochMilli();
            long outcomeAt = outcomes[i] == TIMEOUT || outcomes[i] == SKIP ? task.end(date).toEpochMilli() : start + 10;
            boolean reviewed = outcomes[i] == DENY || outcomes[i] == ACCEPT;
            if (date.equals(cancelledDate)) engine.apply(edit(revisionId, revised, date, start - 1, "create-a"), true);
            if (reviewed) engine.apply(new TaskAction("proof-" + i, task.id, SUBMIT, date, start, "Done", "",
                    Collections.singletonList(attachment), null, date.equals(cancelledDate) ? revisionId : ""), false);
            recorded[i] = action("outcome-" + i, task, outcomes[i], date, outcomeAt, reviewed ? "proof-" + i : "");
            engine.apply(recorded[i], recorded[i].domAction());
        }
        long cancelled = recorded[recorded.length - 1].at + 100;
        LocalDate explicitlyCancelled = cancelledDate.minusDays(1);
        engine.apply(action("cancel-once", task, CANCEL_ONCE, explicitlyCancelled, cancelled - 1, ""), true);
        engine.apply(action("cancel-series", task, CANCEL_SERIES, cancelledDate, cancelled, ""), true);
        engine.apply(action("repeat-cancel-series", task, CANCEL_SERIES, DATE, cancelled + 100, ""), true);
        engine.apply(action("late-cancel-once", task, CANCEL_ONCE, cancelledDate, cancelled + 200, ""), true);

        TaskEngine restored = replay(engine);
        assertEquals(0, TaskEngine.completedCount(restored.recorded(cancelled)));
        assertEquals(2, restored.pointsApprovals().size());
        assertTrue(restored.recorded(cancelled).stream().noneMatch(TaskEngine.Occurrence::failed));
        for (int i = 0; i < outcomes.length; i++) {
            TaskAction original = recorded[i];
            TaskEngine.Occurrence canonical = restored.occurrence(task.id, original.date, cancelled);
            assertEquals(CANCELLED, canonical.status);
            assertFalse(canonical.canEdit(cancelled));
            assertNull(canonical.submission);
            TaskEngine.Occurrence history = restored.historyOccurrence(canonical);
            assertEquals(displayed[i], history.status);
            assertEquals(original.at, history.historyEnteredAt);
            assertEquals(original.date.equals(explicitlyCancelled) ? cancelled - 1 : original.at, history.outcomeAt);
            if (history.status == ACCEPTED || history.status == DENIED) {
                assertEquals(original.id, history.review.id);
                assertEquals(original.submissionId, history.submission.id);
                assertEquals(attachment.hash, history.submission.attachments.get(0).hash);
            } else assertNull(history.submission);
            if (original.date.equals(cancelledDate)) {
                assertEquals(revisionId, history.revisionId);
                assertEquals(revised.title, history.task.title);
            }
        }
        TaskEngine.Occurrence future = restored.occurrence(task.id, cancelledDate.plusDays(1), cancelled);
        assertSame(future, restored.historyOccurrence(future));
        assertEquals(0L, future.historyEnteredAt);
    }

    @Test public void seriesHistoryRetainsOnlyForgivenessAlreadyAppliedAtCancellation() throws Exception {
        TaskDefinition task = definition(true, true);
        long end = task.end(DATE).toEpochMilli();
        for (boolean appliedBeforeCancellation : new boolean[]{true, false}) {
            TaskEngine engine = engine(task);
            engine.apply(action("timeout", task, TIMEOUT, end), false);
            assertTrue(engine.recordPointsForgiveness(task.occurrenceId(DATE), "request", end + 1, false, false));
            if (appliedBeforeCancellation)
                assertTrue(engine.recordPointsForgiveness(task.occurrenceId(DATE), "request", end + 2, true, false));
            engine.apply(action("cancel-series", task, CANCEL_SERIES, end + 3), true);
            if (!appliedBeforeCancellation)
                assertTrue(engine.recordPointsForgiveness(task.occurrenceId(DATE), "request", end + 4, true, false));
            TaskEngine restored = replay(engine);
            TaskEngine.Occurrence canonical = restored.occurrence(task.id, DATE, end + 5);
            assertEquals(CANCELLED, canonical.status);
            TaskEngine.Occurrence history = restored.historyOccurrence(canonical);
            assertEquals(appliedBeforeCancellation ? FORGIVEN : TIMED_OUT, history.status);
            assertEquals(appliedBeforeCancellation ? end + 2 : end, history.outcomeAt);
        }
    }

    @Test public void seriesRefusalLeavesPendingWorkOutOfHistoryUntilItsOwnReview() throws Exception {
        TaskDefinition task = definition(true, false);
        TaskEngine engine = engine(task);
        long start = task.start(DATE).toEpochMilli();
        LocalDate next = DATE.plusDays(1);
        long refused = task.start(next).toEpochMilli();
        engine.apply(action("pending-proof", task, SUBMIT, start), false);
        engine.apply(action("refuse-series", task, REFUSE_SERIES, next, refused, ""), false);
        engine = replay(engine);
        assertEquals(PENDING, engine.occurrence(task.id, DATE, refused).status);
        assertEquals(0, engine.occurrence(task.id, DATE, refused).historyEnteredAt);
        assertEquals(refused, engine.occurrence(task.id, next, refused).historyEnteredAt);
        engine.apply(action("review-pending", task, DENY, DATE, refused + 1000, "pending-proof"), true);
        TaskEngine restored = replay(engine);
        java.util.List<TaskEngine.Occurrence> rows = restored.recorded(refused + 2000);
        rows.sort(TaskEngine.LIST_ORDER);
        assertEquals(DATE, rows.get(0).date);
        assertEquals(refused + 1000, rows.get(0).historyEnteredAt);
        assertEquals(start, rows.get(0).submission.at);
        assertEquals(next, rows.get(1).date);
        assertEquals(2, rows.size());
    }

    @Test public void ignoredReviewAfterCancellationDoesNotInventAnEarlierHistoryEntry() throws Exception {
        TaskDefinition task = definition(true, false);
        TaskEngine engine = engine(task);
        long start = task.start(DATE).toEpochMilli();
        engine.apply(action("cancel", task, CANCEL_ONCE, start + 100), true);
        engine.apply(action("late-proof", task, OUTSIDE, start), false);
        engine.apply(action("late-review", task, ACCEPT, DATE, start + 10, "late-proof"), true);
        TaskEngine.Occurrence row = replay(engine).occurrence(task.id, DATE, start + 1000);
        assertEquals(start + 100, row.historyEnteredAt);
        assertNull(row.submission);
        assertNull(row.review);
    }

    @Test public void offlineReviewCancellationRaceRetainsEachLedgersActualFirstHistoryTransition() throws Exception {
        TaskDefinition task = definition(true, false);
        long start = task.start(DATE).toEpochMilli();
        TaskAction proof = action("proof", task, OUTSIDE, start);
        TaskAction review = action("review", task, ACCEPT, DATE, start + 10, proof.id);
        TaskAction cancel = action("cancel", task, CANCEL_SERIES, start + 100);
        for (boolean reviewFirst : new boolean[]{false, true}) {
            TaskEngine engine = engine(task);
            engine.apply(proof, false);
            engine.apply(reviewFirst ? review : cancel, true);
            engine.apply(reviewFirst ? cancel : review, true);
            TaskEngine restored = replay(engine);
            TaskEngine.Occurrence row = restored.occurrence(task.id, DATE, start + 1000);
            assertEquals(CANCELLED, row.status);
            assertNull(row.submission);
            assertEquals(reviewFirst ? review.at : cancel.at, row.historyEnteredAt);
            assertEquals(cancel.at, row.outcomeAt);
            TaskEngine.Occurrence history = restored.historyOccurrence(row);
            assertEquals(reviewFirst ? ACCEPTED : CANCELLED, history.status);
            assertEquals(reviewFirst ? review.at : cancel.at, history.outcomeAt);
            if (reviewFirst) assertEquals(proof.id, history.submission.id);
            else assertNull(history.submission);
            assertEquals(RemoteProtocol.canonical(engine.json()), RemoteProtocol.canonical(restored.json()));
        }
    }

}
