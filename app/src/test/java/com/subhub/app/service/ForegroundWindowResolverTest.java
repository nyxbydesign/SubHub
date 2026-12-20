package com.subhub.app.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import com.subhub.app.service.ForegroundWindowResolver.Candidate;

import org.junit.Test;

import java.util.List;

public final class ForegroundWindowResolverTest {
    @Test public void focusedCodexWindowWinsOverStaleActiveXWindow() {
        ForegroundWindowResolver.Candidate selected = ForegroundWindowResolver.select(List.of(
                candidate("com.twitter.android", 10, true, false, 2),
                candidate("com.openai.chatgpt", 11, true, true, 3)), "com.example.ime");

        assertEquals("com.openai.chatgpt", selected.packageName);
        assertEquals(11, selected.windowId);
    }

    @Test public void transientSystemWindowDoesNotReplaceTheUnderlyingApp() {
        ForegroundWindowResolver.Candidate selected = ForegroundWindowResolver.select(List.of(
                candidate("com.twitter.android", 10, true, false, 2),
                candidate("com.android.systemui", 20, true, true, 9)), "com.example.ime");

        assertEquals("com.twitter.android", selected.packageName);
    }

    @Test public void focusedApplicationOverlayDoesNotReplaceProtectedWindowStillInStack() {
        ForegroundWindowResolver.Candidate selected = ForegroundWindowResolver.select(List.of(
                candidate("org.chromium.chrome.stable", 10, false, false, 2),
                candidate("com.pryshedko.mtisland", 20, true, true, 9)),
                "com.example.ime", "org.chromium.chrome.stable");

        assertEquals("org.chromium.chrome.stable", selected.packageName);
        assertEquals(10, selected.windowId);
    }

    @Test public void focusedApplicationWinsOnceProtectedWindowLeavesStack() {
        ForegroundWindowResolver.Candidate selected = ForegroundWindowResolver.select(List.of(
                candidate("com.pryshedko.mtisland", 20, true, true, 9)),
                "com.example.ime", "org.chromium.chrome.stable");

        assertEquals("com.pryshedko.mtisland", selected.packageName);
        assertEquals(20, selected.windowId);
    }

    private static final class Roots implements ForegroundWindowResolver.Windows<Candidate> {
        final java.util.Set<Integer> reads = new java.util.HashSet<>();

        @Override public boolean isApplication(Candidate w) { return w.windowId >= 0; }

        @Override public int rank(Candidate w) {
            return ForegroundWindowResolver.rank(w.focused, w.active, w.layer);
        }

        @Override public Candidate read(Candidate w) {
            if (!reads.add(w.windowId)) throw new AssertionError("Repeated root read");
            return w.packageName.isEmpty() ? null : w;
        }
    }

    @Test public void unbeatableWindowNeedsOnlyOneRootAndRetainsFirstTie() {
        var roots = new Roots();
        var top = candidate("protected", 2, true, true, 5);
        var windows = java.util.Arrays.asList(null, candidate("overlay", -1, true, true, 10),
                candidate("background", 1, false, false, 1), top,
                candidate("protected", 3, true, true, 5));
        assertSame(top, ForegroundWindowResolver.readApplication(windows, roots,
                " protected ", () -> "ime"));
        assertEquals(java.util.Set.of(2), roots.reads);
    }

    @Test public void lazySelectionMatchesFullRootSelectionAcrossWindowPairs() {
        String[] packages = {"", "ime", "com.android.systemui", "protected", "other"};
        for (String preferred : new String[]{"", "protected"}) {
            for (String a : packages) for (String b : packages) {
                for (int i = 0; i < 8; i++) for (int j = 0; j < 8; j++) {
                    var windows = List.of(candidate(a, 1, (i & 1) != 0, (i & 2) != 0, i >> 2),
                            candidate(b, 2, (j & 1) != 0, (j & 2) != 0, j >> 2));
                    var roots = new Roots();
                    assertSame(ForegroundWindowResolver.select(windows, "ime", preferred),
                            ForegroundWindowResolver.readApplication(windows, roots, preferred, () -> "ime"));
                }
            }
        }
    }

    @Test public void rejectedTopDoesNotFreezeImeAcrossOtherRootReads() {
        var first = candidate("ime", 1, true, true, 3);
        var second = candidate("other", 2, false, false, 1);
        var roots = new Roots();
        assertSame(first, ForegroundWindowResolver.readApplication(List.of(first, second), roots,
                "", () -> roots.reads.size() == 1 ? "ime" : "other"));
        assertEquals(java.util.Set.of(1, 2), roots.reads);
    }

    private static ForegroundWindowResolver.Candidate candidate(
            String packageName, int id, boolean active, boolean focused, int layer) {
        return new ForegroundWindowResolver.Candidate(
                packageName, id, active, focused, layer);
    }
}
