package com.subhub.app.remote;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import com.subhub.app.R;

import java.io.IOException;
import org.json.JSONObject;

/** Dedicated, short-lived, content-free notification signal. Never goes through the sync log. */
final class PairedNotificationSignal {
    static final String OFFER = "notification_signal_v2_offer";
    static final String READY = "notification_signal_v2_ready";
    static final String SIGNAL = "notification_signal_v2_signal";
    static final String RECEIVED = "notification_signal_v2_received";
    static final long TTL_MS = 60_000;
    private static final String CHANNEL = "paired_notification_signal";
    private static final int ALERT_ID = 1;

    private PairedNotificationSignal() {}

    static JSONObject frame(String type, String generation) throws Exception {
        return new JSONObject().put("type", type).put("version", RemoteProtocol.VERSION)
                .put("generation", RemoteProtocol.identifier(generation));
    }

    static void require(JSONObject frame, String type, String generation) throws Exception {
        RemoteProtocol.requireVersion(frame);
        if (frame.length() != 3 || !type.equals(frame.getString("type"))
                || !generation.equals(RemoteProtocol.identifier(frame.getString("generation"))))
            throw new IOException("Unexpected notification signal");
    }

    static JSONObject signal(String generation, NotificationPreviewInbox.Envelope preview) throws Exception {
        JSONObject frame = frame(SIGNAL, generation);
        if (preview != null) frame.put("id", preview.id()).put("cipher", preview.cipher());
        return frame;
    }

    static NotificationPreviewInbox.Envelope readSignal(JSONObject frame, String generation) throws Exception {
        if (frame.length() == 3) {
            require(frame, SIGNAL, generation);
            return null;
        }
        RemoteProtocol.requireVersion(frame);
        if (frame.length() != 5 || !SIGNAL.equals(frame.getString("type"))
                || !generation.equals(RemoteProtocol.identifier(frame.getString("generation"))))
            throw new IOException("Unexpected notification envelope");
        return new NotificationPreviewInbox.Envelope(frame.getString("id"), frame.getString("cipher"));
    }

    static boolean canDisplay(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel selected = manager == null ? null : manager.getNotificationChannel(CHANNEL);
        return manager != null && manager.areNotificationsEnabled()
                && (selected == null || selected.getImportance() != NotificationManager.IMPORTANCE_NONE)
                && (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED);
    }

    static boolean display(Context context, String identity, String generation) {
        if (!canDisplay(context)) return false;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                context.getString(R.string.paired_notification_signal_channel), NotificationManager.IMPORTANCE_LOW);
        channel.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
        var builder = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(context.getString(R.string.paired_notification_signal_title))
                .setContentText(context.getString(R.string.paired_notification_signal_text))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setShowWhen(false).setOnlyAlertOnce(true).setLocalOnly(true).setAutoCancel(true)
                .setTimeoutAfter(TTL_MS);
        var open = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (open != null) builder.setContentIntent(PendingIntent.getActivity(context, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        try {
            manager.notify(tag(identity, generation), ALERT_ID, builder.build());
            return true;
        } catch (SecurityException unavailable) {
            // Posting permission can change after the initial check.
            return false;
        }
    }

    static void clear(Context context, String identity, String generation) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) manager.cancel(tag(identity, generation), ALERT_ID);
        } catch (RuntimeException unavailable) {
            // The generic alert still expires automatically.
        }
    }

    private static String tag(String identity, String generation) {
        return CHANNEL + ":" + identity + ":" + generation;
    }

    static boolean fresh(long start, long posted, long now) {
        return start > 0 && posted >= start && posted <= now && now - posted < TTL_MS;
    }
}
