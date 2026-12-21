package com.subhub.app.service;

import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Matrix;
import android.hardware.HardwareBuffer;
import java.util.concurrent.atomic.AtomicReference;

/** Converts a hardware screenshot into the smallest software bitmap needed by ONNX. */
public final class InferenceBitmapPreparer {
    // At most one frame-local 32 MiB ARGB backing; larger sources retain the old short lifetime.
    private static final long MAX_SHARED_SOURCE_PIXELS = 8_388_608L;

    private InferenceBitmapPreparer() {}

    private static boolean isSrgbHardware(Bitmap source) {
        return source.getConfig() == Bitmap.Config.HARDWARE
                && ColorSpace.get(ColorSpace.Named.SRGB).equals(source.getColorSpace());
    }

    static SharedSrgbReadback shareSrgbReadback(Bitmap source) {
        if (source == null || source.isRecycled() || !isSrgbHardware(source)
                || (long) source.getWidth() * source.getHeight() > MAX_SHARED_SOURCE_PIXELS) return null;
        return new SharedSrgbReadback(source, null, 0L);
    }

    static Prepared prepare(Bitmap source, int inferenceResolution, boolean retainSourceFrame,
            SharedSrgbReadback shared) {
        return prepare(source, inferenceResolution, retainSourceFrame, shared, null);
    }

    static Prepared prepare(Bitmap source, int inferenceResolution, boolean retainSourceFrame,
            SharedSrgbReadback shared, ModelRaster fastRaster) {
        if (shared != null && shared.source == source && !source.isRecycled()) {
            return shared.prepare(inferenceResolution, retainSourceFrame, fastRaster);
        }
        return prepare(source, inferenceResolution, retainSourceFrame);
    }

    /** One serial callback, one asynchronous crop and at most one cleared idle bitmap. */
    static final class WindowReadback {
        private Bitmap idle, crop;
        private boolean borrowed, callbackOnly, retiring;

        private static final class Native {
            static final boolean available = load();
            private static boolean load() {
                try { System.loadLibrary("subhub_window"); return true; }
                catch (UnsatisfiedLinkError unavailable) { return false; }
            }
        }

        @androidx.annotation.RequiresApi(34)
        SharedSrgbReadback forWindow(HardwareBuffer buffer, ColorSpace colorSpace) {
            return forWindow(buffer, colorSpace, null);
        }

        @androidx.annotation.RequiresApi(34)
        SharedSrgbReadback forWindow(HardwareBuffer buffer, ColorSpace colorSpace, Bitmap pendingCrop) {
            if (buffer == null || buffer.isClosed() || buffer.getLayers() != 1
                    || buffer.getFormat() != HardwareBuffer.RGBA_8888
                    || (long) buffer.getWidth() * buffer.getHeight() > 4_194_304L
                    || (buffer.getUsage() & HardwareBuffer.USAGE_PROTECTED_CONTENT) != 0
                    || (buffer.getUsage() & HardwareBuffer.USAGE_CPU_READ_RARELY) == 0
                    || (buffer.getUsage() & HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE) == 0
                    || !ColorSpace.get(ColorSpace.Named.SRGB).equals(colorSpace)
                    || !Native.available) return null;
            long started = System.nanoTime();
            Bitmap pixels;
            synchronized (this) {
                if (borrowed || (crop != null && (retiring || crop != pendingCrop))) return null;
                // The callback cannot relinquish a second bitmap to QUALITY, even if
                // the pending source is retired while this copy is being prepared.
                callbackOnly = crop != null;
                borrowed = true;
                retiring = false;
                pixels = idle;
                idle = null;
            }
            boolean copied = false;
            try {
                int w = buffer.getWidth(), h = buffer.getHeight();
                if (pixels != null && (pixels.getWidth() != w || pixels.getHeight() != h)) {
                    pixels.recycle();
                    pixels = null;
                }
                if (pixels == null) pixels = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                int status = copyWindow(buffer, pixels);
                if (status >= 7) throw new IllegalStateException("Window readback unlock failed");
                if (status != 0) return null;
                SharedSrgbReadback owner = new SharedSrgbReadback(pixels, this, System.nanoTime() - started);
                copied = true;
                return owner;
            } finally {
                if (!copied) {
                    try { if (pixels != null) pixels.recycle(); }
                    finally { synchronized (this) { borrowed = false; } }
                }
            }
        }

