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
import android.widget.ImageButton;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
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
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Comparator<TaskEngine.Occurrence> CATEGORY_ORDER = Comparator
            .comparing((TaskEngine.Occurrence row) -> row.task.start(row.date)).thenComparing(row -> row.id);
    private static final Comparator<TaskEngine.Occurrence> OPEN_ORDER = Comparator
            .comparing((TaskEngine.Occurrence row) -> row.task.end(row.date), Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(CATEGORY_ORDER);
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
    private TasksUi.ScheduleFooter scheduleFooter;
    private final List<TaskAttachmentView> inlineMedia = new ArrayList<>();
    private List<Object> renderedState, renderedLocation;
    private boolean renderedLoading, renderedTaskContent;
    private final Map<String, TaskRow> taskRows = new java.util.HashMap<>();
    private final Set<String> shownRows = new HashSet<>();
    private final Handler clock = new Handler(Looper.getMainLooper());
    private static final long REFRESH_INTERVAL_MS = 30_000;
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
            if (!model.busy) {
                if (model.form.isEmpty()) refresh();
                else if (model.snapshot != null && isProofForm()) {
                    ProofDraft current = proofDraft(model.snapshot);
                    if (current == null || current.late != renderedProofLate || current.closed != renderedProofClosed) render();
                }
            }
            scheduleTick();
        }
    };
    private boolean renderedProofLate, renderedProofClosed;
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
            scheduleTick();
            if (taskDataDirty && !model.loading && !model.busy) {
                taskDataDirty = false;
                refresh();
            }
        };
        if (isPrimaryDomTab()) rosterObservation = com.subhub.app.remote.RemoteUi.observePresence(() -> {
            if (resumed && !isFinishing() && !model.busy) refresh();
        });
        super.onResume();
        if (model != null) { scheduleTick(); clock.post(checkRouteAuthority); }
    }

    private boolean isProofForm() {
        return !model.form.isEmpty() && !"create".equals(model.form) && !EDIT_FORM.equals(model.form);
    }

    private void scheduleTick() {
        clock.removeCallbacks(tick);
        if (!resumed || model == null) return;
        long now = System.currentTimeMillis();
        long delay = REFRESH_INTERVAL_MS;
        Snapshot state = model.snapshot;
        if (state != null) {
            long boundary = state.nextPresentationAt;
            if (isProofForm()) {
                ProofDraft draft = proofDraft(state);
                if (draft != null) boundary = Snapshot.nextTaskTransition(draft.task, draft.date, now);
            }
            if (boundary > now) delay = Math.min(delay, boundary - now);
        }
        clock.postDelayed(tick, delay);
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
        closeScheduleFooter();
        closeInlineMedia();
        renderedState = null; renderedLocation = null;
        taskRows.clear(); shownRows.clear();
        if (body != null) body.removeAllViews();
        super.onPause();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        boolean tab = intent.hasExtra(SubHubNavigation.EXTRA_SECTION_HOME);
        boolean requestedPrimary = !intent.hasExtra(PersonRoutes.EXTRA_PERSON_ID);
        if (requestedPrimary)
            intent.putExtra(PersonRoutes.EXTRA_PERSON_ID, PersonId.LOCAL.value());
        PersonId requested;
        TasksMainTarget requestedMainTarget;
        try {
            requested = PersonRoutes.requireId(intent);
            requestedMainTarget = TasksMainTarget.read(intent);
        } catch (IllegalArgumentException invalid) { finish(); return; }
        if (!requested.equals(person) || !java.util.Objects.equals(mainTarget, requestedMainTarget)) {
            if (!tab || model.form.isEmpty()) finish();
            if (requestedPrimary) intent.removeExtra(PersonRoutes.EXTRA_PERSON_ID);
            startActivity(new Intent(intent).setFlags(0));
            return;
        }
        primary = requestedPrimary;
        setIntent(intent);
        if (com.subhub.app.people.DummySubPreview.isRequested(intent)
                && !com.subhub.app.people.DummySubPreview.isAllowed(this)) { finish(); return; }
        if (!tab || model.form.isEmpty()) showSectionHome();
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
        model.selectedDay = "";
        model.selected = "";
        model.proofAttachments = false;
        model.historyPage = false;
        render();
        scrollTop();
        if (isPrimaryDomTab()) refresh();
    }

    @Override public boolean hasSectionDraft() { return model != null && !model.form.isEmpty(); }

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
                primary, model.form, model.selected, model.selectedDay, model.proofAttachments, model.historyPage);
        List<Object> signature = new ArrayList<>(location);
        java.util.Collections.addAll(signature, model.busy, model.message,
                state == null ? null : model.selected.isEmpty() ? state.contentSignature
                        : java.util.Arrays.asList(state.contextSignature, state.rowSignatures.get(model.selected)));
        if (model.form.isEmpty() && model.failure == null && signature.equals(renderedState)
                && body.getChildCount() > 0 && inlineMedia.stream().noneMatch(TaskAttachmentView::isClosed)
                && (inlineMedia.isEmpty() || inlineAuthorized()) && (!renderedLoading || model.loading)) {
            View card = body.findViewWithTag("tasks_history_preview");
            if (card != null) setHistoryEnabled(card);
            setCreateEnabled();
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
        if (scheduleFooter != null && !isScheduleAuthor(state)) closeScheduleFooter();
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
        boolean settingsAvailable = !repository.internal() || allowsPrimaryDemoNavigation();
        findViewById(R.id.primary_header_settings).setVisibility(settingsAvailable ? View.VISIBLE : View.GONE);
        // Fit after all controls are set: the role badge and icon depend on this page's state.
        title("create".equals(model.form) ? R.string.tasks_new
                : EDIT_FORM.equals(model.form) ? !model.draft.getBoolean("schedule_edit") ? R.string.tasks_edit
                        : model.draft.getBoolean("recurring") ? R.string.tasks_edit_routine : R.string.tasks_edit_one_time
                : !model.form.isEmpty() ? R.string.tasks_request
                : model.historyPage && model.selected.isEmpty() ? R.string.tasks_history : R.string.tasks_title);
        if (repository.internal() && internalSubView)
            ((TextView) findViewById(R.id.header_role_badge)).setText(R.string.role_sub);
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
        if (state.dom && !EDIT_FORM.equals(model.form)
                && (!model.form.isEmpty() || !model.selected.isEmpty() || model.historyPage))
            PersonUi.text(body, state.name, true).setTag("tasks_target");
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
                if (model.draft.getBoolean("schedule_edit") && currentScheduleEdit(state)) author(occurrence);
                else if (!model.draft.getBoolean("schedule_edit") && currentEdit(state, occurrence)) author(occurrence);
                else closeChangedForm(R.string.tasks_edit_changed);
            } else {
                ProofDraft observed = proofDraft(state);
                if (observed != null) { proof(observed); scheduleTick(); }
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
        renderTaskLists(state, taskLists(state));
    }

    private boolean isScheduleAuthor(Snapshot state) {
        if (state == null || !state.valid || !state.allowed) return false;
        return "create".equals(model.form) && state.canCreate
                || EDIT_FORM.equals(model.form) && model.draft.getBoolean("schedule_edit") && currentScheduleEdit(state);
    }

    private void closeScheduleFooter() {
        if (scheduleFooter == null) return;
        scheduleFooter.close();
        scheduleFooter = null;
    }

    private record TaskLists(List<TaskEngine.Occurrence> active, List<TaskEngine.Occurrence> pending,
            List<TaskEngine.Occurrence> scheduled, List<TaskEngine.Occurrence> history, int completed) { }

    private static TaskLists taskLists(Snapshot state) {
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
        return new TaskLists(active, pending, scheduled, historyRows, completed.size());
    }

    private void renderTaskLists(Snapshot state, TaskLists lists) {
        boolean canStart = state.canCreate && state.allowed && state.zone != null;
        if (state.dom) authorToolbar(state, canStart);
        if (state.canCreate && state.allowed && state.zone == null) {
            PersonUi.text(body, getString(R.string.tasks_timezone_unavailable), false);
        }

        LocalDate selected = state.selectedDate(model.selectedDay);
        List<TaskEngine.Occurrence> oneTime = new ArrayList<>();
        for (TaskEngine.Occurrence row : state.rows) {
            if (row.task.recurring() || state.dom && row.status == TaskEngine.Status.PENDING) continue;
            boolean dated = !state.dom && datedLateRow(state, row);
            if (!state.dom && (dated || !selected.equals(state.today)) && !row.date.equals(selected)) continue;
            if (!row.inHistory() || (dated ? categoryOutcome(state.displayOccurrence(row)) : state.retainOutcomeInWeek(row)))
                oneTime.add(row);
        }
        oneTime.sort(CATEGORY_ORDER);
        Set<String> visibleCategoryHistory = new HashSet<>();
        if (state.dom) {
            reviewQueue(state, lists.pending());
            recurringAuthorRows(state, lists, visibleCategoryHistory);
        } else recurringSubRows(state, selected, visibleCategoryHistory);

        LinearLayout group = categoryBubble("one_time");
        OverviewUi.HomeHeader heading = OverviewUi.homeHeader(group, R.string.tasks_one_time);
        if (canStart) heading.action(R.string.tasks_new_one_time, () -> openCreate(false)).setTag("tasks_create_one_time");
        if (oneTime.isEmpty()) {
            PersonUi.text(group, getString(R.string.tasks_no_one_time), false).setTag("tasks_one_time_empty");
        } else {
            appendTaskRows(group, state, oneTime, RowStyle.SECTION);
            addVisibleCategoryHistory(oneTime, visibleCategoryHistory);
        }
        if (!state.dom && selected.equals(state.today)) {
            Set<String> shown = new HashSet<>();
            for (TaskEngine.Occurrence row : state.weekRows.getOrDefault(state.today, List.of())) shown.add(row.task.id);
            for (TaskEngine.Occurrence row : lists.active()) shown.add(row.task.id);
            for (TaskEngine.Occurrence row : lists.pending()) shown.add(row.task.id);
            List<TaskEngine.Occurrence> more = new ArrayList<>();
            for (Series series : state.series.values()) if (series.schedule.definition().recurring()
                    && series.next != null && series.next.status == TaskEngine.Status.SCHEDULED
                    && shown.add(series.next.task.id)) more.add(series.next);
            section(state, "upcoming", R.string.tasks_upcoming, more);
        }

        historyPreview(state, lists.history(), visibleCategoryHistory, selected);
        SummaryCounterCard.addWrapping(body, "tasks_counts",
                new SummaryCounterCard.Counter(Integer.toString(lists.scheduled().size()), R.string.tasks_scheduled),
                new SummaryCounterCard.Counter(Integer.toString(lists.active().size()), R.string.tasks_active),
                new SummaryCounterCard.Counter(Integer.toString(lists.pending().size()), R.string.tasks_pending),
                new SummaryCounterCard.Counter(Integer.toString(lists.completed()), R.string.tasks_completed))
                .setTag("tasks_summary");
        setCreateEnabled();
    }

    private void setCreateEnabled() {
        boolean enabled = !model.busy && !model.loading;
        View create = body.findViewWithTag("tasks_create");
        if (create != null) create.setEnabled(enabled);
        View createOneTime = body.findViewWithTag("tasks_create_one_time");
        if (createOneTime != null) createOneTime.setEnabled(enabled);
    }

    private LinearLayout categoryBubble(String key) {
        LinearLayout group = PersonUi.card(body);
        group.setTag("tasks_group:" + key);
        return group;
    }

    private static void addVisibleCategoryHistory(List<TaskEngine.Occurrence> rows, Set<String> visible) {
        for (TaskEngine.Occurrence row : rows) if (row.inHistory()) visible.add(row.id);
    }

    private void openHistory() {
        if (model.busy || model.loading || !resumed || !samePerson()) return;
        model.historyPage = true;
        render();
        scrollTop();
    }

    private void authorToolbar(Snapshot state, boolean canStart) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(-1, -2);
        placement.bottomMargin = PersonUi.dp(this, 10);
        body.addView(row, placement);
        TextView avatar = OverviewUi.text(this, state.name.isEmpty() ? ""
                : state.name.substring(0, state.name.offsetByCodePoints(0, 1)), 18, true);
        avatar.setGravity(android.view.Gravity.CENTER);
        avatar.setBackgroundResource(R.drawable.bg_tasks_avatar);
        avatar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int diameter = PersonUi.dp(this, 44);
        LinearLayout.LayoutParams avatarSize = new LinearLayout.LayoutParams(diameter, diameter);
        avatarSize.setMarginEnd(PersonUi.dp(this, 10));
        row.addView(avatar, avatarSize);
        LinearLayout identity = PersonUi.column(this);
        row.addView(identity, new LinearLayout.LayoutParams(0, -2, 1));
        TextView name = OverviewUi.text(this, state.name, 18, true);
        name.setMaxLines(2);
        name.setTag("tasks_target");
        identity.addView(name, new LinearLayout.LayoutParams(-1, -2));
        identity.addView(OverviewUi.text(this, getString(R.string.role_sub), 12, false));
        if (!canStart) return;
        TextView create = action(row, R.string.tasks_new, "tasks_create", () -> openCreate(true), true);
        LinearLayout.LayoutParams size = (LinearLayout.LayoutParams) create.getLayoutParams();
        size.width = -2;
        size.setMarginStart(PersonUi.dp(this, 8));
        size.topMargin = size.bottomMargin = 0;
        create.setLayoutParams(size);
        TasksUi.prominentAction(create);
    }

    private void reviewQueue(Snapshot state, List<TaskEngine.Occurrence> pending) {
        if (pending.isEmpty()) return;
        LinearLayout group = UiIdentity.addCard(body, this, R.drawable.bg_tasks_raised);
        group.setTag("tasks_group:pending");
        OverviewUi.homeHeader(group, getResources().getQuantityString(R.plurals.tasks_review_count,
                pending.size(), pending.size()));
        List<TaskEngine.Occurrence> ordered = new ArrayList<>(pending);
        ordered.sort(CATEGORY_ORDER);
        appendTaskRows(group, state, ordered, RowStyle.REVIEW);
    }

    private void openOccurrence(TaskEngine.Occurrence occurrence) {
        if (model.busy || model.loading || !resumed || !samePerson()) return;
        Snapshot latest = model.snapshot;
        if (latest == null || latest.find(occurrence.id) == null) return;
        model.selected = occurrence.id;
        model.proofAttachments = false;
        render();
        scrollTop();
    }

    private void recurringAuthorRows(Snapshot state, TaskLists lists,
            Set<String> visibleCategoryHistory) {
        List<TaskEngine.Occurrence> entries = new ArrayList<>();
        Map<String, Series> editTargets = new HashMap<>();
        for (Series series : state.series.values()) {
            TaskDefinition task = series.schedule.definition();
            if (!task.recurring()) continue;
            TaskEngine.Occurrence settled = state.settledToday.get(task.id);
            TaskEngine.Occurrence target = series.current != null ? series.current
                    : series.pending != null ? series.pending : settled != null ? settled : series.next;
            if (target == null) continue;
            entries.add(target);
            editTargets.put(target.id, series);
        }
        for (TaskEngine.Occurrence row : lists.active()) {
            if (row.task.recurring() && !row.task.hasDeadline() && !editTargets.containsKey(row.id)) entries.add(row);
        }
        for (TaskEngine.Occurrence row : lists.history()) {
            if (row.task.recurring() && !editTargets.containsKey(row.id) && state.retainOutcomeInWeek(row)) entries.add(row);
        }
        if (entries.isEmpty()) return;
        entries.sort(CATEGORY_ORDER);
        Set<String> routines = new HashSet<>();
        for (TaskEngine.Occurrence row : entries) routines.add(row.task.id);
        int size = routines.size();
        String count = getResources().getQuantityString(R.plurals.tasks_routine_count, size, size);
        LinearLayout group = categoryBubble("recurring");
        OverviewUi.homeHeader(group, R.string.tasks_recurring).detail(count);
        for (TaskEngine.Occurrence row : entries) {
            Series series = editTargets.get(row.id);
            if (series == null) {
                appendTaskRows(group, state, List.of(row), RowStyle.SECTION);
            } else {
                if (group.getChildCount() > 1) OverviewUi.divider(group);
                recurringAuthorRow(group, state, series, row);
            }
        }
        addVisibleCategoryHistory(entries, visibleCategoryHistory);
    }

    private void recurringAuthorRow(LinearLayout group, Snapshot state, Series series, TaskEngine.Occurrence target) {
        TaskEngine.Occurrence display = state.displayOccurrence(target);
        TaskDefinition future = series.schedule.definition();
        TaskDefinition terms = display.inHistory() ? display.task : future;
        LocalDate applicable = series.schedule.effectiveDate();
        LocalDate from = applicable != null && applicable.isAfter(state.today) ? applicable : state.today;
        LocalDate previewDay = display.inHistory() ? display.date : future.nextDate(from);
        if (previewDay == null) previewDay = target.date;
        DateTimeFormatter time = TasksUi.shortTime(this);
        // Use an actual scheduled instance so an overnight or DST-shifted window keeps its elapsed deadline.
        java.time.ZonedDateTime start = terms.start(previewDay).atZone(terms.zone);
        String window;
        if (terms.hasDeadline()) {
            java.time.ZonedDateTime end = terms.end(previewDay).atZone(terms.zone);
            window = getString(R.string.tasks_window, time.format(start), start.toLocalDate().equals(end.toLocalDate())
                    ? time.format(end) : TasksUi.shortDateTime(this).format(end));
        } else {
            window = getString(R.string.tasks_starts_no_deadline, time.format(start));
        }
        String days = terms.weekdays.size() == 7 ? getString(R.string.tasks_every_day)
                : TasksUi.scheduleDays(this, terms.weekdays);
        String line = target.status == TaskEngine.Status.ACTIVE && !target.task.hasDeadline() && !target.date.equals(state.today)
                ? activeNoDeadline(state, target) : getString(R.string.tasks_window_with_days, days, window);
        boolean complete = display.completed();
        int reward = display.inHistory() || displaysLate(state, display)
                ? displayReward(state, display) : state.pointsReward(future, series.schedule.revisionId());
        LinearLayout card = PersonUi.column(this);
        card.setTag("tasks_routine:" + future.id);
        group.addView(card, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(PersonUi.dp(this, 48));
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
        TasksUi.tile(row, complete ? R.drawable.ic_selection_check : R.drawable.ic_tasks_repeat, complete);
        LinearLayout copy = PersonUi.column(this);
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        TasksUi.titleWithReward(copy, target.id, terms.title, reward > 0 ? shortReward(reward) : null, 16);
        TasksUi.cardTiming(copy, target.id, null, line, false, false);
        UiIdentity.bindClick(row, () -> openOccurrence(target));
        row.setTag(target.status == TaskEngine.Status.PENDING ? "task_series_open:" + future.id
                : "task_open:" + target.id);
        if (state.canRevise && series.next != null) {
            ImageButton edit = TasksUi.iconButton(this, R.drawable.ic_journal_edit,
                    getString(R.string.tasks_edit_named, future.title), () -> openScheduleEdit(series, target));
            edit.setTag("task_edit_routine:" + future.id);
            row.addView(edit);
        } else {
            UiIdentity.addActionChevron(row);
        }
        TasksUi.divider(card);
        LinearLayout footer = new LinearLayout(this);
        var config = getResources().getConfiguration();
        boolean stacked = config.screenWidthDp < 360 || config.fontScale >= 1.3f;
        footer.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        footer.setGravity(android.view.Gravity.CENTER_VERTICAL);
        card.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout daysRow = PersonUi.column(this);
        LinearLayout.LayoutParams daysSize = new LinearLayout.LayoutParams(stacked ? -1 : 0, -2, stacked ? 0 : 1);
        if (!stacked) daysSize.setMarginEnd(PersonUi.dp(this, 10));
        footer.addView(daysRow, daysSize);
        TasksUi.weekdays(daysRow, terms.weekdays, state.today.getDayOfWeek());
        statePills(footer, state, display, target.id);
    }

    private void statePills(LinearLayout footer, Snapshot state, TaskEngine.Occurrence row, String id) {
        DateTimeFormatter when = TasksUi.shortTime(this).withZone(row.task.zone);
        String text = row.lateSubmissionOpen(state.now) ? null
                : row.completed() && !row.lateSubmission() ? getString(R.string.tasks_done) : switch (row.status) {
            case ACTIVE -> row.task.hasDeadline() ? getString(R.string.tasks_open_until, when.format(row.task.end(row.date)))
                    : getString(R.string.tasks_no_deadline);
            case PENDING -> getString(R.string.tasks_awaiting_review);
            default -> getString(statusLabel(row.status));
        };
        // The footer is horizontal at regular widths and stacks weekdays above these pills at large scales.
        LinearLayout metadata = new LinearLayout(this);
        footer.addView(metadata, new LinearLayout.LayoutParams(-2, -2));
        TasksUi.statusPills(metadata, id, text, "tasks_routine_status:" + row.task.id,
                displaysLate(state, row), row.completed());
    }

    private void recurringSubRows(Snapshot state, LocalDate selected, Set<String> visibleCategoryHistory) {
        boolean today = selected.equals(state.today);
        var locale = getResources().getConfiguration().getLocales().get(0);
        String date = DateTimeFormatter.ofPattern(today ? "EEE d MMM" : "d MMM", locale).format(selected);
        String label = today ? getString(R.string.tasks_today) : DateTimeFormatter.ofPattern("EEEE", locale).format(selected);
        TasksUi.week(body, label, date, state.selectedWeek(selected), selected, state.today, state.earliestWeek,
                state.weekProgress, day -> {
            if (model.busy || !samePerson()) return;
            model.selectedDay = day.toString();
            render();
            scrollTop();
        });
        List<TaskEngine.Occurrence> entries = new ArrayList<>(state.weekRows.getOrDefault(selected, List.of()));
        entries.removeIf(row -> row.inHistory() && !categoryOutcome(state.displayOccurrence(row)));
        entries.sort(CATEGORY_ORDER);
        LinearLayout group = categoryBubble("recurring");
        OverviewUi.homeHeader(group, R.string.tasks_recurring);
        if (entries.isEmpty()) {
            PersonUi.text(group, getString(R.string.tasks_no_recurring_day), false);
            return;
        }
        if (entries.get(0).status == TaskEngine.Status.ACTIVE && !entries.get(0).lateSubmissionOpen(state.now))
            featuredTask(group, state, entries.remove(0));
        appendTaskRows(group, state, entries, RowStyle.SECTION);
        addVisibleCategoryHistory(entries, visibleCategoryHistory);
    }

    private void featuredTask(LinearLayout group, Snapshot state, TaskEngine.Occurrence occurrence) {
        LinearLayout lead = PersonUi.column(this);
        lead.setTag("task:" + occurrence.id);
        lead.setPadding(0, PersonUi.dp(this, 10), 0, 0);
        group.addView(lead, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout header = new LinearLayout(this);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.START);
        header.setTag("task_featured:" + occurrence.id);
        lead.addView(header, new LinearLayout.LayoutParams(-1, -2));
        TasksUi.tile(header, R.drawable.ic_tasks_repeat, false);
        int reward = displayReward(state, occurrence);
        TasksUi.titleWithReward(header, occurrence.id, occurrence.task.title, reward > 0 ? shortReward(reward) : null, 22);
        String timing;
        if (occurrence.task.hasDeadline()) {
            java.time.ZonedDateTime end = occurrence.task.end(occurrence.date).atZone(occurrence.task.zone);
            DateTimeFormatter dueTime = end.toLocalDate().equals(occurrence.date)
                    ? TasksUi.shortTime(this) : TasksUi.shortDateTime(this);
            timing = getString(R.string.tasks_due, dueTime.format(end));
        } else {
            timing = activeNoDeadline(state, occurrence);
        }
        TasksUi.cardTiming(lead, occurrence.id, getString(R.string.tasks_active), timing, false, false);
        TextView open = action(lead, R.string.tasks_open_task, "task_open:" + occurrence.id,
                () -> openOccurrence(occurrence), true);
        TasksUi.prominentAction(open);
    }

    private int displayReward(Snapshot state, TaskEngine.Occurrence occurrence) {
        return displaysLate(state, occurrence) || occurrence.inHistory() && occurrence.status != TaskEngine.Status.ACCEPTED ? 0
                : state.pointsReward(occurrence.task, occurrence.revisionId);
    }

    private static boolean displaysLate(Snapshot state, TaskEngine.Occurrence occurrence) {
        return occurrence.lateSubmission() || occurrence.lateSubmissionOpen(state.now);
    }

    private static boolean datedLateRow(Snapshot state, TaskEngine.Occurrence row) {
        return row.task.allowLateSubmission && row.task.hasDeadline()
                && (row.submission != null || row.inHistory() || row.lateSubmissionOpen(state.now));
    }

    private static boolean categoryOutcome(TaskEngine.Occurrence row) {
        return row.completed() || row.failed() || row.status == TaskEngine.Status.CANCELLED;
    }

    private String activeNoDeadline(Snapshot state, TaskEngine.Occurrence occurrence) {
        if (occurrence.date.equals(state.today)) return getString(R.string.tasks_no_deadline);
        TaskDefinition task = occurrence.task;
        String start = TasksUi.shortDateTime(this).withZone(task.zone).format(task.start(occurrence.date));
        return getString(R.string.tasks_started_no_deadline, start);
    }

    private String shortReward(int reward) {
        return getResources().getQuantityString(R.plurals.tasks_points_short, reward, reward);
    }

    private void section(Snapshot state, String key, int heading, List<TaskEngine.Occurrence> visible) {
        if (visible.isEmpty()) return;
        LinearLayout group = categoryBubble(key);
        OverviewUi.homeHeader(group, sectionTitle(heading, visible.size()));
        visible.sort(CATEGORY_ORDER);
        appendTaskRows(group, state, visible, RowStyle.SECTION);
    }

    private void historyPreview(Snapshot state, List<TaskEngine.Occurrence> rows, Set<String> visibleCategoryHistory,
            LocalDate selected) {
        LinearLayout card = PersonUi.card(body);
        card.setTag("tasks_history_preview");
        OverviewUi.HomeHeader heading = OverviewUi.homeHeader(card, sectionTitle(R.string.tasks_history, rows.size()));
        heading.setTag("tasks_history");
        Runnable openHistory = this::openHistory;
        heading.action(R.string.tasks_view_history, openHistory).setTag("tasks_history_open");
        UiIdentity.bindClick(card, openHistory);
        setHistoryEnabled(card);
        List<TaskEngine.Occurrence> preview = new ArrayList<>();
        for (TaskEngine.Occurrence row : rows) {
            if (!state.dom && (row.task.recurring() || datedLateRow(state, row)) && !row.date.equals(selected)) continue;
            if (!visibleCategoryHistory.contains(row.id)) preview.add(row);
            if (preview.size() == HISTORY_PREVIEW_ROWS) break;
        }
        appendTaskRows(card, state, preview, RowStyle.HISTORY_PREVIEW);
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
        else appendTaskRows(card, state, rows, RowStyle.HISTORY);
    }

    private String sectionTitle(int heading, int count) {
        return getString(R.string.tasks_section_count, getString(heading), count);
    }

    private enum RowStyle { SECTION, REVIEW, HISTORY, HISTORY_PREVIEW }

    private void appendTaskRows(LinearLayout group, Snapshot state, List<TaskEngine.Occurrence> visible, RowStyle style) {
        DateTimeFormatter dateTime = TasksUi.shortDateTime(this);
        boolean preview = style == RowStyle.HISTORY_PREVIEW;
        boolean history = preview || style == RowStyle.HISTORY;
        View last = group.getChildAt(group.getChildCount() - 1);
        boolean needsDivider = last != null && !(last instanceof OverviewUi.HomeHeader)
                && !preview && style != RowStyle.REVIEW;
        for (TaskEngine.Occurrence row : visible) {
            TaskEngine.Occurrence occurrence = state.displayOccurrence(row);
            DateTimeFormatter display = dateTime.withZone(occurrence.task.zone);
            boolean lateOpen = occurrence.lateSubmissionOpen(state.now);
            boolean late = displaysLate(state, occurrence);
            String timing = lateOpen ? display.format(occurrence.task.end(occurrence.date)) : switch (occurrence.status) {
                case SCHEDULED -> getString(R.string.tasks_starts, display.format(occurrence.task.start(occurrence.date)));
                case ACTIVE -> occurrence.task.hasDeadline()
                        ? getString(R.string.tasks_due, display.format(occurrence.task.end(occurrence.date)))
                        : activeNoDeadline(state, occurrence);
                case PENDING -> display.format(java.time.Instant.ofEpochMilli(occurrence.submission.at));
                default -> display.format(java.time.Instant.ofEpochMilli(occurrence.outcomeAt));
            };
            int reward = history ? 0 : displayReward(state, occurrence);
            List<Object> signature = java.util.Arrays.asList(state.scope, state.dom,
                    occurrence.task.title, timing, occurrence.status, reward, lateOpen, late);
            String cacheId = style.name() + ':' + occurrence.id;
            shownRows.add(cacheId);
            if (needsDivider) OverviewUi.divider(group);
            needsDivider = true;
            TaskRow previous = taskRows.get(cacheId);
            if (previous != null && signature.equals(previous.signature)) {
                if (previous.view.getParent() instanceof ViewGroup oldGroup) oldGroup.removeView(previous.view);
                group.addView(previous.view);
                continue;
            }
            LinearLayout cell = PersonUi.column(this);
            cell.setTag((preview ? "task_history_preview:" : "task:") + occurrence.id);
            group.addView(cell, new LinearLayout.LayoutParams(-1, -2));
            taskRows.put(cacheId, new TaskRow(cell, signature));
            String status = lateOpen ? null : getString(statusLabel(occurrence.status));
            Runnable open = preview ? null : () -> openOccurrence(occurrence);
            if (history) {
                View taskRow = PersonUi.row(cell, R.drawable.ic_nav_tasks, occurrence.task.title, "", open, copy -> {
                    TasksUi.previewTiming(copy, occurrence.id, status, timing, late);
                });
                if (!preview) taskRow.setTag("task_open:" + occurrence.id);
            } else compactTask(cell, occurrence, status, timing, reward, late, style == RowStyle.REVIEW, open);
        }
    }

    private void compactTask(LinearLayout cell, TaskEngine.Occurrence occurrence, String status, String timing,
            int reward, boolean late, boolean review, Runnable open) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(PersonUi.dp(this, 50));
        cell.addView(row, new LinearLayout.LayoutParams(-1, -2));
        boolean done = occurrence.completed();
        int icon = done ? R.drawable.ic_selection_check : review ? R.drawable.ic_nav_tasks
                : occurrence.task.recurring() ? R.drawable.ic_tasks_repeat : R.drawable.ic_tasks_calendar;
        TasksUi.tile(row, icon, done);
        LinearLayout copy = PersonUi.column(this);
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        TasksUi.titleWithReward(copy, occurrence.id, occurrence.task.title, reward > 0 ? shortReward(reward) : null, 15);
        if (done && !late) status = getString(R.string.tasks_done);
        if (occurrence.status == TaskEngine.Status.PENDING && !review) status = getString(R.string.tasks_awaiting_review);
        TasksUi.cardTiming(copy, occurrence.id, status, timing, late, done);
        row.setTag("task_open:" + occurrence.id);
        UiIdentity.bindClick(row, open);
        if (review) {
            TextView control = action(row, R.string.tasks_review, "task_review:" + occurrence.id, open, false);
            LinearLayout.LayoutParams size = (LinearLayout.LayoutParams) control.getLayoutParams();
            size.width = -2;
            size.topMargin = size.bottomMargin = 0;
            size.setMarginStart(PersonUi.dp(this, 8));
            control.setLayoutParams(size);
        } else UiIdentity.addActionChevron(row);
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
            if (displayed.lateSubmission()) TasksUi.inlineBadge(heading, getString(R.string.tasks_late))
                    .setTag("task_late:" + occurrence.id);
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
            long now = System.currentTimeMillis();
            if (occurrence.canSubmit(now)) {
                boolean late = occurrence.task.isExpired(occurrence.date, now);
                action(actions, late ? R.string.tasks_submit_late : R.string.tasks_request, "request:" + occurrence.id,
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
        return state != null && (state.canEdit || state.canRevise) && occurrence != null && occurrence.submission == null
                && occurrence.canEdit(System.currentTimeMillis()) && !state.refused.contains(occurrence.task.id);
    }

    private void openEdit(TaskEngine.Occurrence occurrence) {
        if (!samePerson() || !model.selected.equals(occurrence.id) || !openForEdit(model.snapshot, occurrence)) return;
        Series series = model.snapshot.series.get(occurrence.task.id);
        if (model.snapshot.canRevise && series != null) {
            openScheduleEdit(series, occurrence);
            return;
        }
        model.openForm(EDIT_FORM);
        model.draft.putString("occurrence", occurrence.id);
        model.draft.putString("revision", occurrence.revisionId);
        if (attachDraftFields(occurrence.task)) showForm();
    }

    private void openCreate(boolean recurring) {
        Snapshot state = model.snapshot;
        if (!samePerson() || state == null || !state.canCreate || state.zone == null
                || model.busy || model.loading) return;
        model.openForm("create");
        model.draft.putString("id", UUID.randomUUID().toString());
        model.draft.putBoolean("recurring", recurring);
        model.draft.putString("frequency", "daily");
        model.draft.putString("zone", state.zone.getId());
        var start = LocalDateTime.now(state.zone).plusHours(1).withSecond(0).withNano(0);
        model.draft.putString("date", start.toLocalDate().toString());
        model.draft.putString("start_time", TIME.format(start));
        model.draft.putString("due_time", TIME.format(start.plusHours(1)));
        showForm();
    }

    private void openScheduleEdit(Series displayed, TaskEngine.Occurrence occurrence) {
        Snapshot state = model.snapshot;
        if (!samePerson() || state == null || !state.canRevise || model.busy || model.loading) return;
        Series series = state.series.get(displayed.schedule.definition().id);
        if (series == null || !series.schedule.revisionId().equals(displayed.schedule.revisionId())) return;
        TaskDefinition task = series.schedule.definition();
        if (!task.recurring() && !openForEdit(state, state.find(occurrence.id)) || task.recurring() && series.next == null)
            return;
        model.openForm(EDIT_FORM);
        model.draft.putBoolean("schedule_edit", true);
        model.draft.putString("id", task.id);
        model.draft.putString("occurrence", occurrence.id);
        model.draft.putString("revision", series.schedule.revisionId());
        model.draft.putString("zone", task.zone.getId());
        model.draft.putString("date", task.firstStart.toLocalDate().toString());
        model.draft.putBoolean("recurring", task.recurring());
        model.draft.putString("frequency", task.weekdays.size() == 7 ? "daily" : "days");
        for (DayOfWeek day : task.weekdays) model.draft.putBoolean("day" + day.getValue(), true);
        LocalDate reference = task.firstStart.toLocalDate();
        if (task.recurring()) {
            LocalDate future = Instant.now().atZone(task.zone).toLocalDate().plusDays(1);
            if (series.schedule.effectiveDate() != null && series.schedule.effectiveDate().isAfter(future))
                future = series.schedule.effectiveDate();
            LocalDate scheduled = task.nextDate(future);
            if (scheduled != null) reference = scheduled;
        }
        var due = task.hasDeadline() ? task.end(reference).atZone(task.zone) : null;
        LocalTime time = task.firstStart.toLocalTime();
        int offset = due == null ? 0 : (int) java.time.temporal.ChronoUnit.DAYS.between(reference, due.toLocalDate());
        boolean multi = due != null && (offset > 1 || offset > 0 && due.toLocalTime().isAfter(time));
        model.draft.putString("start_time", TIME.format(time));
        model.draft.putString("due_time", due == null ? "" : TIME.format(due));
        model.draft.putBoolean("multi_day", multi);
        model.draft.putString("due_days", Integer.toString(Math.max(1, offset)));
        model.draft.putString("original_start_time", model.draft.getString("start_time"));
        model.draft.putString("original_due_time", model.draft.getString("due_time"));
        model.draft.putBoolean("original_multi_day", multi);
        model.draft.putString("original_due_days", model.draft.getString("due_days"));
        model.draft.putString("pointsReward", task.pointsReward == 0 ? "" : Integer.toString(task.pointsReward));
        model.draft.putBoolean("autoApprove", task.autoApprove);
        model.draft.putBoolean("allowLateSubmission", task.allowLateSubmission);
        if (attachDraftFields(task)) showForm();
    }

    private boolean attachDraftFields(TaskDefinition task) {
        model.draft.putString("title", task.title);
        model.draft.putString("text", task.text);
        if (task.attachment != null) {
            try {
                ArrayList<String> originalMedia = new ArrayList<>();
                originalMedia.add(task.attachment.json().toString());
                model.draft.putStringArrayList("media", originalMedia);
            } catch (org.json.JSONException invalid) {
                closeChangedForm(R.string.tasks_media_unavailable);
                return false;
            }
        }
        return true;
    }

    private boolean currentScheduleEdit(Snapshot state) {
        if (state == null || !state.canRevise) return false;
        Series current = state.series.get(model.draft.getString("id"));
        if (current == null || !current.schedule.revisionId().equals(model.draft.getString("revision"))) return false;
        return current.schedule.definition().recurring() ? current.next != null
                : openForEdit(state, state.find(model.draft.getString("occurrence")));
    }

    private boolean currentEdit(Snapshot state, TaskEngine.Occurrence occurrence) {
        return openForEdit(state, occurrence)
                && occurrence.id.equals(model.draft.getString("occurrence"))
                && occurrence.revisionId.equals(model.draft.getString("revision"));
    }

    private void openProof(TaskEngine.Occurrence occurrence) {
        Snapshot state = model.snapshot;
        TaskEngine.Occurrence current = state == null ? null : state.find(occurrence.id);
        if (!samePerson() || !model.selected.equals(occurrence.id) || current == null || state.dom || !state.allowed
                || !current.canSubmit(System.currentTimeMillis()) || state.refused.contains(current.task.id)) {
            refresh();
            return;
        }
        model.openForm(current.id);
        try {
            model.draft.putString("proofTask", current.task.json().toString());
            model.draft.putString("revision", current.revisionId);
            model.draft.putString("proofDate", current.date.toString());
            model.draft.putInt("proofReward", state.pointsReward(current.task, current.revisionId));
        } catch (org.json.JSONException invalid) {
            closeChangedForm(R.string.tasks_changed);
            return;
        }
        showForm();
    }

    private record ProofDraft(String occurrenceId, TaskDefinition task, LocalDate date, String revision,
            int reward, boolean late, boolean closed) { }

    private ProofDraft proofDraft(Snapshot state) {
        if (state == null || state.dom || !state.allowed || !state.supported) return null;
        String encoded = model.draft.getString("proofTask");
        if (encoded == null || !model.draft.containsKey("revision")) return null;
        try {
            TaskDefinition task = TaskDefinition.parse(new JSONObject(encoded));
            if (!state.series.containsKey(task.id) || state.refused.contains(task.id)) return null;
            String revision = model.draft.getString("revision");
            TaskEngine.Occurrence current = state.find(model.form);
            if (current != null && (!task.id.equals(current.task.id) || current.submission != null
                    || current.status != TaskEngine.Status.ACTIVE && current.status != TaskEngine.Status.SCHEDULED
                            && current.status != TaskEngine.Status.TIMED_OUT))
                return null;
            String retained = model.draft.getString("proofDate");
            // Drafts from before dated revisions can use the current date only while the observed revision still matches.
            if (retained == null && (current == null || !revision.equals(current.revisionId))) return null;
            LocalDate date = retained == null ? current.date : LocalDate.parse(retained);
            long now = System.currentTimeMillis();
            if (!task.occursOn(date) || now < task.start(date).toEpochMilli()) return null;
            boolean late = task.isExpired(date, now);
            Instant cutoff = task.lateSubmissionCutoff(date);
            boolean closed = late && cutoff != null && now >= cutoff.toEpochMilli();
            if (late && (!task.allowLateSubmission || current == null || !revision.equals(current.revisionId)
                    || !closed && !current.canSubmit(now))) return null;
            if (!late && current != null && current.status == TaskEngine.Status.TIMED_OUT) return null;
            return new ProofDraft(model.form, task, date, revision,
                    late ? 0 : model.draft.getInt("proofReward", state.pointsReward(task, revision)), late && !closed, closed);
        } catch (org.json.JSONException | RuntimeException invalid) {
            return null;
        }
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
        if (occurrence.task.recurring()) {
            String oneOccurrence = getString(R.string.tasks_cancel_occurrence);
            if (!occurrence.task.hasDeadline()) {
                String start = TasksUi.shortDateTime(this).withZone(occurrence.task.zone)
                        .format(occurrence.task.start(occurrence.date));
                oneOccurrence = getString(R.string.tasks_cancel_dated_occurrence, start);
            }
            dialog.setSingleChoiceItems(new String[]{oneOccurrence, getString(R.string.tasks_cancel_series)},
                    0, (window, which) -> series[0] = which == 1);
        } else dialog.setMessage(getString(R.string.tasks_cancel_confirm, occurrence.task.title));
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
        Snapshot state = model.snapshot;
        int status = occurrence.lateSubmissionOpen(state.now) ? R.string.tasks_late : occurrence.status == TaskEngine.Status.FORGIVEN
                ? R.string.tasks_forgiven : (occurrence.submission != null
                || occurrence.status == TaskEngine.Status.ACCEPTED
                || occurrence.status == TaskEngine.Status.DENIED) ? 0 : statusLabel(occurrence.status);
        TasksUi.occurrenceHeader(card, occurrence, occurrence.task, status);
        if (!occurrence.inHistory() && !displaysLate(state, occurrence))
            rewardNote(card, occurrence.id, state.pointsReward(occurrence.task, occurrence.revisionId));
    }

    private void rewardNote(LinearLayout card, String occurrence, int reward) {
        if (reward > 0) {
            TextView rewardNote = PersonUi.text(card,
                    getResources().getQuantityString(R.plurals.tasks_points_reward_amount, reward, reward), false);
            rewardNote.setTextColor(getColor(R.color.text_muted));
            rewardNote.setTag("task_points_reward:" + occurrence);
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
        Snapshot state = model.snapshot;
        boolean revising = model.draft.getBoolean("schedule_edit");
        boolean editing = EDIT_FORM.equals(model.form);
        boolean legacy = editing && !revising;
        if (!legacy && !model.draft.containsKey("start_time")) restoreLegacyScheduleDraft();
        boolean recurring = model.draft.getBoolean("recurring");
        TaskDefinition original = revising ? state.series.get(model.draft.getString("id")).schedule.definition()
                : existing == null ? null : existing.task;
        if (!editing) addTaskKind(recurring);

        LinearLayout card = PersonUi.card(body);
        EditText title = field(card, R.string.tasks_task_title, "title", TaskDefinition.MAX_TITLE_LENGTH, false);
        if (legacy) {
            EditText instructions = field(card, R.string.tasks_body, "text", 8000, true);
            PersonUi.text(card, getString(R.string.tasks_schedule_pending_update), false);
            LinearLayout media = PersonUi.card(body);
            PersonUi.text(media, getString(R.string.tasks_attachment_heading), true);
            mediaEditor(media, 1);
            TasksUi.prominentAction(action(body, R.string.tasks_save_changes, "tasks_save_edit",
                    () -> saveEdit(existing, title, instructions), true));
            action(body, R.string.tasks_cancel, "tasks_cancel", this::closeAuthor, false);
            return;
        }

        ScheduleFields schedule = scheduleFields(recurring, revising, original);
        LinearLayout completion = PersonUi.card(body);
        EditText reward = state.canAwardPoints
                ? field(completion, R.string.tasks_points_reward_approval, "pointsReward", 10, false) : null;
        if (reward != null) reward.setInputType(InputType.TYPE_CLASS_NUMBER);
        CheckBox approve = check(completion, R.string.tasks_auto_approve, "tasks_auto_approve",
                model.draft.getBoolean("autoApprove"));
        approve.setOnCheckedChangeListener((button, checked) -> model.draft.putBoolean("autoApprove", checked));
        PersonUi.text(completion, getString(R.string.tasks_auto_approve_help), false);
        if (revising && recurring) {
            LinearLayout next = UiIdentity.addCard(body, this, R.drawable.bg_tasks_raised);
            LinearLayout information = new LinearLayout(this);
            information.setGravity(android.view.Gravity.CENTER_VERTICAL);
            next.addView(information, new LinearLayout.LayoutParams(-1, -2));
            TasksUi.tile(information, R.drawable.ic_tasks_repeat, false);
            LinearLayout copy = PersonUi.column(this);
            information.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
            bindNote(copy, schedule.preview, "tasks_next_occurrence");
            schedule.preview.setTypeface(null, android.graphics.Typeface.BOLD);
            schedule.preview.setTextColor(getColor(R.color.text_primary));
            PersonUi.text(copy, getString(R.string.tasks_edit_recurring), false);
        }

        LinearLayout notes = PersonUi.card(body);
        PersonUi.text(notes, getString(R.string.tasks_instructions_and_attachments), true);
        EditText instructions = field(notes, R.string.tasks_body, "text", 8000, true);
        if (!revising) refusalOptions(notes);
        mediaEditor(notes, 1);
        if (scheduleFooter == null) scheduleFooter = new TasksUi.ScheduleFooter(this);
        LinearLayout footer = scheduleFooter.actions();
        footer.removeAllViews();
        TasksUi.prominentAction(action(footer, revising ? R.string.tasks_save_changes : R.string.tasks_create,
                revising ? "tasks_save_edit" : "tasks_save",
                () -> saveSchedule(schedule, title, instructions, reward, original), true));
        scheduleFooter.refresh();
        action(body, R.string.tasks_cancel, "tasks_cancel", this::closeAuthor, false);
    }

    private void addTaskKind(boolean recurring) {
        LinearLayout choices = PersonUi.card(body);
        choices.setOrientation(LinearLayout.HORIZONTAL);
        choices.setTag("tasks_kind");
        for (boolean repeating : new boolean[]{true, false}) {
            TextView control = action(choices, repeating ? R.string.tasks_recurring : R.string.tasks_one_time,
                    repeating ? "tasks_kind_recurring" : "tasks_kind_one_time", () -> {
                        if (model.draft.getBoolean("recurring") == repeating) return;
                        model.draft.putBoolean("recurring", repeating);
                        render();
                    }, false);
            control.setSelected(recurring == repeating);
            control.setBackgroundResource(R.drawable.bg_choice_card);
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
            size.setMarginEnd(PersonUi.dp(this, repeating ? 4 : 0));
            size.setMarginStart(PersonUi.dp(this, repeating ? 0 : 4));
            control.setLayoutParams(size);
        }
    }

    private void restoreLegacyScheduleDraft() {
        try {
            LocalDateTime start = LocalDateTime.parse(model.draft.getString("start", ""), START);
            long minutes = Long.parseLong(model.draft.getString("duration", "60"));
            LocalDateTime end = start.plusMinutes(minutes);
            long days = java.time.temporal.ChronoUnit.DAYS.between(start.toLocalDate(), end.toLocalDate());
            model.draft.putString("date", start.toLocalDate().toString());
            model.draft.putString("start_time", TIME.format(start));
            model.draft.putString("due_time", minutes == 0 ? "" : TIME.format(end));
            model.draft.putBoolean("multi_day", days > 1 || days > 0 && end.toLocalTime().isAfter(start.toLocalTime()));
            model.draft.putString("due_days", Long.toString(days));
            boolean repeats = false;
            for (int day = 1; day <= 7; day++) repeats |= model.draft.getBoolean("day" + day);
            model.draft.putBoolean("recurring", repeats);
            model.draft.putString("frequency", "days");
        } catch (RuntimeException missing) {
            // An incomplete draft remains incomplete until the author supplies the new fields.
        }
    }

    private record ScheduleFields(EditText date, EditText start, EditText due, EditText dueDays, TextView preview) { }

    private ScheduleFields scheduleFields(boolean recurring, boolean revising, TaskDefinition original) {
        LinearLayout card = PersonUi.card(body);
        EditText date = revising && recurring ? null
                : field(card, recurring ? R.string.tasks_first_date : R.string.tasks_date_label, "date", 10, false);
        if (date != null) {
            date.setInputType(InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_DATE);
            date.setHint(R.string.tasks_date_hint);
        }
        TextView preview = new TextView(this);
        TextView overnight = new TextView(this);
        Runnable update = () -> renderScheduleNotes(original, preview, overnight);
        if (recurring) repeatOptions(card, update);
        LinearLayout times = new LinearLayout(this);
        times.setBaselineAligned(false);
        var config = getResources().getConfiguration();
        boolean stack = config.screenWidthDp < 360 || config.fontScale >= 1.3f;
        times.setOrientation(stack ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        card.addView(times, new LinearLayout.LayoutParams(-1, -2));
        EditText start = clockField(times, R.string.tasks_starts_label, "start_time", stack, false);
        boolean canSetNoDeadline = model.snapshot.canSetNoDeadline;
        EditText due = clockField(times, canSetNoDeadline ? R.string.tasks_due_optional : R.string.tasks_due_label,
                "due_time", stack, true);
        if (canSetNoDeadline) due.setHint(R.string.tasks_no_deadline);
        ZoneId zone = formZone();
        PersonUi.text(card, zone == null ? getString(R.string.tasks_timezone_unavailable)
                : getString(R.string.tasks_timezone, zone.getId()), false).setTag("tasks_timezone");
        CheckBox multi = check(card, R.string.tasks_multi_day, "tasks_multi_day", model.draft.getBoolean("multi_day"));
        LinearLayout offset = PersonUi.column(this);
        card.addView(offset, new LinearLayout.LayoutParams(-1, -2));
        EditText dueDays = field(offset, R.string.tasks_due_after_days, "due_days", 2, false);
        dueDays.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout lateOptions = PersonUi.column(this);
        card.addView(lateOptions, new LinearLayout.LayoutParams(-1, -2));
        CheckBox late = check(lateOptions, R.string.tasks_allow_late, "tasks_allow_late",
                model.draft.getBoolean("allowLateSubmission"));
        View lateHelp = PersonUi.text(lateOptions, getString(R.string.tasks_allow_late_help), false);
        late.setOnCheckedChangeListener((button, checked) -> {
            model.draft.putBoolean("allowLateSubmission", checked);
            lateHelp.setVisibility(checked ? View.VISIBLE : View.GONE);
        });
        lateHelp.setVisibility(late.isChecked() ? View.VISIBLE : View.GONE);
        Runnable updateWindow = () -> {
            boolean timed = !canSetNoDeadline || !due.getText().toString().trim().isEmpty();
            multi.setVisibility(timed ? View.VISIBLE : View.GONE);
            offset.setVisibility(timed && multi.isChecked() ? View.VISIBLE : View.GONE);
            lateOptions.setVisibility(timed && model.snapshot.canSetLate ? View.VISIBLE : View.GONE);
            update.run();
        };
        multi.setOnCheckedChangeListener((button, checked) -> {
            model.draft.putBoolean("multi_day", checked);
            updateWindow.run();
        });
        bindNote(card, overnight, "tasks_overnight");
        for (EditText value : List.of(start, due, dueDays)) value.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) { updateWindow.run(); }
        });
        updateWindow.run();
        return new ScheduleFields(date, start, due, dueDays, preview);
    }

    private EditText clockField(LinearLayout parent, int label, String key, boolean stacked, boolean trailing) {
        LinearLayout column = PersonUi.column(this);
        LinearLayout.LayoutParams size = stacked ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -2, 1);
        if (!stacked && trailing) size.setMarginStart(PersonUi.dp(this, 8));
        parent.addView(column, size);
        EditText result = field(column, label, key, 5, false);
        result.setInputType(InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
        result.setHint(R.string.tasks_time_hint);
        return result;
    }

    private void bindNote(LinearLayout parent, TextView label, String tag) {
        label.setTag(tag);
        UiIdentity.textSize(label, R.dimen.ui_text_body);
        label.setTextColor(getColor(R.color.text_secondary));
        int gap = PersonUi.dp(this, 4);
        label.setPadding(0, gap, 0, gap);
        parent.addView(label, new LinearLayout.LayoutParams(-1, -2));
    }

    private void repeatOptions(LinearLayout card, Runnable update) {
        TextView label = PersonUi.text(card, getString(R.string.tasks_frequency), false);
        android.widget.Spinner choices = new android.widget.Spinner(this);
        choices.setTag("tasks_frequency");
        choices.setId(View.generateViewId());
        label.setLabelFor(choices.getId());
        choices.setMinimumHeight(PersonUi.dp(this, 48));
        choices.setEnabled(!model.busy && !model.loading);
        choices.setSaveEnabled(false);
        LinearLayout selection = new LinearLayout(this);
        selection.setBackgroundResource(R.drawable.bg_input);
        int inset = PersonUi.dp(this, 8);
        selection.setPadding(inset, 0, inset, 0);
        card.addView(selection, new LinearLayout.LayoutParams(-1, -2));
        var adapter = new android.widget.ArrayAdapter<String>(this, android.R.layout.simple_spinner_item,
                List.of(getString(R.string.tasks_every_day), getString(R.string.tasks_selected_days))) {
            private View passive(View item) {
                item.setFocusable(false);
                item.setClickable(false);
                return item;
            }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                return passive(super.getView(position, convertView, parent));
            }
            @Override public View getDropDownView(int position, View convertView, ViewGroup parent) {
                return passive(super.getDropDownView(position, convertView, parent));
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        choices.setAdapter(adapter);
        int selected = "daily".equals(model.draft.getString("frequency", "daily")) ? 0 : 1;
        choices.setSelection(selected);
        selection.addView(choices, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout weekdays = PersonUi.column(this);
        card.addView(weekdays, new LinearLayout.LayoutParams(-1, -2));
        weekdayChoices(weekdays, update);
        weekdays.setVisibility(selected == 0 ? View.GONE : View.VISIBLE);
        Bundle draft = model.draft;
        choices.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (!choices.isAttachedToWindow() || draft != model.draft) return;
                draft.putString("frequency", position == 0 ? "daily" : "days");
                weekdays.setVisibility(position == 0 ? View.GONE : View.VISIBLE);
                update.run();
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
    }

    private void weekdayChoices(LinearLayout container, Runnable update) {
        String[] labels = getResources().getStringArray(R.array.tasks_weekdays);
        var config = getResources().getConfiguration();
        int columns = config.fontScale >= 1.25f || config.screenWidthDp < 378 ? 4 : 7;
        for (int base = 0; base < labels.length; base += columns) {
            LinearLayout row = new LinearLayout(this);
            container.addView(row, new LinearLayout.LayoutParams(-1, -2));
            for (int i = base; i < Math.min(base + columns, labels.length); i++) {
                int day = i + 1;
                CheckBox view = check(row, 0, "tasks_day_" + day, model.draft.getBoolean("day" + day));
                view.setText(labels[i]);
                view.setTextSize(12);
                view.setSingleLine(true);
                view.setEllipsize(android.text.TextUtils.TruncateAt.END);
                view.setIncludeFontPadding(false);
                view.setGravity(android.view.Gravity.CENTER);
                view.setButtonDrawable((android.graphics.drawable.Drawable) null);
                view.setBackgroundResource(R.drawable.bg_choice_card);
                view.setSelected(view.isChecked());
                view.setPadding(0, 0, 0, 0);
                view.setContentDescription(DayOfWeek.of(day).getDisplayName(java.time.format.TextStyle.FULL,
                        config.getLocales().get(0)));
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
                size.setMarginEnd(PersonUi.dp(this, 2));
                size.bottomMargin = PersonUi.dp(this, 4);
                view.setLayoutParams(size);
                view.setOnCheckedChangeListener((button, checked) -> {
                    model.draft.putBoolean("day" + day, checked);
                    view.setSelected(checked);
                    update.run();
                });
            }
        }
    }

    private ZoneId formZone() {
        try { return ZoneId.of(model.draft.getString("zone", "")); }
        catch (java.time.DateTimeException invalid) { return null; }
    }

    private Set<DayOfWeek> formDays() {
        if (!model.draft.getBoolean("recurring")) return EnumSet.noneOf(DayOfWeek.class);
        if ("daily".equals(model.draft.getString("frequency", "daily"))) return EnumSet.allOf(DayOfWeek.class);
        Set<DayOfWeek> weekdays = EnumSet.noneOf(DayOfWeek.class);
        for (DayOfWeek day : DayOfWeek.values()) if (model.draft.getBoolean("day" + day.getValue())) weekdays.add(day);
        return weekdays;
    }

    private LocalDate nextEditedDate(TaskDefinition original, Set<DayOfWeek> days) {
        if (days.isEmpty()) return null;
        LocalDate next = LocalDate.now(original.zone).plusDays(1);
        if (original.firstStart.toLocalDate().isAfter(next)) next = original.firstStart.toLocalDate();
        return firstScheduledDate(next, days);
    }

    static LocalDate firstScheduledDate(LocalDate date, Set<DayOfWeek> days) {
        while (!days.isEmpty() && !days.contains(date.getDayOfWeek())) date = date.plusDays(1);
        return date.getYear() > 2100 ? null : date;
    }

    private void renderScheduleNotes(TaskDefinition original, TextView next, TextView overnight) {
        boolean roundToNext = false;
        try {
            LocalTime start = LocalTime.parse(model.draft.getString("start_time", "").trim(), TIME);
            String dueText = model.draft.getString("due_time", "").trim();
            if (!dueText.isEmpty() && !model.draft.getBoolean("multi_day")) {
                roundToNext = !LocalTime.parse(dueText, TIME).isAfter(start);
            }
            if (original != null && original.recurring()) {
                LocalDate first = nextEditedDate(original, formDays());
                if (first == null) next.setText(R.string.tasks_select_repeat_days);
                else {
                    var occurrence = first.atTime(start).atZone(original.zone).withEarlierOffsetAtOverlap();
                    next.setText(getString(R.string.tasks_next_occurrence, TasksUi.shortDateTime(this).format(occurrence)));
                }
            }
        } catch (java.time.DateTimeException incomplete) {
            next.setText("");
        }
        overnight.setText(R.string.tasks_due_next_day);
        overnight.setVisibility(roundToNext ? View.VISIBLE : View.GONE);
        next.setVisibility(next.length() == 0 ? View.GONE : View.VISIBLE);
    }

    private void refusalOptions(LinearLayout card) {
        LinearLayout row = new LinearLayout(this);
        row.setBaselineAligned(false);
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
        CheckBox refusal = check(row, R.string.tasks_allow_refusal, "tasks_refusal", model.draft.getBoolean("refusal"));
        CheckBox tribute = check(row, R.string.tasks_failure_tribute, "tasks_tribute", model.draft.getBoolean("tribute"));
        refusal.setSingleLine(false);
        tribute.setSingleLine(false);
        refusal.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams trailing = new LinearLayout.LayoutParams(0, -2, 1);
        trailing.setMarginStart(PersonUi.dp(this, 8));
        tribute.setLayoutParams(trailing);
        tribute.setOnCheckedChangeListener((button, checked) -> model.draft.putBoolean("tribute", checked));
        if (!model.snapshot.canPriceRefusal) {
            refusal.setOnCheckedChangeListener((button, checked) -> model.draft.putBoolean("refusal", checked));
            return;
        }
        LinearLayout pricing = PersonUi.column(this);
        card.addView(pricing, new LinearLayout.LayoutParams(-1, -2));
        EditText amount = field(pricing, R.string.tasks_refusal_cost, "refusal_cost", 7, false);
        amount.setInputType(InputType.TYPE_CLASS_NUMBER);
        pricing.setVisibility(refusal.isChecked() ? View.VISIBLE : View.GONE);
        refusal.setOnCheckedChangeListener((button, checked) -> {
            model.draft.putBoolean("refusal", checked);
            pricing.setVisibility(checked ? View.VISIBLE : View.GONE);
        });
    }

    private void saveSchedule(ScheduleFields schedule, EditText title, EditText instructions, EditText reward,
            TaskDefinition existing) {
        Snapshot state = model.snapshot;
        boolean revising = existing != null;
        if (!samePerson() || state == null || !state.canCreate || revising && !currentScheduleEdit(state)) {
            closeChangedForm(R.string.tasks_edit_changed);
            return;
        }
        String name = title.getText().toString().trim();
        if (name.isEmpty()) {
            InputFocusPolicy.showError(title, getString(R.string.tasks_title_error));
            return;
        }
        ZoneId zone = formZone();
        if (zone == null || !revising && !zone.equals(state.zone)) {
            closeChangedForm(R.string.tasks_timezone_unavailable);
            return;
        }
        LocalDate anchor;
        try {
            anchor = schedule.date == null ? existing.firstStart.toLocalDate()
                    : LocalDate.parse(schedule.date.getText().toString().trim());
            if (anchor.getYear() < 2000 || anchor.getYear() > 2100) throw new java.time.DateTimeException("date");
        } catch (java.time.DateTimeException invalid) {
            if (schedule.date != null) InputFocusPolicy.showError(schedule.date, getString(R.string.tasks_enter_calendar_date));
            else closeChangedForm(R.string.tasks_edit_changed);
            return;
        }
        LocalTime start = clockValue(schedule.start);
        if (start == null) return;
        boolean noDeadline = schedule.due.getText().toString().trim().isEmpty();
        if (noDeadline && !state.canSetNoDeadline) {
            InputFocusPolicy.showError(schedule.due, getString(R.string.tasks_no_deadline_update));
            return;
        }
        LocalTime due = noDeadline ? null : clockValue(schedule.due);
        if (!noDeadline && due == null) return;
        LocalDateTime first = anchor.atTime(start);
        if (!revising && !first.atZone(zone).toInstant().isAfter(Instant.now())) {
            InputFocusPolicy.showError(schedule.start, getString(R.string.tasks_new_start_future));
            return;
        }
        Set<DayOfWeek> weekdays = formDays();
        if (model.draft.getBoolean("recurring") && weekdays.isEmpty()) {
            model.message = R.string.tasks_select_repeat_days;
            render();
            return;
        }
        int offset = due == null || due.isAfter(start) ? 0 : 1;
        if (due != null && model.draft.getBoolean("multi_day")) try {
            offset = Integer.parseInt(schedule.dueDays.getText().toString().trim());
            if (offset < 1 || offset > 30) throw new NumberFormatException();
        } catch (NumberFormatException invalid) {
            InputFocusPolicy.showError(schedule.dueDays, getString(R.string.tasks_due_days_error));
            return;
        }
        // The entered date anchors the plan. Wall times must be resolved on its first actual occurrence.
        LocalDate reference = revising && existing.recurring() ? nextEditedDate(existing, weekdays)
                : firstScheduledDate(anchor, weekdays);
        if (reference == null) {
            if (schedule.date != null)
                InputFocusPolicy.showError(schedule.date, getString(R.string.tasks_enter_calendar_date));
            else {
                model.message = R.string.tasks_edit_changed;
                render();
            }
            return;
        }
        long length = due == null ? TaskDefinition.NO_DURATION_MILLIS
                : unchangedClock(existing, anchor) ? existing.durationMillis : scheduleLength(reference, start, due, offset, zone);
        if (due != null && (length < 60_000 || length > TaskDefinition.MAX_DURATION_MILLIS)) {
            InputFocusPolicy.showError(schedule.due, getString(R.string.tasks_due_window_error));
            return;
        }
        int points = revising ? existing.pointsReward : 0;
        if (reward != null) try {
            String amount = reward.getText().toString().trim();
            points = amount.isEmpty() ? 0 : Integer.parseInt(amount);
            if (points < 0) throw new NumberFormatException();
        } catch (NumberFormatException invalid) {
            InputFocusPolicy.showError(reward, getString(R.string.tasks_points_reward_error));
            return;
        }
        boolean refusal = revising ? existing.allowRefusal : model.draft.getBoolean("refusal");
        boolean tribute = revising ? existing.failureTribute : model.draft.getBoolean("tribute");
        int cost = revising ? existing.pointsRefusalCost : 0;
        String price = model.draft.getString("refusal_cost", "").trim();
        if (!revising && refusal && !price.isEmpty()) {
            EditText input = body.findViewWithTag("tasks_refusal_cost");
            if (input == null) {
                model.message = R.string.tasks_refusal_cost_unavailable;
                render();
                return;
            }
            try {
                cost = Integer.parseInt(price);
                if (cost < 0 || cost > TaskDefinition.MAX_POINTS_REFUSAL_COST) throw new NumberFormatException();
            } catch (NumberFormatException invalid) {
                InputFocusPolicy.showError(input, getString(R.string.tasks_refusal_cost_error,
                        TaskDefinition.MAX_POINTS_REFUSAL_COST));
                return;
            }
        }
        List<TaskAttachment> media = attachments(model.draft);
        boolean allowLate = !noDeadline && (state.canSetLate ? model.draft.getBoolean("allowLateSubmission")
                : existing != null && existing.allowLateSubmission);
        TaskDefinition replacement = new TaskDefinition(model.draft.getString("id"), name,
                instructions.getText().toString(), first, zone, length, weekdays, refusal, tribute,
                media.isEmpty() ? null : media.get(0), points, cost, model.draft.getBoolean("autoApprove"), allowLate);
        if (existing != null && equivalentDefinition(existing, replacement)) {
            closeAuthor();
            return;
        }
        TaskRepository repo = repository;
        String expectedRevision = model.draft.getString("revision");
        mutate(() -> {
            if (revising) repo.revise(replacement.id, expectedRevision, replacement);
            else repo.create(replacement);
            return null;
        }, true);
    }

    private LocalTime clockValue(EditText input) {
        try { return LocalTime.parse(input.getText().toString().trim(), TIME); }
        catch (java.time.DateTimeException invalid) {
            InputFocusPolicy.showError(input, getString(R.string.tasks_enter_clock_time));
            return null;
        }
    }

    private boolean unchangedClock(TaskDefinition existing, LocalDate anchor) {
        Bundle draft = model.draft;
        boolean multi = draft.getBoolean("multi_day");
        return existing != null && anchor.equals(existing.firstStart.toLocalDate())
                && draft.getString("start_time", "").trim().equals(draft.getString("original_start_time"))
                && draft.getString("due_time", "").trim().equals(draft.getString("original_due_time"))
                && multi == draft.getBoolean("original_multi_day")
                && (!multi || draft.getString("due_days", "").trim().equals(draft.getString("original_due_days")));
    }

    static long scheduleLength(LocalDate date, LocalTime start, LocalTime due, int offset, ZoneId zone) {
        Instant from = date.atTime(start).atZone(zone).withEarlierOffsetAtOverlap().toInstant();
        Instant until = date.plusDays(offset).atTime(due).atZone(zone).withEarlierOffsetAtOverlap().toInstant();
        return Duration.between(from, until).toMillis();
    }

    private static boolean equivalentDefinition(TaskDefinition before, TaskDefinition after) {
        try { return RemoteProtocol.canonical(before.json()).equals(RemoteProtocol.canonical(after.json())); }
        catch (org.json.JSONException invalid) { return false; }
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
                original.failureTribute, attachment, original.pointsReward, original.pointsRefusalCost,
                original.autoApprove, original.allowLateSubmission);
        TaskRepository repo = repository;
        String expectedRevision = model.draft.getString("revision");
        mutate(() -> { repo.edit(existing.id, expectedRevision, replacement); return null; }, true);
    }

    private void proof(ProofDraft observed) {
        renderedProofLate = observed.late;
        renderedProofClosed = observed.closed;
        LinearLayout terms = PersonUi.card(body);
        TaskEngine.Occurrence visible = new TaskEngine.Occurrence(observed.task, observed.date,
                observed.late || observed.closed ? TaskEngine.Status.TIMED_OUT : TaskEngine.Status.ACTIVE, null, null, 0, 0);
        TasksUi.occurrenceHeader(terms, visible, observed.task,
                observed.closed ? R.string.tasks_timed_out : observed.late ? R.string.tasks_late : R.string.tasks_active);
        rewardNote(terms, observed.occurrenceId, observed.reward);
        LinearLayout card = PersonUi.card(body);
        PersonUi.text(card, getString(R.string.tasks_submission_heading), true);
        if (observed.closed) {
            PersonUi.text(card, getString(R.string.tasks_late_window_closed), false);
            String draft = model.draft.getString("text", "");
            if (!draft.isEmpty()) PersonUi.text(card, draft, false);
            for (TaskAttachment attachment : attachments(model.draft)) PersonUi.text(card, mediaLabel(this, attachment), false);
            action(card, R.string.tasks_cancel, "tasks_cancel", () -> { model.closeForm(); render(); }, false);
            return;
        }
        if (observed.task.allowLateSubmission && observed.task.hasDeadline())
            PersonUi.text(card, getString(R.string.tasks_late_no_points), false);
        PersonUi.text(card, getString(R.string.tasks_proof_help), false);
        EditText text = field(card, R.string.tasks_proof, "text", 8000, true);
        mediaEditor(card, 5);
        action(card, R.string.tasks_send, "tasks_send", () -> {
            ProofDraft active = proofDraft(model.snapshot);
            if (active == null || !observed.occurrenceId.equals(active.occurrenceId)
                    || !observed.revision.equals(active.revision) || !observed.date.equals(active.date)) {
                closeChangedForm(R.string.tasks_changed);
                return;
            }
            if (active.closed) { render(); return; }
            String copy = text.getText().toString();
            List<TaskAttachment> media = attachments(model.draft);
            if (copy.trim().isEmpty() && media.isEmpty()) {
                InputFocusPolicy.showError(text, getString(R.string.tasks_proof_error)); return;
            }
            TaskRepository repo = repository;
            mutate(() -> {
                repo.act(active.task.id, active.date, TaskAction.Kind.SUBMIT, copy, media, "", active.revision);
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

    private record Series(TaskEngine.Schedule schedule, TaskEngine.Occurrence current, TaskEngine.Occurrence next,
            TaskEngine.Occurrence pending) { }

    private static final class Snapshot {
        String scope, name;
        ZoneId zone;
        LocalDate today, weekStart, earliestWeek;
        long now, nextPresentationAt;
        boolean valid = true, dom, allowed, chosen, canCreate, canEdit, canRevise,
                canOptOut, supported, canCancel, canAwardPoints, internal;
        boolean canPriceRefusal, canSetNoDeadline, canSetLate;
        List<TaskEngine.Occurrence> rows = List.of();
        final Map<String, TaskEngine.Occurrence> historyDisplay = new HashMap<>();
        final Map<String, TaskEngine.Occurrence> byId = new HashMap<>();
        final Map<String, Series> series = new java.util.LinkedHashMap<>();
        final Map<LocalDate, List<TaskEngine.Occurrence>> weekRows = new java.util.LinkedHashMap<>();
        final Map<LocalDate, TasksUi.DayProgress> weekProgress = new HashMap<>();
        final Map<String, TaskEngine.Occurrence> settledToday = new HashMap<>();
        final Set<String> publishedRewards = new HashSet<>();
        Map<String, Integer> pointsRewards = Map.of();
        final Set<String> refused = new HashSet<>();
        List<Object> contentSignature, contextSignature;
        final java.util.Map<String, List<Object>> rowSignatures = new java.util.HashMap<>();
        int pointsReward(TaskDefinition task, String revisionId) {
            return dom || internal || publishedRewards.contains(revisionId) ? task.pointsReward
                    : pointsRewards.getOrDefault(task.id, 0);
        }

        TaskEngine.Occurrence find(String id) { return byId.get(id); }

        LocalDate selectedDate(String key) {
            if (!key.isEmpty()) {
                LocalDate date = LocalDate.parse(key);
                if (!date.isBefore(earliestWeek) && date.isBefore(weekStart.plusDays(7))) return date;
            }
            return today;
        }

        LocalDate selectedWeek(LocalDate date) {
            return date.minusDays(date.getDayOfWeek().getValue() - 1L);
        }

        TaskEngine.Occurrence displayOccurrence(TaskEngine.Occurrence row) {
            return historyDisplay.getOrDefault(row.id, row);
        }

        private boolean inWeek(LocalDate date) {
            return !date.isBefore(weekStart) && date.isBefore(weekStart.plusDays(7));
        }

        private LocalDate outcomeDate(TaskEngine.Occurrence row) {
            ZoneId displayZone = zone == null ? row.task.zone : zone;
            return Instant.ofEpochMilli(row.outcomeAt).atZone(displayZone).toLocalDate();
        }

        boolean retainOutcomeInWeek(TaskEngine.Occurrence row) {
            TaskEngine.Occurrence display = displayOccurrence(row);
            return categoryOutcome(display) && (inWeek(row.date) || inWeek(outcomeDate(display)));
        }

        boolean retainOutcomeToday(TaskEngine.Occurrence row) {
            TaskEngine.Occurrence display = displayOccurrence(row);
            return categoryOutcome(display) && (row.date.equals(today) || outcomeDate(display).equals(today));
        }

        private TaskEngine.Occurrence observe(TaskEngine engine, TaskEngine.Occurrence row) {
            TaskEngine.Occurrence cached = byId.putIfAbsent(row.id, row);
            if (cached != null) return cached;
            if (engine.hasPublishedReward(row.revisionId)) publishedRewards.add(row.revisionId);
            TaskEngine.Occurrence displayed = engine.historyOccurrence(row);
            if (displayed != row) historyDisplay.put(row.id, displayed);
            return row;
        }

        private void plan(TaskEngine engine, long now) {
            this.now = now;
            ZoneId presentationZone = zone == null ? ZoneId.systemDefault() : zone;
            today = Instant.ofEpochMilli(now).atZone(presentationZone).toLocalDate();
            weekStart = selectedWeek(today);
            earliestWeek = weekStart;
            nextPresentationAt = today.plusDays(1).atStartOfDay(presentationZone).toInstant().toEpochMilli();
            Map<String, TaskEngine.Occurrence> open = new HashMap<>();
            Map<String, TaskEngine.Occurrence> pending = new HashMap<>();
            for (TaskEngine.Occurrence row : rows) {
                observe(engine, row);
                if (row.status == TaskEngine.Status.ACTIVE)
                    open.merge(row.task.id, row, (a, b) -> OPEN_ORDER.compare(a, b) <= 0 ? a : b);
                else if (row.status == TaskEngine.Status.PENDING)
                    pending.merge(row.task.id, row, (a, b) -> a.submission.at >= b.submission.at ? a : b);
                if (dom && row.task.recurring() && retainOutcomeToday(row)) {
                    settledToday.merge(row.task.id, row, (a, b) -> a.date.isAfter(b.date) ? a : b);
                }
                if (!dom && (row.task.recurring() || datedLateRow(this, row))) {
                    if (row.date.isBefore(earliestWeek)) earliestWeek = selectedWeek(row.date);
                    if (row.task.recurring()) addToWeek(row);
                }
            }
            for (TaskDefinition original : engine.definitions()) {
                String id = original.id;
                if (engine.seriesRefused(id)) refused.add(id);
                if (refused.contains(id) || engine.seriesCancelled(id)) continue;
                TaskEngine.Schedule schedule = engine.schedule(id);
                if (engine.hasPublishedReward(schedule.revisionId())) publishedRewards.add(schedule.revisionId());
                LocalDate from = today;
                if (schedule.effectiveDate() != null && schedule.effectiveDate().isAfter(today))
                    from = schedule.effectiveDate();
                LocalDate nextDate = engine.nextOccurrenceDate(id, from);
                TaskEngine.Occurrence next = null;
                while (nextDate != null) {
                    TaskEngine.Occurrence candidate = observe(engine, engine.occurrence(id, nextDate, now));
                    if (candidate.status == TaskEngine.Status.SCHEDULED || candidate.status == TaskEngine.Status.ACTIVE) {
                        next = candidate;
                        break;
                    }
                    nextDate = engine.nextOccurrenceDate(id, nextDate.plusDays(1));
                }
                series.put(id, new Series(schedule, open.get(id), next, pending.get(id)));
                if (dom || !original.recurring()) continue;
                for (LocalDate day = weekStart; inWeek(day); day = day.plusDays(1)) {
                    if (!engine.scheduled(id, day)) continue;
                    TaskEngine.Occurrence row = observe(engine, engine.occurrence(id, day, now));
                    if (!day.isBefore(today) || row.inHistory() || row.status == TaskEngine.Status.PENDING) addToWeek(row);
                }
            }
            if (!dom) {
                for (TaskEngine.Occurrence row : byId.values()) {
                    TaskEngine.Occurrence display = displayOccurrence(row);
                    if (display.status == TaskEngine.Status.CANCELLED) continue;
                    TasksUi.DayProgress count = weekProgress.getOrDefault(row.date, new TasksUi.DayProgress(0, 0));
                    int complete = count.completed() + (display.completed() ? 1 : 0);
                    weekProgress.put(row.date, new TasksUi.DayProgress(complete, count.total() + 1));
                }
            }
        }

        private static long nextTaskTransition(TaskDefinition task, LocalDate date, long now) {
            long start = task.start(date).toEpochMilli();
            if (start > now) return start;
            Instant deadline = task.end(date);
            if (deadline != null && deadline.toEpochMilli() > now) return deadline.toEpochMilli();
            Instant cutoff = task.lateSubmissionCutoff(date);
            return cutoff != null && cutoff.toEpochMilli() > now ? cutoff.toEpochMilli() : Long.MAX_VALUE;
        }

        private void addToWeek(TaskEngine.Occurrence row) {
            List<TaskEngine.Occurrence> day = weekRows.computeIfAbsent(row.date, date -> new ArrayList<>());
            if (!day.contains(row)) day.add(row);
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
            value.canRevise = value.canCreate && repo.revisionsSupported();
            value.canPriceRefusal = value.canCreate && repo.refusalCostsSupported();
            value.canSetNoDeadline = value.canCreate && repo.noDeadlineSupported();
            value.canSetLate = value.canCreate && repo.lateSubmissionsSupported();
            try { value.zone = repo.schedulingZone(); }
            catch (IllegalStateException unavailable) { value.zone = null; }
            long now = System.currentTimeMillis();
            TaskEngine engine = repo.sweptEngine(now);
            value.rows = TaskRepository.occurrences(engine, now, value.dom);
            value.plan(engine, now);
            List<Object> content = new ArrayList<>(java.util.Arrays.asList(value.scope, value.name, value.zone,
                    value.valid, value.dom, value.allowed, value.chosen, value.canCreate, value.canEdit, value.canOptOut,
                    value.supported, value.canCancel, value.canAwardPoints, value.canPriceRefusal, value.canRevise,
                    value.canSetNoDeadline, value.canSetLate,
                    value.today, new java.util.TreeSet<>(value.refused)));
            value.contextSignature = new ArrayList<>(content);
            for (Series current : value.series.values())
                content.add(current.schedule.definition().json().toString());
            List<TaskEngine.Occurrence> projection = new ArrayList<>(value.byId.values());
            projection.sort(Comparator.comparing(row -> row.id));
            for (TaskEngine.Occurrence row : projection) {
                TaskEngine.Occurrence displayed = value.displayOccurrence(row);
                if (row.status == TaskEngine.Status.SCHEDULED || row.status == TaskEngine.Status.ACTIVE
                        || row.lateSubmissionOpen(now))
                    value.nextPresentationAt = Math.min(value.nextPresentationAt, nextTaskTransition(row.task, row.date, now));
                List<Object> fields = java.util.Arrays.asList(row.id, row.revisionId, row.status, row.historyEnteredAt,
                        displayed.status, displayed.outcomeAt, row.canSubmit(now), displayed.lateSubmission(),
                        displayed.lateSubmissionOpen(now),
                        row.task.json().toString(), value.pointsReward(row.task, row.revisionId),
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
        private String person, scope = "", form = "", formToken = "", selected = "", selectedDay = "";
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
                selectedDay = "";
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
            selectedDay = state.getString("tasks.selected_day", "");
            proofAttachments = state.getBoolean("tasks.proofAttachments");
            Bundle saved = state.getBundle("tasks.draft"); if (saved != null) draft = saved;
            if (state.getBoolean("tasks.picker")) picker = new Picker(scope, dom, form, formToken);
        }
        private void save(Bundle state) {
            state.putString("tasks.person", person); state.putString("tasks.scope", scope); state.putBoolean("tasks.dom", dom);
            state.putString("tasks.form", form); state.putString("tasks.token", formToken); state.putBundle("tasks.draft", draft);
            state.putBoolean("tasks.history_page", historyPage); state.putBoolean("tasks.picker", picker != null);
            state.putString("tasks.selected", selected);
            state.putString("tasks.selected_day", selectedDay);
            state.putBoolean("tasks.proofAttachments", proofAttachments);
        }
        @Override protected void onCleared() {
            closed = true; changed = null; worker.shutdown(); main.removeCallbacksAndMessages(null);
        }
    }
}
