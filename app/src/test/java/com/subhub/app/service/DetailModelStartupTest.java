package com.subhub.app.service;

import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.diagnostics.CensorLabCensorSession;
import org.junit.Test;
import static org.junit.Assert.*;

public final class DetailModelStartupTest {
    private final CaptureEpoch epoch = new CaptureEpoch();
    private final DetailModelStartup startup = new DetailModelStartup();
    private final DetectorConfig medium = DetectorConfig.builder().build();

    @Test public void selectedAppsShareOnlyTheModelAndDoNotRepeatWarmup() {
        assertNull(startup.claim(epoch, 1, medium));
        epoch.beginActivation();
        long frame = epoch.token();
        var request = startup.claim(epoch, 1, medium);
        epoch.invalidate();
        assertFalse(epoch.accepts(frame, true, true));
        assertTrue(request.current(epoch, 1, medium));
        assertNull(startup.claim(epoch, 1, medium));
    }

    @Test public void aRetiringProviderCannotConsumeItsSuccessorsOnlyRequest() {
        epoch.beginActivation();
        var pending = startup.claim(epoch, 1, medium);
        epoch.endActivation();
        epoch.beginActivation();
        var next = startup.claim(epoch, 1, medium);
        assertFalse(pending.current(epoch, 1, medium));
        assertTrue(next.current(epoch, 1, medium));
        assertFalse(next.current(epoch, 2, medium));
        var unlocked = startup.claim(epoch, 2, medium);
        DetectorConfig changed = medium.toBuilder().inferenceThreads(4).build();
        assertFalse(unlocked.current(epoch, 2, changed));
        assertTrue(startup.claim(epoch, 2, changed).current(epoch, 2, changed));
    }

    @Test public void labTransitionsRevokeAQueuedModelEvenAfterRecordingStops() {
        epoch.beginActivation();
        var before = startup.claim(epoch, 1, medium);
        try (var recording = CensorLabCensorSession.acquire()) {
            assertFalse(before.current(epoch, 1, medium));
            assertNull(startup.claim(epoch, 1, medium));
        }
        epoch.afterRecordingReset(CensorLabCensorSession.stamp());
        assertFalse(before.current(epoch, 1, medium));
        assertTrue(startup.claim(epoch, 1, medium).current(epoch, 1, medium));
    }
}
