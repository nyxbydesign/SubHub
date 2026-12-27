package com.subhub.app.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.RenderSourceReference;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class ContentSpaceRegionCacheTest {
    @Test public void reentryTracksQueryCameraAcrossReversalAndRejectsChangedGeometry() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        var seen = List.of(observation(7, 100, 300, 200, 240, 2, false));
        cache.observeCommittedScene(1, "feed", 100, 0, 0, 1344, 2992, 1344, 2992, false, seen);
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 0, 1344, 2992, 1344, 2992));
        cache.markDisplayed(cache.queryNearAsScreenDetections(1, "feed", 101, 0, 0, 1344, 2992, 1344, 2992));
        assertFalse(cache.needsViewportQuery(1, "feed", 0, 583, 1344, 2992, 1344, 2992));
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 1350, 1344, 2992, 1344, 2992));
        cache.markDisplayed(cache.queryNearAsScreenDetections(1, "feed", 102, 0, 1350, 1344, 2992, 1344, 2992));
        assertFalse(cache.needsViewportQuery(1, "feed", 447, 354, 1344, 2992, 1344, 2992));
        assertTrue(cache.needsViewportQuery(1, "feed", 448, 354, 1344, 2992, 1344, 2992));
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 353, 1344, 2992, 1344, 2992));
        assertTrue(cache.needsViewportQuery(2, "feed", 0, 1350, 1344, 2992, 1344, 2992));
        assertTrue(cache.needsViewportQuery(1, "other", 0, 1350, 1344, 2992, 1344, 2992));
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 1350, 1344, 2856, 1344, 2992));
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 1350, 1344, 2992, 2992, 1344));
        assertTrue(cache.queryNearAsScreenDetections(1, "feed", 103, 0, 1350,
                1344, 2992, 2992, 1344).isEmpty());
        assertEquals(0, cache.size());
        cache.observeCommittedScene(1, "feed", 104, 0, 1350, 1344, 2992, 2992, 1344, false, seen);
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 1350, 1344, 2992, 2992, 1344));
    }

    @Test public void rejectedReversalCannotSuppressReentryOrAdvanceTheDisplayedWindow() {
        var cache = new ContentSpaceRegionCache();
        var seen = List.of(observation(7, 100, 300, 200, 240, 2, false));
        cache.observeCommittedScene(1, "feed", 100, 0, 0, 1000, 2000, 1000, 2000, false, seen);
        var far = cache.queryNearAsScreenDetections(1, "feed", 200, 0, 7000, 1000, 2000, 1000, 2000);
        assertTrue(far.isEmpty());
        cache.markDisplayed(far);
        var rejected = cache.queryNearAsScreenDetections(1, "feed", 300, 0, 0, 1000, 2000, 1000, 2000);
        assertEquals(1, rejected.size());
        assertFalse(cache.needsViewportQuery(1, "feed", 0, 6900, 1000, 2000, 1000, 2000));
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 100, 1000, 2000, 1000, 2000));
        var back = cache.queryNearAsScreenDetections(1, "feed", 310, 0, 100, 1000, 2000, 1000, 2000);
        assertEquals(200, back.get(0).getBox().getY());
        cache.markDisplayed(back);
        assertFalse(cache.needsViewportQuery(1, "feed", 0, 100, 1000, 2000, 1000, 2000));

        cache.clear();
        cache.observeCommittedScene(1, "feed", 400, 0, 0, 1000, 2000, 1000, 2000, false, seen);
        cache.markDisplayed(back);
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 100, 1000, 2000, 1000, 2000));
    }

    @Test public void onlyAnAcceptedNewerWindowCanSupersedeThePreparedCache() {
        var cache = seeded();
        var far = new CaptureCamera.Pose(100, 7000, 3);
        var here = new CaptureCamera.Pose(-80, 120, 4);
        var pending = cache.queryNearAsScreenDetections(1, "surface", 110, 100, 7000, 1000, 2000, 1000, 2000);
        var back = cache.queryNearAsScreenDetections(1, "surface", 120, -80, 120, 1000, 2000, 1000, 2000);
        assertTrue(pending.isEmpty());
        assertEquals(1, back.size());
        assertSame(pending, cache.selectForFast(pending, far, here));
        cache.markReentered(back, here);
        assertSame(back, cache.selectForFast(pending, far, here));
        cache.markDisplayed(back);
        assertSame(back, cache.selectForFast(pending, far, here));
        var origin = ((com.subhub.app.overlay.RevocableRegions) back).origin();
        assertEquals(new BBox(180, 180, 200, 240), back.get(0).getBox());
        assertEquals(new BBox(0, -6700, 200, 240), origin.atCamera(
                back.get(0).getBox(), far.x(), far.y(), 1000, 2000, 1000, 2000));
        assertEquals(new BBox(90, -3260, 200, 240), origin.atCamera(
                back.get(0).getBox(), far.x(), far.y(), 500, 1000, 1000, 2000));
        assertSame(pending, cache.selectForFast(pending, far, new CaptureCamera.Pose(-80, 120, 6)));
        assertSame(pending, cache.selectForFast(pending, far, new CaptureCamera.Pose(-81, 120, 4)));
        assertSame(pending, cache.selectForFast(pending, here, here));
        var newer = cache.queryNearAsScreenDetections(1, "surface", 130, 100, 7000, 1000, 2000, 1000, 2000);
        assertSame(newer, cache.selectForFast(newer, far, here));
        cache.markDisplayed(newer);
        assertSame(pending, cache.selectForFast(pending, far, here));
        cache.markReentered(back, here);
        cache.clear();
        assertSame(pending, cache.selectForFast(pending, far, here));
        assertTrue(ContentSpaceRegionCache.forDisplay(back).isEmpty());
    }

    @Test public void onlyConsecutiveDisplayedOffsetsKeepTheReturnWindowCurrent() {
        var cache = seeded();
        var far = new CaptureCamera.Pose(100, 7000, 3);
        var here = new CaptureCamera.Pose(-80, 120, 4);
        var moved = new CaptureCamera.Pose(-50, 80, 5);
        var pending = cache.queryNearAsScreenDetections(1, "surface", 110, 100, 7000, 1000, 2000, 1000, 2000);
        var back = cache.queryNearAsScreenDetections(1, "surface", 120, -80, 120, 1000, 2000, 1000, 2000);
        cache.markReentered(back, here);
        cache.markShifted(-30, 40, new CaptureCamera.Pose(-50, 80, 6));
        assertSame(pending, cache.selectForFast(pending, far, new CaptureCamera.Pose(-50, 80, 6)));
        cache.markShifted(30, 40, moved);
        assertSame(pending, cache.selectForFast(pending, far, moved));
        cache.markShifted(-30, 40, moved);
        assertSame(back, cache.selectForFast(pending, far, moved));
        assertSame(pending, cache.selectForFast(pending, far, here));
        var origin = ((com.subhub.app.overlay.RevocableRegions) back).origin();
        assertEquals(-80, origin.x());
        assertEquals(120, origin.y());
        assertEquals(new BBox(150, 220, 200, 240), origin.atCamera(
                back.get(0).getBox(), moved.x(), moved.y(), 1000, 2000, 1000, 2000));
    }

    @Test public void reentryRetainsRevocationAndNeverCarriesAnExpiredQualityAddition() {
        var cache = seeded();
        var far = new CaptureCamera.Pose(0, 7000, 3);
        var here = new CaptureCamera.Pose(0, 0, 4);
        var pending = cache.queryNearAsScreenDetections(1, "surface", 110, 0, 7000, 1000, 2000, 1000, 2000);
        var back = cache.queryNearAsScreenDetections(1, "surface", 120, 0, 0, 1000, 2000, 1000, 2000);
        var transientDisplay = ContentSpaceRegionCache.withAdditions(back, List.of(back.get(0)));
        cache.markDisplayed(transientDisplay);
        assertSame(pending, cache.selectForFast(pending, far, here));
        cache.markReentered(back, here);
        var retained = cache.selectForFast(pending, far, here);
        assertEquals(1, retained.size());
        for (long time : new long[]{150, 200}) {
            cache.observeCommittedScene(1, "surface", time, 0, 0, 1000, 2000, 1000, 2000, true, List.of());
        }
        assertTrue(ContentSpaceRegionCache.forDisplay(retained).isEmpty());
        assertTrue(ContentSpaceRegionCache.forDisplay(cache.selectForFast(pending, far, here)).isEmpty());
    }

    @Test public void confirmedRegionLeavesAndReturnsWithoutAnotherObservation() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        cache.observeCommittedScene(1L, "chrome|7|webview", 1_000L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(observation(7, 100, 300, 200, 240, 2, false)));

        assertEquals(1, cache.size());
        assertTrue(cache.queryNearAsScreenDetections(1L, "chrome|7|webview", 1_100L,
                0L, 7_000L, 1_000, 2_000, 1_000, 2_000).isEmpty());
        List<Detection> returned = cache.queryNearAsScreenDetections(
                1L, "chrome|7|webview", 1_200L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000);

        assertEquals(1, returned.size());
        assertEquals(new BBox(100, 300, 200, 240), returned.get(0).getBox());
        assertTrue(returned.get(0).getAnchorKey().startsWith("world-cache:"));
    }

    @Test public void oneFrameFastCandidateNeverEntersMemory() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(observation(1, 20, 30, 80, 90, 1, false)));

        assertEquals(0, cache.size());
    }

    @Test public void atomicQualityCanConfirmFirstObservation() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                true, List.of(observation(1, 20, 30, 80, 90, 1, true)));

        assertEquals(1, cache.size());
    }

    @Test public void shortReversalRefreshesOnlyAfterACompleteDeparture() {
        var cache = new ContentSpaceRegionCache();
        var entry = new ContentSpaceRegionCache.Observation(-1, "FACE_FEMALE", "face_female", .9f,
                new BBox(100, 300, 200, 240), true, false, 0, 0, true, null, true);
        cache.observeCommittedScene(1, "feed", 100, 0, 0, 1000, 2000, 1000, 2000, false, List.of(entry));
        var hidden = cache.queryNearAsScreenDetections(1, "feed", 120, 0, 0, 1000, 2000, 1000, 2000);
        assertTrue(hidden.isEmpty());
        cache.markDisplayed(hidden);

        assertFalse(cache.needsViewportQuery(1, "feed", 299, 539, 1000, 2000, 1000, 2000));
        assertTrue(cache.needsViewportQuery(1, "feed", 300, 0, 1000, 2000, 1000, 2000));
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 540, 1000, 2000, 1000, 2000));
        assertFalse(cache.needsViewportQuery(1, "feed", 0, 0, 1000, 2000, 1000, 2000));

        var left = cache.queryNearAsScreenDetections(1, "feed", 140, 0, 540, 1000, 2000, 1000, 2000);
        assertEquals(1, left.size());
        cache.markReentered(left, new CaptureCamera.Pose(0, 540, 2));
        assertFalse(cache.needsViewportQuery(1, "feed", 0, 0, 1000, 2000, 1000, 2000));
        assertEquals(new BBox(100, -240, 200, 240), left.get(0).getBox());
        cache.clear();
        assertTrue(ContentSpaceRegionCache.forDisplay(left).isEmpty());
    }

    @Test public void discardedExitCannotLeaveTheDisplayedWindowPermanentlyDormant() {
        var cache = new ContentSpaceRegionCache();
        var entry = new ContentSpaceRegionCache.Observation(-1, "FACE_FEMALE", "face_female", .9f,
                new BBox(100, 300, 200, 240), true, false, 0, 0, true, null, true);
        cache.observeCommittedScene(1, "feed", 100, 0, 0, 1000, 2000, 1000, 2000, false, List.of(entry));
        var hidden = cache.queryNearAsScreenDetections(1, "feed", 120, 0, 0, 1000, 2000, 1000, 2000);
        cache.markDisplayed(hidden);
        // The worker observes departure but its result never reaches the renderer.
        assertEquals(1, cache.queryNearAsScreenDetections(1, "feed", 140, 300, 0,
                1000, 2000, 1000, 2000).size());
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 0, 1000, 2000, 1000, 2000));
        var back = cache.queryNearAsScreenDetections(1, "feed", 160, 0, 0, 1000, 2000, 1000, 2000);
        assertEquals(new BBox(100, 300, 200, 240), back.get(0).getBox());
        cache.markDisplayed(back);
        assertFalse(cache.needsViewportQuery(1, "feed", 0, 0, 1000, 2000, 1000, 2000));
        cache.markDisplayed(hidden);
        assertTrue(cache.needsViewportQuery(1, "feed", 0, 0, 1000, 2000, 1000, 2000));
    }

    @Test public void backfillStaysHiddenUntilItsSourceViewportHasDeparted() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        ContentSpaceRegionCache.Observation backfill =
                new ContentSpaceRegionCache.Observation(
                        -1, "FACE_FEMALE", "face_female", 0.9f,
                        new BBox(100, 300, 200, 240), true, false,
                        0, 0, true, null, true);
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(backfill));

        assertTrue(cache.queryNearAsScreenDetections(1L, "surface", 150L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000).isEmpty());
        cache.observeCommittedScene(1L, "surface", 175L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                true, Collections.emptyList());
        assertEquals(1, cache.size());

        // The offscreen near-query arms the memory; returning renders it immediately.
        cache.queryNearAsScreenDetections(1L, "surface", 200L,
                0L, 7_000L, 1_000, 2_000, 1_000, 2_000);
        assertEquals(1, cache.queryNearAsScreenDetections(1L, "surface", 250L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000).size());
    }

    @Test public void reusedBackfillSlotCannotInheritAnOldLiveTrackIdentity() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(observation(42, 20, 30, 80, 90, 2, false)));
        cache.clear();
        cache.observeCommittedScene(1L, "surface", 200L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(new ContentSpaceRegionCache.Observation(
                        -1, "FACE_FEMALE", "face_female", 0.9f,
                        new BBox(20, 30, 80, 90), true, false,
                        0, 0, true, null, true)));
        cache.observeCommittedScene(1L, "surface", 300L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(observation(42, 600, 700, 80, 90, 2, false)));

        List<Detection> visible = cache.queryNearAsScreenDetections(
                1L, "surface", 350L, 0L, 0L,
                1_000, 2_000, 1_000, 2_000);
        assertTrue(visible.stream().anyMatch(value -> value.getBox().getX() == 600));
    }

    @Test public void reusedSlotCannotInheritAnOldContradiction() {
        ContentSpaceRegionCache cache = seeded();
        cache.observeCommittedScene(1L, "surface", 150L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                true, Collections.emptyList());
        assertEquals(1, cache.size());
        cache.clear();
        cache.observeCommittedScene(1L, "surface", 200L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(observation(2, 600, 700, 80, 90, 2, false)));

        cache.observeCommittedScene(1L, "surface", 250L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                true, Collections.emptyList());

        assertEquals(1, cache.size());
    }

    @Test public void reusedSlotCannotInheritOldConfidence() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(new ContentSpaceRegionCache.Observation(
                        1, "FACE_FEMALE", "face_female", .99f,
                        new BBox(20, 30, 80, 90), true, false,
                        2, 0, false)));
        cache.clear();
        cache.observeCommittedScene(1L, "surface", 200L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(new ContentSpaceRegionCache.Observation(
                        2, "FACE_FEMALE", "face_female", .10f,
                        new BBox(600, 700, 80, 90), true, false,
                        2, 0, false)));

        List<Detection> result = cache.queryNearAsScreenDetections(
                1L, "surface", 250L, 0L, 0L,
                1_000, 2_000, 1_000, 2_000);
        assertEquals(.10f, result.get(0).getConfidence(), .001f);
    }

    @Test public void insetWindowCannotContradictARegionOutsideOrAcrossItsEdge() {
        ContentSpaceRegionCache cache = seeded();
        for (int top : new int[]{1000, 500, 100}) {
            var viewport = CaptureViewport.resolve(0, top, 1000, top + 2000, 1000, 2000, 1000, 3000);
            for (int i = 1; i <= 2; i++) {
                long time = 1200L - top + i;
                cache.observeCommittedScene(1L, "surface", time, 0L, 0L, 1000, 2000, 1000, 2000,
                        ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, time)
                                .inWindow(viewport), Collections.emptyList());
            }
            assertEquals(top == 100 ? 0 : 1, cache.size());
        }
    }

    @Test public void offscreenOmissionDoesNotAgeButTwoInViewUnifiedContradictionsDo() {
        ContentSpaceRegionCache cache = seeded();
        cache.observeCommittedScene(1L, "surface", 200L,
                0L, 3_000L, 1_000, 2_000, 1_000, 2_000,
                true, Collections.emptyList());
        assertEquals(1, cache.size());

        cache.observeCommittedScene(1L, "surface", 300L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                true, Collections.emptyList());
        assertEquals(1, cache.size());
        cache.observeCommittedScene(1L, "surface", 400L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                true, Collections.emptyList());
        assertEquals(0, cache.size());
    }

    @Test public void documentSurfaceViewportAndTtlFenceOldGeometry() {
        ContentSpaceRegionCache cache = seeded();
        assertTrue(cache.queryNearAsScreenDetections(2L, "surface", 200L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000).isEmpty());
        assertEquals(0, cache.size());

        cache = seeded();
        assertTrue(cache.queryNearAsScreenDetections(1L, "other", 200L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000).isEmpty());
        assertEquals(0, cache.size());

        cache = seeded();
        assertTrue(cache.queryNearAsScreenDetections(1L, "surface", 200L,
                0L, 0L, 2_000, 1_000, 2_000, 1_000).isEmpty());

        cache = seeded();
        assertTrue(cache.queryNearAsScreenDetections(1L, "surface",
                100L + ContentSpaceRegionCache.VISUAL_TTL_MS + 1L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000).isEmpty());
        assertEquals(0, cache.size());
    }

    @Test public void cacheIsBoundedAndQueryIsCapped() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        List<ContentSpaceRegionCache.Observation> observations = new ArrayList<>();
        for (int index = 0; index < ContentSpaceRegionCache.MAX_ENTRIES + 50; index++) {
            observations.add(observation(index + 1,
                    index % 20 * 45, index / 20 * 45, 30, 30, 2, false));
        }
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, observations);

        assertEquals(ContentSpaceRegionCache.MAX_ENTRIES, cache.size());
        assertTrue(cache.queryNearAsScreenDetections(1L, "surface", 200L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000).size()
                <= ContentSpaceRegionCache.MAX_QUERY_RESULTS);
    }

    @Test public void visibleEntryWinsQueryCapOverOffscreenPrefetch() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        List<ContentSpaceRegionCache.Observation> observations = new ArrayList<>();
        for (int index = 0; index < ContentSpaceRegionCache.MAX_QUERY_RESULTS; index++) {
            observations.add(observation(index + 1,
                    100, 1_200 + index * 100, 40, 40, 2, false));
        }
        observations.add(observation(999, 100, 5_100, 80, 90, 2, false));
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, observations);

        List<Detection> result = cache.queryNearAsScreenDetections(
                1L, "surface", 200L, 0L, 5_000L,
                1_000, 2_000, 1_000, 2_000);

        assertEquals(ContentSpaceRegionCache.MAX_QUERY_RESULTS, result.size());
        assertTrue(result.stream().anyMatch(value -> value.getBox().getY() == 100
                && value.getBox().getWidth() == 80));
    }

    @Test public void metadataAndEntryBoundsRemainHardWithLargeLabels() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        String label = "x".repeat(128);
        List<ContentSpaceRegionCache.Observation> observations = new ArrayList<>();
        for (int index = 0; index < ContentSpaceRegionCache.MAX_ENTRIES; index++) {
            observations.add(new ContentSpaceRegionCache.Observation(
                    index + 1, label, label, 0.9f,
                    new BBox(10, index * 600, 30, 30), true, false,
                    2, 0, false));
        }

        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, observations);

        assertTrue(cache.size() <= ContentSpaceRegionCache.MAX_ENTRIES);
        assertTrue(cache.metadataBytes() <= ContentSpaceRegionCache.MAX_METADATA_BYTES);
    }

    @Test public void oversizedMetadataIsRejectedWithoutRetainingCallerString() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        String oversized = "x".repeat(129);
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(new ContentSpaceRegionCache.Observation(
                        1, oversized, "face_female", 0.9f,
                        new BBox(10, 20, 30, 30), true, false,
                        2, 0, false)));

        assertEquals(0, cache.size());
    }

    @Test public void queryTouchesEntryForLruEviction() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        List<ContentSpaceRegionCache.Observation> observations = new ArrayList<>();
        for (int index = 0; index < ContentSpaceRegionCache.MAX_ENTRIES; index++) {
            observations.add(observation(index + 1, 100, index * 600, 30, 30, 2, false));
        }
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, observations);

        List<Detection> first = cache.queryNearAsScreenDetections(
                1L, "surface", 200L, 0L, 0L,
                1_000, 2_000, 1_000, 2_000);
        assertTrue(first.stream().anyMatch(value -> value.getBox().getY() == 0));

        cache.observeCommittedScene(1L, "surface", 300L,
                0L, 100_000L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(observation(999, 100, 10, 30, 30, 2, false)));

        List<Detection> retained = cache.queryNearAsScreenDetections(
                1L, "surface", 400L, 0L, 0L,
                1_000, 2_000, 1_000, 2_000);
        assertTrue(retained.stream().anyMatch(value -> value.getBox().getY() == 0));
    }

    @Test public void anchoredTextUsesLongerTtl() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        ContentSpaceRegionCache.Observation text = new ContentSpaceRegionCache.Observation(
                1, "TEXT_SMUT_ACCESSIBILITY_1", "text_smut", 0.9f,
                new BBox(20, 30, 100, 30), true, false,
                2, 0, false, "node:stable-1");
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(text));

        assertEquals(1, cache.queryNearAsScreenDetections(
                1L, "surface", 100L + ContentSpaceRegionCache.VISUAL_TTL_MS + 1L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000).size());
        assertTrue(cache.queryNearAsScreenDetections(
                1L, "surface", 100L + ContentSpaceRegionCache.ANCHORED_TEXT_TTL_MS + 1L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000).isEmpty());
    }

    @Test public void sourceGeometryChangeHardClearsBeforeAcceptingNewScene() {
        ContentSpaceRegionCache cache = seeded();

        ContentSpaceRegionCache.Update update = cache.observeCommittedScene(
                1L, "surface", 200L, 0L, 0L,
                2_000, 2_000, 1_000, 2_000,
                false, Collections.emptyList());

        assertTrue(update.viewportReset);
        assertEquals(0, cache.size());
    }

    @Test public void updatingAcrossBucketsRemovesOldIndexNode() {
        ContentSpaceRegionCache cache = seeded();
        cache.observeCommittedScene(1L, "surface", 200L,
                0L, 100_000L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(observation(1, 100, 300, 200, 240, 2, false)));

        assertTrue(cache.queryNearAsScreenDetections(
                1L, "surface", 300L, 0L, 0L,
                1_000, 2_000, 1_000, 2_000).isEmpty());
        assertEquals(1, cache.queryNearAsScreenDetections(
                1L, "surface", 300L, 0L, 100_000L,
                1_000, 2_000, 1_000, 2_000).size());
    }

    @Test public void veryTallRegionUsesBoundedBroadPhaseFallback() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 20_000, 1_000, 20_000,
                false, List.of(observation(1, 100, 100, 200, 10_000, 2, false)));

        assertEquals(1, cache.queryNearAsScreenDetections(
                1L, "surface", 200L, 0L, 5_000L,
                1_000, 20_000, 1_000, 20_000).size());
    }

    @Test public void coordinateRoundTripHandlesDifferentCaptureAndViewportSizes() {
        BBox screen = new BBox(200, 400, 100, 120);
        BBox world = ContentSpaceRegionCache.screenToWorld(
                screen, 0L, 1_000L, 1_000, 2_000, 500, 1_000);
        BBox returned = ContentSpaceRegionCache.worldToScreen(
                world, 0L, 1_000L, 1_000, 2_000, 500, 1_000);

        assertEquals(screen, returned);
    }

    private static ContentSpaceRegionCache seeded() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(observation(1, 100, 300, 200, 240, 2, false)));
        return cache;
    }

    private static ContentSpaceRegionCache.Observation observation(
            int id, int x, int y, int width, int height,
            int framesTracked, boolean qualityConfirmed) {
        return new ContentSpaceRegionCache.Observation(
                id, "FACE_FEMALE", "face_female", 0.9f,
                new BBox(x, y, width, height), true, false,
                framesTracked, 0, qualityConfirmed);
    }
    @Test public void insertedRenderReferenceSurvivesCacheQuery() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        RenderSourceReference reference = renderReference(100L, 12.5, -4.0);
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(new ContentSpaceRegionCache.Observation(
                        7, "FACE_FEMALE", "face_female", 0.9f,
                        new BBox(100, 300, 200, 240), true, false,
                        2, 0, false, null, false, reference)));

        List<Detection> returned = cache.queryNearAsScreenDetections(
                1L, "surface", 200L, 0L, 0L,
                1_000, 2_000, 1_000, 2_000);

        assertEquals(1, returned.size());
        assertSame(reference, returned.get(0).getRenderSourceReference());
    }

    @Test public void geometryRevisionUpdatesRenderReferenceWithWorldBox() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        RenderSourceReference first = renderReference(100L, 12.5, -4.0);
        RenderSourceReference next = renderReference(200L, 18.0, -1.0);
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(new ContentSpaceRegionCache.Observation(
                        7, "FACE_FEMALE", "face_female", 0.9f,
                        new BBox(100, 300, 200, 240), true, false,
                        2, 0, false, null, false, first)));
        cache.observeCommittedScene(1L, "surface", 200L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(new ContentSpaceRegionCache.Observation(
                        7, "FACE_FEMALE", "face_female", 0.9f,
                        new BBox(130, 320, 200, 240), true, false,
                        3, 0, false, null, false, next)));

        List<Detection> returned = cache.queryNearAsScreenDetections(
                1L, "surface", 300L, 0L, 0L,
                1_000, 2_000, 1_000, 2_000);

        assertEquals(1, returned.size());
        assertEquals(new BBox(130, 320, 200, 240), returned.get(0).getBox());
        assertSame(next, returned.get(0).getRenderSourceReference());
    }

    @Test public void clearedAndReusedSlotDoesNotInheritRenderReference() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        RenderSourceReference reference = renderReference(100L, 12.5, -4.0);
        cache.observeCommittedScene(1L, "surface", 100L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(new ContentSpaceRegionCache.Observation(
                        7, "FACE_FEMALE", "face_female", 0.9f,
                        new BBox(100, 300, 200, 240), true, false,
                        2, 0, false, null, false, reference)));
        cache.clear();
        cache.observeCommittedScene(1L, "surface", 200L,
                0L, 0L, 1_000, 2_000, 1_000, 2_000,
                false, List.of(observation(7, 100, 300, 200, 240, 2, false)));

        List<Detection> returned = cache.queryNearAsScreenDetections(
                1L, "surface", 300L, 0L, 0L,
                1_000, 2_000, 1_000, 2_000);

        assertEquals(1, returned.size());
        assertSame(RenderSourceReference.UNKNOWN, returned.get(0).getRenderSourceReference());
    }

    private static RenderSourceReference renderReference(
            long sourceUptimeMillis, double biasX, double biasY) {
        RenderSourceReference.Origin origin = new RenderSourceReference.Origin(
                1L, 1L, 7, 1_000, 2_000, 1L);
        return RenderSourceReference.known(origin, sourceUptimeMillis, biasX, biasY);
    }
}
