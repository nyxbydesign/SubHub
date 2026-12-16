package com.subhub.app.appmode;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.*;
import static androidx.test.espresso.matcher.ViewMatchers.*;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.test.core.app.ActivityScenario;
import androidx.test.espresso.UiController;
import androidx.test.espresso.ViewAction;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.R;
import com.subhub.app.TextFrameWitness;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.UiRefreshWitness;
import com.subhub.app.people.PersonId;
import com.subhub.app.remote.ExtraTimeRequests;
import com.subhub.app.remote.RemoteExtraTimeUiFixture;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.ZonedDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import org.hamcrest.Matcher;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

/** Real request/decision controls against the production facade on an explicitly owned clean guest. */
public final class ExtraTimeUiAndroidTest {
    @Rule public final UiAutomationStateRule automation = new UiAutomationStateRule();
    private Context context;

    @Before public void admit() {
        assertEquals("Owned fresh UI fixture only", "true", InstrumentationRegistry.getArguments()
                .getString("extra_time_ui_fixture"));
        assertTrue(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"));
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertFalse(com.subhub.app.service.ScreenCaptureService.isRunning());
        assertFalse(com.subhub.app.service.ScreenshotAccessibilityService.isRunning());
        // Establish the UI automation connection before any target views are created.
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void requestApproveAndDeclineRetainAllowanceAndInputDrafts() throws Exception {
        assertTrue("Normal-font contract", context.getResources().getConfiguration().fontScale < 1.4f);
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context);
                ExtraTimeOverviewUiFixture overview = new ExtraTimeOverviewUiFixture(context)) {
            seedExpandedOverview(fixture);
            String firstId;
            fixture.setSubAppTimeSupport(false);
            try (UiPage<com.subhub.app.MainActivity> home = openHome(false, null)) {
                await(home, a -> tagged(a, "home_app_time") != null && tagged(a, "home_usage_all") != null);
                overview.assertKnownContact();
                home.onActivity(this::assertYourDomIdentityWithoutPresence);
                home.onActivity(a -> assertNull(tagged(a, "extra_time_inline_submit:" + fixture.firstPackage)));
                capture(home, text(R.string.app_mode_title), "extra-time-overview-collapsed");
                tap("home_usage_all");
                await(home, a -> tagged(a, "extra_time_inline_submit:" + fixture.firstPackage) != null);
                home.onActivity(a -> {
                    assertFalse(tagged(a, "extra_time_inline_submit:" + fixture.firstPackage).isEnabled());
                    assertNotNull(tagged(a, "extra_time_inline_unavailable_reason:" + fixture.firstPackage));
                });
                tap("extra_time_inline_submit:" + fixture.firstPackage);
                assertEquals(0, fixture.subRequests().snapshot(System.currentTimeMillis()).requests.size());
                assertEquals(0, requestTributes());
                capture(home, tag("extra_time_inline_unavailable_reason:" + fixture.firstPackage), "extra-time-overview-update-needed");
                fixture.setSubAppTimeSupport(true);
                await(home, a -> enabled(a, "extra_time_inline_submit:" + fixture.firstPackage));
                // Admission can change after a displayed quote; prove a visible failure without a debit.
                try (SerialGate gate = new SerialGate(home)) {
                    tap("extra_time_inline_submit:" + fixture.firstPackage);
                    await(home, a -> hasText(a, a.getString(R.string.extra_time_inline_submitting)));
                    fixture.setSubAppTimeSupport(false);
                }
                await(home, a -> hasText(a, a.getString(R.string.extra_time_inline_unavailable)));
                assertEquals(0, fixture.subRequests().snapshot(System.currentTimeMillis()).requests.size());
                assertEquals(0, requestTributes());
                fixture.setSubAppTimeSupport(true);
                await(home, a -> enabled(a, "extra_time_inline_submit:" + fixture.firstPackage));
                try (SerialGate gate = new SerialGate(home)) {
                    tap("extra_time_inline_submit:" + fixture.firstPackage);
                    await(home, a -> hasText(a, a.getString(R.string.extra_time_inline_submitting)));
                    tap("extra_time_inline_submit:" + fixture.firstPackage); // Disabled native second tap.
                    home.onActivity(a -> assertFalse(tagged(a, "extra_time_inline_submit:" + fixture.firstPackage).isEnabled()));
                    tap("home_usage_all");
                    home.onActivity(a -> assertNull(tagged(a, "extra_time_inline_submit:" + fixture.firstPackage)));
                    tap("home_usage_all");
                    await(home, a -> hasText(a, a.getString(R.string.extra_time_inline_submitting)));
                    overview.decorate(com.subhub.app.people.PersonSnapshot.Connection.OFFLINE);
                    home.recreate();
                    await(home, a -> hasText(a, a.getString(R.string.extra_time_inline_submitting)));
                    overview.assertKnownContact();
                    home.onActivity(this::assertYourDomIdentityWithoutPresence);
                    assertEquals(0, fixture.subRequests().snapshot(System.currentTimeMillis()).requests.size());
                    assertEquals(0, requestTributes());
                }
                await(home, a -> hasText(a, a.getString(R.string.extra_time_pending))
                        && hasText(a, a.getString(R.string.extra_time_inline_saved)));
                firstId = request(fixture.subRequests(), fixture.firstPackage).id;
                assertEquals(1, fixture.subRequests().snapshot(System.currentTimeMillis()).requests.size());
                assertEquals(1, requestTributes());
                home.onActivity(a -> assertNull(tagged(a, "extra_time_inline_submit:" + fixture.firstPackage)));
                capture(home, tag("extra_time_inline_status:" + fixture.firstPackage), "extra-time-overview-pending");
            }
            fixture.transfer(); fixture.switchDom();
            try (UiPage<ExtraTimeActivity> dom = openDom(fixture.subPerson)) {
                String inputTag = "extra_time_minutes:" + firstId;
                await(dom, a -> tagged(a, inputTag) != null);
                dom.onActivity(a -> { assertFalse(tagged(a, inputTag).hasFocus()); assertFocusCatcher(a); });
                tap(inputTag);
                dom.onActivity(a -> assertTrue(tagged(a, inputTag).hasFocus()));
                onView(withTagValue(equalTo(inputTag))).perform(clearText(), typeText("25"), closeSoftKeyboard());
                dom.recreate();
                await(dom, a -> tagged(a, inputTag) instanceof EditText
                        && "25".contentEquals(((EditText) tagged(a, inputTag)).getText()));
                dom.onActivity(a -> { assertFalse(tagged(a, inputTag).hasFocus()); assertFocusCatcher(a); });
                capture(dom, text(R.string.extra_time_minutes), "extra-time-dom-review");
                tap("extra_time_approve:" + firstId);
                await(dom, a -> hasText(a, a.getString(R.string.extra_time_approved, 25)));
            }
            fixture.transfer(); fixture.switchSub(); overview.decorate(com.subhub.app.people.PersonSnapshot.Connection.OFFLINE);
            ExtraTimeRequests.App approved = app(fixture.subRequests(), fixture.firstPackage);
            assertEquals("One-time bonus", 25, approved.bonusMinutes);
            assertEquals("Daily allowance is unchanged", 5, approved.dailyMinutes);
            assertTrue(approved.remainingMillis > 0);
            assertEquals("Exhausted app sorts before one with approved remaining credit", fixture.secondPackage,
                    fixture.subRequests().snapshot(System.currentTimeMillis()).apps.get(0).packageName);
            try (UiPage<com.subhub.app.MainActivity> home = openHome(false, null)) {
                await(home, a -> tagged(a, "home_app_time") != null
                        && hasText(a, a.getString(R.string.role_allowance_usage, 5L, 30)));
                home.onActivity(a -> assertNull(tagged(a, "extra_time_inline_submit:" + fixture.firstPackage)));
                tap("home_usage_all");
                await(home, a -> hasText(a, a.getString(R.string.extra_time_approved, 25)));
                home.onActivity(a -> {
                    View row = tagged(a, "home_app_time:" + fixture.firstPackage);
                    assertNotNull(row);
                    assertTrue(hasText(row, a.getString(R.string.role_allowance_usage, 5L, 30)));
                    assertTrue(hasText(row, a.getString(R.string.extra_time_approved, 25)));
                    assertFalse(hasText(row, a.getString(R.string.extra_time_bonus_today, 25)));
                    assertFalse(hasText(row, a.getString(R.string.extra_time_remaining, 25L)));
                });
                capture(home, tag("extra_time_inline_status:" + fixture.firstPackage), "extra-time-overview-approved");
            }
            String secondId;
            try (UiPage<com.subhub.app.MainActivity> home = openHome(false, null)) {
                await(home, a -> tagged(a, "home_usage_all") != null);
                AtomicReference<com.subhub.app.MainActivity> original = new AtomicReference<>();
                home.onActivity(a -> {
                    original.set(a);
                    // A notification posted before the update still targets the legacy Activity.
                    a.startActivity(new android.content.Intent(a, ExtraTimeActivity.class)
                            .putExtra(com.subhub.app.people.PersonRoutes.EXTRA_PERSON_ID, PersonId.LOCAL.value())
                            .putExtra(ExtraTimeActivity.EXTRA_PACKAGE, fixture.secondPackage));
                });
                await(home, a -> tagged(a, "extra_time_inline_submit:" + fixture.secondPackage) != null);
                home.onActivity(a -> {
                    assertSame("Warm Overview request reuses its Activity", original.get(), a);
                    assertFalse(a.getIntent().hasExtra(ExtraTimeActivity.EXTRA_OVERVIEW_LIMITS));
                });
                tap("home_usage_all"); home.recreate();
                await(home, a -> tagged(a, "home_usage_all") != null);
                home.onActivity(a -> assertNull("Consumed route must not reopen controls", tagged(a,
                        "extra_time_inline_submit:" + fixture.secondPackage)));
                tap("home_usage_all");
                await(home, a -> enabled(a, "extra_time_inline_submit:" + fixture.secondPackage));
                tap("extra_time_inline_submit:" + fixture.secondPackage);
                await(home, a -> hasText(a, a.getString(R.string.extra_time_pending)));
                secondId = request(fixture.subRequests(), fixture.secondPackage).id;
            }
            fixture.transfer(); fixture.switchDom();
            try (UiPage<ExtraTimeActivity> dom = openDom(fixture.subPerson)) {
                await(dom, a -> tagged(a, "extra_time_decline:" + secondId) != null);
                tap("extra_time_decline:" + secondId);
                await(dom, a -> hasText(a, a.getString(R.string.extra_time_declined)));
            }
            fixture.transfer(); fixture.switchSub(); overview.decorate(com.subhub.app.people.PersonSnapshot.Connection.OFFLINE);
            ZonedDateTime now = ZonedDateTime.now();
            ZonedDateTime dayStart = now.toLocalDate().atStartOfDay(now.getZone());
            String previousDay = fixture.seedExpiredRequest(fixture.secondPackage, dayStart.minusSeconds(1));
            String currentDay = fixture.seedExpiredRequest(fixture.firstPackage, dayStart);
            ExtraTimeRequests.Snapshot history = fixture.subRequests().snapshot(System.currentTimeMillis());
            assertTrue("Prior-day request survives in history", history.requests.stream()
                    .anyMatch(request -> previousDay.equals(request.id) && !history.isOnSubDay(request)));
            assertTrue("Midnight starts the current allowance day", history.requests.stream()
                    .anyMatch(request -> currentDay.equals(request.id) && history.isOnSubDay(request)));
            try (UiPage<com.subhub.app.MainActivity> home = openHome(true, fixture.secondPackage)) {
                await(home, a -> hasText(a, a.getString(R.string.extra_time_declined)));
                home.onActivity(a -> {
                    assertNull(tagged(a, "extra_time_receipt:" + previousDay));
                    assertNotNull("Today's expired request is still visible",
                            tagged(a, "extra_time_receipt:" + currentDay));
                });
                assertEquals(0, app(fixture.subRequests(), fixture.secondPackage).bonusMinutes);
                assertEquals(10, app(fixture.subRequests(), fixture.secondPackage).dailyMinutes);
                capture(home, tag("extra_time_inline_status:" + fixture.secondPackage), "extra-time-overview-declined");
                tap("extra_time_inline_submit:" + fixture.secondPackage);
                await(home, a -> hasText(a, a.getString(R.string.extra_time_pending)));
                String nextId = request(fixture.subRequests(), fixture.secondPackage).id;
                assertNotEquals(secondId, nextId);
                home.recreate();
                await(home, a -> tagged(a, "extra_time_receipt:" + nextId) != null
                        && tagged(a, "extra_time_receipt:" + nextId).getHeight() > 0);
                home.onActivity(a -> {
                    View declined = tagged(a, "extra_time_receipt:" + secondId);
                    View pending = tagged(a, "extra_time_receipt:" + nextId);
                    assertNull(tagged(a, "extra_time_receipt:" + previousDay));
                    assertNotNull(declined); assertNotNull(pending); assertNotSame(declined, pending);
                    assertTrue(hasText(declined, a.getString(R.string.extra_time_declined)));
                    assertFalse(hasText(declined, a.getString(R.string.extra_time_pending)));
                    assertTrue(hasText(pending, a.getString(R.string.extra_time_pending)));
                    assertFalse(hasText(pending, a.getString(R.string.extra_time_declined)));
                    assertTrue("Newest receipt stays separate above its predecessor", pending.getBottom() <= declined.getTop());
                    assertNull(tagged(a, "extra_time_inline_submit:" + fixture.secondPackage));
                });
                capture(home, tag("extra_time_inline_status:" + fixture.secondPackage), "extra-time-overview-repeated-request");
            }
        }
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 30)
    public void decisionFailureShowsBottomSnackbarWithoutRepeatingOnRefresh() throws Exception {
        Field snapshot = ExtraTimeActivity.class.getDeclaredField("snapshot");
        snapshot.setAccessible(true);
        Method actionFailed = ExtraTimeActivity.class.getDeclaredMethod(
                "actionFailed", String.class, Exception.class);
        actionFailed.setAccessible(true);
        int messageId = com.google.android.material.R.id.snackbar_text;
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            ExtraTimeRequests.Snapshot quote = fixture.subRequests().snapshot(System.currentTimeMillis());
            ExtraTimeRequests.Request request = fixture.subRequests().submit(
                    fixture.firstPackage, quote.tributeCents, quote.currency);
            fixture.transfer();
            fixture.switchDom();
            try (UiPage<ExtraTimeActivity> dom = openDom(fixture.subPerson)) {
                String approval = "extra_time_approve:" + request.id;
                await(dom, a -> a.hasWindowFocus() && enabled(a, approval));
                AtomicReference<Object> before = new AtomicReference<>();
                AtomicReference<View> lastMessage = new AtomicReference<>();
                AtomicInteger appearances = new AtomicInteger();
                dom.onActivity(a -> {
                    View root = a.findViewById(android.R.id.content);
                    assertNull(root.findViewById(messageId));
                    root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
                        View message = root.findViewById(messageId);
                        if (lastMessage.getAndSet(message) != message && message != null) {
                            appearances.incrementAndGet();
                        }
                    });
                    before.set(snapshotValue(snapshot, a));
                    // Deliver the real UI callback without running or changing a decision operation.
                    try {
                        actionFailed.invoke(a, "decision:" + request.id, new IllegalStateException("Fixture failure"));
                    } catch (ReflectiveOperationException error) {
                        throw new AssertionError(error);
                    }
                });
                try {
                    await(dom, a -> {
                        TextView message = a.findViewById(messageId);
                        return message != null && message.isShown()
                                && message.getParent() instanceof View content
                                && content.getParent() instanceof View bar
                                && bar.isAttachedToWindow() && bar.isLaidOut()
                                && bar.getTranslationY() == 0 && bar.getAlpha() == 1;
                    });
                } catch (AssertionError failure) {
                    throw new AssertionError("No in-window notice after the active decision failure callback", failure);
                }
                AtomicReference<TextView> visible = new AtomicReference<>();
                AtomicReference<View> scroll = new AtomicReference<>();
                AtomicReference<TextView> stableWitness = new AtomicReference<>();
                AtomicReference<Rect> barBounds = new AtomicReference<>();
                AtomicReference<Rect> visibleBarBounds = new AtomicReference<>();
                AtomicReference<Rect> messageBounds = new AtomicReference<>();
                AtomicReference<Rect> usableWindow = new AtomicReference<>();
                dom.onActivity(a -> {
                    TextView message = a.findViewById(messageId);
                    assertNotNull(message);
                    // Material wraps the snackbar_text view in its content layout inside the bar.
                    View bar = (View) message.getParent().getParent();
                    View container = (View) bar.getParent();
                    ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) bar.getLayoutParams();
                    assertEquals("Snackbar follows its container's bottom anchor",
                            container.getHeight() - container.getPaddingBottom() - margins.bottomMargin,
                            bar.getBottom());
                    visible.set(message);
                    scroll.set(a.findViewById(R.id.role_page_scroll));
                    ViewGroup intro = a.findViewById(android.R.id.content).findViewWithTag("extra_time_intro");
                    assertNotNull(intro);
                    stableWitness.set((TextView) intro.getChildAt(0));
                    int[] origin = new int[2];
                    bar.getLocationOnScreen(origin);
                    barBounds.set(new Rect(origin[0], origin[1],
                            origin[0] + bar.getWidth(), origin[1] + bar.getHeight()));
                    visibleBarBounds.set(TextFrameWitness.screenClip(bar));
                    messageBounds.set(TextFrameWitness.screenClip(message));
                    WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(bar);
                    assertNotNull(insets);
                    Rect window = new Rect(a.getWindowManager().getCurrentWindowMetrics().getBounds());
                    Insets navigation = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
                    window.inset(navigation.left, navigation.top, navigation.right, navigation.bottom);
                    usableWindow.set(window);
                });
                String run = InstrumentationRegistry.getArguments().getString("evidence_run", "extra-time-ui");
                // The review can prove a newly composed frame without tinting the marker during the Snackbar animation.
                TextFrameWitness.capture(stableWitness.get(), scroll.get(), run, "extra-time-dom-action-failed");
                dom.onActivity(a -> {
                    assertSame(visible.get(), a.findViewById(messageId));
                    assertEquals(a.getText(R.string.extra_time_action_failed).toString(),
                            visible.get().getText().toString());
                    assertEquals("The full Snackbar is visible", barBounds.get(), visibleBarBounds.get());
                    assertTrue("Message fits in the attached Snackbar", barBounds.get().contains(messageBounds.get()));
                    Rect window = usableWindow.get();
                    Rect bar = barBounds.get();
                    assertTrue("Snackbar clears system navigation: " + bar + " inside " + window, window.contains(bar));
                    assertFalse(a.isFinishing());
                });
                await(dom, a -> snapshotValue(snapshot, a) != before.get() && a.findViewById(messageId) == null);
                dom.onActivity(a -> before.set(snapshotValue(snapshot, a)));
                await(dom, a -> snapshotValue(snapshot, a) != before.get());
                dom.onActivity(a -> {
                    assertNull("The next refresh does not repeat the notice", a.findViewById(messageId));
                    assertEquals("Only one Snackbar appeared through both refreshes", 1, appearances.get());
                    assertTrue(enabled(a, approval));
                    assertFalse(a.isFinishing());
                });
            }
        }
    }

    private static Object snapshotValue(Field snapshot, ExtraTimeActivity activity) {
        try {
            return snapshot.get(activity);
        } catch (IllegalAccessException error) {
            throw new AssertionError(error);
        }
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void remoteRequestIconArrivesWithoutPollingAndRevocationClearsIt() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            ExtraTimeRequests.Snapshot before = fixture.subRequests().snapshot(System.currentTimeMillis());
            ExtraTimeRequests.Request sent = fixture.subRequests().submit(fixture.firstPackage, before.tributeCents, before.currency);
            fixture.transfer(); fixture.switchDom(); fixture.installRemoteIcons();
            ExtraTimeRequests.Request received = request(fixture.domRequests(), fixture.firstPackage);
            assertNotNull(received.appIcon); assertEquals(fixture.firstPackage, received.appIcon.packageName);
            assertNull(received.appIcon.descriptor);
            AtomicReference<android.widget.ImageView> displayed = new AtomicReference<>();
            try (UiPage<ExtraTimeActivity> dom = openDom(fixture.subPerson)) {
                String iconTag = "extra_time_app_icon:" + fixture.firstPackage;
                String inputTag = "extra_time_minutes:" + sent.id;
                await(dom, a -> tagged(a, inputTag) != null);
                dom.onActivity(a -> {
                    android.widget.ImageView icon = (android.widget.ImageView) tagged(a, iconTag);
                    assertNotNull(icon); assertNotNull("Do not use this device's same-package icon", icon.getImageTintList());
                    try {
                        java.lang.reflect.Field clock = ExtraTimeActivity.class.getDeclaredField("clock"); clock.setAccessible(true);
                        java.lang.reflect.Field tick = ExtraTimeActivity.class.getDeclaredField("refreshTick"); tick.setAccessible(true);
                        ((android.os.Handler) clock.get(a)).removeCallbacks((Runnable) tick.get(a));
                    } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
                });
                onView(withTagValue(equalTo(inputTag))).perform(reveal(), replaceText("23"), closeSoftKeyboard());
                fixture.offerRemoteIcon();
                await(dom, a -> remotePixel((android.widget.ImageView) tagged(a, iconTag)));
                dom.onActivity(a -> {
                    assertEquals("23", ((EditText) tagged(a, inputTag)).getText().toString());
                    displayed.set((android.widget.ImageView) tagged(a, iconTag));
                });
                capture(dom, textWithValue(received.appLabel), "extra-time-dom-remote-icon");
                int[] origin = new int[2];
                dom.onActivity(a -> {
                    android.widget.ImageView icon = displayed.get(); icon.getLocationOnScreen(origin);
                    Rect full = new Rect(origin[0], origin[1], origin[0] + icon.getWidth(), origin[1] + icon.getHeight());
                    assertTrue("Remote icon is fully visible in the captured frame", TextFrameWitness.screenClip(icon).contains(full));
                    origin[0] += icon.getWidth() / 2; origin[1] += icon.getHeight() / 2;
                });
                String run = InstrumentationRegistry.getArguments().getString("evidence_run", "extra-time-ui");
                android.graphics.Bitmap pixels = android.graphics.BitmapFactory.decodeFile(new java.io.File(context.getFilesDir(),
                        "ui-v3/" + run + "/extra-time-dom-remote-icon.png").getAbsolutePath());
                assertNotNull(pixels);
                try { assertEquals("Captured remote artwork is not a local same-package icon",
                        android.graphics.Color.MAGENTA, pixels.getPixel(origin[0], origin[1])); }
                finally { pixels.recycle(); }
                dom.recreate();
                await(dom, a -> remotePixel((android.widget.ImageView) tagged(a, iconTag)));
                dom.onActivity(a -> displayed.set((android.widget.ImageView) tagged(a, iconTag)));
                fixture.revokeRemoteIconPeer();
                long until = SystemClock.uptimeMillis() + 5_000L;
                java.util.concurrent.atomic.AtomicBoolean cleared = new java.util.concurrent.atomic.AtomicBoolean();
                do {
                    InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> cleared.set(displayed.get().getImageTintList() != null));
                    if (!cleared.get()) SystemClock.sleep(40);
                } while (!cleared.get() && SystemClock.uptimeMillis() < until);
                assertTrue("Revoked remote pixels cannot remain in the bound view", cleared.get());
            }
        }
    }

    private static boolean remotePixel(android.widget.ImageView icon) {
        if (icon == null || icon.getImageTintList() != null
                || !(icon.getDrawable() instanceof android.graphics.drawable.BitmapDrawable)) return false;
        android.graphics.Bitmap bitmap = ((android.graphics.drawable.BitmapDrawable) icon.getDrawable()).getBitmap();
        return bitmap.getPixel(bitmap.getWidth() / 2, bitmap.getHeight() / 2) == android.graphics.Color.MAGENTA;
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void unavailableRequestExplainsItsStateAndRecoversBeforeOneTapSubmission() throws Exception {
        assertTrue("Normal-font contract", context.getResources().getConfiguration().fontScale < 1.4f);
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context);
                ExtraTimeOverviewUiFixture overview = new ExtraTimeOverviewUiFixture(context)) {
            android.content.SharedPreferences settings = context.getSharedPreferences(
                    com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME, 0);
            // Change only this explicitly owned inactive guest's synthetic session setting.
            assertTrue(settings.edit().putBoolean(AppModeManager.KEY_ARMED, false).commit());
            String tag = "extra_time_inline_submit:" + fixture.firstPackage;
            try (UiPage<com.subhub.app.MainActivity> sub = openHome(true, fixture.firstPackage)) {
                await(sub, a -> tagged(a, tag) != null);
                sub.onActivity(a -> {
                    TextView button = (TextView) tagged(a, tag);
                    assertFalse(button.isEnabled());
                    assertRequestLabel(button, R.string.extra_time_request_unavailable,
                            a.getString(R.string.extra_time_no_tribute));
                    assertEquals(0.5f, button.getAlpha(), 0.01f);
                    TextView reason = (TextView) tagged(a, "extra_time_inline_unavailable_reason:" + fixture.firstPackage);
                    assertNotNull("Explain the disabled control next to the control", reason);
                    assertEquals("App limits must be active to request time", reason.getText().toString());
                });
                assertTrue("Displaying an unavailable action never submits", fixture.subRequests()
                        .snapshot(System.currentTimeMillis()).requests.isEmpty());
                capture(sub, value -> ("extra_time_inline_unavailable_reason:" + fixture.firstPackage).equals(value.getTag()),
                        "extra-time-overview-unavailable");
                sub.recreate();
                await(sub, a -> tagged(a, tag) != null && !tagged(a, tag).isEnabled());
                assertTrue(settings.edit().putBoolean(AppModeManager.KEY_ARMED, true).commit());
                await(sub, a -> tagged(a, tag) != null && tagged(a, tag).isEnabled());
                sub.onActivity(a -> {
                    TextView button = (TextView) tagged(a, tag);
                    assertRequestLabel(button, R.string.extra_time_request, oneUnitTribute(a));
                    assertEquals(1f, button.getAlpha(), 0.01f);
                    assertNull(tagged(a, "extra_time_inline_unavailable_reason:" + fixture.firstPackage));
                });
                tap(tag);
                await(sub, a -> hasText(a, a.getString(R.string.extra_time_pending)));
                ExtraTimeRequests.Snapshot result = fixture.subRequests().snapshot(System.currentTimeMillis());
                assertEquals("One native tap submits exactly one request", 1, result.requests.size());
                assertEquals(fixture.firstPackage, result.requests.get(0).packageName);
                assertEquals(5, app(fixture.subRequests(), fixture.firstPackage).dailyMinutes);
            }
        }
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void unsupportedPeerExplainsCapabilityAndRecoversAfterNegotiation() throws Exception {
        assertTrue("Normal-font contract", context.getResources().getConfiguration().fontScale < 1.4f);
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context);
                ExtraTimeOverviewUiFixture overview = new ExtraTimeOverviewUiFixture(context)) {
            new AppTimerManager(context).updateAllowances(Map.of(fixture.secondPackage, 30));
            assertTrue(context.getSharedPreferences(com.subhub.app.penance.PenanceManager.PREFS_NAME, 0)
                    .edit().putBoolean("rule_extra_time_request_enabled", false).commit());
            fixture.setSubAppTimeSupport(false);
            String tag = "extra_time_inline_submit:" + fixture.firstPackage;
            try (UiPage<com.subhub.app.MainActivity> sub = openHome(false, null)) {
                await(sub, a -> tagged(a, "home_usage_all") != null);
                sub.onActivity(a -> assertNull(tagged(a, tag)));
                tap("home_usage_all");
                await(sub, a -> tagged(a, tag) != null);
                sub.onActivity(a -> {
                    TextView button = (TextView) tagged(a, tag);
                    assertFalse(button.isEnabled());
                    assertRequestLabel(button, R.string.extra_time_request_unavailable,
                            a.getString(R.string.extra_time_no_tribute));
                    TextView reason = (TextView) tagged(a, "extra_time_inline_unavailable_reason:" + fixture.firstPackage);
                    assertNotNull(reason);
                    assertEquals("App-time request support has not been confirmed. Reconnect with your Dom and check that both apps are up to date.",
                            reason.getText().toString());
                });
                capture(sub, value -> ("extra_time_inline_unavailable_reason:" + fixture.firstPackage).equals(value.getTag()),
                        "extra-time-overview-support-unconfirmed");
                assertTrue(fixture.subRequests().snapshot(System.currentTimeMillis()).requests.isEmpty());
                // A freshly confirmed supported handshake, not a tap, makes submission available.
                fixture.setSubAppTimeSupport(true);
                await(sub, a -> tagged(a, tag) != null && tagged(a, tag).isEnabled());
                sub.onActivity(a -> assertRequestLabel((TextView) tagged(a, tag), R.string.extra_time_request,
                        a.getString(R.string.extra_time_no_tribute)));
                tap(tag);
                await(sub, a -> hasText(a, a.getString(R.string.extra_time_pending))
                        && tagged(a, "home_usage_all") == null);
                ExtraTimeRequests.Snapshot result = fixture.subRequests().snapshot(System.currentTimeMillis());
                assertEquals(1, result.requests.size());
                assertEquals(0, result.requests.get(0).tributeCents);
                assertTrue(new com.subhub.app.penance.PenanceManager(context)
                        .snapshot(System.currentTimeMillis()).getEvents().isEmpty());
            }
        }
    }

    private void seedExpandedOverview(RemoteExtraTimeUiFixture fixture) {
        var packages = new LinkedHashSet<>(List.of(fixture.firstPackage, fixture.secondPackage));
        var manager = context.getPackageManager();
        List<String> extra = manager.getInstalledApplications(0).stream()
                .map(app -> app.packageName)
                .filter(name -> !name.equals(context.getPackageName()) && !packages.contains(name))
                .filter(name -> manager.getLaunchIntentForPackage(name) != null)
                .sorted().limit(2).collect(java.util.stream.Collectors.toList());
        assertEquals("Two extra launcher apps are required for expand and collapse", 2, extra.size());
        packages.addAll(extra);
        new AppModeManager(context).saveTimeLimitSelectedPackages(packages);
        new AppTimerManager(context).saveAllowances(packages, Map.of(
                fixture.firstPackage, 5, fixture.secondPackage, 10, extra.get(0), 30, extra.get(1), 45));
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void largeFontNarrowReviewKeepsControlsAndReceiptsReadable() throws Exception {
        assertTrue("Owned large-font contract", context.getResources().getConfiguration().fontScale >= 1.4f);
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context);
                ExtraTimeOverviewUiFixture overview = new ExtraTimeOverviewUiFixture(context)) {
            try (UiPage<com.subhub.app.MainActivity> home = openHome(true, fixture.firstPackage)) {
                String progressTag = "allowance_progress:" + fixture.firstPackage;
                await(home, a -> tagged(a, progressTag) != null && tagged(a, progressTag).getHeight() > 0);
                narrow(home);
                home.onActivity(a -> {
                    View block = tagged(a, "home_app_time:" + fixture.firstPackage);
                    View progress = tagged(a, progressTag);
                    View icon = tagged(a, "home_app_icon:" + fixture.firstPackage);
                    ViewGroup details = (ViewGroup) progress.getParent();
                    View nameAndTime = details.getChildAt(0);
                    assertSame(icon.getParent(), details.getParent());
                    assertSame(block, ((View) icon.getParent()).getParent());
                    assertTrue(nameAndTime.getBottom() <= progress.getTop());
                    assertEquals(nameAndTime.getLeft(), progress.getLeft());
                    assertEquals(nameAndTime.getRight(), progress.getRight());
                    assertEquals(icon.getHeight(), icon.getWidth());
                    assertEquals(progress.getBottom() - nameAndTime.getTop(), icon.getHeight());
                    assertTrue("App icon is vertically centered in the usage row",
                            Math.abs(icon.getTop() + icon.getBottom() - ((View) icon.getParent()).getHeight()) <= 1);
                    assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER,
                            ((android.widget.ImageView) icon).getScaleType());
                    com.subhub.app.NativeUiActions.assertCenteredDrawableAtSize((android.widget.ImageView) icon,
                            com.subhub.app.people.PersonUi.dp(a, 32) + progress.getHeight()
                                    - com.subhub.app.people.PersonUi.dp(a, 2));
                    assertTrue(hasText(block, a.getString(R.string.role_allowance_usage, 5L, 5L)));
                    readable(block);
                });
                capture(home, textWithValue(context.getString(R.string.role_allowance_usage, 5L, 5L)),
                        "extra-time-overview-large-font");
            }
            assertTrue(context.getSharedPreferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME, 0)
                    .edit().putBoolean(AppTimerManager.KEY_PER_APP_ENABLED, false)
                    .putBoolean(AppTimerManager.KEY_TOTAL_ENABLED, true)
                    .putInt(AppTimerManager.KEY_TOTAL_MINUTES, 15).commit());
            String id;
            try (UiPage<com.subhub.app.MainActivity> home = openHome(true, fixture.firstPackage)) {
                await(home, a -> tagged(a, "extra_time_inline_submit:" + fixture.firstPackage) != null);
                narrow(home);
                home.onActivity(a -> {
                    assertFalse(a.getIntent().hasExtra(ExtraTimeActivity.EXTRA_OVERVIEW_LIMITS));
                    assertYourDomIdentityWithoutPresence(a);
                    View block = tagged(a, "home_app_time:" + fixture.firstPackage);
                    assertNotNull(block);
                    TextView button = block.findViewWithTag("extra_time_inline_submit:" + fixture.firstPackage);
                    assertRequestLabel(button, R.string.extra_time_request, oneUnitTribute(a));
                    View icon = tagged(a, "home_app_icon:" + fixture.firstPackage);
                    assertEquals(com.subhub.app.people.PersonUi.dp(a, 24), icon.getWidth());
                    assertEquals(icon.getWidth(), icon.getHeight());
                    assertFalse(hasText(block, a.getString(R.string.role_allowance_usage, 5L, 5)));
                    assertFalse("No inactive individual-budget progress", hasProgress(block));
                });
                capture(home, tag("extra_time_inline_submit:" + fixture.firstPackage), "extra-time-overview-shared-only-large-font");
                tap("extra_time_inline_submit:" + fixture.firstPackage);
                await(home, a -> hasText(a, a.getString(R.string.extra_time_pending)));
                id = request(fixture.subRequests(), fixture.firstPackage).id;
            }
            fixture.transfer(); fixture.switchDom();
            try (UiPage<ExtraTimeActivity> dom = openDom(fixture.subPerson)) {
                String inputTag = "extra_time_minutes:" + id;
                await(dom, a -> tagged(a, inputTag) != null); narrow(dom);
                dom.onActivity(ExtraTimeUiAndroidTest::assertFocusCatcher);
                capture(dom, text(R.string.extra_time_minutes), "extra-time-dom-large-font");
                tap(inputTag);
                dom.onActivity(a -> assertTrue(tagged(a, inputTag).hasFocus()));
                onView(withTagValue(equalTo(inputTag))).perform(clearText(), typeText("30"), closeSoftKeyboard());
                // Separate native input delivery from recreation persistence; retain the actual failed
                // editor before ActivityScenario teardown removes the only useful on-screen witness.
                String run = InstrumentationRegistry.getArguments().getString("evidence_run", "extra-time-ui");
                assertTrue(run.matches("[A-Za-z0-9_-]+"));
                java.io.File folder = new java.io.File(context.getFilesDir(), "ui-v3/" + run);
                assertTrue(folder.isDirectory() || folder.mkdirs());
                org.json.JSONArray observations = new org.json.JSONArray();
                java.util.function.BiConsumer<ExtraTimeActivity, String> observe = (a, phase) -> {
                    try {
                        View field = tagged(a, inputTag);
                        java.lang.reflect.Field draftsField = ExtraTimeActivity.class.getDeclaredField("minuteDrafts");
                        draftsField.setAccessible(true);
                        android.os.Bundle drafts = (android.os.Bundle) draftsField.get(a);
                        org.json.JSONObject state = new org.json.JSONObject().put("phase", phase)
                                .put("elapsedRealtime", SystemClock.elapsedRealtime())
                                .put("editorPresent", field instanceof EditText)
                                .put("editorText", field instanceof EditText ? ((EditText) field).getText().toString() : org.json.JSONObject.NULL)
                                .put("retainedDraft", drafts.containsKey(id) ? drafts.getString(id) : org.json.JSONObject.NULL)
                                .put("editorFocused", field != null && field.hasFocus())
                                .put("windowFocused", a.hasWindowFocus())
                                .put("domUnlocked", com.subhub.app.security.ControllerPinManager.isDomWorkspaceUnlocked())
                                .put("introPresent", tagged(a, "extra_time_intro") != null);
                        observations.put(state);
                        android.util.Log.i("ExtraTimeDraftWitness", state.toString());
                        java.nio.file.Files.write(new java.io.File(folder,
                                "extra-time-large-font-draft.json").toPath(),
                                observations.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    } catch (Exception failure) { throw new AssertionError("Could not retain synthetic draft witness", failure); }
                };
                try {
                    dom.onActivity(a -> {
                        observe.accept(a, "before-recreate");
                        assertTrue("Native input must reach the editor before testing restoration", tagged(a, inputTag) instanceof EditText);
                        assertEquals("Native input must be witnessed before recreation", "30", ((EditText) tagged(a, inputTag)).getText().toString());
                    });
                    dom.recreate();
                    try {
                        await(dom, a -> tagged(a, inputTag) instanceof EditText
                                && "30".contentEquals(((EditText) tagged(a, inputTag)).getText()));
                    } finally { dom.onActivity(a -> observe.accept(a, "after-recreate")); }
                } catch (AssertionError failure) {
                    try {
                        android.graphics.Bitmap pixels = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
                        assertNotNull("Retain failed editor before teardown", pixels);
                        try (java.io.FileOutputStream output = new java.io.FileOutputStream(
                                new java.io.File(folder, "extra-time-large-font-draft-failure.png"))) {
                            assertTrue(pixels.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output));
                        } finally { pixels.recycle(); }
                    } catch (Exception | AssertionError evidenceFailure) { failure.addSuppressed(evidenceFailure); }
                    throw failure;
                }
                narrow(dom);
                dom.onActivity(a -> {
                    assertFalse(tagged(a, inputTag).hasFocus()); assertFocusCatcher(a);
                    assertFalse(hasProgress(a.findViewById(android.R.id.content)));
                    readable(a.findViewById(android.R.id.content));
                });
            }
        }
    }

    private UiPage<com.subhub.app.MainActivity> openHome(boolean expanded, String packageName) {
        android.content.Intent intent = expanded ? ExtraTimeActivity.intent(context, PersonId.LOCAL, packageName)
                : new android.content.Intent(context, com.subhub.app.MainActivity.class).setAction(android.content.Intent.ACTION_MAIN);
        return new UiPage<>(ActivityScenario.launch(intent));
    }

    private UiPage<ExtraTimeActivity> openDom(PersonId person) {
        return new UiPage<>(ActivityScenario.launch(ExtraTimeActivity.intent(context, person, null)));
    }

    private static <A extends androidx.appcompat.app.AppCompatActivity> void narrow(UiPage<A> scenario) throws Exception {
        scenario.onActivity(a -> a.getWindow().setLayout(Math.round(320 * a.getResources().getDisplayMetrics().density),
                WindowManager.LayoutParams.MATCH_PARENT));
        await(scenario, a -> a.getWindow().getDecorView().getWidth() > 0 && a.getWindow().getDecorView().getWidth()
                <= Math.round(320 * a.getResources().getDisplayMetrics().density) + 1);
    }

    private static View tagged(android.app.Activity activity, String tag) {
        return activity.findViewById(android.R.id.content).findViewWithTag(tag);
    }

    private static boolean enabled(android.app.Activity activity, String tag) {
        View view = tagged(activity, tag); return view != null && view.isEnabled();
    }

    private static Predicate<TextView> tag(String tag) { return view -> tag.equals(view.getTag()); }

    private int requestTributes() {
        int count = 0;
        for (com.subhub.app.penance.PenanceEvent event : com.subhub.app.penance.PenanceManager.readRetainedStatistics(context).events)
            if (event.getInfraction() == com.subhub.app.penance.PenanceInfraction.EXTRA_TIME_REQUEST) count++;
        return count;
    }

    private void assertYourDomIdentityWithoutPresence(com.subhub.app.MainActivity activity) {
        View identity = tagged(activity, "home_assigned_dom_connection");
        assertNotNull("The assigned Dom card must actually be present", identity);
        assertTrue(identity.isShown()); assertTrue(identity.isClickable());
        assertTrue("The known Dom identity stays visible", hasText(identity, "Morgan"));
        View card = (View) identity.getParent();
        assertFalse(hasText(card, activity.getString(R.string.role_connection_connected)));
        String offlinePrefix = activity.getString(R.string.role_offline_last_online, "fixture-time")
                .replace("fixture-time", "").trim();
        assertFalse("The card must omit last-seen text", flattened(card).contains(offlinePrefix));
    }

    private static String flattened(View view) {
        StringBuilder out = new StringBuilder();
        if (view instanceof TextView) out.append(((TextView) view).getText()).append(' ');
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++)
            out.append(flattened(((ViewGroup) view).getChildAt(i)));
        return out.toString();
    }

    private static final class UiPage<A extends androidx.appcompat.app.AppCompatActivity> implements AutoCloseable {
        private final ActivityScenario<A> scenario;
        private final java.util.Set<com.subhub.app.util.AsyncUiScope> scopes =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        UiPage(ActivityScenario<A> scenario) {
            this.scenario = scenario; remember();
        }
        void onActivity(ActivityScenario.ActivityAction<A> action) { scenario.onActivity(action); }
        void recreate() { scenario.recreate(); remember(); }
        private void remember() { scenario.onActivity(a -> scopes.add(com.subhub.app.util.AsyncUiScope.forPage(a))); }
        @Override public void close() throws Exception {
            try { scenario.close(); }
            finally {
                for (com.subhub.app.util.AsyncUiScope scope : scopes) for (String name : new String[]{"worker", "serialWorker"}) {
                    java.lang.reflect.Field field = com.subhub.app.util.AsyncUiScope.class.getDeclaredField(name);
                    field.setAccessible(true);
                    java.util.concurrent.ExecutorService worker = (java.util.concurrent.ExecutorService) field.get(scope);
                    if (worker != null) assertTrue("The page's owned worker drained before fixture restore",
                            worker.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS));
                }
            }
        }
    }

    private static final class SerialGate implements AutoCloseable {
        private final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        private final AtomicReference<Exception> failure = new AtomicReference<>();
        <A extends androidx.appcompat.app.AppCompatActivity> SerialGate(UiPage<A> page) throws Exception {
            java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
            page.onActivity(a -> com.subhub.app.util.AsyncUiScope.forPage(a).loadSerial("overview-native-serial-gate", () -> {
                entered.countDown();
                try {
                    if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS)) throw new java.io.IOException("Owned serial gate expired");
                } catch (Exception problem) { failure.set(problem); throw problem; }
                return null;
            }, ignored -> { }, failure::set));
            if (!entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                release.countDown(); throw new AssertionError("The owned serial gate did not start");
            }
        }
        @Override public void close() { release.countDown(); assertNull("Owned gate failure", failure.get()); }
    }

    private static void assertFocusCatcher(ExtraTimeActivity activity) {
        View intro = tagged(activity, "extra_time_intro");
        assertNotNull("The extra-time page has rendered its content", intro);
        assertTrue(intro.getParent() instanceof android.widget.LinearLayout);
        View catcher = (View) intro.getParent();
        assertFalse("The configured focus catcher is not an action", catcher.isClickable());
        assertTrue(catcher.isFocusableInTouchMode());
        assertFalse("The focus catcher does not draw over the app's cards", catcher.getDefaultFocusHighlightEnabled());
        assertFalse("Launch/recreation must not focus a time editor", activity.getCurrentFocus() instanceof EditText);
    }

    private static void tap(String tag) {
        onView(withTagValue(equalTo(tag))).perform(reveal(), click());
    }

    private static ViewAction reveal() {
        return new ViewAction() {
            @Override public Matcher<View> getConstraints() { return isAssignableFrom(View.class); }
            @Override public String getDescription() { return "reveal the complete extra-time control inside the viewport"; }
            @Override public void perform(UiController ui, View view) {
                ScrollView scroll = UiRefreshWitness.scroll(view);
                Rect relative = new Rect(); view.getDrawingRect(relative);
                scroll.offsetDescendantRectToMyCoords(view, relative);
                View navigation = view.getRootView().findViewById(R.id.bottom_navigation);
                Rect nav = new Rect();
                boolean floatingNavigation = navigation != null && navigation.getGlobalVisibleRect(nav);
                int[] viewport = new int[2]; scroll.getLocationOnScreen(viewport);
                int available = floatingNavigation ? Math.min(scroll.getHeight(), nav.top - viewport[1]) : scroll.getHeight();
                int inset = Math.max(0, Math.min(available / 3, (available - relative.height()) / 2));
                scroll.scrollTo(0, Math.max(0, relative.top - inset));
                ui.loopMainThreadUntilIdle();
                int[] origin = new int[2]; view.getLocationOnScreen(origin);
                Rect full = new Rect(origin[0], origin[1], origin[0] + view.getWidth(), origin[1] + view.getHeight());
                Rect visible = TextFrameWitness.screenClip(view);
                Rect window = new Rect(); view.getWindowVisibleDisplayFrame(window);
                assertTrue("Full control visible: " + full + " clip=" + visible, visible.contains(full));
                assertTrue("Full control clear of system/keyboard insets", window.contains(full));
                if (floatingNavigation) {
                    assertTrue("Full control must clear floating navigation: " + full + " nav=" + nav,
                            full.bottom <= nav.top);
                }
            }
        };
    }

    private static <A extends androidx.appcompat.app.AppCompatActivity> void await(UiPage<A> page, Predicate<A> condition)
            throws Exception {
        long until = SystemClock.uptimeMillis() + 8_000;
        while (SystemClock.uptimeMillis() < until) {
            java.util.concurrent.atomic.AtomicBoolean ready = new java.util.concurrent.atomic.AtomicBoolean();
            page.onActivity(activity -> ready.set(condition.test(activity)));
            if (ready.get()) return;
            SystemClock.sleep(40);
        }
        page.onActivity(activity -> assertTrue("Expected extra-time state did not render", condition.test(activity)));
    }

    private static boolean hasText(View root, String value) {
        if (root instanceof TextView && value.contentEquals(((TextView) root).getText())) return true;
        if (root instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) root).getChildCount(); i++)
            if (hasText(((ViewGroup) root).getChildAt(i), value)) return true;
        return false;
    }

    private static boolean hasText(android.app.Activity activity, String value) {
        return hasText(activity.findViewById(android.R.id.content), value);
    }

    private static Predicate<TextView> text(int resource) {
        return value -> value.getContext().getString(resource).contentEquals(value.getText());
    }

    private static Predicate<TextView> textWithValue(String expected) {
        return value -> expected.contentEquals(value.getText());
    }

    private static TextView findText(View root, Predicate<TextView> predicate) {
        if (root instanceof TextView && predicate.test((TextView) root)) return (TextView) root;
        if (root instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) root).getChildCount(); i++) {
            TextView found = findText(((ViewGroup) root).getChildAt(i), predicate);
            if (found != null) return found;
        }
        return null;
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    private static <A extends androidx.appcompat.app.AppCompatActivity> void capture(UiPage<A> scenario, Predicate<TextView> predicate,
            String name) throws Exception {
        AtomicReference<TextView> target = new AtomicReference<>();
        scenario.onActivity(a -> target.set(findText(a.findViewById(android.R.id.content), predicate)));
        assertNotNull("Capture target " + name, target.get());
        // Copy may repeat in the intro and app card; reveal the exact selected opaque witness.
        onView(org.hamcrest.Matchers.sameInstance(target.get())).perform(reveal());
        android.app.Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        String run = InstrumentationRegistry.getArguments().getString("evidence_run", "extra-time-ui");
        assertTrue(run.matches("[A-Za-z0-9_-]+") && name.matches("[A-Za-z0-9_.-]+"));
        java.io.File folder = new java.io.File(target.get().getContext().getFilesDir(), "ui-v3/" + run);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        java.io.File diagnostic = new java.io.File(folder, name + ".input-mode.json");
        assertFalse("Preserve earlier input-mode evidence", diagnostic.exists());
        AtomicReference<org.json.JSONObject> before = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> before.set(focusState(target.get())));
        boolean initialTouchMode = before.get().getBoolean("targetInTouchMode");
        org.json.JSONObject evidence = new org.json.JSONObject().put("before", before.get())
                .put("requestedTouchMode", true).put("restoreInitialTouchMode", initialTouchMode);
        try {
            // Key injection plus recreation can leave the focusable content's framework highlight
            // above its children. Capture ordinary touch presentation without weakening pixel proof.
            instrumentation.setInTouchMode(true);
            org.json.JSONObject after = awaitTouchMode(target.get(), true, evidence, "captureModeObservations");
            evidence.put("after", after);
            assertTrue("Capture uses the actual target's touch mode", after.getBoolean("targetInTouchMode"));
            assertTrue("Capture target remains attached and focused",
                    after.getBoolean("targetAttached") && after.getBoolean("windowFocused"));
            TextFrameWitness.capture(target.get(), UiRefreshWitness.scroll(target.get()), run, name);
            scenario.onActivity(a -> readable(a instanceof com.subhub.app.MainActivity
                    ? tagged(a, "home_app_time") : a.findViewById(android.R.id.content)));
        } finally {
            try {
                instrumentation.setInTouchMode(initialTouchMode);
                org.json.JSONObject restored = awaitTouchMode(target.get(), initialTouchMode,
                        evidence, "restoreModeObservations");
                evidence.put("restored", restored);
                assertEquals("Restore the fixture's previous input modality", initialTouchMode,
                        restored.getBoolean("targetInTouchMode"));
                assertTrue("Restored target remains attached and focused",
                        restored.getBoolean("targetAttached") && restored.getBoolean("windowFocused"));
            } finally {
                java.nio.file.Files.write(diagnostic.toPath(), evidence.toString(2).getBytes(
                        java.nio.charset.StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.CREATE_NEW);
            }
        }
    }

    private static org.json.JSONObject awaitTouchMode(View target, boolean expected,
            org.json.JSONObject evidence, String observationsKey) throws Exception {
        // setInTouchMode crosses into WindowManager. An idle application queue does not
        // establish that the resulting input-mode notification has reached this ViewRoot.
        // Observe the actual target without reinjecting input or changing its focus.
        org.json.JSONArray observations = new org.json.JSONArray();
        evidence.put(observationsKey, observations);
        long started = SystemClock.uptimeMillis();
        org.json.JSONObject observed;
        do {
            AtomicReference<org.json.JSONObject> sample = new AtomicReference<>();
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> sample.set(focusState(target)));
            observed = sample.get();
            observed.put("elapsedMillis", SystemClock.uptimeMillis() - started);
            observations.put(observed);
            if (observed.getBoolean("targetAttached") && observed.getBoolean("windowFocused")
                    && observed.getBoolean("targetInTouchMode") == expected) return observed;
            if (SystemClock.uptimeMillis() - started >= 8_000L) return observed;
            SystemClock.sleep(40);
        } while (true);
    }

    private static org.json.JSONObject focusState(View target) {
        try {
            View focus = target.getRootView().findFocus();
            org.json.JSONObject value = new org.json.JSONObject().put("targetInTouchMode", target.isInTouchMode())
                    .put("targetAttached", target.isAttachedToWindow())
                    .put("windowFocused", target.getRootView().hasWindowFocus())
                    .put("targetTag", String.valueOf(target.getTag()));
            if (focus == null) return value.put("focusedClass", org.json.JSONObject.NULL);
            int[] origin = new int[2]; focus.getLocationOnScreen(origin);
            return value.put("focusedClass", focus.getClass().getName()).put("focusedTag", String.valueOf(focus.getTag()))
                    .put("focusedInTouchMode", focus.isInTouchMode()).put("focusedHasFocus", focus.hasFocus())
                    .put("defaultFocusHighlightEnabled", focus.getDefaultFocusHighlightEnabled())
                    .put("focusedBounds", new Rect(origin[0], origin[1], origin[0] + focus.getWidth(),
                            origin[1] + focus.getHeight()).flattenToString());
        } catch (org.json.JSONException failure) { throw new AssertionError(failure); }
    }

    private static void readable(View view) {
        if (view.getVisibility() != View.VISIBLE) return;
        if (view instanceof TextView) {
            TextView text = (TextView) view;
            android.text.Layout layout = text.getLayout();
            if (text.length() > 0 && layout != null) for (int line = 0; line < layout.getLineCount(); line++) {
                assertEquals("No clipped extra-time copy: " + text.getText(), 0, layout.getEllipsisCount(line));
                assertTrue("Text fits its allotted width: " + text.getText(), layout.getLineMax(line)
                        <= text.getWidth() - text.getCompoundPaddingLeft() - text.getCompoundPaddingRight() + 1.5f);
            }
        }
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++)
            readable(((ViewGroup) view).getChildAt(i));
    }

    private static void assertRequestLabel(TextView button, int title, String note) {
        assertNotNull(button);
        String action = button.getContext().getString(title);
        assertEquals(action + "\n" + note, button.getText().toString());
        assertTrue(button.getText() instanceof android.text.Spanned);
        android.text.Spanned label = (android.text.Spanned) button.getText();
        android.text.style.RelativeSizeSpan[] spans = label.getSpans(0, label.length(),
                android.text.style.RelativeSizeSpan.class);
        assertEquals(1, spans.length);
        assertEquals(action.length() + 1, label.getSpanStart(spans[0]));
        assertEquals(label.length(), label.getSpanEnd(spans[0]));
        assertTrue(spans[0].getSizeChange() >= 0.8f && spans[0].getSizeChange() < 1f);
        android.text.style.ForegroundColorSpan[] colors = label.getSpans(0, label.length(),
                android.text.style.ForegroundColorSpan.class);
        assertEquals(1, colors.length);
        assertEquals(button.getContext().getColor(R.color.text_primary), button.getCurrentTextColor());
        assertEquals(button.getContext().getColor(R.color.text_secondary), colors[0].getForegroundColor());
        assertEquals(action.length() + 1, label.getSpanStart(colors[0]));
        assertEquals(label.length(), label.getSpanEnd(colors[0]));
        View row = (View) button.getParent();
        assertFalse(hasText(row, note));
        assertFalse(hasText(row, "Limit reached"));
        assertFalse(hasText(row, "Combined daily limit reached"));
    }

    private static String oneUnitTribute(Context context) {
        String currency = new com.subhub.app.penance.PenanceManager(context).getCurrency();
        java.text.NumberFormat money = java.text.NumberFormat.getCurrencyInstance();
        money.setCurrency(java.util.Currency.getInstance(currency));
        return context.getString(R.string.extra_time_request_tribute, money.format(1));
    }

    private static boolean hasProgress(View view) {
        if (view instanceof android.widget.ProgressBar) return true;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++)
            if (hasProgress(((ViewGroup) view).getChildAt(i))) return true;
        return false;
    }

    private static ExtraTimeRequests.Request request(ExtraTimeRequests repository, String packageName) throws Exception {
        for (ExtraTimeRequests.Request request : repository.snapshot(System.currentTimeMillis()).requests)
            if (request.packageName.equals(packageName)) return request;
        throw new AssertionError("Missing real app-time request");
    }

    private static ExtraTimeRequests.App app(ExtraTimeRequests repository, String packageName) throws Exception {
        for (ExtraTimeRequests.App app : repository.snapshot(System.currentTimeMillis()).apps)
            if (app.packageName.equals(packageName)) return app;
        throw new AssertionError("Missing app allowance");
    }
}
