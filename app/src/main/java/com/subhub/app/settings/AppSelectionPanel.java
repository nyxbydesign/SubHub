package com.subhub.app.settings;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import com.subhub.app.R;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.util.AsyncUiScope;
import com.subhub.app.util.StateToggle;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Selects apps for one feature, with an optional dynamic All Apps scope. */
public final class AppSelectionPanel extends LinearLayout implements androidx.lifecycle.DefaultLifecycleObserver {
    public enum Scope { CENSOR, TIME_LIMITS }

    private final StateToggle all;
    private final TextView count, allHelp;
    private final AppList list;
    private final Set<String> included = new LinkedHashSet<>();
    private Set<String> catalogPackages = Set.of();
    private List<InstalledAppCatalog.Entry> entries;
    private IncludedAppsAdapter adapter;
    private AppModeManager apps;
    private Scope scope;
    private Context source;
    private AsyncUiScope jobs;
    private BooleanSupplier editable;
    private Runnable changed;
    private boolean rendering, countOnlyForOverride, catalogLoaded, compactDropdown;
    private AppCompatActivity host;
    private AutoCloseable iconObserver;
    private Runnable stopCatalogObservation;
    private long iconEpoch;

    public AppSelectionPanel(Context context) { this(context, null); }

    public AppSelectionPanel(Context context, AttributeSet attributes) {
        super(context, attributes);
        setOrientation(VERTICAL);
        all = new StateToggle(context);
        all.setId(R.id.all_apps);
        all.setText(R.string.app_selection_all);
        com.subhub.app.util.UiIdentity.textSize(all, R.dimen.ui_text_body);
        all.setMinHeight(dp(48));
        addView(all, new LayoutParams(-1, -2));
        allHelp = (TextView) android.view.LayoutInflater.from(context)
                .inflate(R.layout.view_form_help, this, false);
        allHelp.setText(R.string.app_selection_all_help);
        addView(allHelp);
        count = new TextView(context);
        count.setId(R.id.selected_count);
        count.setTextColor(context.getColor(R.color.text_secondary));
        com.subhub.app.util.UiIdentity.textSize(count, R.dimen.ui_text_label);
        count.setPadding(0, dp(8), 0, dp(8));
        addView(count, new LayoutParams(-1, -2));
        LinearLayout content = new LinearLayout(context);
        content.setId(R.id.app_list_content);
        content.setOrientation(VERTICAL);
        addView(content, new LayoutParams(-1, -2));
        list = new AppList(context);
        list.setId(R.id.app_list);
        list.setNestedScrollingEnabled(true);
        list.setDivider(null);
        list.setDividerHeight(dp(6));
        content.addView(list, new LayoutParams(-1, dp(360)));
        all.setEnabled(false);
        all.setOnCheckedChangeListener((button, selected) -> selectAll(selected));
    }

    void useDropdownViewport() {
        compactDropdown = true;
        all.setSaveEnabled(false);
        // A standard row has a 48dp checkbox and 8dp of vertical padding.
        list.maxHeight = dp(6 * 56);
        LayoutParams size = new LayoutParams(-1, -2);
        size.topMargin = dp(6);
        list.setLayoutParams(size);
        list.setItemsCanFocus(true);
        list.setDescendantFocusability(FOCUS_AFTER_DESCENDANTS);
    }

    public void setCountOnlyForOverride(boolean compact) {
        countOnlyForOverride = compact;
        refresh();
    }

    /** The editor owns a bounded viewport; the app list uses its remaining height. */
    public void fillAvailableHeight() {
        LinearLayout content = findViewById(R.id.app_list_content);
        content.setLayoutParams(new LayoutParams(-1, 0, 1));
        list.setLayoutParams(new LayoutParams(-1, 0, 1));
    }

    public void bind(AppCompatActivity activity, Context source, Scope scope,
            BooleanSupplier editable, Runnable changed) {
        if (host != null) host.getLifecycle().removeObserver(this);
        stopCatalogObservation();
        if (jobs != null) jobs.cancel("included-app-selector");
        entries = null; adapter = null; catalogLoaded = false; catalogPackages = Set.of(); list.setAdapter(null);
        stopIcons(); host = activity;
        this.source = source.getApplicationContext();
        this.scope = scope;
        this.editable = editable;
        this.changed = changed;
        apps = new AppModeManager(source);
        jobs = AsyncUiScope.forPage(activity);
        refresh();
        host.getLifecycle().addObserver(this);
    }

    /** Re-query metadata when returning from Android or another selector. */
    public void reload() {
        if (jobs == null) return;
        if (jobs.isPending("included-app-selector")) return;
        catalogLoaded = false;
        refresh();
        load();
    }

    public void load() {
        if (jobs == null || catalogLoaded || jobs.isPending("included-app-selector")) return;
        Context app = source;
        jobs.load("included-app-selector", () -> InstalledAppCatalog.load(app), loaded -> {
            catalogLoaded = true;
            Set<String> packages = new LinkedHashSet<>();
            List<InstalledAppCatalog.Entry> labeled = new java.util.ArrayList<>();
            for (InstalledAppCatalog.Entry entry : loaded) {
                packages.add(entry.packageName);
                if (InstalledAppCatalog.displayLabel(entry.packageName, entry.label) != null) labeled.add(entry);
            }
            catalogPackages = packages;
            showEntries(labeled);
            changed.run();
        }, failure -> {
            count.setText(R.string.settings_apps_unavailable);
            if (compactDropdown) count.setVisibility(VISIBLE);
        });
    }

