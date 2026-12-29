package com.subhub.app.censor.android;

import static org.junit.Assert.*;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.core.content.FileProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.BuildConfig;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.diagnostics.DiagnosticsRepository;
import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.DetectionEngine;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.ObjectTracker;
import com.subhub.app.detection.TrackedObject;
import com.subhub.app.service.ScreenshotAccessibilityService;
import com.subhub.app.settings.CaptureMethod;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.settings.SettingsRepository;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestName;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Actual service/captures with authored test-client qualification; original model votes remain authoritative. */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 34)
public final class NativeImageSizeAndroidTest {
    @Rule public final TestName testName = new TestName();
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private final String targetPackage = "com.subhub.app.test";
    private UiAutomation ui;
    private ComponentName component;
    private String servicesBefore, enabledBefore;
    private int componentBefore;
    private boolean automationOwned, componentOwned, passed, liveCohort;
    private boolean liveActivationOwned, coldScopeOwned;
    private java.util.Set<String> coldScopeBefore;
    private Map<String, Object> mediaOffSettingsBefore;
    private JSONObject lastLiveDiagnostics;
    private CountDownLatch qualityHeld, qualityRelease, qualityReturned;
    private final AtomicReference<java.util.Map<String, Object>> heldQuality = new AtomicReference<>();
    private final AtomicReference<Throwable> qualityHookFailure = new AtomicReference<>();
    private java.util.function.Consumer<java.util.Map<String, Object>> qualityHook;
    private java.lang.reflect.Field ownedQualityHookField;
    private boolean qualityHookInstalled, lateQualityQualified, coldOcrQualified;
    private FixtureServiceConnection.Lease<BoundCensorFixtureService> lease;
    private NativeImageSizeSnapshotReader reader;
    private boolean metadataInconclusive;
    private File evidence, grantedFile;
    private Uri grantedUri;
    private int command;
    private long lastCapture;
    private final Object sourceOwner = new Object(), sourceConfig = new Object();
    private final JSONArray records = new JSONArray();

