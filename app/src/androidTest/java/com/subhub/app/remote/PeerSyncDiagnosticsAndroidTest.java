package com.subhub.app.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.View;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.R;
import com.subhub.app.diagnostics.DiagnosticsActivity;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.ControllerWorkspaceTestFixture;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.tasks.TaskAction;
import com.subhub.app.tasks.TaskAttachment;
import com.subhub.app.tasks.TaskDefinition;
import com.subhub.app.tasks.TaskPeer;
import com.subhub.app.tasks.TaskRuntime;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.DateFormat;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class PeerSyncDiagnosticsAndroidTest {
    @Test public void showsTwoActualQueuesWithoutNamesPayloadsOrNetworkIdentifiers() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        RemoteStore store = RemoteFeature.get(context).store;
        Assume.assumeTrue("Use an owned, unpaired guest", store.peers(false).isEmpty());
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
        long completedAt = 1796289000000L;
        TimedPairingFixture.activeDom(store, first, firstIdentity, firstName);
        TimedPairingFixture.activeDom(store, second, secondIdentity, secondName);
        try {
            store.publish(firstIdentity, first.id, RemoteProtocol.Stream.CONFIGURATION, "fixture-one",
                    new JSONObject().put("setting", sensitiveValue), false, 1);
            store.publish(secondIdentity, second.id, RemoteProtocol.Stream.CONFIGURATION, "fixture-two",
                    new JSONObject().put("setting", sensitiveValue), false, 1);
            store.publish(secondIdentity, second.id, RemoteProtocol.Stream.CONFIGURATION, "fixture-three",
                    new JSONObject().put("setting", sensitiveValue), false, 2);
            store.putMetadata(firstIdentity, first.id, RemoteSession.MEDIA_LANE_VERSION, "1");
            store.synced(firstIdentity, first.id, completedAt);
            TaskDefinition task = new TaskDefinition("diagnostics-task", sensitiveValue, "",
                    LocalDateTime.of(2026, 12, 4, 12, 0), ZoneOffset.UTC, 60000, Set.of(), false, false, null);
            assertTrue(TaskRuntime.get(context).store.append(firstIdentity + "_" + first.id,
                    new TaskAction("diagnostics-create", task.id, TaskAction.Kind.CREATE, null,
                            1796289000000L, "", "", List.of(), task), true, false));

            try (ActivityScenario<DiagnosticsActivity> page = ActivityScenario.launch(DiagnosticsActivity.class)) {
                String text = awaitStatus(page, context.getString(R.string.diagnostics_sync_sub, 2));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_sub, 1)));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_sub, 2)));
                assertTrue(text.contains("\n\n" + context.getString(R.string.diagnostics_sync_lane_updates) + "\n"));
                assertTrue(text.contains("\n\n" + context.getString(R.string.diagnostics_sync_lane_history) + "\n"));
                assertTrue(text.contains("\n\n" + context.getString(R.string.diagnostics_sync_lane_media) + "\n"));
                assertTrue(text.contains("\n\n" + context.getString(R.string.diagnostics_sync_lane_combined) + "\n"));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_settings_rows, 1)));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_settings_rows, 2)));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_history_rows, 0)));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_task_queue, "1")));
                String completed = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                        .format(new Date(completedAt));
                assertTrue(text.contains(context.getString(R.string.diagnostics_sync_completed, completed)));
                assertFalse(text.contains(firstName));
                assertFalse(text.contains(secondName));
                assertFalse(text.contains(sensitiveValue));
                assertFalse(text.contains(firstIdentity));
                assertFalse(text.contains(secondIdentity));
                assertFalse(text.contains("fixture-private-route"));

                page.onActivity(activity -> {
                    int resolution = new SettingsRepository(activity).loadDetectorConfig().getInferenceResolution();
                    TextView configuration = activity.findViewById(R.id.configuration_status);
                    assertTrue(configuration.getText().toString().contains("Input: " + resolution + " \u00D7 " + resolution));
                    assertQueueTextWrapsAtNarrowWidth(activity.findViewById(R.id.peer_sync_status));
                });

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

    @Test public void showsIncomingTaskMediaUntilCompleteWithNoTaskActionsQueued() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        RemoteStore store = RemoteFeature.get(context).store;
        Assume.assumeTrue("Use an owned, unpaired guest", store.peers(false).isEmpty());
        Assume.assumeTrue("Use a Sub-capable guest with Tasks enabled",
                DeviceRolePreferences.supportsSub(context) && SubFeaturePolicy.allowed(context, "tasks"));
        boolean restoreDom = ControllerPinManager.isLocalDomWorkspaceUnlocked();
        ControllerPinManager.enterSubMode();
        String identity = "dd".repeat(32);
        String privatePeerName = "Private media fixture Dom";
        String privateTaskTitle = "Private media fixture task";
        long now = System.currentTimeMillis();
        PairingInvite invite = PairingInvite.create(identity, "fixture-private-media-route", now);
        TimedPairingFixture.activeSub(store, invite, "ee".repeat(32), privatePeerName);
        try (ActivityScenario<DiagnosticsActivity> page = ActivityScenario.launch(DiagnosticsActivity.class)) {
            RemoteStore.Peer peer = store.peer(identity, invite.id);
            String scope = identity + "_" + invite.id;
            String unknown = mediaQueue(context, context.getString(R.string.diagnostics_sync_queue_unknown));
            assertTrue(awaitStatus(page, unknown).contains(unknown));

            byte[] image = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7",
                    android.util.Base64.DEFAULT);
            String hash = RemoteProtocol.sha256(image);
            TaskAttachment attachment = new TaskAttachment(hash, "image/gif", image.length);
            LocalDateTime start = LocalDateTime.ofEpochSecond(now / 1_000L, 0, ZoneOffset.UTC)
                    .plusHours(1).withSecond(0);
            TaskDefinition task = new TaskDefinition("diagnostics-media-task", privateTaskTitle, "",
                    start, ZoneOffset.UTC, 60_000, Set.of(), false, false, attachment);
            TaskAction create = new TaskAction("diagnostics-create-media", task.id, TaskAction.Kind.CREATE, null,
                    now, "", "", List.of(), task);
            ByteArrayOutputStream metadata = taskScript(peer);
            RemoteProtocol.write(metadata, taskFrame(peer, "tasks_actions").put("actions", new JSONArray()
                    .put(new JSONObject().put("seq", 1).put("action", create.json()))));
            JSONObject actionReceipt = exchangeTasks(context, peer, PeerSyncLane.INTERACTIVE, metadata);
            assertEquals(1, actionReceipt.getLong("received"));
            assertFalse(TaskRuntime.get(context).assets(scope).isComplete(hash));

            String queued = mediaQueue(context, "1");
            String text = awaitStatus(page, queued);
            assertTrue(text.contains(queued));
            assertTrue(text.contains(context.getString(R.string.diagnostics_sync_dom, 1)));
            assertTrue(text.contains(context.getString(R.string.diagnostics_sync_task_queue, "0")));
            assertFalse(text.contains(privatePeerName));
            assertFalse(text.contains(privateTaskTitle));
            assertFalse(text.contains(hash));
            assertFalse(text.contains(identity));

            int partial = image.length / 2;
            assertEquals(0, receiveTaskMedia(context, peer, hash, image, 0, partial));
            assertEquals(partial, TaskRuntime.get(context).assets(scope).offset(hash));
            assertEquals(1, RemoteFeature.syncDiagnosticsSnapshot(RemoteProtocol.Role.SUB)
                    .get(0).pendingTaskMedia());
            assertTrue(awaitStatus(page, queued).contains(queued));

            assertEquals(partial, receiveTaskMedia(context, peer, hash, image, partial, image.length));
            assertTrue(TaskRuntime.get(context).assets(scope).isComplete(hash));
            String empty = mediaQueue(context, "0");
            assertTrue(awaitStatus(page, empty).contains(empty));
        } finally {
            try {
                withdrawTaskFixture(store, store.peer(identity, invite.id));
            } finally {
                if (restoreDom) assertTrue(ControllerPinManager.verifyLocalDomWorkspace(context, ControllerWorkspaceTestFixture.PIN));
            }
        }
    }

    private static void withdrawTaskFixture(RemoteStore store, RemoteStore.Peer peer) throws Exception {
        // The synthetic Dom withdraws its own pairing. The Sub never needs an unlocked keyholder.
        try (PeerTransport.Connection authenticated = new PeerTransport.Connection() {
            @Override public String authenticatedPeerIdentity() { return peer.identity; }
            @Override public InputStream input() { throw new AssertionError("No fixture network reads"); }
            @Override public OutputStream output() { throw new AssertionError("No fixture network writes"); }
            @Override public void setReadTimeoutMillis(long timeoutMillis) { throw new AssertionError("No fixture network deadlines"); }
            @Override public boolean isDirect() { return true; }
            @Override public void close() { }
        }) {
            store.revokeAuthenticatedPeer(authenticated, peer);
        }
        assertEquals(RemoteStore.State.REVOKED, store.peer(peer.identity, peer.generation).state);
        store.putMetadata(peer.identity, peer.generation, "revocation_delivered", "true");
    }

    private static String mediaQueue(Context context, String count) {
        return context.getString(R.string.diagnostics_sync_task_media_queue, count);
    }

    private static void assertQueueTextWrapsAtNarrowWidth(TextView displayed) {
        TextView narrow = new TextView(displayed.getContext());
        narrow.setText(displayed.getText());
        narrow.setTypeface(displayed.getTypeface());
        narrow.setTextSize(TypedValue.COMPLEX_UNIT_PX, displayed.getTextSize() * 1.3f);
        int width = Math.round(260 * narrow.getResources().getDisplayMetrics().density);
        narrow.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        android.text.Layout layout = narrow.getLayout();
        assertNotNull(layout);
        for (int line = 0; line < layout.getLineCount(); line++) {
            assertEquals(0, layout.getEllipsisCount(line));
            assertTrue(layout.getLineRight(line) - layout.getLineLeft(line) <= layout.getWidth() + 1);
        }
    }

    private static JSONObject taskFrame(RemoteStore.Peer peer, String type) throws JSONException {
        return new JSONObject().put("version", RemoteProtocol.VERSION).put("tasksVersion", 1)
                .put("generation", peer.generation).put("type", type);
    }

    private static ByteArrayOutputStream taskScript(RemoteStore.Peer peer) throws Exception {
        ByteArrayOutputStream script = new ByteArrayOutputStream();
        RemoteProtocol.write(script, taskFrame(peer, "tasks_status").put("allowed", true).put("received", 0));
        return script;
    }

    private static long receiveTaskMedia(Context context, RemoteStore.Peer peer, String hash,
            byte[] image, int start, int end) throws Exception {
        ByteArrayOutputStream script = taskScript(peer);
        RemoteProtocol.writeMediaHeader(script, taskFrame(peer, "tasks_chunk").put("hash", hash)
                .put("offset", start).put("bytes", end - start));
        script.write(image, start, end - start);
        RemoteProtocol.write(script, taskFrame(peer, "tasks_assets_complete"));
        RemoteProtocol.write(script, taskFrame(peer, "tasks_receipt").put("received", 0).put("assets", new JSONArray()));
        JSONArray wanted = exchangeTasks(context, peer, PeerSyncLane.BULK, script).getJSONArray("assets");
        assertEquals(1, wanted.length());
        assertEquals(hash, wanted.getJSONObject(0).getString("hash"));
        return wanted.getJSONObject(0).getLong("offset");
    }

    private static JSONObject exchangeTasks(Context context, RemoteStore.Peer peer, PeerSyncLane lane,
            ByteArrayOutputStream script) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayInputStream input = new ByteArrayInputStream(script.toByteArray());
        try (PeerTransport.Connection connection = new PeerTransport.Connection() {
            @Override public String authenticatedPeerIdentity() { return peer.identity; }
            @Override public InputStream input() { return input; }
            @Override public OutputStream output() { return output; }
            @Override public void setReadTimeoutMillis(long timeoutMillis) { }
            @Override public boolean isDirect() { return true; }
            @Override public void close() { }
        }) {
            TaskPeer.exchange(context, connection, peer, System.nanoTime() + TimeUnit.SECONDS.toNanos(15), lane, () -> { });
        }
        assertEquals(0, input.available());
        ByteArrayInputStream sent = new ByteArrayInputStream(output.toByteArray());
        assertEquals("tasks_status", RemoteProtocol.read(sent).getString("type"));
        JSONObject receipt = RemoteProtocol.read(sent);
        assertEquals("tasks_receipt", receipt.getString("type"));
        return receipt;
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
