package com.subhub.app.penance;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;

import androidx.core.app.NotificationCompat;

import com.subhub.app.R;

import java.util.concurrent.atomic.AtomicBoolean;

/** Fail-closed saved-wallet settlement engine with stable settlement idempotency. */
final class HardcoreAutoPayEngine {
    private static final String CHANNEL = "hardcore_wallet";
    private static final AtomicBoolean RUNNING = new AtomicBoolean();

    private HardcoreAutoPayEngine() {}

    static boolean isRunning() { return RUNNING.get(); }

    static void run(Context context, Runnable finished) {
        run(context, false, finished);
    }

    static void run(Context context, boolean manualCashout, Runnable finished) {
        Context app = context.getApplicationContext();
        try {
            PenanceManager.recoverUnsubmittedAutomaticCheckout(app);
        } catch (RuntimeException unavailable) {
            android.util.Log.w("HardcoreAutoPay", "Wallet checkout recovery unavailable");
            finished.run();
            return;
        }
        if (!RUNNING.compareAndSet(false, true)) {
            finished.run();
            return;
        }
        boolean delegated = false;
        try {
            delegated = start(app, manualCashout, finished);
        } catch (RuntimeException unavailable) {
            android.util.Log.w("HardcoreAutoPay", "Wallet authorization or dispatch unavailable");
        } finally {
            if (!delegated) done(finished);
        }
    }

    private static boolean start(Context app, boolean manualCashout, Runnable finished) {
        HardcoreAutoPayManager policy = new HardcoreAutoPayManager(app);
        HardcoreAutoPayManager.Authorization authorization = policy.authorization();
        if (authorization == null) return false;
        PenanceManager penance = new PenanceManager(app);
        PenanceManager.Settlement settlement = penance.beginPermanentAutomaticSettlement(
                System.currentTimeMillis(), manualCashout, authorization);
        if (settlement == null) {
            HardcoreAutoPayManager.schedule(app);
            return false;
        }
        boolean delegated = false;
        try {
            delegated = dispatch(app, policy, authorization, penance, settlement, finished);
            return delegated;
        } finally {
            if (!delegated) penance.releaseUnsubmittedAutomaticCheckout(settlement.getId(), authorization);
        }
    }

    private static boolean dispatch(Context app, HardcoreAutoPayManager policy,
            HardcoreAutoPayManager.Authorization authorization, PenanceManager penance,
            PenanceManager.Settlement settlement, Runnable finished) {
        PayPalCredentialStore store = new PayPalCredentialStore(app);
        PayPalCredentialStore.Credentials credentials = store.load();
        PayPalCredentialStore.VaultState vault = store.vaultState();
        if (!credentials.isComplete() || !vault.isReady()
                || !authorization.boundary.equals(HardcoreAutoPayManager.walletBoundary(credentials, vault))
                || !policy.stillAuthorized(authorization)) return false;
        java.util.List<PayPalOrdersClient.OrderItem> bill;
        try {
            bill = PayPalOrderDetails.from(app, settlement);
        } catch (RuntimeException invalidBill) {
            policy.pause(authorization, "The local settlement bill was invalid");
            notify(app, false, "Automatic Wallet payment paused");
            return false;
        }
        PayPalOrdersClient client = new PayPalOrdersClient(app);
        try {
            client.createStoredWalletPayment(credentials, settlement.getId(),
                    settlement.getAmountCents(), settlement.getCurrency(), vault.vaultId(), bill,
                    () -> policy.stillAuthorized(authorization)
                            && penance.ownsPermanentAutomaticCheckout(settlement.getId(), authorization),
                    () -> penance.markPermanentAutomaticSubmission(settlement.getId(), authorization,
                            () -> policy.ownsAuthorizationLocked(authorization)),
                    result -> {
                        try {
                            if (result.isSuccess()) {
                                if (penance.completeVerifiedSettlement(
                                        settlement.getId(), settlement.getAmountCents(), result.value())) {
                                    policy.markPaid(authorization);
                                    notify(app, true, "Wallet payment completed · "
                                            + WalletCurrency.format(settlement.getCurrency(),
                                                    settlement.getAmountCents()));
                                } else {
                                    policy.pause(authorization, "The local settlement no longer matched");
                                    notify(app, false, "Automatic Wallet payment paused");
                                }
                                HardcoreAutoPayManager.schedule(app);
                            } else if (result.errorKind() == PayPalOrdersClient.ErrorKind.AUTHORIZATION_CHANGED) {
                                // Cleanup below can reopen only an explicitly unsubmitted claim.
                            } else if (result.errorKind() == PayPalOrdersClient.ErrorKind.NETWORK
                                    || result.errorKind() == PayPalOrdersClient.ErrorKind.TRANSIENT) {
                                // The result may be ambiguous. Keep the same settlement and request ID.
                                HardcoreAutoPayManager.scheduleRetry(app, authorization);
                            } else {
                                if (result.errorKind() == PayPalOrdersClient.ErrorKind.VAULT_UNAVAILABLE
                                        || result.errorKind()
                                        == PayPalOrdersClient.ErrorKind.REAUTHORIZATION_REQUIRED) {
                                    store.markVaultUnavailable(credentials);
                                }
                                policy.pause(authorization, result.error());
                                notify(app, false, result.errorKind()
                                        == PayPalOrdersClient.ErrorKind.REAUTHORIZATION_REQUIRED
                                        ? "PayPal wallet approval is needed again"
                                        : "Automatic Wallet payment paused");
                            }
                        } finally {
                            try {
                                penance.releaseUnsubmittedAutomaticCheckout(settlement.getId(), authorization);
                            } finally {
                                try { client.close(); }
                                finally { done(finished); }
                            }
                        }
                    });
            return true;
        } catch (RuntimeException unavailable) {
            client.close();
            throw unavailable;
        }
    }

    private static void done(Runnable finished) {
        RUNNING.set(false);
        finished.run();
    }

    private static void notify(Context context, boolean success, String text) {
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        if (notifications == null) return;
        notifications.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Hardcore Wallet", NotificationManager.IMPORTANCE_DEFAULT));
        notifications.notify(9062, com.subhub.app.privacy.PrivacyNotifications.present(context, 9062, new NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification_subhub).setColor(context.getColor(R.color.accent))
                .setContentTitle(success ? "SubHub Wallet" : "SubHub Wallet needs attention")
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(android.app.PendingIntent.getActivity(context, 0,
                        new android.content.Intent(context, PenanceActivity.class)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build()));
    }
}
