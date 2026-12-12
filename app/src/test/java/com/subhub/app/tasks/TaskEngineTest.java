package com.subhub.app.tasks;

import com.subhub.app.remote.RemoteProtocol;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.time.DayOfWeek;
import java.time.Instant;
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
                task.pointsReward, task.pointsRefusalCost, task.autoApprove);
    }

    private static TaskAction edit(String id, TaskDefinition replacement, LocalDate date, long at, String preceding) {
        return new TaskAction(id, replacement.id, EDIT, date, at, "", "", Collections.emptyList(), replacement, preceding);
    }

    private static TaskAction revision(String id, TaskDefinition replacement, LocalDate date, long at, String preceding) {
        return new TaskAction(id, replacement.id, REVISE, date, at, "", "", Collections.emptyList(), replacement, preceding);
    }

    private static TaskDefinition terms(TaskDefinition task, LocalDate date, int hour,
            long duration, java.util.Set<DayOfWeek> weekdays, int reward, boolean autoApprove) {
        return new TaskDefinition(task.id, task.title, task.text, date.atTime(hour, 0), task.zone,
                duration, weekdays, task.allowRefusal, task.failureTribute, task.attachment,
                reward, task.pointsRefusalCost, autoApprove);
    }

    private static TaskDefinition lateTerms(boolean enabled) {
        TaskDefinition task = definition(true, true);
        return new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone,
                task.durationMillis, task.weekdays, task.allowRefusal, task.failureTribute, null, 12, 0, true, enabled);
    }

    @Test public void proofAndOutsideRequestsCloseAtTheExclusiveMidnightCutoff() throws Exception {
        TaskDefinition task = lateTerms(true);
        long due = task.end(DATE).toEpochMilli();
        long midnight = DATE.plusDays(1).atStartOfDay(task.zone).toInstant().toEpochMilli();
        assertEquals(midnight, task.lateSubmissionCutoff(DATE).toEpochMilli());
        for (TaskAction.Kind kind : List.of(SUBMIT, OUTSIDE)) {
            TaskEngine engine = engine(task);
            assertFalse(engine.occurrence(task.id, DATE, due - 1).lateSubmissionOpen(due - 1));
            assertTrue(engine.occurrence(task.id, DATE, due).lateSubmissionOpen(due));
            TaskAction timeout = action("expired", task, TIMEOUT, due);
            assertTrue(engine.apply(timeout, false));
            assertTrue(engine.occurrence(task.id, DATE, midnight - 1).lateSubmissionOpen(midnight - 1));
            TaskEngine.Occurrence closed = engine.occurrence(task.id, DATE, midnight);
            assertFalse(closed.lateSubmissionOpen(midnight));
            assertFalse(closed.canSubmit(midnight));
            assertThrows(IllegalStateException.class,
                    () -> engine.apply(action("after-cutoff", task, kind, midnight), false));
            assertEquals(TIMED_OUT, engine.occurrence(task.id, DATE, midnight).status);

            TaskAction proof = action("last-moment", task, kind, midnight - 1);
            assertTrue(engine.apply(proof, false));
            assertFalse(engine.apply(proof, false));
            assertTrue(engine.occurrence(task.id, DATE, midnight).lateSubmission());
            assertTrue(engine.apply(action("review-next-day", task, ACCEPT, DATE, midnight + 1, proof.id), true));
            TaskEngine restored = replay(engine);
            TaskEngine.Occurrence accepted = restored.occurrence(task.id, DATE, midnight + 1);
            assertEquals(ACCEPTED, accepted.status);
            assertTrue(restored.shouldAssessFailure(accepted, timeout, due + 1));
            assertTrue(restored.pointsApprovals().isEmpty());
        }
    }

    @Test public void overnightTaskUsesTheDeadlineDayInItsSavedZoneAcrossTheDstGap() throws Exception {
        LocalDate scheduled = LocalDate.of(2026, 3, 28);
        TaskDefinition task = new TaskDefinition("overnight", "Task", "", scheduled.atTime(23, 0),
                ZoneId.of("Europe/Berlin"), 4 * 3_600_000L, Collections.emptySet(), false, false,
                null, 0, 0, false, true);
        Instant deadline = Instant.parse("2026-03-29T02:00:00Z");
        Instant cutoff = Instant.parse("2026-03-29T22:00:00Z");
        assertEquals(deadline, task.end(scheduled));
        assertEquals(cutoff, task.lateSubmissionCutoff(scheduled));
        TaskEngine engine = new TaskEngine();
        assertTrue(engine.apply(new TaskAction("create-overnight", task.id, CREATE, null,
                task.start(scheduled).toEpochMilli() - 1, "", "", List.of(), task), true));
        long timely = deadline.toEpochMilli() - 1;
        TaskEngine.Occurrence open = engine.occurrence(task.id, scheduled, timely);
        assertTrue(open.canSubmit(timely));
        assertFalse(open.lateSubmissionOpen(timely));
        assertTrue(open.lateSubmissionOpen(cutoff.toEpochMilli() - 1));
        assertFalse(open.canSubmit(cutoff.toEpochMilli()));
    }

    @Test public void lateProofAfterTimeoutRetainsFailureAndNeverCreditsEitherVerdict() throws Exception {
        TaskDefinition task = lateTerms(true);
        long due = task.end(DATE).toEpochMilli();
        for (TaskAction.Kind verdict : List.of(ACCEPT, DENY)) {
            TaskEngine engine = engine(task);
            TaskAction timeout = action("expired", task, TIMEOUT, due);
            engine.apply(timeout, false);
            assertTrue(engine.occurrence(task.id, DATE, due).canSubmit(due));
            TaskAction proof = action("late-proof", task, SUBMIT, due + 1);
            engine.requireCompletionPolicy(proof, due + 1, true); // A later resume does not close an eligible miss.
            assertTrue(engine.apply(proof, false));
            assertFalse(engine.apply(proof, false));
            TaskEngine.Occurrence pending = engine.occurrence(task.id, DATE, due + 1);
            assertTrue(pending.lateSubmission());
            assertEquals(PENDING, pending.status);
            assertEquals(0, pending.outcomeAt);
            assertTrue(engine.canAutoApprove(pending));
            assertTrue(engine.shouldAssessFailure(pending, timeout, due + 1));

            TaskAction review = action("review", task, verdict, DATE, due + 2, proof.id);
            assertTrue(engine.apply(review, true));
            assertFalse(engine.apply(review, true));
            TaskEngine restored = replay(engine);
            TaskEngine.Occurrence finished = restored.occurrence(task.id, DATE, due + 90_000);
            assertEquals(verdict == ACCEPT ? ACCEPTED : DENIED, finished.status);
            assertTrue(finished.lateSubmission());
            assertFalse(finished.canSubmit(due + 3));
            assertEquals(due, finished.historyEnteredAt);
            assertEquals(review.at, finished.outcomeAt);
            assertTrue(restored.shouldAssessFailure(finished, timeout, due + 3));
            assertTrue(restored.pointsApprovals().isEmpty());
            assertThrows(IllegalStateException.class,
                    () -> restored.apply(action("second-proof", task, SUBMIT, due + 3), false));
        }
    }

    @Test public void proofBeforeSweepCreatesSameDeadlineFailureAndUsesItsRecordedTime() throws Exception {
        TaskDefinition task = lateTerms(true);
        long due = task.end(DATE).toEpochMilli();
        TaskEngine engine = engine(task);
        TaskAction proof = action("proof-first", task, SUBMIT, due);
        assertThrows(IllegalStateException.class, () -> engine.requireCompletionPolicy(proof, due, true));
        assertThrows(SecurityException.class, () -> engine.requireCompletionPolicy(proof, due - 1, false));
        engine.requireCompletionPolicy(proof, due - 1, true);
        engine.apply(proof, false);
        TaskAction timeout = action("sweep-after-proof", task, TIMEOUT, due + 1);
        engine.apply(timeout, false);
        assertFalse(engine.apply(timeout, false));
        TaskEngine.Occurrence pending = replay(engine).occurrence(task.id, DATE, due + 1);
        assertEquals(PENDING, pending.status);
        assertEquals(due, pending.historyEnteredAt);
        assertTrue(pending.lateSubmission());
        assertTrue(engine.shouldAssessFailure(pending, proof, due + 1));

        engine.apply(action("accepted-proof-first", task, ACCEPT, DATE, due + 2, proof.id), true);
        TaskEngine restored = replay(engine);
        TaskEngine.Occurrence accepted = restored.occurrence(task.id, DATE, due + 99_000);
        assertEquals(ACCEPTED, accepted.status);
        assertTrue(accepted.lateSubmission());
        assertTrue(restored.shouldAssessFailure(accepted, proof, due + 1));
        assertEquals(List.of(), restored.pointsApprovals());
    }

    @Test public void timelyProofUsesTheSameCreditAndDenialRulesEvenWhenReviewedLate() throws Exception {
        TaskDefinition task = lateTerms(true);
        long due = task.end(DATE).toEpochMilli();
        for (TaskAction.Kind verdict : List.of(ACCEPT, DENY)) {
            TaskEngine engine = engine(task);
            TaskAction proof = action("timely", task, SUBMIT, due - 1);
            engine.apply(proof, false);
            engine.apply(action("ignored-sweep", task, TIMEOUT, due), false);
            TaskAction review = action("review-timely", task, verdict, DATE, due + 1, proof.id);
            engine.apply(review, true);
            TaskEngine restored = replay(engine);
            TaskEngine.Occurrence finished = restored.occurrence(task.id, DATE, due + 2);
            assertFalse(finished.lateSubmission());
            assertEquals(verdict == ACCEPT ? 1 : 0, restored.pointsApprovals().size());
            assertEquals(verdict == DENY, restored.shouldAssessFailure(finished, review, due));
            assertFalse(restored.shouldAssessFailure(finished, review, due + 1));
        }
    }

    @Test public void latePermissionCannotReopenLegacySkippedCancelledOrForgivenessReservedOccurrences() throws Exception {
        TaskDefinition legacy = lateTerms(false);
        long due = legacy.end(DATE).toEpochMilli();
        TaskEngine old = replay(engine(legacy));
        assertFalse(old.hasTermsAllowingLateSubmission());
        assertFalse(legacy.json().has("allowLateSubmission"));
        assertThrows(IllegalStateException.class, () -> old.apply(action("no-late", legacy, SUBMIT, due), false));

        TaskDefinition task = lateTerms(true);
        for (TaskAction.Kind terminal : List.of(SKIP, CANCEL_ONCE, REFUSE_ONCE)) {
            TaskEngine engine = engine(task);
            engine.apply(action("closed", task, terminal, terminal == REFUSE_ONCE ? due - 1 : due), terminal == CANCEL_ONCE);
            assertFalse(engine.occurrence(task.id, DATE, due).canSubmit(due));
            TaskAction proof = action("late-closed", task, SUBMIT, due + 1);
            if (terminal == CANCEL_ONCE) {
                engine.apply(proof, false); // Acknowledged, without reopening a cancelled occurrence.
                assertEquals(CANCELLED, engine.occurrence(task.id, DATE, due + 1).status);
            } else assertThrows(IllegalStateException.class, () -> engine.apply(proof, false));
        }

        TaskEngine reserved = engine(task);
        TaskAction timeout = action("timed-out-reserved", task, TIMEOUT, due);
        reserved.apply(timeout, false);
        assertTrue(reserved.recordPointsForgiveness(task.occurrenceId(DATE), "forgiveness", due, false, false));
        TaskEngine restored = replay(reserved);
        TaskEngine.Occurrence occurrence = restored.occurrence(task.id, DATE, due);
        assertFalse(occurrence.canSubmit(due));
        assertFalse(restored.shouldAssessFailure(occurrence, timeout, 0));
        assertThrows(IllegalStateException.class, () -> restored.apply(action("late-reserved", task, SUBMIT, due), false));
    }

    @Test public void lateWireOptInStaysWithThePinnedOccurrenceAfterScheduleChanges() throws Exception {
        TaskDefinition task = lateTerms(true);
        TaskDefinition next = lateTerms(false);
        long due = task.end(DATE).toEpochMilli();
        TaskEngine engine = engine(TaskDefinition.parse(task.json()));
        assertTrue(create(task).wireJson().getJSONObject("definition").getBoolean("allowLateSubmission"));
        assertFalse(create(task).wireJson().getJSONObject("definition").has("autoApprove"));
        assertThrows(RuntimeException.class, () -> TaskDefinition.parse(task.json().put("allowLateSubmission", "true")));
        engine.apply(revision("disable-late-tomorrow", next, DATE.plusDays(1), due, "create-a"), true);
        engine.apply(action("missed-today", task, TIMEOUT, due), false);
        TaskAction outside = action("late-outside", task, OUTSIDE, due + 1);
        engine.apply(outside, false);
        assertFalse(engine.canAutoApprove(engine.occurrence(task.id, DATE, due + 1)));
        engine.apply(action("accepted-outside", task, ACCEPT, DATE, due + 2, outside.id), true);
        TaskEngine restored = replay(engine);
        assertTrue(restored.hasTermsAllowingLateSubmission());
        assertTrue(restored.occurrence(task.id, DATE, due + 2).lateSubmission());
        assertFalse(restored.occurrence(task.id, DATE.plusDays(1), task.end(DATE.plusDays(1)).toEpochMilli())
                .canSubmit(task.end(DATE.plusDays(1)).toEpochMilli()));
        assertEquals(List.of(), restored.pointsApprovals());
    }

    @Test public void oneTimeTaskWithoutDeadlineAcceptsLateProofButRejectsTimeoutAndSkip() throws Exception {
        TaskDefinition task = terms(definition(true, true), DATE, 9, TaskDefinition.NO_DURATION_MILLIS,
                Collections.emptySet(), 12, true);
        TaskEngine engine = replay(engine(task));
        long start = task.start(DATE).toEpochMilli();
        long later = DATE.plusDays(90).atTime(10, 0).atZone(task.zone).toInstant().toEpochMilli();
        assertTrue(engine.hasTermsWithoutDeadline());
        assertEquals(SCHEDULED, engine.occurrence(task.id, DATE, start - 1).status);
        assertThrows(IllegalStateException.class, () -> engine.apply(action("early-proof", task, SUBMIT, start - 1), false));
        assertThrows(IllegalStateException.class, () -> engine.apply(action("timeout", task, TIMEOUT, later), false));
        assertThrows(IllegalStateException.class, () -> engine.apply(action("skip", task, SKIP, later), false));
        assertTrue(engine.occurrence(task.id, DATE, later).canEdit(later));
        assertEquals(List.of(DATE), engine.activeWithoutDeadlineBefore(task.id, DATE.plusDays(1), later)
                .stream().map(row -> row.date).toList());

        TaskAction proof = action("late-proof", task, SUBMIT, later);
        assertTrue(engine.apply(proof, false));
        assertTrue(engine.canAutoApprove(engine.occurrence(task.id, DATE, later)));
        assertTrue(engine.activeWithoutDeadlineBefore(task.id, DATE.plusDays(1), later).isEmpty());
        assertTrue(engine.apply(action("accepted", task, ACCEPT, DATE, later + 1, proof.id), true));
        TaskEngine restored = replay(engine);
        assertEquals(ACCEPTED, restored.occurrence(task.id, DATE, later).status);
        assertEquals(1, restored.pointsApprovals().size());
    }

    @Test public void recurringUnlimitedOccurrencesRemainIndependentAcrossTimedScheduleRevisions() throws Exception {
        TaskDefinition timed = definition(true, true);
        LocalDate unlimitedFrom = DATE.plusDays(1);
        LocalDate timedAgain = DATE.plusDays(3);
        TaskDefinition unlimited = terms(timed, DATE, 9, TaskDefinition.NO_DURATION_MILLIS,
                timed.weekdays, 0, false);
        TaskEngine engine = engine(timed);
        assertFalse(engine.hasTermsWithoutDeadline());
        TaskAction noDeadline = revision("unlimited-schedule", unlimited, unlimitedFrom,
                timed.start(DATE).toEpochMilli(), "create-a");
        engine.apply(noDeadline, true);
        engine.apply(revision("timed-again", timed, timedAgain, timed.start(timedAgain.minusDays(1)).toEpochMilli(),
                noDeadline.id), true);

        long later = timed.start(DATE.plusDays(14)).toEpochMilli();
        TaskEngine restored = replay(engine);
        assertTrue(restored.hasTermsWithoutDeadline());
        assertTrue(restored.occurrence(timed.id, DATE, later).task.hasDeadline());
        assertTrue(restored.occurrence(timed.id, timedAgain, later).task.hasDeadline());
        assertEquals(List.of(unlimitedFrom, unlimitedFrom.plusDays(1)),
                restored.activeWithoutDeadlineBefore(timed.id, timedAgain, later)
                        .stream().map(row -> row.date).toList());
        assertEquals(DATE, restored.nextSweepOccurrenceDate(timed.id, DATE, timedAgain));
        assertEquals(timedAgain, restored.nextSweepOccurrenceDate(timed.id, unlimitedFrom, timedAgain));
        assertEquals(unlimitedFrom.plusDays(1),
                restored.nextSweepOccurrenceDate(timed.id, unlimitedFrom, unlimitedFrom.plusDays(1)));
        TaskAction missedTimed = action("timeout-timed", timed, TIMEOUT, DATE, timed.end(DATE).toEpochMilli(), "");
        assertTrue(restored.apply(missedTimed, false));
        TaskAction missedUnlimited = new TaskAction("timeout-unlimited", timed.id, TIMEOUT, unlimitedFrom,
                later, "", "", List.of(), null, noDeadline.id);
        assertThrows(IllegalStateException.class, () -> restored.apply(missedUnlimited, false));
        TaskAction refuse = new TaskAction("refuse-late", timed.id, REFUSE_ONCE, unlimitedFrom,
                later, "", "", List.of(), null, noDeadline.id);
        assertTrue(restored.apply(refuse, false));
        assertEquals(REFUSED, restored.occurrence(timed.id, unlimitedFrom, later).status);
        assertEquals(List.of(unlimitedFrom.plusDays(1)),
                restored.activeWithoutDeadlineBefore(timed.id, timedAgain, later)
                        .stream().map(row -> row.date).toList());
    }

    @Test public void revisionChangesOnlyFutureScheduleAndAllowsPreviouslyUnscheduledDays() throws Exception {
        TaskDefinition task = terms(definition(false, false), DATE, 9, 3_600_000,
                EnumSet.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY), 12, false);
        TaskEngine engine = engine(task);
        long today = task.start(DATE).toEpochMilli();
        TaskDefinition updated = terms(task, DATE, 18, 7_200_000,
                EnumSet.of(DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY), 15, true);
        TaskAction changed = revision("schedule", updated, DATE.plusDays(1), today, "create-a");
        assertThrows(IllegalStateException.class, () -> engine.requireEditable(
                revision("retroactive", updated, DATE, today, "create-a"), today));
        assertThrows(SecurityException.class, () -> engine.apply(changed, false));
        engine.requireEditable(changed, today);
        assertTrue(engine.apply(changed, true));
        assertFalse(engine.apply(changed, true));
        assertThrows(IllegalStateException.class, () -> engine.requireEditable(
                revision("stale", updated, DATE.plusDays(1), today + 1, "create-a"), today + 1));

        TaskEngine restored = replay(engine);
        assertEquals("create-a", restored.occurrence(task.id, DATE, today).revisionId);
        assertEquals(12, restored.occurrence(task.id, DATE, today).task.pointsReward);
        assertFalse(restored.scheduled(task.id, DATE.plusDays(1)));
        assertEquals(DATE.plusDays(2), restored.nextOccurrenceDate(task.id, DATE.plusDays(1)));
        assertEquals(DATE.plusDays(4), restored.nextOccurrenceDate(task.id, DATE.plusDays(3)));
        TaskEngine.Occurrence next = restored.occurrence(task.id, DATE.plusDays(2), today);
        assertEquals(task.id + ":" + DATE.plusDays(2), next.id);
        assertEquals(18, next.task.firstStart.getHour());
        assertEquals(7_200_000, next.task.durationMillis);
        assertTrue(next.task.autoApprove);
        assertEquals(15, next.task.pointsReward);
        assertEquals(DATE.plusDays(1), restored.schedule(task.id).effectiveDate());
        assertTrue(restored.hasRevisions());
        assertTrue(restored.hasPublishedPositiveRewards());
        assertTrue(restored.hasPublishedReward(changed.id));
    }

    @Test public void removedOccurrenceKeepsValidOfflineProofAndTheObservedTermsOnEitherReplayOrder() throws Exception {
        TaskDefinition task = terms(definition(false, false), DATE, 9, 3_600_000,
                EnumSet.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY), 12, false);
        long now = task.start(DATE).toEpochMilli();
        LocalDate removed = DATE.plusDays(1);
        long submitted = task.start(removed).toEpochMilli();
        TaskDefinition updated = terms(task, DATE, 18, 7_200_000,
                EnumSet.of(DayOfWeek.WEDNESDAY), 15, true);
        TaskAction change = revision("schedule-offline", updated, removed, now, "create-a");
        TaskAction originalProof = action("offline-original-proof", task, SUBMIT, removed, submitted, "");
        for (boolean changeFirst : List.of(true, false)) {
            TaskEngine engine = engine(task);
            engine.apply(changeFirst ? change : originalProof, changeFirst);
            engine.apply(changeFirst ? originalProof : change, !changeFirst);
            TaskEngine.Occurrence pending = engine.occurrence(task.id, removed, submitted);
            assertEquals(PENDING, pending.status);
            assertFalse(pending.task.autoApprove);
            assertEquals(12, pending.task.pointsReward);
            engine.apply(action("approval-offline", task, ACCEPT, removed, submitted + 1, originalProof.id), true);
            TaskEngine restored = replay(engine);
            assertEquals(ACCEPTED, restored.occurrence(task.id, removed, submitted).status);
            assertEquals(12, restored.occurrence(task.id, removed, submitted).task.pointsReward);
            assertEquals(1, restored.pointsApprovals().size());
            assertEquals(DATE.plusDays(2), restored.nextOccurrenceDate(task.id, removed));
        }
    }

    @Test public void rescheduledOneTimeTaskHasOneOccurrenceAcrossOldAndNewDates() throws Exception {
        TaskDefinition task = terms(definition(false, false), DATE, 9, 3_600_000,
                EnumSet.noneOf(DayOfWeek.class), 12, false);
        TaskDefinition updated = terms(task, DATE.plusDays(3), 18, 7_200_000,
                EnumSet.noneOf(DayOfWeek.class), 20, true);
        long start = task.start(DATE).toEpochMilli();
        long movedStart = updated.start(DATE.plusDays(3)).toEpochMilli();
        TaskAction moved = revision("move-once", updated, DATE, start - 1, "create-a");
        TaskAction oldProof = action("offline-proof", task, SUBMIT, DATE, start + 1, "");
        for (boolean moveFirst : List.of(true, false)) {
            TaskEngine engine = engine(task);
            if (moveFirst) {
                engine.requireEditable(moved, start - 1);
                engine.apply(moved, true);
                assertFalse(engine.scheduled(task.id, DATE));
                assertEquals(DATE.plusDays(3), engine.nextOccurrenceDate(task.id, DATE));
                assertEquals(task.occurrenceId(DATE), engine.occurrence(task.id, DATE.plusDays(3), movedStart).id);
                assertEquals(DATE.plusDays(3), engine.occurrence(task.occurrenceId(DATE), movedStart).date);
                engine.apply(oldProof, false);
            } else {
                engine.apply(oldProof, false);
                assertThrows(IllegalStateException.class, () -> engine.requireEditable(moved, start + 1));
                engine.apply(moved, true);
            }
            engine.apply(action("approve-offline-once", task, ACCEPT, DATE, start + 2, oldProof.id), true);
            TaskEngine restored = replay(engine);
            assertEquals(1, restored.recorded(movedStart).size());
            TaskEngine.Occurrence done = restored.occurrence(task.occurrenceId(DATE), movedStart);
            assertEquals(DATE, done.date);
            assertEquals(ACCEPTED, done.status);
            assertEquals(12, done.task.pointsReward);
            assertEquals(1, restored.pointsApprovals().size());
            TaskAction newProof = new TaskAction("duplicate-after-move", task.id, SUBMIT, DATE.plusDays(3),
                    movedStart, "Second proof", "", List.of(), null, moved.id);
            assertThrows(IllegalStateException.class, () -> restored.apply(newProof, false));
        }
    }

    @Test public void automationKeepsEarlierEligibleProofButRequiresTheCurrentScheduleAndReward() throws Exception {
        TaskDefinition original = terms(definition(false, false), DATE, 9, 3_600_000,
                EnumSet.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY), 12, true);
        long start = original.start(DATE).toEpochMilli();
        LocalDate next = DATE.plusDays(1);
        long nextStart = original.start(next).toEpochMilli();
        List<TaskDefinition> replacements = List.of(
                terms(original, DATE, 9, 3_600_000, original.weekdays, 12, true),
                terms(original, DATE, 9, 3_600_000, original.weekdays, 12, false),
                terms(original, DATE, 9, 3_600_000, original.weekdays, 4, true),
                terms(original, DATE, 10, 3_600_000, original.weekdays, 12, true),
                terms(original, DATE, 9, 5_400_000, original.weekdays, 12, true),
                terms(original, DATE, 9, 3_600_000, EnumSet.of(DayOfWeek.WEDNESDAY), 12, true));
        for (int i = 0; i < replacements.size(); i++) {
            TaskEngine engine = engine(original);
            engine.apply(revision("automation-change", replacements.get(i), next, start, "create-a"), true);
            TaskAction today = action("proof-today", original, SUBMIT, DATE, start + 1, "");
            TaskAction staleTomorrow = action("proof-with-old-terms", original, SUBMIT, next, nextStart + 1, "");
            engine.apply(today, false);
            engine.apply(staleTomorrow, false);
            assertTrue(engine.canAutoApprove(engine.occurrence(original.id, DATE, start)));
            TaskEngine.Occurrence nextPending = engine.occurrence(original.id, next, nextStart);
            assertEquals(PENDING, nextPending.status);
            assertFalse(engine.canAutoApprove(nextPending));
            assertEquals(12, nextPending.task.pointsReward);
        }
        TaskEngine manual = engine(original);
        manual.apply(action("outside", original, OUTSIDE, DATE, start, ""), false);
        assertFalse(manual.canAutoApprove(manual.occurrence(original.id, DATE, start)));
    }

    @Test public void automationRequiresTheAuthoredInstructionsRevision() throws Exception {
        TaskDefinition original = terms(definition(false, false), DATE, 9, 3_600_000,
                EnumSet.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY), 12, true);
        TaskDefinition updated = new TaskDefinition(original.id, original.title, "New proof instructions",
                original.firstStart, original.zone, original.durationMillis, original.weekdays,
                original.allowRefusal, original.failureTribute, original.attachment,
                original.pointsReward, original.pointsRefusalCost, original.autoApprove);
        LocalDate next = DATE.plusDays(1);
        long start = original.start(next).toEpochMilli();
        TaskAction changed = revision("new-instructions", updated, next, original.start(DATE).toEpochMilli(), "create-a");
        for (boolean current : List.of(false, true)) {
            TaskEngine engine = engine(original);
            engine.apply(changed, true);
            engine.apply(new TaskAction("proof", original.id, SUBMIT, next, start, "Done", "", List.of(), null,
                    current ? changed.id : ""), false);
            TaskEngine restored = replay(engine);
            TaskEngine.Occurrence pending = restored.occurrence(original.id, next, start);
            assertEquals(PENDING, pending.status);
            assertEquals(current ? updated.text : original.text, pending.task.text);
            assertEquals(12, pending.task.pointsReward);
            assertEquals(current, restored.canAutoApprove(pending));
        }
    }

    @Test public void offlineDeadlineOutcomeKeepsTheOriginalOneTimeTermsAcrossAReschedule() throws Exception {
        TaskDefinition original = terms(definition(false, true), DATE, 9, 3_600_000,
                EnumSet.noneOf(DayOfWeek.class), 12, false);
        LocalDate movedDate = DATE.plusDays(3);
        TaskDefinition replacement = terms(original, movedDate, 18, 7_200_000,
                EnumSet.noneOf(DayOfWeek.class), 20, true);
        long start = original.start(DATE).toEpochMilli();
        long deadline = original.end(DATE).toEpochMilli();
        long movedStart = replacement.start(movedDate).toEpochMilli();
        TaskAction move = revision("move-offline-once", replacement, DATE, start - 1, "create-a");
        String identity = original.occurrenceId(DATE);
        for (TaskAction.Kind kind : List.of(TIMEOUT, SKIP)) {
            TaskAction outcome = action("offline-deadline", original, kind, DATE, deadline, "");
            for (boolean moveFirst : List.of(true, false)) {
                TaskEngine engine = engine(original);
                assertTrue(engine.apply(moveFirst ? move : outcome, moveFirst));
                assertTrue(engine.apply(moveFirst ? outcome : move, !moveFirst));
                assertFalse(engine.apply(outcome, false));
                TaskEngine reopened = replay(engine);
                assertEquals(1, reopened.recorded(movedStart).size());
                TaskEngine.Occurrence recorded = reopened.occurrence(identity, movedStart);
                assertEquals(identity, recorded.id);
                assertEquals(DATE, recorded.date);
                assertEquals("create-a", recorded.revisionId);
                assertEquals(deadline, recorded.task.end(recorded.date).toEpochMilli());
                assertEquals(12, recorded.task.pointsReward);
                assertFalse(recorded.task.autoApprove);
                assertEquals(kind == TIMEOUT ? TIMED_OUT : SKIPPED, recorded.status);
                assertEquals(kind == TIMEOUT ? 1 : 0,
                        reopened.recorded(movedStart).stream().filter(TaskEngine.Occurrence::failed).count());
                assertFalse(reopened.scheduled(original.id, movedDate));
                assertNull(reopened.nextOccurrenceDate(original.id, movedDate));
                assertTrue(reopened.pointsApprovals().isEmpty());
            }
        }
    }

    @Test public void oneTimeCancellationOfTheAuthoredDateConvergesAcrossOlderSubActions() throws Exception {
        TaskDefinition original = terms(definition(true, true), DATE, 9, 3_600_000,
                EnumSet.noneOf(DayOfWeek.class), 12, false);
        LocalDate movedDate = DATE.plusDays(3);
        TaskDefinition replacement = terms(original, movedDate, 18, 7_200_000,
                EnumSet.noneOf(DayOfWeek.class), 20, true);
        long start = original.start(DATE).toEpochMilli();
        long end = original.end(DATE).toEpochMilli();
        long cancelledAt = end + 1_000;
        TaskAction move = revision("move-offline-once", replacement, DATE, start - 1, "create-a");
        TaskAction cancellation = action("cancel-authored-date", original, CANCEL_ONCE, movedDate, cancelledAt, "");
        for (TaskAction.Kind kind : List.of(SUBMIT, REFUSE_ONCE, TIMEOUT)) {
            long actedAt = kind == TIMEOUT ? end : start + 1;
            TaskAction old = action("prior-offline-action", original, kind, DATE, actedAt, "");
            for (boolean cancelFirst : List.of(false, true)) {
                TaskEngine engine = engine(original);
                assertTrue(engine.apply(move, true));
                assertTrue(engine.apply(cancelFirst ? cancellation : old, cancelFirst));
                assertTrue(engine.apply(cancelFirst ? old : cancellation, !cancelFirst));
                assertFalse(engine.apply(cancellation, true));
                TaskEngine reopened = replay(engine);
                assertEquals(1, reopened.recorded(cancelledAt).size());
                TaskEngine.Occurrence row = reopened.occurrence(original.occurrenceId(DATE), cancelledAt);
                assertEquals(CANCELLED, row.status);
                assertEquals(DATE, row.date);
                assertEquals("create-a", row.revisionId);
                assertEquals(12, row.task.pointsReward);
                assertEquals(cancelFirst || kind == SUBMIT ? cancelledAt : actedAt, row.historyEnteredAt);
                assertEquals(cancelledAt, row.outcomeAt);
                assertNull(row.submission);
                assertEquals(kind, reopened.action(old.id).kind);
                assertTrue(reopened.pointsApprovals().isEmpty());
                assertTrue(reopened.cancelled(original.id, movedDate));
            }
        }
    }

    @Test public void oneTimeCancellationCannotUseAnUnscheduledDateOrAnUnpinnedIdentityAlias() throws Exception {
        TaskDefinition original = terms(definition(false, false), DATE, 9, 3_600_000,
                EnumSet.noneOf(DayOfWeek.class), 12, false);
        LocalDate movedDate = DATE.plusDays(3);
        TaskDefinition replacement = terms(original, movedDate, 18, 7_200_000,
                EnumSet.noneOf(DayOfWeek.class), 20, true);
        long start = original.start(DATE).toEpochMilli();
        TaskEngine engine = engine(original);
        assertTrue(engine.apply(revision("move-offline-once", replacement, DATE, start - 1, "create-a"), true));
        assertThrows(IllegalArgumentException.class, () -> engine.apply(
                action("unknown-date", original, CANCEL_ONCE, DATE.plusDays(1), start, ""), true));
        assertThrows(SecurityException.class, () -> engine.apply(
                action("identity-date-only", original, CANCEL_ONCE, DATE, start, ""), true));
        assertThrows(SecurityException.class, () -> engine.apply(
                action("wrong-writer", original, CANCEL_ONCE, movedDate, start, ""), false));
        assertFalse(engine.cancelled(original.id, movedDate));
        assertTrue(engine.recorded(start).isEmpty());
    }

    @Test public void oneTimeMoveEarlierUsesNewScheduleAndRetainsOriginalLedgerIdentity() throws Exception {
        TaskDefinition task = terms(definition(false, false), DATE.plusDays(3), 9, 3_600_000,
                EnumSet.noneOf(DayOfWeek.class), 12, false);
        long now = DATE.atTime(8, 0).atZone(task.zone).toInstant().toEpochMilli();
        TaskEngine engine = new TaskEngine();
        engine.apply(new TaskAction("new-once", task.id, CREATE, null, now, "", "", List.of(), task), true);
        TaskDefinition updated = terms(task, DATE.plusDays(1), 18, 7_200_000,
                EnumSet.noneOf(DayOfWeek.class), 20, true);
        TaskAction moved = revision("move-earlier", updated, DATE.plusDays(3), now + 1, "new-once");
        engine.requireEditable(moved, now + 1);
        assertTrue(engine.apply(moved, true));
        LocalDate actual = DATE.plusDays(1);
        long start = updated.start(actual).toEpochMilli();
        assertEquals(actual, engine.nextOccurrenceDate(task.id, DATE));
        String observed = engine.subActionRevision(task.id, actual, moved.id, start);
        TaskAction proof = new TaskAction("proof-moved-earlier", task.id, SUBMIT, actual,
                start, "Done", "", List.of(), null, observed);
        assertTrue(engine.apply(proof, false));
        assertTrue(engine.apply(action("accepted-moved-earlier", task, ACCEPT, actual, start + 1, proof.id), true));
        TaskEngine.Occurrence done = replay(engine).occurrence(task.occurrenceId(DATE.plusDays(3)), start);
        assertEquals(ACCEPTED, done.status);
        assertEquals(actual, done.date);
        assertEquals(20, done.task.pointsReward);
        assertTrue(done.task.autoApprove);
    }

    @Test public void publishedRevisionZeroRewardRemainsAuthoritativeAndPrivatePolicyNeverWires() throws Exception {
        TaskDefinition task = terms(definition(false, false), DATE, 9, 3_600_000,
                EnumSet.allOf(DayOfWeek.class), 12, false);
        TaskEngine author = engine(task);
        TaskEngine receiver = new TaskEngine();
        receiver.apply(TaskAction.parse(create(task).wireJson()), true);
        assertFalse(author.hasPublishedReward("create-a"));
        LocalDate boundary = DATE.plusDays(1);
        long today = task.start(DATE).toEpochMilli();
        TaskDefinition first = terms(task, DATE, 18, 7_200_000, task.weekdays, 20, true);
        TaskAction quoted = revision("quote-reward", first, boundary, today, "create-a");
        assertTrue(TaskAction.parse(quoted.json()).definition.autoApprove);
        assertFalse(quoted.wireJson(true).getJSONObject("definition").has("autoApprove"));
        assertEquals(20, TaskAction.parse(quoted.wireJson(true)).definition.pointsReward);
        assertTrue(author.publishesReward(quoted));
        author.apply(quoted, true);
        receiver.apply(TaskAction.parse(quoted.wireJson(true)), true);
        TaskDefinition free = terms(first, DATE, 18, 7_200_000, task.weekdays, 0, true);
        TaskAction zero = revision("zero-reward", free, boundary, today + 1, quoted.id);
        author.apply(zero, true);
        receiver.apply(TaskAction.parse(zero.wireJson(true)), true);
        assertTrue(receiver.hasPublishedReward(zero.id));
        assertEquals(0, receiver.occurrence(task.id, boundary, today).task.pointsReward);
        TaskAction wording = edit("wording-after-quote", retitle(free, "Updated title", null),
                boundary, today + 2, zero.id);
        assertTrue(author.publishesReward(wording));
        assertTrue(receiver.publishesReward(wording));
        receiver.apply(TaskAction.parse(wording.wireJson(true)), true);
        assertTrue(replay(receiver).hasPublishedReward(wording.id));
        assertEquals(0, receiver.schedule(task.id).definition().pointsReward);
        assertFalse(receiver.schedule(task.id).definition().autoApprove);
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
                case REVISE -> revision("wrong-writer", task, DATE.plusDays(1), at, "create-a");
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
