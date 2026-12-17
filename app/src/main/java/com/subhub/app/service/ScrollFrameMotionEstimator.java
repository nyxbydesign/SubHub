package com.subhub.app.service;

import android.graphics.Bitmap;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Estimates whole-feed motion from a tiny luminance thumbnail.
 *
 * This deliberately does not run the detector. It gives the overlay a cheap motion path while
 * a finger or fling keeps a feed moving, including apps that delay accessibility scroll events.
 */
final class ScrollFrameMotionEstimator implements AutoCloseable {
    private static final int SAMPLE_WIDTH = 54;
    private static final int SAMPLE_HEIGHT = 96;
    private static final int MAX_DX = 3;
    private static final int MAX_DY = 30;
    private static final int EDGE_THRESHOLD = 24;
    private static final int MIN_FEATURES = 70;

    private final int[] pixels = new int[SAMPLE_WIDTH * SAMPLE_HEIGHT];
    private int[] previous = new int[SAMPLE_WIDTH * SAMPLE_HEIGHT];
    private int[] current = new int[SAMPLE_WIDTH * SAMPLE_HEIGHT];
    private final AtomicLong resetGeneration = new AtomicLong();
    private long appliedResetGeneration;
    record Source(long epoch, long document, int window, CaptureViewport viewport,
            int width, int height, CaptureTimeReference.Kind kind) {}

    private Source previousSource;
    private long previousTime;

    long sampleEpoch() { return resetGeneration.get(); }

    synchronized Motion update(Bitmap frame, long epoch, CaptureCamera.Request request,
            CaptureViewport viewport, CaptureTimeReference time) {
        if (frame == null || frame.isRecycled()) return Motion.NONE;
        Bitmap scaled = null;
        Bitmap readable = null;
        try {
            // Accessibility supplies a hardware bitmap. Scale that first so the GPU/native path
            // reduces the frame before the tiny CPU readback; never copy the full display merely
            // to estimate scroll motion.
            scaled = Bitmap.createScaledBitmap(frame, SAMPLE_WIDTH, SAMPLE_HEIGHT, true);
            readable = scaled.getConfig() == Bitmap.Config.HARDWARE
                    ? scaled.copy(Bitmap.Config.ARGB_8888, false) : scaled;
            if (readable == null) return Motion.NONE;
            readable.getPixels(pixels, 0, SAMPLE_WIDTH, 0, 0,
                    SAMPLE_WIDTH, SAMPLE_HEIGHT);
        } finally {
            if (readable != null && readable != scaled && !readable.isRecycled()) {
                readable.recycle();
            }
            if (scaled != null && scaled != frame && !scaled.isRecycled()) scaled.recycle();
        }
        Source source = new Source(request.epoch(), request.document(), request.window(), viewport,
                frame.getWidth(), frame.getHeight(), time.kind);
        return acceptPixels(pixels, source, time.reportedUptimeMillis, epoch);
    }

    synchronized Motion acceptPixels(int[] pixels, Source source, long reportedAt, long epoch) {
        // The image belongs to the epoch before readback. A concurrent reset must
        // discard it, otherwise the next pair can include already applied motion.
        if (epoch != resetGeneration.get()) return Motion.NONE;
        for (int index = 0; index < pixels.length; index++) {
            int color = pixels[index];
            current[index] = (((color >>> 16) & 0xff) * 3
                    + ((color >>> 8) & 0xff) * 6 + (color & 0xff)) / 10;
        }
        // The thumbnail size is fixed even when the document, crop or display changes.
        // Never translate masks using a pair from different coordinate systems.
        boolean continuing = epoch == appliedResetGeneration && source.equals(previousSource);
        if (continuing && reportedAt <= previousTime) return Motion.NONE;
        previousSource = source;
        previousTime = reportedAt;
        appliedResetGeneration = epoch;
        if (!continuing) {
            swapFrames();
            return Motion.NONE;
        }
        SampleMotion sampleMotion = estimate(previous, current, SAMPLE_WIDTH, SAMPLE_HEIGHT);
        swapFrames();
        if (epoch != resetGeneration.get() || !sampleMotion.moved) return Motion.NONE;
        return new Motion(
                Math.round(sampleMotion.dx * source.width() / (float) SAMPLE_WIDTH),
                Math.round(sampleMotion.dy * source.height() / (float) SAMPLE_HEIGHT));
    }

    void reset() {
        // Accessibility scroll callbacks run on the main thread. Never make them wait for an
        // in-progress hardware-bitmap sample merely to invalidate the next comparison.
        resetGeneration.incrementAndGet();
    }

    private void swapFrames() {
        int[] oldPrevious = previous;
        previous = current;
        current = oldPrevious;
    }

