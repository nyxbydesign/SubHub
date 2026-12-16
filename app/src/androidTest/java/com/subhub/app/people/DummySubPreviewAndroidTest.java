package com.subhub.app.people;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.closeSoftKeyboard;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withContentDescription;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static com.subhub.app.NativeUiActions.revealAboveNavigation;
import static org.hamcrest.Matchers.startsWith;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.*;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import androidx.test.uiautomator.UiDevice;
import com.subhub.app.OwnedUiIntegrationFixture;
import com.subhub.app.R;
import com.subhub.app.SummaryCounterLayoutWitness;
import com.subhub.app.appmode.AppTimerManager;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.onboarding.OnboardingState;
import com.subhub.app.points.PointsActivity;
import com.subhub.app.points.PointsRepository;
import com.subhub.app.remote.DummyPreviewEndpointFixture;
import com.subhub.app.remote.GagContractFields;
import com.subhub.app.remote.PairingActivity;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteUi;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import com.subhub.app.tasks.TaskDefinition;
import com.subhub.app.tasks.TaskEngine;
import com.subhub.app.tasks.TaskRepository;
import com.subhub.app.tasks.TasksActivity;
import com.subhub.app.util.PrimaryHeader;
import com.subhub.app.util.StateToggle;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.json.JSONObject;
import org.junit.*;
import org.junit.rules.TestName;

/** Real Activity navigation and input, with a private offline peer endpoint, never a dummy authority. */
public final class DummySubPreviewAndroidTest {
    @Rule public final OwnedUiIntegrationFixture integration = new OwnedUiIntegrationFixture(false);
    @Rule public final UiAutomationStateRule automation = new UiAutomationStateRule();
    @Rule public final TestName testName = new TestName();
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private final Map<String, Map<String, ?>> saved = new LinkedHashMap<>();
    private DummyPreviewEndpointFixture endpoint;
    private InternalSubUiFixture internalFixture;
    private com.subhub.app.stats.DummyPreviewHistoryWitness history;
    private int previewTransportBaseline = -1;
    private Object journalLock, originalJournalState;
    private Map<String, Object> journalStates;
    private String journalIdentity;
    private boolean journalWasPresent, journalIsolated;
    private boolean originalDom;
    private static final String[] STORES = {"subhub_dummy_preview", "subhub_profile_names",
            SettingsRepository.PREFERENCES_NAME, SubFeaturePolicy.STORE, "subhub_relationship_presentation",
            "subhub_service_duration_ui", "profile_configuration_identity", "subhub_extra_time_v1",
            "subhub_controller_auth", "subhub_peer_transport", "subhub_foreground_presence",
            com.subhub.app.penance.PenanceManager.PREFS_NAME};

