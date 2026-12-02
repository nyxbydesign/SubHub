package com.subhub.app.onboarding;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.*;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.*;
import static org.junit.Assert.*;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.os.SystemClock;
import android.widget.EditText;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.test.core.app.ActivityScenario;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import com.subhub.app.MainActivity;
import com.subhub.app.R;
import com.subhub.app.UiRefreshWitness;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.people.ProfileData;
import com.subhub.app.people.ProfileStore;
import com.subhub.app.security.*;
import com.subhub.app.settings.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.*;

public class OnboardingAndroidTest {
    @Rule public final KeyholderPresentationAndroidTest.IntegrationFixture integration =
            new KeyholderPresentationAndroidTest.IntegrationFixture();
    @Rule public final UiAutomationStateRule automation = new UiAutomationStateRule();
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private Map<String, ?> penance;
    private Map<String, ?> profiles;

    @Before public void newFixture() {
        assertFalse(com.subhub.app.people.LocalSessionControls.isActive(context));
        assertFalse(new AppModeManager(context).isArmed());
        penance = new LinkedHashMap<>(context.getSharedPreferences(com.subhub.app.penance.PenanceManager.PREFS_NAME, 0).getAll());
        profiles = new LinkedHashMap<>(context.getSharedPreferences("subhub_profile_names", 0).getAll());
        context.getSharedPreferences("subhub_onboarding", 0).edit().clear().commit();
        context.getSharedPreferences("subhub_controller_auth", 0).edit().clear().commit();
        context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0).edit()
                .remove("controller_pin_salt").remove("controller_pin_hash")
                .remove("controller_keyholder_optional").remove("has_seen_onboarding")
                .putString(DeviceRolePreferences.KEY_MODE, DeviceRolePreferences.Mode.BOTH.name()).commit();
        ControllerPinManager.enterSubMode();
    }
    @After public void restore() {
        SharedPreferenceTestRestore.restore(context.getSharedPreferences(com.subhub.app.penance.PenanceManager.PREFS_NAME, 0), penance);
        SharedPreferenceTestRestore.restore(context.getSharedPreferences("subhub_profile_names", 0), profiles);
    }

    @Test public void firstLaunchStartsTourAndSkipIsPersistentWithoutForcingAKey() {
        assertTrue(OnboardingState.shouldStart(context));
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        context.startActivity(new Intent(context, MainActivity.class).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        assertTrue(device.wait(Until.hasObject(By.res("com.subhub.app", "onboarding_role_choice")), 8000));
        onView(withId(R.id.tour_next)).check(matches(org.hamcrest.Matchers.not(isEnabled())));
        onView(withId(R.id.tour_next)).check((view, failure) -> {
            if (failure != null) throw failure;
            assertEquals(context.getColor(R.color.text_muted), ((TextView) view).getCurrentTextColor());
        });
        onView(withTagValue(org.hamcrest.Matchers.is("device_role:SUB_ONLY"))).perform(scrollTo(), click());
        onView(withId(R.id.tour_next)).check((view, failure) -> {
            if (failure != null) throw failure;
            assertTrue(view.isEnabled());
            assertEquals(context.getColor(R.color.text_primary), ((TextView) view).getCurrentTextColor());
        }).perform(click());
        onView(withId(R.id.tour_skip)).perform(click());
        onView(withId(R.id.tour_step_title)).check(matches(withText(R.string.onboarding_profile_title)));
        assertFalse(OnboardingState.completed(context));
        onView(withTagValue(org.hamcrest.Matchers.is("setup_profile_name"))).perform(scrollTo(), replaceText("Discarded"));
        onView(withId(R.id.tour_skip)).check(matches(withText(R.string.onboarding_profile_skip))).perform(click());
        assertTrue(device.wait(Until.hasObject(By.res("com.subhub.app", "nav_home")), 8000));
        assertTrue(OnboardingState.completed(context)); assertFalse(OnboardingState.shouldStart(context));
        assertFalse(ControllerPinManager.hasCredentials(context)); assertTrue(ControllerPinManager.allowsUnkeyedAccess(context));
        assertFalse(new AppModeManager(context).isArmed());
        assertEquals(profiles, context.getSharedPreferences("subhub_profile_names", 0).getAll());
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void selectedAppsAndSavedStyleSurviveRecreationAndFinishWithoutStartingService() throws Exception {
        new FeatureModuleManager(context).save(true, true, true, false);
        new SettingsRepository(context).saveAppearance(CensorAppearance.Type.BLUR, 71, false, false);
        AppModeManager mode = new AppModeManager(context);
        mode.setAllAppsEnabled(false);
        Set<String> selected = Set.of("com.android.chrome", "com.android.camera2");
        mode.saveIncludedPackages(selected);
        try (ActivityScenario<OnboardingActivity> tour = ActivityScenario.launch(OnboardingActivity.class)) {
            OnboardingTestSupport.choose(tour, DeviceRolePreferences.Mode.SUB_ONLY);
            assertEquals("sub_connect_dom", OnboardingTestSupport.pageId(tour));
            onView(withId(R.id.tour_next)).perform(click());
            assertEquals("sub_tasks", OnboardingTestSupport.pageId(tour));
            onView(withId(R.id.tour_next)).perform(click());
            assertEquals("sub_allowed_features", OnboardingTestSupport.pageId(tour));
            tour.recreate(); assertEquals("sub_allowed_features", OnboardingTestSupport.pageId(tour));
            tour.onActivity(activity -> {
                assertNull(activity.findViewById(R.id.app_list));
                TextView next = activity.findViewById(R.id.tour_next);
                assertTrue(next.isEnabled());
                assertEquals(activity.getColor(R.color.text_primary), next.getCurrentTextColor());
            });
            capture(tour, "tour-allowed-features");
            OnboardingTestSupport.goTo(tour, "device_permissions", DeviceRolePreferences.Mode.SUB_ONLY);
            onView(withId(R.id.tour_next)).perform(click());
            assertEquals(OnboardingFlow.PROFILE, OnboardingTestSupport.pageId(tour));
            onView(withId(R.id.tour_next)).check(matches(withText(R.string.onboarding_profile_save_finish)));
            assertProfileOpensForReading(tour);
            onView(withTagValue(org.hamcrest.Matchers.is("setup_profile_name"))).perform(scrollTo(), click());
            awaitProfileKeyboard(tour, true);
            tour.onActivity(activity -> assertTrue(editProfileField(activity, "name").hasFocus()));
            tour.onActivity(activity -> {
                editProfileField(activity, "name").setText("Alex");
                editProfileField(activity, "gender").setText("Nonbinary");
                editProfileField(activity, "age").setText("131");
                editProfileField(activity, "about").setText("Collects stamps");
            });
            assertEquals(profiles, context.getSharedPreferences("subhub_profile_names", 0).getAll());
            tour.recreate();
            assertEquals(OnboardingFlow.PROFILE, OnboardingTestSupport.pageId(tour));
            assertProfileOpensForReading(tour);
            onView(withId(R.id.button_back)).perform(click());
            assertEquals("device_permissions", OnboardingTestSupport.pageId(tour));
            onView(withId(R.id.tour_next)).perform(click());
            onView(withId(R.id.tour_next)).perform(click());
            assertFalse(OnboardingState.completed(context));
            tour.onActivity(activity -> {
                assertEquals(activity.getString(R.string.profile_age_invalid),
                        editProfileField(activity, "age").getError().toString());
                editProfileField(activity, "age").setText("31");
            });
            onView(withId(R.id.tour_next)).perform(click());
        }
        ProfileData profile = ProfileStore.load(context, false);
        assertEquals("Alex", profile.name);
        assertEquals("Nonbinary", profile.gender);
        assertEquals(31, profile.age);
        assertEquals("Collects stamps", profile.about);
        assertTrue(new FeatureModuleManager(context).isWalletEnabled());
        assertEquals(selected, new AppModeManager(context).getIncludedPackages());
        assertEquals(CensorAppearance.Type.BLUR, new SettingsRepository(context).loadAppearance().getType());
        assertFalse(new AppModeManager(context).isArmed()); assertFalse(ControllerPinManager.hasCredentials(context));
    }

    @Test public void replayDoesNotResetSavedChoices() {
        new FeatureModuleManager(context).save(false, true, false, true);
        ControllerPinManager.useWithoutKeyholder(context); OnboardingState.complete(context);
        new SettingsRepository(context).saveAppearance(CensorAppearance.Type.GLITCH, 71, false, false);
        Map<String, ?> onboarding = new LinkedHashMap<>(context.getSharedPreferences("subhub_onboarding", 0).getAll());
        DeviceRolePreferences.Mode role = DeviceRolePreferences.get(context);
        try (ActivityScenario<OnboardingActivity> tour = ActivityScenario.launch(
                new Intent(context, OnboardingActivity.class).putExtra(OnboardingActivity.REPLAY, true))) {
            OnboardingTestSupport.goTo(tour, "device_permissions", DeviceRolePreferences.Mode.DOM_ONLY);
            onView(withTagValue(org.hamcrest.Matchers.is("setup_profile_form")))
                    .check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist());
            onView(withId(R.id.tour_next)).check(matches(withText(R.string.tour_finish))).perform(click());
        }
        FeatureModuleManager modules = new FeatureModuleManager(context);
        assertFalse(modules.isCensorEnabled()); assertTrue(modules.isLimitsEnabled());
        assertTrue(modules.isWalletEnabled()); assertTrue(modules.isSubliminalEnabled());
        assertEquals(CensorAppearance.Type.GLITCH, new SettingsRepository(context).loadAppearance().getType());
        assertEquals(role, DeviceRolePreferences.get(context));
        assertEquals(onboarding, context.getSharedPreferences("subhub_onboarding", 0).getAll());
    }

    @Test public void incompleteSetupResumesAfterCredentialsAreConfigured() {
        new FeatureModuleManager(context).save(true, true, true, false);
        new SettingsRepository(context).saveAppearance(CensorAppearance.Type.BLUR, 71, false, false);
        try (ActivityScenario<OnboardingActivity> tour = ActivityScenario.launch(OnboardingActivity.class)) {
            OnboardingTestSupport.goTo(tour, "sub_allowed_features", DeviceRolePreferences.Mode.SUB_ONLY);
        }
        assertTrue(ControllerPinManager.setPin(context, "2468")); assertTrue(OnboardingState.shouldStart(context));
        try (ActivityScenario<OnboardingActivity> resumed = ActivityScenario.launch(OnboardingActivity.class)) {
            assertEquals("sub_allowed_features", OnboardingTestSupport.pageId(resumed));
            List<OnboardingPage> flow = OnboardingFlow.pages(DeviceRolePreferences.Mode.SUB_ONLY);
            onView(withId(R.id.tour_progress)).check(matches(withText(context.getString(R.string.tour_progress,
                    OnboardingFlow.index(flow, "sub_allowed_features"), flow.size()))));
            OnboardingTestSupport.skipRemainingSetup(resumed);
        }
        assertTrue(new FeatureModuleManager(context).isWalletEnabled());
        assertEquals(CensorAppearance.Type.BLUR, new SettingsRepository(context).loadAppearance().getType());
        assertFalse(OnboardingState.inProgress(context));
        for (String key : context.getSharedPreferences("subhub_onboarding", 0).getAll().keySet())
            assertFalse("Completed setup clears its draft", key.startsWith("draft_"));
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void rolePagesKeepTheFooterOutsideTheScrollAndNeverEnableProtection() throws Exception {
        try (ActivityScenario<OnboardingActivity> tour = ActivityScenario.launch(OnboardingActivity.class)) {
            OnboardingTestSupport.choose(tour, DeviceRolePreferences.Mode.SUB_ONLY);
            List<OnboardingPage> flow = OnboardingFlow.pages(DeviceRolePreferences.Mode.SUB_ONLY);
            for (int i = 0; i < flow.size(); i++) {
                OnboardingPage spec = flow.get(i); assertEquals(spec.id, OnboardingTestSupport.pageId(tour));
                final int index = i;
                tour.onActivity(activity -> {
                    Rect footer = new Rect(), scroll = new Rect();
                    assertTrue(activity.findViewById(R.id.tour_next).getGlobalVisibleRect(footer));
                    assertTrue(activity.findViewById(R.id.tour_scroll).getGlobalVisibleRect(scroll));
                    assertTrue("Footer must not overlap content", footer.top >= scroll.bottom);
                    String progress = spec.kind == OnboardingPage.Kind.PROFILE
                            ? activity.getString(R.string.onboarding_profile_final_step)
                            : activity.getString(R.string.tour_progress, index + 1, flow.size());
                    assertEquals(progress,
                            ((TextView) activity.findViewById(R.id.tour_progress)).getText().toString());
                });
                capture(tour, "sub-page-" + spec.id);
                assertFalse(ControllerPinManager.isDomModeActive());
                assertFalse(new HardcoreModeManager(context).isRequested());
                if (i + 1 < flow.size()) onView(withId(R.id.tour_next)).perform(click());
            }
            onView(withId(R.id.tour_skip)).perform(click());
        }
    }

    private static EditText editProfileField(OnboardingActivity activity, String field) {
        return activity.findViewById(R.id.tour_content).findViewWithTag("setup_profile_" + field);
    }

    private static void assertProfileOpensForReading(ActivityScenario<OnboardingActivity> tour) {
        awaitProfileKeyboard(tour, false);
        tour.onActivity(activity -> {
            for (String field : new String[] {"name", "gender", "age", "about"})
                assertFalse("Unexpected focus on profile " + field, editProfileField(activity, field).hasFocus());
        });
    }

    private static void awaitProfileKeyboard(ActivityScenario<OnboardingActivity> tour, boolean visible) {
        boolean[] ready = {false};
        long deadline = SystemClock.uptimeMillis() + 5000;
        do {
            tour.onActivity(activity -> {
                WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(editProfileField(activity, "name"));
                ready[0] = insets != null && insets.isVisible(WindowInsetsCompat.Type.ime()) == visible;
            });
            if (ready[0]) return;
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        fail("Profile keyboard visibility should be " + visible);
    }

    private void capture(ActivityScenario<OnboardingActivity> page, String name) throws Exception {
        AtomicReference<OnboardingActivity> current = new AtomicReference<>();
        page.onActivity(current::set); UiRefreshWitness.capture(current.get(), name);
    }
}
