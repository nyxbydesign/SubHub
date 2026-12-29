package com.subhub.app.points;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;

import com.subhub.app.util.MediaInput;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Base64;

/** Imports a still preview so the shop never stores or sends the selected original. */
final class PointsIconImage {
    static final int SIZE_PX = 420;
    static final int MAX_BYTES = 48 * 1024;
    private static final int MAX_ENCODED_CHARS = 4 * ((MAX_BYTES + 2) / 3);
    private static final int MAX_SOURCE_EDGE = 16_384;
    private static final long MAX_SOURCE_PIXELS = 80_000_000L;
    private static final int PREVIEW_SAMPLE = 2;
    private static final int[] WEBP_QUALITIES = {86, 66, 42};
    private static final int RIFF_HEADER = 12;
    private static final int CHUNK_HEADER = 8;
    private static final int EXTENDED_FLAGS = RIFF_HEADER + CHUNK_HEADER;
    private static final int EXTENDED_END = EXTENDED_FLAGS + 10;
    private static final int ALPHA = 0x10;
    private static final int COLOR_PROFILE = 0x20;

    private PointsIconImage() { }

    static String importImage(Context context, Uri uri) throws IOException {
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            throw new IOException("Image picker returned an unavailable source");
        }
        File staged = null;
        try {
            staged = MediaInput.stage(context, uri, MediaInput.IMAGE_BYTES);
            Bitmap source = decodeSource(staged);
            try {
                Bitmap normalized = fitSquare(source);
                try { return encode(normalized); }
                finally { normalized.recycle(); }
            } finally { source.recycle(); }
        } catch (RuntimeException invalid) {
            throw new IOException("Could not read the selected image", invalid);
        } finally {
            if (staged != null) staged.delete();
        }
    }

    private static Bitmap decodeSource(File file) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (decoder, info, source) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                decoder.setTargetSampleSize(sourceSample(info.getSize().getWidth(), info.getSize().getHeight()));
            });
        }
        String path = file.getAbsolutePath();
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, options);
        boolean jpeg = "image/jpeg".equals(options.outMimeType);
        options.inSampleSize = sourceSample(options.outWidth, options.outHeight);
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inJustDecodeBounds = false;
        Bitmap decoded = BitmapFactory.decodeFile(path, options);
        if (decoded == null) throw new IOException("Unsupported image");
        if (!jpeg) return decoded;
        Bitmap result = null;
        try {
            result = orientJpeg(decoded, path);
            return result;
        } finally {
            if (result != decoded) decoded.recycle();
        }
    }

    private static int sourceSample(int width, int height) {
        int edge = Math.max(width, height);
        if (width <= 0 || height <= 0 || edge > MAX_SOURCE_EDGE || (long) width * height > MAX_SOURCE_PIXELS) {
            throw new IllegalArgumentException("Unsupported source dimensions");
        }
        int sample = 1;
        while (edge / sample >= 2 * SIZE_PX) sample *= 2;
        return sample;
    }

    private static Bitmap orientJpeg(Bitmap bitmap, String path) throws IOException {
        int orientation = new ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL);
        Matrix direction = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> direction.setScale(-1, 1);
            case ExifInterface.ORIENTATION_ROTATE_180 -> direction.setRotate(180);
            case ExifInterface.ORIENTATION_FLIP_VERTICAL -> direction.setScale(1, -1);
            case ExifInterface.ORIENTATION_TRANSPOSE -> {
                direction.setRotate(90);
                direction.postScale(-1, 1);
            }
            case ExifInterface.ORIENTATION_ROTATE_90 -> direction.setRotate(90);
            case ExifInterface.ORIENTATION_TRANSVERSE -> {
                direction.setRotate(270);
                direction.postScale(-1, 1);
            }
            case ExifInterface.ORIENTATION_ROTATE_270 -> direction.setRotate(270);
            default -> { return bitmap; }
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), direction, true);
    }

    private static Bitmap fitSquare(Bitmap source) {
        float scale = (float) SIZE_PX / Math.max(source.getWidth(), source.getHeight());
        float width = Math.max(1f, source.getWidth() * scale);
        float height = Math.max(1f, source.getHeight() * scale);
        float left = (SIZE_PX - width) / 2f;
        float top = (SIZE_PX - height) / 2f;
        Bitmap square = Bitmap.createBitmap(SIZE_PX, SIZE_PX, Bitmap.Config.ARGB_8888);
        try {
            new Canvas(square).drawBitmap(source, null, new RectF(left, top, left + width, top + height),
                    new Paint(Paint.FILTER_BITMAP_FLAG));
            return square;
        } catch (RuntimeException failure) {
            square.recycle();
            throw failure;
        }
    }

    @SuppressWarnings("deprecation")
    private static String encode(Bitmap square) throws IOException {
        Bitmap.CompressFormat format = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (int quality : WEBP_QUALITIES) {
            String encoded = encodeWithinLimit(square, output, format, quality);
            if (encoded != null) return encoded;
        }
        // WebP quality controls color but leaves alpha lossless. Reduce image detail for noisy alpha channels.
        for (int detail : new int[]{SIZE_PX / 2, SIZE_PX / 4}) {
            Bitmap smaller = Bitmap.createScaledBitmap(square, detail, detail, true);
            try {
                Bitmap scaled = Bitmap.createScaledBitmap(smaller, SIZE_PX, SIZE_PX, false);
                try {
                    String encoded = encodeWithinLimit(scaled, output, format, 60);
                    if (encoded != null) return encoded;
                } finally { scaled.recycle(); }
            } finally { smaller.recycle(); }
        }
        throw new IOException("Image could not fit the shop icon size limit");
    }

    private static String encodeWithinLimit(Bitmap bitmap, ByteArrayOutputStream output,
            Bitmap.CompressFormat format, int quality) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Import cancelled");
        output.reset();
        if (!bitmap.compress(format, quality, output)) throw new IOException("Could not encode the shop icon");
        if (output.size() == 0 || output.size() > MAX_BYTES + 16 * 1024) return null;
        byte[] data = withoutEncoderColorProfile(output.toByteArray());
        if (data.length > MAX_BYTES) return null;
        if (!isStillWebp(data)) throw new IOException("Could not normalize the shop icon");
        return Base64.getEncoder().encodeToString(data);
    }

    private static byte[] withoutEncoderColorProfile(byte[] data) throws IOException {
        if (chunkEnd(data, RIFF_HEADER) != EXTENDED_END || !tag(data, RIFF_HEADER, "VP8X")
                || (data[EXTENDED_FLAGS] & COLOR_PROFILE) == 0) return data;
        // The canvas uses sRGB. Some Android encoders add a generated sRGB profile to its WebP.
        int next = chunkEnd(data, EXTENDED_END);
        if (next < 0 || !tag(data, EXTENDED_END, "ICCP")) throw new IOException("Invalid encoded color profile");
        byte[] normalized = new byte[EXTENDED_END + data.length - next];
        System.arraycopy(data, 0, normalized, 0, EXTENDED_END);
        System.arraycopy(data, next, normalized, EXTENDED_END, data.length - next);
        normalized[EXTENDED_FLAGS] &= ~COLOR_PROFILE;
        int riffSize = normalized.length - CHUNK_HEADER;
        for (int i = 0; i < 4; i++) normalized[4 + i] = (byte) (riffSize >>> (8 * i));
        return normalized;
    }

    static boolean isValid(String encoded) {
        Bitmap bitmap = preview(encoded);
        if (bitmap == null) return false;
        bitmap.recycle();
        return true;
    }

    static Bitmap preview(String encoded) {
        if (encoded == null || encoded.isEmpty() || encoded.length() > MAX_ENCODED_CHARS) return null;
        try {
            byte[] data = Base64.getDecoder().decode(encoded);
            if (!Base64.getEncoder().encodeToString(data).equals(encoded) || !isStillWebp(data)) return null;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = PREVIEW_SAMPLE;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
            if (bitmap == null) return null;
            if (bitmap.getWidth() == SIZE_PX / PREVIEW_SAMPLE && bitmap.getHeight() == SIZE_PX / PREVIEW_SAMPLE) {
                return bitmap;
            }
            bitmap.recycle();
            return null;
        } catch (RuntimeException invalid) { return null; }
    }

    /** Admit a single image and its optional alpha plane. Exclude animation, metadata and trailing data. */
    private static boolean isStillWebp(byte[] data) {
        if (data.length < RIFF_HEADER + CHUNK_HEADER || data.length > MAX_BYTES || !tag(data, 0, "RIFF")
                || !tag(data, 8, "WEBP") || readLittleEndian(data, 4, 4) != data.length - CHUNK_HEADER) return false;
        int image = RIFF_HEADER;
        boolean alpha = false;
        if (tag(data, image, "VP8X")) {
            int end = chunkEnd(data, image);
            if (end != EXTENDED_END || readLittleEndian(data, image + 4, 4) != 10
                    || (data[EXTENDED_FLAGS] & ~ALPHA) != 0 || readLittleEndian(data, EXTENDED_FLAGS + 1, 3) != 0
                    || readLittleEndian(data, EXTENDED_FLAGS + 4, 3) != SIZE_PX - 1
                    || readLittleEndian(data, EXTENDED_FLAGS + 7, 3) != SIZE_PX - 1) return false;
            alpha = data[EXTENDED_FLAGS] != 0;
            image = end;
        }
        int end = chunkEnd(data, image);
        boolean alphaPlane = end > 0 && tag(data, image, "ALPH");
        if (alphaPlane) {
            image = end;
            end = chunkEnd(data, image);
        }
        if (end != data.length) return false;
        int length = readLittleEndian(data, image + 4, 4);
        int payload = image + CHUNK_HEADER;
        if (tag(data, image, "VP8 ")) {
            return alphaPlane == alpha && length >= 10 && (data[payload] & 1) == 0
                    && readLittleEndian(data, payload + 3, 3) == 0x2a019d
                    && (readLittleEndian(data, payload + 6, 2) & 0x3fff) == SIZE_PX
                    && (readLittleEndian(data, payload + 8, 2) & 0x3fff) == SIZE_PX;
        }
        if (alphaPlane || !tag(data, image, "VP8L") || length < 5 || data[payload] != 0x2f) return false;
        int dimensionBits = readLittleEndian(data, payload + 1, 4);
        return (dimensionBits & 0x3fff) == SIZE_PX - 1 && ((dimensionBits >>> 14) & 0x3fff) == SIZE_PX - 1
                && (dimensionBits >>> 29) == 0;
    }

    private static int chunkEnd(byte[] data, int start) {
        if (start > data.length - CHUNK_HEADER) return -1;
        int length = readLittleEndian(data, start + 4, 4);
        if (length <= 0 || length > data.length - start - CHUNK_HEADER) return -1;
        int end = start + CHUNK_HEADER + length;
        if ((length & 1) != 0) {
            if (end >= data.length || data[end] != 0) return -1;
            end++;
        }
        return end;
    }

    private static boolean tag(byte[] data, int start, String tag) {
        for (int i = 0; i < tag.length(); i++) if (data[start + i] != tag.charAt(i)) return false;
        return true;
    }

    private static int readLittleEndian(byte[] data, int start, int count) {
        int value = 0;
        for (int i = 0; i < count; i++) value |= (data[start + i] & 0xff) << (8 * i);
        return value;
    }
}
