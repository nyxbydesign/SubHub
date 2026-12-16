package com.subhub.app.people;

import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerAuthenticator;
import com.subhub.app.security.KeyholderProvider;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.*;

public final class ConfigurationAuthorityTest {
    private final KeyholderProvider original = People.keyholder();
    private final KeyholderProvider paired = new KeyholderProvider() {
        @Override public State state() { return State.READY; }
        @Override public String assignedDomName() { return "Synthetic Dom"; }
        @Override public ControllerAuthenticator.Result verifyCode(String code) {
            return ControllerAuthenticator.Result.UNAVAILABLE;
        }
    };

    @After public void reset() {
        People.installRemoteAuthority(() -> false);
        People.installKeyholder(original);
    }

    @Test public void pairedAuthorizationCannotOverrideRemoteConfigurationAuthority() {
        People.installRemoteAuthority(() -> true);
        authorizePairedFixture();
        assertTrue(ControllerPinManager.isDomModeActive());
        assertFalse(ControllerPinManager.canEditConfiguration());
        assertFalse(PersonRoutes.canEditLocal(null, PersonId.LOCAL));
    }

    @Test public void authorityReadFailureDeniesConfigurationAccess() {
        People.installRemoteAuthority(() -> { throw new IllegalStateException("Store unavailable"); });
        assertFalse(People.isLocalConfigurationAllowed());
        authorizePairedFixture();
        assertFalse(ControllerPinManager.canEditConfiguration());
    }

    @Test public void uninitializedDeviceAuthorityDeniesLocalEditingEvenWithDomAuthentication() {
        People.installRemoteAuthority(() -> false);
        assertFalse(PersonRoutes.canEditLocal(null, PersonId.LOCAL));
        authorizePairedFixture();
        assertFalse(PersonRoutes.canEditLocal(null, PersonId.LOCAL));
        assertFalse(PersonRoutes.canEditLocal(null, new PersonId("peer:alex")));
        assertFalse(PersonRoutes.canEditLocal(null, null));
    }

    private void authorizePairedFixture() {
        People.installKeyholder(paired);
        ControllerPinManager.enterPairedAuthorization(paired);
    }
}
