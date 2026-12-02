package com.subhub.app.tasks;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import com.subhub.app.people.DummySubPreview;
import com.subhub.app.people.InternalRoster;
import com.subhub.app.people.People;
import com.subhub.app.people.PersonId;
import com.subhub.app.people.PersonRoutes;
import com.subhub.app.relationships.DomSubjectScope;
import com.subhub.app.relationships.RelationshipPanel;
import com.subhub.app.relationships.RelationshipPresentation;
import com.subhub.app.relationships.RelationshipUi;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;
import java.util.ArrayList;
import java.util.List;

/** A single-Sub shortcut keeps the authority that admitted the roster selection. */
record TasksMainTarget(PersonId person, long controllerRevision, List<String> edge, String demoGeneration) {
    private static final String REVISION = "subhub.tasks.main_revision";
    private static final String EDGE = "subhub.tasks.main_edge";
    private static final String DEMO_GENERATION = "subhub.tasks.main_demo_generation";

    TasksMainTarget {
        boolean demo = !demoGeneration.isEmpty();
        if (DummySubPreview.ID.equals(person) != demo || controllerRevision < 0
                || (edge.size() != 0 && edge.size() != 5) || demo && !edge.isEmpty())
            throw new IllegalArgumentException("Invalid main Tasks target");
        edge = List.copyOf(edge);
    }

    static Intent intent(Context context, PersonId person, long controllerRevision, RelationshipUi.Edge selected) {
        return new Intent(context, TasksActivity.class)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID, person.value())
                .putExtra(REVISION, controllerRevision)
                .putStringArrayListExtra(EDGE, new ArrayList<>(edgeIdentity(selected)));
    }

    static Intent demoIntent(Activity context, String generation, long controllerRevision) {
        Intent route = DummySubPreview.primaryTasksIntent(context, generation, controllerRevision);
        if (route == null) return null;
        return route.putExtra(REVISION, controllerRevision).putExtra(DEMO_GENERATION, generation)
                .putStringArrayListExtra(EDGE, new ArrayList<>());
    }

    static TasksMainTarget read(Intent intent) {
        if (!intent.hasExtra(REVISION) && !intent.hasExtra(EDGE) && !intent.hasExtra(DEMO_GENERATION)) return null;
        List<String> edge = intent.getStringArrayListExtra(EDGE);
        if (edge == null) throw new IllegalArgumentException("Missing main Tasks relationship");
        String generation = intent.getStringExtra(DEMO_GENERATION);
        return new TasksMainTarget(PersonRoutes.requireId(intent), intent.getLongExtra(REVISION, -1), edge,
                generation == null ? "" : generation);
    }

    boolean demo() { return !demoGeneration.isEmpty(); }

    boolean currentRole(Context context) {
        return ControllerPinManager.isDomWorkspaceUnlocked() && DeviceRolePreferences.supportsDom(context)
                && controllerRevision == ControllerPinManager.domWorkspaceRevision()
                && (!demo() || DummySubPreview.current(context, demoGeneration, controllerRevision));
    }

    void requireCurrent(Context context) throws Exception {
        if (!currentRole(context)) throw new Changed();
        RelationshipPresentation.Access access = RelationshipPanel.readAccess(context);
        DomSubjectScope subjects = DomSubjectScope.from(context, access);
        if (!InternalRoster.current(context, demoGeneration)) throw new Changed();
        if (!demo() && (!subjects.includes(person) || access.legacy != edge.isEmpty())) throw new Changed();
        List<PersonId> ids;
        if (access.legacy) {
            ids = new ArrayList<>();
            for (var row : RelationshipPanel.roster(context, People.repository(context), access,
                    context.getResources().getConfiguration().getLocales().get(0))) ids.add(row.id);
        } else ids = RelationshipPresentation.rosterIds(access.snapshot);
        if (demo()) {
            if (!ids.isEmpty()) throw new Changed();
        } else if (ids.size() != 1 || !ids.get(0).equals(person)
                || !access.legacy && !edge.equals(edgeIdentity(access.snapshot.eligibleSubs.get(0)))) throw new Changed();
        if (!access.current(RelationshipUi::provider) || !currentRole(context)
                || !InternalRoster.current(context, demoGeneration)) throw new Changed();
        subjects.requireCurrent();
    }

    private static List<String> edgeIdentity(RelationshipUi.Edge edge) {
        return edge == null ? List.of() : List.of(edge.relationshipId, edge.generation,
                edge.domParticipantRef, edge.subParticipantRef, edge.delivery.name());
    }

    static final class Changed extends IllegalStateException {
        Changed() { super("Tasks roster changed"); }
    }
}
