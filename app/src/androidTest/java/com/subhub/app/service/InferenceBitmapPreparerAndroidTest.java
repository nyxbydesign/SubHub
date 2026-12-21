package com.subhub.app.service;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.SystemClock;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Arrays;

@RunWith(AndroidJUnit4.class)
public final class InferenceBitmapPreparerAndroidTest {
    private static final String TAG = "UltraPreprocessTest";

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    public void detailRasterKeepsExactPixelsAcrossAlternatingCropsAndClearsOnRelease() {
        var raster = new InferenceBitmapPreparer.ModelRaster();
        Bitmap pattern = patternedSoftware();
        Bitmap largest = null;
        try {
            for (int[] shape : new int[][]{{1344, 2992}, {1201, 565}, {761, 1217}}) {
                Bitmap source = Bitmap.createScaledBitmap(pattern, shape[0], shape[1], true);
                try {
                    for (int pass = 0; pass < 9; pass++) {
                        source.setHasAlpha(pass % 2 == 0);
                        var tile = QualityTilePlanner.selectContinuous(shape[0], shape[1], pass);
                        var expected = InferenceBitmapPreparer.prepareRegion(source, tile, 480);
                        var actual = raster.prepare(source, tile, 480);
                        assertNotSame(source, actual.bitmap);
                        try {
                            assertEquals(expected.bitmap.getWidth(), actual.bitmap.getWidth());
                            assertEquals(expected.bitmap.getHeight(), actual.bitmap.getHeight());
                            assertEquals(expected.bitmap.getDensity(), actual.bitmap.getDensity());
                            assertEquals(expected.bitmap.hasAlpha(), actual.bitmap.hasAlpha());
                            assertArrayEquals(pixels(expected.bitmap), pixels(actual.bitmap));
                            assertThrows(IllegalStateException.class, () -> raster.prepare(source, tile, 480));
                            if (largest != null && !largest.isRecycled()) assertSame(largest, actual.bitmap);
                            largest = actual.bitmap;
                            actual.bitmap.eraseColor(Color.MAGENTA);
                        } finally {
                            expected.bitmap.recycle();
                            raster.release(actual.bitmap);
                        }
                        assertArrayEquals(new int[actual.bitmap.getWidth() * actual.bitmap.getHeight()],
                                pixels(actual.bitmap));
                    }
                } finally {
                    source.recycle();
                }
            }
            var small = QualityTilePlanner.selectContinuous(pattern.getWidth(), pattern.getHeight(), 0);
            var unscaled = raster.prepare(pattern, small, 480);
            if (unscaled.bitmap != pattern) raster.release(unscaled.bitmap);
            assertFalse(pattern.isRecycled());
            raster.clear();
            assertTrue(largest.isRecycled());
        } finally {
            raster.clear();
            pattern.recycle();
        }
    }

    @Test public void ultraReadsBackModelSizedHardwareFrame() {
        Bitmap software = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888);
        new Canvas(software).drawColor(Color.rgb(74, 20, 95));
        Bitmap hardware = software.copy(Bitmap.Config.HARDWARE, false);
        assertNotNull(hardware);

