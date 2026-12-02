package com.subhub.app.remote;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

@RunWith(AndroidJUnit4.class)
public final class PointsAppTimeStoreAndroidTest {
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

    private static ExtraTimeStore.Row grant(String id, String packageName) {
        long now = System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        String day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString();
        return new ExtraTimeStore.Row(id, packageName, packageName, day, zone.getId(), "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                now, 0, 60, "APPROVED", 30, 30 * 60_000L, 0, "EUR");
    }
}
