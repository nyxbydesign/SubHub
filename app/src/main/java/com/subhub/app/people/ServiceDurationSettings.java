package com.subhub.app.people;

import android.content.Context;
import android.content.SharedPreferences;
import com.subhub.app.R;
import com.subhub.app.commitment.CommitmentManager;
import com.subhub.app.commitment.ServiceDurationView;

/** Reads the existing duration selection without instantiating editable controls. */
public final class ServiceDurationSettings {
    private ServiceDurationSettings() {}

    public static String label(Context context, boolean subjectView) {
        SharedPreferences prefs = context.getSharedPreferences("subhub_service_duration_ui", Context.MODE_PRIVATE);
        // Preserve the visibility of an existing configuration without restoring the clock censor.
        if (subjectView && prefs.getBoolean("hidden", false)) return context.getString(R.string.role_unknown_data);
        return label(context,
                prefs.getLong("duration", ServiceDurationView.PERMANENT), prefs.getLong("minimum", 3_600_000L),
                prefs.getLong("maximum", 86_400_000L));
    }

    static String label(Context context, long duration, long minimum, long maximum) {
        if (duration == ServiceDurationView.PERMANENT) return context.getString(R.string.role_permanent_duration);
        if (duration == ServiceDurationView.RANDOM) return context.getString(R.string.role_random_duration,
                CommitmentManager.formatDuration(minimum), CommitmentManager.formatDuration(maximum));
        return CommitmentManager.formatDuration(Math.max(0L, duration));
    }
}
