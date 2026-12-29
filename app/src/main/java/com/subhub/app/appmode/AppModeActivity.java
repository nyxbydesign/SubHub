package com.subhub.app.appmode;

import com.subhub.app.configuration.FeatureEditorSession;

import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.subhub.app.R;
import com.subhub.app.databinding.ActivityAppModeBinding;
import com.subhub.app.people.LocalAppsActivity;
import com.subhub.app.security.ControllerEditMode;
import com.subhub.app.settings.InstalledAppCatalog;
import com.subhub.app.util.AsyncUiScope;
import com.subhub.app.util.PrimaryHeader;
import com.subhub.app.util.SubHubNavigation;
import com.subhub.app.util.UiIdentity;

import java.text.Collator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Daily recorded usage and allowances for the Time Limits app scope. */
public final class AppModeActivity extends AppCompatActivity {
    private ActivityAppModeBinding binding;
    private AppModeManager manager;
    private AppTimerManager timers;
    private boolean editingUnlocked;
    private boolean populatingTimers, dirtyTimers;
    private AsyncUiScope appData;
    private final Map<String, AppLimitRow> appRows = new LinkedHashMap<>();
    private Set<String> displayedPackages = java.util.Collections.emptySet(),
            metadataPackages,
            loadingPackages,
            failedPackages;
    private long catalogRevision = -1;
    private Bundle restoredDrafts;
    private final Handler usageHandler = new Handler(Looper.getMainLooper());
    private final Runnable usageTick =
            new Runnable() {
                @Override
                public void run() {
                    if (binding == null || manager == null) return;
                    if (editingUnlocked != editingAllowed()) applyEditState();
                    renderPerAppAllowances();
                    renderTimerUsage();
                    usageHandler.postDelayed(this, 1000L);
                }
            };
    private final Map<String, EditText> allowanceInputs = new LinkedHashMap<>();
    private final Handler autoSaveHandler = new Handler(Looper.getMainLooper());
    private final Runnable persistTimers = () -> save(false);
    private final TextWatcher autoSaveWatcher =
            new TextWatcher() {
                @Override
                public void beforeTextChanged(
                        CharSequence value, int start, int count, int after) {}

                @Override
                public void onTextChanged(CharSequence value, int start, int before, int count) {}

                @Override
                public void afterTextChanged(Editable value) {
                    scheduleAutoSave();
                    renderTimerUsage();
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!FeatureEditorSession.attach(this, "limits", savedInstanceState)) return;
        binding = ActivityAppModeBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        PrimaryHeader.bind(binding.getRoot(), R.drawable.ic_nav_limits, R.string.app_mode_title, R.string.role_this_device);
        manager = new AppModeManager(FeatureEditorSession.context(this));
        timers = FeatureEditorSession.internal(this)
                ? AppTimerManager.forConfiguration(FeatureEditorSession.context(this).getSharedPreferences(
                        com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME, MODE_PRIVATE))
                : new AppTimerManager(FeatureEditorSession.context(this));
        appData = AsyncUiScope.forPage(this);
        if (savedInstanceState != null
                && (!FeatureEditorSession.internal(this) || FeatureEditorSession.restoreInternalWidgets(this, savedInstanceState))) {
            restoredDrafts = savedInstanceState.getBundle("allowance_drafts");
            dirtyTimers = savedInstanceState.getBoolean("timer_drafts_dirty", false);
        }
        binding.limitsManageApps.setOnClickListener(view -> {
            if (FeatureEditorSession.canView(this, "limits"))
                startActivity(FeatureEditorSession.child(this, LocalAppsActivity.class)
                        .putExtra(LocalAppsActivity.EXTRA_TIME_LIMITS, true));
        });
        SubHubNavigation.bind(this, binding.getRoot(), SubHubNavigation.Screen.LIMITS);
        AppTimerManager.Settings timerSettings = timers.loadSettings();
        binding.perAppLimitEnabled.setChecked(timerSettings.perAppEnabled);
        binding.totalLimitEnabled.setChecked(timerSettings.totalEnabled);
        binding.totalLimitMinutes.setText(String.valueOf(timerSettings.totalMinutes));
        binding.perAppLimitEnabled.setOnCheckedChangeListener(
                (button, checked) -> {
                    if (populatingTimers) return;
                    if (!editingAllowed() || checked && rejectUnassignedLimit()) {
                        restoreTimerValues();
                        return;
                    }
                    if (!checked) timers.disableBudget(true);
                    renderTimerControls();
                    scheduleAutoSave();
                    if (checked) promptForAccessibility();
                });
        binding.totalLimitEnabled.setOnCheckedChangeListener(
                (button, checked) -> {
                    if (populatingTimers) return;
                    if (!editingAllowed() || checked && rejectUnassignedLimit()) {
                        restoreTimerValues();
                        return;
                    }
                    if (!checked) timers.disableBudget(false);
                    renderTimerControls();
                    scheduleAutoSave();
                    if (checked) promptForAccessibility();
                });
        binding.totalLimitMinutes.addTextChangedListener(autoSaveWatcher);
        binding.totalLimitMinutes.setOnFocusChangeListener(
                (view, focused) -> {
                    if (!focused) commitTimers(true);
                });
        PrimaryHeader.backButton(binding.getRoot()).setOnClickListener(view -> finish());
        PrimaryHeader.editLockButton(binding.getRoot())
                .setOnClickListener(view -> toggleEditSession());
        renderPerAppAllowances();
        renderTimerControls();
        renderTimerUsage();
        applyEditState();
        FeatureEditorSession.bind(this, binding.getRoot(), "limits", () -> save(true));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (manager == null) return;
        if (!FeatureEditorSession.canView(this, "limits")) {
            finish();
            return;
        }
        failedPackages = null;
        if (FeatureEditorSession.remote(this) && loadingPackages == null) metadataPackages = null;
        if (!dirtyTimers || !editingAllowed()) restoreTimerValues();
        renderPerAppAllowances();
        applyEditState();
        usageHandler.removeCallbacks(usageTick);
        usageHandler.post(usageTick);
    }

