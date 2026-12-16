package com.subhub.app.people;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;

/** Explicit internal Sub routes. This identity never aliases LOCAL or a remote peer. */
public final class DummySubPreview {
    public static final String PREFERENCES_NAME = "subhub_dummy_preview";
    public static final PersonId ID = PersonId.INTERNAL;
    private static final String AUTHORITY = "subhub.dummy.authority";
    private static final String REVISION = "subhub.dummy.revision";
    private static volatile String token = java.util.UUID.randomUUID().toString();
    private static final java.util.Set<String> SECTIONS = java.util.Set.of(
            "censor", "limits", "wallet", "apps", "atmosphere");
    private static final String TASKS_PRIMARY = "primary-tasks";
    private static final String POINTS_DOM = "points-dom";
    private static final String POINTS_SUB = "points-sub";
    private static final String GENERATION = "subhub.dummy.generation";
    // A failed commit can update SharedPreferences' in-memory map. Never trust that map afterward.
    private static volatile boolean persistenceFailed;
    private static final java.util.concurrent.CopyOnWriteArrayList<Runnable> visibilityObservers =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private DummySubPreview() { }

    public static AutoCloseable observeVisibility(Runnable observer) {
        visibilityObservers.addIfAbsent(java.util.Objects.requireNonNull(observer));
        return () -> visibilityObservers.remove(observer);
    }

    static boolean authorized(Context context) {
        return ControllerPinManager.isDomWorkspaceUnlocked() && DeviceRolePreferences.supportsDom(context);
    }

    public static boolean isEnabled(Context context) {
        if (!authorized(context) || persistenceFailed) return false;
        InternalSubData data = InternalSubData.peek(context);
        try { return data != null && data.acknowledged().visible; }
        catch (IllegalStateException unavailable) { return false; }
    }

