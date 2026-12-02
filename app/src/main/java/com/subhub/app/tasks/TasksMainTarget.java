package com.subhub.app.tasks;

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
record TasksMainTarget(PersonId person, long controllerRevision, List<String> edge) {
    private static final String REVISION = "subhub.tasks.main_revision";
    private static final String EDGE = "subhub.tasks.main_edge";

    TasksMainTarget {
        if (DummySubPreview.ID.equals(person) || controllerRevision < 0 || (edge.size() != 0 && edge.size() != 5))
            throw new IllegalArgumentException("Invalid main Tasks target");
        edge = List.copyOf(edge);
    }

    static Intent intent(Context context, PersonId person, long controllerRevision, RelationshipUi.Edge selected) {
        return new Intent(context, TasksActivity.class)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID, person.value())
                .putExtra(REVISION, controllerRevision)
                .putStringArrayListExtra(EDGE, new ArrayList<>(edgeIdentity(selected)));
    }

    static TasksMainTarget read(Intent intent) {
        if (!intent.hasExtra(REVISION) && !intent.hasExtra(EDGE)) return null;
        List<String> edge = intent.getStringArrayListExtra(EDGE);
        if (edge == null) throw new IllegalArgumentException("Missing main Tasks relationship");
        return new TasksMainTarget(PersonRoutes.requireId(intent), intent.getLongExtra(REVISION, -1), edge);
    }

    boolean currentRole(Context context) {
        return ControllerPinManager.isDomWorkspaceUnlocked() && DeviceRolePreferences.supportsDom(context)
                && controllerRevision == ControllerPinManager.domWorkspaceRevision();
    }

    void requireCurrent(Context context) throws Exception {
        if (!currentRole(context)) throw new Changed();
        RelationshipPresentation.Access access = RelationshipPanel.readAccess(context);
        DomSubjectScope subjects = DomSubjectScope.from(context, access);
        if (!subjects.includes(person) || access.legacy != edge.isEmpty()
                || !InternalRoster.current(context, "")) throw new Changed();
        List<PersonId> ids;
        if (access.legacy) {
            ids = new ArrayList<>();
            for (var row : RelationshipPanel.roster(context, People.repository(context), access,
                    context.getResources().getConfiguration().getLocales().get(0))) ids.add(row.id);
        } else ids = RelationshipPresentation.rosterIds(access.snapshot);
        if (ids.size() != 1 || !ids.get(0).equals(person)
                || !access.legacy && !edge.equals(edgeIdentity(access.snapshot.eligibleSubs.get(0)))
                || !access.current(RelationshipUi::provider) || !currentRole(context)
                || !InternalRoster.current(context, "")) throw new Changed();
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
