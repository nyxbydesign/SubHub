package com.subhub.app.people;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.Espresso.pressBack;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.closeSoftKeyboard;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.isSelected;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.View;
import android.widget.EditText;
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
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import com.subhub.app.tasks.TaskDefinition;
import com.subhub.app.tasks.TaskEngine;
import com.subhub.app.tasks.TaskRepository;
import com.subhub.app.tasks.TasksActivity;
import com.subhub.app.tasks.TasksPolishPreviewAndroidTest;
import java.io.File;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.runner.RunWith;
import org.junit.runners.model.Statement;

/** Captures the real Points-enabled editors against an isolated Demo Sub. */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 29)
public final class TasksEditorPolishPreviewAndroidTest {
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

    @Test public void capturePointsEnabledTaskEditors() throws Exception {
        assertTrue("Use an unpaired preview guest", RemoteFeature.get(context).store.peers(false).isEmpty());
        assertFalse("Use an idle preview guest", LocalSessionControls.isActive(context));
        assertTrue(context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0).edit()
                .putString(DeviceRolePreferences.KEY_MODE, DeviceRolePreferences.Mode.BOTH.name()).commit());
        ControllerPinManager.initialize(context);
        assertTrue(ControllerWorkspaceTestFixture.setPin(context, "2468"));
        ControllerWorkspaceTestFixture.selectDom();
        try (InternalSubUiFixture owned = new InternalSubUiFixture(context)) {
            try {
                assertTrue(DummySubPreview.toggle(context));
                TaskRepository tasks = new TaskRepository(context, DummySubPreview.ID);
                assertTrue(tasks.pointsRewardsSupported());
                ZoneId zone = ZoneId.systemDefault();
                LocalDate later = LocalDate.now(zone).plusDays(2);
                TaskDefinition routine = new TaskDefinition("preview_routine", "Evening check-in",
                        "Write a short note about your day.", later.atTime(18, 30), zone, Duration.ofMinutes(90).toMillis(),
                        EnumSet.of(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY), false, false, null, 15);
                TaskDefinition once = new TaskDefinition("preview_one_time", "Set up your desk",
                        "Clear space for the week ahead.", later.plusDays(2).atTime(18, 0), zone,
                        Duration.ofHours(2).toMillis(), Set.of(), false, false, null, 20);
                tasks.create(routine);
                tasks.create(once);
                File captures = new File(context.getExternalFilesDir(null), "tasks-preview/" + run);
                assertTrue(captures.isDirectory() || captures.mkdirs());
                try (ActivityScenario<TasksActivity> page = ActivityScenario.launch(authorizedTaskRoute())) {
                    captureEditors(page, routine, once, captures);
                }
            } finally { integration.drainReaders(); }
        }
    }

    @Test public void optionalDueTimeSavesOneTimeAndRecurringTasks() throws Exception {
        assertTrue("Use an unpaired preview guest", RemoteFeature.get(context).store.peers(false).isEmpty());
        assertFalse("Use an idle preview guest", LocalSessionControls.isActive(context));
        SharedPreferences settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        Map<String, ?> originalSettings = new LinkedHashMap<>(settings.getAll());
        DeviceRolePreferences.Mode originalRole = DeviceRolePreferences.get(context);
        boolean originalDom = ControllerPinManager.isDomModeActive();
        ControllerPinManager.initialize(context);
        try (InternalSubUiFixture owned = new InternalSubUiFixture(context)) {
            try {
                assertTrue(ControllerWorkspaceTestFixture.setPin(context, ControllerWorkspaceTestFixture.PIN));
                assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(
                        context, ControllerWorkspaceTestFixture.PIN));
                assertTrue(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.BOTH));
                assertTrue(DummySubPreview.toggle(context));
                TaskRepository author = new TaskRepository(context, DummySubPreview.ID);
                LocalDate date = LocalDate.now(ZoneId.systemDefault()).plusDays(2);
                try (ActivityScenario<TasksActivity> page = ActivityScenario.launch(authorizedTaskRoute())) {
                    TaskDefinition one = createScheduledTask(page, author, "One-time without a deadline", date, false, "");
                    TaskDefinition routine = createScheduledTask(page, author, "Routine without a deadline", date, true, "");
                    TaskDefinition timed = createScheduledTask(page, author, "One-time with a deadline", date, false, "09:30");

                    assertEquals(3, author.engine().definitions().size());
                    assertFalse(one.recurring());
                    assertTrue(routine.recurring());
                    for (TaskDefinition task : new TaskDefinition[]{one, routine}) {
                        assertEquals(TaskDefinition.NO_DURATION_MILLIS, task.durationMillis);
                        assertFalse(task.hasDeadline());
                        assertNull(task.end(date));
                    }
                    TaskEngine persisted = author.engine();
                    LocalDate next = persisted.nextOccurrenceDate(routine.id, date.plusDays(1));
                    assertEquals(date.plusDays(1), next);
                    assertNull(routine.end(next));
                    assertEquals(TaskEngine.Status.ACTIVE, persisted.occurrence(
                            routine.id, next, routine.start(next).plusSeconds(120).toEpochMilli()).status);
                    assertTrue(timed.hasDeadline());
                    assertEquals(Duration.ofMinutes(75).toMillis(), timed.durationMillis);
                    assertEquals(timed.start(date).plus(Duration.ofMinutes(75)), timed.end(date));

                    assertTaskWindow(page, one, date);
                    assertTaskWindow(page, routine, date);
                    assertTaskWindow(page, timed, date);
                }
            } finally { integration.drainReaders(); }
        } finally {
            OwnedFixtureCleanup cleanup = new OwnedFixtureCleanup();
            cleanup.attempt(() -> {
                if (DeviceRolePreferences.get(context) == originalRole) return;
                assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(
                        context, ControllerWorkspaceTestFixture.PIN));
                assertTrue(DeviceRolePreferences.set(context, originalRole));
            });
            cleanup.attempt(() -> SharedPreferenceTestRestore.restore(settings, originalSettings));
            cleanup.attempt(() -> {
                if (originalDom) ControllerWorkspaceTestFixture.selectDom();
                else ControllerPinManager.enterSubMode();
            });
            cleanup.finish();
        }
    }

    private TaskDefinition createScheduledTask(ActivityScenario<TasksActivity> page, TaskRepository author,
            String title, LocalDate date, boolean repeating, String due) throws Exception {
        awaitTag(page, "tasks_create", true);
        tap("tasks_create");
        String kind = repeating ? "tasks_kind_recurring" : "tasks_kind_one_time";
        awaitTag(page, kind);
        if (!repeating) tap(kind);
        onView(withTagValue(is(kind))).check(matches(isSelected()));
        editSchedule("tasks_title", title);
        editSchedule("tasks_date", date.toString());
        editSchedule("tasks_start_time", "08:15");
        onView(withText(R.string.tasks_due_optional)).perform(NativeUiActions.revealAboveNavigation())
                .check(matches(isCompletelyDisplayed()));
        editSchedule("tasks_due_time", due);
        onView(withTagValue(is("tasks_due_time"))).check(matches(withText(due)));
        awaitTag(page, "tasks_save");
        onView(withTagValue(is("tasks_save"))).check(matches(isCompletelyDisplayed())).perform(click());
        awaitTag(page, "tasks_create");
        return author.engine().definitions().stream().filter(task -> task.title.equals(title))
                .findFirst().orElseThrow();
    }

    private void editSchedule(String tag, String copy) {
        onView(withTagValue(is(tag))).perform(NativeUiActions.revealAboveNavigation(),
                replaceText(copy), closeSoftKeyboard());
    }

    private void assertTaskWindow(ActivityScenario<TasksActivity> page, TaskDefinition task, LocalDate date) {
        String occurrence = task.occurrenceId(date);
        awaitTag(page, "task_open:" + occurrence);
        tap("task_open:" + occurrence);
        String windowTag = "task_window:" + occurrence;
        awaitTag(page, windowTag);
        page.onActivity(activity -> {
            var locale = activity.getResources().getConfiguration().getLocales().get(0);
            DateTimeFormatter dateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale);
            String start = dateTime.format(task.start(date).atZone(task.zone));
            String expected;
            if (task.hasDeadline()) {
                var time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale);
                expected = activity.getString(R.string.tasks_window, start, time.format(task.end(date).atZone(task.zone)));
            } else {
                expected = activity.getString(R.string.tasks_starts_no_deadline, start);
                if (task.recurring())
                    expected = activity.getString(R.string.tasks_window_with_days, expected,
                            activity.getString(R.string.tasks_all_week));
            }
            TextView actual = activity.findViewById(android.R.id.content).findViewWithTag(windowTag);
            assertNotNull(actual);
            assertEquals(expected, actual.getText().toString());
        });
        pressBack();
        awaitTag(page, "tasks_create");
    }

    private Intent authorizedTaskRoute() {
        try (ActivityScenario<PeopleActivity> host = ActivityScenario.launch(PeopleActivity.class)) {
            Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(PersonActivity.class.getName(), null, false);
            try {
                host.onActivity(DummySubPreview::open);
                PersonActivity profile = (PersonActivity) instrumentation.waitForMonitorWithTimeout(monitor, 5_000);
                assertNotNull("The actual authorized Demo profile opened", profile);
                AtomicReference<Intent> route = new AtomicReference<>();
                instrumentation.runOnMainSync(() -> {
                    try { route.set(DummySubPreview.childIntent(profile, TasksActivity.class)); }
                    finally { profile.finish(); }
                });
                assertNotNull(route.get());
                return route.get();
            } finally { instrumentation.removeMonitor(monitor); }
        }
    }

    private void captureEditors(ActivityScenario<TasksActivity> page, TaskDefinition routine, TaskDefinition once,
            File captures) throws Exception {
        String editRoutine = "task_edit_routine:" + routine.id;
        awaitTag(page, editRoutine);
        tap(editRoutine);
        awaitTag(page, "tasks_frequency");
        assertEditorPreview(page, "15");
        TasksPolishPreviewAndroidTest.captureNativeFrame(instrumentation, page, new File(captures, "05-dom-edit-routine.png"));
        pressBack();
        String oneTimeId = once.occurrenceId(once.firstStart.toLocalDate());
        awaitTag(page, "task_open:" + oneTimeId);
        tap("task_open:" + oneTimeId);
        awaitTag(page, "edit_task:" + oneTimeId);
        tap("edit_task:" + oneTimeId);
        awaitTag(page, "tasks_date");
        assertEditorPreview(page, "20");
        TasksPolishPreviewAndroidTest.captureNativeFrame(instrumentation, page, new File(captures, "06-dom-edit-one-time.png"));
    }

    private void assertEditorPreview(ActivityScenario<TasksActivity> page, String expectedReward) {
        awaitTag(page, "tasks_pointsReward");
        awaitTag(page, "tasks_save_edit");
        page.onActivity(activity -> {
            View root = activity.findViewById(android.R.id.content);
            ScrollView scroll = root.findViewById(R.id.role_page_scroll);
            assertEquals("Capture the editor at the top", 0, scroll.getScrollY());
            EditText reward = root.findViewWithTag("tasks_pointsReward");
            assertEquals(expectedReward, reward.getText().toString());
            View footer = root.findViewWithTag("tasks_save_footer");
            assertNotNull("Save is pinned outside the editor scroll area", footer);
            View save = footer.findViewWithTag("tasks_save_edit");
            assertNotNull(save);
            assertTrue(save.isEnabled());
            Rect pointsBounds = fullyVisible(reward), saveBounds = fullyVisible(save);
            assertTrue("The footer must not cover the Points input", pointsBounds.bottom <= saveBounds.top);
        });
    }

    private static Rect fullyVisible(View view) {
        Rect bounds = new Rect();
        assertTrue("The editor control is visible in the capture", view.getGlobalVisibleRect(bounds));
        assertEquals("The editor control is not clipped", view.getHeight(), bounds.height());
        return bounds;
    }

    private void tap(String tag) {
        onView(withTagValue(is(tag))).perform(NativeUiActions.revealAboveNavigation(), click());
    }

    private void awaitTag(ActivityScenario<TasksActivity> page, String tag) {
        awaitTag(page, tag, false);
    }

    private void awaitTag(ActivityScenario<TasksActivity> page, String tag, boolean enabled) {
        AtomicBoolean found = new AtomicBoolean();
        long deadline = SystemClock.uptimeMillis() + 8_000;
        do {
            page.onActivity(activity -> {
                View view = activity.findViewById(android.R.id.content).findViewWithTag(tag);
                found.set(view != null && view.isShown() && view.getWidth() > 0 && (!enabled || view.isEnabled()));
            });
            if (found.get()) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        fail("Tasks preview did not render " + tag);
    }
}
