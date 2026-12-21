package com.subhub.app.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import static org.junit.Assert.*;

public final class AccessibilityScenePresenterTest {
    private final AccessibilityTaskQueues callbacks = new AccessibilityTaskQueues();
    private final ArrayDeque<Runnable> ticks = new ArrayDeque<>();
    private final List<String> actions = new ArrayList<>();

    private AccessibilityScenePresenter.Frame frame(String id) {
        return new AccessibilityScenePresenter.Frame(
                () -> actions.add("present " + id), () -> actions.add("release " + id));
    }

    @Test public void processingAndDiscardedScenesCannotOpenPublicationGates() {
        try (var presenter = new AccessibilityScenePresenter(callbacks, ticks::add, null)) {
            assertFalse(presenter.hasProcessed());
            assertTrue(presenter.markProcessed());
            assertTrue(presenter.hasProcessed());
            assertFalse(presenter.markProcessed());
            presenter.submit(new AccessibilityScenePresenter.Frame(
                    () -> presenter.overlayAccepted(true), () -> actions.add("released")));
            // The replacement reaches main but its document is no longer current.
            presenter.submit(frame("stale"));
            assertFalse(presenter.hasPublished());
            ticks.remove().run();
            assertEquals(List.of("released", "present stale"), actions);
            assertFalse(presenter.hasPublished());
            assertFalse(presenter.hasPublishedVisual());
            presenter.submit(new AccessibilityScenePresenter.Frame(
                    () -> assertTrue(presenter.overlayAccepted(false)), () -> fail("disposed")));
            ticks.remove().run();
            assertTrue(presenter.hasPublished());
            assertFalse(presenter.hasPublishedVisual());
            presenter.submit(new AccessibilityScenePresenter.Frame(
                    () -> assertFalse(presenter.overlayAccepted(true)), () -> fail("disposed")));
            ticks.remove().run();
            assertFalse(presenter.overlayAccepted(false));
            assertTrue(presenter.hasPublishedVisual());
        }
    }

    @Test public void oldWorkerCannotAdvanceTheNextActivationsReadiness() {
        var old = new AccessibilityScenePresenter(callbacks, ticks::add, null);
        old.close();
        try (var next = new AccessibilityScenePresenter(callbacks, ticks::add, null)) {
            old.markProcessed();
            old.submit(new AccessibilityScenePresenter.Frame(
                    () -> old.overlayAccepted(true), () -> actions.add("late")));
            assertEquals(List.of("late"), actions);
            assertFalse(next.hasProcessed());
            assertFalse(next.hasPublished());
            assertTrue(next.markProcessed());
            assertTrue(next.overlayAccepted(true));
            assertTrue(next.hasPublishedVisual());
        }
    }

    @Test public void displayRefusalReleasesImmediatelyAndAllowsAnotherTurn() {
        AtomicBoolean refuse = new AtomicBoolean(true);
        try (var presenter = new AccessibilityScenePresenter(callbacks,
                turn -> !refuse.getAndSet(false) && ticks.add(turn), null)) {
            presenter.submit(frame("a"));
            assertEquals(List.of("release a"), actions);
            assertEquals(0, callbacks.outstanding());
            presenter.submit(frame("b"));
            presenter.submit(frame("c"));
            assertEquals(1, ticks.size());
            ticks.remove().run();
            assertEquals(List.of("release a", "release b", "present c"), actions);
            assertEquals(0, callbacks.outstanding());
        }
    }

    @Test public void discardedAdmissionCannotTakeTheNextTurn() {
        ArrayDeque<Runnable> admitted = new ArrayDeque<>(), cancelled = new ArrayDeque<>();
        try (var presenter = new AccessibilityScenePresenter(callbacks, ticks::add, (accept, discard) -> {
            admitted.add(accept);
            cancelled.add(discard);
            return true;
        })) {
            presenter.submit(frame("a"));
            presenter.submit(frame("b"));
            assertTrue(ticks.isEmpty());
            assertEquals(1, admitted.size());
            Runnable reject = cancelled.remove();
            reject.run();
            presenter.submit(frame("c"));
            reject.run();
            admitted.removeLast().run();
            ticks.remove().run();
            assertEquals(List.of("release a", "release b", "present c"), actions);
        }
    }

    @Test public void rejectedAdmissionAndDisplayAfterAdmissionBothRetireOwnership() {
        ArrayDeque<Runnable> admitted = new ArrayDeque<>();
        try (var presenter = new AccessibilityScenePresenter(callbacks, turn -> false, (accept, discard) -> {
            if (actions.isEmpty()) return false;
            return admitted.add(accept);
        })) {
            presenter.submit(frame("a"));
            assertEquals(List.of("release a"), actions);
            presenter.submit(frame("b"));
            admitted.remove().run();
            assertEquals(List.of("release a", "release b"), actions);
            assertEquals(0, callbacks.outstanding());
        }
    }

    @Test public void throwingDisplayMayStillDeliverItsRelayButNotItsPixels() {
        try (var presenter = new AccessibilityScenePresenter(callbacks, turn -> {
            ticks.add(turn);
            throw new IllegalStateException("unknown enqueue result");
        }, null)) {
            assertThrows(IllegalStateException.class, () -> presenter.submit(frame("a")));
            assertTrue(callbacks.failed());
            assertEquals(1, callbacks.outstanding());
            ticks.remove().run();
            assertEquals(0, callbacks.outstanding());
            assertEquals(List.of("release a"), actions);
        }
    }

    @Test public void closeDuringPresentationCannotRecycleAnAdoptedFrame() {
        var presenter = new AccessibilityScenePresenter(callbacks, ticks::add, null);
        presenter.submit(new AccessibilityScenePresenter.Frame(() -> {
            presenter.submit(frame("b"));
            presenter.close();
            actions.add("adopted");
        }, () -> fail("Already adopted")));
        ticks.remove().run();
        assertEquals(List.of("release b", "adopted"), actions);
        assertTrue(ticks.isEmpty());
        assertEquals(0, callbacks.outstanding());
    }

    @Test public void delayedCompletionCannotReplaceSuccessorPixels() {
        var old = new AccessibilityScenePresenter(callbacks, ticks::add, null);
        old.submit(frame("queued"));
        old.close();
        try (var successor = new AccessibilityScenePresenter(callbacks, ticks::add, null)) {
            successor.submit(frame("current"));
            old.submit(frame("late"));
            ticks.remove().run();
            ticks.remove().run();
            assertEquals(List.of("release queued", "release late", "present current"), actions);
            assertEquals(0, callbacks.outstanding());
        }
    }
}
