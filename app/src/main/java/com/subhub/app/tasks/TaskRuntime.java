package com.subhub.app.tasks;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.work.*;
import com.subhub.app.R;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.people.*;
import com.subhub.app.remote.*;
import com.subhub.app.security.*;
import org.json.JSONArray;
import org.json.JSONException;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** Tasks wake only their own ledger and peer sync; Android background deadlines are best effort. */
public final class TaskRuntime {
    private static volatile TaskRuntime instance;
    public static synchronized TaskRuntime get(Context context) {
        if (instance == null) instance = new TaskRuntime(context.getApplicationContext());
        return instance;
    }
    private final Context context;
    private final RemoteStore scopedAuthority;
    public final TaskStore store;
    final TaskMediaDemand mediaDemand = new TaskMediaDemand();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "subhub-tasks"));
    private final TaskForegroundTicker foregroundTicker = new TaskForegroundTicker((tick, delay) -> {
        ScheduledFuture<?> scheduled = executor.scheduleWithFixedDelay(tick, 0, delay, TimeUnit.MILLISECONDS);
        return () -> scheduled.cancel(false);
    }, this::tick);
    private volatile boolean installed;
    private TaskRuntime(Context context) { this(context, null); }
    private TaskRuntime(Context context, RemoteStore authority) {
        this.context = context; scopedAuthority = authority; store = new TaskStore(context);
    }
    boolean journalSupported(String scope, boolean cancellation, boolean edit, boolean refusalCosts) {
        return journalSupported(scope, cancellation, edit, refusalCosts, false, false);
    }

    boolean journalSupported(String scope, boolean cancellation, boolean edit, boolean refusalCosts, boolean revisions) {
        return journalSupported(scope, cancellation, edit, refusalCosts, revisions, false);
    }

    boolean journalSupported(String scope, boolean cancellation, boolean edit, boolean refusalCosts,
            boolean revisions, boolean pointsRewards) {
        return journalSupported(scope, cancellation, edit, refusalCosts, revisions, pointsRewards, false);
    }

    boolean journalSupported(String scope, boolean cancellation, boolean edit, boolean refusalCosts,
            boolean revisions, boolean pointsRewards, boolean noDeadline) {
        return journalSupported(scope, cancellation, edit, refusalCosts, revisions, pointsRewards, noDeadline, false);
    }

    boolean journalSupported(String scope, boolean cancellation, boolean edit, boolean refusalCosts,
            boolean revisions, boolean pointsRewards, boolean noDeadline, boolean lateSubmissions) {
        if (cancellation && edit && refusalCosts && revisions && pointsRewards && noDeadline && lateSubmissions) return true;
        try {
            TaskEngine engine = store.load(scope);
            return (cancellation || !engine.hasCancellations()) && (edit || !engine.hasEdits())
                    && (refusalCosts || !engine.hasPricedRefusals()) && (revisions || !engine.hasRevisions())
                    && (pointsRewards || !engine.hasPublishedPositiveRewards())
                    && (noDeadline || !engine.hasTermsWithoutDeadline())
                    && (lateSubmissions || !engine.hasTermsAllowingLateSubmission());
        }
        catch (org.json.JSONException invalid) { throw new IllegalStateException("Task history unavailable", invalid); }
    }

    private boolean scheduleCompatible(TaskRepository.Target target, TaskEngine engine) {
        RemoteStore.Peer peer = target.peer;
        return peer == null || (!engine.hasRevisions() || TaskPeer.revisionsSupported(authorityLock(), peer))
                && (!engine.hasTermsWithoutDeadline() || TaskPeer.noDeadlineSupported(authorityLock(), peer))
                && (!engine.hasTermsAllowingLateSubmission() || TaskPeer.lateSubmissionsSupported(authorityLock(), peer))
                && (!engine.hasPublishedPositiveRewards() || "1".equals(authorityLock().metadata(
                        peer.identity, peer.generation, com.subhub.app.points.PointsPeer.CAPABILITY, "0")));
    }
    public RemoteAssets assets(String scope) throws Exception {
        if (!scope.matches("local|[0-9a-f]{64}_[A-Za-z0-9_-]{1,128}")) throw new SecurityException("Invalid Tasks scope");
        return new RemoteAssets(new File(context.getFilesDir(), "tasks-media/" + scope));
    }

    public void removeLocalDomScopes(Set<String> scopes) {
        if (!DeviceRolePreferences.isLocalDomCleanupAuthorized(context))
            throw new SecurityException("Local Dom removal is not admitted");
        for (String scope : scopes) mediaDemand.invalidate(scope);
        store.removeLocalDomScopes(scopes);
        android.app.NotificationManager notifications = context.getSystemService(android.app.NotificationManager.class);
        for (android.service.notification.StatusBarNotification notice : notifications.getActiveNotifications()) {
            String tag = notice.getTag();
            if (tag != null && scopes.stream().anyMatch(scope -> tag.startsWith("tasks:" + scope + ":")))
                notifications.cancel(tag, notice.getId());
        }
    }

    /** Observes the existing journal without preparing offers or waking Tasks. */
    public static long pendingPeerActions(String scope) {
        TaskRuntime runtime = instance;
        if (runtime == null) return -1;
        try {
            return runtime.store.pendingPeerActions(scope);
        } catch (android.database.sqlite.SQLiteException | IllegalStateException unavailable) {
            return -1;
        }
    }

    /** The last observed incoming attachment queue, with each durable completion removed. */
    public static long pendingPeerMedia(String scope) {
        TaskRuntime runtime = instance;
        return runtime == null ? -1 : runtime.mediaDemand.pending(scope);
    }
    public synchronized void install(Application application) {
        if (installed) return; installed = true;
        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityStarted(Activity activity) { foregroundTicker.activityStarted(); }
            @Override public void onActivityStopped(Activity activity) { foregroundTicker.activityStopped(); }
            @Override public void onActivityCreated(Activity a, android.os.Bundle b) { }
            @Override public void onActivityResumed(Activity a) { }
            @Override public void onActivityPaused(Activity a) { }
            @Override public void onActivitySaveInstanceState(Activity a, android.os.Bundle b) { }
            @Override public void onActivityDestroyed(Activity a) { }
        });
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("subhub-task-deadlines", ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(TaskWorker.class, 15, TimeUnit.MINUTES).build());
    }
    public void changed() {
        changed(null);
    }
    public void changed(RemoteStore.Peer peer) {
        store.changed();
        executor.execute(this::tick);
        if (scopedAuthority == null) {
            if (peer == null) RemoteFeature.get(context).changed();
            else RemoteFeature.get(context).changed(peer);
        }
    }
    public void tick() {
        try {
            RemoteStore remote = authorityLock();
            boolean controlled = remote.isRemotelyControlled();
            if (!controlled && DeviceRolePreferences.supportsSub(context)) sweep(new TaskRepository.Target("local", null));
            for (RemoteStore.Peer peer : remote.peers(false)) if (peer.state == RemoteStore.State.ACTIVE)
                sweep(new TaskRepository.Target(peer.identity + "_" + peer.generation, peer));
        } catch (Exception unavailable) { android.util.Log.w("Tasks", "Task update deferred"); }
    }
    public void requireActive(TaskRepository.Target target) {
        if (target.peer == null) {
            if (authorityLock().isRemotelyControlled()) throw new SecurityException("Local task authority changed");
        } else {
            RemoteStore.Peer live = authorityLock().peer(target.peer.identity, target.peer.generation);
            if (live == null || live.state != RemoteStore.State.ACTIVE || live.localRole != target.peer.localRole)
                throw new SecurityException("Task pairing is no longer active");
        }
    }
    public RemoteStore authorityLock() { return scopedAuthority == null ? RemoteFeature.get(context).store : scopedAuthority; }

    long receiveDomPage(TaskRepository.Target target, JSONArray actions, boolean edits, boolean refusalCosts,
            boolean revisions, boolean pointsRewards) throws JSONException {
        return receiveDomPage(target, actions, edits, refusalCosts, revisions, pointsRewards, false);
    }

    long receiveDomPage(TaskRepository.Target target, JSONArray actions, boolean edits, boolean refusalCosts,
            boolean revisions, boolean pointsRewards, boolean noDeadline) throws JSONException {
        return receiveDomPage(target, actions, edits, refusalCosts, revisions, pointsRewards, noDeadline, false);
    }

    long receiveDomPage(TaskRepository.Target target, JSONArray actions, boolean edits, boolean refusalCosts,
            boolean revisions, boolean pointsRewards, boolean noDeadline, boolean lateSubmissions) throws JSONException {
        if (target.peer == null || target.peer.localRole != RemoteProtocol.Role.DOM
                || !Thread.holdsLock(SubFeaturePolicy.LOCK) || !Thread.holdsLock(authorityLock()))
            throw new IllegalStateException("Task receipt authority required");
        synchronized (RuntimeSessionIdentity.LOCK) {
            if (!DeviceRolePreferences.supportsDom(context)) throw new SecurityException("Dom workspace changed");
            return store.receive(target.scope, actions, false, true, edits, refusalCosts, revisions, pointsRewards,
                    noDeadline, lateSubmissions);
        }
    }

    public record PointsCredit(String occurrenceId, int amount, long at, String title) { }
    public record PointsRefusal(String occurrenceId, int amount, long at, String title) { }

    /** Read reward amounts only from the Dom's immutable task definitions and applied reviews. */
    public List<PointsCredit> approvedPoints(RemoteStore.Peer peer) throws Exception {
        synchronized (authorityLock()) {
            TaskRepository.Target target = pointsTarget(peer);
            if (peer.localRole != RemoteProtocol.Role.DOM) throw new SecurityException("Points rewards require the task author");
            return approvedPoints(store.load(target.scope));
        }
    }

    static List<PointsCredit> approvedPoints(TaskEngine engine) {
        List<PointsCredit> credits = new ArrayList<>();
        for (TaskAction approval : engine.pointsApprovals()) {
            TaskEngine.Occurrence occurrence = engine.occurrence(approval.taskId, approval.date, approval.at);
            credits.add(new PointsCredit(occurrence.id, occurrence.task.pointsReward, approval.at, occurrence.task.title));
        }
        return List.copyOf(credits);
    }

    static List<PointsRefusal> refusedPoints(TaskEngine engine) {
        List<PointsRefusal> refusals = new ArrayList<>();
        for (TaskAction refusal : engine.pointsRefusals()) {
            TaskEngine.Occurrence occurrence = engine.occurrence(refusal.taskId, refusal.date, refusal.at);
            refusals.add(new PointsRefusal(occurrence.id, occurrence.task.pointsRefusalCost, refusal.at, occurrence.task.title));
        }
        return List.copyOf(refusals);
    }

    public record PointsProjection(List<PointsCredit> credits, Map<String, Integer> rewards, List<PointsRefusal> refusals) {}

    /** One task snapshot supplies credits, accepted refusal charges and permitted reward labels. */
    public PointsProjection pointsProjection(RemoteStore.Peer peer) throws Exception {
        TaskEngine engine;
        boolean allowed;
        synchronized (authorityLock()) {
            TaskRepository.Target target = pointsTarget(peer);
            if (peer.localRole != RemoteProtocol.Role.DOM) throw new SecurityException("Points rewards require the task author");
            allowed = "true".equals(authorityLock().metadata(peer.identity, peer.generation, "tasks_allowed", "false"));
            engine = store.load(target.scope);
        }
        Map<String, Integer> rewards = new LinkedHashMap<>();
        if (allowed)
            for (TaskDefinition task : engine.definitions())
                if (task.pointsReward > 0) rewards.put(task.id, task.pointsReward);
        return new PointsProjection(approvedPoints(engine), Collections.unmodifiableMap(rewards), refusedPoints(engine));
    }

    /** Invalidate an open Tasks page when its paired reward projection changes. */
    public void pointsRewardsChanged() { store.changed(); }

    public void authoringCapabilityChanged() { store.changed(); }

    public String latestFailedPointsTask(RemoteStore.Peer peer) throws Exception {
        synchronized (authorityLock()) {
            TaskRepository.Target target = pointsTarget(peer);
            return latestFailedPointsTask(store.load(target.scope), System.currentTimeMillis());
        }
    }

    static String latestFailedPointsTask(TaskEngine engine, long now) {
        return engine.recorded(now).stream().filter(TaskEngine.Occurrence::failed)
                .min(TaskEngine.LIST_ORDER).map(row -> row.id).orElse("");
    }

    public boolean isPointsTaskForgiven(RemoteStore.Peer peer, String occurrenceId, String requestId) throws Exception {
        synchronized (authorityLock()) {
            TaskRepository.Target target = pointsTarget(peer);
            return store.load(target.scope).pointsForgivenessApplied(occurrenceId, requestId);
        }
    }

    /** Prepare on the Sub before touching Wallet, retaining the binding across either store's restart. */
    public boolean preparePointsTaskForgiveness(RemoteStore.Peer peer, String occurrenceId, String requestId) throws Exception {
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authorityLock()) {
                TaskRepository.Target target = pointsTarget(peer);
                if (peer.localRole != RemoteProtocol.Role.SUB) throw new SecurityException("Sub effect required");
                TaskEngine engine = store.load(target.scope);
                if (engine.pointsForgivenessPrepared(occurrenceId, requestId)) return true;
                return enabled(target) && store.recordPointsForgiveness(target.scope, occurrenceId, requestId, false, false);
            }
        }
    }

    /** Complete on the Sub after Wallet settles or on the Dom after the peer's effect receipt. */
    public boolean forgivePointsTask(RemoteStore.Peer peer, String occurrenceId, String requestId) throws Exception {
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authorityLock()) {
                TaskRepository.Target target = pointsTarget(peer);
                boolean domReceipt = peer.localRole == RemoteProtocol.Role.DOM;
                if (!domReceipt && !store.load(target.scope).pointsForgivenessPrepared(occurrenceId, requestId)) return false;
                return store.recordPointsForgiveness(target.scope, occurrenceId, requestId, true, domReceipt);
            }
        }
    }

    private TaskRepository.Target pointsTarget(RemoteStore.Peer peer) {
        TaskRepository.Target target = new TaskRepository.Target(peer.identity + "_" + peer.generation, peer);
        requireActive(target);
        return target;
    }

    public void sweep(TaskRepository.Target target) throws Exception {
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authorityLock()) {
                requireActive(target);
                if (!enabled(target)) return;
                long now = System.currentTimeMillis();
                TaskEngine engine = store.load(target.scope);
                if (!scheduleCompatible(target, engine)) return;
                if (target.peer == null || target.peer.localRole == RemoteProtocol.Role.SUB) {
                    int count = 0;
                    long resumeAfter = context.getSharedPreferences(SubFeaturePolicy.STORE, 0).getLong("tasks_resume_after", 0);
                    for (TaskDefinition task : engine.definitions()) {
                        if (engine.seriesRefused(task.id) || engine.seriesCancelled(task.id)) continue;
                        LocalDate today = Instant.ofEpochMilli(now).atZone(task.zone).toLocalDate();
                        LocalDate first = task.recurring() ? task.firstStart.toLocalDate()
                                : engine.schedule(task.id).definition().firstStart.toLocalDate();
                        for (LocalDate date = engine.nextSweepOccurrenceDate(task.id, first, today);
                                date != null && !date.isAfter(today);
                                date = engine.nextSweepOccurrenceDate(task.id, date.plusDays(1), today)) {
                            TaskEngine.Occurrence row = engine.occurrence(task.id, date, now);
                            if (row.status != TaskEngine.Status.ACTIVE) continue;
                            if (!row.task.isExpired(row.date, now)) {
                                store.started(target.scope, row, now);
                                continue;
                            }
                            long end = row.task.end(row.date).toEpochMilli();
                            requireActive(target);
                            String id = "timeout_" + UUID.nameUUIDFromBytes((target.scope + ":" + row.id).getBytes(StandardCharsets.UTF_8));
                            TaskAction.Kind kind = end <= resumeAfter ? TaskAction.Kind.SKIP : TaskAction.Kind.TIMEOUT;
                            TaskAction action = new TaskAction(id, task.id, kind, row.date, now, "", "", List.of(), null,
                                    engine.subActionRevision(task.id, row.date, row.revisionId, now));
                            if (store.append(target.scope, action, false, false)) engine.apply(action, false);
                            else engine = store.load(target.scope);
                            if (++count == 64) break;
                        }
                        if (count == 64) break;
                    }
                }
                // Physical projection writers use these same locks. The engine includes each
                // acknowledged timeout; started and drained effects do not change the projection.
                requireActive(target);
                effectsLocked(target, engine);
            }
        }
    }
    public void effects(TaskRepository.Target target) throws Exception {
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authorityLock()) {
                requireActive(target);
                effectsLocked(target, store.load(target.scope));
            }
        }
    }

    private void effectsLocked(TaskRepository.Target target, TaskEngine engine) throws Exception {
        cancelNotifications(target, engine);
        if (!enabled(target) || !scheduleCompatible(target, engine)) return;
        List<TaskStore.Effect> effects = new ArrayList<>(store.pending(target.scope));
        effects.addAll(store.pendingNotices(target.scope));
        for (TaskStore.Effect effect : effects) {
            if (engine.cancelled(effect.action.taskId, effect.action.date) && !effect.action.cancellation()) { store.done(target.scope, effect); continue; }
            if ("sub_started".equals(effect.kind) && !engine.scheduled(effect.action.taskId, effect.action.date)) {
                store.done(target.scope, effect);
                continue;
            }
            requireActive(target);
            if (effect.kind.startsWith("sub_")) {
                if (target.peer == null || target.peer.localRole == RemoteProtocol.Role.SUB) {
                    TaskNotifications.deliver(context, target, effect, engine);
                }
            } else if ("notification".equals(effect.kind)) {
                if (target.peer == null || target.peer.localRole != RemoteProtocol.Role.DOM) { store.done(target.scope, effect); continue; }
                if (!notifyDom(target, effect, engine)) continue;
            } else {
                if (target.peer != null && target.peer.localRole != RemoteProtocol.Role.SUB) { store.done(target.scope, effect); continue; }
                TaskEngine.Occurrence row = engine.occurrence(effect.action.taskId, effect.action.date, System.currentTimeMillis());
                // A prepared forgiveness owns the exact failure until the Wallet decision settles.
                if (engine.needsFailureAssessment(row) && engine.pointsForgivenessReserved(row.id)) continue;
                long resumeAfter = context.getSharedPreferences(SubFeaturePolicy.STORE, 0).getLong("tasks_resume_after", 0);
                if (engine.shouldAssessFailure(row, effect.action, resumeAfter))
                    new com.subhub.app.penance.PenanceManager(context).recordTaskFailure(target.scope + ":" + effect.id, System.currentTimeMillis());
            }
            store.done(target.scope, effect);
        }
    }
    private void cancelNotifications(TaskRepository.Target target, TaskEngine engine) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !engine.hasCancellations()) return;
        String prefix = "tasks:" + target.scope + ":";
        for (android.service.notification.StatusBarNotification notification : manager.getActiveNotifications()) {
            String tag = notification.getTag();
            if (tag == null || !tag.startsWith(prefix)) continue;
            TaskAction action = engine.action(tag.substring(prefix.length()));
            if (action != null && engine.cancelled(action.taskId, action.date)) manager.cancel(tag, notification.getId());
        }
    }

    public boolean enabled(TaskRepository.Target target) {
        return target.peer != null && target.peer.localRole == RemoteProtocol.Role.DOM
                || SubFeaturePolicy.allowed(context, "tasks");
    }
    private boolean notifyDom(TaskRepository.Target target, TaskStore.Effect effect, TaskEngine engine) {
        synchronized (com.subhub.app.notifications.NotificationPreferences.DELIVERY_LOCK) {
            return notifyDomLocked(target, effect, engine);
        }
    }
    private boolean notifyDomLocked(TaskRepository.Target target, TaskStore.Effect effect, TaskEngine engine) {
        if (!com.subhub.app.notifications.NotificationPreferences.enabled(context,
                com.subhub.app.notifications.NotificationPreferences.Role.DOM,
                com.subhub.app.notifications.NotificationPreferences.Event.TASK_REVIEW)) return true;
        if (android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return true;
        NotificationManagerCompat notifications = NotificationManagerCompat.from(context);
        if (!notifications.areNotificationsEnabled()) return true;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("tasks", "Tasks", NotificationManager.IMPORTANCE_DEFAULT));
        if (manager.getNotificationChannel("tasks").getImportance() == NotificationManager.IMPORTANCE_NONE) return true;
        String title = com.subhub.app.notifications.NotificationText.clean(
                engine.occurrence(effect.action.taskId, effect.action.date, effect.action.at).task.title);
        PersonId person = target.peer == null ? PersonId.LOCAL : RemotePersonRepository.id(target.peer);
        Intent intent = new Intent(context, TasksActivity.class).putExtra(PersonRoutes.EXTRA_PERSON_ID, person.value());
        intent.setData(android.net.Uri.parse("subhub://tasks/" + effect.action.id));
        PendingIntent pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        com.subhub.app.notifications.OptionalNotificationDispatch.post(context,
                com.subhub.app.notifications.NotificationPreferences.Role.DOM,
                com.subhub.app.notifications.NotificationPreferences.Event.TASK_REVIEW,
                "tasks:" + target.scope + ":" + effect.id, 1,
                com.subhub.app.notifications.OptionalNotificationPresentation.present(context,
                        new NotificationCompat.Builder(context, "tasks").setSmallIcon(R.drawable.ic_nav_contract)
                                .setContentTitle(context.getString(R.string.tasks_completion_notification))
                                .setContentText(title)
                                .setStyle(new NotificationCompat.BigTextStyle().bigText(context.getString(R.string.notification_task_review_detail,
                                        target.peer == null ? context.getString(R.string.role_sub) : com.subhub.app.notifications.NotificationText.clean(target.peer.name), title)))
                                .setColor(context.getColor(R.color.accent)).setShowWhen(true).setWhen(effect.action.at)
                                .setGroup("subhub.tasks:" + target.scope).setCategory(NotificationCompat.CATEGORY_SOCIAL)
                                .setPublicVersion(new NotificationCompat.Builder(context, "tasks").setSmallIcon(R.drawable.ic_notification_subhub)
                                        .setContentTitle(context.getString(R.string.app_name)).setContentText(context.getString(R.string.privacy_notification_body)).build())
                                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOnlyAlertOnce(true).setAutoCancel(true)
                                .setContentIntent(pending).build()));
        return true;
    }
}
