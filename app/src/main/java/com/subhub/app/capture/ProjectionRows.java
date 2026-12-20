package com.subhub.app.capture;

import android.graphics.Bitmap;
import java.nio.ByteBuffer;

/** A synchronous borrow of the reader plane. Only fallback storage belongs to this copier. */
final class ProjectionRows {
    private ByteBuffer packed;

    void copy(ByteBuffer pixels, int pixelStride, int rowStride, Bitmap output) {
        int width = output.getWidth();
        int height = output.getHeight();
        int row = Math.multiplyExact(width, 4);
        // Padding after the final row is not part of the readable image.
        if (pixelStride != 4 || rowStride < row || !output.isMutable()
                || output.getConfig() != Bitmap.Config.ARGB_8888 || output.getRowBytes() != row
                || (long) (height - 1) * rowStride + row > pixels.remaining()) {
            throw new IllegalArgumentException("Invalid projection RGBA layout");
        }
        if (rowStride == row) {
            output.copyPixelsFromBuffer(pixels.duplicate());
            return;
        }
        if (pixels.isDirect() && Native.available) {
            int status = copyRows(pixels, pixels.position(), pixels.limit(), rowStride, output);
            if (status == 0) return;
            if (status < 0) throw new IllegalStateException("Projection bitmap unlock failed");
        }
        int bytes = Math.multiplyExact(height, row);
        if (packed == null || packed.capacity() != bytes) packed = ByteBuffer.allocate(bytes);
        packed.clear();
        ByteBuffer input = pixels.duplicate();
        for (int y = 0; y < height; y++) {
            int start = pixels.position() + y * rowStride;
            input.limit(start + row);
            input.position(start);
            packed.put(input);
        }
        packed.flip();
        output.copyPixelsFromBuffer(packed);
    }

    void clear() { packed = null; }

    private static final class Native {
        static final boolean available = load();
        private static boolean load() {
            try { System.loadLibrary("subhub_window"); return true; }
            catch (UnsatisfiedLinkError unavailable) { return false; }
        }
    }

    private static native int copyRows(ByteBuffer source, int start, int limit, int stride, Bitmap output);
}
