package com.subhub.app.security;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.people.People;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class LocalDomRoleAuthorityAndroidTest {
    private static final String PIN = "5379";
    private final Context app = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
    private final SharedPreferences preferences = new SettingsRepository(app).preferences();
    private Map<String, ?> original;
    private KeyholderProvider owner;

    @Before public void capture() {
        original = preferences.getAll();
        owner = People.keyholder();
        ControllerWorkspaceTestFixture.seedSubOnly(app);
    }

    @After public void restore() {
        SharedPreferenceTestRestore.restore(preferences, original);
        People.installKeyholder(owner);
        ControllerPinManager.lockNow();
    }

    @Test public void localPinEnrollmentKeepsActiveSubAndPairedAuthorization() {
        KeyholderProvider assigned = KeyholderPresentationAndroidTest.provider(KeyholderProvider.State.READY, "Fixture");
        People.installKeyholder(assigned);
        ControllerPinManager.enterPairedAuthorization(assigned);
        assertTrue(preferences.edit().putBoolean(AppModeManager.KEY_ARMED, true).commit());

        assertTrue(DeviceRolePreferences.setSubLocalDomSectionEnabled(app, true));
        assertTrue(DeviceRolePreferences.supportsSub(app));
        assertTrue(DeviceRolePreferences.supportsDom(app));
        assertFalse(DeviceRolePreferences.isDomWorkspace(app));
        assertTrue(ControllerPinManager.isSessionUnlocked());
        assertNull(ControllerPinManager.capturePairedBothPinRecovery(app));
        assertNull(ControllerPinManager.captureLocalDomRemoval(app));

        ControllerPinManager.FirstLocalPinWitness setup = ControllerPinManager.captureFirstLocalPin(app);
        assertNotNull(setup);
        assertFalse(ControllerPinManager.enrollFirstLocalPin(app, setup, "12"));
        assertTrue(ControllerPinManager.enrollFirstLocalPin(app, setup, PIN));
        assertFalse(ControllerPinManager.enrollFirstLocalPin(app, setup, "4298"));
        assertTrue(ControllerPinManager.isConfigured(app));
        assertFalse(DeviceRolePreferences.isDomWorkspace(app));
        assertTrue(ControllerPinManager.isSessionUnlocked());
        assertTrue(new AppModeManager(app).isArmed());
    }

    @Test public void removalNeedsTheLocalPinAndARepeatedCheckOfTheSameWorkspace() {
        assertTrue(DeviceRolePreferences.setSubLocalDomSectionEnabled(app, true));
        ControllerPinManager.FirstLocalPinWitness setup = ControllerPinManager.captureFirstLocalPin(app);
        assertTrue(ControllerPinManager.enrollFirstLocalPin(app, setup, PIN));
        ControllerPinManager.LocalDomRemovalWitness removal = ControllerPinManager.captureLocalDomRemoval(app);
        assertNotNull(removal);
        assertNull(ControllerPinManager.verifyLocalDomRemoval(app, removal, "4298"));

        var authorization = ControllerPinManager.verifyLocalDomRemoval(app, removal, PIN);
        assertNotNull(authorization);
        assertFalse(DeviceRolePreferences.isDomWorkspace(app));
        assertTrue(ControllerPinManager.verifyLocalDomWorkspace(app, PIN));
        assertFalse(DeviceRolePreferences.set(app, DeviceRolePreferences.Mode.SUB_ONLY));
        assertFalse(DeviceRolePreferences.setSubLocalDomSectionEnabled(app, false));
        assertFalse(DeviceRolePreferences.beginLocalDomRemoval(app, authorization));
        assertFalse(DeviceRolePreferences.isLocalDomRemovalPending(app));
        assertTrue(DeviceRolePreferences.isDomWorkspace(app));
    }

    @Test public void durableRemovalIntentHidesDomAndRetainsSubBeforeCleanupCompletes() {
        assertTrue(DeviceRolePreferences.setSubLocalDomSectionEnabled(app, true));
        ControllerPinManager.FirstLocalPinWitness setup = ControllerPinManager.captureFirstLocalPin(app);
        assertTrue(ControllerPinManager.enrollFirstLocalPin(app, setup, PIN));
        assertTrue(ControllerPinManager.verifyLocalDomWorkspace(app, PIN));
        assertTrue(preferences.edit().putBoolean("local_dom_removal_pending", true).commit());

        assertTrue(DeviceRolePreferences.isLocalDomRemovalPending(app));
        assertFalse(DeviceRolePreferences.isLocalDomCleanupAuthorized(app));
        assertTrue(DeviceRolePreferences.supportsSub(app));
        assertFalse(DeviceRolePreferences.supportsDom(app));
        assertFalse(ControllerPinManager.isDomWorkspaceUnlocked());
        assertFalse(DeviceRolePreferences.setSubLocalDomSectionEnabled(app, true));
        assertNull(ControllerPinManager.captureLocalDomRemoval(app));
        assertTrue(preferences.contains("controller_pin_hash"));
    }
}
