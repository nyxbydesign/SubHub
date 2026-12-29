package com.subhub.app.penance;

import android.content.Context;
import android.content.SharedPreferences;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.points.PointsFeaturePauses;
import com.subhub.app.security.HardcoreModeManager;
import com.subhub.app.stats.StatsRepository;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.settings.SettingsRepository;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Local, bounded penance ledger. Detection can create debt entries, but this class never initiates
 * a network request or payment by itself.
 */
public final class PenanceManager implements PenanceRuleSettings {
    public static final String PREFS_NAME = "subhub_penance";
    public static final int DEFAULT_STRIKE_CENTS = 100;
    public static final int DEFAULT_DAILY_CAP_CENTS = 500;
    public static final int DEFAULT_WEEKLY_CAP_CENTS = 2_000;
    public static final int DEFAULT_MERCY_MINUTES = 10;
    public static final int DEFAULT_DWELL_SECONDS = 10;
    public static final int DEFAULT_DETECTION_BATCH = 1;
    public static final int DEFAULT_TAMPER_COOLDOWN_MINUTES = 5;
    public static final int MIN_TAMPER_COOLDOWN_MINUTES = 1;
    public static final int MAX_TAMPER_COOLDOWN_MINUTES = 1_440;
    public static final String CURRENCY = "EUR";
    private static final String KEY_CURRENCY = "wallet_currency";
    private static final String KEY_ENABLED = "enabled";
    public static final String KEY_RULE_PARTICIPATION_MIGRATED = "rule_participation_migrated_v1";
    private static final String KEY_STRIKE_CENTS = "strike_cents";
    private static final String KEY_DAILY_CAP_CENTS = "daily_cap_cents";
    private static final String KEY_WEEKLY_CAP_CENTS = "weekly_cap_cents";
    private static final String KEY_MERCY_MINUTES = "mercy_minutes";
    private static final String KEY_DWELL_SECONDS = "dwell_seconds";
    private static final String KEY_DETECTION_BATCH = "detection_batch";
    private static final String KEY_DETECTION_REMAINDER = "detection_batch_remainder";
    private static final String KEY_TAMPER_COOLDOWN_MINUTES = "tamper_cooldown_minutes";
    private static final String KEY_LAST_TAMPER_AT = "last_tamper_at";
    private static final String KEY_EVENTS = "events_v1";
    private static final String KEY_TOTAL_PAID_CENTS = "total_paid_cents_v1";

    public String getCurrency() {
        String code = preferences.getString(KEY_CURRENCY, CURRENCY);
        return WalletCurrency.isSupported(code) ? code : CURRENCY;
    }

    public String money(long cents) { return WalletCurrency.format(getCurrency(), cents); }

    /** No unpaid balance or in-flight payment may be re-denominated. */
    public boolean changeCurrency(String code) {
        WalletCurrency.requireSupported(code);
        synchronized (LOCK) {
            if (code.equals(getCurrency())) return true;
            if (!getActiveOrderId().isEmpty() || !getActiveSettlementId().isEmpty()
                    || getActiveCheckoutMode() != CheckoutMode.NONE) return false;
            for (PenanceEvent event : loadEvents()) {
                if (event.getStatus() == PenanceEvent.Status.OPEN
                        || event.getStatus() == PenanceEvent.Status.CHECKOUT) return false;
            }
            // Preserve a legacy denomination's lifetime sum before later history trimming.
            totalPaidCentsLocked(loadEvents());
            // Consent must be reviewed again in the new denomination before scheduling resumes.
            new HardcoreAutoPayManager(context).disable();
            return preferences.edit().putString(KEY_CURRENCY, code)
                    .putInt(KEY_DETECTION_REMAINDER, 0).commit();
        }
    }

    private List<PenanceEvent> currentCurrencyEvents(List<PenanceEvent> events) {
        List<PenanceEvent> selected = new ArrayList<>();
        for (PenanceEvent event : events) {
            if (getCurrency().equals(event.getCurrency())) selected.add(event);
        }
        return selected;
    }

    private String totalPaidKey() {
        return totalPaidKey(getCurrency());
    }

    private static String totalPaidKey(String currency) {
        return CURRENCY.equals(currency) ? KEY_TOTAL_PAID_CENTS
                : KEY_TOTAL_PAID_CENTS + "_" + currency;
    }
    private static final String LEGACY_KEY_BACKEND_URL = "paypal_backend_url";
    public static final String KEY_PAYPAL_LINK = "paypal_payment_link";
    private static final String KEY_ORDER_ID = "active_order_id";
    private static final String KEY_APPROVAL_URL = "active_approval_url";
    private static final String KEY_PAYPAL_BOUNDARY = "active_paypal_boundary";
    private static final String KEY_CHECKOUT_MODE = "active_checkout_mode";
    private static final String KEY_AUTO_GRANT = "active_permanent_auto_grant_v1";
    private static final String KEY_AUTO_SESSION = "active_permanent_auto_session_v1";
    private static final String KEY_AUTO_UNSUBMITTED = "active_permanent_auto_unsubmitted_v1";
    private static final int MAX_EVENTS = 200;
    private static final Object LOCK = new Object();

    private final SharedPreferences preferences;
    private final FeatureModuleManager modules;
    private final Context context;
    // Snapshot rows are immutable. Writers still load their own mutable lists under LOCK.
    private String snapshotLedger;
    private List<PenanceEvent> snapshotRows = Collections.emptyList();

    public PenanceManager(Context context) {
        this.context = context.getApplicationContext();
        if (com.subhub.app.configuration.FeatureEditorSession.internal(this.context))
            throw new SecurityException("Internal rule editors cannot construct a financial/runtime ledger");
        preferences = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        modules = new FeatureModuleManager(this.context);
        migrateRuleParticipation();
    }

    public boolean isEnabled() {
        for (PenanceInfraction rule : PenanceInfraction.values())
            if (rule != PenanceInfraction.PAID_PAUSE && isInfractionEnabled(rule)) return true;
        return new PaidPauseManager(context).isEnabled();
    }

