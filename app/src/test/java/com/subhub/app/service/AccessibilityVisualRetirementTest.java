package com.subhub.app.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import org.junit.Test;

public final class AccessibilityVisualRetirementTest {
    @Test public void waitsForProducerAndBothIndependentModelLanes() {
        ArrayDeque<Runnable> capture = new ArrayDeque<>();
        ArrayDeque<Runnable> fast = new ArrayDeque<>();
        ArrayDeque<Runnable> quality = new ArrayDeque<>();
        List<String> observed = new ArrayList<>();
        List<Throwable> failures = new ArrayList<>();
        AccessibilityVisualRetirement retirement = new AccessibilityVisualRetirement();
        capture.add(() -> observed.add("last capture offer"));
        fast.add(() -> observed.add("last fast call"));
        quality.add(() -> observed.add("last quality call"));

        retirement.start(capture::add, () -> observed.add("discard pending"),
                fast::add, () -> observed.add("fast close"),
                quality::add, () -> {
                    assertFalse(retirement.drained());
                    observed.add("quality close");
                }, failures::add);

        assertFalse(retirement.drained());
        assertEquals(1, fast.size());
        assertEquals(1, quality.size());
        capture.remove().run();
        capture.remove().run();
        fast.remove().run();
        fast.remove().run();
        assertFalse(retirement.drained());
        quality.remove().run();
        quality.remove().run();
        assertTrue(retirement.drained());
        assertTrue(failures.isEmpty());
        assertEquals(Arrays.asList("last capture offer", "discard pending",
                "last fast call", "fast close", "last quality call", "quality close"), observed);
    }

    @Test public void failedCloseCannotSettleRetirementOrSkipOtherLane() {
        List<Throwable> failures = new ArrayList<>();
        List<String> observed = new ArrayList<>();
        AccessibilityVisualRetirement retirement = new AccessibilityVisualRetirement();
        IllegalStateException failed = new IllegalStateException("native close failed");

        retirement.start(Runnable::run, () -> {}, Runnable::run, () -> { throw failed; },
                Runnable::run, () -> observed.add("quality close"), failures::add);

        assertFalse(retirement.drained());
        assertEquals(Arrays.asList(failed), failures);
        assertEquals(Arrays.asList("quality close"), observed);
    }

    @Test public void rejectedLaneIsNotAClosureReceipt() {
        List<Throwable> failures = new ArrayList<>();
        AccessibilityVisualRetirement retirement = new AccessibilityVisualRetirement();
        RejectedExecutionException refused = new RejectedExecutionException("lane stopped");
        List<String> observed = new ArrayList<>();

        retirement.start(Runnable::run, () -> {}, callback -> { throw refused; },
                () -> observed.add("fast close"), Runnable::run,
                () -> observed.add("quality close"), failures::add);

        assertFalse(retirement.drained());
        assertEquals(Arrays.asList(refused), failures);
        assertEquals(Arrays.asList("quality close"), observed);
    }
}
