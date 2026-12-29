package com.subhub.app.tasks;

import com.subhub.app.security.ControllerWorkspaceTestFixture;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.notifications.NotificationPreferences;
import com.subhub.app.penance.PenanceEvent;
import com.subhub.app.penance.PenanceInfraction;
import com.subhub.app.penance.PenanceManager;
import com.subhub.app.remote.*;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.SettingsRepository;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.*;
import java.net.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

/** Exercises framed sessions over connected sockets; the pre-authenticated identity is explicit. */
@RunWith(AndroidJUnit4.class)
public class TaskPeerAndroidTest {
    @Rule public final com.subhub.app.UiAutomationStateRule automation = new com.subhub.app.UiAutomationStateRule();
    @Rule public final com.subhub.app.security.KeyholderPresentationAndroidTest.IntegrationFixture integration =
            new com.subhub.app.security.KeyholderPresentationAndroidTest.IntegrationFixture();
    private final Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private Context context;
    private String prefix;
    private File fixtureFiles;
    private final Set<String> preferenceNames = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> databaseNames = Collections.synchronizedSet(new HashSet<>());
    private TaskRuntime runtime;
    private RemoteStore store;
    private RemoteStore.Peer domPeer, subPeer;
    private String domId, subId, generation, domScope, subScope;
    private final Set<String> ownedScopes = new LinkedHashSet<>();
    private TaskDefinition task;
    private long start;
    private boolean cancelSupport = true;
    @Before public void setup() throws Exception {
        prefix = "task-peer-fixture-" + UUID.randomUUID() + "-";
        fixtureFiles = new File(target.getFilesDir(), prefix);
        assertTrue(fixtureFiles.mkdir());
        context = new android.content.ContextWrapper(target) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return fixtureFiles; }
            @Override public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
                String owned = prefix + name; preferenceNames.add(owned);
                return target.getSharedPreferences(owned, mode);
            }
            private String databaseName(String name) { String owned = prefix + name; databaseNames.add(owned); return owned; }
            @Override public File getDatabasePath(String name) { return target.getDatabasePath(databaseName(name)); }
            @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(String name, int mode,
                    android.database.sqlite.SQLiteDatabase.CursorFactory factory) {
                return target.openOrCreateDatabase(databaseName(name), mode, factory);
            }
            @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(String name, int mode,
                    android.database.sqlite.SQLiteDatabase.CursorFactory factory, android.database.DatabaseErrorHandler handler) {
                return target.openOrCreateDatabase(databaseName(name), mode, factory, handler);
            }
        };
        assertTrue(ControllerWorkspaceTestFixture.setPin(context, "2468"));
        store = new RemoteStore(context, "peer.db");
        java.lang.reflect.Constructor<TaskRuntime> constructor = TaskRuntime.class.getDeclaredConstructor(Context.class, RemoteStore.class);
        constructor.setAccessible(true); runtime = constructor.newInstance(context, store);
        domId = RemoteProtocol.sha256(("dom" + prefix).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        subId = RemoteProtocol.sha256(("sub" + prefix).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        pair();
        context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", true).commit();
        LocalDateTime local = LocalDateTime.ofInstant(Instant.now().minusSeconds(120), ZoneOffset.UTC).withSecond(0).withNano(0);
        start = local.toInstant(ZoneOffset.UTC).toEpochMilli();
        task = new TaskDefinition(UUID.randomUUID().toString(), "Synthetic task", "Read", local,
                ZoneId.of("UTC"), 3_600_000, Set.of(), true, false, null);
    }
    @After public void cleanup() throws Throwable {
        Throwable failure = null;
        boolean[] drained = {runtime == null};
        failure = cleanupStep(failure, () -> {
            if (runtime == null) return;
            java.lang.reflect.Field executor = TaskRuntime.class.getDeclaredField("executor"); executor.setAccessible(true);
            ScheduledExecutorService worker = (ScheduledExecutorService) executor.get(runtime);
            worker.shutdown(); drained[0] = worker.awaitTermination(10, TimeUnit.SECONDS);
            assertTrue("Keep owned fixture files if its worker has not drained", drained[0]);
        });
        failure = cleanupStep(failure, () -> {
            if (!drained[0]) return;
            // Cancel admitted keys too: Android may not list a post immediately after accepting it.
            if (runtime != null) try (android.database.Cursor rows = runtime.store.getReadableDatabase().rawQuery(
                    "SELECT scope,id FROM effects WHERE kind='notification'", null)) {
                while (rows.moveToNext()) {
                    if (!ownedScopes.contains(rows.getString(0))) continue;
                    com.subhub.app.notifications.OptionalNotificationDispatch.cancelExact(context,
                            com.subhub.app.notifications.NotificationPreferences.Role.DOM,
                            com.subhub.app.notifications.NotificationPreferences.Event.TASK_REVIEW,
                            "tasks:" + rows.getString(0) + ":" + rows.getString(1), 1);
                }
            }
        });
        failure = cleanupStep(failure, () -> {
            if (!drained[0]) return;
            NotificationManager manager = target.getSystemService(NotificationManager.class);
            for (android.service.notification.StatusBarNotification notification : manager.getActiveNotifications()) {
                String tag = notification.getTag();
                if (tag != null) for (String scope : ownedScopes)
                    if (tag.startsWith("tasks:" + scope + ":")) manager.cancel(tag, notification.getId());
            }
        });
        failure = cleanupStep(failure, () -> { if (drained[0] && runtime != null) runtime.store.close(); });
        failure = cleanupStep(failure, () -> { if (drained[0] && store != null) store.close(); });
        if (drained[0]) {
            for (String name : new HashSet<>(databaseNames)) failure = cleanupStep(failure, () -> target.deleteDatabase(name));
            for (String name : new HashSet<>(preferenceNames)) failure = cleanupStep(failure, () -> target.deleteSharedPreferences(name));
        }
        failure = cleanupStep(failure, () -> {
            if (drained[0] && fixtureFiles != null && fixtureFiles.exists()) {
                assertEquals(target.getFilesDir().getCanonicalFile(), fixtureFiles.getCanonicalFile().getParentFile());
                try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.walk(fixtureFiles.toPath())) {
                    for (java.nio.file.Path path : (Iterable<java.nio.file.Path>) files.sorted(Comparator.reverseOrder())::iterator)
                        java.nio.file.Files.delete(path);
                }
            }
        });
        com.subhub.app.security.ControllerPinManager.initialize(target);
        if (failure != null) throw failure;
    }
    private interface CleanupStep { void run() throws Exception; }
    private static Throwable cleanupStep(Throwable first, CleanupStep step) {
        try { step.run(); } catch (Throwable failure) {
            if (first == null) return failure;
            if (first != failure) first.addSuppressed(failure);
        }
        return first;
    }
    private static Object invoke(Object receiver, java.lang.reflect.Method method, Object... args) throws Exception {
        try { return method.invoke(receiver, args); }
        catch (java.lang.reflect.InvocationTargetException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Error) throw (Error) cause;
            if (cause instanceof Exception) throw (Exception) cause;
            throw new AssertionError(cause);
        }
    }
    private Object peerMethod(String name, Class<?>[] types, Object... args) throws Exception {
        java.lang.reflect.Method method = RemoteStore.class.getDeclaredMethod(name, types); method.setAccessible(true);
        return invoke(store, method, args);
    }

    private void taskCapability(String capability, String value) throws Exception {
        for (String identity : List.of(domId, subId)) {
            peerMethod("putMetadata", new Class<?>[]{String.class, String.class, String.class, String.class},
                    identity, generation, capability, value);
        }
    }
    private void pair() throws Exception {
        long now = System.currentTimeMillis(); PairingInvite invite = PairingInvite.create(domId, "fixture", now);
        generation = invite.id;
        TimedPairingFixture.activeDom(store, invite, subId, "Synthetic Sub");
        TimedPairingFixture.activeSub(store, invite, subId, "Synthetic Dom");
        domPeer = store.peer(subId, generation); subPeer = store.peer(domId, generation);
        domScope = subId + "_" + generation; subScope = domId + "_" + generation;
        ownedScopes.add(domScope); ownedScopes.add(subScope);
    }
    private TaskRepository repository() throws Exception {
        return repository(RemotePersonRepository.id(domPeer));
    }

    private TaskRepository repository(com.subhub.app.people.PersonId person) throws Exception {
        java.lang.reflect.Constructor<TaskRepository> constructor = TaskRepository.class.getDeclaredConstructor(
                Context.class, com.subhub.app.people.PersonId.class, RemoteStore.class, TaskRuntime.class);
        constructor.setAccessible(true); return constructor.newInstance(context, person, store, runtime);
    }

    @Test public void settledRecurringSweepMeasuresProjectionCostWithoutChangingTheLedger() throws Exception {
        muteSweepNotices();
        ZoneId zone = ZoneId.of("America/New_York");
        ZonedDateTime settled = ZonedDateTime.now(zone).minusHours(6);
        LocalDate last = settled.toLocalDate();
        LocalDate first = last.minusDays(119);
        LocalTime time = settled.toLocalTime().withSecond(0).withNano(0);
        JSONArray incoming = new JSONArray();
        long sequence = 0;
        for (int series = 0; series < 8; series++) {
            TaskDefinition daily = new TaskDefinition("settled-" + series, "Settled", "", first.atTime(time),
                    zone, 60_000L, EnumSet.allOf(DayOfWeek.class), false, false, null);
            assertTrue(runtime.store.append(subScope, sweepCreate(daily), true, false));
            for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1)) {
                long end = daily.end(day).toEpochMilli();
                TaskAction skip = new TaskAction("settled-skip-" + sequence, daily.id, TaskAction.Kind.SKIP,
                        day, end, "", "", List.of(), null);
                incoming.put(new JSONObject().put("seq", ++sequence).put("action", skip.wireJson()));
                if (incoming.length() == TaskStore.PAGE_SIZE) {
                    assertEquals(sequence, runtime.store.receive(subScope, incoming, false, false));
                    incoming = new JSONArray();
                }
            }
        }
        if (incoming.length() > 0) assertEquals(sequence, runtime.store.receive(subScope, incoming, false, false));
        assertEquals(960L, sequence);

        TaskRepository.Target sub = new TaskRepository.Target(subScope, subPeer);
        runtime.sweep(sub);
        runtime.sweep(sub);
        assertTrue(runtime.store.pending(subScope).isEmpty());
        assertTrue(runtime.store.pendingNotices(subScope).isEmpty());
        String before = RemoteProtocol.canonical(runtime.store.load(subScope).json());
        long writes = sweepRows("SELECT COUNT(*) FROM journal WHERE scope=?", subScope);
        int repetitions = 6;
        long cpuStart = android.os.Debug.threadCpuTimeNanos();
        android.os.Trace.beginSection("SubHubTaskSweepSettled");
        try {
            for (int pass = 0; pass < repetitions; pass++) runtime.sweep(sub);
        } finally {
            android.os.Trace.endSection();
        }
        long cpuNanos = android.os.Debug.threadCpuTimeNanos() - cpuStart;
        assertTrue(cpuNanos > 0);
        assertEquals(before, RemoteProtocol.canonical(runtime.store.load(subScope).json()));
        assertEquals(writes, sweepRows("SELECT COUNT(*) FROM journal WHERE scope=?", subScope));
        assertEquals(sequence, runtime.store.received(subScope));
        assertTrue(runtime.store.pending(subScope).isEmpty());
        assertTrue(runtime.store.pendingNotices(subScope).isEmpty());
        android.util.Log.i("SubHubTaskSweepCompare", "settledSweeps=" + repetitions
                + " historicalActions=" + sequence + " threadCpuNanos=" + cpuNanos);
    }

    @Test public void recurringSweepRecoversCommittedTimeoutsAndEffectsWithoutReplay() throws Exception {
        muteSweepNotices();
        ZoneId zone = ZoneOffset.UTC;
        ZonedDateTime sample = ZonedDateTime.now(zone);
        LocalDate first = sample.toLocalDate().minusDays(80);
        LocalDateTime recently = sample.toLocalDateTime().minusHours(5).withSecond(0).withNano(0);
        TaskDefinition failure = new TaskDefinition("fixture-failure", "Failure", "", recently, zone,
                3_600_000L, Set.of(), false, true, null);
        TaskDefinition overlap = new TaskDefinition("fixture-overlap", "Overlap", "", recently.minusDays(1), zone,
                TimeUnit.DAYS.toMillis(3), Set.of(), false, false, null);
        TaskDefinition daily = new TaskDefinition("fixture-recurring", "Recurring", "", first.atStartOfDay(), zone,
                60_000L, EnumSet.allOf(DayOfWeek.class), false, false, null);
        for (TaskDefinition definition : List.of(failure, overlap, daily)) {
            assertTrue(runtime.store.append(subScope, sweepCreate(definition), true, false));
        }
        LocalDate proofDay = first.plusDays(2);
        TaskAction proof = new TaskAction("fixture-timely-proof", daily.id, TaskAction.Kind.SUBMIT,
                proofDay, daily.start(proofDay).toEpochMilli() + 1_000L, "Complete", "", List.of(), null);
        assertTrue(runtime.store.append(subScope, proof, false, false));
        assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit()
                .putLong("tasks_resume_after", daily.end(first).toEpochMilli()).commit());
        TaskRepository.Target sub = new TaskRepository.Target(subScope, subPeer);
        String journalCount = "SELECT COUNT(*) FROM journal WHERE scope=?";
        String completedEffects = "SELECT COUNT(*) FROM effects WHERE scope=? AND kind=? AND done=1";
        long seeded = sweepRows(journalCount, subScope);

        runtime.sweep(sub);
        TaskEngine firstPass = runtime.store.load(subScope);
        assertEquals(64, sweepRows(journalCount, subScope) - seeded);
        assertEquals(TaskEngine.Status.SKIPPED, firstPass.occurrence(daily.id, first, sample.toInstant().toEpochMilli()).status);
        assertEquals(TaskEngine.Status.PENDING, firstPass.occurrence(daily.id, proofDay, sample.toInstant().toEpochMilli()).status);
        assertEquals(TaskEngine.Status.TIMED_OUT,
                firstPass.occurrence(failure.id, recently.toLocalDate(), sample.toInstant().toEpochMilli()).status);
        assertEquals(1, sweepRows(completedEffects, subScope, "failure"));
        assertEquals(1, sweepRows(completedEffects, subScope, "sub_started"));
        assertEquals(1L, taskFailureReceipts());
        assertTrue(runtime.store.pending(subScope).isEmpty());

        // Reopen the real SQLite projection after a pass that intentionally leaves a backlog.
        runtime.store.close();
        runtime.sweep(sub);
        TaskEngine recovered = runtime.store.load(subScope);
        assertEquals(TaskEngine.Status.TIMED_OUT, recovered.occurrence(daily.id,
                sample.toLocalDate().minusDays(1), sample.toInstant().toEpochMilli()).status);
        assertEquals(proof.id, recovered.occurrence(daily.id, proofDay, sample.toInstant().toEpochMilli()).submission.id);
        long caughtUp = sweepRows(journalCount, subScope);
        assertTrue(caughtUp > seeded + 64);
        runtime.sweep(sub);
        assertEquals(caughtUp, sweepRows(journalCount, subScope));
        assertEquals(1, sweepRows(completedEffects, subScope, "failure"));
        assertEquals(1, sweepRows(completedEffects, subScope, "sub_started"));
        assertEquals(1L, taskFailureReceipts());
        assertTrue(runtime.store.pending(subScope).isEmpty());
        assertTrue(runtime.store.pendingNotices(subScope).isEmpty());
    }

    private void muteSweepNotices() {
        // The wrapped context owns these preferences. Do not clear global Android notices.
        assertTrue(context.getSharedPreferences(NotificationPreferences.STORE, Context.MODE_PRIVATE).edit()
                .putBoolean(NotificationPreferences.key(NotificationPreferences.Role.SUB, NotificationPreferences.Event.TASKS), false)
                .commit());
    }

    private long taskFailureReceipts() {
        return context.getSharedPreferences(PenanceManager.PREFS_NAME, Context.MODE_PRIVATE).getAll().keySet()
                .stream().filter(key -> key.startsWith("task_failure_receipt_")).count();
    }

    private static TaskAction sweepCreate(TaskDefinition definition) {
        long beforeStart = definition.start(definition.firstStart.toLocalDate()).toEpochMilli() - 1_000L;
        return new TaskAction("create-" + definition.id, definition.id, TaskAction.Kind.CREATE, null, beforeStart,
                "", "", List.of(), definition);
    }

    private long sweepRows(String sql, String... arguments) {
        try (android.database.Cursor rows = runtime.store.getReadableDatabase().rawQuery(sql, arguments)) {
            assertTrue(rows.moveToFirst());
            return rows.getLong(0);
        }
    }

    private boolean exchangeTasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
        return exchangeTasks(connection, peer, deadline, PeerSyncLane.COMBINED);
    }

    private boolean exchangeTasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            PeerSyncLane lane) throws Exception {
        return exchangeTasks(connection, peer, deadline, lane, () -> {});
    }

    private boolean exchangeTasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            PeerSyncLane lane, Runnable requestMedia) throws Exception {
        return exchangeTasks(connection, peer, deadline, lane, requestMedia, false);
    }

    private boolean exchangeTasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            PeerSyncLane lane, Runnable requestMedia, boolean extendedMediaBurst) throws Exception {
        return exchangeTasks(connection, peer, deadline, lane, requestMedia, extendedMediaBurst, false);
    }

    private boolean exchangeTasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline,
            PeerSyncLane lane, Runnable requestMedia, boolean extendedMediaBurst, boolean syncBlocks) throws Exception {
        java.lang.reflect.Constructor<TaskPeer> constructor = TaskPeer.class.getDeclaredConstructor(
                TaskRuntime.class, PeerTransport.Connection.class, RemoteStore.Peer.class, long.class);
        constructor.setAccessible(true);
        TaskPeer selected = constructor.newInstance(runtime, connection, peer, deadline);
        java.lang.reflect.Field selectedLane = TaskPeer.class.getDeclaredField("lane");
        selectedLane.setAccessible(true);
        selectedLane.set(selected, lane);
        java.lang.reflect.Field mediaPending = TaskPeer.class.getDeclaredField("mediaPending");
        mediaPending.setAccessible(true);
        mediaPending.set(selected, requestMedia);
        java.lang.reflect.Field extended = TaskPeer.class.getDeclaredField("extendedMediaBurst");
        extended.setAccessible(true);
        extended.set(selected, extendedMediaBurst);
        java.lang.reflect.Field blocks = TaskPeer.class.getDeclaredField("syncBlocks");
        blocks.setAccessible(true);
        blocks.set(selected, syncBlocks && lane == PeerSyncLane.INTERACTIVE);
        java.lang.reflect.Method exchange = TaskPeer.class.getDeclaredMethod("exchange"); exchange.setAccessible(true);
        return (boolean) invoke(selected, exchange);
    }
    private void create() throws Exception {
        runtime.store.append(domScope, new TaskAction("create", task.id, TaskAction.Kind.CREATE, null, start - 1000,
                "", "", List.of(), task), true, false);
    }
    @Test public void remoteProofIsPendingUntilSyncedAndCorruptBytesAreUnavailable() throws Exception {
        create();
        session(true, new AtomicInteger());
        byte[] bytes = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", 0);
        TaskAttachment proof = new TaskAttachment(RemoteProtocol.sha256(bytes), "image/gif", bytes.length);
        TaskAction submission = new TaskAction("pending-proof", task.id, TaskAction.Kind.SUBMIT,
                task.firstStart.toLocalDate(), start + 60_000, "Done", "", List.of(proof), null);
        assertTrue(runtime.store.append(subScope, submission, false, false));
        runtime.store.receive(domScope, runtime.store.outgoing(subScope, 0), false, true);
        boolean wasDom = com.subhub.app.security.ControllerPinManager.isDomModeActive();
        try {
            ControllerWorkspaceTestFixture.selectDom();
            TaskRepository repo = repository();
            assertThrows(TaskMediaActivity.PendingSyncException.class,
                    () -> TaskMediaActivity.resolve(repo, proof, domScope, true));

            RemoteAssets source = runtime.assets(subScope);
            source.reserve(proof.hash, proof.length);
            source.append(proof.hash, 0, bytes);
            source.finish(proof.hash);
            session(true, new AtomicInteger());
            File received = TaskMediaActivity.resolve(repo, proof, domScope, true);
            assertArrayEquals(bytes, java.nio.file.Files.readAllBytes(received.toPath()));

            java.nio.file.Files.write(received.toPath(), new byte[]{0});
            IOException unavailable = assertThrows(IOException.class,
                    () -> TaskMediaActivity.resolve(repo, proof, domScope, true));
            assertFalse(unavailable instanceof TaskMediaActivity.PendingSyncException);
        } finally {
            if (wasDom) ControllerWorkspaceTestFixture.selectDom();
            else com.subhub.app.security.ControllerPinManager.enterSubMode();
        }
    }

    @Test public void taskContinuationTracksCommittedPagesAndStopsOnceTheBacklogDrains() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < TaskStore.PAGE_SIZE + 2; i++) {
            String id = UUID.randomUUID().toString();
            TaskDefinition queued = new TaskDefinition(id, "Synthetic task " + i, "Read",
                    task.firstStart, ZoneId.of("UTC"), 3_600_000, Set.of(), true, false, null);
            assertTrue(runtime.store.append(domScope, new TaskAction("create-" + i, id, TaskAction.Kind.CREATE,
                    null, start - 1000, "", "", List.of(), queued), true, false));
        }
        assertArrayEquals(new boolean[]{false, false}, session(false, calls));
        assertEquals(0, runtime.store.received(subScope));
        assertArrayEquals(new boolean[]{true, true}, session(true, calls));
        assertEquals(TaskStore.PAGE_SIZE, runtime.store.received(subScope));
        assertArrayEquals(new boolean[]{false, false}, session(true, calls));
        assertEquals(TaskStore.PAGE_SIZE + 2, runtime.store.received(subScope));
        assertArrayEquals(new boolean[]{false, false}, session(true, calls));
        assertEquals(TaskStore.PAGE_SIZE + 2, runtime.store.received(subScope));
    }

    @Test public void compactTaskPagesSkipIdleDirectionsAndRetainTheCommittedCheckpointAcrossReconnect() throws Exception {
        List<String> frames = Collections.synchronizedList(new ArrayList<>());
        assertArrayEquals(new boolean[]{false, false}, observedTaskLane(true, frames, false));
        assertEquals(List.of("tasks_status", "tasks_status:compact", "tasks_actions"), frames);
        assertEquals(0, runtime.store.received(subScope));

        for (int i = 0; i <= TaskStore.PAGE_SIZE; i++) assignmentAttachment("compact-task-" + i, null);
        frames.clear();
        assertArrayEquals(new boolean[]{true, true}, observedTaskLane(true, frames, false));
        assertEquals(TaskStore.PAGE_SIZE, runtime.store.received(subScope));
        assertEquals(5, frames.size());
        assertEquals(2, frames.stream().filter(frame -> frame.startsWith("tasks_actions")).count());

        frames.clear();
        assertThrows(EOFException.class, () -> observedTaskLane(true, frames, true));
        assertEquals(4, frames.size());
        assertTrue(frames.contains("tasks_actions:compact"));
        assertEquals(TaskStore.PAGE_SIZE + 1, runtime.store.received(subScope));
        rebootTaskRuntime();
        frames.clear();
        assertArrayEquals(new boolean[]{false, false}, observedTaskLane(true, frames, false));
        assertEquals(List.of("tasks_status", "tasks_status:compact", "tasks_actions"), frames);
        assertEquals(0, runtime.store.pendingPeerActions(domScope));
        assertEquals(TaskStore.PAGE_SIZE + 1, runtime.store.load(subScope).definitions().size());

        frames.clear();
        assertArrayEquals(new boolean[]{false, false}, observedTaskLane(false, frames, false));
        assertEquals(List.of("tasks_status", "tasks_status", "tasks_actions", "tasks_actions"), frames);
    }

    @Test public void compactTaskStatusWithholdsQueuedWatermarksUntilBothRolesAllow() throws Exception {
        List<String> frames = Collections.synchronizedList(new ArrayList<>());
        create();
        assertEquals(1, runtime.store.pendingPeerActions(domScope));
        assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", false).commit());
        assertArrayEquals(new boolean[]{false, false}, observedTaskLane(true, frames, false));
        assertEquals(List.of("tasks_status", "tasks_status"), frames);
        assertEquals(0, runtime.store.received(subScope));
        assertEquals(1, runtime.store.pendingPeerActions(domScope));

        assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", true).commit());
        observedTaskLane(true, frames, false);
        var date = task.firstStart.toLocalDate();
        assertTrue(runtime.store.append(subScope, new TaskAction("private-proof", task.id, TaskAction.Kind.SUBMIT, date,
                start + 1_000, "Synthetic proof", "", List.of(), null), false, false));
        assertTrue(runtime.store.append(domScope, new TaskAction("pending-cancel", task.id, TaskAction.Kind.CANCEL_ONCE,
                date, start + 2_000, "", "", List.of(), null), true, false));
        assertEquals(1, runtime.store.pendingPeerActions(subScope));
        frames.clear();
        // The Dom rejects its unsupported cancellation while the Sub has a private pending submission.
        assertArrayEquals(new boolean[]{false, false}, observedTaskLane(true, frames, false));
        assertEquals(List.of("tasks_status", "tasks_status"), frames);
        assertEquals(0, runtime.store.received(domScope));
        assertEquals(1, runtime.store.received(subScope));
        assertEquals(1, runtime.store.pendingPeerActions(subScope));
    }

    private boolean[] observedTaskLane(boolean syncBlocks, List<String> frames, boolean dropSubReceipt) throws Exception {
        return observedTaskLane(syncBlocks, frames, dropSubReceipt, () -> {});
    }

    private boolean[] observedTaskLane(boolean syncBlocks, List<String> frames, boolean dropSubReceipt,
            Runnable beforeSubActions) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Socket domSocket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
                Socket subSocket = server.accept()) {
            Future<Boolean> sub = worker.submit(() -> exchangeTasks(
                    connection(subSocket, domId, frames, dropSubReceipt, beforeSubActions), subPeer,
                    deadline, PeerSyncLane.INTERACTIVE, () -> {}, false, syncBlocks));
            try {
                boolean dom = exchangeTasks(connection(domSocket, subId, frames, false), domPeer,
                        deadline, PeerSyncLane.INTERACTIVE, () -> {}, false, syncBlocks);
                return new boolean[]{dom, sub.get(18, TimeUnit.SECONDS)};
            } catch (EOFException closed) {
                if (dropSubReceipt) {
                    Throwable receiver = assertThrows(ExecutionException.class, () -> sub.get(18, TimeUnit.SECONDS)).getCause();
                    assertEquals("Fixture lost task receipt", receiver.getMessage());
                }
                throw closed;
            }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void senderContinuesAfterAFullCompletedLegacyAttachmentPage() throws Exception {
        int requestLimit = 16;
        List<String> hashes = new ArrayList<>();
        RemoteAssets source = runtime.assets(domScope), received = runtime.assets(subScope);
        for (int i = 0; i <= requestLimit; i++) {
            byte[] bytes = {(byte) 137, 80, 78, 71, 13, 10, 26, 10, (byte) i};
            String hash = RemoteProtocol.sha256(bytes);
            hashes.add(hash);
            source.reserve(hash, bytes.length);
            source.append(hash, 0, bytes);
            source.finish(hash);
            String id = UUID.randomUUID().toString();
            TaskDefinition queued = new TaskDefinition(id, "Synthetic task " + i, "Read", task.firstStart,
                    task.zone, task.durationMillis, task.weekdays, task.allowRefusal, task.failureTribute,
                    new TaskAttachment(hash, "image/png", bytes.length));
            assertTrue(runtime.store.append(domScope, new TaskAction("media-task-" + i, id, TaskAction.Kind.CREATE,
                    null, start - 1000, "", "", List.of(), queued), true, false));
        }
        long head = runtime.store.receive(subScope, runtime.store.outgoing(domScope, 0), true, false);
        assertEquals(requestLimit + 1, head);
        assertFalse(runtime.store.hasOutgoingAfter(domScope, head));

        AtomicInteger calls = new AtomicInteger();
        assertArrayEquals(new boolean[]{true, false}, session(true, calls, false));
        int completed = 0;
        for (String hash : hashes) if (received.isComplete(hash)) completed++;
        assertEquals(requestLimit, completed);
        assertArrayEquals(new boolean[]{false, false}, session(true, calls, false));
        for (String hash : hashes) assertTrue(received.isComplete(hash));
        assertEquals(head, runtime.store.received(subScope));
        assertArrayEquals(new boolean[]{false, false}, session(true, calls, false));
    }

    @Test public void revisedTaskPageWaitsForCompatibleLedgerAndRewardReceipt() throws Exception {
        taskCapability("tasks_version", "1");
        taskCapability(TaskPeer.EDIT_CAPABILITY, "1");
        var frames = Collections.synchronizedList(new ArrayList<String>());
        long now = System.currentTimeMillis();
        LocalDate today = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneOffset.UTC);
        LocalDate tomorrow = today.plusDays(1);
        Set<DayOfWeek> daily = EnumSet.allOf(DayOfWeek.class);
        TaskDefinition original = new TaskDefinition("routine-revision-fixture", "Read", "Synthetic routine",
                today.atTime(22, 0), ZoneOffset.UTC, 3_600_000L, daily, false, false, null, 0, 0, false);
        TaskAction initial = new TaskAction("baseline-routine", original.id, TaskAction.Kind.CREATE, null,
                now - 1_000, "", "", List.of(), original);
        assertTrue(runtime.store.append(domScope, initial, true, false));
        observedTaskLane(true, frames, false);
        assertEquals(1, runtime.store.received(subScope));

        TaskDefinition update = new TaskDefinition(original.id, original.title, original.text, today.atTime(20, 0),
                original.zone, 1_800_000L, Set.of(tomorrow.getDayOfWeek()), false, false, null, 13, 0, true);
        TaskAction change = new TaskAction("revision-quoted-reward", original.id, TaskAction.Kind.REVISE, tomorrow,
                now, "", "", List.of(), update, initial.id);
        assertTrue(runtime.store.append(domScope, change, true, false));
        JSONArray unsupported = new JSONArray().put(new JSONObject().put("seq", 2)
                .put("action", change.wireJson(true)));
        assertThrows(SecurityException.class, () -> runtime.store.receive(subScope, unsupported,
                true, false, true, false, false, false));

        frames.clear();
        assertArrayEquals(new boolean[]{false, false}, observedTaskLane(true, frames, false));
        assertEquals(List.of("tasks_status", "tasks_status"), frames);
        assertEquals(1, runtime.store.received(subScope));

        taskCapability(TaskPeer.REVISION_CAPABILITY, "1");
        frames.clear();
        assertArrayEquals(new boolean[]{false, false}, observedTaskLane(true, frames, false));
        assertEquals(List.of("tasks_status", "tasks_status"), frames);
        assertEquals(1, runtime.store.received(subScope));
        assertThrows(SecurityException.class, () -> runtime.store.receive(subScope, unsupported,
                true, false, true, false, true, false));
        assertEquals(1, runtime.store.received(subScope));

        taskCapability(com.subhub.app.points.PointsPeer.CAPABILITY, "1");
        observedTaskLane(true, frames, false);
        assertEquals(2, runtime.store.received(subScope));
        TaskEngine received = runtime.store.load(subScope);
        TaskEngine.Occurrence next = received.occurrence(original.id, tomorrow, now);
        assertEquals(original.occurrenceId(tomorrow), next.id);
        assertEquals(change.id, next.revisionId);
        assertEquals(13, next.task.pointsReward);
        assertFalse(next.task.autoApprove);
        assertEquals(original.start(today), received.occurrence(original.id, today, now).task.start(today));
    }

    @Test public void automaticApprovalFromOneSubmissionRequestsExactlyOneFollowup() throws Exception {
        var frames = Collections.synchronizedList(new ArrayList<String>());
        TaskDefinition automatic = new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone,
                task.durationMillis, task.weekdays, task.allowRefusal, task.failureTribute, task.attachment, 12, 0, true);
        assertTrue(runtime.store.append(domScope, new TaskAction("auto-create", automatic.id, TaskAction.Kind.CREATE,
                null, start - 1_000, "", "", List.of(), automatic), true, false));
        observedTaskLane(true, frames, false);
        LocalDate date = automatic.firstStart.toLocalDate();
        assertFalse(runtime.store.load(subScope).occurrence(automatic.id, date, start).task.autoApprove);
        TaskAction submission = new TaskAction("sparse-auto-submission", automatic.id, TaskAction.Kind.SUBMIT,
                date, start + 60_000, "Synthetic proof", "", List.of(), null);
        assertTrue(runtime.store.append(subScope, submission, false, false));

        assertArrayEquals(new boolean[]{true, false}, observedTaskLane(true, frames, false));
        TaskEngine dom = runtime.store.load(domScope);
        assertEquals(TaskEngine.Status.ACCEPTED, dom.occurrence(automatic.id, date, start).status);
        assertEquals(12, TaskRuntime.approvedPoints(dom).get(0).amount());
        assertEquals(TaskEngine.Status.PENDING,
                runtime.store.load(subScope).occurrence(automatic.id, date, start).status);

        assertArrayEquals(new boolean[]{false, false}, observedTaskLane(true, frames, false));
        assertEquals(TaskEngine.Status.ACCEPTED,
                runtime.store.load(subScope).occurrence(automatic.id, date, start).status);
        assertArrayEquals(new boolean[]{false, false}, observedTaskLane(true, frames, false));
        assertEquals(1, TaskRuntime.approvedPoints(runtime.store.load(domScope)).size());
        assertEquals(0, runtime.store.pendingPeerActions(domScope));
    }

    @Test public void pendingDomRemovalRefusesAdmittedSubmissionBeforeReceiptOrApproval() throws Exception {
        var frames = Collections.synchronizedList(new ArrayList<String>());
        TaskDefinition automatic = new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone,
                task.durationMillis, task.weekdays, task.allowRefusal, task.failureTribute, task.attachment, 12, 0, true);
        assertTrue(runtime.store.append(domScope, new TaskAction("removal-auto-create", automatic.id,
                TaskAction.Kind.CREATE, null, start - 1_000, "", "", List.of(), automatic), true, false));
        observedTaskLane(true, frames, false);
        LocalDate date = automatic.firstStart.toLocalDate();
        assertTrue(runtime.store.append(subScope, new TaskAction("removal-late-submission", automatic.id,
                TaskAction.Kind.SUBMIT, date, start + 60_000, "Synthetic proof", "", List.of(), null), false, false));

        var fixtureSettings = context.getSharedPreferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME,
                Context.MODE_PRIVATE);
        frames.clear();
        SecurityException rejected = assertThrows(SecurityException.class,
                () -> observedTaskLane(true, frames, false, () -> {
                    // This fixture owns its preferences. Model the persisted removal fence before cleanup/tombstones.
                    synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                        assertTrue(fixtureSettings.edit().putBoolean("local_dom_removal_pending", true).commit());
                        assertTrue(com.subhub.app.security.DeviceRolePreferences.isLocalDomRemovalPending(context));
                    }
                }));
        assertEquals("Dom workspace changed", rejected.getMessage());
        assertEquals(RemoteStore.State.ACTIVE, store.peer(subId, generation).state);
        assertEquals(0, runtime.store.received(domScope));
        assertEquals(1, runtime.store.outgoingThrough(domScope));
        TaskEngine dom = runtime.store.load(domScope);
        assertEquals(TaskEngine.Status.ACTIVE, dom.occurrence(automatic.id, date, start).status);
        assertTrue(TaskRuntime.approvedPoints(dom).isEmpty());
        assertFalse(frames.contains("tasks_receipt"));
    }

    @Test public void newPeersNegotiateTasksOldPeersSkipThemAndReconnectKeepsOneRequestNotification() throws Exception {
        if (android.os.Build.VERSION.SDK_INT >= 33) assertEquals(
                "The coordinator must grant notification permission before this OS-delivery fixture",
                android.content.pm.PackageManager.PERMISSION_GRANTED,
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS));
        create(); AtomicInteger calls = new AtomicInteger();
        session(false, calls); assertEquals(0, calls.get()); assertTrue(runtime.store.load(subScope).definitions().isEmpty());
        session(true, calls); assertEquals(2, calls.get()); assertEquals(1, runtime.store.load(subScope).definitions().size());
        TaskAction outside = new TaskAction("outside", task.id, TaskAction.Kind.OUTSIDE, task.firstStart.toLocalDate(),
                System.currentTimeMillis(), "", "", List.of(), null);
        runtime.store.append(subScope, outside, false, false);
        session(true, calls); session(true, calls);
        assertEquals(TaskEngine.Status.PENDING, runtime.store.load(domScope).occurrence(task.id, outside.date, outside.at).status);
        assertTrue(runtime.store.pending(domScope).isEmpty());
        long notifications = Arrays.stream(context.getSystemService(NotificationManager.class).getActiveNotifications())
                .filter(n -> ("tasks:" + domScope + ":outside").equals(n.getTag())).count();
        assertEquals(1, notifications);
    }

    @Test public void noDeadlineCreationWaitsForCompatibleHandshakeAndDurableReceipt() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        RemoteSession.Hooks modern = hooks(true, calls, true, true);
        RemoteSession.Hooks legacy = hooks(true, calls, true);
        session(modern, modern, null);
        assertTrue(TaskPeer.noDeadlineSupported(store, domPeer));
        assertTrue(TaskPeer.noDeadlineSupported(store, subPeer));

        TaskDefinition open = new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone,
                TaskDefinition.NO_DURATION_MILLIS, task.weekdays, task.allowRefusal, task.failureTribute, null);
        TaskAction create = new TaskAction("no-deadline-create", open.id, TaskAction.Kind.CREATE, null,
                start - 1_000, "", "", List.of(), open);
        assertTrue(runtime.store.append(domScope, create, true, false));
        JSONArray unsupported = new JSONArray().put(new JSONObject().put("seq", 1).put("action", create.wireJson()));
        assertThrows(SecurityException.class, () -> runtime.store.outgoing(domScope, 0));
        assertThrows(SecurityException.class, () -> runtime.store.receive(subScope, unsupported, true, false));

        var frames = Collections.synchronizedList(new ArrayList<String>());
        int previous = calls.get();
        session(modern, legacy, frames);
        assertEquals("Both peers still support Tasks", previous + 2, calls.get());
        assertFalse(TaskPeer.noDeadlineSupported(store, domPeer));
        assertFalse(TaskPeer.noDeadlineSupported(store, subPeer));
        assertEquals(List.of("tasks_status", "tasks_status"),
                frames.stream().filter(type -> type.startsWith("tasks_"))
                        .collect(java.util.stream.Collectors.toList()));
        try (TaskStore reopened = new TaskStore(context)) {
            assertEquals(1, reopened.pendingPeerActions(domScope));
            assertEquals(0, reopened.received(subScope));
            assertTrue(reopened.load(subScope).definitions().isEmpty());
        }

        frames.clear();
        session(modern, modern, frames);
        assertTrue(TaskPeer.noDeadlineSupported(store, domPeer));
        assertTrue(TaskPeer.noDeadlineSupported(store, subPeer));
        assertTrue(frames.contains("tasks_actions"));
        assertTrue(frames.contains("tasks_receipt"));
        session(modern, modern, null);
        try (TaskStore reopened = new TaskStore(context)) {
            assertEquals(0, reopened.pendingPeerActions(domScope));
            assertEquals(1, reopened.received(subScope));
            assertEquals(1, reopened.load(subScope).definitions().size());
            LocalDate date = open.firstStart.toLocalDate();
            TaskEngine.Occurrence persisted = reopened.load(subScope).occurrence(open.id, date,
                    start + TimeUnit.DAYS.toMillis(7));
            assertEquals(TaskEngine.Status.ACTIVE, persisted.status);
            assertFalse(persisted.task.hasDeadline());
            assertNull(persisted.task.end(date));
        }
    }

    @Test public void lateTaskTermsAndProofWaitForCompatibleReconnectWithoutPayingReward() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        RemoteSession.Hooks modern = hooks(true, calls, true, false, true);
        RemoteSession.Hooks legacy = hooks(true, calls, true);
        session(modern, modern, null);
        assertTrue(TaskPeer.lateSubmissionsSupported(store, domPeer));
        assertTrue(TaskPeer.lateSubmissionsSupported(store, subPeer));

        TaskDefinition late = new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone,
                60_000, task.weekdays, task.allowRefusal, false, null, 25, 0, false, true);
        TaskAction create = new TaskAction("late-create", late.id, TaskAction.Kind.CREATE, null,
                start - 1_000, "", "", List.of(), late);
        assertTrue(runtime.store.append(domScope, create, true, false));
        JSONArray unsupported = new JSONArray().put(new JSONObject().put("seq", 1).put("action", create.wireJson()));
        assertThrows(SecurityException.class, () -> runtime.store.outgoing(domScope, 0));
        assertThrows(SecurityException.class, () -> runtime.store.receive(subScope, unsupported, true, false));

        var frames = Collections.synchronizedList(new ArrayList<String>());
        session(modern, legacy, frames);
        assertOnlyTaskStatus(frames);
        try (TaskStore reopened = new TaskStore(context)) {
            assertEquals(1, reopened.pendingPeerActions(domScope));
            assertEquals(0, reopened.received(subScope));
            assertTrue(reopened.load(subScope).definitions().isEmpty());
        }

        session(modern, modern, null);
        assertTrue(TaskPeer.lateSubmissionsSupported(store, domPeer));
        assertTrue(TaskPeer.lateSubmissionsSupported(store, subPeer));
        LocalDate date = late.firstStart.toLocalDate();
        long afterDeadline = late.end(date).toEpochMilli() + 1_000;
        TaskEngine.Occurrence terms = runtime.store.load(subScope).occurrence(late.id, date, afterDeadline);
        assertTrue(terms.task.allowLateSubmission);
        TaskAction proof = new TaskAction("late-proof", late.id, TaskAction.Kind.SUBMIT, date,
                afterDeadline, "Completed after the deadline", "", List.of(), null);
        assertTrue(runtime.store.append(subScope, proof, false, false));

        frames.clear();
        session(legacy, modern, frames);
        assertOnlyTaskStatus(frames);
        assertThrows(SecurityException.class, () -> runtime.store.outgoing(subScope, 0));
        assertEquals(1, runtime.store.pendingPeerActions(subScope));
        assertEquals(0, runtime.store.received(domScope));

        session(modern, modern, null);
        session(modern, modern, null);
        TaskEngine.Occurrence pending = runtime.store.load(domScope).occurrence(late.id, date, afterDeadline);
        assertEquals(TaskEngine.Status.PENDING, pending.status);
        assertEquals(proof.id, pending.submission.id);
        assertTrue(pending.lateSubmission());
        TaskAction accept = new TaskAction("late-approve", late.id, TaskAction.Kind.ACCEPT, date,
                System.currentTimeMillis(), "", proof.id, List.of(), null);
        assertTrue(runtime.store.append(domScope, accept, true, false));
        session(modern, modern, null);
        session(modern, modern, null);
        try (TaskStore reopened = new TaskStore(context)) {
            assertEquals(0, reopened.pendingPeerActions(domScope));
            assertEquals(0, reopened.pendingPeerActions(subScope));
            assertEquals(1, reopened.received(domScope));
            assertEquals(2, reopened.received(subScope));
            TaskEngine.Occurrence accepted = reopened.load(subScope).occurrence(late.id, date, accept.at);
            assertEquals(TaskEngine.Status.ACCEPTED, accepted.status);
            assertTrue(accepted.lateSubmission());
            TaskEngine author = reopened.load(domScope);
            assertEquals(25, author.occurrence(late.id, date, accept.at).task.pointsReward);
            assertTrue(TaskRuntime.approvedPoints(author).isEmpty());
        }
    }

    private void assertOnlyTaskStatus(List<String> frames) {
        assertFalse(TaskPeer.lateSubmissionsSupported(store, domPeer));
        assertFalse(TaskPeer.lateSubmissionsSupported(store, subPeer));
        assertEquals(List.of("tasks_status", "tasks_status"),
                frames.stream().filter(type -> type.startsWith("tasks_"))
                        .collect(java.util.stream.Collectors.toList()));
    }

    @Test public void existingLateJournalReceiptSurvivesMidnightCutoff() throws Exception {
        LocalDate date = LocalDate.of(2026, 10, 19);
        TaskDefinition late = new TaskDefinition(task.id, task.title, task.text, date.atTime(9, 0), task.zone,
                60_000, Set.of(), false, true, null, 25, 0, false, true);
        TaskAction create = new TaskAction("legacy-late-create", late.id, TaskAction.Kind.CREATE, null,
                late.start(date).toEpochMilli() - 1, "", "", List.of(), late);
        assertTrue(runtime.store.append(domScope, create, true, false));
        transferLatePage(domScope, subScope, 0, true);

        long afterCutoff = late.lateSubmissionCutoff(date).toEpochMilli() + 1;
        TaskAction proof = new TaskAction("legacy-late-proof", late.id, TaskAction.Kind.SUBMIT, date,
                afterCutoff, "Recorded before the upgrade", "", List.of(), null);
        assertThrows(IllegalStateException.class, () -> runtime.store.append(subScope, proof, false, false));
        assertEquals(0, runtime.store.pendingPeerActions(subScope));
        JSONArray alreadyRecordedByOldPeer = new JSONArray().put(new JSONObject().put("seq", 1).put("action", proof.wireJson()));
        assertEquals(1, runtime.store.receive(domScope, alreadyRecordedByOldPeer, false, false,
                false, false, false, false, false, true));
        try (TaskStore reopened = new TaskStore(context)) {
            assertEquals(1, reopened.receive(domScope, alreadyRecordedByOldPeer, false, false,
                    false, false, false, false, false, true));
            TaskEngine.Occurrence pending = reopened.load(domScope).occurrence(late.id, date, afterCutoff);
            assertEquals(TaskEngine.Status.PENDING, pending.status);
            assertEquals(proof.id, pending.submission.id);
            assertTrue(pending.lateSubmission());
            assertFalse(pending.canSubmit(afterCutoff));

            TaskAction review = new TaskAction("legacy-late-review", late.id, TaskAction.Kind.ACCEPT, date,
                    afterCutoff + 1, "", proof.id, List.of(), null);
            assertTrue(reopened.append(domScope, review, true, false));
            TaskEngine reviewed = reopened.load(domScope);
            TaskEngine.Occurrence accepted = reviewed.occurrence(late.id, date, afterCutoff + 1);
            assertEquals(TaskEngine.Status.ACCEPTED, accepted.status);
            assertTrue(accepted.lateSubmission());
            assertTrue(reviewed.needsFailureAssessment(accepted));
            assertTrue(TaskRuntime.approvedPoints(reviewed).isEmpty());
        }
    }

    @Test public void acceptedLateTaskDrainsFullFailureTributeOnce() throws Exception {
        muteSweepNotices();
        assertTrue(context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(AppModeManager.KEY_ARMED, true).commit());
        int configuredCents = 275;
        PenanceManager wallet = new PenanceManager(context);
        wallet.configure(true, Map.of(PenanceInfraction.TASK_FAILURE, configuredCents), 1_000, 1_000, 10, 10, 1);
        taskCapability("tasks_version", "1");
        taskCapability(TaskPeer.LATE_SUBMISSION_CAPABILITY, Integer.toString(TaskPeer.LATE_SUBMISSION_VERSION));

        // A live TaskPeer turn drains effects. Transfer durable pages here to model acceptance arriving
        // while the Sub's already-queued missed-deadline effect is still waiting for its worker.
        TaskDefinition late = new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone,
                60_000, task.weekdays, task.allowRefusal, true, null, 25, 0, false, true);
        assertTrue(runtime.store.append(domScope, sweepCreate(late), true, false));
        transferLatePage(domScope, subScope, 0, true);
        LocalDate date = late.firstStart.toLocalDate();
        long afterDeadline = late.end(date).toEpochMilli() + 1_000;
        TaskAction proof = new TaskAction("tribute-late-proof", late.id, TaskAction.Kind.SUBMIT, date,
                afterDeadline, "Completed after the deadline", "", List.of(), null);
        assertTrue(runtime.store.append(subScope, proof, false, false));
        String occurrenceId = runtime.store.load(subScope).occurrence(late.id, date, afterDeadline).id;
        try (TaskStore reopened = new TaskStore(context)) {
            assertPendingFailure(reopened, occurrenceId, proof.id);
        }
        assertEquals(0, taskFailureReceipts());

        transferLatePage(subScope, domScope, 0, false);
        TaskAction accept = new TaskAction("tribute-late-accept", late.id, TaskAction.Kind.ACCEPT, date,
                System.currentTimeMillis(), "", proof.id, List.of(), null);
        assertTrue(runtime.store.append(domScope, accept, true, false));
        JSONArray acceptedPage = transferLatePage(domScope, subScope, 1, true);
        try (TaskStore reopened = new TaskStore(context)) {
            TaskEngine.Occurrence accepted = reopened.load(subScope).occurrence(late.id, date, accept.at);
            assertEquals(TaskEngine.Status.ACCEPTED, accepted.status);
            assertTrue(accepted.lateSubmission());
            assertPendingFailure(reopened, occurrenceId, proof.id);
            assertTrue(TaskRuntime.approvedPoints(reopened.load(domScope)).isEmpty());
        }
        assertEquals(0, taskFailureReceipts());
        assertTrue(wallet.snapshot(accept.at).getEvents().isEmpty());

        TaskRepository.Target sub = new TaskRepository.Target(subScope, subPeer);
        runtime.store.close();
        runtime.effects(sub);
        String receipt = "task_failure_receipt_" + UUID.nameUUIDFromBytes(
                (subScope + ":" + occurrenceId).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(context.getSharedPreferences(PenanceManager.PREFS_NAME, Context.MODE_PRIVATE).getBoolean(receipt, false));
        assertEquals(2, runtime.store.receive(subScope, acceptedPage, true, false, false, false, false, false, false, true));
        runtime.sweep(sub);
        runtime.effects(sub);

        var events = new PenanceManager(context).snapshot(System.currentTimeMillis()).getEvents();
        assertEquals(1, events.size());
        PenanceEvent debit = events.get(0);
        assertEquals(receipt, debit.getId());
        assertEquals(PenanceInfraction.TASK_FAILURE, debit.getInfraction());
        assertEquals(PenanceEvent.Status.OPEN, debit.getStatus());
        assertEquals(configuredCents, debit.getAmountCents());
        assertEquals(1, taskFailureReceipts());
        assertEquals(1, sweepRows("SELECT COUNT(*) FROM effects WHERE scope=? AND kind='failure' AND done=1", subScope));
        assertTrue(runtime.store.pending(subScope).isEmpty());
        assertEquals(PenanceManager.CheckoutMode.NONE, wallet.getActiveCheckoutMode());
        assertEquals("", wallet.getActiveOrderId());
    }

    private JSONArray transferLatePage(String from, String to, long after, boolean fromDom) throws JSONException {
        JSONArray page = runtime.store.outgoing(from, after, false, true, false, false, false, true);
        assertEquals(1, page.length());
        assertEquals(after + 1,
                runtime.store.receive(to, page, fromDom, !fromDom, false, false, false, false, false, true));
        return page;
    }

    private void assertPendingFailure(TaskStore reopened, String occurrenceId, String originalActionId)
            throws JSONException {
        var failure = reopened.pending(subScope);
        assertEquals(1, failure.size());
        assertEquals("failure", failure.get(0).kind);
        assertEquals(occurrenceId, failure.get(0).id);
        assertEquals(originalActionId, failure.get(0).action.id);
    }

    @Test public void offlineCancellationWinsLateProofAndLegacyPeerNeverReceivesUnknownActions() throws Exception {
        create(); session(true, new AtomicInteger());
        assertEquals("1", store.metadata(domPeer.identity, generation, "tasks_cancel_version", "0"));
        TaskAction proof = new TaskAction("offline-proof", task.id, TaskAction.Kind.OUTSIDE,
                task.firstStart.toLocalDate(), System.currentTimeMillis(), "", "", List.of(), null);
        runtime.store.append(subScope, proof, false, false);
        TaskAction cancel = new TaskAction("cancel", task.id, TaskAction.Kind.CANCEL_ONCE,
                proof.date, System.currentTimeMillis(), "", "", List.of(), null);
        runtime.store.append(domScope, cancel, true, false);
        cancelSupport = false; session(true, new AtomicInteger());
        assertEquals("0", store.metadata(domPeer.identity, generation, "tasks_cancel_version", "unexpected"));
        assertEquals(TaskEngine.Status.PENDING, runtime.store.load(subScope).occurrence(task.id, proof.date, proof.at).status);
        assertEquals(1, runtime.store.outgoing(domScope, runtime.store.received(subScope)).length());
        cancelSupport = true; session(true, new AtomicInteger()); session(true, new AtomicInteger());
        for (String scope : List.of(domScope, subScope)) {
            TaskEngine engine = runtime.store.load(scope);
            assertEquals(TaskEngine.Status.CANCELLED, engine.occurrence(task.id, proof.date, proof.at).status);
            assertNull(engine.occurrence(task.id, proof.date, proof.at).submission);
        }
        assertTrue(runtime.store.pending(domScope).isEmpty()); assertTrue(runtime.store.pending(subScope).isEmpty());
        assertEquals(0, TaskEngine.activeCount(runtime.store.load(domScope).recorded(System.currentTimeMillis())));
    }

    @Test public void reviewedHistoryRetainsRequestAndEntryTimesAcrossPeerReconnect() throws Exception {
        create();
        TaskDefinition older = new TaskDefinition(UUID.randomUUID().toString(), "Older synthetic task", "Read",
                task.firstStart.minusMinutes(30), task.zone, task.durationMillis, Set.of(), true, false, null);
        long olderStart = older.start(older.firstStart.toLocalDate()).toEpochMilli();
        runtime.store.append(domScope, new TaskAction("create-older", older.id, TaskAction.Kind.CREATE, null,
                olderStart - 1000, "", "", List.of(), older), true, false);
        session(true, new AtomicInteger());
        TaskAction first = new TaskAction("outside", task.id, TaskAction.Kind.OUTSIDE, task.firstStart.toLocalDate(),
                start + 1000, "", "", List.of(), null);
        TaskAction second = new TaskAction("older-proof", older.id, TaskAction.Kind.SUBMIT, older.firstStart.toLocalDate(),
                olderStart + 1000, "Synthetic proof", "", List.of(), null);
        runtime.store.append(subScope, first, false, false);
        runtime.store.append(subScope, second, false, false);
        session(true, new AtomicInteger());
        TaskAction approved = new TaskAction("approve-older", older.id, TaskAction.Kind.ACCEPT, second.date,
                start + 40_000, "", second.id, List.of(), null);
        TaskAction declined = new TaskAction("decline-newer", task.id, TaskAction.Kind.DENY, first.date,
                start + 30_000, "", first.id, List.of(), null);
        runtime.store.append(domScope, approved, true, false);
        runtime.store.append(domScope, declined, true, false);
        session(true, new AtomicInteger());
        session(true, new AtomicInteger());
        try (TaskStore reopened = new TaskStore(context)) {
            for (String scope : List.of(domScope, subScope)) {
                List<TaskEngine.Occurrence> rows = reopened.load(scope).recorded(System.currentTimeMillis());
                rows.sort(TaskEngine.LIST_ORDER);
                assertEquals(2, rows.size());
                assertEquals(older.id, rows.get(0).task.id);
                assertEquals(TaskEngine.Status.ACCEPTED, rows.get(0).status);
                assertEquals(approved.at, rows.get(0).historyEnteredAt);
                assertEquals(second.at, rows.get(0).submission.at);
                assertEquals(task.id, rows.get(1).task.id);
                assertEquals(TaskEngine.Status.DENIED, rows.get(1).status);
                assertEquals(declined.at, rows.get(1).historyEnteredAt);
                assertEquals(first.at, rows.get(1).submission.at);
            }
        }
    }

    @Test public void localOptoutStopsActionAndAssetTrafficWithoutAdvancingReceiptThenResumes() throws Exception {
        create(); context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", false).commit();
        session(true, new AtomicInteger());
        assertEquals(0, runtime.store.received(subScope)); assertTrue(runtime.store.load(subScope).definitions().isEmpty());
        assertEquals("false", store.metadata(domPeer.identity, generation, "tasks_allowed", ""));
        context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", true).commit();
        session(true, new AtomicInteger());
        assertEquals(1, runtime.store.received(subScope)); assertEquals(1, runtime.store.load(subScope).definitions().size());
        assertEquals("true", store.metadata(domPeer.identity, generation, "tasks_allowed", ""));
    }
    @Test public void authenticatedSubTimezoneIsReceivedRefreshedAndWithdrawnOnOptout() throws Exception {
        java.util.TimeZone previous = java.util.TimeZone.getDefault();
        boolean wasDom = com.subhub.app.security.ControllerPinManager.isDomModeActive();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
            session(true, new AtomicInteger());
            assertEquals("Asia/Tokyo", store.metadata(subId, generation, "tasks_timezone", ""));
            long received = Long.parseLong(store.metadata(subId, generation, "tasks_timezone_received", "0"));
            assertEquals(ZoneId.of("Asia/Tokyo"), TaskTimezone.require("Asia/Tokyo", received, System.currentTimeMillis()));
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Los_Angeles"));
            ControllerWorkspaceTestFixture.selectDom();
            TaskRepository repository = repository();
            assertEquals(ZoneId.of("Asia/Tokyo"), repository.schedulingZone());
            store.taskTimezoneReceived(subId, generation, "Asia/Tokyo", 1);
            assertThrows(IllegalStateException.class, repository::schedulingZone);
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"));
            session(true, new AtomicInteger());
            assertEquals("America/New_York", store.metadata(subId, generation, "tasks_timezone", ""));
            TaskDefinition created = new TaskDefinition(UUID.randomUUID().toString(), "Future synthetic task", "",
                    LocalDateTime.now(repository.schedulingZone()).plusHours(2).withSecond(0).withNano(0),
                    repository.schedulingZone(), 60_000, Set.of(), true, false, null);
            repository.create(created);
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
            session(true, new AtomicInteger());
            assertEquals(ZoneId.of("Asia/Tokyo"), repository.schedulingZone());
            TaskDefinition retained = repository.engine().definitions().get(0);
            assertEquals(ZoneId.of("America/New_York"), retained.zone);
            assertEquals(created.occurrenceId(created.firstStart.toLocalDate()), retained.occurrenceId(retained.firstStart.toLocalDate()));
            assertEquals(created.end(created.firstStart.toLocalDate()), retained.end(retained.firstStart.toLocalDate()));
            context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", false).commit();
            session(true, new AtomicInteger());
            assertEquals("", store.metadata(subId, generation, "tasks_timezone", "unexpected"));
            assertEquals("0", store.metadata(subId, generation, "tasks_timezone_received", "unexpected"));
        } finally {
            java.util.TimeZone.setDefault(previous);
            if (wasDom) ControllerWorkspaceTestFixture.selectDom();
            else com.subhub.app.security.ControllerPinManager.enterSubMode();
        }
    }

    @Test public void attachmentBytesAreHashVerifiedAndStayWithinTheSelectedRelationship() throws Exception {
        byte[] bytes = new byte[RemoteAssets.CHUNK_BYTES + 13]; new Random(77).nextBytes(bytes);
        byte[] header = new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10}; System.arraycopy(header, 0, bytes, 0, header.length);
        String hash = RemoteProtocol.sha256(bytes); RemoteAssets source = runtime.assets(domScope);
        source.reserve(hash, bytes.length);
        source.append(hash, 0, Arrays.copyOf(bytes, RemoteAssets.CHUNK_BYTES));
        source.append(hash, RemoteAssets.CHUNK_BYTES, Arrays.copyOfRange(bytes, RemoteAssets.CHUNK_BYTES, bytes.length)); source.finish(hash);
        task = new TaskDefinition(task.id, task.title, task.text, task.firstStart, task.zone, task.durationMillis,
                task.weekdays, task.allowRefusal, task.failureTribute, new TaskAttachment(hash, "image/png", bytes.length));
        create(); session(true, new AtomicInteger());
        assertTrue(runtime.assets(subScope).isComplete(hash));
        assertEquals(hash, RemoteAssets.digest(runtime.assets(subScope).finish(hash)));
        try (InputStream input = runtime.assets(subScope).open(hash)) {
            ByteArrayOutputStream received = new ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) != -1) received.write(buffer, 0, count);
            assertArrayEquals(bytes, received.toByteArray());
        }
        assertThrows(IOException.class, () -> runtime.assets("local").open(hash));
    }
    @Test public void revocationBlocksPreviouslyQueuedTaskActions() throws Exception {
        create();
        peerMethod("revoke", new Class<?>[]{String.class, String.class}, subId, generation);
        peerMethod("revoke", new Class<?>[]{String.class, String.class}, domId, generation);
        assertThrows(SecurityException.class, () -> runtime.sweep(new TaskRepository.Target(domScope, domPeer)));
        assertEquals(0, runtime.store.received(subScope));
    }
    @Test public void splitTaskProofResumesAfterMetadataAndLeavesAnIdleLaneClean() throws Exception {
        create();
        AtomicInteger textOnlyDom = new AtomicInteger(), textOnlySub = new AtomicInteger();
        taskLane(PeerSyncLane.INTERACTIVE, textOnlyDom, textOnlySub);
        assertEquals(0, textOnlyDom.get());
        assertEquals(0, textOnlySub.get());
        // Keep the accepted file header and make the payload longer than one bulk burst.
        byte[] image = new byte[9 * RemoteAssets.CHUNK_BYTES];
        new Random(9).nextBytes(image);
        byte[] gif = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", 0);
        System.arraycopy(gif, 0, image, 0, gif.length);
        TaskAttachment proof = new TaskAttachment(RemoteProtocol.sha256(image), "image/gif", image.length);
        RemoteAssets source = runtime.assets(subScope), retained = runtime.assets(domScope);
        source.reserve(proof.hash, proof.length);
        for (int offset = 0; offset < image.length; offset += RemoteAssets.CHUNK_BYTES)
            source.append(proof.hash, offset, Arrays.copyOfRange(image, offset, offset + RemoteAssets.CHUNK_BYTES));
        source.finish(proof.hash);
        TaskAction submit = new TaskAction("split-proof", task.id, TaskAction.Kind.SUBMIT,
                task.firstStart.toLocalDate(), System.currentTimeMillis(), "Done", "", List.of(proof), null);
        assertTrue(runtime.store.append(subScope, submit, false, false));
        AtomicInteger domMedia = new AtomicInteger(), subMedia = new AtomicInteger();
        taskLane(PeerSyncLane.INTERACTIVE, domMedia, subMedia);
        assertEquals(submit.id, runtime.store.load(domScope).occurrence(task.id, submit.date, submit.at).submission.id);
        long receipt = runtime.store.received(domScope);
        assertTrue(receipt > 0);
        assertEquals(1, domMedia.get());
        assertFalse(retained.isComplete(proof.hash));

        TaskAction review = new TaskAction("split-proof-denied", task.id, TaskAction.Kind.DENY, submit.date,
                System.currentTimeMillis(), "", submit.id, List.of(), null);
        assertTrue(runtime.store.append(domScope, review, true, false));
        taskLane(PeerSyncLane.INTERACTIVE);
        assertEquals(TaskEngine.Status.DENIED,
                runtime.store.load(subScope).occurrence(task.id, submit.date, review.at).status);

        // The metadata committed, but no bulk connection carried the first request. Reopen
        // the durable ledger and create fresh lane instances with no outstanding request.
        runtime.store.close();
        domMedia.set(0);
        subMedia.set(0);
        assertArrayEquals(new boolean[]{false, false}, taskLane(PeerSyncLane.INTERACTIVE, domMedia, subMedia));
        assertEquals(receipt, runtime.store.received(domScope));
        assertEquals(1, domMedia.get());
        assertEquals(0, subMedia.get());

        // A request for currently unavailable bytes must not keep the bulk burst alive.
        java.nio.file.Path sourceFile = source.finish(proof.hash).toPath();
        java.nio.file.Path unavailable = sourceFile.resolveSibling("temporarily-unavailable-proof");
        java.nio.file.Files.move(sourceFile, unavailable);
        try {
            assertArrayEquals(new boolean[]{false, false}, taskLane(PeerSyncLane.BULK));
            assertEquals(0L, retained.retainedOffset(proof.hash, proof.length));
            assertThrows(IOException.class, () -> retained.length(proof.hash));
        } finally {
            java.nio.file.Files.move(unavailable, sourceFile);
        }
        assertArrayEquals(new boolean[]{true, true}, taskLane(PeerSyncLane.BULK));
        assertEquals(8L * RemoteAssets.CHUNK_BYTES, retained.offset(proof.hash));
        domMedia.set(0);
        assertArrayEquals(new boolean[]{false, false}, taskLane(PeerSyncLane.INTERACTIVE, domMedia, subMedia));
        assertEquals(1, domMedia.get());
        assertEquals(0, subMedia.get());
        taskLane(PeerSyncLane.BULK);
        assertTrue(retained.isComplete(proof.hash));
        assertEquals(proof.hash, RemoteAssets.digest(retained.finish(proof.hash)));
        TaskEngine.Occurrence historical = runtime.store.load(domScope).occurrence(task.id, submit.date, review.at);
        assertEquals(TaskEngine.Status.DENIED, historical.status);
        assertEquals(submit.id, historical.submission.id);
        assertArrayEquals(new boolean[]{false, false}, taskLane(PeerSyncLane.BULK));
        domMedia.set(0);
        assertArrayEquals(new boolean[]{false, false}, taskLane(PeerSyncLane.INTERACTIVE, domMedia, subMedia));
        assertEquals(0, domMedia.get());
        assertEquals(0, subMedia.get());
    }

    @Test public void visibleTaskImageBypassesAnUnavailablePageAndLaterPagesAdvance() throws Exception {
        byte[] gif = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", 0);
        for (int i = 0; i < 16; i++) {
            String hash = RemoteProtocol.sha256(("retired-attachment-" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assignmentAttachment("retired-" + i, new TaskAttachment(hash, "image/gif", gif.length));
        }
        byte[] secondGif = Arrays.copyOf(gif, gif.length + 1);
        TaskAttachment next = stageAttachment(gif, "image/gif");
        TaskAttachment visible = stageAttachment(secondGif, "image/gif");
        assignmentAttachment("after-retired", next);
        assignmentAttachment("opened-by-sub", visible);
        taskLane(PeerSyncLane.INTERACTIVE);
        long receipt = runtime.store.received(subScope);
        assertEquals(18, runtime.mediaDemand.pending(subScope));

        boolean wasDom = com.subhub.app.security.ControllerPinManager.isDomModeActive();
        try {
            com.subhub.app.security.ControllerPinManager.enterSubMode();
            TaskRepository repo = repository(com.subhub.app.people.PersonId.LOCAL);
            assertThrows(SecurityException.class, () -> TaskMediaActivity.resolve(repo, visible, domScope, false, true));
            assertTrue(runtime.mediaDemand.select(subScope, android.os.SystemClock.elapsedRealtime()).preferred().isEmpty());
            TaskMediaActivity.PendingSyncException waiting = assertThrows(TaskMediaActivity.PendingSyncException.class,
                    () -> TaskMediaActivity.resolve(repo, visible, subScope, false, true));
            assertEquals(0, waiting.retained);
            assertEquals(List.of(visible.hash), runtime.mediaDemand.select(subScope, android.os.SystemClock.elapsedRealtime()).preferred());
            RemoteAssets receiver = runtime.assets(subScope);
            taskLane(PeerSyncLane.BULK);
            assertTrue(receiver.isComplete(visible.hash));
            assertFalse(receiver.isComplete(next.hash));
            assertEquals(17, runtime.mediaDemand.pending(subScope));
            assertEquals(0, runtime.store.pendingPeerActions(subScope));
            assertArrayEquals(secondGif, java.nio.file.Files.readAllBytes(TaskMediaActivity.resolve(repo, visible, subScope, false).toPath()));

            assertArrayEquals(new boolean[]{false, false}, taskLane(PeerSyncLane.BULK));
            assertFalse(receiver.isComplete(next.hash));
            AtomicInteger passiveDom = new AtomicInteger(), passiveSub = new AtomicInteger();
            taskLane(PeerSyncLane.INTERACTIVE, passiveDom, passiveSub);
            assertEquals(0, passiveSub.get());
            taskLane(PeerSyncLane.BULK);
            assertTrue(receiver.isComplete(next.hash));
            assertEquals(16, runtime.mediaDemand.pending(subScope));
            assertEquals(receipt, runtime.store.received(subScope));
        } finally {
            if (wasDom) ControllerWorkspaceTestFixture.selectDom();
        }
    }

    @Test public void nearLimitTaskVideoResumesAfterDisconnectAndUsesNegotiatedBurst() throws Exception {
        long length = 24 * 1024 * 1024 + 123;
        File video = new File(fixtureFiles, "large-task-video.mp4");
        // Keep a playable MP4 and append a valid ISO free box with noncompressible bytes.
        byte[] buffer = new byte[RemoteAssets.CHUNK_BYTES];
        try (InputStream sample = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("tasks/sample.mp4");
                DataOutputStream output = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(video)))) {
            int count;
            while ((count = sample.read(buffer)) != -1) output.write(buffer, 0, count);
            int padding = (int) length - output.size();
            output.writeInt(padding);
            output.writeBytes("free");
            Random random = new Random(23);
            for (int left = padding - 8; left > 0; left -= Math.min(left, buffer.length)) {
                random.nextBytes(buffer);
                output.write(buffer, 0, Math.min(left, buffer.length));
            }
        }
        assertEquals(length, video.length());
        TaskMedia.requireHeader(video, "video/mp4");
        TaskAttachment attachment = new TaskAttachment(RemoteAssets.digest(video), "video/mp4", length);
        RemoteAssets sender = runtime.assets(domScope);
        sender.reserve(attachment.hash, length);
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(new FileInputStream(video)))) {
            long offset = 0;
            while (offset < length) {
                int count = (int) Math.min(buffer.length, length - offset);
                input.readFully(buffer, 0, count);
                offset = sender.append(attachment.hash, offset, count == buffer.length ? buffer : Arrays.copyOf(buffer, count));
            }
        }
        sender.finish(attachment.hash);
        assignmentAttachment("near-limit-video", attachment);
        taskLane(PeerSyncLane.INTERACTIVE);
        long acknowledged = runtime.store.received(subScope);
        RemoteAssets receiver = runtime.assets(subScope);
        assertArrayEquals(new boolean[]{true, true}, taskLane(PeerSyncLane.BULK));
        assertEquals(8L * RemoteAssets.CHUNK_BYTES, receiver.offset(attachment.hash));

        long interruptedAt = 19L * RemoteAssets.CHUNK_BYTES;
        interruptDuringVideo(attachment, interruptedAt);
        assertEquals(interruptedAt, receiver.offset(attachment.hash));
        assertFalse(receiver.isComplete(attachment.hash));
        assertEquals(interruptedAt, runtime.mediaDemand.progress(subScope, attachment.hash).retained());
        rebootTaskRuntime();
        assertNull(runtime.mediaDemand.progress(subScope, attachment.hash));
        assertEquals(acknowledged, runtime.store.received(subScope));

        boolean wasDom = com.subhub.app.security.ControllerPinManager.isDomModeActive();
        try {
            com.subhub.app.security.ControllerPinManager.enterSubMode();
            TaskRepository repo = repository(com.subhub.app.people.PersonId.LOCAL);
            TaskMediaActivity.PendingSyncException pending = assertThrows(TaskMediaActivity.PendingSyncException.class,
                    () -> TaskMediaActivity.resolve(repo, attachment, subScope, false, true));
            assertEquals(interruptedAt, pending.retained);
            long retained = interruptedAt;
            int lanes = 0;
            while (retained < length) {
                assertTrue("Only a bounded number of productive resumptions is needed", ++lanes <= 24);
                long started = android.os.SystemClock.elapsedRealtime();
                boolean[] continuation = taskLane(PeerSyncLane.BULK, new AtomicInteger(), new AtomicInteger(), true);
                long elapsed = android.os.SystemClock.elapsedRealtime() - started;
                long resumed = receiver.offset(attachment.hash);
                assertTrue("Every admitted resumption must commit more of the retained file", resumed > retained);
                if (resumed < length) {
                    // A loaded host may use the sender's 12-second slice before completing a transfer.
                    // An available slice must not stop at an obsolete fixed chunk count.
                    assertTrue("The soft send slice can yield only after spending its budget", elapsed >= 12_000);
                    assertArrayEquals(new boolean[]{true, true}, continuation);
                }
                retained = resumed;
            }
            System.out.println("TASK_VIDEO_RESUME lanes=" + lanes + " retainedBefore=" + interruptedAt + " verified=" + length);
            assertTrue(receiver.isComplete(attachment.hash));
            File received = TaskMediaActivity.resolve(repo, attachment, subScope, false);
            assertEquals(length, received.length());
            assertEquals(attachment.hash, RemoteAssets.digest(received));
            android.media.MediaMetadataRetriever media = new android.media.MediaMetadataRetriever();
            try {
                media.setDataSource(received.getAbsolutePath());
                assertEquals("yes", media.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO));
            } finally { media.release(); }
            assertEquals(acknowledged, runtime.store.received(subScope));
            assertArrayEquals(new boolean[]{false, false}, taskLane(PeerSyncLane.BULK, new AtomicInteger(), new AtomicInteger(), true));
        } finally {
            if (wasDom) ControllerWorkspaceTestFixture.selectDom();
        }
    }

    private void assignmentAttachment(String id, TaskAttachment attachment) throws Exception {
        TaskDefinition assigned = new TaskDefinition(id, "Synthetic task", "Read", task.firstStart,
                ZoneId.of("UTC"), 3_600_000, Set.of(), false, false, attachment);
        assertTrue(runtime.store.append(domScope, new TaskAction("assign-" + id, id, TaskAction.Kind.CREATE, null,
                start - 1000, "", "", List.of(), assigned), true, false));
    }

    private TaskAttachment stageAttachment(byte[] bytes, String mime) throws Exception {
        TaskAttachment asset = new TaskAttachment(RemoteProtocol.sha256(bytes), mime, bytes.length);
        RemoteAssets sender = runtime.assets(domScope);
        sender.reserve(asset.hash, asset.length);
        sender.append(asset.hash, 0, bytes);
        sender.finish(asset.hash);
        return asset;
    }

    private void rebootTaskRuntime() throws Exception {
        java.lang.reflect.Field executor = TaskRuntime.class.getDeclaredField("executor");
        executor.setAccessible(true);
        ScheduledExecutorService worker = (ScheduledExecutorService) executor.get(runtime);
        worker.shutdown();
        assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        runtime.store.close();
        java.lang.reflect.Constructor<TaskRuntime> constructor = TaskRuntime.class.getDeclaredConstructor(Context.class, RemoteStore.class);
        constructor.setAccessible(true);
        runtime = constructor.newInstance(context, store);
    }

    private void interruptDuringVideo(TaskAttachment attachment, long interruptedAt) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        AtomicBoolean disconnected = new AtomicBoolean();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Socket domSocket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
                Socket subSocket = server.accept();
                var observation = runtime.mediaDemand.observe(subScope, attachment.hash, () -> {
                    TaskMediaDemand.Progress progress = runtime.mediaDemand.progress(subScope, attachment.hash);
                    if (progress.retained() != interruptedAt || progress.phase() != TaskMediaDemand.Phase.RECEIVING) return;
                    // Fail the next network frame, not the fixture's timeout setter on a closed socket.
                    try {
                        subSocket.shutdownInput();
                        subSocket.shutdownOutput();
                        disconnected.set(true);
                    }
                    catch (IOException failure) { throw new UncheckedIOException(failure); }
                })) {
            Future<Boolean> sub = worker.submit(() -> exchangeTasks(connection(subSocket, domId), subPeer,
                    deadline, PeerSyncLane.BULK, () -> {}, true));
            IOException senderFailure = assertThrows(IOException.class, () -> exchangeTasks(connection(domSocket, subId), domPeer,
                    deadline, PeerSyncLane.BULK, () -> {}, true));
            Throwable receiverFailure = assertThrows(ExecutionException.class, () -> sub.get(40, TimeUnit.SECONDS)).getCause();
            assertTrue("Both socket directions must have closed at the intended retained offset", disconnected.get());
            assertTrue("Unexpected sender failure: " + senderFailure,
                    senderFailure instanceof EOFException || senderFailure instanceof SocketException);
            assertTrue("Unexpected receiver failure: " + receiverFailure,
                    receiverFailure instanceof EOFException || receiverFailure instanceof SocketException);
            System.out.println("TASK_VIDEO_DISCONNECT retained=" + interruptedAt + " sender=" + senderFailure.getClass().getSimpleName()
                    + " receiver=" + receiverFailure.getClass().getSimpleName());
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private boolean[] taskLane(PeerSyncLane lane) throws Exception {
        return taskLane(lane, new AtomicInteger(), new AtomicInteger());
    }

    @Test public void settledMediaInspectionDoesNotHoldUrgentUpdateAuthority() throws Exception {
        create();
        taskLane(PeerSyncLane.INTERACTIVE);
        byte[] image = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", 0);
        TaskAttachment proof = new TaskAttachment(RemoteProtocol.sha256(image), "image/gif", image.length);
        RemoteAssets retained = runtime.assets(domScope);
        retained.reserve(proof.hash, proof.length);
        retained.append(proof.hash, 0, image);
        retained.finish(proof.hash);
        assertTrue(runtime.store.append(subScope, new TaskAction("settled-lock-proof", task.id, TaskAction.Kind.SUBMIT,
                task.firstStart.toLocalDate(), System.currentTimeMillis(), "Done", "", List.of(proof), null), false, false));
        taskLane(PeerSyncLane.INTERACTIVE);

        var field = RemoteAssets.class.getDeclaredField("lock");
        field.setAccessible(true);
        Object assetLock = field.get(retained);
        FutureTask<boolean[]> exchange = new FutureTask<>(() -> taskLane(PeerSyncLane.INTERACTIVE));
        Thread exchangeThread = new Thread(exchange, "test-settled-task-exchange");
        FutureTask<Boolean> edit = new FutureTask<>(() -> {
            synchronized (SubFeaturePolicy.LOCK) {
                synchronized (runtime.authorityLock()) { return true; }
            }
        });
        Thread editThread = new Thread(edit, "test-urgent-task-edit");
        boolean editAdmitted;
        try {
            synchronized (assetLock) {
                exchangeThread.start();
                long deadline = android.os.SystemClock.elapsedRealtime() + 8_000;
                boolean inspecting = false;
                while (!exchange.isDone() && android.os.SystemClock.elapsedRealtime() < deadline) {
                    inspecting = exchangeThread.getState() == Thread.State.BLOCKED
                            && Arrays.stream(exchangeThread.getStackTrace()).anyMatch(frame ->
                                    frame.getClassName().equals(RemoteAssets.class.getName()) && frame.getMethodName().equals("isComplete"));
                    if (inspecting) break;
                    android.os.SystemClock.sleep(10);
                }
                assertTrue("The idle exchange must reach the settled-media file check", inspecting);
                editThread.start();
                deadline = android.os.SystemClock.elapsedRealtime() + 3_000;
                while (!edit.isDone() && editThread.getState() != Thread.State.BLOCKED
                        && android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(10);
                assertTrue("The authority probe must either finish or wait on its lock", edit.isDone()
                        || editThread.getState() == Thread.State.BLOCKED);
                editAdmitted = edit.isDone();
                assertFalse(exchange.isDone());
            }
            assertTrue(edit.get(5, TimeUnit.SECONDS));
            assertArrayEquals(new boolean[]{false, false}, exchange.get(15, TimeUnit.SECONDS));
        } finally {
            exchangeThread.join(15_000);
            editThread.join(5_000);
            assertFalse(exchangeThread.isAlive());
            assertFalse(editThread.isAlive());
        }
        String argument = InstrumentationRegistry.getArguments().getString("expect_task_asset_lock_independent", "true");
        System.out.println("PAIR_SYNC_TASK_LOCK urgentAuthorityWhileFileCheckBlocked=" + editAdmitted);
        assertEquals(Boolean.parseBoolean(argument), editAdmitted);
    }

    private boolean[] taskLane(PeerSyncLane lane, AtomicInteger domMedia, AtomicInteger subMedia) throws Exception {
        return taskLane(lane, domMedia, subMedia, false);
    }

    private boolean[] taskLane(PeerSyncLane lane, AtomicInteger domMedia, AtomicInteger subMedia,
            boolean extendedMediaBurst) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(extendedMediaBurst ? 35 : 15);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Socket domSocket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
                Socket subSocket = server.accept()) {
            Future<Boolean> sub = worker.submit(() -> exchangeTasks(connection(subSocket, domId), subPeer,
                    deadline, lane, subMedia::incrementAndGet, extendedMediaBurst));
            boolean dom = exchangeTasks(connection(domSocket, subId), domPeer, deadline, lane, domMedia::incrementAndGet, extendedMediaBurst);
            return new boolean[]{dom, sub.get(extendedMediaBurst ? 40 : 18, TimeUnit.SECONDS)};
        } finally {
            worker.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test public void irohTasksProofMediaAndReviewNegotiateAlongsideActivity() throws Exception {
        byte[] domSeed = new byte[32], subSeed = new byte[32];
        new java.security.SecureRandom().nextBytes(domSeed); new java.security.SecureRandom().nextBytes(subSeed);
        ExecutorService serving = Executors.newSingleThreadExecutor();
        try (PeerTransport domTransport = IrohPeerTransport.open(context, domSeed, new String[0], 10_000);
                PeerTransport subTransport = IrohPeerTransport.open(context, subSeed, new String[0], 10_000)) {
            peerMethod("revoke", new Class<?>[]{String.class, String.class}, subId, generation);
            peerMethod("revoke", new Class<?>[]{String.class, String.class}, domId, generation);
            domId = domTransport.localIdentity(); subId = subTransport.localIdentity();
            pair();
            create(); AtomicInteger calls = new AtomicInteger();
            irohSession(domTransport, subTransport, serving, calls);
            byte[] image = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", android.util.Base64.DEFAULT);
            TaskAttachment proof = new TaskAttachment(RemoteProtocol.sha256(image), "image/gif", image.length);
            RemoteAssets source = runtime.assets(subScope); source.reserve(proof.hash, proof.length);
            source.append(proof.hash, 0, image); source.finish(proof.hash);
            TaskAction submitted = new TaskAction("iroh-proof", task.id, TaskAction.Kind.SUBMIT, task.firstStart.toLocalDate(),
                    System.currentTimeMillis(), "Completed", "", List.of(proof), null);
            runtime.store.append(subScope, submitted, false, false);
            irohSession(domTransport, subTransport, serving, calls);
            TaskEngine.Occurrence pending = runtime.store.load(domScope).occurrence(task.id, submitted.date, submitted.at);
            assertEquals(TaskEngine.Status.PENDING, pending.status); assertEquals(submitted.id, pending.submission.id);
            assertTrue(runtime.assets(domScope).isComplete(proof.hash));
            assertEquals(proof.hash, RemoteAssets.digest(runtime.assets(domScope).finish(proof.hash)));
            runtime.store.append(domScope, new TaskAction("iroh-accept", task.id, TaskAction.Kind.ACCEPT, submitted.date,
                    System.currentTimeMillis(), "", submitted.id, List.of(), null), true, false);
            irohSession(domTransport, subTransport, serving, calls); irohSession(domTransport, subTransport, serving, calls);
            assertEquals(TaskEngine.Status.ACCEPTED, runtime.store.load(subScope).occurrence(task.id, submitted.date, submitted.at).status);
            assertEquals(8, calls.get());
            RemoteProtocol.Stream[] monitoring = {RemoteProtocol.Stream.STATS, RemoteProtocol.Stream.DAILY,
                    RemoteProtocol.Stream.APP_USAGE, RemoteProtocol.Stream.RUNTIME, RemoteProtocol.Stream.EVENTS};
            long observed = System.currentTimeMillis();
            for (RemoteProtocol.Stream stream : monitoring) {
                JSONObject body = new JSONObject().put("schema", 1).put("synthetic", true);
                if (stream == RemoteProtocol.Stream.EVENTS) body = new JSONObject().put("schema", 1).put("id", "synthetic_event")
                        .put("kind", "APP_OPENED").put("observedAt", observed).put("packageName", "com.example.synthetic")
                        .put("amountCents", 0).put("currency", "").put("reason", "").put("limitMinutes", 0)
                        .put("zone", "UTC").put("day", Instant.ofEpochMilli(observed).atZone(ZoneId.of("UTC")).toLocalDate().toString())
                        .put("configuration", "");
                store.publish(domId, generation, stream, stream == RemoteProtocol.Stream.EVENTS ? "synthetic_event" : "synthetic",
                        body, false, observed);
            }
            irohSession(domTransport, subTransport, serving, calls);
            irohSession(domTransport, subTransport, serving, calls);
            for (RemoteProtocol.Stream stream : monitoring) {
                assertEquals(1, store.published(domId, generation, stream).size());
                assertEquals(1, store.mirror(subId, generation, stream).size());
                assertTrue(store.nextBatch(domId, generation, stream).changes.isEmpty());
                assertEquals(1, store.nextBatch(domId, generation, stream).after);
            }
            try (android.database.Cursor rows = store.getReadableDatabase().rawQuery(
                    "SELECT COUNT(*) FROM activity_receipts WHERE peer=? AND generation=?", new String[]{subId, generation})) {
                assertTrue(rows.moveToFirst()); assertEquals(1, rows.getInt(0));
            }
        } finally {
            Arrays.fill(domSeed, (byte) 0); Arrays.fill(subSeed, (byte) 0);
            serving.shutdownNow(); assertTrue(serving.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
    private void irohSession(PeerTransport domTransport, PeerTransport subTransport, ExecutorService server, AtomicInteger calls) throws Exception {
        Future<?> incoming = server.submit(() -> {
            try (PeerTransport.Connection connection = subTransport.accept(10_000)) {
                JSONObject hello = RemoteProtocol.read(connection.input());
                assertEquals(domId, connection.authenticatedPeerIdentity());
                assertEquals(2, hello.getInt("activityVersion")); assertEquals(1, hello.getInt("tasksVersion"));
                new RemoteSession(store, subTransport, hooks(true, calls)).incoming(connection, hello, System.nanoTime() + TimeUnit.SECONDS.toNanos(25));
            } catch (Exception failure) { throw new RuntimeException(failure); }
        });
        try (PeerTransport.Connection connection = domTransport.connect(subId, subTransport.inviteRoute(), 10_000)) {
            new RemoteSession(store, domTransport, hooks(true, calls)).outgoing(connection, domPeer, System.nanoTime() + TimeUnit.SECONDS.toNanos(25));
        }
        incoming.get(30, TimeUnit.SECONDS);
    }
    private boolean[] session(boolean bothSupportTasks, AtomicInteger calls) throws Exception {
        return session(bothSupportTasks, calls, true);
    }
    private boolean[] session(boolean bothSupportTasks, AtomicInteger calls, boolean receiverReportsContinuation) throws Exception {
        return session(hooks(true, calls), hooks(bothSupportTasks, calls, receiverReportsContinuation), null);
    }
    private boolean[] session(RemoteSession.Hooks sender, RemoteSession.Hooks receiver, List<String> frames) throws Exception {
        ExecutorService server = Executors.newSingleThreadExecutor();
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Socket client = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort()); Socket accepted = listener.accept()) {
            PeerTransport.Connection outgoing = connection(client, subId, frames, false);
            PeerTransport.Connection incoming = connection(accepted, domId, frames, false);
            Future<Boolean> receiving = server.submit(() -> {
                try {
                    JSONObject hello = RemoteProtocol.read(incoming.input());
                    return new RemoteSession(store, transport(subId), receiver)
                            .incoming(incoming, hello, System.nanoTime() + TimeUnit.SECONDS.toNanos(20));
                } catch (Exception failure) { throw new RuntimeException(failure); }
            });
            boolean outbound = new RemoteSession(store, transport(domId), sender)
                    .outgoing(outgoing, domPeer, System.nanoTime() + TimeUnit.SECONDS.toNanos(20));
            return new boolean[]{outbound, receiving.get(25, TimeUnit.SECONDS)};
        } finally { server.shutdownNow(); assertTrue(server.awaitTermination(5, TimeUnit.SECONDS)); }
    }
    private RemoteSession.Hooks hooks(boolean support, AtomicInteger calls) {
        return hooks(support, calls, true);
    }
    private RemoteSession.Hooks hooks(boolean support, AtomicInteger calls, boolean reportContinuation) {
        return hooks(support, calls, reportContinuation, false);
    }
    private RemoteSession.Hooks hooks(boolean support, AtomicInteger calls, boolean reportContinuation, boolean noDeadlineSupport) {
        return hooks(support, calls, reportContinuation, noDeadlineSupport, false);
    }
    private RemoteSession.Hooks hooks(boolean support, AtomicInteger calls, boolean reportContinuation,
            boolean noDeadlineSupport, boolean lateSubmissionSupport) {
        return new RemoteSession.Hooks() {
            @Override public int tasksVersion() { return support ? 1 : 0; }
            @Override public int taskCancelVersion() { return support && cancelSupport ? 1 : 0; }
            @Override public int taskNoDeadlineVersion() {
                return support && noDeadlineSupport ? TaskPeer.NO_DEADLINE_VERSION : 0;
            }
            @Override public int taskLateSubmissionVersion() {
                return support && lateSubmissionSupport ? TaskPeer.LATE_SUBMISSION_VERSION : 0;
            }
            @Override public boolean tasks(PeerTransport.Connection connection, RemoteStore.Peer peer, long deadline) throws Exception {
                calls.incrementAndGet();
                boolean continuation = exchangeTasks(connection, peer, deadline);
                return reportContinuation && continuation;
            }
            @Override public void prepare(RemoteStore.Peer peer) { }
            @Override public void received(RemoteStore.Peer peer, RemoteProtocol.Stream stream) { }
            @Override public List<RemoteSession.AssetNeed> missingAssets(RemoteStore.Peer peer) { return List.of(); }
            @Override public RemoteAssets assets(RemoteStore.Peer peer) { return null; }
            @Override public void complete(RemoteStore.Peer peer) { }
        };
    }
    private static PeerTransport transport(String identity) {
        return new PeerTransport() {
            @Override public String localIdentity() { return identity; }
            @Override public String inviteRoute() { return ""; }
            @Override public Connection connect(String peer, String route, long timeout) throws IOException { throw new IOException("Fixture only"); }
            @Override public Connection accept(long timeout) throws IOException { throw new IOException("Fixture only"); }
            @Override public void close() { }
        };
    }
    private static PeerTransport.Connection connection(Socket socket, String remote) {
        return connection(socket, remote, null, false);
    }

    private static PeerTransport.Connection connection(Socket socket, String remote, List<String> frames, boolean dropReceipt) {
        return connection(socket, remote, frames, dropReceipt, () -> {});
    }

    private static PeerTransport.Connection connection(Socket socket, String remote, List<String> frames, boolean dropReceipt,
            Runnable beforeActions) {
        return new PeerTransport.Connection() {
            @Override public String authenticatedPeerIdentity() { return remote; }
            @Override public InputStream input() throws IOException { return socket.getInputStream(); }
            @Override public OutputStream output() throws IOException {
                OutputStream wire = socket.getOutputStream();
                if (frames == null) return wire;
                return new ByteArrayOutputStream() {
                    @Override public void flush() throws IOException {
                        byte[] bytes = toByteArray();
                        reset();
                        JSONObject frame = RemoteProtocol.read(new ByteArrayInputStream(bytes));
                        String type = frame.optString("type");
                        frames.add(type + (frame.has("outgoing") || frame.has("rows") ? ":compact" : ""));
                        if (dropReceipt && "tasks_receipt".equals(type)) {
                            socket.shutdownOutput();
                            throw new IOException("Fixture lost task receipt");
                        }
                        if ("tasks_actions".equals(type)) beforeActions.run();
                        wire.write(bytes);
                        wire.flush();
                    }
                };
            }
            @Override public boolean isDirect() { return true; }
            @Override public void setReadTimeoutMillis(long timeout) { try { socket.setSoTimeout((int) timeout); } catch (Exception failure) { throw new IllegalStateException(failure); } }
            @Override public void close() throws IOException { socket.close(); }
        };
    }
}
