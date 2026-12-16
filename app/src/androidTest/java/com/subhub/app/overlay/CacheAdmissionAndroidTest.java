package com.subhub.app.overlay;

import androidx.test.core.app.ApplicationProvider;
import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.detection.ObjectTracker;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

public final class CacheAdmissionAndroidTest {
    @Test public void countsOnlyRequestedCacheEntriesThatSurviveLiveOverlapFiltering() {
        CensorOverlayView view = new CensorOverlayView(ApplicationProvider.getApplicationContext());
        BBox box = new BBox(20, 80, 30, 30);
        Detection cached = region(box, "world-cache:test");
        Detection quality = region(new BBox(70, 120, 20, 20), "current-quality:test");
        try {
            view.setWorldTracksAndCache(List.of(), List.of(cached, quality), 100, 200, null,
                    0, 0, 0, 0, 100, 200, null);
            assertEquals(1, view.admittedCachedRegionCount(List.of(cached)));
            assertEquals(2, view.admittedCachedRegionCount(List.of(cached, quality)));
            ObjectTracker tracker = new ObjectTracker(DetectorConfig.builder().build());
            view.setWorldTracksAndCache(tracker.update(List.of(region(box, null))),
                    List.of(cached, quality), 100, 200, null, 0, 0, 0, 0, 100, 200, null);
            assertEquals(0, view.admittedCachedRegionCount(List.of(cached)));
            assertEquals(1, view.admittedCachedRegionCount(List.of(quality)));
            view.clearContent();
            assertEquals(0, view.admittedCachedRegionCount(List.of(cached, quality)));
        } finally { view.release(); }
    }

    @Test public void emptyMotionAdvancesTheCameraWithoutClaimingTheNextSceneDraw() throws Exception {
        CensorOverlayView view = new CensorOverlayView(ApplicationProvider.getApplicationContext());
        var pending = CensorOverlayView.class.getDeclaredField("motionDrawPending");
        var camera = CensorOverlayView.class.getDeclaredField("contentOffsetY");
        pending.setAccessible(true);
        camera.setAccessible(true);
        try {
            view.layout(0, 0, 100, 200);
            view.offsetContent(0, -40, false);
            assertEquals(-40f, camera.getFloat(view), 0f);
            assertEquals(false, pending.getBoolean(view));
            Detection cached = region(new BBox(10, 70, 30, 30), "world-cache:one");
            view.setWorldTracksAndCache(List.of(), List.of(cached), 100, 200, null,
                    0, 0, 0, 0, 100, 200, null);
            assertEquals(false, pending.getBoolean(view));
            view.offsetContent(0, 10, false);
            assertEquals(true, pending.getBoolean(view));
            view.setWorldTracksAndCache(List.of(), List.of(), 100, 200, null,
                    0, 0, 0, 0, 100, 200, null);
            assertEquals(false, pending.getBoolean(view));
            assertEquals(-30f, camera.getFloat(view), 0f);
            Detection text = new Detection("TEXT_EXPLICIT", "text_smut", .95f,
                    new BBox(15, 60, 60, 20), true, true, Detection.ObservationSource.ACCESSIBILITY,
                    Detection.GeometryQuality.EXACT, "node:one");
            view.setWorldTextDetections(List.of(text), 100, 200, 0, 30, 100, 200);
            view.offsetContent(0, 30, false);
            assertEquals(true, pending.getBoolean(view));
            assertEquals(0f, camera.getFloat(view), 0f);
            view.clearContent();
            assertEquals(false, pending.getBoolean(view));
        } finally { view.release(); }
    }

    private static Detection region(BBox box, String anchor) {
        return new Detection("FACE_FEMALE", "face", .95f, box, true, false,
                Detection.ObservationSource.VISUAL, Detection.GeometryQuality.MODEL, anchor);
    }
}