    @Override
    protected void onPause() {
        autoSaveHandler.removeCallbacks(persistTimers);
        if (editingAllowed()) save(false);
        usageHandler.removeCallbacks(usageTick);
        super.onPause();
    }

    private void toggleEditSession() {
        if (FeatureEditorSession.remote(this)) return;
        ControllerEditMode.switchWorkspace(this);
    }

    private void applyEditState() {
        if (binding == null) return;
        boolean wasEditing = editingUnlocked;
        editingUnlocked = editingAllowed();
        if (wasEditing && !editingUnlocked) {
            autoSaveHandler.removeCallbacks(persistTimers);
            restoreTimerValues();
        }
        ControllerEditMode.renderButton(this, PrimaryHeader.editLockButton(binding.getRoot()));
        View[] editable = {binding.perAppLimitEnabled, binding.totalLimitEnabled};
        for (View view : editable) view.setEnabled(editingUnlocked);
        renderTimerControls();
        SubHubNavigation.bind(this, binding.getRoot(), SubHubNavigation.Screen.LIMITS);
        FeatureEditorSession.decorate(this);
    }

    private boolean editingAllowed() {
        return FeatureEditorSession.canEdit(this, "limits");
    }

    private boolean rejectUnassignedLimit() {
        if (populatingTimers || !editingAllowed() || !manager.getTimeLimitPackages().isEmpty())
            return false;
        restoreTimerValues();
        return true;
    }

