package com.subhub.app.service;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.text.TextSmutConfig;

import android.view.accessibility.AccessibilityEvent;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

public final class ScreenshotOcrTest {
    private final AtomicLong expiry = new AtomicLong();
    private final ScreenshotOcr owner = new ScreenshotOcr(expiry::set);
    private final TextSmutConfig config = new TextSmutConfig(true, 1, null);
    private final List<Detection> line = List.of(new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .95f,
            new BBox(30, 120, 180, 20), true, false,
            Detection.ObservationSource.OCR, Detection.GeometryQuality.ESTIMATED, null));

    private ScreenshotOcr.Source source() {
        return new ScreenshotOcr.Source(owner.bind(7, 2, config), 3, 0, 0, 500, 1000, CaptureViewport.FULL);
    }

    @Test public void delayedRecognitionCannotReviveAfterAnInterveningNativeCaption() {
        var old = source();
        var work = owner.begin(old.scope(), 1000, 0);
        AtomicInteger releases = new AtomicInteger();
        work.ownPixels(releases::incrementAndGet);
        owner.invalidate();
        assertFalse(work.current());
        assertEquals(0, releases.get());
        assertNull(owner.begin(source().scope(), 1500, 0));
        work.releasePixels();
        assertEquals(1, releases.get());
        assertEquals(1, owner.lifetime.outstanding());
        assertNull(owner.accept(old, line, 2000, () -> true));
        work.finish(2000);
        assertEquals(1, releases.get());
        assertEquals(0, owner.lifetime.outstanding());
        assertNull(owner.begin(old.scope(), 2001, 0));
        var fresh = source();
        var next = owner.begin(fresh.scope(), 2001, 0);
        assertNotNull(next);
        assertTrue(owner.accept(fresh, line, 2100, () -> true).needsConfirmation());
        next.finish(2100);
        assertNull(owner.begin(fresh.scope(), 2749, 0));
        var confirmation = owner.begin(fresh.scope(), 2750, 0);
        assertNotNull(confirmation);
        assertEquals(1, owner.accept(fresh, line, 2800, () -> true).getConfirmedPresent());
        confirmation.finish(2800);
        assertEquals(2800, expiry.get());
        assertNull(owner.accept(old, List.of(), 3000, () -> true));
        assertEquals(2800, expiry.get());
        assertEquals(1, owner.source(7, 2, config, 3000).detections().size());
        assertNull(owner.begin(fresh.scope(), 5799, 0));
    }

    @Test public void repeatedTextChangesRespectAdmissionWithoutRestartingTheTimerAtCallback() {
        var original = source();
        var work = owner.begin(original.scope(), 1000, 0);
        owner.textChanged();
        owner.textChanged();
        assertNull(owner.accept(original, line, 2800, () -> true));
        work.finish(2800);
        assertNull(owner.begin(source().scope(), 3999, 0));
        var next = owner.begin(source().scope(), 4000, 0);
        assertNotNull(next);
        next.finish(4200);
        assertNull(owner.begin(source().scope(), 7199, 0));
    }

    @Test public void recognitionFromBeforeResetCannotDelayOrReleaseNewWork() {
        var old = owner.begin(source().scope(), 1000, 0);
        owner.reset();
        old.finish(2000);
        var next = owner.begin(source().scope(), 2001, 0);
        assertNotNull(next);
        old.finish(2002);
        assertTrue(next.current());
        assertEquals(1, owner.lifetime.outstanding());
        owner.invalidate();
        next.finish(2100);
        assertNull(owner.begin(source().scope(), 2699, 2100));
        var settled = owner.begin(source().scope(), 2700, 2100);
        assertNotNull(settled);
        settled.finish(0L);
        assertEquals(0, owner.lifetime.outstanding());
    }

    @Test public void sealingWaitsForRecognitionAndTerminalDeliverySeparately() {
        var work = owner.begin(source().scope(), 1000, 0);
        AtomicInteger drained = new AtomicInteger(), pixels = new AtomicInteger();
        work.ownPixels(pixels::incrementAndGet);
        owner.lifetime.seal(drained::incrementAndGet);
        assertFalse(work.current());
        assertEquals(0, pixels.get());
        work.releasePixels();
        assertEquals(0, drained.get());
        assertFalse(owner.lifetime.drained());
        work.finish(1200);
        work.finish(1201);
        assertTrue(owner.lifetime.drained());
        assertEquals(1, drained.get());
        assertEquals(1, pixels.get());
        assertNull(owner.begin(source().scope(), 20000, 0));
    }

    @Test public void layoutChurnAloneDoesNotRevokeRecognition() {
        assertFalse(AccessibilityLegacyPipeline.replacesOcrText(AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED));
        assertFalse(AccessibilityLegacyPipeline.replacesOcrText(AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE));
        assertTrue(AccessibilityLegacyPipeline.replacesOcrText(AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
                | AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE));
        assertTrue(AccessibilityLegacyPipeline.replacesOcrText(AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_INVALID));
    }

    @Test public void changedCaptionCannotConfirmOrBridgeFromOldGeometry() {
        var old = source();
        assertTrue(owner.accept(old, line, 1000, () -> true).needsConfirmation());
        assertFalse(owner.textChanged());
        var next = source();
        assertTrue(owner.accept(next, line, 1700, () -> true).needsConfirmation());
        assertEquals(1, owner.accept(next, line, 2400, () -> true).getConfirmedPresent());
        assertTrue(owner.textChanged());
        assertNull(owner.source(7, 2, config, 2401));
        assertEquals(0, owner.accept(source(), List.of(), 3100, () -> true).getBridgedConfirmed());
    }
}
