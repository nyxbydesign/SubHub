package com.subhub.app.people;

import static org.junit.Assert.*;
import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static org.hamcrest.Matchers.is;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import com.subhub.app.R;
import com.subhub.app.activity.ActivityEntry;
import com.subhub.app.activity.ActivityEvent;
import com.subhub.app.activity.ActivityRepository;
import com.subhub.app.activity.ActivitySources;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.AppTimerManager;
import com.subhub.app.commitment.CommitmentManager;
import com.subhub.app.journal.JournalRuntime;
import com.subhub.app.onboarding.OnboardingState;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import com.subhub.app.stats.StatsActivity;
import com.subhub.app.stats.StatsRepository;
import com.subhub.app.util.AsyncUiScope;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class ProfileStatsActivityAndroidTest {
    @Rule public final com.subhub.app.security.KeyholderPresentationAndroidTest.IntegrationFixture integration =
            new com.subhub.app.security.KeyholderPresentationAndroidTest.IntegrationFixture();
    @Rule public final com.subhub.app.UiAutomationStateRule automation = new com.subhub.app.UiAutomationStateRule();
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final Map<String, Map<String, ?>> original = new LinkedHashMap<>();
    private ActivityRepository prior;
    private final Source source = new Source();

    @Before public void prepare() throws Exception {
        for (String name : List.of(SettingsRepository.PREFERENCES_NAME, "subhub_service_duration_ui",
                "subhub_onboarding", "subhub_app_timer_usage", "subhub_penance", StatsRepository.PREFS_NAME,
                ProfileNames.STORE)) {
            original.put(name, new LinkedHashMap<>(context.getSharedPreferences(name, 0).getAll()));
        }
        new SettingsRepository(context).preferences().edit()
                .putString(DeviceRolePreferences.KEY_MODE, DeviceRolePreferences.Mode.BOTH.name())
                .putBoolean(AppModeManager.KEY_ARMED, false).commit();
        CommitmentManager.emergencyRelease(context);
        new StatsRepository(context).endSession();
        OnboardingState.complete(context);
        ControllerWorkspaceTestFixture.selectDom();
        prior = ActivitySources.repository();
        ActivitySources.install(source);
        Set<String> apps = Set.of("com.android.chrome", "com.android.settings");
        for (String app : apps) context.getPackageManager().getApplicationInfo(app, 0);
        AppModeManager mode = new AppModeManager(context);
        mode.setAllAppsEnabled(false);
        mode.saveIncludedPackages(apps);
        AppTimerManager timers = new AppTimerManager(context);
        timers.saveSettings(true, 30, false, 120);
        timers.saveAllowances(apps, Map.of("com.android.chrome", 20, "com.android.settings", 45));
        assertEquals(20, timers.allowanceMinutes("com.android.chrome"));
        assertEquals(45, timers.allowanceMinutes("com.android.settings"));
    }

    @After public void restore() {
        source.release.countDown();
        CommitmentManager.emergencyRelease(context);
        if (prior != null) ActivitySources.install(prior);
        for (Map.Entry<String, Map<String, ?>> saved : original.entrySet()) {
            SharedPreferenceTestRestore.restore(context.getSharedPreferences(saved.getKey(), 0), saved.getValue());
        }
    }

    @Test public void profileOpensLocalStatsDirectlyWithTotalsAllowancesAndHistoryOnOnePage() throws Exception {
        long start = System.currentTimeMillis() - 600000;
        assertTrue(context.getSharedPreferences(StatsRepository.PREFS_NAME, 0).edit()
                .putString("session_history", "2," + start + ",90,4,120000,1,2,123,4,5,0").commit());
        List<StatsRepository.SessionEntry> seededHistory = new StatsRepository(context).getSessionHistory();
        assertEquals(1, seededHistory.size());
        assertEquals(start, seededHistory.get(0).getStartMillis());
        assertEquals(90L, seededHistory.get(0).getDurationSeconds());
        assertEquals(123L, seededHistory.get(0).getTributeCents());
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(profile(PersonId.LOCAL))) {
            PersonActivity profile = resumed(PersonActivity.class);
            await(() -> tag(profile, "person_tab:stats") != null);
            onView(withTagValue(is("person_tab:stats"))).perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), click());
            StatsActivity stats = resumed(StatsActivity.class);
            String streakLabel = context.getString(R.string.statistics_current_streak);
            AtomicBoolean populated = new AtomicBoolean();
            await(() -> {
                onMain(() -> {
                    if (!text(stats.findViewById(R.id.stats_totals_details)).contains(streakLabel)) return;
                    assertTrue("App allowances are visible with the first populated totals",
                            text(stats.findViewById(R.id.profile_stats_allowances)).contains("Chrome"));
                    populated.set(true);
                });
                return populated.get();
            });
            onMain(() -> {
                assertEquals(PersonId.LOCAL, PersonRoutes.requireId(stats.getIntent()));
                assertNotNull(stats.findViewById(R.id.stats_lifetime_summary));
                assertNotNull(stats.findViewById(R.id.daily_statistics_panel));
                assertNotNull(tag(stats, "stats_session_history"));
                assertNull(stats.findViewById(R.id.stats_totals_toggle));
                assertEquals(View.VISIBLE, stats.findViewById(R.id.stats_totals_details).getVisibility());
                assertSame(stats.findViewById(R.id.profile_stats_current),
                        stats.findViewById(R.id.profile_stats_allowances).getParent());
                String allowances = text(stats.findViewById(R.id.profile_stats_allowances));
                assertTrue(allowances.contains(context.getString(R.string.role_allowance_usage, 0, 20)));
                assertTrue(allowances.contains(context.getString(R.string.role_allowance_usage, 0, 45)));
                String history = text(tag(stats, "stats_session_history"));
                assertTrue(history.contains(context.getString(R.string.stats_assessed)));
                assertTrue(history.contains(com.subhub.app.penance.WalletCurrency.format("EUR", 123)));
            });
            onMain(stats::finish);
        }
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void profileAppTimeSharesSessionCardAcrossRefreshAndRecreation() throws Exception {
        // Seed the retained observation only. This fixture must not start protection or a transport.
        new AppTimerManager(context).snapshot("com.android.chrome", System.currentTimeMillis());
        assertTrue(context.getSharedPreferences("subhub_app_timer_usage", 0).edit()
                .putLong("package_used_ms:com.android.chrome", 10 * 60_000L)
                .putLong("package_used_ms:com.android.settings", 9 * 60_000L).commit());
        SharedPreferences stats = context.getSharedPreferences(StatsRepository.PREFS_NAME, 0);
        assertTrue(stats.edit().putLong("active_session_start_ms", System.currentTimeMillis() - 60000)
                .putString("active_session_identity", java.util.UUID.randomUUID().toString()).commit());
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<ProfileActivity> scenario = ActivityScenario.launch(ProfileActivity.class)) {
            ProfileActivity activity = resumed(ProfileActivity.class);
            await(() -> onMainValue(() -> nestedAppTimeReady(activity, true)));
            captureLocal(activity, "session-app-time-active", activity.findViewById(R.id.profile_stats_allowances),
                    () -> assertNestedAppTime(activity, true));
            onMain(() -> assertCompactAppTimeRow(activity));
            scenario.recreate();
            ProfileActivity recreated = resumed(ProfileActivity.class);
            await(() -> onMainValue(() -> nestedAppTimeReady(recreated, true)));
            onMain(() -> assertNestedAppTime(recreated, true));
            // A resumed refresh must replace counters, not detach or duplicate app time.
            scenario.moveToState(Lifecycle.State.CREATED);
            clearObservedSession(stats);
            scenario.moveToState(Lifecycle.State.RESUMED);
            await(() -> onMainValue(() -> nestedAppTimeReady(recreated, false)));
            captureLocal(recreated, "session-app-time-idle", recreated.findViewById(R.id.profile_stats_allowances),
                    () -> assertNestedAppTime(recreated, false));
            scenario.recreate();
            ProfileActivity idle = resumed(ProfileActivity.class);
            await(() -> onMainValue(() -> nestedAppTimeReady(idle, false)));
            onMain(() -> assertNestedAppTime(idle, false));
        } finally {
            // The local profile also queries StatsRepository.load(), which caches session identity.
            // Clear that synthetic cache even if capture or recreation failed, before normal restoration.
            clearObservedSession(stats);
        }
    }

    private void clearObservedSession(SharedPreferences stats) {
        assertTrue(stats.edit().remove("active_session_start_ms").remove("active_session_identity").commit());
        new StatsRepository(context).load();
    }

    @Test public void recreatingProfileWaitsForTheProfileCardBeforeRestoringScroll() throws Exception {
        ControllerPinManager.enterSubMode();
        // Extra Time allowance reads need the same authority lock as the held Journal read.
        new AppTimerManager(context).saveSettings(false, 30, false, 120);
        Bitmap fixture = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
        try {
            fixture.eraseColor(0xff3456a5);
            assertTrue(ProfileStore.save(context, false, "Profile fixture", "", ProfileImages.encode(fixture), "", 0));
        } finally { fixture.recycle(); }
        try (ActivityScenario<ProfileActivity> scenario = ActivityScenario.launch(ProfileActivity.class)) {
            ProfileActivity initial = resumed(ProfileActivity.class);
            await(() -> profileAndStatisticsLaidOut(initial));
            AtomicInteger expected = new AtomicInteger();
            scenario.onActivity(activity -> {
                android.widget.ScrollView scroll = profileScroll(activity, null);
                scroll.scrollTo(0, Integer.MAX_VALUE);
                scroll.scrollTo(0, Math.max(0, scroll.getScrollY() - PersonUi.dp(activity, 12)));
                expected.set(scroll.getScrollY());
                assertTrue("Fixture has enough content to scroll", expected.get() > 0);
            });

            // Hold the Journal read used by the profile card, leaving statistics free to render.
            JournalRuntime journal = JournalRuntime.get(context);
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicReference<List<Boolean>> firstPaint = new AtomicReference<>();
            Thread heldRead = new Thread(() -> {
                synchronized (journal.entries) {
                    locked.countDown();
                    try { release.await(15, TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
            }, "profile-test-journal-read");
            heldRead.start();
            try {
                assertTrue("Journal read gate acquired", locked.await(5, TimeUnit.SECONDS));
                scenario.recreate();
                ProfileActivity waiting = resumed(ProfileActivity.class);
                AtomicReference<String> lastLayout = new AtomicReference<>("no observed layout");
                try {
                    await(() -> onMainValue(() -> {
                        android.widget.ScrollView scroll = profileScroll(waiting, null);
                        boolean hasCard = waiting.getWindow().getDecorView().findViewWithTag("self_profile:sub") != null;
                        boolean hasStatistics = statisticsPopulated(waiting);
                        boolean laidOut = scroll.isLaidOut() && !scroll.isLayoutRequested();
                        int viewport = scroll.getHeight() - scroll.getPaddingTop() - scroll.getPaddingBottom();
                        int range = Math.max(0, scroll.getChildAt(0).getHeight() - viewport);
                        lastLayout.set("profile=" + hasCard + ", statistics=" + hasStatistics + ", laidOut=" + laidOut
                                + ", range=" + range + ", current=" + scroll.getScrollY() + ", saved=" + expected.get());
                        return !hasCard && hasStatistics && laidOut && range < expected.get();
                    }));
                } catch (AssertionError unavailable) {
                    throw new AssertionError("Expected a laid-out shorter Profile page while Journal is held: "
                            + lastLayout.get(), unavailable);
                }
                onMain(() -> {
                    assertFalse("Prepared statistics stay hidden while Journal is pending",
                            waiting.findViewById(R.id.stats_totals_details).isShown());
                    View root = waiting.getWindow().getDecorView();
                    root.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                        @Override public boolean onPreDraw() {
                            View card = root.findViewWithTag("self_profile:sub");
                            if (card == null || !card.isShown()) return true;
                            root.getViewTreeObserver().removeOnPreDrawListener(this);
                            ViewGroup avatar = root.findViewWithTag("self_profile_avatar");
                            TextView journal = root.findViewWithTag("profile_journal_preview");
                            View daily = waiting.findViewById(R.id.daily_range_30);
                            firstPaint.set(List.of(
                                    avatar != null && ((ImageView) avatar.getChildAt(1)).getDrawable() != null,
                                    journal != null && !journal.getText().toString().equals(
                                            waiting.getString(R.string.profile_journal_loading)),
                                    waiting.findViewById(R.id.stats_totals_details).isShown() && statisticsPopulated(waiting),
                                    daily != null && daily.isShown()));
                            return true;
                        }
                    });
                });
            } finally {
                release.countDown();
                heldRead.join(5_000);
            }
            ProfileActivity recreated = resumed(ProfileActivity.class);
            await(() -> profileAndStatisticsLaidOut(recreated));
            await(() -> firstPaint.get() != null);
            assertEquals("First visible Profile paint contains avatar, Journal, totals and daily activity",
                    List.of(true, true, true, true), firstPaint.get());
            scenario.onActivity(activity -> assertEquals("Saved offset applied to the full Profile layout",
                    expected.get(), profileScroll(activity, null).getScrollY()));
        }
    }

    private static boolean profileAndStatisticsLaidOut(ProfileActivity activity) {
        return onMainValue(() -> {
            View card = activity.getWindow().getDecorView().findViewWithTag("self_profile:sub");
            android.widget.ScrollView scroll = profileScroll(activity, null);
            return card != null && card.isLaidOut() && !scroll.isLayoutRequested() && statisticsPopulated(activity);
        });
    }

    private static boolean statisticsPopulated(ProfileActivity activity) {
        return text(activity.findViewById(R.id.stats_totals_details))
                .contains(activity.getString(R.string.statistics_current_streak));
    }

    private static boolean nestedAppTimeReady(Activity activity, boolean active) {
        LinearLayout appTime = activity.findViewById(R.id.profile_stats_allowances);
        View details = activity.getWindow().getDecorView().findViewWithTag("profile_current_session_details");
        return appTime != null && text(appTime).contains("Chrome") && details != null
                && (details.getVisibility() == View.VISIBLE) == active
                && (!active || text(details).contains(activity.getString(R.string.stats_session_elapsed)))
                && localTextLayoutReady(appTime);
    }

    private static boolean localTextLayoutReady(View view) {
        if (view.getVisibility() != View.VISIBLE) return true;
        if (!view.isAttachedToWindow() || !view.isLaidOut() || view.isLayoutRequested()) return false;
        if (view instanceof TextView && ((TextView) view).getText().length() > 0
                && (((TextView) view).getLayout() == null || view.getWidth() <= 0 || view.getHeight() <= 0))
            return false;
        if (view instanceof ViewGroup) for (int index = 0; index < ((ViewGroup) view).getChildCount(); index++)
            if (!localTextLayoutReady(((ViewGroup) view).getChildAt(index))) return false;
        return true;
    }

    private static void assertNestedAppTime(Activity activity, boolean active) {
        LinearLayout card = activity.findViewById(R.id.profile_stats_current);
        LinearLayout appTime = activity.findViewById(R.id.profile_stats_allowances);
        View details = card.findViewWithTag("profile_current_session_details");
        assertSame("App time belongs directly to Current session", card, appTime.getParent());
        assertNull("No second card background", appTime.getBackground());
        assertEquals("One metric region, separator and app-time region", 3, card.getChildCount());
        assertTrue(card.indexOfChild(details) < card.indexOfChild(appTime));
        assertEquals(View.VISIBLE, card.getVisibility());
        assertEquals(active ? View.VISIBLE : View.GONE, details.getVisibility());
        assertEquals(active ? View.VISIBLE : View.GONE, card.getChildAt(1).getVisibility());
        assertTrue(text(appTime).contains(activity.getString(R.string.role_app_time_daily)));
        assertAllowanceRow(appTime, "com.android.chrome", 10, 20);
        assertAllowanceRow(appTime, "com.android.settings", 9, 45);
        assertLocalTextFits(appTime);
        ViewGroup parent = (ViewGroup) card.getParent();
        assertTrue("Session and app time precede lifetime totals", parent.indexOfChild(card)
                < parent.indexOfChild(activity.findViewById(R.id.stats_lifetime_summary)));
    }

    private static void assertAllowanceRow(LinearLayout appTime, String packageName, int used, int budget) {
        View icon = appTime.findViewWithTag("allowance_app_icon:" + packageName);
        View progress = appTime.findViewWithTag("allowance_progress:" + packageName);
        assertNotNull(icon);
        assertNotNull(progress);
        LinearLayout row = (LinearLayout) icon.getParent();
        LinearLayout details = (LinearLayout) progress.getParent();
        assertSame(appTime, row.getParent());
        assertSame(row, details.getParent());
        LinearLayout nameAndTime = (LinearLayout) details.getChildAt(0);
        assertMeterSpan(icon, nameAndTime, progress);
        assertInlineAppTime(nameAndTime, appTime.getContext().getString(R.string.role_allowance_usage, used, budget));
    }

    private static void assertCompactAppTimeRow(Activity activity) {
        android.content.res.Configuration config = new android.content.res.Configuration(
                activity.getResources().getConfiguration());
        config.fontScale = 1.5f;
        Context compact = activity.createConfigurationContext(config);
        LinearLayout section = PersonUi.column(compact);
        String longName = "A deliberately long installed application label";
        String usage = compact.getString(R.string.role_allowance_usage, 10, 120);
        PersonSnapshot.Allowance allowance = new PersonSnapshot.Allowance("fixture.compact", longName, 600_000L, 120);
        android.widget.ImageView icon = OverviewUi.appTimeRow(section, allowance, usage, false);
        android.widget.ImageView homeIcon = OverviewUi.appTimeRow(section, allowance, usage, true);
        icon.setImageResource(R.drawable.ic_settings_apps);
        homeIcon.setImageResource(R.drawable.ic_settings_apps);
        section.measure(View.MeasureSpec.makeMeasureSpec(PersonUi.dp(compact, 256), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        section.layout(0, 0, section.getMeasuredWidth(), section.getMeasuredHeight());
        View progress = section.findViewWithTag("allowance_progress:fixture.compact");
        LinearLayout details = (LinearLayout) progress.getParent();
        LinearLayout nameAndTime = (LinearLayout) details.getChildAt(0);
        assertMeterSpan(icon, nameAndTime, progress);
        com.subhub.app.NativeUiActions.assertCenteredDrawableAtSize(homeIcon,
                PersonUi.dp(compact, 32) + progress.getHeight() - PersonUi.dp(compact, 2));
        assertInlineAppTime(nameAndTime, usage);
        LinearLayout copy = (LinearLayout) nameAndTime.getChildAt(0);
        TextView label = (TextView) copy.getChildAt(0);
        assertEquals(longName, label.getText().toString());
        assertTrue("Compact app names can ellipsize without clipping the usage",
                label.getLayout().getEllipsisCount(0) > 0);
    }

    private static void assertMeterSpan(View icon, View nameAndTime, View progress) {
        assertTrue("The usage meter follows the name and time", progress.getTop() >= nameAndTime.getBottom());
        assertEquals(nameAndTime.getLeft(), progress.getLeft());
        assertEquals(nameAndTime.getRight(), progress.getRight());
        assertEquals(icon.getHeight(), icon.getWidth());
        assertEquals(progress.getBottom() - nameAndTime.getTop(), icon.getHeight());
        assertTrue("App icon is vertically centered in the usage row",
                Math.abs(icon.getTop() + icon.getBottom() - ((View) icon.getParent()).getHeight()) <= 1);
        assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER,
                ((android.widget.ImageView) icon).getScaleType());
        com.subhub.app.NativeUiActions.assertCenteredDrawableAtSize((android.widget.ImageView) icon,
                PersonUi.dp(icon.getContext(), 32) + progress.getHeight() - PersonUi.dp(icon.getContext(), 2));
    }

    private static void assertInlineAppTime(LinearLayout row, String expectedUsage) {
        TextView usage = row.findViewWithTag("overview_row_value");
        assertNotNull(usage);
        LinearLayout copy = (LinearLayout) usage.getParent();
        TextView label = (TextView) copy.getChildAt(0);
        assertEquals(LinearLayout.HORIZONTAL, copy.getOrientation());
        assertEquals(expectedUsage, usage.getText().toString());
        assertEquals(1, label.getLineCount());
        assertEquals(1, usage.getLineCount());
        assertTrue("Name and time share one line", label.getTop() < usage.getBottom()
                && usage.getTop() < label.getBottom());
        assertTrue("Time occupies the trailing edge of the row", copy.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
                ? usage.getLeft() == 0 && usage.getRight() <= label.getLeft()
                : usage.getRight() == copy.getWidth() && label.getRight() <= usage.getLeft());
    }

    @Test public void oldStatsSectionRedirectsOnceAndRecreationReturnsToProfile() throws Exception {
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(
                profile(PersonId.LOCAL).putExtra("person_section", "stats"))) {
            StatsActivity stats = resumed(StatsActivity.class);
            onMain(stats::finish);
            PersonActivity profile = resumed(PersonActivity.class);
            await(() -> tag(profile, "person_tab:stats") != null);
            page.recreate();
            PersonActivity recreated = resumed(PersonActivity.class);
            await(() -> tag(recreated, "person_session:local") != null);
            assertNotNull(tag(recreated, "person_tab:stats"));
        }
    }

    @Test public void remoteSessionAndStatsStayBoundToTheSelectedPerson() throws Exception {
        PersonId peer = new PersonId("peer:profile-duration-fixture");
        PersonSnapshot snapshot = remote(peer);
        People.installRemoteRepository(new PersonRepository() {
            public List<PersonId> people() { return List.of(peer); }
            public PersonSnapshot load(PersonId id) { assertEquals(peer, id); return snapshot; }
        });
        AtomicReference<PersonId> session = new AtomicReference<>(), stats = new AtomicReference<>();
        People.installConnectionUi(new ConnectionUi() {
            public void openPairing(Activity activity) { }
            public void openConnection(Activity activity, PersonId id) { }
            public boolean bindSessionControls(Activity activity, LinearLayout parent, PersonSnapshot selected) {
                session.set(selected.id);
                PersonUi.text(parent, "Remote session", false).setTag("remote_session_fixture");
                return true;
            }
            public void openStats(Activity activity, PersonId id) { stats.set(id); }
        });
        Map<String, ?> before = new LinkedHashMap<>(context.getSharedPreferences("subhub_service_duration_ui", 0).getAll());
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(profile(peer))) {
            PersonActivity profile = resumed(PersonActivity.class);
            await(() -> tag(profile, "remote_session_fixture") != null);
            assertEquals(peer, session.get());
            onMain(() -> assertNull(tag(profile, "person_duration:" + peer.value())));
            onView(withTagValue(is("person_tab:stats"))).perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), click());
            assertEquals(peer, stats.get());
            assertNull(tag(profile, "person_full_stats"));
            assertEquals(before, context.getSharedPreferences("subhub_service_duration_ui", 0).getAll());
        }
    }

    @Test public void recentActivitySitsBelowDestinationsAndRefreshesOnlyWhileStarted() throws Exception {
        ActivityEntry first = event(PersonId.LOCAL, "first", 1);
        source.entries = List.of(first);
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(profile(PersonId.LOCAL))) {
            PersonActivity profile = resumed(PersonActivity.class);
            await(() -> tag(profile, "activity_preview_entry:local:first") != null);
            onMain(() -> {
                LinearLayout body = profile.findViewById(R.id.role_page_body);
                View destinations = tag(profile, "person_destinations");
                View preview = tag(profile, "activity_preview:local");
                assertNotNull(destinations);
                assertNotNull(preview);
                int destinationsPanel = body.indexOfChild((View) destinations.getParent());
                int activityPanel = body.indexOfChild((View) preview.getParent());
                assertTrue("The destinations panel belongs to the Profile body", destinationsPanel >= 0);
                assertTrue("Recent Activity is below destinations", activityPanel > destinationsPanel);
                View header = preview.findViewWithTag("home_card_header");
                assertTrue(header instanceof OverviewUi.HomeHeader);
                assertNotNull(header.findViewWithTag("home_card_underline"));
                View viewAll = header.findViewWithTag("activity_preview_view_all:local");
                assertNotNull(viewAll);
                assertSame(tag(profile, "activity_preview_view_all:local"), viewAll);
            });
            ActivityEntry second = event(PersonId.LOCAL, "second", 2);
            source.entries = List.of(first, second);
            ActivitySources.changed();
            await(() -> tag(profile, "activity_preview_entry:local:second") != null);
            assertEquals(0, source.marked.get());
            await(() -> !onMainValue(() -> AsyncUiScope.forPage(profile).isPending("person-recent-activity")));
            page.moveToState(Lifecycle.State.CREATED);
            int reads = source.reads.get();
            source.entries = List.of(event(PersonId.LOCAL, "third", 3));
            ActivitySources.changed();
            SystemClock.sleep(100);
            assertEquals(reads, source.reads.get());
            page.moveToState(Lifecycle.State.RESUMED);
            PersonActivity resumed = resumed(PersonActivity.class);
            await(() -> tag(resumed, "activity_preview_entry:local:third") != null);
        }
    }

    @Test public void activityChangesCoalesceBehindOneInFlightRead() throws Exception {
        source.block = true;
        source.entries = List.of(event(PersonId.LOCAL, "first", 1));
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(profile(PersonId.LOCAL))) {
            PersonActivity profile = resumed(PersonActivity.class);
            assertTrue(source.started.await(5, TimeUnit.SECONDS));
            source.entries = List.of(event(PersonId.LOCAL, "newest", 2));
            onMain(() -> { for (int i = 0; i < 100; i++) ActivitySources.changed(); });
            assertEquals(1, source.reads.get());
            source.release.countDown();
            await(() -> tag(profile, "activity_preview_entry:local:newest") != null && source.reads.get() >= 2);
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            assertEquals(2, source.reads.get());
        }
    }

    @Test public void switchingToSubOnlyRejectsAnInFlightPreviewAndItsStaleViewAllAction() throws Exception {
        source.block = true;
        source.entries = List.of(event(PersonId.LOCAL, "pending", 1));
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(profile(PersonId.LOCAL))) {
            PersonActivity profile = resumed(PersonActivity.class);
            assertTrue(source.started.await(5, TimeUnit.SECONDS));
            View preview = tag(profile, "activity_preview:local");
            View viewAll = tag(profile, "activity_preview_view_all:local");
            assertNotNull(preview);
            assertNotNull(viewAll);
            ControllerWorkspaceTestFixture.seedSubOnly(context);
            assertFalse(DeviceRolePreferences.supportsDom(context));
            source.release.countDown();
            await(() -> onMainValue(() -> preview.getVisibility() == View.GONE));
            onMain(viewAll::performClick);
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            assertEquals(Lifecycle.State.RESUMED, page.getState());
            assertNull(tag(profile, "activity_preview_entry:local:pending"));
            int reads = source.reads.get();
            ActivitySources.changed();
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            assertEquals(reads, source.reads.get());
            assertEquals(0, source.marked.get());
            assertFalse(DeviceRolePreferences.supportsDom(context));
        }
    }

    @Test public void selectedPreviewRejectsFactsFromAnotherPerson() throws Exception {
        source.ignorePerson = true;
        source.entries = List.of(event(new PersonId("peer:other-person"), "foreign", 1));
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(profile(PersonId.LOCAL))) {
            PersonActivity profile = resumed(PersonActivity.class);
            await(() -> text(tag(profile, "activity_preview:local")).contains(context.getString(R.string.dom_activity_unavailable)));
            assertNull(tag(profile, "activity_preview_entry:foreign"));
        }
    }

    @Test public void emptyLocalPreviewOpensLocalHistoryWithoutRequiringAnEntryKey() throws Exception {
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(profile(PersonId.LOCAL))) {
            PersonActivity profile = resumed(PersonActivity.class);
            await(() -> text(tag(profile, "activity_preview:local")).contains(context.getString(R.string.dom_activity_empty)));
            onView(withTagValue(is("activity_preview_view_all:local")))
                    .perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), click());
            com.subhub.app.activity.DomActivityActivity feed = resumed(com.subhub.app.activity.DomActivityActivity.class);
            assertTrue(feed.getIntent().getBooleanExtra(com.subhub.app.activity.DomActivityActivity.EXTRA_LOCAL_HISTORY, false));
            onMain(feed::finish);
        }
    }

    @Test public void switchingToSubOnlyRejectsAnInFlightRemoteProfileWithoutClearingLocalAuthentication() throws Exception {
        PersonId peer = new PersonId("peer:pending-profile-fixture");
        String pinHash = new SettingsRepository(context).preferences().getString("controller_pin_hash", null);
        assertNotNull(pinHash);
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        People.installRemoteRepository(new PersonRepository() {
            public List<PersonId> people() { return List.of(peer); }
            public PersonSnapshot load(PersonId id) {
                loads.incrementAndGet();
                started.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Profile fixture timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return remote(id);
            }
        });
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(profile(peer))) {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            ControllerWorkspaceTestFixture.seedSubOnly(context);
            assertFalse(ControllerPinManager.isDomWorkspaceUnlocked());
            release.countDown();
            await(() -> page.getState() == Lifecycle.State.DESTROYED);
            assertFalse(DeviceRolePreferences.supportsDom(context));
            assertEquals(pinHash, new SettingsRepository(context).preferences().getString("controller_pin_hash", null));
            assertEquals(1, loads.get());
            assertEquals(0, source.reads.get());
        } finally {
            release.countDown();
        }
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void localProfileSessionAndFlatStatsFitActualRequestedFontAndViewport() throws Exception {
        long start = System.currentTimeMillis() - 600000;
        assertTrue(context.getSharedPreferences(StatsRepository.PREFS_NAME, 0).edit()
                .putString("session_history", "2," + start + ",90,4,120000,1,2,123,4,5,0")
                .putInt("current_streak", 1).putString("last_session_date", java.time.LocalDate.now().toString())
                .commit());
        source.entries = List.of(event(PersonId.LOCAL, "visual-local", 1));
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(profile(PersonId.LOCAL))) {
            PersonActivity profile = resumed(PersonActivity.class);
            await(() -> tag(profile, "person_session:local") != null
                    && tag(profile, "activity_preview_entry:local:visual-local") != null);
            captureLocal(profile, "profile-top", null, () -> {
                assertEquals(PersonId.LOCAL, PersonRoutes.requireId(profile.getIntent()));
                assertNull(tag(profile, "person_target:local"));
                assertLocalTextFits(profile.findViewById(R.id.role_page_body));
                assertLocalTextFits(profile.findViewById(R.id.primary_header_title));
            });
            View session = tag(profile, "person_session:local");
            captureLocal(profile, "profile-session", session, () -> {
                assertNull(tag(profile, "person_duration:local"));
                assertLocalTextFits(session);
                assertTrue("Native touch height", session.getHeight() >= PersonUi.dp(profile, 48));
                assertFullyVisibleAboveNavigation(profile, session);
            });
            onView(withTagValue(is("person_tab:stats")))
                    .perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), click());
            StatsActivity stats = resumed(StatsActivity.class);
            String streakLabel = context.getString(R.string.statistics_current_streak);
            await(() -> text(stats.findViewById(R.id.stats_totals_details)).contains(streakLabel));
            onMain(() -> assertTrue("App allowances are visible with the first populated totals",
                    text(stats.findViewById(R.id.profile_stats_allowances)).contains("Chrome")));
            try {
                captureLocal(stats, "stats-top", null, () -> {
                    assertEquals(PersonId.LOCAL, PersonRoutes.requireId(stats.getIntent()));
                    View roleControl = stats.findViewById(R.id.button_edit_lock);
                    TextView roleBadge = stats.findViewById(R.id.header_role_badge);
                    assertEquals("Exactly one Stats role indicator", 1,
                            (roleControl.isShown() ? 1 : 0) + (roleBadge.isShown() ? 1 : 0));
                    assertEquals(View.GONE, roleControl.getVisibility());
                    assertTrue(roleBadge.isShown());
                    assertEquals(context.getString(R.string.role_dom), roleBadge.getText().toString());
                    assertTrue(stats.findViewById(R.id.button_back).isShown());
                    TextView subtitle = stats.findViewById(R.id.primary_header_subtitle);
                    assertTrue(subtitle.isShown());
                    assertEquals(ProfileNames.get(context, false), subtitle.getText().toString());
                    TextView title = stats.findViewById(R.id.primary_header_title);
                    assertEquals(context.getString(R.string.role_stats), title.getText().toString());
                    assertEquals("Stats remains on one line", 1, title.getLineCount());
                    assertLocalTextFits(title);
                    assertLocalTextFits(subtitle);
                    assertNull(stats.findViewById(R.id.stats_totals_toggle));
                    assertEquals(View.VISIBLE, stats.findViewById(R.id.stats_totals_details).getVisibility());
                    assertLocalTextFits(stats.findViewById(R.id.stats_lifetime_summary));
                    com.subhub.app.SummaryCounterLayoutWitness.assertResponsive(
                            (LinearLayout) tag(stats, "stats_lifetime_counters"), 3);
                });
                captureLocal(stats, "stats-daily", stats.findViewById(R.id.daily_statistics_panel),
                        () -> assertLocalTextFits(stats.findViewById(R.id.daily_statistics_panel)));
                captureLocal(stats, "stats-allowances", stats.findViewById(R.id.profile_stats_allowances), () -> {
                    View allowances = stats.findViewById(R.id.profile_stats_allowances);
                    assertLocalTextFits(allowances);
                    assertTrue(text(allowances).contains(context.getString(R.string.role_allowance_usage, 0, 20)));
                    assertTrue(text(allowances).contains(context.getString(R.string.role_allowance_usage, 0, 45)));
                });
                captureLocal(stats, "stats-history", tag(stats, "stats_session_history"), () -> {
                    View history = tag(stats, "stats_session_history");
                    assertLocalTextFits(history);
                    assertTrue(text(history).contains(context.getString(R.string.stats_assessed)));
                    assertTrue(text(history).contains(com.subhub.app.penance.WalletCurrency.format("EUR", 123)));
                });
                captureLocal(stats, "stats-feature-totals", stats.findViewById(R.id.stats_totals_details), () -> {
                    View totals = stats.findViewById(R.id.stats_totals_details);
                    assertLocalTextFits(totals);
                    String label = stats.getString(R.string.statistics_current_streak);
                    String day = stats.getResources().getQuantityString(R.plurals.stats_days_value, 1, 1);
                    assertTrue("A one-day streak must use the singular quantity",
                            text(totals).contains("\n" + label + "\n" + day + "\n"));
                    android.content.res.Configuration english =
                            new android.content.res.Configuration(stats.getResources().getConfiguration());
                    english.setLocale(java.util.Locale.ENGLISH);
                    android.content.res.Resources en = stats.createConfigurationContext(english).getResources();
                    assertEquals("0 days", en.getQuantityString(R.plurals.stats_days_value, 0, 0));
                    assertEquals("1 day", en.getQuantityString(R.plurals.stats_days_value, 1, 1));
                    assertEquals("2 days", en.getQuantityString(R.plurals.stats_days_value, 2, 2));
                });
            } finally { onMain(stats::finish); }
        }
    }

    /** Capture an existing native profile from the instrumentation thread without installing fixtures. */
    public static void captureNativeProfile(android.app.Activity activity, String name, String targetTag) throws Exception {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            throw new IllegalStateException("Native capture must run on the instrumentation thread");
        if (name == null || !name.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("Invalid capture name");
        AtomicReference<View> target = new AtomicReference<>();
        if (targetTag != null) onMain(() -> {
            target.set(activity.getWindow().getDecorView().findViewWithTag(targetTag));
            assertNotNull("Native profile target: " + targetTag, target.get());
        });
        captureSettledProfile(activity, name, target.get(), () -> {
            View content = target.get();
            if (content == null) content = activity.findViewById(R.id.role_page_body);
            if (content == null) content = activity.findViewById(android.R.id.content);
            assertLocalTextFits(content);
            View title = activity.findViewById(R.id.primary_header_title);
            if (title != null) assertLocalTextFits(title);
        });
    }

    private static void captureLocal(Activity activity, String section, View target, Runnable verify) throws Exception {
        captureSettledProfile(activity, "local-" + section, target, verify);
    }

    private static void captureSettledProfile(Activity activity, String name, View target, Runnable verify) throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 29) throw new AssertionError("Hardware frame capture requires API 29");
        android.os.Bundle args = InstrumentationRegistry.getArguments();
        String run = args.getString("evidence_run", "candidate-1");
        if (!run.matches("[A-Za-z0-9_-]+")) throw new AssertionError("Invalid evidence namespace");
        java.io.File folder = new java.io.File(activity.getApplicationContext().getFilesDir(), "ui-v3/" + run);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        String prefix = name + "-" + activity.getResources().getConfiguration().fontScale
                + "-" + activity.getResources().getConfiguration().screenWidthDp;
        android.graphics.Bitmap previous = null;
        long deadline = SystemClock.uptimeMillis() + 7000, stableSince = 0;
        try {
            onMain(() -> {
                String scale = args.getString("shell_expected_font_scale"), width = args.getString("shell_expected_width_dp");
                if (scale != null) assertEquals(Float.parseFloat(scale), activity.getResources().getConfiguration().fontScale, 0.01f);
                if (width != null) assertEquals(Integer.parseInt(width), activity.getResources().getConfiguration().screenWidthDp);
                android.widget.ScrollView scroll = profileScroll(activity, target);
                assertNotNull("Actual page scroll surface", scroll);
                if (target == null) scroll.scrollTo(0, 0);
                else {
                    assertTrue(target.isShown());
                    android.graphics.Rect bounds = new android.graphics.Rect();
                    target.getDrawingRect(bounds);
                    scroll.offsetDescendantRectToMyCoords(target, bounds);
                    scroll.scrollTo(0, Math.max(0, bounds.top - PersonUi.dp(activity, 12)));
                }
            });
            do {
                CountDownLatch committed = new CountDownLatch(1);
                onMain(() -> {
                    View root = activity.getWindow().getDecorView();
                    assertTrue("Native hardware rendering", root.isHardwareAccelerated());
                    root.getViewTreeObserver().registerFrameCommitCallback(committed::countDown);
                    root.invalidate();
                });
                assertTrue("No hardware frame committed", committed.await(2, TimeUnit.SECONDS));
                android.graphics.Bitmap current = InstrumentationRegistry.getInstrumentation()
                        .getUiAutomation(android.app.UiAutomation.FLAG_DONT_USE_ACCESSIBILITY).takeScreenshot();
                assertNotNull("Native compositor pixels", current);
                long now = SystemClock.uptimeMillis();
                boolean same = previous != null && previous.sameAs(current);
                if (!same) stableSince = now;
                if (previous != null) previous.recycle();
                previous = current;
                boolean ready = onMainValue(() -> {
                    View root = activity.getWindow().getDecorView();
                    View snackbar = root.findViewById(com.google.android.material.R.id.snackbar_text);
                    View navigation = activity.findViewById(R.id.bottom_navigation);
                    return activity.hasWindowFocus() && root.isLaidOut() && !root.isLayoutRequested()
                            && !containsLocalVisibleText(root, activity.getString(R.string.role_loading))
                            && (snackbar == null || !snackbar.isShown())
                            && navigation != null && navigation.getWidth() > 0 && navigation.getHeight() > 0;
                });
                if (!ready) stableSince = now;
                if (same && ready && now - stableSince >= 200) {
                    try (java.io.FileOutputStream output = new java.io.FileOutputStream(new java.io.File(folder, prefix + ".png"))) {
                        assertTrue(previous.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output));
                    }
                    onMain(verify);
                    return;
                }
            } while (SystemClock.uptimeMillis() < deadline);
            throw new AssertionError("Native profile compositor did not settle: " + name);
        } catch (Exception | AssertionError failure) {
            try {
                if (previous == null) previous = InstrumentationRegistry.getInstrumentation()
                        .getUiAutomation(android.app.UiAutomation.FLAG_DONT_USE_ACCESSIBILITY).takeScreenshot();
                if (previous != null) try (java.io.FileOutputStream output = new java.io.FileOutputStream(
                        new java.io.File(folder, prefix + "-failure-" + SystemClock.uptimeMillis() + ".png"))) {
                    assertTrue(previous.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output));
                }
            } catch (Exception | AssertionError exportFailure) { failure.addSuppressed(exportFailure); }
            throw failure;
        } finally { if (previous != null) previous.recycle(); }
    }

    private static android.widget.ScrollView profileScroll(Activity activity, View target) {
        if (target != null) {
            android.view.ViewParent ancestor = target.getParent();
            while (ancestor != null) {
                if (ancestor instanceof android.widget.ScrollView) return (android.widget.ScrollView) ancestor;
                ancestor = ancestor.getParent();
            }
            throw new AssertionError("Native target has no page scroll ancestor");
        }
        return localScroll(activity.findViewById(android.R.id.content));
    }

    private static android.widget.ScrollView localScroll(View view) {
        if (view instanceof android.widget.ScrollView) return (android.widget.ScrollView) view;
        if (view instanceof ViewGroup) for (int index = 0; index < ((ViewGroup) view).getChildCount(); index++) {
            android.widget.ScrollView found = localScroll(((ViewGroup) view).getChildAt(index));
            if (found != null) return found;
        }
        return null;
    }

    private static boolean containsLocalVisibleText(View view, String value) {
        if (!view.isShown()) return false;
        if (view instanceof TextView && value.contentEquals(((TextView) view).getText())) return true;
        if (view instanceof ViewGroup) for (int index = 0; index < ((ViewGroup) view).getChildCount(); index++)
            if (containsLocalVisibleText(((ViewGroup) view).getChildAt(index), value)) return true;
        return false;
    }

    private static void assertLocalTextFits(View view) {
        if (view.getVisibility() != View.VISIBLE) return;
        if (view instanceof TextView && ((TextView) view).getText().length() > 0) {
            TextView label = (TextView) view;
            android.text.Layout layout = label.getLayout();
            assertNotNull("Laid-out text: " + label.getText(), layout);
            int available = label.getWidth() - label.getCompoundPaddingLeft() - label.getCompoundPaddingRight();
            for (int line = 0; line < layout.getLineCount(); line++) {
                assertEquals("Unabridged text: " + label.getText(), 0, layout.getEllipsisCount(line));
                assertTrue("Text width: " + label.getText(), layout.getLineMax(line) <= available + 1);
            }
            assertTrue("Text height: " + label.getText(), layout.getHeight()
                    <= label.getHeight() - label.getCompoundPaddingTop() - label.getCompoundPaddingBottom());
        }
        if (view instanceof ViewGroup) for (int index = 0; index < ((ViewGroup) view).getChildCount(); index++)
            assertLocalTextFits(((ViewGroup) view).getChildAt(index));
    }

    private static android.graphics.Rect screenBounds(View view) {
        int[] point = new int[2];
        view.getLocationOnScreen(point);
        return new android.graphics.Rect(point[0], point[1], point[0] + view.getWidth(), point[1] + view.getHeight());
    }

    private static void assertFullyVisibleAboveNavigation(Activity activity, View view) {
        android.graphics.Rect full = screenBounds(view), visible = new android.graphics.Rect();
        assertTrue("Native control is visible", view.getGlobalVisibleRect(visible));
        assertEquals("Native control is unclipped", full, visible);
        android.graphics.Rect navigation = screenBounds(activity.findViewById(R.id.bottom_navigation));
        assertTrue("Native control clears bottom navigation", full.bottom <= navigation.top);
    }

    private Intent profile(PersonId id) { return new Intent(context, PersonActivity.class).putExtra(PersonRoutes.EXTRA_PERSON_ID, id.value()); }

    private PersonSnapshot remote(PersonId id) {
        return new PersonSnapshot(id, "Synthetic Alex", "Test device", "Current configuration", "Unknown",
                PersonSnapshot.Connection.PAIRED, PersonSnapshot.Freshness.CURRENT, 0,
                EnumSet.of(PersonSnapshot.Capability.VIEW_CONTRACT, PersonSnapshot.Capability.EDIT_CONTRACT, PersonSnapshot.Capability.VIEW_STATS),
                List.of(), List.of(), "EUR", 0, 0, 0, 0, false);
    }

    private ActivityEntry event(PersonId id, String key, int order) {
        ActivityEvent event = new ActivityEvent(key, ActivityEvent.Kind.APP_OPENED,
                System.currentTimeMillis() - 60000L + order, "com.android.chrome", 0, "", "", 0);
        return new ActivityEntry(id.isLocal() ? "local:" + key : key, id, "Synthetic person", "Test device",
                event, System.currentTimeMillis(), !id.isLocal(), "Chrome");
    }

    private static final class Source implements ActivityRepository {
        volatile List<ActivityEntry> entries = List.of();
        volatile boolean block, ignorePerson;
        final CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicInteger reads = new AtomicInteger(), marked = new AtomicInteger();
        public Page load(String before, int limit) { return new Page(entries, null); }
        public Page locate(String key, int limit) { return new Page(entries, null); }
        public List<ActivityEntry> recent(PersonId person, int limit) throws Exception {
            reads.incrementAndGet();
            started.countDown();
            if (block && !release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture read timed out");
            List<ActivityEntry> selected = new ArrayList<>();
            for (ActivityEntry entry : entries) {
                if ((person == null || ignorePerson || person.equals(entry.personId)) && selected.size() < limit) selected.add(entry);
            }
            return selected;
        }
        public int unreadCount() { return entries.size(); }
        public void markRead(List<String> keys) { marked.addAndGet(keys.size()); }
    }

    private static void onMain(Runnable action) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) action.run();
        else InstrumentationRegistry.getInstrumentation().runOnMainSync(action);
    }
    private static boolean onMainValue(BooleanSupplier condition) {
        AtomicReference<Boolean> result = new AtomicReference<>(false);
        onMain(() -> result.set(condition.getAsBoolean()));
        return result.get();
    }
    private static View tag(Activity activity, String tag) {
        AtomicReference<View> value = new AtomicReference<>();
        onMain(() -> value.set(activity.getWindow().getDecorView().findViewWithTag(tag)));
        return value.get();
    }
    private static String text(View view) {
        if (view == null) return "";
        StringBuilder result = new StringBuilder(view instanceof TextView ? ((TextView) view).getText() : "");
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            result.append('\n').append(text(((ViewGroup) view).getChildAt(i)));
        }
        return result.toString();
    }
    private static <T extends Activity> T resumed(Class<T> type) {
        AtomicReference<T> found = new AtomicReference<>();
        await(() -> {
            onMain(() -> {
                for (Activity activity : ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)) {
                    if (type.isInstance(activity)) found.set(type.cast(activity));
                }
            });
            return found.get() != null;
        });
        return found.get();
    }
    private static void await(BooleanSupplier ready) {
        long until = SystemClock.uptimeMillis() + 10000;
        while (SystemClock.uptimeMillis() < until) {
            if (ready.getAsBoolean()) return;
            SystemClock.sleep(20);
        }
        fail("Native profile/statistics contract did not settle");
    }
}
