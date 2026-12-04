package com.subhub.app.tasks;

import android.content.*;
import android.os.SystemClock;
import android.widget.VideoView;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.people.*;
import com.subhub.app.remote.*;
import com.subhub.app.security.*;
import com.subhub.app.settings.*;
import com.subhub.app.util.AsyncUiScope;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.*;
import java.nio.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class TaskPlaybackAndroidTest {
    @Rule public final com.subhub.app.OwnedUiIntegrationFixture integration = new com.subhub.app.OwnedUiIntegrationFixture();
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private TaskRuntime runtime;
    private TaskAttachment attachment;
    private TaskDefinition definition;
    private boolean ownsFixture;
    private final List<File> createdMedia = new ArrayList<>();
    @Rule public final com.subhub.app.UiAutomationStateRule automation = new com.subhub.app.UiAutomationStateRule();
    private Map<String, ?> consent;
    @Before public void setup() throws Exception {
        assertTrue(RemoteFeature.get(context).store.peers(false).isEmpty());
        runtime = TaskRuntime.get(context); assertTrue(runtime.store.load("local").definitions().isEmpty());
        ownsFixture = true;
        consent = new HashMap<>(context.getSharedPreferences(SubFeaturePolicy.STORE, 0).getAll());
        context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", true).putBoolean("hardcore_locally_consented", false).commit();
        context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0).edit().putString(DeviceRolePreferences.KEY_MODE, DeviceRolePreferences.Mode.BOTH.name()).commit();
        ControllerPinManager.initialize(context); assertTrue(ControllerWorkspaceTestFixture.setPin(context, "2468")); ControllerWorkspaceTestFixture.selectDom();
    }
    @After public void cleanup() throws Exception {
        integration.drainReaders();
        if (!ownsFixture) return;
        for (String table : new String[]{"projections", "journal", "receipts", "cursors", "effects"})
            runtime.store.getWritableDatabase().execSQL("DELETE FROM " + table + " WHERE scope='local'");
        File mediaRoot = new File(context.getFilesDir().getCanonicalFile(), "tasks-media/local");
        for (File file : createdMedia) {
            assertEquals(mediaRoot, file.getParentFile());
            assertFalse(java.nio.file.Files.isSymbolicLink(file.toPath()));
            assertTrue(!file.exists() || file.delete());
        }
        SharedPreferenceTestRestore.restore(context.getSharedPreferences(SubFeaturePolicy.STORE, 0), consent);
    }
    private TaskAttachment storeMedia(byte[] bytes, String mime) throws Exception {
        TaskAttachment media = new TaskAttachment(RemoteProtocol.sha256(bytes), mime, bytes.length);
        File root = new File(context.getFilesDir().getCanonicalFile(), "tasks-media/local");
        for (String suffix : List.of("blob", "size", "part")) {
            File file = new File(root, media.hash + "." + suffix);
            assertFalse(java.nio.file.Files.isSymbolicLink(file.toPath()));
            if (!file.exists()) createdMedia.add(file);
        }
        RemoteAssets assets = runtime.assets("local"); assets.reserve(media.hash, bytes.length);
        if (!assets.isComplete(media.hash)) {
            long offset = assets.offset(media.hash);
            while (offset < bytes.length) {
                int end = Math.min(bytes.length, (int) offset + RemoteAssets.CHUNK_BYTES);
                offset = assets.append(media.hash, offset, Arrays.copyOfRange(bytes, (int) offset, end));
            }
        }
        TaskMedia.requireHeader(assets.finish(media.hash), mime);
        return media;
    }
    private void seed(byte[] bytes, String mime) throws Exception {
        attachment = storeMedia(bytes, mime); seedDefinition(attachment);
    }
    private void seedDefinition(TaskAttachment media) throws Exception {
        LocalDateTime start = LocalDateTime.ofInstant(Instant.now().minusSeconds(120), ZoneOffset.UTC).withSecond(0).withNano(0);
        definition = new TaskDefinition(UUID.randomUUID().toString(), "Synthetic playback", "Synthetic task description", start,
                ZoneId.of("UTC"), 3_600_000, Set.of(), false, false, media);
        runtime.store.append("local", new TaskAction(UUID.randomUUID().toString(), definition.id, TaskAction.Kind.CREATE, null,
                System.currentTimeMillis(), "", "", List.of(), definition), true, false);
    }
    private void submitProof(List<TaskAttachment> media) throws Exception {
        runtime.store.append("local", new TaskAction(UUID.randomUUID().toString(), definition.id, TaskAction.Kind.SUBMIT,
                definition.firstStart.toLocalDate(), System.currentTimeMillis(), "Synthetic completion text", "", media, null), false, false);
    }
    private String occurrence() { return definition.occurrenceId(definition.firstStart.toLocalDate()); }
    private ActivityScenario<TaskMediaActivity> launch() throws Exception {
        return ActivityScenario.launch(new Intent(context, TaskMediaActivity.class).setAction(Intent.ACTION_MAIN)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID, "local").putExtra(TaskMediaActivity.EXTRA_SCOPE, "local")
                .putExtra(TaskMediaActivity.EXTRA_DOM, true).putExtra(TaskMediaActivity.EXTRA_ATTACHMENT, attachment.json().toString()));
    }
    private void play(ActivityScenario<TaskMediaActivity> page) throws Exception {
        await(() -> {
            AtomicBoolean ready = new AtomicBoolean();
            page.onActivity(activity -> { VideoView player = activity.findViewById(android.R.id.content).findViewWithTag("task_media_player");
                ready.set(player != null && player.getDuration() > 500); });
            return ready.get();
        });
        page.onActivity(activity -> ((VideoView) activity.findViewById(android.R.id.content).findViewWithTag("task_media_player")).start());
        await(() -> {
            AtomicBoolean playing = new AtomicBoolean();
            page.onActivity(activity -> { VideoView player = activity.findViewById(android.R.id.content).findViewWithTag("task_media_player");
                playing.set(player != null && player.isPlaying() && player.getCurrentPosition() > 0); });
            return playing.get();
        });
    }
    @Test public void privateWavPlaysAndLocalOptoutRevokesTheOpenPlayer() throws Exception {
        int samples = 16_000; ByteBuffer wav = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + samples * 2)
                .put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(samples * 2);
        for (int i = 0; i < samples; i++) wav.putShort((short) (Math.sin(i * 2 * Math.PI * 440 / 8000) * 300));
        seed(wav.array(), "audio/wav");
        try (ActivityScenario<TaskMediaActivity> page = launch()) {
            play(page);
            context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", false).commit();
            await(() -> page.getState() == androidx.lifecycle.Lifecycle.State.DESTROYED);
        }
    }
    @Test public void privateMp4PlaysAndScreenPauseStopsItsPlayer() throws Exception {
        try (InputStream input = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("tasks/sample.mp4")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int n;
            while ((n = input.read(buffer)) != -1) bytes.write(buffer, 0, n);
            seed(bytes.toByteArray(), "video/mp4");
        }
        try (ActivityScenario<TaskMediaActivity> page = launch()) {
            play(page); page.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
            page.onActivity(activity -> assertNull(activity.findViewById(android.R.id.content).findViewWithTag("task_media_player")));
        }
    }
    @Test public void inlineImageFollowsDescriptionAndOptoutRemovesItsPixels() throws Exception {
        seed(android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", android.util.Base64.DEFAULT), "image/gif");
        try (ActivityScenario<TasksActivity> page = inline()) {
            awaitInline(page, "task_inline_image");
            assertInstructionGrouping(page, "image");
            page.onActivity(activity -> {
                android.view.ViewGroup body = activity.findViewById(com.subhub.app.R.id.role_page_body);
                android.view.View image = body.findViewWithTag("task_inline_image");
                assertTrue(image.getHeight() <= Math.round(activity.getResources().getDisplayMetrics().heightPixels * .4f));
            });
            context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", false).commit();
            await(() -> { AtomicBoolean gone = new AtomicBoolean(); page.onActivity(activity -> gone.set(
                    activity.findViewById(android.R.id.content).findViewWithTag("task_inline_image") == null)); return gone.get(); });
        }
    }

    @Test public void inlineMissingMediaRetriesAndInvalidImageShowsAnError() throws Exception {
        byte[] bytes = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", android.util.Base64.DEFAULT);
        seed(bytes, "image/gif");
        File file = runtime.assets("local").finish(attachment.hash); assertTrue(file.delete());
        try (ActivityScenario<TasksActivity> page = inline()) {
            awaitInline(page, "task_inline_error");
            assertInlineUnavailable(page);
            RemoteAssets assets = runtime.assets("local"); assets.reserve(attachment.hash, bytes.length);
            assets.append(attachment.hash, 0, bytes); assets.finish(attachment.hash);
            runtime.store.changed(); awaitInline(page, "task_inline_image");
        }
        try (FileOutputStream stream = new FileOutputStream(file)) { stream.write(new byte[]{0, 1, 2, 3}); }
        try (ActivityScenario<TasksActivity> page = inline()) {
            awaitInline(page, "task_inline_error");
            assertInlineUnavailable(page);
        }
    }

    @Test public void inlineImageArrivalWhileMissingReadIsPendingRetriesWithoutAnotherEvent() throws Exception {
        byte[] bytes = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7",
                android.util.Base64.DEFAULT);
        seed(bytes, "image/gif");
        RemoteAssets assets = runtime.assets("local");
        assertTrue(assets.finish(attachment.hash).delete());
        HeldPreviewLifecycle owner = new HeldPreviewLifecycle();
        AtomicReference<AsyncUiScope> async = new AtomicReference<>();
        AtomicReference<TaskAttachmentView> preview = new AtomicReference<>();
        try (ActivityScenario<TasksActivity> page = inline()) {
            try {
                page.onActivity(activity -> {
                    owner.registry.setCurrentState(Lifecycle.State.CREATED);
                    async.set(new AsyncUiScope(owner, "task-preview-ordered-delivery"));
                    TaskRepository repo = new TaskRepository(context, PersonId.LOCAL);
                    preview.set(new TaskAttachmentView(activity, async.get(), repo, attachment,
                            "local", true, () -> true, () -> {}));
                    activity.addContentView(preview.get(), new android.widget.FrameLayout.LayoutParams(-1, -2));
                });
                await(() -> {
                    AtomicBoolean readyToFail = new AtomicBoolean();
                    page.onActivity(activity -> readyToFail.set(hasHeldMissingRead(async.get())));
                    return readyToFail.get();
                });

                assets.append(attachment.hash, 0, bytes);
                assets.finish(attachment.hash);
                runtime.store.changed();
                InstrumentationRegistry.getInstrumentation().waitForIdleSync();
                page.onActivity(activity -> {
                    assertTrue(hasHeldMissingRead(async.get()));
                    owner.registry.setCurrentState(Lifecycle.State.STARTED);
                });
                await(() -> {
                    AtomicBoolean decoded = new AtomicBoolean();
                    page.onActivity(activity -> decoded.set(preview.get().findViewWithTag("task_inline_image") != null));
                    return decoded.get();
                });
            } finally {
                page.onActivity(activity -> {
                    if (preview.get() != null && preview.get().getParent() instanceof android.view.ViewGroup parent)
                        parent.removeView(preview.get());
                    owner.registry.setCurrentState(Lifecycle.State.DESTROYED);
                });
            }
        }
    }

    @Test public void pendingTaskPanelRendersOnlyRetainedProgressAndHidesOnRevocation() throws Exception {
        byte[] gif = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", 0);
        byte[] bytes = Arrays.copyOf(gif, 9_000);
        seed(bytes, "image/gif");
        RemoteAssets assets = runtime.assets("local");
        assertTrue(assets.finish(attachment.hash).delete());
        long prefix = assets.append(attachment.hash, 0, Arrays.copyOf(bytes, 2_000));
        assertEquals(2_000, prefix);
        AtomicBoolean authorized = new AtomicBoolean(true);
        AtomicReference<TaskAttachmentProgress> progress = new AtomicReference<>();
        try (ActivityScenario<TasksActivity> page = inline()) {
            try {
                page.onActivity(activity -> {
                    var panel = new android.widget.LinearLayout(activity);
                    panel.setOrientation(android.widget.LinearLayout.VERTICAL);
                    activity.addContentView(panel, new android.widget.FrameLayout.LayoutParams(-1, -2));
                    var missing = new TaskMediaActivity.PendingSyncException(new IOException("Test media pending"), "local", prefix);
                    progress.set(new TaskAttachmentProgress(panel, new TaskRepository(context, PersonId.LOCAL), attachment,
                            missing, "observed_pending", authorized::get, () -> {}));
                    var bar = (android.widget.ProgressBar) panel.findViewWithTag("task_attachment_progress");
                    assertFalse(bar.isIndeterminate());
                    assertEquals(bytes.length, bar.getMax());
                    assertEquals(prefix, bar.getProgress());
                });
                long updated = assets.append(attachment.hash, prefix, Arrays.copyOfRange(bytes, 2_000, 5_000));
                runtime.mediaDemand.progress("local", attachment.hash,
                        new TaskMediaDemand.Progress(updated, bytes.length, TaskMediaDemand.Phase.RECEIVING, SystemClock.elapsedRealtime()));
                awaitPanel(page, (bar, label) -> bar.getProgress() == updated
                        && label.getText().toString().equals(context.getString(com.subhub.app.R.string.tasks_media_download_receiving)));
                runtime.mediaDemand.progress("local", attachment.hash,
                        new TaskMediaDemand.Progress(updated, bytes.length, TaskMediaDemand.Phase.STALLED, SystemClock.elapsedRealtime()));
                awaitPanel(page, (bar, label) -> bar.getProgress() == updated
                        && label.getText().toString().equals(context.getString(com.subhub.app.R.string.tasks_media_download_stalled)));
                authorized.set(false);
                runtime.mediaDemand.progress("local", attachment.hash,
                        new TaskMediaDemand.Progress(updated, bytes.length, TaskMediaDemand.Phase.WAITING, SystemClock.elapsedRealtime()));
                awaitPanel(page, (bar, label) -> bar.getVisibility() == android.view.View.GONE
                        && label.getVisibility() == android.view.View.GONE);
            } finally {
                page.onActivity(activity -> { if (progress.get() != null) progress.get().close(); });
            }
        }
    }

    private static void awaitPanel(ActivityScenario<TasksActivity> page,
            java.util.function.BiPredicate<android.widget.ProgressBar, android.widget.TextView> ready) throws Exception {
        await(() -> {
            AtomicBoolean result = new AtomicBoolean();
            page.onActivity(activity -> {
                android.view.View content = activity.findViewById(android.R.id.content);
                result.set(ready.test(content.findViewWithTag("task_attachment_progress"), content.findViewWithTag("observed_pending")));
            });
            return result.get();
        });
    }

    private static boolean hasHeldMissingRead(AsyncUiScope scope) {
        try {
            var jobs = AsyncUiScope.class.getDeclaredField("jobs");
            jobs.setAccessible(true);
            Map<?, ?> pending = (Map<?, ?>) jobs.get(scope);
            if (pending.size() != 1) return false;
            Object read = pending.values().iterator().next();
            var ready = read.getClass().getDeclaredField("ready");
            var failure = read.getClass().getDeclaredField("error");
            ready.setAccessible(true);
            failure.setAccessible(true);
            return ready.getBoolean(read) && failure.get(read) instanceof RemoteAssets.MissingAssetException;
        } catch (ReflectiveOperationException failed) {
            throw new AssertionError(failed);
        }
    }

    private static final class HeldPreviewLifecycle implements LifecycleOwner {
        final LifecycleRegistry registry = new LifecycleRegistry(this);
        @Override public Lifecycle getLifecycle() { return registry; }
    }

    private void assertInlineUnavailable(ActivityScenario<TasksActivity> page) {
        page.onActivity(activity -> {
            android.view.View root = activity.findViewById(android.R.id.content);
            android.widget.TextView error = root.findViewWithTag("task_inline_error");
            assertEquals(context.getString(com.subhub.app.R.string.tasks_media_unavailable), error.getText().toString());
            assertNull(root.findViewWithTag("task_inline_pending"));
        });
    }

    @Test public void inlineMp4NativeControlsSeekPauseAndRetainPlaybackAcrossRefresh() throws Exception {
        try (InputStream input = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("tasks/sample.mp4")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int n;
            while ((n = input.read(buffer)) != -1) bytes.write(buffer, 0, n);
            seed(bytes.toByteArray(), "video/mp4");
        }
        try (ActivityScenario<TasksActivity> page = inline()) {
            awaitInline(page, "task_inline_play"); assertInstructionGrouping(page, "video");
            checkInlinePlayback(page);
        }
    }

    @Test public void inlineWavNativeControlsPlayAndRoleChangeRevokesPlayback() throws Exception {
        int samples = 32000; ByteBuffer wav = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + samples * 2)
                .put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(samples * 2);
        for (int i = 0; i < samples; i++) wav.putShort((short) (Math.sin(i * 2 * Math.PI * 440 / 8000) * 300));
        seed(wav.array(), "audio/wav");
        try (ActivityScenario<TasksActivity> page = inline()) {
            awaitInline(page, "task_inline_play"); assertInstructionGrouping(page, "audio");
            page.onActivity(activity -> {
                android.view.View root = activity.findViewById(android.R.id.content);
                android.view.View player = root.findViewWithTag("task_inline_player");
                android.view.View action = root.findViewWithTag("task_inline_play");
                assertEquals("Inline audio reserves no video-sized surface", 1, player.getHeight());
                assertEquals(1, player.getWidth());
                assertFalse(player.isFocusable());
                assertSame(action.getParent(), player.getParent());
                assertEquals(TasksActivity.mediaLabel(activity, attachment),
                        ((android.view.View) player.getParent()).getContentDescription());
                assertTrue(action.getHeight() >= PersonUi.dp(activity, 48));
            });
            tapInline("task_inline_play"); awaitPlaying(page);
            ControllerPinManager.enterSubMode();
            await(() -> { AtomicBoolean gone = new AtomicBoolean(); page.onActivity(activity -> gone.set(
                    activity.findViewById(android.R.id.content).findViewWithTag("task_inline_player") == null)); return gone.get(); });
        }
    }

    @Test public void singleProofImageIsInlineAfterDefinitionAndTextAndCancellationClosesIt() throws Exception {
        seed(android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", 0), "image/gif");
        submitProof(List.of(attachment));
        java.util.concurrent.atomic.AtomicReference<TaskAttachmentView> proof = new java.util.concurrent.atomic.AtomicReference<>();
        try (ActivityScenario<TasksActivity> page = inline()) {
            await(() -> {
                AtomicBoolean ready = new AtomicBoolean(); page.onActivity(activity -> {
                    android.view.ViewGroup body = activity.findViewById(com.subhub.app.R.id.role_page_body);
                    android.view.ViewGroup submission = body.findViewWithTag("task_submission:" + occurrence());
                    ready.set(submission != null && submission.findViewWithTag("task_inline_image") != null);
                }); return ready.get();
            });
            assertInstructionGrouping(page, "single-proof");
            page.onActivity(activity -> {
                android.view.ViewGroup body = activity.findViewById(com.subhub.app.R.id.role_page_body);
                android.view.View detail = body.findViewWithTag("task_detail:" + occurrence());
                android.view.View media = body.findViewWithTag("task_definition_media:" + occurrence());
                android.view.ViewGroup submission = body.findViewWithTag("task_submission:" + occurrence());
                assertSame(detail, media.getParent());
                assertEquals(body.indexOfChild(detail) + 1, body.indexOfChild(submission));
                assertNull(submission.findViewWithTag("task_attachment:" + attachment.hash));
                android.view.View image = submission.findViewWithTag("task_inline_image");
                proof.set((TaskAttachmentView) image.getParent());
            });
            androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withText("Synthetic completion text"))
                    .perform(com.subhub.app.NativeUiActions.revealAboveNavigation())
                    .check(androidx.test.espresso.assertion.ViewAssertions.matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed()));
            tapInline("cancel_task:" + occurrence());
            androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withId(android.R.id.button1))
                    .perform(androidx.test.espresso.action.ViewActions.click());
            await(() -> proof.get().isClosed());
            await(() -> { AtomicBoolean gone = new AtomicBoolean(); page.onActivity(activity -> gone.set(
                    activity.findViewById(android.R.id.content).findViewWithTag("task_submission:" + occurrence()) == null)); return gone.get(); });
        }
    }

    @Test public void singleProofWavPlaysInlineAndOptoutStopsItsPlayer() throws Exception {
        attachment = storeMedia(wav(), "audio/wav"); seedDefinition(null); submitProof(List.of(attachment));
        java.util.concurrent.atomic.AtomicReference<VideoView> player = new java.util.concurrent.atomic.AtomicReference<>();
        try (ActivityScenario<TasksActivity> page = inline()) {
            awaitInline(page, "task_inline_play"); tapInline("task_inline_play"); awaitPlaying(page);
            page.onActivity(activity -> player.set(activity.findViewById(android.R.id.content).findViewWithTag("task_inline_player")));
            context.getSharedPreferences(SubFeaturePolicy.STORE, 0).edit().putBoolean("tasks", false).commit();
            await(() -> { AtomicBoolean gone = new AtomicBoolean(); page.onActivity(activity -> gone.set(
                    activity.findViewById(android.R.id.content).findViewWithTag("task_inline_player") == null)); return gone.get(); });
            assertFalse(player.get().isPlaying());
        }
    }

    @Test public void singleProofMp4KeepsPrivatePlaybackThroughRefreshAndStopsOnPause() throws Exception {
        try (InputStream input = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("tasks/sample.mp4")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            attachment = storeMedia(bytes.toByteArray(), "video/mp4");
        }
        seedDefinition(null); submitProof(List.of(attachment));
        try (ActivityScenario<TasksActivity> page = inline()) { checkInlinePlayback(page); }
    }

    @Test public void missingSingleProofCanRetryInlineWithoutAnOpenAttachmentRow() throws Exception {
        byte[] bytes = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", 0);
        attachment = storeMedia(bytes, "image/gif"); seedDefinition(null); submitProof(List.of(attachment));
        assertTrue(runtime.assets("local").finish(attachment.hash).delete());
        try (ActivityScenario<TasksActivity> page = inline()) {
            awaitInline(page, "task_inline_error");
            page.onActivity(activity -> assertNull(activity.findViewById(android.R.id.content).findViewWithTag("task_attachment:" + attachment.hash)));
            storeMedia(bytes, "image/gif"); runtime.store.changed(); awaitInline(page, "task_inline_image");
        }
    }

    @Test public void multipleProofsUseTheirOwnPageAndBackReturnsThroughTaskDetail() throws Exception {
        TaskAttachment first = storeMedia(android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", 0), "image/gif");
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(android.graphics.Color.MAGENTA); ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes)); bitmap.recycle();
        TaskAttachment second = storeMedia(bytes.toByteArray(), "image/png"); seedDefinition(null); submitProof(List.of(first, second));
        try (ActivityScenario<TasksActivity> page = inline()) {
            awaitInline(page, "task_proof_attachments:" + occurrence());
            page.onActivity(activity -> assertNull(activity.findViewById(android.R.id.content).findViewWithTag("task_attachment:" + first.hash)));
            tapInline("task_proof_attachments:" + occurrence()); awaitInline(page, "task_proof_page:" + occurrence());
            page.recreate(); awaitInline(page, "task_proof_page:" + occurrence());
            awaitInline(page, "task_attachment:" + second.hash);
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                java.util.concurrent.atomic.AtomicReference<TasksActivity> recreated = new java.util.concurrent.atomic.AtomicReference<>();
                page.onActivity(recreated::set);
                com.subhub.app.UiRefreshWitness.capture(recreated.get(), "tasks-proof-controls-after-recreation");
            }
            tapInline("task_attachment:" + first.hash);
            awaitResumedMedia(); androidx.test.espresso.Espresso.pressBack();
            awaitInline(page, "task_proof_page:" + occurrence());
            androidx.test.espresso.Espresso.pressBack(); awaitInline(page, "task_detail:" + occurrence());
            androidx.test.espresso.Espresso.pressBack(); awaitInline(page, "task_open:" + occurrence());
        }
    }

    @Test public void descriptionWithoutAttachmentHasNoEmptyMediaCardAndPrecedesCompletionRequest() throws Exception {
        seedDefinition(null); submitProof(List.of());
        try (ActivityScenario<TasksActivity> page = inline()) {
            awaitInline(page, "task_submission:" + occurrence());
            assertInstructionGrouping(page, "none");
            page.recreate(); awaitInline(page, "task_submission:" + occurrence());
            assertInstructionGrouping(page, "none-recreated");
        }
    }

    private void assertInstructionGrouping(ActivityScenario<TasksActivity> page, String capture) throws Exception {
        java.util.concurrent.atomic.AtomicReference<TasksActivity> host = new java.util.concurrent.atomic.AtomicReference<>();
        page.onActivity(activity -> {
            host.set(activity);
            android.view.ViewGroup body = activity.findViewById(com.subhub.app.R.id.role_page_body);
            android.view.ViewGroup card = body.findViewWithTag("task_detail:" + occurrence());
            assertNotNull(card); assertSame(body, card.getParent());
            android.view.View description = findText(card, definition.text);
            assertNotNull(description); assertSame(card, description.getParent());
            assertNull(findText(card, activity.getString(com.subhub.app.R.string.tasks_attachment_heading)));
            android.view.ViewGroup media = body.findViewWithTag("task_definition_media:" + occurrence());
            if (definition.attachment == null) assertNull(media);
            else {
                assertNotNull(media); assertSame(card, media.getParent()); assertNull(media.getBackground());
                assertEquals(1, media.getChildCount());
                assertTrue(card.indexOfChild(description) < card.indexOfChild(media));
                assertNotNull(media.findViewWithTag("task_inline_attachment:" + definition.attachment.hash));
            }
            android.view.View submission = body.findViewWithTag("task_submission:" + occurrence());
            if (submission != null) {
                assertSame(body, submission.getParent());
                assertTrue(body.indexOfChild(card) < body.indexOfChild(submission));
                assertNotNull(findText(submission, "Synthetic completion text"));
            }
        });
        if (android.os.Build.VERSION.SDK_INT >= 29)
            com.subhub.app.UiRefreshWitness.capture(host.get(), "task-instruction-card-" + capture);
    }

    private static android.view.View findText(android.view.View root, String expected) {
        if (root instanceof android.widget.TextView && expected.contentEquals(((android.widget.TextView) root).getText())) return root;
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                android.view.View found = findText(group.getChildAt(i), expected);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void awaitResumedMedia() throws Exception {
        await(() -> { AtomicBoolean ready = new AtomicBoolean();
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                for (android.app.Activity activity : androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED))
                    if (activity instanceof TaskMediaActivity && activity.findViewById(android.R.id.content).findViewWithTag("task_media_image") != null)
                        ready.set(true);
            }); return ready.get();
        });
    }
    private static byte[] wav() {
        int samples = 64000; ByteBuffer wav = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + samples * 2)
                .put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(samples * 2);
        for (int i = 0; i < samples; i++) wav.putShort((short) (Math.sin(i * 2 * Math.PI * 440 / 8000) * 300));
        return wav.array();
    }

    private ActivityScenario<TasksActivity> inline() throws Exception {
        ActivityScenario<TasksActivity> page = ActivityScenario.launch(new Intent(context, TasksActivity.class)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID, "local"));
        String row = "task_open:" + definition.occurrenceId(definition.firstStart.toLocalDate());
        awaitInline(page, row); tapInline(row); return page;
    }
    private void checkInlinePlayback(ActivityScenario<TasksActivity> page) throws Exception {
        awaitInline(page, "task_inline_play"); tapInline("task_inline_play"); awaitPlaying(page);
        java.util.concurrent.atomic.AtomicReference<VideoView> original = new java.util.concurrent.atomic.AtomicReference<>();
        page.onActivity(activity -> original.set(activity.findViewById(android.R.id.content).findViewWithTag("task_inline_player")));
        page.onActivity(activity -> { try {
            java.lang.reflect.Method refresh = TasksActivity.class.getDeclaredMethod("refresh"); refresh.setAccessible(true); refresh.invoke(activity);
        } catch (Exception failure) { throw new AssertionError(failure); } });
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        page.onActivity(activity -> assertSame(original.get(), activity.findViewById(android.R.id.content).findViewWithTag("task_inline_player")));
        tapInline("task_inline_play");
        page.onActivity(activity -> assertFalse(original.get().isPlaying()));
        androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withTagValue(org.hamcrest.Matchers.is("task_inline_seek")))
                .perform(com.subhub.app.NativeUiActions.revealAboveNavigation(),
                    new androidx.test.espresso.action.GeneralClickAction(androidx.test.espresso.action.Tap.SINGLE, view -> {
                        int[] location = new int[2]; view.getLocationOnScreen(location);
                        return new float[]{location[0] + view.getWidth() * .7f, location[1] + view.getHeight() * .5f};
                    }, androidx.test.espresso.action.Press.FINGER));
        await(() -> { AtomicBoolean moved = new AtomicBoolean(); page.onActivity(activity -> moved.set(
                original.get().getCurrentPosition() >= original.get().getDuration() / 2)); return moved.get(); });
        page.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
        assertFalse(original.get().isPlaying());
        page.onActivity(activity -> assertNull(activity.findViewById(android.R.id.content).findViewWithTag("task_inline_player")));
    }
    private void awaitPlaying(ActivityScenario<TasksActivity> page) throws Exception {
        await(() -> { AtomicBoolean playing = new AtomicBoolean(); page.onActivity(activity -> {
            VideoView player = activity.findViewById(android.R.id.content).findViewWithTag("task_inline_player");
            playing.set(player != null && player.isPlaying() && player.getCurrentPosition() > 0);
        }); return playing.get(); });
    }
    private void awaitInline(ActivityScenario<TasksActivity> page, String tag) throws Exception {
        await(() -> { AtomicBoolean ready = new AtomicBoolean(); page.onActivity(activity -> {
            android.view.View view = activity.findViewById(android.R.id.content).findViewWithTag(tag);
            ready.set(view != null && view.isEnabled());
        }); return ready.get(); });
    }
    private void tapInline(String tag) {
        androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withTagValue(org.hamcrest.Matchers.is(tag)))
                .perform(com.subhub.app.NativeUiActions.revealAboveNavigation(), androidx.test.espresso.action.ViewActions.click());
    }

    private interface Condition { boolean ready() throws Exception; }
    private static void await(Condition condition) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 12_000;
        do { if (condition.ready()) return; SystemClock.sleep(50); } while (SystemClock.elapsedRealtime() < deadline);
        fail("Native task media state did not arrive");
    }
}
