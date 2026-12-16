package com.subhub.app.remote;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.Espresso.pressBack;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.closeSoftKeyboard;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.intent.matcher.IntentMatchers.hasAction;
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
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.icu.text.MeasureFormat;
import android.icu.util.Measure;
import android.icu.util.MeasureUnit;
import android.net.Uri;
import android.os.SystemClock;
import android.text.Layout;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.core.content.FileProvider;
import androidx.test.core.app.ActivityScenario;
import androidx.test.espresso.ViewInteraction;
import androidx.test.espresso.intent.Intents;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.NativeUiActions;
import com.subhub.app.R;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.people.PersonId;
import com.subhub.app.points.PointsActivity;
import com.subhub.app.points.PointsPeer;
import com.subhub.app.points.PointsRepository;
import com.subhub.app.points.PointsShopIconPeer;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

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
                assertPointsReselectionRedrawsBalance(scenario);

                adjust(R.string.points_remove_points, "5", "Corrected the opening balance");
                await(() -> repository.state(fixture.subPerson).available() == -5);
                expectReason(scenario, "Corrected the opening balance");
                onView(withText(context.getString(R.string.points_balance_number, -5)))
                        .perform(NativeUiActions.revealAboveNavigation()).check(matches(isDisplayed()));

                adjust(R.string.points_add_points, "30", "Helped prepare dinner");
                await(() -> repository.state(fixture.subPerson).available() == 25);
                expectReason(scenario, "Helped prepare dinner");

                adjust(R.string.points_remove_points, "5", "Corrected a prior grant");
                await(() -> repository.state(fixture.subPerson).available() == 20);
                expectReason(scenario, "Corrected a prior grant");

                for (String reason : List.of("Newer reward one", "Newer reward two", "Newer reward three"))
                    repository.grant(fixture.subPerson, 1, reason);
                expectReason(scenario, "Newer reward three");
                scenario.onActivity(activity -> assertFalse(hasReason(
                        activity.findViewById(R.id.role_page_body), "Helped prepare dinner")));
                onView(withText(R.string.view_activity)).perform(NativeUiActions.revealAboveNavigation(), click());
                awaitTag(scenario, "points_balance_history");
                expectReason(scenario, "Helped prepare dinner");
            } finally {
                assertTrue(points.edit().remove(key).commit());
            }
        }
    }

    @Test public void incompatiblePeerNoticeRedrawsWithoutWaitingForLedger() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore store = RemoteFeature.get(context).store;
            RemoteStore.Peer peer = store.peers(false).stream().findFirst().orElseThrow();
            store.putMetadata(peer.identity, peer.generation, PointsPeer.CAPABILITY, "0");
            String key = peer.identity + ":" + peer.generation + ":" + peer.localRole;
            SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
            assertFalse("Fixture must start with a fresh ledger", points.contains(key));
            assertTrue(points.edit().putString(key, "not a Points ledger").commit());
            try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                String notice = context.getString(R.string.points_update_peer);
                await(() -> {
                    AtomicBoolean drawn = new AtomicBoolean();
                    scenario.onActivity(activity -> drawn.set(hasReason(activity.findViewById(R.id.role_page_body), notice)));
                    return drawn.get();
                });
                scenario.onActivity(activity -> {
                    ViewGroup body = activity.findViewById(R.id.role_page_body);
                    View tab = activity.findViewById(R.id.nav_points);
                    for (int tap = 0; tap < 3; tap++) {
                        View previousNotice = body.getChildAt(0);
                        assertTrue(tab.performClick());
                        assertTrue("The incompatible notice is present in the same click", hasReason(body, notice));
                        assertNotSame(previousNotice, body.getChildAt(0));
                    }
                });
                onView(withText(R.string.points_update_peer)).check(matches(isDisplayed()));
            } finally {
                assertTrue(points.edit().remove(key).commit());
            }
        }
    }

    @Test public void pickerDraftSurvivesRecreationAndShopCanRemoveTheSavedImage() throws Exception {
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
            File source = imageFixture();
            try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                repository.saveItem(fixture.subPerson, new PointsRepository.Item("", "Choose a film", "Pick our next movie.", 20,
                        "movie", PointsRepository.Effect.CUSTOM, List.of(), 0, true));
                String id = repository.state(fixture.subPerson).items().get(0).id();
                String rowTag = "points_item:" + id;
                expectReason(scenario, context.getString(R.string.points_manage_shop));
                onView(withText(R.string.points_manage_shop)).perform(NativeUiActions.revealAboveNavigation(), click());
                awaitTag(scenario, rowTag);
                onView(withTagValue(is((Object) rowTag))).perform(NativeUiActions.revealAboveNavigation(), click());
                onView(withText("Choose a film")).perform(replaceText("Choose our next film"));
                androidx.test.espresso.Espresso.closeSoftKeyboard();
                onView(withId(R.id.nav_points)).perform(click());
                onView(withText("Choose our next film")).check(matches(isDisplayed()));
                onView(withId(R.id.primary_header_settings)).perform(click());
                onView(withId(R.id.primary_header_title)).check(matches(withText(R.string.global_settings_title)));
                onView(withId(R.id.nav_points)).perform(click());
                expectReason(scenario, "Choose our next film");
                onView(withText(R.string.points_icon_movie)).perform(NativeUiActions.revealAboveNavigation(), click());
                Uri image = FileProvider.getUriForFile(context, context.getPackageName() + ".updates", source);
                Intents.init();
                try {
                    Intents.intending(hasAction(Intent.ACTION_OPEN_DOCUMENT)).respondWith(
                            new Instrumentation.ActivityResult(Activity.RESULT_OK, new Intent().setData(image)));
                    onView(withText(R.string.points_choose_icon_image)).inRoot(isDialog()).perform(click());
                    expectReason(scenario, context.getString(R.string.points_item_custom_icon));
                } finally { Intents.release(); }
                assertFalse(repository.state(fixture.subPerson).shopIcons().containsKey(id));

                scenario.recreate();
                expectReason(scenario, context.getString(R.string.points_item_custom_icon));
                onView(withText("Choose our next film"))
                        .perform(NativeUiActions.revealAboveNavigation()).check(matches(isDisplayed()));
                onView(withText(R.string.points_save_item)).perform(NativeUiActions.revealAboveNavigation(), click());
                await(() -> repository.state(fixture.subPerson).shopIcons().containsKey(id));
                awaitTag(scenario, rowTag);
                await(() -> {
                    AtomicBoolean custom = new AtomicBoolean();
                    scenario.onActivity(activity -> {
                        ViewGroup row = activity.findViewById(R.id.role_page_body).findViewWithTag(rowTag);
                        if (row != null && row.getChildAt(0) instanceof ImageView tile
                                && tile.getDrawable() instanceof BitmapDrawable drawable) {
                            Bitmap preview = drawable.getBitmap();
                            int pixel = preview.getPixel(preview.getWidth() / 2, preview.getHeight() / 2);
                            custom.set(tile.getImageTintList() == null && Color.red(pixel) > 200 && Color.blue(pixel) > 150);
                        }
                    });
                    return custom.get();
                });

                onView(withTagValue(is((Object) rowTag))).perform(NativeUiActions.revealAboveNavigation(), click());
                onView(withText(R.string.points_item_custom_icon)).perform(NativeUiActions.revealAboveNavigation(), click());
                onView(withText(R.string.points_remove_icon_image)).inRoot(isDialog()).perform(click());
                onView(withText(R.string.points_save_item)).perform(NativeUiActions.revealAboveNavigation(), click());
                await(() -> !repository.state(fixture.subPerson).shopIcons().containsKey(id));
                awaitTag(scenario, rowTag);
                scenario.onActivity(activity -> {
                    ViewGroup row = activity.findViewById(R.id.role_page_body).findViewWithTag(rowTag);
                    assertNotNull(((ImageView) row.getChildAt(0)).getImageTintList());
                });
                assertEquals("Choose our next film", repository.state(fixture.subPerson).items().get(0).title());
            } finally {
                boolean imageRemoved = source.delete();
                PointsRepository.retireShopIcons(context, peer.identity, peer.generation);
                assertTrue(points.edit().remove(key).commit());
                assertTrue(imageRemoved);
            }
        }
    }

    private File imageFixture() throws Exception {
        File directory = new File(context.getFilesDir(), "updates");
        assertTrue(directory.isDirectory() || directory.mkdirs());
        File source = File.createTempFile("points-icon-", ".png", directory);
        Bitmap raster = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888);
        raster.eraseColor(Color.rgb(241, 53, 192));
        try (FileOutputStream stream = new FileOutputStream(source)) {
            assertTrue(raster.compress(Bitmap.CompressFormat.PNG, 100, stream));
        } finally { raster.recycle(); }
        return source;
    }

    @Test public void appTimeShopPreviewAndPurchasePointsDetailsUseTheRightCopy() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            sub.putMetadata(subPeer.identity, subPeer.generation, PointsPeer.CAPABILITY, "1");
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            dom.putMetadata(domPeer.identity, domPeer.generation, PointsPeer.CAPABILITY, "1");
            SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
            String domKey = domPeer.identity + ":" + domPeer.generation + ":DOM";
            String subKey = subPeer.identity + ":" + subPeer.generation + ":SUB";
            assertFalse(points.contains(domKey));
            assertFalse(points.contains(subKey));
            try {
                transfer(fixture, dom, domPeer, sub, subPeer);
                fixture.switchDom();
                var author = new PointsRepository(context);
                author.grant(fixture.subPerson, 25, "Shop fixture credit");
                String description = "More time for your next video.";
                author.saveItem(fixture.subPerson, new PointsRepository.Item("", "Video break", description, 10,
                        "clock", PointsRepository.Effect.APP_TIME, List.of(fixture.firstPackage), 5, false));
                author.saveItem(fixture.subPerson, new PointsRepository.Item("", "Extra time", "", 40,
                        "clock", PointsRepository.Effect.APP_TIME, List.of(fixture.firstPackage), 15, false));
                transfer(fixture, dom, domPeer, sub, subPeer);
                var state = new PointsRepository(context).state(PersonId.LOCAL);
                String app = state.apps().get(fixture.firstPackage);
                assertNotNull(app);
                String first = "points_item:" + state.items().get(0).id();
                String second = "points_item:" + state.items().get(1).id();
                String firstEffect = context.getString(R.string.points_effect_app_time_summary, app, 5);
                String fallbackEffect = context.getString(R.string.points_effect_app_time_summary, app, 15);

                try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                    awaitTag(scenario, second);
                    scenario.onActivity(activity -> {
                        View body = activity.findViewById(R.id.role_page_body);
                        View preview = body.findViewWithTag("points_shop_preview");
                        assertNotNull(preview);
                        View described = preview.findViewWithTag(first);
                        View fallback = preview.findViewWithTag(second);
                        assertNotNull(described);
                        assertNotNull(fallback);
                        assertTrue(hasReason(described, description));
                        assertFalse(hasReason(described, firstEffect));
                        assertTrue(hasReason(fallback, fallbackEffect));
                    });
                    onView(withTagValue(is((Object) first))).perform(NativeUiActions.revealAboveNavigation(), click());
                    onView(withText(firstEffect)).inRoot(isDialog()).check(matches(isDisplayed()));
                    assertPointsInfoInsideBuy(context.getString(R.string.points_purchase_balance, 15), true);
                    pressBack();
                    onView(withTagValue(is((Object) second))).perform(NativeUiActions.revealAboveNavigation(), click());
                    assertPointsInfoInsideBuy(context.getString(R.string.points_insufficient, 15), false);
                }
            } finally {
                assertTrue(points.edit().remove(domKey).remove(subKey).commit());
            }
        }
    }

    private static ViewInteraction purchaseButton() {
        return onView(withTagValue(is((Object) "points_purchase_action"))).inRoot(isDialog());
    }

    private void assertPointsInfoInsideBuy(String expected, boolean enabled) {
        purchaseButton().check(matches(isDisplayed())).check((view, missing) -> {
            if (missing != null) throw missing;
            assertTrue(view instanceof android.widget.Button);
            TextView buy = (TextView) view;
            String label = context.getString(R.string.points_buy);
            assertEquals(label + "\n" + expected, buy.getText().toString());
            assertEquals(enabled, buy.isEnabled());
            assertEquals(1f, buy.getAlpha(), 0f);
            assertFalse(hasReason((View) buy.getParent(), expected));
            assertTrue(buy.getMaxLines() > 2);
            assertNull(buy.getEllipsize());

            Spanned copy = (Spanned) buy.getText();
            int noteStart = label.length() + 1;
            ForegroundColorSpan[] colors = copy.getSpans(0, copy.length(), ForegroundColorSpan.class);
            assertEquals(1, colors.length);
            assertEquals(context.getColor(R.color.text_muted), colors[0].getForegroundColor());
            assertEquals(noteStart, copy.getSpanStart(colors[0]));
            assertEquals(copy.length(), copy.getSpanEnd(colors[0]));
            RelativeSizeSpan[] sizes = copy.getSpans(0, copy.length(), RelativeSizeSpan.class);
            assertEquals(1, sizes.length);
            assertTrue(sizes[0].getSizeChange() < 1f);
            assertEquals(noteStart, copy.getSpanStart(sizes[0]));
            assertEquals(copy.length(), copy.getSpanEnd(sizes[0]));

            Layout layout = buy.getLayout();
            assertNotNull(layout);
            assertTrue(layout.getLineForOffset(noteStart) > 0);
            int lastLine = layout.getLineCount() - 1;
            assertEquals(copy.length(), layout.getLineEnd(lastLine));
            assertEquals(0, layout.getEllipsisCount(lastLine));
            assertTrue(layout.getHeight() + buy.getCompoundPaddingTop() + buy.getCompoundPaddingBottom() <= buy.getHeight());
        });
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void subPreviewOpensFullInventoryAndDomReturnsCustomUseFromHistory() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            sub.putMetadata(subPeer.identity, subPeer.generation, PointsPeer.CAPABILITY, "1");
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            dom.putMetadata(domPeer.identity, domPeer.generation, PointsPeer.CAPABILITY, "1");
            SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
            String domKey = domPeer.identity + ":" + domPeer.generation + ":DOM";
            String subKey = subPeer.identity + ":" + subPeer.generation + ":SUB";
            assertFalse(points.contains(domKey));
            assertFalse(points.contains(subKey));
            try {
                var author = new PointsRepository(context);
                author.grant(fixture.subPerson, 190, "Fixture credit");
                author.saveItem(fixture.subPerson, new PointsRepository.Item("", "Pick dessert", "Choose dessert.", 5,
                        "gift", PointsRepository.Effect.CUSTOM, List.of(), 0, true));
                author.saveItem(fixture.subPerson, new PointsRepository.Item("", "Movie night", "Pick the next movie.", 40,
                        "movie", PointsRepository.Effect.CUSTOM, List.of(), 0, true));
                author.saveItem(fixture.subPerson, new PointsRepository.Item("", "Choose music", "Pick the next song.", 25,
                        "star", PointsRepository.Effect.CUSTOM, List.of(), 0, false));
                transfer(fixture, dom, domPeer, sub, subPeer);
                PointsRepository buyer = new PointsRepository(context);
                var items = buyer.state(PersonId.LOCAL).items();
                for (int i = 0; i < items.size() - 1; i++) buyer.buy(PersonId.LOCAL, items.get(i));

                try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                    awaitTag(scenario, "points_inventory_preview");
                    assertPointsReselectionRedrawsBalance(scenario);
                    onView(withTagValue(is((Object) ("points_item:" + items.get(2).id()))))
                            .perform(NativeUiActions.revealAboveNavigation(), click());
                    purchaseButton().perform(click());
                    await(() -> buyer.state(PersonId.LOCAL).requests().stream()
                            .filter(PointsRepository.Request::waitingPurchase).count() == 3);
                }
                transfer(fixture, dom, domPeer, sub, subPeer);
                assertEquals(70, buyer.state(PersonId.LOCAL).spent());
                var direct = buyer.state(PersonId.LOCAL).inventory().stream()
                        .filter(row -> !row.item().approvalRequired()).findFirst().orElseThrow();
                try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                    awaitTag(scenario, "points_open_inventory");
                    scenario.onActivity(activity -> {
                        ViewGroup preview = activity.findViewById(R.id.role_page_body).findViewWithTag("points_inventory_preview");
                        assertEquals(2, stockRows(preview));
                        ViewGroup header = preview.findViewWithTag("home_card_header");
                        assertNotNull(header.findViewWithTag("home_card_underline"));
                        assertNotNull(header.findViewWithTag("points_open_inventory"));
                        assertNotNull(preview.findViewWithTag("points_inventory_items"));
                        assertNull(preview.findViewWithTag("points_inventory_effects"));
                        ViewGroup counters = activity.findViewById(R.id.role_page_body).findViewWithTag("points_counts");
                        ViewGroup last = (ViewGroup) counters.getChildAt(counters.getChildCount() - 1);
                        assertEquals(context.getString(R.string.points_spent), ((TextView) last.getChildAt(1)).getText());
                    });
                    capture(scenario, "points-overview-native.png");
                    onView(withTagValue(is((Object) "points_open_inventory")))
                            .perform(NativeUiActions.revealAboveNavigation(), click());
                    awaitTag(scenario, "points_inventory");
                    scenario.onActivity(activity -> {
                        ViewGroup inventory = activity.findViewById(R.id.role_page_body).findViewWithTag("points_inventory");
                        assertEquals(3, stockRows(inventory));
                    });
                    capture(scenario, "points-inventory-native.png");
                    onView(withTagValue(is((Object) ("points_use:" + direct.copyId()))))
                            .perform(NativeUiActions.revealAboveNavigation(), click());
                    await(() -> buyer.state(PersonId.LOCAL).inventory().size() == 2);
                }

                transfer(fixture, dom, domPeer, sub, subPeer);
                fixture.switchDom();
                var used = author.state(fixture.subPerson).requests().stream()
                        .filter(row -> row.itemUse() && row.status() == PointsRepository.Status.APPROVED)
                        .findFirst().orElseThrow();
                try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                    awaitTag(scenario, "points_recent_activity");
                    expectReason(scenario, context.getString(R.string.points_used));
                    onView(withText(R.string.view_activity)).perform(NativeUiActions.revealAboveNavigation(), click());
                    String returnTag = "points_return_use:" + used.id();
                    awaitTag(scenario, returnTag);
                    onView(withTagValue(is((Object) returnTag))).perform(NativeUiActions.revealAboveNavigation());
                    capture(scenario, "points-history-native.png");
                    onView(withTagValue(is((Object) returnTag))).perform(click());
                    await(() -> author.state(fixture.subPerson).returnedUses().contains(used.id()));
                    expectReason(scenario, context.getString(R.string.points_returned));
                    scenario.onActivity(activity ->
                            assertNull(activity.findViewById(R.id.role_page_body).findViewWithTag(returnTag)));
                    onView(withId(R.id.button_back)).perform(click());
                    awaitTag(scenario, "points_recent_activity");
                    expectReason(scenario, context.getString(R.string.points_returned));
                }
                transfer(fixture, dom, domPeer, sub, subPeer);
                assertEquals(3, buyer.state(PersonId.LOCAL).inventory().size());
                assertEquals(70, buyer.state(PersonId.LOCAL).spent());
                assertEquals(120, buyer.state(PersonId.LOCAL).available());
            } finally {
                assertTrue(points.edit().remove(domKey).remove(subKey).commit());
            }
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void customShopImageAppearsInOwnedInventoryAndActivityAcrossRoles() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            sub.putMetadata(subPeer.identity, subPeer.generation, PointsPeer.CAPABILITY, "1");
            sub.putMetadata(subPeer.identity, subPeer.generation, PointsShopIconPeer.CAPABILITY, "1");
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            dom.putMetadata(domPeer.identity, domPeer.generation, PointsPeer.CAPABILITY, "1");
            dom.putMetadata(domPeer.identity, domPeer.generation, PointsShopIconPeer.CAPABILITY, "1");
            SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
            String domKey = domPeer.identity + ":" + domPeer.generation + ":DOM";
            String subKey = subPeer.identity + ":" + subPeer.generation + ":SUB";
            String domIcons = domKey + ":shop_icons", subIcons = subKey + ":shop_icons";
            for (String key : List.of(domKey, subKey, domIcons, subIcons)) assertFalse(points.contains(key));
            final String imageTitle = "Pick a film";
            final String fallbackTitle = "Pick dessert";
            // Same opaque 420 px red WebP used by the shop icon transfer fixture.
            final String preview = "UklGRioAAABXRUJQVlA4TB0AAAAvo8FoAAcQ/Y/+BwQkSf//hxH9z/jPf/7zn//fAwA=";
            try {
                PointsRepository author = new PointsRepository(context);
                author.grant(fixture.subPerson, 50, "Fixture credit");
                author.saveItem(fixture.subPerson, new PointsRepository.Item("", imageTitle, "", 5, "movie",
                        PointsRepository.Effect.CUSTOM, List.of(), 0, false), preview);
                author.saveItem(fixture.subPerson, new PointsRepository.Item("", fallbackTitle, "", 7, "gift",
                        PointsRepository.Effect.CUSTOM, List.of(), 0, false));
                String packed = points.getString(domIcons, "");
                assertFalse(packed.isEmpty());
                transfer(fixture, dom, domPeer, sub, subPeer);
                // Stand in for the separately tested bulk phase using the exact authorized Dom pack.
                assertTrue(points.edit().putString(subIcons, packed).commit());
                PointsRepository buyer = new PointsRepository(context);
                var offers = buyer.state(PersonId.LOCAL);
                var illustrated = offers.items().stream().filter(item -> item.title().equals(imageTitle))
                        .findFirst().orElseThrow();
                var fallback = offers.items().stream().filter(item -> item.title().equals(fallbackTitle))
                        .findFirst().orElseThrow();
                assertEquals(preview, offers.shopIcons().get(illustrated.id()));
                buyer.buy(PersonId.LOCAL, illustrated);
                buyer.buy(PersonId.LOCAL, fallback);
                transfer(fixture, dom, domPeer, sub, subPeer);
                assertEquals(12L, buyer.state(PersonId.LOCAL).spent());
                String imageRow = "points_inventory_item:" + inventoryRow(buyer, illustrated.id()).copyId();
                String fallbackRow = "points_inventory_item:" + inventoryRow(buyer, fallback.id()).copyId();
                try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                    awaitRedImage(scenario, "points_inventory_preview", card -> inventoryIcon(card, imageRow));
                    awaitRedImage(scenario, "points_recent_activity", card -> activityIcon(card, imageTitle));
                    scenario.onActivity(activity -> {
                        ViewGroup card = activity.findViewById(R.id.role_page_body).findViewWithTag("points_inventory_preview");
                        assertNotNull(card);
                        ImageView standard = inventoryIcon(card, fallbackRow);
                        assertNotNull(standard);
                        assertNotNull(standard.getDrawable());
                        assertNotNull(standard.getImageTintList());
                    });
                    openInventory(scenario, "points_inventory");
                    awaitRedImage(scenario, "points_inventory", card -> inventoryIcon(card, imageRow));

                    onView(withId(R.id.button_back)).perform(click());
                    awaitTag(scenario, "points_view_activity");
                    onView(withTagValue(is((Object) "points_view_activity")))
                            .perform(NativeUiActions.revealAboveNavigation(), click());
                    awaitRedImage(scenario, "points_balance_history", card -> activityIcon(card, imageTitle));
                }

                fixture.switchDom();
                try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                    awaitRedImage(scenario, "points_recent_activity", card -> activityIcon(card, imageTitle));
                }
            } finally {
                assertTrue(points.edit().remove(domKey).remove(subKey).remove(domIcons).remove(subIcons).commit());
            }
        }
    }

    private static ImageView inventoryIcon(ViewGroup card, String rowTag) {
        return leadingImage(card.findViewWithTag(rowTag));
    }

    private ImageView activityIcon(ViewGroup card, String itemTitle) {
        for (int i = 0; i < card.getChildCount(); i++) {
            View row = card.getChildAt(i);
            if (hasReason(row, itemTitle)) return leadingImage(row);
        }
        return null;
    }

    private static ImageView leadingImage(View row) {
        return row instanceof ViewGroup group && group.getChildAt(0) instanceof ImageView image ? image : null;
    }

    private static void awaitRedImage(ActivityScenario<PointsActivity> scenario, String cardTag,
            Function<ViewGroup, ImageView> findIcon) {
        await(() -> {
            AtomicBoolean decoded = new AtomicBoolean();
            scenario.onActivity(activity -> {
                ViewGroup card = activity.findViewById(R.id.role_page_body).findViewWithTag(cardTag);
                ImageView icon = card == null ? null : findIcon.apply(card);
                if (icon == null || icon.getImageTintList() != null
                        || !(icon.getDrawable() instanceof BitmapDrawable drawable)) return;
                Bitmap image = drawable.getBitmap();
                decoded.set(image != null && !image.isRecycled()
                        && image.getPixel(image.getWidth() / 2, image.getHeight() / 2) == Color.RED);
            });
            return decoded.get();
        });
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void timedEffectsShowNearestExpiryInPreviewAndKeepIndependentInventoryTimers() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore sub = RemoteFeature.get(context).store;
            RemoteStore.Peer subPeer = sub.peers(false).stream().findFirst().orElseThrow();
            enableTimedEffects(sub, subPeer);
            fixture.switchDom();
            RemoteStore dom = RemoteFeature.get(context).store;
            RemoteStore.Peer domPeer = dom.peers(false).stream().findFirst().orElseThrow();
            enableTimedEffects(dom, domPeer);
            SharedPreferences points = context.getSharedPreferences("relationship_points", Context.MODE_PRIVATE);
            String domKey = domPeer.identity + ":" + domPeer.generation + ":DOM";
            String subKey = subPeer.identity + ":" + subPeer.generation + ":SUB";
            assertFalse(points.contains(domKey));
            assertFalse(points.contains(subKey));
            try {
                PointsRepository author = new PointsRepository(context);
                author.grant(fixture.subPerson, 100, "Fixture credit");
                author.saveItem(fixture.subPerson, new PointsRepository.Item("", "Pick dessert", "Choose dessert.",
                        5, "gift", PointsRepository.Effect.CUSTOM, List.of(), 0, false));
                author.saveItem(fixture.subPerson, new PointsRepository.Item("", "Quiet time", "Take a break.",
                        20, "star", PointsRepository.Effect.TIMED_EFFECT, List.of(), 90, false));
                transfer(fixture, dom, domPeer, sub, subPeer);
                PointsRepository buyer = new PointsRepository(context);
                var offers = buyer.state(PersonId.LOCAL).items();
                var effect = offers.stream().filter(item -> item.effect() == PointsRepository.Effect.TIMED_EFFECT)
                        .findFirst().orElseThrow();
                var ordinary = offers.stream().filter(item -> item.effect() == PointsRepository.Effect.CUSTOM)
                        .findFirst().orElseThrow();
                assertEquals("Fixture Shop stores the item before the effect", List.of(ordinary, effect), offers);
                purchaseEffect(buyer, effect.id(), R.string.points_buy);
                buyer.buy(PersonId.LOCAL, ordinary);
                transfer(fixture, dom, domPeer, sub, subPeer);
                var first = inventoryRow(buyer, effect.id());
                assertEquals(1, first.count());

                fixture.switchDom();
                editTimedOfferInHours(author, fixture.subPerson, effect.id());
                assertTrue(author.state(fixture.subPerson).apps().containsKey(fixture.firstPackage));
                author.saveItem(fixture.subPerson, new PointsRepository.Item("", "Extra app time", "",
                        15, "clock", PointsRepository.Effect.APP_TIME, List.of(fixture.firstPackage), 15, false));
                transfer(fixture, dom, domPeer, sub, subPeer);
                purchaseEffect(buyer, effect.id(), R.string.points_request_purchase);
                transfer(fixture, dom, domPeer, sub, subPeer);
                assertEquals(first.expiresAt(), inventoryRow(buyer, effect.id()).expiresAt());
                assertEquals(20, buyer.state(PersonId.LOCAL).held());
                fixture.switchDom();
                var pending = author.state(fixture.subPerson).requests().stream()
                        .filter(request -> request.item().id().equals(effect.id())
                                && request.status() == PointsRepository.Status.PENDING).findFirst().orElseThrow();
                author.decide(fixture.subPerson, pending.id(), true);
                transfer(fixture, dom, domPeer, sub, subPeer);

                var stacked = inventoryRow(buyer, effect.id());
                var ordinaryCopy = inventoryRow(buyer, ordinary.id());
                assertEquals(2, stacked.count());
                assertEquals(2, stacked.expiresAt().size());
                assertEquals(first.expiresAt().get(0), stacked.expiresAt().get(0));
                assertTrue(stacked.expiresAt().get(1) > stacked.expiresAt().get(0));
                assertEquals(0, buyer.state(PersonId.LOCAL).held());
                assertEquals(45, buyer.state(PersonId.LOCAL).spent());

                String rowTag = "points_inventory_effect:" + effect.id();
                String expiryTag = "points_effect_expiry:" + effect.id() + ":";
                String quantityTag = "points_effect_quantity:" + effect.id();
                String ordinaryTag = "points_inventory_item:" + ordinaryCopy.copyId();
                String effectOffer = "points_item:" + effect.id();
                String ordinaryOffer = "points_item:" + ordinary.id();
                String appTimeOffer = "points_item:" + buyer.state(PersonId.LOCAL).items().stream()
                        .filter(item -> item.effect() == PointsRepository.Effect.APP_TIME)
                        .findFirst().orElseThrow().id();
                try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                    awaitTag(scenario, "points_shop_preview");
                    scenario.onActivity(activity -> {
                        ViewGroup shop = assertMixedSectionCard(activity, "points_shop_preview",
                                "points_shop", effectOffer, ordinaryOffer);
                        ViewGroup effectRow = shop.findViewWithTag(effectOffer);
                        TextView pill = effectRow.getChildAt(0).findViewWithTag("points_effect_time_badge");
                        assertNotNull("The time badge is inside the timed offer's icon", pill);
                        var locale = activity.getResources().getConfiguration().getLocales().get(0);
                        assertEquals(MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.NARROW)
                                .formatMeasures(new Measure(2, MeasureUnit.HOUR)), pill.getText().toString());
                        assertNull(shop.findViewWithTag(ordinaryOffer).findViewWithTag("points_effect_time_badge"));
                    });
                    capture(scenario, "points-shop-grouped-preview.png", "points_shop_preview");

                    onView(withTagValue(is((Object) "points_open_shop")))
                            .perform(NativeUiActions.revealAboveNavigation(), click());
                    awaitTag(scenario, "points_shop_catalog");
                    onView(withTagValue(is((Object) effectOffer))).perform(NativeUiActions.revealAboveNavigation());
                    scenario.onActivity(activity -> {
                        ViewGroup catalog = assertMixedSectionCard(activity, "points_shop_catalog",
                                "points_shop", effectOffer, ordinaryOffer);
                        View extraTime = catalog.findViewWithTag(appTimeOffer);
                        assertNotNull(extraTime);
                        assertTrue(catalog.indexOfChild(extraTime)
                                < catalog.indexOfChild(catalog.findViewWithTag("points_shop_items")));
                        ViewGroup row = catalog.findViewWithTag(effectOffer);
                        assertReadableBadgeStraddlesIconBottom((ViewGroup) row.getChildAt(0));
                    });
                    capture(scenario, "points-shop-grouped-catalog.png", "points_shop_catalog");

                    onView(withId(R.id.button_back)).perform(click());
                    awaitTag(scenario, expiryTag + "0");
                    scenario.onActivity(activity -> {
                        ViewGroup preview = assertMixedSectionCard(activity, "points_inventory_preview",
                                "points_inventory", rowTag, ordinaryTag);
                        View effectRow = preview.findViewWithTag(rowTag);
                        TextView quantity = effectRow.findViewWithTag(quantityTag);
                        assertEquals(context.getString(R.string.points_inventory_quantity, 2), quantity.getText());
                        TextView nearest = effectRow.findViewWithTag(expiryTag + "0");
                        assertFalse(nearest.getText().toString().isBlank());
                        assertNull(effectRow.findViewWithTag(expiryTag + "1"));
                        assertNull(preview.findViewWithTag("points_use:" + first.copyId()));
                        assertNull(preview.findViewWithTag("points_use:" + pending.id()));
                    });
                    capture(scenario, "points-inventory-grouped-preview.png", "points_inventory_preview");
                    openInventory(scenario, expiryTag + "1");
                    scenario.onActivity(activity -> {
                        ViewGroup inventory = assertMixedSectionCard(activity, "points_inventory",
                                "points_inventory", rowTag, ordinaryTag);
                        View row = inventory.findViewWithTag(rowTag);
                        TextView nearest = row.findViewWithTag(expiryTag + "0");
                        TextView later = row.findViewWithTag(expiryTag + "1");
                        assertFalse(nearest.getText().toString().isBlank());
                        assertFalse(later.getText().toString().isBlank());
                        assertFalse(nearest.getText().toString().contentEquals(later.getText()));
                        assertNull(inventory.findViewWithTag("points_use:" + first.copyId()));
                        assertNull(inventory.findViewWithTag("points_use:" + pending.id()));
                        assertNotNull(inventory.findViewWithTag("points_use:" + ordinaryCopy.copyId()));
                    });
                    capture(scenario, "points-inventory-grouped-full.png", "points_inventory");
                }

                long agedAt = ageTimedReceipt(points, subKey, first.copyId(), effect.minutes());
                assertEquals(List.of(stacked.expiresAt().get(1)), inventoryRow(buyer, effect.id()).expiresAt());
                var afterExpiry = buyer.state(PersonId.LOCAL);
                assertEquals(45, afterExpiry.spent());
                assertTrue(afterExpiry.history().stream().anyMatch(entry -> entry.at() == agedAt
                        && entry.label().equals(effect.title()) && entry.points() == -20));
                try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
                    openInventory(scenario, expiryTag + "0");
                    scenario.onActivity(activity -> {
                        View body = activity.findViewById(R.id.role_page_body);
                        View row = body.findViewWithTag(rowTag);
                        assertNull(row.findViewWithTag(quantityTag));
                        assertNull(row.findViewWithTag(expiryTag + "1"));
                    });
                    onView(withTagValue(is((Object) ("points_use:" + ordinaryCopy.copyId()))))
                            .perform(NativeUiActions.revealAboveNavigation(), click());
                    await(() -> buyer.state(PersonId.LOCAL).inventory().size() == 1);
                    assertEquals(1, inventoryRow(buyer, effect.id()).count());
                }
            } finally {
                assertTrue(points.edit().remove(domKey).remove(subKey).commit());
            }
        }
    }

    private static void enableTimedEffects(RemoteStore store, RemoteStore.Peer peer) {
        store.putMetadata(peer.identity, peer.generation, PointsPeer.CAPABILITY, "1");
        store.putMetadata(peer.identity, peer.generation, PointsPeer.TIMED_EFFECTS, "1");
    }

    private static void assertReadableBadgeStraddlesIconBottom(ViewGroup tile) {
        View icon = tile.getChildAt(0);
        assertTrue(icon instanceof ImageView);
        TextView badge = tile.findViewWithTag("points_effect_time_badge");
        assertNotNull(badge);
        assertSame(tile, badge.getParent());
        int iconBottom = icon.getBottom();
        assertTrue(iconBottom > badge.getTop() && iconBottom < badge.getBottom());
        assertEquals(iconBottom, (badge.getTop() + badge.getBottom()) / 2f, 2f);
        Rect visible = new Rect();
        assertTrue(badge.getGlobalVisibleRect(visible));
        assertEquals(badge.getHeight(), visible.height());
        assertEquals(badge.getWidth(), visible.width());
        assertEquals(1, badge.getLayout().getLineCount());
        assertEquals(0, badge.getLayout().getEllipsisCount(0));
    }

    private static void editTimedOfferInHours(PointsRepository author, PersonId sub, String itemId) {
        try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
            awaitTag(scenario, "points_add_adjustment");
            onView(withText(R.string.points_manage_shop)).perform(NativeUiActions.revealAboveNavigation(), click());
            String offerTag = "points_item:" + itemId;
            awaitTag(scenario, offerTag);
            onView(withTagValue(is((Object) offerTag))).perform(NativeUiActions.revealAboveNavigation(), click());
            String duration = "points_effect_duration";
            String unit = "points_effect_duration_unit";
            awaitTag(scenario, duration);
            onView(withTagValue(is((Object) unit))).check(matches(withText(R.string.points_duration_minutes)));
            onView(withTagValue(is((Object) duration))).perform(NativeUiActions.revealAboveNavigation(),
                    replaceText("2"), closeSoftKeyboard());
            onView(withTagValue(is((Object) unit))).perform(NativeUiActions.revealAboveNavigation(), click());
            onView(withText(R.string.points_duration_hours)).inRoot(isDialog()).perform(click());
            onView(withTagValue(is((Object) unit))).check(matches(withText(R.string.points_duration_hours)));
            onView(withTagValue(is((Object) duration))).check(matches(withText("2")));
            onView(withText(R.string.points_require_purchase_approval))
                    .perform(NativeUiActions.revealAboveNavigation(), click());
            onView(withText(R.string.points_save_item)).perform(NativeUiActions.revealAboveNavigation(), click());
            await(() -> author.state(sub).items().stream().anyMatch(item -> item.id().equals(itemId)
                    && item.minutes() == 120 && item.approvalRequired()));
            awaitTag(scenario, "points_shop_order");
        }
    }

    private static PointsRepository.InventoryRow inventoryRow(PointsRepository buyer, String itemId) {
        return buyer.state(PersonId.LOCAL).inventory().stream()
                .filter(row -> row.item().id().equals(itemId)).findFirst().orElseThrow();
    }

    private static void purchaseEffect(PointsRepository buyer, String itemId, int action) {
        try (ActivityScenario<PointsActivity> scenario = ActivityScenario.launch(PointsActivity.class)) {
            String offerTag = "points_item:" + itemId;
            awaitTag(scenario, offerTag);
            onView(withTagValue(is((Object) offerTag))).perform(NativeUiActions.revealAboveNavigation(), click());
            String label = InstrumentationRegistry.getInstrumentation().getTargetContext().getString(action);
            purchaseButton().check(matches(withText(org.hamcrest.Matchers.startsWith(label + "\n")))).perform(click());
            await(() -> buyer.state(PersonId.LOCAL).requests().stream().anyMatch(request ->
                    request.item().id().equals(itemId) && request.status() == PointsRepository.Status.QUEUED));
        }
    }

    private static void openInventory(ActivityScenario<PointsActivity> scenario, String expectedTag) {
        awaitTag(scenario, "points_open_inventory");
        onView(withTagValue(is((Object) "points_open_inventory")))
                .perform(NativeUiActions.revealAboveNavigation(), click());
        awaitTag(scenario, expectedTag);
    }

    private static long ageTimedReceipt(SharedPreferences points, String ledgerKey, String copy, int duration)
            throws Exception {
        JSONObject stored = new JSONObject(points.getString(ledgerKey, ""));
        var history = stored.getJSONObject("ledger").getJSONArray("history");
        long expiredAt = System.currentTimeMillis() - 60_000L;
        long acquiredAt = expiredAt - duration * 60_000L;
        for (int i = 0; i < history.length(); i++) {
            JSONObject row = history.getJSONObject(i);
            if (!row.getString("id").equals("buy:" + copy)) continue;
            assertEquals("PURCHASED", row.getString("event"));
            assertEquals(duration * 60_000L, row.getLong("expiresAt") - row.getLong("at"));
            row.put("at", acquiredAt).put("expiresAt", expiredAt);
            assertTrue(points.edit().putString(ledgerKey, stored.toString()).commit());
            return acquiredAt;
        }
        throw new AssertionError("The acquired effect is missing its durable receipt");
    }

    private void transfer(RemoteExtraTimeUiFixture fixture, RemoteStore dom, RemoteStore.Peer domPeer,
            RemoteStore sub, RemoteStore.Peer subPeer) throws Exception {
        fixture.switchSub();
        var page = PointsRepository.outgoingPage(context, sub, subPeer);
        fixture.switchDom();
        var projection = PointsRepository.acceptPage(context, dom, domPeer, page);
        fixture.switchSub();
        assertFalse(PointsRepository.acceptProjection(context, sub, subPeer, projection));
    }

    private static int stockRows(ViewGroup inventory) {
        int rows = 0;
        for (int i = 0; i < inventory.getChildCount(); i++) {
            Object tag = inventory.getChildAt(i).getTag();
            if (tag instanceof String key && key.startsWith("points_inventory_item:")) rows++;
        }
        return rows;
    }

    private static ViewGroup assertMixedSectionCard(PointsActivity activity, String cardTag,
            String sectionPrefix, String effectTag, String itemTag) {
        ViewGroup body = activity.findViewById(R.id.role_page_body);
        ViewGroup card = body.findViewWithTag(cardTag);
        assertNotNull(card);
        assertSame(body, card.getParent());
        assertNotNull(card.getBackground());
        TextView effects = card.findViewWithTag(sectionPrefix + "_effects");
        TextView items = card.findViewWithTag(sectionPrefix + "_items");
        View effect = card.findViewWithTag(effectTag);
        View item = card.findViewWithTag(itemTag);
        assertNotNull(effects);
        assertNotNull(items);
        assertNotNull(effect);
        assertNotNull(item);
        assertEquals(activity.getString(R.string.points_inventory_effects), effects.getText().toString());
        assertEquals(activity.getString(R.string.points_inventory_items), items.getText().toString());
        int effectsHeading = card.indexOfChild(effects);
        int effectRow = card.indexOfChild(effect);
        int itemsHeading = card.indexOfChild(items);
        int itemRow = card.indexOfChild(item);
        assertTrue(effectsHeading >= 0 && effectsHeading < effectRow);
        assertTrue(effectRow + 1 < itemsHeading && itemsHeading < itemRow);
        View separator = card.getChildAt(itemsHeading - 1);
        int height = separator.getLayoutParams().height;
        assertNotNull(separator.getBackground());
        assertTrue(height > 0 && height <= Math.round(activity.getResources().getDisplayMetrics().density * 2));
        return card;
    }

    private static void awaitTag(ActivityScenario<PointsActivity> scenario, String tag) {
        await(() -> {
            AtomicBoolean drawn = new AtomicBoolean();
            scenario.onActivity(activity -> drawn.set(activity.findViewById(R.id.role_page_body).findViewWithTag(tag) != null));
            return drawn.get();
        });
    }

    private void capture(ActivityScenario<PointsActivity> scenario, String filename) throws Exception {
        capture(scenario, filename, null);
    }

    private void capture(ActivityScenario<PointsActivity> scenario, String filename, String revealTag) throws Exception {
        if (!"true".equals(InstrumentationRegistry.getArguments().getString("points_inventory_capture"))) return;
        if (revealTag != null)
            onView(withTagValue(is((Object) revealTag))).perform(NativeUiActions.revealAboveNavigation());
        CountDownLatch committed = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            View body = activity.findViewById(R.id.role_page_body);
            body.getViewTreeObserver().registerFrameCommitCallback(committed::countDown);
            body.invalidate();
        });
        assertTrue("Points frame did not commit", committed.await(3, TimeUnit.SECONDS));
        var pixels = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
        assertNotNull(pixels);
        try (var output = new java.io.FileOutputStream(new java.io.File(context.getExternalFilesDir(null), filename))) {
            assertTrue(pixels.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output));
        } finally {
            pixels.recycle();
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

    private static void assertPointsReselectionRedrawsBalance(ActivityScenario<PointsActivity> scenario) {
        AtomicReference<View> originalBalance = new AtomicReference<>();
        scenario.onActivity(activity -> originalBalance.set(activity.findViewById(R.id.role_page_body)
                .findViewWithTag("points_balance")));
        assertNotNull(originalBalance.get());
        for (int tap = 0; tap < 3; tap++)
            onView(withId(R.id.nav_points)).perform(click());
        scenario.onActivity(activity -> {
            View updated = activity.findViewById(R.id.role_page_body).findViewWithTag("points_balance");
            assertNotNull(updated);
            assertNotSame("Reselecting Points redraws the loaded page", originalBalance.get(), updated);
        });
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