    @Before public void bindOwnedService() throws Exception {
        Assume.assumeTrue("Explicit owned-guest opt-in", "true".equals(InstrumentationRegistry.getArguments().getString("image_size_fixture")));
        assertTrue("Debug owned emulator only", BuildConfig.DEBUG && (android.os.Build.HARDWARE.contains("ranchu")
                || android.os.Build.HARDWARE.contains("goldfish")));
        String run = InstrumentationRegistry.getArguments().getString("image_size_run");
        assertTrue("New bounded evidence namespace", run != null && run.matches("[a-z0-9][a-z0-9-]{0,63}"));
        File parent = new File(context.getFilesDir(), "native-image-size/" + run);
        assertTrue(parent.isDirectory() || parent.mkdirs()); evidence = new File(parent, testName.getMethodName());
        assertFalse("Never overwrite retained native evidence", evidence.exists()); assertTrue(evidence.mkdir());
        assertEquals("Separate installed test package", BuildConfig.APPLICATION_ID + ".test", targetPackage);
        android.content.pm.PackageInfo identity = context.getPackageManager().getPackageInfo(targetPackage, PackageManager.GET_SIGNING_CERTIFICATES);
        JSONArray signers = new JSONArray();
        for (android.content.pm.Signature signer : identity.signingInfo.getApkContentsSigners())
            signers.put(hex(MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())));
        save("synthetic-client-identity.json", new JSONObject().put("schemaVersion", 1).put("schemaKey", "synthetic-native-chat-v1")
                .put("package", identity.packageName).put("versionCode", identity.getLongVersionCode())
                .put("versionName", identity.versionName == null ? JSONObject.NULL : identity.versionName)
                .put("currentSignerSha256", signers)
                .put("lastUpdateTime", identity.lastUpdateTime).put("uid", identity.applicationInfo.uid)
                .put("syntheticOnly", true).put("realClientQualified", false).toString(2));
        component = new ComponentName(context, BoundCensorFixtureService.class);
        servicesBefore = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        enabledBefore = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED);
        componentBefore = context.getPackageManager().getComponentEnabledSetting(component);
        if (testName.getMethodName().startsWith("liveLegacy")) {
            liveCohort = true;
            assertTrue("Live fixture requires a separately owned disabled Accessibility baseline", servicesBefore == null || servicesBefore.isEmpty());
            assertTrue("Live fixture cannot replace enabled capture intent", enabledBefore == null || "0".equals(enabledBefore));
            automationOwned = true;
            ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            if ("liveLegacyColdTextOnlyOcrStartsWithoutVisualWarmup".equals(testName.getMethodName())) {
                com.subhub.app.appmode.AppModeManager mode = new com.subhub.app.appmode.AppModeManager(context);
                assertTrue(mode.isArmed()); assertFalse(mode.isAllApps());
                coldScopeBefore = new java.util.LinkedHashSet<>(mode.getIncludedPackages());
                assertEquals(Collections.singleton(targetPackage), coldScopeBefore);
                coldScopeOwned = true;
                instrumentation.runOnMainSync(() -> mode.save(true, Collections.emptySet()));
                assertTrue(mode.getIncludedPackages().isEmpty()); assertFalse(mode.shouldRecognize(targetPackage));
            }
            if ("liveLegacyMediaOffKeepsNativeTextActive".equals(testName.getMethodName())) configureMediaOff(false);
            if ("liveLegacyMediaOffKeepsScreenshotOcrActive".equals(testName.getMethodName())) configureMediaOff(true);
            String product = new ComponentName(context, ScreenshotAccessibilityService.class).flattenToString();
            liveActivationOwned = true;
            secure(product, "1");
            await("Actual product service connects inside this instrumentation process", ScreenshotAccessibilityService::isRunning);
            assertNotNull(livePipeline());
            save("live-activation.json", new JSONObject().put("schemaVersion", 1).put("runnerPid", android.os.Process.myPid())
                    .put("normalSecureActivation", true).put("productComponent", product).put("coldScopeExcludedBeforeActivation", coldScopeOwned)
                    .put("servicesBefore", servicesBefore == null ? JSONObject.NULL : servicesBefore)
                    .put("enabledBefore", enabledBefore == null ? JSONObject.NULL : enabledBefore)
                    .put("servicesAfter", Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
                    .put("enabledAfter", Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED)).toString(2));
            return;
        }
        assertFalse("Reader cohort must not overlap live product recognition", servicesBefore != null && servicesBefore.contains("ScreenshotAccessibilityService"));
        assertNull("Do not replace an incumbent fixture lease", BoundCensorFixtureService.CONNECTIONS.currentLease());
        long generation = BoundCensorFixtureService.CONNECTIONS.lastGeneration();
        // Establish Accessibility before creating any native target Views.
        automationOwned = true;
        ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        componentOwned = true;
        context.getPackageManager().setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
        android.view.accessibility.AccessibilityManager manager = context.getSystemService(android.view.accessibility.AccessibilityManager.class);
        await("Fixture discovered by actual manager", () -> manager.getInstalledAccessibilityServiceList().stream().anyMatch(info ->
                component.equals(new ComponentName(info.getResolveInfo().serviceInfo.packageName, info.getResolveInfo().serviceInfo.name))));
        secure(servicesBefore == null || servicesBefore.isEmpty() ? component.flattenToString() : servicesBefore + ":" + component.flattenToString(), "1");
        await("Exact bound native service callback and protocol", () -> {
            FixtureServiceConnection.Snapshot<BoundCensorFixtureService, AccessibilityServiceInfo> found = BoundCensorFixtureService.CONNECTIONS.ready(
                    BoundCensorFixtureService::getServiceInfo, (service, info) -> service.boundPid == android.os.Process.myPid()
                            && info.getCanRetrieveWindowContent()
                            && (info.getCapabilities() & AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0);
            if (found == null || found.lease.generation <= generation) return false;
            lease = found.lease; return true;
        });
        instrumentation.runOnMainSync(() -> {
            AccessibilityServiceInfo info = lease.service.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            lease.service.setServiceInfo(info);
        });
        await("Actual required structural-fetch flags", () -> (lease.service.getServiceInfo().flags & NativeImageSizePolicy.REQUIRED_NATIVE_FLAGS)
                == NativeImageSizePolicy.REQUIRED_NATIVE_FLAGS);
        reader = new NativeImageSizeSnapshotReader(lease.service);
    }

    @After public void retireAndRestore() throws Exception {
        Throwable cleanup = null;
        // Release executing original-model work before touching any reader, worker, service or UI.
        if (qualityRelease != null) qualityRelease.countDown();
        try { clearQualityHook(); } catch (Exception | Error failure) { cleanup = failure; }
        try {
            if (reader != null) reader.close();
            if (ui != null) {
                Intent finish = fixtureIntent(); finish.putExtra("finish", true); start(finish);
                await("Separate synthetic window retired", () -> !fixtureVisible());
            }
            if (lease != null && !lease.completedSuccessfully()) {
                instrumentation.runOnMainSync(lease.service::disableSelf);
                await("Exact service lease unbound through lifecycle", () -> lease.completedSuccessfully()
                        && lease.service.getServiceInfo() == null && BoundCensorFixtureService.CONNECTIONS.currentLease() == null);
                assertNull(lease.failure);
            }
        } catch (Exception | Error failure) { if (cleanup == null) cleanup = failure; else cleanup.addSuppressed(failure); }
        finally {
            boolean disconnectReturned = false;
            if (automationOwned) {
                try {
                    ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY);
                    disconnectReturned = true;
                    secure(servicesBefore, enabledBefore);
                    if (liveActivationOwned) await("Owned product service retires after exact disabled baseline restore", () -> !ScreenshotAccessibilityService.isRunning());
                } catch (Exception | Error failure) { if (cleanup == null) cleanup = failure; else cleanup.addSuppressed(failure); }
            }
            if (componentOwned) {
                try { context.getPackageManager().setComponentEnabledSetting(component, componentBefore, PackageManager.DONT_KILL_APP); }
                catch (Exception | Error failure) { if (cleanup == null) cleanup = failure; else cleanup.addSuppressed(failure); }
            }
            if (mediaOffSettingsBefore != null) {
                try { restoreMediaOff(); }
                catch (Exception | Error failure) { if (cleanup == null) cleanup = failure; else cleanup.addSuppressed(failure); }
            }
            boolean coldScopeRestored = !coldScopeOwned;
            JSONArray coldScopeAfter = null;
            if (coldScopeOwned) {
                try {
                    com.subhub.app.appmode.AppModeManager mode = new com.subhub.app.appmode.AppModeManager(context);
                    instrumentation.runOnMainSync(() -> mode.save(true, coldScopeBefore));
                    coldScopeAfter = new JSONArray(mode.getIncludedPackages());
                    coldScopeRestored = mode.isArmed() && !mode.isAllApps() && coldScopeBefore.equals(mode.getIncludedPackages());
                    assertTrue("Exact owned cold scope restored after service shutdown", coldScopeRestored);
                } catch (Exception | Error failure) { if (cleanup == null) cleanup = failure; else cleanup.addSuppressed(failure); }
            }
            String servicesAfter = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            String enabledAfter = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED);
            int componentAfter = component == null ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    : context.getPackageManager().getComponentEnabledSetting(component);
            boolean restored = (!automationOwned || disconnectReturned) && coldScopeRestored
                    && (component == null || (java.util.Objects.equals(servicesBefore, servicesAfter)
                    && java.util.Objects.equals(enabledBefore, enabledAfter) && componentBefore == componentAfter));
            if (evidence != null) {
                try {
                    save("accessibility-restoration.json", new JSONObject().put("schemaVersion", 1)
                            .put("automationOwned", automationOwned).put("componentOwned", componentOwned)
                            .put("disconnectRequestedFlags", automationOwned ? UiAutomation.FLAG_DONT_USE_ACCESSIBILITY : JSONObject.NULL)
                            .put("disconnectReturned", disconnectReturned)
                            .put("liveActivationOwned", liveActivationOwned).put("liveServiceRunningAfterRestore", ScreenshotAccessibilityService.isRunning())
                            .put("coldScopeOwned", coldScopeOwned).put("coldScopeRestored", coldScopeRestored)
                            .put("coldScopeBefore", coldScopeBefore == null ? JSONObject.NULL : new JSONArray(coldScopeBefore))
                            .put("coldScopeAfter", coldScopeAfter == null ? JSONObject.NULL : coldScopeAfter)
                            .put("servicesBefore", servicesBefore == null ? JSONObject.NULL : servicesBefore)
                            .put("servicesAfter", servicesAfter == null ? JSONObject.NULL : servicesAfter)
                            .put("enabledBefore", enabledBefore == null ? JSONObject.NULL : enabledBefore)
                            .put("enabledAfter", enabledAfter == null ? JSONObject.NULL : enabledAfter)
                            .put("componentBefore", componentBefore).put("componentAfter", componentAfter)
                            .put("restored", restored).put("cleanupFailure", cleanup == null ? JSONObject.NULL : cleanup.getClass().getName()).toString(2));
                } catch (Exception | Error failure) { if (cleanup == null) cleanup = failure; else cleanup.addSuppressed(failure); }
            }
            if (grantedUri != null) context.revokeUriPermission(grantedUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            boolean copiedPhotoRetired = grantedFile == null;
            if (grantedFile != null && cleanup == null) {
                File exports = new File(context.getCacheDir(), "censor-lab/exports");
                assertEquals("Only the exact task-created grant copy is disposable", exports.getCanonicalPath(), grantedFile.getCanonicalFile().getParent());
                copiedPhotoRetired = !grantedFile.exists() || grantedFile.delete();
                assertTrue("Retire grant copy after fixture closure; retain root-owned staged original", copiedPhotoRetired);
            }
            if (evidence != null) save("result.json", new JSONObject().put("schemaVersion", 1).put("method", testName.getMethodName())
                    .put("nativeAssertionsPassed", passed).put("rawSettingsRestored", restored)
                    .put("qualificationVerdict", metadataInconclusive ? "INCONCLUSIVE_METADATA_UNKNOWN" : passed ? "SYNTHETIC_CONTRACT_PASSED" : "NOT_QUALIFIED")
                    .put("syntheticOnly", true).put("realClientQualified", false).put("schemaRetired", true)
                    .put("fixtureLeaseRetired", lease == null || lease.completedSuccessfully()).put("records", records)
                    .put("copiedPhotoRetired", copiedPhotoRetired)
                    .put("boundReaderOnly", !liveCohort).put("liveLegacyConsumerQualified", liveCohort && passed)
                    .put("lateQualityBoundaryQualified", lateQualityQualified).put("coldOcrBoundaryQualified", coldOcrQualified).put("lastLiveDiagnostics", lastLiveDiagnostics == null ? JSONObject.NULL : lastLiveDiagnostics)
                    .put("batteryMeasured", false)
                    .put("cleanupFailure", cleanup == null ? JSONObject.NULL : cleanup.getClass().getName()).toString(2));
            assertTrue("Exact pre-test Accessibility settings restored", restored);
        }
        if (cleanup instanceof Error) throw (Error) cleanup;
        if (cleanup instanceof Exception) throw (Exception) cleanup;
    }

    private void configureMediaOff(boolean screenshotOcr) {
        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put(AppModeManager.KEY_ARMED, true);
        overrides.put(AppModeManager.KEY_CENSOR_ALL_APPS, false);
        overrides.put(AppModeManager.KEY_CENSOR_PACKAGES, Set.of(targetPackage));
        overrides.put(FeatureModuleManager.KEY_CENSOR_ENABLED, true);
        overrides.put(SettingsRepository.KEY_CAPTURE_METHOD, CaptureMethod.APP_MODE.preferenceValue());
        overrides.put(SettingsRepository.KEY_ENABLED_CATEGORIES, Set.of());
        overrides.put(SettingsRepository.KEY_TEXT_SMUT_ENABLED, true);
        if (screenshotOcr) overrides.put(SettingsRepository.KEY_DETECTION_PRESET, "high");

        SharedPreferences settings = new SettingsRepository(context).preferences();
        Map<String, ?> before = settings.getAll();
        mediaOffSettingsBefore = new LinkedHashMap<>();
        SharedPreferences.Editor edit = settings.edit();
        overrides.forEach((key, value) -> {
            mediaOffSettingsBefore.put(key, before.get(key));
            putFixtureSetting(edit, key, value);
        });
        assertTrue(edit.commit());
        assertTrue(new AppModeManager(context).shouldRecognize(targetPackage));
    }

    private void restoreMediaOff() {
        SharedPreferences settings = new SettingsRepository(context).preferences();
        SharedPreferences.Editor restore = settings.edit();
        mediaOffSettingsBefore.forEach((key, value) -> putFixtureSetting(restore, key, value));
        assertTrue(restore.commit());
        Map<String, ?> after = settings.getAll();
        mediaOffSettingsBefore.forEach((key, value) -> assertEquals(value, after.get(key)));
    }

    @SuppressWarnings("unchecked")
    private static void putFixtureSetting(SharedPreferences.Editor editor, String key, Object value) {
        if (value == null) editor.remove(key);
        else if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
        else if (value instanceof String) editor.putString(key, (String) value);
        else if (value instanceof Set<?>) editor.putStringSet(key, (Set<String>) value);
        else throw new AssertionError("Unexpected owned fixture setting type");
    }

    @Test public void liveLegacyMediaOffKeepsScreenshotOcrActive() throws Exception {
        show("ocr-text", null, true);
        await("Real screenshot OCR publishes with Media Off", 30000, () -> {
            JSONObject ocr = coldOcrDiagnostics();
            return ocr.optLong("ocrRuns") >= 2 && ocr.optInt("lastOcrStable") > 0
                    && liveDiagnostics().optInt("textTracks") > 0;
        });
        JSONObject image = liveDiagnostics(), ocr = coldOcrDiagnostics();
        JSONArray tracks = actualOcrTextTracks();
        records.put(new JSONObject().put("phase", "media-off-ocr").put("diagnostics", image)
                .put("ocr", ocr).put("tracks", tracks));
        assertTrue(tracks.length() > 0);
        assertEquals(0, ocr.getInt("accessibilityCandidates"));
        assertTrue(image.getLong("fastSequence") > 0L);
        assertEquals(0L, image.getLong("decisions"));
        assertFalse(image.getBoolean("firstVisualFramePublished"));
        assertEquals(0L, image.getLong("sharedSrgbHardwareCopies"));
        assertNull(field(livePipeline(), "fastDetector"));
        assertNull(field(livePipeline(), "detector"));
        passed = true;
    }

    @Test public void liveLegacyMediaOffKeepsNativeTextActive() throws Exception {
        String begin = "NATIVE_IMAGE_MEDIA_OFF phase=BEGIN", end = "NATIVE_IMAGE_MEDIA_OFF phase=END";
        android.util.Log.i("NativeImageSizeFixture", begin);
        // The large image is visible and above the policy's size threshold. Media Off is decisive.
        show("large", null, true);
        await("Real Accessibility text publishes with Media Off", 20000, () -> {
            JSONObject state = liveDiagnostics();
            return state.optBoolean("active") && state.optInt("textTracks") > 0;
        });
        JSONObject state = liveDiagnostics();
        android.util.Log.i("NativeImageSizeFixture", end);
        JSONArray runs = nativeRowsSince(begin, end);
        records.put(new JSONObject().put("phase", "explicit-media-off").put("diagnostics", state).put("visualRuns", runs));
        assertEquals(0, state.getInt("visualTracks"));
        assertFalse(state.getBoolean("firstVisualFramePublished"));
        assertEquals(0, state.getLong("decisions"));
        assertEquals(0, runs.length());
        assertNull("Text-only capture required no fast visual model", field(livePipeline(), "fastDetector"));
        assertNull("Text-only capture required no quality model", field(livePipeline(), "detector"));
        passed = true;
    }

    @Test public void nativeWindowScopeDiagnosticRecordsBoundServiceAndRequestedWindow() throws Exception {
        Bundle frame = show("text", null, false);
        JSONArray cleanup = new JSONArray();
        JSONObject beforeUi = windowUiWitness(cleanup, "before");
        Integer requested = beforeUi.optBoolean("matchesExpectedPackage") && !beforeUi.isNull("windowId")
                && beforeUi.getInt("windowId") >= 0 ? beforeUi.getInt("windowId") : null;
        NativeImageSizeSnapshot original = null;
        if (requested != null) {
            int selectedCommand = command;
            NativeImageSizeSnapshot.Source source = new NativeImageSizeSnapshot.Source(sourceOwner, sourceConfig,
                    1, selectedCommand, selectedCommand, 0);
            // One original read precedes every additional context/window witness; no primer or retry.
            original = reader.read(source, targetPackage, requested, () -> command == selectedCommand,
                    SystemClock.uptimeMillis() + NativeImageSizeSnapshotReader.MAXIMUM_READ_MS);
        }
        JSONObject contextWitness = boundWindowContextWitness(cleanup, requested);
        JSONObject afterUi = windowUiWitness(cleanup, "after");
        JSONObject diagnostic = new JSONObject().put("schemaVersion", 1).put("diagnosticOnly", true)
                .put("syntheticOnly", true).put("realClientQualified", false).put("activationQualified", false)
                .put("batteryMeasured", false).put("expectedPackage", targetPackage).put("fixtureMode", "text")
                .put("fixtureCommand", command).put("fixtureFrameSerial", frame.getLong("frameSerial"))
                .put("fixtureCommittedMs", frame.getLong("committedAt"))
                .put("requestedWindowId", requested == null ? JSONObject.NULL : requested)
                .put("uiBeforeOriginalRead", beforeUi).put("originalRead", original == null ? JSONObject.NULL : snapshot(original))
                .put("originalReadSkippedReason", requested == null ? "NO_ACTUAL_TARGET_ROOT" : JSONObject.NULL)
                .put("maximumOriginalReads", 1).put("actualOriginalReads", original == null ? 0 : 1)
                .put("contextAfterOriginalRead", contextWitness).put("uiAfterContext", afterUi)
                .put("observationsSimultaneous", false).put("laterWitnessReclassifiesOriginalRead", false)
                .put("scopeEligibilityAsserted", false).put("cleanupFailures", cleanup);
        records.put(new JSONObject().put("phase", "window-scope-diagnostic").put("diagnostic", diagnostic));
        save("window-scope-diagnostic.json", diagnostic.toString(2));
        assertEquals("All actually acquired diagnostic handles retired", 0, cleanup.length());
        passed = true; // Diagnostic collection only; no nonnull scope, image policy or model result is required.
    }

    private JSONObject windowUiWitness(JSONArray cleanup, String phase) throws Exception {
        long started = SystemClock.uptimeMillis();
        JSONObject facts = new JSONObject().put("startedMs", started).put("rootPresent", false)
                .put("package", JSONObject.NULL).put("class", JSONObject.NULL).put("windowId", JSONObject.NULL)
                .put("bounds", JSONObject.NULL).put("matchesExpectedPackage", false).put("exceptionClass", JSONObject.NULL);
        AccessibilityNodeInfo root = null;
        try {
            root = ui.getRootInActiveWindow();
            if (root != null) {
                facts.put("rootPresent", true); CharSequence name = root.getPackageName(), kind = root.getClassName();
                android.graphics.Rect bounds = new android.graphics.Rect(); root.getBoundsInScreen(bounds);
                facts.put("package", name == null ? JSONObject.NULL : name.toString())
                        .put("class", kind == null ? JSONObject.NULL : kind.toString()).put("windowId", root.getWindowId())
                        .put("bounds", new JSONArray(new int[]{bounds.left, bounds.top, bounds.right, bounds.bottom}))
                        .put("matchesExpectedPackage", name != null && targetPackage.contentEquals(name));
            }
        } catch (RuntimeException error) { facts.put("exceptionClass", error.getClass().getName()); }
        finally {
            if (root != null) try { root.recycle(); }
            catch (RuntimeException error) { cleanup.put(new JSONObject().put("role", "ui-" + phase).put("exceptionClass", error.getClass().getName())); }
        }
        return facts.put("finishedMs", SystemClock.uptimeMillis());
    }

    @SuppressWarnings("deprecation")
    private JSONObject boundWindowContextWitness(JSONArray cleanup, Integer requestedWindowId) throws Exception {
        long started = SystemClock.uptimeMillis();
        JSONObject facts = new JSONObject().put("startedMs", started).put("serviceClass", lease.service.getClass().getName())
                .put("boundPid", lease.service.boundPid).put("leaseGeneration", lease.generation)
                .put("onMainThread", Looper.myLooper() == Looper.getMainLooper())
                .put("infoPresent", false).put("flags", JSONObject.NULL).put("capabilities", JSONObject.NULL)
                .put("canRetrieveWindowContent", JSONObject.NULL).put("eventTypes", JSONObject.NULL)
                .put("packageNames", JSONObject.NULL).put("packageNamesIsNull", JSONObject.NULL).put("packageNamesRestricted", JSONObject.NULL)
                .put("packageNamesCount", JSONObject.NULL).put("packageNamesLimitExceeded", false).put("maximumPackageNames", 32)
                .put("infoExceptionClass", JSONObject.NULL)
                .put("windowManagerPresent", false).put("displayPresent", false).put("displayId", JSONObject.NULL)
                .put("realWidth", JSONObject.NULL).put("realHeight", JSONObject.NULL).put("densityDpi", JSONObject.NULL)
                .put("metricsExceptionClass", JSONObject.NULL);
        long infoStarted = SystemClock.uptimeMillis();
        try {
            AccessibilityServiceInfo info = lease.service.getServiceInfo();
            if (info != null) {
                facts.put("infoPresent", true).put("flags", info.flags).put("capabilities", info.getCapabilities())
                        .put("canRetrieveWindowContent", info.getCanRetrieveWindowContent()).put("eventTypes", info.eventTypes)
                        .put("packageNamesIsNull", info.packageNames == null).put("packageNamesRestricted", info.packageNames != null)
                        .put("packageNamesCount", info.packageNames == null ? JSONObject.NULL : info.packageNames.length);
                if (info.packageNames != null) {
                    boolean bounded = info.packageNames.length <= 32;
                    if (bounded) for (String name : info.packageNames) if (name != null && name.length() > 256) bounded = false;
                    facts.put("packageNamesLimitExceeded", !bounded);
                    if (bounded) facts.put("packageNames", new JSONArray(java.util.Arrays.asList(info.packageNames)));
                }
            }
        } catch (RuntimeException error) { facts.put("infoExceptionClass", error.getClass().getName()); }
        facts.put("infoStartedMs", infoStarted).put("infoFinishedMs", SystemClock.uptimeMillis());
        long metricsStarted = SystemClock.uptimeMillis();
        try {
            android.view.WindowManager manager = lease.service.getSystemService(android.view.WindowManager.class);
            facts.put("windowManagerPresent", manager != null);
            if (manager != null) {
                android.view.Display display = manager.getDefaultDisplay(); facts.put("displayPresent", display != null);
                if (display != null) {
                    android.util.DisplayMetrics metrics = new android.util.DisplayMetrics(); display.getRealMetrics(metrics);
                    facts.put("displayId", display.getDisplayId()).put("realWidth", metrics.widthPixels)
                            .put("realHeight", metrics.heightPixels).put("densityDpi", metrics.densityDpi);
                }
            }
        } catch (RuntimeException error) { facts.put("metricsExceptionClass", error.getClass().getName()); }
        facts.put("metricsStartedMs", metricsStarted).put("metricsFinishedMs", SystemClock.uptimeMillis());
        JSONArray descriptors = new JSONArray(); java.util.List<android.view.accessibility.AccessibilityWindowInfo> windows = null;
        long windowsStarted = SystemClock.uptimeMillis();
        long deadline = windowsStarted + NativeImageSizeSnapshotReader.MAXIMUM_READ_MS;
        String status = "RECORDED";
        facts.put("windowsStartedMs", windowsStarted).put("windowCount", JSONObject.NULL).put("windowsExceptionClass", JSONObject.NULL)
                .put("maximumWindows", AccessibilityWindowReader.MAXIMUM_WINDOWS).put("windowWitnessBudgetMs", NativeImageSizeSnapshotReader.MAXIMUM_READ_MS);
        try {
            windows = lease.service.getWindows();
            if (windows == null) status = "NULL_LIST";
            else {
                facts.put("windowCount", windows.size());
                if (windows.size() > AccessibilityWindowReader.MAXIMUM_WINDOWS) status = "OVER_MAXIMUM_WINDOWS";
                else for (int index = 0; index < windows.size(); index++) {
                    if (SystemClock.uptimeMillis() >= deadline) { status = "INCOMPLETE_WITNESS_BUDGET"; break; }
                    android.view.accessibility.AccessibilityWindowInfo window = windows.get(index);
                    JSONObject entry = new JSONObject().put("index", index).put("startedMs", SystemClock.uptimeMillis())
                            .put("windowPresent", window != null).put("id", JSONObject.NULL).put("type", JSONObject.NULL)
                            .put("displayId", JSONObject.NULL).put("active", JSONObject.NULL).put("focused", JSONObject.NULL)
                            .put("layer", JSONObject.NULL).put("bounds", JSONObject.NULL).put("rootPresent", false)
                            .put("rootPackage", JSONObject.NULL).put("rootWindowId", JSONObject.NULL).put("rootClass", JSONObject.NULL)
                            .put("rootReadAttempted", false).put("rootStartedMs", JSONObject.NULL).put("rootFinishedMs", JSONObject.NULL)
                            .put("rootExceptionClass", JSONObject.NULL).put("exceptionClass", JSONObject.NULL);
                    try {
                        if (window != null) {
                            android.graphics.Rect bounds = new android.graphics.Rect(); window.getBoundsInScreen(bounds);
                            entry.put("id", window.getId()).put("type", window.getType()).put("displayId", window.getDisplayId())
                                    .put("active", window.isActive()).put("focused", window.isFocused()).put("layer", window.getLayer())
                                    .put("bounds", new JSONArray(new int[]{bounds.left, bounds.top, bounds.right, bounds.bottom}));
                        }
                    } catch (RuntimeException error) { entry.put("exceptionClass", error.getClass().getName()); }
                    descriptors.put(entry.put("finishedMs", SystemClock.uptimeMillis()));
                }
            }
            for (int index = 0; index < descriptors.length(); index++) {
                JSONObject entry = descriptors.getJSONObject(index);
                if (requestedWindowId == null || entry.isNull("id") || entry.getInt("id") != requestedWindowId
                        || entry.isNull("type") || entry.getInt("type") != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (SystemClock.uptimeMillis() >= deadline) { status = "INCOMPLETE_WITNESS_BUDGET"; break; }
                AccessibilityNodeInfo root = null;
                entry.put("rootReadAttempted", true).put("rootStartedMs", SystemClock.uptimeMillis());
                try {
                    root = windows.get(entry.getInt("index")).getRoot(); entry.put("rootPresent", root != null);
                    if (root != null) {
                        CharSequence name = root.getPackageName(), kind = root.getClassName();
                        entry.put("rootPackage", name == null ? JSONObject.NULL : name.toString())
                                .put("rootWindowId", root.getWindowId()).put("rootClass", kind == null ? JSONObject.NULL : kind.toString());
                    }
                } catch (RuntimeException error) { entry.put("rootExceptionClass", error.getClass().getName()); }
                finally {
                    if (root != null) try { root.recycle(); }
                    catch (RuntimeException error) { cleanup.put(new JSONObject().put("role", "window-root").put("index", index).put("exceptionClass", error.getClass().getName())); }
                    entry.put("rootFinishedMs", SystemClock.uptimeMillis());
                }
                break; // Only one exact requested application root; never read other/system roots.
            }
        } catch (RuntimeException error) { status = "API_EXCEPTION"; facts.put("windowsExceptionClass", error.getClass().getName()); }
        finally {
            if (windows != null) for (int index = 0; index < windows.size(); index++) {
                android.view.accessibility.AccessibilityWindowInfo window = windows.get(index);
                if (window != null) try { window.recycle(); }
                catch (RuntimeException error) { cleanup.put(new JSONObject().put("role", "window").put("index", index).put("exceptionClass", error.getClass().getName())); }
            }
        }
        return facts.put("windows", descriptors).put("windowReadStatus", status).put("windowsFinishedMs", SystemClock.uptimeMillis())
                .put("finishedMs", SystemClock.uptimeMillis());
    }

    @Test public void nativeAtomicAcquisitionTransfersOrRetiresActualRoot() throws Exception {
        show("text", null, false);
        JSONArray cleanup = new JSONArray(); JSONObject witness = windowUiWitness(cleanup, "atomic-start");
        save("atomic-window-witness.json", witness.toString(2));
        records.put(new JSONObject().put("phase", "atomic-window").put("witness", witness));
        assertEquals("Actual UI witness handles retired", 0, cleanup.length());
        assertTrue("Actual authored package before ownership controls", witness.getBoolean("matchesExpectedPackage"));
        int window = witness.getInt("windowId"); assertTrue(window >= 0);
        for (String mode : new String[]{"normal", "close-at-acquired", "throw-at-acquired"}) {
            JSONObject facts = atomicOwnershipCase(mode, window);
            records.put(new JSONObject().put("phase", mode).put("facts", facts));
            save("atomic-" + mode + ".json", facts.toString(2));
            assertEquals("Exactly one real post-acquisition callback", 1, facts.getInt("acquiredCallbacks"));
            assertEquals("Root read stays counted through acquired callback", 1, facts.getInt("activeAtAcquired"));
            assertEquals("Actual read ended after transfer/refusal", 0, facts.getInt("activeAfter"));
            assertFalse("No failed platform disposal", facts.getBoolean("cleanupFailed"));
            assertTrue("Reader is closed and actually reports drained", facts.getBoolean("managedDrain"));
            assertTrue("Expected branch/failure completed", facts.getBoolean("expectedOutcome"));
            if ("normal".equals(mode)) {
                assertTrue("Transferred actual root remains usable by its caller", facts.getBoolean("rootRefreshSucceeded"));
                assertTrue("Returned descriptor/tree/root identity agree", facts.getBoolean("actualIdentityMatched"));
                assertTrue("Caller released the actual transferred tree", facts.getBoolean("releaseReturned"));
            } else {
                assertFalse("Adverse acquisition must not transfer a tree", facts.getBoolean("returnedTree"));
                if ("close-at-acquired".equals(mode)) assertFalse("Close cannot drain the in-flight acquired read", facts.getBoolean("drainInsideClose"));
            }
        }
        passed = true;
    }

    private JSONObject atomicOwnershipCase(String mode, int requestedWindow) throws Exception {
        long started = SystemClock.uptimeMillis();
        java.util.concurrent.atomic.AtomicInteger callbacks = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger activeAtAcquired = new java.util.concurrent.atomic.AtomicInteger(-1);
        java.util.concurrent.atomic.AtomicBoolean drainInsideClose = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicReference<AccessibilityWindowReader> owner = new AtomicReference<>();
        IllegalStateException sentinel = new IllegalStateException("Synthetic actual-root acquisition failure");
        AccessibilityWindowReader windows = new AccessibilityWindowReader(lease.service, () -> {
            callbacks.incrementAndGet(); activeAtAcquired.set(owner.get().activeReadCount());
            if ("close-at-acquired".equals(mode)) { owner.get().close(); drainInsideClose.set(owner.get().managedResourcesDrained()); }
            if ("throw-at-acquired".equals(mode)) throw sentinel;
        });
        owner.set(windows);
        AccessibilityWindowReader.OpenedWindow opened = null;
        Throwable failure = null, releaseFailure = null;
        boolean returned = false, refreshed = false, identity = false, releaseReturned = false;
        try {
            opened = windows.observeAndOpen(targetPackage, requestedWindow, command);
            returned = opened != null;
            if (opened != null) {
                refreshed = opened.tree.root.refresh();
                identity = opened.window.id == requestedWindow && opened.tree.windowId == requestedWindow
                        && opened.tree.root.getWindowId() == requestedWindow && targetPackage.equals(opened.window.packageName)
                        && targetPackage.equals(opened.tree.packageName) && targetPackage.contentEquals(opened.tree.root.getPackageName())
                        && opened.tree.contentGeneration == command && opened.tree.width == opened.window.displayWidth
                        && opened.tree.height == opened.window.displayHeight;
            }
        } catch (RuntimeException | Error error) { failure = error; }
        finally {
            if (opened != null) try { windows.release(opened.tree); releaseReturned = true; }
            catch (RuntimeException | Error error) { releaseFailure = error; }
            windows.close();
        }
        boolean expected = "normal".equals(mode) ? returned && failure == null && releaseFailure == null
                : "close-at-acquired".equals(mode) ? !returned && failure == null && releaseFailure == null
                : !returned && failure == sentinel && releaseFailure == null;
        return new JSONObject().put("schemaVersion", 1).put("mode", mode).put("startedMs", started)
                .put("finishedMs", SystemClock.uptimeMillis()).put("requestedWindowId", requestedWindow)
                .put("contentGeneration", command).put("acquiredCallbacks", callbacks.get()).put("activeAtAcquired", activeAtAcquired.get())
                .put("returnedTree", returned).put("rootRefreshSucceeded", refreshed).put("actualIdentityMatched", identity)
                .put("releaseReturned", releaseReturned).put("activeAfter", windows.activeReadCount())
                .put("cleanupFailed", windows.cleanupFailed()).put("managedDrain", windows.managedResourcesDrained())
                .put("drainInsideClose", drainInsideClose.get()).put("expectedOutcome", expected)
                .put("failureClass", failure == null ? JSONObject.NULL : failure.getClass().getName())
                .put("sameThrownSentinel", failure == sentinel).put("releaseFailureClass", releaseFailure == null ? JSONObject.NULL : releaseFailure.getClass().getName())
                .put("onMainThread", Looper.myLooper() == Looper.getMainLooper())
                .put("platformRecycleInvalidationAsserted", false).put("modelOrPolicyAcceptanceAsserted", false);
    }

    @Test public void windowReadbackMatchesSoftwareAndRetiresScratch() throws Exception {
        try (Observation frame = observe("large", null)) {
            assertNotNull(frame.bitmap);
            assertTrue(records.getJSONObject(records.length() - 1).getBoolean("directVerified"));
        }
        passed = true;
    }

    @Test public void windowBufferReportsItsOwnReadbackCapabilities() throws Exception {
        try (Observation observation = observe("text", null)) {
            JSONObject capture = records.getJSONObject(records.length() - 1);
            assertEquals(observation.bitmap.getWidth(), capture.getInt("bufferWidth"));
            assertEquals(observation.bitmap.getHeight(), capture.getInt("bufferHeight"));
            assertEquals(1, capture.getInt("bufferLayers"));
            assertTrue(capture.getInt("bufferFormat") > 0);
            assertTrue(capture.has("bufferUsage"));
            assertTrue(capture.has("bufferSrgb"));
        }
        passed = true;
    }

    @Test public void nativeSmallViewsAndWholePaddedImagesUseActualWindowCapture() throws Exception {
        try (Observation text = observe("text", null)) {
            requireStableMetadata(text);
            assertEquals("Small native images and ordinary text remain below the visual-model threshold",
                    NativeImageSizePolicy.Decision.TEXT_ONLY_BELOW_MINIMUM, text.result.decision);
            assertEquals("The real small avatar is counted without semantic client roles", 1, text.result.imageCount);
            assertTrue("Actual standalone glyph View exceeds the whole-image size cutoff",
                    text.frame.getInt("emojiWidth") >= text.result.minimumSourceSide
                            && text.frame.getInt("emojiHeight") >= text.result.minimumSourceSide);
        }
        try (Observation small = observe("small", null)) {
            requireStableMetadata(small);
            assertEquals(NativeImageSizePolicy.Decision.TEXT_ONLY_BELOW_MINIMUM, small.result.decision);
            assertEquals(2, small.result.imageCount);
        }
        try (Observation button = observe("button", null)) {
            requireStableMetadata(button);
            assertEquals(NativeImageSizePolicy.Decision.TEXT_ONLY_BELOW_MINIMUM, button.result.decision);
        }
        try (Observation large = observe("large", null)) {
            requireStableMetadata(large);
            assertEquals(NativeImageSizePolicy.Decision.ANALYZE_WHOLE_IMAGE, large.result.decision);
        }
        try (Observation padded = observe("padded", null)) {
            requireStableMetadata(padded);
            assertEquals("Whole native image bounds retain analysis despite tiny matching-background pixels",
                    NativeImageSizePolicy.Decision.ANALYZE_WHOLE_IMAGE, padded.result.decision);
        }
        passed = true;
    }

    @Test public void clippedAndOpaqueSurfacesRetainOriginalImageAnalysis() throws Exception {
        try (Observation clipped = observe("clipped", null)) {
            requireStableMetadata(clipped);
            assertTrue(clipped.result.requiresImageAnalysis());
            int[] full = clipped.frame.getIntArray("imageFullScreen"), visible = clipped.frame.getIntArray("imageVisibleScreen");
            assertNotNull(full); assertNotNull(visible); assertTrue("Actual parent clipping witness", full[3] - full[1] > visible[3] - visible[1]);
        }
        try (Observation canvas = observe("canvas", null)) {
            requireStableMetadata(canvas);
            assertEquals(NativeImageSizePolicy.Decision.UNKNOWN_ANALYZE, canvas.result.decision);
        }
        try (Observation web = observe("web", null)) {
            requireStableMetadata(web);
            assertEquals(NativeImageSizePolicy.Decision.UNKNOWN_ANALYZE, web.result.decision);
        }
        passed = true;
    }

    @Test public void attachmentArrivalInvalidatesEarlierTextOnlySource() throws Exception {
        try (Observation arrival = observe("text", null, "large")) {
            // Source revision comes from the second actual Activity command/frame, not a forged clock.
            if (!arrival.before.completeReportedTree() || !arrival.after.completeReportedTree()) {
                metadataInconclusive = true;
                Assume.assumeTrue("INCONCLUSIVE_METADATA_UNKNOWN on actual attachment arrival", false);
            }
            assertEquals(NativeImageSizePolicy.Decision.UNKNOWN_ANALYZE, arrival.result.decision);
            assertEquals(NativeImageSizePolicy.Reason.SOURCE_CHANGED, arrival.result.reason);
            assertTrue(arrival.frame.getInt("imageWidth") > arrival.result.minimumSourceSide);
        }
        passed = true;
    }

    @Test public void genericCustomCanvasRetainsOriginalAnalysisWithoutClientAuthority() throws Exception {
        try (Observation unknown = observe("canvas", null)) {
            requireStableMetadata(unknown);
            assertEquals(NativeImageSizePolicy.Decision.UNKNOWN_ANALYZE, unknown.result.decision);
        }
        passed = true;
    }

    @Test public void genericOpaqueTextAndCustomSubtreesRetainAnalysis() throws Exception {
        for (String mode : new String[]{"textured-text-background", "compound-image-text", "large-unknown-subtree", "opaque-text"}) {
            try (Observation unsupported = observe(mode, null)) {
                if (mode.equals("textured-text-background") || mode.equals("compound-image-text")) {
                    int[] view = unsupported.frame.getIntArray("textDecorationViewScreen"), decoration = unsupported.frame.getIntArray("textDecorationLocal");
                    assertNotNull(view); assertNotNull(decoration);
                    JSONObject witness = new JSONObject().put("schemaVersion", 1).put("mode", mode)
                            .put("viewClass", unsupported.frame.getString("textDecorationViewClass"))
                            .put("viewScreen", new JSONArray(view)).put("decorationLocal", new JSONArray(decoration))
                            .put("minimumSourceSide", unsupported.result.minimumSourceSide).put("sourceRgbSha256", rgbHash(unsupported.bitmap))
                            .put("decision", unsupported.result.decision.name()).put("reason", unsupported.result.reason.name())
                            .put("modelPositiveAsserted", false);
                    save("text-decoration-command-" + command + ".json", witness.toString(2));
                    assertEquals("Actual standard TextView hides the artwork", "android.widget.TextView", unsupported.frame.getString("textDecorationViewClass"));
                    assertTrue("Whole concealed native decoration is above the image cutoff", decoration[2] - decoration[0] >= unsupported.result.minimumSourceSide
                            && decoration[3] - decoration[1] >= unsupported.result.minimumSourceSide);
                    assertTrue("Native text bounds fully contain the actual decoration", view[2] - view[0] >= decoration[2] - decoration[0]
                            && view[3] - view[1] >= decoration[3] - decoration[1]);
                }
                requireStableMetadata(unsupported);
                assertEquals(NativeImageSizePolicy.Decision.UNKNOWN_ANALYZE, unsupported.result.decision);
            }
        }
        passed = true;
    }

    @Test public void originalCpuModelsRemainGroundTruthForAboveMinimumPositive() throws Exception {
        String expected = preparePositive();
        DetectorConfig config = DetectorConfig.builder().enabledCategories(Collections.singleton("face"))
                .confidenceThreshold(.18f).minDetectionSize(6).inferenceResolution(512).inferenceThreads(2).build();
        try (Observation image = observe("positive", expected)) {
            int positives = 0;
            for (int edge : new int[]{320, 512}) {
                try (DetectionEngine detector = new DetectionEngine(context, config.toBuilder().inferenceResolution(edge).build(), edge == 320)) {
                    detector.initializeForProvider("CPU");
                    android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_CASE schema=1 command=" + command + " edge=" + edge + " phase=BEGIN");
                    DetectionEngine.ControlledResult truth;
                    try {
                        truth = detector.detectControlled(image.bitmap, image.bitmap.getWidth(), image.bitmap.getHeight(),
                                edge, edge, () -> false, ignored -> { });
                    } finally {
                        android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_CASE schema=1 command=" + command + " edge=" + edge + " phase=END");
                    }
                    JSONArray detections = new JSONArray();
                    for (Detection detection : truth.detections) {
                        BBox box = detection.getBox(); detections.put(new JSONObject().put("class", detection.getClassName())
                                .put("category", detection.getCategory()).put("confidence", detection.getConfidence())
                                .put("box", new JSONArray(new int[]{box.getX(), box.getY(), box.getWidth(), box.getHeight()})));
                    }
                    JSONObject row = new JSONObject().put("edge", edge).put("complete", truth.complete).put("cancelled", truth.cancelled)
                            .put("detections", detections).put("photoSha256", expected).put("model", config.getModelFilename())
                            .put("provider", detector.getActiveProvider()).put("modelSha256", hash(context.getAssets().open(config.getModelFilename())))
                            .put("lane", edge == 320 ? "fast" : "quality")
                            .put("sourceWidth", image.bitmap.getWidth()).put("sourceHeight", image.bitmap.getHeight())
                            .put("capturedRgbSha256", rgbHash(image.bitmap))
                            .put("finiteValidatedByControlledCompletion", truth.complete).put("finiteObservedSeparately", false)
                            .put("nativeRunIdSource", "Original INFERENCE_NATIVE_BEGIN/END joined between NATIVE_IMAGE_CASE boundaries");
                    save("original-cpu-" + edge + ".json", row.toString(2));
                    assertTrue("Actual original model must complete", truth.complete); assertFalse(truth.cancelled);
                    positives += truth.detections.size();
                }
            }
            assertTrue("Above-minimum captured photo must be positive in an actual original model run", positives > 0);
            requireStableMetadata(image);
            assertEquals(NativeImageSizePolicy.Decision.ANALYZE_WHOLE_IMAGE, image.result.decision);
        }
        passed = true;
    }

    @Test public void largeNativeBackgroundPhotoRetainsOriginalImageAnalysis() throws Exception {
        String expected = preparePositive();
        DetectorConfig config = DetectorConfig.builder().enabledCategories(Collections.singleton("face"))
                .confidenceThreshold(.18f).minDetectionSize(6).inferenceResolution(512).inferenceThreads(2).build();
        try (Observation image = observe("background", expected)) {
            int positives = 0;
            for (int edge : new int[]{320, 512}) {
                try (DetectionEngine detector = new DetectionEngine(context, config.toBuilder().inferenceResolution(edge).build(), edge == 320)) {
                    detector.initializeForProvider("CPU");
                    android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_CASE schema=1 command=" + command + " edge=" + edge + " phase=BEGIN");
                    DetectionEngine.ControlledResult truth;
                    try {
                        truth = detector.detectControlled(image.bitmap, image.bitmap.getWidth(), image.bitmap.getHeight(),
                                edge, edge, () -> false, ignored -> { });
                    } finally {
                        android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_CASE schema=1 command=" + command + " edge=" + edge + " phase=END");
                    }
                    JSONArray detections = new JSONArray();
                    for (Detection detection : truth.detections) {
                        BBox box = detection.getBox(); detections.put(new JSONObject().put("class", detection.getClassName())
                                .put("category", detection.getCategory()).put("confidence", detection.getConfidence())
                                .put("box", new JSONArray(new int[]{box.getX(), box.getY(), box.getWidth(), box.getHeight()})));
                    }
                    JSONObject row = new JSONObject().put("edge", edge).put("complete", truth.complete).put("cancelled", truth.cancelled)
                            .put("detections", detections).put("photoSha256", expected).put("model", config.getModelFilename())
                            .put("provider", detector.getActiveProvider()).put("modelSha256", hash(context.getAssets().open(config.getModelFilename())))
                            .put("lane", edge == 320 ? "fast" : "quality")
                            .put("sourceWidth", image.bitmap.getWidth()).put("sourceHeight", image.bitmap.getHeight())
                            .put("capturedRgbSha256", rgbHash(image.bitmap))
                            .put("finiteValidatedByControlledCompletion", truth.complete).put("finiteObservedSeparately", false)
                            .put("nativeRunIdSource", "Original INFERENCE_NATIVE_BEGIN/END joined between NATIVE_IMAGE_CASE boundaries");
                    save("original-cpu-" + edge + ".json", row.toString(2));
                    assertTrue("Actual original model must complete", truth.complete); assertFalse(truth.cancelled);
                    positives += truth.detections.size();
                }
            }
            JSONObject witness = new JSONObject().put("schemaVersion", 1).put("fixture", "normal-native-container-background")
                    .put("photoSha256", expected).put("capturedRgbSha256", rgbHash(image.bitmap))
                    .put("sourceWidth", image.bitmap.getWidth()).put("sourceHeight", image.bitmap.getHeight())
                    .put("decision", image.result.decision.name()).put("reason", image.result.reason.name())
                    .put("imageCount", image.result.imageCount).put("minimumSourceSide", image.result.minimumSourceSide)
                    .put("originalPositiveDetections", positives).put("requiresImageAnalysis", image.result.requiresImageAnalysis())
                    .put("clientSpecificRules", false).put("syntheticOnly", true).put("realClientQualified", false).put("batteryMeasured", false);
            save("background-witness.json", witness.toString(2));
            assertTrue("Actual captured native background must be original-model positive before testing policy", positives > 0);
            assertTrue("NATIVE_BACKGROUND_POLICY_MUST_ANALYZE", image.result.requiresImageAnalysis());
            requireStableMetadata(image);
            assertEquals(NativeImageSizePolicy.Decision.UNKNOWN_ANALYZE, image.result.decision);
        }
        passed = true;
    }

    @Test public void liveLegacyColdTextOnlyOcrStartsWithoutVisualWarmup() throws Exception {
        com.subhub.app.appmode.AppModeManager mode = new com.subhub.app.appmode.AppModeManager(context);
        java.util.Set<String> prior = new java.util.LinkedHashSet<>(mode.getIncludedPackages());
        assertTrue("Owned setup is already armed", mode.isArmed()); assertFalse(mode.isAllApps());
        assertEquals(coldScopeOwned ? Collections.emptySet() : Collections.singleton(targetPackage), prior);
        android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_COLD_OCR schema=1 phase=BEGIN");
        try {
            instrumentation.runOnMainSync(() -> mode.save(true, Collections.emptySet()));
            await("Actual excluded scope is inactive before presenting the chat", () -> {
                try { return !mode.shouldRecognize(targetPackage) && !((Boolean) field(livePipeline(), "recognitionActive")); }
                catch (Exception error) { throw new IllegalStateException(error); }
            });
            exerciseColdOcrFromExistingWindow(mode);
        } finally {
            instrumentation.runOnMainSync(() -> mode.save(true, prior));
            assertTrue(mode.isArmed()); assertFalse(mode.isAllApps()); assertEquals(prior, mode.getIncludedPackages());
            save("cold-scope-restored.json", new JSONObject().put("schemaVersion", 1).put("armed", mode.isArmed())
                    .put("allApps", mode.isAllApps()).put("includedPackages", new JSONArray(mode.getIncludedPackages())).toString(2));
        }
    }

    private void exerciseColdOcrFromExistingWindow(com.subhub.app.appmode.AppModeManager mode) throws Exception {
        await("Actual pipeline OCR configuration loaded before showing any fixture", () -> {
            try {
                Object pipeline = livePipeline();
                java.lang.reflect.Field config = pipeline.getClass().getDeclaredField("detectorConfig"); config.setAccessible(true);
                java.lang.reflect.Field text = pipeline.getClass().getDeclaredField("textSmutConfig"); text.setAccessible(true);
                return config.get(pipeline) != null && text.get(pipeline) != null;
            } catch (Exception error) { throw new IllegalStateException("Actual cold pipeline configuration unavailable", error); }
        });
        JSONObject excludedInitial = coldExcludedState(); save("cold-scope-excluded.json", excludedInitial.toString(2)); assertColdExcluded(excludedInitial);
        JSONObject before = liveDiagnostics(), initialOcr = coldOcrDiagnostics();
        records.put(new JSONObject().put("phase", "cold-before-view").put("diagnostics", before).put("ocr", initialOcr));
        save("cold-before-view.json", records.getJSONObject(records.length() - 1).toString(2));
        assertFalse("No original visual frame has warmed up this service", before.getBoolean("firstVisualFramePublished"));
        assertFalse("No earlier below-minimum scene primed text readiness", before.getBoolean("textOnlySourceReady"));
        assertEquals(0L, initialOcr.getLong("visualFrames"));
        assertEquals(0L, initialOcr.getLong("ocrRuns"));
        assertTrue("Actual pipeline config enables screenshot OCR", initialOcr.getInt("inferenceThreads") >= 4 && initialOcr.getBoolean("textEnabled"));
        AccessibilityServiceInfo observerInfo = ui.getServiceInfo();
        observerInfo.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        ui.setServiceInfo(observerInfo);
        Bundle committed = show("ocr-text", null, true);
        committed = steadyProductFrame(committed);
        JSONObject excluded = coldExcludedState(); save("cold-scope-before-activation.json", excluded.toString(2)); assertColdExcluded(excluded);
        assertEquals(targetPackage, com.subhub.app.appmode.ForegroundAppState.snapshot().packageName);
        long activationStarted = SystemClock.uptimeMillis();
        instrumentation.runOnMainSync(() -> mode.save(true, Collections.singleton(targetPackage)));
        save("cold-scope-activation.json", new JSONObject().put("schemaVersion", 1).put("startedMs", activationStarted)
                .put("finishedMs", SystemClock.uptimeMillis()).put("normalApi", "AppModeManager.save")
                .put("armed", mode.isArmed()).put("allApps", mode.isAllApps())
                .put("includedPackages", new JSONArray(mode.getIncludedPackages()))
                .put("foreground", com.subhub.app.appmode.ForegroundAppState.snapshot().packageName).toString(2));
        assertTrue(mode.shouldRecognize(targetPackage)); assertEquals(Collections.singleton(targetPackage), mode.getIncludedPackages());
        JSONObject nativeWitness = suppressedNativeTextWitness();
        save("cold-native-text.json", nativeWitness.toString(2));
        Bitmap observerPixels = ui.takeScreenshot(); assertNotNull("Independent native pixel witness", observerPixels);
        try {
            try (FileOutputStream output = new FileOutputStream(new File(evidence, "cold-fixture.png"))) {
                assertTrue(observerPixels.compress(Bitmap.CompressFormat.PNG, 100, output));
            }
            save("cold-fixture.json", new JSONObject().put("schemaVersion", 1)
                    .put("fixtureFrameSerial", committed.getLong("frameSerial")).put("fixtureCommittedMs", committed.getLong("committedAt"))
                    .put("observerWidth", observerPixels.getWidth()).put("observerHeight", observerPixels.getHeight())
                    .put("observerRgbSha256", rgbHash(observerPixels)).put("exactOcrInputPixels", false)
                    .put("syntheticOnly", true).put("realClientQualified", false).toString(2));
        } finally { observerPixels.recycle(); }
        assertEquals("Actual native nodes expose no Accessibility text or descriptions", 0, nativeWitness.getInt("textOrDescriptionNodes"));
        await("Actual cold screenshot OCR publishes positive text without original image inference", 20000, () -> {
            JSONObject image = liveDiagnostics(), ocr = coldOcrDiagnostics();
            if (image.optBoolean("firstVisualFramePublished") || ocr.optLong("visualFrames") != 0)
                throw new AssertionError("Original visual warmup invalidates cold OCR qualification");
            return image.optBoolean("active") && image.optBoolean("textOnly") && image.optBoolean("textOnlySourceReady")
                    && "TEXT_ONLY_BELOW_MINIMUM".equals(image.optString("decision")) && image.optInt("imageCount", -1) == 1
                    && image.optInt("visualTracks", -1) == 0 && image.optInt("textTracks") > 0
                    && ocr.optBoolean("running") && "Accessibility screenshot".equals(ocr.optString("mode"))
                    && ocr.optLong("ocrRuns") > 0 && ocr.optInt("lastOcrStable") > 0
                    && ocr.optInt("accessibilityCandidates", -1) == 0 && ocr.optInt("accessibilityStable", -1) == 0;
        });
        JSONObject published = liveDiagnostics(), publishedOcr = coldOcrDiagnostics();
        JSONArray tracks = actualOcrTextTracks(); assertTrue("Actual OCR-origin tracks are nonvacuous", tracks.length() > 0);
        records.put(new JSONObject().put("phase", "cold-ocr-published").put("diagnostics", published).put("ocr", publishedOcr).put("tracks", tracks));
        save("cold-ocr-published.json", records.getJSONObject(records.length() - 1).toString(2));
        android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_COLD_OCR schema=1 phase=OCR_PUBLISHED");
        long decisions = published.getLong("decisions");
        await("Two further qualified captures preserve OCR without visual warmup", () -> {
            JSONObject image = liveDiagnostics(), ocr = coldOcrDiagnostics();
            if (image.optBoolean("firstVisualFramePublished") || ocr.optLong("visualFrames") != 0
                    || ocr.optInt("accessibilityCandidates", -1) != 0) throw new AssertionError("Cold OCR source changed");
            return image.optLong("decisions") >= decisions + 2 && image.optBoolean("textOnly")
                    && image.optInt("visualTracks", -1) == 0 && image.optInt("textTracks") > 0;
        });
        JSONObject stable = liveDiagnostics(), stableOcr = coldOcrDiagnostics();
        records.put(new JSONObject().put("phase", "cold-ocr-stable").put("diagnostics", stable).put("ocr", stableOcr).put("tracks", actualOcrTextTracks()));
        save("cold-ocr-stable.json", records.getJSONObject(records.length() - 1).toString(2));
        android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_COLD_OCR schema=1 phase=END");
        JSONObject sourceLogs = actualColdOcrLogs(); save("cold-ocr-log.json", sourceLogs.toString(2));
        assertEquals("No original visual model native calls in the entire cold interval", 0, sourceLogs.getInt("rawVisualInferenceRecords"));
        assertTrue("Actual OCR-source positive publication is required", sourceLogs.getInt("positiveOcrPublications") > 0);
        assertTrue("Actual native-text scan must independently report no candidates", sourceLogs.getInt("zeroCandidateAcceptedScans") > 0);
        coldOcrQualified = true; passed = true;
    }

    @Test public void liveLegacyPixelateUsesFreshBelowMinimumSourcePixels() throws Exception {
        com.subhub.app.settings.SettingsRepository settings = new com.subhub.app.settings.SettingsRepository(context);
        android.content.SharedPreferences preferences = settings.preferences();
        String[] keys = {com.subhub.app.settings.SettingsRepository.KEY_CENSOR_TYPE, com.subhub.app.settings.SettingsRepository.KEY_CENSOR_INTENSITY,
                com.subhub.app.settings.SettingsRepository.KEY_SHOW_BORDER, com.subhub.app.settings.SettingsRepository.KEY_SHOW_TEXT,
                com.subhub.app.settings.SettingsRepository.KEY_ENABLED_PHRASE_CATEGORIES,
                com.subhub.app.settings.SettingsRepository.KEY_CUSTOM_PHRASES,
                com.subhub.app.settings.SettingsRepository.KEY_ANIMATE_BORDER, com.subhub.app.settings.SettingsRepository.KEY_REVERSE_MODE};
        java.util.Map<String, Object> prior = new java.util.LinkedHashMap<>();
        java.util.Map<String, ?> saved = preferences.getAll(); for (String key : keys) prior.put(key, saved.get(key));
        save("pixelate-preferences-before.json", new JSONObject(prior).toString(2));
        try {
            instrumentation.runOnMainSync(() -> assertTrue(preferences.edit()
                    .putString(com.subhub.app.settings.SettingsRepository.KEY_CENSOR_TYPE, "pixelate")
                    .putInt(com.subhub.app.settings.SettingsRepository.KEY_CENSOR_INTENSITY, 80)
                    .putBoolean(com.subhub.app.settings.SettingsRepository.KEY_SHOW_BORDER, false)
                    .putBoolean(com.subhub.app.settings.SettingsRepository.KEY_SHOW_TEXT, false)
                    .putStringSet(com.subhub.app.settings.SettingsRepository.KEY_ENABLED_PHRASE_CATEGORIES, java.util.Set.of())
                    .putStringSet(com.subhub.app.settings.SettingsRepository.KEY_CUSTOM_PHRASES, java.util.Set.of())
                    .putBoolean(com.subhub.app.settings.SettingsRepository.KEY_ANIMATE_BORDER, false)
                    .putBoolean(com.subhub.app.settings.SettingsRepository.KEY_REVERSE_MODE, false).commit()));
            assertEquals(com.subhub.app.settings.CensorAppearance.Type.PIXELATE, settings.loadAppearance().getType());
            Bundle a = show("pixelate-text", null, true);
            await("Actual PIXELATE and one independently rendered text mask sample source A", 20000, () -> pixelateReady("A", a));
            try (PixelateSample before = collectPixelate("A", a)) {
                assertPixelateSample(before, a);
                android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_PIXELATE schema=1 phase=BEGIN");
                Bundle b = confirmExistingFrame(a, "B");
                await("Actual new source B reaches retained frame and real effect draw", 20000, () -> pixelateReady("B", b));
                try (PixelateSample after = collectPixelate("B", b)) {
                    assertPixelateSample(after, b);
                    assertEquals("Exact independent renderer text ID survives in-place pixels", before.facts.getInt("independentTextId"), after.facts.getInt("independentTextId"));
                    assertEquals(before.facts.getInt("windowId"), after.facts.getInt("windowId"));
                    assertEquals(before.facts.getJSONArray("drawRect").toString(), after.facts.getJSONArray("drawRect").toString());
                    assertFalse(before.facts.getString("sourceRgbSha256").equals(after.facts.getString("sourceRgbSha256")));
                    assertFalse(before.facts.getString("scratchRgbSha256").equals(after.facts.getString("scratchRgbSha256")));
                    android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_PIXELATE schema=1 phase=END");
                    JSONArray raw = nativeRowsSince("NATIVE_IMAGE_PIXELATE schema=1 phase=BEGIN", "NATIVE_IMAGE_PIXELATE schema=1 phase=END");
                    JSONObject log = new JSONObject().put("schemaVersion", 1).put("sourcePid", android.os.Process.myPid())
                            .put("interval", "BEGIN_AFTER_PROVED_A_THROUGH_COMPOSED_B").put("rawNativeRecords", raw)
                            .put("rawCount", raw.length()).put("parsedCount", raw.length()).put("startupWorkExcludedFromZeroClaim", true);
                    save("pixelate-native-log.json", log.toString(2)); assertEquals("No image inference in the actual proved below-minimum interval", 0, raw.length());
                    JSONObject summary = new JSONObject().put("schemaVersion", 1).put("pixelateSourcePixelsQualified", true)
                            .put("before", before.facts).put("after", after.facts).put("rawVisualCalls", raw.length())
                            .put("sourceAndScratchChanged", true).put("exactIndependentTextIdRetained", true)
                            .put("syntheticOnly", true).put("physicalPixelClockQualified", false).put("batteryMeasured", false);
                    save("pixelate-summary.json", summary.toString(2)); records.put(summary); passed = true;
                }
            }
        } catch (Exception | Error failure) {
            try { Bitmap pixels = ui.takeScreenshot(); if (pixels != null) try { savePixels("pixelate-failure-composed.png", pixels); } finally { pixels.recycle(); } }
            catch (Exception | Error retention) { failure.addSuppressed(retention); }
            throw failure;
        } finally {
            instrumentation.runOnMainSync(() -> {
                android.content.SharedPreferences.Editor edit = preferences.edit();
                for (java.util.Map.Entry<String, Object> value : prior.entrySet()) {
                    Object item = value.getValue();
                    if (item == null) edit.remove(value.getKey()); else if (item instanceof String) edit.putString(value.getKey(), (String) item);
                    else if (item instanceof Integer) edit.putInt(value.getKey(), (Integer) item);
                    else if (item instanceof Boolean) edit.putBoolean(value.getKey(), (Boolean) item);
                    else if (item instanceof java.util.Set<?>) {
                        java.util.Set<String> phrases = new java.util.LinkedHashSet<>();
                        for (Object phrase : (java.util.Set<?>) item) phrases.add((String) phrase);
                        edit.putStringSet(value.getKey(), phrases);
                    }
                    else throw new IllegalStateException("Unexpected owned appearance preference type");
                }
                assertTrue(edit.commit());
            });
            java.util.Map<String, ?> restored = preferences.getAll();
            for (java.util.Map.Entry<String, Object> value : prior.entrySet()) assertEquals(value.getValue(), restored.get(value.getKey()));
            java.util.Map<String, Object> readback = new java.util.LinkedHashMap<>();
            for (String key : keys) readback.put(key, restored.get(key));
            save("pixelate-preferences-restored.json", new JSONObject().put("schemaVersion", 1).put("restoredExactOwnedKeys", true)
                    .put("keys", new JSONArray(java.util.Arrays.asList(keys))).put("before", new JSONObject(prior)).put("after", new JSONObject(readback)).toString(2));
        }
    }

    private boolean pixelateReady(String pattern, Bundle fixture) {
        try {
            JSONObject image = liveDiagnostics();
            if (!image.optBoolean("textOnly") || !"TEXT_ONLY_BELOW_MINIMUM".equals(image.optString("decision"))
                    || image.optInt("visualTracks", -1) != 0 || image.optInt("textTracks") < 1) return false;
            AtomicReference<Boolean> ready = new AtomicReference<>(false); AtomicReference<Throwable> failure = new AtomicReference<>();
            instrumentation.runOnMainSync(() -> {
                try {
                    Object view = field(field(livePipeline(), "overlay"), "view");
                    if (((java.util.List<?>) field(view, "liveTracks")).size() != 0 || ((java.util.List<?>) field(view, "tracks")).size() != 0
                            || ((java.util.List<?>) field(view, "cachedTracks")).size() != 0 || ((java.util.List<?>) field(view, "textTracks")).size() != 1) return;
                    com.subhub.app.settings.CensorAppearance appearance = (com.subhub.app.settings.CensorAppearance) field(view, "appearance");
                    Bitmap source = (Bitmap) field(view, "frame"), scratch = (Bitmap) field(view, "effectScratch");
                    if (appearance.getType() != com.subhub.app.settings.CensorAppearance.Type.PIXELATE || appearance.getIntensity() != 80
                            || appearance.isShowBorder() || appearance.isShowText() || appearance.isAnimateBorder() || appearance.isReverseMode() || source == null || scratch == null
                            || source.isRecycled() || scratch.isRecycled() || !((android.view.View) view).isHardwareAccelerated()) return;
                    int[] avatar = fixture.getIntArray("avatarScreen"); int width = ((android.view.View) view).getWidth(), height = ((android.view.View) view).getHeight();
                    if (avatar == null || width <= 0 || height <= 0) return;
                    int x = Math.min(source.getWidth() - 1, Math.max(0, (avatar[0] + avatar[2]) * source.getWidth() / (2 * width)));
                    int y = Math.min(source.getHeight() - 1, Math.max(0, (avatar[1] + avatar[3]) * source.getHeight() / (2 * height)));
                    android.graphics.Rect active = (android.graphics.Rect) field(view, "scratchRect");
                    int color = source.getPixel(x, y); long r = 0, b = 0;
                    for (int sy = active.top; sy < active.bottom; sy++) for (int sx = active.left; sx < active.right; sx++) {
                        int pixel = scratch.getPixel(sx, sy); r += (pixel >> 16) & 255; b += pixel & 255;
                    }
                    boolean cool = "B".equals(pattern); int sourceDifference = (color & 255) - ((color >> 16) & 255);
                    ready.set((cool ? sourceDifference > 80 && b > r + 20L * active.width() * active.height()
                            : sourceDifference < -80 && r > b + 20L * active.width() * active.height())
                            && ((Number) field(view, "activeRenderTimeMillis")).longValue() >= fixture.getLong("committedAt"));
                } catch (Exception | Error error) { failure.set(error); }
            });
            if (failure.get() != null) throw new IllegalStateException(failure.get()); return ready.get();
        } catch (Exception error) { throw new IllegalStateException("Actual PIXELATE renderer unavailable", error); }
    }

    private PixelateSample collectPixelate(String phase, Bundle fixture) throws Exception {
        Object view = field(field(livePipeline(), "overlay"), "view");
        CountDownLatch committed = new CountDownLatch(1); long[] committedAt = {-1};
        instrumentation.runOnMainSync(() -> {
            android.view.View actual = (android.view.View) view;
            actual.getViewTreeObserver().registerFrameCommitCallback(() -> { committedAt[0] = SystemClock.uptimeMillis(); committed.countDown(); });
            actual.postInvalidateOnAnimation();
        });
        assertTrue("Actual new overlay hardware-frame commit", committed.await(8, TimeUnit.SECONDS));
        PixelateSample sample = new PixelateSample(); AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                android.view.View actual = (android.view.View) view;
                java.util.List<?> text = (java.util.List<?>) field(view, "textTracks");
                Bitmap source = (Bitmap) field(view, "frame"), scratch = (Bitmap) field(view, "effectScratch");
                sample.source = source == null ? null : source.copy(Bitmap.Config.ARGB_8888, false);
                android.graphics.Rect scratchArea = new android.graphics.Rect((android.graphics.Rect) field(view, "scratchRect"));
                if (scratch != null) {
                    Bitmap copy = scratch.copy(Bitmap.Config.ARGB_8888, false);
                    sample.scratch = Bitmap.createBitmap(copy, scratchArea.left, scratchArea.top, scratchArea.width(), scratchArea.height());
                    if (sample.scratch != copy) copy.recycle();
                }
                android.graphics.Rect rect = new android.graphics.Rect((android.graphics.Rect) field(view, "sourceRect"));
                android.graphics.RectF destination = new android.graphics.RectF((android.graphics.RectF) field(view, "drawRect"));
                int[] origin = new int[2]; actual.getLocationOnScreen(origin);
                com.subhub.app.settings.CensorAppearance appearance = (com.subhub.app.settings.CensorAppearance) field(view, "appearance");
                sample.facts = new JSONObject().put("schemaVersion", 1).put("phase", phase).put("observedMs", SystemClock.uptimeMillis())
                        .put("fixtureCommand", fixture.getInt("command")).put("fixtureFrameSerial", fixture.getLong("frameSerial"))
                        .put("fixtureCommittedMs", fixture.getLong("committedAt")).put("fixtureRootRevision", fixture.getInt("rootRevision"))
                        .put("fixtureInstance", fixture.getString("fixtureInstance")).put("sourcePattern", fixture.getString("sourcePattern"))
                        .put("newHardwareCommitMs", committedAt[0]).put("hardwareAccelerated", actual.isHardwareAccelerated())
                        .put("viewWidth", actual.getWidth()).put("viewHeight", actual.getHeight()).put("viewOrigin", new JSONArray(origin))
                        .put("appearance", appearance.getType().getPreferenceValue()).put("intensity", appearance.getIntensity())
                        .put("showBorder", appearance.isShowBorder()).put("showText", appearance.isShowText())
                        .put("animateBorder", appearance.isAnimateBorder()).put("reverse", appearance.isReverseMode())
                        .put("liveVisualTracks", ((java.util.List<?>) field(view, "liveTracks")).size())
                        .put("visualTracks", ((java.util.List<?>) field(view, "tracks")).size())
                        .put("cachedVisualTracks", ((java.util.List<?>) field(view, "cachedTracks")).size())
                        .put("independentTextCount", text.size()).put("independentTextId", text.size() == 1 ? field(text.get(0), "id") : JSONObject.NULL)
                        .put("sourceRect", new JSONArray(new int[]{rect.left, rect.top, rect.right, rect.bottom}))
                        .put("scratchRect", new JSONArray(new int[]{scratchArea.left, scratchArea.top, scratchArea.right, scratchArea.bottom}))
                        .put("allocatedScratchWidth", scratch == null ? 0 : scratch.getWidth()).put("allocatedScratchHeight", scratch == null ? 0 : scratch.getHeight())
                        .put("drawRect", new JSONArray(new float[]{destination.left, destination.top, destination.right, destination.bottom}))
                        .put("actualDrawMs", field(view, "activeRenderTimeMillis"))
                        .put("windowId", ((java.util.concurrent.atomic.AtomicInteger) field(livePipeline(), "activeApplicationWindowId")).get())
                        .put("sourceGenerationId", source == null ? -1 : source.getGenerationId()).put("scratchGenerationId", scratch == null ? -1 : scratch.getGenerationId())
                        .put("bitmapReference", renderReference((com.subhub.app.detection.RenderSourceReference) field(view, "bitmapReference")))
                        .put("effectReference", renderReference((com.subhub.app.detection.RenderSourceReference) field(view, "activeEffectReference")));
            } catch (Exception | Error error) { failure.set(error); }
        });
        if (failure.get() != null) { sample.close(); throw new IllegalStateException(failure.get()); }
        try {
            sample.composed = ui.takeScreenshot(); assertNotNull(sample.composed); assertNotNull(sample.source); assertNotNull(sample.scratch);
            sample.facts.put("sourceWidth", sample.source.getWidth()).put("sourceHeight", sample.source.getHeight()).put("sourceRgbSha256", rgbHash(sample.source))
                    .put("scratchWidth", sample.scratch.getWidth()).put("scratchHeight", sample.scratch.getHeight()).put("scratchRgbSha256", rgbHash(sample.scratch))
                    .put("composedWidth", sample.composed.getWidth()).put("composedHeight", sample.composed.getHeight()).put("composedRgbSha256", rgbHash(sample.composed))
                    .put("diagnostics", liveDiagnostics()).put("physicalPixelClockQualified", false);
            savePixels("pixelate-" + phase + "-source.png", sample.source); savePixels("pixelate-" + phase + "-scratch.png", sample.scratch);
            savePixels("pixelate-" + phase + "-composed.png", sample.composed);
            sample.facts.put("nativePixelJoin", pixelatePixelJoin(sample, fixture));
            save("pixelate-" + phase + ".json", sample.facts.toString(2)); return sample;
        } catch (Exception | Error error) { sample.close(); throw error; }
    }

    private JSONObject pixelatePixelJoin(PixelateSample sample, Bundle fixture) throws Exception {
        JSONArray destination = sample.facts.getJSONArray("drawRect"), region = sample.facts.getJSONArray("sourceRect"), origin = sample.facts.getJSONArray("viewOrigin");
        double left = destination.getDouble(0), top = destination.getDouble(1), width = destination.getDouble(2) - left, height = destination.getDouble(3) - top;
        int tested = 0, matched = 0, differsFromSource = 0; java.util.Set<Integer> colors = new java.util.HashSet<>(); JSONArray points = new JSONArray();
        for (int y = 1; y < sample.scratch.getHeight() - 1; y++) for (int x = 1; x < sample.scratch.getWidth() - 1; x++) {
            double fractionX = (x + .5) / sample.scratch.getWidth(), fractionY = (y + .5) / sample.scratch.getHeight();
            int screenX = (int) Math.floor(origin.getInt(0) + left + fractionX * width), screenY = (int) Math.floor(origin.getInt(1) + top + fractionY * height);
            if (screenX < 0 || screenY < 0 || screenX >= sample.composed.getWidth() || screenY >= sample.composed.getHeight()) continue;
            int sourceX = Math.max(0, Math.min(sample.source.getWidth() - 1, (int) (region.getInt(0) + fractionX * (region.getInt(2) - region.getInt(0)))));
            int sourceY = Math.max(0, Math.min(sample.source.getHeight() - 1, (int) (region.getInt(1) + fractionY * (region.getInt(3) - region.getInt(1)))));
            int expected = sample.scratch.getPixel(x, y), actual = sample.composed.getPixel(screenX, screenY), raw = sample.source.getPixel(sourceX, sourceY);
            int distance = colorDistance(expected, actual), sourceDistance = colorDistance(raw, actual);
            tested++; if (distance <= 18) matched++; if (sourceDistance >= 24) differsFromSource++; colors.add(expected & 0xffffff);
            points.put(new JSONObject().put("screen", new JSONArray(new int[]{screenX, screenY})).put("scratch", new JSONArray(new int[]{x, y}))
                    .put("source", new JSONArray(new int[]{sourceX, sourceY})).put("expectedArgb", expected).put("actualArgb", actual).put("sourceArgb", raw)
                    .put("scratchDistance", distance).put("rawSourceDistance", sourceDistance));
        }
        int[] avatar = fixture.getIntArray("avatarScreen"); int controlX = (avatar[0] + avatar[2]) / 2, controlY = (avatar[1] + avatar[3]) / 2;
        return new JSONObject().put("tested", tested).put("matchedScratch", matched).put("differsFromRawSource", differsFromSource)
                .put("distinctScratchColors", colors.size()).put("scratchTolerance", 18).put("rawDifferenceThreshold", 24)
                .put("controlScreen", new JSONArray(new int[]{controlX, controlY})).put("controlArgb", sample.composed.getPixel(controlX, controlY)).put("points", points);
    }

    private void assertPixelateSample(PixelateSample sample, Bundle fixture) throws Exception {
        JSONObject value = sample.facts, join = value.getJSONObject("nativePixelJoin");
        assertEquals("pixelate", value.getString("appearance")); assertTrue(value.getBoolean("hardwareAccelerated"));
        assertEquals(80, value.getInt("intensity")); assertFalse(value.getBoolean("showBorder")); assertFalse(value.getBoolean("showText"));
        assertFalse(value.getBoolean("animateBorder")); assertFalse(value.getBoolean("reverse"));
        assertEquals(0, value.getInt("liveVisualTracks")); assertEquals(0, value.getInt("visualTracks")); assertEquals(0, value.getInt("cachedVisualTracks"));
        assertEquals("Independent native text is represented once", 1, value.getInt("independentTextCount"));
        assertTrue(value.getLong("actualDrawMs") >= fixture.getLong("committedAt"));
        assertTrue(value.getLong("newHardwareCommitMs") >= fixture.getLong("committedAt"));
        assertTrue("Multiple real coarse cells observed", join.getInt("tested") >= 6);
        assertTrue("Native output matches actual production scratch", join.getInt("matchedScratch") * 10 >= join.getInt("tested") * 9);
        assertTrue("Current output is transformed rather than uncovered raw pixels", join.getInt("differsFromRawSource") >= 2);
        assertTrue("BOX/source-free fallback cannot satisfy nonuniform effect pixels", join.getInt("distinctScratchColors") >= 3);
        JSONObject bitmapReference = value.getJSONObject("bitmapReference"), effectReference = value.getJSONObject("effectReference");
        assertEquals("Actual sampling references must agree in availability", bitmapReference.getBoolean("known"), effectReference.getBoolean("known"));
        if (bitmapReference.getBoolean("known")) {
            for (String key : new String[]{"epoch", "document", "window", "width", "height", "anchor"})
                assertEquals("Actual effect/source origin agrees", bitmapReference.getLong(key), effectReference.getLong(key));
            assertEquals(value.getInt("windowId"), bitmapReference.getInt("window"));
            assertTrue(bitmapReference.getLong("sourceMs") >= 0 && bitmapReference.getLong("sourceMs") <= value.getLong("actualDrawMs"));
        } else {
            assertEquals(-1L, bitmapReference.getLong("sourceMs")); assertEquals(-1L, effectReference.getLong("sourceMs"));
        }
        int control = join.getInt("controlArgb"), difference = (control & 255) - ((control >> 16) & 255);
        assertTrue("Independent visible source control confirms actual fixture palette", "B".equals(value.getString("phase")) ? difference > 80 : difference < -80);
    }

    private JSONObject renderReference(com.subhub.app.detection.RenderSourceReference reference) throws Exception {
        JSONObject value = new JSONObject().put("known", reference.isKnown()).put("sourceMs", reference.sourceUptimeMillis())
                .put("biasX", reference.biasX()).put("biasY", reference.biasY());
        if (reference.isKnown()) {
            com.subhub.app.detection.RenderSourceReference.Origin origin = reference.origin();
            value.put("epoch", origin.captureEpoch).put("document", origin.documentEpoch).put("window", origin.windowId)
                    .put("width", origin.viewportWidth).put("height", origin.viewportHeight).put("anchor", origin.anchorOrigin);
        }
        return value;
    }

    private int colorDistance(int a, int b) { return Math.max(Math.abs(((a >> 16) & 255) - ((b >> 16) & 255)),
            Math.max(Math.abs(((a >> 8) & 255) - ((b >> 8) & 255)), Math.abs((a & 255) - (b & 255)))); }

    private void savePixels(String name, Bitmap pixels) throws Exception {
        File file = new File(evidence, name); assertFalse("Preserve first actual pixels", file.exists());
        try (FileOutputStream output = new FileOutputStream(file)) { assertTrue(pixels.compress(Bitmap.CompressFormat.PNG, 100, output)); }
    }

    private static final class PixelateSample implements AutoCloseable {
        Bitmap source, scratch, composed; JSONObject facts;
        @Override public void close() { for (Bitmap pixels : new Bitmap[]{source, scratch, composed}) if (pixels != null && !pixels.isRecycled()) pixels.recycle(); }
    }

    @Test public void liveLegacySamePackageWindowsDoNotShareText() throws Exception {
        show("text", null, true);
        await("Positive caption tracked", 20000, () -> liveDiagnostics().optInt("textTracks") > 0);
        Object pipeline = livePipeline();
        Object overlay = field(pipeline, "overlay");
        Object view = field(overlay, "view");
        var selected = (java.util.concurrent.atomic.AtomicInteger) field(pipeline, "activeApplicationWindowId");
        int first = selected.get();
        assertTrue(first >= 0);
        long firstEpoch = liveDiagnostics().getLong("epoch");
        await("First window has a displayed caption", () -> windowHasText(view, selected, first, true));
        records.put(new JSONObject().put("phase", "first").put("window", first).put("epoch", firstEpoch));

        Intent other = new Intent().setClassName(targetPackage, ProductTargetFixtureActivity.class.getName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("captionGroup", true).putExtra("label", "Target");
        int second;
        long secondEpoch;
        try {
            start(other);
            await("Safe window selected in the same package", () -> selected.get() >= 0 && selected.get() != first
                    && windowHasText(view, selected, selected.get(), false));
            second = selected.get();
            JSONObject safe = liveDiagnostics();
            secondEpoch = safe.getLong("epoch");
            assertTrue(secondEpoch > firstEpoch);
            assertSame(overlay, field(livePipeline(), "overlay"));
            assertEquals(0, safe.getInt("textTracks"));
            await("Fresh capture in safe window", () ->
                    liveDiagnostics().optLong("decisions") > safe.optLong("decisions"));
            assertTrue(windowHasText(view, selected, second, false));
            assertEquals(secondEpoch, liveDiagnostics().getLong("epoch"));
            records.put(new JSONObject().put("phase", "second").put("window", second).put("epoch", secondEpoch));
        } finally {
            start(new Intent(other).putExtra("finish", true));
        }

        // Returning to the original activity must restore text without a synthetic content event.
        await("Caption detected again on return", 20000, () -> selected.get() >= 0 && selected.get() != second
                && liveDiagnostics().optInt("textTracks") > 0 && windowHasText(view, selected, selected.get(), true));
        assertSame(overlay, field(livePipeline(), "overlay"));
        long returned = liveDiagnostics().getLong("epoch");
        assertTrue(returned > secondEpoch);
        records.put(new JSONObject().put("phase", "return").put("window", selected.get()).put("epoch", returned));
        passed = true;
    }

    private boolean windowHasText(Object view, java.util.concurrent.atomic.AtomicInteger selected, int expected, boolean present) {
        AccessibilityNodeInfo root = ui.getRootInActiveWindow();
        if (root == null) return false;
        try {
            if (root.getWindowId() != expected || root.getPackageName() == null
                    || !targetPackage.contentEquals(root.getPackageName())) return false;
        } finally { root.recycle(); }
        var state = new java.util.concurrent.FutureTask<Boolean>(() -> selected.get() == expected
                && (((java.util.List<?>) field(view, "textTracks")).size() > 0) == present);
        instrumentation.runOnMainSync(state);
        try { return state.get(); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    @Test public void liveLegacyPositiveToSmallRetiresVisualButKeepsText() throws Exception {
        String expected = preparePositive();
        android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_LIVE_CASE schema=1 phase=POSITIVE_BEGIN");
        show("positive", expected, true);
        await("Actual live original detector positive plus independent text track", 20000, () -> {
            JSONObject value = liveDiagnostics();
            return value.optBoolean("active") && !value.optBoolean("textOnly")
                    && value.optInt("visualTracks") > 0 && value.optInt("textTracks") > 0;
        });
        JSONObject positive = liveDiagnostics();
        records.put(new JSONObject().put("phase", "positive").put("diagnostics", positive).put("textIds", new JSONArray(liveTextIds())));
        save("live-positive.json", records.getJSONObject(records.length() - 1).toString(2));
        installQualityHold();
        // Re-present the same verified original pixels through real Views; this creates ordinary
        // native content invalidation and another genuine QUALITY source, without invented votes.
        show("positive", expected, true);
        assertTrue("Actual positive original QUALITY output reaches the debug boundary", qualityHeld.await(20, TimeUnit.SECONDS));
        java.util.Map<String, Object> actualOutput = heldQuality.get(); assertNotNull(actualOutput);
        assertEquals(1, ((Number) actualOutput.get("schema")).intValue());
        assertTrue(((Number) actualOutput.get("positiveCount")).intValue() > 0);
        JSONObject armed = liveDiagnostics();
        assertEquals("Held original source is current before changing to small Views", armed.getLong("epoch"), ((Number) actualOutput.get("epoch")).longValue());
        assertEquals("Held original document is current before changing to small Views", armed.getLong("document"), ((Number) actualOutput.get("document")).longValue());
        java.util.Set<Integer> beforeText = liveTextIds(); assertFalse(beforeText.isEmpty());
        records.put(new JSONObject().put("phase", "actual-positive-quality-held").put("output", new JSONObject(actualOutput))
                .put("diagnostics", armed).put("textIds", new JSONArray(beforeText)));
        save("live-quality-held.json", records.getJSONObject(records.length() - 1).toString(2));
        long positiveDecisions = armed.getLong("decisions");
        android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_LIVE_CASE schema=1 phase=SMALL_BEGIN");
        show("text", null, true);
        await("Actual live below-minimum admission retires real visual state", 20000, () -> {
            JSONObject value = liveDiagnostics();
            return value.optLong("decisions") > positiveDecisions && value.optBoolean("textOnly")
                    && value.optInt("visualTracks", -1) == 0 && value.optInt("textTracks") > 0;
        });
        JSONObject small = liveDiagnostics(); java.util.Set<Integer> afterText = liveTextIds();
        records.put(new JSONObject().put("phase", "small").put("diagnostics", small).put("textIds", new JSONArray(afterText)));
        save("live-small.json", records.getJSONObject(records.length() - 1).toString(2));
        assertEquals("Actual below-minimum policy admission", "TEXT_ONLY_BELOW_MINIMUM", small.getString("decision"));
        assertTrue("Visual retirement was nonvacuous", small.getLong("retiredVisual") > armed.getLong("retiredVisual"));
        assertTrue("Below-minimum transition invalidates the held actual old document", small.getLong("document") > ((Number) actualOutput.get("document")).longValue());
        java.util.Set<Integer> retained = new java.util.HashSet<>(beforeText); retained.retainAll(afterText);
        assertFalse("At least one exact pre-transition text track identity survives", retained.isEmpty());
        android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_LIVE_CASE schema=1 phase=RELEASE_OLD_POSITIVE_QUALITY");
        qualityRelease.countDown();
        assertTrue("Original QUALITY output callback returns", qualityReturned.await(8, TimeUnit.SECONDS));
        clearQualityHook();
        assertNull("No timeout or interruption manufactured the result", qualityHookFailure.get());
        await("Actual old QUALITY worker exits through its fresh source barrier", () -> !liveQualityExecuting());
        String rejected = actualQualityDrop(actualOutput, small.getLong("document"));
        save("live-quality-rejected.json", new JSONObject().put("schemaVersion", 1).put("heldOutput", new JSONObject(actualOutput))
                .put("rawNativeDrop", rejected == null ? JSONObject.NULL : rejected).put("diagnostics", liveDiagnostics()).toString(2));
        assertNotNull("Exact held original positive tuple must reach the actual BELOW_MINIMUM rejection branch", rejected);
        lateQualityQualified = true;
        long smallDecisions = small.getLong("decisions");
        await("Three more actual below-minimum captures retain independent text", 20000, () -> {
            JSONObject value = liveDiagnostics();
            if (value.optInt("visualTracks", -1) != 0) throw new AssertionError("Visual tracks returned during verified small scene");
            return value.optLong("decisions") >= smallDecisions + 3 && value.optBoolean("textOnly") && value.optInt("textTracks") > 0;
        });
        JSONObject stable = liveDiagnostics(); records.put(new JSONObject().put("phase", "small-stable").put("diagnostics", stable)
                .put("releasedActualPositiveQuality", new JSONObject(actualOutput)).put("lateQualityBoundaryQualified", lateQualityQualified));
        save("live-small-stable.json", records.getJSONObject(records.length() - 1).toString(2));
        android.util.Log.i("NativeImageSizeFixture", "NATIVE_IMAGE_LIVE_CASE schema=1 phase=SMALL_STABLE");
        passed = true;
    }

    private JSONObject coldExcludedState() throws Exception {
        com.subhub.app.appmode.AppModeManager mode = new com.subhub.app.appmode.AppModeManager(context);
        JSONObject image = liveDiagnostics(), ocr = coldOcrDiagnostics();
        JSONArray nativeRows = nativeRowsSince("NATIVE_IMAGE_COLD_OCR schema=1 phase=BEGIN", null);
        JSONObject state = new JSONObject().put("schemaVersion", 1).put("observedMs", SystemClock.uptimeMillis())
                .put("armed", mode.isArmed()).put("allApps", mode.isAllApps()).put("includedPackages", new JSONArray(mode.getIncludedPackages()))
                .put("shouldRecognize", mode.shouldRecognize(targetPackage)).put("recognitionActive", field(livePipeline(), "recognitionActive"))
                .put("foreground", com.subhub.app.appmode.ForegroundAppState.snapshot().packageName)
                .put("image", image).put("ocr", ocr).put("rawVisualNativeRecords", nativeRows);
        return state;
    }


    private void assertColdExcluded(JSONObject state) throws Exception {
        JSONObject image = state.getJSONObject("image"), ocr = state.getJSONObject("ocr");
        assertTrue(state.getBoolean("armed")); assertFalse(state.getBoolean("allApps")); assertEquals(0, state.getJSONArray("includedPackages").length());
        assertFalse(state.getBoolean("shouldRecognize")); assertFalse(state.getBoolean("recognitionActive"));
        assertFalse(image.getBoolean("firstVisualFramePublished")); assertFalse(image.getBoolean("textOnlySourceReady"));
        assertEquals(0L, image.getLong("decisions")); assertEquals(0L, ocr.getLong("visualFrames"));
        assertEquals(0L, ocr.getLong("ocrRuns")); assertEquals(0, state.getJSONArray("rawVisualNativeRecords").length());
    }

    private Bundle confirmExistingFrame(Bundle previous, String pattern) throws Exception {
        String nonce = UUID.randomUUID().toString().replace("-", "");
        CountDownLatch completed = new CountDownLatch(1); AtomicReference<Bundle> response = new AtomicReference<>();
        Intent confirm = fixtureIntent().putExtra("confirmFrameOnly", pattern == null).putExtra("updateSourcePattern", pattern != null)
                .putExtra("sourcePattern", pattern).putExtra("mode", previous.getString("mode")).putExtra("command", command)
                .putExtra("fixtureInstance", previous.getString("fixtureInstance")).putExtra("rootRevision", previous.getInt("rootRevision"))
                .putExtra("confirmationNonce", nonce).putExtra("receiver", new ResultReceiver(new Handler(Looper.getMainLooper())) {
                    @Override protected void onReceiveResult(int code, Bundle value) {
                        if (code == 0 && value != null && nonce.equals(value.getString("confirmationNonce"))) { response.set(value); completed.countDown(); }
                    }
                });
        start(confirm); assertTrue("New native frame for the same actual Views", completed.await(8, TimeUnit.SECONDS));
        Bundle observed = response.get(); assertNotNull(observed);
        assertEquals(command, observed.getInt("command")); assertEquals(previous.getInt("rootRevision"), observed.getInt("rootRevision"));
        assertEquals(previous.getString("fixtureInstance"), observed.getString("fixtureInstance"));
        assertTrue(observed.getLong("frameSerial") > previous.getLong("frameSerial"));
        return observed;
    }

    private Bundle steadyProductFrame(Bundle initial) throws Exception {
        long started = SystemClock.uptimeMillis(), deadline = started + 8000;
        Bundle latest = initial; JSONArray attempts = new JSONArray(); boolean ready = false;
        try {
            for (int attempt = 1; attempt <= 8 && SystemClock.uptimeMillis() < deadline; attempt++) {
                JSONObject row = new JSONObject().put("attempt", attempt); attempts.put(row);
                JSONObject excludedBefore = coldExcludedState(); row.put("excludedBefore", excludedBefore); assertColdExcluded(excludedBefore);
                if (!targetPackage.equals(com.subhub.app.appmode.ForegroundAppState.snapshot().packageName)) continue;
                JSONObject before = productWindowTuple(); row.put("before", before == null ? JSONObject.NULL : before);
                if (before == null) continue;
                long priorSerial = latest.getLong("frameSerial"); latest = confirmExistingFrame(latest, null);
                JSONObject after = productWindowTuple(); row.put("after", after == null ? JSONObject.NULL : after)
                        .put("priorSerial", priorSerial).put("frameSerial", latest.getLong("frameSerial"))
                        .put("fixtureCommand", latest.getInt("command")).put("rootRevision", latest.getInt("rootRevision"))
                        .put("fixtureInstance", latest.getString("fixtureInstance")).put("committedMs", latest.getLong("committedAt"));
                JSONObject excludedAfter = coldExcludedState(); row.put("excludedAfter", excludedAfter); assertColdExcluded(excludedAfter);
                if (after != null && before.getJSONObject("tuple").toString().equals(after.getJSONObject("tuple").toString())) { ready = true; break; }
            }
        } finally {
            save("cold-window-ready.json", new JSONObject().put("schemaVersion", 1).put("startedMs", started)
                    .put("finishedMs", SystemClock.uptimeMillis()).put("maximumSetupMs", 8000).put("maximumAttempts", 8)
                    .put("nativeSnapshotPrimerReads", 0).put("ready", ready).put("attempts", attempts).toString(2));
        }
        assertTrue("Existing excluded chat has the same actual product window across a new frame", ready); return latest;
    }

    private JSONObject productWindowTuple() throws Exception {
        long started = SystemClock.uptimeMillis();
        AccessibilityService service = (AccessibilityService) field(livePipeline(), "host");
        android.view.WindowManager manager = service.getSystemService(android.view.WindowManager.class); assertNotNull(manager);
        android.util.DisplayMetrics metrics = new android.util.DisplayMetrics(); manager.getDefaultDisplay().getRealMetrics(metrics);
        java.util.List<android.view.accessibility.AccessibilityWindowInfo> windows = service.getWindows();
        if (windows == null) return null;
        JSONObject found = null;
        try {
            assertTrue(windows.size() <= 32);
            for (android.view.accessibility.AccessibilityWindowInfo window : windows) {
                assertNotNull(window);
                if (window.getType() != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION || window.getDisplayId() != 0) continue;
                AccessibilityNodeInfo root = window.getRoot(); if (root == null) continue;
                try {
                    if (!targetPackage.contentEquals(root.getPackageName() == null ? "" : root.getPackageName())) continue;
                    assertNull("Unique actual product target window", found);
                    android.graphics.Rect box = new android.graphics.Rect(); window.getBoundsInScreen(box);
                    if (root.getWindowId() != window.getId() || box.isEmpty() || box.left < 0 || box.top < 0
                            || box.right > metrics.widthPixels || box.bottom > metrics.heightPixels) return null;
                    found = new JSONObject().put("id", window.getId()).put("package", root.getPackageName().toString())
                            .put("type", window.getType()).put("display", window.getDisplayId())
                            .put("bounds", new JSONArray(new int[]{box.left, box.top, box.right, box.bottom}))
                            .put("realWidth", metrics.widthPixels).put("realHeight", metrics.heightPixels).put("densityDpi", metrics.densityDpi);
                } finally { root.recycle(); }
            }
        } finally { for (android.view.accessibility.AccessibilityWindowInfo window : windows) if (window != null) window.recycle(); }
        return found == null ? null : new JSONObject().put("startedMs", started).put("finishedMs", SystemClock.uptimeMillis())
                .put("serviceClass", service.getClass().getName()).put("tuple", found);
    }

    private Object field(Object owner, String name) throws Exception {
        java.lang.reflect.Field value = owner.getClass().getDeclaredField(name); value.setAccessible(true); return value.get(owner);
    }

    private JSONArray nativeRowsSince(String begin, String end) throws Exception {
        String command = "logcat -d -t 5000 -v raw --pid=" + android.os.Process.myPid()
                + " -s NativeImageSizeFixture:I ScreenshotA11y:I DetectionEngine:I";
        String raw;
        try (android.os.ParcelFileDescriptor descriptor = ui.executeShellCommand(command);
                java.io.FileInputStream input = new java.io.FileInputStream(descriptor.getFileDescriptor())) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) != -1) { if (bytes.size() + count > 1048576) throw new IllegalStateException("Bounded own log exceeded"); bytes.write(buffer, 0, count); }
            raw = bytes.toString(StandardCharsets.UTF_8.name());
        }
        boolean inside = false; int begins = 0, ends = 0; JSONArray selected = new JSONArray();
        for (String row : raw.split("\\r?\\n")) {
            String line = row.trim();
            if (line.equals(begin)) { inside = true; begins++; continue; }
            if (end != null && line.equals(end)) { inside = false; ends++; continue; }
            if (inside && line.contains("INFERENCE_NATIVE_")) selected.put(line);
        }
        assertEquals("Unique actual native interval begin", 1, begins);
        if (end != null) assertEquals("Unique actual native interval end", 1, ends);
        return selected;
    }

    private String preparePositive() throws Exception {
        String expected = InstrumentationRegistry.getArguments().getString("image_size_positive_sha256");
        assertNotNull("Parent must stage the frozen public photo and its exact hash", expected);
        assertTrue(expected.matches("[a-f0-9]{64}"));
        File staged = new File(context.getFilesDir(), "native-image-size-positive.png");
        assertTrue(staged.isFile()); assertTrue(staged.length() > 0 && staged.length() <= 2097152);
        assertEquals(expected, hash(staged));
        File exports = new File(context.getCacheDir(), "censor-lab/exports"); assertTrue(exports.isDirectory() || exports.mkdirs());
        grantedFile = new File(exports, "native-minimum-" + UUID.randomUUID().toString().replace("-", "") + ".png");
        assertFalse(grantedFile.exists());
        try (FileInputStream input = new FileInputStream(staged); FileOutputStream output = new FileOutputStream(grantedFile)) {
            byte[] buffer = new byte[8192]; int count; while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
        assertEquals(expected, hash(grantedFile));
        grantedUri = FileProvider.getUriForFile(context, "com.subhub.app.updates", grantedFile);
        return expected;
    }

    private Bundle show(String mode, String positiveHash, boolean textPositive) throws Exception {
        int selected = ++command; CountDownLatch frame = new CountDownLatch(1); AtomicReference<Bundle> reply = new AtomicReference<>();
        Intent target = fixtureIntent().putExtra("mode", mode).putExtra("command", selected).putExtra("textPositive", textPositive).putExtra("receiver",
                new ResultReceiver(new Handler(Looper.getMainLooper())) {
                    @Override protected void onReceiveResult(int code, Bundle data) {
                        if (code == 0 && data != null && data.getInt("command", -1) == selected) { reply.set(data); frame.countDown(); }
                    }
                });
        if (positiveHash != null) target.setData(grantedUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra("positiveSha256", positiveHash);
        start(target); assertTrue("New hardware frame for native fixture command", frame.await(8, TimeUnit.SECONDS));
        instrumentation.waitForIdleSync(); Bundle acknowledgement = reply.get(); assertNotNull(acknowledgement);
        assertTrue(acknowledgement.getLong("frameSerial") > 0); assertTrue(acknowledgement.getLong("committedAt") > 0);
        await("Actual separate native fixture root", this::fixtureVisible);
        return acknowledgement;
    }

    private Observation observe(String mode, String positiveHash) throws Exception {
        return observe(mode, positiveHash, null);
    }

    private Observation observe(String mode, String positiveHash, String arrivalMode) throws Exception {
        Bundle acknowledgement = steadyReaderFrame(show(mode, positiveHash, false)); int selected = command;
        AccessibilityNodeInfo root = ui.getRootInActiveWindow(); assertNotNull(root); int window;
        try { assertEquals(targetPackage, root.getPackageName().toString()); window = root.getWindowId(); } finally { root.recycle(); }
        NativeImageSizeSnapshot.Source source = new NativeImageSizeSnapshot.Source(sourceOwner, sourceConfig, 1, selected, selected, 0);
        // This is screenshot API rate limiting only; the command's native frame commit is separate evidence.
        long wait = lastCapture + 350 - SystemClock.uptimeMillis(); if (wait > 0) SystemClock.sleep(wait);
        String warmup = InstrumentationRegistry.getArguments().getString("image_size_reader_warmup");
        if (warmup != null && !"true".equals(warmup)) throw new IllegalArgumentException("Unknown reader warmup argument");
        if ("true".equals(warmup)) {
            if (!"background".equals(mode) || selected != 1) throw new IllegalArgumentException("Single background primer only");
            NativeImageSizeSnapshot primer = reader.read(source, targetPackage, window, () -> true, SystemClock.uptimeMillis() + 250);
            save("reader-prime.json", snapshot(primer).toString(2));
        }
        NativeImageSizeSnapshot before = reader.read(source, targetPackage, window, () -> command == selected, SystemClock.uptimeMillis() + 250);
        if (arrivalMode != null) acknowledgement = show(arrivalMode, positiveHash, false);
        int afterCommand = command;
        NativeImageSizeSnapshot.Source afterSource = arrivalMode == null ? source
                : new NativeImageSizeSnapshot.Source(sourceOwner, sourceConfig, 1, afterCommand, afterCommand, 0);
        long dispatched = SystemClock.uptimeMillis(); lastCapture = dispatched;
        CountDownLatch arrived = new CountDownLatch(1);
        boolean verifyReadback = "windowReadbackMatchesSoftwareAndRetiresScratch".equals(testName.getMethodName());
        CountDownLatch captured = new CountDownLatch(1); AtomicReference<Bitmap> image = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>(); long[] callback = {-1};
        JSONObject descriptor = new JSONObject();
        lease.service.takeScreenshotOfWindow(window, Runnable::run, new AccessibilityService.TakeScreenshotCallback() {
            @Override public void onSuccess(AccessibilityService.ScreenshotResult value) {
                callback[0] = SystemClock.uptimeMillis();
                arrived.countDown();
                try (HardwareBuffer buffer = value.getHardwareBuffer()) {
                    descriptor.put("bufferWidth", buffer.getWidth()).put("bufferHeight", buffer.getHeight())
                            .put("bufferLayers", buffer.getLayers()).put("bufferFormat", buffer.getFormat())
                            .put("bufferUsage", buffer.getUsage())
                            .put("bufferSrgb", android.graphics.ColorSpace.get(
                                    android.graphics.ColorSpace.Named.SRGB).equals(value.getColorSpace()));
                    Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, value.getColorSpace());
                    if (hardware == null) throw new IllegalStateException("Missing hardware screenshot");
                    try {
                        if (verifyReadback) {
                            com.subhub.app.service.InferenceBitmapPreparerAndroidTest.verifyWindowCopy(hardware, buffer);
                            descriptor.put("directVerified", true);
                        }
                        image.set(hardware.copy(Bitmap.Config.ARGB_8888, false));
                    } finally { hardware.recycle(); }
                } catch (Exception | Error error) { failure.set(error); } finally { captured.countDown(); }
            }
            @Override public void onFailure(int code) {
                failure.set(new IllegalStateException("Native window screenshot failure " + code));
                arrived.countDown();
                captured.countDown();
            }
        });
        // The exhaustive readback checks run inside the hardware buffer lease. Measure
        // delivery independently so pixel comparisons cannot masquerade as an SDK stall.
        if (verifyReadback) {
            assertTrue("Window screenshot callback did not arrive", arrived.await(8, TimeUnit.SECONDS));
            assertTrue("Window readback verification did not finish", captured.await(30, TimeUnit.SECONDS));
        } else {
            assertTrue("Actual SDK34+ window screenshot callback", captured.await(8, TimeUnit.SECONDS));
        }
        if (failure.get() != null) throw new AssertionError("Native screenshot failed", failure.get());
        Bitmap bitmap = image.get(); assertNotNull(bitmap);
        NativeImageSizeSnapshot after = reader.read(afterSource, targetPackage, window, () -> command == afterCommand, SystemClock.uptimeMillis() + 250);
        NativeImageSizePolicy.Capture capture = new NativeImageSizePolicy.Capture(before.scope, selected, dispatched, callback[0],
                bitmap.getWidth(), bitmap.getHeight(), true, command == selected);
        NativeImageRasterWitness.Raster raster = actualRaster(bitmap);
        NativeImageSizePolicy.Result result = NativeImageSizePolicy.evaluate(before, capture, after, 1000, raster);
        String capturedRgb = rgbHash(bitmap);
        JSONObject rasterRecord;
        Bitmap rasterPixels = Bitmap.createBitmap(raster.pixels, raster.width, raster.height, Bitmap.Config.ARGB_8888);
        try {
            try (FileOutputStream output = new FileOutputStream(new File(evidence, "command-" + selected + "-raster.png"))) {
                assertTrue("Retain the exact captured raster passed to the real policy", rasterPixels.compress(Bitmap.CompressFormat.PNG, 100, output));
            }
            rasterRecord = new JSONObject().put("schemaVersion", 1).put("width", raster.width).put("height", raster.height)
                    .put("sourceWidth", raster.sourceWidth).put("sourceHeight", raster.sourceHeight)
                    .put("sourceRgbSha256", capturedRgb).put("rasterRgbSha256", rgbHash(rasterPixels))
                    .put("constructedFromActualCapture", true).put("callerPixelAliasRetained", false);
        } finally { rasterPixels.recycle(); }
        JSONObject row = descriptor.put("command", selected).put("mode", mode).put("decision", result.decision.name())
                .put("reason", result.reason.name()).put("layoutReason", result.layoutReason)
                .put("arrivalMode", arrivalMode == null ? JSONObject.NULL : arrivalMode).put("afterCommand", afterCommand)
                .put("syntheticOnly", true).put("realClientQualified", false).put("metadataComplete", before.completeReportedTree() && after.completeReportedTree())
                .put("imageCount", result.imageCount).put("minimumSourceSide", result.minimumSourceSide)
                .put("before", snapshot(before)).put("after", snapshot(after)).put("captureWidth", bitmap.getWidth())
                .put("captureHeight", bitmap.getHeight()).put("captureDispatchedMs", dispatched).put("captureCallbackMs", callback[0])
                .put("capturedRgbSha256", capturedRgb).put("raster", rasterRecord).put("rgbOrder", "row-major top-to-bottom red green blue bytes")
                .put("fixtureFrameSerial", acknowledgement.getLong("frameSerial")).put("fixtureCommittedMs", acknowledgement.getLong("committedAt"))
                .put("maxAgeMs", 1000).put("compositorPixelClockQualified", false);
        records.put(row); save("command-" + selected + ".json", row.toString(2));
        try (FileOutputStream output = new FileOutputStream(new File(evidence, "command-" + selected + ".png"))) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output));
        }
        return new Observation(bitmap, acknowledgement, result, before, after);
    }

    private Bundle steadyReaderFrame(Bundle initial) throws Exception {
        long started = SystemClock.uptimeMillis(), deadline = started + 8000;
        JSONArray attempts = new JSONArray(); Bundle latest = initial; boolean ready = false;
        try {
            for (int attempt = 1; attempt <= 8 && SystemClock.uptimeMillis() < deadline; attempt++) {
                if (attempt > 1) {
                    Thread.sleep(Math.min(500L, Math.max(0L, deadline - SystemClock.uptimeMillis())));
                    if (SystemClock.uptimeMillis() >= deadline) break;
                }
                JSONArray cleanup = new JSONArray(); JSONObject uiRoot = windowUiWitness(cleanup, "steady");
                Integer requested = uiRoot.optBoolean("matchesExpectedPackage") && !uiRoot.isNull("windowId") ? uiRoot.getInt("windowId") : null;
                JSONObject before = boundWindowContextWitness(cleanup, requested), beforeTuple = steadyTuple(before, requested);
                JSONObject row = new JSONObject().put("attempt", attempt).put("ui", uiRoot).put("before", before)
                        .put("beforeTuple", beforeTuple == null ? JSONObject.NULL : beforeTuple).put("cleanupFailures", cleanup);
                attempts.put(row); assertEquals("Readiness handles retired", 0, cleanup.length());
                if (beforeTuple == null) continue;
                String nonce = UUID.randomUUID().toString().replace("-", "");
                CountDownLatch frame = new CountDownLatch(1); AtomicReference<Bundle> response = new AtomicReference<>();
                Intent confirm = fixtureIntent().putExtra("confirmFrameOnly", true).putExtra("mode", latest.getString("mode"))
                        .putExtra("command", command).putExtra("fixtureInstance", latest.getString("fixtureInstance"))
                        .putExtra("rootRevision", latest.getInt("rootRevision")).putExtra("confirmationNonce", nonce)
                        .putExtra("receiver", new ResultReceiver(new Handler(Looper.getMainLooper())) {
                            @Override protected void onReceiveResult(int code, Bundle value) {
                                if (code == 0 && value != null && nonce.equals(value.getString("confirmationNonce"))) { response.set(value); frame.countDown(); }
                            }
                        });
                start(confirm);
                assertTrue("Bounded actual unchanged-Views frame", frame.await(Math.max(1, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS));
                Bundle observed = response.get(); assertNotNull(observed);
                row.put("frameCommand", observed.getInt("command")).put("fixtureInstance", observed.getString("fixtureInstance"))
                        .put("rootRevision", observed.getInt("rootRevision")).put("priorSerial", latest.getLong("frameSerial"))
                        .put("frameSerial", observed.getLong("frameSerial")).put("requestedMs", observed.getLong("confirmationRequestedMs"))
                        .put("committedMs", observed.getLong("committedAt")).put("confirmationOnly", observed.getBoolean("confirmationOnly"));
                assertEquals(command, observed.getInt("command"));
                assertEquals(latest.getString("fixtureInstance"), observed.getString("fixtureInstance"));
                assertEquals(latest.getInt("rootRevision"), observed.getInt("rootRevision"));
                assertTrue(observed.getBoolean("confirmationOnly") && observed.getLong("frameSerial") > latest.getLong("frameSerial"));
                latest = observed;
                JSONObject after = boundWindowContextWitness(cleanup, requested), afterTuple = steadyTuple(after, requested);
                row.put("after", after).put("afterTuple", afterTuple == null ? JSONObject.NULL : afterTuple);
                assertEquals("Actual readiness handles retired", 0, cleanup.length());
                if (afterTuple != null && beforeTuple.toString().equals(afterTuple.toString())) { ready = true; break; }
            }
        } finally {
            save("window-ready-command-" + command + ".json", new JSONObject().put("schemaVersion", 1)
                    .put("startedMs", started).put("finishedMs", SystemClock.uptimeMillis()).put("maximumSetupMs", 8000)
                    .put("maximumAttempts", 8).put("nativeSnapshotPrimerReads", 0).put("ready", ready).put("attempts", attempts).toString(2));
        }
        assertTrue("Actual same service window tuple across a fresh unchanged fixture frame", ready);
        return latest;
    }

    private JSONObject steadyTuple(JSONObject context, Integer requested) throws Exception {
        if (requested == null || requested < 0 || !"RECORDED".equals(context.optString("windowReadStatus"))
                || context.optInt("realWidth") <= 0 || context.optInt("realHeight") <= 0 || context.optInt("displayId", -1) != 0) return null;
        JSONObject found = null; JSONArray windows = context.getJSONArray("windows");
        for (int index = 0; index < windows.length(); index++) {
            JSONObject window = windows.getJSONObject(index);
            if (window.optInt("id", -1) != requested) continue;
            if (found != null || window.optInt("type", -1) != 1 || window.optInt("displayId", -1) != 0
                    || !window.optBoolean("rootPresent") || !targetPackage.equals(window.optString("rootPackage"))
                    || window.optInt("rootWindowId", -1) != requested) return null;
            JSONArray bounds = window.optJSONArray("bounds");
            if (bounds == null || bounds.length() != 4 || bounds.getInt(0) < 0 || bounds.getInt(1) < 0
                    || bounds.getInt(2) <= bounds.getInt(0) || bounds.getInt(3) <= bounds.getInt(1)
                    || bounds.getInt(2) > context.getInt("realWidth") || bounds.getInt(3) > context.getInt("realHeight")) return null;
            found = new JSONObject().put("id", requested).put("package", window.getString("rootPackage"))
                    .put("type", window.getInt("type")).put("display", window.getInt("displayId")).put("bounds", bounds)
                    .put("realWidth", context.getInt("realWidth")).put("realHeight", context.getInt("realHeight"))
                    .put("densityDpi", context.getInt("densityDpi"));
        }
        return found;
    }

    private void requireStableMetadata(Observation observed) {
        boolean stable = observed.before.completeReportedTree() && observed.after.completeReportedTree()
                && observed.before.scope.same(observed.after.scope)
                && observed.result.reason != NativeImageSizePolicy.Reason.TIMING_UNKNOWN
                && observed.result.reason != NativeImageSizePolicy.Reason.TREE_CHANGED
                && observed.result.reason != NativeImageSizePolicy.Reason.GEOMETRY_UNKNOWN
                && observed.result.reason != NativeImageSizePolicy.Reason.FLAGS_UNKNOWN;
        if (!stable) metadataInconclusive = true;
        Assume.assumeTrue("INCONCLUSIVE_METADATA_UNKNOWN: " + observed.before.status + "/" + observed.after.status
                + "/" + observed.result.reason + "; no reader retries or relaxed budgets", stable);
    }

    private JSONObject snapshot(NativeImageSizeSnapshot snapshot) throws Exception {
        JSONArray nodes = new JSONArray();
        for (NativeImageSizeSnapshot.Node node : snapshot.nodes) nodes.put(new JSONObject().put("parent", node.parent).put("childIndex", node.childIndex)
                .put("children", node.children).put("class", node.className).put("resourceId", node.resourceId == null ? JSONObject.NULL : node.resourceId).put("visible", node.visible).put("opaqueText", node.opaqueText)
                .put("screen", bounds(node.screen)).put("window", bounds(node.window)).put("local", bounds(node.local)));
        JSONObject value = new JSONObject().put("status", snapshot.status.name()).put("readId", snapshot.readId)
                .put("startedMs", snapshot.startedMs).put("finishedMs", snapshot.finishedMs).put("nodes", nodes);
        if (snapshot.scope != null) value.put("windowId", snapshot.scope.windowId).put("window", bounds(snapshot.scope.window))
                .put("serviceFlags", snapshot.scope.serviceFlags);
        return value;
    }

    private NativeImageRasterWitness.Raster actualRaster(Bitmap source) {
        com.subhub.app.service.InferenceBitmapPreparer.Prepared prepared =
                com.subhub.app.service.InferenceBitmapPreparer.prepare(source, 320, false);
        assertNotNull("Actual full-aspect captured raster", prepared);
        try {
            int width = prepared.bitmap.getWidth(), height = prepared.bitmap.getHeight();
            int[] pixels = new int[width * height];
            prepared.bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            return new NativeImageRasterWitness.Raster(pixels, width, height, source.getWidth(), source.getHeight());
        } finally { if (prepared.bitmap != source && !prepared.bitmap.isRecycled()) prepared.bitmap.recycle(); }
    }
    private JSONObject liveDiagnostics() {
        try {
            Object value = ScreenshotAccessibilityService.class.getMethod("nativeImageSizeDiagnostics").invoke(null);
            JSONObject result;
            if (value instanceof JSONObject) result = new JSONObject(value.toString());
            else if (value instanceof java.util.Map) result = new JSONObject((java.util.Map<?, ?>) value);
            else throw new IllegalStateException("Unsupported runtime diagnostic result type");
            if (result.optInt("schemaVersion", result.optInt("schema", -1)) != 1) throw new IllegalStateException("Unknown runtime diagnostic schema");
            lastLiveDiagnostics = result; return result;
        } catch (Exception failure) { throw new IllegalStateException("Actual product diagnostics unavailable", failure); }
    }
    private JSONObject coldOcrDiagnostics() {
        try {
            Object pipeline = livePipeline();
            java.lang.reflect.Field configField = pipeline.getClass().getDeclaredField("detectorConfig"); configField.setAccessible(true);
            DetectorConfig config = (DetectorConfig) configField.get(pipeline);
            java.lang.reflect.Field textField = pipeline.getClass().getDeclaredField("textSmutConfig"); textField.setAccessible(true);
            com.subhub.app.detection.text.TextSmutConfig text = (com.subhub.app.detection.text.TextSmutConfig) textField.get(pipeline);
            DiagnosticsRepository.Snapshot actual = DiagnosticsRepository.snapshot();
            return new JSONObject().put("schemaVersion", 1).put("mode", actual.getMode()).put("running", actual.isRunning())
                    .put("visualFrames", actual.getFrames()).put("ocrRuns", actual.getOcrRuns()).put("staleOcrResults", actual.getStaleOcrResults())
                    .put("accessibilityCandidates", actual.getLastAccessibilityTextCandidates()).put("accessibilityStable", actual.getLastAccessibilityTextStable())
                    .put("lastOcrStable", actual.getLastOcrTextStable()).put("inferenceThreads", config.getInferenceThreads())
                    .put("textEnabled", text != null && text.isEnabled());
        } catch (Exception error) { throw new IllegalStateException("Actual OCR diagnostics unavailable", error); }
    }
    private JSONArray actualOcrTextTracks() throws Exception {
        Object pipeline = livePipeline();
        java.lang.reflect.Field trackerField = pipeline.getClass().getDeclaredField("tracker"); trackerField.setAccessible(true);
        ObjectTracker tracker = (ObjectTracker) trackerField.get(pipeline); assertNotNull(tracker);
        JSONArray tracks = new JSONArray();
        for (TrackedObject track : tracker.activeTracks()) {
            assertTrue("Every cold text track must originate in real screenshot OCR", track.getClassName().startsWith("TEXT_SMUT_OCR_")
                    && track.getObservationSource() == Detection.ObservationSource.OCR);
            BBox box = track.getBox();
            tracks.put(new JSONObject().put("id", track.getId()).put("class", track.getClassName()).put("category", track.getCategory())
                    .put("source", track.getObservationSource().name()).put("confidence", track.getConfidence())
                    .put("box", new JSONArray(new int[]{box.getX(), box.getY(), box.getWidth(), box.getHeight()})));
        }
        return tracks;
    }
    private JSONObject suppressedNativeTextWitness() throws Exception {
        AccessibilityNodeInfo root = ui.getRootInActiveWindow(); assertNotNull(root);
        java.util.ArrayDeque<AccessibilityNodeInfo> pending = new java.util.ArrayDeque<>(); pending.add(root);
        JSONArray nodes = new JSONArray(); int textNodes = 0, body = 0, chat = 0; long deadline = SystemClock.uptimeMillis() + 2000;
        try {
            while (!pending.isEmpty()) {
                AccessibilityNodeInfo node = pending.removeFirst();
                try {
                    assertTrue("Bounded synthetic native text witness", nodes.length() < 900 && SystemClock.uptimeMillis() < deadline);
                    assertTrue("Only the separate authored synthetic package", node.getPackageName() != null && targetPackage.contentEquals(node.getPackageName()));
                    boolean hasText = node.getText() != null && node.getText().length() > 0;
                    boolean hasDescription = node.getContentDescription() != null && node.getContentDescription().length() > 0;
                    if (hasText || hasDescription) textNodes++;
                    String id = node.getViewIdResourceName();
                    if ((targetPackage + ":id/synthetic_text_body").equals(id)) body++;
                    if ((targetPackage + ":id/synthetic_chat_root").equals(id)) chat++;
                    nodes.put(new JSONObject().put("resourceId", id == null ? JSONObject.NULL : id)
                            .put("class", node.getClassName() == null ? JSONObject.NULL : node.getClassName().toString())
                            .put("hasText", hasText).put("hasDescription", hasDescription));
                    for (int index = 0; index < node.getChildCount(); index++) {
                        AccessibilityNodeInfo child = node.getChild(index); assertNotNull("Complete synthetic text witness", child); pending.add(child);
                    }
                } finally { node.recycle(); }
            }
        } finally { for (AccessibilityNodeInfo node : pending) node.recycle(); }
        assertEquals("Actual body structural ID survives delegate suppression", 1, body);
        assertEquals("Actual chat structural ID survives delegate suppression", 1, chat);
        return new JSONObject().put("schemaVersion", 1).put("package", targetPackage).put("textOrDescriptionNodes", textNodes).put("nodes", nodes);
    }
    private JSONObject actualColdOcrLogs() throws Exception {
        String command = "logcat -d -t 5000 -v raw --pid=" + android.os.Process.myPid()
                + " -s NativeImageSizeFixture:I ScreenshotA11y:I DetectionEngine:I";
        String raw;
        try (android.os.ParcelFileDescriptor descriptor = ui.executeShellCommand(command);
                java.io.FileInputStream input = new java.io.FileInputStream(descriptor.getFileDescriptor())) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) != -1) { if (bytes.size() + count > 1048576) throw new IllegalStateException("Bounded owned OCR log exceeded"); bytes.write(buffer, 0, count); }
            raw = bytes.toString(StandardCharsets.UTF_8.name());
        }
        boolean inside = false, ended = false; int starts = 0, ends = 0, inference = 0, publications = 0, scans = 0;
        JSONArray selected = new JSONArray();
        for (String row : raw.split("\\r?\\n")) {
            String line = row.trim();
            if (line.equals("NATIVE_IMAGE_COLD_OCR schema=1 phase=BEGIN")) { starts++; inside = true; continue; }
            if (line.equals("NATIVE_IMAGE_COLD_OCR schema=1 phase=END")) { ends++; inside = false; ended = true; continue; }
            if (!inside) continue;
            if (line.contains("INFERENCE_NATIVE_")) { inference++; selected.put(line); }
            else if (line.startsWith("TEXT_PUBLISH ")) {
                selected.put(line);
                if (line.matches("TEXT_PUBLISH source=ocr regions=[1-9][0-9]* unchangedSkipped=[0-9]+ afterMotionMs=[0-9]+")) publications++;
            } else if (line.startsWith("TEXT_SCAN ")) {
                selected.put(line);
                if (line.startsWith("TEXT_SCAN accepted candidates=0 stable=0 ")) scans++;
                if (line.matches("TEXT_SCAN accepted candidates=[1-9][0-9]* .*")) throw new AssertionError("Native Accessibility candidates invalidate OCR-only control");
            }
        }
        assertEquals("Exact owned cold begin", 1, starts); assertEquals("Exact owned cold end", 1, ends); assertTrue(ended);
        return new JSONObject().put("schemaVersion", 1).put("pid", android.os.Process.myPid())
                .put("rawVisualInferenceRecords", inference).put("positiveOcrPublications", publications)
                .put("zeroCandidateAcceptedScans", scans).put("records", selected);
    }

    private void installQualityHold() throws Exception {
        assertFalse(qualityHookInstalled);
        ownedQualityHookField = livePipeline().getClass().getDeclaredField("nativeImageQualityOutputHook"); ownedQualityHookField.setAccessible(true);
        assertNull("Do not replace another qualification owner's hook", ownedQualityHookField.get(null));
        qualityHeld = new CountDownLatch(1); qualityRelease = new CountDownLatch(1); qualityReturned = new CountDownLatch(1);
        qualityHook = facts -> {
            if (((Number) facts.get("positiveCount")).intValue() <= 0 || !heldQuality.compareAndSet(null, facts)) return;
            qualityHeld.countDown();
            try {
                if (!qualityRelease.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("Owned QUALITY hold expired");
            } catch (Exception failure) {
                qualityHookFailure.set(failure);
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new IllegalStateException("Actual original QUALITY hold failed", failure);
            } finally { qualityReturned.countDown(); }
        };
        ScreenshotAccessibilityService.setNativeImageQualityOutputHookForTest(qualityHook);
        qualityHookInstalled = true;
    }
    private void clearQualityHook() throws Exception {
        if (!qualityHookInstalled) return;
        assertSame("Only the exact owned callback may be cleared", qualityHook, ownedQualityHookField.get(null));
        ScreenshotAccessibilityService.setNativeImageQualityOutputHookForTest(null); qualityHookInstalled = false;
    }
    private boolean liveQualityExecuting() {
        try {
            Object pipeline = livePipeline(); java.lang.reflect.Field field = pipeline.getClass().getDeclaredField("detailActivity"); field.setAccessible(true);
            return ((com.subhub.app.detection.DetectionEngine.SerialActivity) field.get(pipeline)).active();
        } catch (Exception failure) { throw new IllegalStateException("Actual QUALITY lifecycle unavailable", failure); }
    }
    private String actualQualityDrop(java.util.Map<String, Object> output, long minimumDocument) throws Exception {
        String prefix = "NATIVE_IMAGE_QUALITY_DROP schema=1 epoch=" + output.get("epoch")
                + " document=" + output.get("document") + " fastSequence=" + output.get("fastSequence")
                + " window=" + output.get("window") + " positiveCount=" + output.get("positiveCount") + " currentDocument=";
        // Read only this owned process's bounded sanitized diagnostic tag. Never clear the log.
        String command = "logcat -d -t 5000 -v raw --pid=" + android.os.Process.myPid() + " -s ScreenshotA11y:I";
        try (java.io.BufferedReader lines = new java.io.BufferedReader(new java.io.InputStreamReader(
                new android.os.ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)), StandardCharsets.UTF_8))) {
            String line; int characters = 0, count = 0;
            while ((line = lines.readLine()) != null) {
                characters += line.length(); if (++count > 5200 || characters > 4194304) throw new IllegalStateException("Diagnostic log read budget");
                int start = line.indexOf(prefix);
                if (start < 0 || !line.endsWith(" textOnly=true reason=BELOW_MINIMUM")) continue;
                String suffix = line.substring(start + prefix.length()); int end = suffix.indexOf(' ');
                if (end <= 0) throw new IllegalStateException("Malformed exact quality rejection record");
                long currentDocument = Long.parseLong(suffix.substring(0, end));
                if (currentDocument >= minimumDocument) return line.substring(start);
            }
        }
        return null;
    }
    private Object livePipeline() throws Exception {
        java.lang.reflect.Field shellField = ScreenshotAccessibilityService.class.getDeclaredField("liveShell"); shellField.setAccessible(true);
        Object shell = shellField.get(null); assertNotNull("Actual live shell", shell);
        java.lang.reflect.Field pipelineField = ScreenshotAccessibilityService.class.getDeclaredField("pipeline"); pipelineField.setAccessible(true);
        Object pipeline = pipelineField.get(shell); assertNotNull("Actual legacy pipeline", pipeline); return pipeline;
    }
    private java.util.Set<Integer> liveTextIds() throws Exception {
        Object pipeline = livePipeline();
        java.lang.reflect.Field trackerField = pipeline.getClass().getDeclaredField("tracker"); trackerField.setAccessible(true);
        ObjectTracker tracker = (ObjectTracker) trackerField.get(pipeline); assertNotNull(tracker);
        java.util.Set<Integer> ids = new java.util.HashSet<>();
        for (TrackedObject track : tracker.activeTracks()) if ("text_smut".equals(track.getCategory()) || track.getCategory().startsWith("text_")) ids.add(track.getId());
        return ids;
    }
    private Object bounds(NativeImageSizeSnapshot.Bounds value) throws Exception { return value == null ? JSONObject.NULL : new JSONArray(new int[]{value.left, value.top, value.right, value.bottom}); }
    private Intent fixtureIntent() { return new Intent().setClassName(targetPackage, NativeImageSizeFixtureActivity.class.getName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP); }
    private void start(Intent intent) {
        ui.adoptShellPermissionIdentity(Manifest.permission.DUMP);
        try { context.startActivity(intent); } finally { ui.dropShellPermissionIdentity(); }
    }
    private boolean fixtureVisible() {
        AccessibilityNodeInfo root = ui.getRootInActiveWindow(); if (root == null) return false;
        try { return targetPackage.contentEquals(root.getPackageName() == null ? "" : root.getPackageName()); } finally { root.recycle(); }
    }
    private void secure(String services, String enabled) {
        ui.adoptShellPermissionIdentity(Manifest.permission.WRITE_SECURE_SETTINGS);
        try { try { assertTrue(Settings.Secure.putString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, services)); }
            finally { assertTrue(Settings.Secure.putString(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, enabled)); }
        } finally { ui.dropShellPermissionIdentity(); }
    }
    private void await(String message, BooleanSupplier ready) throws Exception { await(message, 8000, ready); }
    private void await(String message, long timeout, BooleanSupplier ready) throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeout;
        while (SystemClock.uptimeMillis() < deadline) { if (ready.getAsBoolean()) return; Thread.sleep(10); }
        fail(message);
    }
    private void save(String name, String json) throws Exception {
        File file = new File(evidence, name); assertFalse("Preserve original evidence", file.exists());
        try (FileOutputStream output = new FileOutputStream(file)) { output.write(json.getBytes(StandardCharsets.UTF_8)); }
    }
    private String hash(File file) throws Exception { return hash(new FileInputStream(file)); }
    private String hash(java.io.InputStream stream) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream input = stream) { byte[] buffer = new byte[8192]; int count; while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count); }
        return hex(digest.digest());
    }
    private String rgbHash(Bitmap bitmap) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256"); int[] row = new int[bitmap.getWidth()]; byte[] rgb = new byte[row.length * 3];
        for (int y = 0; y < bitmap.getHeight(); y++) {
            bitmap.getPixels(row, 0, row.length, 0, y, row.length, 1);
            for (int x = 0; x < row.length; x++) { int color = row[x]; rgb[x * 3] = (byte) (color >> 16); rgb[x * 3 + 1] = (byte) (color >> 8); rgb[x * 3 + 2] = (byte) color; }
            digest.update(rgb);
        }
        return hex(digest.digest());
    }
    private String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(); for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 255)); return result.toString();
    }
    private static final class Observation implements AutoCloseable {
        final Bitmap bitmap; final Bundle frame; final NativeImageSizePolicy.Result result;
        final NativeImageSizeSnapshot before, after;
        Observation(Bitmap bitmap, Bundle frame, NativeImageSizePolicy.Result result,
                NativeImageSizeSnapshot before, NativeImageSizeSnapshot after) {
            this.bitmap = bitmap; this.frame = frame; this.result = result; this.before = before; this.after = after;
        }
        @Override public void close() { bitmap.recycle(); }
    }
}
