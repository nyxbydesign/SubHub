package com.subhub.app.appmode;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.popup.PopupStormSettings;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.settings.*;

import org.junit.*;

import java.util.*;

/** The active contract participates across apps while features retain distinct app scopes. */
public class AppModeContractTest {
    private Context context;
    private SharedPreferences preferences;
    private Map<String, ?> before;

    @Before
    public void fixture() {
        assumeTrue(android.os.Build.MODEL.contains("sdk_gphone"));
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        preferences = new SettingsRepository(context)
                .preferences();
        before = preferences.getAll();
        ControllerWorkspaceTestFixture.selectDom();
        new FeatureModuleManager(context).save(true, true, true, true);
        preferences
                .edit()
                .putString(
                        SettingsRepository.KEY_CAPTURE_METHOD,
                        CaptureMethod.APP_MODE.preferenceValue())
                .putBoolean(PopupStormSettings.K_ENABLED, true)
                .commit();
    }

    @After
    public void restore() {
        if (preferences == null) return;
        SharedPreferences.Editor e = preferences.edit().clear();
        for (Map.Entry<String, ?> item : before.entrySet()) {
            String k = item.getKey();
            Object v = item.getValue();
            if (v instanceof Boolean) e.putBoolean(k, (Boolean) v);
            else if (v instanceof Integer) e.putInt(k, (Integer) v);
            else if (v instanceof Long) e.putLong(k, (Long) v);
            else if (v instanceof Float) e.putFloat(k, (Float) v);
            else if (v instanceof String) e.putString(k, (String) v);
            else if (v instanceof Set) e.putStringSet(k, new LinkedHashSet<>((Set<String>) v));
        }
        assertTrue(e.commit());
        ControllerPinManager.enterSubMode();
    }

    @Test
    public void olderSeparateSelectionsAndAllowancesSurviveWithoutScopingTheContract() {
        AppTimerManager timers = new AppTimerManager(context);
        timers.saveSettings(true, 30, true, 120);
        timers.saveAllowances(
                Set.of("first.app", "second.app"), Map.of("first.app", 7, "second.app", 17));
        preferences
                .edit()
                .remove(AppModeManager.KEY_INCLUDED_PACKAGES)
                .remove(AppModeManager.KEY_ALL_APPS)
                .remove(AppModeManager.KEY_CENSOR_PACKAGES).remove(AppModeManager.KEY_CENSOR_ALL_APPS)
                .remove(AppModeManager.KEY_TIME_LIMIT_PACKAGES).remove(AppModeManager.KEY_TIME_LIMIT_ALL_APPS)
                .putBoolean(AppModeManager.KEY_ARMED, true)
                .putString("app_mode_kind", "selected")
                .putBoolean("app_mode_kind_explicit_v2", true)
                .putStringSet("app_mode_selected_packages", Set.of("first.app"))
                .putStringSet("app_timer_selected_packages", Set.of("second.app"))
                .putStringSet("subliminal_selected_packages", Set.of("third.app"))
                .commit();
        AppModeManager mode = new AppModeManager(context);
        assertEquals(Set.of("first.app"), mode.getCensorPackages());
        assertEquals(Set.of("second.app"), mode.getTimeLimitPackages());
        assertTrue(mode.isArmed());
        assertEquals(7, timers.allowanceMinutes("first.app"));
        assertEquals(17, timers.allowanceMinutes("second.app"));
        assertTrue(preferences.contains("app_mode_selected_packages"));
        assertTrue(preferences.contains("app_timer_selected_packages"));
        assertTrue(mode.shouldRecognize("first.app"));
        assertFalse(mode.shouldRecognize("second.app"));
        assertTrue(mode.shouldShowSubliminal("outside.app"));
        assertTrue(mode.shouldShowPopups("outside.app"));
        assertEquals(Set.of("second.app"), mode.timerScopeForForeground("second.app"));
        assertEquals(Set.of(), mode.timerScopeForForeground("first.app"));
        mode.saveCensorSelectedPackages(Set.of());
        assertTrue(mode.isArmed());
        assertTrue(new AppModeManager(context).getCensorPackages().isEmpty());
        assertEquals(Set.of("second.app"), mode.getTimeLimitPackages());
        assertEquals(17, timers.allowanceMinutes("second.app"));
    }

    @Test
    public void contractEffectsStillExcludeDeviceSurfacesAndScopeEditsNeverArm() {
        AppModeManager mode = new AppModeManager(context);
        mode.setArmed(false);
        mode.setCensorAllAppsEnabled(false);
        mode.saveCensorSelectedPackages(Set.of("chosen.app"));
        mode.setTimeLimitsAllAppsEnabled(false);
        mode.saveTimeLimitSelectedPackages(Set.of("chosen.app"));
        assertFalse(mode.isArmed());
        assertFalse(mode.shouldRecognize("chosen.app"));
        mode.setArmed(true);
        for (String excluded :
                List.of(context.getPackageName(), "com.android.systemui", "com.android.settings", mode.inputMethodPackage())) {
            assertFalse(mode.shouldRecognize(excluded));
            assertFalse(mode.shouldShowSubliminal(excluded));
            assertFalse(mode.shouldShowPopups(excluded));
            assertTrue(mode.timerScopeForForeground(excluded).isEmpty());
        }
        assertFalse(mode.shouldRecognize("excluded.app"));
        assertTrue(mode.shouldShowSubliminal("excluded.app"));
        assertTrue(mode.shouldShowPopups("excluded.app"));
        assertTrue(mode.timerScopeForForeground("excluded.app").isEmpty());
        preferences
                .edit()
                .putString(
                        SettingsRepository.KEY_CAPTURE_METHOD,
                        CaptureMethod.SCREEN_RECORDING.preferenceValue())
                .commit();
        assertFalse(mode.shouldRecognize("chosen.app"));
        assertTrue(mode.shouldCensorForeground("chosen.app"));
        assertFalse(mode.shouldCensorForeground("excluded.app"));
        new FeatureModuleManager(context).save(false, true, true, false);
        assertFalse(mode.shouldCensorForeground("chosen.app"));
        assertFalse(mode.shouldShowSubliminal("chosen.app"));
        assertFalse(mode.timerScopeForForeground("chosen.app").isEmpty());
    }

