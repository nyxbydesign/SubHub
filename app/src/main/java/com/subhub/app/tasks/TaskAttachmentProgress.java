package com.subhub.app.tasks;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import com.subhub.app.R;
import com.subhub.app.people.PersonUi;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Observes only this attachment's durable progress while its owner is on screen. */
final class TaskAttachmentProgress implements AutoCloseable {
    private static final long UPDATE_INTERVAL_MS = 250;
    private static final long RECEIVING_VALID_MS = 2_000;
    private final Handler clock = new Handler(Looper.getMainLooper());
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final Runnable render = () -> { scheduled.set(false); render(); };
    private final Runnable expireReceiving = this::render;
    private final TaskMediaDemand demand;
    private final String scope, hash;
    private final BooleanSupplier authorized;
    private final TextView label;
    private final ProgressBar bar;
    private final Button retryButton;
    private final TaskMediaDemand.Observation observation;
    private final TaskMediaDemand.Progress initial;
    private volatile boolean closed;

    TaskAttachmentProgress(LinearLayout parent, TaskRepository repository, TaskAttachment attachment,
            TaskMediaActivity.PendingSyncException pending, String pendingTag, BooleanSupplier authorized,
            Runnable retry) {
        demand = repository.mediaDemand();
        scope = pending.scope;
        hash = attachment.hash;
        this.authorized = authorized;
        initial = new TaskMediaDemand.Progress(pending.retained, attachment.length, TaskMediaDemand.Phase.WAITING, 0);
        label = PersonUi.text(parent, "", false);
        label.setTag(pendingTag);
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        bar = new ProgressBar(parent.getContext(), null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(false);
        bar.setMax((int) attachment.length);
        bar.setTag("task_attachment_progress");
        bar.setContentDescription(parent.getContext().getString(R.string.tasks_media_download_progress));
        parent.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        retryButton = new Button(parent.getContext());
        retryButton.setText(R.string.tasks_media_retry_sync);
        retryButton.setTag("task_attachment_retry_sync");
        retryButton.setOnClickListener(view -> { if (authorized.getAsBoolean()) retry.run(); });
        parent.addView(retryButton, new LinearLayout.LayoutParams(-1, -2));
        observation = demand.observe(scope, hash, this::scheduleRender);
        render();
    }

    private void scheduleRender() {
        if (!closed && scheduled.compareAndSet(false, true)) clock.postDelayed(render, UPDATE_INTERVAL_MS);
    }

    private void render() {
        if (closed) return;
        clock.removeCallbacks(expireReceiving);
        if (!authorized.getAsBoolean()) {
            label.setVisibility(View.GONE);
            bar.setVisibility(View.GONE);
            retryButton.setVisibility(View.GONE);
            close();
            return;
        }
        TaskMediaDemand.Progress latest = demand.progress(scope, hash);
        if (latest == null || latest.length() != initial.length() || latest.retained() < initial.retained()) latest = initial;
        TaskMediaDemand.Phase phase = latest.phase();
        if (phase == TaskMediaDemand.Phase.RECEIVING) {
            long remaining = RECEIVING_VALID_MS - (SystemClock.elapsedRealtime() - latest.observedAt());
            if (remaining > 0) clock.postDelayed(expireReceiving, remaining);
            else phase = TaskMediaDemand.Phase.WAITING;
        }
        int message = switch (phase) {
            case WAITING -> R.string.tasks_media_sync_pending;
            case RECEIVING -> R.string.tasks_media_download_receiving;
            case STALLED -> R.string.tasks_media_download_stalled;
        };
        if (!label.getText().equals(label.getContext().getString(message))) label.setText(message);
        bar.setProgress((int) latest.retained());
    }

    @Override public void close() {
        closed = true;
        observation.close();
        clock.removeCallbacks(render);
        clock.removeCallbacks(expireReceiving);
    }
}
