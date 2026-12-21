package com.subhub.app.detection;

import static org.junit.Assert.*;

import com.subhub.app.runtime.RuntimeLease;
import com.subhub.app.runtime.RuntimeOrigin;
import com.subhub.app.runtime.RuntimeTarget;

import org.junit.Test;

public final class OwnerDetectorProviderCacheTest {
    private static final String SESSION = "00000000-0000-0000-0000-000000000001";
    private static final String ACTIVATION = "00000000-0000-0000-0000-000000000002";
    private static final String PROCESS = "00000000-0000-0000-0000-000000000003";

    @Test public void cacheHitStillRequiresOneSuccessfulInference() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        assertEquals(1L, DetectionEngine.measureProvider(true, Long.MAX_VALUE, calls::incrementAndGet).getAsLong());
        assertEquals(1, calls.get());
        var failure = new IllegalStateException("provider rejected input");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> DetectionEngine.measureProvider(true, Long.MAX_VALUE, () -> { throw failure; })));
    }

    @Test public void providerComparisonExcludesWarmupAndUsesFourRunMedian() throws Exception {
        long[] samples = {900, 30, 80, 20, 10};
        var index = new java.util.concurrent.atomic.AtomicInteger();
        assertEquals(25L, DetectionEngine.measureProvider(false, Long.MAX_VALUE,
                () -> samples[index.getAndIncrement()]).getAsLong());
        assertEquals(samples.length, index.get());
    }

    @Test public void partialMedianNeverEliminatesAWinnerOrChangesTieOrder() throws Exception {
        long[] values = {0, 1, 2, 7, 10, Long.MAX_VALUE - 1};
        boolean stoppedAfterTwo = false, stoppedAfterThree = false;
        for (long a : values) for (long b : values) for (long c : values) for (long d : values) {
            long[] sorted = {a, b, c, d};
            java.util.Arrays.sort(sorted);
            long median = sorted[1] + (sorted[2] - sorted[1]) / 2;
            for (long incumbent : values) {
                long[] runs = {999, a, b, c, d};
                var next = new java.util.concurrent.atomic.AtomicInteger();
                var result = DetectionEngine.measureProvider(false, incumbent, () -> runs[next.getAndIncrement()]);
                if (result.isPresent()) {
                    assertEquals(5, next.get());
                    assertEquals(median, result.getAsLong());
                } else {
                    assertTrue(median >= incumbent);
                    stoppedAfterTwo |= next.get() == 3;
                    stoppedAfterThree |= next.get() == 4;
                }
            }
        }
        assertTrue(stoppedAfterTwo && stoppedAfterThree);
    }

    @Test public void exactOwnerSharesAcrossModelReplacementsButNotOwnersOrNewBindings() {
        RuntimeLease.Identity owner = owner("one", "generation", SESSION, ACTIVATION, PROCESS, 1);
        try (OwnerDetectorProviderCache first = new OwnerDetectorProviderCache(owner);
             OwnerDetectorProviderCache other = new OwnerDetectorProviderCache(owner("two", "generation", SESSION, ACTIVATION, PROCESS, 1));
             OwnerDetectorProviderCache fresh = new OwnerDetectorProviderCache(owner)) {
            DetectorProviderCache fast = first.forOwner(owner);
            fast.put("fast", "CPU");
            DetectorProviderCache replacement = first.forOwner(owner("one", "generation", SESSION, ACTIVATION, PROCESS, 1));
            assertEquals("CPU", replacement.get("fast"));
            replacement.put("quality", "NNAPI");
            assertEquals("NNAPI", fast.get("quality"));
            assertNull(other.forOwner(owner("two", "generation", SESSION, ACTIVATION, PROCESS, 1)).get("fast"));
            assertNull(fresh.forOwner(owner).get("fast"));
            replacement.remove("fast");
            assertNull(fast.get("fast"));
            assertEquals("NNAPI", fast.get("quality"));
        }
    }

    @Test public void eachImmutableOwnerFieldIsCheckedAndDeviceIsRejected() {
        RuntimeLease.Identity owner = owner("one", "generation", SESSION, ACTIVATION, PROCESS, 1);
        try (OwnerDetectorProviderCache cache = new OwnerDetectorProviderCache(owner)) {
            RuntimeLease.Identity[] wrong = {
                    owner("two", "generation", SESSION, ACTIVATION, PROCESS, 1),
                    owner("one", "replacement", SESSION, ACTIVATION, PROCESS, 1),
                    owner("one", "generation", PROCESS, ACTIVATION, PROCESS, 1),
                    owner("one", "generation", SESSION, PROCESS, PROCESS, 1),
                    owner("one", "generation", SESSION, ACTIVATION, SESSION, 1),
                    owner("one", "generation", SESSION, ACTIVATION, PROCESS, 2),
                    new RuntimeLease.Identity(RuntimeTarget.DEVICE, RuntimeOrigin.LOCAL_UI,
                            "generation", SESSION, ACTIVATION, PROCESS, 1)
            };
            for (RuntimeLease.Identity candidate : wrong)
                assertThrows(SecurityException.class, () -> cache.forOwner(candidate));
            assertThrows(SecurityException.class, () -> cache.forOwner(null));
            assertThrows(IllegalArgumentException.class, () -> new OwnerDetectorProviderCache(wrong[6]));
            assertThrows(NullPointerException.class, () -> new OwnerDetectorProviderCache(null));
        }
    }

    @Test public void closeIsIdempotentAndRetiresPreviouslyReturnedViews() {
        RuntimeLease.Identity owner = owner("one", "generation", SESSION, ACTIVATION, PROCESS, 1);
        OwnerDetectorProviderCache cache = new OwnerDetectorProviderCache(owner);
        DetectorProviderCache view = cache.forOwner(owner);
        view.put("fast", "CPU");
        cache.close(); cache.close();
        assertThrows(IllegalStateException.class, () -> cache.forOwner(owner));
        assertThrows(IllegalStateException.class, () -> view.get("fast"));
        assertThrows(IllegalStateException.class, () -> view.put("fast", "NNAPI"));
        assertThrows(IllegalStateException.class, () -> view.remove("fast"));
    }

    @Test public void missingKeysAreMissesAndNullWritesCannotEraseExistingValues() {
        RuntimeLease.Identity owner = owner("one", "generation", SESSION, ACTIVATION, PROCESS, 1);
        try (OwnerDetectorProviderCache cache = new OwnerDetectorProviderCache(owner)) {
            DetectorProviderCache view = cache.forOwner(owner);
            assertNull(view.get("missing")); view.remove("missing");
            view.put("fast", "CPU");
            assertThrows(NullPointerException.class, () -> view.get(null));
            assertThrows(NullPointerException.class, () -> view.put(null, "NNAPI"));
            assertThrows(NullPointerException.class, () -> view.put("fast", null));
            assertThrows(NullPointerException.class, () -> view.remove(null));
            assertEquals("CPU", view.get("fast"));
        }
    }

    @Test public void parallelModelLanesShareOnlyTheirBoundCache() throws Exception {
        RuntimeLease.Identity owner = owner("one", "generation", SESSION, ACTIVATION, PROCESS, 1);
        try (OwnerDetectorProviderCache cache = new OwnerDetectorProviderCache(owner)) {
            DetectorProviderCache view = cache.forOwner(owner);
            Thread fast = new Thread(() -> { for (int i = 0; i < 1000; i++) view.put("fast-" + i, "CPU"); });
            Thread quality = new Thread(() -> { for (int i = 0; i < 1000; i++) view.put("quality-" + i, "NNAPI"); });
            fast.start(); quality.start(); fast.join(); quality.join();
            for (int i = 0; i < 1000; i++) {
                assertEquals("CPU", view.get("fast-" + i));
                assertEquals("NNAPI", view.get("quality-" + i));
            }
        }
    }

    private static RuntimeLease.Identity owner(String id, String generation, String session,
            String activation, String process, long revision) {
        return new RuntimeLease.Identity(RuntimeTarget.internal(id), RuntimeOrigin.LOCAL_UI,
                generation, session, activation, process, revision);
    }
}