    private boolean save(boolean showInvalid) {
        if (binding == null || timers == null || manager == null || !editingAllowed()) return false;
        if (!dirtyTimers) return true;
        Set<String> included = manager.getTimeLimitPackages();
        if (binding.perAppLimitEnabled.isChecked() && !included.equals(displayedPackages))
            return false;
        boolean watchedAppsRequired =
                binding.perAppLimitEnabled.isChecked() || binding.totalLimitEnabled.isChecked();
        if (watchedAppsRequired && included.isEmpty()) {
            if (showInvalid)
                Toast.makeText(this, R.string.app_mode_select_one, Toast.LENGTH_SHORT).show();
            return false;
        }
        Integer totalMinutes =
                readMinutes(binding.totalLimitMinutes, binding.totalLimitEnabled.isChecked());
        AppTimerManager.Settings existing = timers.loadSettings();
        int defaultMinutes = existing.perAppMinutes;
        if (!binding.totalLimitEnabled.isChecked()) totalMinutes = existing.totalMinutes;
        Map<String, Integer> allowances = new LinkedHashMap<>();
        if (binding.perAppLimitEnabled.isChecked()) {
            for (Map.Entry<String, EditText> entry : allowanceInputs.entrySet()) {
                Integer minutes = readMinutes(entry.getValue(), true);
                if (minutes == null) {
                    if (showInvalid)
                        Toast.makeText(this, R.string.app_timer_invalid_minutes, Toast.LENGTH_SHORT)
                                .show();
                    return false;
                }
                allowances.put(entry.getKey(), minutes);
            }
        }
        if (totalMinutes == null) {
            if (showInvalid)
                Toast.makeText(this, R.string.app_timer_invalid_minutes, Toast.LENGTH_SHORT).show();
            return false;
        }
        timers.saveSettings(
                binding.perAppLimitEnabled.isChecked(),
                defaultMinutes,
                binding.totalLimitEnabled.isChecked(),
                totalMinutes);
        if (binding.perAppLimitEnabled.isChecked()) {
            timers.updateAllowances(allowances);
        }
        dirtyTimers = false;
        return true;
    }

    private void scheduleAutoSave() {
        if (populatingTimers || !editingAllowed()) return;
        dirtyTimers = true;
        autoSaveHandler.removeCallbacks(persistTimers);
        autoSaveHandler.postDelayed(persistTimers, 450L);
    }

    private void commitTimers(boolean restoreIfInvalid) {
        if (populatingTimers || !editingAllowed()) return;
        autoSaveHandler.removeCallbacks(persistTimers);
        if (!save(restoreIfInvalid) && restoreIfInvalid) restoreTimerValues();
    }

    private void restoreTimerValues() {
        populatingTimers = true;
        AppTimerManager.Settings saved = timers.loadSettings();
        binding.perAppLimitEnabled.setChecked(saved.perAppEnabled);
        binding.totalLimitEnabled.setChecked(saved.totalEnabled);
        binding.totalLimitMinutes.setText(String.valueOf(saved.totalMinutes));
        Map<String, Integer> allowances = timers.loadAllowances(manager.getTimeLimitPackages());
        for (Map.Entry<String, EditText> entry : allowanceInputs.entrySet()) {
            Integer minutes = allowances.get(entry.getKey());
            if (minutes != null) entry.getValue().setText(String.valueOf(minutes));
        }
        renderPerAppAllowances();
        populatingTimers = false;
        dirtyTimers = false;
        restoredDrafts = null;
        renderTimerControls();
    }

    private void promptForAccessibility() {
        if (FeatureEditorSession.remote(this)) return;
        if (populatingTimers || !editingAllowed() || accessibilityEnabled()) return;
        Toast.makeText(this, R.string.app_mode_enable_prompt, Toast.LENGTH_LONG).show();
        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
    }

    private void renderTimerControls() {
        boolean perAppEnabled = binding.perAppLimitEnabled.isChecked();
        for (EditText input : allowanceInputs.values()) {
            input.setEnabled(editingUnlocked && perAppEnabled);
        }
        binding.totalLimitMinutes.setEnabled(
                editingUnlocked && binding.totalLimitEnabled.isChecked());
        renderTimerUsage();
    }

