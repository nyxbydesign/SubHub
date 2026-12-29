package com.subhub.app.points;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AlertDialog;

import com.subhub.app.R;
import com.subhub.app.people.DummySubPreview;
import com.subhub.app.people.OverviewUi;
import com.subhub.app.people.People;
import com.subhub.app.people.PersonId;
import com.subhub.app.people.PersonUi;
import com.subhub.app.people.RolePage;
import com.subhub.app.people.SummaryCounterCard;
import com.subhub.app.points.PointsRepository.Effect;
import com.subhub.app.points.PointsRepository.Entry;
import com.subhub.app.points.PointsRepository.ActivityKind;
import com.subhub.app.points.PointsRepository.InventoryEvent;
import com.subhub.app.points.PointsRepository.InventoryRow;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.points.PointsRepository.Request;
import com.subhub.app.points.PointsRepository.RosterSummary;
import com.subhub.app.points.PointsRepository.Status;
import com.subhub.app.points.PointsRepository.ViewState;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemoteUi;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.util.PageScrollView;
import com.subhub.app.util.PrimaryHeader;
import com.subhub.app.util.SubHubNavigation;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/** Role-scoped shop, review queue, and point history. */
public final class PointsActivity extends RolePage {
    private static final int HISTORY_ROWS = 24;
    private static final int INVENTORY_PREVIEW_ROWS = 2;
    private static final int SHOP_PREVIEW_ROWS = 5;
    private static final long MINUTE_MILLIS = 60_000;
    private static final String ICON_IMPORT = "points-icon-import";
    private enum Page { HOME, SUB, SHOP, EDITOR, HISTORY, INVENTORY, CATALOG }
    private record RosterRow(PersonId id, RosterSummary state, String demoGeneration) {}
    private record DomHome(PersonId sole, String demoGeneration, ViewState state, List<RosterRow> rows) {}
    private record EffectClock(TextView line, TextView badge, long expiresAt) {}
    private record IconPick(PersonId person, String item, String generation, long workspace, long peers) {
        private Bundle save(Uri uri) {
            Bundle saved = new Bundle();
            saved.putString("person", person.value());
            saved.putString("item", item);
            saved.putString("generation", generation);
            saved.putLong("workspace", workspace);
            saved.putLong("peers", peers);
            if (uri != null) saved.putString("uri", uri.toString());
            return saved;
        }

