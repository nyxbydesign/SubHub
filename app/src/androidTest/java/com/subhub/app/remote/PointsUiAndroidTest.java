package com.subhub.app.remote;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.closeSoftKeyboard;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.ViewMatchers.hasErrorText;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.NativeUiActions;
import com.subhub.app.R;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.points.PointsActivity;
import com.subhub.app.points.PointsPeer;
import com.subhub.app.points.PointsRepository;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** The primary Dom tab opens its sole Sub directly and carries adjustment reasons into history. */
@RunWith(AndroidJUnit4.class)
public final class PointsUiAndroidTest {
    @Rule public final UiAutomationStateRule automation = new UiAutomationStateRule();

    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test public void domTabShowsSingleSubAndRequiresReasonsForAdjustments() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            fixture.switchDom();
            RemoteStore store = RemoteFeature.get(context).store;
            FormalRelationshipCoordinator.requireOwnedFixture(store);
            RemoteStore.Peer peer = store.peers(false).stream().findFirst().orElseThrow();
            store.putMetadata(peer.identity, peer.generation, PointsPeer.CAPABILITY, "1");
            String key = peer.identity + ":" + peer.generation + ":" + peer.localRole;
            SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
            assertFalse("Fixture must start with a fresh ledger", points.contains(key));
            PointsRepository repository = new PointsRepository(context);
            try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                await(() -> {
                    AtomicBoolean primary = new AtomicBoolean();
                    scenario.onActivity(activity -> {
                        View root = activity.findViewById(R.id.role_page_body);
                        primary.set(root.findViewWithTag("points_sub:" + fixture.subPerson.value()) == null
                                && root.findViewWithTag("points_add_adjustment") != null);
                    });
                    return primary.get();
                });
                scenario.onActivity(activity -> {
                    assertEquals(View.GONE, activity.findViewById(R.id.button_back).getVisibility());
                    assertTrue(activity.findViewById(R.id.nav_points).isSelected());
                    assertNotNull(activity.findViewById(R.id.role_page_body).findViewWithTag("points_add_adjustment"));
                });

                adjust(R.string.points_add_points, "25", "Helped prepare dinner");
                await(() -> repository.state(fixture.subPerson).available() == 25);
                expectReason(scenario, "Helped prepare dinner");

                adjust(R.string.points_remove_points, "5", "Corrected a prior grant");
                await(() -> repository.state(fixture.subPerson).available() == 20);
                expectReason(scenario, "Corrected a prior grant");
            } finally {
                assertTrue(points.edit().remove(key).commit());
            }
        }
    }

    private void adjust(int action, String amount, String reason) {
        onView(withText(action)).perform(NativeUiActions.revealAboveNavigation(), click());
        onView(withTagValue(is((Object) "points_adjust_amount"))).inRoot(isDialog())
                .perform(replaceText(amount), closeSoftKeyboard());
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click());
        onView(withTagValue(is((Object) "points_adjust_reason"))).inRoot(isDialog())
                .check(matches(hasErrorText(context.getString(R.string.points_reason_required))))
                .perform(replaceText(reason), closeSoftKeyboard());
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click());
    }

    private void expectReason(ActivityScenario<PointsActivity> scenario, String reason) {
        await(() -> {
            AtomicBoolean drawn = new AtomicBoolean();
            scenario.onActivity(activity -> drawn.set(hasReason(activity.findViewById(R.id.role_page_body), reason)));
            return drawn.get();
        });
        onView(withText(org.hamcrest.Matchers.startsWith(reason)))
                .perform(NativeUiActions.revealAboveNavigation()).check(matches(isDisplayed()));
    }

    private boolean hasReason(View view, String reason) {
        if (view instanceof TextView text) return text.getText().toString().startsWith(reason);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++)
                if (hasReason(group.getChildAt(i), reason)) return true;
        }
        return false;
    }

    private static void await(BooleanSupplier condition) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Points screen did not show the expected state");
    }
}
