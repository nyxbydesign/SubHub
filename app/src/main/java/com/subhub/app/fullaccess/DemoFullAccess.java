package com.subhub.app.fullaccess;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import com.subhub.app.appmode.AppFeatureScopes;
import com.subhub.app.people.DummySubPreview;
import com.subhub.app.people.InternalSubData;
import com.subhub.app.remote.BackgroundSyncPreferences;
import com.subhub.app.security.ControllerPinManager;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Local Demo observations. There is no paired grant, endpoint, or export to another device. */
public final class DemoFullAccess {
    private static final String CHOICES = "demo_full_access_choices";
    private static final Object HISTORY_LOCK = new Object();
    private static volatile long grantRevision;
    private static volatile long notificationRevision;
    private static volatile boolean failedGrantWrite;
    private static volatile boolean failedNotificationWrite;
    private static volatile boolean failedNotificationTextWrite;
    private final Context app;
    private final String generation;
    private final long revision;

    DemoFullAccess(Context context, String generation, long revision) {
        app = context.getApplicationContext();
        this.generation = generation;
        this.revision = revision;
    }

    boolean available() { return DummySubPreview.current(app, generation, revision); }

    boolean current() { return available() && enabled(app, generation); }

    static boolean enabled(Context context, String generation) {
        return generation.equals(choices(context).getString("enabled_generation", "")) && !failedGrantWrite;
    }

    public static boolean removeLocalDomData(Context app) throws IOException {
        if (!com.subhub.app.security.DeviceRolePreferences.isLocalDomCleanupAuthorized(app)) return false;
        synchronized (HISTORY_LOCK) {
            grantRevision++;
            notificationRevision++;
            if (!choices(app).edit().clear().commit()
                    || !app.getSharedPreferences("demo_subhub_full_access_files", 0).edit().clear().commit()) return false;
            for (String file : new String[]{"demo-full-access-notifications.db", "demo-full-access-notifications.db-journal",
                    "demo-full-access-notifications.db-shm", "demo-full-access-notifications.db-wal",
                    "demo-full-access-sms-export.json", "demo-full-access-sms-export.json.bak", "demo-full-access-sms-export.json.new"})
                com.subhub.app.security.LocalDomDataCleanup.removeOwnedPath(app.getNoBackupFilesDir(), file);
            failedGrantWrite = false;
            failedNotificationWrite = false;
            failedNotificationTextWrite = false;
            return true;
        }
    }

    long grantRevision() { return grantRevision; }

    boolean setEnabled(boolean enabled) {
        return setEnabled(enabled, SharedPreferences.Editor::commit);
    }

    boolean setEnabled(boolean enabled, Predicate<SharedPreferences.Editor> persist) {
        synchronized (HISTORY_LOCK) {
            if (!available()) return false;
            if (enabled && current()) return true;
            // A failed commit can publish values to memory before reporting the disk error.
            failedGrantWrite = true;
            grantRevision++;
            notificationRevision++;
            boolean saved = persist.test(enabled ? choices(app).edit().putString("enabled_generation", generation)
                    : choices(app).edit().clear());
            if (!saved && !enabled) saved = app.deleteSharedPreferences(CHOICES);
            failedGrantWrite = !saved;
            if (saved || !enabled) {
                failedNotificationWrite = false;
                failedNotificationTextWrite = false;
                FullAccessNotificationHistory.clear(app, true);
                FullAccessSmsExport.clearDemo(app);
            }
            return saved;
        }
    }

    JSONObject page(String scope, String cursor) throws IOException, JSONException {
        return page(scope, "page", "", cursor);
    }