        private synchronized boolean handoff(Bitmap pixels, AtomicReference<Bitmap> slot) {
            if (!borrowed || callbackOnly || retiring || crop != null
                    || !slot.compareAndSet(null, pixels)) return false;
            crop = pixels;
            borrowed = false;
            return true;
        }

        private void release(Bitmap pixels) {
            boolean cleared = false;
            try {
                pixels.eraseColor(0);
                cleared = true;
            } finally {
                synchronized (this) {
                    if (pixels == crop) crop = null;
                    else borrowed = false;
                    // A clear blocks new leases through the last outstanding return.
                    if (cleared && !retiring && !borrowed && idle == null) idle = pixels;
                    else pixels.recycle();
                }
            }
        }

        synchronized void clear() {
            retiring = true;
            if (idle != null) idle.recycle();
            idle = null;
        }
    }

    private static native int copyWindow(HardwareBuffer source, Bitmap destination);

    /** A detail crop can outlive its screenshot callback, including during suspension. */
    static final class QualitySource implements AutoCloseable {
        final Bitmap pixels;
        private final WindowReadback window;
        private AtomicReference<Bitmap> slot;

        private QualitySource(Bitmap pixels, WindowReadback window, AtomicReference<Bitmap> slot) {
            this.pixels = pixels;
            this.window = window;
            this.slot = slot;
        }

        @Override public synchronized void close() {
            if (slot == null) return;
            try {
                if (window == null) pixels.recycle();
                else window.release(pixels);
            } finally {
                slot.compareAndSet(pixels, null);
                slot = null;
            }
        }
    }

    /** The callback owns the backing until close or explicit handoff to a single quality frame. */
    static final class SharedSrgbReadback implements AutoCloseable {
        private final Bitmap source;
        private Bitmap backing;
        private boolean attempted;
        private boolean closed;
        private int hardwareCopies;
        private int reuses;
        private int aliasCopies;

        private final WindowReadback window;
        private final long windowCopyNanos;

        private SharedSrgbReadback(Bitmap source, WindowReadback window, long windowCopyNanos) {
            this.source = source;
            this.window = window;
            this.windowCopyNanos = windowCopyNanos;
            if (window != null) {
                backing = source;
                hardwareCopies = 1;
            }
        }

        boolean direct() { return window != null; }

        Bitmap source() {
            if (closed) throw new IllegalStateException("Frame readback is closed");
            return source;
        }

        int hardwareCopies() { return hardwareCopies; }
        int reuses() { return reuses; }
        int aliasCopies() { return aliasCopies; }

        private Prepared prepare(int inferenceResolution, boolean retainSourceFrame, ModelRaster fastRaster) {
            if (closed) throw new IllegalStateException("Frame readback is closed");
            boolean reusing = attempted;
            attempted = true;
            long copyNanos = reusing ? 0L : windowCopyNanos;
            if (backing == null) {
                if (reusing) return InferenceBitmapPreparer.prepare(source, inferenceResolution, retainSourceFrame);
                long started = System.nanoTime();
                backing = source.copy(Bitmap.Config.ARGB_8888, false);
                copyNanos = System.nanoTime() - started;
                if (backing == null) return null;
                hardwareCopies++;
            }

            // The display owns effect frames past inference. Only model-only pixels may
            // return to the capture worker, and only after their consumer releases them.
            Prepared prepared = direct() && !retainSourceFrame && fastRaster != null
                    ? fastRaster.tryFullFrame(backing, inferenceResolution) : null;
            if (prepared == null) {
                prepared = InferenceBitmapPreparer.prepare(backing, inferenceResolution, retainSourceFrame);
            }
            if (prepared == null) return null;
            Bitmap owned = prepared.bitmap;
            if (owned == backing) {
                // createScaledBitmap can return its source for a no-op size. The callback
                // retains the backing, while the returned bitmap can outlive the callback.
                owned = backing.copy(Bitmap.Config.ARGB_8888, false);
                if (owned == null || owned == backing) return null;
                aliasCopies++;
            }
            if (reusing) reuses++;
            return new Prepared(owned, prepared.sourceWidth, prepared.sourceHeight,
                    prepared.retainedSourceFrame, prepared.scaleNanos,
                    prepared.readbackNanos + copyNanos, !reusing);
        }

