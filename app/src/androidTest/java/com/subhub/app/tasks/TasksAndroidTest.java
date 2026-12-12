package com.subhub.app.tasks;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.Espresso.onData;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.closeSoftKeyboard;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.doesNotExist;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isChecked;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.*;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.NotificationManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.espresso.intent.Intents;
import androidx.test.espresso.intent.matcher.IntentMatchers;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.NativeUiActions;
import com.subhub.app.R;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.people.People;
import com.subhub.app.people.PersonId;
import com.subhub.app.people.PersonRepository;
import com.subhub.app.people.PersonRoutes;
import com.subhub.app.people.PersonSnapshot;
import com.subhub.app.people.PersonUi;
import com.subhub.app.relationships.DomScopeObserverFixture;
import com.subhub.app.relationships.DomSubjectScope;
import com.subhub.app.relationships.RelationshipUi;
import com.subhub.app.remote.RemoteAssets;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Native controls against the real local ledger on an unpaired, empty Tasks fixture. */
@RunWith(AndroidJUnit4.class)
public final class TasksAndroidTest {
    @Rule public final com.subhub.app.OwnedUiIntegrationFixture integration =
            new com.subhub.app.OwnedUiIntegrationFixture();
    @Rule public final UiAutomationStateRule automation = new UiAutomationStateRule();
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private String titlePrefix = "Tasks UI " + UUID.randomUUID() + " ";
    private final Map<String, List<ContentValues>> originalRows = new LinkedHashMap<>();
    private final List<File> createdMediaFiles = new ArrayList<>();
    private Map<String, ?> originalConsent;
    private final Map<String, Map<String, ?>> presentationPreferences = new LinkedHashMap<>();
    private TaskRepository repository;
    private TaskStore store;
    private DomScopeObserverFixture overviewRelationships;
    private String scope;
    private boolean ownsFixture;

