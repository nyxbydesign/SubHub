package com.subhub.app.fullaccess;

import android.content.Context;
import android.content.SharedPreferences;

import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.HardcoreModeManager;

import java.security.SecureRandom;
import java.util.function.BooleanSupplier;

/** Receiver-owned consent. A pairing generation, rather than a profile name, identifies its recipient. */
public final class FullAccessGrant {
    private static final String NOTIFICATION_SIGNAL_SINCE = "notification_live_text_since_v3";
    private static final String SETTINGS = "subhub_full_access_grant";
    private static final String LAUNCH_BLOCK_RECEIPT = "launch_block_receipt_v2";
    private static final String DEVICE_STATUS_SINCE = "device_status_since";
    private static final Object LOCK = new Object();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static boolean clearing;
    private static boolean revokedInProcess;

    private FullAccessGrant() { }

    public static boolean eligible(Context context) {
        return localChoiceAllowed(context) && selectedDom(context) != null;
    }

    public static String pairedDom(Context context) {
        RemoteStore.Peer dom = selectedDom(context);
        return dom == null ? "" : dom.name;
    }

    public static String pairedDomKey(Context context) {
        RemoteStore.Peer dom = selectedDom(context);
        return dom == null ? "" : key(dom);
    }

    /** Called after the local Device Access confirmation, which now discloses snapshots. */
    public static boolean enable(Context context, String expectedDomKey) {
        if (!localChoiceAllowed(context) || expectedDomKey == null || expectedDomKey.isEmpty()) return false;
        RemoteStore.Peer dom = selectedDom(context);
        if (dom == null || !expectedDomKey.equals(key(dom))) return false;
        boolean saved;
        synchronized (LOCK) {
            if (clearing || !localChoiceAllowed(context)) return false;
            SharedPreferences preferences = preferences(context);
            if (!revokedInProcess && expectedDomKey.equals(preferences.getString("recipient", ""))
                    && preferences.getLong("epoch", -1) > 0) return true;
            long epoch;
            do { epoch = RANDOM.nextLong() & Long.MAX_VALUE; } while (epoch == 0);
            saved = preferences.edit().putString("recipient", expectedDomKey)
                    .putLong("epoch", epoch).putLong(DEVICE_STATUS_SINCE, System.currentTimeMillis())
                    .putLong(LAUNCH_BLOCK_RECEIPT, epoch)
                    .putLong(NOTIFICATION_SIGNAL_SINCE, System.currentTimeMillis()).commit();
            revokedInProcess = !saved;
        }
        if (saved) refreshPeerRuntime(context);
        return saved;
    }

    public static boolean isLocallyEnabled(Context context) { return epoch(context) >= 0; }

    // Display the local choice even if the pairing store is temporarily unavailable so the
    // person on this phone can still revoke it. This does not authorize any remote operation.
    static boolean hasLocalChoice(Context context) {
        synchronized (LOCK) {
            SharedPreferences state = preferences(context);
            return !clearing && !revokedInProcess && !state.getString("recipient", "").isEmpty()
                    && state.getLong("epoch", -1) > 0;
        }
    }

    public static long epoch(Context context) {
        RemoteStore.Peer dom = selectedDom(context);
        return dom == null ? -1 : epoch(context, dom.identity, dom.generation);
    }

    /** Used only with a peer obtained from the authenticated relationship store. */
    public static long epoch(Context context, String identity, String generation) {
        if (!DeviceRolePreferences.supportsSub(context) || !new HardcoreModeManager(context).isEnabled())
            return -1;
        synchronized (LOCK) {
            if (revokedInProcess || clearing) return -1;
            SharedPreferences state = preferences(context);
            return (identity + ":" + generation).equals(state.getString("recipient", ""))
                    ? state.getLong("epoch", -1) : -1;
        }
    }

    /** Legacy grants have no status receipt. Never backfill it or transfer it to a new relationship. */
    public static long deviceStatusSince(Context context, long expectedEpoch) {
        if (expectedEpoch <= 0 || epoch(context) != expectedEpoch) return 0;
        synchronized (LOCK) {
            SharedPreferences state = preferences(context);
            return !clearing && !revokedInProcess && state.getLong("epoch", -1) == expectedEpoch
                    ? state.getLong(DEVICE_STATUS_SINCE, 0) : 0;
        }
    }

