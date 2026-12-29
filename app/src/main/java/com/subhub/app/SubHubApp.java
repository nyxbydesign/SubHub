package com.subhub.app;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.subhub.app.util.LocaleHelper;
import com.subhub.app.update.UpdateScheduler;
import com.subhub.app.update.UpdateStateStore;
import com.subhub.app.security.HardcoreReadinessNotificationManager;

/** Application root for the source-level SubHub reconstruction. */
public final class SubHubApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Thread cacheCleanup = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            try { com.subhub.app.storage.DisposableCache.startup(getCacheDir(), System.currentTimeMillis()); }
            catch (java.io.IOException | RuntimeException deferred) { android.util.Log.w("StorageCache", "Cache cleanup deferred"); }
        }, "subhub-cache-cleanup");
        cacheCleanup.start();
        com.subhub.app.settings.AllAppsScopeObserver.install(this);
        com.subhub.app.stats.DailyDurationRecorder.install(this);
        com.subhub.app.capture.export.ExportJobStore.recoverProcess(this);
        com.subhub.app.privacy.PrivacyLifecycle.install(this);
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            private final java.util.Set<Activity> opened = java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<>());
            private final com.subhub.app.people.ProfileWarmup profileWarmup =
                    new com.subhub.app.people.ProfileWarmup(SubHubApp.this);
            @Override
            public void onActivityPreCreated(@NonNull Activity activity, @Nullable Bundle state) {
                WindowCompat.setDecorFitsSystemWindows(activity.getWindow(), false);
            }

            @Override
            public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle state) {
                View content = activity.findViewById(android.R.id.content);
                com.subhub.app.util.InputFocusPolicy.openForReading(content);
                int left = content.getPaddingLeft();
                int top = content.getPaddingTop();
                int right = content.getPaddingRight();
                int bottom = content.getPaddingBottom();
                ViewCompat.setOnApplyWindowInsetsListener(content, (view, insets) -> {
                    androidx.core.graphics.Insets bars = insets.getInsets(
                            WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                    view.setPadding(left + bars.left, top + bars.top,
                            right + bars.right, bottom + bars.bottom);
                    return insets;
                });
                ViewCompat.requestApplyInsets(content);
            }

            @Override public void onActivityStarted(@NonNull Activity activity) { }
            @Override public void onActivityResumed(@NonNull Activity activity) {
                profileWarmup.onWorkspaceOpen();
                if (opened.add(activity)) {
                    // View-state restoration can focus a saved EditText after onCreate.
                    activity.getWindow().getDecorView().post(() ->
                            com.subhub.app.util.InputFocusPolicy.openActivityForReading(activity));
                }
            }
            @Override public void onActivityPaused(@NonNull Activity activity) { }
            @Override public void onActivityStopped(@NonNull Activity activity) { }
            @Override public void onActivitySaveInstanceState(@NonNull Activity activity,
                    @NonNull Bundle outState) { }
            @Override public void onActivityDestroyed(@NonNull Activity activity) { opened.remove(activity); }
        });
        LocaleHelper.applySaved(this);
        com.subhub.app.configuration.LegacyPackMigration.recoverAndMigrate(this);
        com.subhub.app.remote.RemoteUi.install(this);
        com.subhub.app.points.PointsFeaturePauses.restore(this);
        com.subhub.app.appmode.SessionPauses.restore(this);
        com.subhub.app.tasks.TaskRuntime.get(this).install(this);
        com.subhub.app.tasks.InternalTaskRuntime.install(this);
        if (com.subhub.app.security.DeviceRolePreferences.isLocalDomRemovalPending(this)) {
            com.subhub.app.security.DeviceRolePreferences.resumeLocalDomRemoval(this, saved -> { });
        }
        new UpdateStateStore(this).cleanupInstalled(BuildConfig.VERSION_CODE);
        UpdateScheduler.install(this);
        UpdateScheduler.restoreBackgroundSchedule(this);
        HardcoreReadinessNotificationManager.refresh(this);
    }
}
