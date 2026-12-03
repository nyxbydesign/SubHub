package com.subhub.app.remote;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.AppTimerManager;
import com.subhub.app.appmode.AppTimerManager.LimitStatus;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RunWith(AndroidJUnit4.class)
public final class PointsAppTimeStoreAndroidTest {
    private static final long MINUTE = 60_000L;

    @Test public void oneReceiptPersistsAllPackagesAndStaysScopedToThePairingGeneration() throws Exception {
        Context base = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String prefs = "points-app-time-" + UUID.randomUUID();
        Context fixture = new ContextWrapper(base) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return base.getSharedPreferences(prefs, mode);
            }
        };
        try {
            ExtraTimeStore store = new ExtraTimeStore(fixture);
            String pairing = "sub_generation1";
            String nextPairing = "sub_generation2";
            String request = "approved-time";
            ExtraTimeStore.Row first = grant("first", "com.test.first");
            ExtraTimeStore.Row second = grant("second", "com.test.second");
            store.savePointsGrant(pairing, request, List.of(first, second));

            ExtraTimeStore reopened = new ExtraTimeStore(fixture);
            assertTrue(reopened.hasPointsGrant(pairing, request));
            assertEquals(List.of("com.test.first", "com.test.second"),
                    reopened.pointsRows(pairing).stream().map(row -> row.packageName).collect(java.util.stream.Collectors.toList()));
            assertTrue(reopened.load(pairing).isEmpty());
            assertFalse(reopened.hasPointsGrant(nextPairing, request));
            assertTrue(reopened.pointsRows(nextPairing).isEmpty());
        } finally {
            base.deleteSharedPreferences(prefs);
        }
    }

    @Test public void combinedPurchasesAddOnlyTheirOwnMinutesAfterOtherAppsSpendSharedTime() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore.Peer peer = RemoteFeature.get(context).store.peers(false).stream().findFirst().orElseThrow();
            ExtraTimeStore store = new ExtraTimeStore(context);
            String scope = ExtraTimeRequests.scope(peer);
            String first = fixture.firstPackage;
            String second = fixture.secondPackage;
            Set<String> selected = Set.of(first, second);
            AppTimerManager timers = new AppTimerManager(context);
            timers.saveSettings(false, 5, true, 60);
            String original = UUID.randomUUID().toString();
            assertTrue(grant(context, peer, original, first, 30));
            assertEquals(75 * MINUTE, remaining(fixture, first));
            assertEquals(45 * MINUTE, remaining(fixture, second));

            long now = System.currentTimeMillis();
            timers.recordUsage(second, 45 * MINUTE, selected, now);
            assertEquals(30 * MINUTE, remaining(fixture, first));
            assertEquals(LimitStatus.COMBINED, timers.limitStatus(second, selected, now));
            assertTrue(grant(context, peer, UUID.randomUUID().toString(), second, 7));
            assertEquals(7 * MINUTE, remaining(fixture, second));
            timers.recordUsage(second, 7 * MINUTE, selected, System.currentTimeMillis());
            assertEquals(30 * MINUTE, remaining(fixture, first));
            assertEquals(LimitStatus.COMBINED, timers.limitStatus(second, selected, System.currentTimeMillis()));

            timers.recordUsage(first, 20 * MINUTE, selected, System.currentTimeMillis());
            assertTrue(grant(context, peer, original, first, 30));
            assertEquals(2, store.pointsRows(scope).size());
            assertEquals(10 * MINUTE, remaining(fixture, first));
            assertTrue(grant(context, peer, UUID.randomUUID().toString(), first, 10));
            assertEquals(20 * MINUTE, remaining(fixture, first));
            assertEquals(LimitStatus.NONE, timers.limitStatus(first, selected, System.currentTimeMillis()));
            timers.recordUsage(first, 20 * MINUTE, selected, System.currentTimeMillis());
            assertEquals(0, remaining(fixture, first));
            assertEquals(LimitStatus.COMBINED, timers.limitStatus(first, selected, System.currentTimeMillis()));

            timers.saveSettings(false, 5, true, 61);
            assertTrue(ExtraTimeRequests.allowances(context, selected, System.currentTimeMillis()).isEmpty());
            timers.saveSettings(false, 5, true, 60);
            new AppModeManager(context).saveTimeLimitSelectedPackages(Set.of(second));
            assertFalse(ExtraTimeRequests.allowances(context, selected, System.currentTimeMillis()).containsKey(first));
            assertFalse(grant(context, peer, UUID.randomUUID().toString(), first, 10));
            assertEquals(3, store.pointsRows(scope).size());
        }
    }

    @Test public void combinedPurchaseExtendsExistingRequestCreditAndKeepsIndividualLimit() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            String first = fixture.firstPackage;
            String second = fixture.secondPackage;
            Set<String> selected = Set.of(first, second);
            AppTimerManager timers = new AppTimerManager(context);
            timers.saveSettings(true, 5, true, 60);
            timers.updateAllowances(Map.of(second, 60));
            ExtraTimeRequests.Request requested = fixture.subRequests().submit(first, 100, "EUR");
            fixture.transfer();
            fixture.switchDom();
            fixture.domRequests().approve(requested.id, 7);
            fixture.transfer();
            fixture.transfer();
            fixture.switchSub();
            assertEquals(7 * MINUTE, remaining(fixture, first));
            RemoteStore.Peer peer = RemoteFeature.get(context).store.peers(false).stream().findFirst().orElseThrow();
            assertTrue(grant(context, peer, UUID.randomUUID().toString(), first, 10));
            assertEquals(17 * MINUTE, remaining(fixture, first));

            timers.recordUsage(second, 44 * MINUTE, selected, System.currentTimeMillis());
            assertEquals(17 * MINUTE, remaining(fixture, first));
            timers.recordUsage(first, 2 * MINUTE, selected, System.currentTimeMillis());
            assertEquals(MINUTE, timers.snapshot(first, System.currentTimeMillis()).combinedOverageMillis);
            assertEquals(15 * MINUTE, remaining(fixture, first));
            assertEquals(0, remaining(fixture, second));
            assertEquals(LimitStatus.NONE, timers.limitStatus(first, selected, System.currentTimeMillis()));
            timers.recordUsage(first, 15 * MINUTE, selected, System.currentTimeMillis());
            assertEquals(0, remaining(fixture, first));
            assertEquals(LimitStatus.PER_APP, timers.limitStatus(first, selected, System.currentTimeMillis()));
        }
    }

    private static long remaining(RemoteExtraTimeUiFixture fixture, String packageName) throws Exception {
        return fixture.subRequests().snapshot(System.currentTimeMillis()).apps.stream()
                .filter(row -> row.packageName.equals(packageName)).findFirst().orElseThrow().remainingMillis;
    }

    private static boolean grant(Context context, RemoteStore.Peer peer, String request, String packageName,
            int minutes) {
        ZoneId zone = ZoneId.systemDefault();
        String day = Instant.now().atZone(zone).toLocalDate().toString();
        return ExtraTimeRequests.applyPointsGrant(context, peer, request, List.of(packageName),
                minutes, day, zone.getId());
    }

    private static ExtraTimeStore.Row grant(String id, String packageName) {
        long now = System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        String day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString();
        return new ExtraTimeStore.Row(id, packageName, packageName, day, zone.getId(), "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                now, 0, 60, "APPROVED", 30, 30 * 60_000L, 0, "EUR");
    }
}
