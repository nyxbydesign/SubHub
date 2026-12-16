package com.subhub.app;

import static org.junit.Assert.*;
import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static com.subhub.app.NativeUiActions.revealAboveNavigation;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.people.AtmosphereContractDetails;
import com.subhub.app.people.LocalContractDetails;
import com.subhub.app.detection.text.TextSmutConfig;
import com.subhub.app.penance.PenanceInfraction;
import com.subhub.app.penance.PenanceManager;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import java.io.File;
import java.io.FileOutputStream;
import java.util.EnumMap;
import java.util.Map;
import org.junit.*;

/** Every arrangement stays visible; summaries describe configuration without an activity claim. */
public class ArrangementDetailsAndroidTest {
    private static final String CHROME = "com.android.chrome";
    private static final String SETTINGS = "com.android.settings";
    @Rule public final UiAutomationStateRule automation = new UiAutomationStateRule();
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private SharedPreferences settings, wallet;
    private Map<String, ?> settingsBefore, walletBefore;

    @Before public void fixture() {
        settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        wallet = context.getSharedPreferences(PenanceManager.PREFS_NAME, 0);
        settingsBefore = settings.getAll(); walletBefore = wallet.getAll();
        new FeatureModuleManager(context).save(false, false, false, false);
        settings.edit().putBoolean(com.subhub.app.popup.PopupStormSettings.K_ENABLED, false).commit();
        Map<PenanceInfraction, Integer> rules = new EnumMap<>(PenanceInfraction.class);
        for (PenanceInfraction rule : new PenanceInfraction[]{PenanceInfraction.NEW_DETECTION,
                PenanceInfraction.CENSORED_DWELL, PenanceInfraction.CENSORED_TAP,
                PenanceInfraction.EXTRA_TIME_REQUEST, PenanceInfraction.TAMPER_ATTEMPT}) rules.put(rule, 125);
        new PenanceManager(context).configure(true, rules, 1000, 5000, 10, 15);
        new com.subhub.app.penance.PaidPauseManager(context).configure(false, 375, 12);
        java.util.Set<String> apps = java.util.Set.of(CHROME, SETTINGS);
        for (String app : apps) {
            try { context.getPackageManager().getApplicationInfo(app, 0); }
            catch (android.content.pm.PackageManager.NameNotFoundException missing) {
                throw new AssertionError("Capture fixture app missing: " + app, missing);
            }
        }
        com.subhub.app.appmode.AppModeManager assigned = new com.subhub.app.appmode.AppModeManager(context);
        assigned.setCensorAllAppsEnabled(false);
        assigned.saveCensorSelectedPackages(apps);
        assigned.setTimeLimitsAllAppsEnabled(false);
        assigned.saveTimeLimitSelectedPackages(apps);
        com.subhub.app.appmode.AppTimerManager timers = new com.subhub.app.appmode.AppTimerManager(context);
        timers.saveSettings(true, 30, true, 60);
        timers.saveAllowances(apps, java.util.Map.of(CHROME, 15, SETTINGS, 40));
        assertEquals(apps, assigned.getCensorSelectedPackages());
        assertEquals(apps, assigned.getTimeLimitPackages());
        assertEquals(15, timers.allowanceMinutes(CHROME));
        assertEquals(40, timers.allowanceMinutes(SETTINGS));
        ControllerPinManager.enterSubMode();
    }

    @After public void restore() {
        SharedPreferenceTestRestore.restore(settings, settingsBefore);
        SharedPreferenceTestRestore.restore(wallet, walletBefore);
        ControllerPinManager.enterSubMode();
    }

    @Test public void allContractSectionsRemainWithFiveOrZeroTributesAndReadableDetails() {
        try (ActivityScenario<com.subhub.app.people.ContractActivity> page =
                ActivityScenario.launch(com.subhub.app.people.ContractActivity.class)) {
            awaitContract(page);
            page.onActivity(a -> assertExpanded(a, ""));
            verifyRenderedDetails(page, true);
            page.onActivity(a -> assertSections(a, 5));
            new PenanceManager(context).configure(false, java.util.Collections.emptyMap(), 1000, 5000, 10, 15);
            page.recreate();
            awaitContract(page);
            page.onActivity(a -> assertExpanded(a, ""));
            verifyRenderedDetails(page, false);
            page.onActivity(a -> assertSections(a, 0));
        }
    }

