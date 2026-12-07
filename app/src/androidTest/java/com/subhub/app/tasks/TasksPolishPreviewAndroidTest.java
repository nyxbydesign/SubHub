package com.subhub.app.tasks;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import android.app.Instrumentation;
import android.app.NotificationManager;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.NativeUiActions;
import com.subhub.app.OwnedUiIntegrationFixture;
import com.subhub.app.R;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.people.LocalSessionControls;
import com.subhub.app.people.PersonUi;
import com.subhub.app.people.ProfileNames;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import java.io.File;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.runners.model.Statement;
import org.junit.runner.RunWith;

/** Populated native approval preview on a disposable, unpaired UI guest. */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 29)
public final class TasksPolishPreviewAndroidTest {
    private static final String SCOPE = "local";
    private static final String PROFILE_NAMES = "subhub_profile_names";
    private static final int TASKS_TODAY = 6;
    private static final List<String> TASK_TABLES = List.of("projections", "journal", "receipts", "cursors", "effects");
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private final String run = InstrumentationRegistry.getArguments().getString("tasks_preview", "");
    private final OwnedUiIntegrationFixture integration = new OwnedUiIntegrationFixture();
    @Rule public final RuleChain fixtures = RuleChain.outerRule((base, description) -> new Statement() {
        @Override public void evaluate() throws Throwable {
            assumeTrue("Run this preview only with a unique tasks_preview argument", !run.isEmpty());
            assertTrue("Use a safe preview run name", run.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,80}"));
            base.evaluate();
        }
    }).around(integration).around(new UiAutomationStateRule());

    private final Map<String, Map<String, ?>> preferences = new LinkedHashMap<>();
    private TaskStore store;
    private Set<String> fixtureIds = Set.of();
    private File captures;

    @Test public void capturePopulatedTasksPreview() throws Exception {
        assertTrue("Use an unpaired preview guest", RemoteFeature.get(context).store.peers(false).isEmpty());
        assertFalse("Use an idle preview guest", LocalSessionControls.isActive(context));
        store = TaskRuntime.get(context).store;
        requireEmptyTasks();
        File parent = new File(context.getExternalFilesDir(null), "tasks-preview");
        assertTrue(parent.isDirectory() || parent.mkdirs());
        captures = new File(parent, run);
        assertTrue("Never overwrite existing preview evidence", captures.mkdir());

        try {
            preparePresentation();
            Preview preview = seedPreview();
            captureSub(preview);
            captureDom(preview);
            assertNonActiveFirstStaysCompact(preview);
        } finally {
            integration.drainReaders();
            try { clearPreviewTasks(); }
            finally {
                for (Map.Entry<String, Map<String, ?>> saved : preferences.entrySet())
                    SharedPreferenceTestRestore.restore(context.getSharedPreferences(saved.getKey(), 0), saved.getValue());
            }
        }
    }