        private static IconPick load(Bundle saved) {
            return new IconPick(new PersonId(saved.getString("person")), saved.getString("item"),
                    saved.getString("generation", ""), saved.getLong("workspace"), saved.getLong("peers"));
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<EffectClock> effectClocks = new ArrayList<>();
    private final Runnable refreshEffectClock = this::refreshEffectClock;
    private long nextEffectExpiry = Long.MAX_VALUE;
    private final Runnable observeRefresh = () -> {
        if (data != null && data.isPending("points-read")) refreshAfterRead = true;
        else refresh();
    };
    private final OnBackPressedCallback back = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() { backPage(); }
    };
    private final ActivityResultLauncher<String[]> iconPicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), this::acceptIconPickerResult);
    private PointsRepository repository;
    private long repositoryRevision;
    private final List<AutoCloseable> observations = new ArrayList<>();
    private PersonId selected;
    private Page destination = Page.HOME;
    private ViewState displayed;
    private DomHome displayedHome;
    private boolean displayedWritePending;
    private long displayedPeerRevision = -1;
    private String itemId;
    private Bundle restoredDraft;
    private PointsItemEditor editor;
    private IconPick pendingIconPick;
    private Uri pendingIconUri;
    private Dialog activeDialog;
    private boolean foreground;
    private boolean refreshAfterRead;
    private int purchaseHistoryPage, balanceHistoryPage, inventoryPage;
    private boolean dom, singleSub, demoRoute, demoSubView;
    private String demoRouteGeneration = "", selectedDemoGeneration = "";

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        demoRoute = DummySubPreview.isRequested(getIntent());
        if (demoRoute) {
            demoRouteGeneration = DummySubPreview.pointsGeneration(this);
            if (demoRouteGeneration.isEmpty()) { finish(); return; }
            demoSubView = DummySubPreview.isPointsSubView(this);
            selected = PersonId.INTERNAL;
            selectedDemoGeneration = demoRouteGeneration;
        }
        page(R.string.points_title, SubHubNavigation.Screen.POINTS, false);
        repositoryRevision = ControllerPinManager.domWorkspaceRevision();
        dom = actingAsDom();
        if (state != null && state.getBoolean("points_dom") == dom) {
            destination = Page.valueOf(state.getString("points_page", Page.HOME.name()));
            String person = state.getString("points_person");
            if (!demoRoute && person != null) {
                selected = new PersonId(person);
                selectedDemoGeneration = state.getString("points_demo_generation", "");
            }
            itemId = state.getString("points_item");
            singleSub = state.getBoolean("points_single_sub");
            restoredDraft = state.getBundle("points_editor");
            Bundle savedPicker = state.getBundle("points_icon_picker");
            if (savedPicker != null && dom && destination == Page.EDITOR && restoredDraft != null) {
                pendingIconPick = IconPick.load(savedPicker);
                String uri = savedPicker.getString("uri");
                if (uri != null) pendingIconUri = Uri.parse(uri);
            }
        }
        getOnBackPressedDispatcher().addCallback(this, back);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("points_dom", dom);
        state.putString("points_page", destination.name());
        state.putBoolean("points_single_sub", singleSub);
        if (selected != null) state.putString("points_person", selected.value());
        if (!selectedDemoGeneration.isEmpty()) state.putString("points_demo_generation", selectedDemoGeneration);
        if (itemId != null) state.putString("points_item", itemId);
        if (editor != null || restoredDraft != null)
            state.putBundle("points_editor", editor != null ? editor.draft() : restoredDraft);
        if (pendingIconPick != null) state.putBundle("points_icon_picker", pendingIconPick.save(pendingIconUri));
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        boolean nextDom = actingAsDom();
        if (dom != nextDom) clearSelection();
        dom = nextDom;
        foreground = true;
        super.onResume();
        if (isFinishing()) return;
        if (pendingIconPick != null && !isCurrentIconPick(pendingIconPick)) cancelIconPick();
        else beginIconImport();
        observations.add(PointsRepository.observe(this::scheduleRefresh));
        observations.add(RemoteUi.observePresence(this::scheduleRefresh));
        observations.add(ControllerPinManager.observeSession(this::scheduleRefresh));
        observations.add(DummySubPreview.observeVisibility(this::scheduleRefresh));
    }

    @Override protected void onPause() {
        foreground = false;
        refreshAfterRead = false;
        for (AutoCloseable observation : observations) {
            try { observation.close(); }
            catch (Exception ignored) { android.util.Log.w("Points", "Could not close points observer"); }
        }
        observations.clear();
        main.removeCallbacks(observeRefresh);
        clearEffectClock();
        if (data != null) data.cancel("points-read");
        dismissDialog();
        preserveDraft();
        if (body != null) {
            rememberPagePosition();
            body.removeAllViews();
        }
        displayed = null;
        displayedHome = null;
        displayedPeerRevision = -1;
        super.onPause();
    }

    private void scheduleRefresh() {
        main.removeCallbacks(observeRefresh);
        main.post(observeRefresh);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (destination == Page.EDITOR && intent.hasExtra(SubHubNavigation.EXTRA_SECTION_HOME)
                && !DummySubPreview.isRequested(intent)) return;
        if (demoRoute || DummySubPreview.isRequested(intent)) {
            finish();
            startActivity(new Intent(intent).setFlags(0));
            return;
        }
        if (intent.getBooleanExtra(SubHubNavigation.EXTRA_SECTION_HOME, false)) showSectionHome();
    }

    @Override public void showSectionHome() {
        if (destination == Page.HOME) {
            super.showSectionHome();
            if (canRedrawHome()) {
                displayedWritePending = data.isPending("points-write");
                if (displayedHome != null) renderPage(() -> renderDomHome(displayedHome));
                else renderPage(() -> renderPerson(displayed));
            }
            observeRefresh.run();
            return;
        }
        openSectionHome();
    }

    @Override public boolean hasSectionDraft() { return destination == Page.EDITOR; }

    private boolean canRedrawHome() {
        String generation = displayedHome == null ? selectedDemoGeneration : displayedHome.demoGeneration();
        return (displayedHome != null || displayed != null) && repository != null
                && displayedPeerRevision == repository.peerRevision()
                && repositoryRevision == ControllerPinManager.domWorkspaceRevision()
                && current(dom, repositoryRevision, generation);
    }

    private void openSectionHome() {
        clearSelection();
        move(Page.HOME);
    }

    private void clearSelection() {
        dismissDialog();
        clearEffectClock();
        cancelIconPick();
        if (editor != null) editor.dismissChoice();
        editor = null;
        restoredDraft = null;
        displayed = null;
        displayedHome = null;
        displayedPeerRevision = -1;
        selected = demoRoute ? PersonId.INTERNAL : null;
        selectedDemoGeneration = demoRouteGeneration;
        singleSub = false;
        itemId = null;
        destination = Page.HOME;
    }

    private void preserveDraft() {
        if (editor == null) return;
        editor.dismissChoice();
        restoredDraft = editor.draft();
        editor = null;
    }

    @Override protected void refresh() {
        if (!foreground || isFinishing()) return;
        refreshAfterRead = false;
        if (demoRoute && !DummySubPreview.isAllowed(this)) {
            dismissDialog();
            clearEffectClock();
            body.removeAllViews();
            finish();
            return;
        }
        boolean nowDom = actingAsDom();
        if (dom != nowDom) {
            clearSelection();
            body.removeAllViews();
            dom = nowDom;
            SubHubNavigation.bind(this, findViewById(android.R.id.content), SubHubNavigation.Screen.POINTS);
        }
        Context app = getApplicationContext();
        long revision = ControllerPinManager.domWorkspaceRevision();
        // A primary tab may be reused after reauthentication. Explicit Demo routes stay pinned.
        if (!demoRoute && revision != repositoryRevision) {
            clearSelection();
            body.removeAllViews();
            repositoryRevision = revision;
            repository = null;
        }
        if (repository != null && displayedPeerRevision >= 0 && displayedPeerRevision != repository.peerRevision())
            clearInvalidatedData();
        configureHeader();
        boolean expectedDom = dom;
        PointsRepository retained = repository;
        boolean internalSub = demoSubView;
        if (dom && destination == Page.HOME && !demoRoute) {
            data.load("points-read", () -> {
                requireRole(app, true, revision, "");
                PointsRepository source = retained == null ? new PointsRepository(app, internalSub) : retained;
                long peerRevision = source.peerRevision();
                PointsRepository.Roster roster = source.loadRoster();
                DomHome home;
                if (roster.people().size() == 1) {
                    PersonId id = roster.people().get(0);
                    String generation = roster.demoGeneration(id);
                    home = new DomHome(id, generation, source.homeState(roster, id), List.of());
                } else {
                    List<RosterRow> rows = new ArrayList<>();
                    for (PersonId id : roster.people())
                        rows.add(new RosterRow(id, source.rosterSummary(roster, id), roster.demoGeneration(id)));
                    home = new DomHome(null, roster.demoGeneration(), null, List.copyOf(rows));
                }
                requireRole(app, true, revision, "");
                if (!roster.matches(source.currentRoster()))
                    throw new IllegalStateException("Points roster changed");
                return new DomHomeRead(source, peerRevision, home);
            }, read -> {
                if (current(true, revision, "")) {
                    DomHome home = read.home();
                    if (acceptPeerRevision(read.source(), read.peerRevision())
                            && (home.demoGeneration().isEmpty()
                            || DummySubPreview.current(this, home.demoGeneration(), revision))) {
                        boolean pending = data.isPending("points-write");
                        repository = read.source();
                        if (!home.equals(displayedHome) || displayedWritePending != pending) {
                            displayedHome = home;
                            displayedWritePending = pending;
                            renderPage(() -> renderDomHome(home));
                        }
                    } else scheduleRefresh();
                }
                refreshAfterRead();
            }, failure -> {
                showLoadFailure(true, revision, "");
                refreshAfterRead();
            });
            return;
        }
        if (!dom && !demoSubView && !DeviceRolePreferences.supportsSub(this)) {
            body.removeAllViews();
            PersonUi.text(body, getString(R.string.points_unlock), false);
            return;
        }
        PersonId person = targetPerson();
        String demoGeneration = selectedDemoGeneration;
        if (person == null) {
            openSectionHome();
            return;
        }
        boolean useHomeState = destination == Page.HOME || destination == Page.CATALOG;
        data.load("points-read", () -> {
            requireRole(app, expectedDom, revision, demoGeneration);
            PointsRepository source = retained == null ? new PointsRepository(app, internalSub) : retained;
            long peerRevision = source.peerRevision();
            return new PersonRead(source, peerRevision, useHomeState ? source.homeState(person, demoGeneration)
                    : source.state(person, demoGeneration));
        }, read -> {
            if (current(expectedDom, revision, demoGeneration)
                    && acceptPeerRevision(read.source(), read.peerRevision())) {
                ViewState state = read.state();
                boolean pending = data.isPending("points-write");
                repository = read.source();
                if (body.getChildCount() == 0 || !state.equals(displayed) || displayedWritePending != pending) {
                    displayed = state;
                    displayedWritePending = pending;
                    configureHeader();
                    boolean sameEditor = destination == Page.EDITOR && editor != null && state.supported()
                            && (itemId == null || editorItem(state) != null);
                    if (sameEditor) editor.update(state);
                    else renderPage(() -> renderPerson(state));
                }
            }
            refreshAfterRead();
        }, failure -> {
            showLoadFailure(expectedDom, revision, demoGeneration);
            refreshAfterRead();
        });
    }

    private boolean acceptPeerRevision(PointsRepository source, long revision) {
        if (revision != source.peerRevision()) {
            scheduleRefresh();
            return false;
        }
        displayedPeerRevision = revision;
        return true;
    }

    private void clearInvalidatedData() {
        dismissDialog();
        cancelIconPick();
        preserveDraft();
        clearEffectClock();
        displayed = null;
        displayedHome = null;
        displayedPeerRevision = -1;
        body.removeAllViews();
    }

    private record DomHomeRead(PointsRepository source, long peerRevision, DomHome home) {}
    private record PersonRead(PointsRepository source, long peerRevision, ViewState state) {}

    private void refreshAfterRead() {
        if (refreshAfterRead) scheduleRefresh();
    }

    private void showLoadFailure(boolean expectedDom, long revision, String demoGeneration) {
        if (!current(expectedDom, revision, "")) return;
        if (!demoGeneration.isEmpty() && !DummySubPreview.current(this, demoGeneration, revision)) {
            if (demoRoute) finish(); else openSectionHome();
            return;
        }
        displayed = null;
        displayedHome = null;
        displayedPeerRevision = -1;
        clearEffectClock();
        preserveDraft();
        configureHeader();
        body.removeAllViews();
        PersonUi.text(body, getString(R.string.points_unavailable), false);
        PointsViews.action(body, R.string.role_retry, this::refresh, false);
    }

    private void configureHeader() {
        View root = findViewById(android.R.id.content);
        boolean secondary = demoRoute || destination != Page.HOME;
        View backView = PrimaryHeader.backButton(root);
        backView.setVisibility(secondary ? View.VISIBLE : View.GONE);
        backView.setOnClickListener(secondary ? view -> backPage() : null);
        TextView lock = PrimaryHeader.editLockButton(root);
        lock.setVisibility(secondary ? View.GONE : View.VISIBLE);
        if (!secondary) com.subhub.app.security.ControllerEditMode.renderButton(this, lock);
        View settings = root.findViewById(R.id.primary_header_settings);
        if (settings != null) settings.setVisibility(demoRoute ? View.GONE : View.VISIBLE);
        int heading = switch (destination) {
            case SHOP -> R.string.points_manage_shop;
            case CATALOG -> R.string.points_shop;
            case HISTORY -> R.string.points_history;
            case INVENTORY -> R.string.points_inventory;
            case EDITOR -> itemId == null ? R.string.points_add_item : R.string.points_edit_item;
            default -> R.string.points_title;
        };
        title(heading);
        if (demoRoute) {
            TextView role = root.findViewById(R.id.header_role_badge);
            role.setText(demoSubView ? R.string.role_sub : R.string.role_dom);
        }
        if (displayed != null && (dom || demoRoute)) {
            if (destination == Page.SUB) ((TextView) root.findViewById(R.id.primary_header_title))
                    .setText(displayed.name());
            if (destination == Page.SHOP || destination == Page.HISTORY || destination == Page.EDITOR) {
                TextView subtitle = PrimaryHeader.subtitle(root);
                subtitle.setText(displayed.name());
                subtitle.setVisibility(View.VISIBLE);
            }
        }
        View nav = root.findViewById(R.id.bottom_navigation);
        boolean present = !demoRoute;
        nav.setVisibility(present ? View.VISIBLE : View.GONE);
        View content = root.findViewById(R.id.role_page_content);
        int clearance = getResources().getDimensionPixelSize(present
                ? R.dimen.bottom_nav_clearance : R.dimen.page_content_tail_gap);
        if (present && nav.isLaidOut() && nav.getHeight() > 0) {
            android.view.ViewGroup.MarginLayoutParams params =
                    (android.view.ViewGroup.MarginLayoutParams) nav.getLayoutParams();
            clearance = nav.getHeight() + params.bottomMargin
                    + getResources().getDimensionPixelSize(R.dimen.page_content_tail_gap);
        }
        content.setPaddingRelative(content.getPaddingStart(), content.getPaddingTop(), content.getPaddingEnd(), clearance);
        back.setEnabled(secondary);
    }

    private void move(Page page) {
        Page previous = destination;
        clearEffectClock();
        if (editor != null) editor.dismissChoice();
        dismissDialog();
        cancelIconPick();
        destination = page;
        displayedHome = null;
        purchaseHistoryPage = 0;
        balanceHistoryPage = 0;
        inventoryPage = 0;
        editor = null;
        restoredDraft = null;
        if (page != Page.EDITOR) itemId = null;
        resetPagePosition();
        body.removeAllViews();
        if (displayed != null && page != Page.HOME && (page != Page.HISTORY || previous != Page.HOME)) {
            configureHeader();
            renderPerson(displayed);
        }
        refresh();
    }

    private void backPage() {
        switch (destination) {
            case EDITOR -> move(Page.SHOP);
            case HISTORY -> move(dom && !singleSub && !demoRoute ? Page.SUB : Page.HOME);
            case INVENTORY, CATALOG -> move(Page.HOME);
            case SHOP -> move(singleSub || demoRoute ? Page.HOME : Page.SUB);
            case SUB -> showSectionHome();
            case HOME -> { if (demoRoute) finish(); }
        }
    }

    private void renderDomHome(DomHome home) {
        if (home.sole() != null) {
            if (!home.sole().equals(selected) || !selectedDemoGeneration.equals(home.demoGeneration()))
                dismissDialog();
            selected = home.sole();
            selectedDemoGeneration = home.demoGeneration();
            displayed = home.state();
            singleSub = true;
            configureHeader();
            renderPerson(displayed);
        } else {
            if (singleSub) dismissDialog();
            selected = null;
            selectedDemoGeneration = "";
            displayed = null;
            singleSub = false;
            configureHeader();
            renderRoster(home.rows());
        }
    }

    private void renderRoster(List<RosterRow> roster) {
        clearEffectClock();
        body.removeAllViews();
        LinearLayout queue = null;
        for (RosterRow row : roster) {
            if (!row.state().supported()) continue;
            for (Request request : row.state().requests()) {
                if (request.status() != Status.PENDING) continue;
                if (queue == null) {
                    queue = PersonUi.card(body);
                    queue.setBackgroundResource(R.drawable.bg_points_attention);
                    OverviewUi.homeHeader(queue, R.string.points_review);
                }
                String caption = request.itemUse() ? row.state().name()
                        : getString(R.string.points_review_summary, row.state().name(), request.item().price());
                PointsViews.row(queue, PointsViews.avatar(this, row.state().name()), request.item().title(),
                        caption, "",
                        () -> open(row));
            }
        }
        PointsViews.section(body, R.string.role_your_subs);
        if (roster.isEmpty()) {
            PersonUi.text(body, getString(R.string.points_no_subs), false).setTag("points_empty_roster");
            if (People.connectionUi() != null)
                PointsViews.action(body, R.string.role_add_sub, () -> {
                    com.subhub.app.people.ConnectionUi connection = People.connectionUi();
                    if (connection != null && domAllowed(this)) connection.openPairing(this, true);
                }, true);
            return;
        }
        for (RosterRow row : roster) {
            RosterSummary state = row.state();
            PointsViews.row(PersonUi.card(body), PointsViews.avatar(this, state.name()), state.name(),
                    state.supported() ? balanceCaption(state.available(), state.held()) : getString(R.string.points_update_peer), "",
                    () -> open(row)).setTag("points_sub:" + row.id().value());
        }
    }

    private void open(RosterRow row) {
        if (!domAllowed(this)) return;
        selected = row.id();
        selectedDemoGeneration = row.demoGeneration();
        // Revalidate the generation before showing this Sub's balance or allowing a decision.
        displayed = null;
        move(Page.SUB);
    }

    private void renderPerson(ViewState state) {
        clearEffectClock();
        body.removeAllViews();
        if (!state.supported()) {
            cancelIconPick();
            preserveDraft();
            PersonUi.text(body, getString(!dom && state.name().isEmpty()
                    ? R.string.points_pair_to_start : R.string.points_update_peer), false);
            return;
        }
        switch (destination) {
            case HOME -> {
                if (dom) renderDomSub(state); else renderSub(state);
            }
            case SUB -> renderDomSub(state);
            case HISTORY -> renderHistory(state);
            case INVENTORY -> renderInventory(state);
            case CATALOG -> {
                if (!dom) shopCard(state, false);
            }
            case SHOP -> renderShop(state);
            case EDITOR -> renderEditor(state);
        }
    }

    private void renderSub(ViewState state) {
        balance(state);
        renderInventoryCards(state, true);
        shopCard(state, true);
        recentActivity(state);
    }

    private void shopCard(ViewState state, boolean preview) {
        LinearLayout card = PersonUi.card(body);
        card.setTag(preview ? "points_shop_preview" : "points_shop_catalog");
        if (preview) OverviewUi.homeHeader(card, R.string.points_shop)
                .action(R.string.points_open_shop, () -> move(Page.CATALOG))
                .setTag("points_open_shop");
        if (state.items().isEmpty()) {
            PersonUi.text(card, getString(R.string.points_no_items), false).setTag("points_empty_shop");
            return;
        }
        List<Item> effects = new ArrayList<>(), items = new ArrayList<>();
        for (Item item : state.items()) {
            (item.effect() == Effect.CUSTOM ? items : effects).add(item);
        }
        int effectRows = preview ? Math.min(SHOP_PREVIEW_ROWS, effects.size()) : effects.size();
        int itemRows = preview ? Math.min(SHOP_PREVIEW_ROWS - effectRows, items.size()) : items.size();
        if (effectRows > 0) appendShopSection(card, state, R.string.points_inventory_effects,
                "points_shop_effects", effects.subList(0, effectRows));
        if (itemRows > 0) {
            if (effectRows > 0) OverviewUi.divider(card);
            appendShopSection(card, state, R.string.points_inventory_items,
                    "points_shop_items", items.subList(0, itemRows));
        }
    }

    private void appendShopSection(LinearLayout card, ViewState state, @StringRes int heading,
            String tag, List<Item> rows) {
        cardSectionHeading(card, heading, tag);
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) OverviewUi.divider(card);
            Item item = rows.get(i);
            itemRow(card, item, state, () -> buySheet(item, state));
        }
    }

    private void renderInventory(ViewState state) {
        if (dom) return;
        renderInventoryCards(state, false);
        pendingRequests(state, false);
    }

    private void renderInventoryCards(ViewState state, boolean preview) {
        long now = System.currentTimeMillis();
        List<InventoryRow> effects = new ArrayList<>(), items = new ArrayList<>();
        for (InventoryRow row : state.inventory()) {
            if (row.item().effect() != Effect.TIMED_EFFECT) {
                items.add(row);
                continue;
            }
            List<Long> active = row.expiresAt().stream().filter(expiry -> expiry > now).collect(Collectors.toList());
            if (!active.isEmpty()) {
                nextEffectExpiry = Math.min(nextEffectExpiry, active.get(0));
                effects.add(new InventoryRow(row.copyId(), row.item(), active.size(), active));
            }
        }
        effects.sort(Comparator.comparingLong(row -> row.expiresAt().get(0)));
        List<InventoryRow> sorted = new ArrayList<>(effects);
        sorted.addAll(items);
        int first = 0;
        List<InventoryRow> rows = sorted;
        if (preview) rows = sorted.subList(0, Math.min(INVENTORY_PREVIEW_ROWS, sorted.size()));
        else if (!sorted.isEmpty()) {
            inventoryPage = Math.min(inventoryPage, (sorted.size() - 1) / HISTORY_ROWS);
            pageControls(Page.INVENTORY, inventoryPage, sorted.size(), page -> inventoryPage = page);
            first = inventoryPage * HISTORY_ROWS;
            rows = historyPage(sorted, inventoryPage);
        }
        LinearLayout card = PersonUi.card(body);
        card.setTag(preview ? "points_inventory_preview" : "points_inventory");
        if (preview) OverviewUi.homeHeader(card, R.string.points_inventory)
                .action(R.string.points_open_inventory, () -> move(Page.INVENTORY))
                .setTag("points_open_inventory");
        if (rows.isEmpty()) PersonUi.text(card, getString(R.string.points_inventory_empty), false);
        int effectRows = Math.max(0, Math.min(rows.size(), effects.size() - first));
        if (effectRows > 0) appendInventorySection(card, state, R.string.points_inventory_effects,
                "points_inventory_effects", rows.subList(0, effectRows), preview);
        if (effectRows < rows.size()) {
            if (effectRows > 0) OverviewUi.divider(card);
            appendInventorySection(card, state, R.string.points_inventory_items,
                    "points_inventory_items", rows.subList(effectRows, rows.size()), preview);
        }
        updateEffectClock(now);
    }

    private void appendInventorySection(LinearLayout card, ViewState state, @StringRes int heading,
            String tag, List<InventoryRow> rows, boolean preview) {
        cardSectionHeading(card, heading, tag);
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) OverviewUi.divider(card);
            InventoryRow owned = rows.get(i);
            Item item = owned.item();
            if (item.effect() == Effect.TIMED_EFFECT) {
                appendEffectRow(card, state, owned, preview);
                continue;
            }
            String effect = PointsViews.effectSummary(this, item, state);
            String detail = effect.isEmpty() ? item.description() : effect;
            String count = getString(R.string.points_inventory_quantity, owned.count());
            LinearLayout row = PointsViews.row(card, itemTile(item, state),
                    item.title(), detail, count, null);
            row.setTag("points_inventory_item:" + owned.copyId());
            PersonId target = targetPerson();
            PointsRepository source = repository;
            PointsViews.rowAction(card, row,
                    item.approvalRequired() ? R.string.points_request_use : R.string.points_use,
                    data.isPending("points-write") ? null : () -> write(() -> source.use(target, owned), null),
                    !item.approvalRequired()).setTag("points_use:" + owned.copyId());
        }
    }

    private void cardSectionHeading(LinearLayout card, @StringRes int heading, String tag) {
        TextView subheading = PersonUi.text(card, getString(heading), true);
        com.subhub.app.util.UiIdentity.textSize(subheading, R.dimen.ui_text_body);
        subheading.setTag(tag);
    }

    private void appendEffectRow(LinearLayout card, ViewState state, InventoryRow owned, boolean preview) {
        Item item = owned.item();
        String count = owned.count() > 1 ? getString(R.string.points_inventory_quantity, owned.count()) : "";
        PointsViews.DurationTile tile = PointsViews.durationTile(itemTile(item, state));
        LinearLayout row = PointsViews.row(card, tile.view(),
                item.title(), item.description(), count, null, copy -> {
                    int timers = preview ? 1 : owned.expiresAt().size();
                    for (int i = 0; i < timers; i++) {
                        TextView line = PointsViews.effectExpiryLine(copy);
                        line.setTag("points_effect_expiry:" + item.id() + ":" + i);
                        effectClocks.add(new EffectClock(line, i == 0 ? tile.badge() : null, owned.expiresAt().get(i)));
                    }
                });
        row.setTag("points_inventory_effect:" + item.id());
        row.setGravity(Gravity.TOP);
        if (owned.count() > 1) row.getChildAt(row.getChildCount() - 1).setTag("points_effect_quantity:" + item.id());
    }

    private void clearEffectClock() {
        main.removeCallbacks(refreshEffectClock);
        effectClocks.clear();
        nextEffectExpiry = Long.MAX_VALUE;
    }

    private void refreshEffectClock() {
        if (displayed == null || repository == null || !current(false, repositoryRevision, selectedDemoGeneration)
                || displayedPeerRevision != repository.peerRevision()) {
            clearEffectClock();
            return;
        }
        long now = System.currentTimeMillis();
        if (now >= nextEffectExpiry) {
            renderPage(() -> renderPerson(displayed));
            observeRefresh.run();
        } else updateEffectClock(now);
    }

    private void updateEffectClock(long now) {
        if (nextEffectExpiry == Long.MAX_VALUE || !foreground) return;
        long delay = nextEffectExpiry - now;
        for (EffectClock timer : effectClocks) {
            long remaining = timer.expiresAt() - now;
            timer.line().setText(PointsViews.effectExpiry(this, remaining));
            if (timer.badge() != null) {
                PointsViews.DurationBadge badge = PointsViews.durationBadge(this, remaining);
                timer.badge().setText(badge.label());
                delay = Math.min(delay, badge.nextChangeMillis());
            }
            long untilNextMinute = remaining % MINUTE_MILLIS;
            delay = Math.min(delay, untilNextMinute == 0 ? MINUTE_MILLIS : untilNextMinute);
        }
        main.postDelayed(refreshEffectClock, delay);
    }

    private void renderDomSub(ViewState state) {
        balance(state);
        boolean enabled = !data.isPending("points-write");
        LinearLayout adjustments = PointsViews.twoActions(body, R.string.points_add_points,
                enabled ? () -> adjustment(false) : null, R.string.points_remove_points,
                enabled ? () -> adjustment(true) : null, false);
        adjustments.setTag("points_add_adjustment");
        PointsViews.action(body, R.string.points_manage_shop, () -> move(Page.SHOP), false);
        if (PersonId.INTERNAL.equals(selected)) {
            long revision = ControllerPinManager.domWorkspaceRevision();
            String generation = selectedDemoGeneration;
            PointsViews.action(body, R.string.points_view_as_sub,
                    () -> DummySubPreview.openPointsSub(this, generation, revision), false);
        }

        pendingRequests(state, true);
        recentActivity(state);
    }

    private void pendingRequests(ViewState state, boolean review) {
        List<Request> pending = requests(state, true).stream().filter(request -> !request.waitingPurchase())
                .collect(Collectors.toList());
        if (pending.isEmpty() && !review) return;
        LinearLayout card = PersonUi.card(body);
        card.setTag("points_pending_requests");
        boolean legacy = pending.stream().anyMatch(request -> !request.itemUse());
        OverviewUi.homeHeader(card, legacy ? R.string.points_pending : R.string.points_pending_uses);
        if (pending.isEmpty()) PersonUi.text(card, getString(R.string.points_no_pending), false);
        for (int i = 0; i < pending.size(); i++) {
            if (i > 0) OverviewUi.divider(card);
            LinearLayout request = PersonUi.column(this);
            card.addView(request, new LinearLayout.LayoutParams(-1, -2));
            requestDetails(request, pending.get(i), state, review);
        }
    }

    private void recentActivity(ViewState state) {
        LinearLayout card = PersonUi.card(body);
        card.setTag("points_recent_activity");
        List<Entry> history = state.history().stream().filter(PointsRepository::visibleHistoryEntry).limit(3)
                .collect(Collectors.toList());
        boolean hasActivity = !history.isEmpty() || state.requests().stream()
                .anyMatch(request -> request.waitingPurchase() || !request.isOpen());
        OverviewUi.HomeHeader header = OverviewUi.homeHeader(card, R.string.overview_activity);
        if (hasActivity)
            header.action(R.string.view_activity, () -> move(Page.HISTORY)).setTag("points_view_activity");
        for (Request request : state.requests()) {
            if (request.waitingPurchase()) PointsViews.row(card, itemTile(request.item(), state), request.item().title(),
                    getString(R.string.points_purchase_waiting), "", null);
        }
        for (Entry row : history) entry(card, row, state, false);
        if (!hasActivity) PersonUi.text(card, getString(R.string.points_no_history), false);
    }

    private void balance(ViewState state) {
        SummaryCounterCard.Counter available = new SummaryCounterCard.Counter(
                getString(R.string.points_balance_number, state.available()), R.string.points_available);
        List<SummaryCounterCard.Counter> counters = new ArrayList<>();
        counters.add(available);
        if (dom || state.held() > 0) counters.add(new SummaryCounterCard.Counter(
                getString(R.string.points_balance_number, state.held()), R.string.points_held));
        if (!dom) counters.add(new SummaryCounterCard.Counter(
                getString(R.string.points_balance_number, state.spent()), R.string.points_spent));
        SummaryCounterCard.add(body, "points_counts", counters.toArray(new SummaryCounterCard.Counter[0]))
                .setTag("points_balance");
    }

    private void renderShop(ViewState state) {
        PointsViews.action(body, R.string.points_add_item, () -> edit(null), true);
        List<Item> items = state.items();
        if (items.isEmpty()) {
            PersonUi.text(body, getString(R.string.points_no_items), false).setTag("points_empty_shop");
            return;
        }
        LinearLayout list = PersonUi.column(this);
        list.setTag("points_shop_order");
        body.addView(list, new LinearLayout.LayoutParams(-1, -2));
        PersonId target = selected;
        long workspace = repositoryRevision;
        String generation = selectedDemoGeneration;
        PointsRepository source = repository;
        List<String> expectedOrder = items.stream().map(Item::id).collect(Collectors.toList());
        PageScrollView viewport = findViewById(R.id.role_page_scroll);
        PointsShopOrder reorder = items.size() < 2 ? null : new PointsShopOrder(viewport, list, expectedOrder,
                () -> destination == Page.SHOP && displayed == state && Objects.equals(selected, target)
                        && source == repository && displayedPeerRevision == source.peerRevision()
                        && current(true, workspace, generation) && !data.isPending("points-write"),
                order -> {
                    // Repaint real storage even if the move preview is rejected by a concurrent shop edit.
                    displayed = null;
                    write(() -> source.reorderItems(target, expectedOrder, order), null);
                });
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            LinearLayout card = PersonUi.card(list);
            LinearLayout row = itemRow(card, item, state, () -> edit(item));
            if (reorder != null) reorder.addHandle(card, row, item, i);
        }
    }

    private LinearLayout itemRow(LinearLayout parent, Item item, ViewState state, Runnable action) {
        String description = item.description().trim().isEmpty()
                ? PointsViews.effectSummary(this, item, state) : item.description();
        LinearLayout row = PointsViews.row(parent, shopItemTile(item, state),
                item.title(), description, getString(R.string.points_price_short, item.price()), action);
        row.setTag("points_item:" + item.id());
        return row;
    }

    private ImageView itemTile(Item item, ViewState state) {
        return PointsViews.iconTile(this, item.icon(), state.shopIcons().get(item.id()));
    }

    private View shopItemTile(Item item, ViewState state) {
        ImageView icon = itemTile(item, state);
        if (item.minutes() <= 0 || item.effect() == Effect.CUSTOM || item.effect() == Effect.TASK_FORGIVENESS) return icon;
        PointsViews.DurationTile tile = PointsViews.durationTile(icon);
        tile.badge().setText(PointsViews.durationBadge(this, item.minutes() * MINUTE_MILLIS).label());
        return tile.view();
    }

    private void renderHistory(ViewState state) {
        List<Request> closed = requests(state, false).stream().filter(request -> !request.itemUse())
                .collect(Collectors.toList());
        if (!closed.isEmpty()) {
            PointsViews.section(body, R.string.points_purchase_history);
            purchaseHistoryPage = Math.min(purchaseHistoryPage, (closed.size() - 1) / HISTORY_ROWS);
            pageControls(Page.HISTORY, purchaseHistoryPage, closed.size(), page -> purchaseHistoryPage = page);
            for (Request request : historyPage(closed, purchaseHistoryPage))
                requestDetails(PersonUi.card(body), request, state, false);
        }
        List<Entry> history = visibleHistory(state);
        if (!history.isEmpty()) {
            balanceHistoryPage = Math.min(balanceHistoryPage, (history.size() - 1) / HISTORY_ROWS);
            pageControls(Page.HISTORY, balanceHistoryPage, history.size(), page -> balanceHistoryPage = page);
            LinearLayout activity = PersonUi.card(body);
            activity.setTag("points_balance_history");
            OverviewUi.homeHeader(activity, R.string.points_recent_activity);
            for (Entry entry : historyPage(history, balanceHistoryPage)) entry(activity, entry, state, true);
        }
        if (closed.isEmpty() && history.isEmpty()) PersonUi.text(body, getString(R.string.points_no_history), false);
    }

    private static List<Entry> visibleHistory(ViewState state) {
        return state.history().stream().filter(PointsRepository::visibleHistoryEntry).collect(Collectors.toList());
    }

    private static <T> List<T> historyPage(List<T> rows, int page) {
        int first = page * HISTORY_ROWS;
        return rows.subList(first, Math.min(first + HISTORY_ROWS, rows.size()));
    }

    private void pageControls(Page section, int page, int count, java.util.function.IntConsumer select) {
        if (page > 0) PointsViews.action(body, R.string.journal_previous,
                () -> changePageIndex(section, select, page - 1), false);
        if ((page + 1) * HISTORY_ROWS < count)
            PointsViews.action(body, R.string.journal_next, () -> changePageIndex(section, select, page + 1), false);
    }

    private void changePageIndex(Page section, java.util.function.IntConsumer select, int page) {
        if (destination != section || displayed == null) return;
        select.accept(page);
        renderPage(() -> renderPerson(displayed));
    }

    private void entry(LinearLayout parent, Entry entry, ViewState state, boolean history) {
        String amount = entry.points() == 0 ? "" : getString(
                entry.points() < 0 ? R.string.points_debit_short : R.string.points_credit_short,
                Math.abs(entry.points()));
        InventoryEvent event = entry.inventory();
        String time = shortTime(entry.at());
        String detail = time;
        if (event != null) {
            int status = switch (event.kind()) {
                case PURCHASED -> R.string.points_purchased;
                case PURCHASE_FAILED -> R.string.points_purchase_failed;
                case USED -> state.returnedUses().contains(event.useId())
                        ? R.string.points_returned : R.string.points_used;
                case USE_DENIED -> R.string.points_status_denied;
                case USE_CANCELLED -> R.string.points_status_cancelled;
                case USE_FAILED -> R.string.points_use_failed;
                case RETURNED -> R.string.points_returned;
            };
            detail = getString(R.string.points_activity_at, getString(status), time);
        }
        if (!TextUtils.isEmpty(entry.detail())) detail = event == null
                ? entry.detail() + "\n" + detail : detail + "\n" + entry.detail();
        View tile = event == null || event.item() == null ? null : itemTile(event.item(), state);
        PointsViews.row(parent, tile, entry.label(), detail, amount, null);
        if (history && dom && event != null && event.kind() == ActivityKind.USED
                && event.item() != null && event.item().effect() == Effect.CUSTOM
                && !state.returnedUses().contains(event.useId())) {
            PersonId target = selected;
            PointsRepository source = repository;
            PointsViews.action(parent, R.string.points_return_to_inventory,
                    data.isPending("points-write") ? null : () -> write(() -> source.returnUse(target, event.useId()), null),
                    false).setTag("points_return_use:" + event.useId());
        }
    }

    private void requestDetails(LinearLayout card, Request request, ViewState state, boolean review) {
        Item item = request.item();
        String status = request.itemUse() && request.status() == Status.APPLYING && !item.approvalRequired()
                ? getString(R.string.points_use_applying) : getString(statusLabel(request.status()));
        PointsViews.row(card, itemTile(item, state),
                item.title(), status, request.itemUse() ? "" : getString(R.string.points_price_short, item.price()), null);
        if (request.isOpen()) {
            String description = PointsViews.effectSummary(this, item, state);
            PersonUi.text(card, description.isEmpty() ? item.description() : description, false);
        }
        if (!TextUtils.isEmpty(request.detail())) {
            String detail = request.item().effect() == Effect.APP_TIME && request.detail().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                    ? getString(R.string.points_effect_day, dateLabel(request.detail())) : request.detail();
            PersonUi.text(card, detail, false);
        }
        if (request.at() > 0) PersonUi.text(card, shortTime(request.at()), false);
        if (review && request.status() == Status.PENDING) {
            PersonId target = selected;
            PointsRepository source = repository;
            boolean enabled = !data.isPending("points-write");
            PointsViews.twoActions(card, R.string.points_deny,
                    enabled ? () -> write(() -> source.decide(target, request.id(), false), null) : null,
                    R.string.points_approve,
                    enabled ? () -> write(() -> source.decide(target, request.id(), true), null) : null, true);
        } else if (request.cancelable()) {
            PersonId target = targetPerson();
            PointsRepository source = repository;
            boolean enabled = !data.isPending("points-write");
            PointsViews.action(card, R.string.points_cancel_request,
                    enabled ? () -> write(() -> source.cancel(target, request.id()), null) : null, false)
                    .setTag("points_cancel_request:" + request.id());
        }
        card.setTag("points_request:" + request.id());
    }

    private void buySheet(Item item, ViewState state) {
        if (actingAsDom() || data.isPending("points-write") || activeDialog != null) return;
        PersonId target = targetPerson();
        LinearLayout content = PersonUi.column(this);
        content.setBackgroundResource(R.drawable.bg_arrangement_sheet);
        int padding = PersonUi.dp(this, 20);
        content.setPaddingRelative(padding, padding, padding, padding);
        PointsViews.row(content, shopItemTile(item, state), item.title(),
                getString(R.string.points_amount, item.price()), "", null);
        if (!item.description().trim().isEmpty()) PersonUi.text(content, item.description(), false);
        String effect = PointsViews.effectSummary(this, item, state);
        if (!effect.isEmpty()) PersonUi.text(content, effect, false);
        long after = state.available() - item.price();
        String note = getString(after < 0 ? R.string.points_insufficient : R.string.points_purchase_balance, Math.abs(after));
        PointsRepository source = repository;
        boolean approval = item.effect() == Effect.TIMED_EFFECT && item.approvalRequired();
        PointsViews.purchaseAction(content, approval ? R.string.points_request_purchase : R.string.points_buy,
                note, after >= 0, () -> {
                    dismissDialog();
                    write(approval ? () -> source.request(target, item, "") : () -> source.buy(target, item), null);
                });
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content, new android.widget.FrameLayout.LayoutParams(-1, -2));
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(scroll);
        dialog.setCanceledOnTouchOutside(true);
        monitorDialog(dialog);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.BOTTOM);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(.58f);
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }

    private void adjustment(boolean remove) {
        if (!actingAsDom() || data.isPending("points-write") || activeDialog != null) return;
        PersonId target = selected;
        LinearLayout form = PersonUi.column(this);
        form.setFocusableInTouchMode(true);
        form.requestFocus();
        int padding = PersonUi.dp(this, 20);
        form.setPaddingRelative(padding, 0, padding, padding);
        EditText amount = PointsItemEditor.input(form, remove ? R.string.points_remove_amount : R.string.points_grant_amount,
                InputType.TYPE_CLASS_NUMBER, 7, "");
        EditText reason = PointsItemEditor.input(form, R.string.points_adjust_reason,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, PointsItemEditor.MAX_REASON, "");
        amount.setTag("points_adjust_amount");
        reason.setTag("points_adjust_reason");
        int heading = remove ? R.string.points_remove_points : R.string.points_add_points;
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(heading).setView(scroll)
                .setPositiveButton(heading, null).setNegativeButton(android.R.string.cancel, null).create();
        monitorDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            int value = PointsItemEditor.positive(amount.getText().toString(), PointsItemEditor.MAX_POINTS);
            String reasonCopy = reason.getText().toString().trim();
            if (value == 0) {
                amount.setError(getString(R.string.points_grant_invalid));
                return;
            }
            if (reasonCopy.isEmpty()) {
                reason.setError(getString(R.string.points_reason_required));
                return;
            }
            dismissDialog();
            PointsRepository source = repository;
            write(() -> {
                if (remove) source.remove(target, value, reasonCopy);
                else source.grant(target, value, reasonCopy);
            }, null);
        });
    }

    private void edit(Item item) {
        if (!actingAsDom()) return;
        itemId = item == null ? null : item.id();
        move(Page.EDITOR);
    }

    private Item editorItem(ViewState state) {
        for (Item item : state.items()) if (item.id().equals(itemId)) return item;
        return null;
    }

    private void renderEditor(ViewState state) {
        Item match = itemId == null ? null : editorItem(state);
        if (itemId != null && match == null) {
            cancelIconPick();
            if (editor != null) editor.dismissChoice();
            editor = null;
            restoredDraft = null;
            PersonUi.text(body, getString(R.string.points_item_archived), false);
            return;
        }
        PersonId target = selected;
        PointsRepository source = repository;
        editor = new PointsItemEditor(body, state, match, restoredDraft,
                (item, image) -> write(image == null ? () -> source.saveItem(target, item)
                        : () -> source.saveItem(target, item, image), Page.SHOP), this::archiveItem, this::pickIcon);
        updateEditorBusy();
        restoredDraft = null;
    }

    private void pickIcon() {
        if (!foreground || editor == null || selected == null || repository == null || pendingIconPick != null
                || data.isPending("points-write")) return;
        IconPick pick = new IconPick(selected, itemId, selectedDemoGeneration, repositoryRevision, displayedPeerRevision);
        if (!isCurrentIconPick(pick)) return;
        pendingIconPick = pick;
        updateEditorBusy();
        try {
            iconPicker.launch(new String[]{ "image/*" });
        } catch (ActivityNotFoundException unavailable) {
            finishIconImport(pick, null);
        }
    }

    private void acceptIconPickerResult(Uri uri) {
        if (uri == null || !isCurrentIconPick(pendingIconPick)) {
            cancelIconPick();
            return;
        }
        pendingIconUri = uri;
        beginIconImport();
    }

    private void beginIconImport() {
        if (data == null || data.isPending(ICON_IMPORT) || pendingIconUri == null) return;
        IconPick pick = pendingIconPick;
        if (!isCurrentIconPick(pick)) {
            cancelIconPick();
            return;
        }
        Context app = getApplicationContext();
        Uri source = pendingIconUri;
        data.load(ICON_IMPORT, () -> {
            requireRole(app, true, pick.workspace(), pick.generation());
            return PointsIconImage.importImage(app, source);
        }, image -> finishIconImport(pick, image), failure -> finishIconImport(pick, null));
    }

    private void finishIconImport(IconPick pick, String image) {
        if (pendingIconPick != pick) return;
        boolean current = isCurrentIconPick(pick);
        cancelIconPick();
        if (!current) return;
        if (TextUtils.isEmpty(image)) Toast.makeText(this, R.string.points_icon_image_failed, Toast.LENGTH_SHORT).show();
        else if (editor != null) editor.setCustomIcon(image);
        else if (restoredDraft != null) restoredDraft.putString(PointsItemEditor.CUSTOM_ICON_EDIT, image);
    }

    private boolean isCurrentIconPick(IconPick pick) {
        return pick != null && !isFinishing() && destination == Page.EDITOR && dom && actingAsDom()
                && pick.person().equals(selected) && Objects.equals(pick.item(), itemId)
                && pick.generation().equals(selectedDemoGeneration)
                && pick.workspace() == ControllerPinManager.domWorkspaceRevision()
                && (pick.generation().isEmpty() || DummySubPreview.current(this, pick.generation(), pick.workspace()))
                && pick.peers() == RemoteFeature.get(this).store.pointsPresentationRevision();
    }

    private void cancelIconPick() {
        if (pendingIconPick == null) return;
        pendingIconPick = null;
        pendingIconUri = null;
        data.cancel(ICON_IMPORT);
        updateEditorBusy();
    }

    private void updateEditorBusy() {
        if (editor != null) editor.busy(pendingIconPick != null || data.isPending("points-write"));
    }

    private void archiveItem() {
        if (itemId == null || data.isPending("points-write") || activeDialog != null) return;
        PersonId target = selected;
        String archived = itemId;
        PointsRepository source = repository;
        monitorDialog(new AlertDialog.Builder(this).setTitle(R.string.points_archive_item)
                .setMessage(R.string.points_archive_prompt).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.points_archive_item,
                        (ignored, which) -> write(() -> source.archiveItem(target, archived), Page.SHOP)).create());
    }

    private void write(Runnable work, Page after) {
        if (!foreground || data.isPending("points-write")) return;
        Context app = getApplicationContext();
        boolean expectedDom = dom;
        long revision = ControllerPinManager.domWorkspaceRevision();
        PersonId target = selected;
        Page from = destination;
        String demoGeneration = selectedDemoGeneration;
        if (!current(expectedDom, revision, demoGeneration)) return;
        if (editor != null) editor.busy(true);
        data.loadSerial("points-write", () -> {
            requireRole(app, expectedDom, revision, demoGeneration);
            work.run();
            return null;
        }, result -> {
            if (!current(expectedDom, revision, demoGeneration)) return;
            updateEditorBusy();
            if (after != null && destination == from && Objects.equals(target, selected)) move(after);
            else refresh();
        }, failure -> {
            if (!current(expectedDom, revision, demoGeneration)) return;
            updateEditorBusy();
            Toast.makeText(this, R.string.points_action_failed, Toast.LENGTH_LONG).show();
            refresh();
        });
        if (dom && (destination == Page.SUB || destination == Page.HOME && (singleSub || demoRoute))
                && displayed != null) {
            displayedWritePending = true;
            renderPage(() -> renderPerson(displayed));
        }
    }

    private void monitorDialog(Dialog dialog) {
        dialog.setOnDismissListener(ignored -> { if (activeDialog == dialog) activeDialog = null; });
        activeDialog = dialog;
        dialog.show();
    }

    private void dismissDialog() {
        if (activeDialog != null) activeDialog.dismiss();
        activeDialog = null;
    }

    private static boolean domAllowed(Context app) {
        return DeviceRolePreferences.supportsDom(app) && DeviceRolePreferences.isDomWorkspace(app)
                && ControllerPinManager.isDomWorkspaceUnlocked();
    }

    private PersonId targetPerson() {
        return demoRoute || dom ? selected : PersonId.LOCAL;
    }

    private boolean actingAsDom() {
        return !demoSubView && domAllowed(this);
    }

    private static void requireRole(Context app, boolean expectedDom, long revision, String demoGeneration) {
        boolean allowed = !demoGeneration.isEmpty()
                ? DummySubPreview.current(app, demoGeneration, revision)
                : expectedDom ? domAllowed(app) && revision == ControllerPinManager.domWorkspaceRevision()
                : !domAllowed(app) && DeviceRolePreferences.supportsSub(app);
        if (!allowed) throw new IllegalStateException("Points workspace changed");
    }

    private boolean current(boolean expectedDom, long revision, String demoGeneration) {
        return foreground && !isFinishing() && dom == expectedDom && actingAsDom() == expectedDom
                && (!demoRoute || DummySubPreview.isAllowed(this))
                && (expectedDom || demoSubView || DeviceRolePreferences.supportsSub(this))
                && (!expectedDom || revision == ControllerPinManager.domWorkspaceRevision())
                && (demoGeneration.isEmpty() || DummySubPreview.current(this, demoGeneration, revision));
    }

    private String balanceCaption(long available, long held) {
        return held == 0 ? getString(R.string.points_available_summary, available)
                : getString(R.string.points_held_summary, available, held);
    }

    private static List<Request> requests(ViewState state, boolean open) {
        List<Request> sorted = new ArrayList<>();
        for (Request request : state.requests()) if (request.isOpen() == open) sorted.add(request);
        return sorted;
    }

    private static int statusLabel(Status status) {
        return switch (status) {
            case QUEUED -> R.string.points_status_queued;
            case PENDING -> R.string.points_status_pending;
            case CANCELLING -> R.string.points_status_cancelling;
            case APPLYING -> R.string.points_status_applying;
            case APPROVED -> R.string.points_status_approved;
            case DENIED -> R.string.points_status_denied;
            case CANCELLED -> R.string.points_status_cancelled;
            case FAILED -> R.string.points_status_failed;
        };
    }

    private String dateLabel(String isoDay) {
        try {
            return java.time.LocalDate.parse(isoDay).format(java.time.format.DateTimeFormatter
                    .ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
                    .withLocale(getResources().getConfiguration().getLocales().get(0)));
        } catch (java.time.format.DateTimeParseException invalidDay) {
            return isoDay;
        }
    }

    private String shortTime(long at) {
        if (at <= 0) return "";
        return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT,
                getResources().getConfiguration().getLocales().get(0)).format(new Date(at));
    }
}
