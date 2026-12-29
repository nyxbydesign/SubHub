package com.subhub.app.points;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import com.subhub.app.R;
import com.subhub.app.notifications.NotificationPreferences;
import com.subhub.app.notifications.OptionalNotificationDispatch;
import com.subhub.app.notifications.OptionalNotificationPresentation;
import com.subhub.app.remote.RemoteStore.Peer;
import com.subhub.app.util.SubHubNavigation;

/** Posts local alerts after the authenticated Points record has been saved. */
final class PointsNotifications {
    private static final String CHANNEL = "points";
    private static final NotificationPreferences.Event EVENT = NotificationPreferences.Event.POINTS;

    private PointsNotifications() { }

    static void request(Context context, Peer peer, String requestId) {
        post(context, peer, NotificationPreferences.Role.DOM, requestId,
                R.string.points_notice_request, context.getString(R.string.points_notice_review));
    }

    static void balance(Context context, Peer peer, String entryId, long points) {
        if (points == 0 || points == Long.MIN_VALUE) return;
        int body = points > 0 ? R.plurals.points_notice_received : R.plurals.points_notice_deducted;
        long amount = Math.abs(points);
        post(context, peer, NotificationPreferences.Role.SUB, entryId, R.string.points_title,
                context.getResources().getQuantityString(body, amount == 1 ? 1 : 2, amount));
    }

    private static void post(Context context, Peer peer, NotificationPreferences.Role role, String eventId,
            int title, String body) {
        if (!NotificationPreferences.enabled(context, role, EVENT)
                || Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) return;
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null || !manager.areNotificationsEnabled()) return;
            manager.createNotificationChannel(new NotificationChannel(CHANNEL, context.getString(R.string.points_title),
                    NotificationManager.IMPORTANCE_DEFAULT));
            if (manager.getNotificationChannel(CHANNEL).getImportance() == NotificationManager.IMPORTANCE_NONE) return;
            String scope = peer.identity + ":" + peer.generation;
            Uri uri = new Uri.Builder().scheme("subhub").authority("points").appendPath(role.name())
                    .appendPath(scope).appendPath(eventId).build();
            Intent route = new Intent(context, PointsActivity.class).setData(uri)
                    .putExtra(SubHubNavigation.EXTRA_SECTION_HOME, true)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent action = PendingIntent.getActivity(context, 0, route,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            OptionalNotificationDispatch.post(context, role, EVENT,
                    "subhub.optional:" + NotificationPreferences.key(role, EVENT) + ":" + scope + ":" + eventId,
                    1, OptionalNotificationPresentation.present(context, new NotificationCompat.Builder(context, CHANNEL)
                            .setSmallIcon(R.drawable.ic_notification_subhub)
                            .setContentTitle(context.getString(title)).setContentText(body)
                            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                            .setOnlyAlertOnce(true).setContentIntent(action).setAutoCancel(true).build()));
        } catch (RuntimeException unavailable) {
            // Android can withdraw delivery while the Points transaction remains valid.
        }
    }
}
