package com.subhub.app.security;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.Until;
import com.subhub.app.R;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.onboarding.OnboardingActivity;
import com.subhub.app.onboarding.OnboardingState;
import com.subhub.app.people.ConnectionUi;
import com.subhub.app.people.People;
import com.subhub.app.people.PersonId;
import com.subhub.app.settings.CensorAppearance;
import com.subhub.app.settings.GlobalSettingsActivity;
import com.subhub.app.settings.SettingsRepository;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.runner.RunWith;
import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.*;
import static androidx.test.espresso.assertion.ViewAssertions.*;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.ViewMatchers.*;
import static com.subhub.app.NativeUiActions.revealAboveNavigation;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class DeviceRoleAndroidTest {
    private final KeyholderPresentationAndroidTest.IntegrationFixture integration = new KeyholderPresentationAndroidTest.IntegrationFixture();
    private final org.junit.rules.ExternalResource notifications = new org.junit.rules.ExternalResource() {
        private boolean channelExisted;
        @Override protected void before() {
            android.app.NotificationManager manager = context.getSystemService(android.app.NotificationManager.class);
            channelExisted = manager != null && manager.getNotificationChannel("subhub_hardcore_readiness") != null;
        }
        @Override protected void after() {
            // This runs after the saved protection preferences have been restored by integration.
            HardcoreReadinessNotificationManager.refresh(context);
            android.app.NotificationManager manager = context.getSystemService(android.app.NotificationManager.class);
            if (manager != null && !channelExisted) manager.deleteNotificationChannel("subhub_hardcore_readiness");
        }
    };
    @Rule public final RuleChain rules = RuleChain.outerRule(notifications).around(integration).around(new UiAutomationStateRule());
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Before public void localController() {
        preferences().edit().remove(DeviceRolePreferences.KEY_MODE).putBoolean(AppModeManager.KEY_ARMED, false)
                .remove("commitment_ends_at").putBoolean(HardcoreModeManager.KEY_REQUESTED, false).commit();
        OnboardingState.complete(context);
        assertTrue(ControllerWorkspaceTestFixture.setPin(context, "5729"));
    }
    private android.content.SharedPreferences preferences() { return new SettingsRepository(context).preferences(); }

    @Test public void clearingLegacySingleRolePinLeavesRoleAndOtherPreferencesIntact() {
        for (DeviceRolePreferences.Mode role : new DeviceRolePreferences.Mode[] {
                DeviceRolePreferences.Mode.DOM_ONLY, DeviceRolePreferences.Mode.SUB_ONLY}) {
            assertTrue(preferences().edit().putString(DeviceRolePreferences.KEY_MODE, role.name())
                    .putString("controller_pin_salt", "legacy-salt")
                    .putString("controller_pin_hash", "legacy-hash")
                    .putBoolean("controller_keyholder_optional", true)
                    .putBoolean("has_seen_onboarding", false)
                    .putBoolean("both_dom_workspace", true)
                    .putInt("legacy_pin_cleanup_control", 17).commit());
            assertTrue(context.getSharedPreferences("subhub_controller_auth", 0).edit()
                    .putString("encrypted_secret", "retired-fixture").commit());
            ControllerPinManager.initialize(context);
            assertEquals(role, DeviceRolePreferences.get(context));
            assertEquals(role == DeviceRolePreferences.Mode.DOM_ONLY, DeviceRolePreferences.isDomWorkspace(context));
            assertFalse(ControllerPinManager.isConfigured(context));
            assertFalse(ControllerPinManager.verifyLocalDomWorkspace(context, "5729"));
            assertFalse(preferences().contains("controller_pin_salt"));
            assertFalse(preferences().contains("controller_pin_hash"));
            assertFalse(preferences().contains("controller_keyholder_optional"));
            assertFalse(preferences().contains("both_dom_workspace"));
            assertTrue(context.getSharedPreferences("subhub_controller_auth", 0).getAll().isEmpty());
            assertTrue(preferences().getBoolean("has_seen_onboarding", false));
            assertEquals(17, preferences().getInt("legacy_pin_cleanup_control", 0));
        }
    }

    @Test public void assignedOrUnavailableKeyholdersCannotBeEscapedThroughDeviceRoles() {
        for (KeyholderProvider.State state : new KeyholderProvider.State[] {
                KeyholderProvider.State.READY, KeyholderProvider.State.PENDING, KeyholderProvider.State.UNAVAILABLE}) {
            People.installKeyholder(KeyholderPresentationAndroidTest.provider(state, "Synthetic Dom"));
            assertFalse(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.DOM_ONLY));
            assertFalse(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.SUB_ONLY));
            assertEquals(DeviceRolePreferences.Mode.BOTH, DeviceRolePreferences.get(context));
            try (ActivityScenario<GlobalSettingsActivity> page =
                    ActivityScenario.launch(GlobalSettingsActivity.class)) {
                page.onActivity(activity -> {
                    View roles = activity.findViewById(android.R.id.content)
                            .findViewWithTag("device_role_selector");
                    android.widget.CheckBox sub = roles.findViewWithTag("device_role:sub");
                    android.widget.CheckBox dom = roles.findViewWithTag("device_role:dom");
                    assertTrue(sub.isChecked());
                    assertTrue(dom.isChecked());
                    assertFalse(sub.isEnabled());
                    assertTrue(dom.isEnabled());
                    assertEquals(2, ((DeviceRoleTiles) sub.getParent()).getChildCount());
                });
            }
        }
    }

    @Test public void localSessionAndRetainedHardcoreProtectionBlockDomOnly() {
        preferences().edit().putBoolean(AppModeManager.KEY_ARMED, true).commit();
        assertFalse(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.DOM_ONLY));
        assertTrue(new AppModeManager(context).isArmed());
        preferences().edit().putBoolean(AppModeManager.KEY_ARMED, false).putBoolean(HardcoreModeManager.KEY_REQUESTED, true).commit();
        assertFalse(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.DOM_ONLY));
        assertTrue(preferences().getBoolean(HardcoreModeManager.KEY_REQUESTED, false));
        assertEquals(DeviceRolePreferences.Mode.BOTH, DeviceRolePreferences.get(context));
    }

    @Test public void settingsAddsSubToDomOnlyWithPinAndCancelPreservesSingleRole() {
        assertTrue(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.DOM_ONLY));
        try (ActivityScenario<GlobalSettingsActivity> page = ActivityScenario.launch(GlobalSettingsActivity.class)) {
            org.hamcrest.Matcher<View> sub = withTagValue(is("device_role:sub"));
            awaitView(sub, isEnabled());
            onView(withTagValue(is("device_role:dom"))).check(matches(org.hamcrest.Matchers.allOf(
                    isChecked(), org.hamcrest.Matchers.not(isEnabled()))));
            onView(sub).perform(revealAboveNavigation(), click());
            onView(withHint(R.string.controller_pin_label)).inRoot(isDialog()).check(matches(isDisplayed()));
            onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click());
            assertEquals(DeviceRolePreferences.Mode.DOM_ONLY, DeviceRolePreferences.get(context));
            assertFalse(ControllerPinManager.isConfigured(context));

            onView(sub).perform(revealAboveNavigation(), click());
            onView(withHint(R.string.controller_pin_label)).inRoot(isDialog()).perform(replaceText("5729"));
            onView(withHint(R.string.controller_pin_confirm_label)).inRoot(isDialog())
                    .perform(replaceText("5729"), closeSoftKeyboard());
            onView(withText(R.string.controller_pin_set)).inRoot(isDialog()).perform(click());
            assertEquals(DeviceRolePreferences.Mode.BOTH, DeviceRolePreferences.get(context));
            assertTrue(ControllerPinManager.isConfigured(context));
            assertFalse(DeviceRolePreferences.isDomWorkspace(context));
            page.recreate();
            assertEquals(DeviceRolePreferences.Mode.BOTH, DeviceRolePreferences.get(context));
            onView(withHint(R.string.controller_pin_label)).check(doesNotExist());
        }
    }

    @Test public void pairedProtectedSubCanAddDomAndRemovalRequiresItsLocalPinAndConfirmation() {
        assertTrue(preferences().edit().putString(DeviceRolePreferences.KEY_MODE, "SUB_ONLY")
                .putBoolean(AppModeManager.KEY_ARMED, true).commit());
        KeyholderProvider owner = KeyholderPresentationAndroidTest.provider(KeyholderProvider.State.READY, "Synthetic Dom");
        People.installKeyholder(owner);
        People.installRemoteAuthority(() -> true);
        android.content.SharedPreferences profiles = context.getSharedPreferences("subhub_profile_names", Context.MODE_PRIVATE);
        java.util.Map<String, ?> originalProfiles = profiles.getAll();
        assertTrue(profiles.edit().putString("dom", "Fixture local Dom").putString("dom_about", "Fixture Dom profile")
                .putString("sub", "Fixture device Sub").putString("sub_about", "Fixture Sub profile").commit());
        try (ActivityScenario<GlobalSettingsActivity> page = ActivityScenario.launch(GlobalSettingsActivity.class)) {
            org.hamcrest.Matcher<View> dom = withTagValue(is("device_role:dom"));
            onView(withTagValue(is("device_role:sub"))).check(matches(org.hamcrest.Matchers.allOf(
                    isChecked(), org.hamcrest.Matchers.not(isEnabled()))));
            awaitView(dom, isEnabled());
            onView(dom).check(matches(org.hamcrest.Matchers.not(isChecked()))).perform(revealAboveNavigation(), click());
            awaitView(dom, isChecked());
            assertEquals(DeviceRolePreferences.Mode.BOTH, DeviceRolePreferences.get(context));
            assertTrue(ControllerPinManager.isConfigured(context));
            assertFalse(DeviceRolePreferences.isDomWorkspace(context));
            assertSame(owner, People.keyholder());
            assertTrue(new AppModeManager(context).isArmed());
            onView(withHint(R.string.controller_pin_label)).check(doesNotExist());

            onView(dom).perform(revealAboveNavigation(), click());
            onView(withHint(R.string.authenticator_code)).inRoot(isDialog()).check(doesNotExist());
            enterRemovalPin("0000");
            awaitView(withHint(R.string.controller_pin_label), hasErrorText(context.getString(R.string.controller_pin_wrong)));
            onView(withText(R.string.device_role_remove_dom_confirm_body)).inRoot(isDialog()).check(doesNotExist());
            enterRemovalPin("5729");
            awaitRemovalConfirmation();
            onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click());
            awaitSettingsWithoutPrompt(page, R.string.controller_pin_label);
            assertEquals(DeviceRolePreferences.Mode.BOTH, DeviceRolePreferences.get(context));
            assertFalse(DeviceRolePreferences.isDomWorkspace(context));
            assertEquals("Fixture Dom profile", profiles.getString("dom_about", ""));

            onView(dom).perform(revealAboveNavigation(), click());
            enterRemovalPin("5729");
            awaitRemovalConfirmation();
            onView(withText(R.string.device_role_remove_dom_confirm)).inRoot(isDialog()).perform(click());
            awaitSettingsWithoutPrompt(page, R.string.controller_pin_label);
            awaitView(dom, org.hamcrest.Matchers.allOf(org.hamcrest.Matchers.not(isChecked()), isEnabled()));
            assertEquals(DeviceRolePreferences.Mode.SUB_ONLY, DeviceRolePreferences.get(context));
            assertTrue(new AppModeManager(context).isArmed());
            assertSame(owner, People.keyholder());
            assertFalse(ControllerPinManager.isConfigured(context));
            assertFalse(profiles.contains("dom"));
            assertFalse(profiles.contains("dom_about"));
            assertEquals("Fixture device Sub", profiles.getString("sub", ""));
            assertEquals("Fixture Sub profile", profiles.getString("sub_about", ""));
        } finally {
            com.subhub.app.settings.SharedPreferenceTestRestore.restore(profiles, originalProfiles);
        }
    }

    private void awaitRemovalConfirmation() {
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        int body = R.string.device_role_remove_dom_confirm_body;
        // The PIN prompt is dismissed before the confirmation dialog receives window focus.
        assertTrue("The deletion confirmation did not appear",
                device.wait(Until.hasObject(By.text(context.getString(body)).pkg(context.getPackageName())), 10_000));
        onView(withText(body)).inRoot(isDialog()).check(matches(isDisplayed()));
    }

    private static void enterRemovalPin(String value) {
        onView(withHint(R.string.controller_pin_label)).inRoot(isDialog())
                .perform(replaceText(value), closeSoftKeyboard());
        waitForControllerKeyboard();
        onView(withText(R.string.device_role_remove_dom_continue)).inRoot(isDialog()).perform(click());
    }

    @Test public void pairedBothWithMissingPinRequiresFreshCodeAndStaysInSubUntilExplicitSwitch()
            throws InterruptedException {
        assertTrue(preferences().edit().remove("controller_pin_salt").remove("controller_pin_hash")
                .remove("both_dom_workspace").putBoolean(AppModeManager.KEY_ARMED, true).commit());
        AtomicInteger verifications = new AtomicInteger();
        java.util.concurrent.CountDownLatch rejected = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch saved = new java.util.concurrent.CountDownLatch(1);
        KeyholderProvider provider = new KeyholderProvider() {
            public State state() { return State.READY; }
            public String assignedDomName() { return "Synthetic Dom"; }
            public ControllerAuthenticator.Result verifyCode(String code) {
                fail("PIN enrollment must use the dedicated paired authorization");
                return ControllerAuthenticator.Result.UNAVAILABLE;
            }
            public ControllerAuthenticator.Result verifyCodeForLocalWorkspaceSetup(String code,
                    java.util.function.BooleanSupplier save) {
                verifications.incrementAndGet();
                if (!"654321".equals(code)) {
                    rejected.countDown();
                    return ControllerAuthenticator.Result.INVALID;
                }
                boolean persisted = save.getAsBoolean();
                saved.countDown();
                return persisted ? ControllerAuthenticator.Result.SUCCESS : ControllerAuthenticator.Result.UNAVAILABLE;
            }
        };
        People.installKeyholder(provider);
        People.installRemoteAuthority(() -> true);
        ControllerPinManager.enterPairedAuthorization(provider);
        try (ActivityScenario<GlobalSettingsActivity> page = ActivityScenario.launch(GlobalSettingsActivity.class)) {
            org.hamcrest.Matcher<View> dom = withTagValue(is("device_role:dom"));
            awaitView(dom, isEnabled());
            onView(withTagValue(is("device_role:sub"))).check(matches(org.hamcrest.Matchers.not(isEnabled())));
            onView(dom).perform(revealAboveNavigation(), click());
            onView(withHint(R.string.authenticator_code)).inRoot(isDialog())
                    .check(matches(isDisplayed())).perform(closeSoftKeyboard());
            waitForControllerKeyboard();
            onView(withId(android.R.id.button2)).inRoot(isDialog())
                    .check(matches(withText(android.R.string.cancel))).perform(click());
            awaitSettingsWithoutPrompt(page, R.string.authenticator_code);
            assertEquals(0, verifications.get());
            assertFalse(ControllerPinManager.isConfigured(context));

            onView(dom).perform(revealAboveNavigation(), click());
            onView(withHint(R.string.controller_pin_label)).inRoot(isDialog()).perform(replaceText("5729"));
            onView(withHint(R.string.controller_pin_confirm_label)).inRoot(isDialog())
                    .perform(replaceText("5729"), closeSoftKeyboard());
            waitForControllerKeyboard();
            assertEquals(0, verifications.get());
            assertFalse(ControllerPinManager.isConfigured(context));
            submitKeyholderCode("111111");
            assertTrue("The paired verifier did not reject the first code",
                    rejected.await(30, java.util.concurrent.TimeUnit.SECONDS));
            awaitView(withHint(R.string.authenticator_code), hasErrorText(context.getString(R.string.authenticator_invalid)));
            assertEquals(1, verifications.get());
            assertFalse(ControllerPinManager.isConfigured(context));
            submitKeyholderCode("654321");
            assertTrue("The paired verifier did not finish the PIN write",
                    saved.await(30, java.util.concurrent.TimeUnit.SECONDS));
            awaitView(withText(R.string.device_role_remove_dom_pin_body), isDisplayed());
            onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click());
            awaitSettingsWithoutPrompt(page, R.string.authenticator_code);
            awaitView(withId(R.id.button_edit_lock), isDisplayed());
            assertEquals(2, verifications.get());
            assertTrue(ControllerPinManager.isConfigured(context));
            assertEquals(DeviceRolePreferences.Mode.BOTH, DeviceRolePreferences.get(context));
            assertFalse(DeviceRolePreferences.isDomWorkspace(context));
            assertTrue(new AppModeManager(context).isArmed());
            assertSame(provider, People.keyholder());

            onView(withId(R.id.button_edit_lock)).perform(click());
            onView(withHint(R.string.controller_pin_label)).inRoot(isDialog())
                    .perform(replaceText("5729"), closeSoftKeyboard());
            waitForControllerKeyboard();
            onView(withText(R.string.controller_pin_unlock)).inRoot(isDialog()).perform(click());
            awaitSettingsWithoutPrompt(page, R.string.controller_pin_label);
            assertTrue(DeviceRolePreferences.isDomWorkspace(context));
            assertTrue(new AppModeManager(context).isArmed());
            assertSame(provider, People.keyholder());
        }
    }

    private static void submitKeyholderCode(String value) {
        onView(withHint(R.string.authenticator_code)).inRoot(isDialog())
                .perform(replaceText(value), closeSoftKeyboard());
        waitForControllerKeyboard();
        onView(withText(R.string.controller_pin_set)).inRoot(isDialog()).perform(click());
    }

    private static void waitForControllerKeyboard() {
        androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).waitForIdle();
    }

    private static void awaitSettingsWithoutPrompt(ActivityScenario<GlobalSettingsActivity> page, int hint) {
        long deadline = android.os.SystemClock.elapsedRealtime() + 5000;
        java.util.concurrent.atomic.AtomicBoolean focused = new java.util.concurrent.atomic.AtomicBoolean();
        do {
            page.onActivity(activity -> focused.set(activity.hasWindowFocus()));
            if (focused.get()) {
                onView(withHint(hint)).check(doesNotExist());
                return;
            }
            android.os.SystemClock.sleep(25);
        } while (android.os.SystemClock.elapsedRealtime() < deadline);
        fail("Settings did not regain window focus after authentication");
    }

    private static void awaitView(org.hamcrest.Matcher<View> view, org.hamcrest.Matcher<View> state) {
        long deadline = android.os.SystemClock.elapsedRealtime() + 5000;
        do {
            try { onView(view).check(matches(state)); return; }
            catch (AssertionError | androidx.test.espresso.NoMatchingViewException pending) {
                if (android.os.SystemClock.elapsedRealtime() >= deadline) throw pending;
                android.os.SystemClock.sleep(25);
            }
        } while (true);
    }

    @Test public void domOnlyKeyholderOffersAddSubWithoutLocalPin() {
        assertTrue(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.DOM_ONLY));
        AtomicInteger pairs = new AtomicInteger();
        People.installConnectionUi(new ConnectionUi() {
            public void openPairing(Activity activity) { fail("The explicit Dom route is required"); }
            public void openPairing(Activity activity, boolean asDom) { assertTrue(asDom); pairs.incrementAndGet(); }
            public void openConnection(Activity activity, PersonId id) { fail("Dom setup does not select an assigned Dom"); }
        });
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<AuthenticatorActivity> page = ActivityScenario.launch(AuthenticatorActivity.class)) {
            page.onActivity(a -> {
                com.subhub.app.NativeUiActions.assertNoViewWithResourceId(a, "keyholder_pin_change_button");
                assertNotNull(a.findViewById(R.id.keyholder_add_sub));
                assertNull(a.findViewById(R.id.keyholder_pair_device));
                assertNull(a.findViewById(R.id.keyholder_setup_remote));
            });
            onView(withId(R.id.keyholder_add_sub)).perform(scrollTo(), click());
            onView(withHint(R.string.controller_pin_label)).check(doesNotExist());
            assertEquals(1, pairs.get());
            page.recreate();
            page.onActivity(a -> assertNotNull(a.findViewById(R.id.keyholder_add_sub)));
        }
    }

    @Test public void pristineOnboardingSelectsDomOnlyAndSkipsLocalFeatureSetup() {
        pristine();
        try (ActivityScenario<OnboardingActivity> page = ActivityScenario.launch(OnboardingActivity.class)) {
            onView(withTagValue(is("device_role:dom"))).perform(scrollTo(), click());
            assertEquals(DeviceRolePreferences.Mode.BOTH, DeviceRolePreferences.get(context));
            onView(withId(R.id.tour_next)).perform(click());
            assertEquals(DeviceRolePreferences.Mode.DOM_ONLY, DeviceRolePreferences.get(context));
            assertTrue(DeviceRolePreferences.isDomWorkspace(context));
            page.onActivity(a -> {
                assertNotNull(a.findViewById(android.R.id.content).findViewWithTag("onboarding_action:dom_add_sub"));
                com.subhub.app.NativeUiActions.assertNoViewWithResourceId(a, "keyholder_pin_change_button");
                assertNull(a.findViewById(android.R.id.content).findViewWithTag("setup-app-card"));
                assertNull(a.findViewById(android.R.id.content).findViewWithTag("setup-feature-overview"));
            });
            assertFalse(ControllerPinManager.isConfigured(context));
        }
    }

    @Test public void domOnlyResumesStaleDraftAtPairingAndNeverAppliesLocalConfiguration() {
        pristine();
        assertTrue(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.DOM_ONLY));
        SettingsRepository settings = new SettingsRepository(context);
        settings.saveAppearance(CensorAppearance.Type.GLITCH, 71, false);
        context.getSharedPreferences("subhub_onboarding", 0).edit().putBoolean("in_progress", true)
                .putInt("draft_step", 2).putInt("draft_flow_version", 2)
                .putBoolean("draft_appearance_changed", true).putString("draft_style", CensorAppearance.Type.BLUR.getPreferenceValue()).commit();
        try (ActivityScenario<OnboardingActivity> page = ActivityScenario.launch(OnboardingActivity.class)) {
            assertEquals("dom_add_sub", com.subhub.app.onboarding.OnboardingTestSupport.pageId(page));
            page.onActivity(a -> com.subhub.app.NativeUiActions.assertNoViewWithResourceId(a, "keyholder_pin_change_button"));
            com.subhub.app.onboarding.OnboardingTestSupport.goTo(page, "device_permissions", DeviceRolePreferences.Mode.DOM_ONLY);
            onView(withText(R.string.tour_accessibility_title)).check(doesNotExist());
            onView(withText(R.string.tour_overlay_title)).check(doesNotExist());
            onView(withId(R.id.tour_next)).perform(click());
            assertEquals(CensorAppearance.Type.GLITCH, settings.loadAppearance().getType());
            assertFalse(new AppModeManager(context).isArmed());
            assertTrue(OnboardingState.completed(context));
        }
    }

    @Test public void subHardcoreReleaseConfirmationDoesNotSwitchWorkspaces() {
        preferences().edit().putBoolean(HardcoreModeManager.KEY_REQUESTED, true).commit();
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<GlobalSettingsActivity> page = ActivityScenario.launch(GlobalSettingsActivity.class)) {
            page.onActivity(a -> assertNotNull(a.findViewById(R.id.switch_hardcore_mode)));
            onView(withId(R.id.switch_hardcore_mode)).perform(scrollTo(), click());
            onView(withText(R.string.hardcore_release_title)).inRoot(isDialog()).check(matches(isDisplayed()));
            onView(withHint(R.string.controller_pin_label)).inRoot(isDialog()).check(doesNotExist());
            assertTrue(preferences().getBoolean(HardcoreModeManager.KEY_REQUESTED, false));
            onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click());
            assertFalse(ControllerPinManager.isDomModeActive());
            assertTrue(preferences().getBoolean(HardcoreModeManager.KEY_REQUESTED, false));
            page.onActivity(a -> assertNotNull(a.findViewById(R.id.switch_hardcore_mode)));
        }
    }

    private void pristine() {
        context.getSharedPreferences("subhub_onboarding", 0).edit().clear().commit();
        context.getSharedPreferences("subhub_controller_auth", 0).edit().clear().commit();
        preferences().edit().remove("controller_pin_salt").remove("controller_pin_hash")
                .remove("controller_keyholder_optional").remove("both_dom_workspace").remove("has_seen_onboarding").remove(DeviceRolePreferences.KEY_MODE).commit();
        ControllerPinManager.enterSubMode();
        assertTrue(OnboardingState.shouldStart(context));
    }
}
