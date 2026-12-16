package com.subhub.app.appmode;

import java.util.List;

/** An approved app-specific credit never increases another app's shared allowance. */
public final class ExtraTimeAllowance {
    private static final long DAY_MILLIS = 86_400_000L;
    public static final ExtraTimeAllowance NONE = new ExtraTimeAllowance(0, 0);
    public final long bonusMillis, appCeilingMillis;
    private final long individualCeilingMillis;
    private final List<CombinedPurchase> combinedPurchases;

    public record CombinedPurchase(long usedOverageAtGrantMillis, long priorLegacyCeilingMillis, long bonusMillis) {}

    public ExtraTimeAllowance(long bonusMillis, long appCeilingMillis) {
        this(bonusMillis, appCeilingMillis, appCeilingMillis, List.of());
    }

    public ExtraTimeAllowance(long bonusMillis, long individualCeilingMillis, long legacySharedCeilingMillis,
            List<CombinedPurchase> combinedPurchases) {
        this.bonusMillis = Math.max(0, bonusMillis);
        this.individualCeilingMillis = Math.max(0, individualCeilingMillis);
        this.appCeilingMillis = Math.max(0, legacySharedCeilingMillis);
        this.combinedPurchases = List.copyOf(combinedPurchases);
    }

    public long individualBudget(long configuredMillis) {
        return Math.max(Math.min(DAY_MILLIS, configuredMillis + bonusMillis), individualCeilingMillis);
    }

    public long individualCeilingMillis() { return individualCeilingMillis; }

    /** Convert the app's post-shared usage allowance into a ceiling for this sample. */
    public ExtraTimeAllowance forUsage(AppTimerManager.UsageSnapshot usage, long sharedBudgetMillis) {
        if (combinedPurchases.isEmpty()) return this;
        long normalAppUsed = Math.min(DAY_MILLIS, usage.appUsedMillis - usage.combinedOverageMillis);
        long sharedRemaining = Math.max(0L, sharedBudgetMillis - usage.totalUsedMillis);
        long normalAppCeiling = Math.min(DAY_MILLIS, normalAppUsed + sharedRemaining);
        long overageCeiling = 0L;
        // Each purchase extends what was available when granted, including any earlier legacy credit.
        for (CombinedPurchase purchase : combinedPurchases) {
            long legacyCeiling = Math.min(appCeilingMillis, purchase.priorLegacyCeilingMillis());
            long priorOverage = Math.max(overageCeiling, Math.max(0L, legacyCeiling - normalAppCeiling));
            long base = Math.max(priorOverage, purchase.usedOverageAtGrantMillis());
            overageCeiling = Math.min(DAY_MILLIS, base + purchase.bonusMillis());
        }
        long sharedCeiling = Math.max(appCeilingMillis, Math.min(DAY_MILLIS, normalAppCeiling + overageCeiling));
        return new ExtraTimeAllowance(bonusMillis, individualCeilingMillis, sharedCeiling, List.of());
    }

    public boolean permitsSharedException(long appUsedMillis) {
        return appCeilingMillis > 0 && Math.max(0, appUsedMillis) < appCeilingMillis;
    }
    public long remaining(long appUsed, long appBudget, long totalUsed, long totalBudget,
            boolean individual, boolean combined) {
        if (!individual && !combined) return 0;
        long result = individual ? Math.max(0, individualBudget(appBudget) - Math.max(0,appUsed)) : Long.MAX_VALUE;
        if (combined) result = Math.min(result, Math.max(Math.max(0,totalBudget - Math.max(0,totalUsed)),
                Math.max(0,appCeilingMillis - Math.max(0,appUsed))));
        return result;
    }
}