    @Test public void censorContractShowsMediaAndTextBeforePlainAppScope() {
        com.subhub.app.appmode.AppModeManager scope = new com.subhub.app.appmode.AppModeManager(context);
        java.util.Set<String> retained = java.util.Set.of(CHROME, SETTINGS, "com.example.subhub.uninstalled");
        scope.saveCensorSelectedPackages(retained);
        assertTrue(settings.edit().putBoolean(FeatureModuleManager.KEY_CENSOR_ENABLED, true)
                .putStringSet(SettingsRepository.KEY_ENABLED_CATEGORIES, java.util.Set.of())
                .putBoolean(SettingsRepository.KEY_TEXT_SMUT_ENABLED, true)
                .putStringSet(SettingsRepository.KEY_TEXT_SMUT_CATEGORIES,
                        java.util.Set.of(TextSmutConfig.CATEGORY_EXPLICIT)).commit());
        try (ActivityScenario<com.subhub.app.people.ContractActivity> page =
                ActivityScenario.launch(com.subhub.app.people.ContractActivity.class)) {
            awaitContract(page);
            openSection("censor");
            page.onActivity(activity -> {
                View content = activity.findViewById(R.id.role_page_body);
                assertSection(activity, content, "censor", R.string.sub_censor_title,
                        activity.getString(R.string.role_filter_count, 1));
                ViewGroup details = detail(activity, "censor");
                assertSame(details.getChildAt(4), assertAppScope(activity, "Chrome, Settings"));
                assertTrue(text(details.getChildAt(5)).contains(activity.getString(R.string.arrangement_censor_look)));
                ViewGroup media = (ViewGroup) details.getChildAt(0);
                View modeDivider = details.getChildAt(1);
                ViewGroup textBlock = (ViewGroup) details.getChildAt(2);
                View scopeDivider = details.getChildAt(3);
                assertTrue(media.isShown());
                assertTrue(textBlock.isShown());
                assertEquals(View.class, modeDivider.getClass());
                assertTrue(modeDivider.getHeight() > 0);
                assertEquals(View.class, scopeDivider.getClass());
                assertTrue(scopeDivider.getHeight() > 0);
                assertRegularDetailHeading(media);
                assertRegularDetailHeading(textBlock);
                assertTrue(text(media).contains(activity.getString(R.string.censor_media_heading)));
                assertTrue(text(media).contains(activity.getString(R.string.arrangement_detail_line,
                        activity.getString(R.string.arrangement_censor_quality),
                        activity.getString(R.string.control_state_off))));
                assertTrue(text(textBlock).contains(activity.getString(R.string.censor_text_heading)));
                assertTrue(text(textBlock).contains(activity.getString(R.string.arrangement_censor_text)));
                assertFalse(text(textBlock).contains(activity.getString(R.string.control_state_off)));
            });
            assertEquals(retained, scope.getCensorSelectedPackages());
            scope.setCensorAllAppsEnabled(true);
            page.recreate();
            awaitContract(page);
            page.onActivity(activity -> assertAppScope(activity, activity.getString(R.string.app_mode_always)));
            scope.setCensorAllAppsEnabled(false);
            scope.saveCensorSelectedPackages(java.util.Set.of());
            page.recreate();
            awaitContract(page);
            page.onActivity(activity -> assertAppScope(activity,
                    activity.getResources().getQuantityString(R.plurals.overview_apps_selected, 0, 0)));
        }
    }

    private void verifyRenderedDetails(ActivityScenario<com.subhub.app.people.ContractActivity> page, boolean hasRules) {
        openSection("censor");
        page.onActivity(activity -> {
            assertExpanded(activity, "censor");
            assertSame(detail(activity, "censor").getChildAt(0), assertAppScope(activity, "Chrome, Settings"));
        });
        LocalContractDetails descriptions = new LocalContractDetails(context);
        openSection("limits");
        page.onActivity(activity -> {
            assertExpanded(activity, "limits");
            ViewGroup limits = detail(activity, "limits");
            assertDetailBlocks(limits, "limits", descriptions.forSection("limits"));
            assertTrue(text(limits).contains("Chrome · 15 min"));
            assertTrue(text(limits).contains("Settings · 40 min"));
            assertFalse(ControllerPinManager.isDomModeActive());
        });
        if (hasRules) {
            openSection("wallet");
            page.onActivity(activity -> {
                assertExpanded(activity, "wallet");
                assertDetailBlocks(detail(activity, "wallet"), "wallet", descriptions.forSection("wallet"));
                assertFalse(ControllerPinManager.isDomModeActive());
            });
        }
    }