    JSONObject page(String scope, String operation, String node, String cursor) throws IOException, JSONException {
        requireCurrent();
        if (!FullAccessDataSources.supportsRead(scope, operation, node)) return status("unavailable");
        int count = FullAccessDataSources.PAGE_SIZE;
        boolean smsContacts = "sms".equals(scope) && !"page".equals(operation) && FullAccessDataSources.hasSmsAccess(app)
                && "ok".equals(FullAccessDataSources.permissionState(app, "contacts"));
        long textSince = "notifications".equals(scope) ? notificationTextSince(app) : 0;
        JSONObject result;
        try {
            result = switch (scope) {
                case "contacts" -> "ok".equals(FullAccessDataSources.permissionState(app, scope))
                        ? FullAccessContactsSource.page(app, FullAccessDataSources.cursor(cursor, 0, Long.MAX_VALUE), count)
                        : status("permission_required");
                case "apps" -> FullAccessAppsSource.page(app,
                        (int) FullAccessDataSources.cursor(cursor, 0, Integer.MAX_VALUE), count, System.currentTimeMillis());
                case "sms" -> sms(operation, node, cursor, smsContacts);
                case "notifications" -> notifications(operation, node, cursor, textSince);
                default -> throw new IllegalArgumentException("Unknown Demo data view");
            };
        } catch (SecurityException denied) {
            result = status("permission_required");
        }
        requireCurrent();
        if ("notifications".equals(scope)
                && textSince != notificationTextSince(app))
            return status("unavailable");
        if ("contacts".equals(scope) && !"ok".equals(FullAccessDataSources.permissionState(app, scope))
                || "notifications".equals(scope) && !FullAccessDataSources.hasNotificationAccess(app)
                || smsContacts && !"ok".equals(FullAccessDataSources.permissionState(app, "contacts"))
                || "apps".equals(scope) && result.optBoolean("usageAvailable") && !FullAccessDataSources.hasUsageAccess(app))
            return status("permission_required");
        return result;
    }

    private JSONObject sms(String operation, String node, String cursor, boolean contacts) throws IOException, JSONException {
        if (FullAccessDataSources.hasSmsAccess(app)) {
            JSONObject result = FullAccessDataSources.directSms(app, operation, node, cursor, contacts);
            return FullAccessDataSources.hasSmsAccess(app) ? result : status("permission_required");
        }
        synchronized (HISTORY_LOCK) {
            long epoch = choice(app, "sms", generation);
            if (epoch <= 0 || !FullAccessSmsExport.demoAvailable(app)) return status("permission_required");
            return FullAccessDataSources.exportedSms(app, epoch, operation, node, cursor, true);
        }
    }

    String testLaunchBlock(String pkg, Boolean requested, long expectedGrant, BooleanSupplier live) {
        if (!FullAccessAppsSource.validPackages(pkg) || pkg.indexOf(',') >= 0) return "ineligible";
        synchronized (HISTORY_LOCK) {
            requireCurrentAppView(expectedGrant, live);
            // Simulation only: never write the physical launch ledger or call the remote channel.
            SharedPreferences prefs = choices(app);
            String key = "test_app_block:" + pkg;
            if (requested != null) {
                SharedPreferences.Editor edit = prefs.edit();
                if (requested) edit.putBoolean(key, true);
                else edit.remove(key);
                if (!edit.commit()) return "error";
            }
            return prefs.getBoolean(key, false) ? "blocked" : "unblocked";
        }
    }

