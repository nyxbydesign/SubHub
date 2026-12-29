package com.subhub.app.remote;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.Looper;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.people.People;
import com.subhub.app.security.ControllerAuthenticator;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.KeyholderPresentationAndroidTest;
import com.subhub.app.security.KeyholderProvider;
import com.subhub.app.settings.SettingsRepository;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class BothPinAuthorityRecoveryAndroidTest {
    @Rule public final KeyholderPresentationAndroidTest.IntegrationFixture integration =
            new KeyholderPresentationAndroidTest.IntegrationFixture();

    private final Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final SharedPreferences backing = target.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);

    @Test public void initialWriteCanRecoverOnlyWithAttemptedPin() {
        assertTrue(backing.edit().putString(DeviceRolePreferences.KEY_MODE, "SUB_ONLY")
                .remove("controller_pin_salt").remove("controller_pin_hash").remove("both_dom_workspace").commit());
        AtomicBoolean failNext = new AtomicBoolean(true);
        Context uncertain = new ContextWrapper(target) {
            private final SharedPreferences memory = new MemoryAdvancingPreferences(backing, failNext);
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return SettingsRepository.PREFERENCES_NAME.equals(name) ? memory : super.getSharedPreferences(name, mode);
            }
        };
        try {
            assertFalse(ControllerPinManager.enableBoth(uncertain, "4482"));
            assertEquals("BOTH", uncertain.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0)
                    .getString(DeviceRolePreferences.KEY_MODE, null));
            assertEquals("SUB_ONLY", backing.getString(DeviceRolePreferences.KEY_MODE, null));
            assertEquals(DeviceRolePreferences.Mode.SUB_ONLY, DeviceRolePreferences.get(uncertain));
            assertTrue(ControllerPinManager.isPendingBothEnrollmentFrom(uncertain, DeviceRolePreferences.Mode.SUB_ONLY));
            assertFalse(ControllerPinManager.isConfigured(uncertain));
            assertFalse(ControllerPinManager.verifyLocalDomWorkspace(uncertain, "4482"));
            assertFalse(ControllerPinManager.enableBoth(uncertain, "9871"));
            assertEquals("SUB_ONLY", backing.getString(DeviceRolePreferences.KEY_MODE, null));
            assertTrue(ControllerPinManager.enableBoth(uncertain, "4482"));
            assertTrue(ControllerPinManager.isConfigured(target));
            assertFalse(ControllerPinManager.isDomWorkspaceUnlocked());
            assertTrue(ControllerPinManager.verifyLocalDomWorkspace(target, "4482"));
        } finally {
            if (ControllerPinManager.isPendingBothEnrollmentFrom(uncertain, DeviceRolePreferences.Mode.SUB_ONLY))
                assertTrue(ControllerPinManager.enableBoth(uncertain, "4482"));
            ControllerPinManager.enterSubMode();
        }
    }

    @Test public void pairedRecoveryReusesImplicitBothAndRejectsMalformedRole() {
        assertTrue(backing.edit().putString(DeviceRolePreferences.KEY_MODE, "malformed")
                .remove("controller_pin_salt").remove("controller_pin_hash").putBoolean("both_dom_workspace", true).commit());
        AtomicInteger codes = new AtomicInteger();
        KeyholderProvider owner = new ProbeOwner() {
            @Override public State state() { return State.READY; }
            @Override public ControllerAuthenticator.Result verifyCodeForLocalWorkspaceSetup(String code, BooleanSupplier save) {
                codes.incrementAndGet();
                if (!"845912".equals(code)) return ControllerAuthenticator.Result.INVALID;
                return save.getAsBoolean() ? ControllerAuthenticator.Result.SUCCESS : ControllerAuthenticator.Result.UNAVAILABLE;
            }
        };
        People.installKeyholder(owner);
        assertNull(ControllerPinManager.capturePairedBothPinRecovery(target));
        assertTrue(backing.edit().remove(DeviceRolePreferences.KEY_MODE).commit());
        ControllerPinManager.RecoveryWitness witness = ControllerPinManager.capturePairedBothPinRecovery(target);
        assertNotNull(witness);
        assertEquals(ControllerAuthenticator.Result.INVALID,
                ControllerPinManager.enrollPairedBothPin(target, witness, "4482", "000000"));
        assertTrue(ControllerPinManager.isPairedBothPinRecoveryCurrent(target, witness));
        assertEquals(ControllerAuthenticator.Result.SUCCESS,
                ControllerPinManager.enrollPairedBothPin(target, witness, "4482", "845912"));
        assertEquals(2, codes.get());
        assertFalse(backing.contains(DeviceRolePreferences.KEY_MODE));
        assertFalse(ControllerPinManager.isSessionUnlocked());
        assertFalse(ControllerPinManager.isDomWorkspaceUnlocked());
        assertTrue(ControllerPinManager.verifyLocalDomWorkspace(target, "4482"));
    }

    @Test public void failedProtectionObservationIsCachedAndRechecksSameOwnerOffMain() {
        selectDomOnly();
        AtomicInteger reads = new AtomicInteger();
        AtomicBoolean ready = new AtomicBoolean();
        AtomicBoolean readOnMain = new AtomicBoolean();
        CountDownLatch first = new CountDownLatch(1);
        People.installKeyholder(new ProbeOwner() {
            @Override public State state() { return ready.get() ? State.NONE : State.UNAVAILABLE; }
            @Override public boolean withLocalAuthority(BooleanSupplier work) {
                if (Looper.getMainLooper().isCurrentThread()) readOnMain.set(true);
                reads.incrementAndGet();
                boolean local = ready.get();
                first.countDown();
                return local && work.getAsBoolean();
            }
        });
        await(first);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            for (int attempt = 0; attempt < 30; attempt++) assertFalse(ControllerPinManager.isDomModeActive());
        });
        assertEquals(1, reads.get());
        ready.set(true);
        eventually(ControllerPinManager::isDomModeActive);
        assertEquals(2, reads.get());
        assertFalse(readOnMain.get());
    }

    @Test public void obsoletePositiveCannotOutliveOwnerChange() {
        selectDomOnly();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch complete = new CountDownLatch(1);
        CountDownLatch denied = new CountDownLatch(1);
        People.installKeyholder(new ProbeOwner() {
            @Override public State state() { return State.NONE; }
            @Override public boolean withLocalAuthority(BooleanSupplier work) {
                started.countDown();
                await(complete);
                return work.getAsBoolean();
            }
        });
        try {
            await(started);
            People.installKeyholder(new ProbeOwner() {
                @Override public State state() { return State.READY; }
                @Override public boolean withLocalAuthority(BooleanSupplier work) {
                    denied.countDown();
                    return false;
                }
            });
            assertFalse(ControllerPinManager.isDomModeActive());
        } finally {
            complete.countDown();
        }
        await(denied);
        assertFalse(ControllerPinManager.isDomModeActive());
    }

    @Test public void diagnosticsRefreshesAuthorityWithoutReopening() {
        selectDomOnly();
        assertTrue(backing.edit().putBoolean(
                com.subhub.app.diagnostics.DiagnosticsRepository.PREF_OVERLAY, false).commit());
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch complete = new CountDownLatch(1);
        People.installKeyholder(new ProbeOwner() {
            @Override public State state() { return State.NONE; }
            @Override public boolean withLocalAuthority(BooleanSupplier work) {
                reading.countDown();
                await(complete);
                return work.getAsBoolean();
            }
        });
        try {
            await(reading);
            try (androidx.test.core.app.ActivityScenario<com.subhub.app.diagnostics.DiagnosticsActivity> scenario =
                         androidx.test.core.app.ActivityScenario.launch(com.subhub.app.diagnostics.DiagnosticsActivity.class)) {
                scenario.onActivity(activity -> assertFalse(activity.findViewById(
                        com.subhub.app.R.id.switch_diagnostics_overlay).isEnabled()));
                complete.countDown();
                AtomicBoolean enabled = new AtomicBoolean();
                eventually(() -> {
                    scenario.onActivity(activity -> enabled.set(activity.findViewById(
                            com.subhub.app.R.id.switch_diagnostics_overlay).isEnabled()));
                    return enabled.get();
                });
            }
        } finally {
            complete.countDown();
        }
    }

    @Test public void exportAppearanceWaitsForVerifiedAuthority() {
        selectDomOnly();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch complete = new CountDownLatch(1);
        People.installKeyholder(new ProbeOwner() {
            @Override public State state() { return State.NONE; }
            @Override public boolean withLocalAuthority(BooleanSupplier work) {
                reading.countDown();
                await(complete);
                return work.getAsBoolean();
            }
        });
        try {
            await(reading);
            try (androidx.test.core.app.ActivityScenario<com.subhub.app.capture.export.ExportAppearanceActivity> scenario =
                         androidx.test.core.app.ActivityScenario.launch(com.subhub.app.capture.export.ExportAppearanceActivity.class)) {
                scenario.onActivity(activity -> {
                    assertFalse(activity.isFinishing());
                    assertFalse(hasExportControls(activity));
                });
                complete.countDown();
                AtomicBoolean editing = new AtomicBoolean();
                eventually(() -> {
                    scenario.onActivity(activity -> editing.set(hasExportControls(activity)));
                    return editing.get();
                });
            }
        } finally {
            complete.countDown();
        }
    }

    @Test public void exportAppearanceKeepsExistingPairedAuthorization() {
        ProbeOwner owner = new ProbeOwner() {
            @Override public State state() { return State.READY; }
        };
        People.installKeyholder(owner);
        ControllerPinManager.enterPairedAuthorization(owner);
        try (androidx.test.core.app.ActivityScenario<com.subhub.app.capture.export.ExportAppearanceActivity> scenario =
                     androidx.test.core.app.ActivityScenario.launch(com.subhub.app.capture.export.ExportAppearanceActivity.class)) {
            scenario.onActivity(activity -> assertTrue(hasExportControls(activity)));
        }
    }

    private static boolean hasExportControls(android.app.Activity activity) {
        java.util.ArrayList<android.view.View> matches = new java.util.ArrayList<>();
        activity.findViewById(android.R.id.content).findViewsWithText(matches,
                activity.getString(com.subhub.app.R.string.export_independent_help), android.view.View.FIND_VIEWS_WITH_TEXT);
        return !matches.isEmpty();
    }

    @Test public void positiveProtectionProofRefreshesBeforeIdleExpiry() throws InterruptedException {
        selectDomOnly();
        AtomicInteger reads = new AtomicInteger();
        CountDownLatch refresh = new CountDownLatch(1);
        People.installKeyholder(new ProbeOwner() {
            @Override public State state() { return State.NONE; }
            @Override public boolean withLocalAuthority(BooleanSupplier work) {
                boolean allowed = work.getAsBoolean();
                if (reads.incrementAndGet() == 2) refresh.countDown();
                return allowed;
            }
        });
        eventually(ControllerPinManager::isDomModeActive);
        long oldProofExpiresBy = SystemClock.elapsedRealtime() + 30_100;
        assertTrue("No predicate call should be needed to start renewal", refresh.await(34, TimeUnit.SECONDS));
        SystemClock.sleep(Math.max(0, oldProofExpiresBy - SystemClock.elapsedRealtime()));
        InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> assertTrue(ControllerPinManager.isDomModeActive()));
    }

    private void selectDomOnly() {
        assertTrue(backing.edit().putString(DeviceRolePreferences.KEY_MODE, "DOM_ONLY").commit());
        ControllerPinManager.initialize(target);
        ControllerPinManager.lockNow();
    }

    private static void eventually(BooleanSupplier condition) {
        long deadline = SystemClock.elapsedRealtime() + 6_000;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20);
        assertTrue(condition.getAsBoolean());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue("Owner observation timed out", latch.await(6, TimeUnit.SECONDS));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new AssertionError(stopped);
        }
    }

    private abstract static class ProbeOwner implements KeyholderProvider {
        @Override public String assignedDomName() { return ""; }
        @Override public ControllerAuthenticator.Result verifyCode(String code) {
            return ControllerAuthenticator.Result.UNAVAILABLE;
        }
    }
}
