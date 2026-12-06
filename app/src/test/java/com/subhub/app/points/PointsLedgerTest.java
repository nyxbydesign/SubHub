package com.subhub.app.points;

import com.subhub.app.points.PointsLedger.Purchase;
import com.subhub.app.points.PointsLedger.Quote;
import com.subhub.app.points.PointsRepository.Effect;
import com.subhub.app.points.PointsRepository.Item;
import com.subhub.app.points.PointsRepository.Status;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class PointsLedgerTest {
    @Test
    public void effectsStackAcrossEditsWithIndependentDurableExpiryAndNoUse() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(100, "Initial grant", 1);
        String itemId = id(), first = id(), second = id(), other = id();
        Item original = timed(itemId, 20, 2, false);
        Item edited = timed(itemId, 30, 5, false);
        Item different = timed(id(), 10, 5, false);
        ledger.items.put(itemId, original);
        assertTrue(ledger.buy(first, original, 1_000));
        ledger.items.put(itemId, edited);
        ledger.items.put(different.id(), different);
        assertTrue(ledger.buy(second, edited, 2_000));
        assertTrue(ledger.buy(other, different, 2_000));
        ledger.items.remove(itemId);

        PointsLedger restored = PointsLedger.decode(ledger.encode(false), false, false);
        assertFalse(restored.buy(first, original, 90_000));
        assertFalse(restored.request(first, edited, Quote.EMPTY, 90_000));
        assertFalse(restored.use(id(), first, Quote.EMPTY, 60_000));
        assertEquals(40, restored.available());
        assertEquals(60, restored.spent);
        assertEquals(original, restored.boughtItem(first));
        assertEquals(121_000, restored.entries.get("buy:" + first).inventory().expiresAt());
        assertEquals(302_000, restored.entries.get("buy:" + second).inventory().expiresAt());
        var purchases = List.of(restored.entries.get("buy:" + second), restored.entries.get("buy:" + other),
                restored.entries.get("buy:" + first));
        var active = PointsRepository.inventory(purchases, Set.of(), 120_999);
        assertEquals(2, active.size());
        assertEquals(edited, active.get(0).item());
        assertEquals(2, active.get(0).count());
        assertEquals(List.of(121_000L, 302_000L), active.get(0).expiresAt());
        assertEquals(List.of(302_000L), active.get(1).expiresAt());
        assertEquals(1, PointsRepository.inventory(purchases, Set.of(), 121_000).get(0).count());
        assertTrue(PointsRepository.inventory(purchases, Set.of(), 302_000).isEmpty());
        assertEquals(4, restored.entries.size());
    }

    @Test
    public void approvalStartsEffectAtAcquisitionAndHonorsOriginalQuote() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(100, "Initial grant", 1);
        String listing = id(), approved = id(), denied = id(), direct = id();
        Item requiresApproval = timed(listing, 20, 10, true);
        ledger.items.put(listing, requiresApproval);
        assertTrue(ledger.buy(direct, requiresApproval, 2));
        assertEquals(PointsRepository.ActivityKind.PURCHASE_FAILED, ledger.entries.get("buy:" + direct).inventory().kind());
        assertTrue(ledger.request(approved, requiresApproval, Quote.EMPTY, 1_000));
        assertTrue(ledger.request(denied, requiresApproval, Quote.EMPTY, 2_000));
        assertEquals(40, ledger.held);
        assertFalse(ledger.entries.containsKey("buy:" + approved));
        ledger.items.put(listing, timed(listing, 70, 1, true));
        PointsLedger reopened = PointsLedger.decode(ledger.encode(false), false, false);
        reopened.decide(approved, true, 80_000);
        reopened.decide(denied, false, 90_000);
        assertEquals(Status.APPROVED, reopened.purchases.get(approved).status());
        assertEquals(0, reopened.held);
        assertEquals(80, reopened.available());
        assertEquals(20, reopened.spent);
        assertEquals(680_000, reopened.entries.get("buy:" + approved).inventory().expiresAt());
        assertEquals(requiresApproval, reopened.boughtItem(approved));
        assertFalse(reopened.entries.containsKey("buy:" + denied));
        assertThrows(IllegalStateException.class, () -> reopened.decide(approved, true, 100_000));
        assertFalse(reopened.buy(approved, requiresApproval, 100_000));
        assertTrue(reopened.sameBalanceAndContent(PointsLedger.decode(reopened.encode(false), false, false)));
    }

    @Test
    public void legacyProjectionRedactsEffectsAndCurrentBackfillHydratesSameHistoryRow() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(100, "Initial grant", 1);
        String copy = id();
        Item effect = timed(id(), 20, 2, false);
        Item ordinary = reward(15, Effect.CUSTOM);
        ledger.items.put(effect.id(), effect);
        ledger.items.put(ordinary.id(), ordinary);
        assertTrue(ledger.buy(copy, effect, 1_000));
        assertTrue(ledger.buy(id(), ordinary, 2_000));

        var redacted = ledger.encode(true, true, true, false, false);
        PointsLedger legacy = PointsLedger.decode(redacted, true, true, false, false);
        assertEquals(List.of(ordinary.id()), List.copyOf(legacy.items.keySet()));
        assertEquals(65, legacy.available());
        assertEquals(35, legacy.spent);
        assertEquals(3, legacy.entries.size());
        assertEquals(-20, legacy.entries.get("buy:" + copy).points());
        assertEquals(null, legacy.boughtItem(copy));
        assertEquals(0, PointsRepository.historyThroughForMode(3, false, true));
        legacy.readHistory(ledger.history(0, 3, true), 3, true);
        assertEquals(3, legacy.entries.size());
        assertEquals(effect, legacy.boughtItem(copy));
        assertEquals(121_000, legacy.entries.get("buy:" + copy).inventory().expiresAt());
        assertEquals(0, PointsRepository.historyThroughForMode(3, true, false));
        assertEquals(3, PointsRepository.historyThroughForMode(3, true, true));
        assertThrows(org.json.JSONException.class,
                () -> PointsLedger.decode(ledger.encode(true, true, true, false, true), true, true, false, false));

        var malformed = ledger.history(0, 3);
        malformed.getJSONObject(1).put("expiresAt", 121_001);
        assertThrows(org.json.JSONException.class, () -> new PointsLedger().readHistory(malformed, 3, true));
    }

    private static Item timed(String id, int price, int minutes, boolean approval) {
        return PointsLedger.validate(new Item(id, "Timed effect", "", price, "clock", Effect.TIMED_EFFECT,
                List.of(), minutes, approval));
    }

    @Test
    public void completeCurrentShopOrderSurvivesPersistenceAndSubProjection() throws Exception {
        PointsLedger ledger = new PointsLedger();
        Item first = reward(1, Effect.CUSTOM);
        Item second = reward(2, Effect.CUSTOM);
        Item third = reward(3, Effect.CUSTOM);
        ledger.items.put(first.id(), first);
        ledger.items.put(second.id(), second);
        ledger.items.put(third.id(), third);
        List<String> original = List.of(first.id(), second.id(), third.id());
        List<String> desired = List.of(third.id(), first.id(), second.id());
        PointsLedger previous = PointsLedger.decode(ledger.encode(true), true, true);
        assertTrue(previous.sameBalanceAndContent(ledger));
        assertFalse(ledger.reorderItems(original, original));
        assertThrows(IllegalArgumentException.class,
                () -> ledger.reorderItems(original, List.of(first.id(), second.id(), second.id())));
        assertThrows(IllegalArgumentException.class,
                () -> ledger.reorderItems(original, List.of(first.id(), second.id(), id())));
        assertTrue(ledger.reorderItems(original, desired));
        assertFalse(previous.sameBalanceAndContent(ledger));
        assertThrows(IllegalStateException.class, () -> ledger.reorderItems(original, original));
        for (boolean projection : new boolean[]{false, true}) {
            PointsLedger decoded = PointsLedger.decode(ledger.encode(projection), projection, projection);
            assertEquals(desired, List.copyOf(decoded.items.keySet()));
            assertEquals(first, decoded.items.get(first.id()));
        }
    }

    @Test
    public void manualRemovalCanCreateAndIncreaseDebtWhileKeepingHoldsAndReasons() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(120, "Helped with errands", 1);
        Item item = reward(50, Effect.CUSTOM);
        ledger.items.put(item.id(), item);
        String purchase = id();
        ledger.request(purchase, item, Quote.EMPTY, 2);
        ledger.adjust(-71, "Correction", 3);
        ledger.adjust(-4, "Corrected duplicate grant", 4);
        PointsLedger restored = PointsLedger.decode(ledger.encode(false), false, false);
        assertEquals(-5, restored.available());
        assertEquals(50, restored.held);
        assertEquals(0, restored.spent);
        assertEquals(List.of("Helped with errands", "Correction", "Corrected duplicate grant"),
                restored.entries.values().stream().map(PointsRepository.Entry::detail).collect(java.util.stream.Collectors.toList()));
        restored.adjust(3, "New grant", 5);
        assertEquals(-2, restored.available());
        restored.decide(purchase, false, 6);
        assertEquals(48, restored.available());
        assertEquals(0, restored.held);
        assertEquals(0, restored.spent);
    }

    @Test
    public void refusalDebtIsDurableAndDoesNotSpendAnApprovedHold() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(-10, "Initial correction", 1);
        String occurrence = "refusal:2026-12-06";
        String longTitle = "a".repeat(119) + "\uD83C\uDF19" + "b".repeat(39);
        ledger.chargeTaskRefusal(occurrence, 75, 2, longTitle);
        assertEquals(-85, ledger.available());
        PointsLedger restored = PointsLedger.decode(ledger.encode(false), false, false);
        restored.chargeTaskRefusal(occurrence, 75, 2, longTitle);
        assertEquals(-85, restored.available());
        assertEquals(2, restored.entries.size());
        assertEquals(-75, restored.entries.get("task-refusal:" + occurrence).points());
        assertEquals("a".repeat(119), restored.entries.get("task-refusal:" + occurrence).label());

        restored.credit("task:approved", 100, 3, "Task reward", "");
        assertEquals(15, restored.available());
        Item item = reward(10, Effect.CUSTOM);
        restored.items.put(item.id(), item);
        String purchase = id(), denied = id();
        restored.request(purchase, item, Quote.EMPTY, 4);
        restored.chargeTaskRefusal("second:2026-12-06", 20, 5, "Another task");
        assertEquals(-15, restored.available());
        assertEquals(10, restored.held);
        assertTrue(restored.buy(denied, item, 6));
        assertEquals(PointsRepository.ActivityKind.PURCHASE_FAILED, restored.entries.get("buy:" + denied).inventory().kind());
        restored.decide(purchase, true, 7);
        assertEquals(-15, restored.available());
        assertEquals(0, restored.held);
        assertEquals(10, restored.spent);
        restored.adjust(20, "New grant", 8);
        assertEquals(5, restored.available());
    }

    @Test
    public void debtProjectionRequiresNegotiatedSupportAndKeepsLegacyHolds() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(10, "Initial grant", 1);
        Item item = reward(10, Effect.CUSTOM);
        ledger.items.put(item.id(), item);
        ledger.request(id(), item, Quote.EMPTY, 2);
        ledger.chargeTaskRefusal("priced:2026-12-06", 20, 3, "Paid refusal");

        var wire = ledger.encode(true, true, true, true);
        var modern = PointsLedger.decode(wire, true, true, true);
        assertTrue(ledger.sameBalanceAndContent(modern));
        assertEquals(-20, modern.available());
        assertThrows(org.json.JSONException.class, () -> PointsLedger.decode(wire, true, true));
        wire.put("total", 11);
        assertThrows(org.json.JSONException.class, () -> PointsLedger.decode(wire, true, true, true));

        var plain = ledger.encode(true);
        assertFalse(plain.has("pointsDebt"));
        var legacy = PointsLedger.decode(plain, true, true);
        assertEquals(0, legacy.available());
        assertEquals(10, legacy.held);
        assertEquals(-20, legacy.entries.get("task-refusal:priced:2026-12-06").points());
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
    public void longTaskCreditTitlesRecoverAndRoundTripWithoutBreakingOlderPeers() throws Exception {
        String first = "task:first";
        String second = "task:second";
        String nearLimit = "a".repeat(121);
        String full = "b".repeat(119) + "\uD83C\uDF19" + "c".repeat(39);
        PointsLedger ledger = new PointsLedger();
        ledger.credit(first, 20, 1, nearLimit, "");
        ledger.credit(second, 30, 2, full, "");

        var old = ledger.encode(false);
        var history = old.getJSONArray("history");
        history.getJSONObject(0).put("label", nearLimit).remove("taskTitle");
        history.getJSONObject(1).put("label", full).remove("taskTitle");
        PointsLedger recovered = PointsLedger.decode(old, false, false);
        recovered.credit(second, 30, 2, full, "");
        assertEquals(50, recovered.available());
        assertEquals(List.of(first, second), new ArrayList<>(recovered.entries.keySet()));

        var wire = recovered.history(0, PointsLedger.MAX_HISTORY);
        assertEquals("a".repeat(120), wire.getJSONObject(0).getString("label"));
        assertEquals("b".repeat(119), wire.getJSONObject(1).getString("label"));
        PointsLedger viewer = PointsLedger.decode(recovered.encode(true), true, true);
        viewer.readHistory(wire, PointsLedger.MAX_HISTORY);
        PointsLedger reloaded = PointsLedger.decode(viewer.encode(false), true, false);
        assertEquals(nearLimit, reloaded.entries.get(first).label());
        assertEquals(full, reloaded.entries.get(second).label());
        assertEquals(50, reloaded.available());

        wire.getJSONObject(1).put("taskTitle", full + "d");
        assertThrows(org.json.JSONException.class,
                () -> viewer.readHistory(wire, PointsLedger.MAX_HISTORY));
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
    public void savedCopiesRetainTermsAndReturnExactlyOnceWithoutRefundingPoints() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(120, "Welcome", 1);
        Item item = reward(40, Effect.CUSTOM);
        ledger.items.put(item.id(), item);
        String copy = id(), denied = id(), used = id(), reused = id();
        assertTrue(ledger.buy(copy, item, 2));
        assertFalse(ledger.buy(copy, item, 3));
        assertEquals(80, ledger.available());
        assertEquals(40, ledger.spent);
        ledger.items.clear();

        assertTrue(ledger.use(denied, copy, Quote.EMPTY, 4));
        assertEquals(Status.PENDING, ledger.purchases.get(denied).status());
        assertEquals(0, ledger.held);
        assertTrue(ledger.unavailableCopies(ledger.returnedUses()).contains(copy));
        ledger.decide(denied, false, 5);
        assertFalse(ledger.unavailableCopies(ledger.returnedUses()).contains(copy));
        assertFalse(ledger.use(denied, copy, Quote.EMPTY, 6));
        ledger.use(used, copy, Quote.EMPTY, 7);
        ledger.decide(used, true, 8);

        PointsLedger restored = PointsLedger.decode(ledger.encode(false), false, false);
        assertEquals(item, restored.boughtItem(copy));
        assertTrue(restored.unavailableCopies(restored.returnedUses()).contains(copy));
        assertTrue(restored.returnUse(used, 9));
        assertFalse(restored.returnUse(used, 10));
        assertFalse(restored.unavailableCopies(restored.returnedUses()).contains(copy));
        restored.use(reused, copy, Quote.EMPTY, 11);
        restored.decide(reused, true, 12);
        assertFalse(restored.returnUse(used, 13));
        assertTrue(restored.unavailableCopies(restored.returnedUses()).contains(copy));
        assertEquals(80, restored.available());
        assertEquals(40, restored.spent);
    }

    @Test
    public void directAppUseKeepsTheCopyReservedUntilItsExactReceiptSettles() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(90, "Welcome", 1);
        Item app = reward(40, Effect.APP_TIME);
        app = new Item(app.id(), app.title(), app.description(), app.price(), app.icon(), app.effect(),
                app.targets(), app.minutes(), false);
        ledger.items.put(app.id(), app);
        String copy = id(), failed = id(), success = id(), duplicate = id();
        Quote quote = new Quote("2026-12-02", "Europe/Berlin", "");
        assertTrue(ledger.buy(copy, app, 2));
        assertTrue(ledger.use(failed, copy, quote, 3));
        assertFalse(ledger.cancel(failed, 4));
        assertEquals(Status.APPLYING, ledger.purchases.get(failed).status());
        PointsLedger restored = PointsLedger.decode(ledger.encode(false), false, false);
        assertTrue(restored.use(duplicate, copy, quote, 5));
        assertEquals(Status.FAILED, restored.purchases.get(duplicate).status());
        assertEquals(quote, restored.purchases.get(failed).quote());
        restored.receipt(failed, false, "Target became unavailable", 6);
        assertFalse(restored.unavailableCopies(restored.returnedUses()).contains(copy));
        assertTrue(restored.use(success, copy, quote, 7));
        restored.receipt(success, true, "", 8);
        restored.receipt(success, true, "", 9);
        assertThrows(IllegalStateException.class, () -> restored.returnUse(success, 10));
        assertEquals(50, restored.available());
        assertEquals(40, restored.spent);
        assertEquals(1L, restored.entries.values().stream().filter(entry -> entry.inventory() != null
                && entry.inventory().kind() == PointsRepository.ActivityKind.USED).count());
    }

    @Test
    public void oldBalancesAndCompletedPurchasesMigrateWithoutInventingStock() throws Exception {
        PointsLedger ledger = new PointsLedger();
        ledger.adjust(100, "Welcome", 1);
        ledger.adjust(-5, "Correction", 2);
        Item item = reward(40, Effect.CUSTOM);
        ledger.items.put(item.id(), item);
        String legacy = id();
        ledger.request(legacy, item, Quote.EMPTY, 3);
        ledger.decide(legacy, true, 4);
        var stored = ledger.encode(false);
        stored.remove("spent");
        stored.getJSONArray("items").getJSONObject(0).remove("approvalRequired");
        PointsLedger migrated = PointsLedger.decode(stored, false, false);
        assertEquals(55, migrated.available());
        assertEquals(40, migrated.spent);
        assertTrue(migrated.items.get(item.id()).approvalRequired());
        assertEquals(null, migrated.boughtItem(legacy));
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
        ledger.adjust(500, "More", 100);
        for (int i = 0; i < 80; i++) assertTrue(ledger.buy(id(), item, 101 + i));
        int from = 12;
        var page = ledger.history(from, PointsLedger.MAX_HISTORY);
        var result = new org.json.JSONObject().put("ledger", ledger.encode(true))
                .put("historyFrom", from).put("historyPage", page).put("historyMore", true);
        PointsRepository.fitHistoryToFrame(result, ledger, from, page, true);
        assertTrue(result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                <= PointsPeer.MAX_FRAME_BYTES - 1024);
        assertEquals(from, result.getInt("historyFrom"));
        assertTrue(result.getJSONArray("historyPage").length() > 0);
    }

    private static String id() { return UUID.randomUUID().toString(); }

    private static Item reward(int price, Effect type) {
        return new Item(id(), "Example", "", price, "clock", type,
                type == Effect.CUSTOM ? List.of() : List.of("com.example.app"), type == Effect.CUSTOM ? 0 : 30);
    }
}
