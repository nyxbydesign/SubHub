package com.subhub.app.appmode;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Reevaluates existing session eligibility after the durable overlay's deadline. */
public final class SessionPauseExpiryReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent != null && SessionPauses.EXPIRY_ACTION.equals(intent.getAction()))
            SessionPauses.expiryAlarm(context);
    }
}