    private void assertSections(com.subhub.app.people.ContractActivity activity, int expectedRules) {
        View content = activity.findViewById(R.id.role_page_body);
        assertNull(content.findViewWithTag("person_contract_scope"));
        assertNull(content.findViewWithTag("contract_section:apps"));
        assertSection(activity, content, "censor", R.string.sub_censor_title,
                activity.getString(R.string.role_disabled));
        assertSection(activity, content, "limits", R.string.app_mode_title,
                activity.getResources().getQuantityString(R.plurals.sub_limits_selected, 3, 3));
        assertSection(activity, content, "wallet", R.string.overview_wallet, expectedRules == 0
                ? activity.getString(R.string.role_disabled)
                : activity.getString(R.string.role_wallet_rule_count, expectedRules));
        assertSection(activity, content, "atmosphere", R.string.atmosphere_title,
                AtmosphereContractDetails.local(activity).summary);
        assertNull(detail(activity, "atmosphere"));
        if (expectedRules == 0) assertNull(detail(activity, "wallet"));
        View navigation = activity.findViewById(R.id.nav_contract);
        assertTrue(navigation.isShown());
        assertTrue(navigation.getHeight() >= Math.round(48 * activity.getResources().getDisplayMetrics().density));
        assertEquals(15, new com.subhub.app.appmode.AppTimerManager(context).allowanceMinutes(CHROME));
        assertEquals(40, new com.subhub.app.appmode.AppTimerManager(context).allowanceMinutes(SETTINGS));
        Bitmap image = Bitmap.createBitmap(content.getWidth(), content.getHeight(), Bitmap.Config.ARGB_8888);
        content.draw(new Canvas(image));
        try (FileOutputStream out = new FileOutputStream(new File(context.getFilesDir(),
                "followup-contract-" + expectedRules + "-tributes.png"))) {
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, out));
        } catch (Exception failure) { throw new AssertionError(failure); }
        finally { image.recycle(); }
    }

    private static void assertSection(Context context, View content, String key, int title, String summary) {
        View row = content.findViewWithTag("contract_section:" + key);
        assertNotNull("Section " + key, row);
        String rowText = text(row);
        assertTrue("Title for " + key, rowText.contains(context.getString(title)));
        assertTrue("Summary for " + key, rowText.contains(summary));
        assertFalse(rowText.contains(context.getString(R.string.role_service_active)));
    }

    private void awaitContract(ActivityScenario<com.subhub.app.people.ContractActivity> page) {
        long until = android.os.SystemClock.uptimeMillis() + 5000;
        java.util.concurrent.atomic.AtomicBoolean rendered = new java.util.concurrent.atomic.AtomicBoolean();
        while (!rendered.get() && android.os.SystemClock.uptimeMillis() < until) {
            page.onActivity(activity -> rendered.set(text(activity.findViewById(R.id.role_page_body))
                    .contains(activity.getString(R.string.atmosphere_title))));
            if (!rendered.get()) android.os.SystemClock.sleep(25);
        }
        assertTrue("Contract did not render", rendered.get());
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
    }

    private static void openSection(String key) {
        onView(withTagValue(org.hamcrest.Matchers.is("contract_section:" + key)))
                .perform(revealAboveNavigation(), click());
    }
    private static void assertExpanded(com.subhub.app.people.ContractActivity activity, String selected) {
        if (!selected.isEmpty()) assertNotNull("Expanded section " + selected, detail(activity, selected));
        for (String key : new String[] {"censor", "limits", "wallet", "atmosphere"}) {
            View detail = detail(activity, key);
            if (detail != null) assertEquals("Expansion for " + key,
                    selected.equals(key) ? View.VISIBLE : View.GONE, detail.getVisibility());
        }
    }
    private static ViewGroup detail(com.subhub.app.people.ContractActivity activity, String key) {
        return activity.findViewById(R.id.role_page_body).findViewWithTag("contract_details:" + key);
    }

    private static TextView assertAppScope(com.subhub.app.people.ContractActivity activity, String value) {
        ViewGroup details = detail(activity, "censor");
        TextView scope = details.findViewWithTag("contract_censor_app_scope");
        assertTrue(scope.isShown());
        assertFalse(scope.isClickable());
        assertEquals(activity.getString(R.string.arrangement_detail_line,
                activity.getString(R.string.censor_apps_scope_title), value), scope.getText().toString());
        return scope;
    }

    private static void assertRegularDetailHeading(ViewGroup group) {
        TextView heading = (TextView) group.getChildAt(0);
        TextView detail = (TextView) group.getChildAt(1);
        assertEquals(detail.getTextSize(), heading.getTextSize(), 0f);
        assertTrue(heading.getTypeface().isBold());
    }

    private static void assertDetailBlocks(ViewGroup detail, String key, String description) {
        assertTrue("Expanded detail is rendered", detail.isShown());
        String[] expected = description.split("\\n\\s*\\n");
        assertEquals("Every label/value paragraph is rendered", expected.length, detail.getChildCount());
        for (int index = 0; index < expected.length; index++) {
            assertTrue(detail.getChildAt(index) instanceof TextView);
            assertEquals("Paragraph " + index + " in " + key,
                    expected[index], ((TextView) detail.getChildAt(index)).getText().toString());
        }
    }
    private static String text(View view) {
        String copy = view instanceof TextView ? ((TextView) view).getText().toString() : "";
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) copy += "\n" + text(group.getChildAt(index));
        }
        return copy;
    }
}
