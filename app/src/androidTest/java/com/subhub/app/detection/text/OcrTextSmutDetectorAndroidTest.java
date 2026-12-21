package com.subhub.app.detection.text;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.subhub.app.detection.Detection;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(AndroidJUnit4.class)
public final class OcrTextSmutDetectorAndroidTest {
    @Test public void unusedAndRetiredDetectorsNeverOpenTheClient() {
        AtomicBoolean requested = new AtomicBoolean();
        var detector = new OcrTextSmutDetector(new SmutTextClassifier(), () -> {
            requested.set(true);
            throw new AssertionError("Unexpected client");
        });
        detector.close();
        detector.warmUp(Runnable::run);
        assertFalse(requested.get());
        assertTrue(detector.managedResourcesDrained());
    }

    @Test public void clientFailureBeforeSubmissionReleasesOperationAndReportsFailure() {
        var unavailable = new IllegalStateException("Unavailable client");
        var detector = new OcrTextSmutDetector(new SmutTextClassifier(), () -> { throw unavailable; });
        var error = new AtomicReference<Exception>();
        Bitmap pixels = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
        try {
            detector.detect(pixels, new TextSmutConfig(true, 1, null), 32, 32, Runnable::run,
                    new OcrTextSmutDetector.Callback() {
                        @Override public void onComplete(List<Detection> detections) {
                            throw new AssertionError("Unexpected result");
                        }
                        @Override public void onFailure(Exception failure) { error.set(failure); }
                    });
            assertTrue(error.get() == unavailable);
        } finally {
            detector.close();
            pixels.recycle();
        }
        assertTrue(detector.managedResourcesDrained());
    }

    @Test public void bundledOcrFeedsSemanticClassifier() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        TextSmutConfig config = new TextSmutConfig(
                true, TextSmutConfig.SENSITIVITY_BALANCED, TextSmutConfig.DEFAULT_CATEGORIES);
        Bitmap bitmap = Bitmap.createBitmap(1_400, 280, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(Color.WHITE);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.BLACK);
        paint.setTextSize(52f);
        canvas.drawText("I want to feel your body pressed against mine tonight", 30f, 150f, paint);

        OcrTextSmutDetector detector = new OcrTextSmutDetector(
                new SmutTextClassifier(context));
        CountDownLatch queued = new CountDownLatch(1);
        AtomicReference<Runnable> delivery = new AtomicReference<>();
        AtomicBoolean drainedDuringDelivery = new AtomicBoolean();
        AtomicReference<List<Detection>> result = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        detector.detect(bitmap, config, bitmap.getWidth(), bitmap.getHeight(), callback -> {
                    delivery.set(callback);
                    queued.countDown();
                },
                new OcrTextSmutDetector.Callback() {
                    @Override public void onRecognitionFinished() {
                        bitmap.recycle();
                    }

                    @Override public void onComplete(List<Detection> detections) {
                        result.set(detections);
                        drainedDuringDelivery.set(detector.managedResourcesDrained());
                    }

                    @Override public void onFailure(Exception error) {
                        failure.set(error);
                        drainedDuringDelivery.set(detector.managedResourcesDrained());
                    }
                });

        try {
            assertTrue("OCR timed out", queued.await(15, TimeUnit.SECONDS));
            assertTrue("OCR still owns pixels at delivery", bitmap.isRecycled());
            detector.close();
            assertFalse("Drain reported with delivery queued", detector.managedResourcesDrained());
            delivery.getAndSet(null).run();
            assertFalse("Drain reported before delivery returned", drainedDuringDelivery.get());
            assertTrue("Recognizer did not retire after delivery", detector.managedResourcesDrained());
            assertNull(failure.get());
            assertFalse(result.get().isEmpty());
        } finally {
            detector.close();
            Runnable pending = delivery.getAndSet(null);
            if (pending != null) pending.run();
        }
    }
}
