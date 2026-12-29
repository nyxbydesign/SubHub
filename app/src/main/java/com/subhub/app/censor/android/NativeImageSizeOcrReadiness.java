package com.subhub.app.censor.android;

import java.util.concurrent.atomic.AtomicReference;

/** Readiness from an actual qualified text-only source publication, separate from detector metrics. */
public final class NativeImageSizeOcrReadiness {
    private final AtomicReference<Published> published = new AtomicReference<>();

    /** Caller has completed the owned overlay publication and its source/sequence fences. */
    public void published(NativeImageSizeSnapshot.Source captured, long document, long sequence, int window) {
        if (captured == null || !captured.valid() || document < captured.documentEpoch || sequence <= 0 || window < 0) {
            clear();
            return;
        }
        Published previous = published.get();
        if (previous == null || !previous.matches(captured.identity, captured.configuration,
                captured.captureEpoch, document, captured.contentGeneration, captured.motionGeneration, sequence, window)) {
            published.set(new Published(captured, document, sequence, window));
        }
    }

    public boolean ready(NativeImageSizeSnapshot.Source current, long sequence, int window) {
        return current != null && current.valid() && ready(current.identity, current.configuration,
                current.captureEpoch, current.documentEpoch, current.contentGeneration, current.motionGeneration, sequence, window);
    }

    public boolean ready(Object owner, Object configuration, long epoch, long document, long content,
            long motion, long sequence, int window) {
        Published value = published.get();
        return value != null && value.matches(owner, configuration, epoch, document, content, motion, sequence, window);
    }

    public void clear() { if (published.get() != null) published.set(null); }

    public static boolean allowOcr(boolean screenshotOcrEnabled, boolean textEnabled,
            boolean firstVisualFramePublished, boolean textOnlySourcePublished, boolean nativeTextCandidates) {
        return screenshotOcrEnabled && textEnabled && (firstVisualFramePublished || textOnlySourcePublished)
                && !nativeTextCandidates;
    }

    private static final class Published {
        final NativeImageSizeSnapshot.Source source;
        final long document, sequence;
        final int window;
        Published(NativeImageSizeSnapshot.Source source, long document, long sequence, int window) {
            this.source = source; this.document = document; this.sequence = sequence; this.window = window;
        }
        boolean matches(Object owner, Object configuration, long epoch, long currentDocument, long content,
                long motion, long currentSequence, int currentWindow) {
            return source.identity == owner && source.configuration == configuration && source.captureEpoch == epoch
                    && document == currentDocument && source.contentGeneration == content && source.motionGeneration == motion
                    && sequence == currentSequence && window == currentWindow;
        }
    }
}
