package com.subhub.app.commitment;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.view.View;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.subhub.app.MainActivity;
import com.subhub.app.R;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ProtectionStopPolicy;
import com.subhub.app.settings.FeatureModuleManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class CommitmentContractTest {
    private Context context;

    @Before public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        CommitmentManager.emergencyRelease(context);
        new AppModeManager(context).setArmed(false);
        new FeatureModuleManager(context).save(true, true, true);
        ControllerPinManager.enterSubMode();
    }

    @After public void tearDown() {
        CommitmentManager.emergencyRelease(context);
        new AppModeManager(context).setArmed(false);
        ControllerPinManager.enterSubMode();
    }

    @Test public void homeShowsPermanentSessionStatusAndKeepsSubControlsReadOnlyDuringService() {
        assertTrue(new AppModeManager(context).startPermanentService());
        android.content.Intent home = new android.content.Intent(context, MainActivity.class)
                .setAction(android.content.Intent.ACTION_MAIN)
                .putExtra(MainActivity.EXTRA_SUPPRESS_PERMISSION_READINESS, true);
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(home)) {
            scenario.onActivity(activity -> {
                View root = activity.findViewById(android.R.id.content);
                android.widget.TextView status = root.findViewWithTag("overview_session_state");
                org.junit.Assert.assertNotNull(status);
                assertEquals(context.getString(R.string.overview_session_active), status.getText().toString());
                View elapsed = activity.findViewById(R.id.service_elapsed);
                assertTrue(elapsed.getContentDescription().toString()
                        .startsWith(context.getString(R.string.commitment_time_served, "")));
                assertEquals(View.GONE, activity.findViewById(R.id.button_protection).getVisibility());
                assertFalse(ProtectionStopPolicy.showNotificationStop(context));
                assertFalse(CommitmentManager.isActive(context));
            });
        }
    }

    @Test public void serviceAndHardcoreCopyUseTheCurrentModel() {
        String hardcore = context.getString(R.string.hardcore_title).toLowerCase();
        int[] serviceCopy = {
                R.string.role_end_session,
                R.string.help_rework_service_body,
                R.string.achievement_desc_paid_pause
        };
        assertFalse(hardcore.contains("consensual"));
        for (int resource : serviceCopy) {
            String copy = context.getString(resource).toLowerCase();
            assertFalse(copy.contains("timed protection"));
            assertFalse(copy.contains("timed mode"));
            assertFalse(copy.contains("pact"));
            assertFalse(copy.contains("hash"));
            assertFalse(copy.contains("salt"));
        }
    }
}