    private void renderPerAppAllowances() {
        if (binding == null || manager == null || timers == null) return;
        Set<String> requested =
                java.util.Collections.unmodifiableSet(
                        new java.util.LinkedHashSet<>(manager.getTimeLimitPackages()));
        boolean currentRows = requested.equals(displayedPackages)
                && binding.perAppAllowancesList.getChildCount() != 0;
        long revision = InstalledAppCatalog.revision();
        if (!FeatureEditorSession.remote(this) && catalogRevision != revision) {
            catalogRevision = revision;
            appData.cancel("limits-apps");
            loadingPackages = null; failedPackages = null; metadataPackages = null;
        }
        if (currentRows && (requested.equals(loadingPackages)
                || requested.equals(failedPackages)
                || requested.equals(metadataPackages))) return;
        if (!currentRows) {
            // Metadata state belongs to the rendered scope, not a cache of previously shown rows.
            // Returning A -> B -> A must restore A even if its older lookup succeeded or failed.
            appData.cancel("limits-apps");
            loadingPackages = null; failedPackages = null; metadataPackages = null;
        }
        if (requested.isEmpty()) {
            if (!appRows.isEmpty() || binding.perAppAllowancesList.getChildCount() == 0) {
                boolean previous = populatingTimers;
                populatingTimers = true;
                binding.perAppAllowancesList.removeAllViews();
                appRows.clear();
                allowanceInputs.clear();
                populatingTimers = previous;
                message(R.string.limits_no_apps);
            }
            displayedPackages = requested;
            metadataPackages = requested;
            loadingPackages = null;
            appData.cancel("limits-apps");
            return;
        }
        loadingPackages = requested;
        if (!currentRows) renderStoredAllowances(requested, requested);
        android.content.Context app = FeatureEditorSession.context(this);
        appData.load("limits-apps", () -> loadApps(app, requested), models -> {
            loadingPackages = null;
            if (binding == null || !manager.getTimeLimitPackages().equals(requested)) return;
            Set<String> visible = new java.util.LinkedHashSet<>();
            for (AppInfo model : models) visible.add(model.packageName);
            if (!appRows.keySet().equals(visible)) renderStoredAllowances(requested, visible);
            for (AppInfo model : models) {
                AppLimitRow row = appRows.get(model.packageName);
                if (row != null) row.metadata(model.name, model.icon);
            }
            metadataPackages = requested;
            renderTimerControls();
            renderTimerUsage();
        }, failure -> appMetadataUnavailable(requested));
    }

    private void appMetadataUnavailable(Set<String> requested) {
        loadingPackages = null;
        if (binding == null || !manager.getTimeLimitPackages().equals(requested)) return;
        failedPackages = requested;
        // Catalog availability does not determine whether the complete saved rows may be edited.
        message(R.string.limits_apps_unavailable);
    }

