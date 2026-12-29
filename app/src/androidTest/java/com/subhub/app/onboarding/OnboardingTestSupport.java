package com.subhub.app.onboarding;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.closeSoftKeyboard;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.matcher.ViewMatchers.isChecked;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.*;
import androidx.test.core.app.ActivityScenario;
import com.subhub.app.R;
import com.subhub.app.security.DeviceRolePreferences.Mode;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Native navigation follows durable page identities rather than historical page positions. */
public final class OnboardingTestSupport {
    private OnboardingTestSupport() { }
    public static String pageId(ActivityScenario<OnboardingActivity> page) {
        AtomicReference<String> id = new AtomicReference<>();
        page.onActivity(activity -> {
            Object tag = activity.findViewById(R.id.tour_content).getTag();
            assertTrue(tag instanceof String && ((String) tag).startsWith("onboarding_page:"));
            id.set(((String) tag).substring("onboarding_page:".length()));
        });
        return id.get();
    }
    public static void choose(ActivityScenario<OnboardingActivity> page, Mode role) {
        assertEquals(OnboardingFlow.ROLE, pageId(page));
        boolean sub = role != Mode.DOM_ONLY;
        boolean dom = role != Mode.SUB_ONLY;
        if (sub) selectTile("device_role:sub", true);
        if (dom) selectTile("device_role:dom", true);
        if (!sub) selectTile("device_role:sub", false);
        if (!dom) selectTile("device_role:dom", false);
        onView(withId(R.id.tour_next)).perform(click());
    }

    private static void selectTile(String tag, boolean checked) {
        var tile = onView(withTagValue(is(tag)));
        var desired = checked ? isChecked() : org.hamcrest.Matchers.not(isChecked());
        try {
            tile.check(androidx.test.espresso.assertion.ViewAssertions.matches(desired));
            return;
        } catch (AssertionError mismatch) {
            tile.perform(scrollTo(), click()).check(androidx.test.espresso.assertion.ViewAssertions.matches(desired));
        }
    }
    private static boolean showsSwitchPin(ActivityScenario<OnboardingActivity> page) {
        java.util.concurrent.atomic.AtomicBoolean present = new java.util.concurrent.atomic.AtomicBoolean();
        page.onActivity(activity -> present.set(activity.findViewById(R.id.onboarding_switch_pin) != null));
        return present.get();
    }
    public static void configureSwitchPin() {
        onView(withId(R.id.onboarding_switch_pin)).perform(scrollTo(), replaceText("2468"));
        onView(withId(R.id.onboarding_confirm_switch_pin)).perform(scrollTo(), replaceText("2468"), closeSoftKeyboard());
        onView(withId(R.id.tour_next)).perform(click());
    }
    public static void goTo(ActivityScenario<OnboardingActivity> page, String id) {
        goTo(page, id, Mode.BOTH);
    }

    public static void skipRemainingSetup(ActivityScenario<OnboardingActivity> page) {
        onView(withId(R.id.tour_skip)).perform(click());
        assertEquals(OnboardingFlow.PROFILE, pageId(page));
        onView(withId(R.id.tour_skip)).perform(click());
    }
    public static void goTo(ActivityScenario<OnboardingActivity> page, String id, Mode role) {
        List<OnboardingPage> flow = OnboardingFlow.pages(role);
        int target = OnboardingFlow.index(flow, id);
        assertTrue("Requested page is in the selected role", target > 0);
        for (int attempts = 0; attempts < 64; attempts++) {
            String current = pageId(page);
            if (id.equals(current)) return;
            if (OnboardingFlow.ROLE.equals(current)) { choose(page, role); continue; }
            int index = OnboardingFlow.index(flow, current);
            if (OnboardingFlow.BOTH_SWITCH_PIN.equals(current) && index < target && showsSwitchPin(page)) configureSwitchPin();
            else if (index == 0 || index > target) androidx.test.espresso.Espresso.pressBack();
            else onView(withId(R.id.tour_next)).perform(click());
        }
        fail("Setup did not reach " + id);
    }
}
