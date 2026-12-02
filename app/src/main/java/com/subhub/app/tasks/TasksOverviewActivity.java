package com.subhub.app.tasks;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.LinearLayout;
import com.subhub.app.R;
import com.subhub.app.people.*;
import com.subhub.app.relationships.RelationshipPanel;
import com.subhub.app.relationships.RelationshipPresentation;
import com.subhub.app.relationships.RelationshipUi;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.util.SubHubNavigation;
import java.util.ArrayList;
import java.util.List;

/** The Dom's primary Tasks destination; each card retains its own relationship identity. */
public final class TasksOverviewActivity extends RolePage {
    private long rosterEpoch;
    private Roster displayedRoster;
    private final java.util.Map<PersonId, LinearLayout> cards = new java.util.LinkedHashMap<>();
    private final java.util.Map<PersonId, List<Object>> signatures = new java.util.HashMap<>();
    private TaskStore.Observation taskObservation, internalObservation;
    private AutoCloseable rosterObservation;
    private final android.os.Handler clock = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            clock.postDelayed(this, 30_000);
        }
    };

    @Override protected void onResume() {
        taskObservation = TaskRuntime.get(this).store.observe(this::refresh);
        rosterObservation = com.subhub.app.remote.RemoteUi.observePresence(this::refresh);
        super.onResume();
        clock.postDelayed(tick, 30_000);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        page(R.string.tasks_title, SubHubNavigation.Screen.TASKS, true);
    }

    private boolean allowed() {
        return ControllerPinManager.isDomWorkspaceUnlocked() && DeviceRolePreferences.supportsDom(this);
    }

    /** Reuse Overview's roster to route immediately. TasksActivity verifies it before showing task data. */
    public static Intent singleSubIntent(Activity activity, RelationshipPresentation.Access access,
            PersonId person, String internalGeneration, long controllerRevision) {
        return DummySubPreview.ID.equals(person)
                ? TasksMainTarget.demoIntent(activity, internalGeneration, controllerRevision)
                : TasksMainTarget.intent(activity, person, controllerRevision, edge(access, person));
    }

    @Override protected void refresh() {
        long epoch = ++rosterEpoch;
        data.cancel("tasks-overview-open");
        if (!allowed()) { body.removeAllViews(); return; }
        android.content.Context app = getApplicationContext();
        PersonRepository people = People.repository(app);
        java.util.Locale locale = getResources().getConfiguration().getLocales().get(0);
        long domRevision = ControllerPinManager.domWorkspaceRevision();
        data.load("tasks-overview", () -> {
            RelationshipPresentation.Access access = RelationshipPanel.readAccess(app);
            InternalRoster.Rows targets = InternalRoster.append(app, RelationshipPanel.roster(app, people, access, locale), true);
            List<Summary> result = new ArrayList<>();
            boolean selectDirectly = targets.size() == 1;
            for (PersonSnapshot person : targets) {
                if (!ControllerPinManager.isDomWorkspaceUnlocked() || !DeviceRolePreferences.supportsDom(app)
                        || domRevision != ControllerPinManager.domWorkspaceRevision()
                        || !access.current(RelationshipUi::provider))
                    throw new IllegalStateException("Tasks context changed");
                Summary summary = new Summary(person, edge(access, person.id));
                if (!selectDirectly) try {
                    TaskRepository tasks = new TaskRepository(app, person.id);
                    summary.supported = tasks.supported();
                    summary.allowed = tasks.allowed();
                    if (summary.supported && summary.allowed) for (TaskEngine.Occurrence task : tasks.list(System.currentTimeMillis())) {
                        if (task.status == TaskEngine.Status.ACTIVE) summary.active++;
                        else if (task.status == TaskEngine.Status.PENDING) summary.pending++;
                        else if (task.status == TaskEngine.Status.SCHEDULED) summary.scheduled++;
                    }
                } catch (Exception unavailable) { summary.failed = true; }
                result.add(summary);
            }
            // A direct route is checked again by the destination before it can disclose task data.
            if (selectDirectly) return new Roster(access, result, epoch, domRevision, targets.generation);
            // Counts may outlive an unlink/relink under the same provider. Reobserve after all Store work.
            RelationshipPresentation.Access fresh = RelationshipPanel.readAccess(app);
            if (fresh.provider != access.provider || fresh.legacy != access.legacy)
                throw new IllegalStateException("Tasks roster changed");
            List<PersonId> currentIds = new ArrayList<>();
            if (fresh.legacy) {
                for (PersonSnapshot person : RelationshipPanel.roster(app, people, fresh, locale)) currentIds.add(person.id);
            } else currentIds.addAll(RelationshipPresentation.rosterIds(fresh.snapshot));
            if (!InternalRoster.current(app, targets.generation)) throw new IllegalStateException("Internal Tasks target changed");
            if (!targets.generation.isEmpty()) currentIds.add(DummySubPreview.ID);
            if (currentIds.size() != result.size()) throw new IllegalStateException("Tasks roster changed");
            for (int index = 0; index < result.size(); index++) {
                Summary summary = result.get(index);
                if (!summary.person.id.equals(currentIds.get(index))
                        || !sameEdge(summary.edge, edge(fresh, summary.person.id)))
                    throw new IllegalStateException("Tasks relationship changed");
            }
            if (!ControllerPinManager.isDomWorkspaceUnlocked() || !DeviceRolePreferences.supportsDom(app)
                    || domRevision != ControllerPinManager.domWorkspaceRevision()
                    || !fresh.current(RelationshipUi::provider))
                throw new IllegalStateException("Tasks context changed");
            return new Roster(fresh, result, epoch, domRevision, targets.generation);
        }, loaded -> {
            if (!current(loaded)) return;
            displayedRoster = loaded;
            if (loaded.summaries.size() == 1) {
                Summary only = loaded.summaries.get(0);
                Intent direct = singleSubIntent(this, loaded.access, only.person.id,
                        loaded.internalGeneration, loaded.domRevision);
                if (direct == null) { refresh(); return; }
                startActivity(direct);
                finish();
                overridePendingTransition(0, 0);
                return;
            }
            if (internalObservation != null) { internalObservation.close(); internalObservation = null; }
            if (!loaded.internalGeneration.isEmpty())
                internalObservation = new TaskRepository(app, DummySubPreview.ID).observe(this::refresh);
            renderPage(() -> renderRoster(loaded));
        }, failure -> { if (allowed()) unavailable(); else body.removeAllViews(); });
    }

    private void renderRoster(Roster loaded) {
        if (cards.isEmpty() || cards.values().stream().anyMatch(card -> card.getParent() != body)) {
            body.removeAllViews(); cards.clear(); signatures.clear();
        }
        java.util.Set<PersonId> present = new java.util.HashSet<>();
        for (Summary summary : loaded.summaries) present.add(summary.person.id);
        for (PersonId id : new ArrayList<>(cards.keySet())) if (!present.contains(id)) {
            body.removeView(cards.remove(id)); signatures.remove(id);
        }
        if (loaded.summaries.isEmpty()) {
            body.removeAllViews();
            TasksUi.empty(body, R.string.tasks_overview_empty);
            PersonUi.action(body, R.string.role_add_sub, () -> {
                if (displayedRoster == null || !current(displayedRoster)) return;
                ConnectionUi ui = People.connectionUi();
                if (ui != null) ui.openPairing(this, true);
                else startActivity(new Intent(this, PeopleActivity.class));
            }, true);
        }
        for (int index = 0; index < loaded.summaries.size(); index++) {
            Summary summary = loaded.summaries.get(index);
            PersonId id = summary.person.id;
            List<Object> signature = java.util.Arrays.asList(summary.person.name, summary.person.device,
                    summary.failed, summary.supported, summary.allowed, summary.active, summary.pending, summary.scheduled);
            LinearLayout card = cards.get(id);
            if (!signature.equals(signatures.get(id))) {
                if (card != null) body.removeView(card);
                LinearLayout staging = PersonUi.column(this);
                card = PersonUi.card(staging); staging.removeView(card);
                PersonUi.row(card, R.drawable.ic_nav_tasks, summary.person.name,
                        ProfileViews.targetDiscriminator(this, summary.person), () -> openCurrent(id))
                        .setTag("tasks_profile_row:" + id.value());
                if (summary.failed) PersonUi.text(card, getString(R.string.tasks_profile_unavailable), false);
                else if (!summary.supported) PersonUi.text(card, getString(R.string.tasks_update_devices), false);
                else if (!summary.allowed) PersonUi.text(card, getString(R.string.tasks_disabled), false);
                else TasksUi.counts(card, summary.active, summary.pending, summary.scheduled);
                PersonUi.action(card, R.string.tasks_view_all, () -> openCurrent(id), false)
                        .setTag("tasks_profile:" + id.value());
                cards.put(id, card); signatures.put(id, signature);
            }
            if (body.getChildAt(index) != card) {
                if (card.getParent() == body) body.removeView(card);
                body.addView(card, index);
            }
        }
    }

    private void openCurrent(PersonId id) {
        Roster loaded = displayedRoster;
        if (loaded == null || !current(loaded)) return;
        for (Summary summary : loaded.summaries) if (id.equals(summary.person.id)) {
            open(summary, loaded); return;
        }
    }

    private boolean current(Roster loaded) {
        if (loaded.epoch != rosterEpoch || isFinishing()) return false;
        if (!allowed()) { body.removeAllViews(); return false; }
        if (loaded.domRevision != ControllerPinManager.domWorkspaceRevision()
                || !loaded.access.current(RelationshipUi::provider)
                || !InternalRoster.current(this, loaded.internalGeneration)) { unavailable(); return false; }
        return true;
    }

    private void open(Summary selected, Roster loaded) {
        if (!current(loaded)) return;
        android.content.Context app = getApplicationContext();
        PersonRepository people = People.repository(app);
        java.util.Locale locale = getResources().getConfiguration().getLocales().get(0);
        data.load("tasks-overview-open", () -> {
            if (!ControllerPinManager.isDomWorkspaceUnlocked() || !DeviceRolePreferences.supportsDom(app)
                    || loaded.domRevision != ControllerPinManager.domWorkspaceRevision()
                    || !loaded.access.current(RelationshipUi::provider))
                throw new IllegalStateException("Tasks context changed");
            RelationshipPresentation.Access fresh = RelationshipPanel.readAccess(app);
            if (fresh.provider != loaded.access.provider || fresh.legacy != loaded.access.legacy)
                throw new IllegalStateException("Tasks provider changed");
            boolean eligible = false;
            for (PersonSnapshot person : InternalRoster.append(app, RelationshipPanel.roster(app, people, fresh, locale), true))
                if (person.id.equals(selected.person.id)) eligible = true;
            // LOCAL remains a valid direct Sub target, so this outgoing route must recheck its exact edge.
            if (!eligible || !sameEdge(selected.edge, edge(fresh, selected.person.id)))
                throw new IllegalStateException("Tasks relationship changed");
            return fresh;
        }, fresh -> {
            if (current(loaded) && fresh.current(RelationshipUi::provider)) {
                if (DummySubPreview.ID.equals(selected.person.id))
                    DummySubPreview.openTasks(this, loaded.internalGeneration, loaded.domRevision);
                else startActivity(new Intent(this, TasksActivity.class)
                        .putExtra(PersonRoutes.EXTRA_PERSON_ID, selected.person.id.value()));
            }
        }, failure -> {
            if (loaded.epoch != rosterEpoch) return;
            if (allowed()) unavailable(); else body.removeAllViews();
        });
    }

    private static RelationshipUi.Edge edge(RelationshipPresentation.Access access, PersonId id) {
        if (access.legacy) return null;
        RelationshipUi.Edge found = null;
        for (RelationshipUi.Edge value : access.snapshot.eligibleSubs) if (value.personId.equals(id)) {
            if (found != null) throw new IllegalStateException("Ambiguous Tasks relationship");
            found = value;
        }
        return found;
    }

    private static boolean sameEdge(RelationshipUi.Edge first, RelationshipUi.Edge second) {
        if (first == null || second == null) return first == second;
        return first.relationshipId.equals(second.relationshipId) && first.generation.equals(second.generation)
                && first.personId.equals(second.personId) && first.domParticipantRef.equals(second.domParticipantRef)
                && first.subParticipantRef.equals(second.subParticipantRef) && first.delivery == second.delivery;
    }

    private static final class Roster {
        final RelationshipPresentation.Access access;
        final List<Summary> summaries;
        final long epoch, domRevision;
        final String internalGeneration;
        Roster(RelationshipPresentation.Access access, List<Summary> summaries, long epoch, long domRevision, String internalGeneration) {
            this.access = access; this.summaries = summaries;
            this.epoch = epoch; this.domRevision = domRevision; this.internalGeneration = internalGeneration;
        }
    }

    @Override protected void onPause() {
        if (taskObservation != null) { taskObservation.close(); taskObservation = null; }
        if (rosterObservation != null) {
            try { rosterObservation.close(); } catch (Exception ignored) { }
            rosterObservation = null;
        }
        if (internalObservation != null) { internalObservation.close(); internalObservation = null; }
        clock.removeCallbacks(tick);
        ++rosterEpoch;
        rememberPagePosition();
        if (body != null) body.removeAllViews();
        if (data != null) {
            data.cancel("tasks-overview");
            data.cancel("tasks-overview-open");
        }
        super.onPause();
    }

    private static final class Summary {
        final PersonSnapshot person;
        final RelationshipUi.Edge edge;
        int active, pending, scheduled;
        boolean supported, allowed, failed;
        Summary(PersonSnapshot person, RelationshipUi.Edge edge) { this.person = person; this.edge = edge; }
    }
}
