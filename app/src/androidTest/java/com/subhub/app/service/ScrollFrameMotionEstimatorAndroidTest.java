package com.subhub.app.service;

import static org.junit.Assert.assertNotNull;

import android.graphics.Bitmap;
import android.graphics.Color;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class ScrollFrameMotionEstimatorAndroidTest {
    @Test public void softwareAndHardwareWindowSamplesAgreeAcrossReversal() {
        var request = new CaptureCamera.Request(1, 2, 3, 100, new CaptureCamera().pose());
        try (var hardwareEstimator = new ScrollFrameMotionEstimator();
             var softwareEstimator = new ScrollFrameMotionEstimator()) {
            int[] argb = new int[540 * 960];
            int i = 0;
            for (int offset : new int[]{0, 7, 14, 7, 0}) {
                for (int index = 0; index < argb.length; index++) {
                    int x = index % 540 / 10, y = index / 540 / 10 + offset;
                    int value = (x * 37 + y * 17 + x * y * 3 + (x ^ y) * 11) & 255;
                    argb[index] = Color.rgb(value, value, value);
                }
                Bitmap software = Bitmap.createBitmap(argb, 540, 960, Bitmap.Config.ARGB_8888);
                Bitmap hardware = software.copy(Bitmap.Config.HARDWARE, false);
                try {
                    assertNotNull(hardware);
                    long at = 100 + i * 400L;
                    var time = CaptureTimeReference.accessibility(true, 100, at, at);
                    var expected = hardwareEstimator.update(hardware, hardwareEstimator.sampleEpoch(),
                            request, CaptureViewport.FULL, time);
                    var actual = softwareEstimator.update(software, softwareEstimator.sampleEpoch(),
                            request, CaptureViewport.FULL, time);
                    org.junit.Assert.assertEquals(i == 0 ? 0 : i < 3 ? -70 : 70, expected.dy);
                    org.junit.Assert.assertEquals(expected.dx, actual.dx);
                    org.junit.Assert.assertEquals(expected.dy, actual.dy);
                    i++;
                } finally {
                    if (hardware != null) hardware.recycle();
                    software.recycle();
                }
            }
        }
    }

    @Test public void changingHeaderDoesNotScrollRepeatedHardwareRows() {
        var request = new CaptureCamera.Request(1, 2, 3, 100, new CaptureCamera().pose());
        try (var estimator = new ScrollFrameMotionEstimator()) {
            int[] argb = new int[216 * 384];
            for (int frame = 0; frame < 3; frame++) {
                for (int i = 0; i < argb.length; i++) {
                    int x = i % 216 / 4, row = i / 216 / 4, y = row % 24;
                    int value = (x * 37 + y * 17 + x * y * 3 + (x ^ y) * 11) & 255;
                    if (frame == 1 && row < 18) value = 255 - value;
                    argb[i] = Color.rgb(value, value, value);
                }
                Bitmap software = Bitmap.createBitmap(argb, 216, 384, Bitmap.Config.ARGB_8888);
                Bitmap hardware = software.copy(Bitmap.Config.HARDWARE, false);
                try {
                    assertNotNull(hardware);
                    long at = 100 + frame * 400L;
                    var motion = estimator.update(hardware, estimator.sampleEpoch(), request,
                            CaptureViewport.FULL, CaptureTimeReference.accessibility(true, at, at, at));
                    org.junit.Assert.assertFalse(motion.moved());
                } finally {
                    if (hardware != null) hardware.recycle();
                    software.recycle();
                }
            }
        }
    }

    @Test public void periodicScrollNeedsDistinctiveContentOnHardware() {
        var request = new CaptureCamera.Request(1, 2, 3, 100, new CaptureCamera().pose());
        for (boolean marker : new boolean[]{false, true}) {
            try (var estimator = new ScrollFrameMotionEstimator()) {
                int[] argb = new int[216 * 384];
                long at = 100;
                for (int displacement : new int[]{0, 3, 0}) {
                    for (int i = 0; i < argb.length; i++) {
                        int x = i % 216 / 4, row = i / 216 / 4 - displacement;
                        int y = Math.floorMod(row, 11);
                        int value = (x * 37 + y * 17 + x * y * 3 + (x ^ y) * 11) & 255;
                        if (marker && row >= 40 && row < 48) value = 255 - value;
                        argb[i] = Color.rgb(value, value, value);
                    }
                    Bitmap source = Bitmap.createBitmap(argb, 216, 384, Bitmap.Config.ARGB_8888);
                    Bitmap hardware = source.copy(Bitmap.Config.HARDWARE, false);
                    try {
                        assertNotNull(hardware);
                        var motion = estimator.update(hardware, estimator.sampleEpoch(), request,
                                CaptureViewport.FULL, CaptureTimeReference.accessibility(true, at, at, at));
                        org.junit.Assert.assertEquals(0, motion.dx);
                        org.junit.Assert.assertEquals(!marker || at == 100 ? 0 : displacement == 3 ? 12 : -12,
                                motion.dy);
                    } finally {
                        if (hardware != null) hardware.recycle();
                        source.recycle();
                    }
                    at += 400;
                }
            }
        }
    }

    @Test public void samplesAccessibilityStyleHardwareBitmapWithoutFullReadback() {
        Bitmap software = Bitmap.createBitmap(216, 384, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < software.getHeight(); y++) {
            for (int x = 0; x < software.getWidth(); x++) {
                software.setPixel(x, y, Color.rgb(
                        (x * 17 + y * 7) & 0xff,
                        (x * 5 + y * 19) & 0xff,
                        (x * 23 + y * 3) & 0xff));
            }
        }
        Bitmap hardware = software.copy(Bitmap.Config.HARDWARE, false);
        ScrollFrameMotionEstimator estimator = new ScrollFrameMotionEstimator();
        try {
            assertNotNull(hardware);
            var request = new CaptureCamera.Request(1, 2, 3, 100, new CaptureCamera().pose());
            assertNotNull(estimator.update(hardware, estimator.sampleEpoch(), request,
                    CaptureViewport.FULL, CaptureTimeReference.accessibility(true, 100, 110, 115)));
        } finally {
            estimator.close();
            if (hardware != null && !hardware.isRecycled()) hardware.recycle();
            software.recycle();
        }
    }
}
