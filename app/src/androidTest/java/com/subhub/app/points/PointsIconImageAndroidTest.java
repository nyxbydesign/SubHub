package com.subhub.app.points;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.ExifInterface;
import android.net.Uri;

import androidx.core.content.FileProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Random;

@RunWith(AndroidJUnit4.class)
public final class PointsIconImageAndroidTest {
    @Test public void fitsSelectedImageWithoutCroppingOrLosingTransparency() throws Exception {
        String encoded = importFixture(840, 420, Bitmap.CompressFormat.PNG, null, bitmap -> {
            Canvas canvas = new Canvas(bitmap);
            Paint paint = new Paint();
            paint.setColor(Color.RED);
            canvas.drawRect(0, 0, 420, 420, paint);
            paint.setColor(Color.argb(128, 0, 0, 255));
            canvas.drawRect(420, 0, 840, 420, paint);
        });
        assertNormalized(encoded);
        Bitmap preview = PointsIconImage.preview(encoded);
        assertNotNull(preview);
        try {
            assertEquals(210, preview.getWidth());
            assertEquals(210, preview.getHeight());
            assertEquals(0, Color.alpha(preview.getPixel(105, 16)));
            int left = preview.getPixel(18, 105);
            int right = preview.getPixel(192, 105);
            assertEquals(255, Color.alpha(left));
            assertTrue(Color.red(left) > 200 && Color.blue(left) < 70);
            assertEquals(128, Color.alpha(right));
            assertTrue(Color.blue(right) > 200 && Color.red(right) < 70);
        } finally { preview.recycle(); }
    }

    @Test public void honorsJpegOrientationBeforeSizing() throws Exception {
        String encoded = importFixture(320, 160, Bitmap.CompressFormat.JPEG, ExifInterface.ORIENTATION_ROTATE_90,
                bitmap -> {
                    Canvas canvas = new Canvas(bitmap);
                    Paint paint = new Paint();
                    paint.setColor(Color.RED);
                    canvas.drawRect(0, 0, 160, 160, paint);
                    paint.setColor(Color.BLUE);
                    canvas.drawRect(160, 0, 320, 160, paint);
                });
        assertNormalized(encoded);
        Bitmap preview = PointsIconImage.preview(encoded);
        assertNotNull(preview);
        try {
            assertEquals(0, Color.alpha(preview.getPixel(12, 105)));
            assertTrue(Color.red(preview.getPixel(105, 18)) > 200);
            assertTrue(Color.blue(preview.getPixel(105, 192)) > 200);
        } finally { preview.recycle(); }
    }

    @Test public void fitsHighEntropyTransparencyWithinTheEncodedBudget() throws Exception {
        String encoded = importFixture(420, 420, Bitmap.CompressFormat.PNG, null, bitmap -> {
            Random random = new Random(781L);
            int[] pixels = new int[420 * 420];
            for (int i = 0; i < pixels.length; i++) pixels[i] = random.nextInt();
            bitmap.setPixels(pixels, 0, 420, 0, 0, 420, 420);
        });
        assertNormalized(encoded);
    }

    @Test public void rejectsInvalidOversizedAndNonIconPayloads() throws Exception {
        Context context = target();
        String encoded = PointsIconImage.importImage(context,
                Uri.parse("content://com.subhub.app.test.input-fixture/pipephoto"));
        byte[] source = assertNormalized(encoded);
        assertFalse(PointsIconImage.isValid(encoded + "\n"));
        assertFalse(PointsIconImage.isValid("not base64"));
        assertNull(PointsIconImage.preview(asBase64(new byte[PointsIconImage.MAX_BYTES + 1])));
        assertNull(PointsIconImage.preview(asBase64(Arrays.copyOf(source, source.length - 1))));

        byte[] extraChunk = Arrays.copyOf(source, source.length + 10);
        byte[] metadata = {'X', 'M', 'P', ' ', 1, 0, 0, 0, 1, 0};
        System.arraycopy(metadata, 0, extraChunk, source.length, metadata.length);
        int riffSize = extraChunk.length - 8;
        for (int i = 0; i < 4; i++) extraChunk[4 + i] = (byte) (riffSize >>> (8 * i));
        assertNull(PointsIconImage.preview(asBase64(extraChunk)));

        Bitmap bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(Color.YELLOW);
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, raw));
            assertNull(PointsIconImage.preview(asBase64(raw.toByteArray())));
            raw.reset();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.WEBP, 80, raw));
            assertNull(PointsIconImage.preview(asBase64(raw.toByteArray())));
        } finally { bitmap.recycle(); }
    }

    @Test public void refusesNonDocumentAndOverBudgetSources() throws Exception {
        Context context = target();
        assertThrows(IOException.class, () -> PointsIconImage.importImage(context, Uri.parse("file:///photo.jpg")));
        assertThrows(IOException.class, () -> PointsIconImage.importImage(context,
                Uri.parse("content://com.subhub.app.test.input-fixture/pipeoversize")));
        assertThrows(IOException.class, () -> importFixture(16_385, 1, Bitmap.CompressFormat.PNG, null,
                bitmap -> bitmap.eraseColor(Color.RED)));
    }

    private static Context target() { return InstrumentationRegistry.getInstrumentation().getTargetContext(); }

    private static String importFixture(int width, int height, Bitmap.CompressFormat format,
            Integer orientation, java.util.function.Consumer<Bitmap> draw) throws IOException {
        Context context = target();
        File directory = new File(context.getCacheDir(), "censor-lab/exports");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Fixture directory unavailable");
        File file = File.createTempFile("points-icon-test-", format == Bitmap.CompressFormat.JPEG ? ".jpg" : ".png",
                directory);
        try {
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            try (FileOutputStream stream = new FileOutputStream(file)) {
                draw.accept(bitmap);
                assertTrue(bitmap.compress(format, 96, stream));
            } finally { bitmap.recycle(); }
            if (orientation != null) {
                ExifInterface exif = new ExifInterface(file.getPath());
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, Integer.toString(orientation));
                exif.saveAttributes();
            }
            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".updates", file);
            return PointsIconImage.importImage(context, uri);
        } finally { file.delete(); }
    }

    private static byte[] assertNormalized(String encoded) {
        assertTrue(PointsIconImage.isValid(encoded));
        byte[] data = Base64.getDecoder().decode(encoded);
        assertTrue(data.length <= PointsIconImage.MAX_BYTES);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        assertEquals("image/webp", bounds.outMimeType);
        assertEquals(PointsIconImage.SIZE_PX, bounds.outWidth);
        assertEquals(PointsIconImage.SIZE_PX, bounds.outHeight);
        return data;
    }

    private static String asBase64(byte[] bytes) { return Base64.getEncoder().encodeToString(bytes); }
}
