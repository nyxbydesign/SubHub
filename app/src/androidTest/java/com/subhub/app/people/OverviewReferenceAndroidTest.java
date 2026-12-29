package com.subhub.app.people;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.*;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleCallback;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import com.subhub.app.MainActivity;
import com.subhub.app.NativeUiActions;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.activity.ActivityEntry;
import com.subhub.app.activity.ActivityEvent;
import com.subhub.app.activity.ActivityRepository;
import com.subhub.app.activity.ActivitySources;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.AppTimerManager;
import com.subhub.app.commitment.CommitmentManager;
import com.subhub.app.commitment.ServiceElapsedView;
import com.subhub.app.journal.JournalActivity;
import com.subhub.app.journal.JournalEntry;
import com.subhub.app.journal.JournalRuntime;
import com.subhub.app.onboarding.OnboardingState;
import com.subhub.app.popup.PopupStormSettings;
import com.subhub.app.R;
import com.subhub.app.relationships.RelationshipUi;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.KeyholderPresentationAndroidTest;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.GlobalSettingsActivity;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

public final class OverviewReferenceAndroidTest {
    @Rule public final KeyholderPresentationAndroidTest.IntegrationFixture integration =
            new KeyholderPresentationAndroidTest.IntegrationFixture();
    @Rule public final UiAutomationStateRule automation = new UiAutomationStateRule();
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final Map<String, Map<String, ?>> originals = new LinkedHashMap<>();
    private final Map<String, Boolean> journalFixtures = new LinkedHashMap<>();
    private final AtomicReference<List<PersonSnapshot>> people = new AtomicReference<>();
    private final AtomicReference<ProfileData> ownerOverride = new AtomicReference<>();
    private final AtomicReference<PersonSnapshot.SyncState> syncOverride = new AtomicReference<>();
    private final AtomicReference<List<PersonSnapshot.Allowance>> usage = new AtomicReference<>();
    private final AtomicInteger peerReads = new AtomicInteger();
    private ActivityRepository originalActivity;
    private JournalRuntime journal;
    private String domPrivate, subPrivate, domShared;