    private void showEntries(List<InstalledAppCatalog.Entry> values) {
        int first = list.getFirstVisiblePosition();
        View anchor = list.getChildAt(0);
        int top = anchor == null ? 0 : anchor.getTop();
        String name = entries != null && first < entries.size() ? entries.get(first).packageName : null;
        entries = values;
        if (adapter == null) {
            adapter = new IncludedAppsAdapter(getContext(), entries, included, (packageName, selected) -> {
                if (!editable.getAsBoolean()) { refresh(); return; }
                if (selected) included.add(packageName); else included.remove(packageName);
                if (scope == Scope.TIME_LIMITS) apps.saveTimeLimitSelectedPackages(included);
                else apps.saveCensorSelectedPackages(included);
                refresh();
                changed.run();
            });
            list.setAdapter(adapter);
        } else adapter.update(entries);
        if (name != null) for (int index = 0; index < entries.size(); index++) {
            if (name.equals(entries.get(index).packageName)) { list.setSelectionFromTop(index, top); break; }
        }
        refresh();
    }

    private void selectAll(boolean selected) {
        if (rendering || apps == null) return;
        if (!catalogLoaded || !editable.getAsBoolean()) { refresh(); return; }
        if (scope == Scope.TIME_LIMITS) apps.setTimeLimitsAllAppsEnabled(selected);
        else apps.setCensorAllAppsEnabled(selected);
        if (selected && !com.subhub.app.configuration.FeatureEditorSession.remote(host)) {
            long revision = apps.scopeRevision();
            apps.refreshAppCatalog(revision, catalogPackages);
        }
        refresh();
        changed.run();
    }

    public void refresh() {
        if (apps == null) return;
        included.clear();
        included.addAll(scope == Scope.TIME_LIMITS ? apps.getTimeLimitSelectedPackages()
                : apps.getCensorSelectedPackages());
        boolean allApps = isAllApps();
        rendering = true;
        all.setChecked(allApps);
        all.setEnabled(catalogLoaded && editable.getAsBoolean());
        allHelp.setVisibility(allApps ? VISIBLE : GONE);
        count.setVisibility(!compactDropdown && (!countOnlyForOverride || allApps) ? VISIBLE : GONE);
        count.setText(selectedCount());
        rendering = false;
        if (adapter != null) {
            adapter.setEditing(editable.getAsBoolean());
            adapter.notifyDataSetChanged();
        }
    }

    public String selectionSummary() {
        return apps != null && isAllApps() ? getContext().getString(R.string.app_selection_all)
                : selectedCount();
    }

    private String selectedCount() {
        if (entries == null && !included.isEmpty()) return getContext().getString(R.string.role_unknown_data);
        int known = 0;
        if (entries != null)
            for (InstalledAppCatalog.Entry entry : entries) if (included.contains(entry.packageName)) known++;
        return getResources().getQuantityString(R.plurals.apps_selected_count, known, known);
    }

    private boolean isAllApps() {
        return scope == Scope.TIME_LIMITS ? apps.isTimeLimitsAllApps() : apps.isCensorAllApps();
    }

    private void observeIcons() {
        if (com.subhub.app.configuration.FeatureEditorSession.internal(getContext())) return;
        com.subhub.app.configuration.FeatureEditorSession scope = com.subhub.app.configuration.FeatureEditorSession.scope(getContext());
        if (iconObserver != null || scope == null || host == null || !isAttachedToWindow()
                || !host.getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return;
        long epoch = ++iconEpoch;
        iconObserver = com.subhub.app.remote.RemoteUi.observeAppIcons(() -> {
            if (epoch != iconEpoch || !isAttachedToWindow() || host == null
                    || !host.getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                    || scope != com.subhub.app.configuration.FeatureEditorSession.scope(getContext())) return;
            if (adapter != null) adapter.notifyDataSetChanged();
        });
        if (adapter != null) adapter.notifyDataSetChanged();
    }
    private void stopIcons() {
        ++iconEpoch; AutoCloseable old = iconObserver; iconObserver = null;
        if (old != null) try { old.close(); } catch (Exception ignored) { /* Epoch fences callbacks. */ }
    }
    private void stopCatalogObservation() {
        if (stopCatalogObservation == null) return;
        stopCatalogObservation.run();
        stopCatalogObservation = null;
    }
    private void observeCatalog() {
        if (stopCatalogObservation != null || host == null || !isAttachedToWindow()
                || !host.getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                || com.subhub.app.configuration.FeatureEditorSession.remote(host)) return;
        stopCatalogObservation = InstalledAppCatalog.observeChanges(() -> {
            if (stopCatalogObservation == null) return;
            jobs.cancel("included-app-selector");
            reload();
        });
    }
    @Override public void onResume(androidx.lifecycle.LifecycleOwner owner) {
        observeIcons();
        observeCatalog();
        reload();
    }
    @Override public void onPause(androidx.lifecycle.LifecycleOwner owner) {
        stopIcons();
        stopCatalogObservation();
    }
    @Override public void onDestroy(androidx.lifecycle.LifecycleOwner owner) {
        stopIcons(); stopCatalogObservation(); owner.getLifecycle().removeObserver(this); host = null;
    }
    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); observeIcons(); observeCatalog(); }
    @Override protected void onDetachedFromWindow() {
        stopIcons();
        stopCatalogObservation();
        if (jobs != null) jobs.cancel("included-app-selector");
        super.onDetachedFromWindow();
    }

    private static final class AppList extends ListView {
        private int maxHeight;

        AppList(Context context) { super(context); }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            if (maxHeight > 0) {
                int available = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED
                        ? maxHeight : Math.min(maxHeight, MeasureSpec.getSize(heightSpec));
                heightSpec = MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
