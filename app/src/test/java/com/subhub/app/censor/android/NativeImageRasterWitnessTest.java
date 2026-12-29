package com.subhub.app.censor.android;

import static org.junit.Assert.*;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public final class NativeImageRasterWitnessTest {
    @Test public void pixelsAreOwnedAndTransparentOrMissingPixelsRefuse() {
        int[] pixels = new int[32 * 32]; Arrays.fill(pixels, 0xffffffff);
        NativeImageRasterWitness.Raster raster = new NativeImageRasterWitness.Raster(pixels, 32, 32, 32, 32);
        Arrays.fill(pixels, 0); assertTrue(NativeImageRasterWitness.explained(raster, Collections.emptyList()));
        assertFalse(NativeImageRasterWitness.explained(new NativeImageRasterWitness.Raster(pixels, 32, 32, 32, 32), Collections.emptyList()));
        assertFalse(NativeImageRasterWitness.explained(new NativeImageRasterWitness.Raster(null, 32, 32, 32, 32), Collections.emptyList()));
    }
    @Test public void unexplainedColorTextureAtBottomRightTailIsNotDropped() {
        int[] pixels = new int[31 * 37]; Arrays.fill(pixels, 0xffffffff);
        for (int y = 28; y < 37; y++) for (int x = 22; x < 31; x++) pixels[y * 31 + x] = 0xff000000 | ((x * 27 & 255) << 16) | ((y * 31 & 255) << 8) | (x * y & 255);
        assertFalse(NativeImageRasterWitness.explained(new NativeImageRasterWitness.Raster(pixels, 31, 37, 31, 37), Collections.emptyList()));
    }
    @Test public void flatDarkUiRemainsEligibleButUnexplainedCardEdgesRetainModels() {
        int[] pixels = new int[40 * 40]; Arrays.fill(pixels, 0xff202020);
        assertTrue(NativeImageRasterWitness.explained(new NativeImageRasterWitness.Raster(pixels, 40, 40, 40, 40), Collections.emptyList()));
        for (int y = 10; y < 30; y++) for (int x = 10; x < 30; x++) pixels[y * 40 + x] = 0xff404040;
        assertFalse(NativeImageRasterWitness.explained(new NativeImageRasterWitness.Raster(pixels, 40, 40, 40, 40), Collections.emptyList()));
    }
    @Test public void twoColorBackgroundIllustrationCannotUsePaletteShortcut() {
        int[] pixels = new int[40 * 40];
        for (int y = 0; y < 40; y++) for (int x = 0; x < 40; x++) pixels[y * 40 + x] = ((x / 4 + y / 4) & 1) == 0 ? 0xffcc2020 : 0xff20cc20;
        assertFalse(NativeImageRasterWitness.explained(new NativeImageRasterWitness.Raster(pixels, 40, 40, 40, 40), Collections.emptyList()));
    }

    @Test public void inkGroupCutoffUsesSourcePixelsAtDifferentRasterScales() {
        for (int scale : new int[]{1, 2}) {
            int width = 320, height = 320;
            int[] pixels = new int[width * height]; Arrays.fill(pixels, 0xffffffff);
            for (int y = 100; y < 124; y++) for (int x = 100; x < 124; x++) {
                pixels[y * width + x] = 0xff000000;
            }
            NativeImageSizeSnapshot.Bounds region = new NativeImageSizeSnapshot.Bounds(
                    60 * scale, 60 * scale, 260 * scale, 180 * scale);
            NativeImageRasterWitness.Raster raster = new NativeImageRasterWitness.Raster(pixels, width, height, 320 * scale, 320 * scale);
            assertFalse(NativeImageRasterWitness.explained(raster, Collections.emptyList(),
                    Collections.singletonList(region), 24 * scale));
        }
    }

    @Test public void largeTextCannotBorrowReferenceFromBeyondMaskedSurroundings() {
        int[] pixels = new int[100 * 100]; Arrays.fill(pixels, 0xffffffff);
        NativeImageSizeSnapshot.Bounds text = new NativeImageSizeSnapshot.Bounds(30, 30, 70, 70);
        for (int y = 30; y < 70; y++) for (int x = 30; x < 70; x++) pixels[y * 100 + x] = 0xffeeeeee;
        java.util.List<NativeImageSizeSnapshot.Bounds> collar = Arrays.asList(
                new NativeImageSizeSnapshot.Bounds(29, 29, 71, 30), new NativeImageSizeSnapshot.Bounds(29, 70, 71, 71),
                new NativeImageSizeSnapshot.Bounds(29, 30, 30, 70), new NativeImageSizeSnapshot.Bounds(70, 30, 71, 70));
        assertFalse(NativeImageRasterWitness.explained(new NativeImageRasterWitness.Raster(pixels, 100, 100, 100, 100),
                collar, Collections.singletonList(text), 24));
    }
}