        // A running crop and a pending replacement may overlap. Only one can retain
        // a software source across callbacks. The other keeps its hardware buffer.
        QualitySource transferToQuality(AtomicReference<Bitmap> slot) {
            Bitmap owned = backing;
            if (closed || owned == null || owned.getAllocationByteCount() > 16 * 1024 * 1024) return null;
            boolean transferred = direct() ? window.handoff(owned, slot) : slot.compareAndSet(null, owned);
            if (!transferred) return null;
            backing = null;
            closed = true;
            reuses++;
            return new QualitySource(owned, window, slot);
        }

        @Override public void close() {
            closed = true;
            Bitmap owned = backing;
            backing = null;
            if (owned == null) return;
            if (direct()) window.release(owned);
            else owned.recycle();
        }
    }

    public static Prepared prepare(Bitmap source, int inferenceResolution, boolean retainSourceFrame) {
        if (source == null || source.isRecycled()
                || source.getWidth() <= 0 || source.getHeight() <= 0) return null;
        int sourceWidth = source.getWidth();
        int sourceHeight = source.getHeight();
        int[] dimensions = targetDimensions(
                sourceWidth, sourceHeight, inferenceResolution);
        Bitmap scaled = null;
        Bitmap readable = null;
        Bitmap readbackSource = null;
        try {
            // Bitmap's hardware createScaledBitmap path can read the entire source to software,
            // scale it, then upload the result back to hardware. Avoid that extra round trip for
            // ordinary sRGB screenshots. Other color spaces retain the original conversion order.
            boolean directReadback = isSrgbHardware(source);
            long readbackNanos = 0L;
            if (directReadback) {
                long started = System.nanoTime();
                readbackSource = source.copy(Bitmap.Config.ARGB_8888, false);
                readbackNanos = System.nanoTime() - started;
                if (readbackSource == null) return null;
            }
            long scaleStartedNanos = System.nanoTime();
            scaled = Bitmap.createScaledBitmap(
                    readbackSource != null ? readbackSource : source,
                    dimensions[0], dimensions[1], true);
            long scaleFinishedNanos = System.nanoTime();
            boolean hardwareReadback = directReadback
                    || scaled.getConfig() == Bitmap.Config.HARDWARE;
            readable = scaled.getConfig() == Bitmap.Config.HARDWARE
                    ? scaled.copy(Bitmap.Config.ARGB_8888, false) : scaled;
            long readbackFinishedNanos = System.nanoTime();
            readbackNanos += readbackFinishedNanos - scaleFinishedNanos;
            if (readable == null) return null;
            Bitmap owned = readable;
            if (owned == readbackSource) readbackSource = null;
            if (owned == scaled) scaled = null;
            readable = null;
            // Retain only model-sized pixels for effects; the full-size temporary readback is
            // released below rather than kept alive with the inference frame.
            return new Prepared(owned, sourceWidth, sourceHeight, retainSourceFrame,
                    scaleFinishedNanos - scaleStartedNanos,
                    readbackNanos, hardwareReadback);
        } finally {
            if (readable != null && readable != scaled && !readable.isRecycled()) {
                readable.recycle();
            }
            if (scaled != null && scaled != source && scaled != readable
                    && !scaled.isRecycled()) scaled.recycle();
            if (readbackSource != null && !readbackSource.isRecycled()) readbackSource.recycle();
        }
    }