    /** The Add-a-Sub gesture is the only first-provision entry; hiding preserves all owned data. */
    public static boolean toggle(Context context) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            throw new IllegalStateException("Toggle internal data on a serialized worker");
        if (!authorized(context)) throw new SecurityException("Internal Sub requires an unlocked Dom workspace");
        long revision = ControllerPinManager.domWorkspaceRevision();
        InternalSubData data = InternalSubData.provision(context);
        com.subhub.app.internal.InternalSubRecord base = data.store.read();
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            if (!authorized(context) || revision != ControllerPinManager.domWorkspaceRevision())
                throw new SecurityException("Dom workspace changed");
        }
        com.subhub.app.internal.InternalOwnerDataBroker broker = data.ownerData();
        InternalVisibilityBarrier.Request request = new InternalVisibilityBarrier.Request(
                base, !base.visible, revision, System.currentTimeMillis());
        InternalVisibilityBarrier.Proof permit = data.await(InternalVisibilityBarrier.prepare(context.getApplicationContext(), request));
        if (permit == null) throw new IllegalStateException("Visibility proof unavailable");
        persistenceFailed = true;
        // The broker completes the proof from the actual mutation result, even if this wait is interrupted.
        try {
            com.subhub.app.internal.InternalSubRecord saved = data.await(broker.submitVisibility(permit));
            persistenceFailed = false;
            token = java.util.UUID.randomUUID().toString();
            if (!authorized(context) || revision != ControllerPinManager.domWorkspaceRevision())
                throw new SecurityException("Dom workspace changed");
            return saved.visible;
        } finally {
            for (Runnable observer : visibilityObservers) try { observer.run(); }
            catch (RuntimeException ignored) { /* Observers own their lifecycle. */ }
        }
    }

    public static boolean current(Context context, String generation, long controllerRevision) {
        if (!isEnabled(context) || controllerRevision != ControllerPinManager.domWorkspaceRevision()) return false;
        try { return generation != null && generation.equals(InternalSubData.get(context).acknowledged().generation); }
        catch (IllegalStateException unavailable) { return false; }
    }

    /** Existing local capture only. This does not open or authorize any Demo Sub route. */
    public static boolean matchesVisibleGenerationForLocalCapture(Context context, String generation) {
        if (generation == null || generation.isEmpty() || persistenceFailed
                || !DeviceRolePreferences.supportsDom(context)) return false;
        InternalSubData data = InternalSubData.peek(context);
        if (data == null) return false;
        var record = data.acknowledged();
        return record.visible && generation.equals(record.generation) && !persistenceFailed;
    }

    /** Reserved IDs or preview markers never fall through to live routes. */
    public static boolean isRequested(Intent intent) {
        return intent != null && (intent.hasExtra(AUTHORITY) || intent.hasExtra(REVISION) || intent.hasExtra(GENERATION)
                || ID.value().equals(intent.getStringExtra(PersonRoutes.EXTRA_PERSON_ID)));
    }

    public static boolean isAllowed(Activity activity) {
        Intent intent = activity.getIntent();
        return isEnabled(activity) && intent != null
                && ID.value().equals(intent.getStringExtra(PersonRoutes.EXTRA_PERSON_ID))
                && routeMatches(activity.getClass(), intent.getStringExtra("section"))
                && authorityFor(activity.getClass(), intent.getStringExtra("section")).equals(intent.getStringExtra(AUTHORITY))
                && current(activity, intent.getStringExtra(GENERATION), intent.getLongExtra(REVISION, -1));
    }

    private static String sectionFor(Class<?> destination) {
        if (destination == com.subhub.app.points.PointsActivity.class) return POINTS_DOM;
        if (destination == PersonActivity.class || destination == ProfileEditorActivity.class
                || destination == com.subhub.app.fullaccess.DemoFullAccessActivity.class
                || destination == com.subhub.app.tasks.TasksActivity.class
                || destination == com.subhub.app.stats.StatsActivity.class) return "";
        if (destination == com.subhub.app.settings.CensorPresetsActivity.class) return "censor";
        if (destination == com.subhub.app.atmosphere.GagActivity.class) return "gag";
        if (destination == com.subhub.app.subliminal.SubliminalSettingsActivity.class) return "subliminal";
        if (destination == com.subhub.app.popup.PopupStormActivity.class) return "popup";
        for (String section : SECTIONS) if (PersonRoutes.sectionActivity(section) == destination) return section;
        throw new IllegalArgumentException("Not a preview destination");
    }

    private static boolean routeMatches(Class<?> destination, String section) {
        if (destination == com.subhub.app.tasks.TasksActivity.class && TASKS_PRIMARY.equals(section)) return true;
        if (destination == com.subhub.app.points.PointsActivity.class)
            return POINTS_DOM.equals(section) || POINTS_SUB.equals(section);
        try { return sectionFor(destination).equals(section == null ? "" : section); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private static String authorityFor(Class<?> destination, String section) {
        String route = token + ":" + destination.getName() + ":" + (section == null ? "" : section);
        return java.util.UUID.nameUUIDFromBytes(route.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private static Intent route(Activity activity, Class<?> destination, String section) {
        return route(activity, destination, section, InternalSubData.get(activity).acknowledged().generation,
                ControllerPinManager.domWorkspaceRevision());
    }

    private static Intent route(Activity activity, Class<?> destination, String section, String generation, long revision) {
        return new Intent(activity, destination).putExtra(PersonRoutes.EXTRA_PERSON_ID, ID.value())
                .putExtra(AUTHORITY, authorityFor(destination, section)).putExtra("section", section)
                .putExtra(REVISION, revision).putExtra(GENERATION, generation);
    }

    public static boolean isPointsSubView(Activity activity) {
        return activity instanceof com.subhub.app.points.PointsActivity
                && POINTS_SUB.equals(activity.getIntent().getStringExtra("section")) && isAllowed(activity);
    }

    public static String pointsGeneration(Activity activity) {
        return activity instanceof com.subhub.app.points.PointsActivity && isAllowed(activity)
                ? activity.getIntent().getStringExtra(GENERATION) : "";
    }

    /** The Points roster can open the same Demo generation it displayed in the Sub view. */
    public static void openPointsSub(Activity activity, String generation, long controllerRevision) {
        if (current(activity, generation, controllerRevision))
            activity.startActivity(route(activity, com.subhub.app.points.PointsActivity.class,
                    POINTS_SUB, generation, controllerRevision));
    }

    /** Route identity only, not an unlock or write grant. A later tap rechecks the normal page guard. */
    public static Intent taskNotificationIntent(Context physical, String generation) {
        InternalSubData data=InternalSubData.peek(physical);
        com.subhub.app.internal.InternalSubRecord record=data==null?null:data.acknowledged();
        if(record==null||!record.visible||record.tasksResumeAfterMillis<=0||!record.generation.equals(generation))
            throw new SecurityException("Internal notice target changed");
        Class<?> destination=com.subhub.app.tasks.TasksActivity.class;
        return new Intent(physical,destination).putExtra(PersonRoutes.EXTRA_PERSON_ID,ID.value())
                .putExtra(AUTHORITY,authorityFor(destination,""))
                .putExtra(REVISION,ControllerPinManager.domWorkspaceRevision()).putExtra(GENERATION,generation);
    }

    public static Intent childIntent(Activity activity, Class<?> destination) {
        if (!isAllowed(activity)) throw new SecurityException("Preview unavailable");
        String section = sectionFor(destination);
        Intent parent = activity.getIntent();
        return route(activity, destination, section.isEmpty() ? null : section,
                parent.getStringExtra(GENERATION), parent.getLongExtra(REVISION, -1));
    }

    public static void open(Activity activity) {
        if (isEnabled(activity)) activity.startActivity(route(activity, PersonActivity.class, null));
    }

    public static boolean isPrimaryTasksRoute(Activity activity) {
        return activity instanceof com.subhub.app.tasks.TasksActivity
                && TASKS_PRIMARY.equals(activity.getIntent().getStringExtra("section")) && isAllowed(activity);
    }

    /** The top-level Tasks roster supplies the exact Demo generation and the controller it admitted. */
    public static Intent primaryTasksIntent(Activity activity, String generation, long controllerRevision) {
        return current(activity, generation, controllerRevision)
                ? route(activity, com.subhub.app.tasks.TasksActivity.class, TASKS_PRIMARY, generation, controllerRevision)
                : null;
    }

    /** A top-level Tasks roster supplies the exact generation it displayed, not a newly minted target. */
    public static void openTasks(Activity activity, String generation, long controllerRevision) {
        if (current(activity, generation, controllerRevision))
            activity.startActivity(route(activity, com.subhub.app.tasks.TasksActivity.class, null,
                    generation, controllerRevision));
    }

    public static void openSection(Activity activity, String section) {
        if (isAllowed(activity) && SECTIONS.contains(section)) activity.startActivity(
                route(activity, PersonRoutes.sectionActivity(section), section));
    }

    /** Internal presentation reads only acknowledged internal data and the public app catalog. */
    public static PersonSnapshot snapshot(Context context) {
        if (!isEnabled(context)) throw new SecurityException("Internal Sub unavailable");
        InternalSubData data=InternalSubData.get(context);
        PersonSnapshot cached=data.peekPresentation();
        if(cached!=null)return cached;
        return data.loadPresentation(context.getApplicationContext(),data.acknowledged());
    }
}
