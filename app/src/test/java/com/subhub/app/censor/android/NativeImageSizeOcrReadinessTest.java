package com.subhub.app.censor.android;

import static org.junit.Assert.*;
import java.util.Arrays;
import org.junit.Test;

public final class NativeImageSizeOcrReadinessTest {
    private final Object owner = new Object(), configuration = new Object();
    private final NativeImageSizeOcrReadiness readiness = new NativeImageSizeOcrReadiness();
    private NativeImageSizeSnapshot.Source source(long document, long content, long motion) {
        return new NativeImageSizeSnapshot.Source(owner, configuration, 7, document, content, motion);
    }
    @Test public void coldTextOnlyCaptureCannotPretendVisualFrameHasRun() {
        NativeImageSizeSnapshot.Source before = source(10, 20, 30);
        assertFalse(readiness.ready(before, 5, 1));
        assertFalse(NativeImageSizeOcrReadiness.allowOcr(true, true, false, readiness.ready(before, 5, 1), false));
        readiness.published(before, 11, 5, 1);
        // Retirement changed only visual-document authority; the next raster owns that new document.
        assertFalse(readiness.ready(before, 5, 1));
        NativeImageSizeSnapshot.Source next = source(11, 20, 30);
        assertTrue(readiness.ready(next, 5, 1));
        assertTrue(NativeImageSizeOcrReadiness.allowOcr(true, true, false, readiness.ready(next, 5, 1), false));
    }
    @Test public void nativeCandidatesDisabledTextOrDisabledOcrStillPreventOcr() {
        assertFalse(NativeImageSizeOcrReadiness.allowOcr(true, true, false, true, true));
        assertFalse(NativeImageSizeOcrReadiness.allowOcr(true, false, false, true, false));
        assertFalse(NativeImageSizeOcrReadiness.allowOcr(false, true, false, true, false));
    }
    @Test public void everySourceAndPresentationBoundaryInvalidatesReadiness() {
        readiness.published(source(10, 20, 30), 11, 5, 1);
        for (NativeImageSizeSnapshot.Source changed : Arrays.asList(source(12, 20, 30), source(11, 21, 30), source(11, 20, 31),
                new NativeImageSizeSnapshot.Source(new Object(), configuration, 7, 11, 20, 30),
                new NativeImageSizeSnapshot.Source(owner, new Object(), 7, 11, 20, 30),
                new NativeImageSizeSnapshot.Source(owner, configuration, 8, 11, 20, 30))) {
            assertFalse(readiness.ready(changed, 5, 1));
        }
        assertFalse(readiness.ready(source(11, 20, 30), 6, 1));
        assertFalse(readiness.ready(source(11, 20, 30), 5, 2));
    }
    @Test public void unknownTransitionOrResetClearsOnlyIndependentReadiness() {
        readiness.published(source(10, 20, 30), 11, 5, 1);
        readiness.clear();
        assertFalse(readiness.ready(source(11, 20, 30), 5, 1));
        assertFalse(NativeImageSizeOcrReadiness.allowOcr(true, true, false, false, false));
        // The established actual visual-frame contract remains independently sufficient.
        assertTrue(NativeImageSizeOcrReadiness.allowOcr(true, true, true, false, false));
    }
    @Test public void invalidPublicationCannotCreateOrRetainAuthority() {
        readiness.published(source(10, 20, 30), 11, 5, 1);
        readiness.published(source(10, 20, 30), 9, 5, 1);
        assertFalse(readiness.ready(source(11, 20, 30), 5, 1));
        readiness.published(null, 11, 5, 1);
        assertFalse(readiness.ready(source(11, 20, 30), 5, 1));
    }
    @Test public void nextQualifiedPublicationRestoresReadinessAfterSourceChange() {
        readiness.published(source(10, 20, 30), 11, 5, 1);
        NativeImageSizeSnapshot.Source changed = source(11, 21, 31);
        assertFalse(readiness.ready(changed, 5, 1));
        readiness.published(changed, 11, 5, 1);
        assertTrue(readiness.ready(changed, 5, 1));
        assertTrue(NativeImageSizeOcrReadiness.allowOcr(true, true, false, readiness.ready(changed, 5, 1), false));
    }
}
