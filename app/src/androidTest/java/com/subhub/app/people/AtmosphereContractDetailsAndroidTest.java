package com.subhub.app.people;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.*;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.NativeUiActions;
import com.subhub.app.R;
import com.subhub.app.UiAutomationStateRule;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.AppTimerManager;
import com.subhub.app.configuration.ConfigurationSchema;
import com.subhub.app.onboarding.OnboardingState;
import com.subhub.app.penance.PaidPauseManager;
import com.subhub.app.penance.PenanceManager;
import com.subhub.app.popup.PopupStormSettings;
import com.subhub.app.remote.RemoteExtraTimeUiFixture;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemotePersonRepository;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.KeyholderPresentationAndroidTest;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import com.subhub.app.subliminal.SubliminalSettingsRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

public final class AtmosphereContractDetailsAndroidTest {
    @Rule public final KeyholderPresentationAndroidTest.IntegrationFixture integration =
            new KeyholderPresentationAndroidTest.IntegrationFixture();
    @Rule public final UiAutomationStateRule automation = new UiAutomationStateRule();
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private Map<String, ?> originalConsent;
    private Map<String, ?> originalGag;
    private SharedPreferences preferences;

    @Before public void prepare() {
        originalConsent = new LinkedHashMap<>(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).getAll());
        SharedPreferences gag = context.getSharedPreferences("atmosphere_gag", 0);
        originalGag = new LinkedHashMap<>(gag.getAll());
        assertTrue(gag.edit().putBoolean("enabled", true).commit());
        assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit()
                .putBoolean("subliminal", true).putBoolean("popup", true).commit());
        preferences = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        assertTrue(preferences.edit()
                .putBoolean(FeatureModuleManager.KEY_SUBLIMINAL_ENABLED, true)
                .putStringSet(SubliminalSettingsRepository.KEY_PACKS, Set.of("obedience", "focus", "custom"))
                .putString(SubliminalSettingsRepository.KEY_PRESET, "strict")
                .putBoolean(SubliminalSettingsRepository.KEY_ADVANCED, false)
                .putString(SubliminalSettingsRepository.KEY_CUSTOM, "Private fixture phrase never shown")
                .putBoolean(PopupStormSettings.K_ENABLED, true)
                .putString(PopupStormSettings.K_POSITION_MODE, "center")
                .putString(PopupStormSettings.K_DETECTION_MODE, "avoid")
                .putBoolean(PopupStormSettings.K_BURST_ENABLED, true)
                .putBoolean(PopupStormSettings.K_BOUNCING, true)
                .putBoolean(PopupStormSettings.K_RANDOM_ROT, false)
                .putInt(PopupStormSettings.K_DENIAL_CHANCE, 40)
                .putString(PopupStormSettings.K_DENIAL_STYLE, "blur").commit());
    }

    @After public void restore() {
        SharedPreferenceTestRestore.restore(context.getSharedPreferences(SubFeaturePolicy.STORE, 0), originalConsent);
        SharedPreferenceTestRestore.restore(context.getSharedPreferences("atmosphere_gag", 0), originalGag);
    }

    @Test public void localSummaryListsSelectedCategoriesAndQualitativePopupDetails() {
        String details = AtmosphereContractDetails.local(context).details;
        assertEquals(expected(), details);
        assertEquals(details, new LocalContractDetails(context).forSection("atmosphere"));
        assertFalse(details.matches("(?s).*\\d.*"));
        assertFalse(details.contains("Private fixture"));
        assertFalse(details.contains("spawn"));
        assertTrue(AtmosphereContractDetails.local(context).summary.endsWith("\nGagging Unknown"));
    }

    @Test public void disabledEmptyAndCustomSettingsRemainExplicitWithoutInventedSelections() {
        assertTrue(preferences.edit().putBoolean(FeatureModuleManager.KEY_SUBLIMINAL_ENABLED, false)
                .putStringSet(SubliminalSettingsRepository.KEY_PACKS, Set.of())
                .putBoolean(SubliminalSettingsRepository.KEY_ADVANCED, true)
                .putBoolean(PopupStormSettings.K_ENABLED, false).commit());
        String details = AtmosphereContractDetails.local(context).details;
        assertTrue(details.startsWith("Whispers\nOff\nCategories: None Selected\nIntensity: Custom"));
        assertTrue(details.contains("Popup Storm\nOff"));
        assertFalse(details.contains("Strict"));
        assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit()
                .putBoolean("subliminal", false).putBoolean("popup", false).commit());
        assertTrue(AtmosphereContractDetails.local(context).summary.contains("Whispers Disabled by Sub"));
        assertTrue(AtmosphereContractDetails.local(context).summary.contains("Popup Storm Disabled by Sub"));
    }

    @Test public void remoteSummaryMatchesLocalButReadsOnlyItsSuppliedSnapshot() throws Exception {
        JSONObject sections = sections();
        assertTrue(preferences.edit().putStringSet(SubliminalSettingsRepository.KEY_PACKS, Set.of("beta"))
                .putString(PopupStormSettings.K_POSITION_MODE, "random").commit());
        assertEquals(expectedAtmosphere() + "\n\nGagging\nUnknown", AtmosphereContractDetails.remote(context, sections,
                Map.of("subliminal", true, "popup", true), PersonSnapshot.Freshness.CURRENT).details);
        sections.put("gag", com.subhub.app.remote.GagContractFields.defaults().put("enabled", true));
        AtmosphereContractDetails activeGag =
                AtmosphereContractDetails.remote(context, sections, Map.of(), PersonSnapshot.Freshness.CURRENT);
        assertTrue(activeGag.summary.endsWith("\nGagging On"));
        assertTrue(activeGag.details.endsWith("\n\nGagging\nOn"));
        sections.getJSONObject("subliminal").put(SubliminalSettingsRepository.KEY_PACKS, new JSONArray(List.of("findom")));
        assertTrue(AtmosphereContractDetails.remote(context, sections, Map.of(), PersonSnapshot.Freshness.UNKNOWN)
                .details.contains("Categories: Findom"));
    }

    @Test public void remoteConsentIsNeverInferredFromMissingOrStaleObservations() throws Exception {
        JSONObject sections = sections();
        AtmosphereContractDetails blocked = AtmosphereContractDetails.remote(context, sections,
                Map.of("subliminal", false, "popup", true), PersonSnapshot.Freshness.CURRENT);
        assertEquals("Whispers Disabled by Sub\nPopup Storm On\nGagging Unknown", blocked.summary);
        for (PersonSnapshot.Freshness freshness : PersonSnapshot.Freshness.values()) {
            AtmosphereContractDetails missing = AtmosphereContractDetails.remote(context, sections, Map.of(), freshness);
            assertEquals("Whispers Configured on\nPopup Storm Configured on\nGagging Unknown", missing.summary);
            assertTrue(missing.details.contains("Consent: Unknown"));
        }
        AtmosphereContractDetails stale = AtmosphereContractDetails.remote(context, sections,
                Map.of("subliminal", false, "popup", true), PersonSnapshot.Freshness.STALE);
        assertEquals("Whispers Configured on\nPopup Storm Configured on\nGagging Unknown", stale.summary);
        assertTrue(stale.details.contains("Consent: Last observed disabled by Sub"));
        assertTrue(stale.details.contains("Consent: Last observed allowed"));
    }

    @Test public void subContractExpandsWithExistingBoldStyleAndRestoresAfterRecreation() throws Exception {
        readyUi(false);
        try (ActivityScenario<ContractActivity> page = ActivityScenario.launch(ContractActivity.class)) {
            await(page, a -> tagged(a, "contract_details:atmosphere") != null);
            onView(withTagValue(is("contract_section:atmosphere"))).perform(NativeUiActions.revealAboveNavigation(), click());
            await(page, a -> detailsReady(tagged(a, "contract_details:atmosphere")));
            page.onActivity(a -> assertDetails(tagged(a, "contract_details:atmosphere")));
            page.recreate();
            await(page, a -> detailsReady(tagged(a, "contract_details:atmosphere")));
            page.onActivity(a -> assertDetails(tagged(a, "contract_details:atmosphere")));
            onView(withTagValue(is("contract_section:atmosphere"))).perform(NativeUiActions.revealAboveNavigation(), click());
            page.onActivity(a -> assertEquals(View.GONE, tagged(a, "contract_details:atmosphere").getVisibility()));
        }
    }

    @Test public void firstPopulatedSubContractFrameIncludesAllSavedSectionsAndPortrait() throws Exception {
        readyUi(false);
        Bitmap portrait = Bitmap.createBitmap(ProfileImages.EDGE, ProfileImages.EDGE, Bitmap.Config.ARGB_8888);
        String encoded;
        try { encoded = ProfileImages.encode(portrait); }
        finally { portrait.recycle(); }
        People.installLocalProjection(person -> person.withContractDom(
                new ProfileData("Cached Dom", "", encoded, "", 0), null));
        assertTrue(preferences.edit().putBoolean(AppModeManager.KEY_ALL_APPS, false)
                .putStringSet(AppModeManager.KEY_INCLUDED_PACKAGES, Set.of("com.android.settings")).commit());
        String appLabel = context.getPackageManager().getApplicationLabel(
                context.getPackageManager().getApplicationInfo("com.android.settings", 0)).toString();

        Application app = (Application) context.getApplicationContext();
        CompletableFuture<Boolean> firstFrame = new CompletableFuture<>();
        Application.ActivityLifecycleCallbacks observer = new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityStarted(Activity activity) {
                if (!(activity instanceof ContractActivity)) return;
                View body = activity.findViewById(R.id.role_page_body);
                body.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                    @Override public boolean onPreDraw() {
                        if (((ViewGroup) body).getChildCount() == 0) return true;
                        body.getViewTreeObserver().removeOnPreDrawListener(this);
                        try {
                            for (String key : List.of("censor", "limits", "wallet", "atmosphere"))
                                assertNotNull(key, tagged(activity, "contract_section:" + key));
                            assertEquals("Cached Dom", text(tagged(activity, "contract_dom_name")));
                            assertTrue(text(tagged(activity, "contract_censor_app_scope")).contains(appLabel));
                            assertTrue(text(tagged(activity, "contract_details:atmosphere")).contains("Placement: Center"));
                            ViewGroup avatar = (ViewGroup) tagged(activity, "contract_dom_avatar");
                            ImageView image = (ImageView) avatar.getChildAt(1);
                            assertEquals(View.VISIBLE, image.getVisibility());
                            assertNotNull(image.getDrawable());
                            firstFrame.complete(true);
                        } catch (RuntimeException | AssertionError failure) {
                            firstFrame.completeExceptionally(failure);
                        }
                        return true;
                    }
                });
            }
            @Override public void onActivityCreated(Activity activity, Bundle state) {}
            @Override public void onActivityResumed(Activity activity) {}
            @Override public void onActivityPaused(Activity activity) {}
            @Override public void onActivityStopped(Activity activity) {}
            @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
            @Override public void onActivityDestroyed(Activity activity) {}
        };
        app.registerActivityLifecycleCallbacks(observer);
        try (ActivityScenario<ContractActivity> page = ActivityScenario.launch(ContractActivity.class)) {
            assertTrue(firstFrame.get(10, TimeUnit.SECONDS));
            var firstBitmap = new java.util.concurrent.atomic.AtomicReference<Bitmap>();
            page.onActivity(activity -> firstBitmap.set(contractPortrait(activity)));

            People.installLocalProjection(person -> person.withContractDom(
                    new ProfileData("Renamed Dom", "", encoded, "", 0), null));
            page.onActivity(ContractActivity::refresh);
            await(page, activity -> "Renamed Dom".equals(text(tagged(activity, "contract_dom_name"))));
            page.onActivity(activity -> assertSame(firstBitmap.get(), contractPortrait(activity)));

            People.installLocalProjection(person -> person.withContractDom(ProfileData.empty("No portrait"), null));
            page.onActivity(ContractActivity::refresh);
            await(page, activity -> "No portrait".equals(text(tagged(activity, "contract_dom_name"))));
            page.onActivity(activity -> {
                ViewGroup avatar = (ViewGroup) tagged(activity, "contract_dom_avatar");
                assertNull(((ImageView) avatar.getChildAt(1)).getDrawable());
            });
        } finally {
            app.unregisterActivityLifecycleCallbacks(observer);
        }
    }

    private static Bitmap contractPortrait(Activity activity) {
        ViewGroup avatar = (ViewGroup) tagged(activity, "contract_dom_avatar");
        return ((android.graphics.drawable.BitmapDrawable) ((ImageView) avatar.getChildAt(1))
                .getDrawable()).getBitmap();
    }

    @Test public void subContractOmitsDisabledDetailsAndKeepsEnabledSiblings() throws Exception {
        readyUi(false);
        assertTrue(preferences.edit()
                .putBoolean(FeatureModuleManager.KEY_CENSOR_ENABLED, false)
                .putBoolean(AppTimerManager.KEY_PER_APP_ENABLED, false)
                .putBoolean(AppTimerManager.KEY_TOTAL_ENABLED, true)
                .putInt(AppTimerManager.KEY_TOTAL_MINUTES, 79)
                .putBoolean(AppModeManager.KEY_ALL_APPS, false)
                .putStringSet(AppModeManager.KEY_INCLUDED_PACKAGES, Set.of("com.android.settings"))
                .commit());
        assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit()
                .putBoolean("limits", true).putBoolean("wallet", false)
                .putBoolean("subliminal", false).commit());
        String savedAllowance = context.getString(R.string.arrangement_app_allowance,
                context.getPackageManager().getApplicationLabel(
                        context.getPackageManager().getApplicationInfo("com.android.settings", 0)),
                new AppTimerManager(context).allowanceMinutes("com.android.settings"));
        assertTrue(new LocalContractDetails(context).forSection("limits").contains(savedAllowance));
        try (ActivityScenario<ContractActivity> page = ActivityScenario.launch(ContractActivity.class)) {
            await(page, a -> tagged(a, "contract_section:wallet") != null);
            page.onActivity(a -> {
                assertDisabledSection(a, "censor");
                assertDisabledSection(a, "wallet");
                View limits = tagged(a, "contract_details:limits");
                assertNotNull(limits);
                String limitCopy = text(limits);
                assertTrue(limitCopy.contains(context.getString(R.string.arrangement_minutes, 79)));
                assertFalse(limitCopy.contains(savedAllowance));
            });
            onView(withTagValue(is("contract_section:atmosphere")))
                    .perform(NativeUiActions.revealAboveNavigation(), click());
            await(page, a -> detailsReady(tagged(a, "contract_details:atmosphere")));
            page.onActivity(a -> {
                String copy = text(tagged(a, "contract_details:atmosphere"));
                assertTrue(copy.contains("Whispers\nDisabled by Sub"));
                assertFalse(copy.contains("Categories:"));
                assertFalse(copy.contains("Intensity:"));
                assertTrue(copy.contains("Placement: Center"));
                assertTrue(copy.contains("Gagging\nUnknown"));
            });
        }
        assertTrue(preferences.edit().putBoolean(PopupStormSettings.K_ENABLED, false).commit());
        assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit()
                .putBoolean("limits", false).commit());
        try (ActivityScenario<ContractActivity> page = ActivityScenario.launch(ContractActivity.class)) {
            await(page, a -> tagged(a, "contract_section:atmosphere") != null);
            page.onActivity(a -> {
                assertDisabledSection(a, "limits");
                View atmosphere = tagged(a, "contract_section:atmosphere");
                assertFalse(atmosphere.isClickable());
                assertTrue(text(atmosphere).contains("Whispers Disabled by Sub"));
                assertTrue(text(atmosphere).contains("Popup Storm Off"));
                assertTrue(text(atmosphere).contains("Gagging Unknown"));
                assertNull(tagged(a, "contract_details:atmosphere"));
            });
        }
        try (RemoteExtraTimeUiFixture paired = RemoteExtraTimeUiFixture.setupSub(context)) {
            assertTrue(context.getSharedPreferences("subhub_onboarding", 0).edit()
                    .putBoolean("completed", true).commit());
            RemotePersonRepository projection = new RemotePersonRepository(context, RemoteFeature.get(context));
            People.installLocalProjection(projection::localProjection);
            PersonSnapshot managed = People.repository(context).load(PersonId.LOCAL);
            assertFalse(managed.can(PersonSnapshot.Capability.EDIT_CONTRACT));
            assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit()
                    .putBoolean("censor", false).putBoolean("limits", false).putBoolean("wallet", false).commit());
            try (ActivityScenario<ContractActivity> page = ActivityScenario.launch(ContractActivity.class)) {
                await(page, a -> tagged(a, "contract_section:wallet") != null);
                page.onActivity(a -> {
                    assertDisabledSection(a, "censor");
                    assertDisabledSection(a, "limits");
                    assertDisabledSection(a, "wallet");
                });
            }
        }
    }

    @Test public void subWalletKeepsPaidPauseOnlyAndHidesDetailsAfterLegacyDisable() throws Exception {
        readyUi(false);
        SharedPreferences wallet = context.getSharedPreferences(PenanceManager.PREFS_NAME, 0);
        Map<String, ?> savedWallet = new LinkedHashMap<>(wallet.getAll());
        try {
            assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit()
                    .putBoolean("wallet", true).commit());
            assertTrue(preferences.edit().putBoolean(FeatureModuleManager.KEY_WALLET_ENABLED, true).commit());
            assertTrue(wallet.edit().clear().putBoolean("enabled", true)
                    .putBoolean("rule_new_detection_enabled", false).putBoolean(PaidPauseManager.KEY_ENABLED, true)
                    .commit());
            try (ActivityScenario<ContractActivity> page = ActivityScenario.launch(ContractActivity.class)) {
                await(page, a -> tagged(a, "contract_section:wallet") != null);
                page.onActivity(a -> {
                    View header = tagged(a, "contract_section:wallet");
                    assertTrue(text(header).contains(context.getString(R.string.role_wallet_rule_count, 0)));
                    assertTrue(header.isClickable());
                    assertNotNull(tagged(a, "contract_details:wallet"));
                });
            }
            assertTrue(wallet.getBoolean(PenanceManager.KEY_RULE_PARTICIPATION_MIGRATED, false));
            assertTrue(wallet.getBoolean(PaidPauseManager.KEY_ENABLED, false));

            assertTrue(preferences.edit().putBoolean(FeatureModuleManager.KEY_WALLET_ENABLED, false).commit());
            assertTrue(wallet.edit().remove(PenanceManager.KEY_RULE_PARTICIPATION_MIGRATED).putBoolean("enabled", true)
                    .putBoolean(PaidPauseManager.KEY_ENABLED, true).commit());
            try (ActivityScenario<ContractActivity> page = ActivityScenario.launch(ContractActivity.class)) {
                await(page, a -> tagged(a, "contract_section:wallet") != null);
                page.onActivity(a -> assertDisabledSection(a, "wallet"));
            }
            assertTrue(wallet.getBoolean(PenanceManager.KEY_RULE_PARTICIPATION_MIGRATED, false));
            assertFalse(wallet.getBoolean(PaidPauseManager.KEY_ENABLED, true));
            assertFalse(new LocalContractDetails(context).forSection("wallet").isEmpty());
        } finally {
            SharedPreferenceTestRestore.restore(wallet, savedWallet);
        }
    }

    private void assertDisabledSection(ContractActivity activity, String feature) {
        View header = tagged(activity, "contract_section:" + feature);
        assertNotNull(header);
        assertTrue(text(header).contains(context.getString(R.string.role_disabled)));
        assertFalse(header.isClickable());
        assertNull(tagged(activity, "contract_details:" + feature));
    }

    @Test public void domContractShowsDetailsWhileKeepingItsExistingEditRoute() throws Exception {
        readyUi(true);
        assertTrue(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit()
                .putBoolean("limits", true).commit());
        assertTrue(preferences.edit()
                .putBoolean(AppModeManager.KEY_ALL_APPS, false)
                .putStringSet(AppModeManager.KEY_INCLUDED_PACKAGES, Set.of("com.android.settings"))
                .putBoolean(AppTimerManager.KEY_PER_APP_ENABLED, true)
                .putBoolean(AppTimerManager.KEY_TOTAL_ENABLED, true).commit());
        PersonRepository repository = People.repository(context);
        PersonSnapshot full = repository.load(PersonId.LOCAL);
        assertEquals(2, full.allowances.size());
        PersonSnapshot profile = repository.loadForPage(PersonId.LOCAL, false);
        assertEquals(full.capabilities, profile.capabilities);
        assertTrue(profile.sections.isEmpty());
        assertTrue(profile.allowances.isEmpty());
        PersonSnapshot contract = repository.loadForPage(PersonId.LOCAL, true);
        assertTrue(contract.allowances.isEmpty());
        assertEquals(PersonPresentation.contract(full), PersonPresentation.contract(contract));

        Intent intent = new Intent(context, PersonActivity.class).putExtra(PersonRoutes.EXTRA_PERSON_ID, PersonId.LOCAL.value())
                .putExtra("person_section", "contracts");
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(intent)) {
            await(page, a -> tagged(a, "person_section:atmosphere") != null);
            page.onActivity(a -> {
                View header = tagged(a, "person_section:atmosphere");
                assertTrue(header.isClickable());
                assertTrue(text((View) header.getParent()).contains(expected()));
            });
            page.recreate();
            await(page, a -> tagged(a, "person_section:atmosphere") != null);
            page.onActivity(a -> assertTrue(text(tagged(a, "person_contract_features")).contains(expected())));
        }
    }

    @Test public void pairedContractEditsPopupInlineAndHonorsTargetConsent() throws Exception {
        readyUi(true);
        try (RemoteExtraTimeUiFixture paired = RemoteExtraTimeUiFixture.setupSub(context)) {
            paired.switchDom();
            paired.seedAtmosphereContract();
            Intent intent = new Intent(context, PersonActivity.class)
                    .putExtra(PersonRoutes.EXTRA_PERSON_ID, paired.subPerson.value())
                    .putExtra("person_section", "contracts");
            Intent atmosphereRoute;
            try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(intent)) {
                await(page, a -> tagged(a, "person_section:atmosphere") != null);
                page.onActivity(a -> {
                    View editor = tagged(a, "person_section:atmosphere");
                    View summary = tagged(a, "person_allowed_features");
                    assertTrue(editor.isClickable());
                    assertNotNull(summary);
                    assertNull(tagged(a, "atmosphere_panel:subliminal"));
                    ViewGroup body = a.findViewById(R.id.role_page_body);
                    assertTrue(body.indexOfChild((View) editor.getParent().getParent())
                            < body.indexOfChild((View) summary.getParent()));
                });
                android.app.Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
                Class<com.subhub.app.atmosphere.AtmosphereActivity> destination =
                        com.subhub.app.atmosphere.AtmosphereActivity.class;
                android.app.Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(
                        destination.getName(), null, false);
                try {
                    onView(withTagValue(is("person_section:atmosphere")))
                            .perform(NativeUiActions.revealAboveNavigation(), click());
                    Activity opened = instrumentation.waitForMonitorWithTimeout(monitor, 5000);
                    assertNotNull(opened);
                    atmosphereRoute = new Intent(opened.getIntent());
                    instrumentation.runOnMainSync(opened::finish);
                    instrumentation.waitForIdleSync();
                } finally {
                    instrumentation.removeMonitor(monitor);
                }
            }
            try (ActivityScenario<com.subhub.app.atmosphere.AtmosphereActivity> page =
                         ActivityScenario.launch(atmosphereRoute)) {
                page.onActivity(a -> {
                    View whispers = tagged(a, "atmosphere_panel:subliminal");
                    assertEquals(View.VISIBLE, whispers.getVisibility());
                    assertEquals(context.getString(R.string.sub_feature_disabled), text(whispers));
                    assertNull(a.findViewById(R.id.switch_whispers));
                    assertEquals(View.GONE, tagged(a, "atmosphere_panel:popup").getVisibility());
                });
                onView(withTagValue(is("atmosphere_header:popup")))
                        .perform(NativeUiActions.revealAboveNavigation(), click());
                page.onActivity(a -> {
                    assertEquals(View.GONE, tagged(a, "atmosphere_panel:subliminal").getVisibility());
                    assertEquals(View.VISIBLE, tagged(a, "atmosphere_panel:popup").getVisibility());
                    com.subhub.app.util.StateToggle popup = a.findViewById(R.id.switch_popup_storm);
                    assertTrue(popup.isChecked());
                    assertTrue(popup.isEnabled());
                    assertEquals(View.VISIBLE, a.findViewById(R.id.dynamic_settings).getVisibility());
                    assertEquals(View.GONE, a.findViewById(R.id.button_advanced_details).getVisibility());
                    assertEquals(View.GONE, a.findViewById(R.id.button_preview).getVisibility());
                });
                onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.switch_popup_storm))
                        .perform(NativeUiActions.revealAboveNavigation(), click());
                page.recreate();
                await(page, a -> tagged(a, "atmosphere_panel:popup") != null);
                page.onActivity(a -> {
                    assertEquals(View.VISIBLE, tagged(a, "atmosphere_panel:popup").getVisibility());
                    assertEquals(View.GONE, tagged(a, "atmosphere_panel:subliminal").getVisibility());
                    com.subhub.app.util.StateToggle popup = a.findViewById(R.id.switch_popup_storm);
                    assertFalse(popup.isChecked());
                    assertTrue(preferences.getBoolean(PopupStormSettings.K_ENABLED, false));
                });
            }
        }
    }

    @Test public void unknownContractHidesDetailsWhileStaleContractKeepsLabeledSavedValues() throws Exception {
        for (boolean dom : new boolean[]{false, true}) {
            for (PersonSnapshot.Freshness freshness : List.of(PersonSnapshot.Freshness.STALE, PersonSnapshot.Freshness.UNKNOWN)) {
                readyUi(dom);
                List<PersonSnapshot.Section> savedSections = People.repository(context).load(PersonId.LOCAL).sections;
                People.installLocalProjection(p -> new PersonSnapshot(p.id, p.name, p.device, p.contractName,
                        p.serviceLabel, p.connection, p.freshness, p.lastSyncedAt, p.capabilities, savedSections,
                        p.allowances, p.currency, p.protectedSeconds, p.activityEvents, p.tributeCents, p.sessions,
                        p.serviceActive, new PersonSnapshot.SyncState(freshness, p.sync.stats, p.sync.runtime, "", ""))
                        .withContractDom(ProfileData.empty("Dom"), null));
                Intent intent = new Intent(context, dom ? PersonActivity.class : ContractActivity.class)
                        .putExtra(PersonRoutes.EXTRA_PERSON_ID, PersonId.LOCAL.value()).putExtra("person_section", "contracts");
                try (ActivityScenario<android.app.Activity> page = ActivityScenario.launch(intent)) {
                    String headerTag = dom ? "person_section:atmosphere" : "contract_section:atmosphere";
                    await(page, a -> tagged(a, headerTag) != null);
                    page.onActivity(a -> {
                        String copy = text(tagged(a, "person_contract_features"));
                        if (freshness == PersonSnapshot.Freshness.UNKNOWN) {
                            assertFalse(copy.contains("Categories:"));
                            assertFalse(copy.contains("Placement:"));
                            assertFalse(tagged(a, headerTag).isClickable());
                        } else {
                            assertTrue(copy.contains(expected()));
                            View status = tagged(a, "person_contract_features");
                            assertTrue(text(status).contains(context.getString(R.string.role_stale_data)));
                            if (!dom) {
                                assertTrue(text(tagged(a, headerTag)).contains(context.getResources()
                                        .getQuantityString(R.plurals.atmosphere_effects_active, 2, 2)));
                                assertNotNull(tagged(a, "contract_details:limits"));
                            }
                        }
                    });
                }
            }
        }
    }

    private JSONObject sections() throws Exception {
        JSONObject result = new JSONObject();
        for (String section : List.of("modules", "subliminal", "popup"))
            result.put(section, ConfigurationSchema.captureSection(context, section));
        return result;
    }

    private String expected() {
        return expectedAtmosphere() + "\n\nGagging\nUnknown";
    }

    private String expectedAtmosphere() {
        return "Whispers\nOn\nCategories: Custom, Focus, Obedience\nIntensity: Strict\n\n"
                + "Popup Storm\nOn\nPlacement: Center · Avoid detections\nEffects: Bursts, Bouncing, Tease (Blur)";
    }

    private void readyUi(boolean dom) {
        assertTrue(ControllerWorkspaceTestFixture.setPin(context, "2468"));
        assertTrue(ControllerWorkspaceTestFixture.verifyUnpairedWorkspace(context, "2468"));
        assertTrue(DeviceRolePreferences.set(context, DeviceRolePreferences.Mode.BOTH));
        OnboardingState.complete(context);
        if (dom) ControllerWorkspaceTestFixture.selectDom(); else ControllerPinManager.enterSubMode();
        // Contract identity remains an unpaired presentation; no synthetic transport or session action.
        People.installLocalProjection(p -> p.withContractDom(ProfileData.empty("Dom"), null));
    }

    private static boolean detailsReady(View value) {
        if (!(value instanceof ViewGroup) || !value.isShown()) return false;
        ViewGroup group = (ViewGroup) value;
        if (group.getChildCount() != 3) return false;
        for (int index = 0; index < group.getChildCount(); index++) {
            View child = group.getChildAt(index);
            if (!(child instanceof TextView) || ((TextView) child).getLayout() == null
                    || child.getWidth() <= 0 || child.isLayoutRequested()) return false;
        }
        return true;
    }

    private void assertDetails(View value) {
        ViewGroup group = (ViewGroup) value;
        assertEquals(3, group.getChildCount());
        assertEquals(expected(), text(group));
        for (int index = 0; index < group.getChildCount(); index++) {
            TextView row = (TextView) group.getChildAt(index);
            assertTrue(row.getText() instanceof Spanned);
            Spanned copy = (Spanned) row.getText();
            StyleSpan[] spans = copy.getSpans(0, copy.length(), StyleSpan.class);
            assertEquals(1, spans.length);
            assertEquals(0, copy.getSpanStart(spans[0]));
            assertEquals(copy.toString().indexOf('\n'), copy.getSpanEnd(spans[0]));
            assertFalse(row.isClickable());
            assertNotNull(row.getLayout());
            for (int line = 0; line < row.getLineCount(); line++) {
                assertEquals(0, row.getLayout().getEllipsisCount(line));
                assertTrue(row.getLayout().getLineMax(line) <= row.getWidth() - row.getCompoundPaddingLeft()
                        - row.getCompoundPaddingRight() + 1);
            }
        }
    }

    private static View tagged(android.app.Activity activity, String tag) {
        return activity.findViewById(android.R.id.content).findViewWithTag(tag);
    }
    private static String text(View value) {
        if (value instanceof TextView) return ((TextView) value).getText().toString();
        if (!(value instanceof ViewGroup)) return "";
        java.util.ArrayList<String> copy = new java.util.ArrayList<>();
        ViewGroup group = (ViewGroup) value;
        for (int index = 0; index < group.getChildCount(); index++) {
            String child = text(group.getChildAt(index));
            if (!child.isEmpty()) copy.add(child);
        }
        return String.join("\n\n", copy);
    }
    private static <T extends android.app.Activity> void await(ActivityScenario<T> page, Predicate<T> ready) {
        long until = SystemClock.elapsedRealtime() + 5000;
        AtomicBoolean value = new AtomicBoolean();
        do {
            page.onActivity(a -> value.set(ready.test(a)));
            if (value.get()) return;
            SystemClock.sleep(25);
        } while (SystemClock.elapsedRealtime() < until);
        fail("Contract content was not ready");
    }
}