    /** One serial producer per lane. Its consumer may release from a different thread. */
    static final class ModelRaster {
        private Bitmap idle;
        private volatile Bitmap leased;
        private long generation;

        Prepared tryFullFrame(Bitmap source, int resolution) {
            if (leased != null) return null;
            return prepare(source, QualityTilePlanner.selectContinuous(
                    source.getWidth(), source.getHeight(), 0), resolution);
        }

        Prepared prepare(Bitmap source, QualityTilePlanner.Tile tile, int resolution) {
            if (leased != null) throw new IllegalStateException("Model raster still in use");
            if (android.os.Build.VERSION.SDK_INT < 34 || source == null || source.isRecycled()
                    || source.getConfig() != Bitmap.Config.ARGB_8888 || source.hasGainmap()
                    || !ColorSpace.get(ColorSpace.Named.SRGB).equals(source.getColorSpace())
                    || (source.hasAlpha() && !source.isPremultiplied()) || tile == null
                    || tile.right() > source.getWidth() || tile.bottom() > source.getHeight()
                    || resolution < 32 || resolution > 640
                    || Math.max(tile.width(), tile.height()) <= resolution) {
                return prepareRegion(source, tile, resolution);
            }
            int[] size = targetDimensions(tile.width(), tile.height(), resolution);
            Bitmap target;
            long owner;
            synchronized (this) {
                owner = generation;
                target = idle;
                idle = null;
            }
            if (target != null && target.getAllocationByteCount() < size[0] * size[1] * 4) {
                target.recycle();
                target = null;
            }
            long start = System.nanoTime();
            boolean prepared = false;
            try {
                if (target == null) target = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888);
                else target.reconfigure(size[0], size[1], Bitmap.Config.ARGB_8888);
                target.setDensity(source.getDensity());
                target.setHasAlpha(source.hasAlpha());
                // Match the filtered source-rectangle transform used by Bitmap.createBitmap.
                android.graphics.Canvas canvas = new android.graphics.Canvas(target);
                try {
                    canvas.scale(size[0] / (float) tile.width(), size[1] / (float) tile.height());
                    canvas.drawBitmap(source, new android.graphics.Rect(tile.left(), tile.top(),
                                    tile.right(), tile.bottom()),
                            new android.graphics.RectF(0, 0, tile.width(), tile.height()),
                            new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
                } finally {
                    canvas.setBitmap(null);
                }
                Prepared result = new Prepared(target, tile.width(), tile.height(), false,
                        System.nanoTime() - start, 0L, false);
                synchronized (this) {
                    if (generation == owner) leased = target;
                }
                prepared = true;
                return result;
            } finally {
                if (target != null && !prepared) target.recycle();
            }
        }

        /** Only independent outputs reach this method. A no-op resize stays with the source. */
        void release(Bitmap output) {
            if (output != leased) {
                if (!output.isRecycled()) output.recycle();
                return;
            }
            boolean cleared = false;
            boolean retained = false;
            try {
                output.setHasAlpha(true);
                output.eraseColor(0);
                cleared = true;
            } finally {
                synchronized (this) {
                    if (output == leased) {
                        if (cleared) {
                            idle = output;
                            retained = true;
                        }
                        leased = null;
                    }
                }
                if (!retained) output.recycle();
            }
        }

        synchronized void clear() {
            // Outstanding frames still belong to their consumers. Their eventual return
            // must recycle only their own pixels, never repopulate a later activation.
            generation++;
            leased = null;
            if (idle != null) idle.recycle();
            idle = null;
        }
    }

    static Prepared prepareRegion(
            Bitmap source,
            QualityTilePlanner.Tile tile,
            int inferenceResolution) {
        if (tile == null) return null;
        return prepareRegion(source, tile.left(), tile.top(), tile.width(), tile.height(),
                inferenceResolution);
    }

