package com.subhub.app.penance;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Dispatches a due saved-wallet settlement through the permanent-session authorization gate. */
public final class HardcoreAutoPayReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null
                || !HardcoreAutoPayManager.ACTION_AUTO_PAY.equals(intent.getAction())) return;
        PendingResult pending = goAsync();
        HardcoreAutoPayEngine.run(context, pending::finish);
    }
}