    @Before public void prepare() throws Exception {
        assertTrue("Use an unpaired Tasks UI guest", RemoteFeature.get(context).store.peers(false).isEmpty());
        repository = new TaskRepository(context, PersonId.LOCAL);
        store = TaskRuntime.get(context).store;
        scope = repository.target().scope;
        assertEquals("local", scope);
        synchronized (SubFeaturePolicy.LOCK) {
            assertTrue("Use an empty Tasks fixture; existing tasks are never removed", store.load(scope).definitions().isEmpty());
            SQLiteDatabase db = store.getReadableDatabase();
            for (String table : List.of("projections", "journal", "receipts", "cursors", "effects")) {
                ArrayList<ContentValues> rows = new ArrayList<>();
                try (Cursor cursor = db.query(table, null, "scope=?", new String[]{scope}, null, null, null)) {
                    while (cursor.moveToNext()) {
                        ContentValues row = new ContentValues();
                        for (int i = 0; i < cursor.getColumnCount(); i++) {
                            String key = cursor.getColumnName(i);
                            switch (cursor.getType(i)) {
                                case Cursor.FIELD_TYPE_NULL: row.putNull(key); break;
                                case Cursor.FIELD_TYPE_INTEGER: row.put(key, cursor.getLong(i)); break;
                                case Cursor.FIELD_TYPE_STRING: row.put(key, cursor.getString(i)); break;
                                default: throw new AssertionError("Unexpected task fixture column");
                            }
                        }
                        rows.add(row);
                    }
                }
                originalRows.put(table, rows);
            }
            ownsFixture = true;
        }
        SharedPreferences consent = context.getSharedPreferences(SubFeaturePolicy.STORE, 0);
        originalConsent = new LinkedHashMap<>(consent.getAll());
        assertTrue(consent.edit().putBoolean("tasks", true).putBoolean("hardcore_locally_consented", false).commit());
        assertTrue(context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0).edit()
                .putString(DeviceRolePreferences.KEY_MODE, DeviceRolePreferences.Mode.BOTH.name()).commit());
        ControllerPinManager.initialize(context);
        assertTrue(ControllerWorkspaceTestFixture.setPin(context, "2468"));
        ControllerWorkspaceTestFixture.selectDom();
        assertTrue(PersonRoutes.canEditLocal(context, PersonId.LOCAL));
        instrumentation.waitForIdleSync();
    }

    @After public void restore() throws Exception {
        integration.drainReaders();
        try {
            if (overviewRelationships != null) overviewRelationships.close();
        } finally { restoreTaskFixture(); }
    }

    private void restoreTaskFixture() throws Exception {
        for (Map.Entry<String, Map<String, ?>> saved : presentationPreferences.entrySet())
            SharedPreferenceTestRestore.restore(context.getSharedPreferences(saved.getKey(), 0), saved.getValue());
        if (ownsFixture) {
            synchronized (SubFeaturePolicy.LOCK) {
                TaskEngine engine = store.load(scope);
                for (TaskDefinition task : engine.definitions())
                    assertTrue("Do not delete another fixture's tasks", task.title.startsWith(titlePrefix));
                Set<String> ids = new java.util.HashSet<>();
                JSONArray actions = engine.json().getJSONArray("actions");
                for (int i = 0; i < actions.length(); i++) ids.add(actions.getJSONObject(i).getString("id"));
                NotificationManager notifications = context.getSystemService(NotificationManager.class);
                for (StatusBarNotification posted : notifications.getActiveNotifications()) {
                    for (String id : ids) if (("tasks:" + scope + ":" + id).equals(posted.getTag()))
                        notifications.cancel(posted.getTag(), posted.getId());
                }
                SQLiteDatabase db = store.getWritableDatabase();
                db.beginTransaction();
                try {
                    for (Map.Entry<String, List<ContentValues>> table : originalRows.entrySet()) {
                        db.delete(table.getKey(), "scope=?", new String[]{scope});
                        for (ContentValues row : table.getValue()) db.insertOrThrow(table.getKey(), null, row);
                    }
                    db.setTransactionSuccessful();
                } finally { db.endTransaction(); }
            }
        }
        if (originalConsent != null)
            SharedPreferenceTestRestore.restore(context.getSharedPreferences(SubFeaturePolicy.STORE, 0), originalConsent);
        for (File file : createdMediaFiles) {
            assertEquals(taskMediaRoot(), file.getParentFile());
            assertFalse(Files.isSymbolicLink(file.toPath()));
            assertTrue(!file.exists() || file.delete());
        }
    }

    @Test public void createWithNativeControlsAndRetainAuthorDraftAfterRecreation() throws Exception {
        assertFirstSelectedWeekdayPreservesDueTimeAcrossDst();
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, "tasks_summary");
            page.onActivity(activity -> {
                View card = activity.findViewById(android.R.id.content).findViewWithTag("tasks_summary");
                int vertical = activity.getResources().getDimensionPixelSize(R.dimen.ui_card_padding_vertical);
                assertEquals(vertical, card.getPaddingTop());
                assertEquals(vertical, card.getPaddingBottom());
            });
            awaitTag(page, "tasks_create");
            tap("tasks_create");
            onView(withTagValue(is("tasks_kind_recurring")))
                    .check(matches(androidx.test.espresso.matcher.ViewMatchers.isSelected()));
            edit("tasks_title", titlePrefix + "created");
            edit("tasks_text", "A synthetic task with clear instructions.");
            edit("tasks_date", LocalDate.now(ZoneId.systemDefault()).plusDays(1).toString());
            edit("tasks_start_time", "12:00");
            edit("tasks_due_time", "12:45");
            onView(withTagValue(is("tasks_allow_late")))
                    .check(matches(org.hamcrest.Matchers.not(androidx.test.espresso.matcher.ViewMatchers.isChecked())));
            tap("tasks_allow_late");
            assertAuthorFooterAboveNavigation(page);
            tapTaskControl(page, R.id.nav_tasks);
            awaitTag(page, "tasks_save");
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.primary_header_settings))
                    .perform(NativeUiActions.revealAboveNavigation());
            awaitNativeTaskControl(page, R.id.primary_header_settings);
            tapTaskControl(page, R.id.primary_header_settings);
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.primary_header_title))
                    .check(matches(withText(R.string.global_settings_title)));
            androidx.test.espresso.Espresso.pressBack();
            awaitTag(page, "tasks_save");
            onView(withTagValue(is("tasks_title"))).check(matches(withText(titlePrefix + "created")));
            assertAuthorFooterAboveNavigation(page);
            selectCustomWeekdays();
            tap("tasks_day_1"); tap("tasks_day_5"); tap("tasks_refusal");
            tap("tasks_tribute");
            onView(withTagValue(is("tasks_auto_approve")))
                    .check(matches(org.hamcrest.Matchers.not(androidx.test.espresso.matcher.ViewMatchers.isChecked())));
            tap("tasks_auto_approve");
            page.onActivity(activity -> {
                View body = activity.findViewById(R.id.role_page_body);
                CheckBox refusal = body.findViewWithTag("tasks_refusal");
                CheckBox tribute = body.findViewWithTag("tasks_tribute");
                LinearLayout options = (LinearLayout) refusal.getParent();
                assertSame(options, tribute.getParent());
                assertEquals(LinearLayout.HORIZONTAL, options.getOrientation());
                assertEquals(2, options.getChildCount());
                assertEquals(refusal.getTop(), tribute.getTop());
                assertTrue("Both controls fit side-by-side in reading order",
                        activity.getResources().getConfiguration().getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
                                ? tribute.getRight() <= refusal.getLeft() : refusal.getRight() <= tribute.getLeft());
                for (CheckBox option : new CheckBox[]{refusal, tribute}) {
                    android.text.Layout label = option.getLayout();
                    assertNotNull(label);
                    assertTrue(label.getHeight() <= option.getHeight()
                            - option.getCompoundPaddingTop() - option.getCompoundPaddingBottom());
                    assertEquals(option.length(), label.getLineEnd(label.getLineCount() - 1));
                    for (int line = 0; line < label.getLineCount(); line++)
                        assertEquals(0, label.getEllipsisCount(line));
                    assertTrue(option.isChecked());
                }
                assertFalse(containsText(body, "Requires the enabled Task failure rule in Tributes. "
                        + "Uses its amount and existing caps, armed state and wallet consent. "
                        + "Does not schedule automatic payment."));
            });
            page.recreate();
            awaitTag(page, "tasks_save");
            onView(withTagValue(is("tasks_refusal"))).check(matches(androidx.test.espresso.matcher.ViewMatchers.isChecked()));
            onView(withTagValue(is("tasks_tribute"))).check(matches(androidx.test.espresso.matcher.ViewMatchers.isChecked()));
            onView(withTagValue(is("tasks_auto_approve"))).check(matches(androidx.test.espresso.matcher.ViewMatchers.isChecked()));
            onView(withTagValue(is("tasks_allow_late"))).check(matches(androidx.test.espresso.matcher.ViewMatchers.isChecked()));
            tap("tasks_tribute");
            onView(withTagValue(is("tasks_refusal"))).check(matches(androidx.test.espresso.matcher.ViewMatchers.isChecked()));
            onView(withTagValue(is("tasks_zone"))).check(doesNotExist());
            onView(withTagValue(is("tasks_timezone"))).check(matches(withText(
                    context.getString(R.string.tasks_timezone, ZoneId.systemDefault().getId()))));
            onView(withTagValue(is("tasks_title"))).check(matches(withText(titlePrefix + "created")));
            onView(withTagValue(is("tasks_start_time"))).check(matches(withText("12:00")));
            onView(withTagValue(is("tasks_due_time"))).check(matches(withText("12:45")));
            onView(withTagValue(is("tasks_title"))).perform(NativeUiActions.revealAboveNavigation());
            capture("tasks-create");
            tap("tasks_save");
            await(() -> store.load(scope).definitions().size() == 1);
            TaskDefinition created = store.load(scope).definitions().get(0);
            assertEquals(titlePrefix + "created", created.title);
            assertEquals(45 * 60_000L, created.durationMillis);
            assertEquals(EnumSet.of(DayOfWeek.MONDAY, DayOfWeek.FRIDAY), created.weekdays);
            assertTrue(created.allowRefusal);
            assertTrue(created.autoApprove);
            assertTrue(created.allowLateSubmission);
            assertFalse(created.failureTribute);
            assertEquals(ZoneId.systemDefault(), created.zone);
            try {
                awaitTag(page, "tasks_create");
            } catch (AssertionError timeout) {
                AtomicReference<String> diagnostic = new AtomicReference<>();
                try {
                    page.onActivity(activity -> diagnostic.set(taskAuthorSaveState(activity)));
                } catch (IllegalStateException unavailable) {
                    diagnostic.set("scenarioState=" + page.getState());
                }
                throw new AssertionError("Task was stored but the author did not return to the Tasks list: "
                        + diagnostic.get(), timeout);
            }
            onView(withTagValue(is("tasks_allowed"))).check(doesNotExist());
            TaskEngine durable = store.load(scope);
            assertEquals(1, durable.definitions().size());
            JSONArray actions = durable.json().getJSONArray("actions");
            int creates = 0;
            for (int i = 0; i < actions.length(); i++) {
                org.json.JSONObject action = actions.getJSONObject(i);
                if (created.id.equals(action.getString("task")) && "CREATE".equals(action.getString("kind"))) creates++;
            }
            assertEquals("Returning to the list must not submit another CREATE", 1, creates);
        }
    }

    private static void assertFirstSelectedWeekdayPreservesDueTimeAcrossDst() {
        ZoneId zone = ZoneId.of("America/New_York");
        LocalDate anchor = LocalDate.of(2027, 3, 13);
        LocalTime start = LocalTime.of(1, 0), due = LocalTime.of(4, 0);
        Set<DayOfWeek> weekdays = Set.of(DayOfWeek.SUNDAY);
        LocalDate first = TasksActivity.firstScheduledDate(anchor, weekdays);
        assertEquals(LocalDate.of(2027, 3, 14), first);
        long length = TasksActivity.scheduleLength(first, start, due, 0, zone);
        TaskDefinition task = new TaskDefinition("dst-sunday", "Sunday task", "", anchor.atTime(start), zone,
                length, weekdays, false, false, null);
        assertEquals(anchor, task.firstStart.toLocalDate());
        assertEquals(first, task.nextDate(anchor));
        assertEquals(2 * 60 * 60_000L, task.durationMillis);
        assertEquals(due, task.end(first).atZone(zone).toLocalTime());
        assertEquals(anchor, TasksActivity.firstScheduledDate(anchor, Set.of()));
    }

    @Test public void subOnlyHeaderSurvivesDetailBackAndRecreation() throws Exception {
        assertTaskHeaderNavigation(DeviceRolePreferences.Mode.SUB_ONLY, false);
    }

    @Test public void bothSubHeaderSurvivesDetailBackAndRecreation() throws Exception {
        assertTaskHeaderNavigation(DeviceRolePreferences.Mode.BOTH, false);
    }

    @Test public void bothDomHeaderSurvivesDetailBackAndRecreation() throws Exception {
        assertTaskHeaderNavigation(DeviceRolePreferences.Mode.BOTH, true);
    }

    private void assertTaskHeaderNavigation(DeviceRolePreferences.Mode mode, boolean dom) throws Exception {
        TaskDefinition task = seed("header navigation", false);
        assertTrue(context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0).edit()
                .putString(DeviceRolePreferences.KEY_MODE, mode.name()).commit());
        if (dom) ControllerWorkspaceTestFixture.selectDom(); else ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, "task_open:" + occurrenceId(task));
            assertTaskHeader(page, mode, dom, false);
            TaskDefinition added = seed("arrives while list is open", false);
            awaitTag(page, "task_open:" + occurrenceId(added));
            for (int visit = 0; visit < 2; visit++) {
                openTask(page, task);
                assertTaskHeader(page, mode, dom, true);
                page.recreate();
                awaitTag(page, "task_detail:" + occurrenceId(task));
                assertTaskHeader(page, mode, dom, true);
                if (visit == 0) {
                    assertTrue(store.append(scope, new TaskAction(UUID.randomUUID().toString(), task.id,
                            TaskAction.Kind.SUBMIT, task.firstStart.toLocalDate(), System.currentTimeMillis(),
                            "Synthetic completion while detail is open", "", List.of(), null), false, false));
                    awaitTag(page, "task_submission:" + occurrenceId(task));
                    assertTaskHeader(page, mode, dom, true);
                }
                page.moveToState(Lifecycle.State.CREATED);
                page.moveToState(Lifecycle.State.RESUMED);
                awaitTag(page, "task_detail:" + occurrenceId(task));
                assertTaskHeader(page, mode, dom, true);
                awaitNativeTaskControl(page, R.id.button_back);
                AtomicReference<String> backTrace = new AtomicReference<>(visit == 0 ? "header Back" : "system Back");
                AtomicReference<TasksActivity> backHost = new AtomicReference<>();
                page.onActivity(activity -> {
                    backHost.set(activity);
                    backTrace.updateAndGet(previous -> previous + "; before=" + taskNavigationState(activity));
                });
                boolean nativeWitness = visit == 0 && Boolean.parseBoolean(InstrumentationRegistry.getArguments()
                        .getString("header_touch_witness", "false"));
                try (com.subhub.app.NativeWindowTouchWitness touch = nativeWitness
                        ? com.subhub.app.NativeWindowTouchWitness.begin(instrumentation, backHost.get(),
                                R.id.button_back, mode.name()) : null) {
                    if (visit == 0) tapTaskControl(page, R.id.button_back);
                    else androidx.test.espresso.Espresso.pressBack();
                    instrumentation.runOnMainSync(() -> backTrace.updateAndGet(previous -> previous
                            + "; immediatelyAfter=" + taskNavigationState(backHost.get())));
                    try { awaitTag(page, "task_open:" + occurrenceId(task)); }
                    catch (AssertionError | IllegalStateException failure) {
                        throw new AssertionError(taskNavigationDiagnostic(page, backHost.get(), backTrace.get())
                                + (touch == null ? "" : "; " + touch.describe()), failure);
                    }
                }
                assertTaskHeader(page, mode, dom, false);
                page.recreate();
                awaitTag(page, "task_open:" + occurrenceId(task));
                assertTaskHeader(page, mode, dom, false);
            }
            if (!dom) {
                TaskDefinition last = null;
                for (int index = 0; index < 6; index++) last = seed("scroll row " + index, false);
                awaitTag(page, "task_open:" + occurrenceId(last));
            }
            openTask(page, task);
            assertTaskHeader(page, mode, dom, true);
            awaitNativeTaskControl(page, R.id.nav_tasks);
            page.onActivity(activity -> assertTrue(activity.findViewById(R.id.nav_tasks).isSelected()));
            if (dom) {
                // Dom's selected section root is the overview, not this local Sub task list.
                Intents.init();
                try {
                    Intents.intending(IntentMatchers.hasComponent(TasksOverviewActivity.class.getName()))
                            .respondWith(new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null));
                    tapTaskControl(page, R.id.nav_tasks);
                    Intents.intended(IntentMatchers.hasComponent(TasksOverviewActivity.class.getName()));
                    Intent route = Intents.getIntents().stream().filter(intent -> intent.getComponent() != null
                            && TasksOverviewActivity.class.getName().equals(intent.getComponent().getClassName()))
                            .findFirst().get();
                    assertTrue((route.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0);
                    assertTrue(route.getBooleanExtra(com.subhub.app.util.SubHubNavigation.EXTRA_SECTION_HOME, false));
                } finally { Intents.release(); }
            } else {
                tapTaskControl(page, R.id.nav_tasks);
                awaitTag(page, "task_open:" + occurrenceId(task));
                assertTaskHeader(page, mode, false, false);
                page.onActivity(activity -> assertTrue("Synthetic task list overflows the viewport",
                        ((android.widget.ScrollView) activity.findViewById(R.id.role_page_content).getParent())
                                .canScrollVertically(1)));
                awaitNativeTaskControl(page, R.id.nav_tasks);
                onView(androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(android.widget.ScrollView.class))
                        .perform(swipeTaskListAboveNavigation());
                page.onActivity(activity -> assertTrue("Native swipe moves the task list",
                        ((android.widget.ScrollView) activity.findViewById(R.id.role_page_content).getParent())
                                .getScrollY() > 0));
                awaitNativeTaskControl(page, R.id.nav_tasks);
                tapTaskControl(page, R.id.nav_tasks);
                await(() -> {
                    AtomicBoolean top = new AtomicBoolean();
                    page.onActivity(activity -> top.set(((android.widget.ScrollView)
                            activity.findViewById(R.id.role_page_content).getParent()).getScrollY() == 0));
                    return top.get();
                });
                assertTaskHeader(page, mode, false, false);
            }
        }
    }

    private void assertTaskHeader(ActivityScenario<TasksActivity> page,
            DeviceRolePreferences.Mode mode, boolean dom, boolean detail) {
        page.onActivity(activity -> {
            View root = activity.findViewById(R.id.primary_header);
            View back = root.findViewById(R.id.button_back);
            View settings = root.findViewById(R.id.primary_header_settings);
            android.widget.TextView control = root.findViewById(R.id.button_edit_lock);
            android.widget.TextView badge = root.findViewById(R.id.header_role_badge);
            boolean both = mode == DeviceRolePreferences.Mode.BOTH;
            boolean canSwitchWorkspace = !detail && both;
            assertEquals(detail ? View.VISIBLE : View.GONE, back.getVisibility());
            assertEquals(detail ? View.GONE : View.VISIBLE,
                    root.findViewById(R.id.primary_header_icon).getVisibility());
            assertEquals(View.VISIBLE, settings.getVisibility());
            assertEquals(canSwitchWorkspace ? View.VISIBLE : View.GONE, control.getVisibility());
            assertEquals(detail && both ? View.VISIBLE : View.GONE, badge.getVisibility());
            assertEquals("Only Both mode shows a role indicator", both ? 1 : 0,
                    (badge.isShown() ? 1 : 0) + (control.isShown() ? 1 : 0));
            View body = activity.findViewById(R.id.role_page_body);
            assertFalse("No manual refresh control", containsText(body, "Refresh"));
            View target = body.findViewWithTag("tasks_target");
            if (dom) {
                assertNotNull("Dom keeps the Sub target label", target);
                assertEquals(repository.name(), ((android.widget.TextView) target).getText().toString());
            } else {
                assertNull("Sub has no name row below the header", target);
            }
            assertEquals(activity.getString(R.string.tasks_title),
                    ((android.widget.TextView) root.findViewById(R.id.primary_header_title)).getText().toString());
            assertEquals(activity.getString(dom ? R.string.role_dom : R.string.role_sub),
                    badge.getText().toString());
            assertFalse("Role badge is read-only", badge.isClickable());
            assertFalse("Role badge is not a focus target", badge.isFocusable());
            if (canSwitchWorkspace) {
                assertTrue(control.isClickable());
                assertTrue(control.isFocusable());
                int label = dom ? R.string.role_dom : R.string.role_sub;
                assertEquals(activity.getString(label), control.getText().toString());
            }
            assertEquals(dom, DeviceRolePreferences.isDomWorkspace(activity));
        });
    }

    private void awaitNativeTaskControl(ActivityScenario<TasksActivity> page, int controlId) throws Exception {
        // Lifecycle and UI idle do not prove that a resumed window's current layout has committed.
        await(() -> {
            AtomicBoolean ready = new AtomicBoolean();
            page.onActivity(activity -> {
                View back = activity.findViewById(controlId);
                android.graphics.Rect visible = new android.graphics.Rect();
                try {
                    java.lang.reflect.Field modelField = TasksActivity.class.getDeclaredField("model");
                    modelField.setAccessible(true); Object model = modelField.get(activity);
                    java.lang.reflect.Field loading = TasksActivity.UiState.class.getDeclaredField("loading");
                    java.lang.reflect.Field busy = TasksActivity.UiState.class.getDeclaredField("busy");
                    loading.setAccessible(true); busy.setAccessible(true);
                    ready.set(!loading.getBoolean(model) && !busy.getBoolean(model) && back.hasWindowFocus()
                            && back.isAttachedToWindow() && back.isLaidOut() && !back.isLayoutRequested()
                            && back.getWidth() > 0 && back.getHeight() > 0 && back.getGlobalVisibleRect(visible)
                            && visible.width() == back.getWidth() && visible.height() == back.getHeight());
                } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
            });
            return ready.get();
        });
        instrumentation.waitForIdleSync();
        java.util.concurrent.CountDownLatch frame = new java.util.concurrent.CountDownLatch(1);
        page.onActivity(activity -> {
            View decor = activity.getWindow().getDecorView();
            if (android.os.Build.VERSION.SDK_INT >= 29 && decor.isHardwareAccelerated())
                decor.getViewTreeObserver().registerFrameCommitCallback(frame::countDown);
            else decor.postOnAnimation(frame::countDown);
            decor.invalidate();
        });
        assertTrue("Current native window frame must complete before input",
                frame.await(5, java.util.concurrent.TimeUnit.SECONDS));
        instrumentation.waitForIdleSync();
    }

    private void tapTaskControl(ActivityScenario<TasksActivity> page, int controlId) {
        assertNotEquals(android.os.Looper.getMainLooper(), android.os.Looper.myLooper());
        AtomicReference<float[]> target = new AtomicReference<>();
        page.onActivity(activity -> {
            String name = activity.getResources().getResourceEntryName(controlId);
            View control = activity.findViewById(controlId);
            assertNotNull(name + " must be mounted", control);
            android.graphics.Rect visible = new android.graphics.Rect();
            assertTrue(name + " must have window focus", control.hasWindowFocus());
            assertTrue(name + " must be shown, enabled and clickable",
                    control.isShown() && control.isEnabled() && control.isClickable());
            assertTrue(name + " must have global visible bounds", control.getGlobalVisibleRect(visible));
            assertEquals(name + " visible width in " + visible, control.getWidth(), visible.width());
            assertEquals(name + " visible height in " + visible, control.getHeight(), visible.height());
            int[] origin = new int[2]; control.getLocationOnScreen(origin);
            target.set(new float[]{origin[0] + control.getWidth() / 2f, origin[1] + control.getHeight() / 2f});
        });
        float[] point = target.get();
        long downTime = SystemClock.uptimeMillis();
        android.view.MotionEvent down = android.view.MotionEvent.obtain(downTime, downTime,
                android.view.MotionEvent.ACTION_DOWN, point[0], point[1], 0);
        down.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
        try {
            // Android's public app-scoped injector synchronizes compositor/input transactions
            // around this one DOWN/UP pair; a View frame alone can still be mid-window transition.
            instrumentation.sendPointerSync(down);
            android.view.MotionEvent up = android.view.MotionEvent.obtain(downTime, SystemClock.uptimeMillis(),
                    android.view.MotionEvent.ACTION_UP, point[0], point[1], 0);
            up.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            try { instrumentation.sendPointerSync(up); }
            finally { up.recycle(); }
        } finally { down.recycle(); }
        instrumentation.waitForIdleSync();
    }

    private static androidx.test.espresso.ViewAction swipeTaskListAboveNavigation() {
        return new androidx.test.espresso.ViewAction() {
            @Override public org.hamcrest.Matcher<View> getConstraints() {
                return org.hamcrest.Matchers.allOf(
                        androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(android.widget.ScrollView.class),
                        androidx.test.espresso.matcher.ViewMatchers.isDisplayed());
            }
            @Override public String getDescription() { return "one native swipe above the floating Tasks navigation"; }
            @Override public void perform(androidx.test.espresso.UiController ui, View view) {
                android.graphics.Rect viewport = new android.graphics.Rect();
                android.graphics.Rect navigation = new android.graphics.Rect();
                assertTrue(view.getGlobalVisibleRect(viewport));
                View nav = view.getRootView().findViewById(R.id.bottom_navigation);
                assertNotNull(nav);
                assertTrue(nav.getGlobalVisibleRect(navigation));
                int bottom = Math.min(viewport.bottom, navigation.top);
                float[] finger = androidx.test.espresso.action.Press.FINGER.describePrecision();
                float clearance = Math.max(PersonUi.dp(view.getContext(), 24), 2 * finger[1]);
                assertTrue("Unobscured viewport must fit one real swipe", bottom - viewport.top > 4 * clearance);
                float[] start = {viewport.exactCenterX(), bottom - clearance};
                float[] end = {viewport.exactCenterX(), viewport.top + clearance};
                assertTrue("Start clears the actual floating navbar", start[1] + finger[1] < navigation.top);
                assertTrue(viewport.contains(Math.round(start[0]), Math.round(start[1])));
                assertTrue(viewport.contains(Math.round(end[0]), Math.round(end[1])));
                System.out.println("Tasks native swipe start=" + start[0] + "," + start[1]
                        + " end=" + end[0] + "," + end[1] + " viewport=" + viewport.flattenToString()
                        + " nav=" + navigation.flattenToString());
                assertEquals("Exactly one native swipe must inject successfully",
                        androidx.test.espresso.action.Swiper.Status.SUCCESS,
                        androidx.test.espresso.action.Swipe.FAST.sendSwipe(ui, start, end, finger));
                ui.loopMainThreadUntilIdle();
            }
        };
    }

    /** Failure-only metadata; never include task text, names or content descriptions. */
    private String taskNavigationDiagnostic(ActivityScenario<TasksActivity> page, TasksActivity host, String gesture) {
        AtomicReference<String> result = new AtomicReference<>();
        String scenarioState = page.getState().toString();
        instrumentation.runOnMainSync(() -> {
            StringBuilder out = new StringBuilder(gesture).append("; scenarioState=").append(scenarioState)
                    .append("; failureState=").append(taskNavigationState(host));
            result.set(out.toString());
        });
        return result.get();
    }

    private static String taskAuthorSaveState(TasksActivity activity) {
        StringBuilder out = new StringBuilder(taskNavigationState(activity));
        View body = activity.findViewById(R.id.role_page_body);
        View create = body.findViewWithTag("tasks_create");
        out.append("; createPresent=").append(create != null)
                .append("; createEnabled=").append(create != null && create.isEnabled())
                .append("; oneTimePresent=").append(body.findViewWithTag("tasks_group:one_time") != null)
                .append("; formPresent=").append(body.findViewWithTag("tasks_save") != null)
                .append("; errorPresent=").append(body.findViewWithTag("tasks_error") != null);
        try {
            java.lang.reflect.Field modelField = TasksActivity.class.getDeclaredField("model");
            modelField.setAccessible(true);
            Object model = modelField.get(activity);
            java.lang.reflect.Field failureField = model.getClass().getDeclaredField("failure");
            failureField.setAccessible(true);
            Object failure = failureField.get(model);
            out.append("; failureType=").append(failure == null ? "none" : failure.getClass().getName());
            java.lang.reflect.Field snapshotField = model.getClass().getDeclaredField("snapshot");
            snapshotField.setAccessible(true);
            Object snapshot = snapshotField.get(model);
            out.append("; snapshotPresent=").append(snapshot != null);
            if (snapshot != null) {
                for (String name : List.of("valid", "dom", "allowed", "canCreate")) {
                    java.lang.reflect.Field field = snapshot.getClass().getDeclaredField(name);
                    field.setAccessible(true);
                    out.append("; ").append(name).append('=').append(field.getBoolean(snapshot));
                }
            }
        } catch (ReflectiveOperationException unavailable) {
            out.append("; save observer unavailable");
        }
        return out.toString();
    }

    private static String taskNavigationState(TasksActivity activity) {
        StringBuilder out = new StringBuilder("hostLifecycle=").append(activity.getLifecycle().getCurrentState())
                .append(" finishing=").append(activity.isFinishing()).append(" destroyed=").append(activity.isDestroyed());
        try {
            java.lang.reflect.Field modelField = TasksActivity.class.getDeclaredField("model");
            modelField.setAccessible(true); Object model = modelField.get(activity);
            for (String name : List.of("selected", "form", "proofAttachments", "busy", "loading", "dom", "readSequence")) {
                java.lang.reflect.Field field = TasksActivity.UiState.class.getDeclaredField(name);
                field.setAccessible(true); out.append("; ").append(name).append('=').append(field.get(model));
            }
            for (String name : List.of("primary", "resumed", "taskDataDirty")) {
                java.lang.reflect.Field field = TasksActivity.class.getDeclaredField(name);
                field.setAccessible(true); out.append("; ").append(name).append('=').append(field.get(activity));
            }
        } catch (ReflectiveOperationException unavailable) { out.append("; model observer unavailable"); }
        View back = activity.findViewById(R.id.button_back);
        if (back != null) {
            int[] origin = new int[2]; back.getLocationOnScreen(origin);
            out.append("; backWindowFocus=").append(back.hasWindowFocus()).append(" backBounds=")
                    .append(origin[0]).append(',').append(origin[1]).append(',').append(back.getWidth()).append(',').append(back.getHeight());
            out.append(" backClickable=").append(back.isClickable()).append(" backListener=").append(back.hasOnClickListeners());
            if (back instanceof android.widget.TextView) {
                android.widget.TextView text = (android.widget.TextView) back;
                out.append(" backPressed=").append(text.isPressed()).append(" backFocused=").append(text.isFocused())
                        .append(" backFocusableInTouchMode=").append(text.isFocusableInTouchMode())
                        .append(" backTextSelectable=").append(text.isTextSelectable()).append(" backInputType=").append(text.getInputType())
                        .append(" backMovementMethod=").append(text.getMovementMethod() == null ? "none"
                                : text.getMovementMethod().getClass().getName());
            }
        }
        return out.toString();
    }

    @Test public void subRequestsCompletionWithNativeTextThenDomAcceptsTheExactSubmission() throws Exception {
        assertRecurrenceLabels();
        titlePrefix = "Practice task: ";
        ZoneId zone = ZoneId.of("Europe/Berlin");
        LocalDateTime start = LocalDateTime.now(zone).minusMinutes(2).withSecond(0).withNano(0);
        if (!start.plusMinutes(45).toLocalDate().equals(start.toLocalDate())) {
            zone = ZoneId.of("Asia/Tokyo");
            start = LocalDateTime.now(zone).minusMinutes(2).withSecond(0).withNano(0);
        }
        TaskDefinition task = new TaskDefinition(UUID.randomUUID().toString(), titlePrefix + "Daily check-in",
                "Write a short note about what you practiced today.", start, zone, 45 * 60_000L,
                EnumSet.allOf(DayOfWeek.class), false, false, null);
        assertTrue(store.append(scope, new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.CREATE,
                null, System.currentTimeMillis(), "", "", List.of(), task), true, false));
        var dateTime = java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.SHORT);
        var time = java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT);
        var end = task.end(start.toLocalDate()).atZone(zone);
        assertEquals(start.toLocalDate(), end.toLocalDate());
        String expectedWindow = context.getString(R.string.tasks_window,
                dateTime.format(task.start(start.toLocalDate()).atZone(zone)), time.format(end));
        expectedWindow = context.getString(R.string.tasks_window_with_days, expectedWindow, "All Week");
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            String id = occurrenceId(task);
            openTask(page, task);
            awaitTag(page, "request:" + id);
            assertCompactSchedule(page, task, expectedWindow);
            capture("sub-task-detail-schedule");
            tap("request:" + id);
            awaitTag(page, "tasks_send");
            assertCompactSchedule(page, task, expectedWindow);
            capture("sub-task-request-schedule");
            edit("tasks_text", "Synthetic completion proof");
            page.recreate(); awaitTag(page, "tasks_send");
            onView(withTagValue(is("tasks_text"))).check(matches(withText("Synthetic completion proof")));
            tap("tasks_send");
            await(() -> row(task).status == TaskEngine.Status.PENDING);
            TaskAction submitted = row(task).submission;
            assertEquals("Synthetic completion proof", submitted.text);
            assertEquals(TaskAction.Kind.SUBMIT, submitted.kind);
            switchRole(page, true);
            openTask(page, task);
            awaitTag(page, "accept:" + id); tap("accept:" + id);
            await(() -> row(task).status == TaskEngine.Status.ACCEPTED);
            JSONArray actions = store.load(scope).json().getJSONArray("actions");
            TaskAction last = TaskAction.parse(actions.getJSONObject(actions.length() - 1));
            assertEquals(TaskAction.Kind.ACCEPT, last.kind);
            assertEquals(submitted.id, last.submissionId);
            assertSubmissionVerdict(page, id, submitted.id, R.string.tasks_approved);
            page.recreate();
            assertSubmissionVerdict(page, id, submitted.id, R.string.tasks_approved);
            capture("submission-approved");
        }
    }

    private void assertRecurrenceLabels() {
        assertEquals("All Week", TasksUi.scheduleDays(context, EnumSet.allOf(DayOfWeek.class)));
        assertEquals("Weekdays", TasksUi.scheduleDays(context, EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY)));
        assertEquals("Weekends", TasksUi.scheduleDays(context, EnumSet.range(DayOfWeek.FRIDAY, DayOfWeek.SUNDAY)));
        assertEquals("Weekends", TasksUi.scheduleDays(context, EnumSet.range(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)));
        assertEquals("Mon · Wed · Sun", TasksUi.scheduleDays(context,
                EnumSet.of(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.SUNDAY)));
    }

    private void assertCompactSchedule(ActivityScenario<TasksActivity> page, TaskDefinition task, String window) {
        String id = occurrenceId(task);
        page.onActivity(activity -> {
            View root = activity.findViewById(android.R.id.content);
            android.widget.TextView schedule = root.findViewWithTag("task_window:" + id);
            assertNotNull(schedule);
            assertEquals(window, schedule.getText().toString());
            assertEquals(1, schedule.getLineCount());
            ViewGroup card = (ViewGroup) schedule.getParent();
            View divider = card.getChildAt(card.indexOfChild(schedule) + 1);
            assertFalse(divider instanceof android.widget.TextView);
            android.widget.TextView instructions = (android.widget.TextView)
                    card.getChildAt(card.indexOfChild(schedule) + 2);
            assertEquals(task.text, instructions.getText().toString());
        });
    }

    @Test public void outsideRequestCanBeDeniedWithNativeReviewControls() throws Exception {
        TaskDefinition task = seed("outside", false);
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            String id = occurrenceId(task);
            openTask(page, task);
            awaitTag(page, "outside:" + id); tap("outside:" + id);
            await(() -> row(task).status == TaskEngine.Status.PENDING);
            String submission = row(task).submission.id;
            assertEquals(TaskAction.Kind.OUTSIDE, row(task).submission.kind);
            switchRole(page, true);
            openTask(page, task);
            awaitTag(page, "cancel_task:" + id);
            awaitTag(page, "deny:" + id); tap("deny:" + id);
            await(() -> row(task).status == TaskEngine.Status.DENIED);
            JSONArray actions = store.load(scope).json().getJSONArray("actions");
            assertEquals(submission, TaskAction.parse(actions.getJSONObject(actions.length() - 1)).submissionId);
            assertSubmissionVerdict(page, id, submission, R.string.tasks_denied);
            onView(withTagValue(is("cancel_task:" + id))).check(doesNotExist());
            page.recreate();
            assertSubmissionVerdict(page, id, submission, R.string.tasks_denied);
            onView(withTagValue(is("cancel_task:" + id))).check(doesNotExist());
            capture("submission-denied");
        }
    }

    @Test public void expiredOptInCanSubmitAndKeepsSeparateLateBadgeAfterReview() throws Exception {
        ZoneId zone = ZoneId.systemDefault();
        var local = java.time.ZonedDateTime.now(zone);
        if (local.toLocalTime().isBefore(java.time.LocalTime.of(0, 10)))
            zone = java.time.ZoneOffset.ofTotalSeconds(local.getOffset().getTotalSeconds() + 3_600);
        LocalDateTime start = LocalDateTime.now(zone).minusMinutes(5).withSecond(0).withNano(0);
        TaskDefinition task = new TaskDefinition(UUID.randomUUID().toString(), titlePrefix + "late proof",
                "Synthetic late proof instructions", start, zone, 60_000L, Set.of(),
                false, false, null, 17, 0, false, true);
        LocalDate date = start.toLocalDate();
        long startAt = task.start(date).toEpochMilli();
        TaskAction create = new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.CREATE,
                null, startAt - 60_000L, "", "", List.of(), task);
        TaskAction revision = new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.REVISE,
                date, startAt - 30_000L, "", "", List.of(), task, create.id);
        // A paired Sub learns reward terms from a negotiated revision, after the v1 create hides them.
        long received = store.received(scope);
        JSONArray peerJournal = new JSONArray()
                .put(new JSONObject().put("seq", received + 1).put("action", create.wireJson()))
                .put(new JSONObject().put("seq", received + 2).put("action", revision.wireJson(true)));
        assertEquals(received + 2, store.receive(scope, peerJournal, true, false, true, false, true, true, false, true));
        TaskAction timeout = new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.TIMEOUT,
                date, task.end(date).toEpochMilli(), "", "", List.of(), null, revision.id);
        assertTrue(store.append(scope, timeout, false, false));
        assertEquals(revision.id, row(task).revisionId);
        assertTrue(store.load(scope).hasPublishedReward(revision.id));
        ControllerPinManager.enterSubMode();

        String id = occurrenceId(task);
        String late = "task_late:" + id;
        String submission;
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, late);
            onView(withTagValue(is("task_preview_status:" + id))).check(doesNotExist());
            assertLayoutText(page, "task_preview_timing:" + id, expectedTaskWindow(context, task));
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                assertRewardPill(body.findViewWithTag("task:" + id), id, 17, false);
                assertFailedSummary(body, 0);
            });
            openTask(page, task);
            onView(withTagValue(is("request:" + id))).check(matches(withText(R.string.tasks_submit_late)));
            awaitTag(page, "outside:" + id);
            tap("request:" + id);
            awaitTag(page, late);
            onView(withTagValue(is("task_points_reward:" + id))).check(doesNotExist());
            onView(withTagValue(is("tasks_text"))).perform(replaceText("Synthetic proof submitted after the deadline."));
            tap("tasks_send");
            await(() -> row(task).status == TaskEngine.Status.PENDING);
            assertTrue(row(task).lateSubmission());
            submission = row(task).submission.id;
            awaitTag(page, "task_submission:" + id);
        }

        // Review the saved proof as the Dom in a fresh workspace Activity.
        ControllerWorkspaceTestFixture.selectDom();
        try (ActivityScenario<TasksActivity> page = launch()) {
            String review = "task_review:" + id;
            awaitTag(page, review);
            tap(review);
            awaitTag(page, "task_detail:" + id);
            awaitTag(page, late);
            onView(withTagValue(is("task_points_reward:" + id))).check(doesNotExist());
            awaitTag(page, "accept:" + id);
            tap("accept:" + id);
            await(() -> row(task).status == TaskEngine.Status.ACCEPTED);
            assertSubmissionVerdict(page, id, submission, R.string.tasks_approved);
            page.onActivity(activity -> {
                View detail = activity.findViewById(R.id.role_page_body).findViewWithTag("task_detail:" + id);
                View proof = activity.findViewById(R.id.role_page_body).findViewWithTag("task_submission:" + id);
                android.widget.TextView badge = proof.findViewWithTag(late);
                assertNotNull(badge);
                assertEquals(activity.getString(R.string.tasks_late), badge.getText().toString());
                assertInlinePills(proof, late, "task_submission_verdict:" + submission, R.string.tasks_approved);
                assertRewardPill(detail, id, 17, false);
                assertNull(detail.findViewWithTag(late));
            });
        }
    }

    @Test public void refuseOneOccurrenceThenCancelARecurringSeriesWithNativeTaps() throws Exception {
        TaskDefinition single = seed("single refusal", false);
        TaskDefinition series = seed("series refusal", true);
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            openTask(page, single);
            awaitTag(page, "refuse:" + occurrenceId(single)); tap("refuse:" + occurrenceId(single));
            await(() -> row(single).status == TaskEngine.Status.REFUSED);
            assertFalse(store.load(scope).seriesRefused(single.id));
            androidx.test.espresso.Espresso.pressBack();
            openTask(page, series);
            String tag = "refuse_series:" + occurrenceId(series);
            awaitTag(page, tag); tap(tag);
            await(() -> store.load(scope).seriesRefused(series.id));
            assertEquals(TaskEngine.Status.REFUSED, row(series).status);
            androidx.test.espresso.Espresso.pressBack();
            page.recreate(); awaitTag(page, "tasks_history");
            onView(withTagValue(is(tag))).check(doesNotExist());
            tap("tasks_history");
            awaitTag(page, "task:" + occurrenceId(series));
        }
    }

    @Test public void resumeRevalidatesRoleAndDropsAnAuthorDraft() throws Exception {
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, "tasks_create"); tap("tasks_create");
            edit("tasks_title", titlePrefix + "must not be submitted");
            switchRole(page, false);
            awaitTag(page, "tasks_summary");
            onView(withTagValue(is("tasks_allowed"))).check(doesNotExist());
            onView(withTagValue(is("tasks_save"))).check(doesNotExist());
            onView(withTagValue(is("tasks_create"))).check(doesNotExist());
            assertTrue(store.load(scope).definitions().isEmpty());
            switchRole(page, true);
            awaitTag(page, "tasks_create"); tap("tasks_create");
            onView(withTagValue(is("tasks_title"))).check(matches(withText("")));
        }
    }

    @Test public void localSubOwnsOptOutAcrossRecreationAndDomCannotEditIt() throws Exception {
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<com.subhub.app.people.ProfileActivity> profile = ActivityScenario.launch(com.subhub.app.people.ProfileActivity.class)) {
            awaitTag(profile, "person_allowance:tasks"); tap("profile_edit");
            onView(withTagValue(is("sub_feature:tasks"))).perform(com.subhub.app.NativeUiActions.revealAboveNavigation(),click());
            assertTrue(repository.allowed()); tap("profile_save");
            await(() -> !repository.allowed());
            awaitTag(profile, "person_allowance:tasks"); profile.recreate();
            profile.onActivity(activity -> assertNull(activity.findViewById(android.R.id.content).findViewWithTag("sub_feature:tasks")));
        }
        try (ActivityScenario<TasksActivity> page = launch()) {
            await(() -> {
                AtomicBoolean ready = new AtomicBoolean();
                page.onActivity(activity -> ready.set(containsText(activity.findViewById(R.id.role_page_body),
                        activity.getString(R.string.tasks_disabled))));
                return ready.get();
            });
            onView(withTagValue(is("tasks_allowed"))).check(doesNotExist());
            onView(withText(R.string.tasks_disabled)).check(matches(isDisplayed()));
            switchRole(page, true);
            awaitTag(page, "tasks_target");
            onView(withTagValue(is("tasks_allowed"))).check(doesNotExist());
            assertFalse(repository.allowed());
        }
        ControllerWorkspaceTestFixture.selectDom();
        try (ActivityScenario<com.subhub.app.people.ProfileActivity> profile = ActivityScenario.launch(com.subhub.app.people.ProfileActivity.class)) {
            awaitTag(profile, "self_profile:dom");
            onView(withTagValue(is("sub_feature:tasks"))).check(doesNotExist());
            assertFalse(repository.allowed());
        }
    }

    @Test public void documentPickerUsesSupportedMimeTypesAndCancellationRetainsForm() throws Exception {
        Intents.init();
        try {
            Intents.intending(IntentMatchers.hasAction(Intent.ACTION_OPEN_DOCUMENT))
                    .respondWith(new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null));
            try (ActivityScenario<TasksActivity> page = launch()) {
                awaitTag(page, "tasks_create"); tap("tasks_create");
                edit("tasks_title", titlePrefix + "picker draft");
                tap("tasks_add_media");
                Intents.intended(IntentMatchers.hasAction(Intent.ACTION_OPEN_DOCUMENT));
                Intent picker = Intents.getIntents().stream()
                        .filter(intent -> Intent.ACTION_OPEN_DOCUMENT.equals(intent.getAction())).findFirst().get();
                assertTrue(picker.hasCategory(Intent.CATEGORY_OPENABLE));
                assertEquals("*/*", picker.getType());
                String[] types = picker.getStringArrayExtra(Intent.EXTRA_MIME_TYPES);
                assertNotNull(types); assertEquals(10, types.length);
                assertTrue(List.of(types).containsAll(List.of("image/png", "audio/mpeg", "video/mp4")));
                assertEquals(0, picker.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                awaitTag(page, "tasks_save");
                onView(withTagValue(is("tasks_title"))).check(matches(withText(titlePrefix + "picker draft")));
                assertTrue(store.load(scope).definitions().isEmpty());
            }
        } finally { Intents.release(); }
    }

    @Test public void mediaViewerRejectsAnAttachmentOutsideTheRelationshipProjection() throws Exception {
        TaskAttachment forged = new TaskAttachment("0000000000000000000000000000000000000000000000000000000000000000", "image/png", 128);
        Intent intent = new Intent(context, TaskMediaActivity.class)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID, PersonId.LOCAL.value())
                .putExtra(TaskMediaActivity.EXTRA_SCOPE, scope)
                .putExtra(TaskMediaActivity.EXTRA_DOM, true)
                .putExtra(TaskMediaActivity.EXTRA_ATTACHMENT, forged.json().toString());
        try (ActivityScenario<TaskMediaActivity> page = ActivityScenario.launch(intent)) {
            await(() -> mediaRefused(page));
        }
    }

    @Test public void skippedOccurrencesAppearOnlyInHistoryWithoutUserActions() throws Exception {
        long now = System.currentTimeMillis();
        LocalDateTime start = LocalDateTime.now().minusHours(2).withSecond(0).withNano(0);
        TaskDefinition task = new TaskDefinition(UUID.randomUUID().toString(), titlePrefix + "skipped",
                "Synthetic task from before Tasks resumed", start, ZoneId.systemDefault(), 60_000L,
                Set.of(), false, true, null);
        synchronized (SubFeaturePolicy.LOCK) {
            store.append(scope, new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.CREATE,
                    null, task.start(start.toLocalDate()).toEpochMilli() - 60_000L,
                    "", "", List.of(), task), true, false);
            store.append(scope, new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.SKIP,
                    start.toLocalDate(), now, "", "", List.of(), null), false, false);
        }
        assertEquals(TaskEngine.Status.SKIPPED, row(task).status);
        assertFalse(row(task).failed());
        assertTrue(store.pending(scope).isEmpty());
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            String id = occurrenceId(task);
            awaitTag(page, "tasks_history");
            awaitTag(page, "task_history_preview:" + id);
            onView(withTagValue(is("task:" + id))).check(doesNotExist());
            tap("tasks_history");
            awaitTag(page, "task:" + id);
            page.onActivity(activity -> assertTrue(containsText(
                    activity.findViewById(R.id.role_page_body).findViewWithTag("task:" + id),
                    context.getString(R.string.tasks_skipped))));
            onView(withTagValue(is("request:" + id))).check(doesNotExist());
            onView(withTagValue(is("refuse:" + id))).check(doesNotExist());
            onView(withTagValue(is("accept:" + id))).check(doesNotExist());
        }
    }

    @Test public void historyPreviewsKeepOutcomeOrderAndCompletionRequestTimesAcrossRefreshAndRecreation() throws Exception {
        long at = System.currentTimeMillis() - 600_000L;
        ZoneId zone = ZoneId.of("Asia/Kathmandu");
        TaskDefinition approved, declined, cancelled, refused, skipped, scheduled, running, expired;
        TaskAction approvedProof, declinedProof;
        synchronized (SubFeaturePolicy.LOCK) {
            approved = historyTask("old schedule approved", at - 8 * 3_600_000L, zone, 86_400_000L, true, 1);
            declined = historyTask("new schedule declined", at - 3_600_000L, zone, 86_400_000L);
            cancelled = historyTask("cancelled pending request", at - 4 * 3_600_000L, zone, 86_400_000L);
            refused = historyTask("refused without completion", at - 2 * 3_600_000L, zone, 86_400_000L);
            skipped = historyTask("skipped without completion", at - 3 * 3_600_000L, zone, 60_000L);
            scheduled = historyTask("prepare the shared reading list", at + 3_600_000L, zone, 3_600_000L);
            running = historyTask("read the shared notes", at - 3_600_000L, zone, 86_400_000L);
            expired = historyTask("missed the morning check-in", at - 6 * 3_600_000L, zone, 60_000L);
            approvedProof = historyAction(approved, TaskAction.Kind.SUBMIT,
                    approved.start(approved.firstStart.toLocalDate()).toEpochMilli() + 60_000L, "");
            declinedProof = historyAction(declined, TaskAction.Kind.OUTSIDE,
                    declined.start(declined.firstStart.toLocalDate()).toEpochMilli() + 120_000L, "");
            store.append(scope, approvedProof, false, false);
            store.append(scope, declinedProof, false, false);
            store.append(scope, historyAction(declined, TaskAction.Kind.DENY, at + 10_000L, declinedProof.id), true, false);
            store.append(scope, historyAction(cancelled, TaskAction.Kind.OUTSIDE, at - 300_000L, ""), false, false);
            store.append(scope, historyAction(cancelled, TaskAction.Kind.CANCEL_ONCE, at, ""), true, false);
            store.append(scope, historyAction(refused, TaskAction.Kind.REFUSE_ONCE, at - 10_000L, ""), false, false);
            store.append(scope, historyAction(skipped, TaskAction.Kind.SKIP, at - 10_000L, ""), false, false);
            store.append(scope, historyAction(expired, TaskAction.Kind.TIMEOUT,
                    at - 3_600_000L, ""), false, false);
        }
        String requested = submissionTimeText(approved, approvedProof.at);
        List<String> expected = new ArrayList<>(List.of(occurrenceId(approved), occurrenceId(declined), occurrenceId(cancelled)));
        List<String> tied = new ArrayList<>(List.of(occurrenceId(refused), occurrenceId(skipped)));
        java.util.Collections.sort(tied); expected.addAll(tied);
        expected.add(occurrenceId(expired));
        try (ActivityScenario<TasksActivity> page = launch()) {
            assertCompactTaskTiming(page, scheduled, R.string.tasks_scheduled, expectedTaskWindow(context, scheduled));
            assertCompactTaskTiming(page, running, R.string.tasks_active, expectedTaskWindow(context, running));
            assertCompactTaskTiming(page, approved, R.string.tasks_pending,
                    taskTimestamp(approved, Instant.ofEpochMilli(approvedProof.at)));
            page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                assertGroupedTask(body, "one_time", running);
                assertGroupedTask(body, "pending", approved);
                assertGroupedTask(body, "one_time", scheduled);
                assertRewardPill(body.findViewWithTag("task:" + occurrenceId(approved)),
                        occurrenceId(approved), 1, true);
                assertFailedSummary(body, 2);
            });
            page.onActivity(this::assertNarrowPreviewTiming);
            openTask(page, scheduled);
            assertDetailTiming(page, scheduled, R.string.tasks_scheduled);
            androidx.test.espresso.Espresso.pressBack();
            openTask(page, running);
            assertDetailTiming(page, running, R.string.tasks_active);
            androidx.test.espresso.Espresso.pressBack();
            openTask(page, approved);
            assertCompletionText(page, approved, requested);
            page.onActivity(activity -> {
                View root = activity.findViewById(android.R.id.content);
                String id = occurrenceId(approved);
                View detail = root.findViewWithTag("task_detail:" + id);
                View submission = root.findViewWithTag("task_submission:" + id);
                String pending = activity.getString(R.string.tasks_pending);
                assertNotNull(detail);
                assertNotNull(submission);
                assertFalse(containsText(detail, pending));
                assertTrue(containsText(submission, pending));
                assertRewardPill(detail, id, 1, true);
            });
            androidx.test.espresso.Espresso.pressBack();
            awaitTag(page, "tasks_history"); tap("tasks_history");
            onView(withTagValue(is("task_completion_time:" + occurrenceId(approved)))).check(doesNotExist());
            // A live review adds the settled outcome to History while preserving its original request time.
            store.append(scope, historyAction(approved, TaskAction.Kind.ACCEPT, at + 20_000L, approvedProof.id), true, false);
            assertHistoryPreviews(page, expected, approved, declined, cancelled, refused, skipped, expired);
            assertReviewTimestamp(page, approved, R.string.tasks_approved, Instant.ofEpochMilli(at + 20_000L));
            page.onActivity(activity -> {
                String id = occurrenceId(approved);
                View card = activity.findViewById(R.id.role_page_body).findViewWithTag("task:" + id);
                assertStandardStatusPill(card, "task_preview_status:" + id);
                assertRewardPill(card, id, 1, true);
            });
            assertReviewTimestamp(page, declined, R.string.tasks_denied, Instant.ofEpochMilli(at + 10_000L));
            assertCompactTaskTiming(page, cancelled, R.string.tasks_cancelled, expectedTaskWindow(context, cancelled));
            assertCompactTaskTiming(page, expired, R.string.tasks_timed_out, expectedTaskWindow(context, expired));
            assertLayoutText(page, "task_preview_timing:" + occurrenceId(refused), expectedTaskWindow(context, refused));
            assertLayoutText(page, "task_preview_timing:" + occurrenceId(skipped), expectedTaskWindow(context, skipped));
            captureHistoryView(page, "history-dom", null);
            store.append(scope, historyAction(approved, TaskAction.Kind.CANCEL_SERIES, at + 120_000L, ""), true, false);
            page.recreate();
            assertHistoryPreviews(page, expected, approved, declined, cancelled, refused, skipped, expired);
            assertReviewTimestamp(page, approved, R.string.tasks_approved, Instant.ofEpochMilli(at + 20_000L));
            try (TaskStore reopened = new TaskStore(context)) {
                TaskEngine.Occurrence saved = reopened.load(scope).occurrence(approved.id,
                        approved.firstStart.toLocalDate(), System.currentTimeMillis());
                assertEquals(TaskEngine.Status.CANCELLED, saved.status);
                assertNull(saved.submission);
                assertEquals(at + 20_000L, saved.historyEnteredAt);
            }
            openTask(page, approved);
            assertCompletionText(page, approved, requested);
            assertSubmissionVerdict(page, occurrenceId(approved), approvedProof.id, R.string.tasks_approved);
            onView(withTagValue(is("cancel_task:" + occurrenceId(approved)))).check(doesNotExist());
            page.onActivity(activity -> assertRewardPill(activity.findViewById(R.id.role_page_body)
                    .findViewWithTag("task_detail:" + occurrenceId(approved)), occurrenceId(approved), 1, true));
            page.recreate();
            assertCompletionText(page, approved, requested);
            captureHistoryView(page, "approved-detail", "task_submission:" + occurrenceId(approved));
            androidx.test.espresso.Espresso.pressBack();
            awaitTag(page, "tasks_history_page");
            openTask(page, declined);
            assertCompletionText(page, declined, submissionTimeText(declined, declinedProof.at));
            assertSubmissionVerdict(page, occurrenceId(declined), declinedProof.id, R.string.tasks_denied);
            captureHistoryView(page, "declined-detail", "task_submission:" + occurrenceId(declined));
            androidx.test.espresso.Espresso.pressBack();
            openTask(page, expired);
            assertDetailTiming(page, expired, R.string.tasks_timed_out);
            androidx.test.espresso.Espresso.pressBack();
            for (TaskDefinition noRequest : List.of(cancelled, refused, skipped)) {
                openTask(page, noRequest);
                if (noRequest == cancelled) assertDetailTiming(page, cancelled, R.string.tasks_cancelled);
                onView(withTagValue(is("task_completion_time:" + occurrenceId(noRequest)))).check(doesNotExist());
                androidx.test.espresso.Espresso.pressBack();
            }
            androidx.test.espresso.Espresso.pressBack();
            assertHistoryPreview(page, expected);
            tap("tasks_history_open");
            assertHistoryPreviews(page, expected, approved, declined, cancelled, refused, skipped, expired);
            switchRole(page, false);
            awaitTag(page, "tasks_history");
            tap("tasks_history");
            assertHistoryPreviews(page, expected, approved, declined, cancelled, refused, skipped, expired);
            assertReviewTimestamp(page, approved, R.string.tasks_approved, Instant.ofEpochMilli(at + 20_000L));
            captureHistoryView(page, "history-sub", null);
            TaskDefinition unrelated = seed("unrelated refresh", false);
            refreshTasks(page);
            assertHistoryPreviews(page, expected, approved, declined, cancelled, refused, skipped, expired);
            awaitNativeTaskControl(page, R.id.nav_tasks);
            tapTaskControl(page, R.id.nav_tasks);
            awaitTag(page, "task:" + occurrenceId(unrelated));
            ZoneId presentationZone = ZoneId.systemDefault();
            LocalDate today = LocalDate.now(presentationZone);
            boolean visibleDone = approved.firstStart.toLocalDate().equals(today)
                    || Instant.ofEpochMilli(at + 20_000L).atZone(presentationZone).toLocalDate().equals(today);
            assertHistoryPreview(page, expected);
            page.onActivity(activity -> assertFailedSummary(activity.findViewById(R.id.role_page_body), 2));
            if (visibleDone) page.onActivity(activity -> {
                ViewGroup body = activity.findViewById(R.id.role_page_body);
                View recurring = body.findViewWithTag("tasks_group:recurring");
                assertNotNull(recurring);
                String id = occurrenceId(approved);
                View row = recurring.findViewWithTag("task:" + id);
                assertNotNull(row);
                TextView done = assertStandardStatusPill(row, "task_preview_status:" + id);
                assertEquals(activity.getString(R.string.tasks_done), done.getText().toString());
            });
        }
    }

    @Test public void taskTimestampsUseResourceLocaleForListSubmissionAndOvernightWindow() throws Exception {
        ZoneId zone = ZoneId.of("Asia/Kathmandu");
        LocalDate today = LocalDate.now(zone);
        long overnightStart = today.minusDays(2).atTime(23, 45).atZone(zone).toInstant().toEpochMilli();
        TaskDefinition approved = historyTask("overnight practice", overnightStart, zone, 45 * 60_000L);
        TaskDefinition scheduled = historyTask("tomorrow's overnight practice", today.plusDays(1).atTime(23, 45)
                .atZone(zone).toInstant().toEpochMilli(), zone, 45 * 60_000L);
        TaskAction proof = historyAction(approved, TaskAction.Kind.SUBMIT, overnightStart + 600_000L, "");
        store.append(scope, proof, false, false);
        store.append(scope, historyAction(approved, TaskAction.Kind.ACCEPT, proof.at + 60_000L, proof.id), true, false);

        Locale resourceLocale = context.getResources().getConfiguration().getLocales().get(0);
        Locale processLocale = "en".equals(resourceLocale.getLanguage()) ? Locale.GERMANY : Locale.US;
        Locale savedFormat = Locale.getDefault(Locale.Category.FORMAT);
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, "task_preview_timing:" + occurrenceId(scheduled));
            // Android adopts the activity locale during launch. Navigate normally to render
            // both lists after setting a different process FORMAT locale.
            page.onActivity(activity -> Locale.setDefault(Locale.Category.FORMAT, processLocale));
            tap("tasks_history");
            awaitTag(page, "tasks_history_page");
            androidx.test.espresso.Espresso.pressBack();
            awaitTag(page, "task_preview_timing:" + occurrenceId(scheduled));
            capture("tasks-locale-list");
            page.onActivity(activity -> {
                assertEquals(resourceLocale, activity.getResources().getConfiguration().getLocales().get(0));
                assertEquals(processLocale, Locale.getDefault(Locale.Category.FORMAT));
                Instant start = scheduled.start(scheduled.firstStart.toLocalDate());
                assertNotEquals(taskTime(start, zone, processLocale), taskTime(start, zone, resourceLocale));
                assertEquals(today.plusDays(2), scheduled.end(today.plusDays(1)).atZone(zone).toLocalDate());
                assertRenderedTimestamp(activity, "task_preview_timing:" + occurrenceId(scheduled),
                        null, expectedTaskWindow(activity, scheduled));
            });
            String outcome = "task_preview_timing:" + occurrenceId(approved);
            tap("tasks_history");
            awaitTag(page, "tasks_history_page");
            awaitTag(page, outcome);
            onView(withTagValue(is(outcome))).perform(NativeUiActions.revealAboveNavigation());
            capture("tasks-locale-history");
            page.onActivity(activity -> assertRenderedTimestamp(activity, outcome, null,
                    taskTime(Instant.ofEpochMilli(proof.at + 60_000L), zone, resourceLocale)));
            openTask(page, approved);
            awaitTag(page, "task_completion_time:" + occurrenceId(approved));
            page.onActivity(activity -> {
                assertRenderedTimestamp(activity, "task_completion_time:" + occurrenceId(approved),
                        "tasks_submission_timestamp", taskTime(Instant.ofEpochMilli(proof.at), zone, resourceLocale));
                assertNarrowLocalizedWindow(activity, approved.firstStart, zone);
            });
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, savedFormat);
        }
    }

    private static void assertRenderedTimestamp(TasksActivity activity, String tag, String label, String time) {
        android.widget.TextView text = activity.findViewById(android.R.id.content).findViewWithTag(tag);
        assertNotNull(tag, text);
        // The test also runs on an older APK whose string resource IDs differ.
        int id = label == null ? 0 : activity.getResources().getIdentifier(label, "string", activity.getPackageName());
        if (label != null) assertTrue(label, id != 0);
        assertEquals(tag, label == null ? time : activity.getString(id, time), text.getText().toString());
        assertTextFits(text);
    }

    private static String taskTime(Instant instant, ZoneId zone, Locale locale) {
        return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale).withZone(zone).format(instant);
    }

    private static String expectedTaskWindow(Context context, TaskDefinition task) {
        Locale locale = context.getResources().getConfiguration().getLocales().get(0);
        LocalDate date = task.firstStart.toLocalDate();
        Instant start = task.start(date);
        Instant end = task.end(date);
        String endText = start.atZone(task.zone).toLocalDate().equals(end.atZone(task.zone).toLocalDate())
                ? DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).withZone(task.zone).format(end)
                : taskTime(end, task.zone, locale);
        return context.getString(R.string.tasks_window, taskTime(start, task.zone, locale), endText);
    }

    private static void assertNarrowLocalizedWindow(Context activity, LocalDateTime midnightStart, ZoneId zone) {
        android.content.res.Configuration config = new android.content.res.Configuration(activity.getResources().getConfiguration());
        config.setLocale(Locale.GERMANY);
        config.fontScale = 2f;
        Context german = activity.createConfigurationContext(config);
        TaskDefinition recurring = new TaskDefinition("localized_window_fixture", "Overnight practice",
                "Set aside time to review the reading list.", midnightStart, zone, 45 * 60_000L,
                EnumSet.allOf(DayOfWeek.class), false, false, null);
        LocalDate date = midnightStart.toLocalDate();
        TaskEngine.Occurrence occurrence = new TaskEngine.Occurrence(recurring, date, TaskEngine.Status.ACTIVE, null, null, 0, 0);
        Instant start = recurring.start(date), end = recurring.end(date);
        assertEquals(date.plusDays(1), end.atZone(zone).toLocalDate());
        String expected = german.getString(R.string.tasks_window,
                taskTime(start, zone, Locale.GERMANY), taskTime(end, zone, Locale.GERMANY));
        expected = german.getString(R.string.tasks_window_with_days, expected, german.getString(R.string.tasks_all_week));

        Locale restoreFormat = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.Category.FORMAT, Locale.US);
        try {
            android.widget.LinearLayout frame = PersonUi.column(german);
            TasksUi.occurrenceHeader(PersonUi.card(frame), occurrence, occurrence.task, R.string.tasks_active);
            frame.measure(View.MeasureSpec.makeMeasureSpec(PersonUi.dp(german, 320), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            frame.layout(0, 0, frame.getMeasuredWidth(), frame.getMeasuredHeight());
            android.widget.TextView window = frame.findViewWithTag("task_window:" + occurrence.id);
            assertNotNull(window);
            assertEquals(expected, window.getText().toString());
            assertTextFits(window);
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, restoreFormat);
        }
    }

    private TaskDefinition historyTask(String suffix, long at, ZoneId zone, long duration) throws Exception {
        return historyTask(suffix, at, zone, duration, false, 0);
    }

    private TaskDefinition historyTask(String suffix, long at, ZoneId zone, long duration,
            boolean recurring, int reward) throws Exception {
        LocalDateTime start = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(at), zone).withSecond(0).withNano(0);
        TaskDefinition task = new TaskDefinition(UUID.randomUUID().toString(), titlePrefix + suffix,
                "Synthetic History instructions", start, zone, duration,
                recurring ? Set.of(start.getDayOfWeek()) : Set.of(), true, false, null, reward);
        store.append(scope, new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.CREATE, null,
                Math.min(System.currentTimeMillis(), task.start(start.toLocalDate()).toEpochMilli() - 60_000L),
                "", "", List.of(), task), true, false);
        return task;
    }

    private TaskAction historyAction(TaskDefinition task, TaskAction.Kind kind, long at, String submission) {
        return new TaskAction(UUID.randomUUID().toString(), task.id, kind, task.firstStart.toLocalDate(),
                at, kind == TaskAction.Kind.SUBMIT ? "Synthetic completion proof" : "", submission, List.of(), null);
    }

    private String submissionTimeText(TaskDefinition task, long at) {
        String dateTime = java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.SHORT)
                .withZone(task.zone).format(java.time.Instant.ofEpochMilli(at));
        return context.getString(R.string.tasks_submission_timestamp, dateTime);
    }

    private void assertCompactTaskTiming(ActivityScenario<TasksActivity> page, TaskDefinition task,
            int statusLabel, String timing) throws Exception {
        String id = occurrenceId(task);
        assertLayoutText(page, "task_preview_timing:" + id, timing);
        assertLayoutText(page, "task_preview_status:" + id, context.getString(statusLabel));
    }

    private String taskTimestamp(TaskDefinition task, Instant instant) {
        return taskTime(instant, task.zone, context.getResources().getConfiguration().getLocales().get(0));
    }

    private void assertReviewTimestamp(ActivityScenario<TasksActivity> page, TaskDefinition task,
            int statusLabel, Instant instant) throws Exception {
        String id = occurrenceId(task);
        String dateText = taskTimestamp(task, instant);
        assertCompactTaskTiming(page, task, statusLabel, dateText);
        page.onActivity(activity -> {
            View badge = activity.findViewById(android.R.id.content).findViewWithTag("task_preview_status:" + id);
            View date = activity.findViewById(android.R.id.content).findViewWithTag("task_preview_timing:" + id);
            ViewGroup metadata = (ViewGroup) badge.getParent();
            assertSame(metadata, date.getParent());
            assertEquals(0, metadata.indexOfChild(badge));
            ViewGroup copy = (ViewGroup) metadata.getParent();
            assertEquals(copy.getChildAt(0).getLeft(), metadata.getLeft() + badge.getLeft());
            assertTrue("Expected inline preview for " + context.getString(statusLabel)
                    + " and " + dateText + " at metadata width " + metadata.getWidth(),
                    badge.getRight() <= date.getLeft());
            assertTrue(badge.getTop() < date.getBottom() && date.getTop() < badge.getBottom());
        });
    }

    private void assertDetailTiming(ActivityScenario<TasksActivity> page, TaskDefinition task,
            int statusLabel) throws Exception {
        String id = occurrenceId(task);
        String badgeTag = "task_detail_status:" + id;
        assertLayoutText(page, badgeTag, context.getString(statusLabel));
        assertLayoutText(page, "task_window:" + id, expectedTaskWindow(context, task));
        page.onActivity(activity -> {
            View badge = activity.findViewById(android.R.id.content).findViewWithTag(badgeTag);
            android.widget.TextView window = activity.findViewById(android.R.id.content).findViewWithTag("task_window:" + id);
            assertSame(badge.getParent(), window.getParent());
            assertTrue(badge.getRight() <= window.getLeft());
            assertTrue(badge.getTop() < window.getBottom() && window.getTop() < badge.getBottom());
            assertTextFits(window);
        });
    }

    private void assertNarrowPreviewTiming(TasksActivity activity) {
        android.content.res.Configuration config = new android.content.res.Configuration(
                activity.getResources().getConfiguration());
        config.fontScale = 2f;
        Context scaled = activity.createConfigurationContext(config);
        android.widget.LinearLayout frame = PersonUi.column(scaled);
        PersonUi.row(PersonUi.card(frame), R.drawable.ic_nav_tasks, "Prepare the shared reading list", "", () -> {},
                copy -> TasksUi.previewTiming(copy, "narrow", "Scheduled", "11/14/26, 10:15 PM – 11/15/26, 12:15 AM"));
        frame.measure(View.MeasureSpec.makeMeasureSpec(PersonUi.dp(scaled, 320), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        frame.layout(0, 0, frame.getMeasuredWidth(), frame.getMeasuredHeight());
        android.widget.TextView badge = frame.findViewWithTag("task_preview_status:narrow");
        android.widget.TextView date = frame.findViewWithTag("task_preview_timing:narrow");
        assertEquals(badge.getLeft(), date.getLeft());
        assertTrue(badge.getBottom() <= date.getTop());
        assertTextFits(badge);
        assertTextFits(date);
    }

    private void assertCompletionText(ActivityScenario<TasksActivity> page, TaskDefinition task, String expected) throws Exception {
        String tag = "task_completion_time:" + occurrenceId(task);
        awaitTag(page, tag);
        onView(withTagValue(is(tag))).perform(NativeUiActions.revealAboveNavigation()).check(matches(isDisplayed()));
        assertLayoutText(page, tag, expected);
    }

    private void assertHistoryPreviews(ActivityScenario<TasksActivity> page, List<String> expected,
            TaskDefinition approved, TaskDefinition declined, TaskDefinition cancelled,
            TaskDefinition refused, TaskDefinition skipped, TaskDefinition expired) throws Exception {
        for (TaskDefinition task : List.of(approved, declined, cancelled, refused, skipped, expired))
            awaitTag(page, "task:" + occurrenceId(task));
        page.onActivity(activity -> {
            ViewGroup body = activity.findViewById(R.id.role_page_body);
            ViewGroup history = body.findViewWithTag("tasks_history_page");
            assertNotNull(history);
            assertEquals(activity.getString(R.string.tasks_history), ((android.widget.TextView)
                    activity.findViewById(R.id.primary_header_title)).getText().toString());
            assertEquals("History follows transition time, with stable identity ties",
                    expected, taskRowIds(history, "task:"));
            assertNull(body.findViewWithTag("tasks_summary"));
            for (TaskDefinition task : List.of(approved, declined, cancelled, refused, skipped, expired))
                assertNull(body.findViewWithTag("task_completion_time:" + occurrenceId(task)));
        });
        String approvedTag = "task_preview_status:" + occurrenceId(approved);
        String declinedTag = "task_preview_status:" + occurrenceId(declined);
        onView(withTagValue(is(approvedTag))).perform(NativeUiActions.revealAboveNavigation()).check(matches(isDisplayed()));
        assertLayoutText(page, approvedTag, context.getString(R.string.tasks_approved));
        onView(withTagValue(is(declinedTag))).perform(NativeUiActions.revealAboveNavigation()).check(matches(isDisplayed()));
        assertLayoutText(page, declinedTag, context.getString(R.string.tasks_denied));
        assertLayoutText(page, "task_preview_status:" + occurrenceId(cancelled), context.getString(R.string.tasks_cancelled));
    }

    private void assertHistoryPreview(ActivityScenario<TasksActivity> page, List<String> historyOrder) throws Exception {
        awaitTag(page, "tasks_history_preview");
        page.onActivity(activity -> {
            ViewGroup body = activity.findViewById(R.id.role_page_body);
            List<String> expected = historyOrder.stream()
                    .filter(id -> body.findViewWithTag("task_open:" + id) == null)
                    .limit(3).collect(java.util.stream.Collectors.toList());
            ViewGroup preview = body.findViewWithTag("tasks_history_preview");
            assertTrue(preview.isClickable());
            assertTrue(preview.isFocusable());
            View header = preview.findViewWithTag("tasks_history");
            assertTrue(header instanceof com.subhub.app.people.OverviewUi.HomeHeader);
            assertSame(preview.getChildAt(0), header);
            assertFalse("The whole card handles clicks", header.isClickable());
            android.widget.TextView action = header.findViewWithTag("tasks_history_open");
            assertNotNull(action);
            assertEquals(activity.getString(R.string.tasks_view_history), action.getText().toString());
            assertNotNull(action.getCompoundDrawablesRelative()[2]);
            assertTrue(action.isClickable());
            assertNotNull(header.findViewWithTag("home_card_underline"));
            assertEquals("The shared header owns the first divider",
                    1 + expected.size() + Math.max(0, expected.size() - 1), preview.getChildCount());
            assertEquals(expected, taskRowIds(preview, "task_history_preview:"));
            assertNull(body.findViewWithTag("tasks_history_page"));
            for (String id : expected) assertNull("Only the History card opens from this preview",
                    body.findViewWithTag("task_open:" + id));
        });
    }

    private void assertGroupedTask(ViewGroup body, String key, TaskDefinition task) {
        ViewGroup group = body.findViewWithTag("tasks_group:" + key);
        assertNotNull(group);
        assertSame(body, group.getParent());
        assertNotNull(group.getBackground());
        View row = group.findViewWithTag("task:" + occurrenceId(task));
        assertNotNull(row);
        assertSame(group, row.getParent());
        assertNull("A row does not add a second card inside its group", row.getBackground());
    }

    private static List<String> taskRowIds(ViewGroup group, String prefix) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < group.getChildCount(); i++) {
            Object tag = group.getChildAt(i).getTag();
            if (tag instanceof String label && label.startsWith(prefix)) ids.add(label.substring(prefix.length()));
        }
        return ids;
    }

    private void assertLayoutText(ActivityScenario<TasksActivity> page, String tag, String expected) throws Exception {
        await(() -> {
            AtomicBoolean laidOut = new AtomicBoolean();
            page.onActivity(activity -> {
                android.widget.TextView text = activity.findViewById(android.R.id.content).findViewWithTag(tag);
                laidOut.set(text != null && text.getLayout() != null && !text.isLayoutRequested()
                        && expected.contentEquals(text.getText()));
            });
            return laidOut.get();
        });
        page.onActivity(activity -> {
            android.widget.TextView text = activity.findViewById(android.R.id.content).findViewWithTag(tag);
            assertEquals(expected, text.getText().toString());
            assertTextFits(text);
        });
    }

    private static void assertTextFits(android.widget.TextView text) {
        Object tag = text.getTag();
        android.text.Layout layout = text.getLayout();
        assertNotNull(layout);
        int width = text.getWidth() - text.getCompoundPaddingLeft() - text.getCompoundPaddingRight();
        for (int line = 0; line < layout.getLineCount(); line++) {
            assertEquals("No ellipsis in " + tag, 0, layout.getEllipsisCount(line));
            assertTrue("Text fits " + tag, layout.getLineMax(line) <= width + 1);
        }
        assertTrue("Full text height " + tag, layout.getHeight()
                <= text.getHeight() - text.getCompoundPaddingTop() - text.getCompoundPaddingBottom());
    }

    /** View.draw captures laid-out synthetic content, including History rows outside the viewport. */
    private void captureHistoryView(ActivityScenario<TasksActivity> page, String name, String tag) throws Exception {
        instrumentation.waitForIdleSync();
        AtomicReference<android.graphics.Bitmap> capture = new AtomicReference<>();
        page.onActivity(activity -> {
            View view = tag == null ? activity.findViewById(R.id.role_page_body)
                    : activity.findViewById(android.R.id.content).findViewWithTag(tag);
            assertNotNull(view); assertFalse(view.isLayoutRequested());
            assertTrue(view.getWidth() > 0 && view.getHeight() > 0);
            android.graphics.Bitmap pixels = android.graphics.Bitmap.createBitmap(view.getWidth(), view.getHeight(),
                    android.graphics.Bitmap.Config.ARGB_8888);
            view.draw(new android.graphics.Canvas(pixels)); capture.set(pixels);
        });
        android.graphics.Bitmap pixels = capture.get();
        File output = new File(context.getCacheDir(), "tasks-history-outcomes-17217f18-" + name + "-" + UUID.randomUUID() + ".png");
        try {
            assertTrue("Unique test-owned cache capture", output.createNewFile());
            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(output)) {
                assertTrue(pixels.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream));
            }
            android.util.Log.i("TasksHistoryFixture", "View.draw capture: " + output.getAbsolutePath());
        } finally { pixels.recycle(); }
    }

    @Test public void visibleImageClosesOnRoleOrOptOutChangeWithoutPausing() throws Exception {
        byte[] bytes = Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", Base64.DEFAULT);
        StringBuilder hash = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes))
            hash.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        File root = taskMediaRoot();
        for (String suffix : List.of("blob", "part", "size")) {
            File file = new File(root, hash + "." + suffix);
            assertFalse(Files.isSymbolicLink(file.toPath()));
            if (!file.exists()) createdMediaFiles.add(file);
        }
        RemoteAssets assets = TaskRuntime.get(context).assets(scope);
        assets.reserve(hash.toString(), bytes.length);
        if (!assets.isComplete(hash.toString())) {
            assertEquals(0, assets.offset(hash.toString()));
            assets.append(hash.toString(), 0, bytes);
            assets.finish(hash.toString());
        }
        TaskAttachment image = new TaskAttachment(hash.toString(), "image/gif", bytes.length);
        seed("image authorization", false, image);
        for (boolean roleChange : new boolean[]{true, false}) {
            if (roleChange) ControllerWorkspaceTestFixture.selectDom(); else ControllerPinManager.enterSubMode();
            Intent intent = new Intent(context, TaskMediaActivity.class)
                    .putExtra(PersonRoutes.EXTRA_PERSON_ID, PersonId.LOCAL.value())
                    .putExtra(TaskMediaActivity.EXTRA_SCOPE, scope)
                    .putExtra(TaskMediaActivity.EXTRA_DOM, roleChange)
                    .putExtra(TaskMediaActivity.EXTRA_ATTACHMENT, image.json().toString());
            try (ActivityScenario<TaskMediaActivity> page = ActivityScenario.launch(intent)) {
                await(() -> {
                    AtomicBoolean shown = new AtomicBoolean();
                    page.onActivity(activity -> {
                        View view = activity.findViewById(R.id.role_page_body).findViewWithTag("task_media_image");
                        shown.set(view instanceof android.widget.ImageView && view.isShown()
                                && ((android.widget.ImageView) view).getDrawable() != null);
                    });
                    return shown.get();
                });
                assertEquals(Lifecycle.State.RESUMED, page.getState());
                if (roleChange) ControllerPinManager.enterSubMode(); else repository.setAllowed(false);
                await(() -> page.getState() == Lifecycle.State.DESTROYED);
            }
        }
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void taskListRefreshRetainsUnchangedCardsAndPositionWhenAnotherTaskArrives() throws Exception {
        List<TaskDefinition> tasks = new ArrayList<>();
        for (int i = 0; i < 12; i++) tasks.add(seed("Scroll row " + i, false));
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            String first = "task:" + occurrenceId(tasks.get(0));
            awaitTag(page, "task_open:" + occurrenceId(tasks.get(0)));
            AtomicReference<View> retained = new AtomicReference<>();
            java.util.concurrent.atomic.AtomicInteger position = new java.util.concurrent.atomic.AtomicInteger();
            page.onActivity(activity -> {
                retained.set(activity.findViewById(android.R.id.content).findViewWithTag(first));
                com.subhub.app.UiRefreshWitness.scroll(activity.findViewById(R.id.role_page_body)).scrollTo(0, 300);
            });
            AtomicReference<TasksActivity> current = new AtomicReference<>(); page.onActivity(current::set);
            com.subhub.app.UiRefreshWitness.frame(current.get());
            page.onActivity(activity -> position.set(com.subhub.app.UiRefreshWitness.scroll(activity.findViewById(R.id.role_page_body)).getScrollY()));
            assertTrue("Fixture must be scrolled", position.get() > 0);
            refreshTasks(page);
            com.subhub.app.UiRefreshWitness.capture(current.get(), "tasks-list-unchanged-refresh");
            page.onActivity(activity -> {
                assertSame(retained.get(), activity.findViewById(android.R.id.content).findViewWithTag(first));
                assertEquals(position.get(), com.subhub.app.UiRefreshWitness.scroll(activity.findViewById(R.id.role_page_body)).getScrollY());
            });
            TaskDefinition arriving = seed("New arrival", false);
            refreshTasks(page);
            awaitTag(page, "task_open:" + occurrenceId(arriving));
            com.subhub.app.UiRefreshWitness.capture(current.get(), "tasks-list-new-arrival");
            page.onActivity(activity -> {
                assertSame(retained.get(), activity.findViewById(android.R.id.content).findViewWithTag(first));
                assertEquals(position.get(), com.subhub.app.UiRefreshWitness.scroll(activity.findViewById(R.id.role_page_body)).getScrollY());
            });
            openTask(page, arriving);
            awaitTag(page, "task_detail:" + occurrenceId(arriving));
            androidx.test.espresso.Espresso.pressBack(); awaitTag(page, "task_open:" + occurrenceId(arriving));
        }
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void subHomeTaskCountUpdatesWithoutReplacingOtherControlsOrPosition() throws Exception {
        seed("Home count first", false);
        for (String name : List.of("betablocker_achievements", "betablocker_stats"))
            presentationPreferences.put(name, new LinkedHashMap<>(context.getSharedPreferences(name, 0).getAll()));
        com.subhub.app.onboarding.OnboardingState.complete(context);
        java.util.concurrent.atomic.AtomicLong usage = new java.util.concurrent.atomic.AtomicLong(60_000);
        com.subhub.app.people.People.installLocalProjection(local -> {
            List<com.subhub.app.people.PersonSnapshot.Allowance> allowances = new ArrayList<>();
            for (int i = 0; i < 8; i++) allowances.add(new com.subhub.app.people.PersonSnapshot.Allowance(
                    i == 0 ? "com.android.chrome" : "synthetic.app" + i, "Synthetic app " + (i + 1), usage.get(), 30 + i * 10));
            return new com.subhub.app.people.PersonSnapshot(local.id, local.name, local.device, local.contractName,
                    local.serviceLabel, local.connection, local.freshness, local.lastSyncedAt, local.capabilities,
                    local.sections, allowances, local.currency, local.protectedSeconds, local.activityEvents,
                    local.tributeCents, local.sessions, local.serviceActive, local.sync, local.sessionIdentity, local.additionOrder);
        });
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<com.subhub.app.MainActivity> page = ActivityScenario.launch(new Intent(context, com.subhub.app.MainActivity.class)
                .setAction(Intent.ACTION_MAIN).putExtra(com.subhub.app.MainActivity.EXTRA_SUPPRESS_PERMISSION_READINESS, true))) {
            awaitTag(page, "home_tasks"); awaitTag(page, "home_app_time"); awaitTag(page, "achievement_preview");
            AtomicReference<com.subhub.app.MainActivity> current = new AtomicReference<>(); page.onActivity(current::set);
            AtomicReference<View> tasks = new AtomicReference<>(), allowances = new AtomicReference<>(), achievements = new AtomicReference<>();
            java.util.concurrent.atomic.AtomicInteger position = new java.util.concurrent.atomic.AtomicInteger();
            page.onActivity(activity -> {
                View root = activity.findViewById(R.id.home_sub_summary);
                tasks.set(root.findViewWithTag("home_tasks")); allowances.set(root.findViewWithTag("home_app_time"));
                achievements.set(root.findViewWithTag("achievement_preview"));
                com.subhub.app.UiRefreshWitness.scroll(root).scrollTo(0, com.subhub.app.people.PersonUi.dp(activity, 120));
            });
            com.subhub.app.UiRefreshWitness.frame(current.get());
            page.onActivity(activity -> position.set(com.subhub.app.UiRefreshWitness.scroll(activity.findViewById(R.id.home_sub_summary)).getScrollY()));
            assertTrue("Fixture must be scrolled", position.get() > 0);
            seed("Home count second", false);
            refreshHome(page);
            com.subhub.app.UiRefreshWitness.capture(current.get(), "home-sub-changed-task-count");
            page.onActivity(activity -> {
                View root = activity.findViewById(R.id.home_sub_summary);
                assertSame(tasks.get(), root.findViewWithTag("home_tasks"));
                assertTrue(containsText(tasks.get(), activity.getResources().getQuantityString(R.plurals.tasks_active_count, 2, 2)));
                assertSame(allowances.get(), root.findViewWithTag("home_app_time"));
                assertSame(achievements.get(), root.findViewWithTag("achievement_preview"));
                assertEquals(position.get(), com.subhub.app.UiRefreshWitness.scroll(root).getScrollY());
            });
            usage.set(120_000); refreshHome(page);
            com.subhub.app.UiRefreshWitness.capture(current.get(), "home-sub-changed-usage");
            page.onActivity(activity -> {
                View root = activity.findViewById(R.id.home_sub_summary);
                assertSame(tasks.get(), root.findViewWithTag("home_tasks"));
                assertNotSame(allowances.get(), root.findViewWithTag("home_app_time"));
                assertTrue(containsText(root.findViewWithTag("home_app_time"), activity.getString(R.string.role_allowance_usage, 2, 30)));
                assertSame(achievements.get(), root.findViewWithTag("achievement_preview"));
                assertEquals(position.get(), com.subhub.app.UiRefreshWitness.scroll(root).getScrollY());
            });
        }
    }

    private void refreshTasks(ActivityScenario<TasksActivity> page) throws Exception {
        page.onActivity(TasksActivity::refresh);
        await(() -> {
            AtomicBoolean done = new AtomicBoolean();
            page.onActivity(activity -> {
                try { java.lang.reflect.Field model = TasksActivity.class.getDeclaredField("model"); model.setAccessible(true);
                    Object state = model.get(activity); java.lang.reflect.Field loading = state.getClass().getDeclaredField("loading");
                    loading.setAccessible(true); done.set(!loading.getBoolean(state));
                } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
            });
            return done.get();
        });
    }

    private void refreshHome(ActivityScenario<com.subhub.app.MainActivity> page) throws Exception {
        page.onActivity(activity -> {
            try { java.lang.reflect.Field field = com.subhub.app.MainActivity.class.getDeclaredField("roleHome"); field.setAccessible(true);
                ((com.subhub.app.people.RoleHomePresenter) field.get(activity)).refresh(true);
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        });
        await(() -> {
            AtomicBoolean done = new AtomicBoolean();
            page.onActivity(activity -> {
                try { java.lang.reflect.Field field = com.subhub.app.MainActivity.class.getDeclaredField("roleHome"); field.setAccessible(true);
                    java.lang.reflect.Field data = com.subhub.app.people.RoleHomePresenter.class.getDeclaredField("data"); data.setAccessible(true);
                    done.set(!((com.subhub.app.util.AsyncUiScope) data.get(field.get(activity))).isPending("role-home"));
                } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
            });
            return done.get();
        });
    }

    @Test public void tasksTabRetainsListDetailAndSubmissionNavigation() throws Exception {
        TaskDefinition task = seed("Read one chapter", false);
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, "task_open:" + occurrenceId(task));
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.nav_tasks))
                    .check(matches(androidx.test.espresso.matcher.ViewMatchers.isSelected()));
            capture("tasks-list");
            openTask(page, task);
            awaitTag(page, "task_detail:" + occurrenceId(task));
            capture("tasks-detail");
            androidx.test.espresso.Espresso.pressBack();
            awaitTag(page, "task_open:" + occurrenceId(task));
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.primary_header_settings)).perform(click());
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.nav_tasks)).perform(click());
            awaitTag(page, "task_open:" + occurrenceId(task));
            assertEquals(Lifecycle.State.RESUMED, page.getState());
            openTask(page, task);
            tap("request:" + occurrenceId(task));
            awaitTag(page, "tasks_send");
            edit("tasks_text", "Read the chapter and wrote a short summary.");
            onView(withTagValue(is("tasks_text"))).perform(NativeUiActions.revealAboveNavigation());
            capture("tasks-submission");
            androidx.test.espresso.Espresso.pressBack();
            awaitTag(page, "task_detail:" + occurrenceId(task));
            capture("tasks-before-tab-return");
            page.onActivity(activity -> android.util.Log.i("TasksNavigationWitness", "before tap selected="
                    + activity.findViewById(R.id.nav_tasks).isSelected() + " dom=" + ControllerPinManager.isDomModeActive()));
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.nav_tasks)).perform(click());
            capture("tasks-after-tab-return");
            page.onActivity(activity -> android.util.Log.i("TasksNavigationWitness", "after tap list="
                    + (activity.findViewById(android.R.id.content).findViewWithTag("task_open:" + occurrenceId(task)) != null)
                    + " detail=" + (activity.findViewById(android.R.id.content).findViewWithTag("task_detail:" + occurrenceId(task)) != null)
                    + " dom=" + ControllerPinManager.isDomModeActive()));
            awaitTag(page, "task_open:" + occurrenceId(task));
            onView(withTagValue(is("tasks_send"))).check(doesNotExist());
        }
    }

    @Test public void domTasksOverviewOpensTheSelectedProfileAndReturnsFromItsList() throws Exception {
        prepareLocalOverviewRelationship(false);
        seed("Prepare tomorrow", false);
        com.subhub.app.onboarding.OnboardingState.complete(context);
        try (ActivityScenario<com.subhub.app.MainActivity> home = ActivityScenario.launch(
                new Intent(context, com.subhub.app.MainActivity.class).setAction(Intent.ACTION_MAIN)
                        .putExtra(com.subhub.app.MainActivity.EXTRA_SUPPRESS_PERMISSION_READINESS, true))) {
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.nav_tasks)).perform(click());
            await(() -> {
                AtomicBoolean found = new AtomicBoolean();
                instrumentation.runOnMainSync(() -> {
                    for (Activity activity : androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
                            .getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)) {
                        if (activity instanceof TasksActivity tasks && tasks.isPrimaryDomTab()
                                && PersonId.LOCAL.equals(PersonRoutes.requireId(tasks.getIntent()))
                                && tasks.findViewById(android.R.id.content).findViewWithTag("tasks_create") != null) {
                            assertTrue(tasks.findViewById(R.id.nav_tasks).isSelected());
                            assertEquals(View.GONE, com.subhub.app.util.PrimaryHeader.backButton(
                                    tasks.findViewById(android.R.id.content)).getVisibility());
                            found.set(true);
                        }
                    }
                });
                return found.get();
            });
            capture("tasks-overview");
            androidx.test.espresso.Espresso.pressBack();
            await(() -> home.getState() == Lifecycle.State.RESUMED);
        }
    }

    private void openTask(ActivityScenario<TasksActivity> page, TaskDefinition task) throws Exception {
        awaitTag(page, "task_open:" + occurrenceId(task));
        tap("task_open:" + occurrenceId(task));
        awaitTag(page, "task_detail:" + occurrenceId(task));
    }

    @Test public void profileGroupsTasksImmediatelyAfterContractAndKeepsItsNativeRoute() throws Exception {
        try (ActivityScenario<com.subhub.app.people.PersonActivity> page = ActivityScenario.launch(
                new Intent(context, com.subhub.app.people.PersonActivity.class)
                        .putExtra(PersonRoutes.EXTRA_PERSON_ID, "local"))) {
            awaitTag(page, "person_tab:tasks");
            page.onActivity(activity -> {
                ViewGroup group = activity.findViewById(android.R.id.content).findViewWithTag("person_destinations");
                View contract = group.findViewWithTag("person_tab:contracts");
                View tasks = group.findViewWithTag("person_tab:tasks");
                assertSame(group, tasks.getParent()); assertSame(group, contract.getParent());
                assertEquals(group.indexOfChild(contract) + 1, group.indexOfChild(tasks));
            });
            Intents.init();
            try {
                tap("person_tab:tasks");
                Intents.intended(IntentMatchers.hasComponent(TasksActivity.class.getName()));
            } finally { Intents.release(); }
        }
    }

    @Test public void homeActiveCountTracksZeroSingularPluralAndReplayedTerminalOutcomes() throws Exception {
        com.subhub.app.onboarding.OnboardingState.complete(context);
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<com.subhub.app.MainActivity> page = ActivityScenario.launch(
                new Intent(context, com.subhub.app.MainActivity.class).setAction(Intent.ACTION_MAIN)
                        .putExtra(com.subhub.app.MainActivity.EXTRA_SUPPRESS_PERMISSION_READINESS, true))) {
            awaitHomeCount(page, 0);
            TaskDefinition first = seed("count first", false); awaitHomeCount(page, 1);
            TaskDefinition second = seed("count second", true); awaitHomeCount(page, 2);
            capture("home-task-count");
            TaskAction proof = new TaskAction(UUID.randomUUID().toString(), first.id, TaskAction.Kind.OUTSIDE,
                    first.firstStart.toLocalDate(), System.currentTimeMillis(), "", "", List.of(), null);
            store.append(scope, proof, false, false); store.append(scope, proof, false, false);
            awaitHomeCount(page, 1);
            TaskAction cancel = new TaskAction(UUID.randomUUID().toString(), second.id, TaskAction.Kind.CANCEL_SERIES,
                    second.firstStart.toLocalDate(), System.currentTimeMillis(), "", "", List.of(), null);
            store.append(scope, cancel, true, false); store.append(scope, cancel, true, false);
            awaitHomeCount(page, 0); page.recreate(); awaitHomeCount(page, 0);
        }
    }

    @Test public void completedCounterTracksAcceptedOnlyAcrossRolesAndRecreation() throws Exception {
        int closedSeriesCount = TaskStore.PAGE_SIZE + 2;
        String otherScope = "e".repeat(64) + "_" + UUID.randomUUID();
        try {
            seedClosedCounterSeries(scope, closedSeriesCount);
            seedClosedCounterSeries(otherScope, 1);
            try (ActivityScenario<TasksActivity> page = launch()) {
                awaitCounterRow(page, closedSeriesCount, 0, 0, 0, 0);
                TaskDefinition pending = seedCounterOutcomes();
                awaitCounterRow(page, closedSeriesCount, 1, 1, 1, 1);
                TaskAction accepted = acceptCounterTask(pending);
                int completed = closedSeriesCount + 1;
                awaitCounterRow(page, completed, 1, 0, 1, 1);
                assertFalse(store.append(scope, accepted, true, false));
                awaitCounterRow(page, completed, 1, 0, 1, 1);
                page.recreate();
                awaitCounterRow(page, completed, 1, 0, 1, 1);
                switchRole(page, false);
                awaitCounterRow(page, completed, 1, 0, 1, 1);
                page.recreate();
                awaitCounterRow(page, completed, 1, 0, 1, 1);
                tap("tasks_history");
                awaitTag(page, "tasks_history_page");
                openTask(page, pending);
                androidx.test.espresso.Espresso.pressBack();
                awaitTag(page, "tasks_history_page");
                androidx.test.espresso.Espresso.pressBack();
                awaitCounterRow(page, completed, 1, 0, 1, 1);
            }
        } finally {
            store.removeLocalDomScopes(Set.of(otherScope));
        }
    }

    private void seedClosedCounterSeries(String ledgerScope, int completed) throws Exception {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate first = LocalDate.now(zone).minusDays(completed + 2L);
        TaskDefinition task = new TaskDefinition(UUID.randomUUID().toString(), titlePrefix + "closed counter series",
                "Synthetic task instructions", first.atTime(9, 0), zone, 3_600_000L,
                EnumSet.allOf(DayOfWeek.class), true, false, null);
        assertTrue(store.append(ledgerScope, new TaskAction(UUID.randomUUID().toString(), task.id,
                TaskAction.Kind.CREATE, null, task.start(first).toEpochMilli() - 1,
                "", "", List.of(), task), true, false));
        for (int day = 0; day < completed; day++) {
            LocalDate date = first.plusDays(day);
            long start = task.start(date).toEpochMilli();
            TaskAction proof = new TaskAction(UUID.randomUUID().toString(), task.id,
                    TaskAction.Kind.OUTSIDE, date, start, "", "", List.of(), null);
            assertTrue(store.append(ledgerScope, proof, false, false));
            assertTrue(store.append(ledgerScope, new TaskAction(UUID.randomUUID().toString(), task.id,
                    TaskAction.Kind.ACCEPT, date, start + 1, "", proof.id, List.of(), null), true, false));
        }
        LocalDate next = first.plusDays(completed);
        assertTrue(store.append(ledgerScope, new TaskAction(UUID.randomUUID().toString(), task.id,
                TaskAction.Kind.CANCEL_SERIES, next, task.start(next).toEpochMilli(),
                "", "", List.of(), null), true, false));
    }

    @Test public void domOverviewExcludesCompletedAndRefreshesOriginalCounters() throws Exception {
        prepareLocalOverviewRelationship(true);
        TaskDefinition pending = seedCounterOutcomes();
        try (ActivityScenario<TasksOverviewActivity> page = ActivityScenario.launch(TasksOverviewActivity.class)) {
            awaitTag(page, "tasks_profile:" + PersonId.LOCAL.value());
            awaitOverviewCounterRow(page, 1, 1, 1);
            acceptCounterTask(pending);
            awaitOverviewCounterRow(page, 1, 0, 1);
            page.recreate();
            awaitOverviewCounterRow(page, 1, 0, 1);
            TaskAction cancel = new TaskAction(UUID.randomUUID().toString(), pending.id,
                    TaskAction.Kind.CANCEL_ONCE, pending.firstStart.toLocalDate(),
                    System.currentTimeMillis(), "", "", List.of(), null);
            assertTrue(store.append(scope, cancel, true, false));
            awaitOverviewCounterRow(page, 1, 0, 1);
            TaskDefinition active = seed("overview active count refresh", false);
            awaitOverviewCounterRow(page, 2, 0, 1);
            assertTrue(store.append(scope, new TaskAction(UUID.randomUUID().toString(), active.id,
                    TaskAction.Kind.CANCEL_ONCE, active.firstStart.toLocalDate(),
                    System.currentTimeMillis(), "", "", List.of(), null), true, false));
            awaitOverviewCounterRow(page, 1, 0, 1);
        }
    }

    private void prepareLocalOverviewRelationship(boolean withSecondSub) throws Exception {
        assertNull(overviewRelationships);
        // A local profile alone is not an outgoing Dom subject.
        overviewRelationships = new DomScopeObserverFixture(context);
        assertFalse(DomSubjectScope.read(context).includes(PersonId.LOCAL));
        RelationshipUi.Edge local = DomScopeObserverFixture.local(UUID.randomUUID().toString(), 1);
        Set<PersonId> expected = Set.of(PersonId.LOCAL);
        if (withSecondSub) {
            RelationshipUi.Edge remote = DomScopeObserverFixture.peer("f".repeat(64), "overview-fixture", 2);
            PersonSnapshot summary = new PersonSnapshot(remote.personId, "Second Sub", "Fixture device", "", "",
                    PersonSnapshot.Connection.OFFLINE, PersonSnapshot.Freshness.STALE, 0,
                    EnumSet.of(PersonSnapshot.Capability.VIEW_STATS), List.of(), List.of(),
                    "EUR", 0, 0, 0, 0, false);
            People.installRemoteRepository(new PersonRepository() {
                @Override public List<PersonId> people() { return List.of(remote.personId); }
                @Override public PersonSnapshot load(PersonId id) {
                    if (!remote.personId.equals(id)) throw new IllegalArgumentException("Unexpected fixture profile");
                    return summary;
                }
            });
            overviewRelationships.outgoing(local, remote);
            expected = Set.of(PersonId.LOCAL, remote.personId);
        } else overviewRelationships.outgoing(local);
        DomSubjectScope subjects = DomSubjectScope.read(context);
        assertFalse(subjects.legacy());
        assertEquals(expected, subjects.personIds());
        assertSame(local, subjects.localEdge());
    }

    private TaskDefinition seedCounterOutcomes() throws Exception {
        seed("counter active and next scheduled", true);
        TaskDefinition pending = seed("counter pending", false);
        submitCounterTask(pending);
        TaskDefinition denied = seed("counter denied", false);
        TaskAction proof = submitCounterTask(denied);
        assertTrue(store.append(scope, new TaskAction(UUID.randomUUID().toString(), denied.id,
                TaskAction.Kind.DENY, denied.firstStart.toLocalDate(), System.currentTimeMillis(),
                "", proof.id, List.of(), null), true, false));
        TaskDefinition refused = seed("counter refused", false);
        assertTrue(store.append(scope, new TaskAction(UUID.randomUUID().toString(), refused.id,
                TaskAction.Kind.REFUSE_ONCE, refused.firstStart.toLocalDate(), System.currentTimeMillis(),
                "", "", List.of(), null), false, false));
        TaskDefinition cancelled = seed("counter cancelled", false);
        assertTrue(store.append(scope, new TaskAction(UUID.randomUUID().toString(), cancelled.id,
                TaskAction.Kind.CANCEL_ONCE, cancelled.firstStart.toLocalDate(), System.currentTimeMillis(),
                "", "", List.of(), null), true, false));
        return pending;
    }

    private TaskAction submitCounterTask(TaskDefinition task) throws Exception {
        TaskAction proof = new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.OUTSIDE,
                task.firstStart.toLocalDate(), System.currentTimeMillis(), "", "", List.of(), null);
        assertTrue(store.append(scope, proof, false, false));
        return proof;
    }

    private TaskAction acceptCounterTask(TaskDefinition task) throws Exception {
        TaskAction accepted = new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.ACCEPT,
                task.firstStart.toLocalDate(), System.currentTimeMillis(), "", row(task).submission.id, List.of(), null);
        assertTrue(store.append(scope, accepted, true, false));
        return accepted;
    }

    private void awaitCounterRow(ActivityScenario<? extends Activity> page,
            int completed, int active, int pending, int scheduled, int failed) throws Exception {
        int[] numbers = {scheduled, active, pending, completed, failed};
        int[] captions = {R.string.tasks_scheduled, R.string.tasks_active,
                R.string.tasks_pending, R.string.tasks_completed, R.string.tasks_failed};
        awaitCounterRow(page, numbers, captions);
    }

    private static void assertFailedSummary(ViewGroup body, int expected) {
        View summary = body.findViewWithTag("tasks_summary");
        assertNotNull(summary);
        assertSame(summary, body.getChildAt(body.getChildCount() - 1));
        ViewGroup row = summary.findViewWithTag("tasks_counts");
        assertNotNull(row);
        assertEquals(5, row.getChildCount());
        ViewGroup failed = (ViewGroup) row.getChildAt(4);
        assertEquals(Integer.toString(expected), ((TextView) failed.getChildAt(0)).getText().toString());
        assertEquals(body.getContext().getString(R.string.tasks_failed),
                ((TextView) failed.getChildAt(1)).getText().toString());
    }

    private void awaitOverviewCounterRow(ActivityScenario<TasksOverviewActivity> page,
            int active, int pending, int scheduled) throws Exception {
        awaitCounterRow(page, new int[]{active, pending, scheduled},
                new int[]{R.string.tasks_active, R.string.tasks_pending, R.string.tasks_scheduled});
        onView(withText(R.string.tasks_completed)).check(doesNotExist());
    }

    private void awaitCounterRow(ActivityScenario<? extends Activity> page,
            int[] numbers, int[] captions) throws Exception {
        await(() -> {
            AtomicBoolean ready = new AtomicBoolean();
            page.onActivity(activity -> {
                ViewGroup row = activity.findViewById(android.R.id.content).findViewWithTag("tasks_counts");
                if (row == null || row.getWidth() == 0 || row.getChildCount() != numbers.length) return;
                for (int column = 0; column < numbers.length; column++) {
                    ViewGroup cell = (ViewGroup) row.getChildAt(column);
                    android.widget.TextView value = (android.widget.TextView) cell.getChildAt(0);
                    android.widget.TextView caption = (android.widget.TextView) cell.getChildAt(1);
                    if (!Integer.toString(numbers[column]).contentEquals(value.getText())
                            || !activity.getString(captions[column]).contentEquals(caption.getText())
                            || value.getLayout() == null || caption.getLayout() == null) return;
                }
                ready.set(true);
            });
            return ready.get();
        });
        page.onActivity(activity -> {
            android.widget.LinearLayout row = activity.findViewById(android.R.id.content).findViewWithTag("tasks_counts");
            if (numbers.length == 5) com.subhub.app.SummaryCounterLayoutWitness.assertResponsive(row, 5);
            else assertEquals("Overview counters stay in one row", android.widget.LinearLayout.HORIZONTAL, row.getOrientation());
            for (int column = 0; column < numbers.length; column++) {
                ViewGroup cell = (ViewGroup) row.getChildAt(column);
                for (int child = 0; child < cell.getChildCount(); child++) {
                    android.widget.TextView text = (android.widget.TextView) cell.getChildAt(child);
                    android.text.Layout layout = text.getLayout();
                    assertNotNull(layout);
                    for (int line = 0; line < layout.getLineCount(); line++) {
                        assertEquals("Counter text is not truncated", 0, layout.getEllipsisCount(line));
                        assertTrue("Counter text fits its column", layout.getLineMax(line) <= layout.getWidth() + 1);
                    }
                }
            }
        });
    }

    private void awaitHomeCount(ActivityScenario<? extends Activity> page, int count) throws Exception {
        await(() -> {
            AtomicBoolean found = new AtomicBoolean();
            page.onActivity(activity -> found.set(containsText(
                    activity.findViewById(android.R.id.content).findViewWithTag("home_tasks"),
                    context.getResources().getQuantityString(R.plurals.tasks_active_count, count, count))));
            return found.get();
        });
    }

    @Test public void domEditsOpenTaskWithNativeControlsButCannotEditSubmittedTask() throws Exception {
        TaskDefinition task = seed("editable", true);
        String occurrence = occurrenceId(task);
        String editAction = "edit_task:" + occurrence;
        String detail = "task_detail:" + occurrence;
        String changedTitle = titlePrefix + "revised";
        String changedInstructions = "Revised synthetic instructions";
        int originalActions = store.load(scope).json().getJSONArray("actions").length();
        try (ActivityScenario<TasksActivity> page = launch()) {
            openTask(page, task);
            awaitTag(page, editAction);
            tap(editAction);
            awaitTag(page, "tasks_save_edit");
            onView(withTagValue(is("tasks_title"))).check(matches(withText(task.title)));
            onView(withTagValue(is("tasks_text"))).check(matches(withText(task.text)));
            onView(withText(R.string.tasks_edit_recurring)).perform(NativeUiActions.revealAboveNavigation())
                    .check(matches(isDisplayed()));
            for (String fixedField : List.of("tasks_date", "tasks_refusal", "tasks_tribute"))
                onView(withTagValue(is(fixedField))).check(doesNotExist());
            tap("tasks_save_edit");
            awaitTag(page, detail);
            assertEquals(originalActions, store.load(scope).json().getJSONArray("actions").length());

            tap(editAction);
            edit("tasks_title", titlePrefix + "discarded");
            tap("tasks_cancel");
            awaitTag(page, detail);
            assertEquals(task.title, row(task).task.title);
            assertEquals(originalActions, store.load(scope).json().getJSONArray("actions").length());

            tap(editAction);
            edit("tasks_title", changedTitle);
            edit("tasks_text", changedInstructions);
            edit("tasks_start_time", "20:30");
            edit("tasks_due_time", "01:00");
            LocalDate tomorrow = LocalDate.now(task.zone).plusDays(1);
            selectCustomWeekdays();
            for (DayOfWeek day : DayOfWeek.values()) {
                String tag = "tasks_day_" + day.getValue();
                onView(withTagValue(is(tag))).check(matches(isChecked()));
                if (day != tomorrow.getDayOfWeek()) tap(tag);
            }
            tap("tasks_auto_approve");
            page.recreate();
            awaitTag(page, "tasks_save_edit");
            onView(withTagValue(is("tasks_title"))).check(matches(withText(changedTitle)));
            onView(withTagValue(is("tasks_text"))).check(matches(withText(changedInstructions)));
            onView(withTagValue(is("tasks_start_time"))).check(matches(withText("20:30")));
            onView(withTagValue(is("tasks_due_time"))).check(matches(withText("01:00")));
            onView(withTagValue(is("tasks_auto_approve"))).check(matches(isChecked()));
            for (DayOfWeek day : DayOfWeek.values()) {
                onView(withTagValue(is("tasks_day_" + day.getValue())))
                        .check(matches(day == tomorrow.getDayOfWeek() ? isChecked() : not(isChecked())));
            }
            tap("tasks_save_edit");
            await(() -> changedTitle.equals(store.load(scope).schedule(task.id).definition().title));
            awaitTag(page, detail);
            assertEquals(originalActions + 1, store.load(scope).json().getJSONArray("actions").length());
            TaskEngine.Occurrence today = row(task);
            assertEquals(occurrence, today.id);
            assertEquals(task.title, today.task.title);
            assertEquals(task.text, today.task.text);
            assertEquals(task.durationMillis, today.task.durationMillis);
            assertFalse(today.task.autoApprove);
            TaskEngine saved = store.load(scope);
            assertEquals(Set.of(tomorrow.getDayOfWeek()), saved.schedule(task.id).definition().weekdays);
            TaskDefinition future = saved.occurrence(task.id, tomorrow, System.currentTimeMillis()).task;
            assertEquals(task.id, future.id);
            assertEquals(changedTitle, future.title);
            assertEquals(changedInstructions, future.text);
            assertEquals(task.zone, future.zone);
            assertEquals(java.time.LocalTime.of(20, 30), future.firstStart.toLocalTime());
            assertEquals(270 * 60_000L, future.durationMillis);
            assertEquals(task.allowRefusal, future.allowRefusal);
            assertEquals(task.failureTribute, future.failureTribute);
            assertEquals(task.pointsReward, future.pointsReward);
            assertTrue(future.autoApprove);

            androidx.test.espresso.Espresso.pressBack();
            String routineEdit = "task_edit_routine:" + task.id;
            awaitTag(page, routineEdit);
            page.onActivity(activity -> {
                View card = activity.findViewById(R.id.role_page_body).findViewWithTag("tasks_routine:" + task.id);
                assertNotNull(card);
                TextView title = card.findViewWithTag("task_title:" + occurrence);
                assertNotNull(title);
                assertEquals(task.title, title.getText().toString());
                TextView timing = card.findViewWithTag("task_preview_timing:" + occurrence);
                assertNotNull(timing);
                assertEquals(activity.getString(R.string.tasks_window_with_days,
                        activity.getString(R.string.tasks_every_day), expectedTaskWindow(activity, task)),
                        timing.getText().toString());
                ViewGroup weekdays = card.findViewWithTag("tasks_repeat_days");
                assertNotNull(weekdays);
                assertEquals(activity.getString(R.string.tasks_all_week), weekdays.getContentDescription().toString());
                assertEquals(task.weekdays.size(), weekdays.getChildCount());
                for (int day = 0; day < weekdays.getChildCount(); day++)
                    assertNotNull(weekdays.getChildAt(day).getBackground());
                assertNull(card.findViewWithTag("task_points:" + occurrence));
                assertEquals(activity.getString(R.string.tasks_edit_named, changedTitle),
                        card.findViewWithTag(routineEdit).getContentDescription().toString());
            });
        }

        ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            // A cached task row can be enabled while its open action is still waiting for a refresh.
            awaitTag(page, "tasks_history_open");
            openTask(page, task);
            awaitTag(page, "outside:" + occurrence);
            onView(withTagValue(is(editAction))).check(doesNotExist());
            tap("outside:" + occurrence);
            await(() -> row(task).status == TaskEngine.Status.PENDING);
        }

        ControllerWorkspaceTestFixture.selectDom();
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, "tasks_history_open");
            openTask(page, task);
            awaitTag(page, "accept:" + occurrence);
            onView(withTagValue(is(editAction))).check(doesNotExist());
            androidx.test.espresso.Espresso.pressBack();
            awaitTag(page, "task_edit_routine:" + task.id);
        }
    }

    @Test public void subWeekShowsTheSelectedOccurrenceAndKeepsThatDayAfterRecreation() throws Exception {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        LocalDate monday = today.minusDays(today.getDayOfWeek().getValue() - 1L);
        LocalDate alternate = today.equals(monday.plusDays(6)) ? today.minusDays(1) : today.plusDays(1);
        LocalDateTime start = monday.atTime(22, 30);
        TaskDefinition task = new TaskDefinition(UUID.randomUUID().toString(), titlePrefix + "week",
                "Synthetic recurring task", start, zone, 60 * 60_000L,
                EnumSet.allOf(DayOfWeek.class), false, false, null);
        store.append(scope, new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.CREATE,
                null, Math.min(System.currentTimeMillis(), task.start(monday).toEpochMilli() - 1),
                "", "", List.of(), task), true, false);
        LocalDate yesterday = today.minusDays(1);
        TaskDefinition pending = datedLateFixture(zone, yesterday, "late pending", true, true);
        TaskDefinition expired = datedLateFixture(zone, yesterday, "late expired", true, false);
        TaskDefinition oneTime = datedLateFixture(zone, yesterday, "late one-time pending", false, true);
        long startYesterday = yesterday.atTime(9, 0).atZone(zone).toInstant().toEpochMilli();
        TaskDefinition done = historyTask("timely approved", startYesterday, zone, 3_600_000L, true, 3);
        TaskAction timelyProof = historyAction(done, TaskAction.Kind.SUBMIT, startYesterday + 60_000L, "");
        assertTrue(store.append(scope, timelyProof, false, false));
        assertTrue(store.append(scope,
                historyAction(done, TaskAction.Kind.ACCEPT, timelyProof.at + 60_000L, timelyProof.id), true, false));
        LocalDate oldDate = monday.minusDays(8);
        TaskDefinition older = datedLateFixture(zone, oldDate, "late pending last Sunday", true, true);
        String pendingId = pending.occurrenceId(yesterday);
        String expiredId = expired.occurrenceId(yesterday);
        String oneTimeId = oneTime.occurrenceId(yesterday);
        String olderId = older.occurrenceId(oldDate);
        ControllerPinManager.enterSubMode();
        String day = "tasks_date:" + alternate;
        try (ActivityScenario<TasksActivity> page = launch()) {
            awaitTag(page, "tasks_week");
            awaitTag(page, "tasks_history_open");
            onView(withTagValue(is("task:" + pendingId))).check(doesNotExist());
            onView(withTagValue(is("task:" + oneTimeId))).check(doesNotExist());
            onView(withTagValue(is("task:" + olderId))).check(doesNotExist());
            onView(withTagValue(is("task_history_preview:" + expiredId))).check(doesNotExist());
            if (today.equals(monday)) previousWeek(page, yesterday);
            else {
                tap("tasks_date:" + yesterday);
                assertSelectedDay(page, yesterday);
            }
            awaitTag(page, "task:" + pendingId);
            awaitTag(page, "task:" + expiredId);
            awaitTag(page, "task:" + oneTimeId);
            assertLayoutText(page, "task_preview_timing:" + pendingId,
                    taskTimestamp(pending, pending.end(yesterday).plusSeconds(60)));
            assertLayoutText(page, "task_preview_timing:" + expiredId, expectedTaskWindow(context, expired));
            page.onActivity(activity -> {
                View body = activity.findViewById(R.id.role_page_body);
                View pendingCard = body.findViewWithTag("task:" + pendingId);
                assertInlinePills(pendingCard, "task_late:" + pendingId,
                        "task_preview_status:" + pendingId, R.string.tasks_awaiting_review);
                View expiredCard = body.findViewWithTag("task:" + expiredId);
                assertNull(expiredCard.findViewWithTag("task_late:" + expiredId));
                TextView expiredPill = assertStandardStatusPill(expiredCard, "task_preview_status:" + expiredId);
                assertEquals(context.getString(R.string.tasks_timed_out), expiredPill.getText().toString());
                String doneId = occurrenceId(done);
                View doneCard = body.findViewWithTag("task:" + doneId);
                TextView donePill = assertStandardStatusPill(doneCard, "task_preview_status:" + doneId);
                assertEquals(context.getString(R.string.tasks_done), donePill.getText().toString());
            });
            openTask(page, expired);
            onView(withTagValue(is("request:" + expiredId))).check(doesNotExist());
            onView(withTagValue(is("outside:" + expiredId))).check(doesNotExist());
            androidx.test.espresso.Espresso.pressBack();
            assertSelectedDay(page, yesterday);
            if (!today.equals(monday)) previousWeek(page, monday.minusDays(1));
            page.onActivity(activity -> assertWeekHeader(activity, monday.minusDays(1)));
            tapWeekControl(page, "tasks_next_week", monday);
            previousWeek(page, monday.minusDays(1));
            previousWeek(page, oldDate);
            awaitTag(page, "task:" + olderId);
            onView(withTagValue(is("task:" + pendingId))).check(doesNotExist());
            tap("tasks_jump_today");
            assertSelectedDay(page, today);
            tap(day);
            assertSelectedDay(page, alternate);
            awaitTag(page, "task_open:" + task.occurrenceId(alternate));
            page.recreate();
            awaitTag(page, day);
            onView(withTagValue(is(day))).check(matches(androidx.test.espresso.matcher.ViewMatchers.isSelected()));
            awaitTag(page, "task_open:" + task.occurrenceId(alternate));
            page.onActivity(activity -> {
                View week = activity.findViewById(R.id.role_page_body).findViewWithTag("tasks_week");
                assertTrue(week.getBackground() instanceof android.graphics.drawable.GradientDrawable);
                var fill = ((android.graphics.drawable.GradientDrawable) week.getBackground()).getColor();
                assertNotNull("The existing card has a solid theme fill", fill);
                assertEquals(activity.getColor(R.color.surface_card), fill.getDefaultColor());
            });
        }
    }

    private void previousWeek(ActivityScenario<TasksActivity> page, LocalDate selected) throws Exception {
        tapWeekControl(page, "tasks_previous_week", selected);
    }

    private void tapWeekControl(ActivityScenario<TasksActivity> page, String tag, LocalDate selected) throws Exception {
        // The same arrow tag is shared across weeks. Confirm each tap before using the next arrow.
        var target = onView(withTagValue(is(tag)));
        target.perform(NativeUiActions.revealAboveNavigation());
        target.check((view, missing) -> {
            if (missing != null) throw missing;
            assertTrue("Only the arrow graphic is mirrored", view.getMatrix().isIdentity());
            android.graphics.Rect visible = new android.graphics.Rect();
            assertTrue("The rendered arrow has a visible center", view.getLocalVisibleRect(visible)
                    && visible.contains(view.getWidth() / 2, view.getHeight() / 2));
        }).perform(click());
        assertSelectedDay(page, selected);
    }

    private void assertWeekHeader(TasksActivity activity, LocalDate date) {
        View week = activity.findViewById(R.id.role_page_body).findViewWithTag("tasks_week");
        assertNotNull(week);
        ViewGroup heading = week.findViewWithTag("tasks_selected_day");
        TextView selectedDate = week.findViewWithTag("tasks_selected_date");
        View controls = week.findViewWithTag("tasks_week_navigation");
        View previous = week.findViewWithTag("tasks_previous_week");
        TextView today = week.findViewWithTag("tasks_jump_today");
        View next = week.findViewWithTag("tasks_next_week");
        View selected = week.findViewWithTag("tasks_date:" + date);
        assertNotNull(heading);
        assertNotNull(selectedDate);
        assertNotNull(controls);
        assertNotNull(previous);
        assertNotNull(today);
        assertNotNull(next);
        assertNotNull(selected);
        TextView caption = (TextView) heading.getChildAt(0);
        assertEquals(activity.getString(R.string.tasks_selected_day), caption.getText().toString());
        assertEquals(activity.getString(R.string.tasks_today), today.getText().toString());
        Locale locale = activity.getResources().getConfiguration().getLocales().get(0);
        assertEquals(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale).format(date),
                selectedDate.getText().toString());
        assertSame(heading, selectedDate.getParent());
        assertTrue(caption.getBottom() <= selectedDate.getTop());
        assertSame(controls, previous.getParent());
        assertSame(controls, today.getParent());
        assertSame(controls, next.getParent());

        Rect previousBounds = boundsIn(week, previous);
        Rect todayBounds = boundsIn(week, today);
        Rect nextBounds = boundsIn(week, next);
        assertEquals(previousBounds.centerY(), todayBounds.centerY(), 1);
        assertEquals(nextBounds.centerY(), todayBounds.centerY(), 1);
        assertTrue(boundsIn(week, heading).bottom <= todayBounds.top);
        assertTrue(Math.max(previousBounds.bottom, Math.max(todayBounds.bottom, nextBounds.bottom))
                <= boundsIn(week, selected).top);
        if (week.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) {
            assertTrue(nextBounds.right <= todayBounds.left && todayBounds.right <= previousBounds.left);
        } else {
            assertTrue(previousBounds.right <= todayBounds.left && todayBounds.right <= nextBounds.left);
        }
    }

    private static Rect boundsIn(View ancestor, View descendant) {
        Rect bounds = new Rect(0, 0, descendant.getWidth(), descendant.getHeight());
        ((ViewGroup) ancestor).offsetDescendantRectToMyCoords(descendant, bounds);
        return bounds;
    }

    private void assertSelectedDay(ActivityScenario<TasksActivity> page, LocalDate date) throws Exception {
        String tag = "tasks_date:" + date;
        awaitTag(page, tag);
        onView(withTagValue(is(tag))).check(matches(androidx.test.espresso.matcher.ViewMatchers.isSelected()));
    }

    private TaskDefinition datedLateFixture(ZoneId zone, LocalDate date, String suffix, boolean recurring, boolean submit)
            throws Exception {
        TaskDefinition task = new TaskDefinition(UUID.randomUUID().toString(), titlePrefix + suffix,
                "Synthetic dated task", date.atTime(8, 0), zone, 60_000L,
                recurring ? EnumSet.of(date.getDayOfWeek()) : Set.of(), false, false, null, 0, 0, false, true);
        assertTrue(store.append(scope, new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.CREATE,
                null, task.start(date).toEpochMilli() - 60_000L, "", "", List.of(), task), true, false));
        long due = task.end(date).toEpochMilli();
        assertTrue(store.append(scope, historyAction(task, TaskAction.Kind.TIMEOUT, due, ""), false, false));
        if (submit) assertTrue(store.append(scope, historyAction(task, TaskAction.Kind.SUBMIT, due + 60_000L, ""), false, false));
        return task;
    }

    private void assertInlinePills(View card, String lateTag, String statusTag, int statusText) {
        TextView late = assertStandardStatusPill(card, lateTag);
        TextView status = assertStandardStatusPill(card, statusTag);
        assertEquals(context.getString(R.string.tasks_late), late.getText().toString());
        assertEquals(context.getString(statusText), status.getText().toString());
        ViewGroup group = (ViewGroup) late.getParent();
        assertSame(group, status.getParent());
        assertTrue(group.indexOfChild(late) < group.indexOfChild(status));
        assertTrue(late.getTop() < status.getBottom() && status.getTop() < late.getBottom());
    }

    private TextView assertStandardStatusPill(View row, String tag) {
        assertNotNull(row);
        TextView pill = row.findViewWithTag(tag);
        assertNotNull(pill);
        assertEquals(context.getColor(R.color.accent_text), pill.getCurrentTextColor());
        assertPillSurface(pill, R.color.surface_card_raised);
        return pill;
    }

    private void assertRewardPill(View row, String id, int amount, boolean available) {
        assertNotNull(row);
        TextView pill = row.findViewWithTag("task_points:" + id);
        assertNotNull(pill);
        assertEquals(context.getResources().getQuantityString(R.plurals.tasks_points_short, amount, amount),
                pill.getText().toString());
        assertNotNull(pill.getCompoundDrawablesRelative()[0]);
        assertEquals(context.getColor(available ? R.color.accent_text : R.color.tasks_reward_unavailable_text),
                pill.getCurrentTextColor());
        assertPillSurface(pill, available ? R.color.surface_card_raised : R.color.tasks_reward_unavailable_surface);
    }

    private void assertPillSurface(TextView pill, int expected) {
        var fill = pill.getBackgroundTintList();
        if (fill == null) {
            assertTrue(pill.getBackground() instanceof GradientDrawable);
            fill = ((GradientDrawable) pill.getBackground()).getColor();
        }
        assertNotNull(fill);
        assertEquals(context.getColor(expected), fill.getDefaultColor());
    }

    @Test public void proofDraftKeepsItsObservedDateAcrossOneTimeReschedule() throws Exception {
        TaskDefinition task = seed("proof before reschedule", false);
        TaskEngine.Occurrence original = row(task);
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<TasksActivity> page = launch()) {
            openTask(page, task);
            tap("request:" + original.id);
            String proof = "Synthetic proof for the original task window";
            edit("tasks_text", proof);

            var moved = new TaskDefinition(task.id, task.title, task.text, original.date.plusDays(2)
                    .atTime(task.firstStart.toLocalTime()), task.zone, task.durationMillis, Set.of(),
                    task.allowRefusal, task.failureTribute, task.attachment, task.pointsReward, task.pointsRefusalCost,
                    task.autoApprove);
            store.append(scope, new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.REVISE,
                    original.date, System.currentTimeMillis(), "", "", List.of(), moved, original.revisionId), true, false);
            assertEquals(TaskEngine.Status.SCHEDULED, row(task).status);

            page.recreate();
            awaitTag(page, "tasks_send");
            onView(withTagValue(is("tasks_text"))).check(matches(withText(proof)));
            tap("tasks_send");
            await(() -> row(task).status == TaskEngine.Status.PENDING);
            TaskEngine.Occurrence submitted = row(task);
            assertEquals(original.id, submitted.id);
            assertEquals(original.date, submitted.date);
            assertEquals(original.date, submitted.submission.date);
            assertEquals(proof, submitted.submission.text);
        }
    }

    @Test public void domCancellationRequiresConfirmationRetainsAuditAndStopsPendingEffects() throws Exception {
        TaskDefinition task = seed("cancel recurring", true);
        ControllerPinManager.enterSubMode();
        repository.act(task.id, task.firstStart.toLocalDate(), TaskAction.Kind.OUTSIDE, "", List.of(), "");
        ControllerWorkspaceTestFixture.selectDom();
        try (ActivityScenario<TasksActivity> page = launch()) {
            openTask(page, task); String tag = "cancel_task:" + occurrenceId(task);
            awaitTag(page, tag); tap(tag);
            onView(withText(R.string.tasks_keep_task)).perform(click());
            assertEquals(TaskEngine.Status.PENDING, row(task).status);
            tap(tag); onView(withText(R.string.tasks_cancel_series)).perform(click());
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(android.R.id.button1)).perform(click());
            await(() -> row(task).status == TaskEngine.Status.CANCELLED);
            assertTrue(store.load(scope).seriesCancelled(task.id));
            assertFalse(row(task).failed()); assertNull(row(task).submission);
            int before = store.load(scope).json().getJSONArray("actions").length();
            repository.cancel(task.id, task.firstStart.toLocalDate(), true);
            assertEquals(before, store.load(scope).json().getJSONArray("actions").length());
            try (TaskStore reopened = new TaskStore(context)) {
                assertTrue(reopened.load(scope).seriesCancelled(task.id));
                assertEquals(TaskEngine.Status.CANCELLED, reopened.load(scope)
                        .occurrence(task.id, task.firstStart.toLocalDate().plusDays(7), System.currentTimeMillis()).status);
            }
            try (Cursor pending = store.getReadableDatabase().rawQuery(
                    "SELECT COUNT(*) FROM effects WHERE scope=? AND done=0", new String[]{scope})) {
                assertTrue(pending.moveToFirst()); assertEquals(0, pending.getInt(0));
            }
            for (StatusBarNotification notification : context.getSystemService(NotificationManager.class).getActiveNotifications())
                assertFalse(notification.getTag() != null && notification.getTag().startsWith("tasks:" + scope + ":"));
            ControllerPinManager.enterSubMode();
            assertThrows(SecurityException.class, () -> repository.cancel(task.id, task.firstStart.toLocalDate(), true));
        }
    }

    @Test public void domCanArchiveOnlyOneOccurrenceAndArchiveWhileTasksAreDisabled() throws Exception {
        TaskDefinition task = seed("cancel once", true);
        try (ActivityScenario<TasksActivity> page = launch()) {
            openTask(page, task); String tag = "cancel_task:" + occurrenceId(task);
            awaitTag(page, tag); tap(tag);
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(android.R.id.button1)).perform(click());
            await(() -> row(task).status == TaskEngine.Status.CANCELLED);
            assertFalse(store.load(scope).seriesCancelled(task.id));
            assertEquals(TaskEngine.Status.SCHEDULED, store.load(scope).occurrence(task.id,
                    task.firstStart.toLocalDate().plusDays(1), System.currentTimeMillis()).status);
            context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", false).commit();
            repository.cancel(task.id, task.firstStart.toLocalDate().plusDays(1), false);
            assertEquals(TaskEngine.Status.CANCELLED, store.load(scope).occurrence(task.id,
                    task.firstStart.toLocalDate().plusDays(1), System.currentTimeMillis()).status);
        }
    }

    private void capture(String name) throws Exception {
        instrumentation.waitForIdleSync();
        java.util.concurrent.CountDownLatch frame = new java.util.concurrent.CountDownLatch(1);
        instrumentation.runOnMainSync(() -> {
            for (Activity activity : androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
                    .getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED))
                activity.getWindow().getDecorView().postOnAnimation(() ->
                        activity.getWindow().getDecorView().postOnAnimation(frame::countDown));
        });
        assertTrue(frame.await(5, java.util.concurrent.TimeUnit.SECONDS));
        android.graphics.Bitmap pixels = instrumentation.getUiAutomation().takeScreenshot();
        assertNotNull(pixels);
        File folder = new File(context.getExternalFilesDir(null), "tasks-ui");
        assertTrue(folder.isDirectory() || folder.mkdirs());
        try (java.io.FileOutputStream stream = new java.io.FileOutputStream(new File(folder, name + ".png"))) {
            assertTrue(pixels.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream));
        } finally { pixels.recycle(); }
    }

    private ActivityScenario<TasksActivity> launch() {
        // No target extra exercises the incoming/local route's explicit LOCAL default.
        return ActivityScenario.launch(new Intent(context, TasksActivity.class));
    }

    private TaskDefinition seed(String suffix, boolean recurring) throws Exception {
        return seed(suffix, recurring, null);
    }

    private TaskDefinition seed(String suffix, boolean recurring, TaskAttachment attachment) throws Exception {
        LocalDateTime start = LocalDateTime.now().minusMinutes(2).withSecond(0).withNano(0);
        TaskDefinition task = new TaskDefinition(UUID.randomUUID().toString(), titlePrefix + suffix,
                "Synthetic task instructions", start, ZoneId.systemDefault(), 86_400_000L,
                recurring ? EnumSet.allOf(DayOfWeek.class) : Set.of(), true, false, attachment);
        store.append(scope, new TaskAction(UUID.randomUUID().toString(), task.id, TaskAction.Kind.CREATE,
                null, System.currentTimeMillis(), "", "", List.of(), task), true, false);
        return task;
    }

    private String occurrenceId(TaskDefinition task) { return task.occurrenceId(task.firstStart.toLocalDate()); }
    private TaskEngine.Occurrence row(TaskDefinition task) throws Exception {
        return store.load(scope).occurrence(task.id, task.firstStart.toLocalDate(), System.currentTimeMillis());
    }
    private void assertSubmissionVerdict(ActivityScenario<TasksActivity> page, String occurrence,
            String submission, int verdict) throws Exception {
        String tag = "task_submission_verdict:" + submission;
        awaitTag(page, tag);
        page.onActivity(activity -> {
            View root = activity.findViewById(android.R.id.content);
            View detail = root.findViewWithTag("task_detail:" + occurrence);
            View completion = root.findViewWithTag("task_submission:" + occurrence);
            View badge = root.findViewWithTag(tag);
            assertNotNull(detail); assertNotNull(completion); assertNotNull(badge);
            assertSame(completion, badge.getParent().getParent());
            assertNotNull(completion.findViewWithTag("task_completion_time:" + occurrence));
            assertNull(detail.findViewWithTag("task_completion_time:" + occurrence));
            assertEquals(activity.getString(verdict), ((android.widget.TextView) badge).getText().toString());
            assertFalse(containsText(detail, activity.getString(verdict)));
        });
    }

    private void switchRole(ActivityScenario<TasksActivity> page, boolean dom) {
        page.moveToState(Lifecycle.State.CREATED);
        if (dom) ControllerWorkspaceTestFixture.selectDom(); else ControllerPinManager.enterSubMode();
        page.moveToState(Lifecycle.State.RESUMED);
    }
    private void tap(String tag) {
        var target = onView(withTagValue(is(tag)));
        boolean save = tag.equals("tasks_save") || tag.equals("tasks_save_edit");
        AtomicBoolean stickySave = new AtomicBoolean();
        if (save) target.check((view, missing) -> {
            if (missing != null) throw missing;
            for (var parent = view.getParent(); parent instanceof View; parent = parent.getParent())
                if ("tasks_save_footer".equals(((View) parent).getTag())) stickySave.set(true);
        });
        if (stickySave.get()) target.check(matches(isDisplayed())).perform(click());
        else target.perform(NativeUiActions.revealAboveNavigation(), click());
        instrumentation.waitForIdleSync();
    }

    private void assertAuthorFooterAboveNavigation(ActivityScenario<TasksActivity> page) throws Exception {
        await(() -> {
            AtomicBoolean separated = new AtomicBoolean();
            page.onActivity(activity -> {
                View save = activity.findViewById(android.R.id.content).findViewWithTag("tasks_save");
                View navigation = activity.findViewById(R.id.bottom_navigation);
                android.graphics.Rect saveBounds = new android.graphics.Rect();
                android.graphics.Rect navigationBounds = new android.graphics.Rect();
                separated.set(save != null && save.isShown() && save.getGlobalVisibleRect(saveBounds)
                        && navigation.isShown() && navigation.getGlobalVisibleRect(navigationBounds)
                        && saveBounds.bottom <= navigationBounds.top);
            });
            return separated.get();
        });
    }

    private void selectCustomWeekdays() {
        tap("tasks_frequency");
        onData(is(context.getString(R.string.tasks_selected_days))).perform(click());
        instrumentation.waitForIdleSync();
    }
    private void edit(String tag, String text) {
        onView(withTagValue(is(tag))).perform(NativeUiActions.revealAboveNavigation(), click(), replaceText(text), closeSoftKeyboard());
    }
    private void awaitTag(ActivityScenario<? extends Activity> page, String tag) throws Exception {
        await(() -> {
            AtomicBoolean present = new AtomicBoolean();
            page.onActivity(activity -> {
                View target = activity.findViewById(android.R.id.content).findViewWithTag(tag);
                present.set(target != null && target.isEnabled());
            });
            return present.get();
        });
        instrumentation.waitForIdleSync();
    }
    private File taskMediaRoot() throws Exception {
        // Android's /data/user/0 and /data/data aliases identify the same app-private directory.
        File root = new File(context.getFilesDir().getCanonicalFile(), "tasks-media/" + scope);
        assertFalse(Files.isSymbolicLink(root.toPath()));
        return root;
    }

    private boolean mediaRefused(ActivityScenario<TaskMediaActivity> page) {
        if (page.getState() == Lifecycle.State.DESTROYED) return true;
        AtomicBoolean result = new AtomicBoolean();
        try {
            page.onActivity(activity -> {
                View root = activity.findViewById(R.id.role_page_body);
                assertNull(root.findViewWithTag("task_media_image"));
                assertNull(root.findViewWithTag("task_media_player"));
                result.set(containsText(root, context.getString(R.string.tasks_media_unavailable)));
            });
        } catch (IllegalStateException race) {
            if (page.getState() == Lifecycle.State.DESTROYED) return true;
            throw race;
        }
        return result.get();
    }
    private static boolean containsText(View view, String text) {
        if (view == null) return false;
        if (view instanceof android.widget.TextView && text.contentEquals(((android.widget.TextView) view).getText())) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) if (containsText(group.getChildAt(i), text)) return true;
        }
        return false;
    }
    private interface Condition { boolean ready() throws Exception; }
    private static void await(Condition condition) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 10_000;
        while (!condition.ready()) {
            if (SystemClock.uptimeMillis() >= deadline) throw new AssertionError("Tasks UI did not reach the expected state");
            SystemClock.sleep(40);
        }
    }
}
