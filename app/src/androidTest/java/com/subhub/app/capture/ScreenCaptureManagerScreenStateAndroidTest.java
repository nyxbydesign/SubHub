package com.subhub.app.capture;

import android.view.Surface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

/** Real ImageReader, injected display boundary; no claim of a user-approved MediaProjection run. */
@RunWith(AndroidJUnit4.class)
public final class ScreenCaptureManagerScreenStateAndroidTest {
    @Test public void visibleRowsMatchTightInputWithoutReadingFinalPadding() {
        var rows = new ProjectionRows();
        int width = 65, height = 37, row = width * 4;
        var output = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888);
        try {
            for (int stride : new int[]{row, row + 60}) {
                for (boolean direct : new boolean[]{true, false}) {
                    int start = 7, limit = start + stride * (height - 1) + row;
                    var pixels = direct ? java.nio.ByteBuffer.allocateDirect(limit + 9)
                            : java.nio.ByteBuffer.allocate(limit + 9);
                    pixels.position(start);
                    pixels.limit(limit);
                    for (int y = 0; y < height; y++) {
                        for (int x = 0; x < width; x++) {
                            int i = start + y * stride + x * 4;
                            pixels.put(i, (byte) x).put(i + 1, (byte) y)
                                    .put(i + 2, (byte) (x + y)).put(i + 3, (byte) 255);
                        }
                    }
                    output.eraseColor(0);
                    int generation = output.getGenerationId();
                    rows.copy(pixels, 4, stride, output);
                    assertNotEquals(generation, output.getGenerationId());
                    assertEquals(start, pixels.position());
                    assertEquals(limit, pixels.limit());
                    for (int y = 0; y < height; y++) {
                        for (int x = 0; x < width; x++) {
                            assertEquals(android.graphics.Color.rgb(x, y, x + y), output.getPixel(x, y));
                        }
                    }
                    pixels.limit(limit - 1);
                    assertThrows(IllegalArgumentException.class, () -> rows.copy(pixels, 4, stride, output));
                    pixels.limit(limit);
                    assertThrows(IllegalArgumentException.class, () -> rows.copy(pixels, 3, stride, output));
                    assertThrows(IllegalArgumentException.class, () -> rows.copy(pixels, 4, row - 1, output));
                }
            }
        } finally {
            rows.clear();
            output.recycle();
        }
    }

    @Test public void sourceStampStaysWithPixelsAndNeverCrossesAResumedSurface() {
        AtomicReference<Surface> output = new AtomicReference<>();
        try (var capture = new ScreenCaptureManager(64, 64, 160, 64, 1f,
                (width, height, density, surface) -> new ScreenCaptureManager.DisplaySession() {
                    @Override public void surface(Surface value) { output.set(value); }
                    @Override public void release() { output.set(null); }
                })) {
            capture.start(true);
            capture.pauseSurface(false);
            ImageTime last;
            try (var writer = android.media.ImageWriter.newInstance(output.get(), 2)) {
                var first = transfer(capture, writer, 800_000_000L, 40);
                last = transfer(capture, writer, 836_000_000L, 120);
                assertEquals(36_000_000L, last.elapsedSince(first));
            }
            capture.pauseSurface(true);
            assertNull(capture.acquireLatestSample());
            capture.pauseSurface(false);
            try (var writer = android.media.ImageWriter.newInstance(output.get(), 2)) {
                var resumed = transfer(capture, writer, 900_000_000L, 200);
                assertEquals(0L, resumed.elapsedSince(last));
            }
        }
    }

    private static ImageTime transfer(ScreenCaptureManager capture, android.media.ImageWriter writer,
            long stamp, int gray) {
        android.media.Image input = writer.dequeueInputImage();
        var plane = input.getPlanes()[0];
        var pixels = plane.getBuffer();
        for (int y = 0; y < input.getHeight(); y++) {
            for (int x = 0; x < input.getWidth(); x++) {
                int i = y * plane.getRowStride() + x * plane.getPixelStride();
                for (int c = 0; c < 3; c++) pixels.put(i + c, (byte) gray);
                pixels.put(i + 3, (byte) 255);
            }
        }
        input.setTimestamp(stamp);
        writer.queueInputImage(input);
        long start = android.os.SystemClock.uptimeMillis();
        ScreenCaptureManager.Sample sample;
        do {
            sample = capture.acquireLatestSample();
            if (sample == null) android.os.SystemClock.sleep(5);
        } while (sample == null && android.os.SystemClock.uptimeMillis() - start < 2000);
        assertNotNull(sample);
        try {
            assertEquals(stamp, sample.time().timestampNanos);
            assertTrue(sample.acquiredAtUptimeMillis() >= start);
            assertTrue(sample.acquiredAtUptimeMillis() <= android.os.SystemClock.uptimeMillis());
            assertEquals(android.graphics.Color.rgb(gray, gray, gray), sample.bitmap().getPixel(10, 10));
            return sample.time();
        } finally { capture.releaseFrame(sample.bitmap()); }
    }

    @Test public void suspendedDisplayHasOneCreationAndRejectsTheRetiredReaderSurface() throws Exception {
        AtomicInteger creates = new AtomicInteger(), releases = new AtomicInteger();
        AtomicReference<Surface> output = new AtomicReference<>();
        ScreenCaptureManager capture = new ScreenCaptureManager(320, 480, 160, 320, 1f,
                (width, height, density, surface) -> {
                    assertEquals(320, width); assertEquals(480, height); assertEquals(160, density);
                    creates.incrementAndGet(); output.set(surface);
                    return new ScreenCaptureManager.DisplaySession() {
                        @Override public void surface(Surface value) { output.set(value); }
                        @Override public void release() { releases.incrementAndGet(); }
                    };
                });
        try {
            capture.start(true); assertEquals(1, creates.get()); assertNull(output.get());
            assertNull(capture.acquireLatestFrame());
            capture.pauseSurface(false); Surface original = output.get(); assertNotNull(original); assertTrue(original.isValid());
            capture.pauseSurface(true); assertNull(output.get()); assertNull(capture.acquireLatestFrame());
            assertFalse("Retired producer cannot publish a late pre-suspension image", original.isValid());
            capture.start(true); assertEquals(1, creates.get()); assertNull(output.get());
            capture.pauseSurface(false); assertNotSame(original, output.get()); assertTrue(output.get().isValid()); assertEquals(1, creates.get());
            try {
                android.graphics.Canvas stale = original.lockCanvas(null); original.unlockCanvasAndPost(stale);
                fail("The retired producer must reject late old pixels");
            } catch (IllegalStateException | IllegalArgumentException | Surface.OutOfResourcesException expected) { }
            assertNull("No old reader image crosses the resumed queue", capture.acquireLatestFrame());
        } finally { capture.close(); }
        assertEquals(1, releases.get()); capture.close(); assertEquals(1, releases.get());
        try { capture.start(); fail("A closed display cannot reuse the consumed projection grant"); }
        catch (IllegalStateException expected) { assertEquals(1, creates.get()); }
    }
}