    private void renderStoredAllowances(Set<String> requested, Set<String> visible) {
        Map<String, Integer> saved = timers.loadAllowances(visible);
        boolean previous = populatingTimers;
        populatingTimers = true;
        try {
            Map<String, AppLimitRow> retained = new LinkedHashMap<>(appRows);
            binding.perAppAllowancesList.removeAllViews();
            appRows.clear(); allowanceInputs.clear();
            for (String name : visible) {
                AppLimitRow row = retained.get(name);
                if (row == null) {
                    String value = restoredDrafts != null && restoredDrafts.containsKey(name)
                            ? restoredDrafts.getString(name) : String.valueOf(saved.get(name));
                    row = new AppLimitRow(this, name, getString(R.string.role_unknown_data), null, value);
                    row.allowance.addTextChangedListener(autoSaveWatcher);
                    row.allowance.setOnFocusChangeListener((view, focused) -> {
                        if (!focused && !populatingTimers) commitTimers(true);
                    });
                }
                if (!appRows.isEmpty()) {
                    View line = new View(this); line.setBackgroundResource(R.color.outline_subtle);
                    binding.perAppAllowancesList.addView(line, new LinearLayout.LayoutParams(-1, dp(1)));
                }
                appRows.put(name, row); allowanceInputs.put(name, row.allowance);
                binding.perAppAllowancesList.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
            if (visible.isEmpty()) message(R.string.limits_no_apps);
            restoredDrafts = null;
            // All requested rows are now present. Saving must not wait for labels or icons.
            displayedPackages = requested;
        } finally { populatingTimers = previous; }
        renderTimerControls(); renderTimerUsage();
        if (dirtyTimers) scheduleAutoSave();
    }

    private void message(int label) {
        TextView empty = new TextView(this);
        empty.setText(label);
        com.subhub.app.util.UiIdentity.textSize(empty, R.dimen.ui_text_body);
        empty.setTextColor(getColor(R.color.text_secondary));
        empty.setPadding(0, dp(8), 0, dp(8));
        binding.perAppAllowancesList.addView(empty, new LinearLayout.LayoutParams(-1, -2));
    }

    private static List<AppInfo> loadApps(android.content.Context app, Set<String> included)
            throws InterruptedException {
        PackageManager packages = app.getPackageManager();
        FeatureEditorSession peer = FeatureEditorSession.remote(app) ? FeatureEditorSession.scope(app) : null;
        Map<String, String> peerCatalog = peer == null ? Map.of() : peer.catalog();
        List<AppInfo> models = new ArrayList<>();
        for (String name : included) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            String label;
            android.graphics.drawable.Drawable icon = null;
            try {
                if (peer != null) label = peerCatalog.get(name);
                else {
                    ApplicationInfo info = packages.getApplicationInfo(name, 0);
                    CharSequence display = packages.getApplicationLabel(info);
                    label = display == null ? null : display.toString();
                    icon = packages.getApplicationIcon(info);
                }
            } catch (PackageManager.NameNotFoundException removed) {
                continue;
            }
            label = InstalledAppCatalog.displayLabel(name, label);
            if (label != null) models.add(new AppInfo(name, label, icon));
        }
        Collator collator = Collator.getInstance(Locale.getDefault());
        models.sort((left, right) -> collator.compare(left.name, right.name));
        return models;
    }

    private static final class AppInfo {
        final String packageName, name;
        final android.graphics.drawable.Drawable icon;

