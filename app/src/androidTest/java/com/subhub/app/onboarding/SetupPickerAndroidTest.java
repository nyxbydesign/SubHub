package com.subhub.app.onboarding;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.*;
import static androidx.test.espresso.matcher.ViewMatchers.*;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import android.app.*;
import android.content.Context;
import android.graphics.*;
import android.view.*;
import android.widget.*;

import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.R;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences.Mode;
import com.subhub.app.settings.*;

import org.junit.Test;

import java.io.*;
import java.lang.reflect.Field;

public class SetupPickerAndroidTest {
    @Test
    public void freshBothSetupSkipsThePickerAndPreservesSavedAppsAndFeatures() throws Exception {
        assumeTrue(android.os.Build.MODEL.contains("sdk_gphone"));
        Instrumentation instrument = InstrumentationRegistry.getInstrumentation();
        Context context = instrument.getTargetContext();
        android.content.SharedPreferences settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        android.content.SharedPreferences onboarding = context.getSharedPreferences("subhub_onboarding", 0);
        java.util.Map<String, ?> previousSettings = settings.getAll();
        java.util.Map<String, ?> previousOnboarding = onboarding.getAll();
        onboarding.edit().clear().commit();
        ControllerWorkspaceTestFixture.selectDom();
        new FeatureModuleManager(context).save(true, true, true, true);
        boolean walletRulesEnabled = new com.subhub.app.penance.PenanceManager(context).isEnabled();
        AppModeManager mode = new AppModeManager(context);
        mode.setAllAppsEnabled(false);
        mode.setArmed(false);
        java.util.Set<String> selected = java.util.Set.of("com.android.chrome", "com.android.camera2");
        mode.setCensorAllAppsEnabled(false);
        mode.saveCensorSelectedPackages(selected);
        mode.setTimeLimitsAllAppsEnabled(false);
        mode.saveTimeLimitSelectedPackages(java.util.Set.of("com.android.chrome"));
        try (ActivityScenario<OnboardingActivity> tour = ActivityScenario.launch(OnboardingActivity.class)) {
            OnboardingTestSupport.choose(tour, Mode.BOTH);
            assertEquals(OnboardingFlow.BOTH_SWITCH_PIN, OnboardingTestSupport.pageId(tour));
            onView(withId(R.id.tour_next)).perform(click());
            assertEquals("sub_connect_dom", OnboardingTestSupport.pageId(tour));
            onView(withId(R.id.tour_next)).perform(click());
            assertEquals("sub_tasks", OnboardingTestSupport.pageId(tour));
            onView(withId(R.id.tour_next)).perform(click());
            assertEquals("sub_allowed_features", OnboardingTestSupport.pageId(tour));
            tour.onActivity(activity -> {
                assertNull(activity.findViewById(R.id.app_list));
                View scene = activity.findViewById(android.R.id.content).findViewWithTag("setup-feature-overview");
                assertNotNull(scene);
                assertEquals(activity.getString(R.string.tour_feature_scene_accessibility), scene.getContentDescription());
                CensorPreviewView sample = findPreview(scene);
                assertNotNull(sample);
                Bitmap frame = Bitmap.createBitmap(sample.getWidth(), sample.getHeight(), Bitmap.Config.ARGB_8888);
                sample.draw(new Canvas(frame));
                frame.recycle();
                try {
                    Field field = CensorPreviewView.class.getDeclaredField("phoneBitmap");
                    field.setAccessible(true);
                    Bitmap phone = (Bitmap) field.get(sample);
                    assertTrue("Rendered sample is portrait", phone.getHeight() > phone.getWidth());
                } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
                capture(activity, "setup-mobile.png");
            });
            tour.recreate();
            assertEquals("sub_allowed_features", OnboardingTestSupport.pageId(tour));
            androidx.test.espresso.Espresso.pressBack();
            assertEquals("sub_tasks", OnboardingTestSupport.pageId(tour));
            assertEquals(selected, new AppModeManager(context).getCensorSelectedPackages());
            OnboardingTestSupport.goTo(tour, "dom_contracts");
            tour.onActivity(activity -> {
                assertNull(activity.findViewById(R.id.app_list));
                assertFalse(text(activity.findViewById(android.R.id.content)).contains("apps the contract covers"));
            });
            OnboardingTestSupport.goTo(tour, "device_permissions");
            tour.onActivity(activity -> {
                String content = text(activity.findViewById(android.R.id.content));
                assertFalse(content.contains("Whispers"));
                assertFalse(content.contains("Start from Home"));
                assertFalse(content.contains("Configure the details"));
                capture(activity, "setup-review.png");
            });
            OnboardingTestSupport.skipRemainingSetup(tour);
            assertTrue(new FeatureModuleManager(context).isWalletEnabled());
            assertEquals(walletRulesEnabled, new com.subhub.app.penance.PenanceManager(context).isEnabled());
            assertTrue(new FeatureModuleManager(context).isSubliminalEnabled());
            assertEquals(selected, new AppModeManager(context).getCensorSelectedPackages());
            assertEquals(java.util.Set.of("com.android.chrome"),
                    new AppModeManager(context).getTimeLimitSelectedPackages());
            assertFalse(new AppModeManager(context).isArmed());
        } finally {
            SharedPreferenceTestRestore.restore(settings, previousSettings);
            SharedPreferenceTestRestore.restore(onboarding, previousOnboarding);
            ControllerPinManager.enterSubMode();
        }
    }

    private static CensorPreviewView findPreview(View view) {
        if (view instanceof CensorPreviewView) return (CensorPreviewView) view;
        if (view instanceof ViewGroup)
            for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
                CensorPreviewView found = findPreview(((ViewGroup) view).getChildAt(i));
                if (found != null) return found;
            }
        return null;
    }

    private static String text(View view) {
        String result = view instanceof TextView ? ((TextView) view).getText().toString() : "";
        if (view instanceof ViewGroup)
            for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++)
                result += "\n" + text(((ViewGroup) view).getChildAt(i));
        return result;
    }

    private static void capture(Activity activity, String name) {
        View root = activity.getWindow().getDecorView();
        root.post(
                () -> {
                    Bitmap frame =
                            Bitmap.createBitmap(
                                    root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
                    root.draw(new Canvas(frame));
                    try (FileOutputStream out =
                            new FileOutputStream(new File(activity.getFilesDir(), name))) {
                        frame.compress(Bitmap.CompressFormat.PNG, 100, out);
                    } catch (IOException error) {
                        throw new AssertionError(error);
                    } finally {
                        frame.recycle();
                    }
                });
    }
}
