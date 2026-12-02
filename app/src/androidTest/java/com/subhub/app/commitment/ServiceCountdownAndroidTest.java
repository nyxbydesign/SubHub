package com.subhub.app.commitment;

import static org.junit.Assert.*;
import android.content.*;
import android.graphics.*;
import android.os.SystemClock;
import android.view.*;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.MainActivity;
import com.subhub.app.R;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.penance.*;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.settings.*;
import java.io.*;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.*;

public final class ServiceCountdownAndroidTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final Map<SharedPreferences, Map<String, ?>> original = new LinkedHashMap<>();
    @Before public void fixture() {
        for (String name : new String[] {SettingsRepository.PREFERENCES_NAME, PenanceManager.PREFS_NAME,
                PayPalCredentialStore.PREFS_NAME, "subhub_service_duration_ui"}) {
            SharedPreferences prefs = context.getSharedPreferences(name, 0);
            original.put(prefs, prefs.getAll());
        }
        new HardcoreAutoPayManager(context).disable();
        new PayPalCredentialStore(context).clear();
        new PaidPauseManager(context).configure(false, 500, 15);
        CommitmentManager.emergencyRelease(context);
        ControllerPinManager.setPin(context, "2468");
        ControllerPinManager.enterDomMode();
    }
    @After public void restore() {
        CommitmentManager.emergencyRelease(context);
        for (Map.Entry<SharedPreferences, Map<String, ?>> entry : original.entrySet())
            SharedPreferenceTestRestore.restore(entry.getKey(), entry.getValue());
        ControllerPinManager.enterSubMode();
    }
    private ActivityScenario<MainActivity> launch() {
        return ActivityScenario.launch(new Intent(context, MainActivity.class).setAction(Intent.ACTION_MAIN)
                .putExtra(MainActivity.EXTRA_SUPPRESS_PERMISSION_READINESS, true));
    }
    @Test public void timedServiceShowsTheClockAndAnimatesItsReveal() throws Exception {
        try (ActivityScenario<MainActivity> page = launch()) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            SystemClock.sleep(150);
            page.onActivity(a -> {
                assertTrue(CommitmentManager.start(context, 3600000, 3600000, false));
                try {
                    java.lang.reflect.Method update = MainActivity.class.getDeclaredMethod("renderCommitmentState");
                    update.setAccessible(true); update.invoke(a);
                    ServiceCountdownView clock = a.findViewById(R.id.service_countdown);
                    Field animation = ServiceCountdownView.class.getDeclaredField("reveal");
                    animation.setAccessible(true);
                    if (android.animation.ValueAnimator.areAnimatorsEnabled())
                        assertTrue(((android.animation.ValueAnimator) animation.get(clock)).isRunning());
                } catch (Exception error) { throw new AssertionError(error); }
            });
            SystemClock.sleep(900);
            page.onActivity(a -> {
                assertFalse(a.findViewById(R.id.commitment_start_panel).isShown());
                ServiceCountdownView clock = a.findViewById(R.id.service_countdown);
                assertTrue(clock.isShown());
                assertTrue(clock.getContentDescription().toString().contains(":"));
                capture(a, "clock-timed");
            });
            page.recreate();
            page.onActivity(a -> assertTrue(a.findViewById(R.id.service_countdown).isShown()));
        }
    }
    @Test public void timedServiceCountsUpWithLegacyConcealmentEnabled() {
        assertTrue(CommitmentManager.start(context, 3_600_000L, 3_600_000L, true));
        long first = CommitmentManager.currentServiceElapsedMillis(context);
        try (ActivityScenario<MainActivity> page = launch()) {
            AtomicBoolean advanced = new AtomicBoolean();
            long until = SystemClock.uptimeMillis() + 4000L;
            do {
                page.onActivity(a -> {
                    View clock = a.findViewById(R.id.service_countdown);
                    assertTrue(clock.isShown());
                    assertTrue(clock.getContentDescription().toString()
                            .startsWith(a.getString(R.string.commitment_time_served, "")));
                    advanced.set(!clock.getContentDescription().toString().equals(
                            a.getString(R.string.commitment_time_served, "00:00:00")));
                });
                if (!advanced.get()) SystemClock.sleep(50L);
            } while (!advanced.get() && SystemClock.uptimeMillis() < until);
            assertTrue("The displayed time must advance", advanced.get());
            assertTrue(CommitmentManager.currentServiceElapsedMillis(context) > first);
            assertTrue(CommitmentManager.isActive(context));
            page.recreate();
            page.onActivity(a -> assertTrue(a.findViewById(R.id.service_countdown)
                    .getContentDescription().toString().startsWith(a.getString(R.string.commitment_time_served, ""))));
        }
    }

    @Test public void permanentServiceShowsElapsedInsteadOfInfinity() {
        context.getSharedPreferences("subhub_service_duration_ui", 0).edit().putBoolean("hidden", true).commit();
        new AppModeManager(context).startPermanentService();
        try (ActivityScenario<MainActivity> page = launch()) {
            page.onActivity(a -> {
                View clock = a.findViewById(R.id.service_countdown);
                assertTrue(clock.isShown());
                assertTrue(clock.getContentDescription().toString()
                        .startsWith(a.getString(R.string.commitment_time_served, "")));
                capture(a, "clock-permanent");
            });
        }
    }

    @Test public void allSixSelectionsSurviveReopeningAndTimedServiceDoesNotResetTheChoice() {
        int[] options = {R.id.commitment_timer_1h, R.id.commitment_timer_24h,
                R.id.commitment_timer_7d, R.id.commitment_timer_30d,
                R.id.commitment_timer_permanent, R.id.service_duration_random};
        context.getSharedPreferences("subhub_service_duration_ui", 0).edit()
                .putLong("minimum", 3600000).putLong("maximum", 7200000).commit();
        try (ActivityScenario<MainActivity> page = launch()) {
            for (int option : options) {
                page.onActivity(a -> a.findViewById(option).performClick());
                page.recreate();
                page.onActivity(a -> assertTrue(a.findViewById(option).isSelected()));
            }
            page.onActivity(a -> {
                assertEquals(3600000L, ((ServiceDurationView) a.findViewById(R.id.commitment_start_panel)).selection().minimum);
                assertEquals(7200000L, ((ServiceDurationView) a.findViewById(R.id.commitment_start_panel)).selection().maximum);
                a.findViewById(R.id.commitment_timer_1h).performClick();
                try {
                    java.lang.reflect.Method start = MainActivity.class.getDeclaredMethod("startSelectedPact");
                    start.setAccessible(true); start.invoke(a);
                } catch (Exception error) { throw new AssertionError(error); }
                assertTrue(CommitmentManager.isActive(context));
                assertTrue(a.findViewById(R.id.commitment_timer_1h).isSelected());
                a.findViewById(R.id.button_protection).performClick();
                assertFalse(CommitmentManager.isActive(context));
            });
            page.recreate();
            page.onActivity(a -> {
                assertTrue(a.findViewById(R.id.commitment_start_panel).isShown());
                assertTrue(a.findViewById(R.id.commitment_timer_1h).isSelected());
            });
        }
    }

    @Test public void subCannotLeavePermanentServiceAndDomCanStopItNormally() {
        new AppModeManager(context).setArmed(true);
        ControllerPinManager.enterSubMode();
        try (ActivityScenario<MainActivity> page = launch()) {
            page.onActivity(a -> {
                View stop = a.findViewById(R.id.button_protection);
                assertEquals(.45f, stop.getAlpha(), .01f);
                stop.performClick();
                assertTrue(new AppModeManager(context).isArmed());
                assertFalse(ControllerPinManager.isDomModeActive());
                assertFalse(com.subhub.app.security.ProtectionStopPolicy.showNotificationStop(context));
                assertTrue(a.findViewById(R.id.commitment_active_panel).isShown());
            });
            androidx.test.espresso.Espresso.onView(
                    androidx.test.espresso.matcher.ViewMatchers.withHint(R.string.controller_pin_label))
                    .check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist());
            ControllerPinManager.enterDomMode();
            page.recreate();
            page.onActivity(a -> {
                View stop = a.findViewById(R.id.button_protection);
                assertEquals(1f, stop.getAlpha(), .01f);
                stop.performClick();
                assertFalse(new AppModeManager(context).isArmed());
                assertFalse(CommitmentManager.isActive(context));
            });
        }
    }

    @Test public void authorizedLeaveStopsTimedServiceWithoutStartingAnotherSession() {
        new FeatureModuleManager(context).setCensorEnabled(false);
        assertTrue(CommitmentManager.start(context, 3600000, 3600000, false));
        androidx.test.espresso.intent.Intents.init();
        try {
            androidx.test.espresso.intent.Intents.intending(
                    androidx.test.espresso.intent.matcher.IntentMatchers.hasAction(
                            android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    .respondWith(new android.app.Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null));
            try (ActivityScenario<MainActivity> page = launch()) {
                page.onActivity(a -> a.findViewById(R.id.button_protection).performClick());
                page.onActivity(a -> {
                    assertFalse(CommitmentManager.isActive(context));
                    assertFalse(new AppModeManager(context).isArmed());
                });
                AtomicBoolean inactive = new AtomicBoolean();
                long until = SystemClock.uptimeMillis() + 3000;
                do {
                    page.onActivity(a -> inactive.set(
                            a.findViewById(R.id.commitment_active_panel).getVisibility() == View.GONE));
                    if (inactive.get()) break;
                    SystemClock.sleep(30);
                } while (SystemClock.uptimeMillis() < until);
                assertTrue("The stop transition must finish on the duration choices", inactive.get());
                page.onActivity(a -> {
                    assertTrue(a.findViewById(R.id.commitment_start_panel).isShown());
                    assertFalse(a.findViewById(R.id.commitment_active_panel).isShown());
                    assertEquals(a.getString(R.string.start_protection),
                            ((android.widget.TextView) a.findViewById(R.id.button_protection)).getText().toString());
                });
                page.recreate();
                page.onActivity(a -> assertTrue(a.findViewById(R.id.commitment_start_panel).isShown()));
                androidx.test.espresso.intent.Intents.intended(
                        androidx.test.espresso.intent.matcher.IntentMatchers.hasAction(
                                android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS),
                        androidx.test.espresso.intent.VerificationModes.times(0));
            }
        } finally { androidx.test.espresso.intent.Intents.release(); }
    }
    private static void capture(android.app.Activity a, String name) {
        View root=a.getWindow().getDecorView();
        root.post(() -> {
            Bitmap image=Bitmap.createBitmap(root.getWidth(),root.getHeight(),Bitmap.Config.ARGB_8888);
            root.draw(new Canvas(image));
            try (OutputStream out=new FileOutputStream(new File(a.getFilesDir(), "review-"+name+".png"))) {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,out));
            } catch(IOException error){throw new AssertionError(error);} finally{image.recycle();}
        });
    }
}
