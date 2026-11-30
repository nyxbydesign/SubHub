package com.subhub.app.censor.android;

import java.util.List;
import java.util.Collections;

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
        return explained(raster, masks, Collections.emptyList(), 0);
    }

    static boolean explained(Raster raster, List<NativeImageSizeSnapshot.Bounds> masks,
            List<NativeImageSizeSnapshot.Bounds> textRegions, int minimumSourceSide) {
        if (raster == null || !raster.compatible(raster.sourceWidth, raster.sourceHeight)
                || masks == null || textRegions == null) return false;
        int width = raster.width, height = raster.height;
        boolean[] masked = new boolean[width * height];
        int count = 0;
        for (NativeImageSizeSnapshot.Bounds box : masks) {
            Area area = area(raster, box);
            if (area == null) return false;
            count += mark(masked, width, area);
        }
        boolean[] coverage = masked.clone();
        int textWork = 0;
        for (NativeImageSizeSnapshot.Bounds box : textRegions) {
            Area area = area(raster, box);
            if (area == null || minimumSourceSide <= 0) return false;
            textWork += area.width() * area.height();
            if (textWork > masked.length / 2) return false;
            int newlyCovered = mark(coverage, width, area);
            if (newlyCovered != area.width() * area.height()) return false;
            count += newlyCovered;
            if ((long) count * 2 > masked.length
                    || !maskTextInk(raster, area, minimumSourceSide, masked)) return false;
        }
        // Neither declared coverage nor raster work may hide most of an unexplained image.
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

    /** Qualify only sparse, single-paint glyph ink; the text rectangle's background stays visible. */
    private static boolean maskTextInk(Raster raster, Area area, int minimum, boolean[] masked) {
        int reference = 0, references = 0;
        for (int y = area.top - 1; y <= area.bottom; y++) for (int x = area.left - 1; x <= area.right; x++) {
            if (x >= area.left && x < area.right && y >= area.top && y < area.bottom) continue;
            if (x < 0 || y < 0 || x >= raster.width || y >= raster.height || masked[y * raster.width + x]) continue;
            int pixel = raster.pixels[y * raster.width + x];
            if (references++ == 0) reference = pixel;
            else if (distance(reference, pixel) > 8) return false;
        }
        // A distant fill, or a fill inferred from inside an image, cannot establish a text background.
        if (references < 4) return false;
        int width = area.width(), height = area.height(), inkCount = 0, foreground = reference, contrast = 0;
        byte[] ink = new byte[width * height];
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int index = (area.top + y) * raster.width + area.left + x;
            if (masked[index]) continue;
            int pixel = raster.pixels[index], difference = distance(reference, pixel);
            if (difference <= 8) continue;
            ink[y * width + x] = 1;
            inkCount++;
            if (difference > contrast) { contrast = difference; foreground = pixel; }
        }
        if (inkCount * 2 > ink.length) return false;
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            if (ink[y * width + x] != 0 && !samePaint(reference, foreground,
                    raster.pixels[(area.top + y) * raster.width + area.left + x])) return false;
        }
        int[] queue = new int[inkCount];
        for (int start = 0; start < ink.length; start++) {
            if (ink[start] != 1) continue;
            int first = 0, last = 0, left = width, top = height, right = 0, bottom = 0;
            queue[last++] = start; ink[start] = 2;
            while (first < last) {
                int index = queue[first++], x = index % width, y = index / width;
                left = Math.min(left, x); top = Math.min(top, y);
                right = Math.max(right, x + 1); bottom = Math.max(bottom, y + 1);
                // Join nearby ink across sampling gaps without turning a whole text row into a mask.
                for (int sy = Math.max(0, y - 3); sy <= Math.min(height - 1, y + 3); sy++) {
                    for (int sx = Math.max(0, x - 3); sx <= Math.min(width - 1, x + 3); sx++) {
                        int neighbor = sy * width + sx;
                        if (ink[neighbor] == 1) { ink[neighbor] = 2; queue[last++] = neighbor; }
                    }
                }
            }
            if ((long) (right - left) * raster.sourceWidth >= (long) minimum * raster.width
                    && (long) (bottom - top) * raster.sourceHeight >= (long) minimum * raster.height) return false;
        }
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            if (ink[y * width + x] != 0) masked[(area.top + y) * raster.width + area.left + x] = true;
        }
        return true;
    }

    private static boolean samePaint(int background, int foreground, int pixel) {
        int axis = 0, largest = 0;
        for (int shift = 0; shift <= 16; shift += 8) {
            int difference = Math.abs(channel(foreground, shift) - channel(background, shift));
            if (difference > largest) { largest = difference; axis = shift; }
        }
        if (largest == 0) return false;
        double alpha = (channel(pixel, axis) - channel(background, axis))
                / (double) (channel(foreground, axis) - channel(background, axis));
        if (alpha < 0 || alpha > 1) return false;
        for (int shift = 0; shift <= 16; shift += 8) {
            double expected = channel(background, shift)
                    + alpha * (channel(foreground, shift) - channel(background, shift));
            if (Math.abs(expected - channel(pixel, shift)) > 12) return false;
        }
        return true;
    }

    private static int channel(int color, int shift) { return (color >>> shift) & 255; }
    private static int distance(int first, int second) {
        return Math.max(Math.abs(channel(first, 0) - channel(second, 0)),
                Math.max(Math.abs(channel(first, 8) - channel(second, 8)), Math.abs(channel(first, 16) - channel(second, 16))));
    }
    private static Area area(Raster raster, NativeImageSizeSnapshot.Bounds box) {
        if (box == null || !box.positive() || box.left < 0 || box.top < 0
                || box.right > raster.sourceWidth || box.bottom > raster.sourceHeight) return null;
        return new Area((int) ((long) box.left * raster.width / raster.sourceWidth),
                (int) ((long) box.top * raster.height / raster.sourceHeight),
                (int) (((long) box.right * raster.width + raster.sourceWidth - 1) / raster.sourceWidth),
                (int) (((long) box.bottom * raster.height + raster.sourceHeight - 1) / raster.sourceHeight));
    }
    private static int mark(boolean[] pixels, int width, Area area) {
        int count = 0;
        for (int y = area.top; y < area.bottom; y++) for (int x = area.left; x < area.right; x++) {
            int index = y * width + x;
            if (!pixels[index]) { pixels[index] = true; count++; }
        }
        return count;
    }
    private static final class Area {
        final int left, top, right, bottom;
        Area(int left, int top, int right, int bottom) { this.left = left; this.top = top; this.right = right; this.bottom = bottom; }
        int width() { return right - left; }
        int height() { return bottom - top; }
    }
}