    private void preparePresentation() {
        for (String name : List.of(SubFeaturePolicy.STORE, PROFILE_NAMES))
            preferences.put(name, new LinkedHashMap<>(context.getSharedPreferences(name, 0).getAll()));
        assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit()
                .putBoolean("tasks", true).putBoolean("hardcore_locally_consented", false).commit());
        assertTrue(context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0).edit()
                .putString(DeviceRolePreferences.KEY_MODE, DeviceRolePreferences.Mode.BOTH.name()).commit());
        assertTrue(ProfileNames.set(context, false, "Mira"));
        ControllerPinManager.initialize(context);
        assertTrue(ControllerWorkspaceTestFixture.setPin(context, "2468"));
        ControllerWorkspaceTestFixture.selectDom();
    }

    private record Preview(LocalDate today, LocalDate alternate, TaskDefinition featured, TaskDefinition laterActive,
            TaskDefinition pending, TaskDefinition done, TaskDefinition oneTime, TaskDefinition doneOnce,
            TaskDefinition planning) { }

    private Preview seedPreview() throws Exception {
        ZoneId zone = ZoneId.systemDefault();
        LocalDateTime clock = LocalDateTime.now(zone).withSecond(0).withNano(0);
        LocalDate today = clock.toLocalDate();
        LocalDate alternate = today.getDayOfWeek() == DayOfWeek.SUNDAY ? today.minusDays(1) : today.plusDays(1);
        LocalTime opened = clock.toLocalTime().minusMinutes(25);
        if (opened.isAfter(clock.toLocalTime())) opened = LocalTime.MIDNIGHT;
        LocalDateTime starts = today.atTime(opened);
        LocalDateTime otherStarts = starts.plusMinutes(1);
        assertFalse("Use a guest clock with room for two distinct active starts today", otherStarts.isAfter(clock));
        LocalDateTime later = clock.plusHours(1);
        if (!later.toLocalDate().equals(today)) later = today.atTime(23, 55);
        TaskDefinition featured = task("evening", "Evening check-in", starts, zone,
                EnumSet.allOf(DayOfWeek.class), 12, 150);
        TaskDefinition laterActive = task("journal", "Write a journal note", otherStarts, zone,
                Set.of(today.getDayOfWeek()), 8, 85);
        TaskDefinition pending = task("reading", "Reading time", otherStarts, zone,
                Set.of(today.getDayOfWeek()), 8, 150);
        TaskDefinition done = task("stretch", "Stretch break", otherStarts, zone,
                Set.of(today.getDayOfWeek()), 5, 150);
        TaskDefinition oneTime = task("desk", "Set up your desk", later, zone, Set.of(), 20, 100);
        TaskDefinition doneOnce = task("supplies", "Put away your supplies", starts, zone, Set.of(), 6, 150);
        TaskDefinition planning = task("planning", "Weekly planning", alternate.atTime(13, 30), zone,
                Set.of(alternate.getDayOfWeek()), 10, 90);
        List<TaskDefinition> tasks = List.of(featured, laterActive, pending, done, oneTime, doneOnce, planning);
        fixtureIds = Set.of(featured.id, laterActive.id, pending.id, done.id, oneTime.id, doneOnce.id, planning.id);
        // Receive normal quoted reward revisions, which the Sub's genuine Tasks renderer understands.
        JSONArray incoming = new JSONArray();
        for (TaskDefinition task : tasks) addAuthoredTask(incoming, task);
        assertEquals(incoming.length(), store.receive(SCOPE, incoming, true, false, true, false, true, true));
        recordSubmission(pending, today, false);
        recordSubmission(done, today, true);
        recordSubmission(doneOnce, today, true);
        return new Preview(today, alternate, featured, laterActive, pending, done, oneTime, doneOnce, planning);
    }

    private static TaskDefinition task(String id, String title, LocalDateTime start, ZoneId zone,
            Set<DayOfWeek> weekdays, int reward, int minutes) {
        return new TaskDefinition("preview_" + id, title, "Leave a short note when you finish.", start, zone,
                Duration.ofMinutes(minutes).toMillis(), weekdays, false, false, null, reward);
    }

    private static void addAuthoredTask(JSONArray incoming, TaskDefinition task) throws Exception {
        long authored = task.firstStart.toLocalDate().minusDays(1).atTime(12, 0).atZone(task.zone)
                .toInstant().toEpochMilli();
        TaskAction initial = new TaskAction(task.id + "_create", task.id, TaskAction.Kind.CREATE, null, authored - 1,
                "", "", List.of(), task);
        TaskAction terms = new TaskAction(task.id + "_terms", task.id, TaskAction.Kind.REVISE,
                task.firstStart.toLocalDate(), authored, "", "", List.of(), task, initial.id);
        for (TaskAction action : List.of(initial, terms)) incoming.put(new JSONObject()
                .put("seq", incoming.length() + 1).put("action", action.wireJson(action == terms)));
    }

    private void recordSubmission(TaskDefinition task, LocalDate date, boolean approve) throws Exception {
        long start = task.start(date).toEpochMilli();
        TaskAction proof = new TaskAction(task.id + "_proof", task.id, TaskAction.Kind.SUBMIT, date,
                start + 5_000, "Checked this off.", "", List.of(), null, task.id + "_terms");
        assertTrue(store.append(SCOPE, proof, false, false));
        if (approve) assertTrue(store.append(SCOPE, new TaskAction(task.id + "_accept", task.id, TaskAction.Kind.ACCEPT,
                date, proof.at + 1_000, "", proof.id, List.of(), null), true, false));
    }

    private void captureSub(Preview preview) throws Exception {
        ControllerPinManager.enterSubMode();
        assertStatus(preview.featured, preview.today, TaskEngine.Status.ACTIVE);
        assertStatus(preview.laterActive, preview.today, TaskEngine.Status.ACTIVE);
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, "task_points:" + id(preview.featured, preview.today));
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                assertSummaryFirst(body);
                assertDay(body, preview.today, true, activity.getString(R.string.tasks_day_progress, 2, TASKS_TODAY));
                assertDone(body, "recurring", id(preview.done, preview.today));
                assertDone(body, "one_time", id(preview.doneOnce, preview.today));
                View oneTime = body.findViewWithTag("tasks_group:one_time");
                assertNotNull(oneTime.findViewWithTag("task:" + id(preview.oneTime, preview.today)));
                assertInlinePoints(body, id(preview.featured, preview.today));
                assertRecurringLead(body, preview, true);
            });
            capture(page, "01-sub-today");
            scrollToOneTime(page, preview);
            capture(page, "02-sub-one-time");
            tap("tasks_date:" + preview.alternate);
            boolean futureDay = preview.alternate.isAfter(preview.today);
            if (futureDay) {
                assertStatus(preview.featured, preview.alternate, TaskEngine.Status.SCHEDULED);
                assertStatus(preview.planning, preview.alternate, TaskEngine.Status.SCHEDULED);
            }
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                assertSummaryFirst(body);
                String ratio = text(body, "tasks_date_progress:" + preview.alternate).getText().toString();
                assertNotEquals(activity.getString(R.string.tasks_day_progress, 2, TASKS_TODAY), ratio);
                assertDay(body, preview.alternate, true, ratio);
                ViewGroup recurring = recurring(body);
                assertEquals("An alternate day without an active lead has no hero", 0, featuredCount(recurring));
                if (futureDay) {
                    assertNotNull(recurring.findViewWithTag("task:" + id(preview.featured, preview.alternate)));
                    assertNotNull(recurring.findViewWithTag("task:" + id(preview.planning, preview.alternate)));
                }
            });
            capture(page, "03-sub-another-day");
        }
    }

    private void assertNonActiveFirstStaysCompact(Preview preview) throws Exception {
        ControllerPinManager.enterSubMode();
        recordSubmission(preview.featured, preview.today, false);
        assertStatus(preview.featured, preview.today, TaskEngine.Status.PENDING);
        assertStatus(preview.laterActive, preview.today, TaskEngine.Status.ACTIVE);
        try (ActivityScenario<TasksActivity> page = launch()) {
            String pending = "task_preview_status:" + id(preview.featured, preview.today);
            awaitTag(page, pending);
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                assertRecurringLead(body, preview, false);
                assertEquals(activity.getString(R.string.tasks_awaiting_review), text(body, pending).getText().toString());
            });
        }
    }

    private void assertStatus(TaskDefinition task, LocalDate date, TaskEngine.Status status) throws Exception {
        assertEquals(status, store.load(SCOPE).occurrence(task.id, date, System.currentTimeMillis()).status);
    }

    private static void assertRecurringLead(View body, Preview preview, boolean activeFirst) {
        ViewGroup recurring = recurring(body);
        String firstId = id(preview.featured, preview.today);
        String laterId = id(preview.laterActive, preview.today);
        View first = recurring.getChildAt(0);
        assertNotNull(first);
        assertNotNull("Chronological first routine stays at the top", first.findViewWithTag("task:" + firstId));
        assertNotNull("The later active routine remains visible", recurring.findViewWithTag("task:" + laterId));
        assertEquals("Only an active first routine can be featured", activeFirst ? 1 : 0, featuredCount(recurring));
        if (activeFirst) assertNotNull(first.findViewWithTag("task_featured:" + firstId));
    }

    private static ViewGroup recurring(View body) {
        ViewGroup group = body.findViewWithTag("tasks_group:recurring");
        assertNotNull(group);
        return group;
    }

    private static int featuredCount(View view) {
        int count = view.getTag() instanceof String tag && tag.startsWith("task_featured:") ? 1 : 0;
        if (view instanceof ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) count += featuredCount(group.getChildAt(i));
        return count;
    }

    private void captureDom(Preview preview) throws Exception {
        ControllerWorkspaceTestFixture.selectDom();
        try (ActivityScenario<TasksActivity> page = launch()) {
            String routineEdit = "task_edit_routine:" + preview.featured.id;
            awaitTag(page, routineEdit);
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                assertSummaryFirst(body);
                View pending = body.findViewWithTag("tasks_group:pending");
                assertNotNull("Pending card should be populated", pending);
                assertNotNull(pending.findViewWithTag("task_open:" + id(preview.pending, preview.today)));
                View doneRoutine = body.findViewWithTag("tasks_routine:" + preview.done.id);
                assertNotNull("A completed routine remains among the Dom's routines", doneRoutine);
                assertEquals(activity.getString(R.string.tasks_done),
                        text(doneRoutine, "tasks_routine_status:" + preview.done.id).getText().toString());
                assertDone(body, "one_time", id(preview.doneOnce, preview.today));
            });
            capture(page, "04-dom-tasks");
        }
    }

    private static void assertSummaryFirst(ViewGroup body) {
        View summary = body.findViewWithTag("tasks_summary");
        assertNotNull("The overall stats card is on the page", summary);
        assertSame("Overall stats should be the first Tasks card", summary, body.getChildAt(0));
        LinearLayout row = summary.findViewWithTag("tasks_counts");
        assertEquals("The existing four overall statistics are visible", 4, row.getChildCount());
        assertEquals("2", ((TextView) ((ViewGroup) row.getChildAt(3)).getChildAt(0)).getText().toString());
        var config = body.getResources().getConfiguration();
        if (config.screenWidthDp >= 390 && config.fontScale < 1.3f)
            assertEquals("The stats fit a single row at a normal phone width", LinearLayout.HORIZONTAL, row.getOrientation());
    }

    private void scrollToOneTime(ActivityScenario<TasksActivity> page, Preview preview) {
        int[] previousPosition = new int[1];
        page.onActivity(activity -> {
            ScrollView scroll = activity.findViewById(R.id.role_page_scroll);
            View group = scroll.findViewWithTag("tasks_group:one_time");
            assertNotNull(group);
            int[] scrollLocation = new int[2], groupLocation = new int[2];
            scroll.getLocationOnScreen(scrollLocation);
            group.getLocationOnScreen(groupLocation);
            previousPosition[0] = scroll.getScrollY();
            int target = previousPosition[0] + groupLocation[1] - scrollLocation[1] - PersonUi.dp(activity, 40);
            scroll.scrollTo(0, target);
        });
        instrumentation.waitForIdleSync();
        page.onActivity(activity -> {
            ScrollView scroll = activity.findViewById(R.id.role_page_scroll);
            assertTrue("The separate One-time capture must have scrolled", scroll.getScrollY() > previousPosition[0]);
            View group = scroll.findViewWithTag("tasks_group:one_time");
            View navigation = activity.findViewById(R.id.bottom_navigation);
            Rect nav = new Rect();
            assertTrue(navigation.getGlobalVisibleRect(nav));
            for (TaskDefinition task : List.of(preview.oneTime, preview.doneOnce)) {
                View row = group.findViewWithTag("task:" + id(task, preview.today));
                assertNotNull(row);
                Rect bounds = new Rect();
                assertTrue("The One-time task is visible", row.getGlobalVisibleRect(bounds));
                assertEquals("Show the entire row without scroll clipping", row.getHeight(), bounds.height());
                assertTrue("The One-time task clears floating navigation", bounds.bottom <= nav.top);
            }
        });
    }

    private static void assertDay(View body, LocalDate day, boolean selected, String expected) {
        ViewGroup cell = body.findViewWithTag("tasks_date:" + day);
        assertNotNull(cell);
        assertEquals(selected, cell.isSelected());
        TextView progress = text(cell, "tasks_date_progress:" + day);
        assertEquals(expected, progress.getText().toString());
        assertTrue("The ratio occupies a second line below the date", progress.getTop() >= cell.getChildAt(0).getBottom());
    }

    private static void assertDone(View body, String section, String occurrence) {
        View group = body.findViewWithTag("tasks_group:" + section);
        assertNotNull("Missing " + section + " section", group);
        View row = group.findViewWithTag("task:" + occurrence);
        assertNotNull("A completed task stays in " + section, row);
        TextView status = text(row, "task_preview_status:" + occurrence);
        assertEquals(status.getContext().getString(R.string.tasks_done), status.getText().toString());
    }

    private static void assertInlinePoints(View body, String occurrence) {
        TextView title = text(body, "task_title:" + occurrence);
        TextView points = text(body, "task_points:" + occurrence);
        assertSame("Task title and reward are in one row", title.getParent(), points.getParent());
        Rect titleBounds = new Rect(), pointsBounds = new Rect();
        assertTrue(title.getGlobalVisibleRect(titleBounds));
        assertTrue(points.getGlobalVisibleRect(pointsBounds));
        assertTrue("The Points chip is beside the title", titleBounds.right <= pointsBounds.left
                || pointsBounds.right <= titleBounds.left);
        assertTrue("The Points chip shares the title line", titleBounds.top < pointsBounds.bottom
                && pointsBounds.top < titleBounds.bottom);
    }

    private static TextView text(View parent, String tag) {
        TextView view = parent.findViewWithTag(tag);
        assertNotNull("Missing view " + tag, view);
        return view;
    }

    private static String id(TaskDefinition definition, LocalDate date) { return definition.occurrenceId(date); }

    private ActivityScenario<TasksActivity> launch() {
        return ActivityScenario.launch(new Intent(context, TasksActivity.class));
    }

    private void awaitTag(ActivityScenario<TasksActivity> page, String tag) {
        AtomicBoolean found = new AtomicBoolean();
        long deadline = SystemClock.uptimeMillis() + 8_000;
        do {
            page.onActivity(activity -> {
                View view = activity.findViewById(android.R.id.content).findViewWithTag(tag);
                found.set(view != null && view.isShown() && view.getWidth() > 0);
            });
            if (found.get()) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        fail("Tasks preview did not render " + tag);
    }

    private void tap(String tag) {
        onView(withTagValue(is(tag))).perform(NativeUiActions.revealAboveNavigation(), click());
    }

    private void capture(ActivityScenario<TasksActivity> page, String name) throws Exception {
        captureNativeFrame(instrumentation, page, new File(captures, name + ".png"));
    }

    public static void captureNativeFrame(Instrumentation instrumentation, ActivityScenario<TasksActivity> page,
            File output) throws Exception {
        CountDownLatch committed = new CountDownLatch(1);
        page.onActivity(activity -> {
            View decor = activity.getWindow().getDecorView();
            assertTrue("Use a hardware-rendered Android guest", decor.isHardwareAccelerated());
            if (Build.VERSION.SDK_INT >= 29) decor.getViewTreeObserver().registerFrameCommitCallback(committed::countDown);
            decor.invalidate();
        });
        assertTrue("Wait for a newly committed hardware frame", committed.await(5, TimeUnit.SECONDS));
        Bitmap pixels = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY).takeScreenshot();
        assertNotNull("Actual Android screenshot", pixels);
        try (OutputStream file = Files.newOutputStream(output.toPath(),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            assertTrue(pixels.compress(Bitmap.CompressFormat.PNG, 100, file));
        } finally { pixels.recycle(); }
    }

    private void requireEmptyTasks() throws Exception {
        synchronized (SubFeaturePolicy.LOCK) {
            assertTrue(store.load(SCOPE).definitions().isEmpty());
            SQLiteDatabase database = store.getReadableDatabase();
            for (String table : TASK_TABLES) try (Cursor rows = database.query(table, new String[]{"scope"},
                    "scope=?", new String[]{SCOPE}, null, null, null, "1")) {
                assertFalse("Use an empty Tasks guest, including " + table, rows.moveToFirst());
            }
        }
    }

    private void clearPreviewTasks() throws Exception {
        if (fixtureIds.isEmpty()) return;
        synchronized (SubFeaturePolicy.LOCK) {
            TaskEngine engine = store.load(SCOPE);
            for (TaskDefinition task : engine.definitions())
                assertTrue("Do not delete another task fixture's rows", fixtureIds.contains(task.id));
            List<String> notificationTags = new ArrayList<>();
            for (TaskAction action : engine.actions()) notificationTags.add("tasks:" + SCOPE + ":" + action.id);
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            for (StatusBarNotification notification : manager.getActiveNotifications())
                if (notificationTags.contains(notification.getTag())) manager.cancel(notification.getTag(), notification.getId());
            SQLiteDatabase database = store.getWritableDatabase();
            database.beginTransaction();
            try {
                for (String table : TASK_TABLES) database.delete(table, "scope=?", new String[]{SCOPE});
                database.setTransactionSuccessful();
            } finally { database.endTransaction(); }
        }
    }
}
