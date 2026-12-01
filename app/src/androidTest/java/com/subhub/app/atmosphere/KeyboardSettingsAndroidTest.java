package com.subhub.app.atmosphere;

import android.content.Context;
import android.view.View;

import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.R;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import com.subhub.app.security.ControllerPinManager;
import org.junit.Test;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.*;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.*;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.*;

public final class KeyboardSettingsAndroidTest {
    @Test public void defaultsToKeyboardAccentWithoutReplacingAnExplicitActionColor() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var store = context.getSharedPreferences(KeyboardPreferences.NAME, Context.MODE_PRIVATE);
        var original = store.getAll();
        var action = KeyboardOptions.Shade.ACTION;
        try {
            assertTrue(store.edit().remove(action.name()).commit());
            var settings = new KeyboardPreferences(context);
            assertEquals(0xA1E5A8FF, settings.get(action));
            settings.set(action, 0xff5e97f6);
            assertEquals(0xff5e97f6, settings.get(action));
        } finally {
            SharedPreferenceTestRestore.restore(store, original);
        }
    }

    @Test public void showsOneSettingsPageAndValidatesPreciseInputAcrossRecreation() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var store = context.getSharedPreferences(KeyboardPreferences.NAME, Context.MODE_PRIVATE);
        var original = store.getAll();
        var settings = new KeyboardPreferences(context);
        var width = KeyboardOptions.Number.WIDTH;
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<GagActivity> page = ActivityScenario.launch(GagActivity.class)) {
            settings.set(width, width.initial);
            page.recreate();
            page.onActivity(a -> {
                assertTrue(tag(a, "keyboard_tab:0").isSelected());
                assertFalse(tag(a, "keyboard_value:WIDTH").isShown());
                assertFalse(tag(a, "keyboard_color:LETTER").isShown());
                tag(a, "keyboard_tab:1").performClick();
                assertTrue(tag(a, "keyboard_value:WIDTH").isShown());
                assertFalse(a.findViewById(R.id.gag_setup_tools).isShown());
                tag(a, "keyboard_value:WIDTH").performClick();
            });
            onView(withTagValue(is((Object) "keyboard_precise_input"))).perform(replaceText("74"));
            onView(withText(R.string.keyboard_save)).perform(click());
            onView(withTagValue(is((Object) "keyboard_precise_input"))).check(matches(hasErrorText(
                    context.getString(R.string.keyboard_number_invalid,
                            context.getString(R.string.keyboard_percent, width.min),
                            context.getString(R.string.keyboard_percent, width.max)))));
            assertEquals(width.initial, settings.get(width));
            onView(withTagValue(is((Object) "keyboard_precise_input"))).perform(replaceText("91"));
            onView(withText(R.string.keyboard_save)).perform(click());
            assertEquals(91, settings.get(width));
            page.recreate();
            page.onActivity(a -> {
                assertTrue(tag(a, "keyboard_tab:1").isSelected());
                tag(a, "keyboard_value:WIDTH").performClick();
            });
            onView(withText(R.string.keyboard_default)).perform(click());
            assertEquals(width.initial, settings.get(width));
        } finally {
            SharedPreferenceTestRestore.restore(store, original);
        }
    }

    @Test public void colorWheelKeepsKeyOpacityUnlessEditedAndCancelsWithoutSaving() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var store = context.getSharedPreferences(KeyboardPreferences.NAME, Context.MODE_PRIVATE);
        var original = store.getAll();
        var settings = new KeyboardPreferences(context);
        var key = KeyboardOptions.Shade.LETTER;
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<GagActivity> page = ActivityScenario.launch(GagActivity.class)) {
            settings.set(key, 0x80656667);
            page.recreate();
            page.onActivity(a -> {
                tag(a, "keyboard_tab:2").performClick();
                assertFalse(tag(a, "keyboard_value:WIDTH").isShown());
                tag(a, "keyboard_color:LETTER").performClick();
            });
            onView(withTagValue(is((Object) "color_wheel"))).check(matches(isDisplayed())).perform(click());
            onView(withText(android.R.string.cancel)).perform(click());
            assertEquals(0x80656667, settings.get(key));
            page.onActivity(a -> tag(a, "keyboard_color:LETTER").performClick());
            onView(withTagValue(is((Object) "color_wheel"))).perform(click());
            onView(withText(android.R.string.ok)).perform(click());
            assertNotEquals(0x80656667, settings.get(key));
            assertEquals(0x80, android.graphics.Color.alpha(settings.get(key)));
        } finally {
            SharedPreferenceTestRestore.restore(store, original);
        }
    }

    private static View tag(GagActivity activity, String value) {
        return activity.findViewById(R.id.local_keyboard_options).findViewWithTag(value);
    }
}
