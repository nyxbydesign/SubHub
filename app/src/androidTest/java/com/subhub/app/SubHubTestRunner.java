package com.subhub.app;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

import androidx.test.runner.AndroidJUnitRunner;

import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.KeyholderProvider;
import com.subhub.app.people.People;

/** Keeps UI tests focused on their screen contracts while PIN behavior is tested separately. */
public final class SubHubTestRunner extends AndroidJUnitRunner {
    @Override public void onStart() {
        Application application = (Application) getTargetContext().getApplicationContext();
        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityPreCreated(Activity activity, Bundle state) {
                authorize(activity);
            }
            @Override public void onActivityCreated(Activity activity, Bundle state) { }
            @Override public void onActivityStarted(Activity activity) { }
            @Override public void onActivityResumed(Activity activity) { }
            @Override public void onActivityPaused(Activity activity) { }
            @Override public void onActivityStopped(Activity activity) { }
            @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) { }
            @Override public void onActivityDestroyed(Activity activity) { }
        });
        authorize(application);
        super.onStart();
    }

    private static void authorize(android.content.Context context) {
        if ("false".equals(androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("controller_fixture"))) return;
        if (DeviceRolePreferences.get(context) == DeviceRolePreferences.Mode.BOTH
                && !ControllerPinManager.isConfigured(context)
                && People.keyholder().state() == KeyholderProvider.State.NONE) {
            if (!ControllerPinManager.enableBoth(context, ControllerWorkspaceTestFixture.PIN)) {
                throw new IllegalStateException("Controller PIN test fixture could not be prepared");
            }
        }
    }
}