    @Before public void prepare() throws Exception {
        assertFalse("Owned inactive UI guest required", LocalSessionControls.isActive(context));
        for (String name : List.of(ProfileNames.STORE, FavoriteSubStore.PREFERENCES_NAME,
                "betablocker_stats", "betablocker_achievements", "subhub_service_duration_ui",
                "subhub_app_timer_usage", "subhub_penance"))
            originals.put(name, new LinkedHashMap<>(context.getSharedPreferences(name, 0).getAll()));
        assertTrue(ControllerWorkspaceTestFixture.setPin(context, "2468"));
        ControllerWorkspaceTestFixture.selectDom();
        assertTrue(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.BOTH));
        OnboardingState.complete(context);
        assertTrue(context.getSharedPreferences(FavoriteSubStore.PREFERENCES_NAME, 0).edit().clear().commit());
        Set<String> earned = new java.util.LinkedHashSet<>();
        android.content.SharedPreferences.Editor achievementFixture = context.getSharedPreferences("betablocker_achievements", 0)
                .edit().remove("pending_notifications");
        for (boolean dom : new boolean[]{true, false}) {
            if (dom) ControllerWorkspaceTestFixture.selectDom(); else ControllerPinManager.enterSubMode();
            java.util.List<com.subhub.app.stats.AchievementManager.Achievement> catalog =
                    com.subhub.app.stats.AchievementManager.forWorkspace(context).all();
            for (int index = 0; index < 4; index++) {
                String id = catalog.get(index).getId(); earned.add(id);
                achievementFixture.putLong("unlocked_at." + id, System.currentTimeMillis() - 60_000L * (index + 1))
                        .remove("history_earned_at." + id);
            }
        }
        assertTrue(achievementFixture.putStringSet("unlocked", earned).commit());
        ControllerWorkspaceTestFixture.selectDom();
        journal = JournalRuntime.get(context); recoverJournalFixtures();
        ControllerWorkspaceTestFixture.selectDom();
        assertTrue(ProfileStore.save(context, true, "Nova", "Clear plans. Room to grow.", avatar(), "Woman", 34));
        ControllerPinManager.enterSubMode();
        assertTrue(ProfileStore.save(context, false, "Milo", "A steady routine and clear communication.", "", "Man", 29));
        Set<String> apps = Set.of("com.android.chrome", "com.android.vending");
        for (String app : apps) assertNotNull(context.getPackageManager().getApplicationInfo(app, 0));
        AppModeManager assignments = new AppModeManager(context);
        assignments.setCensorAllAppsEnabled(false);
        assignments.saveCensorSelectedPackages(apps);
        assignments.setTimeLimitsAllAppsEnabled(false);
        assignments.saveTimeLimitSelectedPackages(apps);
        AppTimerManager timers = new AppTimerManager(context); timers.saveSettings(true, 30, false, 120);
        timers.saveAllowances(apps, Map.of("com.android.chrome", 30, "com.android.vending", 20));
        assertTrue(context.getSharedPreferences("subhub_service_duration_ui", 0).edit().putLong("duration", 7_200_000L)
                .putBoolean("hidden", false).commit());
        usage.set(List.of(new PersonSnapshot.Allowance("com.android.chrome", "Chrome", 720_000L, 30),
                new PersonSnapshot.Allowance("com.android.vending", "Play Store", 480_000L, 20)));
        People.installLocalProjection(this::project);
        people.set(List.of(remote('a', "Milo", "Man", 29, 1), remote('b', "Sage", "Non-binary", 26, 2)));
        People.installRemoteRepository(new PersonRepository() {
            public List<PersonId> people() { peerReads.incrementAndGet(); List<PersonId> ids = new ArrayList<>(); for (PersonSnapshot p : people.get()) ids.add(p.id); return ids; }
            public PersonSnapshot load(PersonId id) { peerReads.incrementAndGet(); for (PersonSnapshot p : people.get()) if (p.id.equals(id)) return p; throw new IllegalArgumentException("Missing fixture identity"); }
        });
        originalActivity = ActivitySources.repository();
        ActivitySources.install(new ActivityRepository() {
            public Page load(String before, int limit) { return new Page(events(limit), null); }
            public Page locate(String key, int limit) { return load(null, limit); }
            public List<ActivityEntry> recent(PersonId person, int limit) { return events(limit); }
            public int unreadCount() { return 0; }
            public void markRead(List<String> keys) { }
        });
        domShared = entry(true, "A shared plan for the day.", true, 3000);
        domPrivate = entry(true, "A good day to slow down.", "An owned private entry.", false, 1000);
        subPrivate = entry(false, "Today's progress", "A little progress today.", false, 1000);
        ControllerWorkspaceTestFixture.selectDom();
        assertTrue(new FavoriteSubStore(context).toggle(people.get().get(0)));
    }

    @After public void restore() throws Exception {
        CommitmentManager.emergencyRelease(context); new AppModeManager(context).setArmed(false);
        deleteJournalFixtures();
        if (originalActivity != null) ActivitySources.install(originalActivity);
        for (Map.Entry<String, Map<String, ?>> value : originals.entrySet())
            SharedPreferenceTestRestore.restore(context.getSharedPreferences(value.getKey(), 0), value.getValue());
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void bothOverviewHelpCardsAreIdenticalLastAndOpenTheSameHelp() throws Exception {
        for (boolean dom : new boolean[]{true, false}) {
            if (dom) ControllerWorkspaceTestFixture.selectDom(); else ControllerPinManager.enterSubMode();
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
                MainActivity activity = resumed(MainActivity.class);
                String tag = dom ? "home_help:dom" : "home_help";
                await(() -> tagged(activity, tag) != null);
                scenario.onActivity(a -> {
                    View row = tagged(a, tag);
                    View card = (View) row.getParent();
                    ViewGroup body = (ViewGroup) card.getParent();
                    assertSame(card, body.getChildAt(body.getChildCount() - 1));
                    assertTrue(hasText(row, a.getString(R.string.role_help_safety)));
                    assertEquals(48, Math.round(row.getMinimumHeight() / a.getResources().getDisplayMetrics().density));
                    assertEquals(3, ((ViewGroup) row).getChildCount());
                });
                captureVisible(activity, dom ? "overview-dom-help-last" : "overview-sub-help-last", tag);
                tap(tag);
                com.subhub.app.help.HelpActivity help = resumed(com.subhub.app.help.HelpActivity.class);
                onMain(help::finish); resumed(MainActivity.class);
                scenario.recreate();
                MainActivity again = resumed(MainActivity.class);
                await(() -> tagged(again, tag) != null);
                assertEquals(dom, ControllerPinManager.isDomModeActive());
            }
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void partnerSwitchLabelsFollowTheOwnerAcrossOverviewProfileAndContract() throws Exception {
        PersonSnapshot original = people.get().get(0);
        ProfileData switchSub = new ProfileData("Milo", "Owner uses Both.", "", "Man", 29, true);
        people.set(List.of(original.withProfile(switchSub, original.featureConsent), people.get().get(1)));
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
            MainActivity activity = resumed(MainActivity.class);
            String details = "home_favorite:" + original.id.value() + "_details";
            await(() -> tagged(activity, details) != null);
            assertTrue(((TextView) tagged(activity, details)).getText().toString().startsWith(context.getString(R.string.profile_role_switch)));
            captureVisible(activity, "partner-switch-overview", "home_favorite_identity:" + original.id.value());
            tap("home_favorite_identity:" + original.id.value());
            PersonActivity partner = resumed(PersonActivity.class);
            await(() -> tagged(partner, "person_details") != null);
            assertTrue(((TextView) tagged(partner, "person_details")).getText().toString().startsWith(context.getString(R.string.profile_role_switch)));
            captureVisible(partner, "partner-switch-sub-profile", "person_identity");
            onMain(partner::finish); resumed(MainActivity.class);
        }
        ControllerPinManager.enterSubMode();
        ownerOverride.set(new ProfileData("Nova", "Owner uses Both.", "", "Woman", 34, true));
        try (ActivityScenario<ContractActivity> scenario = ActivityScenario.launch(ContractActivity.class)) {
            ContractActivity activity = resumed(ContractActivity.class);
            await(() -> tagged(activity, "contract_dom_details") != null);
            assertTrue(((TextView) tagged(activity, "contract_dom_details")).getText().toString().startsWith(context.getString(R.string.profile_role_switch)));
            captureVisible(activity, "partner-switch-dom-contract", "contract_dom_identity");
            scenario.recreate();
            ContractActivity again = resumed(ContractActivity.class);
            await(() -> tagged(again, "contract_dom_details") != null);
            assertTrue(((TextView) tagged(again, "contract_dom_details")).getText().toString().startsWith(context.getString(R.string.profile_role_switch)));
            assertFalse(ControllerPinManager.isDomModeActive());
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void domOverviewUsesItsOwnJournalAndRecordedFactsAndOpensTheFavoriteIdentity() throws Exception {
        AtomicReference<List<String>> firstFrameMissing = new AtomicReference<>();
        ActivityLifecycleCallback observeFirstDraw = (candidate, stage) -> {
            if (!(candidate instanceof MainActivity) || stage != Stage.STARTED || firstFrameMissing.get() != null) return;
            View root = candidate.findViewById(R.id.home_dom_overview);
            root.getViewTreeObserver().addOnDrawListener(new ViewTreeObserver.OnDrawListener() {
                @Override public void onDraw() {
                    if (firstFrameMissing.get() != null || !root.isShown()
                            || tagged(candidate, "home_journal:dom") == null) return;
                    List<String> missing = new ArrayList<>();
                    for (String tag : List.of("activity_preview_entry:overview-fact-0", "achievement_recent_badges"))
                        if (tagged(candidate, tag) == null) missing.add(tag);
                    if (!hasText(root, "A good day to slow down.")) missing.add("saved Journal entry");
                    firstFrameMissing.set(missing);
                    root.post(() -> {
                        if (root.getViewTreeObserver().isAlive()) root.getViewTreeObserver().removeOnDrawListener(this);
                    });
                }
            });
        };
        onMain(() -> ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(observeFirstDraw));
        try (AutoCloseable relationship = domRosterFixture();
                ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
            MainActivity activity = resumed(MainActivity.class);
            await(() -> hasText(activity.findViewById(R.id.home_dom_overview), "A good day to slow down."));
            await(() -> firstFrameMissing.get() != null);
            assertEquals("First populated Dom Overview frame", List.of(), firstFrameMissing.get());
            capture(activity, "overview-dom-top", null);
            capture(activity, "overview-dom-journal", "home_journal:dom");
            capture(activity, "overview-dom-recent", "home_recent_person:" + people.get().get(1).id.value());
            capture(activity, "overview-dom-activity", "activity_preview:all");
            capture(activity, "overview-dom-achievements", "achievement_preview");
            assertRecentBadges(activity);
            scenario.onActivity(a -> {
                View root = a.findViewById(R.id.home_dom_overview);
                assertFalse(hasText(root, "A little progress today."));
                assertFalse(hasText(root, "Pixel 8 Pro")); assertFalse(hasText(root, "On this device"));
                assertNotNull(root.findViewWithTag("activity_preview_entry:overview-fact-0"));
                ViewGroup favorite = root.findViewWithTag("home_favorite:" + people.get().get(0).id.value());
                ViewGroup activityCard = root.findViewWithTag("activity_preview:all");
                assertHomeHeader(favorite, R.string.home_favorite_title);
                assertHomeHeader(activityCard, R.string.overview_activity);
                assertHomeJournalHeader(tagged(a, "home_journal:dom"), R.string.journal_private);
                assertHomeHeader(tagged(a, "achievement_preview"), R.string.achievements_title);
                View recentPerson = tagged(a, "home_recent_person:" + people.get().get(1).id.value());
                assertHomeHeader((View) recentPerson.getParent(), R.string.home_recent_additions);
                assertNull(tagged(a, "home_help:dom").findViewWithTag("home_card_header"));
            });
            journal.save(true, journal.entry(true, PersonId.LOCAL, domPrivate), true, true);
            await(() -> hasText(tagged(activity, "overview_journal_sharing"), activity.getString(R.string.journal_shared)));
            capture(activity, "overview-dom-journal-shared", "home_journal:dom");
            scenario.onActivity(a -> assertHomeJournalHeader(tagged(a, "home_journal:dom"), R.string.journal_shared));
            tap("overview_open_journal"); JournalActivity own = resumed(JournalActivity.class);
            assertTrue(own.getIntent().getBooleanExtra("journal_dom", false));
            assertEquals(PersonId.LOCAL.value(), own.getIntent().getStringExtra(PersonRoutes.EXTRA_PERSON_ID));
            onMain(own::finish); resumed(MainActivity.class);
            tap("home_favorite_identity:" + people.get().get(0).id.value());
            PersonActivity selected = resumed(PersonActivity.class);
            assertEquals(people.get().get(0).id, PersonRoutes.requireId(selected.getIntent()));
            onMain(selected::finish); resumed(MainActivity.class); scenario.recreate();
            MainActivity recreated = resumed(MainActivity.class);
            await(() -> tagged(recreated, "home_favorite:" + people.get().get(0).id.value()) != null);
        } finally {
            onMain(() -> ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(observeFirstDraw));
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void collapsedAtmosphereRightStatusesHaveCurrentNativeCapture() throws Exception {
        ControllerPinManager.enterSubMode();
        try(ActivityScenario<ContractActivity> scenario=ActivityScenario.launch(ContractActivity.class)) {
            ContractActivity activity=resumed(ContractActivity.class);
            await(()->tagged(activity,"contract_section:atmosphere")!=null);
            capture(activity,"atmosphere-right-statuses","contract_section:atmosphere");
            scenario.onActivity(a->{
                View header=tagged(a,"contract_section:atmosphere");TextView status=header.findViewWithTag("overview_row_value");
                LinearLayout copy=(LinearLayout)status.getParent();TextView title=(TextView)copy.getChildAt(0);
                assertEquals(LinearLayout.HORIZONTAL,copy.getOrientation());
                assertTrue("Atmosphere title keeps a readable wrap",title.getLineCount()<=2);
                assertTrue(status.getText().toString().contains("\n"));
                assertEquals(android.view.Gravity.END,status.getGravity() & android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK);
            });
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void subOverviewUsesAuthorizedDomActualTimerOwnJournalAndConfiguredAppUsage() throws Exception {
        String consentStore = com.subhub.app.security.SubFeaturePolicy.STORE;
        android.content.SharedPreferences consent = context.getSharedPreferences(consentStore, 0);
        originals.put(consentStore, new LinkedHashMap<>(consent.getAll()));
        assertTrue(consent.edit().putBoolean("limits", true).commit());
        new AppModeManager(context).startPermanentService();
        ControllerPinManager.enterSubMode();
        java.util.concurrent.CountDownLatch readEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseRead = new java.util.concurrent.CountDownLatch(1);
        AtomicReference<PersonSnapshot> localOverview = new AtomicReference<>();
        People.installLocalProjection(person -> {
            localOverview.compareAndSet(null, person);
            readEntered.countDown();
            try {
                if (!releaseRead.await(15, java.util.concurrent.TimeUnit.SECONDS))
                    throw new AssertionError("Overview fixture did not release the local read");
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(cancelled);
            }
            return project(person);
        });
        AtomicReference<List<String>> firstFrameMissing = new AtomicReference<>();
        ActivityLifecycleCallback observeFirstDraw = (candidate, stage) -> {
            if (!(candidate instanceof MainActivity) || stage != Stage.STARTED) return;
            View root = candidate.findViewById(android.R.id.content);
            root.getViewTreeObserver().addOnDrawListener(new ViewTreeObserver.OnDrawListener() {
                @Override public void onDraw() {
                    if (firstFrameMissing.get() != null) return;
                    View session = candidate.findViewById(R.id.home_service_widget);
                    ViewGroup sub = candidate.findViewById(R.id.home_sub_summary);
                    if (!session.isShown() && sub.getChildCount() == 0) return;
                    List<String> missing = new ArrayList<>();
                    if (!session.isShown() || tagged(candidate, "overview_session_state") == null)
                        missing.add("Session status");
                    if (!candidate.findViewById(R.id.service_elapsed).isShown()) missing.add("Session time served");
                    if (!hasText(tagged(candidate, "home_contract_dom_name"), "Nova")) missing.add("Dom name");
                    if (!hasText(tagged(candidate, "home_contract_dom_details"), "34")
                            || !hasText(tagged(candidate, "home_dom_about"), "Clear plans. Room to grow."))
                        missing.add("Dom details");
                    View avatar = tagged(candidate, "home_contract_dom_avatar");
                    if (!(avatar instanceof ViewGroup avatarGroup)
                            || !(avatarGroup.getChildAt(1) instanceof android.widget.ImageView picture)
                            || !picture.isShown() || picture.getDrawable() == null) missing.add("Dom photo");
                    for (String tag : List.of("home_tasks", "home_app_time", "achievement_next", "home_help"))
                        if (tagged(candidate, tag) == null) missing.add(tag);
                    View journal = tagged(candidate, "home_journal:sub");
                    if (journal == null || !hasText(journal, "Today's progress")) missing.add("saved Journal entry");
                    firstFrameMissing.set(missing);
                    root.post(() -> {
                        if (root.getViewTreeObserver().isAlive())
                            root.getViewTreeObserver().removeOnDrawListener(this);
                    });
                }
            });
        };
        onMain(() -> ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(observeFirstDraw));
        try (AutoCloseable relationship = localDomFixture();
                ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
            MainActivity activity = resumed(MainActivity.class);
            assertTrue("Overview requested its local data", readEntered.await(10, java.util.concurrent.TimeUnit.SECONDS));
            PersonSnapshot local = localOverview.get();
            assertEquals(PersonId.LOCAL, local.id);
            assertEquals(ProfileStore.load(context, false), local.profile);
            assertEquals(PersonSnapshot.Freshness.CURRENT, local.sync.contract);
            assertEquals(PersonSnapshot.Freshness.UNKNOWN, local.sync.stats);
            assertEquals(PersonSnapshot.Freshness.UNKNOWN, local.sync.runtime);
            assertTrue("Overview does not request formatted Contract sections", local.sections.isEmpty());
            Map<String, Integer> allowanceMinutes = new java.util.LinkedHashMap<>();
            for (PersonSnapshot.Allowance allowance : local.allowances)
                allowanceMinutes.put(allowance.packageName, allowance.dailyMinutes);
            assertEquals(Map.of("com.android.chrome", 30, "com.android.vending", 20), allowanceMinutes);
            com.subhub.app.UiRefreshWitness.frame(activity);
            assertNull("No Overview card draws on its own while the first local read is held", firstFrameMissing.get());
            releaseRead.countDown();
            await(() -> firstFrameMissing.get() != null);
            assertEquals("All ready local cards appear in the first Overview draw", List.of(), firstFrameMissing.get());
            await(() -> tagged(activity, "home_contract_dom_name") != null);
            onMain(() -> assertFalse(hasText(tagged(activity, "home_journal:sub"), "A little progress today.")));
            onMain(() -> activity.findViewById(R.id.home_service_widget).setTag("overview_session_card"));
            capture(activity, "overview-sub-top", null);
            capture(activity, "overview-sub-session", "overview_session_card");
            capture(activity, "overview-sub-journal", "home_journal:sub");
            capture(activity, "overview-sub-app-time", "home_app_time");
            capture(activity, "overview-sub-achievements", "achievement_preview");
            assertRecentBadges(activity);
            capture(activity, "overview-sub-help", "home_help");
            scenario.onActivity(a -> {
                assertFalse(a.findViewById(R.id.button_protection).isShown());
                View body = a.findViewById(R.id.home_sub_summary);
                assertFalse(hasText(body, "A good day to slow down."));
                assertTrue(hasText(body, "12 / 30 min")); assertTrue(hasText(body, "8 / 20 min"));
                assertEquals("Nova", ((TextView) tagged(a, "home_contract_dom_name")).getText().toString());
                assertTrue(((TextView) tagged(a, "home_contract_dom_details")).getText().toString().contains("34"));
                ViewGroup identity = (ViewGroup) tagged(a, "home_assigned_dom_connection");
                ViewGroup sessionCard = a.findViewById(R.id.home_service_widget);
                ViewGroup identitySlot = a.findViewById(R.id.home_assigned_dom);
                OverviewUi.HomeHeader header = sessionCard.findViewWithTag("home_card_header");
                View usageCard = tagged(a, "home_app_time");
                assertHomeHeader(sessionCard, R.string.role_session);
                assertSame(identitySlot, identity.getParent());
                assertSame(sessionCard, identitySlot.getParent());
                assertNull(identitySlot.getBackground());
                assertTrue(header.getBottom() <= identitySlot.getTop());
                View metrics = tagged(a, "overview_session_metrics");
                assertSame(sessionCard, metrics.getParent());
                assertTrue(identitySlot.getBottom() <= metrics.getTop());
                assertHomeHeader(usageCard, R.string.app_mode_title);
                assertHomeJournalHeader(tagged(a, "home_journal:sub"), R.string.journal_private);
                assertHomeHeader(tagged(a, "achievement_preview"), R.string.achievements_title);
                assertEquals(sessionCard.getPaddingTop(), usageCard.getPaddingTop());
                assertEquals(sessionCard.getPaddingStart(), usageCard.getPaddingStart());
                View openContract = tagged(a, "home_open_contract");
                assertSame(openContract, header.findViewWithTag("home_open_contract"));
                assertTrue(openContract.isClickable());
                if (a.getResources().getConfiguration().fontScale < 1.3f) {
                    View journalCard = (View) tagged(a, "home_journal:sub").getParent();
                    assertHomeHeaderAlignment(journalCard, sessionCard);
                    assertHomeHeaderAlignment(journalCard, usageCard);
                    assertNotNull(sessionCard.getTouchDelegate());
                    assertNotNull(usageCard.getTouchDelegate());
                } else {
                    assertTrue(openContract.getHeight() >= PersonUi.dp(a, 48));
                }
                assertSessionActionsFit(a, sessionCard);
                assertNull(tagged(a, "home_tasks").findViewWithTag("home_card_header"));
                assertNull(tagged(a, "home_help").findViewWithTag("home_card_header"));
                assertTimeServedCanvasFits(a.findViewById(R.id.service_elapsed));
                assertFalse(tagged(a, "overview_session_state").isShown());
            });
            tap("overview_open_journal"); JournalActivity own = resumed(JournalActivity.class);
            assertFalse(own.getIntent().getBooleanExtra("journal_dom", true));
            assertEquals(PersonId.LOCAL.value(), own.getIntent().getStringExtra(PersonRoutes.EXTRA_PERSON_ID));
            onMain(own::finish); resumed(MainActivity.class);
            tap("home_open_contract"); ContractActivity contract = resumed(ContractActivity.class);
            assertReadOnly(contract.findViewById(R.id.role_page_body));
            onMain(contract::finish); resumed(MainActivity.class);
            onView(withId(R.id.primary_header_settings)).perform(NativeUiActions.revealAboveNavigation(), click());
            GlobalSettingsActivity settings = resumed(GlobalSettingsActivity.class);
            onMain(settings::finish); resumed(MainActivity.class);
        } finally {
            releaseRead.countDown();
            onMain(() -> ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(observeFirstDraw));
            People.installLocalProjection(this::project);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void subContractKeepsAppsDurationExpandableFeaturesAndOnlyAuthorizedSharedJournal() throws Exception {
        ControllerPinManager.enterSubMode();
        android.content.SharedPreferences featureConsent = context.getSharedPreferences(SubFeaturePolicy.STORE, 0);
        originals.put(SubFeaturePolicy.STORE, new LinkedHashMap<>(featureConsent.getAll()));
        assertTrue(featureConsent.edit().putBoolean("popup", true).commit());
        android.content.SharedPreferences settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        originals.put(SettingsRepository.PREFERENCES_NAME, new LinkedHashMap<>(settings.getAll()));
        assertTrue(settings.edit().putBoolean(PopupStormSettings.K_ENABLED, true).commit());
        assertTrue("Popup Storm must be enabled to expand Atmosphere", PopupStormSettings.load(context).isEnabled());
        android.content.pm.PackageManager packages = context.getPackageManager();
        String chrome = packages.getApplicationLabel(packages.getApplicationInfo("com.android.chrome", 0)).toString();
        String playStore = packages.getApplicationLabel(packages.getApplicationInfo("com.android.vending", 0)).toString();
        try (ActivityScenario<ContractActivity> scenario = ActivityScenario.launch(ContractActivity.class)) {
            ContractActivity activity = resumed(ContractActivity.class);
            await(() -> tagged(activity, "contract_section:censor") != null);
            capture(activity, "contract-sub-top", null);
            onMain(() -> {
                for (String tag : List.of("person_contract_identity", "person_contract_features")) {
                    ViewGroup card = (ViewGroup) tagged(activity, tag);
                    assertTrue(tag, card.getChildAt(0) instanceof OverviewUi.HomeHeader);
                }
                for (String key : List.of("censor", "limits", "atmosphere")) {
                    ViewGroup feature = (ViewGroup) tagged(activity, "contract_section:" + key);
                    assertTrue(key, feature.getChildAt(0) instanceof android.widget.ImageView);
                }
                assertNull(tagged(activity, "person_contract_scope"));
                assertFalse(tagged(activity, "contract_censor_app_scope").isShown());
            });
            tap("contract_section:censor");
            capture(activity, "contract-sub-censor-app-scope", "contract_censor_app_scope");
            onMain(() -> {
                TextView apps = (TextView) tagged(activity, "contract_censor_app_scope");
                assertSame(tagged(activity, "contract_details:censor"), apps.getParent());
                assertEquals(activity.getString(R.string.arrangement_detail_line,
                        activity.getString(R.string.censor_apps_scope_title), chrome + ", " + playStore),
                        apps.getText().toString());
                assertFalse(apps.hasOnClickListeners());
                assertTrue(hasText(tagged(activity, "contract_section:limits"),
                        activity.getString(R.string.app_mode_title)));
            });
            tap("contract_section:censor");
            capture(activity, "contract-sub-features", "person_contract_features");
            capture(activity, "contract-sub-atmosphere-collapsed", "contract_section:atmosphere");
            onMain(() -> {
                assertTrue(hasText(tagged(activity,"person_contract_identity"),activity.getString(R.string.overview_your_dom)));
                View header=tagged(activity,"contract_section:atmosphere");
                TextView summary=header.findViewWithTag("overview_row_value");
                assertTrue(summary.getText().toString().contains("\n"));
                assertTrue(summary.getLineCount()>=2);
                LinearLayout copy=(LinearLayout)summary.getParent();
                assertEquals(LinearLayout.HORIZONTAL,copy.getOrientation());
                assertEquals(android.view.Gravity.END,summary.getGravity() & android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK);
                TextView title=(TextView)copy.getChildAt(0);
                int[] titlePoint=new int[2],statusPoint=new int[2],arrowPoint=new int[2];
                title.getLocationOnScreen(titlePoint);summary.getLocationOnScreen(statusPoint);
                View arrow = ((ViewGroup) header).getChildAt(((ViewGroup) header).getChildCount() - 1);
                assertTrue("Expandable Atmosphere has a chevron", arrow instanceof android.widget.ImageView);
                arrow.getLocationOnScreen(arrowPoint);
                assertTrue(statusPoint[0]>=titlePoint[0]+title.getWidth());
                assertTrue(statusPoint[0]+summary.getWidth()<=arrowPoint[0]);
            });
            scenario.onActivity(a -> {
                View body = a.findViewById(R.id.role_page_body); assertReadOnly(body);
                assertFalse(hasText(body, "A good day to slow down."));
                assertFalse(hasText(body, "A little progress today."));
                assertTrue(hasText(body, a.getString(R.string.overview_shared_journal)));
            });
            tap("contract_section:limits");
            await(() -> tagged(activity, "contract_details:limits").getVisibility() == View.VISIBLE);
            capture(activity, "contract-sub-limits-expanded", "contract_details:limits");
            tap("contract_section:atmosphere");
            await(() -> tagged(activity, "contract_details:atmosphere") != null
                    && tagged(activity, "contract_details:atmosphere").getVisibility() == View.VISIBLE);
            onMain(() -> assertEquals(View.GONE, tagged(activity, "contract_details:limits").getVisibility()));
            scenario.recreate(); final ContractActivity recreated = resumed(ContractActivity.class);
            await(() -> tagged(recreated, "contract_details:atmosphere") != null
                    && tagged(recreated, "contract_details:atmosphere").getVisibility() == View.VISIBLE);
            capture(recreated, "contract-sub-atmosphere-restored", "contract_details:atmosphere");
            tap("profile_journal"); JournalActivity shared = resumed(JournalActivity.class);
            await(() -> tagged(shared, "journal_entry:" + domShared) != null);
            onMain(() -> {
                assertNull(tagged(shared, "journal_entry:" + domPrivate));
                assertNull(tagged(shared, "journal_entry:" + subPrivate));
                assertNull(tagged(shared, "journal_new"));
            });
            assertEquals("journal_local_dom", shared.getIntent().getStringExtra(PersonRoutes.EXTRA_PERSON_ID));
            onMain(shared::finish); resumed(ContractActivity.class);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void unknownStalePendingAndUnknownUsageRemainExplicitWithoutZeroProgress() throws Exception {
        PersonSnapshot old = people.get().get(0);
        people.set(List.of(copy(old, new PersonSnapshot.SyncState(PersonSnapshot.Freshness.STALE,
                PersonSnapshot.Freshness.UNKNOWN, PersonSnapshot.Freshness.UNKNOWN, "wanted", "applied"), old.allowances)));
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
            MainActivity activity = resumed(MainActivity.class);
            await(() -> tagged(activity, "home_favorite_unknown:" + old.id.value()) != null);
            capture(activity, "overview-dom-unknown", null);
            onMain(() -> {
                assertTrue(hasText(tagged(activity, "home_favorite_unknown:" + old.id.value()), activity.getString(R.string.overview_session_stats_unknown)));
                assertFalse(hasText(tagged(activity, "home_favorite:" + old.id.value()), "Protected 0"));
                assertNull(tagged(activity, "home_favorite_stats:" + old.id.value()));
                assertTrue(hasText(tagged(activity, "home_in_session"), activity.getString(R.string.overview_unknown)));
            });
        }
        usage.set(List.of(new PersonSnapshot.Allowance("com.android.chrome", "Chrome", -1, 35)));
        syncOverride.set(new PersonSnapshot.SyncState(PersonSnapshot.Freshness.STALE,
                PersonSnapshot.Freshness.CURRENT, PersonSnapshot.Freshness.CURRENT, "next", "old"));
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
            MainActivity activity = resumed(MainActivity.class);
            await(() -> tagged(activity, "home_app_time") != null);
            capture(activity, "overview-sub-unknown-usage", "home_app_time");
            onMain(() -> {
                View card = tagged(activity, "home_app_time");
                assertTrue(hasText(card, activity.getString(R.string.role_allowance_unknown, 35)));
                assertFalse(hasText(card, "0 / 35 min")); assertFalse(hasType(card, android.widget.ProgressBar.class));
            });
        }
        try (ActivityScenario<ContractActivity> scenario = ActivityScenario.launch(ContractActivity.class)) {
            ContractActivity activity = resumed(ContractActivity.class);
            await(() -> tagged(activity, "person_contract_features") != null);
            capture(activity, "contract-sub-stale-pending", "person_contract_features");
            onMain(() -> {
                assertTrue(hasText(tagged(activity, "person_contract_features"), activity.getString(R.string.role_changes_pending)));
                assertTrue(hasText(tagged(activity, "person_contract_features"), activity.getString(R.string.role_stale_data)));
            });
            tap("contract_section:censor");
            onMain(() -> assertTrue(hasText(tagged(activity, "contract_censor_app_scope"), "Chrome, ")));
        }
        syncOverride.set(new PersonSnapshot.SyncState(PersonSnapshot.Freshness.UNKNOWN,
                PersonSnapshot.Freshness.CURRENT, PersonSnapshot.Freshness.CURRENT, "", ""));
        try (ActivityScenario<ContractActivity> scenario = ActivityScenario.launch(ContractActivity.class)) {
            ContractActivity activity = resumed(ContractActivity.class);
            await(() -> tagged(activity, "person_contract_features") != null);
            capture(activity, "contract-sub-unknown-values", "person_contract_features");
            onMain(() -> {
                View features = tagged(activity, "person_contract_features");
                assertTrue(hasText(features, activity.getString(R.string.overview_unknown)));
                assertFalse(hasText(features, "0 Effects")); assertFalse(hasText(features, "Whispers Off"));
                assertNull(tagged(activity, "contract_details:atmosphere"));
            });
            tap("contract_section:censor");
            onMain(() -> {
                View scope = tagged(activity, "contract_censor_app_scope");
                assertTrue(hasText(scope, activity.getString(R.string.overview_unknown)));
                assertFalse(hasText(scope, "Chrome"));
            });
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void appTimeShowsAllOnlyWhenAdditionalConfiguredAllowancesExistAndRestoresExpansion() throws Exception {
        java.util.LinkedHashSet<String> selected = new java.util.LinkedHashSet<>(List.of("com.android.chrome", "com.android.vending"));
        List<String> candidates = new ArrayList<>();
        for (android.content.pm.ApplicationInfo app : context.getPackageManager().getInstalledApplications(0))
            if (!app.packageName.equals(context.getPackageName()) && !selected.contains(app.packageName)
                    && context.getPackageManager().getLaunchIntentForPackage(app.packageName) != null) candidates.add(app.packageName);
        Collections.sort(candidates); assertTrue("Two additional installed launcher apps are required", candidates.size() >= 2);
        selected.add(candidates.get(0)); selected.add(candidates.get(1));
        Map<String, Integer> limits = new LinkedHashMap<>(); List<PersonSnapshot.Allowance> projected = new ArrayList<>();
        int index = 0;
        for (String name : selected) {
            String label = context.getPackageManager().getApplicationLabel(context.getPackageManager().getApplicationInfo(name, 0)).toString();
            int minutes = 20 + 10 * index; limits.put(name, minutes);
            projected.add(new PersonSnapshot.Allowance(name, label, (++index) * 60_000L, minutes));
        }
        AppModeManager mode = new AppModeManager(context);
        AppTimerManager timers = new AppTimerManager(context);
        String fourth = candidates.get(1);
        selected.remove(fourth);
        mode.saveTimeLimitSelectedPackages(selected);
        timers.saveAllowances(selected, limits);
        usage.set(projected.subList(0, 3));
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
            MainActivity activity = resumed(MainActivity.class);
            await(() -> tagged(activity, "home_app_time:" + candidates.get(0)) != null);
            onMain(() -> {
                for (String packageName : selected)
                    assertNotNull(tagged(activity, "home_app_time:" + packageName));
                assertNull(tagged(activity, "home_usage_all"));
            });
        }
        selected.add(fourth);
        mode.saveTimeLimitSelectedPackages(selected);
        assertEquals(selected, mode.getTimeLimitPackages());
        timers.saveAllowances(selected, limits);
        usage.set(projected);
        List<PersonSnapshot.Allowance> ordered = PersonSnapshot.Allowance.ordered(projected);
        String overflowTag = "home_app_time:" + ordered.get(3).packageName;
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
            MainActivity activity = resumed(MainActivity.class);
            await(() -> tagged(activity, "home_usage_all") != null);
            onMain(() -> {
                for (PersonSnapshot.Allowance visible : ordered.subList(0, 3))
                    assertNotNull(tagged(activity, "home_app_time:" + visible.packageName));
                assertNull(tagged(activity, overflowTag));
            });
            capture(activity, "overview-sub-app-time-bounded", "home_app_time");
            tap("home_usage_all");
            await(() -> tagged(activity, overflowTag) != null);
            capture(activity, "overview-sub-app-time-all", "home_app_time");
            scenario.recreate(); MainActivity recreated = resumed(MainActivity.class);
            await(() -> tagged(recreated, "home_usage_all") != null && tagged(recreated, overflowTag) != null);
            tap("home_usage_all");
            await(() -> tagged(recreated, overflowTag) == null);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void permanentAndInactiveSessionsShowTimeServedAndStartVisibility() throws Exception {
        new AppModeManager(context).startPermanentService();
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
            MainActivity activity = resumed(MainActivity.class);
            await(() -> tagged(activity, "overview_session_state") instanceof TextView
                    && activity.getString(R.string.overview_session_active).contentEquals(
                        ((TextView) tagged(activity, "overview_session_state")).getText()));
            await(() -> activity.findViewById(R.id.service_elapsed).isShown());
            capture(activity, "overview-sub-time-served", "overview_time_served");
            onMain(() -> {
                assertFalse(activity.findViewById(R.id.button_protection).isShown());
                View elapsed = activity.findViewById(R.id.service_elapsed);
                assertTrue(elapsed.getContentDescription().toString()
                        .startsWith(activity.getString(R.string.commitment_time_served, "")));
            });
        }
        new AppModeManager(context).setArmed(false);
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
            MainActivity activity = resumed(MainActivity.class);
            await(() -> activity.findViewById(R.id.button_protection).isShown());
            onMain(() -> activity.findViewById(R.id.button_protection).setTag("overview_session_start"));
            capture(activity, "overview-sub-inactive", "overview_session_start");
            onMain(() -> assertFalse(activity.findViewById(R.id.service_elapsed).isShown()));
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void longAndMissingContractProfileFieldsKeepCompleteDetailsReachable() throws Exception {
        ownerOverride.set(new ProfileData("Alexandra Morgan with a long display name",
                "Clear communication and a steady routine. ".repeat(8).trim(), avatar(),
                "Non-binary / gender nonconforming person", 34));
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<ContractActivity> scenario = ActivityScenario.launch(ContractActivity.class)) {
            ContractActivity activity = resumed(ContractActivity.class);
            await(() -> tagged(activity, "contract_dom_name") != null);
            capture(activity, "contract-sub-long-identity", "contract_dom_identity");
            tap("contract_dom_about_expand");
            capture(activity, "contract-sub-expanded-about-end", "contract_dom_about_expand");
            onMain(() -> {
                TextView name = (TextView) tagged(activity, "contract_dom_name");
                TextView details = (TextView) tagged(activity, "contract_dom_details");
                assertSame(name.getParent(), details.getParent()); assertEquals(name.getBottom(), details.getTop());
                assertTrue(details.getText().toString().contains(ownerOverride.get().gender));
            });
        }
        ownerOverride.set(ProfileData.empty(context.getString(R.string.role_dom)));
        try (ActivityScenario<ContractActivity> scenario = ActivityScenario.launch(ContractActivity.class)) {
            ContractActivity activity = resumed(ContractActivity.class);
            await(() -> tagged(activity, "contract_dom_details") != null);
            capture(activity, "contract-sub-missing-profile", null);
            onMain(() -> {
                TextView name = (TextView) tagged(activity, "contract_dom_name");
                TextView details = (TextView) tagged(activity, "contract_dom_details");
                assertEquals(context.getString(R.string.role_dom), name.getText().toString());
                assertEquals("", details.getText().toString());
                assertEquals(View.GONE, details.getVisibility());
            });
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void sharedContractJournalLinkRechecksAudienceAndDomOnlyOpensWithoutPin() throws Exception {
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<ContractActivity> scenario = ActivityScenario.launch(ContractActivity.class)) {
            ContractActivity activity = resumed(ContractActivity.class);
            await(() -> tagged(activity, "profile_journal") != null && tagged(activity, "profile_journal").isEnabled());
            assertFalse("Sub cannot change device capabilities", DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.SUB_ONLY));
            assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(context, "2468"));
            assertFalse("An unlocked workspace cannot bypass confirmed data removal",
                    DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.SUB_ONLY));
            ControllerWorkspaceTestFixture.seedSubOnly(context);
            ControllerPinManager.enterSubMode();
            await(() -> !tagged(activity, "profile_journal").isEnabled());
            capture(activity, "contract-sub-journal-unavailable", "person_contract_identity");
            onMain(() -> assertFalse(hasText(activity.findViewById(R.id.role_page_body), "A good day to slow down.")));
        }
        assertTrue(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.DOM_ONLY));
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home())) {
            onView(androidx.test.espresso.matcher.ViewMatchers.withHint(R.string.controller_pin_label))
                    .check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist());
            MainActivity activity = resumed(MainActivity.class);
            onMain(() -> {
                assertTrue(DeviceRolePreferences.isDomWorkspace(activity));
                assertNull(tagged(activity, "home_dom_unlock"));
            });
        }
    }

    private AutoCloseable localDomFixture() {
        RelationshipUi.Snapshot snapshot = new RelationshipUi.Snapshot(true, "overview-local-fixture",
                List.of(new RelationshipUi.Participant("overview-sub", RelationshipUi.Role.SUB, ProfileStore.load(context, false))),
                Collections.emptyList(), new RelationshipUi.Edge("overview-relationship", "overview-generation",
                        "overview-dom", "overview-sub", RelationshipUi.Delivery.LOCAL, "ACTIVE", 1, PersonId.LOCAL,
                        RelationshipUi.Availability.AVAILABLE, PersonSnapshot.Freshness.CURRENT), Collections.emptyList());
        return fixedRelationshipFixture(snapshot);
    }

    private AutoCloseable domRosterFixture() {
        List<RelationshipUi.Edge> edges = new ArrayList<>();
        for (PersonSnapshot person : people.get()) {
            long order = person.additionOrder;
            edges.add(new RelationshipUi.Edge("overview-remote-" + order, "overview-generation-" + order,
                    "overview-dom", "overview-sub-" + order, RelationshipUi.Delivery.PEER, "ACTIVE",
                    order, person.id, RelationshipUi.Availability.AVAILABLE, PersonSnapshot.Freshness.CURRENT));
        }
        return fixedRelationshipFixture(new RelationshipUi.Snapshot(true, "overview-dom-fixture",
                List.of(new RelationshipUi.Participant("overview-dom", RelationshipUi.Role.DOM,
                        ProfileStore.load(context, true))), edges, null, List.of()));
    }

    private AutoCloseable fixedRelationshipFixture(RelationshipUi.Snapshot snapshot) {
        RelationshipUi.Provider original = RelationshipUi.provider();
        RelationshipUi.install(new RelationshipUi.Provider() {
            public CompletableFuture<RelationshipUi.Snapshot> snapshot() { return CompletableFuture.completedFuture(snapshot); }
            public CompletableFuture<RelationshipUi.LocalReview> prepareLocal(String key, String dom, String sub, String revision) { throw new AssertionError("Overview fixture must not change relationships"); }
            public CompletableFuture<RelationshipUi.Operation> confirmLocal(String id, String digest) { throw new AssertionError("Overview fixture must not change relationships"); }
            public CompletableFuture<RelationshipUi.Operation> resume(String id) { throw new AssertionError("Overview fixture must not change relationships"); }
            public CompletableFuture<RelationshipUi.Operation> cancel(String id) { throw new AssertionError("Overview fixture must not change relationships"); }
        });
        return () -> RelationshipUi.install(original);
    }

    private PersonSnapshot project(PersonSnapshot local) {
        PersonSnapshot result = copy(local, syncOverride.get() == null ? local.sync : syncOverride.get(), usage.get());
        ProfileData profile = ownerOverride.get() == null ? local.contractDom : ownerOverride.get();
        return profile == null ? result : result.withContractDom(profile, local.contractDomId);
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void sharedFeatureAndHelpPagesRenderCompactCardsAndTheirExistingHeaderActions() throws Exception {
        for (Class<? extends Activity> type : List.of(com.subhub.app.settings.SettingsActivity.class,
                com.subhub.app.appmode.AppModeActivity.class, com.subhub.app.penance.PenanceActivity.class,
                com.subhub.app.atmosphere.AtmosphereActivity.class, com.subhub.app.help.HelpActivity.class)) {
            ControllerWorkspaceTestFixture.selectDom();
            try (ActivityScenario<? extends Activity> scenario = ActivityScenario.launch(type)) {
                Activity activity = resumed(type);
                await(() -> activity.findViewById(R.id.primary_header_title).isLaidOut()
                        && !activity.getWindow().getDecorView().isLayoutRequested());
                String label = "shared-page-" + type.getSimpleName();
                com.subhub.app.UiRefreshWitness.capture(activity, label);
                onMain(() -> {
                    TextView title = activity.findViewById(R.id.primary_header_title);
                    assertNotNull(title.getLayout());
                    for (int line = 0; line < title.getLayout().getLineCount(); line++)
                        assertEquals(0, title.getLayout().getEllipsisCount(line));
                    if (type == com.subhub.app.help.HelpActivity.class)
                        assertTrue(activity.findViewById(R.id.button_back).isShown());
                    else assertTrue(activity.findViewById(R.id.primary_header_settings).isShown());
                });
            }
        }
    }
    private static PersonSnapshot copy(PersonSnapshot p, PersonSnapshot.SyncState sync, List<PersonSnapshot.Allowance> allowances) {
        PersonSnapshot result = new PersonSnapshot(p.id, p.name, p.device, p.contractName, p.serviceLabel, p.connection,
                p.freshness, p.lastSyncedAt, p.capabilities, p.sections, allowances, p.currency, p.protectedSeconds,
                p.activityEvents, p.tributeCents, p.sessions, p.serviceActive, sync, p.sessionIdentity, p.additionOrder)
                .withProfile(p.profile, p.featureConsent);
        return p.contractDom == null ? result : result.withContractDom(p.contractDom, p.contractDomId);
    }
    private PersonSnapshot remote(char key, String name, String gender, int age, long order) {
        PersonId id = new PersonId("remote_" + String.valueOf(key).repeat(64) + "_overview");
        return new PersonSnapshot(id, name, "Pixel 8 Pro", "Current configuration", "Session active",
                PersonSnapshot.Connection.CONNECTED, PersonSnapshot.Freshness.CURRENT, System.currentTimeMillis(),
                EnumSet.of(PersonSnapshot.Capability.VIEW_CONTRACT, PersonSnapshot.Capability.VIEW_STATS),
                List.of(), List.of(), "EUR", 45_600, 48, 0, 3, true,
                new PersonSnapshot.SyncState(PersonSnapshot.Freshness.CURRENT, PersonSnapshot.Freshness.CURRENT,
                        PersonSnapshot.Freshness.CURRENT, "", ""), "session", order)
                .withProfile(new ProfileData(name, "", "", gender, age), Collections.emptyMap());
    }
    private List<ActivityEntry> events(int limit) {
        long now = System.currentTimeMillis() - 180_000L;
        List<ActivityEntry> values = List.of(new ActivityEntry("overview-fact-0", people.get().get(0).id, "Milo", "Pixel 8 Pro",
                new ActivityEvent("overview-0", ActivityEvent.Kind.APP_OPENED, now, "com.android.chrome", 0, "", "", 0), now, false, "Chrome"),
                new ActivityEntry("overview-fact-1", people.get().get(0).id, "Milo", "Pixel 8 Pro",
                        new ActivityEvent("overview-1", ActivityEvent.Kind.APP_LIMIT_REACHED, now - 240_000L, "com.android.vending", 0, "", "", 20), now, false, "Play Store"));
        return values.subList(0, Math.min(limit, values.size()));
    }
    private String entry(boolean dom, String text, boolean share, long ago) throws Exception {
        return entry(dom, "", text, share, ago);
    }
    private String entry(boolean dom, String title, String text, boolean share, long ago) throws Exception {
        if (dom) ControllerWorkspaceTestFixture.selectDom(); else ControllerPinManager.enterSubMode();
        String id = UUID.randomUUID().toString().replace("-", ""); journalFixtures.put(id, dom); writeLedger();
        long now = System.currentTimeMillis() - ago;
        journal.save(dom, new JournalEntry(id, now, now, title, text, null, List.of()), share, share); return id;
    }
    private File ledger() { return new File(context.getCacheDir(), "overview-reference-journal-fixtures.json"); }
    private void writeLedger() throws Exception { Files.write(ledger().toPath(), new org.json.JSONObject(journalFixtures).toString().getBytes(StandardCharsets.UTF_8)); }
    private void recoverJournalFixtures() throws Exception {
        if (!ledger().isFile()) return;
        org.json.JSONObject saved = new org.json.JSONObject(new String(Files.readAllBytes(ledger().toPath()), StandardCharsets.UTF_8));
        java.util.Iterator<String> ids = saved.keys();
        while (ids.hasNext()) { String id = ids.next(); assertTrue(id.matches("[0-9a-f]{32}")); journalFixtures.put(id, saved.getBoolean(id)); }
        deleteJournalFixtures();
    }
    private void deleteJournalFixtures() throws Exception {
        if (journal == null) return;
        assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(context, "2468"));
        assertTrue(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.BOTH));
        for (String id : new ArrayList<>(journalFixtures.keySet())) {
            boolean dom = journalFixtures.get(id);
            if (dom) ControllerWorkspaceTestFixture.selectDom(); else ControllerPinManager.enterSubMode();
            journal.delete(dom, id); journalFixtures.remove(id); writeLedger();
        }
        Files.deleteIfExists(ledger().toPath());
    }
    private String avatar() throws java.io.IOException {
        Bitmap image = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888); image.eraseColor(Color.rgb(118, 80, 153));
        android.graphics.Canvas canvas = new android.graphics.Canvas(image);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG); paint.setColor(Color.WHITE); paint.setTextSize(96);
        paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD); paint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText("N", 96, 96 - (paint.ascent() + paint.descent()) / 2, paint);
        try { return ProfileImages.encode(image); } finally { image.recycle(); }
    }
    private Intent home() { return new Intent(context, MainActivity.class).setAction(Intent.ACTION_MAIN)
            .putExtra(MainActivity.EXTRA_SUPPRESS_PERMISSION_READINESS, true); }
    private static void tap(String tag) { onView(withTagValue(is(tag))).perform(NativeUiActions.revealAboveNavigation(), click()); }
    private static void assertSessionActionsFit(MainActivity a, ViewGroup sessionCard) {
        LinearLayout footer = sessionCard.findViewWithTag("overview_session_actions");
        TextView review = a.findViewById(R.id.sub_wallet_pay), pause = a.findViewById(R.id.sub_wallet_pause);
        assertSame(sessionCard, footer.getParent());
        assertSame(footer, review.getParent());
        assertSame(footer, pause.getParent());
        int reviewVisibility = review.getVisibility(), pauseVisibility = pause.getVisibility();
        CharSequence quote = pause.getText();
        try {
            review.setVisibility(View.VISIBLE);
            pause.setVisibility(View.VISIBLE);
            pause.setText(a.getString(R.string.paid_pause_buy,
                    a.getResources().getQuantityString(R.plurals.paid_pause_hours, 24, 24),
                    com.subhub.app.penance.WalletCurrency.formatCompactQuote("EUR", 10000)));
            assertEquals("Pause 24 hours for 100€", pause.getText().toString());
            int wide = View.MeasureSpec.makeMeasureSpec(PersonUi.dp(a, 370), View.MeasureSpec.EXACTLY);
            int narrow = View.MeasureSpec.makeMeasureSpec(PersonUi.dp(a, 240), View.MeasureSpec.EXACTLY);
            int height = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
            footer.measure(wide, height);
            boolean normalFont = a.getResources().getConfiguration().fontScale < 1.3f;
            assertEquals(normalFont ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL, footer.getOrientation());
            if (normalFont) {
                assertEquals(review.getMeasuredWidth(), pause.getMeasuredWidth(), 1);
                assertEquals(review.getMeasuredHeight(), pause.getMeasuredHeight());
            }
            footer.measure(narrow, height);
            assertEquals(LinearLayout.VERTICAL, footer.getOrientation());
            assertEquals(review.getMeasuredWidth(), pause.getMeasuredWidth());
        } finally {
            pause.setText(quote);
            review.setVisibility(reviewVisibility);
            pause.setVisibility(pauseVisibility);
            footer.requestLayout();
        }
    }

    private static void assertHomeHeaderAlignment(View reference, View card) {
        android.graphics.Rect title = homeHeaderBounds(card, "home_card_title");
        android.graphics.Rect referenceTitle = homeHeaderBounds(reference, "home_card_title");
        // Account for pixel rounding when centering rows with odd heights.
        assertTrue("Title top matches Journal", Math.abs(title.top - referenceTitle.top) <= 1);
        assertEquals("Underline top matches Journal",
                homeHeaderBounds(reference, "home_card_underline").top,
                homeHeaderBounds(card, "home_card_underline").top);
    }

    private static android.graphics.Rect homeHeaderBounds(View card, String tag) {
        View element = card.findViewWithTag(tag);
        android.graphics.Rect bounds = new android.graphics.Rect(0, 0, element.getWidth(), element.getHeight());
        ((ViewGroup) card).offsetDescendantRectToMyCoords(element, bounds);
        return bounds;
    }

    private static void assertHomeHeader(View card, int title) {
        assertNotNull(card);
        ViewGroup header = card.findViewWithTag("home_card_header");
        assertNotNull(header);
        TextView label = header.findViewWithTag("home_card_title");
        assertEquals(card.getContext().getString(title), label.getText().toString());
        View line = header.findViewWithTag("home_card_underline");
        assertNotNull(line);
        assertEquals(card.getContext().getColor(R.color.outline_subtle),
                ((android.graphics.drawable.ColorDrawable) line.getBackground()).getColor());
        assertEquals(header.getWidth(), line.getWidth());
        assertEquals(PersonUi.dp(card.getContext(), 1), line.getHeight());
    }

    private static void assertHomeJournalHeader(View card, int sharing) {
        assertHomeHeader(card, R.string.overview_your_journal);
        View header = card.findViewWithTag("home_card_header");
        TextView action = header.findViewWithTag("overview_open_journal");
        TextView status = card.findViewWithTag("overview_journal_sharing");
        assertEquals(card.getContext().getString(R.string.overview_open_journal), action.getText().toString());
        assertEquals(card.getContext().getColor(R.color.text_secondary), action.getCurrentTextColor());
        assertTrue(action.isClickable());
        String expectedLabel = card.getContext().getString(sharing);
        assertEquals(expectedLabel, status.getContentDescription().toString());
        String expectedArrow = status.getPaint().hasGlyph("\u2937") ? "\u2937" : "\u21b3";
        assertEquals(expectedArrow + " " + expectedLabel, status.getText().toString());
        android.graphics.Rect title = homeHeaderBounds(card, "home_card_title");
        android.graphics.Rect actionBounds = homeHeaderBounds(card, "overview_open_journal");
        android.graphics.Rect statusBounds = homeHeaderBounds(card, "overview_journal_sharing");
        android.graphics.Rect preview = homeHeaderBounds(card, "overview_journal_preview");
        assertEquals(header.getRight(), actionBounds.right);
        if (card.getResources().getConfiguration().fontScale < 1.3f) {
            assertTrue(actionBounds.top < title.bottom);
            assertTrue(title.right < actionBounds.left);
        } else {
            assertTrue(actionBounds.height() >= PersonUi.dp(card.getContext(), 48));
        }
        assertEquals(preview.left, statusBounds.left);
        assertTrue(title.bottom <= preview.top && preview.bottom <= statusBounds.top);
        for (TextView text : new TextView[]{action, status}) {
            android.text.Layout layout = text.getLayout();
            int width = text.getWidth() - text.getCompoundPaddingLeft() - text.getCompoundPaddingRight();
            assertEquals(text.length(), layout.getLineEnd(layout.getLineCount() - 1));
            for (int line = 0; line < layout.getLineCount(); line++) {
                assertEquals(0, layout.getEllipsisCount(line));
                assertTrue(layout.getLineMax(line) <= width);
            }
        }
    }

    private static View tagged(Activity activity, String tag) { return activity.getWindow().getDecorView().findViewWithTag(tag); }
    private static boolean hasText(View view, String text) {
        if (view == null || view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof TextView && ((TextView) view).getText().toString().contains(text)) return true;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) if (hasText(((ViewGroup) view).getChildAt(i), text)) return true;
        return false;
    }
    private static boolean hasType(View view, Class<?> type) {
        if (view.getVisibility() != View.VISIBLE) return false;
        if (type.isInstance(view)) return true;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) if (hasType(((ViewGroup) view).getChildAt(i), type)) return true;
        return false;
    }
    private static void assertReadOnly(View root) { assertFalse(hasType(root, EditText.class)); assertFalse(hasType(root, android.widget.CompoundButton.class)); }
    private static void assertRecentBadges(Activity activity) {
        onMain(() -> {
            ViewGroup badges = (ViewGroup) tagged(activity, "achievement_recent_badges");
            assertNotNull(badges); assertEquals(3, badges.getChildCount());
            TextView next = ((ViewGroup) badges.getParent()).findViewWithTag("achievement_next");
            assertNotNull(next); assertTrue(next.getText().length() > 0);
            com.subhub.app.stats.AchievementManager manager = com.subhub.app.stats.AchievementManager.forWorkspace(activity);
            java.util.List<com.subhub.app.stats.AchievementManager.Achievement> earnedBadges = new ArrayList<>();
            for (com.subhub.app.stats.AchievementManager.Achievement badge : manager.all())
                if (manager.isUnlocked(badge.getId())) earnedBadges.add(badge);
            earnedBadges.sort(java.util.Comparator.comparingLong(
                    (com.subhub.app.stats.AchievementManager.Achievement badge) -> manager.getUnlockedAt(badge.getId())).reversed());
            long previous = Long.MAX_VALUE;
            for (int index = 0; index < badges.getChildCount(); index++) {
                View badge = ((ViewGroup) badges.getChildAt(index)).getChildAt(0);
                String id = badge.getTag().toString().substring("achievement_recent:".length());
                assertTrue(manager.isUnlocked(id));
                TextView title = ((ViewGroup) badges.getChildAt(index)).findViewWithTag("achievement_recent_title:" + id);
                assertNotNull(title);
                assertEquals(activity.getString(earnedBadges.get(index).getName()), title.getText().toString());
                assertEquals(earnedBadges.get(index).getId(), id);
                long earned = manager.getUnlockedAt(id); assertTrue(earned <= previous); previous = earned;
            }
        });
    }
    private static void assertTimeServedCanvasFits(ServiceElapsedView elapsed) {
        try {
            java.lang.reflect.Field paint = ServiceElapsedView.class.getDeclaredField("text");
            java.lang.reflect.Field label = ServiceElapsedView.class.getDeclaredField("overviewLabel");
            java.lang.reflect.Field captionPaint = ServiceElapsedView.class.getDeclaredField("caption");
            paint.setAccessible(true); label.setAccessible(true); captionPaint.setAccessible(true);
            Paint text = (Paint) paint.get(elapsed);
            Paint caption = (Paint) captionPaint.get(elapsed);
            String captionText = elapsed.getContext().getString(R.string.overview_time_served);
            float scale = text.getTextSize() / android.util.TypedValue.applyDimension(
                    android.util.TypedValue.COMPLEX_UNIT_SP, 32, elapsed.getResources().getDisplayMetrics());
            float gap = 8 * elapsed.getResources().getDisplayMetrics().density * scale;
            assertTrue(text.measureText((String) label.get(elapsed)) + gap + caption.measureText(captionText)
                    <= elapsed.getWidth() + 1f);
            assertTrue(Math.max(text.descent(), caption.descent()) - Math.min(text.ascent(), caption.ascent())
                    <= elapsed.getHeight() + 1f);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    /** Bind the scrolled target and a content-layer draw witness to the actual screenshot. */
    private static void captureVisible(Activity activity, String label, String targetTag) throws Exception {
        String run = InstrumentationRegistry.getArguments().getString("evidence_run");
        File folder = new File(activity.getFilesDir(), "ui-v3/" + run);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        android.graphics.drawable.ColorDrawable marker = new android.graphics.drawable.ColorDrawable();
        AtomicReference<View> target = new AtomicReference<>();
        AtomicReference<android.graphics.Rect> screen = new AtomicReference<>();
        AtomicReference<android.widget.ScrollView> scrolling = new AtomicReference<>();
        AtomicInteger requested = new AtomicInteger(), observedScroll = new AtomicInteger();
        int drawIdentity = (int) (SystemClock.uptimeMillis() & 0x7fffffff);
        int color = Color.rgb(40 + drawIdentity % 160, 48 + drawIdentity / 7 % 160, 56 + drawIdentity / 11 % 160);
        marker.setColor(color);
        Bitmap pixels = null;
        org.json.JSONObject witness = new org.json.JSONObject().put("target", targetTag).put("drawIdentity", drawIdentity).put("expectedArgb", color);
        long deadline = SystemClock.uptimeMillis() + 10_000L;
        boolean composed = false;
        try {
            do {
                onView(withTagValue(is(targetTag))).perform(NativeUiActions.revealAboveNavigation());
                com.subhub.app.UiRefreshWitness.frame(activity);
                onMain(() -> {
                    View view = tagged(activity, targetTag); target.set(view);
                    android.widget.ScrollView scroll = com.subhub.app.UiRefreshWitness.scroll(view); scrolling.set(scroll);
                    android.graphics.Rect rect = new android.graphics.Rect(); view.getGlobalVisibleRect(rect);
                    int[] location = new int[2]; view.getLocationOnScreen(location);
                    assertEquals(view.getHeight(), rect.height());
                    assertEquals(view.getWidth(), rect.width());
                    android.graphics.Rect nav = new android.graphics.Rect();
                    activity.findViewById(R.id.bottom_navigation).getGlobalVisibleRect(nav);
                    assertTrue(rect.bottom <= nav.top);
                    int size = Math.max(6, PersonUi.dp(activity, 6));
                    int x = view.getWidth() - size - PersonUi.dp(activity, 3), y = view.getHeight() / 2 - size / 2;
                    marker.setBounds(x, y, x + size, y + size);
                    screen.set(new android.graphics.Rect(location[0] + x, location[1] + y, location[0] + x + size, location[1] + y + size));
                    requested.set(scroll.getScrollY()); view.getOverlay().add(marker); view.invalidate();
                });
                com.subhub.app.UiRefreshWitness.frame(activity);
                if (pixels != null) pixels.recycle();
                pixels = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot(); assertNotNull(pixels);
                android.graphics.Rect rect = screen.get(); int observed = pixels.getPixel(rect.centerX(), rect.centerY());
                onMain(() -> observedScroll.set(scrolling.get().getScrollY()));
                composed = observed == color && observedScroll.get() == requested.get();
                witness.put("screenBounds", rect.flattenToString()).put("scrollY", requested.get()).put("observedScrollY", observedScroll.get())
                        .put("observedArgb", observed).put("composed", composed);
                File first = new File(folder, label + "-first-frame.png");
                if (composed || !first.exists()) try (java.io.FileOutputStream output = new java.io.FileOutputStream(
                        composed ? new File(folder, label + ".png") : first)) { assertTrue(pixels.compress(Bitmap.CompressFormat.PNG, 100, output)); }
                onMain(() -> target.get().getOverlay().remove(marker));
            } while (!composed && SystemClock.uptimeMillis() < deadline);
            Files.write(new File(folder, label + ".composition.json").toPath(), witness.toString(2).getBytes(StandardCharsets.UTF_8));
            assertTrue("Current target must appear in composed pixels: " + witness, composed);
        } finally {
            if (target.get() != null) onMain(() -> target.get().getOverlay().remove(marker));
            if (pixels != null) pixels.recycle();
        }
    }

    private static void capture(Activity activity, String label, String target) throws Exception {
        if (activity instanceof MainActivity) {
            AtomicReference<Boolean> notice = new AtomicReference<>(false);
            onMain(() -> notice.set(activity.findViewById(R.id.global_notice_host).isShown()));
            if (notice.get()) {
                Context context = activity.getApplicationContext();
                String services = android.provider.Settings.Secure.getString(context.getContentResolver(), "enabled_accessibility_services");
                String accessibility = android.provider.Settings.Secure.getString(context.getContentResolver(), "accessibility_enabled");
                int notifications = context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS);
                onView(withId(R.id.global_notice_dismiss)).perform(NativeUiActions.revealAboveNavigation(), click());
                await(() -> !activity.findViewById(R.id.global_notice_host).isShown());
                assertEquals(services, android.provider.Settings.Secure.getString(context.getContentResolver(), "enabled_accessibility_services"));
                assertEquals(accessibility, android.provider.Settings.Secure.getString(context.getContentResolver(), "accessibility_enabled"));
                assertEquals(notifications, context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS));
            }
        }
        ProfileStatsActivityAndroidTest.captureNativeProfile(activity, label, target);
    }
    private static void onMain(Runnable action) { InstrumentationRegistry.getInstrumentation().runOnMainSync(action); }
    private static void await(BooleanSupplier ready) {
        long until = SystemClock.uptimeMillis() + 10_000L;
        while (SystemClock.uptimeMillis() < until) { AtomicReference<Boolean> value = new AtomicReference<>(false); onMain(() -> value.set(ready.getAsBoolean())); if (value.get()) return; SystemClock.sleep(30); }
        fail("Overview native state did not settle");
    }
    private static <T extends Activity> T resumed(Class<T> type) {
        AtomicReference<T> result = new AtomicReference<>();
        await(() -> {
            for (Activity activity : ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED))
                if (type.isInstance(activity) && activity.hasWindowFocus()) result.set(type.cast(activity));
            return result.get() != null;
        }); return result.get();
    }
}
