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
    private static final float MAX_ERROR_RATIO = 0.78f;

    private final int[] pixels = new int[SAMPLE_WIDTH * SAMPLE_HEIGHT];
    private final Features features = new Features(SAMPLE_WIDTH, SAMPLE_HEIGHT);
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
            // Sample the original window, never a detector-sized intermediate. When FAST
            // already owns a software copy, this also avoids a hardware bitmap round trip.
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
        SampleMotion sampleMotion = estimate(previous, current, SAMPLE_WIDTH, SAMPLE_HEIGHT, features);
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
                || previous.length / width < height || current.length / width < height) {
            return SampleMotion.NONE;
        }
        return estimate(previous, current, width, height, new Features(width, height));
    }

    private static SampleMotion estimate(int[] previous, int[] current, int width, int height,
            Features features) {
        if (java.util.Arrays.equals(previous, current)) return SampleMotion.NONE;
        int horizontal = Math.min(MAX_DX, Math.max(1, width / 12));
        int vertical = Math.min(MAX_DY, Math.max(2, height / 3));
        float stationary = features.collect(previous, current, width, height, horizontal);
        if (stationary == 0) return SampleMotion.NONE;

        // Both directions and both row phases compete on the same features. An
        // apparently perfect translation can have a second, equally good origin.
        float best = Float.POSITIVE_INFINITY;
        float limit = Math.min(38f, stationary * MAX_ERROR_RATIO);
        int bestX = 0, bestY = 0;
        int stride = horizontal * 2 + 1;
        java.util.Arrays.fill(features.cost, Float.POSITIVE_INFINITY);
        for (int step = 0; step <= vertical * 2; step++) {
            int dy = (step + 1) / 2 * (step % 2 == 0 ? 1 : -1);
            int top = Math.max(6, 2 - dy), bottom = Math.min(height - 6, height - 2 - dy);
            int lo = features.start[top], hi = features.start[bottom];
            if (hi - lo < MIN_FEATURES || !features.spansFeed(lo, hi, height)) continue;
            for (int dx = -horizontal; dx <= horizontal; dx++) {
                if (dx == 0 && dy == 0) continue;
                float cost = features.score(previous, current, lo, hi, dy * width + dx, limit);
                features.cost[(dy + vertical) * stride + dx + horizontal] = cost;
                if (cost < best) {
                    best = cost;
                    bestX = dx;
                    bestY = dy;
                    limit = Math.min(limit, best / MAX_ERROR_RATIO);
                }
            }
        }
        if (!Float.isFinite(best)) return SampleMotion.NONE;
        // A displacement between rows can support either neighboring integer.
        // Only a second peak outside that neighborhood contradicts the match.
        for (int y = -vertical; y <= vertical; y++) {
            for (int x = -horizontal; x <= horizontal; x++) {
                if (Math.abs(x - bestX) <= 1 && Math.abs(y - bestY) <= 1) continue;
                float alternative = features.cost[(y + vertical) * stride + x + horizontal];
                if (best >= alternative * MAX_ERROR_RATIO) return SampleMotion.NONE;
            }
        }
        if (!features.improvesOverlap(previous, current, width, height, bestX, bestY)) return SampleMotion.NONE;
        return new SampleMotion(bestX, bestY, true);
    }

    private static final class Features {
        final int[] index;
        final int[] start;
        final float[] cost = new float[(2 * MAX_DX + 1) * (2 * MAX_DY + 1)];

        Features(int width, int height) {
            index = new int[width * height];
            start = new int[height + 1];
        }

        // Keep the same columns across displacements, excluding the destination
        // border even at maximum horizontal travel. The source rows stay ordered.
        float collect(int[] previous, int[] current, int width, int height, int horizontal) {
            int n = 0, sampled = 0;
            long still = 0;
            int margin = horizontal + 2;
            for (int y = 0; y < height; y++) {
                start[y] = n;
                if (y < 6 || y >= height - 6) continue;
                for (int x = margin; x < width - margin; x++) {
                    int i = y * width + x;
                    int value = previous[i];
                    if (Math.abs(value - previous[i - 1]) + Math.abs(value - previous[i - width])
                            < EDGE_THRESHOLD) continue;
                    index[n++] = i;
                    // Preserve the minimum support on the original two-pixel grid.
                    if ((x & 1) == 1 && (y & 1) == 0) sampled++;
                    still += Math.min(96, Math.abs(value - current[i]));
                }
            }
            start[height] = n;
            return sampled < MIN_FEATURES ? 0f : still / (float) n;
        }

        boolean spansFeed(int lo, int hi, int height) {
            int covered = 0;
            for (int band = 1; band <= 4; band++) {
                int end = Math.min(hi, start[(band * height + 3) / 4]);
                if (end - lo >= 8) covered++;
                lo = Math.max(lo, end);
            }
            return covered >= 3;
        }

        float score(int[] previous, int[] current, int lo, int hi, int offset, float limit) {
            long sum = 0;
            // The sum can only grow. Stop once this shift cannot even be a rival.
            float bound = limit * (hi - lo);
            for (int j = lo; j < hi; j++) {
                int i = index[j];
                sum += Math.min(96, Math.abs(previous[i] - current[i + offset]));
                if (sum > bound) return Float.POSITIVE_INFINITY;
            }
            return sum / (float) (hi - lo);
        }

        // Cropping away a changing banner must not look like a moving page.
        boolean improvesOverlap(int[] previous, int[] current, int width, int height, int dx, int dy) {
            int shift = dy * width + dx;
            int lo = start[Math.max(6, 2 - dy)], hi = start[Math.min(height - 6, height - 2 - dy)];
            for (int band = 1; band <= 4; band++) {
                int end = Math.min(hi, start[(band * height + 3) / 4]);
                if (end - lo >= 8) {
                    long source = 0, destination = 0, residual = 0;
                    for (int j = lo; j < end; j++) {
                        int i = index[j], target = i + shift;
                        residual += Math.min(96, Math.abs(previous[i] - current[target]));
                        source += Math.min(96, Math.abs(previous[i] - current[i]));
                        destination += Math.min(96, Math.abs(previous[target] - current[target]));
                    }
                    long stationary = Math.min(source, destination);
                    if (stationary > 0 && residual <= stationary * MAX_ERROR_RATIO) return true;
                }
                lo = Math.max(lo, end);
            }
            return false;
        }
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

}