    FullAccessAppActions.State testAppActions(String pkg, FullAccessAppActions.State expected, Integer minutes,
            long expectedGrant, BooleanSupplier live) {
        requireCurrentAppView(expectedGrant, live);
        if (!FullAccessAppsSource.validPackages(pkg) || pkg.indexOf(',') >= 0)
            throw new SecurityException("Invalid test app");
        var data = com.subhub.app.people.InternalSubData.get(app);
        return data.await(data.ownerData().submitEditor(generation, revision, access -> {
            requireCurrentAppView(expectedGrant, live);
            var base = access.record();
            var state = testAppState(base, pkg);
            if (minutes == null) return state;
            if (!state.equals(expected) || !state.limits() || minutes < 1 || minutes > 1440)
                throw new SecurityException("The test app limit is unavailable");
            var draft = data.configuration.edit(base);
            var prefs = draft.preferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME);
            var edit = prefs.edit().putInt(com.subhub.app.internal.InternalConfigurationStore.ALLOWANCE_PREFIX + pkg, minutes);
            if (state.needsInclusion()) {
                AppFeatureScopes.Scope scope = AppFeatureScopes.timeLimits(prefs);
                var selected = new java.util.LinkedHashSet<>(scope.selected());
                selected.add(pkg);
                edit.putStringSet(AppFeatureScopes.TIME_LIMIT_PACKAGES, selected)
                        .putBoolean(AppFeatureScopes.TIME_LIMIT_ALL_APPS, scope.all())
                        .putLong("app_include_revision_v1", Math.addExact(prefs.getLong("app_include_revision_v1", 0), 1));
            }
            if (!edit.commit()) throw new IllegalStateException("Test app limit was not staged");
            var image = data.configuration.prepare(draft);
            requireCurrentAppView(expectedGrant, live);
            return testAppState(data.configuration.flushPrepared(image), pkg);
        }));
    }

    private void requireCurrentAppView(long expectedGrant, BooleanSupplier live) {
        if (!live.getAsBoolean() || expectedGrant != grantRevision || !current())
            throw new SecurityException("The test Device Access view closed");
    }

    private static FullAccessAppActions.State testAppState(com.subhub.app.internal.InternalSubRecord record, String pkg) {
        var config = record.configuration();
        var apps = config.get("apps");
        var limits = config.get("limits");
        var allowances = config.get("allowances");
        var scope = AppFeatureScopes.internalTimeLimits(apps);
        boolean enabled = Boolean.TRUE.equals(limits.get(com.subhub.app.appmode.AppTimerManager.KEY_PER_APP_ENABLED));
        int defaultMinutes = ((Number) limits.getOrDefault(com.subhub.app.appmode.AppTimerManager.KEY_PER_APP_MINUTES, 30)).intValue();
        int minutes = ((Number) allowances.getOrDefault(pkg, defaultMinutes)).intValue();
        return new FullAccessAppActions.State(scope.all(), scope.selected().contains(pkg), enabled,
                allowances.containsKey(pkg), minutes);
    }

    boolean importSms(Uri source) throws IOException, JSONException {
        requireCurrent();
        JSONArray lines = FullAccessSmsExport.readSelection(app, source);
        if (lines.length() == 0) return false;
        synchronized (HISTORY_LOCK) {
            requireCurrent();
            long since = System.currentTimeMillis();
            FullAccessSmsExport.store(app, since, lines, true);
            if (saveChoice(app, "sms", generation, since)) return true;
            FullAccessSmsExport.clearDemo(app);
            return false;
        }
    }

    private JSONObject notifications(String operation, String node, String cursor, long textSince)
            throws JSONException {
        synchronized (HISTORY_LOCK) {
            long since = notificationSince(app, generation);
            if (!FullAccessDataSources.hasNotificationAccess(app)) return status("permission_required");
            if (since <= 0) return status("demo_notification_setup_required");
            if (textSince != notificationTextSince(app))
                return status("unavailable");
            long now = System.currentTimeMillis();
            try (FullAccessNotificationHistory history = new FullAccessNotificationHistory(app, true, textSince)) {
                return FullAccessDataSources.notifications(history, app, since, operation, node, cursor,
                        Math.max(since, now - FullAccessNotificationHistory.RETENTION_MILLIS), now);
            }
        }
    }

    boolean enableNotifications(boolean notificationsDisclosed) {
        synchronized (HISTORY_LOCK) {
            requireCurrent();
            if (!FullAccessDataSources.hasNotificationAccess(app)) return false;
            if (notificationSince(app, generation) > 0) return true;
            failedNotificationWrite = true;
            notificationRevision++;
            long now = System.currentTimeMillis();
            SharedPreferences.Editor editor = choices(app).edit().putString("notifications_generation", generation)
                    .putLong("notifications_since", now).remove(FullAccessNotificationListener.TEXT_SINCE);
            if (notificationsDisclosed) editor.putLong(FullAccessNotificationListener.TEXT_SINCE, now + 1);
            boolean saved = editor.commit();
            failedNotificationWrite = !saved;
            if (saved) {
                failedNotificationTextWrite = false;
                FullAccessNotificationHistory.clear(app, true);
                FullAccessNotificationListener.reconcileIfConnected();
            }
            return saved;
        }
    }

    static FullAccessNotificationListener.Choice notificationChoice(Context context) {
        long observedChange = notificationRevision;
        String generation = choices(context).getString("notifications_generation", "");
        long since = notificationSince(context, generation);
        long textSince = notificationTextSince(context);
        return since <= 0 || !enabled(context, generation) || observedChange != notificationRevision
                ? null : new FullAccessNotificationListener.Choice(observedChange, generation,
                        ControllerPinManager.domWorkspaceRevision(), since, textSince);
    }

    boolean renewNotifications(FullAccessNotificationListener.Choice expected) {
        synchronized (HISTORY_LOCK) {
            if (!current() || expected.textSince() > 0 || !expected.equals(notificationChoice(app))
                    || !FullAccessDataSources.hasNotificationAccess(app)) return false;
            failedNotificationTextWrite = true;
            boolean saved = choices(app).edit().putLong(FullAccessNotificationListener.TEXT_SINCE,
                    System.currentTimeMillis() + 1).commit();
            failedNotificationTextWrite = !saved;
            return saved;
        }
    }

    private static long notificationTextSince(Context context) {
        long since = choices(context).getLong(FullAccessNotificationListener.TEXT_SINCE, 0);
        return failedNotificationWrite || failedNotificationTextWrite ? 0 : since;
    }

    private static long notificationSince(Context context, String generation) {
        long since = choice(context, "notifications", generation);
        return failedNotificationWrite ? 0 : since;
    }

    static void recordNotification(Context context, FullAccessNotificationListener.Choice expected,
            String key, String pkg, String category, long timestamp, FullAccessNotificationListener.Preview preview,
            FullAccessNotificationListener.Preview details, String icon, boolean backgroundAtCapture) {
        if (backgroundAtCapture && BackgroundSyncPreferences.enabled(context)
                && !DummySubPreview.matchesVisibleGenerationForLocalCapture(context, expected.generation())) {
            // A listener can be the first callback after Android recreates the process. Open only
            // an already-provisioned Demo, on the history writer, outside the local history lock.
            try { InternalSubData.get(context); }
            catch (IllegalStateException unavailable) { return; }
        }
        synchronized (HISTORY_LOCK) {
            FullAccessNotificationListener.Choice current = notificationChoice(context);
            if (current == null || !FullAccessDataSources.hasNotificationAccess(context)) return;
            boolean background = backgroundAtCapture && BackgroundSyncPreferences.enabled(context)
                    && DummySubPreview.matchesVisibleGenerationForLocalCapture(context, current.generation());
            if (background) {
                // Relocking closes the viewer, not the explicitly enabled local background history.
                current = withoutViewerRevision(current);
                expected = withoutViewerRevision(expected);
            } else if (!DummySubPreview.current(context, current.generation(), current.revision())) return;
            if (!current.sameScope(expected)) return;
            long now = System.currentTimeMillis();
            if (timestamp < current.since() || timestamp > now
                    || timestamp < now - FullAccessNotificationHistory.RETENTION_MILLIS) return;
            long textSince = current.acceptedTextSince(expected, timestamp);
            try (FullAccessNotificationHistory history = new FullAccessNotificationHistory(context, true, textSince)) {
                history.record(current.since(), key, pkg, category, timestamp, now, preview, details, icon);
            } catch (RuntimeException unavailable) {
                // Optional collection must never log notification content.
            }
        }
    }

    private static FullAccessNotificationListener.Choice withoutViewerRevision(
            FullAccessNotificationListener.Choice choice) {
        return new FullAccessNotificationListener.Choice(choice.epoch(), choice.generation(), 0,
                choice.since(), choice.textSince());
    }

    FullAccessFiles.Session openFiles(BooleanSupplier tab) {
        requireCurrent();
        return FullAccessFiles.open(app, () -> current() && tab.getAsBoolean(), generation);
    }

    private void requireCurrent() {
        if (!current()) throw new SecurityException("Demo phone data unavailable");
    }

    static SharedPreferences choices(Context app) {
        return app.getSharedPreferences(CHOICES, Context.MODE_PRIVATE);
    }

    private static long choice(Context app, String scope, String generation) {
        SharedPreferences saved = choices(app);
        return generation.equals(saved.getString(scope + "_generation", ""))
                ? saved.getLong(scope + "_since", 0) : 0;
    }

    private static boolean saveChoice(Context app, String scope, String generation, long since) {
        return choices(app).edit().putString(scope + "_generation", generation)
                .putLong(scope + "_since", since).commit();
    }

    private static JSONObject status(String status) throws JSONException {
        return FullAccessDataSources.response(status, new JSONArray());
    }
}
