package com.subhub.app.service;

import static org.junit.Assert.*;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.ObjectTracker;
import com.subhub.app.detection.TrackedObject;
import com.subhub.app.detection.text.DetectionFusion;
import com.subhub.app.penance.DwellInfractionTracker;
import com.subhub.app.stats.StatsRepository;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** The existing tracker, confirmation selector and dwell episode need no visual model result. */
public final class BelowMinimumTextTrackingTest {
    @Test public void repeatedNativeAndOcrObservationsKeepOneConfirmedIdentityAndOneDwellCharge() throws Exception {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        DwellInfractionTracker dwell = new DwellInfractionTracker();
        int identity = -1, dwellCharges = 0;
        for (int frame = 0; frame < 12; frame++) {
            List<Detection> text = DetectionFusion.merge(Collections.emptyList(),
                    Collections.singletonList(nativeText()), Collections.singletonList(ocrText()));
            assertEquals("Native and OCR observations describe one text censor", 1, text.size());
            List<TrackedObject> tracks = tracker.update(text, 1_000_000_000L + frame * 250_000_000L);
            assertEquals(1, tracks.size());
            if (identity < 0) identity = tracks.get(0).getId();
            assertEquals(identity, tracks.get(0).getId());
            assertEquals(0, tracks.get(0).getFramesMissing());
            assertEquals("text_smut", tracks.get(0).getCategory());
            List<Integer> counted = confirmedIds(tracks);
            if (frame < 4) assertTrue("Keep the normal five-observation statistics threshold", counted.isEmpty());
            else assertEquals(Collections.singletonList(identity), counted);
            int charged = dwell.update(tracks, 1_000L + frame * 250L, 1_000L, false);
            assertEquals("Dwell reaches its threshold at one second, independently of counting",
                    frame == 4 ? 1 : 0, charged);
            dwellCharges += charged;
        }
        assertEquals("Repeating the same text does not create another dwell episode", 1, dwellCharges);
        assertEquals(1, tracker.activeTracks().size());
    }

    @Test public void emptyTextCapturesReconcileRetainedTracksOutOfStatistics() throws Exception {
        ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
        List<TrackedObject> tracks = Collections.emptyList();
        for (int frame = 0; frame < 5; frame++) {
            tracks = tracker.update(Collections.singletonList(nativeText()), 1_000_000_000L + frame * 100_000_000L);
        }
        assertEquals(1, confirmedIds(tracks).size());
        int previousId = tracks.get(0).getId();
        for (int frame = 0; frame < 3; frame++) {
            tracks = tracker.update(Collections.emptyList(), 10_000_000_000L + frame * 1_000_000_000L);
            assertTrue("Missed text is not a new statistics observation", confirmedIds(tracks).isEmpty());
        }
        assertTrue(tracks.isEmpty());
        assertTrue(tracker.activeTracks().isEmpty());
        List<TrackedObject> returned = tracker.update(Collections.singletonList(nativeText()), 20_000_000_000L);
        assertEquals(1, returned.size());
        assertNotEquals("Returning text starts a new identity after the old track aged out",
                previousId, returned.get(0).getId());
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> confirmedIds(List<TrackedObject> tracks) throws Exception {
        Method selector = StatsRepository.class.getDeclaredMethod("trackIds", List.class);
        selector.setAccessible(true);
        return (List<Integer>) selector.invoke(null, tracks);
    }

    private static Detection nativeText() {
        return new Detection("TEXT_SMUT_ACCESSIBILITY_EXPLICIT", "text_smut", .95f,
                new BBox(30, 80, 160, 40), true, false,
                Detection.ObservationSource.ACCESSIBILITY, Detection.GeometryQuality.EXACT, "synthetic:body");
    }
    private static Detection ocrText() {
        return new Detection("TEXT_SMUT_OCR_EXPLICIT", "text_smut", .9f,
                new BBox(31, 81, 158, 39), true, false,
                Detection.ObservationSource.OCR, Detection.GeometryQuality.ESTIMATED, null);
    }
}
