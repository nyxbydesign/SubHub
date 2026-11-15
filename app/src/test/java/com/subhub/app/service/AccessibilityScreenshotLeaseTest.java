package com.subhub.app.service;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public final class AccessibilityScreenshotLeaseTest {
    @Test public void sealingKeepsTheCallbackExecutorOpenWhileQualityOwnsTheBuffer() throws Exception {
        OwnedCaptureLifetime requests = new OwnedCaptureLifetime();
        AccessibilityScreenshotLease accepted = AccessibilityScreenshotLease.begin(requests);
        ExecutorService capture = Executors.newSingleThreadExecutor();
        try {
            requests.seal(capture::shutdown);
            assertFalse(accepted.current());
            assertNull(AccessibilityScreenshotLease.begin(requests));
            CountDownLatch callback = new CountDownLatch(1);
            capture.execute(() -> {
                accepted.callbackReturned();
                callback.countDown();
            });
            assertTrue(callback.await(1, TimeUnit.SECONDS));
            assertFalse(capture.isShutdown());
            assertFalse(requests.drained());
            accepted.bufferReleased();
            assertTrue(capture.awaitTermination(1, TimeUnit.SECONDS));
            assertTrue(requests.drained());
        } finally { capture.shutdownNow(); }
    }

    @Test public void anEarlyBufferCloseCannotRetireAnEnteredCallback() {
        OwnedCaptureLifetime requests = new OwnedCaptureLifetime();
        AccessibilityScreenshotLease accepted = AccessibilityScreenshotLease.begin(requests);
        accepted.bufferReleased();
        requests.seal(() -> { });
        assertEquals(1, requests.outstanding());
        assertFalse(requests.drained());
        accepted.callbackReturned();
        accepted.callbackReturned();
        assertEquals(0, requests.outstanding());
        assertTrue(requests.drained());
    }

    @Test public void retirementWaitsForEveryAcceptedRequest() {
        OwnedCaptureLifetime requests = new OwnedCaptureLifetime();
        AccessibilityScreenshotLease abandonedByPlatform = AccessibilityScreenshotLease.begin(requests);
        AccessibilityScreenshotLease second = AccessibilityScreenshotLease.begin(requests);
        requests.seal(() -> fail("No actual first terminal"));
        second.bufferReleased();
        second.callbackReturned();
        assertEquals(1, requests.outstanding());
        assertFalse(abandonedByPlatform.current());
        assertFalse(requests.drained());
    }
}
