package com.subhub.app.util;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.core.widget.NestedScrollView;
import androidx.core.widget.ImageViewCompat;

import com.subhub.app.MainActivity;
import com.subhub.app.R;
import com.subhub.app.appmode.AppModeActivity;
import com.subhub.app.atmosphere.AtmosphereActivity;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerEditMode;
import com.subhub.app.settings.GlobalSettingsActivity;
import com.subhub.app.settings.SettingsActivity;
import com.subhub.app.tasks.TasksActivity;
import com.subhub.app.tasks.TasksOverviewActivity;

import java.util.ArrayList;
import java.util.List;

/** Role-specific primary destinations; feature editors belong to a person's contracts. */
public final class SubHubNavigation {
    public static final String EXTRA_SECTION_HOME = "subhub.navigation.section_home";
    public enum Screen { HOME, PEOPLE, CONTRACT, TASKS, POINTS, ACTIVITY, STATS, PROFILE, CENSOR, LIMITS, MONEY, ATMOSPHERE, SETTINGS, SECONDARY }

    /** Resets presentation within an already selected primary destination. */
    public interface SectionHome {
        void showSectionHome();
        default boolean hasSectionDraft() { return false; }
    }

    private static final AccessibilityDelegateCompat TAB_ACCESSIBILITY =
            new AccessibilityDelegateCompat() {
                @Override public void onInitializeAccessibilityNodeInfo(View host,
                        AccessibilityNodeInfoCompat info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(Button.class.getName());
                    info.setSelected(host.isSelected());
                }
            };

    private SubHubNavigation() {}