    /** Effective saved participation without migrating configuration or expiring active effects. */
    public static boolean observedEnabled(Context context) {
        if (!com.subhub.app.security.SubFeaturePolicy.allowed(context, "wallet")) return false;
        SharedPreferences stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!stored.getBoolean(KEY_RULE_PARTICIPATION_MIGRATED, false)) {
            SharedPreferences global = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
            if (!stored.getBoolean(KEY_ENABLED, false)
                    || !global.getBoolean(FeatureModuleManager.KEY_WALLET_ENABLED, true)) return false;
        }
        for (PenanceInfraction rule : PenanceInfraction.values()) {
            if (rule == PenanceInfraction.PAID_PAUSE || rule.retired()) continue;
            if (stored.getBoolean(ruleEnabledKey(rule), rule == PenanceInfraction.NEW_DETECTION && rule.enabledByDefault())) return true;
        }
        return stored.getBoolean(PaidPauseManager.KEY_ENABLED, false);
    }

    public static int observedRuleCount(Context context) {
        if (!observedEnabled(context)) return 0;
        SharedPreferences stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int count = 0;
        for (PenanceInfraction rule : PenanceInfraction.values())
            if (!rule.retired() && stored.getBoolean(ruleEnabledKey(rule),
                    rule == PenanceInfraction.NEW_DETECTION && rule.enabledByDefault())) count++;
        return count;
    }

    /** Preserve effective off states without retaining a second switch or changing saved costs. */
    private void migrateRuleParticipation() {
        synchronized (LOCK) {
            SharedPreferences global = context.getSharedPreferences(
                    com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
            if (!preferences.getBoolean(KEY_RULE_PARTICIPATION_MIGRATED, false)) {
                boolean wasEnabled = preferences.getBoolean(KEY_ENABLED, false)
                        && global.getBoolean(FeatureModuleManager.KEY_WALLET_ENABLED, true);
                SharedPreferences.Editor edit = preferences.edit()
                        .putBoolean(KEY_RULE_PARTICIPATION_MIGRATED, true).remove(KEY_ENABLED);
                if (!wasEnabled) {
                    for (PenanceInfraction rule : PenanceInfraction.values())
                        edit.putBoolean(ruleEnabledKey(rule), false);
                    edit.putBoolean(PaidPauseManager.KEY_ENABLED, false)
                            .putInt(KEY_DETECTION_REMAINDER, 0);
                }
                edit.apply();
            }
        }
    }

    public int getStrikeCents() {
        return getInfractionCents(PenanceInfraction.NEW_DETECTION);
    }

    public boolean isInfractionEnabled(PenanceInfraction infraction) {
        if (infraction.retired() || !com.subhub.app.security.SubFeaturePolicy.allowed(context, "wallet")) return false;
        String key = ruleEnabledKey(infraction);
        if (preferences.contains(key)) {
            return preferences.getBoolean(key, infraction.enabledByDefault());
        }
        return infraction == PenanceInfraction.NEW_DETECTION
                ? infraction.enabledByDefault() : false;
    }

    /** Turning a rule off must not depend on validating unrelated editor drafts. */
    public void disableInfraction(PenanceInfraction infraction) {
        synchronized (LOCK) {
            SharedPreferences.Editor edit = preferences.edit().putBoolean(ruleEnabledKey(infraction), false);
            if (infraction == PenanceInfraction.NEW_DETECTION) edit.putInt(KEY_DETECTION_REMAINDER, 0);
            edit.apply();
        }
    }

    public int getInfractionCents(PenanceInfraction infraction) {
        String key = ruleCentsKey(infraction);
        int fallback = infraction == PenanceInfraction.NEW_DETECTION
                ? preferences.getInt(KEY_STRIKE_CENTS, DEFAULT_STRIKE_CENTS)
                : infraction.defaultCents();
        return PenancePolicy.clampStrikeCents(preferences.getInt(key, fallback));
    }

    public int getDailyCapCents() {
        return preferences.getInt(KEY_DAILY_CAP_CENTS, DEFAULT_DAILY_CAP_CENTS);
    }

    public int getWeeklyCapCents() {
        return preferences.getInt(KEY_WEEKLY_CAP_CENTS, DEFAULT_WEEKLY_CAP_CENTS);
    }

    public int getMercyMinutes() {
        return preferences.getInt(KEY_MERCY_MINUTES, DEFAULT_MERCY_MINUTES);
    }

    public int getDwellSeconds() {
        return PenancePolicy.clampDwellSeconds(
                preferences.getInt(KEY_DWELL_SECONDS, DEFAULT_DWELL_SECONDS));
    }

    public int getDetectionBatch() {
        return PenancePolicy.clampDetectionBatch(
                preferences.getInt(KEY_DETECTION_BATCH, DEFAULT_DETECTION_BATCH));
    }

    public int getDetectionRemainder() {
        return Math.max(0, Math.min(getDetectionBatch() - 1,
                preferences.getInt(KEY_DETECTION_REMAINDER, 0)));
    }

    public int getTamperCooldownMinutes() {
        return clampTamperCooldown(preferences.getInt(
                KEY_TAMPER_COOLDOWN_MINUTES, DEFAULT_TAMPER_COOLDOWN_MINUTES));
    }

    public int getDailyRemainingCents(long nowMillis) {
        synchronized (LOCK) {
            int used = PenancePolicy.periodTotal(
                    currentCurrencyEvents(loadEvents()), nowMillis, ZoneId.systemDefault(), true);
            return Math.max(0, getDailyCapCents() - used);
        }
    }

    public int getWeeklyRemainingCents(long nowMillis) {
        synchronized (LOCK) {
            int used = PenancePolicy.periodTotal(
                    currentCurrencyEvents(loadEvents()), nowMillis, ZoneId.systemDefault(), false);
            return Math.max(0, getWeeklyCapCents() - used);
        }
    }

    public String getPayPalLink() {
        String value = preferences.getString(KEY_PAYPAL_LINK, "");
        return value == null ? "" : value.trim();
    }

    public void savePayPalLink(String value) {
        if (value != null && value.length() > 2048 && !value.equals(getPayPalLink()))
            throw new IllegalArgumentException("PayPal link is too long");
        preferences.edit().putString(KEY_PAYPAL_LINK,
                value == null ? "" : value.trim()).remove(LEGACY_KEY_BACKEND_URL).commit();
    }

    public void configure(boolean enabled, int strikeCents, int dailyCapCents,
            int weeklyCapCents, int mercyMinutes) {
        Map<PenanceInfraction, Integer> rules = new EnumMap<>(PenanceInfraction.class);
        rules.put(PenanceInfraction.NEW_DETECTION, strikeCents);
        configure(enabled, rules, dailyCapCents, weeklyCapCents, mercyMinutes,
                DEFAULT_DWELL_SECONDS, DEFAULT_DETECTION_BATCH);
    }

    public void configure(boolean enabled, Map<PenanceInfraction, Integer> enabledRuleCosts,
            int dailyCapCents, int weeklyCapCents, int mercyMinutes, int dwellSeconds) {
        configure(enabled, enabledRuleCosts, dailyCapCents, weeklyCapCents, mercyMinutes,
                dwellSeconds, getDetectionBatch());
    }

    public void configure(boolean enabled, Map<PenanceInfraction, Integer> enabledRuleCosts,
            int dailyCapCents, int weeklyCapCents, int mercyMinutes, int dwellSeconds,
            int detectionBatch) {
        configure(enabled, enabledRuleCosts, dailyCapCents, weeklyCapCents, mercyMinutes,
                dwellSeconds, detectionBatch, getTamperCooldownMinutes());
    }

    public void configure(boolean enabled, Map<PenanceInfraction, Integer> enabledRuleCosts,
            int dailyCapCents, int weeklyCapCents, int mercyMinutes, int dwellSeconds,
            int detectionBatch, int tamperCooldownMinutes) {
        Map<PenanceInfraction, Integer> rules = enabledRuleCosts == null
                ? Collections.emptyMap() : enabledRuleCosts;
        int largestRule = PenancePolicy.MIN_STRIKE_CENTS;
        for (Map.Entry<PenanceInfraction, Integer> entry : rules.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().retired() && entry.getValue() != null) {
                largestRule = Math.max(largestRule,
                        PenancePolicy.clampStrikeCents(entry.getValue()));
            }
        }
        int boundedDaily = PenancePolicy.clampDailyCapCents(dailyCapCents, largestRule);
        int boundedWeekly = PenancePolicy.clampWeeklyCapCents(weeklyCapCents, boundedDaily);
        int boundedBatch = PenancePolicy.clampDetectionBatch(detectionBatch);
        boolean resetDetectionProgress = !enabled || !isInfractionEnabled(PenanceInfraction.NEW_DETECTION)
                || !rules.containsKey(PenanceInfraction.NEW_DETECTION)
                || boundedBatch != getDetectionBatch();
        SharedPreferences.Editor editor = preferences.edit()
                .putInt(KEY_DAILY_CAP_CENTS, boundedDaily)
                .putInt(KEY_WEEKLY_CAP_CENTS, boundedWeekly)
                .putInt(KEY_MERCY_MINUTES, PenancePolicy.clampMercyMinutes(mercyMinutes))
                .putInt(KEY_DWELL_SECONDS, PenancePolicy.clampDwellSeconds(dwellSeconds))
                .putInt(KEY_DETECTION_BATCH, boundedBatch)
                .putInt(KEY_TAMPER_COOLDOWN_MINUTES,
                        clampTamperCooldown(tamperCooldownMinutes))
                .remove(LEGACY_KEY_BACKEND_URL);
        if (resetDetectionProgress) editor.putInt(KEY_DETECTION_REMAINDER, 0);
        for (PenanceInfraction infraction : PenanceInfraction.values()) {
            if (infraction.retired()) {
                editor.putBoolean(ruleEnabledKey(infraction), false);
                continue;
            }
            boolean ruleEnabled = enabled && rules.containsKey(infraction);
            int cents = rules.containsKey(infraction) && rules.get(infraction) != null
                    ? PenancePolicy.clampStrikeCents(rules.get(infraction))
                    : getInfractionCents(infraction);
            editor.putBoolean(ruleEnabledKey(infraction), ruleEnabled)
                    .putInt(ruleCentsKey(infraction), cents);
            if (infraction == PenanceInfraction.NEW_DETECTION) {
                editor.putInt(KEY_STRIKE_CENTS, cents);
            }
        }
        editor.apply();
    }

    /** Returns the bounded amount added to the ledger in cents. */
    public int recordInfraction(PenanceInfraction infraction, int count, long nowMillis) {
        return recordInfractionResult(infraction, count, nowMillis, null).chargedCents;
    }

    /** Atomically records a local failure and its permanent occurrence receipt; never schedules a payment. */
    public int recordTaskFailure(String occurrence, long nowMillis) {
        if (nowMillis <= 0) throw new IllegalArgumentException("Invalid task failure");
        String receipt = taskFailureReceipt(occurrence);
        synchronized (com.subhub.app.security.SubFeaturePolicy.LOCK) {
            synchronized (LOCK) {
                if (preferences.contains(receipt)) {
                    // A failed commit can already be visible in SharedPreferences memory.
                    if (!preferences.edit().commit()) throw new IllegalStateException("Task tribute receipt is not durable");
                    return 0;
                }
                int amount = 0;
                List<PenanceEvent> events = loadEvents();
                if (!newTributesPaused()
                        && com.subhub.app.security.SubFeaturePolicy.allowed(context, "tasks")
                        && isInfractionEnabled(PenanceInfraction.TASK_FAILURE)
                        && new AppModeManager(context).isEffectivelyArmed(nowMillis)) {
                    trimHistoryForInsertion(events);
                    if (events.size() < MAX_EVENTS) amount = PenancePolicy.boundedCharge(
                            currentCurrencyEvents(events), nowMillis, 1,
                            getInfractionCents(PenanceInfraction.TASK_FAILURE), getDailyCapCents(),
                            getWeeklyCapCents(), ZoneId.systemDefault());
                }
                if (amount > 0) events.add(new PenanceEvent(receipt, nowMillis,
                        nowMillis + getMercyMinutes() * 60_000L, amount, 1,
                        PenanceInfraction.TASK_FAILURE, PenanceEvent.Status.OPEN, "", getCurrency()));
                if (!preferences.edit().putBoolean(receipt, true)
                        .putString(KEY_EVENTS, encodeEvents(events)).commit())
                    throw new IllegalStateException("Task tribute was not saved");
                if (amount > 0) new StatsRepository(context).recordTributeEvent(amount, false, getCurrency());
                return amount;
            }
        }
    }

    public enum TaskTributeWaiver { READY, WAITING_FOR_CHECKOUT }

    /** Waive only the debit for a Points forgiveness already admitted for this exact occurrence. */
    public TaskTributeWaiver waivePointsTaskFailure(String scopedOccurrence) {
        String receipt = taskFailureReceipt(scopedOccurrence);
        synchronized (LOCK) {
            List<PenanceEvent> events = loadEvents();
            for (int index = 0; index < events.size(); index++) {
                PenanceEvent event = events.get(index);
                if (!receipt.equals(event.getId()) || event.getInfraction() != PenanceInfraction.TASK_FAILURE)
                    continue;
                if (event.getStatus() == PenanceEvent.Status.CHECKOUT)
                    return TaskTributeWaiver.WAITING_FOR_CHECKOUT;
                if (event.getStatus() == PenanceEvent.Status.OPEN) {
                    events.set(index, event.withStatus(PenanceEvent.Status.FORGIVEN, ""));
                    if (!preferences.edit().putString(KEY_EVENTS, encodeEvents(events)).commit())
                        throw new IllegalStateException("Task tribute waiver was not saved");
                } else if (event.getStatus() == PenanceEvent.Status.FORGIVEN && !preferences.edit().commit()) {
                    // A previously failed commit can already be visible in memory.
                    throw new IllegalStateException("Task tribute waiver is not durable");
                }
                return TaskTributeWaiver.READY;
            }
            // A delayed failure effect must not add a debit after this forgiveness.
            if (!preferences.edit().putBoolean(receipt, true).commit())
                throw new IllegalStateException("Task tribute waiver was not saved");
            return TaskTributeWaiver.READY;
        }
    }

    private static String taskFailureReceipt(String occurrence) {
        if (occurrence == null || occurrence.isEmpty() || occurrence.length() > 512)
            throw new IllegalArgumentException("Invalid task failure");
        return "task_failure_receipt_" + UUID.nameUUIDFromBytes(
                occurrence.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** The price of requesting time, after the current currency's existing spending caps. */
    public int quoteExtraTimeRequest(long nowMillis) {
        synchronized (com.subhub.app.security.SubFeaturePolicy.LOCK) {
            synchronized (LOCK) { return extraTimeQuoteLocked(nowMillis); }
        }
    }

    private int extraTimeQuoteLocked(long nowMillis) {
        if (newTributesPaused()
                || !com.subhub.app.security.SubFeaturePolicy.allowed(context, "limits")
                || !isInfractionEnabled(PenanceInfraction.EXTRA_TIME_REQUEST)
                || !new AppModeManager(context).isEffectivelyArmed(nowMillis)) return 0;
        List<PenanceEvent> events = loadEvents();
        trimHistoryForInsertion(events);
        return events.size() >= MAX_EVENTS ? 0 : PenancePolicy.boundedCharge(
                currentCurrencyEvents(events), nowMillis, 1,
                getInfractionCents(PenanceInfraction.EXTRA_TIME_REQUEST), getDailyCapCents(),
                getWeeklyCapCents(), ZoneId.systemDefault());
    }

    /** A stable submission receipt and its debit share one acknowledged ledger write. */
    public int extraTimeRequestReceipt(String request) {
        if (request == null || request.isEmpty() || request.length() > 512)
            throw new IllegalArgumentException("Invalid app-time submission");
        String receipt = "extra_time_receipt_" + UUID.nameUUIDFromBytes(
                request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        synchronized (LOCK) {
            if (!preferences.contains(receipt)) return -1;
            if (!preferences.edit().commit()) throw new IllegalStateException("App-time tribute is not saved");
            return preferences.getInt(receipt,0);
        }
    }

    /** Only the submission owner may call this; approval and transport receive never debit Wallet. */
    public int recordExtraTimeRequest(String request, int quotedCents, String quotedCurrency, long nowMillis) {
        if (request == null || request.isEmpty() || request.length() > 512 || nowMillis <= 0)
            throw new IllegalArgumentException("Invalid app-time submission");
        String receipt = "extra_time_receipt_" + UUID.nameUUIDFromBytes(
                request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        int amount; String assessedCurrency = quotedCurrency;
        StatsRepository.SessionStamp source = null;
        synchronized (com.subhub.app.security.SubFeaturePolicy.LOCK) {
            synchronized (LOCK) {
                if (preferences.contains(receipt)) {
                    // A failed commit may have updated memory. Acknowledge it before publishing a request.
                    if (!preferences.edit().commit()) throw new IllegalStateException("App-time tribute is not saved");
                    amount = preferences.getInt(receipt, 0);
                    assessedCurrency = preferences.getString(receipt + "_currency", quotedCurrency);
                    if (amount != quotedCents || !assessedCurrency.equals(quotedCurrency))
                        throw new IllegalArgumentException("The saved request has a different tribute");
                } else {
                    amount = extraTimeQuoteLocked(nowMillis);
                    if (amount != quotedCents || !getCurrency().equals(quotedCurrency))
                        throw new IllegalArgumentException("The tribute changed. Review the request again.");
                    List<PenanceEvent> events = loadEvents();
                    trimHistoryForInsertion(events);
                    source = new StatsRepository(context).sessionStamp();
                    if (amount > 0) events.add(new PenanceEvent(receipt, nowMillis,
                            nowMillis + getMercyMinutes() * 60_000L, amount, 1,
                            PenanceInfraction.EXTRA_TIME_REQUEST, PenanceEvent.Status.OPEN, "", assessedCurrency));
                    if (!preferences.edit().putInt(receipt, amount).putString(receipt + "_currency",assessedCurrency).putString(KEY_EVENTS, encodeEvents(events)).commit())
                        throw new IllegalStateException("App-time tribute was not saved");
                }
            }
        }
        if (amount > 0) {
            // Both effects are safe to replay from the stable ledger ID after a process or observer failure.
            new StatsRepository(context).recordRequestTributeReceipt(receipt,amount,assessedCurrency,source);
            HardcoreAutoPayManager.schedule(context);
            com.subhub.app.remote.RemoteActivityRecorder.tribute(receipt);
        }
        return amount;
    }

    public enum SourceDetectionStatus { REJECTED, APPLIED, ACKNOWLEDGED }
    public static final class SourceDetectionResult {
        public final SourceDetectionStatus status;
        public final int chargedCents;
        private SourceDetectionResult(SourceDetectionStatus status, int chargedCents) {
            this.status = status; this.chargedCents = chargedCents;
        }
    }

    /** Source accounting uses acknowledged local writes; ordinary legacy callers retain apply(). */
    public int recordSourceDetection(int count, long nowMillis, StatsRepository.SessionStamp expected) {
        return recordSourceDetectionResult(count, nowMillis, expected).chargedCents;
    }

    /** Rejection and acknowledged zero-cent batch progress are different outcomes. */
    public SourceDetectionResult recordSourceDetectionResult(int count, long nowMillis, StatsRepository.SessionStamp expected) {
        return recordSourceDetectionResult(count, nowMillis, expected, () -> true);
    }

    public SourceDetectionResult recordSourceDetectionResult(int count, long nowMillis, StatsRepository.SessionStamp expected,
            java.util.function.BooleanSupplier stillEligible) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            throw new IllegalStateException("Source ledger commit must be off main");
        }
        if (expected == null) return new SourceDetectionResult(SourceDetectionStatus.REJECTED, 0);
        return recordInfractionResult(PenanceInfraction.NEW_DETECTION, count, nowMillis, expected, stillEligible);
    }

    /** One admitted viewport episode; same acknowledged/stamped result without detection batching. */
    public SourceDetectionResult recordSourceDwellResult(long nowMillis, StatsRepository.SessionStamp expected) {
        return recordSourceDwellResult(1, nowMillis, expected, () -> true);
    }

    /** Capture may admit several dwell occurrences; preserve their original bounded charge count. */
    public SourceDetectionResult recordSourceDwellResult(int count, long nowMillis, StatsRepository.SessionStamp expected,
            java.util.function.BooleanSupplier stillEligible) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            throw new IllegalStateException("Source ledger commit must be off main");
        }
        if (expected == null) return new SourceDetectionResult(SourceDetectionStatus.REJECTED, 0);
        return recordInfractionResult(PenanceInfraction.CENSORED_DWELL, count, nowMillis, expected, stillEligible);
    }

    private SourceDetectionResult recordInfractionResult(PenanceInfraction infraction, int count, long nowMillis,
            StatsRepository.SessionStamp sourceSession) {
        return recordInfractionResult(infraction, count, nowMillis, sourceSession, () -> true);
    }

    /** Eligibility is a pure observation; ledger and statistics remain separately acknowledged stores. */
    private SourceDetectionResult recordInfractionResult(PenanceInfraction infraction, int count, long nowMillis,
            StatsRepository.SessionStamp sourceSession, java.util.function.BooleanSupplier stillEligible) {
        java.util.Objects.requireNonNull(stillEligible);
        SourceDetectionResult rejected = new SourceDetectionResult(SourceDetectionStatus.REJECTED, 0);
        SourceDetectionStatus written = sourceSession == null ? SourceDetectionStatus.APPLIED : SourceDetectionStatus.ACKNOWLEDGED;
        if ((infraction == PenanceInfraction.NEW_DETECTION
                || infraction == PenanceInfraction.CENSORED_DWELL
                || infraction == PenanceInfraction.CENSORED_TAP) && !modules.isCensorEnabled()) return rejected;
        if (infraction == PenanceInfraction.TASK_FAILURE || infraction == PenanceInfraction.EXTRA_TIME_REQUEST) return rejected;
        if (infraction == null || !isEnabled() || !isInfractionEnabled(infraction)
                || !new AppModeManager(context).isEffectivelyArmed(nowMillis) || count <= 0) return rejected;
        PenanceEvent assessed;
        synchronized (LOCK) {
            if (newTributesPaused() || !sourceEligible(sourceSession, stillEligible)) return rejected;
            SharedPreferences.Editor acknowledged = sourceSession == null ? null : preferences.edit();
            if (infraction == PenanceInfraction.TAMPER_ATTEMPT) {
                HardcoreModeManager hardcore = new HardcoreModeManager(context);
                if (!hardcore.isRequested()) return rejected;
                long last = preferences.getLong(KEY_LAST_TAMPER_AT, 0L);
                long cooldown = getTamperCooldownMinutes() * 60_000L;
                if (last > 0L && nowMillis >= last && nowMillis - last < cooldown) return rejected;
            }
            int billableCount = count;
            if (infraction == PenanceInfraction.NEW_DETECTION) {
                int batch = getDetectionBatch();
                int accumulated = preferences.getInt(KEY_DETECTION_REMAINDER, 0) + count;
                billableCount = accumulated / batch;
                if (!sourceEligible(sourceSession, stillEligible)) return rejected;
                if (acknowledged == null) preferences.edit().putInt(KEY_DETECTION_REMAINDER, accumulated % batch).apply();
                else acknowledged.putInt(KEY_DETECTION_REMAINDER, accumulated % batch);
                if (billableCount <= 0) {
                    if (!sourceEligible(sourceSession, stillEligible)) return rejected;
                    acknowledge(acknowledged); return new SourceDetectionResult(written, 0);
                }
            }
            List<PenanceEvent> events = loadEvents();
            trimHistoryForInsertion(events);
            if (events.size() >= MAX_EVENTS) {
                if (!sourceEligible(sourceSession, stillEligible)) return rejected;
                acknowledge(acknowledged); return new SourceDetectionResult(written, 0);
            }
            int amount = PenancePolicy.boundedCharge(currentCurrencyEvents(events), nowMillis, billableCount,
                    getInfractionCents(infraction), getDailyCapCents(), getWeeklyCapCents(),
                    ZoneId.systemDefault());
            if (amount <= 0) {
                if (!sourceEligible(sourceSession, stillEligible)) return rejected;
                acknowledge(acknowledged); return new SourceDetectionResult(written, 0);
            }
            long mercyEnds = nowMillis + getMercyMinutes() * 60_000L;
            assessed = new PenanceEvent(UUID.randomUUID().toString(), nowMillis, mercyEnds,
                    amount, billableCount, infraction, PenanceEvent.Status.OPEN, "", getCurrency());
            events.add(assessed);
            if (!sourceEligible(sourceSession, stillEligible)) return rejected;
            if (acknowledged == null) {
                saveEvents(events);
                new StatsRepository(context).recordTributeEvent(amount,
                        infraction == PenanceInfraction.TAMPER_ATTEMPT, getCurrency());
            } else {
                acknowledge(acknowledged.putString(KEY_EVENTS, encodeEvents(events)));
                if (sourceEligible(sourceSession, stillEligible))
                    new StatsRepository(context).recordSourceTribute(sourceSession, amount, getCurrency());
            }
            if (infraction == PenanceInfraction.TAMPER_ATTEMPT) {
                preferences.edit().putLong(KEY_LAST_TAMPER_AT, nowMillis).apply();
            }
        }
        if (sourceEligible(sourceSession, stillEligible)) {
            HardcoreAutoPayManager.schedule(context);
            com.subhub.app.remote.RemoteActivityRecorder.tribute(assessed.getId());
        }
        return new SourceDetectionResult(written, assessed.getAmountCents());
    }

    private static boolean sourceEligible(StatsRepository.SessionStamp source, java.util.function.BooleanSupplier eligible) {
        return (source == null || source.isDeviceSession() && source.isCurrent()) && eligible.getAsBoolean();
    }

    private static void acknowledge(SharedPreferences.Editor edit) {
        if (edit != null && !edit.commit()) throw new IllegalStateException("Source ledger store unacknowledged");
    }

    private static int clampTamperCooldown(int minutes) {
        return Math.max(MIN_TAMPER_COOLDOWN_MINUTES,
                Math.min(MAX_TAMPER_COOLDOWN_MINUTES, minutes));
    }

    /** Compatibility entry point for the original new-detection rule. */
    public int recordStrikes(int strikes, long nowMillis) {
        return recordInfraction(PenanceInfraction.NEW_DETECTION, strikes, nowMillis);
    }

    /** Adds one immediate, fixed-price pause purchase without applying infraction caps. */
    public boolean requestPaidPause(long nowMillis) {
        PaidPauseManager pause = new PaidPauseManager(context);
        if (!isEnabled() || !pause.canPurchase()) return false;
        synchronized (LOCK) {
            List<PenanceEvent> events = loadEvents();
            for (PenanceEvent event : events) {
                if (event.getInfraction() == PenanceInfraction.PAID_PAUSE
                        && (event.getStatus() == PenanceEvent.Status.OPEN
                        || event.getStatus() == PenanceEvent.Status.CHECKOUT)) {
                    return true;
                }
            }
            if (newTributesPaused()) return false;
            trimHistoryForInsertion(events);
            if (events.size() >= MAX_EVENTS) return false;
            events.add(new PenanceEvent(UUID.randomUUID().toString(), nowMillis, nowMillis,
                    pause.getPriceCents(), 1, PenanceInfraction.PAID_PAUSE,
                    PenanceEvent.Status.OPEN, "", getCurrency()));
            saveEvents(events);
            new StatsRepository(context).recordTributeEvent(pause.getPriceCents(), false, getCurrency());
            return true;
        }
    }

    private boolean newTributesPaused() {
        return PointsFeaturePauses.paused(context, PointsFeaturePauses.TRIBUTES);
    }

    private static String ruleEnabledKey(PenanceInfraction infraction) {
        return "rule_" + infraction.preferenceKey() + "_enabled";
    }

    private static String ruleCentsKey(PenanceInfraction infraction) {
        return "rule_" + infraction.preferenceKey() + "_cents";
    }

    public PenanceSnapshot snapshot(long nowMillis) {
        synchronized (LOCK) {
            String ledger = preferences.getString(KEY_EVENTS, "");
            if (!java.util.Objects.equals(snapshotLedger, ledger)) {
                List<PenanceEvent> newestFirst = decodeEvents(ledger);
                newestFirst.sort(Comparator.comparingLong(PenanceEvent::getCreatedAtMillis).reversed());
                snapshotRows = Collections.unmodifiableList(newestFirst);
                snapshotLedger = ledger;
            }
            int due = 0;
            int mercy = 0;
            int checkout = 0;
            int paid = 0;
            String currency = getCurrency();
            for (PenanceEvent event : snapshotRows) {
                if (!currency.equals(event.getCurrency())) continue;
                if (event.isDue(nowMillis)) due += event.getAmountCents();
                else if (event.isInMercy(nowMillis)) mercy += event.getAmountCents();
                else if (event.getStatus() == PenanceEvent.Status.CHECKOUT) {
                    checkout += event.getAmountCents();
                } else if (event.getStatus() == PenanceEvent.Status.PAID) {
                    paid += event.getAmountCents();
                }
            }
            return new PenanceSnapshot(isEnabled(), due, mercy, checkout, paid, snapshotRows);
        }
    }

    /**
     * Lifetime value of settlements confirmed as paid. Open, grace-period, and checkout entries
     * never contribute. Existing installs migrate from the retained paid ledger the first time
     * this value is read, after which the accumulator survives bounded history trimming.
     */
    public long getTotalPaidCents() {
        synchronized (LOCK) {
            return totalPaidCentsLocked(loadEvents());
        }
    }

    public long getTotalPaidCents(String currency) {
        WalletCurrency.requireSupported(currency);
        synchronized (LOCK) {
            return totalPaidCentsLocked(loadEvents(), currency);
        }
    }

    /** Historical statistics never advance checkout, ledger lifecycle or payment accumulators. */
    public RetainedStatistics retainedStatistics() {
        return readRetainedStatistics(context);
    }

    public static RetainedStatistics readRetainedStatistics(Context context) {
        SharedPreferences preferences = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        synchronized (LOCK) {
            java.util.Map<String, PenanceEvent> unique = new java.util.LinkedHashMap<>();
            for (PenanceEvent event : decodeEvents(preferences.getString(KEY_EVENTS, ""))) unique.putIfAbsent(event.getId(), event);
            java.util.Map<String, Long> paid = new java.util.LinkedHashMap<>();
            for (String currency : new String[]{"EUR", "USD"}) {
                long retained = 0;
                for (PenanceEvent event : unique.values()) {
                    if (event.getStatus() != PenanceEvent.Status.PAID || !currency.equals(event.getCurrency())) continue;
                    long amount = Math.max(0, event.getAmountCents());
                    retained = retained > Long.MAX_VALUE - amount ? Long.MAX_VALUE : retained + amount;
                }
                Object stored = preferences.getAll().get(totalPaidKey(currency));
                long accumulator = stored instanceof Number ? Math.max(0, ((Number) stored).longValue()) : 0;
                paid.put(currency, Math.max(accumulator, retained));
            }
            return new RetainedStatistics(new ArrayList<>(unique.values()), paid);
        }
    }

    public static final class RetainedStatistics {
        public final List<PenanceEvent> events;
        public final java.util.Map<String, Long> paidCents;
        private RetainedStatistics(List<PenanceEvent> events, java.util.Map<String, Long> paidCents) {
            this.events = Collections.unmodifiableList(events);
            this.paidCents = Collections.unmodifiableMap(paidCents);
        }
    }

    public boolean forgiveLatestInMercy(long nowMillis) {
        synchronized (LOCK) {
            List<PenanceEvent> events = loadEvents();
            for (int index = events.size() - 1; index >= 0; index--) {
                PenanceEvent event = events.get(index);
                if (event.isInMercy(nowMillis)) {
                    events.set(index, event.withStatus(PenanceEvent.Status.FORGIVEN, ""));
                    saveEvents(events);
                    HardcoreAutoPayManager.schedule(context);
                    return true;
                }
            }
            return false;
        }
    }

    /** Safety action: releases every unpaid ledger entry and cancels any local checkout state. */
    public void forgiveAllUnpaid() {
        synchronized (LOCK) {
            List<PenanceEvent> events = loadEvents();
            for (int index = 0; index < events.size(); index++) {
                PenanceEvent event = events.get(index);
                if (event.getStatus() == PenanceEvent.Status.OPEN
                        || event.getStatus() == PenanceEvent.Status.CHECKOUT) {
                    events.set(index, event.withStatus(PenanceEvent.Status.FORGIVEN, ""));
                }
            }
            saveEvents(events);
            clearOrderState();
            HardcoreAutoPayManager.schedule(context);
        }
    }

    Settlement beginPermanentAutomaticSettlement(long now, boolean manualCashout,
            HardcoreAutoPayManager.Authorization authorization) {
        com.subhub.app.remote.RemoteActivityRecorder.PaymentAudience audience =
                com.subhub.app.remote.RemoteActivityRecorder.paymentAudience(context);
        synchronized (LOCK) {
            synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                if (com.subhub.app.appmode.SessionPauses.blocksAutomaticPayment(context)) return null;
                return claimPermanentAutomaticSettlement(now, manualCashout, authorization, audience);
            }
        }
    }

    private Settlement claimPermanentAutomaticSettlement(long now, boolean manualCashout,
            HardcoreAutoPayManager.Authorization authorization,
            com.subhub.app.remote.RemoteActivityRecorder.PaymentAudience audience) {
        List<PenanceEvent> events = loadEvents();
        String existing = getActiveSettlementId();
        if (!existing.isEmpty()) {
            return samePermanentAutomaticCheckout(authorization) && !containsPaidPause(events, existing)
                    && preferences.edit().commit() ? settlement(events, existing) : null;
        }
        if (getActiveCheckoutMode() != CheckoutMode.NONE) return null;
        long total = 0;
        for (PenanceEvent event : events) if (eligibleAutomaticRow(event) && event.isDue(now))
            total += event.getAmountCents();
        if (total <= 0 || total > Integer.MAX_VALUE || !manualCashout && total < AutoCashoutPolicy.MINIMUM_CENTS)
            return null;
        String id = UUID.randomUUID().toString();
        for (int i = 0; i < events.size(); ++i) {
            PenanceEvent event = events.get(i);
            if (eligibleAutomaticRow(event) && event.isDue(now))
                events.set(i, event.withStatus(PenanceEvent.Status.CHECKOUT, id));
        }
        SharedPreferences.Editor edit = preferences.edit().putString(KEY_EVENTS, encodeEvents(events))
                .remove(KEY_ORDER_ID).remove(KEY_APPROVAL_URL).putString(KEY_PAYPAL_BOUNDARY, authorization.boundary)
                .putString(KEY_CHECKOUT_MODE, CheckoutMode.HARDCORE_AUTO.name())
                .putString(KEY_AUTO_GRANT, authorization.grant).putString(KEY_AUTO_SESSION, authorization.session)
                .putString(KEY_AUTO_UNSUBMITTED, id);
        PaymentActivityStore.bind(edit, id, audience);
        if (edit.commit()) return settlement(events, id);
        releaseUnsubmittedAutomaticCheckoutLocked(id);
        return null;
    }

    private boolean eligibleAutomaticRow(PenanceEvent event) {
        return event.getInfraction() != PenanceInfraction.PAID_PAUSE && getCurrency().equals(event.getCurrency());
    }

    private boolean samePermanentAutomaticCheckout(HardcoreAutoPayManager.Authorization authorization) {
        return getActiveCheckoutMode() == CheckoutMode.HARDCORE_AUTO
                && authorization.grant.equals(preferences.getString(KEY_AUTO_GRANT, ""))
                && authorization.session.equals(preferences.getString(KEY_AUTO_SESSION, ""))
                && authorization.boundary.equals(getActivePayPalBoundary());
    }

    boolean ownsPermanentAutomaticCheckout(String id, HardcoreAutoPayManager.Authorization authorization) {
        synchronized (LOCK) {
            return samePermanentAutomaticCheckout(authorization) && id.equals(getActiveSettlementId());
        }
    }

    /** Cross the dispatch boundary before the order POST. No marker means a prior attempt is possible. */
    boolean markPermanentAutomaticSubmission(String id, HardcoreAutoPayManager.Authorization authorization,
            java.util.function.BooleanSupplier currentGrantAndSession) {
        synchronized (LOCK) {
            synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                if (!ownsPermanentAutomaticCheckout(id, authorization) || !currentGrantAndSession.getAsBoolean())
                    return false;
                String unsubmitted = preferences.getString(KEY_AUTO_UNSUBMITTED, "");
                if (unsubmitted.isEmpty()) return true; // Retry, including claims written by older versions.
                if (!id.equals(unsubmitted)) return false;
                if (preferences.edit().remove(KEY_AUTO_UNSUBMITTED).commit()) return true;
                // This process did not send. Restore the proof if the failed commit changed preference memory.
                preferences.edit().putString(KEY_AUTO_UNSUBMITTED, id).commit();
                return false;
            }
        }
    }

    boolean releaseUnsubmittedAutomaticCheckout(String id, HardcoreAutoPayManager.Authorization authorization) {
        synchronized (LOCK) {
            return ownsPermanentAutomaticCheckout(id, authorization) && releaseUnsubmittedAutomaticCheckoutLocked(id);
        }
    }

    static void recoverUnsubmittedAutomaticCheckout(Context context) {
        if (HardcoreAutoPayEngine.isRunning()
                || context.getSharedPreferences(PREFS_NAME, 0).getString(KEY_AUTO_UNSUBMITTED, "").isEmpty()) return;
        new PenanceManager(context).recoverUnsubmittedAutomaticCheckout();
    }

    void recoverUnsubmittedAutomaticCheckout() {
        synchronized (LOCK) {
            if (!HardcoreAutoPayEngine.isRunning())
                releaseUnsubmittedAutomaticCheckoutLocked(preferences.getString(KEY_AUTO_UNSUBMITTED, ""));
        }
    }

    void releaseUnsubmittedAutomaticCheckoutForGrant(String grant) {
        synchronized (LOCK) {
            if (!grant.isEmpty() && grant.equals(preferences.getString(KEY_AUTO_GRANT, "")))
                releaseUnsubmittedAutomaticCheckoutLocked(preferences.getString(KEY_AUTO_UNSUBMITTED, ""));
        }
    }

    private boolean releaseUnsubmittedAutomaticCheckoutLocked(String id) {
        if (id.isEmpty() || getActiveCheckoutMode() != CheckoutMode.HARDCORE_AUTO
                || !id.equals(preferences.getString(KEY_AUTO_UNSUBMITTED, ""))
                || !id.equals(getActiveSettlementId())) return false;
        List<PenanceEvent> events = loadEvents();
        for (int i = 0; i < events.size(); ++i) {
            PenanceEvent event = events.get(i);
            if (event.getStatus() != PenanceEvent.Status.CHECKOUT) continue;
            if (!id.equals(event.getSettlementId())) return false;
            events.set(i, event.withStatus(PenanceEvent.Status.OPEN, ""));
        }
        SharedPreferences.Editor edit = preferences.edit().putString(KEY_EVENTS, encodeEvents(events))
                .remove(PaymentActivityStore.AUDIENCE);
        return clearOrderState(edit).commit();
    }

    long nextPermanentAutomaticDueAt(long now, HardcoreAutoPayManager.Authorization authorization) {
        synchronized (LOCK) {
            String id = getActiveSettlementId();
            if (!id.isEmpty()) return samePermanentAutomaticCheckout(authorization) ? 0 : -1;
            if (getActiveCheckoutMode() != CheckoutMode.NONE) return -1;
            List<PenanceEvent> rows = loadEvents();
            rows.removeIf(event -> !eligibleAutomaticRow(event));
            long due = AutoCashoutPolicy.nextEligibleAt(rows, now);
            return due > 0 ? due : -1;
        }
    }

    public Settlement beginSettlement(long nowMillis) {
        com.subhub.app.remote.RemoteActivityRecorder.PaymentAudience audience =
                com.subhub.app.remote.RemoteActivityRecorder.paymentAudience(context);
        synchronized (LOCK) {
            List<PenanceEvent> events = loadEvents();
            String existingId = "";
            for (PenanceEvent event : events) {
                if (event.getStatus() == PenanceEvent.Status.CHECKOUT) {
                    existingId = event.getSettlementId();
                }
            }
            if (!existingId.isEmpty()) return settlement(events, existingId);

            int amount = 0;
            for (PenanceEvent event : events) {
                if (event.isDue(nowMillis)) amount += event.getAmountCents();
            }
            if (amount <= 0) return null;
            String settlementId = UUID.randomUUID().toString();
            for (int index = 0; index < events.size(); index++) {
                PenanceEvent event = events.get(index);
                if (event.isDue(nowMillis)) {
                    events.set(index, event.withStatus(
                            PenanceEvent.Status.CHECKOUT, settlementId));
                }
            }
            SharedPreferences.Editor checkout = preferences.edit().putString(KEY_EVENTS, encodeEvents(events));
            PaymentActivityStore.bind(checkout, settlementId, audience);
            checkout.apply();
            clearOrderState();
            return settlement(events, settlementId);
        }
    }

    /** Begins an exact-price checkout containing only the pending paid-pause request. */
    public Settlement beginPaidPauseSettlement(long nowMillis) {
        if (!isEnabled() || !new PaidPauseManager(context).canPurchase()) return null;
        synchronized (LOCK) {
            List<PenanceEvent> events = loadEvents();
            for (PenanceEvent event : events) {
                if (event.getStatus() == PenanceEvent.Status.CHECKOUT) {
                    return settlement(events, event.getSettlementId());
                }
            }
            int target = -1;
            for (int index = events.size() - 1; index >= 0; index--) {
                PenanceEvent event = events.get(index);
                if (event.getInfraction() == PenanceInfraction.PAID_PAUSE
                        && event.isDue(nowMillis)) {
                    target = index;
                    break;
                }
            }
            if (target < 0) return null;
            String settlementId = UUID.randomUUID().toString();
            PenanceEvent pause = events.get(target);
            events.set(target, pause.withStatus(
                    PenanceEvent.Status.CHECKOUT, settlementId));
            saveEvents(events);
            clearOrderState();
            return settlement(events, settlementId);
        }
    }

    public void bindOrder(String settlementId, String orderId, String approvalUrl) {
        bindOrder(settlementId, orderId, approvalUrl, "", CheckoutMode.LINK);
    }

    public void bindOrder(String settlementId, String orderId, String approvalUrl,
            String paypalBoundary) {
        bindOrder(settlementId, orderId, approvalUrl, paypalBoundary,
                CheckoutMode.API_APPROVAL);
    }

    private void bindOrder(String settlementId, String orderId, String approvalUrl,
            String paypalBoundary, CheckoutMode mode) {
        if (settlementId == null || settlementId.isEmpty()
                || orderId == null || orderId.isEmpty()) return;
        synchronized (LOCK) {
            List<PenanceEvent> events = loadEvents();
            if (getActiveCheckoutMode() == CheckoutMode.HARDCORE_AUTO || !settlementExists(events, settlementId)
                    || (containsPaidPause(events, settlementId)
                    && !new PaidPauseManager(context).canPurchase())) return;
            preferences.edit().putString(KEY_ORDER_ID, orderId)
                    .putString(KEY_APPROVAL_URL, approvalUrl == null ? "" : approvalUrl)
                    .putString(KEY_PAYPAL_BOUNDARY,
                            paypalBoundary == null ? "" : paypalBoundary)
                    .putString(KEY_CHECKOUT_MODE, mode.name()).apply();
        }
    }

    public CheckoutMode getActiveCheckoutMode() {
        try {
            return CheckoutMode.valueOf(preferences.getString(
                    KEY_CHECKOUT_MODE, CheckoutMode.NONE.name()));
        } catch (IllegalArgumentException ignored) {
            return CheckoutMode.NONE;
        }
    }

    public String getActiveOrderId() {
        String value = preferences.getString(KEY_ORDER_ID, "");
        return value == null ? "" : value;
    }

    public String getActiveApprovalUrl() {
        String value = preferences.getString(KEY_APPROVAL_URL, "");
        return value == null ? "" : value;
    }

    public String getActivePayPalBoundary() {
        String value = preferences.getString(KEY_PAYPAL_BOUNDARY, "");
        return value == null ? "" : value;
    }

    public String getActiveSettlementId() {
        synchronized (LOCK) {
            for (PenanceEvent event : loadEvents()) {
                if (event.getStatus() == PenanceEvent.Status.CHECKOUT) {
                    return event.getSettlementId();
                }
            }
            return "";
        }
    }

    /** Shows the receipt action without accessing credentials or altering the ledger. */
    public boolean hasAmbiguousAutomaticCheckout() {
        synchronized (LOCK) {
            return getActiveCheckoutMode() == CheckoutMode.HARDCORE_AUTO
                    && preferences.getString(KEY_AUTO_UNSUBMITTED, "").isEmpty()
                    && !getActiveSettlementId().isEmpty();
        }
    }

    /** Exact local review, invalidated by a controller, credential, or checkout change. */
    public static final class AutomaticReceiptReview {
        final String settlementId, currency, ledgerBoundary, credentialBoundary;
        final int amountCents;
        final long controllerRevision;
        private final String orderId;

        private AutomaticReceiptReview(Settlement settlement, String ledgerBoundary,
                String credentialBoundary, String orderId, long controllerRevision) {
            settlementId = settlement.getId();
            currency = settlement.getCurrency();
            amountCents = settlement.getAmountCents();
            this.ledgerBoundary = ledgerBoundary;
            this.credentialBoundary = credentialBoundary;
            this.orderId = orderId;
            this.controllerRevision = controllerRevision;
        }

        public String savedOrderId() { return orderId; }

        boolean accepts(PayPalCredentialStore.Credentials credentials) {
            return credentials != null && credentials.isComplete() && credentialBoundary.equals(credentials.boundaryId());
        }

        boolean controllerCurrent() { return controllerReviewCurrent(controllerRevision); }
    }

    public AutomaticReceiptReview reviewAutomaticReceipt() {
        if (!com.subhub.app.security.ControllerPinManager.isDomModeActive()) return null;
        long revision = com.subhub.app.security.ControllerPinManager.domWorkspaceRevision();
        PayPalCredentialStore store = new PayPalCredentialStore(context);
        PayPalCredentialStore.Credentials credentials = store.load();
        if (!credentials.isComplete() || !store.hasVerifiedCredentials()) return null;
        String credentialBoundary = credentials.boundaryId();
        PayPalCredentialStore.VaultState vault = store.vaultState();
        String walletBoundary = vault.isReady() ? HardcoreAutoPayManager.walletBoundary(credentials, vault) : "";
        synchronized (LOCK) {
            synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                if (!controllerReviewCurrent(revision) || !hasAmbiguousAutomaticCheckout()) return null;
                String original = getActivePayPalBoundary();
                if (original.isEmpty() || !original.equals(credentialBoundary) && !original.equals(walletBoundary)) return null;
                String id = getActiveSettlementId();
                List<PenanceEvent> events = loadEvents();
                if (containsPaidPause(events, id)) return null;
                Settlement settlement = settlement(events, id);
                if (settlement == null || settlement.getAmountCents() <= 0) return null;
                return new AutomaticReceiptReview(settlement, original, credentialBoundary, getActiveOrderId(), revision);
            }
        }
    }

    private static boolean controllerReviewCurrent(long revision) {
        return com.subhub.app.security.ControllerPinManager.isDomModeActive()
                && revision == com.subhub.app.security.ControllerPinManager.domWorkspaceRevision();
    }

    public boolean applyAutomaticReceipt(AutomaticReceiptReview review, PayPalOrdersClient.AutomaticReceipt receipt) {
        if (review == null || receipt == null || !receipt.isFor(review)) return false;
        PayPalCredentialStore store = new PayPalCredentialStore(context);
        if (!review.accepts(store.load()) || !store.hasVerifiedCredentials()) return false;
        boolean completed;
        synchronized (LOCK) {
            synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                if (!controllerReviewCurrent(review.controllerRevision) || !hasAmbiguousAutomaticCheckout()
                        || !review.settlementId.equals(getActiveSettlementId())
                        || !review.ledgerBoundary.equals(getActivePayPalBoundary())
                        || !review.savedOrderId().equals(getActiveOrderId())) return false;
                List<PenanceEvent> events = loadEvents();
                Settlement current = settlement(events, review.settlementId);
                if (current == null || current.getAmountCents() != review.amountCents
                        || !review.currency.equals(current.getCurrency()) || containsPaidPause(events, review.settlementId))
                    return false;
                completed = completeSettlement(review.settlementId, review.amountCents, receipt.capture());
            }
        }
        if (completed) announcePaymentCommitted();
        return completed;
    }

    public void cancelSettlement(String settlementId) {
        if (settlementId == null || settlementId.isEmpty()) return;
        synchronized (LOCK) {
            if (!settlementId.equals(getActiveSettlementId()) || getActiveCheckoutMode() == CheckoutMode.HARDCORE_AUTO)
                return;
            List<PenanceEvent> events = loadEvents();
            for (int index = 0; index < events.size(); index++) {
                PenanceEvent event = events.get(index);
                if (event.getStatus() == PenanceEvent.Status.CHECKOUT
                        && settlementId.equals(event.getSettlementId())) {
                    events.set(index, event.withStatus(PenanceEvent.Status.OPEN, ""));
                }
            }
            saveEvents(events);
            clearOrderState();
            HardcoreAutoPayManager.schedule(context);
        }
    }

    public boolean completeSettlement(String settlementId, int paidAmountCents) {
        return completeSettlement(settlementId, paidAmountCents, null);
    }

    /** Only a parser-verified provider capture can create a Paid activity fact. */
    public boolean completeVerifiedSettlement(String settlementId, int paidAmountCents, PayPalOrdersClient.Capture capture) {
        if (capture == null || !capture.matches(settlementId, paidAmountCents, getCurrency())) return false;
        boolean completed = completeSettlement(settlementId, paidAmountCents, capture);
        if (completed) announcePaymentCommitted();
        return completed;
    }

    private static void announcePaymentCommitted() {
        try { com.subhub.app.remote.RemoteActivityRecorder.paymentCommitted(); }
        catch (RuntimeException unavailable) { /* A wake failure cannot change durable payment completion. */ }
    }

    private boolean completeSettlement(String settlementId, int paidAmountCents, PayPalOrdersClient.Capture capture) {
        if (settlementId == null || settlementId.isEmpty() || paidAmountCents <= 0) return false;
        synchronized (LOCK) {
            if (capture == null && getActiveCheckoutMode() == CheckoutMode.HARDCORE_AUTO) return false;
            List<PenanceEvent> events = loadEvents();
            if (capture != null && !capture.matches(settlementId, paidAmountCents, getCurrency())) return false;
            Settlement selected = settlement(events, settlementId);
            if (selected == null) return false;
            // The shared selector returns an empty settlement after all matching rows are PAID.
            if (selected.getEvents().isEmpty()) {
                if (capture == null) return false;
                int paid = 0, tribute = 0;
                boolean paidPause = false;
                for (PenanceEvent event : events) if (event.getStatus() == PenanceEvent.Status.PAID
                        && settlementId.equals(event.getSettlementId()) && capture.currency().equals(event.getCurrency())) {
                    paid += event.getAmountCents();
                    if (event.getInfraction() != PenanceInfraction.PAID_PAUSE) tribute += event.getAmountCents();
                    else paidPause = true;
                }
                if (paid != paidAmountCents) return false;
                // Reconciliation never credits or activates a pause twice. Reuse only the original checkout's audience.
                try {
                    org.json.JSONObject audience = new org.json.JSONObject(preferences.getString(PaymentActivityStore.AUDIENCE, "{}"));
                    if (settlementId.equals(audience.optString("settlement"))) {
                        SharedPreferences.Editor receipt = preferences.edit();
                        PaymentActivityStore.append(preferences, receipt, settlementId, capture, tribute, System.currentTimeMillis());
                        receipt.apply();
                    }
                } catch (org.json.JSONException | RuntimeException unavailable) { /* Optional projection cannot undo payment completion. */ }
                // A refused prior commit may have changed memory. A successful flush is required before acknowledgement.
                if (!preferences.edit().commit()) return false;
                if (paidPause) try { new PaidPauseManager(context).reconcileSettlement(settlementId); }
                catch (RuntimeException unavailable) { android.util.Log.w("PaidPause", "Paid pause effects pending"); }
                try { com.subhub.app.stats.DailyStatsStore.get(context).syncWallet(); }
                catch (RuntimeException unavailable) { android.util.Log.w("DailyStats", "Wallet checkpoint pending"); }
                // A delayed retry must not clear the order belonging to a newer checkout.
                if (getActiveSettlementId().isEmpty()) {
                    clearOrderState();
                    HardcoreAutoPayManager.schedule(context);
                }
                return true;
            }
            if (!getCurrency().equals(selected.getCurrency())) return false;
            com.subhub.app.stats.DailyStatsStore daily = com.subhub.app.stats.DailyStatsStore.get(context);
            try { daily.syncWallet(); } catch (RuntimeException unavailable) { android.util.Log.w("DailyStats", "Wallet checkpoint pending"); }
            long paidBeforeSettlement = totalPaidCentsLocked(events);
            int expected = 0, tribute = 0;
            boolean activatesPause = false;
            for (PenanceEvent event : events) {
                if (event.getStatus() == PenanceEvent.Status.CHECKOUT
                        && settlementId.equals(event.getSettlementId())) {
                    expected += event.getAmountCents();
                    if (event.getInfraction() != PenanceInfraction.PAID_PAUSE) tribute += event.getAmountCents();
                    activatesPause |= event.getInfraction() == PenanceInfraction.PAID_PAUSE;
                }
            }
            if (expected != paidAmountCents) return false;
            if (activatesPause && capture != null) synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
                return completeLedgerPayment(events, settlementId, paidAmountCents, capture, paidBeforeSettlement, tribute, daily, true);
            }
            if (activatesPause && !new PaidPauseManager(context).activate()) return false;
            return completeLedgerPayment(events, settlementId, paidAmountCents, capture, paidBeforeSettlement, tribute, daily, false);
        }
    }
    private boolean completeLedgerPayment(List<PenanceEvent> events, String settlementId, int paidAmountCents,
            PayPalOrdersClient.Capture capture, long paidBeforeSettlement, int tribute,
            com.subhub.app.stats.DailyStatsStore daily, boolean preparePause) {
        SharedPreferences.Editor completion = preferences.edit();
        PaidPauseManager.SettlementActivation activation = preparePause
                ? new PaidPauseManager(context).prepareSettlement(settlementId, completion) : null;
        if (preparePause && activation == null) return false;
        for (int index = 0; index < events.size(); index++) {
            PenanceEvent event = events.get(index);
            if (event.getStatus() == PenanceEvent.Status.CHECKOUT
                    && settlementId.equals(event.getSettlementId())) {
                events.set(index, event.withStatus(
                        PenanceEvent.Status.PAID, settlementId));
            }
        }
        if (capture == null) saveEvents(events);
        long updatedTotal = paidBeforeSettlement > Long.MAX_VALUE - paidAmountCents
                ? Long.MAX_VALUE : paidBeforeSettlement + paidAmountCents;
        completion.putLong(totalPaidKey(), updatedTotal)
                .putLong(com.subhub.app.stats.DailyStatsStore.STAMP, System.currentTimeMillis())
                .putString(com.subhub.app.stats.DailyStatsStore.ZONE, java.time.ZoneId.systemDefault().getId());
        if (capture != null) {
            completion.putString(KEY_EVENTS, encodeEvents(events));
            try { PaymentActivityStore.append(preferences, completion, settlementId, capture, tribute, System.currentTimeMillis()); }
            catch (RuntimeException unavailable) { /* Optional outbox failure cannot change successful credit. */ }
        }
        boolean committed = completion.commit();
        if (capture != null && !committed) return false;
        if (activation != null) try { new PaidPauseManager(context).finishSettlement(activation); }
        catch (RuntimeException unavailable) { android.util.Log.w("PaidPause", "Paid pause effects pending"); }
        try { daily.syncWallet(); } catch (RuntimeException unavailable) { android.util.Log.w("DailyStats", "Wallet checkpoint pending"); }
        clearOrderState();
        HardcoreAutoPayManager.schedule(context);
        return true;
    }

    private long totalPaidCentsLocked(List<PenanceEvent> events) {
        return totalPaidCentsLocked(events, getCurrency());
    }

    private long totalPaidCentsLocked(List<PenanceEvent> events, String currency) {
        String key = totalPaidKey(currency);
        if (preferences.contains(key)) {
            return Math.max(0L, preferences.getLong(key, 0L));
        }
        long migratedTotal = 0L;
        java.util.Set<String> receipts = new java.util.HashSet<>();
        for (PenanceEvent event : events) {
            if (event.getStatus() != PenanceEvent.Status.PAID
                    || !currency.equals(event.getCurrency()) || !receipts.add(event.getId())) continue;
            long amount = Math.max(0, event.getAmountCents());
            migratedTotal = migratedTotal > Long.MAX_VALUE - amount
                    ? Long.MAX_VALUE : migratedTotal + amount;
        }
        preferences.edit().putLong(key, migratedTotal).apply();
        return migratedTotal;
    }

    public boolean isPaidPauseSettlement(String settlementId) {
        if (settlementId == null || settlementId.isEmpty()) return false;
        synchronized (LOCK) {
            return containsPaidPause(loadEvents(), settlementId);
        }
    }

    public boolean hasPaymentActivity() {
        synchronized (LOCK) { return !"[]".equals(preferences.getString(PaymentActivityStore.OUTBOX, "[]")); }
    }
    public boolean paymentActivityGap() { synchronized (LOCK) { return preferences.getBoolean(PaymentActivityStore.GAP, false); } }
    public List<PaymentActivityReceipt> durablePaymentActivity() {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            throw new IllegalStateException("Payment activity projection must be off main");
        synchronized (LOCK) {
            if (!preferences.edit().commit()) throw new IllegalStateException("Payment activity persistence unavailable");
            try { return Collections.unmodifiableList(PaymentActivityStore.read(preferences)); }
            catch (org.json.JSONException invalid) { throw new IllegalStateException("Payment activity unavailable", invalid); }
        }
    }
    public boolean acknowledgePaymentActivity(PaymentActivityReceipt receipt) {
        synchronized (LOCK) {
            try { return PaymentActivityStore.acknowledge(preferences, receipt); }
            catch (org.json.JSONException invalid) { throw new IllegalStateException("Payment activity acknowledgement unavailable", invalid); }
        }
    }

    /** Earliest time an open correction window becomes payable, or zero when none exists. */
    public long nextDueAtMillis() {
        synchronized (LOCK) {
            long next = Long.MAX_VALUE;
            for (PenanceEvent event : loadEvents()) {
                if (event.getStatus() == PenanceEvent.Status.OPEN) {
                    next = Math.min(next, event.getMercyEndsAtMillis());
                }
            }
            return next == Long.MAX_VALUE ? 0L : next;
        }
    }

    /** Waits for pending ledger writes before projecting assessed facts to another device. */
    public List<PenanceEvent> durableActivityEvents() {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            throw new IllegalStateException("Ledger projection must be off main");
        synchronized (LOCK) {
            if (!preferences.edit().commit()) throw new IllegalStateException("Ledger persistence unavailable");
            return java.util.Collections.unmodifiableList(new ArrayList<>(loadEvents()));
        }
    }

    private List<PenanceEvent> loadEvents() {
        return decodeEvents(preferences.getString(KEY_EVENTS, ""));
    }

    private static List<PenanceEvent> decodeEvents(String raw) {
        List<PenanceEvent> events = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return events;
        for (String line : raw.split(";")) {
            String[] parts = line.split(",", -1);
            if (parts.length != 7 && parts.length != 8 && parts.length != 9) continue;
            try {
                PenanceEvent.Status status = PenanceEvent.Status.valueOf(parts[5]);
                PenanceInfraction infraction = parts.length >= 8
                        ? PenanceInfraction.valueOf(parts[7])
                        : PenanceInfraction.NEW_DETECTION;
                events.add(new PenanceEvent(parts[0], Long.parseLong(parts[1]),
                        Long.parseLong(parts[2]), Integer.parseInt(parts[3]),
                        Integer.parseInt(parts[4]), infraction, status, parts[6],
                        parts.length == 9 ? parts[8] : CURRENCY));
            } catch (IllegalArgumentException ignored) {
                // Ignore malformed private preference entries without losing valid history.
            }
        }
        return events;
    }

    private void saveEvents(List<PenanceEvent> events) {
        preferences.edit().putString(KEY_EVENTS, encodeEvents(events)).apply();
    }

    private static String encodeEvents(List<PenanceEvent> events) {
        trimHistory(events);
        List<String> encoded = new ArrayList<>(events.size());
        for (PenanceEvent event : events) {
            encoded.add(String.join(",", event.getId(),
                    Long.toString(event.getCreatedAtMillis()),
                    Long.toString(event.getMercyEndsAtMillis()),
                    Integer.toString(event.getAmountCents()),
                    Integer.toString(event.getStrikeCount()),
                    event.getStatus().name(), event.getSettlementId(),
                    event.getInfraction().name(), event.getCurrency()));
        }
        return String.join(";", encoded);
    }

    private static void trimHistory(List<PenanceEvent> events) {
        while (events.size() > MAX_EVENTS) {
            int removable = -1;
            for (int index = 0; index < events.size(); index++) {
                PenanceEvent.Status status = events.get(index).getStatus();
                if (status == PenanceEvent.Status.PAID || status == PenanceEvent.Status.FORGIVEN) {
                    removable = index;
                    break;
                }
            }
            if (removable < 0) break;
            events.remove(removable);
        }
    }

    private static void trimHistoryForInsertion(List<PenanceEvent> events) {
        while (events.size() >= MAX_EVENTS) {
            int removable = -1;
            for (int index = 0; index < events.size(); index++) {
                PenanceEvent.Status status = events.get(index).getStatus();
                if (status == PenanceEvent.Status.PAID
                        || status == PenanceEvent.Status.FORGIVEN) {
                    removable = index;
                    break;
                }
            }
            if (removable < 0) return;
            events.remove(removable);
        }
    }

    private static boolean settlementExists(List<PenanceEvent> events, String settlementId) {
        for (PenanceEvent event : events) {
            if (event.getStatus() == PenanceEvent.Status.CHECKOUT
                    && settlementId.equals(event.getSettlementId())) return true;
        }
        return false;
    }

    private static boolean containsPaidPause(
            List<PenanceEvent> events, String settlementId) {
        for (PenanceEvent event : events) {
            if (event.getStatus() == PenanceEvent.Status.CHECKOUT
                    && settlementId.equals(event.getSettlementId())
                    && event.getInfraction() == PenanceInfraction.PAID_PAUSE) return true;
        }
        return false;
    }

    private static Settlement settlement(List<PenanceEvent> events, String settlementId) {
        List<PenanceEvent> included = new ArrayList<>();
        int amount = 0;
        for (PenanceEvent event : events) {
            if (event.getStatus() == PenanceEvent.Status.CHECKOUT
                    && settlementId.equals(event.getSettlementId())) {
                if (!included.isEmpty()
                        && !included.get(0).getCurrency().equals(event.getCurrency())) return null;
                included.add(event);
                amount += event.getAmountCents();
            }
        }
        return new Settlement(settlementId, amount, included);
    }

    private void clearOrderState() {
        clearOrderState(preferences.edit()).apply();
    }

    private static SharedPreferences.Editor clearOrderState(SharedPreferences.Editor edit) {
        return edit.remove(KEY_ORDER_ID).remove(KEY_APPROVAL_URL).remove(KEY_PAYPAL_BOUNDARY).remove(KEY_CHECKOUT_MODE)
                .remove(KEY_AUTO_GRANT).remove(KEY_AUTO_SESSION).remove(KEY_AUTO_UNSUBMITTED);
    }

    public enum CheckoutMode { NONE, LINK, API_APPROVAL, HARDCORE_AUTO }

    public static String formatMoney(int cents) {
        return WalletCurrency.format(CURRENCY, cents);
    }

    public static final class Settlement {
        private final String id;
        private final int amountCents;
        private final List<PenanceEvent> events;

        private Settlement(String id, int amountCents, List<PenanceEvent> events) {
            this.id = id;
            this.amountCents = amountCents;
            this.events = Collections.unmodifiableList(new ArrayList<>(events));
        }

        public String getId() { return id; }
        public int getAmountCents() { return amountCents; }
        public List<PenanceEvent> getEvents() { return events; }
        public String getCurrency() {
            return events.isEmpty() ? CURRENCY : events.get(0).getCurrency();
        }
    }
}
