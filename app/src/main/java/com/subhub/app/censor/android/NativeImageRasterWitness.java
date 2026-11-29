package com.subhub.app.censor.android;

import java.util.List;

/** Conservative raster evidence for reported native UI; a heuristic, never semantic image proof. */
public final class NativeImageRasterWitness {
    public static final int MAXIMUM_SIDE = 320;
    private static final int TILE = 12, STEP = 6;
    private NativeImageRasterWitness() { }

    /** Complete aspect-preserving captured window raster; callers retain no mutable pixel alias. */
    public static final class Raster {
        final int[] pixels;
        public final int width, height, sourceWidth, sourceHeight;
        public Raster(int[] pixels, int width, int height, int sourceWidth, int sourceHeight) {
            this.pixels = pixels == null || width <= 0 || height <= 0 || width > MAXIMUM_SIDE
                    || height > MAXIMUM_SIDE || pixels.length != width * height ? null : pixels.clone();
            this.width = width; this.height = height;
            this.sourceWidth = sourceWidth; this.sourceHeight = sourceHeight;
        }
        boolean compatible(int w, int h) {
            if (pixels == null || sourceWidth != w || sourceHeight != h || w <= 0 || h <= 0
                    || width <= 0 || height <= 0 || width > MAXIMUM_SIDE || height > MAXIMUM_SIDE
                    || pixels.length != width * height) return false;
            for (int pixel : pixels) if ((pixel >>> 24) != 255) return false;
            float scale = Math.min(MAXIMUM_SIDE, Math.max(w, h)) / (float) Math.max(w, h);
            return width == Math.max(1, Math.round(w * scale)) && height == Math.max(1, Math.round(h * scale));
        }
    }

    /** Unknown pixels must remain flat UI fills, including tails; never size image subjects. */
    static boolean explained(Raster raster, List<NativeImageSizeSnapshot.Bounds> masks) {
        if (raster == null || !raster.compatible(raster.sourceWidth, raster.sourceHeight) || masks == null) return false;
        int width = raster.width, height = raster.height;
        boolean[] masked = new boolean[width * height];
        int count = 0;
        for (NativeImageSizeSnapshot.Bounds box : masks) {
            int left = Math.max(0, (int) ((long) box.left * width / raster.sourceWidth));
            int top = Math.max(0, (int) ((long) box.top * height / raster.sourceHeight));
            int right = Math.min(width, (int) (((long) box.right * width + raster.sourceWidth - 1) / raster.sourceWidth));
            int bottom = Math.min(height, (int) (((long) box.bottom * height + raster.sourceHeight - 1) / raster.sourceHeight));
            for (int y = top; y < bottom; y++) for (int x = left; x < right; x++) {
                int index = y * width + x;
                if (!masked[index]) { masked[index] = true; count++; }
            }
        }
        // A broad text/decoration rectangle must not hide most of an unexplained image.
        if ((long) count * 2 > masked.length) return false;
        for (int top = 0; top < height; top += STEP) for (int left = 0; left < width; left += STEP) {
            int minR = 255, minG = 255, minB = 255, maxR = 0, maxG = 0, maxB = 0;
            for (int y = top; y < Math.min(height, top + TILE); y++) for (int x = left; x < Math.min(width, left + TILE); x++) {
                int index = y * width + x;
                if (masked[index]) continue;
                int pixel = raster.pixels[index];
                if ((pixel >>> 24) != 255) return false;
                int r = (pixel >>> 16) & 255, g = (pixel >>> 8) & 255, b = pixel & 255;
                minR = Math.min(minR, r); maxR = Math.max(maxR, r);
                minG = Math.min(minG, g); maxG = Math.max(maxG, g);
                minB = Math.min(minB, b); maxB = Math.max(maxB, b);
            }
            if (maxR - minR > 8 || maxG - minG > 8 || maxB - minB > 8) return false;
        }
        return true;
    }
}
