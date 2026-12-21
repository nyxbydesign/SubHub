package com.subhub.app.service;

import java.util.concurrent.atomic.AtomicBoolean;

/** One activation's completed scenes, sampled at most once per display callback. */
final class AccessibilityScenePresenter implements AutoCloseable {
    interface Admission {
        boolean post(Runnable accepted, Runnable discarded);
    }

    /** The receiver adopts the frame on entry, including when its publication fails. */
    static final class Frame {
        private final Runnable publish;
        private final Runnable release;
        private final AtomicBoolean consumed = new AtomicBoolean();

        Frame(Runnable publish, Runnable release) {
            this.publish = publish;
            this.release = release;
        }

        void present() {
            if (consumed.compareAndSet(false, true)) publish.run();
        }

        void dispose() {
            if (consumed.compareAndSet(false, true)) release.run();
        }
    }

    // A worker can finish a frame that the next display tick never adopts. Only the
    // main-thread overlay command can establish readiness for this activation.
    private enum Publication { NONE, TEXT_ONLY, VISUAL }
    private volatile Publication publication = Publication.NONE;
    private volatile boolean processed;

    /** Single serial inference writer. Tensor selection follows processing, not display timing. */
    boolean markProcessed() {
        if (processed) return false;
        processed = true;
        return true;
    }

    boolean hasProcessed() { return processed; }

    /** Called on main after the overlay accepts the scene, including a valid empty result. */
    boolean overlayAccepted(boolean visual) {
        Publication before = publication;
        if (visual) publication = Publication.VISUAL;
        else if (before == Publication.NONE) publication = Publication.TEXT_ONLY;
        return before == Publication.NONE;
    }

    boolean hasPublished() { return publication != Publication.NONE; }
    boolean hasPublishedVisual() { return publication == Publication.VISUAL; }

    private final AccessibilityTaskQueues callbacks;
    private final OwnedCaptureLifetime.Dispatcher display;
    private final Admission admission;
    private final LatestFrameBroker<Frame> frames = new LatestFrameBroker<>(
            this::schedule, Frame::present, Frame::dispose, 1);

    AccessibilityScenePresenter(AccessibilityTaskQueues callbacks,
            OwnedCaptureLifetime.Dispatcher display, Admission admission) {
        this.callbacks = callbacks;
        this.display = display;
        this.admission = admission;
    }

    void submit(Frame frame) { frames.submit(frame); }

    private void schedule(Runnable turn) {
        if (admission == null) {
            requestFrame(turn);
        } else if (!admission.post(() -> requestFrame(turn), () -> frames.discardTurn(turn))) {
            frames.discardTurn(turn);
        }
    }

    private void requestFrame(Runnable turn) {
        // The display may refuse after asynchronous admission. Retire only that
        // turn; a late receipt cannot release a replacement's callback or pixels.
        boolean accepted = false;
        try {
            accepted = callbacks.post(display, turn);
        } finally {
            if (!accepted) frames.discardTurn(turn);
        }
    }

    @Override public void close() { frames.close(); }
}
