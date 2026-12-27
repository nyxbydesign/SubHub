package com.subhub.app.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.SystemClock;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.subhub.app.detection.DetectionEngine;
import com.subhub.app.detection.DetectorConfig;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@RunWith(AndroidJUnit4.class)
public final class FastPriorityInferenceGateAndroidTest {
    @Test public void realOrtRunsObeyTheNoOverlapGate() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        DetectorConfig qualityConfig = DetectorConfig.builder()
                .inferenceResolution(512).inferenceThreads(4).build();
        DetectorConfig fastConfig = qualityConfig.toBuilder().inferenceResolution(320).build();
        LinkedBlockingQueue<Runnable> fastTurns = new LinkedBlockingQueue<>();
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger disposed = new AtomicInteger();
        Bitmap fastFrame = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888);
        Bitmap qualityFrame = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888);
        fastFrame.eraseColor(Color.BLACK);
        qualityFrame.eraseColor(Color.BLACK);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (DetectionEngine fast = new DetectionEngine(context, fastConfig, true);
             DetectionEngine quality = new DetectionEngine(context, qualityConfig, false)) {
            fast.initialize();
            quality.initializeWithoutBenchmark(fast.getActiveProvider());
            fast.detect(fastFrame, 320, 320);
            quality.detect(qualityFrame, 512, 512);

            LatestFrameBroker<Integer> gate = new LatestFrameBroker<>(fastTurns::add,
                    (value, deferred) -> {
                        assertTrue(deferred);
                        assertTrue(value == 2);
                        assertFalse(quality.isNativeInferenceRunning());
                        try {
                            var result = fast.detectControlled(fastFrame, 320, 320,
                                    320, 320, () -> false, ignored -> {});
                            assertTrue(result.complete && !result.cancelled);
                        }
                        catch (Exception failure) { throw new AssertionError(failure); }
                        completed.incrementAndGet();
                    }, (value, reason) -> disposed.incrementAndGet(), 1, () -> {});
            CountDownLatch qualityAdmitted = new CountDownLatch(1);
            CountDownLatch handoff = new CountDownLatch(1);
            Future<?> qualityRun = worker.submit(() -> {
                try (var loan = gate.tryBorrowIdle()) {
                    assertTrue(loan != null);
                    qualityAdmitted.countDown();
                    quality.detect(qualityFrame, 512, 512, gate::busy);
                    assertTrue(handoff.await(5L, TimeUnit.SECONDS));
                }
                return null;
            });

            try {
                assertTrue(qualityAdmitted.await(2L, TimeUnit.SECONDS));
                assertTrue(awaitNativeInference(quality, 2_000L));
                assertTrue(gate.submit(1));
                quality.cancelActiveInference();
                assertTrue(gate.submit(2));
                assertTrue(fastTurns.isEmpty());
            } finally {
                handoff.countDown();
            }
            qualityRun.get(5L, TimeUnit.SECONDS);
            assertTrue(quality.wasLastRunCancelled());
            assertTrue(fastTurns.size() == 1);
            fastTurns.remove().run();
            assertTrue(completed.get() == 1 && disposed.get() == 2);
            assertFalse(gate.busy());
            assertTrue(gate.borrowedNanos() < 0);
        } finally {
            worker.shutdownNow();
            fastFrame.recycle();
            qualityFrame.recycle();
        }
    }

    private static boolean awaitNativeInference(
            DetectionEngine engine, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < deadline) {
            if (engine.isNativeInferenceRunning()) return true;
            SystemClock.sleep(1L);
        }
        return false;
    }
}