    public static Prepared prepareRegion(Bitmap source, int left, int top, int width, int height,
                                  int inferenceResolution) {
        if (source == null || source.isRecycled() || left < 0 || top < 0
                || width <= 0 || height <= 0 || left > source.getWidth()
                || top > source.getHeight() || width > source.getWidth() - left
                || height > source.getHeight() - top) return null;
        if (left == 0 && top == 0 && width == source.getWidth()
                && height == source.getHeight()) return prepare(source, inferenceResolution, false);
        Bitmap transformed = null;
        Bitmap readable = null;
        Bitmap readbackSource = null;
        try {
            int[] dimensions = targetDimensions(
                    width, height, inferenceResolution);
            boolean directReadback = source.getConfig() == Bitmap.Config.HARDWARE
                    && ColorSpace.get(ColorSpace.Named.SRGB).equals(source.getColorSpace());
            long readbackNanos = 0L;
            if (directReadback) {
                long started = System.nanoTime();
                readbackSource = source.copy(Bitmap.Config.ARGB_8888, false);
                readbackNanos = System.nanoTime() - started;
                if (readbackSource == null) return null;
            }
            // Crop/scale the software readback without the hardware API's upload/readback loop.
            // Wide-gamut sources keep the existing conversion order for pixel compatibility.
            Matrix transform = new Matrix();
            transform.setScale(
                    dimensions[0] / (float) width,
                    dimensions[1] / (float) height);
            long scaleStartNanos = System.nanoTime();
            transformed = Bitmap.createBitmap(
                    readbackSource != null ? readbackSource : source, left, top, width, height,
                    transform, true);
            long scaleEndNanos = System.nanoTime();
            boolean hardwareReadback = directReadback
                    || transformed.getConfig() == Bitmap.Config.HARDWARE;
            readable = transformed.getConfig() == Bitmap.Config.HARDWARE
                    ? transformed.copy(Bitmap.Config.ARGB_8888, false) : transformed;
            readbackNanos += System.nanoTime() - scaleEndNanos;
            if (readable == null) return null;
            Bitmap owned = readable;
            if (owned == readbackSource) readbackSource = null;
            if (owned == transformed) transformed = null;
            readable = null;
            return new Prepared(owned, width, height, false,
                    scaleEndNanos - scaleStartNanos, readbackNanos, hardwareReadback);
        } finally {
            if (readable != null && readable != transformed && !readable.isRecycled()) {
                readable.recycle();
            }
            if (transformed != null && transformed != source && !transformed.isRecycled()) {
                transformed.recycle();
            }
            if (readbackSource != null && !readbackSource.isRecycled()) readbackSource.recycle();
        }
    }

    static int[] targetDimensions(int width, int height, int inferenceResolution) {
        int safeWidth = Math.max(1, width);
        int safeHeight = Math.max(1, height);
        int targetMaximum = Math.max(32,
                Math.min(Math.max(safeWidth, safeHeight), inferenceResolution));
        float scale = targetMaximum / (float) Math.max(safeWidth, safeHeight);
        return new int[]{
                Math.max(1, Math.round(safeWidth * scale)),
                Math.max(1, Math.round(safeHeight * scale))
        };
    }

    public static final class Prepared {
        public final Bitmap bitmap;
        public final int sourceWidth;
        public final int sourceHeight;
        public final boolean retainedSourceFrame;
        public final long scaleNanos;
        public final long readbackNanos;
        public final boolean hardwareReadback;

        Prepared(Bitmap bitmap, int sourceWidth, int sourceHeight,
                boolean retainedSourceFrame) {
            this(bitmap, sourceWidth, sourceHeight, retainedSourceFrame, 0L, 0L, false);
        }

        Prepared(Bitmap bitmap, int sourceWidth, int sourceHeight,
                boolean retainedSourceFrame, long scaleNanos, long readbackNanos,
                boolean hardwareReadback) {
            this.bitmap = bitmap;
            this.sourceWidth = sourceWidth;
            this.sourceHeight = sourceHeight;
            this.retainedSourceFrame = retainedSourceFrame;
            this.scaleNanos = scaleNanos;
            this.readbackNanos = readbackNanos;
            this.hardwareReadback = hardwareReadback;
        }
    }
}
