package com.subhub.app.atmosphere;

import static org.junit.Assert.*;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.BuildConfig;
import com.subhub.app.R;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.TimedPairingFixture;
import com.subhub.app.service.ScreenshotAccessibilityService;
import com.subhub.app.settings.CaptureMethod;
import com.subhub.app.settings.SettingsRepository;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Opt-in comparison through real Gag touches, the editor, and the original Censor service. */
@SdkSuppress(minSdkVersion = 34)
public final class GagKeyboardLatencyAndroidTest {
    private static final String APP = "com.subhub.app", FIXTURE_PACKAGE = APP + ".test";
    private static final String IME = APP + "/.atmosphere.GagKeyboardService";
    private static final long TIMEOUT_MS = 8_000L;
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private UiAutomation ui;

    private record KeyTarget(int windowId, Rect bounds) { }

    private record EditorWitness(int windowId, boolean visible, boolean focused, int length, boolean expectedMatch) {
        JSONObject evidence() throws Exception {
            return new JSONObject().put("windowId", windowId).put("visible", visible).put("focused", focused)
                    .put("contentLength", length).put("expectedMatch", expectedMatch);
        }
    }

    @Test public void delayedPredictionReadKeepsImeMainResponsiveAndPreservesTypingOrder() throws Exception {
        Assume.assumeTrue("Explicit isolated-guest diagnostic", "true".equals(InstrumentationRegistry.getArguments()
                .getString("gag_latency_fixture")));
        assertTrue(BuildConfig.DEBUG && (Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish")));
        assertEquals(IME, secure(Settings.Secure.DEFAULT_INPUT_METHOD));
        assertTrue(new KeyboardPreferences(context).get(KeyboardOptions.Toggle.SUGGESTIONS));

        ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        AccessibilityServiceInfo info = ui.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        ui.setServiceInfo(info);
        String token = Long.toUnsignedString(System.nanoTime(), 16);
        String control = "am broadcast --receiver-foreground -a " + GagEditorFixtureActivity.SUGGESTION_READ_CONTROL
                + token + " -p " + FIXTURE_PACKAGE;
        boolean released = false;
        try {
            assertTrue(shell("am start -W -f 0x10008000 -a " + GagEditorFixtureActivity.ACTION + " -n "
                    + FIXTURE_PACKAGE + "/" + GagEditorFixtureActivity.class.getName() + " --es "
                    + GagEditorFixtureActivity.HOLD_SUGGESTION_READ + " " + token).contains("Status: ok"));
            int editorWindowId = awaitEditor("", -1).windowId();
            String prefix = "hello";
            for (int i = 0; i < prefix.length(); i++) {
                tap(awaitKey(String.valueOf(prefix.charAt(i)), false).bounds());
                awaitEditor(prefix.substring(0, i + 1), editorWindowId);
            }
            Rect h = awaitKey("h", false).bounds();
            Rect e = awaitKey("e", false).bounds();
            tap(awaitKey(context.getString(R.string.gag_keyboard_space), true).bounds());
            long entered = awaitHeldRead(control);
            assertTrue("Observe the hold before an Android editor timeout can finish the read",
                    SystemClock.uptimeMillis() - entered < 1_000L);
            CountDownLatch mainHandled = new CountDownLatch(1);
            new Handler(Looper.getMainLooper()).post(mainHandled::countDown);
            assertTrue("The IME main looper can dispatch while the editor holds prediction IPC",
                    mainHandled.await(600L, TimeUnit.MILLISECONDS));
            assertTrue("Dispatch occurred before an Android editor timeout could finish the read",
                    SystemClock.uptimeMillis() - entered < 1_700L);

            tap(h, false);
            tap(e, false);
            assertTrue("Release exactly the editor request observed above",
                    shell(control + " --ez release true").contains("result=2"));
            released = true;
            awaitEditor("hello he", editorWindowId);
        } finally {
            if (!released) shell(control + " --ez release true");
        }
    }

    @Test public void literalLettersReachEditorWithoutPredictionReadAhead() throws Exception {
        Assume.assumeTrue("Explicit isolated-guest diagnostic", "true".equals(InstrumentationRegistry.getArguments()
                .getString("gag_latency_fixture")));
        assertTrue(BuildConfig.DEBUG && (Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish")));
        assertEquals(IME, secure(Settings.Secure.DEFAULT_INPUT_METHOD));
        assertTrue(new KeyboardPreferences(context).get(KeyboardOptions.Toggle.SUGGESTIONS));

        String services = secure(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String enabled = secure(Settings.Secure.ACCESSIBILITY_ENABLED);
        String token = Long.toUnsignedString(System.nanoTime(), 16);
        String control = "am broadcast --receiver-foreground -a " + GagEditorFixtureActivity.SUGGESTION_READ_CONTROL
                + token + " -p " + FIXTURE_PACKAGE;
        String counters = control + " --ez report_counters true";
        boolean launchRequested = false;
        try {
            ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            assertNotNull("Accessibility automation must connect", ui);
            AccessibilityServiceInfo info = ui.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            ui.setServiceInfo(info);
            launchRequested = true;
            assertTrue(shell("am start -W -f 0x10008000 -a " + GagEditorFixtureActivity.ACTION + " -n "
                    + FIXTURE_PACKAGE + "/" + GagEditorFixtureActivity.class.getName() + " --es "
                    + GagEditorFixtureActivity.HOLD_SUGGESTION_READ + " " + token + " --ez "
                    + GagEditorFixtureActivity.DROP_COMPOSING + " true").contains("Status: ok"));
            int editorWindowId = awaitEditor("", -1).windowId();
            String word = "hello";
            Rect[] letters = new Rect[word.length()];
            for (int i = 0; i < word.length(); i++)
                letters[i] = awaitKey(String.valueOf(word.charAt(i)), false).bounds();
            Rect space = awaitKey(context.getString(R.string.gag_keyboard_space), true).bounds();

            tapForEditor(letters[0], editorWindowId, TIMEOUT_MS, word.substring(0, 1));
            awaitPredictionFixtureCounter(counters, 1, "The synthetic editor must strip a live composing span");
            assertTrue("Arm the held read after initial editor setup and composition",
                    shell(control + " --ez arm true").contains("result=0"));
            for (int i = 1; i < word.length(); i++) {
                // Leave room for the previous letter's 45 ms deferred prediction to reach the client.
                SystemClock.sleep(120L);
                try {
                    tapForEditor(letters[i], editorWindowId, 1_500L, word.substring(0, i + 1));
                } catch (TimeoutException delayed) {
                    assertFalse("An optional prediction read blocked a literal letter in the editor",
                            shell(control).contains("result=1"));
                    throw delayed;
                }
            }
            SystemClock.sleep(120L);
            assertTrue("Unfinished literal text must not trigger the armed next-word read",
                    shell(control).contains("result=0"));
            tapForEditor(space, editorWindowId, 1_500L, word + " ");
            awaitPredictionFixtureCounter(counters, 2, "A word separator must allow next-word prediction again");
            awaitEditor(word + " ", editorWindowId);
        } finally {
            try {
                if (launchRequested) shell(control + " --ez release true");
            } finally {
                restoreAccessibility(services, enabled);
            }
        }
    }

    private void awaitPredictionFixtureCounter(String control, int group, String failure) throws Exception {
        Pattern counts = Pattern.compile("data=\"drops=([0-9]+);boundary=([0-9]+)\"");
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
        do {
            var result = counts.matcher(shell(control));
            if (result.find() && Long.parseLong(result.group(group)) > 0) return;
            SystemClock.sleep(20L);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(failure);
    }

    private long awaitHeldRead(String control) throws Exception {
        Pattern held = Pattern.compile("result=1, data=\"([0-9]+)\"");
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
        do {
            var result = held.matcher(shell(control));
            if (result.find()) return Long.parseLong(result.group(1));
            SystemClock.sleep(20L);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The synthetic editor never entered its held prediction read");
    }

    @Test public void appliedGagKeysReachEditorWhilePeerRuntimeLockIsHeld() throws Exception {
        Assume.assumeTrue("Explicit isolated-guest diagnostic", "true".equals(InstrumentationRegistry.getArguments()
                .getString("gag_latency_fixture")));
        assertTrue(BuildConfig.DEBUG && (Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish")));
        assertEquals(IME, secure(Settings.Secure.DEFAULT_INPUT_METHOD));
        assertTrue("Gag must be enabled and permitted in the fresh fixture", GagParticipation.allowed(context));
        assertNotNull("Command-only automation must be available before connecting accessibility",
                instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY));
        String services = secure(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String enabled = secure(Settings.Secure.ACCESSIBILITY_ENABLED);
        assertFalse("Use a guest without another capture owner", ScreenshotAccessibilityService.isRunning()
                || "1".equals(enabled) && services != null
                && (services.contains("ScreenshotAccessibilityService") || services.contains("ScreenCapture")));
        try (AutoCloseable restore = () -> restoreAccessibility(services, enabled)) {
            ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            assertNotNull("Accessibility automation must connect", ui);
            AccessibilityServiceInfo info = ui.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            ui.setServiceInfo(info);

            RemoteFeature remote = RemoteFeature.get(context);
            assertTrue("The live configuration reader must be available", remote.recoveryReady());
            try (TimedPairingFixture.GagPairing fixture = TimedPairingFixture.activeGag(remote.store, "q", "mmph")) {
                assertTrue(shell("am start -W -f 0x10008000 -a " + GagEditorFixtureActivity.ACTION + " -n "
                        + FIXTURE_PACKAGE + "/" + GagEditorFixtureActivity.class.getName()).contains("Status: ok"));
                int editorWindowId = awaitEditor("", -1).windowId();
                String prefix = awaitLiveReplacement(editorWindowId);
                Rect letter = awaitKey("q", false).bounds();
                Rect space = awaitKey(context.getString(R.string.gag_keyboard_space), true).bounds();
                typeWhilePeerHoldsRuntimeLock(letter, space, prefix, editorWindowId);

                fixture.revoke();
                String after = prefix + "mmph ";
                tapForEditor(letter, editorWindowId, TIMEOUT_MS, after + "q");
                tapForEditor(space, editorWindowId, TIMEOUT_MS, after + "q ");
                awaitEditor(after + "q ", editorWindowId);
            }
        }
    }

    private void restoreAccessibility(String services, String enabled) {
        ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY);
        assertNotNull("Accessibility automation must disconnect before restoration", ui);
        setAccessibility(services, enabled);
        assertEquals("Exact enabled service list restored", services, secure(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES));
        assertEquals("Exact Accessibility enabled state restored", enabled, secure(Settings.Secure.ACCESSIBILITY_ENABLED));
    }

    private String awaitLiveReplacement(int editorWindowId) throws TimeoutException {
        String prefix = "";
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
        for (int attempt = 0; attempt < 8 && SystemClock.uptimeMillis() < deadline; attempt++) {
            tapForEditor(awaitKey("q", false).bounds(), editorWindowId, TIMEOUT_MS, prefix + "q");
            String changed = tapForEditor(awaitKey(context.getString(R.string.gag_keyboard_space), true).bounds(),
                    editorWindowId, TIMEOUT_MS, prefix + "q ", prefix + "mmph ");
            awaitEditor(changed, editorWindowId);
            if (changed.endsWith("mmph ")) return changed;
            prefix = changed;
        }
        throw new AssertionError("The real keyboard never applied the synthetic paired replacement");
    }

    private void typeWhilePeerHoldsRuntimeLock(Rect letter, Rect space, String prefix, int editorWindowId)
            throws InterruptedException {
        CountDownLatch acquired = new CountDownLatch(1), release = new CountDownLatch(1), releasing = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            synchronized (RuntimeSessionIdentity.LOCK) {
                acquired.countDown();
                try { release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
                finally { releasing.countDown(); }
            }
        }, "gag-test-peer-runtime");
        String expected = prefix + "q";
        TimeoutException delayed = null;
        worker.start();
        try {
            assertTrue("The simulated peer transaction acquired the real runtime lock", acquired.await(3, TimeUnit.SECONDS));
            try {
                tapForEditor(letter, editorWindowId, 1_500L, expected);
                expected = prefix + "mmph ";
                tapForEditor(space, editorWindowId, 1_500L, expected);
                assertEquals("Both editor events must arrive before the peer can release the lock", 1, releasing.getCount());
            } catch (TimeoutException timeout) { delayed = timeout; }
        } finally {
            release.countDown();
            worker.join(2_000L);
            assertFalse("The simulated peer transaction finished", worker.isAlive());
        }
        awaitEditor(expected, editorWindowId);
        if (delayed != null) throw new AssertionError("Touch reached the editor only after the runtime lock was released", delayed);
    }

    private String tapForEditor(Rect bounds, int editorWindowId, long timeoutMs, String... outcomes) throws TimeoutException {
        long[] dispatched = new long[1];
        AccessibilityEvent mutation = ui.executeAndWaitForEvent(() -> dispatched[0] = tap(bounds, false),
                event -> event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                        && event.getWindowId() == editorWindowId
                        && FIXTURE_PACKAGE.contentEquals(event.getPackageName() == null ? "" : event.getPackageName())
                        && matches(event, outcomes) != null, timeoutMs);
        try {
            assertTrue("The editor text event follows its touchscreen release", mutation.getEventTime() >= dispatched[0]);
            return matches(mutation, outcomes);
        } finally { mutation.recycle(); }
    }

    private static String matches(AccessibilityEvent event, String[] outcomes) {
        for (String outcome : outcomes) {
            if (event.getText().stream().anyMatch(outcome::contentEquals)) return outcome;
        }
        return null;
    }

    @Test public void actualKeyDeliveryAndNextWordsWhileCensorIsIdleOrActive() throws Exception {
        var args = InstrumentationRegistry.getArguments();
        Assume.assumeTrue("Explicit isolated-guest diagnostic", "true".equals(args.getString("gag_latency_fixture")));
        assertTrue(BuildConfig.DEBUG && (Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish")));
        String cohort = args.getString("gag_latency_cohort");
        String run = args.getString("gag_latency_run");
        assertTrue("Run one granted Censor condition in a new receipt namespace",
                ("idle".equals(cohort) || "active".equals(cohort)) && run != null && run.matches("[a-z0-9][a-z0-9-]{0,47}"));
        boolean active = "active".equals(cohort);
        Path folder = context.getFilesDir().toPath().resolve("gag-keyboard-latency");
        Files.createDirectories(folder);
        Path receipt = folder.resolve(run + ".json");
        assertFalse("Preserve any previous measurement", Files.exists(receipt));
        String services = secure(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String enabled = secure(Settings.Secure.ACCESSIBILITY_ENABLED);
        assertEquals("Start in the exact disabled Accessibility state", "0", enabled);
        assertNull(services);
        assertEquals(IME, secure(Settings.Secure.DEFAULT_INPUT_METHOD));
        AppModeManager appMode = new AppModeManager(context);
        assertTrue("Use the same synthetic watch scope in both cohorts", appMode.isArmed() && !appMode.isAllApps());
        assertEquals(Set.of(FIXTURE_PACKAGE), appMode.getIncludedPackages());
        SettingsRepository censorSettings = new SettingsRepository(context);
        assertEquals(CaptureMethod.APP_MODE, censorSettings.loadCaptureMethod());
        assertFalse("Use the same visual categories in both cohorts", censorSettings.loadDetectorConfig().getEnabledCategories().isEmpty());
        KeyboardPreferences keyboardSettings = new KeyboardPreferences(context);
        assertTrue(keyboardSettings.get(KeyboardOptions.Toggle.SUGGESTIONS));
        assertEquals("en", KeyboardOptions.languageTag(keyboardSettings.get(KeyboardOptions.Number.LANGUAGE),
                context.getResources().getConfiguration().getLocales().get(0).getLanguage()));

        ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        AccessibilityServiceInfo automationInfo = ui.getServiceInfo();
        automationInfo.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        ui.setServiceInfo(automationInfo);
        JSONObject evidence = new JSONObject().put("schemaVersion", 1).put("run", run).put("cohort", cohort)
                .put("runnerPid", android.os.Process.myPid());
        JSONArray samples = new JSONArray();
        evidence.put("editorMutations", samples).put("nativeAssertionsPassed", false);
        boolean activationOwned = false;
        try {
            if (active) {
                activationOwned = true;
                setAccessibility(new ComponentName(context, ScreenshotAccessibilityService.class).flattenToString(), "1");
            }
            assertTrue(shell("am start -W -f 0x10008000 -a " + GagEditorFixtureActivity.ACTION + " -n "
                    + FIXTURE_PACKAGE + "/" + GagEditorFixtureActivity.class.getName()).contains("Status: ok"));

            EditorWitness initialEditor = awaitEditor("", -1);
            int editorWindowId = initialEditor.windowId();
            evidence.put("editorBefore", initialEditor.evidence());
            if (active) {
                long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
                while (censorState().optLong("fastSequence") == 0L && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(20L);
            }
            JSONObject before = censorState();
            evidence.put("censorBefore", before);
            assertEquals("Match the granted Censor condition", active, ScreenshotAccessibilityService.isRunning());
            if (active) assertTrue("Actual pre-typing Censor admission", before.optBoolean("active") && before.optLong("fastSequence") > 0);

            String text = "hello ";
            long lastMutation = 0;
            for (int index = 0; index < text.length(); index++) {
                if (index != 0) SystemClock.sleep(120L);
                awaitEditor(text.substring(0, index), editorWindowId);
                String expected = text.substring(0, index + 1);
                char input = text.charAt(index);
                boolean space = input == ' ';
                KeyTarget key = awaitKey(space ? context.getString(R.string.gag_keyboard_space) : String.valueOf(input), space);
                Rect bounds = key.bounds();
                JSONObject lastTap = new JSONObject().put("index", index).put("imeWindowId", key.windowId())
                        .put("keyBounds", new JSONArray(new int[]{bounds.left, bounds.top, bounds.right, bounds.bottom}));
                evidence.put("lastTap", lastTap);
                long[] dispatch = new long[1];
                AccessibilityEvent mutation;
                try {
                    mutation = ui.executeAndWaitForEvent(() -> dispatch[0] = tap(bounds),
                            event -> event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                                    && event.getWindowId() == editorWindowId
                                    && FIXTURE_PACKAGE.contentEquals(event.getPackageName() == null ? "" : event.getPackageName())
                                    && event.getText().stream().anyMatch(expected::contentEquals), TIMEOUT_MS);
                } catch (TimeoutException missingMutation) {
                    try {
                        EditorWitness terminal = inspectEditor(expected);
                        evidence.put("editorAfterMissingEvent", terminal == null ? JSONObject.NULL : terminal.evidence());
                    } catch (Exception unreadable) {
                        evidence.put("editorAfterMissingEventFailure", unreadable.getClass().getName());
                    }
                    throw new AssertionError("No matching editor event for synthetic tap " + index);
                } finally {
                    lastTap.put("releaseUptimeMs", dispatch[0]);
                }
                try {
                    lastMutation = mutation.getEventTime();
                    assertTrue("Real editor text event follows its touchscreen release", lastMutation >= dispatch[0]);
                    samples.put(new JSONObject().put("index", index).put("releaseUptimeMs", dispatch[0])
                            .put("editorEventUptimeMs", lastMutation).put("releaseToEditorEventMs", lastMutation - dispatch[0]));
                } finally { mutation.recycle(); }
            }
            awaitKey("there", false);
            long nextWordObserved = SystemClock.uptimeMillis();
            evidence.put("nextWordObservedUptimeMs", nextWordObserved)
                    .put("lastEditorEventToObservedNextWordMs", nextWordObserved - lastMutation);
            JSONObject after = censorState();
            evidence.put("censorAfter", after);
            assertEquals(active, ScreenshotAccessibilityService.isRunning());
            if (active) assertTrue("Current Censor FAST capture progressed during the typing sample",
                    after.optLong("fastSequence") > before.optLong("fastSequence"));
            evidence.put("nativeAssertionsPassed", true);
        } finally {
            try {
                ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY);
                if (activationOwned) {
                    setAccessibility(services, enabled);
                    long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
                    while (ScreenshotAccessibilityService.isRunning() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(20L);
                }
                boolean restored = java.util.Objects.equals(services, secure(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
                        && java.util.Objects.equals(enabled, secure(Settings.Secure.ACCESSIBILITY_ENABLED))
                        && !ScreenshotAccessibilityService.isRunning();
                evidence.put("accessibilityRestored", restored);
                assertTrue("Exact original Accessibility state restored", restored);
            } finally {
                Files.write(receipt, evidence.toString(2).getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
            }
        }
    }

    private JSONObject censorState() {
        return new JSONObject(ScreenshotAccessibilityService.nativeImageSizeDiagnostics());
    }

    private String secure(String key) { return Settings.Secure.getString(context.getContentResolver(), key); }

    private void setAccessibility(String services, String enabled) {
        ui.adoptShellPermissionIdentity(Manifest.permission.WRITE_SECURE_SETTINGS);
        try {
            assertTrue(Settings.Secure.putString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, services));
            assertTrue(Settings.Secure.putString(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, enabled));
        } finally { ui.dropShellPermissionIdentity(); }
    }

    private String shell(String command) throws Exception {
        try (var output = new ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            for (int count; (count = output.read(buffer)) != -1; ) {
                if (bytes.size() + count > 8192) throw new IllegalStateException("Fixture launch output exceeded its bound");
                bytes.write(buffer, 0, count);
            }
            return bytes.toString(StandardCharsets.UTF_8.name());
        }
    }

    private EditorWitness awaitEditor(String expected, int windowId) {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
        do {
            EditorWitness editor = inspectEditor(expected);
            if (editor != null && editor.visible() && editor.focused() && editor.expectedMatch()
                    && (windowId < 0 || windowId == editor.windowId())) return editor;
            SystemClock.sleep(20L);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The exact synthetic editor never reported the required focused state");
    }

    private EditorWitness inspectEditor(String expected) {
        List<AccessibilityWindowInfo> windows = ui.getWindows();
        try {
            for (AccessibilityWindowInfo window : windows) {
                if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null) continue;
                try {
                    CharSequence owner = root.getPackageName();
                    if (owner == null || !FIXTURE_PACKAGE.contentEquals(owner)) continue;
                    EditorWitness editor = findEditor(root, window.getId(), expected);
                    if (editor != null) return editor;
                } finally { root.recycle(); }
            }
        } finally { for (AccessibilityWindowInfo window : windows) window.recycle(); }
        return null;
    }

    private static EditorWitness findEditor(AccessibilityNodeInfo root, int windowId, String expected) {
        CharSequence owner = root.getPackageName(), description = root.getContentDescription();
        CharSequence role = root.getClassName();
        if (owner != null && FIXTURE_PACKAGE.contentEquals(owner)
                && description != null && GagEditorFixtureActivity.EDITOR.contentEquals(description)
                && role != null && "android.widget.EditText".contentEquals(role) && root.isEditable()) {
            CharSequence actual = root.getText();
            return new EditorWitness(windowId, root.isVisibleToUser(), root.isFocused(), actual == null ? 0 : actual.length(),
                    expected.contentEquals(actual == null ? "" : actual));
        }
        for (int index = 0; index < root.getChildCount(); index++) {
            AccessibilityNodeInfo child = root.getChild(index);
            if (child == null) continue;
            try {
                EditorWitness editor = findEditor(child, windowId, expected);
                if (editor != null) return editor;
            } finally { child.recycle(); }
        }
        return null;
    }

    private KeyTarget awaitKey(String label, boolean description) {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
        do {
            KeyTarget key = keyboardKey(label, description);
            if (key != null) return key;
            SystemClock.sleep(20L);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Synthetic keyboard label never appeared: " + label);
    }

    private KeyTarget keyboardKey(String label, boolean description) {
        List<AccessibilityWindowInfo> windows = ui.getWindows();
        try {
            for (AccessibilityWindowInfo window : windows) {
                if (window.getType() != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null) continue;
                try {
                    if (APP.contentEquals(root.getPackageName() == null ? "" : root.getPackageName())) {
                        Rect bounds = findLabel(root, label, description);
                        if (bounds != null) return new KeyTarget(window.getId(), bounds);
                    }
                } finally { root.recycle(); }
            }
        } finally { for (AccessibilityWindowInfo window : windows) window.recycle(); }
        return null;
    }

    private static Rect findLabel(AccessibilityNodeInfo root, String label, boolean description) {
        CharSequence value = description ? root.getContentDescription() : root.getText();
        if (value != null && label.contentEquals(value) && root.isVisibleToUser() && root.isClickable()) {
            Rect bounds = new Rect();
            root.getBoundsInScreen(bounds);
            if (!bounds.isEmpty()) return bounds;
        }
        for (int index = 0; index < root.getChildCount(); index++) {
            AccessibilityNodeInfo child = root.getChild(index);
            if (child == null) continue;
            try {
                Rect found = findLabel(child, label, description);
                if (found != null) return found;
            } finally { child.recycle(); }
        }
        return null;
    }

    private long tap(Rect key) {
        return tap(key, true);
    }

    private long tap(Rect key, boolean waitForDispatch) {
        long down = SystemClock.uptimeMillis();
        injectTouch(down, down, MotionEvent.ACTION_DOWN, key, waitForDispatch);
        long up = SystemClock.uptimeMillis();
        injectTouch(down, up, MotionEvent.ACTION_UP, key, waitForDispatch);
        return up;
    }

    private void injectTouch(long down, long when, int action, Rect key, boolean waitForDispatch) {
        MotionEvent event = MotionEvent.obtain(down, when, action, key.centerX(), key.centerY(), 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try { assertTrue(ui.injectInputEvent(event, waitForDispatch)); }
        finally { event.recycle(); }
    }
}
