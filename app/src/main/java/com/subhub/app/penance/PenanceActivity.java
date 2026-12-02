package com.subhub.app.penance;

import com.subhub.app.configuration.FeatureEditorSession;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import androidx.appcompat.app.AlertDialog;
import androidx.lifecycle.Lifecycle;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.snackbar.Snackbar;
import com.subhub.app.BuildConfig;
import com.subhub.app.R;
import com.subhub.app.databinding.ActivityPenanceBinding;
import com.subhub.app.security.ControllerEditMode;
import com.subhub.app.security.ControllerPinGate;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.util.ForegroundSnackbar;
import com.subhub.app.util.InputBounds;
import com.subhub.app.util.PrimaryHeader;
import com.subhub.app.util.SubHubNavigation;
import com.subhub.app.util.ThemedDialogs;
import com.subhub.app.util.UiIdentity;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Styled local ledger and explicit PayPal settlement surface. */
public final class PenanceActivity extends AppCompatActivity {
    public static final String EXTRA_BEGIN_PAID_PAUSE =
            "com.subhub.app.extra.BEGIN_PAID_PAUSE";
    private ActivityPenanceBinding binding;
    private Snackbar walletMessage;
    private PenanceManager manager;
    private PenanceRuleSettings ruleSettings;
    private List<RuleFields> ruleFields;
    private RuleFields taskFailureRule;
    private PayPalCredentialStore paypalCredentials;
    private PayPalOrdersClient paypalClient;
    private String activeClientMetadataId = "";
    private boolean checkoutBusy;
    private boolean populatingRules;
    private boolean historyExpanded;
    public static final String EXTRA_SHOW_CONNECTION = "wallet_show_connection";
    private WalletConnectionController connection;
    private final Map<String, WalletActionRow> walletActions = new java.util.LinkedHashMap<>();
    private final Map<String, View> walletEditors = new java.util.LinkedHashMap<>();
    private final Map<String, Integer> walletTitles = new java.util.LinkedHashMap<>();
    private int overviewScroll;
    private androidx.activity.OnBackPressedCallback editorBack;
    private String expandedWalletSection = "";
    private final Handler ruleSaveHandler = new Handler(Looper.getMainLooper());
    private final Runnable persistRules = () -> saveRules(false);
    private boolean dirtyRules;
    private final TextWatcher ruleMathWatcher = new TextWatcher() {
        @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) {}
        @Override public void onTextChanged(CharSequence value, int start, int before, int count) {}
        @Override public void afterTextChanged(Editable value) {
            renderRuleMathPreview();
            scheduleRulesSave();
        }
    };
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            render();
            timer.postDelayed(this, 1000L);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!FeatureEditorSession.attach(this, "wallet", savedInstanceState)) return;
        binding = ActivityPenanceBinding.inflate(getLayoutInflater());
        taskFailureRule = new RuleFields(PenanceInfraction.TASK_FAILURE,
                binding.ruleTaskFailureEnabled, binding.ruleTaskFailureAmount, null);
        ruleFields = List.of(
                new RuleFields(PenanceInfraction.NEW_DETECTION,
                        binding.ruleDetectionEnabled, binding.ruleDetectionAmount, binding.detectionBatch),
                new RuleFields(PenanceInfraction.CENSORED_DWELL,
                        binding.ruleDwellEnabled, binding.ruleDwellAmount, binding.dwellSeconds),
                new RuleFields(PenanceInfraction.CENSORED_TAP,
                        binding.ruleTapEnabled, binding.ruleTapAmount, null),
                new RuleFields(PenanceInfraction.WATCHED_APP_OPEN,
                        binding.ruleAppOpenEnabled, binding.ruleAppOpenAmount, null),
                new RuleFields(PenanceInfraction.EXTRA_TIME_REQUEST,
                        binding.ruleExtraTimeRequestEnabled, binding.ruleExtraTimeRequestAmount, null),
                taskFailureRule,
                new RuleFields(PenanceInfraction.TAMPER_ATTEMPT,
                        binding.ruleTamperEnabled, binding.ruleTamperAmount, binding.tamperCooldownMinutes));
        setContentView(binding.getRoot());
        PrimaryHeader.bind(binding.getRoot(), R.drawable.ic_nav_money,
                R.string.penance_title, 0);
        ruleSettings = PenanceRuleSettings.forEditor(FeatureEditorSession.context(this));
        manager = ruleSettings instanceof PenanceManager ? (PenanceManager) ruleSettings : null;
        if (FeatureEditorSession.remote(this)) {
            bindRemoteRules();
            return;
        }
        paypalCredentials = new PayPalCredentialStore(this);
        paypalClient = new PayPalOrdersClient(this);
        if (savedInstanceState != null) {
            expandedWalletSection = savedInstanceState.getString("wallet_section", "");
            overviewScroll = savedInstanceState.getInt("wallet_overview_scroll", 0);
            historyExpanded = savedInstanceState.getBoolean("wallet_history_expanded", false);
        }
        arrangeWalletSections();
        binding.walletHistoryMore.setOnClickListener(
                view -> {
                    historyExpanded = !historyExpanded;
                    render();
                });
        SubHubNavigation.bind(this, binding.getRoot(), SubHubNavigation.Screen.MONEY);
        populateRules();
        attachRuleMathListeners();

        PrimaryHeader.backButton(binding.getRoot()).setOnClickListener(view -> openWalletEditor(""));
        editorBack =
                new androidx.activity.OnBackPressedCallback(!expandedWalletSection.isEmpty()) {
                    @Override
                    public void handleOnBackPressed() {
                        openWalletEditor("");
                    }
                };
        getOnBackPressedDispatcher().addCallback(this, editorBack);
        PrimaryHeader.editLockButton(binding.getRoot())
                .setOnClickListener(view -> toggleEditSession());
        binding.buttonSettle.setOnClickListener(view -> {
                    if (!paypalCredentials.hasCredentials()
                            && !validExternalUrl(manager.getPayPalLink())
                            && FeatureEditorSession.canEdit(this, "wallet")) {
                        openWalletEditor("paypal");
                    } else beginCheckout();
                });
        binding.buttonResumeCheckout.setOnClickListener(view -> openApprovalUrl());
        binding.buttonConfirmPayment.setOnClickListener(view -> confirmPayment());
        binding.buttonCancelCheckout.setOnClickListener(view -> cancelCheckout());
        binding.buttonForgiveLatest.setOnClickListener(view -> forgiveLatest());
        binding.buttonClearUnpaid.setOnClickListener(view -> confirmClearUnpaid());
        binding.buttonTestStrike.setVisibility(BuildConfig.DEBUG ? View.VISIBLE : View.GONE);
        binding.buttonTestStrike.setOnClickListener(view -> {
            long now = System.currentTimeMillis();
            int charged = manager.recordInfraction(PenanceInfraction.NEW_DETECTION, 1, now);
            PenanceChargeNotifier.show(this, manager,
                    PenanceInfraction.NEW_DETECTION, charged, now);
            render();
        });
        renderRuleMathPreview();
        render();
        applyEditState();
        handlePayPalReturn(getIntent());
        if (getIntent().getBooleanExtra(EXTRA_BEGIN_PAID_PAUSE, false)) {
            getIntent().removeExtra(EXTRA_BEGIN_PAID_PAUSE);
            binding.getRoot().post(() -> beginCheckout(true));
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (com.subhub.app.people.DummySubPreview.isRequested(intent)
                && !FeatureEditorSession.internal(this)) { finish(); return; }
        if (FeatureEditorSession.remote(this)) { if (!FeatureEditorSession.canView(this, "wallet")) finish(); return; }
        if (intent.getBooleanExtra(SubHubNavigation.EXTRA_SECTION_HOME, false)) showSectionHome();
        handlePayPalReturn(intent);
        showConnectionIfRequested();
    }

    public void showSectionHome() {
        openWalletEditor("");
    }

    @Override protected void onResume() {
        super.onResume();
        if (binding == null || isFinishing()) return;
        if (FeatureEditorSession.remote(this)) { if (!FeatureEditorSession.canView(this, "wallet")) finish(); return; }
        if (manager != null) manager.recoverUnsubmittedAutomaticCheckout();
        applyEditState();
        connection.onResume();
        showConnectionIfRequested();
        timer.removeCallbacks(tick);
        timer.post(tick);
    }

    private void bindRemoteRules() {
        binding.walletOverview.setVisibility(View.GONE);
        binding.walletEditor.setVisibility(View.VISIBLE);
        View[] editors = {binding.ruleConfigCard, binding.safetyConfigCard,
                binding.paidPauseConfigCard};
        android.view.ViewGroup container = (android.view.ViewGroup) binding.walletEditor;
        for (View editor : editors) {
            if (editor.getParent() instanceof android.view.ViewGroup)
                ((android.view.ViewGroup) editor.getParent()).removeView(editor);
        }
        container.removeAllViews();
        for (View editor : editors) {
            editor.setVisibility(View.VISIBLE);
            android.widget.LinearLayout.LayoutParams params =
                    (android.widget.LinearLayout.LayoutParams) editor.getLayoutParams();
            params.topMargin = editor == editors[0] ? 0
                    : getResources().getDimensionPixelSize(R.dimen.ui_gap_section);
            container.addView(editor);
        }
        populateRules(); attachRuleMathListeners(); renderRuleMathPreview();
        PrimaryHeader.backButton(binding.getRoot()).setOnClickListener(view -> finish());
        FeatureEditorSession.bind(this, binding.getRoot(), "wallet", () -> saveRules(true));
    }

    private void arrangeWalletSections() {
        walletDestination(
                "rules",
                R.string.tribute_rules_title,
                R.drawable.ic_tab_settings,
                binding.ruleConfigCard);
        walletDestination(
                "limits",
                R.string.tribute_spending_limits_title,
                R.drawable.ic_ux_lock,
                binding.safetyConfigCard);
        walletDestination(
                "pause",
                R.string.tribute_paid_pauses_title,
                R.drawable.ic_nav_limits, binding.paidPauseConfigCard);
        com.subhub.app.databinding.ViewWalletConnectionBinding panel =
                com.subhub.app.databinding.ViewWalletConnectionBinding.inflate(
                        getLayoutInflater(), binding.walletEditor, false);
        binding.walletEditor.addView(panel.getRoot());
        walletDestination(
                "paypal",
                R.string.wallet_connection_title,
                R.drawable.ic_settings_wallet,
                panel.getRoot());
        connection =
                new WalletConnectionController(this, panel, walletActions.get("paypal").summary(),
                        this::showMessage);
        walletDestination(
                "corrections",
                R.string.tribute_adjustments_title,
                R.drawable.ic_ux_lock,
                binding.correctionsCard);
        walletActions.get("corrections").summary().setVisibility(View.GONE);
        displayWalletSections();
    }

    private void walletDestination(String key, int title, int icon, View control) {
        if (!walletActions.isEmpty()) {
            View line = new View(this);
            line.setBackgroundResource(R.color.outline_subtle);
            android.widget.LinearLayout.LayoutParams lineParams =
                    new android.widget.LinearLayout.LayoutParams(-1, dp(1));
            lineParams.setMarginStart(dp(54));
            lineParams.setMarginEnd(dp(16));
            binding.walletActions.addView(line, lineParams);
        }
        WalletActionRow row = new WalletActionRow(this, title, icon);
        row.setTag("wallet:" + key);
        row.setOnClickListener(view -> openWalletEditor(key));
        binding.walletActions.addView(row, new android.widget.LinearLayout.LayoutParams(-1, -2));
        walletActions.put(key, row);
        walletEditors.put(key, control);
        walletTitles.put(key, title);
    }

    private void openWalletEditor(String key) {
        if (!key.isEmpty() && !FeatureEditorSession.canEdit(this, "wallet")) return;
        if (expandedWalletSection.isEmpty()) overviewScroll = binding.walletScroll.getScrollY();
        if (FeatureEditorSession.canEdit(this, "wallet")) commitRules(false);
        View focused = getCurrentFocus();
        if (focused != null) {
            ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(focused.getWindowToken(), 0);
            focused.clearFocus();
        }
        expandedWalletSection = key;
        displayWalletSections();
        binding.walletScroll.post(
                () ->
                        binding.walletScroll.scrollTo(
                                0, expandedWalletSection.isEmpty() ? overviewScroll : 0));
        render();
    }

    private void displayWalletSections() {
        boolean dom = FeatureEditorSession.canEdit(this, "wallet");
        if (!dom) expandedWalletSection = "";
        boolean overview = expandedWalletSection.isEmpty();
        binding.walletOverview.setVisibility(overview ? View.VISIBLE : View.GONE);
        binding.walletEditor.setVisibility(overview ? View.GONE : View.VISIBLE);
        binding.walletManagement.setVisibility(dom ? View.VISIBLE : View.GONE);
        for (Map.Entry<String, View> entry : walletEditors.entrySet())
            entry.getValue()
                    .setVisibility(
                            entry.getKey().equals(expandedWalletSection)
                                    ? View.VISIBLE
                                    : View.GONE);
        PrimaryHeader.backButton(binding.getRoot()).setVisibility(overview ? View.GONE : View.VISIBLE);
        PrimaryHeader.bind(
                binding.getRoot(),
                overview ? R.drawable.ic_nav_money : 0,
                overview ? R.string.penance_title : walletTitles.get(expandedWalletSection),
                0);
        PrimaryHeader.subtitle(binding.getRoot()).setText(com.subhub.app.people.ProfileNames.get(this, false));
        PrimaryHeader.subtitle(binding.getRoot()).setVisibility(
                ControllerPinManager.isDomModeActive() ? View.VISIBLE : View.GONE);
        if (editorBack != null) editorBack.setEnabled(!overview);
    }

    private void showConnectionIfRequested() {
        if (!getIntent().getBooleanExtra(EXTRA_SHOW_CONNECTION, false)) return;
        getIntent().removeExtra(EXTRA_SHOW_CONNECTION);
        if (FeatureEditorSession.canEdit(this, "wallet")) openWalletEditor("paypal");
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        // Remote writes stay in the identity-bound draft until Apply is chosen.
        commitRules(false);
        FeatureEditorSession.saveState(this, state);
        state.putString("wallet_section", expandedWalletSection);
        state.putInt("wallet_overview_scroll", overviewScroll);
        state.putBoolean("wallet_history_expanded", historyExpanded);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onRestoreInstanceState(Bundle state) {
        // Raw input survives only while the same retained draft and authority are still current.
        if (FeatureEditorSession.internal(this)
                && !FeatureEditorSession.restoreInternalWidgets(this, state)) return;
        // Restored CompoundButton callbacks must not overwrite newer saved tribute choices.
        populatingRules = true;
        try {
            super.onRestoreInstanceState(state);
        } finally {
            populatingRules = false;
        }
        if (binding != null) {
            if (!FeatureEditorSession.internal(this)) populateRules();
            renderRuleMathPreview();
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toggleEditSession() {
        if (ControllerPinManager.isDomModeActive()) {
            // Flush the last edit before leaving the role that is allowed to save it.
            commitRules(true);
            FeatureEditorSession.leaveEditor(this);
        } else ControllerPinGate.unlock(this, this::applyEditState, false);
    }

    private void applyEditState() {
        if (binding == null) return;
        boolean editing = FeatureEditorSession.canEdit(this, "wallet");
        ControllerEditMode.renderButton(this, PrimaryHeader.editLockButton(binding.getRoot()));
        PrimaryHeader.editLockButton(binding.getRoot())
                .setVisibility(editing && ControllerEditMode.canSwitchWorkspace(this) ? View.VISIBLE : View.GONE);
        PrimaryHeader.subtitle(binding.getRoot()).setText(com.subhub.app.people.ProfileNames.get(this, false));
        PrimaryHeader.subtitle(binding.getRoot()).setVisibility(
                ControllerPinManager.isDomModeActive() ? View.VISIBLE : View.GONE);
        displayWalletSections();
        if (connection != null) connection.refresh();
        View[] editable = { binding.ruleTaskFailureEnabled, binding.ruleTaskFailureAmount, binding.ruleDetectionEnabled,
                binding.ruleDetectionAmount, binding.detectionBatch, binding.ruleDwellEnabled,
                binding.ruleDwellAmount, binding.dwellSeconds,
                binding.ruleTapEnabled, binding.ruleTapAmount,
                binding.ruleAppOpenEnabled, binding.ruleAppOpenAmount,
                binding.ruleExtraTimeRequestEnabled, binding.ruleExtraTimeRequestAmount, binding.dailyCap,
                binding.ruleTamperEnabled, binding.ruleTamperAmount,
                binding.tamperCooldownMinutes,
                binding.weeklyCap, binding.mercyMinutes,
                binding.paidPauseEnabled, binding.paidPauseAmount,
                binding.paidPauseMinutes,
                binding.buttonForgiveLatest, binding.buttonClearUnpaid, binding.buttonTestStrike};
        for (View view : editable) view.setEnabled(editing);
        syncRuleInputStates();
        SubHubNavigation.bind(this, binding.getRoot(), SubHubNavigation.Screen.MONEY);
        render();
    }

    @Override protected void onPause() {
        ruleSaveHandler.removeCallbacks(persistRules);
        if (FeatureEditorSession.canEdit(this, "wallet")) saveRules(false);
        timer.removeCallbacks(tick);
        super.onPause();
    }

    @Override protected void onStop() {
        ForegroundSnackbar.dismiss(walletMessage);
        walletMessage = null;
        super.onStop();
    }

    private void populateRules() {
        populatingRules = true;
        for (RuleFields rule : ruleFields) {
            rule.toggle.setChecked(ruleSettings.isInfractionEnabled(rule.infraction));
            rule.amount.setText(decimalEuros(ruleSettings.getInfractionCents(rule.infraction)));
            // Dwell timing is synchronized by toggle changes and the edit-state pass.
            syncRuleInputState(rule,
                    rule.infraction == PenanceInfraction.CENSORED_DWELL ? null : rule.timing);
        }
        binding.dailyCap.setText(decimalEuros(ruleSettings.getDailyCapCents()));
        binding.weeklyCap.setText(decimalEuros(ruleSettings.getWeeklyCapCents()));
        binding.mercyMinutes.setText(String.valueOf(ruleSettings.getMercyMinutes()));
        binding.dwellSeconds.setText(String.valueOf(ruleSettings.getDwellSeconds()));
        binding.detectionBatch.setText(String.valueOf(ruleSettings.getDetectionBatch()));
        binding.tamperCooldownMinutes.setText(
                String.valueOf(ruleSettings.getTamperCooldownMinutes()));
        PaidPauseRuleSettings paidPause = PaidPauseRuleSettings.forEditor(FeatureEditorSession.context(this));
        binding.paidPauseEnabled.setChecked(paidPause.isEnabled());
        binding.paidPauseAmount.setText(decimalEuros(paidPause.getPriceCents()));
        binding.paidPauseMinutes.setText(String.valueOf(paidPause.getDurationMinutes()));
        populatingRules = false;
        syncPaidPauseInputs();
    }

    private record RuleFields(PenanceInfraction infraction, CompoundButton toggle, EditText amount,
                              EditText timing) {}

    private void syncRuleInputStates() {
        syncRuleInputState(taskFailureRule, taskFailureRule.timing);
        for (RuleFields rule : ruleFields) {
            if (rule != taskFailureRule) syncRuleInputState(rule, rule.timing);
        }
        syncPaidPauseInputs();
    }

    private void syncPaidPauseInputs() {
        if (binding == null) return;
        boolean enabled = binding.paidPauseEnabled.isChecked();
        boolean editable = enabled && FeatureEditorSession.canEdit(this, "wallet");
        binding.paidPauseAmount.setEnabled(editable);
        binding.paidPauseMinutes.setEnabled(editable);
    }

    private void syncRuleInputState(RuleFields rule, EditText timing) {
        boolean editable = rule.toggle.isChecked() && FeatureEditorSession.canEdit(this, "wallet");
        rule.amount.setEnabled(editable);
        if (timing != null) timing.setEnabled(editable);
    }

    private void attachRuleMathListeners() {
        for (RuleFields rule : ruleFields) attachRuleToggle(rule);
        binding.paidPauseEnabled.setOnCheckedChangeListener((button, checked) -> {
            if (!populatingRules && !FeatureEditorSession.canEdit(this, "wallet")) {
                populateRules();
                return;
            }
            if (!populatingRules && !checked) {
                PaidPauseRuleSettings pause = PaidPauseRuleSettings.forEditor(FeatureEditorSession.context(this));
                pause.configure(false, pause.getPriceCents(), pause.getDurationMinutes());
            }
            syncPaidPauseInputs();
            scheduleRulesSave();
        });
        EditText[] inputs = {binding.ruleTaskFailureAmount, binding.ruleDetectionAmount, binding.detectionBatch,
                binding.ruleDwellAmount, binding.ruleTapAmount, binding.ruleAppOpenAmount,
                binding.ruleExtraTimeRequestAmount,
                binding.ruleTamperAmount, binding.tamperCooldownMinutes,
                binding.dailyCap, binding.weeklyCap, binding.mercyMinutes,
                binding.dwellSeconds, binding.paidPauseAmount, binding.paidPauseMinutes};
        for (EditText input : inputs) {
            input.addTextChangedListener(ruleMathWatcher);
            input.setOnFocusChangeListener((view, focused) -> {
                if (!focused) commitRules(true);
            });
            input.setOnEditorActionListener((view, actionId, event) -> {
                if (actionId != EditorInfo.IME_ACTION_DONE) return false;
                commitRules(true);
                view.clearFocus();
                return false;
            });
        }
    }

    private void attachRuleToggle(RuleFields rule) {
        rule.toggle.setOnCheckedChangeListener((button, checked) -> {
            if (!populatingRules && !FeatureEditorSession.canEdit(this, "wallet")) {
                populateRules();
                return;
            }
            if (!populatingRules && !checked) ruleSettings.disableInfraction(rule.infraction);
            syncRuleInputState(rule, rule.timing);
            renderRuleMathPreview();
            scheduleRulesSave();
        });
    }

    private void scheduleRulesSave() {
        if (populatingRules || !FeatureEditorSession.canEdit(this, "wallet")) return;
        dirtyRules = true;
        ruleSaveHandler.removeCallbacks(persistRules);
        ruleSaveHandler.postDelayed(persistRules, 450L);
    }

    private void commitRules(boolean restoreIfInvalid) {
        if (populatingRules || !FeatureEditorSession.canEdit(this, "wallet")) return;
        ruleSaveHandler.removeCallbacks(persistRules);
        if (!saveRules(restoreIfInvalid) && restoreIfInvalid) {
            populateRules();
            dirtyRules = false;
            renderRuleMathPreview();
        }
    }

    private void renderRuleMathPreview() {
        if (binding == null) return;
        binding.ruleMathPreview.setVisibility(View.VISIBLE);
        long now = System.currentTimeMillis();
        if (manager != null && ruleSettings.isEnabled() && ruleSettings.isInfractionEnabled(PenanceInfraction.NEW_DETECTION)) {
            if (manager.getDailyRemainingCents(now) == 0) {
                binding.ruleMathPreview.setText(R.string.penance_daily_cap_reached);
                return;
            }
            if (manager.getWeeklyRemainingCents(now) == 0) {
                binding.ruleMathPreview.setText(R.string.penance_weekly_cap_reached);
                return;
            }
        }
        Integer cents = parseEuros(binding.ruleDetectionAmount.getText().toString());
        Integer batch = parseInteger(binding.detectionBatch.getText().toString());
        Integer daily = parseEuros(binding.dailyCap.getText().toString());
        Integer weekly = parseEuros(binding.weeklyCap.getText().toString());
        if (cents == null || batch == null || daily == null || weekly == null
                || cents < PenancePolicy.MIN_STRIKE_CENTS
                || cents > PenancePolicy.MAX_STRIKE_CENTS
                || batch < PenancePolicy.MIN_DETECTION_BATCH
                || batch > PenancePolicy.MAX_DETECTION_BATCH
                || daily < cents || weekly < daily) {
            binding.ruleMathPreview.setText(R.string.penance_rule_math_invalid);
            return;
        }
        if (FeatureEditorSession.internal(this)) {
            binding.ruleMathPreview.setText(R.string.internal_penalty_rules_notice);
        } else {
            binding.ruleMathPreview.setText("");
            binding.ruleMathPreview.setVisibility(View.GONE);
        }
    }

    private boolean saveRules(boolean showInvalid) {
        if (binding == null || populatingRules || !FeatureEditorSession.canEdit(this, "wallet")) return false;
        if (!dirtyRules) return true;
        Map<PenanceInfraction, Integer> rules = new EnumMap<>(PenanceInfraction.class);
        for (RuleFields rule : ruleFields) {
            if (!rule.toggle.isChecked()) continue;
            Integer amount = parseEuros(rule.amount.getText().toString());
            if (amount == null || amount < PenancePolicy.MIN_STRIKE_CENTS
                    || amount > PenancePolicy.MAX_STRIKE_CENTS) {
                if (showInvalid) showMessage(R.string.penance_rules_invalid);
                return false;
            }
            rules.put(rule.infraction, amount);
        }
        boolean enabled = !rules.isEmpty();
        Integer daily = parseEuros(binding.dailyCap.getText().toString());
        Integer weekly = parseEuros(binding.weeklyCap.getText().toString());
        Integer mercy = parseInteger(binding.mercyMinutes.getText().toString());
        Integer dwell = parseInteger(binding.dwellSeconds.getText().toString());
        Integer detectionBatch = parseInteger(binding.detectionBatch.getText().toString());
        Integer tamperCooldown = parseInteger(
                binding.tamperCooldownMinutes.getText().toString());
        Integer pausePrice = parseEuros(binding.paidPauseAmount.getText().toString());
        Integer pauseMinutes = parseInteger(binding.paidPauseMinutes.getText().toString());
        int largestCost = 0;
        for (int cost : rules.values()) largestCost = Math.max(largestCost, cost);
        if (daily == null || weekly == null || mercy == null || dwell == null
                || detectionBatch == null
                || tamperCooldown == null
                || pausePrice == null || pauseMinutes == null
                || daily < largestCost || weekly < daily
                || daily > PenancePolicy.MAX_DAILY_CENTS
                || weekly > PenancePolicy.MAX_WEEKLY_CENTS
                || mercy < 0 || mercy > PenancePolicy.MAX_MERCY_MINUTES
                || dwell < PenancePolicy.MIN_DWELL_SECONDS
                || dwell > PenancePolicy.MAX_DWELL_SECONDS
                || detectionBatch < PenancePolicy.MIN_DETECTION_BATCH
                || detectionBatch > PenancePolicy.MAX_DETECTION_BATCH
                || tamperCooldown < PenanceManager.MIN_TAMPER_COOLDOWN_MINUTES
                || tamperCooldown > PenanceManager.MAX_TAMPER_COOLDOWN_MINUTES
                || pausePrice < PaidPauseManager.MIN_PRICE_CENTS
                || pausePrice > PaidPauseManager.MAX_PRICE_CENTS
                || pauseMinutes < PaidPauseManager.MIN_DURATION_MINUTES
                || pauseMinutes > PaidPauseManager.MAX_DURATION_MINUTES) {
            if (showInvalid) showMessage(R.string.penance_rules_invalid);
            return false;
        }
        ruleSettings.configure(enabled, rules, daily, weekly, mercy, dwell, detectionBatch,
                tamperCooldown);
        PaidPauseRuleSettings.forEditor(FeatureEditorSession.context(this)).configure(binding.paidPauseEnabled.isChecked(),
                pausePrice, pauseMinutes);
        dirtyRules = false;
        if (!FeatureEditorSession.remote(this)) HardcoreAutoPayManager.schedule(this);
        render();
        return true;
    }

    private void beginCheckout() {
        beginCheckout(false);
    }

    private void beginCheckout(boolean paidPauseOnly) {
        if (paidPauseOnly && !new PaidPauseManager(FeatureEditorSession.context(this)).canPurchase()) {
            showMessage(R.string.paid_pause_unavailable);
            return;
        }
        HardcoreAutoPayManager autoPay = new HardcoreAutoPayManager(this);
        boolean autoPayConfigured = autoPay.isConfigured();
        boolean automaticContext = autoPay.isAutomaticContextActive();
        boolean autoPayEligible = automaticContext && autoPay.isEligibleNow();
        PayPalRequestPolicy.CheckoutRoute checkoutRoute = PayPalRequestPolicy.checkoutRoute(
                paidPauseOnly, automaticContext, autoPayConfigured, autoPayEligible);
        if (checkoutRoute == PayPalRequestPolicy.CheckoutRoute.BLOCKED) {
            showMessage(R.string.paypal_auto_pay_unavailable);
            render();
            return;
        }
        if (checkoutRoute == PayPalRequestPolicy.CheckoutRoute.STORED_WALLET) {
            checkoutBusy = true;
            render();
            HardcoreAutoPayEngine.run(this, true, () -> {
                checkoutBusy = false;
                if (binding != null) render();
            });
            return;
        }
        boolean paypalReady = paypalCredentials.hasCredentials();
        boolean linkReady = validExternalUrl(manager.getPayPalLink());
        if (!paypalReady && !linkReady) {
            showMessage(R.string.penance_backend_required);
            return;
        }
        PenanceManager.Settlement settlement = paidPauseOnly
                ? manager.beginPaidPauseSettlement(System.currentTimeMillis())
                : manager.beginSettlement(System.currentTimeMillis());
        if (settlement == null) {
            showMessage(R.string.penance_no_due);
            return;
        }
        if (paypalReady) createPayPalOrder(settlement);
        else {
            String approvalUrl = paymentUrl(manager.getPayPalLink(), settlement.getAmountCents(),
                    settlement.getCurrency());
            manager.bindOrder(settlement.getId(), settlement.getId(), approvalUrl);
            render();
            openApprovalUrl();
        }
    }

    private void createPayPalOrder(PenanceManager.Settlement settlement) {
        checkoutBusy = true;
        render();
        java.util.List<PayPalOrdersClient.OrderItem> bill;
        try {
            bill = PayPalOrderDetails.from(this, settlement);
        } catch (RuntimeException invalidBill) {
            checkoutBusy = false;
            manager.cancelSettlement(settlement.getId());
            showMessage(getString(R.string.penance_checkout_failed, "The local settlement bill was invalid"));
            render();
            return;
        }
        PayPalCredentialStore.Credentials credentials = paypalCredentials.load();
        paypalClient.createOrder(credentials, settlement.getId(),
                settlement.getAmountCents(), settlement.getCurrency(), false,
                bill, result -> {
                    checkoutBusy = false;
                    if (binding == null) return;
                    if (!result.isSuccess()) {
                        manager.cancelSettlement(settlement.getId());
                        showMessage(getString(R.string.penance_checkout_failed, result.error()));
                        render();
                        return;
                    }
                    if (!canProcessSettlement(settlement.getId())) {
                        manager.cancelSettlement(settlement.getId());
                        showMessage(R.string.paid_pause_unavailable);
                        render();
                        return;
                    }
                    PayPalOrdersClient.Order order = result.value();
                    activeClientMetadataId = order.clientMetadataId();
                    manager.bindOrder(settlement.getId(), order.id(), order.approvalUrl(),
                            credentials.boundaryId());
                    render();
                    openApprovalUrl();
                });
    }

    private void openApprovalUrl() {
        if (isAutomaticCheckout()) return;
        String approvalUrl = manager.getActiveApprovalUrl();
        if (!validExternalUrl(approvalUrl)) {
            showMessage(R.string.penance_payment_pending);
            return;
        }
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(approvalUrl)));
    }

    private void confirmPayment() {
        if (isAutomaticCheckout()) {
            reviewAutomaticPayment();
            return;
        }
        String settlementId = manager.getActiveSettlementId();
        String orderId = manager.getActiveOrderId();
        PenanceSnapshot snapshot = manager.snapshot(System.currentTimeMillis());
        if (settlementId.isEmpty() || snapshot.getCheckoutCents() <= 0) {
            showMessage(R.string.penance_payment_mismatch);
            return;
        }
        if (paypalCredentials.hasCredentials() && !orderId.isEmpty()
                && !orderId.equals(settlementId)) {
            capturePayPalPayment();
            return;
        }
        if (!manager.completeSettlement(settlementId, snapshot.getCheckoutCents())) {
            showMessage(R.string.penance_payment_mismatch);
            return;
        }
        showMessage(R.string.penance_payment_complete);
        render();
    }

    private boolean isAutomaticCheckout() {
        return manager.getActiveCheckoutMode() == PenanceManager.CheckoutMode.HARDCORE_AUTO;
    }

    private boolean canVerifyAutomaticPayment() {
        return binding != null && !isFinishing() && !isDestroyed() && expandedWalletSection.isEmpty()
                && getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)
                && !FeatureEditorSession.remote(this) && FeatureEditorSession.canEdit(this, "wallet");
    }

    private void reviewAutomaticPayment() {
        if (checkoutBusy || !canVerifyAutomaticPayment()) return;
        ControllerPinGate.require(this, () -> {
            PenanceManager.AutomaticReceiptReview review = manager.reviewAutomaticReceipt();
            if (review == null) {
                showMessage(R.string.paypal_recovery_original_connection);
                return;
            }
            long controllerRevision = ControllerPinManager.domWorkspaceRevision();
            if (review.savedOrderId().isEmpty()) showAutomaticOrderIdDialog(review, controllerRevision);
            else verifyAutomaticPayment(review, controllerRevision, review.savedOrderId());
        }, false);
    }

    private void showAutomaticOrderIdDialog(PenanceManager.AutomaticReceiptReview review,
            long controllerRevision) {
        LinearLayout form = ThemedDialogs.formPanel(this);
        EditText orderId = (EditText) getLayoutInflater().inflate(R.layout.view_preference_input, form, false);
        orderId.setHint(R.string.paypal_recovery_order_id);
        orderId.setSingleLine();
        orderId.setSaveEnabled(false);
        UiIdentity.inputType(orderId, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        InputBounds.limit(orderId, 72);
        form.addView(orderId);
        AlertDialog dialog = ThemedDialogs.builder(this)
                .setTitle(R.string.paypal_recovery_verify)
                .setMessage(R.string.paypal_recovery_order_help)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.paypal_recovery_verify, null)
                .create();
        dialog.setOnShowListener(ignored -> {
            ThemedDialogs.styleForm(dialog);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                String entered = orderId.getText().toString().trim();
                if (!entered.matches("[A-Za-z0-9]{1,36}")) {
                    orderId.setError(getText(R.string.paypal_recovery_order_invalid));
                    return;
                }
                dialog.dismiss();
                verifyAutomaticPayment(review, controllerRevision, entered);
            });
        });
        dialog.show();
    }

    private void verifyAutomaticPayment(PenanceManager.AutomaticReceiptReview review,
            long controllerRevision, String orderId) {
        if (checkoutBusy || !canVerifyAutomaticPayment()
                || controllerRevision != ControllerPinManager.domWorkspaceRevision()) return;
        checkoutBusy = true;
        render();
        paypalClient.lookupCompletedAutomaticReceipt(paypalCredentials.load(), review, orderId, result -> {
            checkoutBusy = false;
            if (!canVerifyAutomaticPayment() || controllerRevision != ControllerPinManager.domWorkspaceRevision()) return;
            boolean recorded = result.isSuccess() && manager.applyAutomaticReceipt(review, result.value());
            showMessage(recorded ? R.string.penance_payment_complete : R.string.paypal_recovery_unverified);
            render();
        });
    }

    private void capturePayPalPayment() {
        if (checkoutBusy || isAutomaticCheckout()) return;
        String settlementId = manager.getActiveSettlementId();
        String orderId = manager.getActiveOrderId();
        PenanceSnapshot snapshot = manager.snapshot(System.currentTimeMillis());
        if (settlementId.isEmpty() || orderId.isEmpty() || snapshot.getCheckoutCents() <= 0
                || !paypalCredentials.hasCredentials()) {
            showMessage(R.string.penance_payment_mismatch);
            return;
        }
        if (!canProcessSettlement(settlementId)) {
            manager.cancelSettlement(settlementId);
            showMessage(R.string.paid_pause_unavailable);
            render();
            return;
        }
        PayPalCredentialStore.Credentials credentials = paypalCredentials.load();
        if (!credentials.boundaryId().equals(manager.getActivePayPalBoundary())) {
            showMessage(R.string.penance_payment_boundary_changed);
            manager.cancelSettlement(settlementId);
            render();
            return;
        }
        checkoutBusy = true;
        render();
        paypalClient.captureOrder(credentials, orderId, settlementId,
                snapshot.getCheckoutCents(), ruleSettings.getCurrency(), activeClientMetadataId, result -> {
                    checkoutBusy = false;
                    if (binding == null) return;
                    if (!result.isSuccess()) {
                        showMessage(getString(R.string.penance_checkout_failed, result.error()));
                        render();
                        return;
                    }
                    PayPalOrdersClient.Capture capture = result.value();
                    if (!capture.vaultId().isEmpty() && !capture.customerId().isEmpty()) {
                        paypalCredentials.recordVaultResult(credentials,
                                capture.vaultStatus(), capture.vaultId(), capture.customerId(),
                                capture.payerEmail(), capture.payerAccountId());
                    }
                    if (!manager.completeVerifiedSettlement(settlementId, snapshot.getCheckoutCents(), capture)) {
                        showMessage(R.string.penance_payment_mismatch);
                    } else showMessage(R.string.penance_payment_complete);
                    render();
                });
    }

    private boolean canProcessSettlement(String settlementId) {
        return !manager.isPaidPauseSettlement(settlementId)
                || new PaidPauseManager(FeatureEditorSession.context(this)).canPurchase();
    }

    private void handlePayPalReturn(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return;
        Uri data = intent.getData();
        if (data == null || !"subhubapp".equalsIgnoreCase(data.getScheme())
                || !"paypal".equalsIgnoreCase(data.getHost())) return;
        String metadata = data.getQueryParameter("cmid");
        if (metadata != null && metadata.length() <= 36) activeClientMetadataId = metadata;
        if ("/checkout/cancel".equalsIgnoreCase(data.getPath())) cancelCheckout();
        else if ("/checkout/return".equalsIgnoreCase(data.getPath())) capturePayPalPayment();
    }

    private void cancelCheckout() {
        if (isAutomaticCheckout()) return;
        String settlementId = manager.getActiveSettlementId();
        manager.cancelSettlement(settlementId);
        showMessage(R.string.penance_cancelled);
        render();
    }

    private void forgiveLatest() {
        if (manager.forgiveLatestInMercy(System.currentTimeMillis())) {
            showMessage(R.string.penance_forgiven);
        } else {
            showMessage(R.string.penance_none_in_mercy);
        }
        render();
    }

    private void confirmClearUnpaid() {
        com.subhub.app.util.ThemedDialogs.builder(this)
                .setTitle(R.string.penance_clear_title)
                .setMessage(R.string.penance_clear_body)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.penance_clear_now, (dialog, which) -> {
                    manager.forgiveAllUnpaid();
                    showMessage(R.string.penance_cleared);
                    render();
                }).show();
    }

    private void render() {
        if (FeatureEditorSession.remote(this)) { renderRuleMathPreview(); return; }
        if (binding == null) return;
        if (!expandedWalletSection.isEmpty()) {
            if ("rules".equals(expandedWalletSection)) renderRuleMathPreview();
            return;
        }
        long now = System.currentTimeMillis();
        PenanceSnapshot snapshot = manager.snapshot(now);
        String due = ruleSettings.money(snapshot.getDueCents());
        UiIdentity.setTextIfChanged(binding.dueAmount, due);
        UiIdentity.setTextIfChanged(binding.mercyAmount, ruleSettings.money(snapshot.getMercyCents()));
        UiIdentity.setTextIfChanged(binding.checkoutAmount, ruleSettings.money(snapshot.getCheckoutCents()));
        UiIdentity.setTextIfChanged(binding.paidAmount, ruleSettings.money(snapshot.getPaidCents()));
        boolean checkout = snapshot.getCheckoutCents() > 0;
        boolean automaticCheckout = checkout && isAutomaticCheckout();
        boolean verificationNeeded = automaticCheckout && manager.hasAmbiguousAutomaticCheckout();
        boolean paypalReady = paypalCredentials.hasCredentials();
        boolean linkReady = validExternalUrl(manager.getPayPalLink());
        boolean paymentAvailable = paypalReady || linkReady;
        PayPalCredentialStore.VaultState vaultState = paypalCredentials.vaultState();
        CharSequence availability = vaultState.isReady() && !vaultState.maskedPayer().isEmpty()
                ? getString(R.string.paypal_vault_status_linked, vaultState.maskedPayer())
                : getText(paypalReady ? R.string.penance_payment_ready
                        : linkReady ? R.string.penance_payment_link_ready : R.string.penance_payment_unavailable);
        UiIdentity.setTextIfChanged(binding.paymentAvailability, availability);
        boolean setupNeeded = !paymentAvailable && FeatureEditorSession.canEdit(this, "wallet");
        UiIdentity.setTextIfChanged(binding.buttonSettle,
                setupNeeded ? getText(R.string.wallet_setup_paypal) : getString(R.string.wallet_pay_amount, due));
        binding.buttonSettle.setVisibility(checkout ? View.GONE : View.VISIBLE);
        binding.buttonSettle.setEnabled(
                !checkoutBusy
                        && !checkout
                        && (setupNeeded || paymentAvailable && snapshot.getDueCents() > 0));
        binding.checkoutRecoveryActions.setVisibility(
                checkout && !automaticCheckout ? View.VISIBLE : View.GONE);
        binding.buttonResumeCheckout.setVisibility(
                checkout && !automaticCheckout && !manager.getActiveApprovalUrl().isEmpty()
                        ? View.VISIBLE : View.GONE);
        binding.buttonCancelCheckout.setVisibility(
                checkout && !automaticCheckout ? View.VISIBLE : View.GONE);
        binding.buttonConfirmPayment.setVisibility(
                checkout && (!automaticCheckout || verificationNeeded && canVerifyAutomaticPayment())
                        ? View.VISIBLE : View.GONE);
        boolean sandboxOrder = checkout && paypalReady
                && !manager.getActiveOrderId().isEmpty()
                && !manager.getActiveOrderId().equals(manager.getActiveSettlementId());
        UiIdentity.setTextIfChanged(binding.buttonConfirmPayment, getText(verificationNeeded
                ? R.string.paypal_recovery_verify : sandboxOrder
                ? R.string.penance_confirm_paid : R.string.penance_confirm_link_paid));
        binding.buttonConfirmPayment.setEnabled(!checkoutBusy);
        CharSequence status = checkoutBusy ? getText(R.string.penance_checking)
                : verificationNeeded ? getText(R.string.paypal_recovery_pending)
                : automaticCheckout ? getText(R.string.paypal_auto_payment_processing)
                : checkout ? getText(R.string.penance_payment_pending) : "";
        UiIdentity.setTextIfChanged(binding.paymentStatus, status);
        binding.paymentStatus.setVisibility(
                binding.paymentStatus.length() == 0 ? View.GONE : View.VISIBLE);
        updateWalletSummaries(snapshot);
        if (expandedWalletSection.isEmpty()) renderHistory(snapshot, now);
        if ("rules".equals(expandedWalletSection)) renderRuleMathPreview();
    }

    private void updateWalletSummaries(PenanceSnapshot snapshot) {
        int enabled = 0;
        for (PenanceInfraction infraction : PenanceInfraction.values())
            if (infraction != PenanceInfraction.PAID_PAUSE
                    && ruleSettings.isInfractionEnabled(infraction)) enabled++;
        UiIdentity.setTextIfChanged(walletActions.get("rules").summary(),
                getResources().getQuantityString(R.plurals.tribute_rules_enabled_summary, enabled, enabled));
        UiIdentity.setTextIfChanged(walletActions.get("limits").summary(), getString(
                R.string.tribute_spending_limits_summary,
                ruleSettings.money(ruleSettings.getDailyCapCents()),
                ruleSettings.money(ruleSettings.getWeeklyCapCents())));
        PaidPauseRuleSettings pause = PaidPauseRuleSettings.forEditor(FeatureEditorSession.context(this));
        UiIdentity.setTextIfChanged(walletActions.get("pause").summary(),
                pause.isEnabled() ? getString(R.string.wallet_pause_summary, pause.getDurationMinutes(),
                        ruleSettings.money(pause.getPriceCents())) : getText(R.string.control_state_off));
    }

    private void renderHistory(PenanceSnapshot snapshot, long nowMillis) {
        UiIdentity.setTextIfChanged(binding.history,
                snapshot.getEvents().isEmpty() ? getText(R.string.penance_history_empty) : "");
        binding.history.setVisibility(snapshot.getEvents().isEmpty() ? View.VISIBLE : View.GONE);
        int groupCount = binding.walletHistoryList.bind(snapshot.getEvents(), nowMillis, historyExpanded ? 12 : 2);
        binding.walletHistoryMore.setVisibility(
                groupCount > 2 ? View.VISIBLE : View.GONE);
        UiIdentity.setTextIfChanged(binding.walletHistoryMore,
                getText(historyExpanded ? R.string.wallet_history_less : R.string.wallet_history_more));
    }

    private static boolean validExternalUrl(String value) {
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            return host != null && "https".equalsIgnoreCase(uri.getScheme())
                    && ("paypal.me".equalsIgnoreCase(host)
                    || "paypal.com".equalsIgnoreCase(host)
                    || host.toLowerCase(Locale.ROOT).endsWith(".paypal.com"));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static String paymentUrl(String baseUrl, int amountCents, String currency) {
        URI uri = URI.create(baseUrl);
        if (!"paypal.me".equalsIgnoreCase(uri.getHost())) return baseUrl;
        String trimmed = baseUrl;
        while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        return trimmed + "/" + String.format(Locale.ROOT, "%.2f", amountCents / 100.0)
                + WalletCurrency.requireSupported(currency);
    }

    private static Integer parseEuros(String value) {
        try {
            BigDecimal euros = new BigDecimal(value.trim().replace(',', '.'));
            return euros.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).intValueExact();
        } catch (ArithmeticException | NumberFormatException ignored) {
            return null;
        }
    }

    private static Integer parseInteger(String value) {
        try { return Integer.parseInt(value.trim()); }
        catch (NumberFormatException ignored) { return null; }
    }

    private static String decimalEuros(int cents) {
        return String.format(Locale.ROOT, "%.2f", cents / 100.0);
    }

    private void showMessage(@StringRes int resource) {
        showMessage(getText(resource), Snackbar.LENGTH_SHORT);
    }

    private void showMessage(String text) {
        showMessage(text, Snackbar.LENGTH_LONG);
    }

    private void showMessage(CharSequence text, int duration) {
        walletMessage = ForegroundSnackbar.show(this, binding == null ? null : binding.getRoot(),
                walletMessage, text, duration);
    }

    @Override protected void onDestroy() {
        ruleSaveHandler.removeCallbacksAndMessages(null);
        timer.removeCallbacks(tick);
        if (paypalClient != null) paypalClient.close();
        if (connection != null) connection.close();
        binding = null;
        super.onDestroy();
    }

}