    /** Pure-array entry point kept package-visible for deterministic host-side tests. */
    static SampleMotion estimate(int[] previous, int[] current, int width, int height) {
        if (previous == null || current == null || width < 12 || height < 20
                || previous.length < width * height || current.length < width * height) {
            return SampleMotion.NONE;
        }
        Score stationary = score(previous, current, width, height, 0, 0);
        if (stationary.features < MIN_FEATURES) return SampleMotion.NONE;

        Score best = stationary;
        int bestX = 0;
        int bestY = 0;
        int horizontalLimit = Math.min(MAX_DX, Math.max(1, width / 12));
        int verticalLimit = Math.min(MAX_DY, Math.max(2, height / 3));
        if (stationary.average == 0f) return SampleMotion.NONE;
        // Search the full horizontal range on alternate rows, then refine locally.
        for (int dy = -verticalLimit; dy <= verticalLimit; dy += 2) {
            for (int dx = -horizontalLimit; dx <= horizontalLimit; dx++) {
                if (dx == 0 && dy == 0) continue;
                Score candidate = score(previous, current, width, height, dx, dy);
                if (candidate.features < MIN_FEATURES || candidate.coveredBands < 3) continue;
                if (candidate.average < best.average) {
                    best = candidate;
                    bestX = dx;
                    bestY = dy;
                }
            }
        }
        int coarseY = bestY;
        int refineTop = Math.max(-verticalLimit, coarseY - 1);
        int refineBottom = Math.min(verticalLimit, coarseY + 1);
        for (int dy = refineTop; dy <= refineBottom; dy++) {
            for (int dx = -horizontalLimit; dx <= horizontalLimit; dx++) {
                if (dx == bestX && dy == bestY) continue;
                Score candidate = score(previous, current, width, height, dx, dy);
                if (candidate.features < MIN_FEATURES || candidate.coveredBands < 3) continue;
                if (candidate.average < best.average) {
                    best = candidate;
                    bestX = dx;
                    bestY = dy;
                }
            }
        }
        // A detailed feed can have no correlation one row either side of the
        // true shift. Check skipped vertical offsets before rejecting motion.
        if (!material(best, stationary)) {
            for (int dy = 1 - verticalLimit; dy < verticalLimit; dy += 2) {
                if (dy >= refineTop && dy <= refineBottom) continue;
                Score candidate = score(previous, current, width, height, 0, dy);
                if (candidate.features >= MIN_FEATURES && candidate.coveredBands >= 3
                        && candidate.average < best.average) {
                    best = candidate;
                    bestX = 0;
                    bestY = dy;
                }
            }
        }
        return material(best, stationary) ? new SampleMotion(bestX, bestY, true) : SampleMotion.NONE;
    }

    private static boolean material(Score best, Score stationary) {
        // Require a material global improvement. Local GIF/video animation should not drag every
        // censor, while actual scrolling aligns edges across most of the sampled feed.
        return best.average <= 38f && best.average <= stationary.average * 0.78f;
    }

    private static Score score(
            int[] previous, int[] current, int width, int height, int dx, int dy) {
        int top = Math.max(6, 2 - dy);
        int bottom = Math.min(height - 6, height - 2 - dy);
        int left = Math.max(3, 2 - dx);
        int right = Math.min(width - 3, width - 2 - dx);
        long difference = 0L;
        int features = 0;
        int[] bands = new int[4];
        for (int y = top; y < bottom; y += 2) {
            int row = y * width;
            for (int x = left; x < right; x += 2) {
                int index = row + x;
                int value = previous[index];
                int edge = Math.abs(value - previous[index - 1])
                        + Math.abs(value - previous[index - width]);
                if (edge < EDGE_THRESHOLD) continue;
                int shifted = (y + dy) * width + x + dx;
                difference += Math.min(96, Math.abs(value - current[shifted]));
                features++;
                bands[Math.min(3, y * 4 / height)]++;
            }
        }
        int covered = 0;
        for (int count : bands) if (count >= 8) covered++;
        return new Score(features == 0 ? Float.MAX_VALUE : difference / (float) features,
                features, covered);
    }

    @Override public void close() {
        reset();
    }

    static final class Motion {
        static final Motion NONE = new Motion(0, 0);
        final int dx;
        final int dy;
        Motion(int dx, int dy) { this.dx = dx; this.dy = dy; }
        boolean moved() { return dx != 0 || dy != 0; }
    }

    static final class SampleMotion {
        static final SampleMotion NONE = new SampleMotion(0, 0, false);
        final int dx;
        final int dy;
        final boolean moved;
        SampleMotion(int dx, int dy, boolean moved) {
            this.dx = dx;
            this.dy = dy;
            this.moved = moved;
        }
    }

    private static final class Score {
        final float average;
        final int features;
        final int coveredBands;
        Score(float average, int features, int coveredBands) {
            this.average = average;
            this.features = features;
            this.coveredBands = coveredBands;
        }
    }
}