    @Before public void prepare() throws Exception {
        originalDom = ControllerPinManager.isDomModeActive();
        for (String store : preferenceStores()) saved.put(store, new LinkedHashMap<>(context.getSharedPreferences(store, 0).getAll()));
        isolateJournalCache();
        assertFalse("Use an idle, owned UI guest", LocalSessionControls.isActive(context));
        assertTrue(context.getSharedPreferences("subhub_dummy_preview", 0).edit().clear().commit());
        assertTrue(ControllerWorkspaceTestFixture.setPin(context, "2468"));
        assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(context, "2468"));
        assertTrue("Fixture role transition must respect the controller guard", DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.BOTH));
        OnboardingState.complete(context);
        String sessionHistory = "";
        if ("signedInternalStatisticsRouteUsesOnlyInternalSourceAcrossRecreation".equals(testName.getMethodName())) {
            long start = System.currentTimeMillis() - 600_000;
            StringJoiner retained = new StringJoiner(";");
            String zone = java.time.ZoneId.systemDefault().getId();
            for (int i = 0; i < 5; i++) {
                String identity = new UUID(0, i + 1).toString();
                retained.add("3," + (start + i * 60_000) + ",30," + (i + 1)
                        + ",0,0,0,0,0,0,0," + identity + "," + zone);
            }
            sessionHistory = retained.toString();
        }
        internalFixture = new InternalSubUiFixture(context, sessionHistory);
        endpoint = new DummyPreviewEndpointFixture(context);
        history = new com.subhub.app.stats.DummyPreviewHistoryWitness(context);
        instrumentation.waitForIdleSync();
    }
    @After public void restore() throws Exception {
        OwnedFixtureCleanup cleanup=new OwnedFixtureCleanup();
        cleanup.attempt(integration::drainReaders);
        closeOwnedFixtures(cleanup,endpoint,internalFixture);
        for(String store:preferenceStores())cleanup.attempt(()->SharedPreferenceTestRestore.restore(
                context.getSharedPreferences(store,0),saved.containsKey(store)?saved.get(store):Collections.emptyMap()));
        cleanup.attempt(this::restoreJournalCache);
        cleanup.attempt(()->{if(originalDom)ControllerWorkspaceTestFixture.selectDom();else ControllerPinManager.enterSubMode();});
        cleanup.finish();
    }
    private static void closeOwnedFixtures(OwnedFixtureCleanup cleanup,AutoCloseable endpoint,AutoCloseable internal) {
        cleanup.attempt(()->{if(endpoint!=null)endpoint.close();});
        cleanup.attempt(()->{if(internal!=null)internal.close();});
    }
    @SuppressWarnings("unchecked") private void isolateJournalCache() throws Exception {
        Class<?> owner = com.subhub.app.relationships.RelationshipPanel.class;
        java.lang.reflect.Field lock = owner.getDeclaredField("JOURNAL_LOCK"); lock.setAccessible(true);
        java.lang.reflect.Field states = owner.getDeclaredField("JOURNAL_STATES"); states.setAccessible(true);
        journalLock = lock.get(null); journalStates = (Map<String, Object>) states.get(null);
        journalIdentity = context.getApplicationInfo().dataDir + "/subhub_relationship_presentation";
        synchronized (journalLock) {
            journalWasPresent = journalStates.containsKey(journalIdentity);
            originalJournalState = journalStates.remove(journalIdentity);
            journalIsolated = true;
        }
    }
    private void restoreJournalCache() {
        if (!journalIsolated) return;
        synchronized (journalLock) {
            // Reinstate the retained object, never mutate its fields or clear another journal's cache.
            if (journalWasPresent) journalStates.put(journalIdentity, originalJournalState);
            else journalStates.remove(journalIdentity);
            journalIsolated = false;
            assertEquals("Restore the journal cache's original presence", journalWasPresent, journalStates.containsKey(journalIdentity));
            assertSame("Restore the exact original journal state", originalJournalState, journalStates.get(journalIdentity));
        }
    }

    @Test public void directConnectionFiveSecondHoldAddsAndRemovesWithoutOpeningPreview() throws Exception {
        try (ActivityScenario<PeopleActivity> scenario = ActivityScenario.launch(PeopleActivity.class)) {
            AtomicReference<PeopleActivity> host = new AtomicReference<>(); scenario.onActivity(host::set);
            Instrumentation.ActivityMonitor previews = instrumentation.addMonitor(PersonActivity.class.getName(), null, false);
            try {
                for (boolean expected : new boolean[]{true, false}) {
                    PairingActivity pairing = openConnection(host.get());
                    Map<String, List<String>> rows = endpoint.snapshot(); history.capture(); Map<String, Map<String, ?>> before = realPreferences();
                    Rect back = backBounds(pairing); long down = pointer(MotionEvent.ACTION_DOWN, 0, back.centerX(), back.centerY());
                    try {
                        SystemClock.sleep(4700);
                        assertEquals("A platform long click must not toggle the five-second gesture", !expected, DummySubPreview.isEnabled(context));
                        await(() -> pairing.isFinishing() || pairing.isDestroyed());
                        assertTrue("The hold must last five full seconds", SystemClock.uptimeMillis() - down >= 5000);
                    } finally { pointer(MotionEvent.ACTION_UP, down, back.centerX(), back.centerY()); }
                    await(() -> resumed(host.get()));
                    assertEquals(expected, DummySubPreview.isEnabled(context));
                    await(() -> (tagged(host.get(), "person:dummy_sub_preview") != null) == expected);
                    assertEquals("Holding Back must not open preview", 0, previews.getHits());
                    assertStateAfterNormalRosterReturn(before, rows);
                    scenario.recreate(); scenario.onActivity(host::set); await(() -> resumed(host.get()));
                    assertEquals(expected, DummySubPreview.isEnabled(context));
                    await(() -> (tagged(host.get(), "person:dummy_sub_preview") != null) == expected);
                }
                assertEquals("Dummy Sub added", context.getString(com.subhub.app.R.string.dummy_sub_added));
                assertEquals("Dummy Sub removed", context.getString(com.subhub.app.R.string.dummy_sub_removed));
            } finally { instrumentation.removeMonitor(previews); }
        }
    }

    @Test public void cancelledAndUnscopedBackGesturesNeverToggle() throws Exception {
        try (ActivityScenario<PeopleActivity> scenario = ActivityScenario.launch(PeopleActivity.class)) {
            AtomicReference<PeopleActivity> host = new AtomicReference<>(); scenario.onActivity(host::set);
            PairingActivity pairing = openConnection(host.get()); Rect back = backBounds(pairing);
            long down = pointer(MotionEvent.ACTION_DOWN, 0, back.centerX(), back.centerY());
            SystemClock.sleep(1000); pointer(MotionEvent.ACTION_CANCEL, down, back.centerX(), back.centerY());
            SystemClock.sleep(4200); assertFalse(DummySubPreview.isEnabled(context)); assertFalse(pairing.isFinishing());
            down = pointer(MotionEvent.ACTION_DOWN, 0, back.centerX(), back.centerY());
            pointer(MotionEvent.ACTION_MOVE, down, back.right + 100, back.bottom + 100);
            SystemClock.sleep(5200); pointer(MotionEvent.ACTION_UP, down, back.right + 100, back.bottom + 100);
            assertFalse(DummySubPreview.isEnabled(context)); assertFalse(pairing.isFinishing());
            // A real competing window must cancel the pending hold even when the pointer remains down.
            down = pointer(MotionEvent.ACTION_DOWN, 0, back.centerX(), back.centerY());
            AtomicReference<android.app.AlertDialog> dialog = new AtomicReference<>();
            instrumentation.runOnMainSync(() -> dialog.set(new android.app.AlertDialog.Builder(pairing)
                    .setMessage("Owned focus-loss witness").setPositiveButton(android.R.string.ok, null).show()));
            await(() -> !pairing.hasWindowFocus());
            try { SystemClock.sleep(5200); assertFalse(DummySubPreview.isEnabled(context)); }
            finally {
                pointer(MotionEvent.ACTION_CANCEL, down, back.centerX(), back.centerY());
                instrumentation.runOnMainSync(() -> dialog.get().dismiss());
            }
            await(() -> resumed(pairing));
            // Short Back retains the actual production click listener and returns to its host.
            down = pointer(MotionEvent.ACTION_DOWN, 0, back.centerX(), back.centerY());
            pointer(MotionEvent.ACTION_UP, down, back.centerX(), back.centerY());
            await(() -> resumed(host.get())); assertFalse(DummySubPreview.isEnabled(context));
        }
        // An asDom extra alone is not the internal, calling-Activity-verified invitation route.
        try (ActivityScenario<PairingActivity> scenario = ActivityScenario.launch(new Intent(context, PairingActivity.class)
                .putExtra("asDom", true).putExtra("com.subhub.app.remote.DIRECT_INVITATION", true))) {
            AtomicReference<PairingActivity> page = new AtomicReference<>(); scenario.onActivity(page::set);
            Rect back = backBounds(page.get()); long down = pointer(MotionEvent.ACTION_DOWN, 0, back.centerX(), back.centerY());
            SystemClock.sleep(5200); pointer(MotionEvent.ACTION_UP, down, back.centerX(), back.centerY());
            assertFalse(DummySubPreview.isEnabled(context));
        }
    }

    @Test public void rosterPreviewBrowsesEverySectionWithoutRealStateMutation() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Map<String, Integer> allowances = Map.of("com.android.chrome", 15, "com.android.settings", 40);
        var data = internalFixture.data;
        var base = data.acknowledged();
        var draft = data.configuration.edit(base);
        var limits = draft.preferences(SettingsRepository.PREFERENCES_NAME).edit()
                .putStringSet("app_included_packages_v1", allowances.keySet())
                .putBoolean("app_timer_per_app_enabled", true);
        for (Map.Entry<String, Integer> allowance : allowances.entrySet()) {
            context.getPackageManager().getApplicationInfo(allowance.getKey(), 0);
            limits.putInt(com.subhub.app.internal.InternalConfigurationStore.ALLOWANCE_PREFIX + allowance.getKey(),
                    allowance.getValue());
        }
        limits.apply();
        var prepared = data.configuration.prepare(draft);
        data.ownerData().submitEditor(base.generation, ControllerPinManager.domWorkspaceRevision(),
                access -> data.configuration.flushPrepared(prepared)).get(10, java.util.concurrent.TimeUnit.SECONDS);
        try (ActivityScenario<PeopleActivity> scenario = ActivityScenario.launch(PeopleActivity.class)) {
            AtomicReference<PeopleActivity> host = new AtomicReference<>(); scenario.onActivity(host::set);
            await(() -> tagged(host.get(), "person:dummy_sub_preview") != null);
            Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(PersonActivity.class.getName(), null, false);
            try {
                tapTag("person:dummy_sub_preview");
                PersonActivity profile = (PersonActivity) instrumentation.waitForMonitorWithTimeout(monitor, 5000);
                assertNotNull(profile); await(() -> resumed(profile));
                Map<String, Map<String, ?>> before = realPreferences(); Map<String, List<String>> rows = endpoint.snapshot(); history.capture();
                previewTransportBaseline = endpoint.transportCalls();
                assertTrue(DummySubPreview.isAllowed(profile));
                assertNotNull(tagged(profile, "person_identity"));
                assertEquals("Dummy Sub", ((android.widget.TextView) tagged(profile, "person_name")).getText().toString());
                assertTrue("Internal Tasks has an explicit owned route", tagged(profile, "person_tab:tasks").isClickable());
                instrumentation.runOnMainSync(() -> {
                    assertScopedControls(profile.findViewById(android.R.id.content));
                    android.widget.TextView start = profile.findViewById(com.subhub.app.R.id.person_session_action);
                    assertEquals(context.getString(com.subhub.app.R.string.role_start_session), start.getText().toString());
                    assertNull(tagged(profile, "person_duration"));
                });
                capture(profile, "dummy-preview-profile");
                tapTag("person_tab:connection");
                assertScopedControls(profile.findViewById(android.R.id.content));
                nativeBack(profile); await(() -> tagged(profile, "person_tab:contracts") != null);
                tapTag("person_tab:contracts");
                await(() -> tagged(profile, "person_section:atmosphere") != null);
                assertNull(tagged(profile, "person_allowed_features"));
                assertNull(tagged(profile, "person_contract_scope"));
                assertNotNull(tagged(profile, "person_contract_features"));
                assertNull(tagged(profile, "person_duration"));
                instrumentation.runOnMainSync(() -> {
                    assertTrue(tagged(profile, "person_section:atmosphere").isClickable());
                    assertNull(tagged(profile, "atmosphere_panel:subliminal"));
                    View features = tagged(profile, "person_contract_features");
                    assertFalse(hasText(features, context.getString(com.subhub.app.R.string.role_changes_pending)));
                    assertNull(tagged(profile, "person_apps"));
                });
                for (String section : new String[]{"censor", "limits", "wallet", "atmosphere"}) {
                    Class<? extends Activity> expected = PersonRoutes.sectionActivity(section);
                    Instrumentation.ActivityMonitor pageMonitor = instrumentation.addMonitor(expected.getName(), null, false);
                    try {
                        openContractEditor(profile, section);
                        Activity page = instrumentation.waitForMonitorWithTimeout(pageMonitor, 5000);
                        assertNotNull("Native section did not open: " + section, page);
                        assertEquals(expected, page.getClass()); await(() -> resumed(page));
                        assertNativeSection(page, section);
                        if ("censor".equals(section)) browseCensorDetails(page);
                        if ("atmosphere".equals(section)) browseAtmosphere(page);
                        else exerciseNativeInput(page);
                        if ("limits".equals(section)) {
                            instrumentation.runOnMainSync(() -> allowances.forEach((app, minutes) ->
                                    assertEquals(minutes.toString(), ((EditText) tagged(page, "limit:" + app)).getText().toString())));
                            onView(tag("limit:com.android.chrome")).perform(com.subhub.app.NativeUiActions.revealAboveNavigation());
                        }
                        capture(page, "dummy-preview-" + section);
                        assertRealState(before, rows);
                        nativeBack(page); await(() -> resumed(profile));
                    } finally { instrumentation.removeMonitor(pageMonitor); }
                }
                assertRealState(before, rows); // Full comparison before leaving the preview boundary.
                nativeBack(profile); await(() -> resumed(host.get()));
                assertStateAfterNormalRosterReturn(before, rows);
            } finally { instrumentation.removeMonitor(monitor); }
        }
    }

    @Test public void previewRecreationAndRoleLossStayGuarded() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Intent route = authorizedProfileIntent();
        Map<String, Map<String, ?>> before = realPreferences(); Map<String, List<String>> rows = endpoint.snapshot(); history.capture(true);
        previewTransportBaseline = endpoint.transportCalls();
        // Take the worker witness only after the owned roster has finished and drained.
        instrumentation.waitForIdleSync(); long work = endpoint.completedEndpointWork();
        try (ActivityScenario<PersonActivity> scenario = ActivityScenario.launch(route)) {
            AtomicReference<PersonActivity> host = new AtomicReference<>(); scenario.onActivity(host::set);
            await(() -> resumed(host.get()) && tagged(host.get(), "person_tab:contracts") != null);
            tapTag("person_tab:contracts");
            scenario.recreate(); scenario.onActivity(host::set); await(() -> resumed(host.get()));
            await(() -> tagged(host.get(), "person_contract_features") != null);
            assertNull(tagged(host.get(), "person_contract_scope"));
            await(() -> tagged(host.get(), "person_section:atmosphere") != null);
            scenario.onActivity(activity -> assertNull(tagged(activity, "atmosphere_panel:subliminal")));
            nativeBack(host.get()); await(() -> tagged(host.get(), "person_tab:contracts") != null);
            assertEquals("A preview profile must not submit any application endpoint work", work, endpoint.completedEndpointWork());
            ControllerPinManager.enterSubMode(); await(() -> host.get().isFinishing() || host.get().isDestroyed());
            assertFalse(DummySubPreview.isEnabled(context));
            assertTrue("Role loss hides rather than deletes owned data", internalFixture.data.store.read().visible);
        }
        assertRejected(route);
        ControllerWorkspaceTestFixture.selectDom(); assertRejected(route); // A new role revision cannot revive an old route.
        assertFalse(DummySubPreview.toggle(context)); assertRejected(route);
        assertTrue(DummySubPreview.toggle(context)); assertRejected(route); // Nor can toggling back on.
        assertRealState(before, rows);
    }

    @Test public void censorEditorRecreatesAndRejectsForgedTargets() throws Exception {
        exerciseNativeEditor("censor");
    }

    @Test public void limitsEditorRecreatesAndRejectsForgedTargets() throws Exception {
        exerciseNativeEditor("limits");
    }

    @Test public void walletEditorRecreatesAndRejectsForgedTargets() throws Exception {
        exerciseNativeEditor("wallet");
    }

    @Test public void atmosphereEditorRecreatesAndRejectsForgedTargets() throws Exception {
        exerciseNativeEditor("atmosphere");
    }

    @Test public void gagWordPairsSaveThroughTheSharedEditorAndSurviveRecreation() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        var store = internalFixture.data.configuration;
        var draft = store.edit(store.read());
        draft.editGagRules(GagContractFields.defaults()
                .put("enabled", true).put("mode", "MATCH").put("words", "legacy")
                .put("replacements", "shared one\nshared two"));
        store.flush(draft);
        Intent route = authorizedSectionIntent(authorizedProfileIntent(), "atmosphere");
        UiDevice device = UiDevice.getInstance(instrumentation);
        try (ActivityScenario<Activity> scenario = ActivityScenario.launch(route)) {
            instrumentation.waitForIdleSync();
            tapTag("atmosphere_header:gag");
            onView(withId(R.id.gag_add_pair)).perform(revealAboveNavigation(), click());
            onView(withText(R.string.gag_add_word_pair)).inRoot(isDialog()).check(matches(isCompletelyDisplayed()));
            onView(withId(R.id.gag_pair_source)).inRoot(isDialog()).check(matches(withText("")));
            onView(withId(R.id.gag_pair_replacement)).inRoot(isDialog()).check(matches(withText("")));
            onView(withId(R.id.gag_pair_case_sensitive)).inRoot(isDialog()).check(matches(
                    androidx.test.espresso.matcher.ViewMatchers.isNotChecked()));
            captureGagPairDialog(device, "gag-add-replacement");
            saveGagPair(device, "alpha", "first phrase");
            assertSavedGagPairs(Map.of("alpha", "first phrase"));

            onView(withId(R.id.gag_add_pair)).perform(revealAboveNavigation(), click());
            saveGagPair(device, "beta", "before edit");
            assertSavedGagPairs(Map.of("alpha", "first phrase", "beta", "before edit"));

            onView(withContentDescription(context.getString(R.string.gag_pair_row_accessibility, "beta", "before edit")))
                    .perform(revealAboveNavigation(), click());
            onView(withId(R.id.gag_pair_source)).inRoot(isDialog()).check(matches(withText("beta")))
                    .perform(replaceText("God"));
            onView(withId(R.id.gag_pair_replacement)).inRoot(isDialog())
                    .perform(replaceText(" Goddess \n\n Demoness "), closeSoftKeyboard());
            device.waitForIdle();
            onView(withId(R.id.gag_pair_case_sensitive)).inRoot(isDialog()).check(matches(
                    androidx.test.espresso.matcher.ViewMatchers.isNotChecked())).perform(click());
            scenario.recreate();
            onView(withId(R.id.gag_pair_source)).inRoot(isDialog()).check(matches(withText("God")));
            onView(withId(R.id.gag_pair_replacement)).inRoot(isDialog()).check(matches(withText(" Goddess \n\n Demoness ")));
            onView(withId(R.id.gag_pair_case_sensitive)).inRoot(isDialog()).check(matches(
                    androidx.test.espresso.matcher.ViewMatchers.isChecked()));
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click());
            Map<String, ?> authored = Map.of("alpha", "first phrase", "God", new JSONObject()
                    .put("caseSensitive", true).put("options", new org.json.JSONArray(List.of("Goddess", "Demoness"))));
            assertSavedGagPairs(authored);

            onView(withId(R.id.gag_every_n)).perform(revealAboveNavigation(), click());
            onView(withId(R.id.gag_interval)).perform(replaceText("7"), closeSoftKeyboard());
            onView(withId(R.id.gag_pairs_field)).check(matches(androidx.test.espresso.matcher.ViewMatchers
                    .withEffectiveVisibility(androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)));
            onView(withId(R.id.gag_all)).perform(revealAboveNavigation(), click());
            onView(withId(R.id.gag_interval_field)).check(matches(androidx.test.espresso.matcher.ViewMatchers
                    .withEffectiveVisibility(androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)));
            onView(withId(R.id.gag_specific)).perform(revealAboveNavigation(), click());
            await(() -> Integer.valueOf(7).equals(store.read().configuration().get("gag").get("interval")));
            assertSavedGagPairs(authored);

            scenario.recreate();
            instrumentation.waitForIdleSync();
            AtomicReference<Activity> recreated = new AtomicReference<>();
            scenario.onActivity(recreated::set);
            await(() -> resumed(recreated.get()) && recreated.get().hasWindowFocus());
            onView(withId(R.id.gag_add_pair)).perform(revealAboveNavigation());
            onView(withContentDescription(context.getString(R.string.gag_pair_row_accessibility, "alpha", "first phrase")))
                    .check(matches(isCompletelyDisplayed()))
                    .check(matches(withText(context.getString(R.string.gag_pair_row, "alpha", "first phrase"))));
            String optionsSummary = context.getResources().getQuantityString(R.plurals.gag_more_options, 1, 1);
            String caseSummary = context.getString(R.string.gag_pair_case_sensitive);
            String description = context.getString(R.string.gag_pair_row_summary,
                    context.getString(R.string.gag_pair_row_summary,
                            context.getString(R.string.gag_pair_row_accessibility, "God", "Goddess"), optionsSummary), caseSummary);
            onView(withContentDescription(description)).check(matches(isCompletelyDisplayed()));
            onView(withId(R.id.gag_add_pair)).check(matches(isCompletelyDisplayed()));
            assertSavedGagPairs(authored);
            capture(recreated.get(), "gag-word-pairs");

            onView(withId(R.id.gag_replacements)).perform(revealAboveNavigation());
            onView(withId(R.id.gag_words)).check(matches(isCompletelyDisplayed())).check(matches(withText("legacy")));
            onView(withId(R.id.gag_replacements)).check(matches(isCompletelyDisplayed()))
                    .check(matches(withText("shared one\nshared two")));
            capture(recreated.get(), "gag-shared-replacements");

            onView(withContentDescription(description)).perform(revealAboveNavigation(), click());
            onView(withId(R.id.gag_pair_replacement)).inRoot(isDialog()).check(matches(withText("Goddess\nDemoness")));
            captureGagPairDialog(device, "gag-pair-options");
            onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click());
        }
    }

    private void captureGagPairDialog(UiDevice device, String name) throws Exception {
        device.waitForIdle();
        var dialog = isDialog();
        AtomicReference<View> root = new AtomicReference<>();
        onView(withId(R.id.gag_pair_source)).inRoot(dialog).check(matches(isCompletelyDisplayed()))
                .check((view, missing) -> root.set(view.getRootView()));
        onView(withId(R.id.gag_pair_replacement)).inRoot(dialog).check(matches(isCompletelyDisplayed()));
        for (int label : new int[] {R.string.gag_pair_source, R.string.gag_pair_replacement, R.string.gag_one_per_line,
                R.string.gag_save_word_pair, android.R.string.cancel}) {
            onView(withText(label)).inRoot(dialog).check(matches(isCompletelyDisplayed()))
                    .check((view, missing) -> assertDialogTextFits((TextView) view));
        }
        onView(withId(R.id.gag_pair_case_sensitive)).inRoot(dialog).check(matches(isCompletelyDisplayed()))
                .check((view, missing) -> {
                    StateToggle toggle = (StateToggle) view;
                    assertDialogTextFits(toggle);
                    assertTrue(toggle.getWidth() - toggle.getPaddingLeft() - toggle.getPaddingRight() > toggle.getSwitchMinWidth());
                    Paint status = new Paint(Paint.ANTI_ALIAS_FLAG);
                    status.setTextSize(12 * toggle.getResources().getDisplayMetrics().scaledDensity);
                    assertTrue(status.measureText(toggle.getTextOn().toString()) < toggle.getSwitchMinWidth());
                    assertTrue(status.measureText(toggle.getTextOff().toString()) < toggle.getSwitchMinWidth());
                });
        capture(root::get, name);
    }

    private static void assertDialogTextFits(TextView text) {
        var layout = text.getLayout();
        assertNotNull(layout);
        int width = text.getWidth() - text.getCompoundPaddingLeft() - text.getCompoundPaddingRight();
        for (int line = 0; line < layout.getLineCount(); line++) {
            assertEquals(text.getText().toString(), 0, layout.getEllipsisCount(line));
            assertTrue(text.getText().toString(), layout.getLineMax(line) <= width + 1);
        }
    }

    private void saveGagPair(UiDevice device, String source, String replacement) {
        var dialog = isDialog();
        if (source != null) onView(withId(R.id.gag_pair_source)).inRoot(dialog)
                .perform(replaceText(source));
        onView(withId(R.id.gag_pair_replacement)).inRoot(dialog)
                .perform(replaceText(replacement), closeSoftKeyboard());
        device.waitForIdle();
        onView(withId(android.R.id.button1)).inRoot(dialog).perform(click());
    }

    private void assertSavedGagPairs(Map<String, ?> authored) throws Exception {
        var store = internalFixture.data.configuration;
        String expected = RemoteProtocol.canonical(new JSONObject(authored));
        await(() -> {
            Map<String, Object> gag = store.read().configuration().get("gag");
            return expected.equals(gag.get("pairs")) && "MATCH".equals(gag.get("mode"));
        });
        var rules = store.edit(store.read()).gagRules();
        assertTrue(rules.getBoolean("enabled"));
        assertEquals("MATCH", rules.getString("mode"));
        assertEquals("legacy", rules.getString("words"));
        assertEquals("shared one\nshared two", rules.getString("replacements"));
    }

    @Test public void appsEditorRecreatesAndRejectsForgedTargets() throws Exception {
        exerciseNativeEditor("apps");
    }

    private void exerciseNativeEditor(String section) throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Intent profile = authorizedProfileIntent();
        Map<String, Map<String, ?>> before = realPreferences(); Map<String, List<String>> rows = endpoint.snapshot(); history.capture(true);
        previewTransportBaseline = endpoint.transportCalls();
        instrumentation.waitForIdleSync(); long work = endpoint.completedEndpointWork();
        boolean apps = "apps".equals(section);
        String editorSection = apps ? "censor" : section;
        Intent route = authorizedSectionIntent(profile, editorSection);
        route.putExtra("feature_editor_token", "untrusted-restored-session")
                .putExtra("feature_editor_document", "{\"name\":\"UNTRUSTED DOCUMENT\"}")
                .putExtra("feature_editor_base", "{\"name\":\"UNTRUSTED BASE\"}");
        try (ActivityScenario<Activity> scenario = ActivityScenario.launch(route)) {
            AtomicReference<Activity> page = new AtomicReference<>(); scenario.onActivity(page::set);
            await(() -> resumed(page.get())); assertNativeSection(page.get(), editorSection);
            scenario.recreate(); scenario.onActivity(page::set); await(() -> resumed(page.get()));
            assertNativeSection(page.get(), editorSection);
            if (apps) {
                tapTag("censor_apps_settings");
                await(() -> tagged(page.get(), "censor_apps_settings") != null
                        && page.get().findViewById(com.subhub.app.R.id.person_apps_panel).isShown());
            }
            if ("atmosphere".equals(section)) browseAtmosphere(page.get());
            else exerciseNativeInput(page.get());
            assertInternalBackend(page.get());
        }
        assertRejected(new Intent(route).putExtra("section", "untrusted-section"));
        assertRejected(new Intent(route).setClass(context, PersonActivity.class));
        assertRejected(new Intent(route).putExtra(PersonRoutes.EXTRA_PERSON_ID, PersonId.LOCAL.value()));
        assertRejected(new Intent(route).putExtra(PersonRoutes.EXTRA_PERSON_ID, "remote:forged:target"));
        assertRejected(new Intent(context, PersonRoutes.sectionActivity(editorSection))
                .putExtra(PersonRoutes.EXTRA_PERSON_ID, DummySubPreview.ID.value()));
        assertEquals("Preview, recreation and forged routes must not submit endpoint work", work, endpoint.completedEndpointWork());
        assertRealState(before, rows);
    }

    @Test public void soleDemoUsesPrimaryPointsAndOpensAnIsolatedSubShop() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        assertRejected(new Intent(context, PointsActivity.class)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID, DummySubPreview.ID.value()));
        try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
            AtomicReference<PointsActivity> author = new AtomicReference<>();
            scenario.onActivity(author::set);
            await(() -> pointsCountersLaidOut(author.get()) && tagged(author.get(), "points_add_adjustment") != null);
            scenario.onActivity(activity -> {
                SummaryCounterLayoutWitness.assertRow((LinearLayout) tagged(activity, "points_counts"), 2);
                assertLargeTextPointCounters(activity);
                assertTrue(activity.findViewById(R.id.nav_points).isSelected());
                assertEquals(View.GONE, activity.findViewById(R.id.button_back).getVisibility());
                assertEquals(View.GONE, activity.findViewById(R.id.primary_header_subtitle).getVisibility());
                assertNull(tagged(activity, "points_sub:" + DummySubPreview.ID.value()));
                View pending = pointsSectionCard(activity, "points_pending_requests", R.string.points_pending_uses);
                assertTrue(hasText(pending, context.getString(R.string.points_no_pending)));
                View recent = pointsSectionCard(activity, "points_recent_activity", R.string.overview_activity);
                assertTrue(hasText(recent, context.getString(R.string.points_no_history)));
                assertNull(recent.findViewWithTag("points_view_activity"));
            });
            Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(PointsActivity.class.getName(), null, false);
            try {
                onView(withText(R.string.points_view_as_sub)).perform(revealAboveNavigation(), click());
                Activity buyer = instrumentation.waitForMonitorWithTimeout(monitor, 5000);
                assertNotNull(buyer);
                await(() -> resumed(buyer) && pointsCountersLaidOut(buyer)
                        && tagged(buyer, "points_empty_shop") != null);
                onView(withText(R.string.points_no_items)).check(matches(isCompletelyDisplayed()));
                instrumentation.runOnMainSync(() -> {
                    SummaryCounterLayoutWitness.assertRow((LinearLayout) tagged(buyer, "points_counts"), 2);
                    assertTrue(DummySubPreview.isPointsSubView(buyer));
                    assertEquals(View.GONE, buyer.findViewById(R.id.bottom_navigation).getVisibility());
                    assertEquals(View.GONE, buyer.findViewById(R.id.primary_header_settings).getVisibility());
                    assertNull(tagged(buyer, "points_add_adjustment"));
                    assertNull(tagged(buyer, "points_pending_requests"));
                    View recent = pointsSectionCard(buyer, "points_recent_activity", R.string.overview_activity);
                    assertTrue(hasText(recent, context.getString(R.string.points_no_history)));
                });
                PointsRepository shop = new PointsRepository(context);
                for (int i = 1; i <= 6; i++) {
                    shop.saveItem(PersonId.INTERNAL, new PointsRepository.Item("", "Shop reward " + i,
                            "Item details", i, "star", PointsRepository.Effect.CUSTOM, List.of(), 0, true));
                }
                List<PointsRepository.Item> items = shop.state(PersonId.INTERNAL).items();
                String fifthItem = "points_item:" + items.get(4).id();
                String sixthItem = "points_item:" + items.get(5).id();
                await(() -> tagged(buyer, fifthItem) != null);
                instrumentation.runOnMainSync(() -> {
                    ViewGroup preview = pointsSectionCard(buyer, "points_shop_preview", R.string.points_shop);
                    int visibleOffers = 0;
                    for (int i = 0; i < preview.getChildCount(); i++)
                        if (preview.getChildAt(i).getTag() instanceof String tag && tag.startsWith("points_item:"))
                            visibleOffers++;
                    assertEquals(5, visibleOffers);
                    assertNotNull(preview.findViewWithTag(fifthItem));
                    assertNull(tagged(buyer, sixthItem));
                });
                tapTag("points_open_shop");
                await(() -> tagged(buyer, "points_shop_catalog") != null && tagged(buyer, sixthItem) != null);
                tapTag(sixthItem);
                onView(withTagValue(is((Object) "points_purchase_action"))).inRoot(isDialog())
                        .check(matches(isCompletelyDisplayed()));
                androidx.test.espresso.Espresso.pressBack();
                onView(withId(R.id.button_back)).perform(click());
                await(() -> tagged(buyer, "points_shop_preview") != null && tagged(buyer, fifthItem) != null);
                assertNull(tagged(buyer, sixthItem));
                Intent stale = new Intent(buyer.getIntent());
                assertFalse(DummySubPreview.toggle(context));
                await(() -> buyer.isFinishing() || buyer.isDestroyed());
                await(() -> resumed(author.get()) && tagged(author.get(), "points_empty_roster") != null);
                onView(withText(R.string.points_no_subs)).check(matches(isCompletelyDisplayed()));
                assertRejected(stale);
            } finally { instrumentation.removeMonitor(monitor); }
        }
    }

    @Test public void pointsHistoryCreatesOnlyOnePageOfRowsAtATime() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        var points = new com.subhub.app.points.PointsRepository(context);
        for (int i = 1; i <= 30; i++) points.grant(PersonId.INTERNAL, i, "Android points test");
        try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
            AtomicReference<PointsActivity> activity = new AtomicReference<>();
            scenario.onActivity(activity::set);
            await(() -> tagged(activity.get(), "points_recent_activity") != null);
            scenario.onActivity(page -> {
                ViewGroup preview = pointsSectionCard(page, "points_recent_activity", R.string.overview_activity);
                assertEquals(4, preview.getChildCount());
                TextView action = preview.getChildAt(0).findViewWithTag("points_view_activity");
                assertNotNull(action);
                assertEquals(page.getString(R.string.view_activity), action.getText().toString());
                assertNotNull(action.getCompoundDrawablesRelative()[2]);
            });
            onView(withText(R.string.view_activity)).perform(revealAboveNavigation(), click());
            await(() -> tagged(activity.get(), "points_balance_history") != null);
            scenario.onActivity(page -> assertEquals(24,
                    pointsSectionCard(page, "points_balance_history", R.string.points_recent_activity).getChildCount() - 1));
            onView(withText(R.string.journal_next)).perform(revealAboveNavigation(), click());
            await(() -> pointsSectionCard(activity.get(), "points_balance_history", R.string.points_recent_activity)
                    .getChildCount() - 1 == 6);
            onView(withText(R.string.journal_previous)).perform(revealAboveNavigation(), click());
            await(() -> pointsSectionCard(activity.get(), "points_balance_history", R.string.points_recent_activity)
                    .getChildCount() - 1 == 24);
        }
    }

    @Test public void approvedDemoUseSurvivesAnInterruptedProfileRead() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        PointsRepository dom = new PointsRepository(context);
        PointsRepository sub = new PointsRepository(context, true);
        dom.grant(PersonId.INTERNAL, 25, "Fixture credit");
        dom.saveItem(PersonId.INTERNAL, new PointsRepository.Item("", "Pick a film", "", 4,
                "movie", PointsRepository.Effect.CUSTOM, List.of(), 0, true));
        sub.buy(PersonId.INTERNAL, sub.state(PersonId.INTERNAL).items().get(0));
        PointsRepository.InventoryRow owned = sub.state(PersonId.INTERNAL).inventory().get(0);
        sub.use(PersonId.INTERNAL, owned);
        PointsRepository.Request use = dom.state(PersonId.INTERNAL).requests().get(0);
        assertTrue(use.itemUse());
        assertEquals(PointsRepository.Status.PENDING, use.status());
        dom.decide(PersonId.INTERNAL, use.id(), true);
        var savedProfile = internalFixture.data.acknowledged();

        java.util.concurrent.FutureTask<Void> canceledRead = new java.util.concurrent.FutureTask<>(() -> {
            Thread.currentThread().interrupt();
            try {
                assertThrows(com.subhub.app.internal.InternalSubStore.ReadInterruptedException.class,
                        () -> InternalSubData.loadIfProvisioned(context));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally { Thread.interrupted(); }
            return null;
        });
        new Thread(canceledRead, "canceled-demo-profile-read").start();
        canceledRead.get(5, java.util.concurrent.TimeUnit.SECONDS);

        assertTrue(InternalSubData.loadIfProvisioned(context));
        assertSame(internalFixture.data, InternalSubData.peek(context));
        assertEquals(savedProfile, internalFixture.data.configuration.read());
        assertTrue(DummySubPreview.isEnabled(context));
        assertTrue(internalFixture.data.ownerDataReady());
        PointsRepository.ViewState retained = dom.state(PersonId.INTERNAL);
        assertEquals(1, retained.requests().size());
        assertEquals(use.id(), retained.requests().get(0).id());
        assertEquals(PointsRepository.Status.APPROVED, retained.requests().get(0).status());
        assertEquals(21L, retained.available());
        assertTrue(sub.state(PersonId.INTERNAL).inventory().isEmpty());
    }

    @Test public void soleDemoPrimaryPointsRefreshesAfterReauthAndMatchesProfile() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        PointsRepository domPoints = new PointsRepository(context);
        domPoints.grant(PersonId.INTERNAL, 25, "Retained Demo credit");
        domPoints.saveItem(PersonId.INTERNAL, new PointsRepository.Item("", "Pick a film", "", 4,
                "movie", PointsRepository.Effect.CUSTOM, List.of(), 0));
        domPoints.saveItem(PersonId.INTERNAL, new PointsRepository.Item("", "Pick a dessert", "", 5,
                "star", PointsRepository.Effect.CUSTOM, List.of(), 0));
        PointsRepository subPoints = new PointsRepository(context, true);
        for (PointsRepository.Item item : subPoints.state(PersonId.INTERNAL).items())
            subPoints.request(PersonId.INTERNAL, item, "");
        PointsRepository.ViewState stored = domPoints.state(PersonId.INTERNAL);
        assertEquals(9L, stored.held());
        List<PointsRepository.Request> durablePending = stored.requests();
        assertEquals(2, durablePending.size());
        assertTrue(durablePending.stream().allMatch(request -> request.status() == PointsRepository.Status.PENDING));
        try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
            AtomicReference<PointsActivity> author = new AtomicReference<>();
            scenario.onActivity(author::set);
            await(() -> tagged(author.get(), "points_add_adjustment") != null);

            long originalRevision = ControllerPinManager.domWorkspaceRevision();
            ControllerPinManager.enterSubMode();
            await(() -> tagged(author.get(), "points_add_adjustment") == null);
            assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(context, "2468"));
            assertNotEquals(originalRevision, ControllerPinManager.domWorkspaceRevision());
            await(() -> {
                PointsActivity activity = author.get();
                if (!resumed(activity) || tagged(activity, "points_add_adjustment") == null
                        || tagged(activity, "points_pending_requests") == null
                        || tagged(activity, "points_recent_activity") == null) return false;
                ViewGroup pending = pointsSectionCard(activity, "points_pending_requests", R.string.points_pending);
                assertTrue(hasText(pending, "Pick a film"));
                assertTrue(hasText(pending, "Pick a dessert"));
                for (PointsRepository.Request request : durablePending) {
                    ViewGroup group = pending.findViewWithTag("points_request:" + request.id());
                    assertNotNull("Each pending request keeps its own tagged group", group);
                    assertSame(pending, group.getParent());
                    assertNull(group.getBackground());
                    assertTrue(hasText(group, request.item().title()));
                    assertTrue(hasText(group, context.getString(R.string.points_approve)));
                }
                View recent = pointsSectionCard(activity, "points_recent_activity", R.string.overview_activity);
                assertTrue(hasText(recent, context.getString(R.string.view_activity)));
                return true;
            });
            onView(withText(startsWith("Retained Demo credit\n"))).perform(revealAboveNavigation())
                    .check(matches(isCompletelyDisplayed()));
        }

        try (ActivityScenario<PersonActivity> scenario = ActivityScenario.launch(authorizedProfileIntent())) {
            AtomicReference<PersonActivity> profile = new AtomicReference<>();
            scenario.onActivity(profile::set);
            await(() -> tagged(profile.get(), "person_tab:points") != null);
            Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(PointsActivity.class.getName(), null, false);
            try {
                tapTag("person_tab:points");
                Activity points = instrumentation.waitForMonitorWithTimeout(monitor, 5000);
                assertNotNull(points);
                await(() -> resumed(points) && tagged(points, "points_add_adjustment") != null);
                onView(withText(startsWith("Retained Demo credit\n"))).perform(revealAboveNavigation())
                        .check(matches(isCompletelyDisplayed()));
                instrumentation.runOnMainSync(points::finish);
                await(() -> resumed(profile.get()));
            } finally { instrumentation.removeMonitor(monitor); }
        }
    }

    private static ViewGroup pointsSectionCard(Activity activity, String tag, int heading) {
        ViewGroup card = (ViewGroup) tagged(activity, tag);
        assertNotNull("Missing Points section card " + tag, card);
        assertNotNull(card.getBackground());
        assertTrue(card.getChildAt(0) instanceof OverviewUi.HomeHeader);
        View header = card.getChildAt(0);
        assertTrue(hasText(header.findViewWithTag("home_card_title"), activity.getString(heading)));
        assertNotNull(header.findViewWithTag("home_card_underline"));
        return card;
    }

    private static boolean pointsCountersLaidOut(Activity activity) {
        View row = tagged(activity, "points_counts");
        return row != null && row.getWidth() > 0;
    }

    private static void assertLargeTextPointCounters(Activity activity) {
        Configuration configuration = new Configuration(activity.getResources().getConfiguration());
        configuration.fontScale = 2f;
        Context large = activity.createConfigurationContext(configuration);
        LinearLayout parent = PersonUi.column(large);
        LinearLayout card = SummaryCounterCard.add(parent, "large_text_points_counts",
                new SummaryCounterCard.Counter(large.getString(R.string.points_balance_number, 12_345L),
                        R.string.points_available),
                new SummaryCounterCard.Counter(large.getString(R.string.points_balance_number, 500L),
                        R.string.points_held));
        int width = View.MeasureSpec.makeMeasureSpec(PersonUi.dp(large, 180), View.MeasureSpec.EXACTLY);
        int height = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        parent.measure(width, height);
        parent.layout(0, 0, parent.getMeasuredWidth(), parent.getMeasuredHeight());
        SummaryCounterLayoutWitness.assertStack((LinearLayout) card.getChildAt(0), 2);
    }

    @Test public void profileAuthorityRejectsForgeryAndLiveEditorRevocation() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Intent profile = authorizedProfileIntent();
        Map<String, Map<String, ?>> before = realPreferences(); Map<String, List<String>> rows = endpoint.snapshot(); history.capture(true);
        previewTransportBaseline = endpoint.transportCalls();
        instrumentation.waitForIdleSync(); long work = endpoint.completedEndpointWork();
        assertRejected(new Intent(context, PersonActivity.class).putExtra(PersonRoutes.EXTRA_PERSON_ID, DummySubPreview.ID.value()));
        assertRejected(new Intent(profile).putExtra(PersonRoutes.EXTRA_PERSON_ID, PersonId.LOCAL.value()));
        assertEquals("Preview, recreation and forged routes must not submit endpoint work", work, endpoint.completedEndpointWork());
        assertRealState(before, rows);
        // The state witness drains the endpoint with its own no-op. Start the next work
        // boundary after that witness, before any live revocation-phase navigation.
        long revocationWork = endpoint.completedEndpointWork();
        // Verify a live settings page closes when its route is revoked, not merely on next launch.
        Intent censor = authorizedSectionIntent(profile, "censor");
        try (ActivityScenario<Activity> scenario = ActivityScenario.launch(censor)) {
            AtomicReference<Activity> page = new AtomicReference<>(); scenario.onActivity(page::set);
            await(() -> resumed(page.get())); assertFalse(DummySubPreview.toggle(context));
            await(() -> page.get().isFinishing() || page.get().isDestroyed());
        }
        assertRejected(profile);
        assertRejected(censor);
        assertEquals("Live revocation and stale routes must not submit endpoint work", revocationWork, endpoint.completedEndpointWork());
        assertRealState(before, rows);
    }

    @Test public void internalProfileSaveCancelAndRecreationAreIndependent() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Intent profile = authorizedProfileIntent();
        AtomicReference<Intent> editor = new AtomicReference<>();
        try (ActivityScenario<PersonActivity> scenario = ActivityScenario.launch(profile)) {
            scenario.onActivity(page -> editor.set(DummySubPreview.childIntent(page, ProfileEditorActivity.class)));
        }
        String original = internalFixture.data.acknowledged().profile.name;
        try (ActivityScenario<ProfileEditorActivity> scenario = ActivityScenario.launch(editor.get())) {
            onView(tag("profile_name:sub")).perform(androidx.test.espresso.action.ViewActions.replaceText("Cancelled internal name"));
            tapTag("profile_cancel");
        }
        assertEquals(original, internalFixture.data.store.read().profile.name);
        Map<String, Map<String, ?>> before = realPreferences();
        Map<String, List<String>> rows = endpoint.snapshot(); history.capture(true);
        try (ActivityScenario<ProfileEditorActivity> scenario = ActivityScenario.launch(editor.get())) {
            onView(tag("profile_name:sub")).perform(androidx.test.espresso.action.ViewActions.replaceText("Owned internal name"));
            scenario.recreate();
            onView(tag("profile_name:sub")).check(androidx.test.espresso.assertion.ViewAssertions.matches(
                    androidx.test.espresso.matcher.ViewMatchers.withText("Owned internal name")));
            tapTag("profile_save");
            await(() -> "Owned internal name".equals(internalFixture.data.acknowledged().profile.name));
        }
        assertRealState(before, rows);
    }

    @Test public void recurringRefusalCostShowsExactChargeAndRequiresConfirmation() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Intent profile = authorizedProfileIntent();
        AtomicReference<Intent> route = new AtomicReference<>();
        try (ActivityScenario<PersonActivity> scenario = ActivityScenario.launch(profile)) {
            scenario.onActivity(page -> route.set(DummySubPreview.childIntent(page, TasksActivity.class)));
        }
        TaskRepository author = new TaskRepository(context, DummySubPreview.ID);
        assertTrue(author.refusalCostsSupported());
        final int cost = 37;
        final String taskTitle = "Owned recurring task with refusal cost";
        try (ActivityScenario<TasksActivity> scenario = ActivityScenario.launch(route.get())) {
            AtomicReference<TasksActivity> page = new AtomicReference<>();
            scenario.onActivity(page::set);
            await(() -> tagged(page.get(), "tasks_create") != null && tagged(page.get(), "tasks_create").isEnabled());
            tapTag("tasks_create");
            onView(tag("tasks_title")).perform(revealAboveNavigation(), replaceText(taskTitle), closeSoftKeyboard());
            onView(tag("tasks_refusal_cost")).check(matches(androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(
                    androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)));
            onView(tag("tasks_kind_recurring"))
                    .check(matches(androidx.test.espresso.matcher.ViewMatchers.isSelected()));
            tapTag("tasks_refusal");
            onView(tag("tasks_refusal_cost")).perform(revealAboveNavigation(), replaceText(Integer.toString(cost)), closeSoftKeyboard());
            scenario.recreate();
            scenario.onActivity(page::set);
            await(() -> tagged(page.get(), "tasks_save") != null && tagged(page.get(), "tasks_save").isEnabled());
            onView(tag("tasks_refusal_cost")).check(matches(withText(Integer.toString(cost))));
            onView(tag("tasks_save")).check(matches(isCompletelyDisplayed())).perform(click());
            await(() -> tagged(page.get(), "tasks_create") != null && tagged(page.get(), "tasks_create").isEnabled());

            TaskDefinition created = author.engine().definitions().stream().filter(task -> taskTitle.equals(task.title))
                    .findFirst().orElseThrow();
            assertTrue(created.allowRefusal && created.recurring());
            assertEquals(cost, created.pointsRefusalCost);
            java.time.LocalDate date = created.firstStart.toLocalDate();
            String occurrence = created.occurrenceId(date);
            tapTag("internal_tasks_switch_view");
            await(() -> tagged(page.get(), "task_open:" + occurrence) != null);
            tapTag("task_open:" + occurrence);
            await(() -> tagged(page.get(), "refuse:" + occurrence) != null);
            String amount = context.getResources().getQuantityString(R.plurals.tasks_refusal_amount, cost, cost);
            onView(tag("task_refusal_cost:" + occurrence)).check(matches(withText(
                    context.getString(R.string.tasks_refusal_cost_summary, amount))));

            tapTag("refuse:" + occurrence);
            onView(withText(R.string.tasks_refuse_paid_message)).inRoot(isDialog()).check(matches(isCompletelyDisplayed()));
            onView(withId(android.R.id.button1)).inRoot(isDialog())
                    .check(matches(withText(context.getString(R.string.tasks_refuse_for, amount))));
            onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click());
            await(() -> resumed(page.get()));
            assertEquals(TaskEngine.Status.SCHEDULED, author.engine().occurrence(created.id, date, System.currentTimeMillis()).status);

            tapTag("refuse_series:" + occurrence);
            onView(withText(R.string.tasks_refuse_paid_series_message)).inRoot(isDialog()).check(matches(isCompletelyDisplayed()));
            onView(withId(android.R.id.button1)).inRoot(isDialog())
                    .check(matches(withText(context.getString(R.string.tasks_refuse_for, amount)))).perform(click());
            await(() -> tagged(page.get(), "task_detail:" + occurrence) != null && tagged(page.get(), "refuse:" + occurrence) == null);
            TaskEngine result = author.engine();
            assertTrue(result.seriesRefused(created.id));
            assertEquals(TaskEngine.Status.REFUSED, result.occurrence(created.id, date, System.currentTimeMillis()).status);
        }
    }

    @Test public void internalTasksSubmitAndReviewWithoutChangingPhysicalRoleOrLedger() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        // The real roster is route setup. Check exact physical state from before the owned task work.
        Intent profile = authorizedProfileIntent();
        java.time.LocalDateTime start = java.time.LocalDateTime.now().withSecond(0).withNano(0);
        com.subhub.app.tasks.TaskDefinition task = new com.subhub.app.tasks.TaskDefinition("owned_internal_task", "Internal completion",
                "Synthetic fixture only", start, java.time.ZoneId.systemDefault(), 300_000, Set.of(), true, false, null, 35);
        Map<String, Map<String, ?>> before = realPreferences();
        Map<String, List<String>> rows = endpoint.snapshot(); history.capture(true);
        com.subhub.app.tasks.TaskRepository author = new com.subhub.app.tasks.TaskRepository(context, DummySubPreview.ID);
        assertTrue(author.pointsRewardsSupported());
        author.create(task);
        assertRealState(before, rows);
        AtomicReference<Intent> route = new AtomicReference<>();
        try (ActivityScenario<PersonActivity> scenario = ActivityScenario.launch(profile)) {
            scenario.onActivity(page -> route.set(DummySubPreview.childIntent(page, com.subhub.app.tasks.TasksActivity.class)));
        }
        String occurrence = task.occurrenceId(start.toLocalDate());
        try (ActivityScenario<com.subhub.app.tasks.TasksActivity> scenario = ActivityScenario.launch(route.get())) {
            AtomicReference<com.subhub.app.tasks.TasksActivity> page = new AtomicReference<>(); scenario.onActivity(page::set);
            await(() -> tagged(page.get(), "internal_tasks_switch_view") != null);
            tapTag("internal_tasks_switch_view");
            await(() -> tagged(page.get(), "task_open:" + occurrence) != null);
            tapTag("task_open:" + occurrence);
            await(() -> tagged(page.get(), "task_points_reward:" + occurrence) != null);
            onView(tag("task_points_reward:" + occurrence)).check(androidx.test.espresso.assertion.ViewAssertions.matches(
                    androidx.test.espresso.matcher.ViewMatchers.withText(context.getResources().getQuantityString(
                            R.plurals.tasks_points_reward_amount, 35, 35))));
            tapTag("request:" + occurrence);
            onView(tag("tasks_text")).perform(androidx.test.espresso.action.ViewActions.replaceText("Owned proof"));
            tapTag("tasks_send");
            await(() -> tagged(page.get(), "task_detail:" + occurrence) != null || tagged(page.get(), "internal_tasks_switch_view") != null);
            assertTrue("Internal Sub view never changes physical controller mode", ControllerPinManager.isDomWorkspaceUnlocked());
        }
        com.subhub.app.tasks.TaskEngine.Occurrence pending = author.engine().occurrence(task.id, start.toLocalDate(), System.currentTimeMillis());
        assertEquals(com.subhub.app.tasks.TaskEngine.Status.PENDING, pending.status);
        author.act(task.id, start.toLocalDate(), com.subhub.app.tasks.TaskAction.Kind.ACCEPT, "", List.of(), pending.submission.id);
        assertEquals(com.subhub.app.tasks.TaskEngine.Status.ACCEPTED,
                author.engine().occurrence(task.id, start.toLocalDate(), System.currentTimeMillis()).status);
        var credits = author.approvedPoints();
        assertEquals(1, credits.size());
        assertEquals(35, credits.get(0).amount());
        assertEquals(occurrence, credits.get(0).occurrenceId());

        java.time.LocalDateTime nextStart = java.time.LocalDateTime.now().withSecond(0).withNano(0);
        var failed = new com.subhub.app.tasks.TaskDefinition("owned_internal_failure", "Forgiven demo task", "",
                nextStart, java.time.ZoneId.systemDefault(), 300_000, Set.of(), true, false, null, 80);
        author.create(failed);
        var demoSub = new com.subhub.app.tasks.TaskRepository(context, DummySubPreview.ID, true);
        demoSub.act(failed.id, nextStart.toLocalDate(), com.subhub.app.tasks.TaskAction.Kind.OUTSIDE, "", List.of(), "");
        var failure = author.engine().occurrence(failed.id, nextStart.toLocalDate(), System.currentTimeMillis());
        author.act(failed.id, nextStart.toLocalDate(), com.subhub.app.tasks.TaskAction.Kind.DENY,
                "", List.of(), failure.submission.id);
        assertEquals(failure.id, demoSub.latestFailedPointsTask());
        assertThrows(SecurityException.class, () -> demoSub.forgivePointsTask(failure.id, "owned-forgiveness"));
        assertTrue(author.forgivePointsTask(failure.id, "owned-forgiveness"));
        assertTrue(author.forgivePointsTask(failure.id, "owned-forgiveness"));
        assertFalse(author.forgivePointsTask(failure.id, "another-forgiveness"));
        var forgiven = author.engine().occurrence(failed.id, nextStart.toLocalDate(), System.currentTimeMillis());
        assertEquals(com.subhub.app.tasks.TaskEngine.Status.FORGIVEN, forgiven.status);
        assertEquals(com.subhub.app.tasks.TaskAction.Kind.DENY, forgiven.review.kind);
        assertEquals(credits, author.approvedPoints());

        assertFalse(DummySubPreview.toggle(context)); assertTrue(DummySubPreview.toggle(context));
        assertThrows(SecurityException.class, author::engine);
        var restored = new com.subhub.app.tasks.TaskRepository(context, DummySubPreview.ID);
        assertEquals(com.subhub.app.tasks.TaskEngine.Status.ACCEPTED,
                restored.engine().occurrence(task.id, start.toLocalDate(), System.currentTimeMillis()).status);
        assertEquals(credits, restored.approvedPoints());
        assertRealState(before, rows);
    }

    @Test public void internalPresentationBuildsOffMainAndRejectsStaleRevisionAndController() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        InternalSubData data = InternalSubData.get(context);
        com.subhub.app.internal.InternalSubRecord before = data.acknowledged();
        instrumentation.runOnMainSync(() -> {
            assertNull(data.peekPresentation());
            assertThrows(IllegalStateException.class, () -> data.loadPresentation(context, before));
        });
        PersonSnapshot first = data.loadPresentation(context, before);
        assertFalse(first.sync.hasPendingConfiguration());
        instrumentation.runOnMainSync(() -> assertSame(first, data.peekPresentation()));
        String defaultDetails = sectionDetails(first, "censor");
        assertTrue(defaultDetails.contains(context.getString(com.subhub.app.R.string.pack_field_confidence_threshold_percent) + ": 25"));
        assertTrue(defaultDetails.contains(context.getString(com.subhub.app.R.string.pack_choice_detection_preset_medium)));

        var draft = data.configuration.edit(before);
        draft.preferences(SettingsRepository.PREFERENCES_NAME).edit()
                .putInt("detection_confidence_percent", 37)
                .putString("detection_quality", "high")
                .putString("error_popup_title", "Synthetic title")
                .putStringSet("custom_phrases", Set.of("Synthetic phrase"))
                .apply();
        var prepared = data.configuration.prepare(draft);
        var customized = data.ownerData().submitEditor(before.generation, ControllerPinManager.domWorkspaceRevision(), access -> {
            assertEquals(before, access.record());
            return data.configuration.flushPrepared(prepared);
        }).get(10, java.util.concurrent.TimeUnit.SECONDS);
        String customizedDetails = sectionDetails(data.loadPresentation(context, customized), "censor");
        assertTrue(customizedDetails.contains(context.getString(com.subhub.app.R.string.pack_field_confidence_threshold_percent) + ": 37"));
        assertTrue(customizedDetails.contains(context.getString(com.subhub.app.R.string.pack_choice_detection_preset_high)));
        assertTrue(customizedDetails.contains("Synthetic title"));
        assertTrue(customizedDetails.contains("Synthetic phrase"));
        com.subhub.app.internal.InternalSubRecord after = data.store.saveProfile(customized,
                new com.subhub.app.internal.InternalProfile("Updated internal", "", "", "", 0));
        instrumentation.runOnMainSync(() -> assertNull(data.peekPresentation()));
        data.loadPresentation(context, before); // An older worker result cannot become current again.
        instrumentation.runOnMainSync(() -> assertNull(data.peekPresentation()));
        PersonSnapshot latest = data.loadPresentation(context, after);
        instrumentation.runOnMainSync(() -> assertSame(latest, data.peekPresentation()));
        ControllerPinManager.enterSubMode();
        instrumentation.runOnMainSync(() -> assertNull(data.peekPresentation()));
        assertThrows(SecurityException.class, () -> data.loadPresentation(context, after));
        assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(context, "2468"));
    }

    private static String sectionDetails(PersonSnapshot snapshot, String key) {
        for (PersonSnapshot.Section section : snapshot.sections) if (section.key.equals(key)) return section.details;
        throw new AssertionError("Missing contract section: " + key);
    }

    @Test public void internalFavoriteAndTasksOverviewRetainIdentityAcrossRecreation() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        var ownedRecord = InternalSubData.get(context).acknowledged();
        Map<String, List<String>> rows = endpoint.snapshot();
        history.capture(true);
        previewTransportBaseline = endpoint.transportCalls();
        Map<String, ?> favoriteBefore = new LinkedHashMap<>(context.getSharedPreferences(FavoriteSubStore.PREFERENCES_NAME, 0).getAll());
        try {
            SharedPreferenceTestRestore.restore(context.getSharedPreferences(FavoriteSubStore.PREFERENCES_NAME, 0), Collections.emptyMap());
            try (ActivityScenario<PeopleActivity> scenario = ActivityScenario.launch(PeopleActivity.class)) {
                AtomicReference<PeopleActivity> page = new AtomicReference<>(); scenario.onActivity(page::set);
                await(() -> tagged(page.get(), "person:dummy_sub_preview") != null);
                Map<String, Map<String, ?>> realBefore = realPreferences();
                onView(tag("person:dummy_sub_preview")).perform(com.subhub.app.NativeUiActions.revealAboveNavigation(),
                        androidx.test.espresso.action.ViewActions.longClick());
                await(() -> FavoriteSubStore.identity(DummySubPreview.ID).equals(new FavoriteSubStore(context).identity()));
                scenario.recreate(); scenario.onActivity(page::set); await(() -> resumed(page.get()));
                await(() -> tagged(page.get(), "people_favorite:dummy_sub_preview") != null);
                onView(tag("person:dummy_sub_preview")).perform(com.subhub.app.NativeUiActions.revealAboveNavigation(),
                        androidx.test.espresso.action.ViewActions.longClick());
                await(() -> new FavoriteSubStore(context).identity().isEmpty()
                        && tagged(page.get(), "people_favorite:dummy_sub_preview") == null);
                assertEquals(ownedRecord, InternalSubData.get(context).acknowledged());
                assertStateAfterNormalRosterReturn(realBefore, rows);
                onView(tag("person:dummy_sub_preview")).perform(com.subhub.app.NativeUiActions.revealAboveNavigation(),
                        androidx.test.espresso.action.ViewActions.longClick());
                await(() -> FavoriteSubStore.identity(DummySubPreview.ID).equals(new FavoriteSubStore(context).identity()));
            }
            try (ActivityScenario<com.subhub.app.MainActivity> scenario = ActivityScenario.launch(com.subhub.app.MainActivity.class)) {
                AtomicReference<com.subhub.app.MainActivity> home = new AtomicReference<>(); scenario.onActivity(home::set);
                await(() -> tagged(home.get(), "home_favorite:dummy_sub_preview") != null);
                Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(com.subhub.app.tasks.TasksActivity.class.getName(), null, false);
                Instrumentation.ActivityMonitor rosterMonitor = instrumentation.addMonitor(
                        com.subhub.app.tasks.TasksOverviewActivity.class.getName(), null, false);
                try {
                    onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.nav_tasks)).perform(click());
                    Activity tasks = instrumentation.waitForMonitorWithTimeout(monitor, 5000);
                    assertNotNull(tasks);
                    await(() -> resumed(tasks) && tagged(tasks, "internal_tasks_switch_view") != null);
                    assertEquals(0, rosterMonitor.getHits());
                    instrumentation.runOnMainSync(() -> assertPrimaryDemoTasks(tasks));
                    tapTag("internal_tasks_switch_view");
                    await(() -> tasks.findViewById(R.id.bottom_navigation).getVisibility() == View.GONE
                            && tagged(tasks, "internal_tasks_switch_view") != null);
                    tapTag("internal_tasks_switch_view");
                    await(() -> tasks.findViewById(R.id.bottom_navigation).getVisibility() == View.VISIBLE
                            && tagged(tasks, "internal_tasks_switch_view") != null);
                    instrumentation.runOnMainSync(() -> assertPrimaryDemoTasks(tasks));
                    instrumentation.runOnMainSync(tasks::recreate);
                    AtomicReference<Activity> recreated = new AtomicReference<>();
                    await(() -> {
                        for (Activity candidate : ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)) {
                            if (candidate instanceof com.subhub.app.tasks.TasksActivity && candidate != tasks
                                    && resumed(candidate) && tagged(candidate, "internal_tasks_switch_view") != null) {
                                recreated.set(candidate);
                                return true;
                            }
                        }
                        return false;
                    });
                    instrumentation.runOnMainSync(() -> assertPrimaryDemoTasks(recreated.get()));
                    assertFalse(DummySubPreview.toggle(context));
                    await(() -> recreated.get().isFinishing() || recreated.get().isDestroyed());
                    await(() -> resumed(home.get()) && tagged(home.get(), "home_favorite:dummy_sub_preview") == null);
                    assertTrue(DummySubPreview.toggle(context));
                    assertTrue(new FavoriteSubStore(context).isFavorite(DummySubPreview.snapshot(context)));
                } finally {
                    instrumentation.removeMonitor(monitor);
                    instrumentation.removeMonitor(rosterMonitor);
                }
            }
        } finally { SharedPreferenceTestRestore.restore(context.getSharedPreferences(FavoriteSubStore.PREFERENCES_NAME, 0), favoriteBefore); }
    }

    private static void assertPrimaryDemoTasks(Activity tasks) {
        assertTrue(DummySubPreview.isPrimaryTasksRoute(tasks));
        assertEquals(View.VISIBLE, tasks.findViewById(R.id.bottom_navigation).getVisibility());
        assertTrue(tasks.findViewById(R.id.nav_tasks).isSelected());
        assertEquals(View.VISIBLE, tasks.findViewById(R.id.primary_header_settings).getVisibility());
        assertEquals(View.GONE, com.subhub.app.util.PrimaryHeader.backButton(
                tasks.findViewById(android.R.id.content)).getVisibility());
    }

    @Test public void queuedInternalEditorSaveCannotPersistAfterControllerRevocation() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Intent limits = internalCombinedLimitRoute();
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch drained = new java.util.concurrent.CountDownLatch(1);
        internalFixture.data.execute(() -> {
            entered.countDown();
            try { if (!release.await(60, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Fixture release timed out"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        int original = internalTotalMinutes(false);
        try (ActivityScenario<Activity> scenario = ActivityScenario.launch(limits)) {
            AtomicReference<Activity> page = new AtomicReference<>(); scenario.onActivity(page::set); await(() -> resumed(page.get()));
            editInternalTotalLimit("47");
            scenario.onActivity(activity -> com.subhub.app.configuration.FeatureEditorSession.saveState(
                    (androidx.appcompat.app.AppCompatActivity) activity, new android.os.Bundle()));
            ControllerPinManager.enterSubMode();
            release.countDown(); internalFixture.data.execute(drained::countDown);
            assertTrue(drained.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(original, internalTotalMinutes(false));
            await(() -> page.get().isFinishing() || page.get().isDestroyed());
        } finally { release.countDown(); assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(context, "2468")); }
    }

    @Test public void rapidInternalLimitEditAndBackDrainsTheLatestStagedValueAfterAck() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Intent limits = internalCombinedLimitRoute();
        Map<String, Map<String, ?>> before = realPreferences();
        Map<String, List<String>> rows = endpoint.snapshot(); history.capture(true);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        internalFixture.data.execute(() -> {
            entered.countDown();
            try { if (!release.await(60, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Fixture release timed out"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        try (ActivityScenario<Activity> scenario = ActivityScenario.launch(limits)) {
            AtomicReference<Activity> page = new AtomicReference<>(); scenario.onActivity(page::set); await(() -> resumed(page.get()));
            editInternalTotalLimit("47");
            scenario.onActivity(activity -> com.subhub.app.configuration.FeatureEditorSession.saveState(
                    (androidx.appcompat.app.AppCompatActivity) activity, new android.os.Bundle()));
            editInternalTotalLimit("57");
            nativeBack(page.get());
            await(() -> page.get().isDestroyed());
            release.countDown();
            await(() -> internalTotalMinutes(true) == 57);
        } finally { release.countDown(); }
        assertRealState(before, rows);
    }

    @Test public void heldAckRotationSharesOneDrainAndAcceptsLaterEdits() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Intent limits = internalCombinedLimitRoute();
        java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release=new java.util.concurrent.CountDownLatch(1);
        internalFixture.data.execute(()->{
            entered.countDown();
            try{if(!release.await(60,java.util.concurrent.TimeUnit.SECONDS))throw new IllegalStateException("Fixture release timed out");}
            catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
        });
        assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
        try(ActivityScenario<Activity> scenario=ActivityScenario.launch(limits)){
            AtomicReference<Activity> page=new AtomicReference<>();scenario.onActivity(page::set);await(()->resumed(page.get()));
            editInternalTotalLimit("47");
            scenario.onActivity(activity->com.subhub.app.configuration.FeatureEditorSession.saveState(
                    (androidx.appcompat.app.AppCompatActivity)activity,new android.os.Bundle()));
            scenario.recreate();scenario.onActivity(page::set);await(()->resumed(page.get()));
            editInternalTotalLimit("57");
            editInternalTotalLimit("87");
            // Let the replacement binding's real debounce execute while the first owner ACK is held.
            java.util.concurrent.CountDownLatch replacementTimer=new java.util.concurrent.CountDownLatch(1);
            instrumentation.runOnMainSync(()->new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(replacementTimer::countDown,700));
            assertTrue(replacementTimer.await(5,java.util.concurrent.TimeUnit.SECONDS));
            onView(tag("internal_configuration_save_status")).check(androidx.test.espresso.assertion.ViewAssertions.matches(
                    androidx.test.espresso.matcher.ViewMatchers.withText(com.subhub.app.R.string.remote_autosave_saving)));
            release.countDown();
            await(()->internalTotalMinutes(true) == 87);
            await(()->context.getString(com.subhub.app.R.string.internal_sub_saved).contentEquals(
                    ((android.widget.TextView)tagged(page.get(),"internal_configuration_save_status")).getText()));
            onView(tag("internal_configuration_save_status")).check(androidx.test.espresso.assertion.ViewAssertions.matches(
                    androidx.test.espresso.matcher.ViewMatchers.withText(com.subhub.app.R.string.internal_sub_saved)));
            editInternalTotalLimit("57");
            await(()->internalTotalMinutes(true) == 57);
            nativeBack(page.get());await(()->page.get().isDestroyed());
        }finally{release.countDown();}
    }

    private Intent internalCombinedLimitRoute() {
        Intent limits = authorizedSectionIntent(authorizedProfileIntent(), "limits");
        try (ActivityScenario<Activity> scenario = ActivityScenario.launch(limits)) {
            if (!Boolean.TRUE.equals(internalFixture.data.acknowledged().configuration().get("limits")
                    .get(AppTimerManager.KEY_TOTAL_ENABLED))) {
                onView(withId(R.id.total_limit_enabled)).perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), click());
                await(() -> Boolean.TRUE.equals(internalFixture.data.acknowledged().configuration().get("limits")
                        .get(AppTimerManager.KEY_TOTAL_ENABLED)));
            }
        }
        return authorizedSectionIntent(authorizedProfileIntent(), "limits");
    }

    private int internalTotalMinutes(boolean acknowledged) {
        var record = acknowledged ? internalFixture.data.acknowledged() : internalFixture.data.store.read();
        return ((Number) record.configuration().get("limits").get(AppTimerManager.KEY_TOTAL_MINUTES)).intValue();
    }

    private static void editInternalTotalLimit(String value) {
        onView(withId(R.id.total_limit_minutes)).perform(
                com.subhub.app.NativeUiActions.revealAboveNavigation(), replaceText(value));
    }

    @Test public void failedEndpointCloseStillRestoresInternalGlobalsAndDisposesOwnedHandles() throws Exception {
        seedCleanupTask();
        AssertionError injected=new AssertionError("Injected endpoint close failure");
        OwnedFixtureCleanup cleanup=new OwnedFixtureCleanup();
        closeOwnedFixtures(cleanup,()->{endpoint.close();throw injected;},internalFixture);
        assertSame(injected,assertThrows(AssertionError.class,cleanup::finish));
        assertEquals(0,injected.getSuppressed().length);
        internalFixture.assertOriginalRestored();internalFixture.assertOwnedDisposed();
    }

    @Test public void failedFirstRegistryRestoreStillRestoresOtherRegistriesAndOwnedHandles() throws Exception {
        seedCleanupTask();
        java.util.concurrent.atomic.AtomicInteger attempts=new java.util.concurrent.atomic.AtomicInteger();
        AssertionError injected=new AssertionError("Injected first registry restore failure");
        AssertionError failure=assertThrows(AssertionError.class,()->internalFixture.closeWithRegistryRestore((preferences,original)->{
            if(attempts.getAndIncrement()==0)throw injected;
            SharedPreferenceTestRestore.restore(preferences,original);
        }));
        assertSame(injected,failure);assertEquals(0,failure.getSuppressed().length);
        assertEquals("Every independent registry restoration was attempted",3,attempts.get());
        internalFixture.assertOriginalRestored();internalFixture.assertOwnedDisposed();
    }
    private void seedCleanupTask() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        java.time.LocalDateTime start=java.time.LocalDateTime.now().withSecond(0).withNano(0);
        new com.subhub.app.tasks.TaskRepository(context,DummySubPreview.ID).create(new com.subhub.app.tasks.TaskDefinition(
                "owned_cleanup_task","Owned cleanup","Synthetic teardown witness",start,java.time.ZoneId.systemDefault(),
                300_000,Set.of(),true,false,null));
    }

    @Test public void ownerDataAckRefreshesInternalPresentationWithoutProfileMutation() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        InternalSubData backend=internalFixture.data;
        com.subhub.app.internal.InternalSubRecord record=backend.acknowledged();
        PersonSnapshot before=backend.loadPresentation(context,record);
        long oldRevision=backend.presentationRevisionHint();
        backend.ownerData().submitTask(record.generation,access->access.assessTaskFailure(
                "ui_owned_ack_fixture",com.subhub.app.stats.OwnerObservation.capture(System.currentTimeMillis())))
                .get(10,java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(record,backend.acknowledged());
        assertTrue(backend.presentationRevisionHint()>oldRevision);
        instrumentation.runOnMainSync(()->assertNull(backend.peekPresentation()));
        PersonSnapshot after=backend.loadPresentation(context,record);
        assertNotSame(before,after);assertTrue(after.can(PersonSnapshot.Capability.VIEW_STATS));
        assertEquals(PersonSnapshot.Freshness.CURRENT,after.sync.stats);
        assertEquals(PersonSnapshot.Freshness.UNKNOWN,after.sync.runtime);
        instrumentation.runOnMainSync(()->assertSame(after,backend.peekPresentation()));
        assertFalse(DummySubPreview.toggle(context));
        instrumentation.runOnMainSync(()->assertNull(backend.peekPresentation()));
        assertThrows(SecurityException.class,()->backend.loadPresentation(context,record));
    }

    @Test public void signedInternalStatisticsRouteUsesOnlyInternalSourceAcrossRecreation() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Intent profile=authorizedProfileIntent();
        Map<String,Map<String,?>> before=realPreferences();Map<String,List<String>> rows=endpoint.snapshot();history.capture(true);
        AtomicReference<Intent> route=new AtomicReference<>();
        try(ActivityScenario<PersonActivity> scenario=ActivityScenario.launch(profile)){
            AtomicReference<PersonActivity> host=new AtomicReference<>();scenario.onActivity(host::set);
            await(()->resumed(host.get())&&host.get().hasWindowFocus());
            await(()->tagged(host.get(),"person_tab:stats")!=null);
            Instrumentation.ActivityMonitor monitor=instrumentation.addMonitor(com.subhub.app.stats.StatsActivity.class.getName(),null,false);
            try{
                tapTag("person_tab:stats");
                com.subhub.app.stats.StatsActivity stats=(com.subhub.app.stats.StatsActivity)instrumentation.waitForMonitorWithTimeout(monitor,5000);
                assertNotNull(stats);await(()->resumed(stats)&&stats.hasWindowFocus());
                assertTrue(DummySubPreview.isAllowed(stats));assertNotNull(tagged(stats,"internal_statistics"));
                route.set(new Intent(stats.getIntent()));nativeBack(stats);await(()->resumed(host.get())&&host.get().hasWindowFocus());
            }finally{instrumentation.removeMonitor(monitor);}
        }
        try(ActivityScenario<com.subhub.app.stats.StatsActivity> scenario=ActivityScenario.launch(route.get())){
            AtomicReference<com.subhub.app.stats.StatsActivity> stats=new AtomicReference<>();scenario.onActivity(stats::set);
            await(()->resumed(stats.get())&&stats.get().hasWindowFocus());
            await(() -> stats.get().findViewById(R.id.stats_sessions_more) != null);
            onView(withId(R.id.stats_sessions_more)).perform(com.subhub.app.NativeUiActions.revealAboveNavigation());
            capture(stats.get(), "internal-stats-history-collapsed");
            scenario.onActivity(a -> assertHistoryAction(a, 3, R.string.stats_more_sessions));
            onView(withId(R.id.stats_sessions_more)).perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), click());
            scenario.onActivity(a -> assertHistoryAction(a, 5, R.string.stats_fewer_sessions));
            scenario.recreate();scenario.onActivity(stats::set);await(()->resumed(stats.get())&&stats.get().hasWindowFocus());
            assertTrue(DummySubPreview.isAllowed(stats.get()));assertNotNull(tagged(stats.get(),"internal_statistics"));
            assertInternalStatisticsRows(stats.get());
            await(() -> stats.get().findViewById(R.id.stats_sessions_more) != null);
            scenario.onActivity(a -> assertHistoryAction(a, 5, R.string.stats_fewer_sessions));
            onView(withId(R.id.stats_sessions_more)).perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), click());
            scenario.onActivity(a -> assertHistoryAction(a, 3, R.string.stats_more_sessions));
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(com.subhub.app.R.id.stats_lifetime_summary))
                    .perform(com.subhub.app.NativeUiActions.revealAboveNavigation());
            scenario.onActivity(a -> com.subhub.app.SummaryCounterLayoutWitness.assertResponsive(
                    (android.widget.LinearLayout) tagged(a, "stats_lifetime_counters"), 3));
            capture(stats.get(), "internal-stats-summary");
            for(String field:new String[]{"remote","localFacts"}){
                java.lang.reflect.Field value=com.subhub.app.stats.StatsActivity.class.getDeclaredField(field);value.setAccessible(true);
                assertNull("Internal Stats must not acquire physical or remote facts",value.get(stats.get()));
            }
        }
        assertRejected(new Intent(context,com.subhub.app.stats.StatsActivity.class).putExtra(PersonRoutes.EXTRA_PERSON_ID,DummySubPreview.ID.value()));
        assertRealState(before,rows);
    }

    private void assertInternalStatisticsRows(Activity stats) {
        com.subhub.app.stats.StatsSnapshot snapshot = internalFixture.data
                .loadRuntimePresentation(context, internalFixture.data.acknowledged()).statistics();
        String sessions = java.text.NumberFormat.getIntegerInstance().format(snapshot.getSessions());
        int days = snapshot.getCurrentStreak();
        String streak = stats.getResources().getQuantityString(com.subhub.app.R.plurals.stats_days_value, days, days);
        await(() -> hasLifetimeCounter(tagged(stats, "stats_lifetime_counters"),
                        stats.getString(com.subhub.app.R.string.stats_sessions), sessions)
                && hasStatisticsRow(stats.findViewById(com.subhub.app.R.id.stats_totals_details),
                        stats.getString(com.subhub.app.R.string.statistics_current_streak), streak));
    }

    private static boolean hasLifetimeCounter(View container, String label, String value) {
        if (!(container instanceof ViewGroup row)) return false;
        for (int index = 0; index < row.getChildCount(); index++) {
            if (row.getChildAt(index) instanceof ViewGroup cell && cell.getChildCount() == 2
                    && hasText(cell.getChildAt(0), value) && hasText(cell.getChildAt(1), label)) return true;
        }
        return false;
    }

    private static void assertHistoryAction(Activity stats, int expectedRows, int label) {
        android.widget.Button action = stats.findViewById(R.id.stats_sessions_more);
        assertNotNull(action);
        assertEquals(stats.getString(label), action.getText().toString());
        assertTrue(action.isEnabled() && action.hasOnClickListeners());
        android.widget.LinearLayout.LayoutParams params = (android.widget.LinearLayout.LayoutParams) action.getLayoutParams();
        assertEquals("History action uses the shared top margin",
                stats.getResources().getDimensionPixelSize(R.dimen.ui_gap_control), params.topMargin);
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, params.width);
        assertTrue(action.getMinHeight() >= Math.round(48 * stats.getResources().getDisplayMetrics().density));
        ViewGroup historyCard = (ViewGroup) action.getParent();
        int rows = 0;
        for (int i = 0; i < historyCard.getChildCount(); i++) {
            if ("stats:session".equals(historyCard.getChildAt(i).getTag())) rows++;
        }
        assertEquals(expectedRows, rows);
    }

    private static boolean hasStatisticsRow(View container, String label, String value) {
        if (!(container instanceof ViewGroup group)) return false;
        for (int index = 0; index < group.getChildCount(); index++) {
            if (group.getChildAt(index) instanceof android.widget.LinearLayout row
                    && row.getOrientation() == android.widget.LinearLayout.HORIZONTAL
                    && row.getChildCount() == 2
                    && hasText(row.getChildAt(0), label) && hasText(row.getChildAt(1), value)) return true;
        }
        return false;
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void internalPopupEditorDoesNotQueuePhysicalPreviewStatus() throws Exception {
        assertTrue(DummySubPreview.toggle(context));
        Intent atmosphereRoute = authorizedSectionIntent(authorizedProfileIntent(), "atmosphere");
        try (ActivityScenario<com.subhub.app.atmosphere.AtmosphereActivity> scenario =
                     ActivityScenario.launch(atmosphereRoute)) {
            AtomicReference<com.subhub.app.atmosphere.AtmosphereActivity> atmosphere = new AtomicReference<>();
            scenario.onActivity(atmosphere::set);
            await(() -> resumed(atmosphere.get()));
            Map<String, Map<String, ?>> before = realPreferences();
            Map<String, List<String>> rows = endpoint.snapshot();
            history.capture(true);
            previewTransportBaseline = endpoint.transportCalls();

            tapTag("atmosphere_header:popup");
            assertInternalBackend(atmosphere.get());
            instrumentation.runOnMainSync(() -> {
                Activity page = atmosphere.get();
                assertTrue(resumed(page));
                assertAtmospherePanel(page, "popup");
                assertEquals(View.GONE, page.findViewById(R.id.button_preview).getVisibility());
                assertEquals(View.GONE, page.findViewById(R.id.button_stop).getVisibility());
                View saveStatus = tagged(page, "internal_configuration_save_status");
                assertNotNull("Popup retains its autosave feedback view", saveStatus);
                assertEquals("The idle Popup editor should not show a save confirmation",
                        View.GONE, saveStatus.getVisibility());
                try {
                    Object panels = privateField(page, "panels");
                    Object popup = privateField(panels, "popup");
                    android.os.Handler handler = (android.os.Handler) privateField(popup, "ui");
                    assertFalse("Internal Popup must not queue physical preview status",
                            handler.hasCallbacks((Runnable) privateField(popup, "statusUpdater")));
                } catch (ReflectiveOperationException inaccessible) {
                    throw new AssertionError(inaccessible);
                }
            });
            capture(atmosphere.get(), "internal-popup-preview-status");
            assertRealState(before, rows);
        }
    }

    @Test public void internalTaskNoticeRouteRejectsLockedControllerAndRetiredGeneration() throws Exception {
        assertTrue(DummySubPreview.toggle(context));String generation=internalFixture.data.acknowledged().generation;
        Intent original=DummySubPreview.taskNotificationIntent(context,generation);
        try(ActivityScenario<com.subhub.app.tasks.TasksActivity> scenario=ActivityScenario.launch(original)){
            AtomicReference<com.subhub.app.tasks.TasksActivity> page=new AtomicReference<>();scenario.onActivity(page::set);
            await(()->resumed(page.get())&&page.get().hasWindowFocus());assertTrue(DummySubPreview.isAllowed(page.get()));
        }
        ControllerPinManager.enterSubMode();
        assertRejected(original);
        assertRejected(DummySubPreview.taskNotificationIntent(context,generation));
        assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(context,"2468"));
        assertRejected(original); // Unlocking again does not renew a route from the old controller epoch.
        Intent current=DummySubPreview.taskNotificationIntent(context,generation);
        assertFalse(DummySubPreview.toggle(context));assertTrue(DummySubPreview.toggle(context));
        assertRejected(current);
        assertThrows(SecurityException.class,()->DummySubPreview.taskNotificationIntent(context,generation));
    }

    private Intent authorizedProfileIntent() {
        try (ActivityScenario<PeopleActivity> scenario = ActivityScenario.launch(PeopleActivity.class)) {
            AtomicReference<PeopleActivity> host = new AtomicReference<>(); scenario.onActivity(host::set);
            await(() -> resumed(host.get()));
            Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(PersonActivity.class.getName(), null, false);
            try {
                instrumentation.runOnMainSync(() -> DummySubPreview.open(host.get()));
                PersonActivity page = (PersonActivity) instrumentation.waitForMonitorWithTimeout(monitor, 5000);
                assertNotNull(page); await(() -> resumed(page));
                Intent route = new Intent(page.getIntent());
                instrumentation.runOnMainSync(page::finish); await(() -> resumed(host.get()));
                return route;
            } finally { instrumentation.removeMonitor(monitor); }
        }
    }
    private Intent authorizedSectionIntent(Intent profile, String section) {
        try (ActivityScenario<PersonActivity> scenario = ActivityScenario.launch(profile)) {
            AtomicReference<PersonActivity> host = new AtomicReference<>(); scenario.onActivity(host::set);
            await(() -> resumed(host.get()));
            await(() -> tagged(host.get(), "person_tab:contracts") != null);
            tapTag("person_tab:contracts");
            Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(PersonRoutes.sectionActivity(section).getName(), null, false);
            try {
                openContractEditor(host.get(), section);
                Activity page = instrumentation.waitForMonitorWithTimeout(monitor, 5000);
                assertNotNull(page); await(() -> resumed(page));
                Intent route = new Intent(page.getIntent());
                nativeBack(page); await(() -> resumed(host.get()));
                return route;
            } finally { instrumentation.removeMonitor(monitor); }
        }
    }
    private void assertRejected(Intent route) {
        try (ActivityScenario<Activity> scenario = ActivityScenario.launch(route)) {
            long deadline = SystemClock.uptimeMillis() + 5000;
            while (scenario.getState() != androidx.lifecycle.Lifecycle.State.DESTROYED && SystemClock.uptimeMillis() < deadline)
                SystemClock.sleep(20);
            assertEquals("Untrusted preview route must finish", androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.getState());
        }
    }
    private void openContractEditor(Activity profile, String section) {
        String route = "person_section:" + section;
        await(() -> tagged(profile, route) != null);
        tapTag(route);
    }
    private void tapTag(String value) {
        onView(tag(value)).perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), click());
    }
    private static void assertAtmospherePanel(Activity page, String open) {
        for (String section : new String[]{"subliminal", "popup", "gag"}) {
            assertEquals(section.equals(open) ? View.VISIBLE : View.GONE,
                    tagged(page, "atmosphere_panel:" + section).getVisibility());
        }
    }
    private void nativeBack(Activity page) {
        Rect back = backBounds(page); long down = pointer(MotionEvent.ACTION_DOWN, 0, back.centerX(), back.centerY());
        pointer(MotionEvent.ACTION_UP, down, back.centerX(), back.centerY());
    }
    private void assertNativeSection(Activity page, String section) {
        instrumentation.runOnMainSync(() -> {
            assertTrue("Settings keep their authorized preview identity", DummySubPreview.isAllowed(page));
            assertEquals(PersonRoutes.sectionActivity(section), page.getClass());
            assertScopedControls(page.findViewById(android.R.id.content));
            int witness;
            switch (section) {
                case "censor": witness = com.subhub.app.R.id.switch_border; break;
                case "limits": witness = com.subhub.app.R.id.total_limit_enabled; break;
                case "wallet": witness = com.subhub.app.R.id.wallet_editor; break;
                case "atmosphere": witness = com.subhub.app.R.id.whispers_card; break;
                default: throw new AssertionError("Unexpected editor " + section);
            }
            assertNotNull("Normal native layout is present: " + section, page.findViewById(witness));

        });
        assertInternalBackend(page);
    }
    private static boolean hasText(View view, String expected) {
        if (view instanceof android.widget.TextView && expected.contentEquals(((android.widget.TextView) view).getText())) return true;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++)
            if (hasText(((ViewGroup) view).getChildAt(i), expected)) return true;
        return false;
    }
    private void assertInternalBackend(Activity page) {
        instrumentation.runOnMainSync(() -> {
            com.subhub.app.configuration.FeatureEditorSession session = com.subhub.app.configuration.FeatureEditorSession.scope(page);
            assertNotNull("An explicit internal scope is attached", session);
            assertTrue(com.subhub.app.configuration.FeatureEditorSession.internal(page));
            assertNull("Internal editor never holds a peer", session.peer);
            Context draft = com.subhub.app.configuration.FeatureEditorSession.context(page);
            assertTrue(draft instanceof com.subhub.app.internal.InternalSubContext);
            long controllerBefore = ControllerPinManager.domWorkspaceRevision();
            View latentRole = PrimaryHeader.editLockButton(page.findViewById(android.R.id.content));
            if (latentRole != null) latentRole.performClick();
            assertEquals("Hidden scoped role controls have no physical command capability", controllerBefore,
                    ControllerPinManager.domWorkspaceRevision());
            assertTrue(ControllerPinManager.isDomWorkspaceUnlocked());
            assertThrows(SecurityException.class, () -> draft.getSharedPreferences("subhub_controller_auth", 0));
            assertThrows(SecurityException.class, () -> draft.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0)
                    .edit().putString("controller_pin_hash", "forbidden").commit());
            assertThrows(SecurityException.class, () -> draft.getContentResolver());
            assertThrows(SecurityException.class, () -> draft.getDatabasePath("must-not-open.db"));
            try {
                java.lang.reflect.Field feature = session.getClass().getDeclaredField("feature"); feature.setAccessible(true);
                assertNull("Internal editing must not acquire a transport endpoint", feature.get(session));
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        });
    }
    private void browseCensorDetails(Activity censor) throws Exception {
        int[][] disclosures = {{com.subhub.app.R.id.button_appearance_details, com.subhub.app.R.id.appearance_content},
                {com.subhub.app.R.id.button_capture_details, com.subhub.app.R.id.capture_options_content}};
        for (int[] disclosure : disclosures) {
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(disclosure[0]))
                    .perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), click());
            instrumentation.runOnMainSync(() -> {
                assertEquals(View.VISIBLE, censor.findViewById(disclosure[1]).getVisibility());
                assertScopedControls(censor.findViewById(disclosure[1]));
            });
        }
        Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(
                com.subhub.app.settings.CensorPresetsActivity.class.getName(), null, false);
        try {
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(com.subhub.app.R.id.button_censor_presets))
                    .perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), click());
            Activity presets = instrumentation.waitForMonitorWithTimeout(monitor, 5000);
            assertNotNull(presets); await(() -> resumed(presets)); assertInternalBackend(presets);
            AtomicReference<Rect> save = new AtomicReference<>();
            instrumentation.runOnMainSync(() -> {
                View button = tagged(presets, "preset:save"); assertNotNull(button); assertTrue(button.isEnabled());
                Rect bounds = new Rect(); assertTrue(button.getGlobalVisibleRect(bounds)); save.set(bounds);
            });
            Rect bounds = save.get(); long down = pointer(MotionEvent.ACTION_DOWN, 0, bounds.centerX(), bounds.centerY());
            pointer(MotionEvent.ACTION_UP, down, bounds.centerX(), bounds.centerY());
            onView(androidx.test.espresso.matcher.ViewMatchers.withText(android.R.string.cancel)).perform(click());
            await(() -> resumed(presets) && presets.hasWindowFocus());
            capture(presets, "dummy-preview-presets");
            Activity recreatedPresets = exerciseNestedRecreation(presets, censor);
            nativeBack(recreatedPresets); await(() -> resumed(censor));
            // Return to the normal section's first visible controls for the retained frame.
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(com.subhub.app.R.id.button_appearance_details))
                    .perform(com.subhub.app.NativeUiActions.revealAboveNavigation());
        } finally { instrumentation.removeMonitor(monitor); }
    }
    private static Object privateField(Object target, String name) throws ReflectiveOperationException {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private void browseAtmosphere(Activity atmosphere) throws Exception {
        instrumentation.runOnMainSync(() -> {
            assertAtmospherePanel(atmosphere, "subliminal");
            assertEquals(View.GONE, atmosphere.findViewById(R.id.whispers_advanced_button).getVisibility());
            assertEquals(View.VISIBLE, atmosphere.findViewById(R.id.advanced_panel).getVisibility());
            assertTrue(atmosphere.findViewById(R.id.custom_phrases).isShown());
        });
        exerciseNativeInput(atmosphere);
        attemptMaterialSlider(atmosphere);
        capture(atmosphere, "dummy-preview-subliminal");

        tapTag("atmosphere_header:popup");
        tapTag("atmosphere_header:popup");
        instrumentation.runOnMainSync(() -> {
            assertTrue(resumed(atmosphere));
            assertAtmospherePanel(atmosphere, "popup");
            assertEquals(View.GONE, atmosphere.findViewById(R.id.button_advanced_details).getVisibility());
            assertEquals(View.VISIBLE, atmosphere.findViewById(R.id.dynamic_settings).getVisibility());
            assertEquals(View.GONE, atmosphere.findViewById(R.id.button_preview).getVisibility());
        });
        attemptMaterialSlider(atmosphere);
        capture(atmosphere, "dummy-preview-popup");

        tapTag("atmosphere_header:gag");
        instrumentation.runOnMainSync(() -> {
            assertTrue(resumed(atmosphere));
            assertAtmospherePanel(atmosphere, "gag");
            assertEquals(View.GONE, atmosphere.findViewById(R.id.gag_rules_button).getVisibility());
            assertFalse(atmosphere.findViewById(R.id.gag_interval).isShown());
            assertFalse(atmosphere.findViewById(R.id.gag_words).isShown());
            assertNull(atmosphere.findViewById(R.id.gag_keyboard_settings));
        });
        String synthetic = "fixture replacement";
        onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.gag_replacements))
                .perform(com.subhub.app.NativeUiActions.revealAboveNavigation(),
                        androidx.test.espresso.action.ViewActions.replaceText(synthetic),
                        androidx.test.espresso.action.ViewActions.closeSoftKeyboard());
        await(() -> {
            Map<String, Object> rules = internalFixture.data.store.read().configuration().get("gag");
            return rules != null && synthetic.equals(rules.get("replacements"));
        });
        tapTag("atmosphere_header:subliminal");
        instrumentation.runOnMainSync(() -> assertAtmospherePanel(atmosphere, "subliminal"));
    }

    private Activity exerciseNestedRecreation(Activity original, Activity parent) {
        await(() -> resumed(original));
        AtomicReference<Activity> replacement = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger task = new java.util.concurrent.atomic.AtomicInteger();
        AtomicReference<Intent> route = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            task.set(original.getTaskId()); route.set(new Intent(original.getIntent()));
            assertEquals("Nested child remains in its existing parent's task", task.get(), parent.getTaskId());
            assertFalse(parent.isFinishing()); assertFalse(parent.isDestroyed());
        });
        androidx.test.runner.lifecycle.ActivityLifecycleCallback observer = (activity, stage) -> {
            if (stage == Stage.RESUMED && activity != original
                    && activity.getClass() == original.getClass() && activity.getTaskId() == task.get())
                replacement.set(activity);
        };
        try {
            instrumentation.runOnMainSync(() -> {
                ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(observer);
                // Recreate the actual open child. A new ActivityScenario launch owns a separate
                // launch/cleanup lifecycle and cannot verify this retained parent's back stack.
                original.recreate();
            });
            await(() -> original.isDestroyed() && replacement.get() != null && resumed(replacement.get()));
            Activity page = replacement.get();
            instrumentation.runOnMainSync(() -> {
                assertNotSame("Recreation must replace the original child", original, page);
                assertEquals(original.getClass(), page.getClass());
                assertEquals(task.get(), page.getTaskId());
                assertEquals(route.get().getStringExtra(PersonRoutes.EXTRA_PERSON_ID),
                        page.getIntent().getStringExtra(PersonRoutes.EXTRA_PERSON_ID));
                assertEquals(route.get().getStringExtra("section"), page.getIntent().getStringExtra("section"));
                assertTrue("Recreated child keeps the authorized preview route", DummySubPreview.isAllowed(page));
                assertFalse("The existing parent must survive child recreation", parent.isDestroyed());
                assertFalse(parent.isFinishing());
                assertScopedControls(page.findViewById(android.R.id.content));
            });
            assertInternalBackend(page);
            if (page instanceof com.subhub.app.atmosphere.GagActivity) {
                exerciseNativeInput(page);
            } else if (!(page instanceof com.subhub.app.settings.CensorPresetsActivity)) {
                exerciseNativeInput(page); attemptMaterialSlider(page);
            } else instrumentation.runOnMainSync(() -> assertTrue(tagged(page, "preset:save").isEnabled()));
            return page;
        } finally {
            instrumentation.runOnMainSync(() -> ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(observer));
        }
    }
    private void attemptMaterialSlider(Activity page) {
        AtomicReference<com.google.android.material.slider.Slider> slider = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> slider.set(findSlider(page.findViewById(android.R.id.content))));
        assertNotNull("Normal atmosphere renderer includes its Material Slider", slider.get());
        onView(org.hamcrest.Matchers.sameInstance((View) slider.get()))
                .perform(com.subhub.app.NativeUiActions.revealAboveNavigation());
        AtomicReference<Rect> bounds = new AtomicReference<>(); AtomicReference<Float> value = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            assertTrue(slider.get().isEnabled()); value.set(slider.get().getValue());
            Rect rect = new Rect(); assertTrue(slider.get().getGlobalVisibleRect(rect)); bounds.set(rect);
        });
        Rect rect = bounds.get(); long down = pointer(MotionEvent.ACTION_DOWN, 0, rect.left + 4, rect.centerY());
        pointer(MotionEvent.ACTION_MOVE, down, rect.right - 4, rect.centerY());
        pointer(MotionEvent.ACTION_UP, down, rect.right - 4, rect.centerY());
        instrumentation.runOnMainSync(() -> { assertTrue(slider.get().isEnabled()); slider.get().setValue(value.get()); });
    }
    private static com.google.android.material.slider.Slider findSlider(View view) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (view instanceof com.google.android.material.slider.Slider) return (com.google.android.material.slider.Slider) view;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            com.google.android.material.slider.Slider found = findSlider(((ViewGroup) view).getChildAt(i)); if (found != null) return found;
        }
        return null;
    }
    /** Use native focus/touch without inventing an unknown input for a conditional settings control. */
    private void exerciseNativeInput(Activity page) {
        AtomicReference<View> selected = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> selected.set(firstVisibleControl(page.findViewById(android.R.id.content))));
        if (selected.get() == null) return; // Conditional settings may have no enabled input until a choice is selected.
        assertTrue(com.subhub.app.configuration.FeatureEditorSession.canEdit((androidx.appcompat.app.AppCompatActivity) page,
                page.getIntent().getStringExtra("section")));
        onView(org.hamcrest.Matchers.sameInstance(selected.get())).perform(com.subhub.app.NativeUiActions.revealAboveNavigation());
        assertInternalBackend(page);
    }
    private static View firstVisibleControl(View view) {
        Rect bounds = new Rect();
        if (isControl(view) && view.isShown() && view.getGlobalVisibleRect(bounds) && bounds.height() >= 24) return view;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            View found = firstVisibleControl(((ViewGroup) view).getChildAt(i)); if (found != null) return found;
        }
        return null;
    }
    private static boolean isControl(View view) {
        return view instanceof EditText || view instanceof CompoundButton || view instanceof SeekBar || view instanceof Spinner
                || view instanceof com.google.android.material.slider.Slider;
    }
    private static String controlValue(View view) {
        if (view instanceof CompoundButton) return Boolean.toString(((CompoundButton) view).isChecked());
        if (view instanceof SeekBar) return Integer.toString(((SeekBar) view).getProgress());
        if (view instanceof Spinner) return Integer.toString(((Spinner) view).getSelectedItemPosition());
        if (view instanceof com.google.android.material.slider.Slider)
            return Float.toString(((com.google.android.material.slider.Slider) view).getValue());
        return ((EditText) view).getText().toString();
    }

    private void capture(Activity activity, String name) throws Exception {
        capture(() -> activity.getWindow().getDecorView(), name);
    }

    private void capture(Supplier<View> view, String name) throws Exception {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            java.util.concurrent.CountDownLatch frame = new java.util.concurrent.CountDownLatch(1);
            instrumentation.runOnMainSync(() -> {
                View root = view.get(); assertTrue(root.isHardwareAccelerated());
                root.getViewTreeObserver().registerFrameCommitCallback(frame::countDown); root.invalidate();
            });
            assertTrue("Fresh native frame", frame.await(5, java.util.concurrent.TimeUnit.SECONDS));
        }
        android.graphics.Bitmap pixels = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_USE_ACCESSIBILITY).takeScreenshot();
        assertNotNull(pixels);
        String run = InstrumentationRegistry.getArguments().getString("evidence_run", "dummy-preview");
        assertTrue(run.matches("[a-zA-Z0-9-]+"));
        java.io.File directory = new java.io.File(context.getFilesDir(), "ui-v3/" + run);
        assertTrue(directory.isDirectory() || directory.mkdirs());
        try (java.io.FileOutputStream output = new java.io.FileOutputStream(new java.io.File(directory, name + ".png"))) {
            assertTrue(pixels.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output));
        } finally { pixels.recycle(); }
    }

    private PairingActivity openConnection(Activity host) {
        await(() -> resumed(host));
        Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(PairingActivity.class.getName(), null, false);
        try {
            instrumentation.runOnMainSync(() -> new RemoteUi().openPairing(host, true));
            PairingActivity page = (PairingActivity) instrumentation.waitForMonitorWithTimeout(monitor, 5000);
            assertNotNull(page); await(() -> resumed(page) && tagged(page, "pairing_invitation_loading") == null); return page;
        } finally { instrumentation.removeMonitor(monitor); }
    }
    private Rect backBounds(Activity activity) {
        await(() -> resumed(activity));
        AtomicReference<View> target = new AtomicReference<>();
        AtomicReference<android.widget.ScrollView> viewport = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            View back = PrimaryHeader.backButton(activity.findViewById(android.R.id.content));
            assertNotNull(back); target.set(back);
            for (android.view.ViewParent parent = back.getParent(); parent != null; parent = parent.getParent())
                if (parent instanceof android.widget.ScrollView) {
                    viewport.set((android.widget.ScrollView) parent); break;
                }
        });
        // Normal settings headers scroll with their page. Reveal the actual Back control after
        // inspecting lower settings, without changing its visibility or invoking its listener.
        if (viewport.get() != null) onView(org.hamcrest.Matchers.sameInstance(target.get()))
                .perform(com.subhub.app.NativeUiActions.revealAboveNavigation());
        await(() -> resumed(activity));
        AtomicReference<Rect> result = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            assertTrue("Back input requires the same foreground Activity", resumed(activity));
            View back = target.get();
            assertSame(back, PrimaryHeader.backButton(activity.findViewById(android.R.id.content)));
            Rect bounds = new Rect();
            assertTrue(back.getGlobalVisibleRect(bounds)); assertEquals(back.getWidth(), bounds.width());
            assertEquals(back.getHeight(), bounds.height());
            Rect window = new Rect(); back.getWindowVisibleDisplayFrame(window);
            assertTrue("Back must clear the visible window's system/IME boundaries", window.contains(bounds));
            if (viewport.get() != null) {
                Rect visible = new Rect(); assertTrue(viewport.get().getGlobalVisibleRect(visible));
                assertTrue("Back must be fully inside its visible scroll viewport", visible.contains(bounds));
            }
            View navigation = activity.findViewById(com.subhub.app.R.id.bottom_navigation);
            Rect nav = new Rect();
            if (navigation != null && navigation.getGlobalVisibleRect(nav))
                assertTrue("Back must clear floating navigation", bounds.bottom <= nav.top);
            result.set(bounds);
        }); return result.get();
    }
    private long pointer(int action, long down, float x, float y) {
        long now = SystemClock.uptimeMillis(); if (down == 0) down = now;
        MotionEvent event = MotionEvent.obtain(down, now, action, x, y, 0); event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try { assertTrue(instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_USE_ACCESSIBILITY).injectInputEvent(event, true)); }
        finally { event.recycle(); } return down;
    }
    private Set<String> preferenceStores() {
        Set<String> names = new TreeSet<>(Arrays.asList(STORES));
        java.io.File folder = new java.io.File(context.getApplicationInfo().dataDir, "shared_prefs");
        java.io.File[] files = folder.listFiles();
        if (files != null) for (java.io.File file : files) if (file.getName().endsWith(".xml"))
            names.add(file.getName().substring(0, file.getName().length() - 4));
        return names;
    }
    private Map<String, Map<String, ?>> realPreferences() {
        Map<String, Map<String, ?>> result = new LinkedHashMap<>();
        for (String store : preferenceStores()) if (!store.equals("subhub_dummy_preview") && !store.equals("subhub_internal_registry") && !store.equals("subhub_internal_tasks_registry")) {
            Map<String, ?> values = new LinkedHashMap<>(context.getSharedPreferences(store, 0).getAll());
            if (!values.isEmpty()) result.put(store, values);
        }
        return result;
    }
    private void assertRealState(Map<String, Map<String, ?>> before, Map<String, List<String>> rows) throws Exception {
        assertTrue("Preview must not change profiles, settings, relationships or consent", before.equals(realPreferences()));
        assertRuntimeStateUnchanged(rows);
    }
    private void assertStateAfterNormalRosterReturn(Map<String, Map<String, ?>> before,
            Map<String, List<String>> rows) throws Exception {
        // The real roster re-acknowledges the relationship journal on each provider read.
        // Only that disk-barrier UUID may change; formal_seen, operation and every other value remain checked.
        assertTrue("Normal roster return may only refresh the relationship journal write witness",
                withoutRosterWriteWitness(before).equals(withoutRosterWriteWitness(realPreferences())));
        assertRuntimeStateUnchanged(rows);
    }
    private static Map<String, Map<String, ?>> withoutRosterWriteWitness(Map<String, Map<String, ?>> values) {
        Map<String, Map<String, ?>> result = new LinkedHashMap<>(values);
        String store = "subhub_relationship_presentation";
        if (values.containsKey(store)) {
            Map<String, Object> journal = new LinkedHashMap<>(values.get(store));
            journal.remove("write_witness");
            result.put(store, journal);
        }
        return result;
    }
    private void assertRuntimeStateUnchanged(Map<String, List<String>> rows) throws Exception {
        assertTrue("Preview must not create peer, invitation, session, configuration or receipt rows", rows.equals(endpoint.snapshot()));
        assertEquals("Actual SQLite write audit remains unchanged", rows.get("preview_write_audit").size(), endpoint.writeCount());
        if (previewTransportBaseline >= 0)
            assertEquals("Preview cannot invoke transport commands or invitation/network operations", previewTransportBaseline, endpoint.transportCalls());
        history.assertUnchanged();
        assertFalse(LocalSessionControls.isActive(context));
    }
    private static void assertScopedControls(View view) {
        assertNotNull("Native layout remains present", view);
    }
    private static View tagged(Activity activity, String tag) { return activity.findViewById(android.R.id.content).findViewWithTag(tag); }
    private static org.hamcrest.Matcher<View> tag(String value) { return withTagValue(is((Object) value)); }
    private static boolean resumed(Activity activity) {
        return !activity.isFinishing() && !activity.isDestroyed() && activity.hasWindowFocus()
                && ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(activity) == Stage.RESUMED;
    }
    private void await(BooleanSupplier condition) {
        long end = SystemClock.uptimeMillis() + 10000;
        do { AtomicBoolean ready = new AtomicBoolean(); instrumentation.runOnMainSync(() -> ready.set(condition.getAsBoolean()));
            if (ready.get()) return; SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < end);
        fail("Native preview UI did not reach the expected state");
    }
}