    /** Use an immediate offset so an in-flight fling cannot undo a tab reselection. */
    public static void scrollToTop(View root) {
        if (root == null || root.getVisibility() != View.VISIBLE) return;
        if (root instanceof ScrollView) {
            ScrollView scroll = (ScrollView) root;
            scroll.scrollTo(0, 0);
            scroll.smoothScrollTo(0, 0);
        } else if (root instanceof android.widget.ListView) {
            ((android.widget.ListView) root).setSelection(0);
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int index = 0; index < group.getChildCount(); index++)
                scrollToTop(group.getChildAt(index));
        }
    }

    /** Promotes an existing read-only detail page into a primary role destination. */
    public static void attachToPage(Activity activity, android.widget.LinearLayout content, Screen active) {
        View scroll = (View) content.getParent();
        TextView role = PrimaryHeader.editLockButton(scroll);
        ControllerEditMode.renderButton(activity, role);
        role.setOnClickListener(view -> ControllerEditMode.switchWorkspace(activity));
        attachPage(activity, scroll, active, true);
    }

    /** Adds the standard rail to an attached ordinary page without replacing its Back or role actions. */
    public static void attachSecondary(Activity activity, View pageRoot, Screen active) {
        attachPage(activity, pageRoot, active, false);
    }

    private static void attachPage(Activity activity, View pageRoot, Screen active, boolean workspaceSwitch) {
        View root = activity.findViewById(android.R.id.content);
        if (root.findViewById(R.id.bottom_navigation) == null) {
            FrameLayout shell;
            // ScrollView and NestedScrollView also extend FrameLayout but allow only one child.
            if (pageRoot.getClass() == FrameLayout.class && pageRoot.getParent() == root) {
                shell = (FrameLayout) pageRoot;
            } else {
                ((ViewGroup) pageRoot.getParent()).removeView(pageRoot);
                shell = new FrameLayout(activity);
                shell.setBackgroundResource(R.drawable.bg_main);
                shell.addView(pageRoot, new FrameLayout.LayoutParams(-1, -1));
                activity.setContentView(shell);
            }
            activity.getLayoutInflater().inflate(R.layout.view_bottom_pill_nav, shell, true);
        }
        bind(activity, root, active);
        if (activity instanceof androidx.lifecycle.LifecycleOwner owner) {
            View navigation = root.findViewById(R.id.bottom_navigation);
            if (root.getTag(R.id.bottom_navigation) instanceof SecondaryNavigation binding) {
                binding.navigation = navigation;
                binding.active = active;
                binding.workspaceSwitch = workspaceSwitch;
            } else {
                SecondaryNavigation binding = new SecondaryNavigation(activity, root, navigation, active, workspaceSwitch);
                root.setTag(R.id.bottom_navigation, binding);
                owner.getLifecycle().addObserver(binding);
            }
        }
    }

    private static final class SecondaryNavigation implements androidx.lifecycle.DefaultLifecycleObserver {
        private final Activity activity;
        private final View root;
        private View navigation;
        private Screen active;
        private boolean workspaceSwitch;

        private SecondaryNavigation(Activity activity, View root, View navigation, Screen active, boolean workspaceSwitch) {
            this.activity = activity;
            this.root = root;
            this.navigation = navigation;
            this.active = active;
            this.workspaceSwitch = workspaceSwitch;
        }

        @Override public void onResume(androidx.lifecycle.LifecycleOwner owner) {
            if (activity.isFinishing() || root.findViewById(R.id.bottom_navigation) != navigation) return;
            if (workspaceSwitch) ControllerEditMode.renderButton(activity, PrimaryHeader.editLockButton(root));
            bind(activity, root, active);
        }
    }

    public static void bind(Activity activity, View root, Screen active) {
        View navigation = root.findViewById(R.id.bottom_navigation);
        if (navigation == null) return;
        // A preview reuses native screens, but never subscribes to the real activity feed
        // or offers a route from its synthetic identity into the user's live workspace.
        if (com.subhub.app.people.DummySubPreview.isRequested(activity.getIntent())
                && !(activity instanceof TasksActivity tasks && tasks.allowsPrimaryDemoNavigation())) {
            setVisible(navigation, false);
            View settings = root.findViewById(R.id.primary_header_settings);
            if (settings != null) { settings.setOnClickListener(null); settings.setVisibility(View.GONE); }
            View role = PrimaryHeader.editLockButton(root);
            if (role != null) { role.setOnClickListener(null); role.setVisibility(View.GONE); }
            PrimaryHeader.updateRoleVisibility(root);
            View people = root.findViewById(R.id.nav_people);
            if (people != null && people.getTag(R.id.nav_activity) instanceof ActivityUnread)
                ((ActivityUnread) people.getTag(R.id.nav_activity)).bind(false);
            return;
        }
        boolean domMode = com.subhub.app.security.DeviceRolePreferences.supportsDom(activity)
                && com.subhub.app.security.DeviceRolePreferences.isDomWorkspace(activity);
        setVisible(navigation, true);
        setVisible(root.findViewById(R.id.nav_home), true);
        setVisible(root.findViewById(R.id.nav_censor), false);
        setVisible(root.findViewById(R.id.nav_limits), false);
        setVisible(root.findViewById(R.id.nav_money), false);
        setVisible(root.findViewById(R.id.nav_atmosphere), false);
        setVisible(root.findViewById(R.id.nav_people), domMode);
        setVisible(root.findViewById(R.id.nav_tasks), true);
        setVisible(root.findViewById(R.id.nav_points), true);
        boolean activityAvailable = com.subhub.app.activity.ActivitySources.repository().supports(null);
        setVisible(root.findViewById(R.id.nav_activity), false);
        setVisible(root.findViewById(R.id.nav_contract), !domMode);
        setVisible(root.findViewById(R.id.nav_stats), true);
        PrimaryHeader.settings(activity, root, active == Screen.SETTINGS);
        Screen selected = active;
        if (active == Screen.STATS) selected = Screen.PROFILE;
        if (active == Screen.ACTIVITY) selected = domMode ? Screen.PEOPLE : Screen.HOME;
        if (active == Screen.CENSOR || active == Screen.LIMITS || active == Screen.MONEY
                || active == Screen.ATMOSPHERE || domMode && active == Screen.CONTRACT) {
            selected = domMode ? Screen.PEOPLE : Screen.CONTRACT;
        }
        ((TextView) root.findViewById(R.id.nav_home_label)).setText(R.string.role_overview);
        bindTab(activity, root.findViewById(R.id.nav_home),
                root.findViewById(R.id.nav_home_icon), root.findViewById(R.id.nav_home_label),
                selected, Screen.HOME, MainActivity.class);
        bindTab(activity, root.findViewById(R.id.nav_people),
                root.findViewById(R.id.nav_people_icon), root.findViewById(R.id.nav_people_label),
                selected, Screen.PEOPLE, com.subhub.app.people.PeopleActivity.class);
        Class<? extends Activity> tasksDestination =
                !domMode || activity instanceof TasksActivity tasks && tasks.isPrimaryDomTab()
                        ? TasksActivity.class : TasksOverviewActivity.class;
        bindTab(activity, root.findViewById(R.id.nav_tasks),
                root.findViewById(R.id.nav_tasks_icon), root.findViewById(R.id.nav_tasks_label),
                selected, Screen.TASKS, tasksDestination);
        bindTab(activity, root.findViewById(R.id.nav_points),
                root.findViewById(R.id.nav_points_icon), root.findViewById(R.id.nav_points_label),
                selected, Screen.POINTS, com.subhub.app.points.PointsActivity.class);
        bindTab(activity, root.findViewById(R.id.nav_activity),
                root.findViewById(R.id.nav_activity_icon), root.findViewById(R.id.nav_activity_label),
                selected, Screen.ACTIVITY, com.subhub.app.activity.DomActivityActivity.class);
        bindTab(activity, root.findViewById(R.id.nav_contract),
                root.findViewById(R.id.nav_contract_icon), root.findViewById(R.id.nav_contract_label),
                selected, Screen.CONTRACT, com.subhub.app.people.ContractActivity.class);
        bindTab(activity, root.findViewById(R.id.nav_stats),
                root.findViewById(R.id.nav_stats_icon), root.findViewById(R.id.nav_stats_label),
                selected, Screen.PROFILE, com.subhub.app.people.ProfileActivity.class);
        bindNavigationLayout(navigation);
        bindActivityUnread(activity, root, domMode && activityAvailable && ControllerPinManager.isDomWorkspaceUnlocked());
    }

    private static void bindActivityUnread(Activity activity, View root, boolean domMode) {
        View tab = root.findViewById(R.id.nav_people);
        if (tab == null || !(activity instanceof androidx.lifecycle.LifecycleOwner)) return;
        ActivityUnread binding = (ActivityUnread) tab.getTag(R.id.nav_activity);
        if (binding == null) {
            binding = new ActivityUnread((androidx.lifecycle.LifecycleOwner) activity, tab);
            tab.setTag(R.id.nav_activity, binding);
        }
        binding.bind(domMode);
    }

    /** Event-driven reads belong to the attached page, never the Home refresh timer. */
    private static final class ActivityUnread implements androidx.lifecycle.DefaultLifecycleObserver,
            View.OnAttachStateChangeListener {
        private final androidx.lifecycle.LifecycleOwner owner;
        private final View tab;
        private final AsyncUiScope data;
        private final String job;
        private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        private AutoCloseable observation;
        private boolean dom, started, dirty, closed;
        private long unread = -1;

        ActivityUnread(androidx.lifecycle.LifecycleOwner owner, View tab) {
            this.owner = owner;
            this.tab = tab;
            data = AsyncUiScope.forPage(owner);
            job = "navigation-activity-unread:" + System.identityHashCode(tab);
            tab.addOnAttachStateChangeListener(this);
            owner.getLifecycle().addObserver(this);
        }

        void bind(boolean domMode) {
            dom = domMode;
            render();
            if (dom) start(); else stop();
        }

        private void start() {
            if (closed || started || !allowed() || !tab.isAttachedToWindow()
                    || !owner.getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return;
            started = true;
            observation = com.subhub.app.activity.ActivitySources.observe(() -> main.post(this::reload));
            reload();
        }

        private void stop() {
            started = false;
            dirty = false;
            data.cancel(job);
            if (observation != null) {
                try { observation.close(); } catch (Exception ignored) { }
                observation = null;
            }
        }

        private void reload() {
            if (!started || closed || !allowed()) return;
            if (data.isPending(job)) { dirty = true; return; }
            dirty = false;
            android.content.Context application = tab.getContext().getApplicationContext();
            data.load(job, () -> {
                if (!com.subhub.app.security.DeviceRolePreferences.supportsDom(application)
                        || !ControllerPinManager.isDomWorkspaceUnlocked()) return 0;
                return com.subhub.app.activity.ActivitySources.repository().unreadCount();
            }, count -> {
                if (!started || closed) return;
                unread = Math.max(0, count.longValue());
                render();
                if (dirty) reload();
            }, failure -> {
                unread = -1;
                render();
                if (dirty) reload();
            });
        }

        private void render() {
            boolean show = allowed() && unread > 0;
            View indicator = tab.findViewById(R.id.nav_activity_unread);
            indicator.setVisibility(show ? View.VISIBLE : View.GONE);
            String label = tab.getResources().getString(R.string.role_your_subs);
            CharSequence description = show ? label + ", "
                    + tab.getResources().getString(R.string.dom_activity_unread_count, unread) : label;
            tab.setContentDescription(description);
            androidx.appcompat.widget.TooltipCompat.setTooltipText(tab, description);
        }

        private boolean allowed() {
            return dom && ControllerPinManager.isDomWorkspaceUnlocked()
                    && com.subhub.app.security.DeviceRolePreferences.supportsDom(tab.getContext());
        }

        @Override public void onStart(androidx.lifecycle.LifecycleOwner owner) { render(); start(); }
        @Override public void onStop(androidx.lifecycle.LifecycleOwner owner) { stop(); }
        @Override public void onDestroy(androidx.lifecycle.LifecycleOwner owner) {
            closed = true;
            stop();
            main.removeCallbacksAndMessages(null);
            tab.removeOnAttachStateChangeListener(this);
            owner.getLifecycle().removeObserver(this);
        }
        @Override public void onViewAttachedToWindow(View view) { start(); }
        @Override public void onViewDetachedFromWindow(View view) { stop(); }
    }

    private static void bindNavigationLayout(View navigation) {
        if (navigation == null) return;
        // Bind once: Home refreshes its state repeatedly while a service is running.
        if (navigation.getTag(R.id.bottom_navigation) == null) {
            navigation.setTag(R.id.bottom_navigation, Boolean.TRUE);
            navigation.addOnLayoutChangeListener((view, left, top, right, bottom,
                    oldLeft, oldTop, oldRight, oldBottom) -> updateNavigationLayout(view));
        }
        updateNavigationLayout(navigation);
    }

    private static void updateNavigationLayout(View navigation) {
        if (!(navigation instanceof GridLayout)
                || !(navigation.getParent() instanceof ViewGroup)) return;
        GridLayout tabs = (GridLayout) navigation;
        ViewGroup page = (ViewGroup) navigation.getParent();
        List<View> visibleTabs = new ArrayList<>();
        for (int index = 0; index < tabs.getChildCount(); index++) {
            View tab = tabs.getChildAt(index);
            if (tab.getVisibility() == View.VISIBLE) visibleTabs.add(tab);
        }
        if (visibleTabs.isEmpty()) return;
        int pageWidth = page.getWidth() > 0 ? page.getWidth()
                : navigation.getResources().getDisplayMetrics().widthPixels;
        int minimumTarget = navigation.getResources()
                .getDimensionPixelSize(R.dimen.control_min_height);
        int horizontalPadding = navigation.getPaddingLeft() + navigation.getPaddingRight();
        int margin = Math.min(navigation.getResources().getDimensionPixelSize(R.dimen.bottom_nav_margin),
                Math.max(0, (pageWidth - 3 * minimumTarget) / 2));
        int contentWidth = Math.max(0, pageWidth - horizontalPadding - 2 * margin);
        int[] naturalWidths = new int[visibleTabs.size()];
        for (int index = 0; index < visibleTabs.size(); index++) {
            ViewGroup tab = (ViewGroup) visibleTabs.get(index);
            TextView label = (TextView) tab.getChildAt(1);
            naturalWidths[index] = Math.max(minimumTarget, (int) Math.ceil(android.text.Layout.getDesiredWidth(
                    label.getText(), label.getPaint())) + label.getCompoundPaddingLeft()
                    + label.getCompoundPaddingRight() + tab.getPaddingLeft() + tab.getPaddingRight());
        }
        // Keep one rail while the actual scaled labels fit. Additional balanced rows
        // preserve complete words and touch targets when the viewport cannot contain it.
        int columns = visibleTabs.size();
        int[] columnWidths = null;
        int naturalWidth = 0;
        for (int candidateRows = 1; candidateRows <= visibleTabs.size(); candidateRows++) {
            columns = (visibleTabs.size() + candidateRows - 1) / candidateRows;
            columnWidths = new int[columns];
            for (int index = 0; index < naturalWidths.length; index++)
                columnWidths[index % columns] = Math.max(columnWidths[index % columns], naturalWidths[index]);
            naturalWidth = 0;
            for (int width : columnWidths) naturalWidth += width;
            if (naturalWidth <= contentWidth || columns == 1) break;
        }
        int rows = (visibleTabs.size() + columns - 1) / columns;
        if (tabs.getColumnCount() < columns) tabs.setColumnCount(columns);
        if (tabs.getRowCount() < rows) tabs.setRowCount(rows);
        ViewGroup.MarginLayoutParams params =
                (ViewGroup.MarginLayoutParams) navigation.getLayoutParams();
        int bottomMargin = navigation.getResources().getDimensionPixelSize(R.dimen.bottom_nav_bottom_margin);
        if (params.leftMargin != margin || params.rightMargin != margin || params.bottomMargin != bottomMargin) {
            params.leftMargin = margin;
            params.rightMargin = margin;
            params.bottomMargin = bottomMargin;
            navigation.setLayoutParams(params);
        }
        int extra = contentWidth - naturalWidth;
        for (int column = 0; column < columns; column++) columnWidths[column] = extra >= 0
                ? columnWidths[column] + extra / columns + (column < extra % columns ? 1 : 0)
                : contentWidth / columns;
        int visibleIndex = 0;
        for (int index = 0; index < tabs.getChildCount(); index++) {
            View tab = tabs.getChildAt(index);
            boolean visible = tab.getVisibility() == View.VISIBLE;
            int column = visible ? visibleIndex % columns : 0;
            int row = visible ? visibleIndex / columns : 0;
            int width = visible ? columnWidths[column] : 0;
            GridLayout.LayoutParams tabParams = (GridLayout.LayoutParams) tab.getLayoutParams();
            GridLayout.Spec rowSpec = GridLayout.spec(row, GridLayout.FILL);
            GridLayout.Spec columnSpec = GridLayout.spec(column, GridLayout.FILL);
            if (tabParams.width != width || !tabParams.rowSpec.equals(rowSpec)
                    || !tabParams.columnSpec.equals(columnSpec)) {
                tabParams.width = width;
                tabParams.rowSpec = rowSpec;
                tabParams.columnSpec = columnSpec;
                tab.setLayoutParams(tabParams);
            }
            if (visible) visibleIndex++;
        }
        if (tabs.getColumnCount() != columns) tabs.setColumnCount(columns);
        if (tabs.getRowCount() != rows) tabs.setRowCount(rows);

        // Reserve the measured rail, including labels enlarged by the system font setting.
        // Padding belongs to the scroll content so the final control can scroll above it.
        int pillHeight = Math.max(navigation.getHeight(), navigation.getResources()
                .getDimensionPixelSize(R.dimen.bottom_nav_height));
        int clearance = pillHeight + params.bottomMargin + navigation.getResources()
                .getDimensionPixelSize(R.dimen.page_content_tail_gap);
        for (int index = 0; index < page.getChildCount(); index++) {
            View child = page.getChildAt(index);
            if (!(child instanceof ScrollView) && !(child instanceof NestedScrollView)) continue;
            ViewGroup scroll = (ViewGroup) child;
            if (scroll.getChildCount() == 0) continue;
            if (scroll.getPaddingBottom() != 0) {
                scroll.setPaddingRelative(scroll.getPaddingStart(), scroll.getPaddingTop(),
                        scroll.getPaddingEnd(), 0);
            }
            View content = scroll.getChildAt(0);
            if (content.getPaddingBottom() != clearance) {
                content.setPaddingRelative(content.getPaddingStart(), content.getPaddingTop(),
                        content.getPaddingEnd(), clearance);
            }
        }
        // Subs keeps its roster below a fixed header, inside a nested pane.
        View roster = page.findViewById(R.id.people_roster_scroll);
        if (roster instanceof ScrollView && ((ScrollView) roster).getChildCount() > 0) {
            View content = ((ScrollView) roster).getChildAt(0);
            if (content.getPaddingBottom() != clearance)
                content.setPaddingRelative(content.getPaddingStart(), content.getPaddingTop(),
                        content.getPaddingEnd(), clearance);
        }
        View activityList = page.findViewById(R.id.dom_activity_list);
        if (activityList instanceof android.widget.ListView && activityList.getPaddingBottom() != clearance)
            activityList.setPaddingRelative(activityList.getPaddingStart(), activityList.getPaddingTop(),
                    activityList.getPaddingEnd(), clearance);
    }

    private static void setVisible(View view, boolean visible) {
        if (view != null) view.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private static void bindTab(Activity activity, View tab, ImageView icon, TextView label,
            Screen active, Screen destination, Class<? extends Activity> target) {
        if (tab == null) return;
        if (tab.getVisibility() != View.VISIBLE) return;
        boolean selected = destination == active;
        tab.setVisibility(View.VISIBLE);
        tab.setSelected(selected);
        tab.setAlpha(selected ? 1f : 0.82f);
        ViewCompat.setScreenReaderFocusable(tab, true);
        ViewCompat.setAccessibilityDelegate(tab, TAB_ACCESSIBILITY);
        if (label != null) label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (icon != null) icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (label != null) label.setTextColor(activity.getColor(selected
                ? R.color.accent_text : R.color.text_secondary));
        if (icon != null) ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(
                activity.getColor(selected ? R.color.accent_text : R.color.text_secondary)));
        tab.setBackgroundResource(R.drawable.bg_bottom_tab_active);
        if (label != null) {
            label.setSingleLine(false);
            label.setEllipsize(null);
            label.setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY);
            tab.setContentDescription(label.getText());
            androidx.appcompat.widget.TooltipCompat.setTooltipText(tab, label.getText());
        }
        tab.setOnClickListener(view -> {
            if (destination == Screen.ACTIVITY && (!ControllerPinManager.isDomWorkspaceUnlocked()
                    || !com.subhub.app.security.DeviceRolePreferences.supportsDom(activity))) return;
            if (selected && activity instanceof SectionHome page && page.hasSectionDraft()) return;
            if (selected && target.isInstance(activity)) {
                if (activity instanceof SectionHome page) page.showSectionHome();
                else scrollToTop(activity.findViewById(android.R.id.content));
                return;
            }
            Intent route = target == TasksOverviewActivity.class && activity instanceof MainActivity home
                    ? home.singleSubTasksIntent() : null;
            if (route == null) route = new Intent(activity, target);
            activity.startActivity(route
                    .putExtra(EXTRA_SECTION_HOME, selected)
                    .addFlags(selected ? Intent.FLAG_ACTIVITY_CLEAR_TOP
                            : Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
            boolean movingForward = destination.ordinal() > active.ordinal();
            activity.overridePendingTransition(
                    movingForward ? R.anim.subhub_page_enter : R.anim.subhub_page_pop_enter,
                    movingForward ? R.anim.subhub_page_exit : R.anim.subhub_page_pop_exit);
        });
    }
}
