package com.subhub.app.points;

import com.subhub.app.points.PointsLedger.Purchase;
import com.subhub.app.points.PointsLedger.Quote;
import com.subhub.app.points.PointsRepository.Effect;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.points.PointsRepository.Status;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class PointsLedgerTest {
    @Test
    public void adjustmentsRequireAvailablePointsAndPersistTheirReasons() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(120, "Helped with errands", 1);
        Item item = reward(50, Effect.CUSTOM);
        ledger.items.put(item.id(), item);
        ledger.request(id(), item, Quote.EMPTY, 2);
        assertThrows(IllegalStateException.class, () -> ledger.adjust(-71, "Correction", 3));
        ledger.adjust(-70, "Corrected duplicate grant", 4);
        PointsLedger restored = PointsLedger.decode(ledger.encode(false), false, false);
        assertEquals(0, restored.available());
        assertEquals(50, restored.held);
        assertEquals(List.of("Helped with errands", "Corrected duplicate grant"),
                restored.entries.values().stream().map(PointsRepository.Entry::detail).collect(java.util.stream.Collectors.toList()));
    }

    @Test
    public void holdsUseOriginalPriceAndReleaseOnDenialOrFailure() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(120, "Welcome", 1);
        Item time = reward(50, Effect.APP_TIME);
        ledger.items.put(time.id(), time);
        String first = id(), second = id(), third = id();
        Quote quote = new Quote("2026-12-02", "Europe/Berlin", "");
        ledger.request(first, time, quote, 2);
        ledger.request(second, time, quote, 3);
        ledger.request(third, time, quote, 4);
        assertEquals(Status.FAILED, ledger.purchases.get(third).status());
        assertEquals(20, ledger.available());
        ledger.items.clear();
        ledger.decide(first, false, 5);
        ledger.decide(second, true, 6);
        PointsLedger restored = PointsLedger.decode(ledger.encode(false), false, false);
        assertEquals(70, restored.available());
        assertEquals(50, restored.held);
        assertEquals(Status.APPLYING, restored.purchases.get(second).status());
        assertEquals(quote, restored.purchases.get(second).quote());
        restored.receipt(second, false, "App unavailable", 7);
        restored.receipt(second, true, "", 8);
        assertEquals(Status.FAILED, restored.purchases.get(second).status());
        assertEquals(120, restored.available());
        assertEquals(0, restored.held);
    }

    @Test
    public void duplicatedRequestReceiptAndTaskCreditDoNotChangeBalances() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.credit("task:occurrence", 100, 1, "Evening check-in", "");
        ledger.credit("task:occurrence", 100, 1, "Evening check-in", "");
        Item time = reward(50, Effect.APP_TIME);
        ledger.items.put(time.id(), time);
        String purchase = id();
        Quote quote = new Quote("2026-12-02", "Europe/Berlin", "");
        ledger.request(purchase, time, quote, 2);
        ledger.request(purchase, time, quote, 3);
        ledger.decide(purchase, true, 4);
        ledger.receipt(purchase, true, "", 5);
        ledger.receipt(purchase, true, "", 6);
        assertEquals(50, ledger.available());
        assertEquals(0, ledger.held);
        assertEquals(2, ledger.entries.size());
        assertEquals(Status.APPROVED, ledger.purchases.get(purchase).status());
    }

    @Test
    public void staleItemIsRejectedAndCustomApprovalDebitsExactlyOnce() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(120, "Welcome", 1);
        Item original = reward(40, Effect.CUSTOM);
        Item changed = new Item(original.id(), original.title(), original.description(), 60,
                original.icon(), original.effect(), original.targets(), original.minutes());
        ledger.items.put(changed.id(), changed);
        String stale = id(), current = id();
        ledger.request(stale, original, Quote.EMPTY, 2);
        assertEquals(Status.FAILED, ledger.purchases.get(stale).status());
        assertEquals(120, ledger.available());
        ledger.request(current, changed, Quote.EMPTY, 3);
        ledger.decide(current, true, 4);
        assertThrows(IllegalStateException.class, () -> ledger.decide(current, true, 5));
        assertEquals(60, ledger.available());
        assertEquals(0, ledger.held);
    }

    @Test
    public void historyPagesRetainOldAdjustmentReasons() throws Exception {
        PointsLedger ledger = new PointsLedger();
        for (int i = 0; i < 80; i++) ledger.adjust(1, "Reason " + i, i);
        PointsLedger sub = PointsLedger.decode(ledger.encode(true), true, true);
        assertFalse(sub.entries.values().stream().anyMatch(entry -> entry.detail().equals("Reason 0")));
        sub.readHistory(ledger.history(0, PointsLedger.MAX_HISTORY), PointsLedger.MAX_HISTORY);
        assertTrue(sub.entries.values().stream().anyMatch(entry -> entry.detail().equals("Reason 0")));
        assertEquals(80, sub.available());
    }

    @Test
    public void worstCaseProjectionStaysBelowWireBudget() throws Exception {
        PointsLedger ledger = new PointsLedger();
        List<String> targets = new ArrayList<>();
        for (int i = 0; i < 8; i++) targets.add(i + "x".repeat(149));
        for (int i = 0; i < 100; i++) ledger.apps.put(i + "x".repeat(147), "❤".repeat(100));
        for (int i = 0; i < PointsLedger.MAX_ITEMS; i++) {
            Item item = new Item(id(), "❤".repeat(80), "❤".repeat(240), 1, "clock", Effect.APP_TIME, targets, 5);
            ledger.items.put(item.id(), item);
        }
        ledger.adjust(100, "❤".repeat(120), 1);
        Item item = ledger.items.values().iterator().next();
        Quote quote = new Quote("2026-12-02", "Europe/Berlin", "");
        for (int i = 0; i < PointsLedger.MAX_HISTORY + PointsLedger.MAX_OPEN; i++) {
            String purchase = id();
            if (i < PointsLedger.MAX_OPEN) ledger.request(purchase, item, quote, i);
            else ledger.purchases.put(purchase, new Purchase(purchase, item, quote, Status.DENIED, i, ""));
        }
        assertTrue(ledger.encode(true).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 240 * 1024);
    }

    private static String id() { return UUID.randomUUID().toString(); }

    private static Item reward(int price, Effect type) {
        return new Item(id(), "Example", "", price, "clock", type,
                type == Effect.CUSTOM ? List.of() : List.of("com.example.app"), type == Effect.CUSTOM ? 0 : 30);
    }
}
