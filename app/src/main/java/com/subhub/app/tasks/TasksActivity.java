package com.subhub.app.tasks;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import com.subhub.app.R;
import com.subhub.app.people.OverviewUi;
import com.subhub.app.people.PersonId;
import com.subhub.app.people.PersonRoutes;
import com.subhub.app.people.PersonUi;
import com.subhub.app.people.SummaryCounterCard;
import com.subhub.app.people.RolePage;
import com.subhub.app.points.PointsRepository;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.util.InputFocusPolicy;
import com.subhub.app.util.SubHubNavigation;
import com.subhub.app.util.UiIdentity;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** Native, relationship-scoped task authoring and completion review. */
public final class TasksActivity extends RolePage {
    private static final int HISTORY_PREVIEW_ROWS = 3;
    private static final String EDIT_FORM = "edit";
    private static final DateTimeFormatter START = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final String[] MIME_TYPES = {"image/jpeg", "image/png", "image/webp", "image/gif",
            "audio/mpeg", "audio/ogg", "audio/wav", "audio/mp4", "video/mp4", "video/webm"};
    private UiState model;
    private TaskRepository repository;
    private PersonId person;
    private TasksMainTarget mainTarget;
    private AutoCloseable rosterObservation;
    private boolean primary, internalSubView;
    private boolean resumed;
    private TaskStore.Observation taskObservation;
    private boolean taskDataDirty;
    private final List<TaskAttachmentView> inlineMedia = new ArrayList<>();
    private List<Object> renderedState, renderedLocation;
    private boolean renderedLoading, renderedTaskContent;
    private final Map<String, TaskRow> taskRows = new java.util.HashMap<>();
    private final Set<String> shownRows = new HashSet<>();
    private final Handler clock = new Handler(Looper.getMainLooper());
    private final Runnable checkRouteAuthority = new Runnable() {
        @Override public void run() {
            if (!resumed || mainTarget == null && !com.subhub.app.people.DummySubPreview.ID.equals(person)) return;
            if (!samePerson()) { if (body != null) body.removeAllViews(); closeInlineMedia(); finish(); return; }
            clock.postDelayed(this, 250);
        }
    };
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            if (!model.busy && model.form.isEmpty()) refresh();
            clock.postDelayed(this, 30_000);
        }
    };
    private final ActivityResultLauncher<Intent> documents = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (model == null) return;
                Picker request = model.picker;
                model.picker = null;
                if (request == null || result.getResultCode() != RESULT_OK || result.getData() == null) return;
                Uri uri = result.getData().getData();
                if (uri == null || !request.matches(model) || model.busy) return;
                TaskRepository repo = repository;
                UiState state = model;
                model.run(repo, request.scope, request.dom, () -> repo.importMedia(uri), attachment -> {
                    if (!request.matches(state)) return;
                    ArrayList<String> media = media(state.draft);
                    for (String raw : media) {
                        if (parseAttachment(raw).hash.equals(attachment.hash)) {
                            state.message = R.string.tasks_duplicate_media;
                            return;
                        }
                    }
                    try { media.add(attachment.json().toString()); }
                    catch (Exception invalid) { state.message = R.string.tasks_import_error; return; }
                    state.draft.putStringArrayList("media", media);
                }, true);
            });

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        primary = state == null ? !getIntent().hasExtra(PersonRoutes.EXTRA_PERSON_ID)
                : state.getBoolean("tasks.primary");
        if (!getIntent().hasExtra(PersonRoutes.EXTRA_PERSON_ID))
            getIntent().putExtra(PersonRoutes.EXTRA_PERSON_ID, PersonId.LOCAL.value());
        try {
            person = PersonRoutes.requireId(getIntent());
            mainTarget = TasksMainTarget.read(getIntent());
            primary |= isPrimaryDomTab();
        } catch (IllegalArgumentException invalid) { finish(); return; }
        if (com.subhub.app.people.DummySubPreview.isRequested(getIntent())
                && !com.subhub.app.people.DummySubPreview.isAllowed(this)) { finish(); return; }
        if (mainTarget != null && mainTarget.demo() && !hasPrimaryDemoRoute()) { finish(); return; }
        internalSubView = com.subhub.app.people.DummySubPreview.ID.equals(person)
                && state != null && state.getBoolean("tasks.internal_sub_view");
        try { repository = repositoryForView(); }
        catch (SecurityException unavailable) { finish(); return; }
        model = new ViewModelProvider(this).get(UiState.class);
        model.app = getApplicationContext();
        model.mainTarget = mainTarget;
        if (model.person == null) model.restore(person.value(), state);
        if (!person.value().equals(model.person)) { finish(); return; }
        page(R.string.tasks_title, SubHubNavigation.Screen.TASKS, isPrimaryDomTab());
        body.setSaveFromParentEnabled(false);
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                navigateBack();
            }
        });
        InputFocusPolicy.openActivityForReading(this);
    }

    @Override protected void onResume() {
        resumed = true;
        if (repository != null) taskObservation = repository.observe(this::refresh);
        if (model != null) model.changed = () -> {
            render();
            if (taskDataDirty && !model.loading && !model.busy) {
                taskDataDirty = false;
                refresh();
            }
        };
        if (isPrimaryDomTab()) rosterObservation = com.subhub.app.remote.RemoteUi.observePresence(() -> {
            if (resumed && !isFinishing() && !model.busy) refresh();
        });
        super.onResume();
        if (model != null) { clock.postDelayed(tick, 30_000); clock.post(checkRouteAuthority); }
    }

    @Override protected void onPause() {
        resumed = false;
        if (taskObservation != null) { taskObservation.close(); taskObservation = null; }
        if (rosterObservation != null) {
            try { rosterObservation.close(); } catch (Exception ignored) { }
            rosterObservation = null;
        }
        taskDataDirty = false;
        clock.removeCallbacks(tick);
        clock.removeCallbacks(checkRouteAuthority);
        if (model != null) model.changed = null;
        rememberPagePosition();
        closeInlineMedia();
        renderedState = null; renderedLocation = null;
        taskRows.clear(); shownRows.clear();
        if (body != null) body.removeAllViews();
        super.onPause();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        primary = !intent.hasExtra(PersonRoutes.EXTRA_PERSON_ID);
        if (!intent.hasExtra(PersonRoutes.EXTRA_PERSON_ID))
            intent.putExtra(PersonRoutes.EXTRA_PERSON_ID, PersonId.LOCAL.value());
        PersonId requested;
        TasksMainTarget requestedMainTarget;
        try {
            requested = PersonRoutes.requireId(intent);
            requestedMainTarget = TasksMainTarget.read(intent);
        } catch (IllegalArgumentException invalid) { finish(); return; }
        if (!requested.equals(person) || !java.util.Objects.equals(mainTarget, requestedMainTarget)) {
            finish();
            startActivity(new Intent(intent).setFlags(0));
            return;
        }
        setIntent(intent);
        if (com.subhub.app.people.DummySubPreview.isRequested(intent)
                && !com.subhub.app.people.DummySubPreview.isAllowed(this)) { finish(); return; }
        showSectionHome();
        if (!isPrimaryDomTab()) refresh();
    }

    public boolean isPrimaryDomTab() { return mainTarget != null; }

    @Override public boolean allowsPrimaryDemoNavigation() { return !internalSubView && hasPrimaryDemoRoute(); }

    private boolean hasPrimaryDemoRoute() {
        return mainTarget != null && mainTarget.demo() && mainTarget.currentRole(this)
                && com.subhub.app.people.DummySubPreview.isPrimaryTasksRoute(this);
    }

    private TaskRepository repositoryForView() {
        return mainTarget != null && mainTarget.demo()
                ? new TaskRepository(getApplicationContext(), person, internalSubView, mainTarget.demoGeneration(),
                        mainTarget.controllerRevision())
                : new TaskRepository(getApplicationContext(), person, internalSubView);
    }

    @Override public void showSectionHome() {
        if (model == null || model.busy) return;
        primary = isPrimaryDomTab() || person.isLocal();
        model.closeForm();
        model.selected = "";
        model.proofAttachments = false;
        model.historyPage = false;
        render();
        scrollTop();
        if (isPrimaryDomTab()) refresh();
    }

    private void switchInternalTaskView() {
        if (model.busy || !model.form.isEmpty() || !repository.internal()
                || !com.subhub.app.people.DummySubPreview.isAllowed(this)) return;
        closeInlineMedia();
        if (taskObservation != null) { taskObservation.close(); taskObservation = null; }
        internalSubView = !internalSubView;
        try { repository = repositoryForView(); }
        catch (SecurityException unavailable) { finish(); return; }
        bindRoleNavigation();
        taskObservation = repository.observe(this::refresh);
        model.closeForm(); model.selected = ""; model.snapshot = null; renderedState = null;
        model.historyPage = false;
        model.readSequence++;
        model.loading = false;
        taskDataDirty = false;
        refresh();
    }

    private void navigateBack() {
        if (model == null || model.busy) return;
        if (!model.form.isEmpty()) { model.closeForm(); render(); scrollTop(); }
        else if (model.proofAttachments) { model.proofAttachments = false; render(); scrollTop(); }
        else if (!model.selected.isEmpty()) { model.selected = ""; render(); scrollTop(); }
        else if (model.historyPage) { model.historyPage = false; render(); scrollTop(); }
        else finish();
    }

    private void scrollTop() { resetPagePosition(); }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("tasks.primary", primary);
        state.putBoolean("tasks.internal_sub_view", internalSubView);
        if (model != null) model.save(state);
        super.onSaveInstanceState(state);
    }

    @Override protected void refresh() {
        if (model == null || !resumed || isFinishing()) return;
        if (!samePerson()) {
            body.removeAllViews();
            finish();
            return;
        }
        if (model.loading || model.busy) {
            taskDataDirty = true;
            return;
        }
        model.refresh(repository);
        render();
    }

    private boolean samePerson() {
        try { return person.equals(PersonRoutes.requireId(getIntent()))
                && (mainTarget == null || mainTarget.currentRole(this))
                && (!com.subhub.app.people.DummySubPreview.isRequested(getIntent())
                || com.subhub.app.people.DummySubPreview.isAllowed(this)); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private void render() {
        if (!resumed || isFinishing() || !samePerson()) return;
        if (mainTarget != null && model.failure instanceof TasksMainTarget.Changed) {
            body.removeAllViews();
            startActivity(new Intent(this, TasksOverviewActivity.class));
            finish();
            overridePendingTransition(0, 0);
            return;
        }
        if (mainTarget != null && model.loading && body.getChildCount() == 0) return;
        Snapshot state = model.snapshot;
        List<Object> location = java.util.Arrays.asList(model.scope, repository.domView(),
                primary, model.form, model.selected, model.proofAttachments, model.historyPage);
        List<Object> signature = new ArrayList<>(location);
        java.util.Collections.addAll(signature, model.busy, model.message,
                state == null ? null : model.selected.isEmpty() ? state.contentSignature
                        : java.util.Arrays.asList(state.contextSignature, state.rowSignatures.get(model.selected)));
        if (model.form.isEmpty() && model.failure == null && signature.equals(renderedState)
                && body.getChildCount() > 0 && inlineMedia.stream().noneMatch(TaskAttachmentView::isClosed)
                && (inlineMedia.isEmpty() || inlineAuthorized()) && (!renderedLoading || model.loading)) {
            View card = body.findViewWithTag("tasks_history_preview");
            if (card != null) setHistoryEnabled(card);
            return;
        }
        boolean changedLocation = renderedLocation != null && renderedTaskContent && body.getChildCount() > 0
                && !location.equals(renderedLocation);
        if (changedLocation) resetPagePosition();
        renderedState = signature; renderedLocation = location; renderedLoading = model.loading;
        shownRows.clear();
        if (state == null) renderContent(); // Keep a saved position pending until real content arrives.
        else renderPage(this::renderContent);
        taskRows.keySet().retainAll(shownRows);
    }

    private void renderContent() {
        Snapshot state = model.snapshot;
        closeInlineMedia();
        body.removeAllViews();
        renderedTaskContent = false;
        boolean nested = !primary || repository.internal() && !allowsPrimaryDemoNavigation()
                || !model.form.isEmpty() || !model.selected.isEmpty() || model.historyPage;
        TextView back = com.subhub.app.util.PrimaryHeader.backButton(findViewById(android.R.id.content));
        back.setVisibility(nested ? View.VISIBLE : View.GONE);
        back.setOnClickListener(v -> navigateBack());
        com.subhub.app.util.PrimaryHeader.editLockButton(findViewById(android.R.id.content))
                .setVisibility(nested ? View.GONE : View.VISIBLE);
        findViewById(R.id.primary_header_settings).setVisibility(nested ? View.GONE : View.VISIBLE);
        // Fit after all controls are set: the role badge and icon depend on this page's state.
        title("create".equals(model.form) ? R.string.tasks_new
                : EDIT_FORM.equals(model.form) ? R.string.tasks_edit
                : !model.form.isEmpty() ? R.string.tasks_request
                : model.historyPage && model.selected.isEmpty() ? R.string.tasks_history : R.string.tasks_title);
        if (state == null) return;
        if (state.dom != repository.domView()) {
            model.snapshot = null;
            refresh();
            return;
        }
        if (model.message != 0) {
            TextView error = PersonUi.text(PersonUi.card(body), getString(model.message), false);
            error.setTag("tasks_error");
            error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        }
        if (model.failure != null) {
            TextView error = PersonUi.text(PersonUi.card(body), safeError(model.failure), false);
            error.setTag("tasks_error");
            error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        }
        if (!state.valid) {
            PersonUi.text(PersonUi.card(body), getString(R.string.tasks_unavailable), true);
            return;
        }
        renderedTaskContent = true;
        if (state.dom) PersonUi.text(body, state.name, true).setTag("tasks_target");
        if (repository.internal()) {
            PersonUi.text(body, getString(internalSubView ? R.string.internal_tasks_sub_view : R.string.internal_tasks_author_view), false);
            if (model.form.isEmpty() && model.selected.isEmpty() && !model.historyPage) PersonUi.action(body,
                    internalSubView ? R.string.internal_tasks_switch_author : R.string.internal_tasks_switch_sub,
                    this::switchInternalTaskView, false).setTag("internal_tasks_switch_view");
        }
        if (!person.isLocal() && !state.supported)
            PersonUi.text(body, getString(R.string.tasks_update_devices), false);
        if (model.busy) PersonUi.text(body, getString(R.string.tasks_working), false);
        if (!model.form.isEmpty()) {
            if ("create".equals(model.form) && state.canCreate && state.allowed) author(null);
            else if (EDIT_FORM.equals(model.form)) {
                TaskEngine.Occurrence occurrence = state.find(model.selected);
                if (currentEdit(state, occurrence)) author(occurrence);
                else closeChangedForm(R.string.tasks_edit_changed);
            } else {
                TaskEngine.Occurrence occurrence = state.find(model.form);
                TaskDefinition observed = proofDefinition();
                if (!state.dom && state.allowed && occurrence != null && observed != null
                        && occurrence.task.id.equals(observed.id)
                        && occurrence.status == TaskEngine.Status.ACTIVE && !state.refused.contains(occurrence.task.id))
                    proof(occurrence, observed);
                else closeChangedForm(R.string.tasks_changed);
            }
            return;
        }
        if (!state.allowed) {
            PersonUi.text(PersonUi.card(body), getString(R.string.tasks_disabled), false);
            if (!state.dom) return;
        }
        if (!model.selected.isEmpty()) {
            TaskEngine.Occurrence selected = state.find(model.selected);
            if (selected == null) {
                model.selected = "";
                render();
            } else {
                TaskEngine.Occurrence displayed = state.displayOccurrence(selected);
                if (model.proofAttachments && state.allowed && displayed.submission != null
                        && displayed.submission.attachments.size() > 1) proofAttachments(displayed);
                else { model.proofAttachments = false; detail(state, selected, displayed); }
            }
            return;
        }
        if (model.historyPage) {
            historyPage(state);
            return;
        }
        List<TaskEngine.Occurrence> active = new ArrayList<>(), pending = new ArrayList<>(),
                scheduled = new ArrayList<>(), historyRows = new ArrayList<>();
        Set<String> completed = new HashSet<>();
        for (TaskEngine.Occurrence occurrence : state.rows) {
            TaskEngine.Status status = occurrence.status;
            if ((status == TaskEngine.Status.ACTIVE || status == TaskEngine.Status.SCHEDULED)
                    && state.refused.contains(occurrence.task.id)) continue;
            if (state.displayOccurrence(occurrence).completed()) completed.add(occurrence.id);
            switch (status) {
                case ACTIVE -> active.add(occurrence);
                case PENDING -> pending.add(occurrence);
                case SCHEDULED -> scheduled.add(occurrence);
                case ACCEPTED, DENIED, TIMED_OUT, REFUSED, SKIPPED, CANCELLED, FORGIVEN -> historyRows.add(occurrence);
            }
        }
        SummaryCounterCard.add(body, "tasks_counts",
                new SummaryCounterCard.Counter(Integer.toString(scheduled.size()), R.string.tasks_scheduled),
                new SummaryCounterCard.Counter(Integer.toString(active.size()), R.string.tasks_active),
                new SummaryCounterCard.Counter(Integer.toString(pending.size()), R.string.tasks_pending),
                new SummaryCounterCard.Counter(Integer.toString(completed.size()), R.string.tasks_completed))
                .setTag("tasks_summary");
        if (state.canCreate && state.allowed && state.zone == null) {
            PersonUi.text(body, getString(R.string.tasks_timezone_unavailable), false);
        }
        if (state.canCreate && state.allowed && state.zone != null) action(body, R.string.tasks_create, "tasks_create", () -> {
            model.openForm("create");
            model.draft.putString("id", UUID.randomUUID().toString());
            model.draft.putString("start", START.format(LocalDateTime.now(state.zone).plusHours(1).withSecond(0).withNano(0)));
            model.draft.putString("zone", state.zone.getId());
            model.draft.putString("duration", "60");
            render(); scrollTop(); InputFocusPolicy.openActivityForReading(this);
        }, true);
        if (active.isEmpty() && pending.isEmpty() && scheduled.isEmpty())
            TasksUi.empty(body, R.string.tasks_no_open);
        section(state, "active", R.string.tasks_active, active);
        section(state, "pending", R.string.tasks_pending, pending);
        section(state, "scheduled", R.string.tasks_scheduled, scheduled);
        historyPreview(state, historyRows);
    }

    private void section(Snapshot state, String key, int heading, List<TaskEngine.Occurrence> visible) {
        if (visible.isEmpty()) return;
        LinearLayout group = PersonUi.card(body);
        group.setTag("tasks_group:" + key);
        PersonUi.text(group, sectionTitle(heading, visible.size()), true);
        appendTaskRows(group, state, visible, false);
    }

    private void historyPreview(Snapshot state, List<TaskEngine.Occurrence> rows) {
        LinearLayout card = PersonUi.card(body);
        card.setTag("tasks_history_preview");
        OverviewUi.HomeHeader heading = OverviewUi.homeHeader(card, sectionTitle(R.string.tasks_history, rows.size()));
        heading.setTag("tasks_history");
        Runnable openHistory = () -> {
            if (model.busy || model.loading) return;
            model.historyPage = true;
            render(); scrollTop();
        };
        heading.action(R.string.tasks_view_history, openHistory).setTag("tasks_history_open");
        UiIdentity.bindClick(card, openHistory);
        setHistoryEnabled(card);
        appendTaskRows(card, state, rows.subList(0, Math.min(HISTORY_PREVIEW_ROWS, rows.size())), true);
    }

    private void setHistoryEnabled(View card) {
        boolean enabled = !model.busy && !model.loading;
        card.setEnabled(enabled);
        card.findViewWithTag("tasks_history").setEnabled(enabled);
        card.findViewWithTag("tasks_history_open").setEnabled(enabled);
    }

    private void historyPage(Snapshot state) {
        LinearLayout card = PersonUi.card(body);
        card.setTag("tasks_history_page");
        List<TaskEngine.Occurrence> rows = new ArrayList<>();
        for (TaskEngine.Occurrence occurrence : state.rows) if (occurrence.inHistory()) rows.add(occurrence);
        if (rows.isEmpty()) PersonUi.text(card, getString(R.string.tasks_no_history), false);
        else appendTaskRows(card, state, rows, false);
    }

    private String sectionTitle(int heading, int count) {
        return getString(R.string.tasks_section_count, getString(heading), count);
    }

    private void appendTaskRows(LinearLayout group, Snapshot state, List<TaskEngine.Occurrence> visible, boolean preview) {
        DateTimeFormatter dateTime = TasksUi.shortDateTime(this);
        boolean needsDivider = group.getChildCount() > 0 && !preview;
        for (TaskEngine.Occurrence row : visible) {
            TaskEngine.Occurrence occurrence = state.displayOccurrence(row);
            DateTimeFormatter display = dateTime.withZone(occurrence.task.zone);
            String timing = switch (occurrence.status) {
                case SCHEDULED -> getString(R.string.tasks_starts, display.format(occurrence.task.start(occurrence.date)));
                case ACTIVE -> getString(R.string.tasks_due, display.format(occurrence.task.end(occurrence.date)));
                case PENDING -> display.format(java.time.Instant.ofEpochMilli(occurrence.submission.at));
                default -> display.format(java.time.Instant.ofEpochMilli(occurrence.outcomeAt));
            };
            List<Object> signature = java.util.Arrays.asList(state.scope, state.dom,
                    occurrence.task.title, timing, occurrence.status, preview);
            shownRows.add(occurrence.id);
            if (needsDivider) OverviewUi.divider(group);
            needsDivider = true;
            TaskRow previous = taskRows.get(occurrence.id);
            if (previous != null && signature.equals(previous.signature)) {
                if (previous.view.getParent() instanceof ViewGroup oldGroup) oldGroup.removeView(previous.view);
                group.addView(previous.view);
                continue;
            }
            LinearLayout cell = PersonUi.column(this);
            cell.setTag((preview ? "task_history_preview:" : "task:") + occurrence.id);
            group.addView(cell, new LinearLayout.LayoutParams(-1, -2));
            taskRows.put(occurrence.id, new TaskRow(cell, signature));
            String status = getString(statusLabel(occurrence.status));
            Runnable open = preview ? null : () -> {
                if (model.busy || model.loading) return;
                model.selected = occurrence.id;
                model.proofAttachments = false;
                render(); scrollTop();
            };
            View taskRow = PersonUi.row(cell, R.drawable.ic_nav_tasks, occurrence.task.title, "", open,
                    copy -> TasksUi.previewTiming(copy, occurrence.id, status, timing));
            if (!preview) taskRow.setTag("task_open:" + occurrence.id);
        }
    }

    private record TaskRow(LinearLayout view, List<Object> signature) { }

    private void detail(Snapshot state, TaskEngine.Occurrence occurrence, TaskEngine.Occurrence displayed) {
        LinearLayout card = PersonUi.card(body);
        card.setTag("task_detail:" + occurrence.id);
        details(card, displayed);
        if (occurrence.task.pointsRefusalCost > 0 && occurrence.canEdit(System.currentTimeMillis()))
            PersonUi.text(card, getString(R.string.tasks_refusal_cost_summary,
                    refusalAmount(occurrence.task.pointsRefusalCost)), false).setTag("task_refusal_cost:" + occurrence.id);
        if (state.refused.contains(occurrence.task.id))
            PersonUi.text(card, getString(R.string.tasks_series_refused), false);
        if (state.allowed && occurrence.task.attachment != null && inlineAuthorized()) {
            LinearLayout media = PersonUi.column(this);
            card.addView(media, new LinearLayout.LayoutParams(-1, -2));
            media.setTag("task_definition_media:" + occurrence.id);
            embed(media, occurrence.task.attachment, state.dom);
        }
        TaskAction proof = displayed.submission;
        TaskAction review = displayed.review;
        if (proof != null) {
            LinearLayout submission = PersonUi.card(body);
            submission.setTag("task_submission:" + occurrence.id);
            LinearLayout heading = TasksUi.requestHeading(submission);
            if (review != null && proof.id.equals(review.submissionId)
                    && (review.kind == TaskAction.Kind.ACCEPT || review.kind == TaskAction.Kind.DENY))
                TasksUi.inlineBadge(heading, getString(statusLabel(review.kind == TaskAction.Kind.ACCEPT
                        ? TaskEngine.Status.ACCEPTED : TaskEngine.Status.DENIED)))
                        .setTag("task_submission_verdict:" + proof.id);
            else if (occurrence.status == TaskEngine.Status.PENDING)
                TasksUi.inlineBadge(heading, getString(R.string.tasks_pending));
            completionTime(submission, displayed);
            int headerChildren = submission.getChildCount();
            TasksUi.divider(submission);
            if (proof.kind == TaskAction.Kind.OUTSIDE)
                PersonUi.text(submission, getString(R.string.tasks_outside_pending), false);
            else {
                if (!proof.text.isEmpty()) PersonUi.text(submission, proof.text, false);
                List<TaskAttachment> attachments = proof.attachments;
                if (state.allowed && attachments.size() == 1 && inlineAuthorized())
                    embed(submission, attachments.get(0), state.dom);
                else if (state.allowed && attachments.size() > 1)
                    PersonUi.row(submission, R.drawable.ic_nav_tasks,
                            getResources().getQuantityString(R.plurals.tasks_proof_attachment_count,
                                    attachments.size(), attachments.size()), "",
                            () -> { if (model.busy || model.loading || !inlineAuthorized()) return;
                                model.proofAttachments = true; render(); scrollTop(); })
                            .setTag("task_proof_attachments:" + occurrence.id);
            }
            boolean hasProof = submission.getChildCount() > headerChildren + 1;
            if (!hasProof) submission.removeViewAt(headerChildren);
            if (state.canCreate && occurrence.status == TaskEngine.Status.PENDING) {
                TasksUi.divider(submission);
                action(submission, R.string.tasks_accept, "accept:" + occurrence.id,
                        () -> act(occurrence, TaskAction.Kind.ACCEPT), true);
                action(submission, R.string.tasks_deny, "deny:" + occurrence.id,
                        () -> act(occurrence, TaskAction.Kind.DENY), false);
            }
        }
        LinearLayout actions = PersonUi.card(body);
        if (!state.dom && !state.refused.contains(occurrence.task.id)) {
            if (occurrence.status == TaskEngine.Status.ACTIVE) {
                action(actions, R.string.tasks_request, "request:" + occurrence.id,
                        () -> openProof(occurrence), true);
                action(actions, R.string.tasks_outside, "outside:" + occurrence.id,
                        () -> act(occurrence, TaskAction.Kind.OUTSIDE), false);
                PersonUi.text(actions, getString(R.string.tasks_outside_help), false);
            }
            if (canRefuse(state, occurrence)) {
                action(actions, R.string.tasks_refuse_once, "refuse:" + occurrence.id,
                        () -> refuse(occurrence, false), false);
                if (occurrence.task.recurring()) action(actions, R.string.tasks_refuse_series,
                        "refuse_series:" + occurrence.id, () -> refuse(occurrence, true), false);
            }
        }
        if (openForEdit(state, occurrence))
            action(actions, R.string.tasks_edit, "edit_task:" + occurrence.id, () -> openEdit(occurrence), false);
        if (state.dom && occurrence.status != TaskEngine.Status.CANCELLED
                && occurrence.status != TaskEngine.Status.DENIED) {
            if (state.canCancel) action(actions, R.string.tasks_cancel_task, "cancel_task:" + occurrence.id,
                    () -> confirmCancellation(occurrence), false);
            else PersonUi.text(actions, getString(R.string.tasks_cancel_update), false);
        }
        if (actions.getChildCount() == 0) body.removeView(actions);
    }

    private static boolean canRefuse(Snapshot state, TaskEngine.Occurrence occurrence) {
        return state != null && !state.dom && state.allowed && occurrence != null && occurrence.task.allowRefusal
                && occurrence.canEdit(System.currentTimeMillis()) && !state.refused.contains(occurrence.task.id);
    }

    private String refusalAmount(int cost) {
        return getResources().getQuantityString(R.plurals.tasks_refusal_amount, cost, cost);
    }

    private void refuse(TaskEngine.Occurrence occurrence, boolean series) {
        Snapshot state = model.snapshot;
        if (!samePerson() || !model.selected.equals(occurrence.id) || !canRefuse(state, occurrence)) return;
        TaskAction.Kind kind = series ? TaskAction.Kind.REFUSE_SERIES : TaskAction.Kind.REFUSE_ONCE;
        int cost = occurrence.task.pointsRefusalCost;
        if (cost == 0) {
            act(occurrence, kind);
            return;
        }
        for (TaskAttachmentView media : inlineMedia) media.pause();
        String scope = state.scope;
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(series ? R.string.tasks_refuse_series : R.string.tasks_refuse_once)
                .setMessage(series ? R.string.tasks_refuse_paid_series_message : R.string.tasks_refuse_paid_message)
                .setNegativeButton(R.string.tasks_cancel, null)
                .setPositiveButton(getString(R.string.tasks_refuse_for, refusalAmount(cost)), (dialog, which) -> {
                    Snapshot latest = model.snapshot;
                    TaskEngine.Occurrence current = latest == null ? null : latest.find(model.selected);
                    if (!resumed || !samePerson() || !occurrence.id.equals(model.selected)
                            || !canRefuse(latest, current) || !scope.equals(latest.scope)
                            || current.task.pointsRefusalCost != cost) {
                        refresh();
                        return;
                    }
                    act(occurrence, kind);
                }).show();
    }

    private static boolean openForEdit(Snapshot state, TaskEngine.Occurrence occurrence) {
        return state != null && state.canEdit && occurrence != null && occurrence.submission == null
                && occurrence.canEdit(System.currentTimeMillis()) && !state.refused.contains(occurrence.task.id);
    }

    private void openEdit(TaskEngine.Occurrence occurrence) {
        if (!samePerson() || !model.selected.equals(occurrence.id) || !openForEdit(model.snapshot, occurrence)) return;
        model.openForm(EDIT_FORM);
        model.draft.putString("occurrence", occurrence.id);
        model.draft.putString("revision", occurrence.revisionId);
        model.draft.putString("title", occurrence.task.title);
        model.draft.putString("text", occurrence.task.text);
        if (occurrence.task.attachment != null) {
            try {
                ArrayList<String> originalMedia = new ArrayList<>();
                originalMedia.add(occurrence.task.attachment.json().toString());
                model.draft.putStringArrayList("media", originalMedia);
            } catch (org.json.JSONException invalid) {
                closeChangedForm(R.string.tasks_media_unavailable);
                return;
            }
        }
        showForm();
    }

    private boolean currentEdit(Snapshot state, TaskEngine.Occurrence occurrence) {
        return openForEdit(state, occurrence)
                && occurrence.id.equals(model.draft.getString("occurrence"))
                && occurrence.revisionId.equals(model.draft.getString("revision"));
    }

    private void openProof(TaskEngine.Occurrence occurrence) {
        model.openForm(occurrence.id);
        try {
            model.draft.putString("proofTask", occurrence.task.json().toString());
            model.draft.putString("revision", occurrence.revisionId);
        } catch (org.json.JSONException invalid) {
            closeChangedForm(R.string.tasks_changed);
            return;
        }
        showForm();
    }

    private TaskDefinition proofDefinition() {
        String encoded = model.draft.getString("proofTask");
        if (encoded == null || !model.draft.containsKey("revision")) return null;
        try { return TaskDefinition.parse(new JSONObject(encoded)); }
        catch (org.json.JSONException | RuntimeException invalid) { return null; }
    }

    private void showForm() {
        render();
        scrollTop();
        InputFocusPolicy.openActivityForReading(this);
    }

    private void closeChangedForm(int message) {
        model.closeForm();
        model.failure = null;
        model.message = message;
        render();
    }

    private void embed(LinearLayout parent, TaskAttachment attachment, boolean dom) {
        TaskAttachmentView media = new TaskAttachmentView(this, data, repository, attachment,
                model.scope, dom, this::inlineAuthorized, this::refresh);
        inlineMedia.add(media);
        parent.addView(media, new LinearLayout.LayoutParams(-1, -2));
    }

    private void proofAttachments(TaskEngine.Occurrence occurrence) {
        title(R.string.tasks_attachments_title);
        LinearLayout page = PersonUi.card(body);
        page.setTag("task_proof_page:" + occurrence.id);
        PersonUi.text(page, occurrence.task.title, true);
        for (TaskAttachment media : occurrence.submission.attachments) attachment(page, media);
    }

    private void confirmCancellation(TaskEngine.Occurrence occurrence) {
        if (model.busy || !model.dom || !repository.domView()) return;
        for (TaskAttachmentView media : inlineMedia) media.pause();
        boolean[] series = {false};
        androidx.appcompat.app.AlertDialog.Builder dialog = new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.tasks_cancel_task)
                .setNegativeButton(R.string.tasks_keep_task, null)
                .setPositiveButton(R.string.tasks_cancel_task, (window, which) -> {
                    TaskRepository repo = repository;
                    mutate(() -> { repo.cancel(occurrence.task.id, occurrence.date, series[0]); return null; }, true);
                });
        if (occurrence.task.recurring()) dialog.setSingleChoiceItems(
                new String[]{getString(R.string.tasks_cancel_occurrence), getString(R.string.tasks_cancel_series)},
                0, (window, which) -> series[0] = which == 1);
        else dialog.setMessage(getString(R.string.tasks_cancel_confirm, occurrence.task.title));
        dialog.show();
    }

    private boolean inlineAuthorized() {
        try {
            return resumed && samePerson() && model.form.isEmpty() && !model.selected.isEmpty()
                    && model.dom == repository.domView()
                    && model.scope.equals(repository.target().scope) && repository.allowed();
        } catch (RuntimeException denied) { return false; }
    }

    private void closeInlineMedia() {
        for (TaskAttachmentView media : inlineMedia) media.close();
        inlineMedia.clear();
    }

    private void details(LinearLayout card, TaskEngine.Occurrence occurrence) {
        details(card, occurrence, occurrence.task);
    }

    private void details(LinearLayout card, TaskEngine.Occurrence occurrence, TaskDefinition task) {
        int status = occurrence.status == TaskEngine.Status.FORGIVEN
                ? R.string.tasks_forgiven : (occurrence.submission != null
                || occurrence.status == TaskEngine.Status.ACCEPTED
                || occurrence.status == TaskEngine.Status.DENIED) ? 0 : statusLabel(occurrence.status);
        TasksUi.occurrenceHeader(card, occurrence, task, status);
        int reward = model.snapshot.pointsReward(task);
        if (reward > 0 && !occurrence.inHistory()) {
            TextView rewardNote = PersonUi.text(card,
                    getResources().getQuantityString(R.plurals.tasks_points_reward_amount, reward, reward), false);
            rewardNote.setTextColor(getColor(R.color.text_muted));
            rewardNote.setTag("task_points_reward:" + occurrence.id);
        }
    }

    private void completionTime(LinearLayout card, TaskEngine.Occurrence occurrence) {
        if (occurrence.submission == null) return;
        DateTimeFormatter display = TasksUi.shortDateTime(this).withZone(occurrence.task.zone);
        PersonUi.text(card, getString(R.string.tasks_submission_timestamp,
                display.format(java.time.Instant.ofEpochMilli(occurrence.submission.at))), false)
                .setTag("task_completion_time:" + occurrence.id);
    }

    private void author(TaskEngine.Occurrence existing) {
        LinearLayout card = PersonUi.card(body);
        if (existing != null && existing.task.recurring())
            PersonUi.text(card, getString(R.string.tasks_edit_recurring), false);
        EditText title = field(card, R.string.tasks_task_title, "title", TaskDefinition.MAX_TITLE_LENGTH, false);
        EditText instructions = field(card, R.string.tasks_body, "text", 8000, true);
        if (existing != null) {
            authorMedia();
            action(body, R.string.tasks_save_changes, "tasks_save_edit",
                    () -> saveEdit(existing, title, instructions), true);
            action(body, R.string.tasks_cancel, "tasks_cancel", this::closeAuthor, false);
            return;
        }
        card = PersonUi.card(body);
        PersonUi.text(card, getString(R.string.tasks_schedule), true);
        EditText start = field(card, R.string.tasks_start, "start", 16, false);
        ZoneId scheduleZone = null;
        try { scheduleZone = ZoneId.of(model.draft.getString("zone", "")); }
        catch (Exception invalid) { /* A restored incomplete draft cannot be submitted. */ }
        boolean zoneReady = scheduleZone != null && scheduleZone.equals(model.snapshot.zone);
        PersonUi.text(card, zoneReady ? getString(R.string.tasks_timezone, scheduleZone.getId())
                : getString(R.string.tasks_timezone_unavailable), false).setTag("tasks_timezone");
        EditText duration = field(card, R.string.tasks_duration, "duration", 5, false);
        duration.setInputType(InputType.TYPE_CLASS_NUMBER);
        PersonUi.text(card, getString(R.string.tasks_repeat), true);
        PersonUi.text(card, getString(R.string.tasks_repeat_help), false);
        String[] labels = getResources().getStringArray(R.array.tasks_weekdays);
        // Two columns retain full native touch targets at narrow widths and large font scales.
        for (int i = 0; i < 7; i += 2) {
            LinearLayout row = new LinearLayout(this);
            card.addView(row, new LinearLayout.LayoutParams(-1, -2));
            for (int j = i; j < Math.min(7, i + 2); j++) {
                final int day = j + 1;
                CheckBox value = check(row, 0, "tasks_day_" + day, model.draft.getBoolean("day" + day));
                value.setText(labels[j]);
                value.setContentDescription(DayOfWeek.of(day).getDisplayName(java.time.format.TextStyle.FULL,
                        getResources().getConfiguration().getLocales().get(0)));
                value.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                value.setOnCheckedChangeListener((button, checked) -> model.draft.putBoolean("day" + day, checked));
            }
        }
        card = PersonUi.card(body);
        PersonUi.text(card, getString(R.string.tasks_completion), true);
        LinearLayout completionOptions = new LinearLayout(this);
        completionOptions.setOrientation(LinearLayout.HORIZONTAL);
        completionOptions.setBaselineAligned(false);
        card.addView(completionOptions, new LinearLayout.LayoutParams(-1, -2));
        CheckBox refusal = check(completionOptions, R.string.tasks_allow_refusal, "tasks_refusal", model.draft.getBoolean("refusal"));
        refusal.setSingleLine(false);
        refusal.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        CheckBox tribute = check(completionOptions, R.string.tasks_failure_tribute, "tasks_tribute", model.draft.getBoolean("tribute"));
        tribute.setSingleLine(false);
        LinearLayout.LayoutParams tributeCell = new LinearLayout.LayoutParams(0, -2, 1);
        tributeCell.setMarginStart(PersonUi.dp(this, 8));
        tribute.setLayoutParams(tributeCell);
        tribute.setOnCheckedChangeListener((button, checked) -> model.draft.putBoolean("tribute", checked));
        LinearLayout refusalCostField = PersonUi.column(this);
        EditText refusalCost = model.snapshot.canPriceRefusal
                ? field(refusalCostField, R.string.tasks_refusal_cost, "refusal_cost", 7, false) : null;
        if (refusalCost != null) {
            refusalCost.setInputType(InputType.TYPE_CLASS_NUMBER);
            refusalCostField.setVisibility(refusal.isChecked() ? View.VISIBLE : View.GONE);
            card.addView(refusalCostField, new LinearLayout.LayoutParams(-1, -2));
        }
        refusal.setOnCheckedChangeListener((button, checked) -> {
            model.draft.putBoolean("refusal", checked);
            if (refusalCost != null) refusalCostField.setVisibility(checked ? View.VISIBLE : View.GONE);
        });
        EditText reward = model.snapshot.canAwardPoints
                ? field(card, R.string.tasks_points_reward, "pointsReward", 10, false) : null;
        if (reward != null) reward.setInputType(InputType.TYPE_CLASS_NUMBER);
        authorMedia();
        action(body, R.string.tasks_create, "tasks_save", () -> {
            title.setError(null); start.setError(null); duration.setError(null);
            if (title.getText().toString().trim().isEmpty()) { InputFocusPolicy.showError(title, getString(R.string.tasks_title_error)); return; }
            LocalDateTime at;
            ZoneId timezone;
            long minutes;
            try {
                timezone = repository.schedulingZone();
                if (!timezone.getId().equals(model.draft.getString("zone", ""))) throw new IllegalStateException();
            } catch (Exception invalid) {
                model.message = R.string.tasks_timezone_unavailable; refresh(); return;
            }
            try {
                at = LocalDateTime.parse(start.getText().toString().trim(), START);
                if (at.atZone(timezone).toInstant().toEpochMilli() <= System.currentTimeMillis()
                        || at.getYear() < 2000 || at.getYear() > 2100) throw new IllegalArgumentException();
            } catch (Exception invalid) { InputFocusPolicy.showError(start, getString(R.string.tasks_start_error)); return; }
            try {
                minutes = Long.parseLong(duration.getText().toString());
                if (minutes < 1 || minutes > 43200) throw new IllegalArgumentException();
            } catch (Exception invalid) { InputFocusPolicy.showError(duration, getString(R.string.tasks_duration_error)); return; }
            int points = 0;
            if (reward != null) {
                reward.setError(null);
                String amount = reward.getText().toString();
                if (!amount.isEmpty()) try {
                    points = Integer.parseInt(amount);
                    if (points < 1) throw new NumberFormatException();
                } catch (NumberFormatException invalid) {
                    InputFocusPolicy.showError(reward, getString(R.string.tasks_points_reward_error));
                    return;
                }
            }
            int cost = 0;
            if (refusal.isChecked()) {
                String amount = model.draft.getString("refusal_cost", "");
                if (!amount.isEmpty()) {
                    if (refusalCost == null) {
                        model.message = R.string.tasks_refusal_cost_unavailable;
                        render();
                        return;
                    }
                    refusalCost.setError(null);
                    try {
                        cost = Integer.parseInt(amount);
                        if (cost < 0 || cost > TaskDefinition.MAX_POINTS_REFUSAL_COST) throw new NumberFormatException();
                    } catch (NumberFormatException invalid) {
                        InputFocusPolicy.showError(refusalCost, getString(R.string.tasks_refusal_cost_error,
                                TaskDefinition.MAX_POINTS_REFUSAL_COST));
                        return;
                    }
                }
            }
            Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
            for (int day = 1; day <= 7; day++) if (model.draft.getBoolean("day" + day)) days.add(DayOfWeek.of(day));
            List<TaskAttachment> attachments = attachments(model.draft);
            TaskDefinition definition = new TaskDefinition(model.draft.getString("id"), title.getText().toString(),
                    instructions.getText().toString(), at, timezone, minutes * 60_000L, days,
                    refusal.isChecked(), tribute.isChecked(), attachments.isEmpty() ? null : attachments.get(0), points, cost);
            TaskRepository repo = repository;
            mutate(() -> { repo.create(definition); return null; }, true);
        }, true);
        action(body, R.string.tasks_cancel, "tasks_cancel", this::closeAuthor, false);
    }

    private void authorMedia() {
        LinearLayout media = PersonUi.card(body);
        PersonUi.text(media, getString(R.string.tasks_attachment_heading), true);
        mediaEditor(media, 1);
    }

    private void closeAuthor() {
        model.closeForm();
        render();
        scrollTop();
    }

    private void saveEdit(TaskEngine.Occurrence existing, EditText title, EditText instructions) {
        Snapshot state = model.snapshot;
        TaskEngine.Occurrence current = state == null ? null : state.find(model.selected);
        if (!samePerson() || !model.selected.equals(existing.id) || !currentEdit(state, current)) {
            closeChangedForm(R.string.tasks_edit_changed);
            return;
        }
        title.setError(null);
        String newTitle = title.getText().toString().trim();
        if (newTitle.isEmpty()) {
            InputFocusPolicy.showError(title, getString(R.string.tasks_title_error));
            return;
        }
        List<TaskAttachment> media = attachments(model.draft);
        TaskAttachment attachment = media.isEmpty() ? null : media.get(0);
        TaskDefinition original = current.task;
        TaskAttachment previous = original.attachment;
        boolean sameAttachment = attachment == null ? previous == null : previous != null
                && attachment.hash.equals(previous.hash) && attachment.mime.equals(previous.mime)
                && attachment.length == previous.length;
        String text = instructions.getText().toString();
        if (original.title.equals(newTitle) && original.text.equals(text) && sameAttachment) {
            closeAuthor();
            return;
        }
        TaskDefinition replacement = new TaskDefinition(original.id, newTitle, text,
                original.firstStart, original.zone, original.durationMillis, original.weekdays, original.allowRefusal,
                original.failureTribute, attachment, original.pointsReward, original.pointsRefusalCost);
        TaskRepository repo = repository;
        String expectedRevision = model.draft.getString("revision");
        mutate(() -> { repo.edit(existing.id, expectedRevision, replacement); return null; }, true);
    }

    private void proof(TaskEngine.Occurrence occurrence, TaskDefinition observed) {
        details(PersonUi.card(body), occurrence, observed);
        LinearLayout card = PersonUi.card(body);
        PersonUi.text(card, getString(R.string.tasks_submission_heading), true);
        PersonUi.text(card, getString(R.string.tasks_proof_help), false);
        EditText text = field(card, R.string.tasks_proof, "text", 8000, true);
        mediaEditor(card, 5);
        action(card, R.string.tasks_send, "tasks_send", () -> {
            String copy = text.getText().toString();
            List<TaskAttachment> media = attachments(model.draft);
            if (copy.trim().isEmpty() && media.isEmpty()) {
                InputFocusPolicy.showError(text, getString(R.string.tasks_proof_error)); return;
            }
            TaskRepository repo = repository;
            String observedRevision = model.draft.getString("revision");
            mutate(() -> {
                repo.act(occurrence.task.id, occurrence.date, TaskAction.Kind.SUBMIT, copy, media, "", observedRevision);
                return null;
            }, true);
        }, true);
        action(card, R.string.tasks_cancel, "tasks_cancel", () -> { model.closeForm(); render(); }, false);
    }

    private void mediaEditor(LinearLayout card, int maximum) {
        ArrayList<String> media = media(model.draft);
        PersonUi.text(card, getString(R.string.tasks_attachment_count, media.size(), maximum), false);
        for (int i = 0; i < media.size(); i++) {
            TaskAttachment value = parseAttachment(media.get(i));
            PersonUi.text(card, mediaLabel(this, value), false);
            final int index = i;
            TextView remove = PersonUi.action(card, R.string.tasks_cancel, () -> {
                ArrayList<String> next = media(model.draft); next.remove(index);
                model.draft.putStringArrayList("media", next); render();
            }, false);
            remove.setText(getString(R.string.tasks_remove_attachment, i + 1));
            remove.setEnabled(!model.busy);
        }
        if (media.size() < maximum) action(card, R.string.tasks_add_attachment, "tasks_add_media", () -> {
            if (model.picker != null || model.busy) return;
            model.picker = new Picker(model.scope, model.dom, model.form, model.formToken);
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                    .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_MIME_TYPES, MIME_TYPES)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try { documents.launch(intent); }
            catch (RuntimeException unavailable) { model.picker = null; model.message = R.string.tasks_import_error; render(); }
        }, false);
        PersonUi.text(card, getString(R.string.tasks_media_help), false);
    }

    private void attachment(LinearLayout parent, TaskAttachment attachment) {
        LinearLayout row = PersonUi.row(parent, 0, getString(R.string.tasks_attachment, mediaLabel(this, attachment)), "", () -> {
            if (model.busy) return;
            try {
                startActivity(new Intent(this, TaskMediaActivity.class)
                        .putExtra(PersonRoutes.EXTRA_PERSON_ID, person.value())
                        .putExtra(TaskMediaActivity.EXTRA_ATTACHMENT, attachment.json().toString())
                        .putExtra(TaskMediaActivity.EXTRA_SCOPE, model.scope)
                        .putExtra(TaskMediaActivity.EXTRA_DOM, model.dom));
            } catch (Exception invalid) { model.message = R.string.tasks_media_unavailable; render(); }
        });
        row.setTag("task_attachment:" + attachment.hash);
        row.setEnabled(!model.busy && !model.loading);
    }

    private void act(TaskEngine.Occurrence occurrence, TaskAction.Kind kind) {
        TaskRepository repo = repository;
        String submission = (kind == TaskAction.Kind.ACCEPT || kind == TaskAction.Kind.DENY)
                && occurrence.submission != null ? occurrence.submission.id : "";
        mutate(() -> {
            if (kind == TaskAction.Kind.ACCEPT || kind == TaskAction.Kind.DENY)
                repo.act(occurrence.task.id, occurrence.date, kind, "", List.of(), submission);
            else repo.act(occurrence.task.id, occurrence.date, kind, "", List.of(), "", occurrence.revisionId);
            return null;
        }, false);
    }

    private void mutate(Work<Void> work, boolean closeForm) {
        if (model.busy || model.snapshot == null) return;
        UiState state = model;
        model.run(repository, model.scope, model.dom, work, ignored -> {
            if (closeForm) state.closeForm();
        }, false);
    }

    private TextView action(LinearLayout parent, int label, String tag, Runnable click, boolean primary) {
        TextView value = PersonUi.action(parent, label, () -> {
            if (!model.busy && !model.loading && resumed) click.run();
        }, primary);
        value.setTag(tag); value.setEnabled(!model.busy && !model.loading); value.setSaveEnabled(false);
        return value;
    }

    private CheckBox check(LinearLayout parent, int label, String tag, boolean checked) {
        CheckBox value = new CheckBox(this);
        if (label != 0) value.setText(label);
        value.setTextColor(getColor(R.color.text_primary));
        value.setMinHeight(PersonUi.dp(this, 48));
        value.setSaveEnabled(false); value.setTag(tag); value.setChecked(checked); value.setEnabled(!model.busy && !model.loading);
        value.setButtonTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.accent_text)));
        parent.addView(value, new LinearLayout.LayoutParams(-1, -2));
        return value;
    }

    private EditText field(LinearLayout parent, int label, String key, int limit, boolean multiline) {
        TextView caption = PersonUi.text(parent, getString(label), false);
        EditText value = new EditText(this);
        value.setId(View.generateViewId()); caption.setLabelFor(value.getId());
        value.setTag("tasks_" + key); value.setSaveEnabled(false);
        value.setTextColor(getColor(R.color.text_primary));
        value.setTextSize(16);
        value.setBackgroundResource(R.drawable.bg_input);
        int inset = PersonUi.dp(this, 12);
        value.setPadding(inset, inset, inset, inset);
        value.setHintTextColor(getColor(R.color.text_secondary));
        value.setInputType(InputType.TYPE_CLASS_TEXT | (multiline ? InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES : InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        value.setMinHeight(PersonUi.dp(this, 48));
        if (multiline) { value.setMinLines(3); value.setGravity(android.view.Gravity.TOP); }
        value.setFilters(new InputFilter[]{new InputFilter.LengthFilter(limit)});
        value.setText(model.draft.getString(key, ""));
        value.setEnabled(!model.busy && !model.loading);
        Bundle draft = model.draft;
        value.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { draft.putString(key, s.toString()); }
            @Override public void afterTextChanged(Editable s) { }
        });
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.bottomMargin = PersonUi.dp(this, 12);
        parent.addView(value, size);
        return value;
    }

    static String mediaLabel(Context context, TaskAttachment attachment) {
        return context.getString(attachment.mime.startsWith("image/") ? R.string.tasks_image
                : attachment.mime.startsWith("audio/") ? R.string.tasks_audio : R.string.tasks_video);
    }

    private String safeError(Exception failure) {
        // Only fixed domain errors may be displayed; providers can put private URIs in exceptions.
        String message = failure.getMessage();
        if (message != null && Set.of("Task is not accepting completion requests", "Completion request is no longer pending",
                "Task can no longer be refused", "Task has expired", "Task refusal is not enabled", "Task history is full",
                "Task limit reached", "Choose a future start time", "Attachment is not ready", "Tasks are disabled").contains(message))
            return message;
        return getString(failure instanceof SecurityException ? R.string.tasks_changed : R.string.tasks_error);
    }

    private static int statusLabel(TaskEngine.Status status) {
        switch (status) {
            case ACTIVE: return R.string.tasks_active;
            case SCHEDULED: return R.string.tasks_scheduled;
            case PENDING: return R.string.tasks_pending;
            case ACCEPTED: return R.string.tasks_approved;
            case FORGIVEN: return R.string.tasks_forgiven;
            case DENIED: return R.string.tasks_denied;
            case TIMED_OUT: return R.string.tasks_timed_out;
            case SKIPPED: return R.string.tasks_skipped;
            case CANCELLED: return R.string.tasks_cancelled;
            default: return R.string.tasks_refused;
        }
    }

    private static ArrayList<String> media(Bundle draft) {
        ArrayList<String> values = draft.getStringArrayList("media");
        return values == null ? new ArrayList<>() : new ArrayList<>(values);
    }
    private static TaskAttachment parseAttachment(String raw) {
        try { return TaskAttachment.parse(new JSONObject(raw)); }
        catch (Exception invalid) { throw new IllegalArgumentException("Invalid task attachment"); }
    }
    private static List<TaskAttachment> attachments(Bundle draft) {
        List<TaskAttachment> result = new ArrayList<>();
        for (String raw : media(draft)) result.add(parseAttachment(raw));
        return result;
    }

    private interface Work<T> { T call() throws Exception; }
    private interface Result<T> { void accept(T value); }

    private static void verify(TaskRepository repo, String scope, boolean dom) {
        if (!scope.equals(repo.target().scope) || dom != repo.isDom()) throw new SecurityException("Task target changed");
    }

    private static final class Snapshot {
        String scope, name;
        ZoneId zone;
        boolean valid = true, dom, allowed, chosen, canCreate, canEdit, canOptOut, supported, canCancel, canAwardPoints, internal;
        boolean canPriceRefusal;
        List<TaskEngine.Occurrence> rows = List.of();
        final Map<String, TaskEngine.Occurrence> historyDisplay = new HashMap<>();
        Map<String, Integer> pointsRewards = Map.of();
        final Set<String> refused = new HashSet<>();
        List<Object> contentSignature, contextSignature;
        final java.util.Map<String, List<Object>> rowSignatures = new java.util.HashMap<>();
        int pointsReward(TaskDefinition task) {
            return dom || internal ? task.pointsReward : pointsRewards.getOrDefault(task.id, 0);
        }

        TaskEngine.Occurrence find(String id) {
            for (TaskEngine.Occurrence row : rows) if (row.id.equals(id)) return row;
            return null;
        }
        TaskEngine.Occurrence displayOccurrence(TaskEngine.Occurrence row) {
            return historyDisplay.getOrDefault(row.id, row);
        }
        static Snapshot read(TaskRepository repo, Context app, TasksMainTarget mainTarget) throws Exception {
            if (mainTarget != null) mainTarget.requireCurrent(app);
            Snapshot value = new Snapshot();
            TaskRepository.Target target = repo.target();
            value.scope = target.scope; value.dom = repo.isDom(); value.allowed = repo.allowed(); value.internal = repo.internal();
            if (value.dom) value.name = repo.name();
            value.chosen = repo.internal() || SubFeaturePolicy.chosen(app, "tasks");
            value.canOptOut = repo.person.isLocal() && !value.dom && !DeviceRolePreferences.isDomWorkspace(app);
            value.supported = repo.supported();
            if (value.allowed && value.supported && !value.dom && target.peer != null
                    && target.peer.localRole == RemoteProtocol.Role.SUB) {
                try { value.pointsRewards = PointsRepository.taskRewards(app, target.peer); }
                catch (RuntimeException unavailable) {
                    // A missing shop projection must never hide an already available task.
                }
            }
            value.canCancel = value.dom && repo.cancellationSupported();
            value.canAwardPoints = value.dom && repo.pointsRewardsSupported();
            value.canCreate = value.supported && value.allowed && value.dom
                    && (!repo.person.isLocal() || PersonRoutes.canEditLocal(app, repo.person));
            value.canEdit = value.canCreate && repo.editsSupported();
            value.canPriceRefusal = value.canCreate && repo.refusalCostsSupported();
            try { value.zone = repo.schedulingZone(); }
            catch (IllegalStateException unavailable) { value.zone = null; }
            long now = System.currentTimeMillis();
            TaskEngine engine = repo.sweptEngine(now);
            value.rows = TaskRepository.occurrences(engine, now);
            for (TaskDefinition definition : engine.definitions()) if (engine.seriesRefused(definition.id)) value.refused.add(definition.id);
            List<Object> content = new ArrayList<>(java.util.Arrays.asList(value.scope, value.name, value.zone,
                    value.valid, value.dom, value.allowed, value.chosen, value.canCreate, value.canEdit, value.canOptOut,
                    value.supported, value.canCancel, value.canAwardPoints, value.canPriceRefusal, new java.util.TreeSet<>(value.refused)));
            value.contextSignature = new ArrayList<>(content);
            for (TaskEngine.Occurrence row : value.rows) {
                TaskEngine.Occurrence displayed = engine.historyOccurrence(row);
                if (displayed != row) value.historyDisplay.put(row.id, displayed);
                List<Object> fields = java.util.Arrays.asList(row.id, row.revisionId, row.status, row.historyEnteredAt,
                        displayed.status, displayed.outcomeAt, row.task.json().toString(), value.pointsReward(row.task),
                        displayed.submission == null ? null : displayed.submission.json().toString(),
                        displayed.review == null ? null : displayed.review.json().toString());
                value.rowSignatures.put(row.id, fields);
                content.add(fields);
            }
            value.contentSignature = content;
            verify(repo, value.scope, value.dom);
            if (mainTarget != null) mainTarget.requireCurrent(app);
            return value;
        }
    }

    private static final class Picker {
        final String scope, form, token;
        final boolean dom;
        Picker(String scope, boolean dom, String form, String token) {
            this.scope = scope; this.dom = dom; this.form = form; this.token = token;
        }
        boolean matches(UiState state) {
            return scope.equals(state.scope) && dom == state.dom && form.equals(state.form) && token.equals(state.formToken);
        }
    }

    /** Retains accepted writes and drafts across rotation; worker closures only hold app data. */
    public static final class UiState extends ViewModel {
        private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "subhub-task-ui"));
        private final Handler main = new Handler(Looper.getMainLooper());
        private volatile boolean closed;
        private Runnable changed;
        private Snapshot snapshot;
        private Exception failure;
        private String person, scope = "", form = "", formToken = "", selected = "";
        private boolean dom, busy, historyPage, loading, proofAttachments;
        private int message;
        private long readSequence;
        private Bundle draft = new Bundle();
        private Picker picker;
        private Context app;
        private TasksMainTarget mainTarget;

        public UiState() { }
        private void notifyUi() { if (!closed && changed != null) changed.run(); }
        private void openForm(String value) {
            form = value; formToken = UUID.randomUUID().toString(); draft = new Bundle();
            failure = null; message = 0;
        }
        private void closeForm() { form = ""; formToken = ""; draft = new Bundle(); picker = null; proofAttachments = false; }
        private void bind(Snapshot next) {
            if (!scope.equals(next.scope) || dom != next.dom) {
                if (!form.isEmpty()) message = R.string.tasks_changed;
                closeForm();
                selected = "";
                historyPage = false;
            }
            scope = next.scope; dom = next.dom; snapshot = next;
            if ("create".equals(form) && next.zone != null) draft.putString("zone", next.zone.getId());
        }
        private void refresh(TaskRepository repo) {
            // The repository stores only the application context.
            if (app == null) throw new IllegalStateException("Missing task context");
            long sequence = ++readSequence;
            loading = true;
            failure = null;
            message = 0;
            Context context = app;
            worker.execute(() -> {
                Snapshot next = null; Exception error = null;
                try { next = Snapshot.read(repo, context, mainTarget); } catch (Exception problem) { error = problem; }
                Snapshot result = next; Exception problem = error;
                main.post(() -> {
                    if (closed || sequence != readSequence) return;
                    loading = false;
                    if (problem == null) bind(result);
                    else { snapshot = new Snapshot(); snapshot.valid = false; snapshot.dom = repo.domView(); failure = problem; closeForm(); }
                    notifyUi();
                });
            });
        }
        private <T> void run(TaskRepository repo, String expectedScope, boolean expectedDom,
                Work<T> work, Result<T> success, boolean importing) {
            if (busy) return;
            busy = true; failure = null; message = 0;
            ++readSequence;
            Context context = app;
            notifyUi();
            worker.execute(() -> {
                T value = null; Snapshot next = null; Exception error = null;
                try {
                    if (mainTarget != null) mainTarget.requireCurrent(context);
                    verify(repo, expectedScope, expectedDom);
                    value = work.call();
                    verify(repo, expectedScope, expectedDom);
                } catch (Exception problem) { error = problem; }
                try { next = Snapshot.read(repo, context, mainTarget); }
                catch (Exception problem) { if (error == null) error = problem; }
                T result = value; Snapshot refreshed = next; Exception problem = error;
                main.post(() -> {
                    if (closed) return;
                    busy = false; loading = false;
                    if (refreshed != null) bind(refreshed);
                    else { snapshot = new Snapshot(); snapshot.valid = false; snapshot.dom = repo.domView(); closeForm(); }
                    if (problem == null) success.accept(result);
                    else if (importing && !(problem instanceof SecurityException)) message = R.string.tasks_import_error;
                    else failure = problem;
                    notifyUi();
                });
            });
        }
        private void restore(String target, Bundle state) {
            person = target;
            if (state == null || !target.equals(state.getString("tasks.person"))) return;
            scope = state.getString("tasks.scope", ""); dom = state.getBoolean("tasks.dom");
            form = state.getString("tasks.form", ""); formToken = state.getString("tasks.token", "");
            historyPage = state.getBoolean("tasks.history_page");
            selected = state.getString("tasks.selected", "");
            proofAttachments = state.getBoolean("tasks.proofAttachments");
            Bundle saved = state.getBundle("tasks.draft"); if (saved != null) draft = saved;
            if (state.getBoolean("tasks.picker")) picker = new Picker(scope, dom, form, formToken);
        }
        private void save(Bundle state) {
            state.putString("tasks.person", person); state.putString("tasks.scope", scope); state.putBoolean("tasks.dom", dom);
            state.putString("tasks.form", form); state.putString("tasks.token", formToken); state.putBundle("tasks.draft", draft);
            state.putBoolean("tasks.history_page", historyPage); state.putBoolean("tasks.picker", picker != null);
            state.putString("tasks.selected", selected);
            state.putBoolean("tasks.proofAttachments", proofAttachments);
        }
        @Override protected void onCleared() {
            closed = true; changed = null; worker.shutdown(); main.removeCallbacksAndMessages(null);
        }
    }
}