    @Test
    public void formerAllScopePreservesSelectionBeneathTheRefreshedOverride() {
        for (boolean hasModernSnapshot : new boolean[]{false, true}) {
            String name = "all-migration-" + UUID.randomUUID();
            android.content.ContextWrapper isolated = new android.content.ContextWrapper(context) {
                @Override public Context getApplicationContext() { return this; }
                @Override public SharedPreferences getSharedPreferences(String requested, int flags) {
                    assertEquals(SettingsRepository.PREFERENCES_NAME, requested);
                    return context.getSharedPreferences(name, flags);
                }
            };
            SharedPreferences saved = isolated.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
            try {
                SharedPreferences.Editor legacy = saved.edit()
                        .putString("app_mode_kind", "always").putBoolean("app_mode_kind_explicit_v2", true)
                        .putStringSet("app_mode_selected_packages", Set.of("retained.app"))
                        .putBoolean(AppModeManager.KEY_ARMED, false);
                if (hasModernSnapshot) legacy.putBoolean(AppModeManager.KEY_ALL_APPS, true)
                        .putStringSet(AppModeManager.KEY_INCLUDED_PACKAGES, Set.of("retained.app"))
                        .putStringSet(AppFeatureScopes.LEGACY_CATALOG_PACKAGES, Set.of("old.snapshot"));
                assertTrue(legacy.commit());
                AppModeManager mode = new AppModeManager(isolated);
                assertTrue(mode.isCensorAllApps());
                assertTrue(mode.isTimeLimitsAllApps());
                assertEquals(Set.of("retained.app"), mode.getCensorSelectedPackages());
                Set<String> privacyCeiling = hasModernSnapshot ? Set.of("old.snapshot") : Set.of("retained.app");
                assertEquals(privacyCeiling, mode.getCensorPackages());
                Set<String> discovered = Set.of("installed.one", "installed.two");
                long revision = mode.scopeRevision();
                mode.refreshAppCatalog(revision, discovered);
                assertEquals(discovered, mode.getCensorPackages());
                assertEquals(discovered, mode.getTimeLimitPackages());
                assertEquals(privacyCeiling, AppModeManager.observedIncludedPackages(isolated));
                mode.saveCensorSelectedPackages(Set.of("chosen.app"));
                assertTrue(mode.isCensorAllApps());
                assertEquals(Set.of("chosen.app"), new AppModeManager(isolated).getCensorSelectedPackages());
                assertEquals(discovered, new AppModeManager(isolated).getCensorPackages());
                mode.setCensorAllAppsEnabled(false);
                mode.refreshAppCatalog(revision, Set.of("stale.app"));
                assertEquals(Set.of("chosen.app"), mode.getCensorPackages());
                assertEquals(discovered, mode.getTimeLimitPackages());
                assertFalse(mode.isArmed());
                assertTrue(saved.contains("app_mode_kind"));
                assertTrue(saved.contains("app_mode_selected_packages"));
            } finally { assertTrue(saved.edit().clear().commit()); }
        }
    }

    @Test
    public void freshScopesDoNotExpandTimeLimitsOrActivityWhenArmed() {
        String file = "fresh-app-scopes-" + UUID.randomUUID();
        android.content.ContextWrapper isolated = new android.content.ContextWrapper(context) {
            @Override public Context getApplicationContext() { return this; }
            @Override public SharedPreferences getSharedPreferences(String requested, int flags) {
                assertEquals(SettingsRepository.PREFERENCES_NAME, requested);
                return context.getSharedPreferences(file, flags);
            }
        };
        SharedPreferences saved = isolated.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        try {
            AppModeManager mode = new AppModeManager(isolated);
            assertTrue(mode.isCensorAllApps());
            assertFalse(mode.isCensorPackage("first.app"));
            assertFalse(mode.isTimeLimitsAllApps());
            assertTrue(saved.edit().putBoolean(AppModeManager.KEY_ARMED, true)
                    .putBoolean(AppTimerManager.KEY_PER_APP_ENABLED, true)
                    .putInt("app_timer_allowance_minutes:first.app", 7).commit());
            assertFalse(mode.isTimeLimitsAllApps());
            assertEquals(Set.of(), mode.getTimeLimitPackages());
            mode.refreshAppCatalog(mode.scopeRevision(), Set.of("first.app"));
            assertTrue(mode.isCensorPackage("first.app"));
            assertFalse(mode.isTimeLimitPackage("first.app"));
            assertEquals(Set.of(), AppModeManager.observedIncludedPackages(isolated));
            assertEquals(7, saved.getInt("app_timer_allowance_minutes:first.app", 0));
            assertTrue(saved.edit().putString(AppFeatureScopes.CATALOG_PACKAGES, "malformed").commit());
            assertFalse(mode.isCensorPackage("first.app"));
            mode.refreshAppCatalog(mode.scopeRevision(), Set.of("second.app"));
            assertTrue(mode.isCensorPackage("second.app"));
        } finally { assertTrue(context.deleteSharedPreferences(file)); }
    }
}
