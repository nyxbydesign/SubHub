package com.subhub.app.points;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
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
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AlertDialog;

import com.subhub.app.R;
import com.subhub.app.people.People;
import com.subhub.app.people.PersonId;
import com.subhub.app.people.PersonUi;
import com.subhub.app.people.RolePage;
import com.subhub.app.points.PointsRepository.Effect;
import com.subhub.app.points.PointsRepository.Entry;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.points.PointsRepository.Request;
import com.subhub.app.points.PointsRepository.Status;
import com.subhub.app.points.PointsRepository.ViewState;
import com.subhub.app.remote.RemoteUi;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.util.PrimaryHeader;
import com.subhub.app.util.SubHubNavigation;
import com.subhub.app.util.UiIdentity;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Objects;

/** Role-scoped shop, review queue, and point history. */
public final class PointsActivity extends RolePage {
    private enum Page { HOME, SUB, SHOP, EDITOR, HISTORY }
    private record RosterRow(PersonId id, ViewState state) {}

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable observeRefresh = this::refresh;
    private final OnBackPressedCallback back = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() { backPage(); }
    };
    private PointsRepository repository;
    private final List<AutoCloseable> observations = new ArrayList<>();
    private PersonId selected;
    private Page destination = Page.HOME;
    private ViewState displayed;
    private String itemId;
    private Bundle restoredDraft;
    private PointsItemEditor editor;
    private Dialog activeDialog;
    private boolean foreground;
    private boolean dom, singleSub;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        page(R.string.points_title, SubHubNavigation.Screen.POINTS, false);
        repository = new PointsRepository(getApplicationContext());
        dom = domAllowed(this);
        if (state != null && state.getBoolean("points_dom") == dom) {
            destination = Page.valueOf(state.getString("points_page", Page.HOME.name()));
            String person = state.getString("points_person");
            if (person != null) selected = new PersonId(person);
            itemId = state.getString("points_item");
            singleSub = state.getBoolean("points_single_sub");
            restoredDraft = state.getBundle("points_editor");
        }
        getOnBackPressedDispatcher().addCallback(this, back);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("points_dom", dom);
        state.putString("points_page", destination.name());
        state.putBoolean("points_single_sub", singleSub);
        if (selected != null) state.putString("points_person", selected.value());
        if (itemId != null) state.putString("points_item", itemId);
        if (editor != null || restoredDraft != null)
            state.putBundle("points_editor", editor != null ? editor.draft() : restoredDraft);
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        boolean nextDom = domAllowed(this);
        if (dom != nextDom) clearSelection();
        dom = nextDom;
        foreground = true;
        super.onResume();
        if (isFinishing()) return;
        observations.add(repository.observe(this::scheduleRefresh));
        observations.add(RemoteUi.observePresence(this::scheduleRefresh));
        observations.add(ControllerPinManager.observeSession(this::scheduleRefresh));
    }

    @Override protected void onPause() {
        foreground = false;
        for (AutoCloseable observation : observations) {
            try { observation.close(); }
            catch (Exception ignored) { android.util.Log.w("Points", "Could not close points observer"); }
        }
        observations.clear();
        main.removeCallbacks(observeRefresh);
        data.cancel("points-read");
        dismissDialog();
        preserveDraft();
        rememberPagePosition();
        body.removeAllViews();
        displayed = null;
        super.onPause();
    }

    private void scheduleRefresh() {
        main.removeCallbacks(observeRefresh);
        main.post(observeRefresh);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra(SubHubNavigation.EXTRA_SECTION_HOME, false)) showSectionHome();
    }

    @Override public void showSectionHome() {
        clearSelection();
        move(Page.HOME);
    }

    private void clearSelection() {
        dismissDialog();
        if (editor != null) editor.dismissChoice();
        editor = null;
        restoredDraft = null;
        displayed = null;
        selected = null;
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
        boolean nowDom = domAllowed(this);
        if (dom != nowDom) {
            clearSelection();
            body.removeAllViews();
            dom = nowDom;
            SubHubNavigation.bind(this, findViewById(android.R.id.content), SubHubNavigation.Screen.POINTS);
        }
        configureHeader();
        Context app = getApplicationContext();
        boolean expectedDom = dom;
        long revision = ControllerPinManager.domWorkspaceRevision();
        PointsRepository source = repository;
        if (dom && destination == Page.HOME) {
            data.load("points-read", () -> {
                requireRole(app, true, revision);
                List<PersonId> roster = source.people();
                List<RosterRow> rows = new ArrayList<>();
                for (PersonId id : roster) rows.add(new RosterRow(id, source.state(id)));
                requireRole(app, true, revision);
                if (!roster.equals(source.people())) throw new IllegalStateException("Points roster changed");
                return rows;
            }, rows -> {
                if (current(true, revision)) renderPage(() -> renderDomHome(rows));
            }, failure -> showLoadFailure(true, revision));
            return;
        }
        if (!dom && !DeviceRolePreferences.supportsSub(this)) {
            body.removeAllViews();
            PersonUi.text(body, getString(R.string.points_unlock), false);
            return;
        }
        PersonId person = dom ? selected : PersonId.LOCAL;
        if (person == null) {
            showSectionHome();
            return;
        }
        data.load("points-read", () -> {
            requireRole(app, expectedDom, revision);
            return source.state(person);
        }, state -> {
            if (!current(expectedDom, revision)) return;
            displayed = state;
            configureHeader();
            boolean sameEditor = destination == Page.EDITOR && editor != null && state.supported();
            if (sameEditor) editor.update(state);
            else renderPage(() -> renderPerson(state));
        }, failure -> showLoadFailure(expectedDom, revision));
    }

    private void showLoadFailure(boolean expectedDom, long revision) {
        if (!current(expectedDom, revision)) return;
        displayed = null;
        preserveDraft();
        configureHeader();
        body.removeAllViews();
        PersonUi.text(body, getString(R.string.points_unavailable), false);
        PointsViews.action(body, R.string.role_retry, this::refresh, false);
    }

    private void configureHeader() {
        View root = findViewById(android.R.id.content);
        boolean secondary = destination != Page.HOME;
        View backView = PrimaryHeader.backButton(root);
        backView.setVisibility(secondary ? View.VISIBLE : View.GONE);
        backView.setOnClickListener(secondary ? view -> backPage() : null);
        TextView lock = PrimaryHeader.editLockButton(root);
        lock.setVisibility(secondary ? View.GONE : View.VISIBLE);
        if (!secondary) com.subhub.app.security.ControllerEditMode.renderButton(this, lock);
        View settings = root.findViewById(R.id.primary_header_settings);
        if (settings != null) settings.setVisibility(secondary ? View.GONE : View.VISIBLE);
        int heading = switch (destination) {
            case SHOP -> R.string.points_manage_shop;
            case HISTORY -> R.string.points_history;
            case EDITOR -> itemId == null ? R.string.points_add_item : R.string.points_edit_item;
            default -> R.string.points_title;
        };
        title(heading);
        if (displayed != null && dom) {
            if (destination == Page.SUB) ((TextView) root.findViewById(R.id.primary_header_title))
                    .setText(displayed.name());
            if (destination == Page.SHOP || destination == Page.HISTORY || destination == Page.EDITOR
                    || destination == Page.HOME && singleSub) {
                TextView subtitle = PrimaryHeader.subtitle(root);
                subtitle.setText(displayed.name());
                subtitle.setVisibility(View.VISIBLE);
            }
        }
        View nav = root.findViewById(R.id.bottom_navigation);
        boolean present = destination == Page.HOME || destination == Page.SUB;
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
        if (editor != null) editor.dismissChoice();
        dismissDialog();
        destination = page;
        editor = null;
        restoredDraft = null;
        if (page != Page.EDITOR) itemId = null;
        resetPagePosition();
        body.removeAllViews();
        if (displayed != null && page != Page.HOME) {
            configureHeader();
            renderPerson(displayed);
        }
        refresh();
    }

    private void backPage() {
        switch (destination) {
            case EDITOR -> move(Page.SHOP);
            case HISTORY -> move(dom && !singleSub ? Page.SUB : Page.HOME);
            case SHOP -> move(singleSub ? Page.HOME : Page.SUB);
            case SUB -> showSectionHome();
            case HOME -> { }
        }
    }

    private void renderDomHome(List<RosterRow> roster) {
        if (roster.size() == 1) {
            RosterRow row = roster.get(0);
            if (!row.id().equals(selected)) dismissDialog();
            selected = row.id();
            displayed = row.state();
            singleSub = true;
            configureHeader();
            renderPerson(displayed);
        } else {
            if (singleSub) dismissDialog();
            selected = null;
            displayed = null;
            singleSub = false;
            configureHeader();
            renderRoster(roster);
        }
    }

    private void renderRoster(List<RosterRow> roster) {
        body.removeAllViews();
        LinearLayout queue = null;
        for (RosterRow row : roster) {
            if (!row.state().supported()) continue;
            for (Request request : row.state().requests()) {
                if (request.status() != Status.PENDING) continue;
                if (queue == null) {
                    queue = PersonUi.card(body);
                    queue.setBackgroundResource(R.drawable.bg_points_attention);
                    PersonUi.text(queue, getString(R.string.points_review), true);
                }
                PointsViews.row(queue, PointsViews.avatar(this, row.state().name()), request.item().title(),
                        getString(R.string.points_review_summary, row.state().name(), request.item().price()), "",
                        () -> open(row));
            }
        }
        PointsViews.section(body, R.string.role_your_subs);
        if (roster.isEmpty()) {
            PersonUi.text(body, getString(R.string.points_no_subs), false);
            if (People.connectionUi() != null)
                PointsViews.action(body, R.string.role_add_sub, () -> {
                    com.subhub.app.people.ConnectionUi connection = People.connectionUi();
                    if (connection != null && domAllowed(this)) connection.openPairing(this, true);
                }, true);
            return;
        }
        for (RosterRow row : roster) {
            ViewState state = row.state();
            PointsViews.row(PersonUi.card(body), PointsViews.avatar(this, state.name()), state.name(),
                    state.supported() ? balanceCaption(state) : getString(R.string.points_update_peer), "",
                    () -> open(row)).setTag("points_sub:" + row.id().value());
        }
    }

    private void open(RosterRow row) {
        if (!domAllowed(this)) return;
        selected = row.id();
        // Revalidate the generation before showing this Sub's balance or allowing a decision.
        displayed = null;
        move(Page.SUB);
    }

    private void renderPerson(ViewState state) {
        body.removeAllViews();
        if (!state.supported()) {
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
            case SHOP -> renderShop(state);
            case EDITOR -> renderEditor(state);
        }
    }

    private void renderSub(ViewState state) {
        balance(state, true);
        List<Request> pending = requests(state, true);
        if (!pending.isEmpty()) {
            PointsViews.section(body, R.string.points_pending);
            for (Request request : pending) requestCard(request, state, false);
        }
        PointsViews.section(body, R.string.points_shop);
        if (state.items().isEmpty()) PersonUi.text(body, getString(R.string.points_no_items), false);
        for (Item item : state.items()) itemRow(item, state, () -> requestSheet(item, state));
    }

    private void renderDomSub(ViewState state) {
        balance(state, false);
        boolean enabled = !data.isPending("points-write");
        LinearLayout adjustments = PointsViews.twoActions(body, R.string.points_add_points,
                enabled ? () -> adjustment(false) : null, R.string.points_remove_points,
                enabled && state.available() > 0 ? () -> adjustment(true) : null, false);
        adjustments.setTag("points_add_adjustment");
        PointsViews.action(body, R.string.points_manage_shop, () -> move(Page.SHOP), false);

        PointsViews.section(body, R.string.points_pending);
        List<Request> pending = requests(state, true);
        if (pending.isEmpty()) PersonUi.text(body, getString(R.string.points_no_pending), false);
        for (Request request : pending) requestCard(request, state, true);

        PointsViews.section(body, R.string.points_recent_activity);
        if (state.history().isEmpty()) PersonUi.text(body, getString(R.string.points_no_history), false);
        else {
            LinearLayout card = PersonUi.card(body);
            List<Entry> history = history(state);
            for (int i = 0; i < Math.min(3, history.size()); i++) entry(card, history.get(i));
            PointsViews.row(card, PointsViews.tile(this, R.drawable.ic_overview_clock),
                    getString(R.string.points_view_history), "", "", () -> move(Page.HISTORY));
        }
    }

    private void balance(ViewState state, boolean link) {
        LinearLayout card = PersonUi.card(body);
        card.setBackgroundResource(R.drawable.bg_points_balance);
        LinearLayout values = new LinearLayout(this);
        boolean stacked = getResources().getConfiguration().fontScale > 1.4f;
        values.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        card.addView(values, new LinearLayout.LayoutParams(-1, -2));
        metric(values, state.available(), R.string.points_available, stacked);
        if (dom || state.held() > 0) metric(values, state.held(), R.string.points_held, stacked);
        if (link) PointsViews.row(card, null, getString(R.string.points_history), "", "", () -> move(Page.HISTORY));
    }

    private void metric(LinearLayout values, long count, @StringRes int label, boolean stacked) {
        LinearLayout metric = PersonUi.column(this);
        values.addView(metric, stacked ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -2, 1));
        TextView number = PersonUi.text(metric, getString(R.string.points_balance_number, count), true);
        UiIdentity.textSize(number, R.dimen.ui_text_title);
        number.setTextColor(getColor(R.color.accent_text));
        number.setTypeface(null, Typeface.BOLD);
        number.setPadding(0, 0, 0, 0);
        PersonUi.text(metric, getString(label), false);
    }

    private void renderShop(ViewState state) {
        PointsViews.action(body, R.string.points_add_item, () -> edit(null), true);
        if (state.items().isEmpty()) PersonUi.text(body, getString(R.string.points_no_items), false);
        shopGroup(state, true, R.string.points_custom_items);
        shopGroup(state, false, R.string.points_app_rewards);
    }

    private void shopGroup(ViewState state, boolean custom, @StringRes int label) {
        List<Item> items = state.items().stream().filter(item -> (item.effect() == Effect.CUSTOM) == custom)
                .collect(java.util.stream.Collectors.toList());
        if (items.isEmpty()) return;
        PointsViews.section(body, label);
        for (Item item : items) itemRow(item, state, () -> edit(item));
    }

    private void itemRow(Item item, ViewState state, Runnable action) {
        String summary = PointsViews.effectSummary(this, item, state);
        PointsViews.row(PersonUi.card(body), PointsViews.tile(this, PointsViews.icon(item.icon()).drawable()),
                item.title(), summary.isEmpty() ? item.description() : summary,
                getString(R.string.points_price_short, item.price()), action).setTag("points_item:" + item.id());
    }

    private void renderHistory(ViewState state) {
        List<Request> closed = requests(state, false);
        if (!closed.isEmpty()) {
            PointsViews.section(body, R.string.points_purchase_history);
            for (Request request : closed) requestCard(request, state, false);
        }
        if (!state.history().isEmpty()) {
            PointsViews.section(body, R.string.points_recent_activity);
            LinearLayout activity = PersonUi.card(body);
            for (Entry entry : history(state)) entry(activity, entry);
        }
        if (closed.isEmpty() && state.history().isEmpty()) PersonUi.text(body, getString(R.string.points_no_history), false);
    }

    private void entry(LinearLayout parent, Entry entry) {
        String amount = getString(entry.points() < 0 ? R.string.points_debit_short : R.string.points_credit_short,
                Math.abs(entry.points()));
        String detail = TextUtils.isEmpty(entry.detail()) ? shortTime(entry.at())
                : entry.detail() + "\n" + shortTime(entry.at());
        PointsViews.row(parent, null, entry.label(), detail, amount, null);
    }

    private void requestCard(Request request, ViewState state, boolean review) {
        LinearLayout card = PersonUi.card(body);
        Item item = request.item();
        PointsViews.row(card, PointsViews.tile(this, PointsViews.icon(item.icon()).drawable()),
                item.title(), getString(statusLabel(request.status())), getString(R.string.points_price_short, item.price()), null);
        if (openRequest(request)) {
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
        }
        card.setTag("points_request:" + request.id());
    }

    private void requestSheet(Item item, ViewState state) {
        if (domAllowed(this) || data.isPending("points-write") || activeDialog != null) return;
        LinearLayout content = PersonUi.column(this);
        content.setBackgroundResource(R.drawable.bg_arrangement_sheet);
        int padding = PersonUi.dp(this, 20);
        content.setPaddingRelative(padding, padding, padding, padding);
        PointsViews.row(content, PointsViews.tile(this, PointsViews.icon(item.icon()).drawable()), item.title(),
                getString(R.string.points_amount, item.price()), "", null);
        PersonUi.text(content, item.description(), false);
        String effect = PointsViews.effectSummary(this, item, state);
        if (!effect.isEmpty()) PersonUi.text(content, effect, false);
        String quotedDay = item.effect() == Effect.APP_TIME ? repository.localDay() : "";
        if (!quotedDay.isEmpty()) PersonUi.text(content,
                getString(R.string.points_effect_day, dateLabel(quotedDay)), false);
        long after = state.available() - item.price();
        PersonUi.text(content, getString(after < 0 ? R.string.points_insufficient : R.string.points_request_balance,
                Math.abs(after)), false);
        PointsRepository source = repository;
        TextView purchase = PointsViews.action(content, R.string.points_request_purchase, () -> {
            dismissDialog();
            if (!quotedDay.isEmpty() && !quotedDay.equals(source.localDay())) {
                Toast.makeText(this, R.string.points_date_changed, Toast.LENGTH_LONG).show();
                refresh();
                return;
            }
            write(() -> source.request(PersonId.LOCAL, item, quotedDay), null);
        }, true);
        purchase.setEnabled(after >= 0);
        purchase.setAlpha(after < 0 ? .55f : 1f);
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
        if (!domAllowed(this) || data.isPending("points-write") || activeDialog != null) return;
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
            if (remove && displayed != null && value > displayed.available()) {
                amount.setError(getString(R.string.points_remove_limit));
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
        if (!domAllowed(this)) return;
        itemId = item == null ? null : item.id();
        move(Page.EDITOR);
    }

    private void renderEditor(ViewState state) {
        Item match = null;
        if (itemId != null) {
            for (Item item : state.items()) if (item.id().equals(itemId)) match = item;
            if (match == null) {
                PersonUi.text(body, getString(R.string.points_item_archived), false);
                return;
            }
        }
        PersonId target = selected;
        PointsRepository source = repository;
        editor = new PointsItemEditor(body, state, match, restoredDraft,
                item -> write(() -> source.saveItem(target, item), Page.SHOP), this::archiveItem);
        editor.busy(data.isPending("points-write"));
        restoredDraft = null;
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
        if (!current(expectedDom, revision)) return;
        if (editor != null) editor.busy(true);
        data.loadSerial("points-write", () -> {
            requireRole(app, expectedDom, revision);
            work.run();
            return null;
        }, result -> {
            if (!current(expectedDom, revision)) return;
            if (editor != null) editor.busy(false);
            if (after != null && destination == from && Objects.equals(target, selected)) move(after);
            else refresh();
        }, failure -> {
            if (!current(expectedDom, revision)) return;
            if (editor != null) editor.busy(false);
            Toast.makeText(this, R.string.points_action_failed, Toast.LENGTH_LONG).show();
            refresh();
        });
        if ((destination == Page.SUB || destination == Page.HOME && singleSub) && displayed != null) renderPage(() -> renderPerson(displayed));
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

    private static void requireRole(Context app, boolean expectedDom, long revision) {
        if (expectedDom != domAllowed(app)
                || expectedDom && revision != ControllerPinManager.domWorkspaceRevision()
                || !expectedDom && !DeviceRolePreferences.supportsSub(app))
            throw new IllegalStateException("Points workspace changed");
    }

    private boolean current(boolean expectedDom, long revision) {
        return foreground && !isFinishing() && dom == expectedDom && domAllowed(this) == expectedDom
                && (!expectedDom || revision == ControllerPinManager.domWorkspaceRevision());
    }

    private String balanceCaption(ViewState state) {
        return state.held() == 0 ? getString(R.string.points_available_summary, state.available())
                : getString(R.string.points_held_summary, state.available(), state.held());
    }

    private static List<Entry> history(ViewState state) {
        List<Entry> sorted = new ArrayList<>(state.history());
        sorted.sort(Comparator.comparingLong(Entry::at).reversed());
        return sorted;
    }

    private static boolean openRequest(Request request) {
        return request.status() == Status.QUEUED || request.status() == Status.PENDING || request.status() == Status.APPLYING;
    }

    private static List<Request> requests(ViewState state, boolean open) {
        List<Request> sorted = new ArrayList<>();
        for (Request request : state.requests()) if (openRequest(request) == open) sorted.add(request);
        sorted.sort(Comparator.comparingLong(Request::at).reversed());
        return sorted;
    }

    private static int statusLabel(Status status) {
        return switch (status) {
            case QUEUED -> R.string.points_status_queued;
            case PENDING -> R.string.points_status_pending;
            case APPLYING -> R.string.points_status_applying;
            case APPROVED -> R.string.points_status_approved;
            case DENIED -> R.string.points_status_denied;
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
