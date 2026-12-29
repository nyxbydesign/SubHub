package com.subhub.app.penance;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.settings.SettingsRepository;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RunWith(AndroidJUnit4.class)
public final class PointsTaskTributeAndroidTest {
    private final Context base = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final List<String> stores = new ArrayList<>();
    private Context context;
    private PenanceManager wallet;

    @Before public void setup() {
        String prefix = "points-tribute-" + UUID.randomUUID() + "-";
        context = new ContextWrapper(base) {
            @Override public Context getApplicationContext() { return this; }

            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                String selected = prefix + name;
                if (!stores.contains(selected)) stores.add(selected);
                return base.getSharedPreferences(selected, mode);
            }
        };
        context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0).edit()
                .putBoolean(AppModeManager.KEY_ARMED, true).commit();
        wallet = new PenanceManager(context);
        wallet.configure(true, Map.of(PenanceInfraction.TASK_FAILURE, 100), 500, 500, 10, 10, 1);
    }

    @After public void cleanup() {
        for (String store : stores) base.deleteSharedPreferences(store);
    }

    @Test public void waivesOnlyTheLinkedOpenTributeAndPreventsLateAssessment() {
        long now = System.currentTimeMillis();
        assertEquals(100, wallet.recordTaskFailure("old-pair:task:2026-10-28", now));
        assertEquals(100, wallet.recordTaskFailure("new-pair:task:2026-10-28", now));

        assertEquals(PenanceManager.TaskTributeWaiver.READY,
                wallet.waivePointsTaskFailure("new-pair:task:2026-10-28"));
        assertEquals(PenanceManager.TaskTributeWaiver.READY,
                new PenanceManager(context).waivePointsTaskFailure("new-pair:task:2026-10-28"));
        assertEquals(List.of(PenanceEvent.Status.OPEN, PenanceEvent.Status.FORGIVEN),
                wallet.snapshot(now).getEvents().stream().map(PenanceEvent::getStatus).collect(java.util.stream.Collectors.toList()));

        assertEquals(PenanceManager.TaskTributeWaiver.READY, wallet.waivePointsTaskFailure("delayed"));
        assertEquals(0, new PenanceManager(context).recordTaskFailure("delayed", now));
        assertEquals(2, wallet.snapshot(now).getEvents().size());
    }

    @Test public void waitsForCheckoutAndPreservesTheSettledPayment() {
        long now = System.currentTimeMillis();
        assertEquals(100, wallet.recordTaskFailure("task:2026-10-28", now));
        PenanceManager.Settlement checkout = wallet.beginSettlement(now + 3_600_000L);
        assertNotNull(checkout);
        assertEquals(PenanceManager.TaskTributeWaiver.WAITING_FOR_CHECKOUT,
                wallet.waivePointsTaskFailure("task:2026-10-28"));
        assertEquals(checkout.getId(), wallet.getActiveSettlementId());
        assertTrue(wallet.completeSettlement(checkout.getId(), checkout.getAmountCents()));
        assertEquals(PenanceManager.TaskTributeWaiver.READY,
                wallet.waivePointsTaskFailure("task:2026-10-28"));
        PenanceEvent paid = wallet.snapshot(now).getEvents().get(0);
        assertEquals(PenanceEvent.Status.PAID, paid.getStatus());
        assertEquals(checkout.getId(), paid.getSettlementId());
        assertEquals(100, paid.getAmountCents());
    }
}
