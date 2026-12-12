package com.subhub.app.tasks;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.Espresso.pressBack;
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
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import com.subhub.app.NativeUiActions;
import com.subhub.app.OwnedUiIntegrationFixture;
import com.subhub.app.R;
import com.subhub.app.TextFrameWitness;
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
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
    private static final AtomicInteger FRAME_SEQUENCE = new AtomicInteger();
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
        runOwnedPreview("", () -> captureCategoryDay(seedCategoryDay()));
    }

    @Test public void captureTerminalCategoryPreview() throws Exception {
        runOwnedPreview("-terminal", () -> captureTerminalDay(seedTerminalDay()));
    }

    @Test public void captureFeaturedPolicyPreview() throws Exception {
        runOwnedPreview("-hero-policy", () -> {
            Preview preview = seedPreview();
            captureSub(preview);
            captureDom(preview);
            assertNonActiveFirstStaysCompact(preview);
        });
    }

    @FunctionalInterface private interface PreviewCheck { void run() throws Exception; }

    private void runOwnedPreview(String suffix, PreviewCheck check) throws Exception {
        assertTrue("Use an unpaired preview guest", RemoteFeature.get(context).store.peers(false).isEmpty());
        assertFalse("Use an idle preview guest", LocalSessionControls.isActive(context));
        store = TaskRuntime.get(context).store;
        requireEmptyTasks();
        File parent = new File(context.getExternalFilesDir(null), "tasks-preview");
        assertTrue(parent.isDirectory() || parent.mkdirs());
        captures = new File(parent, run + suffix);
        assertTrue("Never overwrite existing preview evidence", captures.mkdir());

        try {
            preparePresentation();
            check.run();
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
            TaskDefinition planning) {
        int failedCount() { return alternate.isBefore(today) ? 1 : 0; }
    }

    private record CategoryDay(LocalDate today, LocalDate alternate, List<TaskDefinition> recurring,
            List<TaskDefinition> oneTime) { }

    private CategoryDay seedCategoryDay() throws Exception {
        ZoneId zone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(zone).withSecond(0).withNano(0);
        LocalDate today = now.toLocalDate();
        LocalDate alternate = today.getDayOfWeek() == DayOfWeek.SUNDAY ? today.minusDays(1) : today.plusDays(1);
        LocalDateTime start = now.minusMinutes(25);
        if (start.toLocalDate().isBefore(today)) start = today.atStartOfDay();
        assertTrue("The preview needs four distinct starts that have opened today", !start.plusMinutes(3).isAfter(now));
        Set<DayOfWeek> todayOnly = Set.of(today.getDayOfWeek());
        TaskDefinition active = task("evening", "Evening check-in", start, zone,
                EnumSet.allOf(DayOfWeek.class), 12, 150);
        TaskDefinition pending = task("reading", "Reading time", start.plusMinutes(1), zone, todayOnly, 8, 150);
        TaskDefinition stretch = task("stretch", "Stretch break", start.plusMinutes(2), zone, todayOnly, 5, 150);
        TaskDefinition notes = task("notes", "Write a journal note", start.plusMinutes(3), zone, todayOnly, 6, 150);
        TaskDefinition desk = task("desk", "Set up your desk", start.plusMinutes(3), zone, Set.of(), 20, 150);
        List<TaskDefinition> recurring = List.of(active, pending, stretch, notes);
        List<TaskDefinition> oneTime = List.of(desk);
        receiveDefinitions(recurring, oneTime);
        recordSubmission(pending, today, false);
        recordSubmission(stretch, today, true);
        recordSubmission(notes, today, true);
        assertStatus(active, today, TaskEngine.Status.ACTIVE);
        assertStatus(desk, today, TaskEngine.Status.ACTIVE);
        return new CategoryDay(today, alternate, recurring, oneTime);
    }

    private CategoryDay seedTerminalDay() throws Exception {
        ZoneId zone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(zone).withSecond(0).withNano(0);
        LocalDate today = now.toLocalDate();
        LocalDateTime start = now.minusMinutes(20);
        if (start.toLocalDate().isBefore(today)) start = today.atStartOfDay();
        assertFalse("The preview needs a genuine expired occurrence from today", start.plusMinutes(4).isAfter(now));
        Set<DayOfWeek> weekday = Set.of(today.getDayOfWeek());
        List<TaskDefinition> recurring = List.of(
                task("recurring_expired", "Morning checklist", start, zone, weekday, 0, 3),
                task("recurring_cancelled", "Water the plants", start.plusMinutes(1), zone, weekday, 0, 60),
                task("recurring_declined", "Reading notes", start.plusMinutes(2), zone, weekday, 0, 60));
        List<TaskDefinition> oneTime = List.of(
                task("once_declined", "Sort your papers", start, zone, Set.of(), 0, 60),
                task("once_expired", "Clear the downloads", start.plusMinutes(1), zone, Set.of(), 0, 3),
                task("once_cancelled", "Pack your bag", start.plusMinutes(2), zone, Set.of(), 0, 60));
        receiveDefinitions(recurring, oneTime);
        recordTerminal(recurring.get(0), today, TaskAction.Kind.TIMEOUT);
        recordTerminal(recurring.get(1), today, TaskAction.Kind.CANCEL_ONCE);
        recordTerminal(recurring.get(2), today, TaskAction.Kind.DENY);
        recordTerminal(oneTime.get(0), today, TaskAction.Kind.DENY);
        recordTerminal(oneTime.get(1), today, TaskAction.Kind.TIMEOUT);
        recordTerminal(oneTime.get(2), today, TaskAction.Kind.CANCEL_ONCE);
        return new CategoryDay(today, today.plusDays(1), recurring, oneTime);
    }

    private void receiveDefinitions(List<TaskDefinition> recurring, List<TaskDefinition> oneTime) throws Exception {
        List<TaskDefinition> tasks = new ArrayList<>(recurring);
        tasks.addAll(oneTime);
        fixtureIds = tasks.stream().map(task -> task.id).collect(java.util.stream.Collectors.toSet());
        JSONArray incoming = new JSONArray();
        for (TaskDefinition task : tasks) addAuthoredTask(incoming, task);
        assertEquals(incoming.length(), store.receive(SCOPE, incoming, true, false, true, false, true, true));
    }

    private void recordTerminal(TaskDefinition task, LocalDate date, TaskAction.Kind kind) throws Exception {
        if (kind == TaskAction.Kind.DENY) recordSubmission(task, date, false);
        boolean timeout = kind == TaskAction.Kind.TIMEOUT;
        long at = timeout ? task.end(date).toEpochMilli() + 1_000 : task.start(date).toEpochMilli() + 15_000;
        String submission = kind == TaskAction.Kind.DENY ? task.id + "_proof" : "";
        assertTrue(store.append(SCOPE, new TaskAction(task.id + "_outcome", task.id, kind, date, at,
                "", submission, List.of(), null, timeout ? task.id + "_terms" : ""), !timeout, false));
    }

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
        if (alternate.isBefore(today)) recordTerminal(planning, alternate, TaskAction.Kind.TIMEOUT);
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

    private void captureCategoryDay(CategoryDay day) throws Exception {
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            String lead = id(day.recurring.get(0), day.today);
            awaitTag(page, "task_featured:" + lead);
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                assertSummaryLast(body, 2, 0);
                assertDay(body, day.today, true, activity.getString(R.string.tasks_day_progress, 2, 5));
                View recurring = assertCategory(body, "recurring", R.string.tasks_recurring, day.recurring, day.today);
                assertCategory(body, "one_time", R.string.tasks_one_time, day.oneTime, day.today);
                assertEquals(1, featuredCount(recurring));
                assertInlineHeroIcon(recurring, lead);
                assertRowStatus(recurring, day.recurring.get(1), day.today, R.string.tasks_awaiting_review);
                assertRowStatus(recurring, day.recurring.get(2), day.today, R.string.tasks_done);
                assertRowStatus(recurring, day.recurring.get(3), day.today, R.string.tasks_done);
                assertInlinePoints(recurring, lead);
                View root = activity.findViewById(android.R.id.content);
                assertTrue(root.findViewById(R.id.primary_header_settings).isShown());
                assertNull("History has no icon next to Settings", root.findViewWithTag("tasks_header_history"));
                View history = body.findViewWithTag("tasks_history_preview");
                assertNotNull(history);
                assertNotNull(history.findViewWithTag("tasks_history_open"));
            });
            capture(page, "01-sub-today");
            captureOneTimeIfClipped(page, day.today, day.oneTime, "02-sub-one-time");

            tap("tasks_date:" + day.alternate);
            awaitTag(page, "tasks_one_time_empty");
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                View empty = assertCategory(body, "one_time", R.string.tasks_one_time, List.of(), day.alternate);
                assertEquals(activity.getString(R.string.tasks_no_one_time), text(empty, "tasks_one_time_empty").getText().toString());
                assertEquals(0, featuredCount(recurring(body)));
            });
            captureComposedFrame(page, day.alternate, "tasks_one_time_empty", "03-sub-empty-one-time");
            tap("tasks_history_open");
            awaitTag(page, "tasks_history_page");
            pressBack();
        }
    }

    private void captureTerminalDay(CategoryDay day) throws Exception {
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, "task:" + id(day.recurring.get(0), day.today));
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                assertSummaryLast(body, 0, 4);
                View recurring = assertCategory(body, "recurring", R.string.tasks_recurring, day.recurring, day.today);
                View oneTime = assertCategory(body, "one_time", R.string.tasks_one_time, day.oneTime, day.today);
                assertRowStatus(recurring, day.recurring.get(0), day.today, R.string.tasks_timed_out);
                assertRowStatus(recurring, day.recurring.get(1), day.today, R.string.tasks_cancelled);
                assertRowStatus(recurring, day.recurring.get(2), day.today, R.string.tasks_denied);
                assertRowStatus(oneTime, day.oneTime.get(0), day.today, R.string.tasks_denied);
                assertRowStatus(oneTime, day.oneTime.get(1), day.today, R.string.tasks_timed_out);
                assertRowStatus(oneTime, day.oneTime.get(2), day.today, R.string.tasks_cancelled);
                assertEquals(0, featuredCount(recurring));
            });
            capture(page, "01-terminal-today");
            captureOneTimeIfClipped(page, day.today, day.oneTime, "02-terminal-one-time");
        }
    }

    private static ViewGroup assertCategory(View body, String section, int label, List<TaskDefinition> tasks,
            LocalDate day) {
        ViewGroup group = body.findViewWithTag("tasks_group:" + section);
        assertNotNull("Keep the category visible even when empty: " + section, group);
        assertSame(body, group.getParent());
        assertTrue("The category has a single themed surface", group.getBackground() instanceof GradientDrawable);
        GradientDrawable surface = (GradientDrawable) group.getBackground();
        assertNull("The category fill is solid", surface.getColors());
        assertNotNull(surface.getColor());
        assertEquals(body.getContext().getColor(R.color.surface_card), surface.getColor().getDefaultColor());
        List<String> visible = new ArrayList<>();
        int headers = 0;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if ("home_card_header".equals(child.getTag())) {
                assertEquals(0, i);
                headers++;
                assertEquals(body.getContext().getString(label), text(child, "home_card_title").getText().toString());
            } else if (child.getTag() instanceof String tag && tag.startsWith("task:")) {
                assertNull("Every task uses the shared parent without a child card", child.getBackground());
                visible.add(tag);
            }
        }
        assertEquals("A single shared category header", 1, headers);
        List<String> expected = new ArrayList<>();
        for (TaskDefinition task : tasks) expected.add("task:" + id(task, day));
        assertEquals("Category rows follow scheduled start independently of status", expected, visible);
        return group;
    }

    private static void assertRowStatus(View group, TaskDefinition task, LocalDate date, int label) {
        String occurrence = id(task, date);
        View row = group.findViewWithTag("task:" + occurrence);
        assertNotNull(row);
        assertEquals(row.getContext().getString(label), text(row, "task_preview_status:" + occurrence).getText().toString());
    }

    private void captureSub(Preview preview) throws Exception {
        ControllerPinManager.enterSubMode();
        assertStatus(preview.featured, preview.today, TaskEngine.Status.ACTIVE);
        assertStatus(preview.laterActive, preview.today, TaskEngine.Status.ACTIVE);
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, "task_points:" + id(preview.featured, preview.today));
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                assertSummaryLast(body, 2, preview.failedCount());
                assertDay(body, preview.today, true, activity.getString(R.string.tasks_day_progress, 2, TASKS_TODAY));
                assertDone(body, "recurring", id(preview.done, preview.today));
                assertDone(body, "one_time", id(preview.doneOnce, preview.today));
                View oneTime = body.findViewWithTag("tasks_group:one_time");
                assertNotNull(oneTime.findViewWithTag("task:" + id(preview.oneTime, preview.today)));
                assertInlinePoints(body, id(preview.featured, preview.today));
                assertRecurringLead(body, preview, true);
            });
            capture(page, "01-sub-today");
            captureOneTimeIfClipped(page, preview.today, List.of(preview.oneTime, preview.doneOnce), "02-sub-one-time");
            tap("tasks_date:" + preview.alternate);
            boolean futureDay = preview.alternate.isAfter(preview.today);
            if (futureDay) {
                assertStatus(preview.featured, preview.alternate, TaskEngine.Status.SCHEDULED);
                assertStatus(preview.planning, preview.alternate, TaskEngine.Status.SCHEDULED);
            }
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                assertSummaryLast(body, 2, preview.failedCount());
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
        View first = null;
        for (int i = 0; i < recurring.getChildCount(); i++) {
            View child = recurring.getChildAt(i);
            if (child.getTag() instanceof String tag && tag.startsWith("task:")) { first = child; break; }
        }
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
                assertSummaryLast(body, 2, preview.failedCount());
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

    private static void assertSummaryLast(ViewGroup body, int completed, int failed) {
        View summary = body.findViewWithTag("tasks_summary");
        assertNotNull("The overall stats card is on the page", summary);
        assertSame("Overall stats should be the last Tasks card", summary, body.getChildAt(body.getChildCount() - 1));
        LinearLayout row = summary.findViewWithTag("tasks_counts");
        assertEquals("Five overall statistics are visible", 5, row.getChildCount());
        ViewGroup completedCell = (ViewGroup) row.getChildAt(3);
        assertEquals(Integer.toString(completed), ((TextView) completedCell.getChildAt(0)).getText().toString());
        ViewGroup failedCell = (ViewGroup) row.getChildAt(4);
        assertEquals(Integer.toString(failed), ((TextView) failedCell.getChildAt(0)).getText().toString());
        assertEquals(body.getContext().getString(R.string.tasks_failed),
                ((TextView) failedCell.getChildAt(1)).getText().toString());
        var config = body.getResources().getConfiguration();
        if (config.screenWidthDp >= 390 && config.fontScale < 1.3f)
            assertEquals("The stats fit a single row at a normal phone width", LinearLayout.HORIZONTAL, row.getOrientation());
    }

    private void captureOneTimeIfClipped(ActivityScenario<TasksActivity> page, LocalDate day,
            List<TaskDefinition> tasks, String name) throws Exception {
        AtomicBoolean scrollNeeded = new AtomicBoolean();
        page.onActivity(activity -> scrollNeeded.set(!oneTimeRowsAboveNavigation(activity, day, tasks)));
        if (!scrollNeeded.get()) return;
        scrollToOneTime(page, day, tasks);
        captureComposedFrame(page, day, "task:" + id(tasks.get(0), day), name);
    }

    private static boolean oneTimeRowsAboveNavigation(TasksActivity activity, LocalDate day, List<TaskDefinition> tasks) {
        View group = activity.findViewById(R.id.role_page_body).findViewWithTag("tasks_group:one_time");
        assertNotNull(group);
        View navigation = activity.findViewById(R.id.bottom_navigation);
        Rect nav = new Rect();
        assertTrue(navigation.getGlobalVisibleRect(nav));
        for (TaskDefinition task : tasks) {
            View row = group.findViewWithTag("task:" + id(task, day));
            assertNotNull(row);
            Rect bounds = new Rect();
            if (!row.getGlobalVisibleRect(bounds) || bounds.height() != row.getHeight() || bounds.bottom > nav.top)
                return false;
        }
        return true;
    }

    private void scrollToOneTime(ActivityScenario<TasksActivity> page, LocalDate day, List<TaskDefinition> tasks) {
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
            assertTrue("All One-time rows must clear floating navigation before capture",
                    oneTimeRowsAboveNavigation(activity, day, tasks));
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

    private static void assertInlineHeroIcon(View body, String occurrence) {
        ViewGroup header = body.findViewWithTag("task_featured:" + occurrence);
        assertNotNull("The first active task has a large header", header);
        View icon = header.getChildAt(0);
        assertTrue(icon instanceof ImageView);
        TextView title = text(header, "task_title:" + occurrence);
        Rect iconBounds = new Rect(), titleBounds = new Rect();
        assertTrue(icon.getGlobalVisibleRect(iconBounds));
        assertTrue(title.getGlobalVisibleRect(titleBounds));
        assertTrue("The icon is beside the title", iconBounds.right <= titleBounds.left
                || titleBounds.right <= iconBounds.left);
        assertTrue("The icon shares the title line", iconBounds.top < titleBounds.bottom
                && titleBounds.top < iconBounds.bottom);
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

    private record FrameMark(View anchor, ColorDrawable paint, Rect bounds, Rect content, int scrollY) { }

    private void captureComposedFrame(ActivityScenario<TasksActivity> page, LocalDate day, String anchorTag,
            String name) throws Exception {
        int identity = FRAME_SEQUENCE.incrementAndGet();
        int color = Color.rgb(31 + identity * 37 % 192, 47 + identity * 71 % 176, 63 + identity * 43 % 160);
        File evidence = new File(captures, "composition");
        assertTrue(evidence.isDirectory() || evidence.mkdir());
        AtomicReference<FrameMark> installed = new AtomicReference<>();
        page.onActivity(activity -> installed.set(installFrameMark(activity, day, anchorTag, color)));
        FrameMark mark = installed.get();
        JSONObject receipt = new JSONObject().put("drawIdentity", identity).put("expectedArgb", color)
                .put("anchor", anchorTag).put("selectedDate", day.toString()).put("scrollY", mark.scrollY())
                .put("opaqueScreenBounds", mark.bounds().flattenToString())
                .put("comparedContentBounds", mark.content().flattenToString()).put("kernelRadius", 1);
        AtomicInteger lastObserved = new AtomicInteger();
        Bitmap witnessed = null;
        try {
            try {
                witnessed = awaitNativePixels(page, new File(evidence, name + "-missing-marker.png"), pixels -> {
                    lastObserved.set(witnessPixel(pixels, mark));
                    return containsMark(pixels, mark);
                });
                saveNativeFrame(witnessed, new File(evidence, name + "-marked.png"));
                page.onActivity(activity -> assertFrameState(activity, day, anchorTag, mark));
            } finally {
                page.onActivity(activity -> {
                    mark.anchor().getOverlay().remove(mark.paint());
                    mark.anchor().invalidate();
                });
            }
            Bitmap marked = witnessed;
            Bitmap clean = awaitNativePixels(page, new File(evidence, name + "-nonmatching-clean.png"),
                    pixels -> markerIsAbsent(pixels, mark) && sameContentOutsideMark(marked, pixels, mark));
            try {
                page.onActivity(activity -> assertFrameState(activity, day, anchorTag, mark));
                saveNativeFrame(clean, new File(captures, name + ".png"));
                receipt.put("cleanFrameMatchesWitnessOutsideMarker", true);
            } finally { clean.recycle(); }
        } finally {
            if (witnessed != null) witnessed.recycle();
            receipt.put("lastObservedArgb", lastObserved.get()).put("markerComposed", witnessed != null);
            Files.write(new File(evidence, name + ".json").toPath(), receipt.toString(2).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        }
    }

    private static FrameMark installFrameMark(TasksActivity activity, LocalDate day, String anchorTag, int color) {
        View body = activity.findViewById(R.id.role_page_body);
        View anchor = body.findViewWithTag(anchorTag);
        assertNotNull(anchor);
        Rect clip = TextFrameWitness.screenClip(anchor);
        Rect content = TextFrameWitness.screenClip(body);
        Rect navigation = TextFrameWitness.screenClip(activity.findViewById(R.id.bottom_navigation));
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(body);
        if (insets != null)
            content.top = Math.max(content.top, insets.getInsets(WindowInsetsCompat.Type.systemBars()).top);
        content.bottom = Math.min(content.bottom, navigation.top);
        int size = Math.max(6, PersonUi.dp(activity, 6));
        int left = clip.right - size - PersonUi.dp(activity, 4), top = clip.centerY() - size / 2;
        Rect marker = new Rect(left, top, left + size, top + size);
        assertTrue("The marker is inside the visible task and above navigation", clip.contains(marker) && content.contains(marker));
        int[] origin = new int[2];
        anchor.getLocationOnScreen(origin);
        ColorDrawable paint = new ColorDrawable(color);
        paint.setBounds(marker.left - origin[0], marker.top - origin[1], marker.right - origin[0], marker.bottom - origin[1]);
        ScrollView scroll = activity.findViewById(R.id.role_page_scroll);
        FrameMark mark = new FrameMark(anchor, paint, marker, content, scroll.getScrollY());
        assertFrameState(activity, day, anchorTag, mark);
        anchor.getOverlay().add(paint);
        anchor.invalidate();
        return mark;
    }

    private static void assertFrameState(TasksActivity activity, LocalDate day, String anchorTag, FrameMark mark) {
        View body = activity.findViewById(R.id.role_page_body);
        View chosenDay = body.findViewWithTag("tasks_date:" + day);
        assertNotNull(chosenDay);
        assertTrue("The witnessed frame belongs to the expected selected date", chosenDay.isSelected());
        assertSame("The exact task or empty label must still be rendered", mark.anchor(), body.findViewWithTag(anchorTag));
        ScrollView scroll = activity.findViewById(R.id.role_page_scroll);
        assertEquals("The witnessed scroll position must remain current", mark.scrollY(), scroll.getScrollY());
        assertTrue(TextFrameWitness.screenClip(mark.anchor()).contains(mark.bounds()));
    }

    private Bitmap awaitNativePixels(ActivityScenario<TasksActivity> page, File failed,
            java.util.function.Predicate<Bitmap> matches) throws Exception {
        awaitHardwareFrame(page);
        long deadline = SystemClock.uptimeMillis() + 5_000;
        while (true) {
            Bitmap candidate = screenshot(instrumentation);
            boolean accepted = false;
            try {
                accepted = matches.test(candidate);
                if (accepted) return candidate;
                if (SystemClock.uptimeMillis() >= deadline) {
                    saveNativeFrame(candidate, failed);
                    throw new AssertionError("Android never composed the expected Tasks frame: " + failed.getName());
                }
            } finally { if (!accepted) candidate.recycle(); }
            SystemClock.sleep(100);
        }
    }

    private static int witnessPixel(Bitmap pixels, FrameMark mark) {
        return pixels.getPixel(mark.bounds().centerX(), mark.bounds().centerY());
    }

    private static boolean containsMark(Bitmap pixels, FrameMark mark) {
        int x = mark.bounds().centerX(), y = mark.bounds().centerY();
        for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++)
            if (pixels.getPixel(x + dx, y + dy) != mark.paint().getColor()) return false;
        return true;
    }

    private static boolean markerIsAbsent(Bitmap pixels, FrameMark mark) {
        Rect bounds = mark.bounds();
        for (int y = bounds.top; y < bounds.bottom; y++) for (int x = bounds.left; x < bounds.right; x++)
            if (pixels.getPixel(x, y) == mark.paint().getColor()) return false;
        return true;
    }

    private static boolean sameContentOutsideMark(Bitmap marked, Bitmap clean, FrameMark mark) {
        Rect content = mark.content(), excluded = mark.bounds();
        int width = content.width();
        int[] before = new int[width], after = new int[width];
        for (int y = content.top; y < content.bottom; y++) {
            marked.getPixels(before, 0, width, content.left, y, width, 1);
            clean.getPixels(after, 0, width, content.left, y, width, 1);
            for (int x = 0; x < width; x++)
                if (!excluded.contains(content.left + x, y) && before[x] != after[x]) return false;
        }
        return true;
    }

    public static void captureNativeFrame(Instrumentation instrumentation, ActivityScenario<TasksActivity> page,
            File output) throws Exception {
        awaitHardwareFrame(page);
        Bitmap pixels = screenshot(instrumentation);
        try { saveNativeFrame(pixels, output); }
        finally { pixels.recycle(); }
    }

    private static void awaitHardwareFrame(ActivityScenario<TasksActivity> page) throws Exception {
        CountDownLatch committed = new CountDownLatch(1);
        page.onActivity(activity -> {
            View decor = activity.getWindow().getDecorView();
            assertTrue("Use a hardware-rendered Android guest", decor.isHardwareAccelerated());
            if (Build.VERSION.SDK_INT >= 29) decor.getViewTreeObserver().registerFrameCommitCallback(committed::countDown);
            decor.invalidate();
        });
        assertTrue("Wait for a newly committed hardware frame", committed.await(5, TimeUnit.SECONDS));
    }

    private static Bitmap screenshot(Instrumentation instrumentation) {
        Bitmap pixels = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY).takeScreenshot();
        assertNotNull("Actual Android screenshot", pixels);
        return pixels;
    }

    private static void saveNativeFrame(Bitmap pixels, File output) throws Exception {
        try (OutputStream file = Files.newOutputStream(output.toPath(),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            assertTrue(pixels.compress(Bitmap.CompressFormat.PNG, 100, file));
        }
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