        AppInfo(
                String packageName,
                String name,
                android.graphics.drawable.Drawable icon) {
            this.packageName = packageName;
            this.name = name;
            this.icon = icon;
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void renderRemoteUsage() {
        com.subhub.app.people.PersonSnapshot person = FeatureEditorSession.scope(this).person();
        // Paired usage only provides per-app observations here. Keep the editable budgets
        // in view without showing a second or third unavailable aggregate above them.
        binding.timerCard.setVisibility(View.GONE);
        binding.limitsCombinedUsage.setVisibility(View.GONE);
        binding.limitsCombinedProgress.setVisibility(View.GONE);
        java.util.Map<String,com.subhub.app.people.PersonSnapshot.Allowance> values = new java.util.HashMap<>();
        if (person != null) for (com.subhub.app.people.PersonSnapshot.Allowance value : person.allowances) values.put(value.packageName, value);
        Map<String, Double> order = new LinkedHashMap<>();
        for (java.util.Map.Entry<String,AppLimitRow> row : appRows.entrySet()) {
            row.getValue().refreshAppIcon();
            com.subhub.app.people.PersonSnapshot.Allowance value = values.get(row.getKey());
            String usage = value == null || value.usedMillis < 0 ? getString(R.string.role_unknown_data) : getString(R.string.limits_usage_only, formatUsage(value.usedMillis));
            row.getValue().renderUsage(usage, 0, false);
            order.put(row.getKey(), value == null ? Double.POSITIVE_INFINITY
                    : AppTimeOrder.remainingFraction(value.usedMillis, value.budgetMillis));
        }
        orderRows(order);
    }

    private void renderTimerUsage() {
        if (binding == null || timers == null || manager == null) return;
        if (FeatureEditorSession.remote(this)) { renderRemoteUsage(); return; }
        long now = System.currentTimeMillis();
        Set<String> included = manager.getTimeLimitPackages();
        AppTimerManager.Settings saved = timers.loadSettings();
        Map<String, AppTimerManager.UsageSnapshot> usage = timers.snapshots(included, now, saved);
        long totalUsed = usage.get("").totalUsedMillis;
        Integer totalDraft = readMinutes(binding.totalLimitMinutes, true);
        int totalMinutes = totalDraft == null ? saved.totalMinutes : totalDraft;
        boolean combined = binding.totalLimitEnabled.isChecked(),
                individual = binding.perAppLimitEnabled.isChecked();
        long totalBudget = AppTimerManager.minutesToMillis(totalMinutes);
        long sharedRemaining = Math.max(0L, totalBudget - totalUsed);
        String used = formatUsage(totalUsed);
        UiIdentity.setTextIfChanged(binding.limitsTodayAmount, used);
        UiIdentity.setTextIfChanged(binding.limitsTodayScope, getString(R.string.limits_today_scope, included.size()));
        UiIdentity.setTextIfChanged(binding.timerUsageStatus, getText(
                !combined && !individual
                        ? R.string.limits_off
                        : included.isEmpty()
                                ? R.string.limits_no_apps
                                : !manager.isEffectivelyArmed(now)
                                        ? R.string.limits_protection_off
                                        : !accessibilityEnabled()
                                                ? R.string.limits_access_needed
                                                : !com.subhub.app.service
                                                                .ScreenshotAccessibilityService
                                                                .isRunning()
                                                        ? R.string.limits_waiting_service
                                                        : R.string.limits_tracking));
        UiIdentity.setTextIfChanged(binding.limitsCombinedUsage,
                combined
                        ? sharedRemaining == 0L
                                ? getString(R.string.limits_shared_reached)
                                : getString(
                                        R.string.limits_usage_remaining,
                                        used,
                                        formatUsage(sharedRemaining))
                        : getString(R.string.limits_usage_only, used));
        binding.limitsCombinedProgress.setVisibility(combined ? View.VISIBLE : View.GONE);
        binding.limitsCombinedProgress.setProgress(LimitsUsage.percent(totalUsed, totalBudget));
        Map<String, ExtraTimeAllowance> credits = com.subhub.app.remote.ExtraTimeRequests.allowances(
                FeatureEditorSession.context(this), appRows.keySet(), now);
        Map<String, Double> order = new LinkedHashMap<>();
        for (Map.Entry<String, AppLimitRow> entry : appRows.entrySet()) {
            AppTimerManager.UsageSnapshot current = usage.get(entry.getKey());
            if (current == null) continue;
            Integer draft = readMinutes(entry.getValue().allowance, true);
            int minutes = draft == null ? timers.allowanceMinutes(entry.getKey()) : draft;
            long budget = AppTimerManager.minutesToMillis(minutes);
            ExtraTimeAllowance extra = credits.getOrDefault(entry.getKey(), ExtraTimeAllowance.NONE)
                    .forUsage(current, AppTimerManager.minutesToMillis(saved.totalMinutes));
            long effectiveBudget = extra.individualBudget(budget);
            LimitsUsage state =
                    LimitsUsage.forApp(
                            current.appUsedMillis,
                            effectiveBudget,
                            totalUsed,
                            totalBudget,
                            individual,
                            combined);
            long remaining = state.limited ? extra.remaining(current.appUsedMillis, budget, totalUsed, totalBudget, individual, combined)
                    : state.remainingMillis;
            boolean limited = state.limited;
            String description =
                    limited
                            ? remaining == 0L
                                    ? getString(R.string.limits_reached)
                                    : getString(
                                            R.string.limits_usage_remaining,
                                            formatUsage(current.appUsedMillis),
                                            formatUsage(remaining))
                            : getString(
                                    R.string.limits_usage_only, formatUsage(current.appUsedMillis));
            double fraction = AppTimeOrder.forApp(current.appUsedMillis,budget,totalUsed,totalBudget,
                    individual,combined,extra);
            order.put(entry.getKey(),fraction);
            entry.getValue().renderUsage(description, state.progressPercent, limited);
        }
        orderRows(order);
    }

    private void orderRows(Map<String, Double> fractions) {
        // Keep the focused editor under the user's finger. Reorder after its draft is committed.
        for (EditText input : allowanceInputs.values()) if (input.hasFocus()) return;
        List<String> names = new ArrayList<>(appRows.keySet());
        names.sort((a,b) -> {
            double left=fractions.containsKey(a)?fractions.get(a):Double.POSITIVE_INFINITY;
            double right=fractions.containsKey(b)?fractions.get(b):Double.POSITIVE_INFINITY;
            return AppTimeOrder.compareFractions(left,appRows.get(a).appLabel,a,right,appRows.get(b).appLabel,b);
        });
        List<AppLimitRow> current = new ArrayList<>();
        for(int i=0;i<binding.perAppAllowancesList.getChildCount();i++)
            if(binding.perAppAllowancesList.getChildAt(i) instanceof AppLimitRow)
                current.add((AppLimitRow)binding.perAppAllowancesList.getChildAt(i));
        boolean same=current.size()==names.size();
        for(int i=0;same&&i<names.size();i++)same=current.get(i)==appRows.get(names.get(i));
        if(same)return;
        binding.perAppAllowancesList.removeAllViews();
        for(String name:names) {
            if(binding.perAppAllowancesList.getChildCount()>0) {
                View divider=new View(this);divider.setBackgroundResource(R.color.outline_subtle);
                binding.perAppAllowancesList.addView(divider,new LinearLayout.LayoutParams(-1,dp(1)));
            }
            binding.perAppAllowancesList.addView(appRows.get(name),new LinearLayout.LayoutParams(-1,-2));
        }
    }

    private Integer readMinutes(EditText input, boolean required) {
        String value = input.getText() == null ? "" : input.getText().toString().trim();
        if (!required) {
            try {
                return AppTimerManager.sanitizeMinutes(Integer.parseInt(value));
            } catch (NumberFormatException ignored) {
                return 1;
            }
        }
        try {
            int minutes = Integer.parseInt(value);
            return minutes >= 1 && minutes <= 1440 ? minutes : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String formatUsage(long millis) {
        if (millis > 0L && millis < 60_000L) return getString(R.string.limits_less_than_minute);
        long totalMinutes = Math.max(0L, millis) / 60_000L;
        long hours = totalMinutes / 60L;
        long minutes = totalMinutes % 60L;
        return hours > 0L ? hours + "h " + minutes + "m" : minutes + "m";
    }

    private boolean accessibilityEnabled() {
        return manager.isAccessibilityEnabled();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        FeatureEditorSession.saveState(this, state);
        Bundle drafts = restoredDrafts == null ? new Bundle() : new Bundle(restoredDrafts);
        for (Map.Entry<String, EditText> entry : allowanceInputs.entrySet())
            drafts.putString(entry.getKey(), entry.getValue().getText().toString());
        state.putBundle("allowance_drafts", drafts);
        state.putBoolean("timer_drafts_dirty", dirtyTimers);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        usageHandler.removeCallbacksAndMessages(null);
        autoSaveHandler.removeCallbacksAndMessages(null);
        binding = null;
        super.onDestroy();
    }
    @Override protected void onRestoreInstanceState(Bundle state) {
        // Retain raw input only for the same current internal draft; stale widget bundles cannot write newer state.
        if (!FeatureEditorSession.internal(this) || FeatureEditorSession.restoreInternalWidgets(this, state)) {
            super.onRestoreInstanceState(state);
        }
    }

}
