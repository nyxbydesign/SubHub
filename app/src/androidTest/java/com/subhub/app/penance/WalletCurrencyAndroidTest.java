package com.subhub.app.penance;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.allOf;
import static org.junit.Assert.*;

import android.content.Context;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.subhub.app.R;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.databinding.ViewWalletConnectionBinding;
import com.subhub.app.help.HelpActivity;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.settings.SharedPreferenceTestRestore;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Disposable emulator only. No credentials or network requests. */
@RunWith(AndroidJUnit4.class)
public final class WalletCurrencyAndroidTest {
    private Context context;
    private PenanceManager manager;

    @Before public void setup() {
        context = ApplicationProvider.getApplicationContext();
        context.getSharedPreferences(PenanceManager.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit();
        manager = new PenanceManager(context);
        new PayPalCredentialStore(context).clear();
        new HardcoreAutoPayManager(context).disable();
        new FeatureModuleManager(context).save(true, true, true);
        new AppModeManager(context).setArmed(true);
        manager.configure(true, 100, 500, 2000, 0);
    }

    @After public void cleanup() {
        manager.forgiveAllUnpaid();
        new AppModeManager(context).setArmed(false);
        com.subhub.app.security.ControllerPinManager.enterSubMode();
        new PayPalCredentialStore(context).clear();
        context.getSharedPreferences(PenanceManager.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit();
    }

    @Test public void unpaidMercyCheckoutAndOrderBlockSwitching() {
        long now = System.currentTimeMillis();
        manager.configure(true, 100, 500, 2000, 10);
        assertEquals(100, manager.recordStrikes(1, now));
        assertFalse(manager.changeCurrency("USD"));
        assertFalse(manager.changeCurrency("USD"));
        PenanceManager.Settlement checkout = manager.beginSettlement(now + 600001);
        assertNotNull(checkout);
        assertEquals("EUR", checkout.getCurrency());
        manager.bindOrder(checkout.getId(), "fixture-order", "");
        assertFalse(manager.changeCurrency("USD"));
        assertEquals("EUR", manager.getCurrency());
        assertTrue(manager.completeSettlement(checkout.getId(), 100));
        assertTrue(manager.changeCurrency("USD"));
        assertEquals("USD", new PenanceManager(context).getCurrency());
        assertFalse(new HardcoreAutoPayManager(context).isConfigured());
    }

    @Test public void historyCapsAndPaidTotalsStayInTheirOwnCurrency() {
        long now = System.currentTimeMillis();
        assertEquals(500, manager.recordStrikes(5, now));
        PenanceManager.Settlement eur = manager.beginSettlement(now);
        assertTrue(manager.completeSettlement(eur.getId(), 500));
        assertEquals(500, manager.getTotalPaidCents());
        assertTrue(manager.changeCurrency("USD"));
        assertEquals(0, manager.getTotalPaidCents());
        assertEquals(500, manager.getDailyRemainingCents(now));
        assertEquals(100, manager.recordStrikes(1, now + 1));
        PenanceManager.Settlement usd = manager.beginSettlement(now + 1);
        assertEquals("USD", usd.getCurrency());
        assertTrue(manager.completeSettlement(usd.getId(), 100));
        assertEquals(100, manager.getTotalPaidCents());
        assertEquals(500, manager.getTotalPaidCents("EUR"));
        assertEquals(100, manager.getTotalPaidCents("USD"));
        assertEquals(100, manager.snapshot(now + 2).getPaidCents());
        assertEquals(2, manager.snapshot(now + 2).getEvents().size());
        assertTrue(manager.changeCurrency("EUR"));
        assertEquals(500, manager.getTotalPaidCents());
        assertEquals(0, manager.getDailyRemainingCents(now + 2));
        assertEquals("USD", manager.snapshot(now + 2).getEvents().get(0).getCurrency());
    }

    @Test public void legacySevenAndEightFieldRowsMigrateAsEur() {
        context.getSharedPreferences(PenanceManager.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString("events_v1", "a,1,1,100,1,PAID,old;b,2,2,250,1,PAID,new,NEW_DETECTION")
                .commit();
        assertEquals(350, manager.getTotalPaidCents());
        assertTrue(manager.changeCurrency("USD"));
        assertEquals(0, manager.getTotalPaidCents());
        for (PenanceEvent event : manager.snapshot(3).getEvents()) {
            assertEquals("EUR", event.getCurrency());
        }
    }

    @Test public void snapshotReusesUnchangedRowsAndReadsCurrentClockAndLedger() {
        long deadline = System.currentTimeMillis();
        var values = context.getSharedPreferences(PenanceManager.PREFS_NAME, Context.MODE_PRIVATE);
        assertTrue(values.edit().putString("events_v1", "older,1,1,25,1,PAID,old;malformed;"
                + "first,2," + deadline + ",100,1,OPEN,,NEW_DETECTION;"
                + "second,2,2,200,1,PAID,paid,NEW_DETECTION,USD").commit());

        PenanceSnapshot before = manager.snapshot(deadline - 1);
        assertEquals(100, before.getMercyCents());
        assertEquals(0, before.getDueCents());
        assertEquals(25, before.getPaidCents());
        assertEquals(3, before.getEvents().size());
        assertEquals("first", before.getEvents().get(0).getId());
        assertEquals("second", before.getEvents().get(1).getId());
        assertEquals("older", before.getEvents().get(2).getId());
        assertThrows(UnsupportedOperationException.class, before.getEvents()::clear);

        PenanceSnapshot due = manager.snapshot(deadline);
        assertSame(before.getEvents().get(0), due.getEvents().get(0));
        assertEquals(0, due.getMercyCents());
        assertEquals(100, due.getDueCents());

        PenanceManager writer = new PenanceManager(context);
        assertTrue(writer.forgiveLatestInMercy(deadline - 1));
        PenanceSnapshot changed = manager.snapshot(deadline);
        assertEquals(PenanceEvent.Status.FORGIVEN, changed.getEvents().get(0).getStatus());
        assertEquals(PenanceEvent.Status.OPEN, before.getEvents().get(0).getStatus());
        assertEquals(0, changed.getDueCents());

        assertTrue(writer.changeCurrency("USD"));
        PenanceSnapshot newCurrency = manager.snapshot(deadline);
        assertSame(changed.getEvents().get(0), newCurrency.getEvents().get(0));
        assertEquals(200, newCurrency.getPaidCents());
        assertEquals(25, changed.getPaidCents());
    }

    @Test public void unchangedPayPalLabelsAreNotRewrittenOnResume() {
        try (ActivityScenario<HelpActivity> host = ActivityScenario.launch(HelpActivity.class)) {
            host.onActivity(activity -> {
                var binding = ViewWalletConnectionBinding.inflate(LayoutInflater.from(activity));
                var summary = new TextView(activity);
                var preferences = context.getSharedPreferences("subhub_hardcore_auto_pay", Context.MODE_PRIVATE);
                var original = preferences.getAll();
                try {
                    // This fixture observes paused UI state without authorizing any payment.
                    assertTrue(preferences.edit().remove("enabled")
                            .putString("permanent_session_status_v1", "PAUSED")
                            .putString("permanent_session_error_v1", "Fixture pause").commit());
                    try (var connection = new WalletConnectionController(activity, binding, summary,
                            (message, duration) -> fail("Refreshing Wallet labels must not show feedback"))) {
                        TextView[] labels = {summary, binding.paypalSandboxStatus, binding.paypalVaultStatus,
                                binding.buttonLinkPaypalWallet, binding.walletCurrencyStatus, binding.paypalAutoPayStatus};
                        int[] writes = new int[labels.length];
                        for (int i = 0; i < labels.length; i++) {
                            int index = i;
                            labels[i].addTextChangedListener(new TextWatcher() {
                                @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
                                @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                                    writes[index]++;
                                }
                                @Override public void afterTextChanged(Editable text) {}
                            });
                        }

                        connection.refresh();
                        connection.onResume();
                        assertArrayEquals(new int[6], writes);

                        assertTrue(preferences.edit()
                                .putString("permanent_session_error_v1", "Changed fixture pause").commit());
                        connection.refresh();
                        connection.onResume();
                        assertArrayEquals(new int[]{0, 0, 0, 0, 0, 1}, writes);
                        assertEquals(activity.getString(R.string.paypal_auto_pay_paused_status, "Changed fixture pause"),
                                binding.paypalAutoPayStatus.getText().toString());
                    }
                } finally {
                    SharedPreferenceTestRestore.restore(preferences, original);
                }
            });
        }
    }

    @Test public void primarySelectionRequiresOneSupportedBooleanPrimary() throws Exception {
        assertEquals("EUR", PayPalOrdersClient.primaryCurrency(new JSONObject(
                "{\"balances\":[{\"currency\":\"EUR\",\"primary\":true}]}")));
        assertEquals("USD", PayPalOrdersClient.primaryCurrency(new JSONObject(
                "{\"balances\":[{\"currency\":\"EUR\",\"primary\":false},{\"currency\":\"USD\",\"primary\":true}]}")));
        for (String json : new String[] {"{}", "{\"balances\":[]}",
                "{\"balances\":[{\"currency\":\"GBP\",\"primary\":true}]}",
                "{\"balances\":[{\"currency\":\"EUR\",\"primary\":\"true\"}]}",
                "{\"balances\":[{\"currency\":\"EUR\",\"primary\":true},{\"currency\":\"USD\",\"primary\":true}]}"}) {
            assertEquals("", PayPalOrdersClient.primaryCurrency(new JSONObject(json)));
        }
    }

    @Test public void credentialCurrencyMetadataIsEncryptedBoundaryBoundAndNotImported() {
        PayPalCredentialStore store = new PayPalCredentialStore(context);
        assertTrue(store.save(PayPalEnvironment.SANDBOX, "currency-fixture", "not-a-real-secret"));
        assertTrue(store.markCredentialsVerified());
        assertTrue(store.recordPrimaryCurrency(store.load(), "USD"));
        assertEquals("USD", new PayPalCredentialStore(context).primaryCurrency());
        assertNotEquals("USD", context.getSharedPreferences(PayPalCredentialStore.PREFS_NAME,
                Context.MODE_PRIVATE).getString("primary_currency", ""));
        assertTrue(store.saveImported(PayPalEnvironment.SANDBOX, "currency-fixture", "not-a-real-secret"));
        assertEquals("", store.primaryCurrency());
        assertTrue(store.markCredentialsVerified());
        assertTrue(store.recordPrimaryCurrency(store.load(), "EUR"));
        store.selectEnvironment(PayPalEnvironment.LIVE);
        assertEquals("", store.primaryCurrency());
    }

    @Test public void itemAmountsAndCaptureVerificationUseTheSettlementCurrency() throws Exception {
        JSONObject unit = new JSONObject();
        JSONObject amount = new JSONObject().put("currency_code", "USD").put("value", "1.25");
        PayPalOrdersClient.addOrderItems(unit, amount, 125, "USD", java.util.Collections.singletonList(
                new PayPalOrdersClient.OrderItem("fixture", "fixture", 125)));
        assertEquals("USD", unit.getJSONArray("items").getJSONObject(0)
                .getJSONObject("unit_amount").getString("currency_code"));
        assertEquals("USD", amount.getJSONObject("breakdown").getJSONObject("item_total")
                .getString("currency_code"));
        JSONObject response = new JSONObject("{\"status\":\"COMPLETED\",\"purchase_units\":["
                + "{\"custom_id\":\"fixture\",\"payments\":{\"captures\":[{\"id\":\"capture\","
                + "\"status\":\"COMPLETED\",\"amount\":{\"currency_code\":\"USD\",\"value\":\"1.25\"}}]}}]}");
        assertNotNull(PayPalOrdersClient.parseCapture(response, "fixture", 125, "USD"));
        try {
            PayPalOrdersClient.parseCapture(response, "fixture", 125, "EUR");
            fail("Currency mismatch accepted");
        } catch (IllegalStateException expected) { }
        try {
            PayPalOrdersClient.parseCapture(response, "fixture", 126, "USD");
            fail("Amount mismatch accepted");
        } catch (IllegalStateException expected) { }
    }

    @Test public void statsValuesDoNotRelabelLegacyEurOrMixCurrentUsd() {
        com.subhub.app.stats.StatsRepository stats = new com.subhub.app.stats.StatsRepository(context);
        stats.endSession();
        long previousEur = stats.tributeCents("EUR", false);
        long previousUsd = stats.tributeCents("USD", false);
        stats.startSession();
        stats.recordTributeEvent(200, false, "EUR");
        stats.recordTributeEvent(300, false, "USD");
        assertEquals(previousEur + 200, stats.tributeCents("EUR", false));
        assertEquals(previousUsd + 300, stats.tributeCents("USD", false));
        assertEquals(200, stats.tributeCents("EUR", true));
        assertEquals(300, stats.tributeCents("USD", true));
        stats.endSession();
        assertEquals(0, stats.tributeCents("USD", true));
        stats.startSession();
        assertEquals(0, stats.tributeCents("USD", true));
        stats.endSession();
    }

    @Test public void currencySelectorIsControllerGatedAndPersistsConfirmedChoice() {
        new PayPalCredentialStore(context).clear();
        ControllerWorkspaceTestFixture.selectDom();
        try (androidx.test.core.app.ActivityScenario<com.subhub.app.penance.PenanceActivity> scenario =
                androidx.test.core.app.ActivityScenario.launch(com.subhub.app.penance.PenanceActivity.class)) {
            scenario.onActivity(activity -> {
                        activity.findViewById(android.R.id.content)
                                .findViewWithTag("wallet:paypal")
                                .performClick();
                        assertTrue(activity.findViewById(com.subhub.app.R.id.wallet_currency_usd).isEnabled());
                ((android.widget.RadioButton) activity.findViewById(com.subhub.app.R.id.wallet_currency_usd))
                        .performClick();
            });
            androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withId(android.R.id.button1))
                    .perform(androidx.test.espresso.action.ViewActions.click());
            assertEquals("USD", manager.getCurrency());
            androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers
                    .withId(com.subhub.app.R.id.wallet_currency))
                    .perform(androidx.test.espresso.action.ViewActions.scrollTo());
            androidx.test.uiautomator.UiDevice device = androidx.test.uiautomator.UiDevice.getInstance(
                    androidx.test.platform.app.InstrumentationRegistry.getInstrumentation());
            device.waitForIdle();
            androidx.test.uiautomator.UiObject2 message = device.findObject(
                    androidx.test.uiautomator.By.res(context.getPackageName(), "snackbar_text"));
            androidx.test.uiautomator.UiObject2 navigation = device.findObject(
                    androidx.test.uiautomator.By.res(context.getPackageName(), "bottom_navigation"));
            assertNotNull("Currency feedback belongs to the Wallet window", message);
            assertNotNull(navigation);
            assertEquals(context.getString(com.subhub.app.R.string.wallet_currency_changed), message.getText());
            assertTrue("Currency feedback must stay above navigation",
                    message.getVisibleBounds().bottom <= navigation.getVisibleBounds().top);
            assertTrue(device.takeScreenshot(new java.io.File(context.getExternalFilesDir(null),
                    "wallet-currency-preview.png")));
        }
        com.subhub.app.security.ControllerPinManager.enterSubMode();
        try (androidx.test.core.app.ActivityScenario<com.subhub.app.penance.PenanceActivity> scenario =
                androidx.test.core.app.ActivityScenario.launch(com.subhub.app.penance.PenanceActivity.class)) {
            scenario.onActivity(activity -> {
                assertFalse(activity.findViewById(com.subhub.app.R.id.wallet_currency_eur).isEnabled());
                assertFalse(activity.findViewById(com.subhub.app.R.id.button_refresh_wallet_currency).isEnabled());
            });
        }
    }

    @Test public void walletOverviewShowsActualCurrencyInBothModes() {
        assertTrue(manager.changeCurrency("USD"));
        assertEquals(0, manager.snapshot(System.currentTimeMillis()).getDueCents());
        for (boolean dom : new boolean[] {true, false}) {
            if (dom) ControllerWorkspaceTestFixture.selectDom();
            else ControllerPinManager.enterSubMode();
            try (ActivityScenario<PenanceActivity> scenario = ActivityScenario.launch(PenanceActivity.class)) {
                scenario.onActivity(activity -> assertEquals(dom, ControllerPinManager.isDomModeActive()));
                onView(withId(R.id.due_amount)).check(matches(allOf(isDisplayed(), withText("$0.00"))));
            }
        }
    }
}
