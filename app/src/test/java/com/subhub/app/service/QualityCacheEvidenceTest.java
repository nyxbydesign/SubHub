package com.subhub.app.service;

import com.subhub.app.detection.BBox;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public final class QualityCacheEvidenceTest {
    private static final BBox TOP = new BBox(0, 0, 1000, 1640);
    private static final BBox BOTTOM = new BBox(0, 360, 1000, 1640);

    private static void tile(ContentSpaceRegionCache cache, int time, BBox crop, long input, boolean hit) {
        var evidence = ContentSpaceRegionCache.Evidence.quality(time, crop, input)
                .fromCapture(CaptureTimeReference.accessibility(true, time - 10, time, time));
        var subject = new ContentSpaceRegionCache.Observation(-1, "FACE_FEMALE", "face", .9f,
                new BBox(240, 680, 100, 90), true, false, 0, 0, true);
        observe(cache, time, evidence, hit ? new ContentSpaceRegionCache.Observation[]{subject}
                : new ContentSpaceRegionCache.Observation[0]);
    }

    @Test public void exactSiblingCanResolveEarlyQualityWithoutExtendingMixedScaleGrace() {
        for (int order = 0; order < 8; order++) {
            for (int mode = 0; mode < 4; mode++) {
                var cache = new ContentSpaceRegionCache();
                for (int i = 0; i < 3; i++) {
                    int time = 100 + i * 350;
                    boolean qualityFirst = (order & (1 << i)) != 0;
                    var source = CaptureTimeReference.accessibility(true, time - 5, time, time);
                    long run = i == 2 && mode == 1 ? 8 : 4;
                    var fast = ContentSpaceRegionCache.Evidence.full(
                            ContentSpaceRegionCache.Evidence.FAST, time).withFastInput(run).fromCapture(
                            mode == 3 && i == 2 ? CaptureTimeReference.accessibility(true, time - 5, time, time) : source);
                    var quality = ContentSpaceRegionCache.Evidence.quality(time,
                            i == 0 ? BOTTOM : i == 1 || mode == 2 ? FULL : TOP,
                            qualityFirst || mode == 3 && i == 2 ? 0 : run).fromCapture(source);
                    if (!qualityFirst) observe(cache, time, fast);
                    if (i == 0) observe(cache, time, quality, new ContentSpaceRegionCache.Observation(
                            -1, "FACE_FEMALE", "face", .9f, new BBox(240, 680, 100, 90),
                            true, false, 0, 0, true));
                    else observe(cache, time, quality);
                    if (qualityFirst && i == 2) assertTrue(visible(cache, time).isEmpty());
                    if (qualityFirst) observe(cache, time, fast);
                }
                assertEquals("order=" + order + " mode=" + mode, mode == 0, !visible(cache, 800).isEmpty());
                tile(cache, 1150, BOTTOM, 4, false);
                assertTrue(visible(cache, 1150).isEmpty());
            }
        }
    }

    @Test public void stableDetailSurvivesOnlyOneMixedScalePairPerHit() {
        for (boolean wholeFirst : new boolean[]{true, false}) {
            var cache = new ContentSpaceRegionCache();
            for (int t = 100; t < 1000; t += 300) {
                tile(cache, t, BOTTOM, 4, true);
                tile(cache, t + 100, wholeFirst ? FULL : TOP, 4, false);
                tile(cache, t + 200, wholeFirst ? TOP : FULL, 4, false);
                assertEquals(1, visible(cache, t + 200).size());
            }
            tile(cache, 1000, BOTTOM, 4, false);
            assertTrue(visible(cache, 1000).isEmpty());
        }
    }

    @Test public void changedInputOrEqualScaleMissesStillWithdrawOnTheSecondMiss() {
        for (int mode = 0; mode < 6; mode++) {
            var cache = new ContentSpaceRegionCache();
            tile(cache, 100, mode == 0 ? FULL : BOTTOM, 4, true);
            tile(cache, 200, mode == 1 ? TOP : FULL, mode == 2 ? 5 : 4, false);
            tile(cache, 300, mode == 3 ? FULL : TOP, mode == 4 ? 5 : mode == 5 ? 0 : 4, false);
            assertTrue("mode " + mode, visible(cache, 300).isEmpty());
        }
    }

    @Test public void stableInputRequiresConsecutiveOrderedReusesAtOnePose() {
        var t = CaptureTimeReference.accessibility(true, 10, 11, 12);
        var later = CaptureTimeReference.accessibility(true, 20, 21, 22);
        var scope = new AccessibilityLegacyPipeline.InputScope(1, 2, 7,
                new CaptureViewport(0, 100, 1000, 2000, 1000, 2100));
        var previous = AccessibilityLegacyPipeline.StableFastInput.next(null, 5, 3, t, false, scope);
        assertEquals(5, AccessibilityLegacyPipeline.StableFastInput.next(previous, 6, 3, later, true, scope).first());
        assertEquals(6, AccessibilityLegacyPipeline.StableFastInput.next(previous, 6, 3, later, false, scope).first());
        assertEquals(6, AccessibilityLegacyPipeline.StableFastInput.next(previous, 6, 4, later, true, scope).first());
        assertEquals(7, AccessibilityLegacyPipeline.StableFastInput.next(previous, 7, 3, later, true, scope).first());
        assertEquals(6, AccessibilityLegacyPipeline.StableFastInput.next(previous, 6, 3, t, true, scope).first());
        for (var changed : List.of(
                new AccessibilityLegacyPipeline.InputScope(2, 2, 7, scope.projection()),
                new AccessibilityLegacyPipeline.InputScope(1, 3, 7, scope.projection()),
                new AccessibilityLegacyPipeline.InputScope(1, 2, 8, scope.projection()),
                new AccessibilityLegacyPipeline.InputScope(1, 2, 7,
                        new CaptureViewport(0, 0, 1000, 2000, 1000, 2100)))) {
            assertEquals(6, AccessibilityLegacyPipeline.StableFastInput.next(
                    previous, 6, 3, later, true, changed).first());
        }
    }

    @Test public void insetWindowPreservesCropScaleButDoesNotTurnWholePassIntoDetail() {
        var window = new CaptureViewport(0, 100, 1000, 2000, 1000, 2100);
        for (boolean firstDetail : new boolean[]{true, false}) {
            var cache = new ContentSpaceRegionCache();
            for (int i = 1; i <= 4; i++) {
                int time = i * 100;
                BBox crop = i == 1 && firstDetail || i == 3 ? BOTTOM : FULL;
                var evidence = ContentSpaceRegionCache.Evidence.quality(time, crop, 1)
                        .inWindow(window).fromCapture(CaptureTimeReference.accessibility(
                                true, time - 10, time, time));
                if (i == 1) {
                    observe(cache, time, evidence, new ContentSpaceRegionCache.Observation(
                            -1, "FACE_FEMALE", "face", .9f, new BBox(240, 680, 100, 90),
                            true, false, 0, 0, true));
                } else {
                    observe(cache, time, evidence);
                }
                assertEquals(i < 3 || i == 3 && firstDetail, !visible(cache, time).isEmpty());
            }
        }
    }

    @Test public void onlySettledFastCanContradictFastCoverage() {
        for (SceneTransactionCoordinator.Mode kind : SceneTransactionCoordinator.Mode.values()) {
            ContentSpaceRegionCache.Evidence evidence = AccessibilityLegacyPipeline.worldCacheEvidence(kind, true, 123);
            int expected = kind == SceneTransactionCoordinator.Mode.SETTLED_FAST_ONLY
                    ? ContentSpaceRegionCache.Evidence.FAST : ContentSpaceRegionCache.Evidence.NONE;
            assertEquals(expected, evidence.negativeLane());
            assertEquals(kind != SceneTransactionCoordinator.Mode.SINGLE_PASS, evidence.isFast());
            assertEquals(123, evidence.sourceUptime);
            assertEquals(ContentSpaceRegionCache.Evidence.NONE,
                    AccessibilityLegacyPipeline.worldCacheEvidence(kind, false, 123).lane);
        }
        assertEquals(ContentSpaceRegionCache.Evidence.NONE,
                AccessibilityLegacyPipeline.worldCacheEvidence(null, true, 123).lane);
    }
    private static final BBox FULL = new BBox(0, 0, 1000, 2000);
    private static ContentSpaceRegionCache.Observation avatar(boolean confirmed) {
        return new ContentSpaceRegionCache.Observation(-1, "FACE_FEMALE", "face", .9f,
                new BBox(50, 100, 100, 90), true, false, 0, 0, confirmed);
    }
    private static void observe(ContentSpaceRegionCache cache, long now,
            ContentSpaceRegionCache.Evidence evidence, ContentSpaceRegionCache.Observation... hits) {
        cache.observeCommittedScene(1, "surface", now, 0, 0, 1000, 2000, 1000, 2000,
                evidence, List.of(hits));
    }
    private static ContentSpaceRegionCache confirmed() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        observe(cache, 100, ContentSpaceRegionCache.Evidence.quality(100, FULL), avatar(true));
        assertEquals(1, cache.size());
        return cache;
    }
    private static ContentSpaceRegionCache.Observation fastHit() {
        return new ContentSpaceRegionCache.Observation(1, "FACE_FEMALE", "face", .9f,
                new BBox(50, 100, 100, 90), true, false, 2, 0, false);
    }

    private static ContentSpaceRegionCache.Evidence fast(CaptureTimeReference source) {
        return ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST,
                source.requestUptimeMillis).fromCapture(source);
    }

    private static ContentSpaceRegionCache.Evidence quality(CaptureTimeReference source) {
        return ContentSpaceRegionCache.Evidence.quality(source.reportedUptimeMillis, FULL).fromCapture(source);
    }

    private static ContentSpaceRegionCache.Observation tracked(int id, int x, int frames) {
        return new ContentSpaceRegionCache.Observation(id, "FACE_FEMALE", "face", .9f,
                new BBox(x, 100, 100, 90), true, false, frames, 0, false);
    }

    private static List<com.subhub.app.detection.Detection> visible(ContentSpaceRegionCache cache, long now) {
        return cache.queryNearAsScreenDetections(1, "surface", now, 0, 0, 1000, 2000, 1000, 2000);
    }

    @Test public void sameScreenshotKeepsLiveIdentityAcrossLargeMoveInEitherOrder() {
        for (boolean fastFirst : new boolean[]{true, false}) {
            var cache = new ContentSpaceRegionCache();
            var source = CaptureTimeReference.accessibility(true, 210, 250, 260);
            if (fastFirst) observe(cache, 270, fast(source), fastHit());
            observe(cache, fastFirst ? 280 : 270, quality(source), avatar(false), avatar(true));
            if (!fastFirst) observe(cache, 280, fast(source), fastHit());
            String anchor = visible(cache, 281).get(0).getAnchorKey();
            observe(cache, 300, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 300),
                    tracked(1, 600, 3));
            var moved = visible(cache, 301);
            assertEquals(1, moved.size());
            assertEquals(600, moved.get(0).getBox().getX());
            assertEquals(anchor, moved.get(0).getAnchorKey());
        }
    }

    @Test public void newNeighborCannotTakeTheCurrentOwnersAnchor() {
        for (boolean first : new boolean[]{true, false}) {
            var cache = new ContentSpaceRegionCache();
            observe(cache, 100, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 100), fastHit());
            String anchor = visible(cache, 101).get(0).getAnchorKey();
            var neighbor = tracked(2, 85, 2);
            var original = tracked(1, 50, 3);
            observe(cache, 200, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 200),
                    first ? original : neighbor, first ? neighbor : original);
            var pair = visible(cache, 201);
            assertEquals(2, pair.size());
            assertTrue(pair.stream().anyMatch(d -> d.getBox().getX() == 50 && anchor.equals(d.getAnchorKey())));
            assertTrue(pair.stream().anyMatch(d -> d.getBox().getX() == 85 && !anchor.equals(d.getAnchorKey())));
        }
    }

    private static ContentSpaceRegionCache.Observation detail(int x, boolean confirmed) {
        return new ContentSpaceRegionCache.Observation(-1, "FACE_FEMALE", "face", .9f,
                new BBox(x, 100, 100, 90), true, false, 0, 0, confirmed);
    }

    @Test public void independentDetailHitsSurviveBothOrdersAndReturnWithTheirOriginalAnchors() {
        for (boolean rightFirst : new boolean[]{true, false}) {
            var cache = new ContentSpaceRegionCache();
            var left = detail(50, true);
            var right = detail(90, true);
            String leftAnchor = null;
            for (int pass = 0; pass < 2; pass++) {
                int time = 200 + pass * 100;
                var source = CaptureTimeReference.accessibility(true, time - 10, time, time + 1);
                boolean reverse = rightFirst == (pass == 0);
                observe(cache, time + 10, quality(source),
                        reverse ? right : left, reverse ? left : right);
                assertEquals(2, cache.size());
                var far = cache.queryNearAsScreenDetections(1, "surface", time + 11,
                        0, 7000, 1000, 2000, 1000, 2000);
                assertTrue(far.isEmpty());
                var returned = visible(cache, time + 12);
                assertEquals(2, returned.size());
                assertTrue(returned.stream().anyMatch(d -> d.getBox().getX() == 50));
                assertTrue(returned.stream().anyMatch(d -> d.getBox().getX() == 90));
                String anchor = returned.stream().filter(d -> d.getBox().getX() == 50)
                        .findFirst().get().getAnchorKey();
                if (pass == 0) leftAnchor = anchor;
                else assertEquals(leftAnchor, anchor);
            }
        }
    }

    @Test public void confirmedNeighborCannotStealAStrongerMatchEvenAfterAnUnconfirmedObservation() {
        for (boolean first : new boolean[]{true, false}) {
            for (boolean sameFrame : new boolean[]{true, false}) {
                var cache = new ContentSpaceRegionCache();
                var source = CaptureTimeReference.accessibility(true, 210, 250, 260);
                var prior = sameFrame ? fast(source) :
                        ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 100);
                observe(cache, 265, prior, tracked(1, 50, 2));
                String anchor = visible(cache, 266).get(0).getAnchorKey();
                var original = detail(55, true);
                var neighbor = detail(90, true);
                observe(cache, 280, quality(source), detail(55, false),
                        first ? neighbor : original, first ? original : neighbor);
                var pair = visible(cache, 281);
                assertEquals(2, pair.size());
                assertTrue(pair.stream().anyMatch(d -> d.getBox().getX() == (sameFrame ? 50 : 55)
                        && anchor.equals(d.getAnchorKey())));
                assertTrue(pair.stream().anyMatch(d -> d.getBox().getX() == 90
                        && !anchor.equals(d.getAnchorKey())));
                observe(cache, 290, quality(source), neighbor, original);
                assertEquals(2, cache.size());
            }
        }
    }

    @Test public void qualityFirstKeepsTheClosestLiveTrackEvenWhenItsNeighborArrivesFirst() {
        assertDetailOwnership(SceneTransactionCoordinator.Mode.SETTLED_FAST_ONLY);
        assertDetailOwnership(SceneTransactionCoordinator.Mode.ACTIVE_FAST);
    }

    private static void assertDetailOwnership(SceneTransactionCoordinator.Mode mode) {
        for (boolean first : new boolean[]{true, false}) {
            var cache = new ContentSpaceRegionCache();
            var source = CaptureTimeReference.accessibility(true, 210, 250, 260);
            observe(cache, 270, quality(source), avatar(true));
            String anchor = visible(cache, 271).get(0).getAnchorKey();
            var neighbor = tracked(2, 85, 2);
            var original = tracked(1, 50, 3);
            var sibling = AccessibilityLegacyPipeline.worldCacheEvidence(mode, true, source.reportedUptimeMillis)
                    .fromCapture(source);
            observe(cache, 280, sibling, first ? original : neighbor, first ? neighbor : original);
            var pair = visible(cache, 281);
            assertEquals(2, pair.size());
            assertTrue(pair.stream().anyMatch(d -> d.getBox().getX() == 85 && !anchor.equals(d.getAnchorKey())));
            observe(cache, 300, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 300),
                    tracked(1, 600, 4));
            assertTrue(visible(cache, 301).stream().anyMatch(d -> d.getBox().getX() == 600
                    && anchor.equals(d.getAnchorKey())));
        }
    }

    @Test public void movingFastHitsCannotTurnOmissionsIntoMisses() {
        var cache = new ContentSpaceRegionCache();
        var mode = SceneTransactionCoordinator.Mode.ACTIVE_FAST;
        observe(cache, 100, AccessibilityLegacyPipeline.worldCacheEvidence(mode, true, 100), fastHit());
        for (int time : new int[]{200, 300}) {
            var frame = CaptureTimeReference.accessibility(true, time - 20, time, time + 5);
            observe(cache, time + 10, AccessibilityLegacyPipeline.worldCacheEvidence(mode, true, time)
                    .withFastInput(time).fromCapture(frame));
        }
        assertEquals(1, visible(cache, 320).size());
        var settled = SceneTransactionCoordinator.Mode.SETTLED_FAST_ONLY;
        observe(cache, 400, AccessibilityLegacyPipeline.worldCacheEvidence(settled, true, 400));
        assertEquals(1, visible(cache, 410).size());
        observe(cache, 500, AccessibilityLegacyPipeline.worldCacheEvidence(settled, true, 500));
        assertTrue(visible(cache, 510).isEmpty());
    }

    @Test public void movingFastCannotClaimDetailFromAnotherCaptureOrWithoutConfirmation() {
        var mode = SceneTransactionCoordinator.Mode.ACTIVE_FAST;
        for (boolean same : new boolean[]{false, true}) {
            var cache = new ContentSpaceRegionCache();
            var source = CaptureTimeReference.accessibility(true, 210, 250, 260);
            observe(cache, 270, quality(source), avatar(true));
            var frame = same ? source : CaptureTimeReference.accessibility(true, 211, 250, 261);
            observe(cache, 280, AccessibilityLegacyPipeline.worldCacheEvidence(mode, true, 250)
                    .fromCapture(frame), tracked(1, 50, same ? 1 : 2));
            observe(cache, 300, AccessibilityLegacyPipeline.worldCacheEvidence(mode, true, 300),
                    tracked(1, 600, 3));
            assertEquals(2, visible(cache, 301).size());
        }
    }

    @Test public void returningFastNeighborsUseBothPriorAnchorsInEitherOrder() {
        for (int lane : new int[]{ContentSpaceRegionCache.Evidence.FAST, ContentSpaceRegionCache.Evidence.FAST_HIT_ONLY}) {
            for (boolean reverse : new boolean[]{true, false}) {
                for (int delta : new int[]{25, -25, 40, -40}) {
                    var cache = new ContentSpaceRegionCache();
                    observe(cache, 100, ContentSpaceRegionCache.Evidence.full(lane, 100),
                            tracked(1, 100, 2), tracked(2, 140, 2));
                    var original = visible(cache, 101);
                    assertEquals(2, original.size());
                    assertTrue(cache.queryNearAsScreenDetections(1, "surface", 110,
                            0, 7000, 1000, 2000, 1000, 2000).isEmpty());
                    for (int frames = 1; frames <= 2; frames++) {
                        var left = tracked(3, 100 + delta, frames);
                        var right = tracked(4, 140 + delta, frames);
                        observe(cache, 200 + frames, ContentSpaceRegionCache.Evidence.full(lane, 200 + frames),
                                reverse ? right : left, reverse ? left : right);
                    }
                    var returned = visible(cache, 210);
                    assertEquals(2, returned.size());
                    for (var old : original) {
                        assertTrue(returned.stream().anyMatch(hit -> old.getAnchorKey().equals(hit.getAnchorKey())
                                && old.getBox().getX() + delta == hit.getBox().getX()));
                    }
                }
            }
        }
    }

    @Test public void aNewerOnlyMatchCannotRedirectAnOlderFrameOntoItsNeighbor() {
        var cache = new ContentSpaceRegionCache();
        observe(cache, 100, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST_HIT_ONLY, 100),
                tracked(1, 100, 2), tracked(2, 140, 2));
        observe(cache, 300, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST_HIT_ONLY, 300),
                tracked(2, 140, 3));
        observe(cache, 400, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST_HIT_ONLY, 200),
                tracked(3, 125, 2), tracked(4, 165, 2));
        var entries = visible(cache, 410);
        assertEquals(2, entries.size());
        assertTrue(entries.stream().anyMatch(hit -> hit.getBox().getX() == 100));
        assertTrue(entries.stream().anyMatch(hit -> hit.getBox().getX() == 140));
    }

    @Test public void replacementTrackCanStillRejoinWhenOriginalHasLeft() {
        var cache = new ContentSpaceRegionCache();
        observe(cache, 100, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 100), fastHit());
        String anchor = visible(cache, 101).get(0).getAnchorKey();
        observe(cache, 200, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 200),
                tracked(2, 60, 2));
        var rejoined = visible(cache, 201);
        assertEquals(1, rejoined.size());
        assertEquals(anchor, rejoined.get(0).getAnchorKey());
        assertEquals(60, rejoined.get(0).getBox().getX());
    }

    @Test public void siblingIdentityCanOnlyBeAttachedOnce() {
        var cache = new ContentSpaceRegionCache();
        var source = CaptureTimeReference.accessibility(true, 210, 250, 260);
        observe(cache, 270, quality(source), avatar(true));
        observe(cache, 280, fast(source), tracked(1, 55, 2));
        observe(cache, 290, fast(source), tracked(2, 65, 2));
        assertEquals(50, visible(cache, 291).get(0).getBox().getX());
        observe(cache, 300, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 300),
                tracked(1, 600, 3));
        assertEquals(1, cache.size());
        assertEquals(600, visible(cache, 301).get(0).getBox().getX());
    }

    @Test public void unconfirmedSiblingCannotMoveAnExistingQualityRegionById() {
        var cache = new ContentSpaceRegionCache();
        var source = CaptureTimeReference.accessibility(true, 210, 250, 260);
        observe(cache, 270, quality(source), avatar(true));
        observe(cache, 280, fast(source), tracked(1, 50, 1));
        observe(cache, 300, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 300),
                tracked(1, 600, 2));
        assertEquals(2, visible(cache, 301).size());
    }

    @Test public void sameScreenshotHitOutranksSecondMissInEitherOrder() {
        for (boolean fastFirst : new boolean[]{true, false}) {
            ContentSpaceRegionCache cache = confirmed();
            observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(200, FULL));
            var source = CaptureTimeReference.accessibility(true, 210, 250, 260);
            assertEquals(250, fast(source).sourceUptime);
            if (fastFirst) observe(cache, 270, fast(source), fastHit());
            observe(cache, 280, quality(source));
            if (!fastFirst) {
                assertTrue(cache.queryNearAsScreenDetections(1, "surface", 281,
                        0, 0, 1000, 2000, 1000, 2000).isEmpty());
                observe(cache, 290, fast(source), fastHit());
            }
            assertEquals(1, cache.size());
            observe(cache, 300, ContentSpaceRegionCache.Evidence.quality(300, FULL));
            assertEquals(1, cache.size());
            observe(cache, 400, ContentSpaceRegionCache.Evidence.quality(400, FULL));
            assertEquals(0, cache.size());
        }
    }

    @Test public void sameSourceValidatedQualityUpgradesOnceInEitherOrder() {
        for (boolean fastFirst : new boolean[]{true, false}) {
            ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
            var source = CaptureTimeReference.accessibility(true, 210, 250, 260);
            if (fastFirst) observe(cache, 270, fast(source), fastHit());
            observe(cache, fastFirst ? 280 : 270, quality(source), avatar(false), avatar(true));
            if (!fastFirst) observe(cache, 280, fast(source), fastHit());
            observe(cache, 300, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 300));
            observe(cache, 400, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 400));
            assertEquals(1, cache.size());
            assertTrue(cache.queryNearAsScreenDetections(1, "surface",
                    ContentSpaceRegionCache.VISUAL_TTL_MS + 271, 0, 0, 1000, 2000, 1000, 2000).isEmpty());
        }
    }

    @Test public void queuedCacheCannotRestoreWithdrawnMasksOnDisplayOrExpiry() {
        var cache = confirmed();
        var prepared = visible(cache, 100);
        var base = ContentSpaceRegionCache.retainSnapshot(prepared);
        var temporary = new com.subhub.app.detection.Detection("FACE_FEMALE", "face", .9f,
                new BBox(300, 500, 60, 60), true, false);
        var combined = ContentSpaceRegionCache.withAdditions(prepared, List.of(temporary));
        observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(200, FULL));
        assertSame(combined, ContentSpaceRegionCache.forDisplay(combined));
        var shot = CaptureTimeReference.accessibility(true, 240, 250, 260);
        observe(cache, 270, quality(shot));
        assertTrue(ContentSpaceRegionCache.forDisplay(base).isEmpty());
        assertEquals(List.of(temporary), ContentSpaceRegionCache.forDisplay(combined));
        assertEquals(2, combined.size());
        observe(cache, 280, fast(shot), fastHit());
        assertEquals(1, visible(cache, 280).size());
        assertTrue(ContentSpaceRegionCache.forDisplay(prepared).isEmpty());
        var refreshed = visible(cache, 280);
        cache.clear();
        assertTrue(ContentSpaceRegionCache.forDisplay(refreshed).isEmpty());
    }

    @Test public void onlyWithdrawnRegionsLeaveTheQueuedSnapshot() {
        var cache = new ContentSpaceRegionCache();
        var lower = new ContentSpaceRegionCache.Observation(-1, "FACE_FEMALE", "face", .9f,
                new BBox(200, 1800, 100, 100), true, false, 0, 0, true);
        observe(cache, 100, ContentSpaceRegionCache.Evidence.quality(100, FULL), avatar(true), lower);
        var queued = visible(cache, 100);
        assertEquals(2, queued.size());
        observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(200, TOP));
        observe(cache, 300, ContentSpaceRegionCache.Evidence.quality(300, TOP));
        var shown = ContentSpaceRegionCache.forDisplay(queued);
        assertEquals(1, shown.size());
        assertEquals(1800, shown.get(0).getBox().getY());
        observe(cache, 400, ContentSpaceRegionCache.Evidence.quality(400, FULL), avatar(true), lower);
        assertEquals(2, visible(cache, 400).size());
        assertEquals(1, ContentSpaceRegionCache.forDisplay(queued).size());
        cache.clear();
        assertTrue(ContentSpaceRegionCache.forDisplay(shown).isEmpty());
    }

    @Test public void withdrawnSlotNeverRendersAndIsReleasedOnNextSourceOrClear() {
        for (boolean reset : new boolean[]{true, false}) {
            var cache = confirmed();
            observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(200, FULL));
            var source = CaptureTimeReference.accessibility(true, 210, 250, 260);
            observe(cache, 270, quality(source));
            assertEquals(0, cache.size());
            int held = cache.metadataBytes();
            observe(cache, 280, quality(source), avatar(true));
            assertEquals(0, cache.size());
            if (reset) {
                assertEquals(0, cache.clear());
                assertEquals(0, cache.metadataBytes());
            } else {
                observe(cache, 300, ContentSpaceRegionCache.Evidence.quality(300, FULL));
                assertTrue(cache.metadataBytes() < held);
            }
            assertEquals(0, cache.size());
        }
    }

    @Test public void sameSourceUnconfirmedQualityCorrectsMissWithoutPromotingOrRenewing() {
        var cache = new ContentSpaceRegionCache();
        observe(cache, 100, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 100), fastHit());
        observe(cache, 200, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 200));
        var source = CaptureTimeReference.accessibility(true, 210, 250, 260);
        observe(cache, 270, fast(source));
        assertEquals(0, cache.size());
        observe(cache, 280, quality(source), avatar(false));
        assertEquals(1, cache.size());
        observe(cache, 300, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 300));
        assertEquals(1, cache.size());
        assertTrue(cache.queryNearAsScreenDetections(1, "surface",
                ContentSpaceRegionCache.VISUAL_TTL_MS + 101, 0, 0, 1000, 2000, 1000, 2000).isEmpty());
    }

    @Test public void equalClockWithoutSharedCaptureCannotClaimQuality() {
        var cache = new ContentSpaceRegionCache();
        observe(cache, 270, fast(CaptureTimeReference.accessibility(true, 210, 250, 260)), fastHit());
        observe(cache, 280, quality(CaptureTimeReference.accessibility(true, 210, 250, 260)), avatar(true));
        observe(cache, 300, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 300));
        observe(cache, 400, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 400));
        assertEquals(0, cache.size());
    }

    @Test public void fastMissesNeverEraseConfirmedQualityAvatar() {
        ContentSpaceRegionCache cache = confirmed();
        for (long time = 200; time < 3000; time += 100) {
            observe(cache, time, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, time));
            assertEquals(1, cache.size());
        }
    }
    @Test public void twoFreshInspectedQualityMissesRetireActuallyMissingAvatar() {
        ContentSpaceRegionCache cache = confirmed();
        observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(200, FULL));
        assertEquals(1, cache.size());
        observe(cache, 300, ContentSpaceRegionCache.Evidence.quality(300, FULL));
        assertEquals(0, cache.size());
    }
    @Test public void otherTileAndClippedEdgeAreNotNegativeEvidence() {
        ContentSpaceRegionCache cache = confirmed();
        for (long time = 200; time < 1000; time += 100) {
            observe(cache, time, ContentSpaceRegionCache.Evidence.quality(time,
                    new BBox(0, time % 200 == 0 ? 1000 : 150, 1000, 1000)));
            assertEquals(1, cache.size());
        }
    }
    @Test public void staleAndRepeatedCaptureCannotAccumulateMisses() {
        ContentSpaceRegionCache cache = confirmed();
        observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(90, FULL));
        observe(cache, 210, ContentSpaceRegionCache.Evidence.quality(90, FULL));
        observe(cache, 220, ContentSpaceRegionCache.Evidence.quality(200, FULL));
        observe(cache, 230, ContentSpaceRegionCache.Evidence.quality(200, FULL));
        assertEquals(1, cache.size());
        observe(cache, 240, ContentSpaceRegionCache.Evidence.quality(240, FULL));
        assertEquals(0, cache.size());
    }
    @Test public void unpromotedHitPreventsMissButDoesNotCreateDurableRegion() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        observe(cache, 100, ContentSpaceRegionCache.Evidence.quality(100, FULL), avatar(false));
        assertEquals(0, cache.size());
        observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(200, FULL), avatar(true));
        observe(cache, 300, ContentSpaceRegionCache.Evidence.quality(300, FULL));
        observe(cache, 400, ContentSpaceRegionCache.Evidence.quality(400, FULL), avatar(false));
        observe(cache, 500, ContentSpaceRegionCache.Evidence.quality(500, FULL));
        assertEquals(1, cache.size());
        observe(cache, 600, ContentSpaceRegionCache.Evidence.quality(600, FULL));
        assertEquals(0, cache.size());
    }
    @Test public void fastOnlyRegionsStillRetireAfterFastMisses() {
        ContentSpaceRegionCache cache = new ContentSpaceRegionCache();
        ContentSpaceRegionCache.Observation fast = new ContentSpaceRegionCache.Observation(1,
                "FACE_FEMALE", "face", .9f, new BBox(50, 100, 100, 90), true, false, 2, 0, false);
        observe(cache, 100, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 100), fast);
        observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(200, FULL));
        observe(cache, 300, ContentSpaceRegionCache.Evidence.quality(300, FULL));
        assertEquals(1, cache.size());
        observe(cache, 400, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 400));
        observe(cache, 500, ContentSpaceRegionCache.Evidence.full(ContentSpaceRegionCache.Evidence.FAST, 500));
        assertEquals(0, cache.size());
    }
    @Test public void malformedCoverageAndFutureTimestampFailClosed() {
        ContentSpaceRegionCache cache = confirmed();
        observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(200, new BBox(-1, 0, 1000, 2000)));
        observe(cache, 210, ContentSpaceRegionCache.Evidence.quality(211, FULL));
        observe(cache, 220, ContentSpaceRegionCache.Evidence.quality(220, FULL));
        assertEquals(1, cache.size());
    }

    @Test public void replayedPositiveDoesNotRenewLifetimeOrEraseNewerNegativeEvidence() {
        ContentSpaceRegionCache cache = confirmed();
        observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(200, FULL));
        observe(cache, 300, ContentSpaceRegionCache.Evidence.quality(100, FULL), avatar(true));
        observe(cache, 400, ContentSpaceRegionCache.Evidence.quality(400, FULL));
        assertEquals(0, cache.size());
        cache = confirmed();
        observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(100, FULL), avatar(true));
        assertEquals(0, cache.queryNearAsScreenDetections(1, "surface",
                ContentSpaceRegionCache.VISUAL_TTL_MS + 101, 0, 0, 1000, 2000, 1000, 2000).size());
    }

    @Test public void unpromotedSightingsDoNotExtendDurableLifetimeAndDocumentChangeClearsIt() {
        ContentSpaceRegionCache cache = confirmed();
        observe(cache, 200, ContentSpaceRegionCache.Evidence.quality(200, FULL), avatar(false));
        assertEquals(0, cache.queryNearAsScreenDetections(1, "surface",
                ContentSpaceRegionCache.VISUAL_TTL_MS + 101, 0, 0, 1000, 2000, 1000, 2000).size());
        cache = confirmed();
        assertEquals(0, cache.queryNearAsScreenDetections(2, "surface", 200,
                0, 0, 1000, 2000, 1000, 2000).size());
    }
}
