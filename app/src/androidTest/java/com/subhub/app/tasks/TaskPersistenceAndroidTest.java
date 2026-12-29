package com.subhub.app.tasks;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.remote.RemoteProtocol;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.time.*;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class TaskPersistenceAndroidTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private TaskStore store;
    private String dom, sub;
    private TaskDefinition task;
    private LocalDate date;
    private long start;
    @Before public void setup() {
        store = new TaskStore(context); dom = "test_dom_" + UUID.randomUUID(); sub = "test_sub_" + UUID.randomUUID();
        date = LocalDate.of(2026, 10, 28); start = date.atTime(9, 0).toInstant(ZoneOffset.UTC).toEpochMilli();
        task = new TaskDefinition(UUID.randomUUID().toString(), "Read", "Read chapter two", date.atTime(9, 0),
                ZoneId.of("UTC"), 3_600_000, EnumSet.allOf(DayOfWeek.class), true, true, null);
    }
    @After public void cleanup() {
        for (String table : new String[]{"projections", "journal", "receipts", "cursors", "effects"})
            store.getWritableDatabase().execSQL("DELETE FROM " + table + " WHERE scope IN (?,?)", new Object[]{dom, sub});
        store.close();
    }
    private TaskAction create() { return new TaskAction("create", task.id, TaskAction.Kind.CREATE, null, start - 1000, "", "", List.of(), task); }
    private TaskAction action(String id, TaskAction.Kind kind, String proof, String submission) {
        return new TaskAction(id, task.id, kind, date, start + 1000, proof, submission, List.of(), null);
    }
    private void definitionDelivered() throws Exception {
        assertTrue(store.append(dom, create(), true, false));
        assertEquals(1, store.receive(sub, store.outgoing(dom, 0), true, false));
    }

    @Test public void overdueOneTimeRemainsCancellableOnTheDomTasksPage() throws Exception {
        TaskDefinition oneTime = new TaskDefinition("overdue-one-time", "One-time task", "", task.firstStart, task.zone,
                task.durationMillis, Set.of(), false, false, null);
        assertTrue(store.append(dom, create(), true, false));
        assertTrue(store.append(dom, new TaskAction("assign-one-time", oneTime.id, TaskAction.Kind.CREATE, null,
                start - 1_000, "", "", List.of(), oneTime), true, false));
        long now = start + Duration.ofDays(45).toMillis();
        TaskEngine before = store.load(dom);
        List<TaskEngine.Occurrence> authorRows = TaskRepository.occurrences(before, now, true);
        TaskEngine.Occurrence unresolved = authorRows.stream().filter(row -> row.task.id.equals(oneTime.id)).findFirst()
                .orElseThrow(() -> new AssertionError("Overdue one-time task is missing"));
        assertEquals(TaskEngine.Status.ACTIVE, unresolved.status);
        assertEquals(oneTime.occurrenceId(date), unresolved.id);
        assertFalse(authorRows.stream().anyMatch(row -> row.id.equals(task.occurrenceId(date))));
        assertFalse(TaskRepository.occurrences(before, now, false).stream().anyMatch(row -> row.id.equals(unresolved.id)));

        assertTrue(store.append(dom, new TaskAction("cancel-one-time", oneTime.id, TaskAction.Kind.CANCEL_ONCE,
                unresolved.date, now, "", "", List.of(), null), true, false));
        List<TaskEngine.Occurrence> closed = TaskRepository.occurrences(store.load(dom), now, true).stream()
                .filter(row -> row.id.equals(unresolved.id)).collect(java.util.stream.Collectors.toList());
        assertEquals(1, closed.size());
        assertEquals(TaskEngine.Status.CANCELLED, closed.get(0).status);
        assertTrue(closed.get(0).inHistory());
    }

    @Test public void automaticApprovalCommitsWithReceiptAndOneRewardAfterReopen() throws Exception {
        task = new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone,
                task.durationMillis, task.weekdays, true, true, null, 12, 0, true);
        assertTrue(store.append(dom, create(), true, false));
        JSONArray definitions = store.outgoing(dom, 0);
        assertFalse(definitions.getJSONObject(0).getJSONObject("action").getJSONObject("definition").has("autoApprove"));
        assertEquals(1, store.receive(sub, definitions, true, false));
        TaskAction proof = action("automatic-proof", TaskAction.Kind.SUBMIT, "Finished", "");
        assertTrue(store.append(sub, proof, false, false));
        assertEquals(TaskEngine.Status.PENDING, store.load(sub).occurrence(task.id, date, proof.at).status);
        JSONArray requests = store.outgoing(sub, 0);
        JSONArray interrupted = new JSONArray(requests.toString()).put(new JSONObject().put("seq", 3)
                .put("action", proof.wireJson()));
        assertThrows(SecurityException.class, () -> store.receive(dom, interrupted, false, true));
        assertEquals(0, store.received(dom));
        assertEquals(1, store.outgoingThrough(dom));
        assertEquals(TaskEngine.Status.ACTIVE, store.load(dom).occurrence(task.id, date, proof.at).status);

        assertEquals(1, store.receive(dom, requests, false, true));
        assertEquals(1, store.receive(dom, requests, false, true));
        store.close(); store = new TaskStore(context);
        TaskEngine reopened = store.load(dom);
        TaskEngine.Occurrence approved = reopened.occurrence(task.id, date, proof.at);
        assertEquals(TaskEngine.Status.ACCEPTED, approved.status);
        assertEquals(proof.id, approved.review.submissionId);
        assertEquals(List.of(new TaskRuntime.PointsCredit(approved.id, 12, approved.review.at, task.title)),
                TaskRuntime.approvedPoints(reopened));
        assertTrue(store.pending(dom).isEmpty());
        JSONArray outbound = store.outgoing(dom, 1);
        assertEquals(1, outbound.length());
        assertEquals(approved.review.id, TaskAction.parse(outbound.getJSONObject(0).getJSONObject("action")).id);
        assertEquals(2, store.receive(sub, outbound, true, false));
        assertEquals(TaskEngine.Status.ACCEPTED, store.load(sub).occurrence(task.id, date, proof.at).status);

        LocalDate next = date.plusDays(1);
        TaskAction outside = new TaskAction("manual-outside", task.id, TaskAction.Kind.OUTSIDE, next,
                task.start(next).toEpochMilli() + 1_000L, "", "", List.of(), null);
        assertTrue(store.append(sub, outside, false, false));
        assertEquals(2, store.receive(dom, store.outgoing(sub, 1), false, true));
        assertEquals(TaskEngine.Status.PENDING, store.load(dom).occurrence(task.id, next, outside.at).status);
        assertEquals(outside.id, store.pending(dom).get(0).id);
    }

    @Test public void staleAutomaticQuoteRemainsPendingUnderTheOriginalTerms() throws Exception {
        long changedAt = System.currentTimeMillis();
        LocalDate today = Instant.ofEpochMilli(changedAt).atZone(task.zone).toLocalDate();
        task = new TaskDefinition(task.id, task.title, task.text, today.minusDays(7).atTime(9, 0), task.zone,
                task.durationMillis, task.weekdays, task.allowRefusal, task.failureTribute, null, 12, 0, true);
        assertTrue(store.append(dom, new TaskAction("create", task.id, TaskAction.Kind.CREATE, null,
                changedAt - 1_000L, "", "", List.of(), task), true, false));
        assertEquals(1, store.receive(sub, store.outgoing(dom, 0), true, false));
        LocalDate effective = today.plusDays(1);
        TaskDefinition revised = new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone,
                task.durationMillis, task.weekdays, task.allowRefusal, task.failureTribute, null, 3, 0, false);
        TaskAction revision = new TaskAction("lower-reward", task.id, TaskAction.Kind.REVISE, effective,
                changedAt, "", "", List.of(), revised, "create");
        assertTrue(store.append(dom, revision, true, false));
        assertThrows(SecurityException.class, () -> store.outgoing(dom, 1, false, true, true, false));
        JSONArray terms = store.outgoing(dom, 1, false, true, true, true);
        assertEquals(3, terms.getJSONObject(0).getJSONObject("action").getJSONObject("definition").getInt("pointsReward"));
        assertThrows(SecurityException.class, () -> store.receive(sub, terms, true, false, true, false, true, false));
        assertEquals(1, store.received(sub));
        TaskAction offline = new TaskAction("stale-automatic-proof", task.id, TaskAction.Kind.SUBMIT, effective,
                task.start(effective).toEpochMilli() + 1_000, "Finished offline", "", List.of(), null);
        assertTrue(store.append(sub, offline, false, false));
        JSONArray proof = store.outgoing(sub, 0);
        assertEquals(1, store.receive(dom, proof, false, true, true, false, true, true));
        assertEquals(1, store.receive(dom, proof, false, true, true, false, true, true));
        TaskEngine restored = store.load(dom);
        TaskEngine.Occurrence pending = restored.occurrence(task.id, effective, offline.at);
        assertEquals(TaskEngine.Status.PENDING, pending.status);
        assertEquals(12, pending.task.pointsReward);
        assertEquals("create", pending.revisionId);
        assertEquals(offline.id, store.pending(dom).get(0).id);
        assertTrue(TaskRuntime.approvedPoints(restored).isEmpty());
        assertEquals(2, store.outgoingThrough(dom));
    }

    @Test public void pricedRefusalRowsRequireCapabilityAndOnlyProduceOneDurableCharge() throws Exception {
        TaskDefinition priced = new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone,
                task.durationMillis, task.weekdays, true, true, null, 25, 17);
        TaskAction assign = new TaskAction("priced-create", priced.id, TaskAction.Kind.CREATE, null,
                start - 1000, "", "", List.of(), priced);
        assertTrue(store.append(dom, assign, true, false));
        assertThrows(SecurityException.class, () -> store.outgoing(dom, 0));
        JSONArray definitions = store.outgoing(dom, 0, true);
        JSONObject wireTask = definitions.getJSONObject(0).getJSONObject("action").getJSONObject("definition");
        assertEquals(17, wireTask.getInt("pointsRefusalCost"));
        assertFalse(wireTask.has("pointsReward"));
        assertThrows(SecurityException.class, () -> store.receive(sub, definitions, true, false));
        assertEquals(0, store.received(sub));
        assertEquals(1, store.receive(sub, definitions, true, false, false, true));

        TaskAction refusal = action("series-refusal", TaskAction.Kind.REFUSE_SERIES, "", "");
        assertTrue(store.append(sub, refusal, false, false));
        JSONArray actions = store.outgoing(sub, 0, true);
        assertThrows(SecurityException.class, () -> store.receive(dom, actions, false, true));
        assertEquals(0, store.received(dom));
        assertEquals(1, store.receive(dom, actions, false, true, false, true));
        assertEquals(1, store.receive(dom, actions, false, true, false, true));

        store.close(); store = new TaskStore(context);
        List<TaskRuntime.PointsRefusal> charges = TaskRuntime.refusedPoints(store.load(dom));
        assertEquals(1, charges.size());
        assertEquals(new TaskRuntime.PointsRefusal(task.occurrenceId(date), 17, refusal.at, task.title), charges.get(0));
        assertTrue(store.pending(dom).isEmpty());
    }

    @Test public void revisionPagesAreDurableNegotiatedAndKeepTheOlderOfflineProof() throws Exception {
        definitionDelivered();
        LocalDate soon = LocalDate.now(ZoneOffset.UTC).plusDays(2);
        LocalDate anchor = soon.isBefore(date) ? date.plusDays(2) : soon;
        long sessionStart = task.start(anchor).toEpochMilli();
        TaskDefinition edited = new TaskDefinition(task.id, "Read the new chapter", "Updated instructions",
                task.firstStart, task.zone, task.durationMillis, task.weekdays, task.allowRefusal, task.failureTribute, null);
        TaskAction edit = new TaskAction("edit", task.id, TaskAction.Kind.EDIT, anchor,
                System.currentTimeMillis(), "", "", List.of(), edited, "create");
        TaskAction proof = new TaskAction("old-proof", task.id, TaskAction.Kind.SUBMIT, anchor,
                sessionStart + 1, "Finished the original chapter", "", List.of(), null);
        assertTrue(store.append(sub, proof, false, false));
        assertTrue(store.append(dom, edit, true, false));
        JSONArray page = store.outgoing(dom, 1);
        assertThrows(SecurityException.class, () -> store.receive(sub, page, true, false));
        assertEquals(1, store.received(sub));
        assertEquals(2, store.receive(sub, page, true, false, true));
        assertEquals(2, store.receive(sub, page, true, false, true));
        assertEquals(1, store.receive(dom, store.outgoing(sub, 0), false, true, true));
        assertThrows(IllegalStateException.class, () -> store.append(dom, new TaskAction("edit-pending",
                task.id, TaskAction.Kind.EDIT, anchor, System.currentTimeMillis(), "", "", List.of(), edited, edit.id), true, false));
        assertEquals(1, store.pendingNotices(sub).size());
        assertEquals(1, store.pending(dom).size());

        store.close(); store = new TaskStore(context);
        for (String scope : List.of(dom, sub)) {
            TaskEngine restored = store.load(scope);
            TaskEngine.Occurrence original = restored.occurrence(task.id, anchor, sessionStart + 2);
            assertEquals(TaskEngine.Status.PENDING, original.status);
            assertEquals("create", original.revisionId);
            assertEquals("Read", original.task.title);
            assertEquals(proof.id, original.submission.id);
            assertEquals(edit.id, restored.occurrence(task.id, anchor.plusDays(1), sessionStart).revisionId);
        }
    }
    @Test public void subNoticesCommitOnceAndTimelyProofCannotProduceOverdue() throws Exception {
        definitionDelivered();
        assertEquals(1, store.pendingNotices(sub).size());
        TaskStore.Effect created = store.pendingNotices(sub).get(0);
        store.done(sub, created);
        store.receive(sub, store.outgoing(dom, 0), true, false);
        assertTrue(store.pendingNotices(sub).isEmpty());
        TaskEngine engine = store.load(sub);
        store.started(sub, engine.occurrence(task.id, date, start + 100), start + 100);
        store.started(sub, engine.occurrence(task.id, date, start + 200), start + 200);
        assertEquals(1, store.pendingNotices(sub).size());
        assertEquals("sub_started", store.pendingNotices(sub).get(0).kind);
        store.done(sub, store.pendingNotices(sub).get(0));
        store.close(); store = new TaskStore(context);
        store.started(sub, store.load(sub).occurrence(task.id, date, start + 300), start + 300);
        assertTrue(store.pendingNotices(sub).isEmpty());
        store.append(sub, action("proof-on-time", TaskAction.Kind.SUBMIT, "Complete", ""), false, false);
        TaskAction late = new TaskAction("late-sweep", task.id, TaskAction.Kind.TIMEOUT, date,
                start + 3_600_001, "", "", List.of(), null);
        store.append(sub, late, false, false);
        assertEquals(TaskEngine.Status.PENDING, store.load(sub).occurrence(task.id, date, late.at).status);
        assertTrue(store.pendingNotices(sub).isEmpty());
        TaskAction accepted = action("approved", TaskAction.Kind.ACCEPT, "", "proof-on-time");
        store.append(sub, accepted, true, false);
        assertEquals(1, store.pendingNotices(sub).size());
        assertEquals(TaskAction.Kind.ACCEPT, store.pendingNotices(sub).get(0).action.kind);
        assertEquals(com.subhub.app.R.string.notification_task_approved, TaskNotifications.title(store.pendingNotices(sub).get(0)));
        TaskAction cancelled = action("cancelled", TaskAction.Kind.CANCEL_SERIES, "", "");
        store.append(sub, cancelled, true, false);
        assertEquals(1, store.pendingNotices(sub).size());
        assertEquals(TaskAction.Kind.CANCEL_SERIES, store.pendingNotices(sub).get(0).action.kind);
    }
    @Test public void observersPublishCommittedDataAndIgnoreReplayRollbackAndClosedSubscriptions() throws Exception {
        android.app.Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        java.util.concurrent.atomic.AtomicInteger changes = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean committedVisible = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (TaskStore.Observation observation = store.observe(() -> {
            try {
                committedVisible.compareAndSet(true, android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
                        && store.load(dom).definitions().size() == 1);
                changes.incrementAndGet();
            } catch (Exception invalid) { committedVisible.set(false); }
        })) {
            assertTrue(store.append(dom, create(), true, false));
            instrumentation.waitForIdleSync();
            assertEquals(1, changes.get());
            assertFalse(store.append(dom, create(), true, false));
            JSONArray valid = store.outgoing(dom, 0);
            JSONArray invalid = new JSONArray(valid.toString());
            invalid.put(new JSONObject().put("seq", 3).put("action", create().json()));
            try { store.receive(sub, invalid, true, false); fail("Sequence gap must roll back"); }
            catch (SecurityException expected) { }
            instrumentation.waitForIdleSync();
            assertEquals(1, changes.get());
            assertTrue(store.load(sub).definitions().isEmpty());
            assertEquals(0, store.received(sub));
            assertEquals(1, store.receive(sub, valid, true, false));
            instrumentation.waitForIdleSync();
            assertEquals(2, changes.get());
            assertEquals(1, store.receive(sub, valid, true, false));
            instrumentation.waitForIdleSync();
            assertEquals(2, changes.get());
            assertTrue(committedVisible.get());
        }
        assertTrue(store.append(sub, action("after-close", TaskAction.Kind.SUBMIT, "Synthetic proof", ""), false, false));
        instrumentation.waitForIdleSync();
        assertEquals(2, changes.get());
    }
    @Test public void commitBeforeLostReceiptAndExactReplayDoNotDuplicateCompletionNotification() throws Exception {
        definitionDelivered();
        TaskAction request = action("proof", TaskAction.Kind.SUBMIT, "Finished", "");
        assertTrue(store.append(sub, request, false, false));
        JSONArray first = store.outgoing(sub, 0);
        assertEquals(1, store.receive(dom, first, false, true));
        assertEquals(1, store.pending(dom).size());
        store.close(); store = new TaskStore(context);
        assertEquals(1, store.receive(dom, first, false, true));
        assertEquals(1, store.pending(dom).size());
        assertFalse(store.append(sub, request, false, false));
        assertEquals(0, store.outgoing(sub, store.received(dom)).length());
        assertEquals(TaskEngine.Status.PENDING, store.load(dom).occurrence(task.id, date, start + 10_000_000).status);
    }
    @Test public void refusedSeriesSurvivesDatabaseReopenAndCannotBecomeTimeoutFailure() throws Exception {
        definitionDelivered();
        store.append(sub, action("refuse", TaskAction.Kind.REFUSE_SERIES, "", ""), false, false);
        store.receive(dom, store.outgoing(sub, 0), false, true);
        store.close(); store = new TaskStore(context);
        assertTrue(store.load(sub).seriesRefused(task.id));
        store.append(sub, new TaskAction("late", task.id, TaskAction.Kind.TIMEOUT, date.plusDays(1),
                start + 2 * 86_400_000, "", "", List.of(), null), false, false);
        assertEquals(TaskEngine.Status.REFUSED, store.load(sub).occurrence(task.id, date.plusDays(1), start).status);
        assertTrue(store.pending(sub).isEmpty());
        assertEquals(TaskEngine.Status.REFUSED, store.load(dom).occurrence(task.id, date.plusDays(20), start).status);
    }
    @Test public void deniedProofCreatesOneOccurrenceFailureEvenAfterDeadlineAndReplay() throws Exception {
        definitionDelivered();
        store.append(sub, action("outside", TaskAction.Kind.OUTSIDE, "", ""), false, false);
        store.receive(dom, store.outgoing(sub, 0), false, true);
        store.append(dom, action("deny", TaskAction.Kind.DENY, "", "outside"), true, false);
        JSONArray decision = store.outgoing(dom, 1);
        store.receive(sub, decision, true, false); store.receive(sub, decision, true, false);
        store.append(sub, new TaskAction("deadline", task.id, TaskAction.Kind.TIMEOUT, date, start + 3_600_000,
                "", "", List.of(), null), false, false);
        assertEquals(1, store.pending(sub).size());
        assertEquals("failure", store.pending(sub).get(0).kind);
        assertEquals(TaskEngine.Status.DENIED, store.load(sub).occurrence(task.id, date, start).status);
    }
    @Test public void cancellationAtomicallyRetiresProofAndFailureEffectsAndKeepsOtherDates() throws Exception {
        definitionDelivered();
        store.append(sub, action("proof", TaskAction.Kind.OUTSIDE, "", ""), false, false);
        store.receive(dom, store.outgoing(sub, 0), false, true);
        store.append(dom, action("deny", TaskAction.Kind.DENY, "", "proof"), true, false);
        assertEquals(2, store.pending(dom).size());
        TaskAction cancel = action("cancel", TaskAction.Kind.CANCEL_ONCE, "", "");
        store.append(dom, cancel, true, false); assertTrue(store.pending(dom).isEmpty());
        JSONArray rows = store.outgoing(dom, 1); assertEquals(2, rows.length());
        store.receive(sub, rows, true, false); store.receive(sub, rows, true, false);
        assertTrue(store.pending(sub).isEmpty());
        store.close(); store = new TaskStore(context);
        for (String scope : List.of(dom, sub)) {
            assertEquals(TaskEngine.Status.CANCELLED, store.load(scope).occurrence(task.id, date, start).status);
            assertEquals(TaskEngine.Status.ACTIVE, store.load(scope).occurrence(task.id, date.plusDays(1), start + 86400000).status);
            assertFalse(store.load(scope).seriesCancelled(task.id)); assertTrue(store.pending(scope).isEmpty());
        }
        store.append(sub, new TaskAction("late-timeout", task.id, TaskAction.Kind.TIMEOUT, date,
                start + 3600000, "", "", List.of(), null), false, false);
        assertTrue(store.pending(sub).isEmpty());
    }

    @Test public void historyEntryAndRequestTimesSurviveReviewReplayAndDatabaseReopen() throws Exception {
        definitionDelivered();
        LocalDate next = date.plusDays(1);
        long nextStart = task.start(next).toEpochMilli();
        TaskAction first = action("first-proof", TaskAction.Kind.SUBMIT, "Synthetic proof", "");
        TaskAction second = new TaskAction("second-proof", task.id, TaskAction.Kind.OUTSIDE, next,
                nextStart + 1000, "", "", List.of(), null);
        store.append(sub, first, false, false); store.append(sub, second, false, false);
        store.receive(dom, store.outgoing(sub, 0), false, false);
        TaskAction approved = new TaskAction("approve-first", task.id, TaskAction.Kind.ACCEPT, date,
                nextStart + 3000, "", first.id, List.of(), null);
        TaskAction declined = new TaskAction("decline-second", task.id, TaskAction.Kind.DENY, next,
                nextStart + 2000, "", second.id, List.of(), null);
        store.append(dom, approved, true, false); store.append(dom, declined, true, false);
        JSONArray decisions = store.outgoing(dom, 1);
        store.receive(sub, decisions, true, false);
        store.receive(sub, decisions, true, false);
        store.append(sub, new TaskAction("ignored-timeout", task.id, TaskAction.Kind.TIMEOUT, date,
                nextStart + 4000, "", "", List.of(), null), false, false);
        store.close(); store = new TaskStore(context);
        for (String scope : List.of(dom, sub)) {
            TaskEngine engine = store.load(scope);
            List<TaskEngine.Occurrence> rows = engine.recorded(nextStart + 5000);
            rows.sort(TaskEngine.LIST_ORDER);
            assertEquals(2, rows.size());
            assertEquals(date, rows.get(0).date); // Earlier request/schedule, later History entry.
            assertEquals(approved.at, rows.get(0).historyEnteredAt);
            assertEquals(first.at, rows.get(0).submission.at);
            assertEquals(declined.at, rows.get(1).historyEnteredAt);
            assertEquals(second.at, rows.get(1).submission.at);
            assertEquals(TaskEngine.Status.ACCEPTED, rows.get(0).status);
            assertEquals(TaskEngine.Status.DENIED, rows.get(1).status);
        }
        TaskAction cancel = new TaskAction("cancel-series", task.id, TaskAction.Kind.CANCEL_SERIES, next,
                nextStart + 6000, "", "", List.of(), null);
        store.append(dom, cancel, true, false);
        store.receive(sub, store.outgoing(dom, 3), true, false);
        store.close(); store = new TaskStore(context);
        for (String scope : List.of(dom, sub)) {
            TaskEngine engine = store.load(scope);
            assertEquals(approved.at, engine.occurrence(task.id, date, nextStart + 7000).historyEnteredAt);
            assertEquals(declined.at, engine.occurrence(task.id, next, nextStart + 7000).historyEnteredAt);
            assertNull(engine.occurrence(task.id, date, nextStart + 7000).submission);
            assertNull(engine.occurrence(task.id, next, nextStart + 7000).submission);
        }
    }

    @Test public void conflictingReplayGapAndWrongWriterLeaveCursorAndProjectionUnchanged() throws Exception {
        definitionDelivered();
        TaskAction request = action("proof", TaskAction.Kind.SUBMIT, "Finished", "");
        store.append(sub, request, false, false); JSONArray rows = store.outgoing(sub, 0);
        store.receive(dom, rows, false, true);
        JSONArray changed = new JSONArray(rows.toString());
        changed.getJSONObject(0).getJSONObject("action").put("text", "Different bytes");
        assertThrows(SecurityException.class, () -> store.receive(dom, changed, false, true));
        JSONArray gap = new JSONArray(rows.toString()); gap.getJSONObject(0).put("seq", 3);
        assertThrows(SecurityException.class, () -> store.receive(dom, gap, false, true));
        JSONArray wrongWriter = new JSONArray().put(new JSONObject().put("seq", 2).put("action",
                action("accept", TaskAction.Kind.ACCEPT, "", "proof").json()));
        assertThrows(SecurityException.class, () -> store.receive(dom, wrongWriter, false, true));
        assertEquals(1, store.received(dom));
        assertEquals(TaskEngine.Status.PENDING, store.load(dom).occurrence(task.id, date, start).status);
        assertEquals(1, store.pending(dom).size());
    }
    @Test public void unofferedAcknowledgementCannotDeleteOrSkipOfflineActions() throws Exception {
        store.append(dom, create(), true, false);
        assertThrows(SecurityException.class, () -> store.outgoing(dom, 1));
        assertEquals(1, store.outgoing(dom, 0).length());
        assertThrows(SecurityException.class, () -> store.outgoing(dom, 2));
        assertEquals(1, store.outgoing(dom, 0).length());
    }
    @Test public void conflictingMediaPageRollsBackBeforeCursorAndCanBeRepaired() throws Exception {
        definitionDelivered();
        String hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        TaskDefinition illustrated = new TaskDefinition("illustrated", "Read image", "", task.firstStart, task.zone,
                task.durationMillis, Set.of(), false, false, new TaskAttachment(hash, "image/png", 100));
        store.append(dom, new TaskAction("illustrated-create", illustrated.id, TaskAction.Kind.CREATE, null, start - 1000,
                "", "", List.of(), illustrated), true, false);
        TaskAction invalid = new TaskAction("invalid-media", task.id, TaskAction.Kind.SUBMIT, date, start + 1000,
                "", "", List.of(new TaskAttachment(hash, "image/png", 101)), null);
        JSONArray page = new JSONArray().put(new JSONObject().put("seq", 1).put("action", invalid.json()));
        assertThrows(SecurityException.class, () -> store.receive(dom, page, false, true));
        assertEquals(0, store.received(dom)); assertTrue(store.pending(dom).isEmpty());
        assertEquals(TaskEngine.Status.ACTIVE, store.load(dom).occurrence(task.id, date, start).status);
        TaskAction repaired = new TaskAction("valid-media", task.id, TaskAction.Kind.SUBMIT, date, start + 1000,
                "", "", List.of(new TaskAttachment(hash, "image/png", 100)), null);
        assertEquals(1, store.receive(dom, new JSONArray().put(new JSONObject().put("seq", 1).put("action", repaired.json())), false, true));
        assertEquals(TaskEngine.Status.PENDING, store.load(dom).occurrence(task.id, date, start).status);
        assertEquals(1, store.pending(dom).size());
    }
}
