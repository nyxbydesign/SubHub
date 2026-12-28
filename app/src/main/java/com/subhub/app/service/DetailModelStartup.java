package com.subhub.app.service;

import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.diagnostics.CensorLabCensorSession;

/** Only the model can survive a selected-app switch. No frame or result takes this route. */
final class DetailModelStartup {
    record Request(long session, long screen, DetectorConfig config, CensorLabCensorSession.Stamp recording) {
        boolean current(CaptureEpoch epoch, long generation, DetectorConfig settings) {
            return session == epoch.activation() && screen == generation && config == settings
                    && recording.isCurrent() && epoch.recordingCurrent();
        }
    }

    // Main-thread publication and settings changes are the only producers. A new
    // activation may queue behind a retired provider that is still in native code.
    private Request requested;

    Request claim(CaptureEpoch epoch, long screen, DetectorConfig config) {
        var recording = CensorLabCensorSession.stamp();
        if (epoch.activation() == 0 || !epoch.recordingCurrent() || !recording.isCurrent()
                || requested != null && requested.current(epoch, screen, config)) return null;
        requested = new Request(epoch.activation(), screen, config, recording);
        return requested;
    }
}