        long[] fullCopyNanos = new long[5];
        long[] preparedNanos = new long[5];
        Bitmap lastPrepared = null;
        try {
            for (int index = 0; index < fullCopyNanos.length; index++) {
                long started = SystemClock.elapsedRealtimeNanos();
                Bitmap full = hardware.copy(Bitmap.Config.ARGB_8888, false);
                fullCopyNanos[index] = SystemClock.elapsedRealtimeNanos() - started;
                assertNotNull(full);
                full.recycle();

                started = SystemClock.elapsedRealtimeNanos();
                InferenceBitmapPreparer.Prepared prepared =
                        InferenceBitmapPreparer.prepare(hardware, 512, false);
                preparedNanos[index] = SystemClock.elapsedRealtimeNanos() - started;
                assertNotNull(prepared);
                if (lastPrepared != null) lastPrepared.recycle();
                lastPrepared = prepared.bitmap;
            }
            assertNotNull(lastPrepared);
            assertFalse(lastPrepared.isRecycled());
            assertEquals(Bitmap.Config.ARGB_8888, lastPrepared.getConfig());
            assertEquals(230, lastPrepared.getWidth());
            assertEquals(512, lastPrepared.getHeight());
            long fullBytes = 1080L * 2400L * 4L;
            assertTrue(lastPrepared.getAllocationByteCount() * 8L < fullBytes);

            Arrays.sort(fullCopyNanos);
            Arrays.sort(preparedNanos);
            Log.i(TAG, "median full readback=" + fullCopyNanos[2] / 1_000_000f
                    + " ms, prepared=" + preparedNanos[2] / 1_000_000f
                    + " ms, bytes=" + fullBytes + " -> "
                    + lastPrepared.getAllocationByteCount());
        } finally {
            if (lastPrepared != null && !lastPrepared.isRecycled()) lastPrepared.recycle();
            hardware.recycle();
            software.recycle();
        }
    }

    @Test public void sourceEffectsRetainTheModelSizedFrame() {
        Bitmap software = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888);
        Bitmap hardware = software.copy(Bitmap.Config.HARDWARE, false);
        assertNotNull(hardware);
        InferenceBitmapPreparer.Prepared prepared = null;
        try {
            prepared = InferenceBitmapPreparer.prepare(hardware, 512, true);
            assertNotNull(prepared);
            assertTrue(prepared.retainedSourceFrame);
            assertEquals(230, prepared.bitmap.getWidth());
            assertEquals(512, prepared.bitmap.getHeight());
        } finally {
            if (prepared != null && !prepared.bitmap.isRecycled()) prepared.bitmap.recycle();
            hardware.recycle();
            software.recycle();
        }
    }

    @Test public void oneSrgbReadbackMatchesBothOriginalPreparedImagesAndKeepsAliasOutputOwned() throws Exception {
        Bitmap software = patternedSoftware();
        Bitmap hardware = software.copy(Bitmap.Config.HARDWARE, false);
        assertNotNull(hardware);
        InferenceBitmapPreparer.SharedSrgbReadback shared =
                InferenceBitmapPreparer.shareSrgbReadback(hardware);
        assertNotNull(shared);
        Bitmap backing = null;
        Bitmap aliasOutput = null;
        try {
            assertEquals(0, shared.hardwareCopies());
            try (InferenceBitmapPreparer.SharedSrgbReadback owner = shared) {
                assertPreparedPixelsEqual(hardware, owner, 40);
                assertPreparedPixelsEqual(hardware, owner, 72);
                backing = ownedBacking(owner);

                InferenceBitmapPreparer.Prepared noOp =
                        InferenceBitmapPreparer.prepare(hardware, hardware.getHeight(), true, owner);
                assertNotNull(noOp);
                aliasOutput = noOp.bitmap;
                assertNotSame(backing, aliasOutput);
                assertTrue(noOp.retainedSourceFrame);
                assertEquals(backing.isPremultiplied(), aliasOutput.isPremultiplied());
                assertArrayEquals(pixels(backing), pixels(aliasOutput));
                assertEquals(1, owner.hardwareCopies());
                assertEquals(2, owner.reuses());
                assertEquals(1, owner.aliasCopies());
            }
            assertNotNull(backing);
            assertTrue(backing.isRecycled());
            assertFalse(aliasOutput.isRecycled());
            assertFalse(hardware.isRecycled());
        } finally {
            if (aliasOutput != null) aliasOutput.recycle();
            hardware.recycle();
            software.recycle();
        }
    }

    @Test public void consumerFailureClosesOnlyTheSharedBackingAndCannotReuseIt() throws Exception {
        Bitmap software = patternedSoftware();
        Bitmap hardware = software.copy(Bitmap.Config.HARDWARE, false);
        Bitmap otherHardware = software.copy(Bitmap.Config.HARDWARE, false);
        assertNotNull(hardware);
        assertNotNull(otherHardware);
        InferenceBitmapPreparer.SharedSrgbReadback shared =
                InferenceBitmapPreparer.shareSrgbReadback(hardware);
        assertNotNull(shared);
        Bitmap[] captured = new Bitmap[2];
        IllegalStateException failure = new IllegalStateException("consumer stopped");
        try {
            IllegalStateException actual = assertThrows(IllegalStateException.class, () -> {
                try (InferenceBitmapPreparer.SharedSrgbReadback owner = shared) {
                    InferenceBitmapPreparer.Prepared foreign =
                            InferenceBitmapPreparer.prepare(otherHardware, 40, false, owner);
                    assertNotNull(foreign);
                    try {
                        assertTrue(foreign.hardwareReadback);
                        assertEquals(0, owner.hardwareCopies());
                    } finally {
                        foreign.bitmap.recycle();
                    }
                    InferenceBitmapPreparer.Prepared prepared =
                            InferenceBitmapPreparer.prepare(hardware, 40, false, owner);
                    assertNotNull(prepared);
                    captured[0] = prepared.bitmap;
                    captured[1] = ownedBacking(owner);
                    throw failure;
                }
            });
            assertSame(failure, actual);
            assertTrue(captured[1].isRecycled());
            assertFalse(captured[0].isRecycled());
            assertFalse(hardware.isRecycled());
            assertFalse(otherHardware.isRecycled());
            assertThrows(IllegalStateException.class,
                    () -> InferenceBitmapPreparer.prepare(hardware, 40, false, shared));
            shared.close();
            assertTrue(captured[1].isRecycled());
        } finally {
            if (captured[0] != null) captured[0].recycle();
            otherHardware.recycle();
            hardware.recycle();
            software.recycle();
        }
    }

    @Test public void ocrKeepsOriginalDetailAfterFastAndQualityRelease() {
        Bitmap source = Bitmap.createBitmap(640, 1280, Bitmap.Config.ARGB_8888);
        int[] row = new int[source.getWidth()];
        for (int y = 0; y < source.getHeight(); y++) {
            for (int x = 0; x < row.length; x++) {
                row[x] = Color.rgb((x ^ y) & 255, (x * 19 + y * 5) & 255, (x * y) & 255);
            }
            source.setPixels(row, 0, row.length, 0, y, row.length, 1);
        }
        Bitmap hardware = source.copy(Bitmap.Config.HARDWARE, false);
        var slot = new java.util.concurrent.atomic.AtomicReference<Bitmap>();
        Bitmap fast = null, ocr = null, control = null;
        try {
            control = InferenceBitmapPreparer.prepare(hardware, 1024, false).bitmap;
            try (var owner = InferenceBitmapPreparer.shareSrgbReadback(hardware)) {
                fast = InferenceBitmapPreparer.prepare(hardware, 320, true, owner).bitmap;
                var text = InferenceBitmapPreparer.prepare(hardware, 1024, false, owner);
                ocr = text.bitmap;
                assertEquals(640, text.sourceWidth);
                assertEquals(1280, text.sourceHeight);
                assertEquals(512, ocr.getWidth());
                assertEquals(1024, ocr.getHeight());
                assertEquals(320, fast.getHeight());
                assertFalse(text.hardwareReadback);
                assertEquals(1, owner.hardwareCopies());
                assertEquals(1, owner.reuses());
                var quality = owner.transferToQuality(slot);
                assertNotNull(quality);
                assertNotSame(quality.pixels, ocr);
                assertEquals(1280, quality.pixels.getHeight());
                quality.close();
            }
            assertSame(null, slot.get());
            fast.recycle();
            hardware.recycle();
            assertArrayEquals(pixels(control), pixels(ocr));
        } finally {
            if (slot.get() != null) slot.get().recycle();
            if (fast != null && !fast.isRecycled()) fast.recycle();
            if (ocr != null) ocr.recycle();
            if (control != null) control.recycle();
            if (!hardware.isRecycled()) hardware.recycle();
            source.recycle();
        }
    }

    @Test public void qualityOwnsOneFullResolutionReadbackAndMatchesEveryHardwareCrop() {
        Bitmap software = patternedSoftware();
        Bitmap hardware = software.copy(Bitmap.Config.HARDWARE, false);
        var slot = new java.util.concurrent.atomic.AtomicReference<Bitmap>();
        Bitmap fast = null;
        try {
            Bitmap quality;
            InferenceBitmapPreparer.QualitySource crop;
            try (var first = InferenceBitmapPreparer.shareSrgbReadback(hardware)) {
                assertSame(null, first.transferToQuality(slot));
                fast = InferenceBitmapPreparer.prepare(hardware, 40, true, first).bitmap;
                crop = first.transferToQuality(slot);
                quality = crop.pixels;
                assertNotNull(quality);
                assertSame(quality, slot.get());
                assertNotSame(fast, quality);
                assertEquals(1, first.hardwareCopies());
                assertSame(null, first.transferToQuality(slot));
            }
            assertFalse(quality.isRecycled());
            assertEquals(software.getWidth(), quality.getWidth());
            assertEquals(software.getHeight(), quality.getHeight());
            try (var second = InferenceBitmapPreparer.shareSrgbReadback(hardware)) {
                InferenceBitmapPreparer.prepare(hardware, 40, false, second).bitmap.recycle();
                assertSame(null, second.transferToQuality(slot));
                assertSame(quality, slot.get());
            }
            for (int phase = 0; phase < 3; phase++) {
                var tile = QualityTilePlanner.selectContinuous(64, 96, phase);
                var control = InferenceBitmapPreparer.prepareRegion(hardware, tile, 72);
                var actual = InferenceBitmapPreparer.prepareRegion(quality, tile, 72);
                try {
                    assertTrue(control.hardwareReadback);
                    assertFalse(actual.hardwareReadback);
                    assertArrayEquals(pixels(control.bitmap), pixels(actual.bitmap));
                } finally {
                    control.bitmap.recycle();
                    actual.bitmap.recycle();
                }
            }
            crop.close();
            assertTrue(quality.isRecycled());
            assertSame(null, slot.get());
            assertFalse(fast.isRecycled());
            assertFalse(hardware.isRecycled());
        } finally {
            if (slot.get() != null) slot.get().recycle();
            if (fast != null) fast.recycle();
            hardware.recycle();
            software.recycle();
        }
    }

    /** Called only with the borrowed window screenshot inside its native callback. */
    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    public static void verifyWindowCopy(Bitmap hardware, android.hardware.HardwareBuffer buffer) throws Exception {
        var pool = new InferenceBitmapPreparer.WindowReadback();
        try {
            Bitmap backing;
            Bitmap ocr;
            assertSame(null, pool.forWindow(buffer,
                    android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.DISPLAY_P3)));
            try (var first = pool.forWindow(buffer, hardware.getColorSpace())) {
                assertNotNull(first);
                assertSame(null, pool.forWindow(buffer, hardware.getColorSpace()));
                assertSame(first.source(), ownedBacking(first));
                Bitmap expectedFull = hardware.copy(Bitmap.Config.ARGB_8888, false);
                try {
                    assertTrue(expectedFull.sameAs(first.source()));
                    assertEquals(expectedFull.hasAlpha(), first.source().hasAlpha());
                    assertEquals(expectedFull.getDensity(), first.source().getDensity());
                    assertEquals(expectedFull.isPremultiplied(), first.source().isPremultiplied());
                } finally { expectedFull.recycle(); }
                verifyMotionSample(hardware, first.source());
                assertPreparedPixelsEqual(hardware, first, 320);
                assertTrue(first.direct());
                backing = ownedBacking(first);
                var busy = new java.util.concurrent.atomic.AtomicReference<>(hardware);
                assertSame(null, first.transferToQuality(busy));
                ocr = InferenceBitmapPreparer.prepare(first.source(), 1024, false, first).bitmap;
                assertNotSame(backing, ocr);
                assertEquals(1, first.hardwareCopies());
                assertEquals(1, first.reuses());
            }
            try {
                assertEquals(0, backing.getPixel(0, 0) & 0x00ffffff);
                Bitmap expected = InferenceBitmapPreparer.prepare(hardware, 1024, false).bitmap;
                try { assertTrue(expected.sameAs(ocr)); } finally { expected.recycle(); }
                // Keep each model input alive while its full-resolution source is
                // cleared, borrowed again and overwritten by the next callback.
                var pending = new java.util.concurrent.atomic.AtomicReference<Bitmap>();
                for (int phase = 0; phase < 3; phase++) {
                    var tile = QualityTilePlanner.selectContinuous(backing.getWidth(), backing.getHeight(), phase);
                    var control = InferenceBitmapPreparer.prepareRegion(hardware, tile, 512);
                    try (var callback = pool.forWindow(buffer, hardware.getColorSpace());
                         var source = callback.transferToQuality(pending)) {
                        var input = InferenceBitmapPreparer.prepareRegion(source.pixels, tile, 512);
                        try {
                            assertNotSame(backing, input.bitmap);
                            source.close();
                            assertSame(null, pending.get());
                            assertEquals(0, backing.getPixel(0, 0));
                            try (var next = pool.forWindow(buffer, hardware.getColorSpace());
                                 var replacement = next.transferToQuality(pending)) {
                                assertSame(backing, replacement.pixels);
                                source.close();
                                assertSame(backing, pending.get());
                                replacement.pixels.eraseColor(android.graphics.Color.MAGENTA);
                                assertTrue(control.bitmap.sameAs(input.bitmap));
                            }
                        } finally { input.bitmap.recycle(); }
                    } finally { control.bitmap.recycle(); }
                }
                try (var second = pool.forWindow(buffer, hardware.getColorSpace())) {
                    assertPreparedPixelsEqual(hardware, second, 512);
                    assertSame(backing, ownedBacking(second));
                    var slot = new java.util.concurrent.atomic.AtomicReference<Bitmap>();
                    try (var crop = second.transferToQuality(slot)) {
                        second.close();
                        assertSame(backing, crop.pixels);
                        assertSame(backing, slot.get());
                        assertSame(null, pool.forWindow(buffer, hardware.getColorSpace()));
                        pool.clear();
                        assertFalse(backing.isRecycled());
                        for (int phase = 0; phase < 3; phase++) {
                            var tile = QualityTilePlanner.selectContinuous(backing.getWidth(), backing.getHeight(), phase);
                            var expectedTile = InferenceBitmapPreparer.prepareRegion(hardware, tile, 512);
                            var actual = InferenceBitmapPreparer.prepareRegion(crop.pixels, tile, 512);
                            try { assertTrue(expectedTile.bitmap.sameAs(actual.bitmap)); }
                            finally { expectedTile.bitmap.recycle(); actual.bitmap.recycle(); }
                        }
                    }
                    assertSame(null, slot.get());
                }
                assertTrue(backing.isRecycled());
                verifyDeferredCrop(pool, hardware, buffer);
                verifyFastOwnership(pool, hardware, buffer);
                assertFalse(hardware.isRecycled());
                assertFalse(buffer.isClosed());
            } finally { ocr.recycle(); }
        } finally { pool.clear(); }
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    private static void verifyFastOwnership(InferenceBitmapPreparer.WindowReadback pool,
            Bitmap hardware, android.hardware.HardwareBuffer buffer) throws Exception {
        var raster = new InferenceBitmapPreparer.ModelRaster();
        var slot = new java.util.concurrent.atomic.AtomicReference<Bitmap>();
        try (var callback = pool.forWindow(buffer, hardware.getColorSpace())) {
            Bitmap source = callback.source();
            Bitmap expected = InferenceBitmapPreparer.prepare(source, 416, false).bitmap;
            Bitmap first = InferenceBitmapPreparer.prepare(source, 416, false, callback, raster).bitmap;
            try {
                assertNotSame(first, source);
                assertTrue(expected.sameAs(first));
                Bitmap busy = InferenceBitmapPreparer.prepare(source, 320, false, callback, raster).bitmap;
                assertNotSame(first, busy);
                raster.release(busy);
                assertTrue(busy.isRecycled());
                assertTrue(expected.sameAs(first));
                java.util.concurrent.FutureTask<Void> done = new java.util.concurrent.FutureTask<>(() -> {
                    raster.release(first);
                    return null;
                });
                new Thread(done).start();
                done.get(2, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(0, first.getPixel(0, 0));
                var effect = InferenceBitmapPreparer.prepare(source, 416, true, callback, raster);
                assertTrue(effect.retainedSourceFrame);
                assertNotSame(first, effect.bitmap);
                try {
                    Bitmap next = InferenceBitmapPreparer.prepare(source, 320, false, callback, raster).bitmap;
                    assertSame(first, next);
                    Bitmap control = InferenceBitmapPreparer.prepare(source, 320, false).bitmap;
                    try {
                        assertTrue(control.sameAs(next));
                        raster.clear();
                        assertFalse(next.isRecycled());
                        Bitmap current = InferenceBitmapPreparer.prepare(source, 416, false, callback, raster).bitmap;
                        try (var detail = callback.transferToQuality(slot)) {
                            assertSame(source, detail.pixels);
                            raster.release(next);
                            assertTrue(next.isRecycled());
                            assertTrue(expected.sameAs(current));
                            assertTrue(expected.sameAs(effect.bitmap));
                            Bitmap detailCopy = InferenceBitmapPreparer.prepare(detail.pixels, 320, false).bitmap;
                            try { assertTrue(control.sameAs(detailCopy)); }
                            finally { detailCopy.recycle(); }
                            raster.release(current);
                            assertFalse(current.isRecycled());
                            raster.clear();
                            assertTrue(current.isRecycled());
                        }
                    } finally { control.recycle(); }
                } finally { effect.bitmap.recycle(); }
            } finally { expected.recycle(); }
        } finally { raster.clear(); }
        assertSame(null, slot.get());
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    private static void verifyDeferredCrop(InferenceBitmapPreparer.WindowReadback pool,
            Bitmap hardware, android.hardware.HardwareBuffer buffer) throws Exception {
        var slot = new java.util.concurrent.atomic.AtomicReference<Bitmap>();
        var color = hardware.getColorSpace();
        try (var first = pool.forWindow(buffer, color);
             var deferred = first.transferToQuality(slot)) {
            Bitmap original = deferred.pixels;
            assertSame(null, pool.forWindow(buffer, color, hardware));
            Bitmap extra;
            try (var callback = pool.forWindow(buffer, color, slot.get())) {
                extra = callback.source();
                assertNotSame(original, extra);
                assertTrue(original.sameAs(extra));
                assertSame(null, pool.forWindow(buffer, color, original));
                assertPreparedPixelsEqual(hardware, callback, 448);
                assertPreparedPixelsEqual(hardware, callback, 1024);
                extra.eraseColor(android.graphics.Color.MAGENTA);
                assertFalse(original.sameAs(extra));
            }
            assertEquals(0, extra.getPixel(0, 0));
            try (var next = pool.forWindow(buffer, color, original)) {
                assertSame(extra, next.source());
                assertTrue(original.sameAs(extra));
                deferred.close();
                assertTrue(original.isRecycled());
                assertSame(null, next.transferToQuality(slot));
                assertSame(null, slot.get());
                assertPreparedPixelsEqual(hardware, next, 320);
            }
            try (var next = pool.forWindow(buffer, color);
                 var held = next.transferToQuality(slot);
                 var overlapping = pool.forWindow(buffer, color, slot.get())) {
                assertSame(extra, held.pixels);
                Bitmap temporary = overlapping.source();
                pool.clear();
                overlapping.close();
                assertTrue(temporary.isRecycled());
                assertSame(null, pool.forWindow(buffer, color, held.pixels));
                assertFalse(extra.isRecycled());
            }
            assertTrue(extra.isRecycled());
            assertSame(null, slot.get());
        }
    }

    private static Bitmap patternedSoftware() {
        Bitmap source = Bitmap.createBitmap(64, 96, Bitmap.Config.ARGB_8888);
        int[] pattern = new int[64 * 96];
        for (int row = 0; row < 96; row++) {
            for (int column = 0; column < 64; column++) {
                pattern[row * 64 + column] = Color.argb((row + column) % 256,
                        row * 9 % 256, column * 13 % 256, (row * column) % 256);
            }
        }
        source.setPixels(pattern, 0, 64, 0, 0, 64, 96);
        return source;
    }

    private static void verifyMotionSample(Bitmap hardware, Bitmap direct) throws Exception {
        var request = new CaptureCamera.Request(1, 2, 3, 100, new CaptureCamera().pose());
        var estimators = new ScrollFrameMotionEstimator[] {
                new ScrollFrameMotionEstimator(), new ScrollFrameMotionEstimator() };
        var pixels = ScrollFrameMotionEstimator.class.getDeclaredField("pixels");
        pixels.setAccessible(true);
        var samples = new long[2][6];
        try {
            for (int i = 0; i < samples[0].length; i++) {
                var time = CaptureTimeReference.accessibility(true, 100, 110 + i, 125);
                for (int j = 0; j < estimators.length; j++) {
                    int lane = (i + j) % 2;
                    var estimator = estimators[lane];
                    long start = System.nanoTime();
                    var motion = estimator.update(lane == 0 ? hardware : direct, estimator.sampleEpoch(),
                            request, CaptureViewport.FULL, time);
                    samples[lane][i] = (System.nanoTime() - start) / 1000;
                    assertFalse(motion.moved());
                }
                assertArrayEquals((int[]) pixels.get(estimators[0]), (int[]) pixels.get(estimators[1]));
            }
            Log.i(TAG, "MOTION_SAMPLE hardwareUs=" + Arrays.toString(samples[0])
                    + " sharedUs=" + Arrays.toString(samples[1]));
        } finally {
            for (var estimator : estimators) estimator.close();
        }
    }

    private static void assertPreparedPixelsEqual(Bitmap hardware,
            InferenceBitmapPreparer.SharedSrgbReadback shared, int resolution) {
        InferenceBitmapPreparer.Prepared expected = InferenceBitmapPreparer.prepare(hardware, resolution, false);
        InferenceBitmapPreparer.Prepared actual = null;
        try {
            assertNotNull(expected);
            actual = InferenceBitmapPreparer.prepare(shared.source(), resolution, false, shared);
            assertNotNull(actual);
            assertEquals(expected.bitmap.getWidth(), actual.bitmap.getWidth());
            assertEquals(expected.bitmap.getHeight(), actual.bitmap.getHeight());
            assertEquals(expected.bitmap.getColorSpace(), actual.bitmap.getColorSpace());
            assertEquals(expected.bitmap.isPremultiplied(), actual.bitmap.isPremultiplied());
            assertArrayEquals(pixels(expected.bitmap), pixels(actual.bitmap));
        } finally {
            if (expected != null) expected.bitmap.recycle();
            if (actual != null) actual.bitmap.recycle();
        }
    }

    private static int[] pixels(Bitmap bitmap) {
        int width = bitmap.getWidth(), height = bitmap.getHeight();
        int[] values = new int[width * height];
        bitmap.getPixels(values, 0, width, 0, 0, width, height);
        return values;
    }

    private static Bitmap ownedBacking(InferenceBitmapPreparer.SharedSrgbReadback shared) throws Exception {
        java.lang.reflect.Field field = InferenceBitmapPreparer.SharedSrgbReadback.class.getDeclaredField("backing");
        field.setAccessible(true);
        return (Bitmap) field.get(shared);
    }

    @Test public void portraitQualityTilePreservesAdditionalHorizontalPixels() {
        Bitmap software = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888);
        new Canvas(software).drawColor(Color.rgb(35, 80, 120));
        Bitmap hardware = software.copy(Bitmap.Config.HARDWARE, false);
        assertNotNull(hardware);
        InferenceBitmapPreparer.Prepared prepared = null;
        try {
            QualityTilePlanner.Tile tile = QualityTilePlanner.select(1080, 2400, 0L);
            prepared = InferenceBitmapPreparer.prepareRegion(hardware, tile, 512);
            assertNotNull(prepared);
            assertEquals(281, prepared.bitmap.getWidth());
            assertEquals(512, prepared.bitmap.getHeight());
            assertTrue(prepared.bitmap.getWidth() > 230);
            assertEquals(Bitmap.Config.ARGB_8888, prepared.bitmap.getConfig());
        } finally {
            if (prepared != null && !prepared.bitmap.isRecycled()) prepared.bitmap.recycle();
            hardware.recycle();
            software.recycle();
        }
    }

    @Test public void comparesSingleTransformAndTwoStageQualityTileReadback() {
        Bitmap software = Bitmap.createBitmap(1344, 2992, Bitmap.Config.ARGB_8888);
        new Canvas(software).drawColor(Color.rgb(55, 40, 95));
        Bitmap hardware = software.copy(Bitmap.Config.HARDWARE, false);
        assertNotNull(hardware);
        QualityTilePlanner.Tile tile = QualityTilePlanner.select(1344, 2992, 0L);
        long[] singleTransform = new long[7];
        long[] twoStage = new long[7];
        try {
            for (int index = 0; index < singleTransform.length; index++) {
                long started = SystemClock.elapsedRealtimeNanos();
                InferenceBitmapPreparer.Prepared prepared =
                        InferenceBitmapPreparer.prepareRegion(hardware, tile, 512);
                singleTransform[index] = SystemClock.elapsedRealtimeNanos() - started;
                assertNotNull(prepared);
                prepared.bitmap.recycle();

                started = SystemClock.elapsedRealtimeNanos();
                Bitmap alternative = prepareRegionTwoStage(hardware, tile, 512);
                twoStage[index] = SystemClock.elapsedRealtimeNanos() - started;
                assertNotNull(alternative);
                alternative.recycle();
            }
            Arrays.sort(singleTransform);
            Arrays.sort(twoStage);
            Log.i(TAG, "quality tile median singleTransform="
                    + singleTransform[singleTransform.length / 2] / 1_000_000f
                    + " ms, twoStage="
                    + twoStage[twoStage.length / 2] / 1_000_000f + " ms");
        } finally {
            hardware.recycle();
            software.recycle();
        }
    }

    private static Bitmap prepareRegionTwoStage(
            Bitmap source,
            QualityTilePlanner.Tile tile,
            int inferenceResolution) {
        Bitmap cropped = null;
        Bitmap scaled = null;
        Bitmap readable = null;
        try {
            int[] dimensions = InferenceBitmapPreparer.targetDimensions(
                    tile.width(), tile.height(), inferenceResolution);
            cropped = Bitmap.createBitmap(
                    source, tile.left(), tile.top(), tile.width(), tile.height());
            scaled = Bitmap.createScaledBitmap(
                    cropped, dimensions[0], dimensions[1], true);
            readable = scaled.getConfig() == Bitmap.Config.HARDWARE
                    ? scaled.copy(Bitmap.Config.ARGB_8888, false) : scaled;
            if (readable == scaled) scaled = null;
            return readable;
        } finally {
            if (scaled != null && scaled != cropped && !scaled.isRecycled()) scaled.recycle();
            if (cropped != null && cropped != source && !cropped.isRecycled()) cropped.recycle();
        }
    }
}
