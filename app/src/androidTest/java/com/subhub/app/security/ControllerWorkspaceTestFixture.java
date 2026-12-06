package com.subhub.app.security;

import static org.junit.Assert.assertTrue;

import android.content.Context;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.people.People;
import com.subhub.app.settings.SettingsRepository;

/** Selects the synthetic local workspace for screen fixtures that are not testing the switch. */
public final class ControllerWorkspaceTestFixture {
    public static final String PIN = "2468";

    private ControllerWorkspaceTestFixture() { }

    public static void selectDom() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        KeyholderProvider keyholder = People.keyholder();
        if (DeviceRolePreferences.get(context) == DeviceRolePreferences.Mode.BOTH) {
            if (!ControllerPinManager.isConfigured(context) && keyholder.state() == KeyholderProvider.State.NONE) {
                assertTrue("Fixture PIN could not be prepared", ControllerPinManager.enableBoth(context, PIN));
            }
            selectStoredDom(context);
        }
        ControllerPinManager.lockNow();
        if (keyholder.state() == KeyholderProvider.State.READY)
            ControllerPinManager.enterPairedAuthorization(keyholder);
    }

    public static boolean setPin(Context context, String pin) {
        if (DeviceRolePreferences.get(context) != DeviceRolePreferences.Mode.BOTH) return false;
        if (ControllerPinManager.isConfigured(context)) selectStoredDom(context);
        return ControllerPinManager.enableBoth(context, pin)
                && ControllerPinManager.verifyLocalDomWorkspace(context, pin);
    }

    public static boolean verifyUnpairedWorkspace(Context context, String pin) {
        return People.keyholder().state() == KeyholderProvider.State.NONE
                && ControllerPinManager.verifyLocalDomWorkspace(context, pin);
    }

    /** Seed a synthetic role and invalidate live readers, even if the fixture has stored Dom credentials. */
    public static void seedSubOnly(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            assertTrue(context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE)
                    .edit().putString(DeviceRolePreferences.KEY_MODE, DeviceRolePreferences.Mode.SUB_ONLY.name()).commit());
            ControllerPinManager.localDomRemovalChanged();
        }
    }

    private static void selectStoredDom(Context context) {
        assertTrue(context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean("both_dom_workspace", true).commit());
    }
}
