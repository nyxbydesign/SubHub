package com.subhub.app.detection;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.detection.DetectionEngine.LegacyFastScope;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class LegacyFastInputReuseAndroidTest {
    private static Object buffer(DetectionEngine engine, String name) throws Exception {
        var field = DetectionEngine.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(engine);
    }

    @Test public void exactArgbComparisonIncludesLastBlockAndAlpha() {
        var random = new java.util.Random(712);
        for (int length : new int[]{1, 1023, 1024, 1025, 160 * 320, 192 * 416, 480 * 480, 512 * 512}) {
            int[] first = new int[length];
            for (int i = 0; i < length; i++) first[i] = random.nextInt();
            int[] second = first.clone();
            assertTrue(DetectionEngine.sameModelPixels(first, second));
            assertTrue(DetectionEngine.equalArgb(first, second));
            for (int position : new int[]{0, length / 2, length - 1, Math.min(1024, length - 1)}) {
                for (int bit : new int[]{1, 256, 65536, 1 << 24, Integer.MIN_VALUE}) {
                    second[position] ^= bit;
                    assertFalse(DetectionEngine.equalArgb(first, second));
                    second[position] ^= bit;
                }
            }
            org.junit.Assert.assertArrayEquals(first, second);
        }
        assertFalse(DetectionEngine.equalArgb(null, new int[1]));
        assertFalse(DetectionEngine.equalArgb(new int[0], new int[0]));
        assertFalse(DetectionEngine.equalArgb(new int[3], new int[2]));
        int[] oversized = new int[512 * 512 + 1];
        assertFalse(DetectionEngine.equalArgb(oversized, oversized));
    }

    @Test public void settledQualityChecksBothCropsAndCancellationBeforeReuse() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        DetectorConfig config = DetectorConfig.builder().inferenceResolution(480).build();
        Bitmap image = Bitmap.createBitmap(263, 480, Bitmap.Config.ARGB_8888);
        try (var engine = new DetectionEngine(context, config, false)) {
            engine.initializeForProvider("NNAPI");
            var top = new DetectionEngine.QualityScope(5, 7, 3, 10, 1344, 2992, 0, 0);
            var bottom = new DetectionEngine.QualityScope(5, 7, 3, 10, 1344, 2992, 0, 539);
            for (int pass = 0; pass < 3; pass++) {
                for (var scope : java.util.List.of(top, bottom)) {
                    image.eraseColor(scope == top ? Color.BLUE : Color.GREEN);
                    engine.detectQualityCrop(image, 1344, 2453, () -> false, scope, () -> true);
                    assertEquals(pass == 2, engine.wasLastRunReused());
                }
            }
            var polls = new java.util.concurrent.atomic.AtomicInteger();
            engine.detectQualityCrop(image, 1344, 2453, () -> polls.incrementAndGet() >= 2, bottom, () -> true);
            assertTrue(engine.wasLastRunCancelled());
            assertFalse(engine.wasLastRunReused());
            image.setPixel(10, 10, Color.RED);
            engine.detectQualityCrop(image, 1344, 2453, () -> false, bottom, () -> true);
            assertFalse(engine.wasLastRunReused());
            image.eraseColor(Color.BLUE);
            engine.invalidateModelInputs();
            engine.detectQualityCrop(image, 1344, 2453, () -> false, top, () -> true);
            assertFalse(engine.wasLastRunReused());
        } finally { image.recycle(); }
    }

    @Test public void rectangularFastAllocatesOnlyUsedStorageAndMatchesFallback() throws Exception {
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var config = DetectorConfig.builder().inferenceResolution(320).build();
        var engine = new DetectionEngine(context, config, true);
        try (engine) {
            engine.initializeForProvider("CPU");
            assertEquals(null, buffer(engine, "pixels"));
            assertEquals(null, buffer(engine, "directInput"));
            java.nio.ByteBuffer storage = null;
            for (int height : new int[]{416, 320, 416}) {
                int width = height == 416 ? 192 : 160;
                int content = height == 416 ? 187 : 144;
                Bitmap frame = Bitmap.createBitmap(content, height, Bitmap.Config.ARGB_8888);
                try {
                    frame.eraseColor(Color.rgb(17, 91, 233));
                    frame.setPixel(content - 1, height - 1, Color.RED);
                    engine.detectLegacyFast(frame, 1344, 2992, new int[]{width, height},
                            new LegacyFastScope(1, 1, 7), () -> true);
                    assertFalse(engine.wasLastRunReused());
                    assertEquals(null, buffer(engine, "letterbox"));
                    assertEquals(null, buffer(engine, "inputValues"));
                    var input = (java.nio.FloatBuffer) buffer(engine, "directInput");
                    if (storage == null) storage = (java.nio.ByteBuffer) buffer(engine, "fastInputStorage");
                    org.junit.Assert.assertSame(storage, buffer(engine, "fastInputStorage"));
                    assertEquals(192 * 416 * 3 * Float.BYTES, storage.capacity());
                    assertEquals(width * height * 3 * Float.BYTES, storage.limit());
                    assertEquals(java.nio.ByteOrder.nativeOrder(), input.order());
                    assertEquals(width * height * 3, input.capacity());
                    float[] direct = new float[input.capacity()];
                    var view = input.duplicate();
                    view.clear();
                    view.get(direct);
                    engine.detectRectangular(frame, 1344, 2992, width, height);
                    org.junit.Assert.assertSame(input, buffer(engine, "directInput"));
                    float[] fallback = (float[]) buffer(engine, "inputValues");
                    assertEquals(direct.length, fallback.length);
                    for (int i = 0; i < direct.length; i++) {
                        assertEquals(Float.floatToRawIntBits(fallback[i]), Float.floatToRawIntBits(direct[i]));
                    }
                } finally { frame.recycle(); }
            }
            Bitmap small = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
            try {
                small.eraseColor(Color.GREEN);
                engine.detect(small);
                Bitmap scaled = (Bitmap) buffer(engine, "letterbox");
                assertEquals(320, scaled.getWidth());
                assertEquals(Color.GREEN, scaled.getPixel(150, 150));
                engine.setConfig(config.toBuilder().inferenceResolution(480).build());
                assertTrue(scaled.isRecycled());
                assertEquals(null, buffer(engine, "fastInputStorage"));
                assertEquals(null, buffer(engine, "directInput"));
                engine.detect(small);
                assertEquals(480, ((Bitmap) buffer(engine, "letterbox")).getHeight());
            } finally { small.recycle(); }
        }
        for (String name : new String[]{"pixels", "inputValues", "directInput", "fastInputStorage", "letterbox", "letterboxCanvas"}) {
            assertEquals(null, buffer(engine, name));
        }
    }

    @Test
    public void exactRasterReuseRunsNativeOnPixelShapeAndScopeChanges() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        DetectorConfig config = DetectorConfig.builder().inferenceResolution(320).build();
        Bitmap frame = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888);
        frame.eraseColor(Color.BLACK);
        LegacyFastScope scope = new LegacyFastScope(1, 1, 1);
        try (DetectionEngine engine = new DetectionEngine(context, config)) {
            engine.initializeForProvider("CPU");
            var activity = new DetectionEngine.SerialActivity();
            engine.observeRuntimeAlongside(activity);
            activity.begin();
            engine.detectLegacyFast(frame, 320, 320, null, scope, () -> true);
            assertTrue(engine.lastRuntimeOverlapped());
            assertFalse(engine.wasLastRunReused());
            assertEquals(1L, engine.legacyFastNativeRuns());
            engine.detectLegacyFast(frame, 320, 320, null, scope, () -> true);
            assertTrue(engine.wasLastRunReused());
            assertFalse(engine.lastRuntimeOverlapped());
            activity.end();
            assertEquals(1L, engine.legacyFastNativeRuns());
            assertEquals(1L, engine.legacyFastReuses());

            frame.setPixel(319, 319, Color.WHITE);
            engine.detectLegacyFast(frame, 320, 320, null, scope, () -> true);
            assertFalse(engine.wasLastRunReused());
            assertEquals(2L, engine.legacyFastNativeRuns());
            assertFalse(engine.lastRuntimeOverlapped());
            engine.detectLegacyFast(frame, 320, 320, new int[] {160, 320}, scope, () -> true);
            assertEquals(3L, engine.legacyFastNativeRuns());

            LegacyFastScope newWindow = new LegacyFastScope(1, 1, 2);
            int[] shape = {160, 320};
            engine.detectLegacyFast(frame, 320, 320, shape, newWindow, () -> true);
            assertEquals(4L, engine.legacyFastNativeRuns());
            engine.detectLegacyFast(frame, 320, 320, shape, newWindow, () -> false);
            assertEquals(5L, engine.legacyFastNativeRuns());
            engine.detectLegacyFast(frame, 320, 320, shape, newWindow, () -> true);
            assertEquals(6L, engine.legacyFastNativeRuns());
            assertEquals(1L, engine.legacyFastReuses());
        } finally {
            frame.recycle();
        }
    }
}
