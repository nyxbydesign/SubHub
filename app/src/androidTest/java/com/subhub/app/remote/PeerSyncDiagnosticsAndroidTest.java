package com.subhub.app.remote;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.SystemClock;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.R;
import com.subhub.app.diagnostics.DiagnosticsActivity;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.tasks.TaskAction;
import com.subhub.app.tasks.TaskDefinition;
import com.subhub.app.tasks.TaskRuntime;

import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

public final class PeerSyncDiagnosticsAndroidTest {
    @Test public void showsTwoActualQueuesWithoutNamesPayloadsOrNetworkIdentifiers() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        RemoteStore store = RemoteFeature.get(context).store;
        Assume.assumeTrue("Use an owned, unpaired guest", store.peers(true).isEmpty());
        assertTrue("Open the synthetic Dom workspace", ControllerWorkspaceTestFixture.setPin(
                context, ControllerWorkspaceTestFixture.PIN));

        String ourIdentity = "aa".repeat(32);
        String firstIdentity = "bb".repeat(32);
        String secondIdentity = "cc".repeat(32);
        String firstName = "Alpha private fixture";
        String secondName = "Beta private fixture";
        String sensitiveValue = "fixture-payload-222138";
        PairingInvite first = PairingInvite.create(ourIdentity, "fixture-private-route", 1000);
        PairingInvite second = PairingInvite.create(ourIdentity, "fixture-private-route", 1000);
        TimedPairingFixture.activeDom(store, first, firstIdentity, firstName);
        TimedPairingFixture.activeDom(store, second, secondIdentity, secondName);
        try {
            store.publish(firstIdentity, first.id, RemoteProtocol.Stream.CONFIGURATION, "fixture-one",
                    new JSONObject().put("setting", sensitiveValue), false, 1);
            store.publish(secondIdentity, second.id, RemoteProtocol.Stream.CONFIGURATION, "fixture-two",
                    new JSONObject().put("setting", sensitiveValue), false, 1);
            store.publish(secondIdentity, second.id, RemoteProtocol.Stream.CONFIGURATION, "fixture-three",
                    new JSONObject().put("setting", sensitiveValue), false, 2);
            store.synced(firstIdentity, first.id, 1796289000000L);
            TaskDefinition task = new TaskDefinition("diagnostics-task", sensitiveValue, "",
                    LocalDateTime.of(2026, 12, 4, 12, 0), ZoneOffset.UTC, 60000, Set.of(), false, false, null);
            assertTrue(TaskRuntime.get(context).store.append(firstIdentity + "_" + first.id,
                    new TaskAction("diagnostics-create", task.id, TaskAction.Kind.CREATE, null,
                            1796289000000L, "", "", List.of(), task), true, false));

            try (ActivityScenario<DiagnosticsActivity> page = ActivityScenario.launch(DiagnosticsActivity.class)) {
                String text = awaitStatus(page, context.getString(R.string.diagnostics_sync_sub, 2));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_sub, 1)));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_sub, 2)));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_queue, 1, 0)));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_queue, 2, 0)));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_task_queue, "1")));
                assertFalse(text.contains(firstName));
                assertFalse(text.contains(secondName));
                assertFalse(text.contains(sensitiveValue));
                assertFalse(text.contains(firstIdentity));
                assertFalse(text.contains(secondIdentity));
                assertFalse(text.contains("fixture-private-route"));

                ControllerPinManager.enterSubMode();
                String sub = awaitStatus(page, context.getString(R.string.diagnostics_sync_empty));
                assertTrue(sub.contains(context.getString(R.string.diagnostics_sync_empty)));
                assertFalse(sub.contains(context.getString(R.string.diagnostics_sync_sub, 1)));
            }
        } finally {
            assertTrue(ControllerPinManager.verifyLocalDomWorkspace(context, ControllerWorkspaceTestFixture.PIN));
            store.revoke(firstIdentity, first.id);
            store.revoke(secondIdentity, second.id);
        }
    }

    private static String awaitStatus(ActivityScenario<DiagnosticsActivity> page, String expected) {
        AtomicReference<String> observed = new AtomicReference<>("");
        long deadline = SystemClock.uptimeMillis() + 10_000;
        do {
            page.onActivity(activity -> {
                TextView status = activity.findViewById(R.id.peer_sync_status);
                observed.set(status.getText().toString());
            });
            if (observed.get().contains(expected)) break;
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        return observed.get();
    }
}
