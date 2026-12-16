package com.subhub.app.people;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static com.subhub.app.NativeUiActions.revealAboveNavigation;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.OwnedUiIntegrationFixture;
import com.subhub.app.R;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.onboarding.OnboardingState;
import com.subhub.app.points.PointsActivity;
import com.subhub.app.points.PointsRepository;
import com.subhub.app.points.PointsRepository.Effect;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.remote.DummyPreviewEndpointFixture;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.runner.RunWith;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

@RunWith(AndroidJUnit4.class)
public final class PointsShopReorderAndroidTest {
    private final OwnedUiIntegrationFixture integration = new OwnedUiIntegrationFixture(false);
    @Rule public final RuleChain rules = RuleChain.outerRule(new UiAutomationStateRule()).around(integration);

    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();

    @Test public void domDragsAnAppRewardAheadOfACustomItemAndSubSeesSavedOrder() throws Exception {
        SharedPreferences settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        SharedPreferences onboarding = context.getSharedPreferences("subhub_onboarding", 0);
        Map<String, ?> originalSettings = new LinkedHashMap<>(settings.getAll());
        Map<String, ?> originalOnboarding = new LinkedHashMap<>(onboarding.getAll());
        boolean originalDom = ControllerPinManager.isDomModeActive();
        assertFalse("Use an idle, owned emulator", LocalSessionControls.isActive(context));

        try (InternalSubUiFixture demo = new InternalSubUiFixture(context);
             DummyPreviewEndpointFixture endpoint = new DummyPreviewEndpointFixture(context)) {
            try {
                assertTrue(ControllerWorkspaceTestFixture.setPin(context, ControllerWorkspaceTestFixture.PIN));
                assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(context,
                        ControllerWorkspaceTestFixture.PIN));
                assertTrue(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.BOTH));
                OnboardingState.complete(context);
                assertTrue(DummySubPreview.toggle(context));

                PointsRepository author = new PointsRepository(context, false);
                assertTrue(author.state(PersonId.INTERNAL).items().isEmpty());
                author.saveItem(PersonId.INTERNAL, new Item("", "Choose a film", "Pick our next movie.", 20,
                        "movie", Effect.CUSTOM, List.of(), 0, true));
                author.saveItem(PersonId.INTERNAL, new Item("", "Forgive a task", "Apply to a missed task.", 35,
                        "task", Effect.TASK_FORGIVENESS, List.of(), 0, false));
                List<Item> original = author.state(PersonId.INTERNAL).items();
                assertEquals(2, original.size());
                Item custom = original.get(0);
                Item appReward = original.get(1);
                List<Item> expected = List.of(appReward, custom);

                try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                    awaitDomHome(scenario);
                    onView(withText(R.string.points_manage_shop)).perform(revealAboveNavigation(), click());
                    await("Starting order is visible", () -> activityMatches(scenario,
                            activity -> ordered(activity, "points_shop_order", custom, appReward)));

                    String handleTag = "points_reorder_item:" + appReward.id();
                    onView(withTagValue(is((Object) handleTag))).perform(revealAboveNavigation());
                    AtomicReference<Rect> handle = new AtomicReference<>();
                    AtomicReference<Rect> target = new AtomicReference<>();
                    scenario.onActivity(activity -> {
                        View decor = activity.getWindow().getDecorView();
                        handle.set(visibleBounds(decor.findViewWithTag(handleTag)));
                        target.set(visibleBounds(decor.findViewWithTag(itemTag(custom))));
                    });
                    assertTrue("Drag handle must begin below the target", handle.get().top >= target.get().bottom);
                    drag(handle.get(), target.get());
                    await("Drag saved the entire reordered catalog", () ->
                            expected.equals(author.state(PersonId.INTERNAL).items()));

                    scenario.recreate();
                    await("Recreated Dom shop uses saved order", () -> activityMatches(scenario,
                            activity -> ordered(activity, "points_shop_order", appReward, custom)));
                    assertEquals(expected, new PointsRepository(context, false).state(PersonId.INTERNAL).items());

                    onView(withId(R.id.button_back)).perform(click());
                    awaitDomHome(scenario);
                    assertSubPreview(appReward, custom);
                }
            } finally {
                integration.drainReaders();
            }
        } finally {
            OwnedFixtureCleanup cleanup = new OwnedFixtureCleanup();
            cleanup.attempt(() -> SharedPreferenceTestRestore.restore(settings, originalSettings));
            cleanup.attempt(() -> SharedPreferenceTestRestore.restore(onboarding, originalOnboarding));
            cleanup.attempt(() -> {
                if (originalDom) ControllerWorkspaceTestFixture.selectDom();
                else ControllerPinManager.enterSubMode();
            });
            cleanup.finish();
        }
    }

    private void awaitDomHome(ActivityScenario<PointsActivity> scenario) {
        await("Dom Points home is ready", () -> activityMatches(scenario,
                activity -> activity.getWindow().getDecorView().findViewWithTag("points_add_adjustment") != null));
    }

    private void assertSubPreview(Item first, Item second) {
        Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(PointsActivity.class.getName(), null, false);
        Activity buyer = null;
        try {
            onView(withText(R.string.points_view_as_sub)).perform(revealAboveNavigation(), click());
            buyer = instrumentation.waitForMonitorWithTimeout(monitor, 5000);
            assertNotNull("The actual Sub preview launched", buyer);
            Activity preview = buyer;
            await("Sub preview follows saved shop order", () -> {
                AtomicBoolean matched = new AtomicBoolean();
                instrumentation.runOnMainSync(() -> matched.set(
                        DummySubPreview.isPointsSubView(preview)
                                && ordered(preview, "points_shop_preview", first, second)));
                return matched.get();
            });
            instrumentation.runOnMainSync(() -> assertNull("Sub has no reorder handle",
                    preview.getWindow().getDecorView().findViewWithTag("points_reorder_item:" + first.id())));
        } finally {
            instrumentation.removeMonitor(monitor);
            if (buyer != null) instrumentation.runOnMainSync(buyer::finish);
        }
    }

    private static Rect visibleBounds(View view) {
        assertNotNull(view);
        assertTrue("Native drag target must be laid out and visible", view.isShown() && view.getHeight() > 0);
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        Rect bounds = new Rect(location[0], location[1], location[0] + view.getWidth(), location[1] + view.getHeight());
        Rect visible = new Rect();
        assertTrue(view.getGlobalVisibleRect(visible));
        int[] root = new int[2];
        view.getRootView().getLocationOnScreen(root);
        visible.offset(root[0], root[1]);
        assertEquals("Entire drag target must clear the clipping viewport", bounds, visible);
        View navigation = view.getRootView().findViewById(R.id.bottom_navigation);
        if (navigation != null && navigation.isShown()) {
            navigation.getLocationOnScreen(location);
            assertTrue("Drag target must clear floating navigation", bounds.bottom <= location[1]);
        }
        return bounds;
    }

    private void drag(Rect from, Rect to) {
        UiAutomation automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY);
        instrumentation.waitForIdleSync();
        float x = from.exactCenterX();
        assertTrue("The handle's vertical path crosses the target row", x > to.left && x < to.right);
        float start = from.exactCenterY();
        float end = to.top + to.height() / 4f;
        long down = SystemClock.uptimeMillis();
        pointer(automation, down, MotionEvent.ACTION_DOWN, x, start);
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 80L);
        for (int step = 1; step <= 16; step++) {
            SystemClock.sleep(16);
            pointer(automation, down, MotionEvent.ACTION_MOVE, x, start + (end - start) * step / 16f);
        }
        pointer(automation, down, MotionEvent.ACTION_UP, x, end);
    }

    private static void pointer(UiAutomation automation, long down, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        try {
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            assertTrue("Could not inject native drag event " + action, automation.injectInputEvent(event, true));
        } finally {
            event.recycle();
        }
    }

    private static String itemTag(Item item) { return "points_item:" + item.id(); }

    private static boolean ordered(Activity activity, String groupTag, Item first, Item second) {
        View group = activity.getWindow().getDecorView().findViewWithTag(groupTag);
        if (group == null) return false;
        View firstRow = group.findViewWithTag(itemTag(first));
        View secondRow = group.findViewWithTag(itemTag(second));
        if (firstRow == null || secondRow == null || firstRow.getHeight() <= 0 || secondRow.getHeight() <= 0) return false;
        int[] firstPosition = new int[2];
        int[] secondPosition = new int[2];
        firstRow.getLocationOnScreen(firstPosition);
        secondRow.getLocationOnScreen(secondPosition);
        return firstPosition[1] < secondPosition[1];
    }

    private static boolean activityMatches(ActivityScenario<PointsActivity> scenario,
            Predicate<PointsActivity> predicate) {
        AtomicBoolean result = new AtomicBoolean();
        scenario.onActivity(activity -> result.set(predicate.test(activity)));
        return result.get();
    }

    private void await(String description, BooleanSupplier matched) {
        long deadline = SystemClock.uptimeMillis() + 5000L;
        do {
            instrumentation.waitForIdleSync();
            if (matched.getAsBoolean()) return;
            SystemClock.sleep(25L);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(description);
    }
}
