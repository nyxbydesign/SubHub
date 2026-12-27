package com.subhub.app.service;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.text.TextSmutConfig;

import org.junit.Test;
import java.util.List;

import static org.junit.Assert.*;

public final class NativeTextEvidenceTest {
    private long now = 100;
    private int armed, cancelled, retired;
    private final TextSmutConfig config = new TextSmutConfig(true, 1, null);
    private final NativeTextEvidence owner = new NativeTextEvidence(
            () -> now, () -> armed++, () -> cancelled++, () -> retired++);
    private final NativeTextEvidence.Frame frame = frame(config, 0, 0);
    private final Detection first = line(20);
    private final Detection second = line(200);

    private static Detection line(int y) {
        return new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .96f,
                new BBox(30, y, 150, 25), true, false,
                Detection.ObservationSource.ACCESSIBILITY, Detection.GeometryQuality.EXACT, "synthetic:" + y);
    }

    private static NativeTextEvidence.Frame frame(TextSmutConfig config, long motion, long y) {
        return new NativeTextEvidence.Frame(7, config, 2, 4, motion, 8, 500, 1000, 0, y);
    }

    private NativeTextEvidence.Scan scan(Detection... detections) {
        return owner.scan(owner.revision(), frame, List.of(detections), true, () -> true);
    }

    @Test public void invalidationRetainsOnlyTheLastCompleteSnapshotAndItsFirstDeadline() {
        var initial = scan(first);
        assertEquals(1, owner.confirm(initial, List.of(first), () -> true).getNewlyConfirmedCandidates());
        var complete = owner.snapshot();
        var pending = scan(first, second);
        assertSame(complete, owner.snapshot());
        now = 120;
        owner.invalidate(false);
        now = 200;
        owner.invalidate(false);
        assertNull(owner.confirm(pending, List.of(second), () -> true));
        assertEquals(1, armed);
        assertEquals(1, cancelled);
        assertSame(complete, owner.snapshot());
        assertEquals(List.of(first), owner.source(complete, 7, 2, config, 1120).detections());
        assertNull(owner.source(complete, 7, 2, config, 1121));
        // A rejected confirmation cannot make the new line eligible for a bridged miss.
        var next = scan(first);
        assertEquals(0, next.result().getBridgedConfirmed());
        assertEquals(List.of(first), owner.snapshot().detections);
        assertEquals(2, cancelled);
    }

    @Test public void onlyTheOwningScanCanConfirmOrCancelANewerExpiry() {
        var old = scan(first);
        var latest = scan(second);
        assertFalse(owner.awaits(old));
        assertNull(owner.confirm(old, List.of(first), () -> true));
        assertTrue(owner.awaits(latest));
        var result = owner.confirm(latest, List.of(second), () -> true);
        assertEquals(1, result.getNewlyConfirmedCandidates());
        assertEquals(List.of(second), owner.snapshot().detections);
        owner.invalidate(true);
        assertFalse(owner.hasCandidates());
        assertNull(owner.confirm(latest, List.of(second), () -> true));
        assertEquals(1, cancelled);
        assertEquals(1, armed);
    }

    @Test public void changedSettingsRequireFreshEvidenceButMotionKeepsAnObservedAnchor() {
        scan(first);
        var replacement = new TextSmutConfig(true, 1, null);
        var changed = owner.scan(owner.revision(), frame(replacement, 0, 0),
                List.of(first), true, () -> true);
        assertEquals(1, changed.number());
        assertEquals(1, changed.result().getPendingCandidates());
        owner.invalidate(true);
        var moved = owner.scan(owner.revision(), frame(replacement, 1, 140),
                List.of(first), true, () -> true);
        assertEquals(1, moved.result().getConfirmedPresent());
        var displayed = owner.snapshot();
        assertEquals(140, owner.source(displayed, 7, 2, replacement, now).y());
        assertNull(owner.source(displayed, 7, 2, config, now));
        assertNull(owner.source(displayed, 7, 3, replacement, now));
    }

    @Test public void retiredScanCannotSeedConfirmationSuppressOcrOrOverwriteTheNextScene() {
        long stale = owner.revision();
        owner.reset();
        assertNull(owner.scan(stale, frame, List.of(first), false, () -> true));
        assertNull(owner.scan(owner.revision(), frame, List.of(first), false, () -> false));
        assertEquals(0, retired);
        assertFalse(owner.hasCandidates());
        var current = scan(first);
        assertEquals(1, current.number());
        assertEquals(1, current.result().getPendingCandidates());
        assertTrue(owner.hasCandidates());
        assertEquals(1, retired);
        owner.reset();
        assertNull(owner.confirm(current, List.of(first), () -> true));
        assertFalse(owner.hasCandidates());
        assertSame(TextDetectionSnapshot.EMPTY, owner.snapshot());
        assertEquals(1, scan(first).result().getPendingCandidates());
    }
}
