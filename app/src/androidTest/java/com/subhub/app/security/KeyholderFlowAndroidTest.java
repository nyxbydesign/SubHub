package com.subhub.app.security;

import android.content.Context;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.R;
import com.subhub.app.onboarding.OnboardingActivity;
import com.subhub.app.onboarding.OnboardingTestSupport;
import com.subhub.app.people.People;
import com.subhub.app.settings.CensorAppearance;
import com.subhub.app.settings.SettingsRepository;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.*;
import static androidx.test.espresso.assertion.ViewAssertions.*;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.ViewMatchers.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class KeyholderFlowAndroidTest {
    @Rule public final KeyholderPresentationAndroidTest.IntegrationFixture integration =
            new KeyholderPresentationAndroidTest.IntegrationFixture();
    @Rule public final com.subhub.app.UiAutomationStateRule automation = new com.subhub.app.UiAutomationStateRule();
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private MutableProvider provider;

    @Before public void freshLocalAuthority() {
        new SettingsRepository(context).preferences().edit()
                .putString(DeviceRolePreferences.KEY_MODE, DeviceRolePreferences.Mode.BOTH.name())
                .remove("controller_pin_salt").remove("controller_pin_hash")
                .remove("controller_keyholder_optional").commit();
        context.getSharedPreferences("subhub_controller_auth", 0).edit().clear().commit();
        provider = new MutableProvider();
        People.installKeyholder(provider);
        ControllerPinManager.enterSubMode();
    }

    @Test public void finishingSetupAfterPairingPreservesTheRemoteConfiguration() {
        SettingsRepository settings = new SettingsRepository(context);
        settings.preferences().edit()
                .putString(DeviceRolePreferences.KEY_MODE, DeviceRolePreferences.Mode.SUB_ONLY.name()).commit();
        settings.saveAppearance(CensorAppearance.Type.GLITCH, 71, false, false);
        context.getSharedPreferences("subhub_onboarding", 0).edit().clear()
                .putBoolean("in_progress", true).putInt("draft_flow_version", 2)
                .putInt("draft_step", 4).putBoolean("draft_appearance_changed", true)
                .putString("draft_style", CensorAppearance.Type.BLUR.getPreferenceValue()).commit();
        provider.state = KeyholderProvider.State.READY;
        try (ActivityScenario<OnboardingActivity> page = ActivityScenario.launch(OnboardingActivity.class)) {
            OnboardingTestSupport.goTo(page, "device_permissions", DeviceRolePreferences.Mode.SUB_ONLY);
            OnboardingTestSupport.skipRemainingSetup(page);
            assertEquals(CensorAppearance.Type.GLITCH, settings.loadAppearance().getType());
            assertFalse(ControllerPinManager.isConfigured(context));
            assertSame(provider, People.keyholder());
        }
    }

    @Test public void newlyAssignedKeyholderReplacesUnpairedPrompt() throws Exception {
        try (ActivityScenario<AuthenticatorActivity> page = ActivityScenario.launch(AuthenticatorActivity.class)) {
            KeyholderPresentationAndroidTest.awaitRendered(page, KeyholderPresentationAndroidTest::pairingRendered);
            page.onActivity(KeyholderPresentationAndroidTest::assertPairingOnly);
            provider.state = KeyholderProvider.State.READY;
            KeyholderPresentationAndroidTest.awaitRendered(page,
                    activity -> KeyholderPresentationAndroidTest.remoteRendered(activity, KeyholderProvider.State.READY));
            page.onActivity(activity -> {
                assertNull(activity.findViewById(R.id.keyholder_pair_device));
                KeyholderPresentationAndroidTest.assertNoLegacySetup(activity);
            });
        }
    }

    @Test public void assignedSubUsesOnlyRemoteCodeEvenWithRetainedLocalPin() {
        assertTrue(DeviceRolePreferences.enableBoth(context, "5729"));
        provider.state = KeyholderProvider.State.READY;
        AtomicBoolean approved = new AtomicBoolean();
        try (ActivityScenario<AuthenticatorActivity> page = ActivityScenario.launch(AuthenticatorActivity.class)) {
            page.onActivity(a -> ControllerPinGate.unlockPaired(a, () -> approved.set(true), false));
            onView(withHint(R.string.controller_pin_label)).check(doesNotExist());
            onView(withHint(R.string.authenticator_code)).inRoot(isDialog())
                    .perform(replaceText("654321"), closeSoftKeyboard());
            onView(withText(R.string.controller_pin_unlock)).inRoot(isDialog()).perform(click());
            assertTrue(approved.get());
            assertEquals(1, provider.verifications);
            assertTrue(ControllerPinManager.isSessionUnlocked());
            assertFalse(DeviceRolePreferences.isDomWorkspace(context));
            assertTrue(ControllerPinManager.isConfigured(context));
        }
    }

    @Test public void freshPairedCodeCancellationPreservesTheExistingAuthorization() {
        provider.state = KeyholderProvider.State.READY;
        ControllerPinManager.enterPairedAuthorization(provider);
        AtomicBoolean approved = new AtomicBoolean();
        try (ActivityScenario<AuthenticatorActivity> page = ActivityScenario.launch(AuthenticatorActivity.class)) {
            page.onActivity(a -> ControllerPinGate.authenticatePaired(a, () -> approved.set(true), false));
            onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click());
            assertTrue(ControllerPinManager.isSessionUnlocked());
            assertFalse(approved.get());
            page.onActivity(a -> ControllerPinGate.authenticatePaired(a, () -> approved.set(true), false));
            onView(withHint(R.string.authenticator_code)).inRoot(isDialog())
                    .perform(replaceText("654321"), closeSoftKeyboard());
            onView(withText(R.string.controller_pin_unlock)).inRoot(isDialog()).perform(click());
            assertTrue(approved.get());
        }
    }

    private static final class MutableProvider implements KeyholderProvider {
        volatile State state = State.NONE;
        int verifications;
        public State state() { return state; }
        public String assignedDomName() { return "Synthetic Dom"; }
        public ControllerAuthenticator.Result verifyCode(String code) {
            verifications++;
            if (state != State.READY || !"654321".equals(code)) return ControllerAuthenticator.Result.INVALID;
            ControllerPinManager.enterPairedAuthorization(this);
            return ControllerAuthenticator.Result.SUCCESS;
        }
    }
}