    static boolean launchBlockNeedsRenewal(Context context, LaunchBlockLedger.Grant grant) {
        synchronized (LOCK) {
            SharedPreferences state = preferences(context);
            return currentLaunchGrant(context, grant, state)
                    && state.getLong(LAUNCH_BLOCK_RECEIPT, -1) != grant.epoch();
        }
    }

    // Caller holds LOCK. The receipt is written only through the updated local confirmation.
    private static boolean currentLaunchGrant(Context context, LaunchBlockLedger.Grant grant, SharedPreferences state) {
        return grant.epoch() > 0 && !clearing && !revokedInProcess && localChoiceAllowed(context)
                && (grant.identity() + ":" + grant.generation()).equals(state.getString("recipient", ""))
                && state.getLong("epoch", -1) == grant.epoch();
    }

    static boolean withLaunchBlockGrant(Context context, LaunchBlockLedger.Grant grant, BooleanSupplier action) {
        synchronized (LOCK) {
            SharedPreferences state = preferences(context);
            if (!currentLaunchGrant(context, grant, state)
                    || state.getLong(LAUNCH_BLOCK_RECEIPT, -1) != grant.epoch()) return false;
            return action.getAsBoolean();
        }
    }

    /** Live text requires the current local confirmation. A legacy public-preview receipt cannot authorize it. */
    public static long notificationSignalSince(Context context, String identity, String generation,
            long expectedEpoch) {
        if (!localChoiceAllowed(context) || !FullAccessDataSources.hasNotificationAccess(context)
                || !FullAccessNotificationListener.connectedForForwarding() || expectedEpoch <= 0) return 0;
        synchronized (LOCK) {
            SharedPreferences state = preferences(context);
            if (clearing || revokedInProcess || !localChoiceAllowed(context)
                    || !(identity + ":" + generation).equals(state.getString("recipient", ""))
                    || state.getLong("epoch", -1) != expectedEpoch) return 0;
            return state.getLong(NOTIFICATION_SIGNAL_SINCE, 0);
        }
    }

    public static boolean disable(Context context) {
        return clearIfSelected(context, null);
    }

    /** An obsolete relationship callback cannot clear a newly reviewed grant. */
    public static void relationshipEnded(Context context, String identity, String generation) {
        clearIfSelected(context, identity + ":" + generation);
    }

    private static boolean clearIfSelected(Context context, String expectedKey) {
        boolean saved;
        synchronized (LOCK) {
            SharedPreferences preferences = preferences(context);
            String recipient = preferences.getString("recipient", "");
            if (clearing) return false;
            if (recipient.isEmpty() || expectedKey != null && !expectedKey.equals(recipient)) return true;
            revokedInProcess = true;
            LaunchBlocks.clear();
            clearing = true;
            saved = preferences.edit().clear().commit();
            if (!saved) saved = context.deleteSharedPreferences(SETTINGS);
        }
        try {
            RemoteFeature.get(context).closeFullAccessShares();
            FullAccessDataSources.clear(context);
        } finally {
            synchronized (LOCK) { clearing = false; }
            refreshPeerRuntime(context);
        }
        return saved;
    }

    private static void refreshPeerRuntime(Context context) {
        try { RemoteFeature.get(context).changed(); }
        catch (RuntimeException unavailable) { /* The next paired sync reads current authority. */ }
    }

    private static boolean localChoiceAllowed(Context context) {
        return DeviceRolePreferences.supportsSub(context) && !DeviceRolePreferences.isDomWorkspace(context)
                && new HardcoreModeManager(context).isEnabled();
    }

    private static RemoteStore.Peer selectedDom(Context context) {
        try { return RemoteFeature.get(context).fullAccessSubPeer(); }
        catch (RuntimeException unavailable) { return null; }
    }

    private static String key(RemoteStore.Peer peer) { return peer.identity + ":" + peer.generation; }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE);
    }
}
