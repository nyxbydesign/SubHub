package com.subhub.app.censor.android;

import static org.junit.Assert.*;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;

import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Exact owned-emulator Accessibility connection shared by native capture fixtures. */
@SdkSuppress(minSdkVersion = 30)
public abstract class BoundAccessibilityFixture {
    @org.junit.Rule public final org.junit.rules.TestName testName = new org.junit.rules.TestName();
    Instrumentation instrumentation;
    UiAutomation ui;
    Context context;
    ComponentName component;
    String previousServices, previousEnabled;
    private int previousComponent;
    private boolean settingsOwned;
    FixtureServiceConnection.Lease<BoundCensorFixtureService> boundLease;
    File groupEvidenceDirectory;

    @Before public void bindActualNonSuppressedService() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation(); context = instrumentation.getTargetContext();
        assertEquals("Owned-emulator opt-in required", "true",
                InstrumentationRegistry.getArguments().getString("bound_censor_fixture"));
        assertTrue("Not authorized on a phone", android.os.Build.FINGERPRINT.contains("generic")
                || android.os.Build.MODEL.contains("sdk_gphone"));
        component = new ComponentName(context, BoundCensorFixtureService.class);
        String namespace = InstrumentationRegistry.getArguments().getString("native_group_namespace");
        if (namespace != null) {
            assertTrue("Exclusive owned evidence namespace", namespace.matches("[a-z][a-z0-9-]{5,63}"));
            File root = context.getExternalFilesDir("native-group-publication"); assertNotNull(root);
            File run = new File(root, namespace); assertTrue(run.isDirectory() || run.mkdirs());
            assertTrue(testName.getMethodName().matches("[A-Za-z][A-Za-z0-9_]{0,159}"));
            groupEvidenceDirectory = new File(run, testName.getMethodName());
            assertEquals(run.getCanonicalPath(), groupEvidenceDirectory.getCanonicalFile().getParent());
            assertFalse("Never reuse retained case evidence", groupEvidenceDirectory.exists());
            assertTrue(groupEvidenceDirectory.mkdir());
        }
        previousServices = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        previousEnabled = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED);
        previousComponent = context.getPackageManager().getComponentEnabledSetting(component);
        assertFalse("Legacy service must remain inactive", previousServices != null && previousServices.contains("ScreenshotAccessibilityService"));
        assertFalse("Product continuous capture is not in scope", previousServices != null && previousServices.contains("ScreenCapture"));
        assertNull("A prior callback lease must already be retired", BoundCensorFixtureService.CONNECTIONS.currentLease());
        long previousGeneration = BoundCensorFixtureService.CONNECTIONS.lastGeneration();
        ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        settingsOwned = true;
        context.getPackageManager().setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP);
        android.view.accessibility.AccessibilityManager manager = context.getSystemService(android.view.accessibility.AccessibilityManager.class);
        await("Actual installed fixture discovery before enabled-list mutation", () -> manager.getInstalledAccessibilityServiceList().stream()
                .anyMatch(info -> component.equals(new ComponentName(info.getResolveInfo().serviceInfo.packageName, info.getResolveInfo().serviceInfo.name))));
        secure(previousServices == null || previousServices.isEmpty() ? component.flattenToString()
                : previousServices + ":" + component.flattenToString(), 1);
        awaitConnectedFixture(previousGeneration);
        assertBinding();
    }
    @After public void restoreExactOwnedGuestSettings() throws Exception {
        if (!settingsOwned) return;
        FixtureServiceConnection.Lease<BoundCensorFixtureService> closing = boundLease != null
                ? boundLease : BoundCensorFixtureService.CONNECTIONS.currentLease();
        boolean originallyActive = previousComponent == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                && FixtureServiceConnection.activeSelection(previousEnabled, previousServices, component.flattenToString());
        Throwable primaryFailure = null;
        try {
            BoundCensorFixtureService service = closing == null ? null : closing.service;
            if (service != null && service.controller != null) {
                main(service.controller::close);
                await("Controller actual managed closure before settings restore", service.controller::managedResourcesDrained);
            }
            if (!originallyActive) {
                // Removing the component first can disconnect the protocol without lifecycle callbacks.
                List<FixtureServiceConnection.Lease<BoundCensorFixtureService>> targets = BoundCensorFixtureService.CONNECTIONS.closureTargets(closing);
                for (FixtureServiceConnection.Lease<BoundCensorFixtureService> target : targets) {
                    assertEquals("Cleanup remains in the owned fixture process", Process.myPid(), target.service.boundPid);
                    if (target != closing && target.service.controller != null) {
                        main(target.service.controller::close);
                        await("Replacement controller actual managed closure", target.service.controller::managedResourcesDrained);
                    }
                    if (!target.completedSuccessfully()) main(target.service::disableSelf);
                }
                if (targets.isEmpty()) awaitRetiredFixture(closing);
                else for (FixtureServiceConnection.Lease<BoundCensorFixtureService> target : targets) awaitRetiredFixture(target);
            }
        } catch (Exception | Error failure) {
            primaryFailure = failure; throw failure;
        } finally {
            try { restoreFixtureSettingsAndComponent(); }
            catch (Exception | Error restoreFailure) {
                if (primaryFailure == null) throw restoreFailure;
                if (primaryFailure != restoreFailure) primaryFailure.addSuppressed(restoreFailure);
            }
        }
        assertEquals(previousServices, Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES));
        assertEquals(previousEnabled, Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED));
        assertEquals(previousComponent, context.getPackageManager().getComponentEnabledSetting(component));
        if (!originallyActive) {
            awaitRetiredFixture(closing);
        }
        settingsOwned = false;
    }
    private void restoreFixtureSettingsAndComponent() throws Exception {
        Throwable primaryFailure = null;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY);
            }
            secure(previousServices, previousEnabled);
        } catch (Exception | Error failure) {
            primaryFailure = failure; throw failure;
        } finally {
            try { context.getPackageManager().setComponentEnabledSetting(component, previousComponent, PackageManager.DONT_KILL_APP); }
            catch (Exception | Error componentFailure) {
                if (primaryFailure == null) throw componentFailure;
                if (primaryFailure != componentFailure) primaryFailure.addSuppressed(componentFailure);
            }
        }
    }
    void secure(String services, int enabled) {
        secure(services, Integer.toString(enabled));
    }
    void secure(String services, String enabled) {
        ui.adoptShellPermissionIdentity(Manifest.permission.WRITE_SECURE_SETTINGS);
        try {
            try { assertTrue(Settings.Secure.putString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, services)); }
            finally { assertTrue(Settings.Secure.putString(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, enabled)); }
        } finally { ui.dropShellPermissionIdentity(); }
    }
    void assertBinding() {
        FixtureServiceConnection.Snapshot<BoundCensorFixtureService, android.accessibilityservice.AccessibilityServiceInfo> snapshot = connectedSnapshot();
        assertNotNull("Actual registered fixture connection snapshot", snapshot);
        assertSame("A replacement connection cannot satisfy an older fixture", boundLease, snapshot.lease);
    }
    private FixtureServiceConnection.Snapshot<BoundCensorFixtureService, android.accessibilityservice.AccessibilityServiceInfo> connectedSnapshot() {
        return BoundCensorFixtureService.CONNECTIONS.ready(BoundCensorFixtureService::getServiceInfo, (service, info) -> {
            android.content.pm.ResolveInfo resolved = info.getResolveInfo();
            String enabled = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return service.boundPid == Process.myPid() && resolved != null && resolved.serviceInfo != null
                    && component.equals(new ComponentName(resolved.serviceInfo.packageName, resolved.serviceInfo.name))
                    && info.getCanRetrieveWindowContent()
                    && (info.getCapabilities() & android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
                    && (info.flags & android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0
                    && FixtureServiceConnection.activeSelection(
                            Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED),
                            enabled, component.flattenToString())
                    && context.getPackageManager().getComponentEnabledSetting(component) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        });
    }
    void awaitConnectedFixture(long previousGeneration) throws Exception {
        await("Actual complete service connection snapshot", () -> {
            FixtureServiceConnection.Snapshot<BoundCensorFixtureService, android.accessibilityservice.AccessibilityServiceInfo> snapshot = connectedSnapshot();
            if (snapshot == null || snapshot.lease.generation <= previousGeneration) return false;
            boundLease = snapshot.lease; return true;
        });
    }
    void awaitRetiredFixture(FixtureServiceConnection.Lease<BoundCensorFixtureService> lease) throws Exception {
        await("Actual exact-lease callback and protocol unbinding", () -> {
            if (lease != null) assertNull("Fixture lifecycle cleanup failed", lease.failure);
            return (lease == null || (lease.completedSuccessfully() && lease.service.getServiceInfo() == null))
                    && BoundCensorFixtureService.CONNECTIONS.currentLease() == null && BoundCensorFixtureService.current == null;
        });
    }

    static void main(Runnable action) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> { try { action.run(); } catch (Throwable thrown) { failure.set(thrown); } });
        if (failure.get() instanceof RuntimeException) throw (RuntimeException) failure.get();
        if (failure.get() instanceof Error) throw (Error) failure.get();
        if (failure.get() != null) throw new AssertionError(failure.get());
    }
    static void await(String label, BooleanSupplier condition) throws Exception {
        await(label, 15000, condition);
    }
    static void await(String label, long maximumMillis, BooleanSupplier condition) throws Exception {
        long until = SystemClock.uptimeMillis() + maximumMillis;
        while (true) {
            if (condition.getAsBoolean()) return;
            assertTrue(label, SystemClock.uptimeMillis() < until); Thread.sleep(10);
        }
    }
    File directory() {
        if (groupEvidenceDirectory != null) return groupEvidenceDirectory;
        File directory = context.getExternalFilesDir("censor-tap-fixtures-20261011"); assertNotNull(directory);
        assertTrue(directory.isDirectory() || directory.mkdirs()); return directory;
    }
    void save(Bitmap pixels, String label) throws Exception {
        try (FileOutputStream stream = new FileOutputStream(new File(directory(), "native-mask-" + label + "-" + System.nanoTime() + ".png"))) {
            assertTrue(pixels.compress(Bitmap.CompressFormat.PNG, 100, stream));
        }
    }

    <T> T captureDisplay(String label, Function<Bitmap, T> sample) throws Exception {
        CompletableFuture<T> samples = new CompletableFuture<>();
        assertBinding();
        main(() -> boundLease.service.takeScreenshot(Display.DEFAULT_DISPLAY, Runnable::run,
                new AccessibilityService.TakeScreenshotCallback() {
                    @Override public void onSuccess(AccessibilityService.ScreenshotResult result) {
                        T pixels;
                        try (HardwareBuffer buffer = result.getHardwareBuffer()) {
                            Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                            assertNotNull(hardware);
                            try {
                                Bitmap readable = hardware.copy(Bitmap.Config.ARGB_8888, false);
                                assertNotNull(readable);
                                try {
                                    save(readable, label);
                                    pixels = sample.apply(readable);
                                } finally { readable.recycle(); }
                            } finally { hardware.recycle(); }
                        } catch (Exception | AssertionError failure) {
                            samples.completeExceptionally(failure);
                            return;
                        }
                        samples.complete(pixels);
                    }
                    @Override public void onFailure(int errorCode) {
                        samples.completeExceptionally(new AssertionError("Display screenshot failed with code " + errorCode));
                    }
                }));
        return samples.get(8, TimeUnit.SECONDS);
    }

}
