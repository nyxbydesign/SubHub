package com.subhub.app.security;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.closeSoftKeyboard;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.doesNotExist;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.ViewMatchers.withContentDescription;
import static androidx.test.espresso.matcher.ViewMatchers.withHint;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Process;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.MainActivity;
import com.subhub.app.R;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.onboarding.OnboardingState;
import com.subhub.app.relationships.RelationshipUi;
import com.subhub.app.remote.RemoteFeature;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;

/** Separate instrumentation processes in a disposable app profile exercise durable workspace selection. */
public final class WorkspaceProcessRelaunchAndroidTest {
    private static final String PIN = "5729";
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    @Rule public final UiAutomationStateRule automation = new UiAutomationStateRule();

    @Test public void selectDomAndLeaveItOpenForProcessRestart() throws Exception {
        requirePhase("seed");
        assertTrue(marker().getAll().isEmpty());
        assertFalse(ControllerPinManager.isConfigured(context));
        assertTrue(ControllerPinManager.enableBoth(context, PIN));
        OnboardingState.complete(context);
        try (ActivityScenario<MainActivity> ignored = ActivityScenario.launch(home())) {
            onView(withId(R.id.button_edit_lock)).check(matches(withContentDescription(R.string.role_enter_dom)))
                    .perform(click());
            onView(withHint(R.string.controller_pin_label)).inRoot(isDialog()).perform(replaceText(PIN), closeSoftKeyboard());
            onView(withText(R.string.controller_pin_unlock)).inRoot(isDialog()).perform(click());
            onView(withId(R.id.button_edit_lock)).check(matches(withContentDescription(R.string.role_enter_sub)));
            assertTrue(DeviceRolePreferences.isDomWorkspace(context));
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        RelationshipUi.Snapshot relationships = RelationshipUi.provider().snapshot().get(10, TimeUnit.SECONDS);
        assertTrue("The durable relationship snapshot must be available", relationships.supported);
        assertNotNull(relationships.revision);
        RemoteFeature remote = RemoteFeature.get(context);
        assertTrue("Relationship startup must complete before restarting the process", remote.recoveryReady());
        assertFalse("The owned profile must have a verified unpaired relationship store", remote.controlsLocal());
        assertTrue(marker().edit().putInt("seed_pid", Process.myPid()).commit());
    }

    @Test public void newProcessOpensSelectedDomWithoutPin() {
        requirePhase("observe");
        int seed = marker().getInt("seed_pid", -1);
        assertTrue("The seed selector must finish first", seed > 0);
        assertNotEquals("Start a separate process after the seed selector", seed, Process.myPid());
        assertTrue(DeviceRolePreferences.isDomWorkspace(context));
        assertFalse(ControllerPinManager.isSessionUnlocked());
        boolean linkingUnavailable =
                "true".equals(InstrumentationRegistry.getArguments().getString("role_pin_expect_unavailable"));
        assertEquals(linkingUnavailable, RemoteFeature.get(context).controlsLocal());
        try (ActivityScenario<MainActivity> ignored = ActivityScenario.launch(home())) {
            onView(withId(R.id.button_edit_lock)).check(matches(withContentDescription(R.string.role_enter_sub)));
            onView(withHint(R.string.controller_pin_label)).check(doesNotExist());
        }
        assertTrue(marker().edit().clear().commit());
    }

    private void requirePhase(String phase) {
        assumeTrue(phase.equals(InstrumentationRegistry.getArguments().getString("role_pin_cold_phase")));
        assertEquals("false", InstrumentationRegistry.getArguments().getString("controller_fixture"));
        assertFalse(RuntimeSessionIdentity.active(context));
    }

    private Intent home() {
        return new Intent(context, MainActivity.class).setAction(Intent.ACTION_MAIN)
                .putExtra(MainActivity.EXTRA_SUPPRESS_PERMISSION_READINESS, true);
    }

    private SharedPreferences marker() {
        return context.getSharedPreferences("subhub_role_persistence_test", Context.MODE_PRIVATE);
    }
}
