package com.subhub.app.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;

import org.junit.Test;

import java.util.List;

public final class QualityTilePlannerTest {
    @Test public void portraitAlternatesOverlappingTopAndBottomTiles() {
        QualityTilePlanner.Tile top = QualityTilePlanner.select(1_344, 2_992, 2L);
        QualityTilePlanner.Tile bottom = QualityTilePlanner.select(1_344, 2_992, 3L);

        assertEquals(0, top.top());
        assertEquals(2, top.count());
        assertEquals(2_992, bottom.bottom());
        assertTrue(top.bottom() > bottom.top());
        assertEquals(top.height(), bottom.height());
        assertEquals(Math.round(2_992 * .82f), top.height());
        assertFalse(top.fullFrame());
    }

    @Test public void landscapeAlternatesOverlappingColumns() {
        QualityTilePlanner.Tile left = QualityTilePlanner.select(2_400, 1_080, 4L);
        QualityTilePlanner.Tile right = QualityTilePlanner.select(2_400, 1_080, 5L);

        assertEquals(0, left.left());
        assertEquals(2_400, right.right());
        assertTrue(left.right() > right.left());
    }

    @Test public void nearSquareSourceKeepsFullFrame() {
        QualityTilePlanner.Tile tile = QualityTilePlanner.select(1_000, 1_100, 7L);
        assertTrue(tile.fullFrame());
        assertEquals(1_000, tile.width());
        assertEquals(1_100, tile.height());
    }

    @Test public void continuousQualityCyclesFullTopAndBottom() {
        QualityTilePlanner.Tile full = QualityTilePlanner.selectContinuous(1_344, 2_992, 0L);
        QualityTilePlanner.Tile top = QualityTilePlanner.selectContinuous(1_344, 2_992, 1L);
        QualityTilePlanner.Tile bottom = QualityTilePlanner.selectContinuous(1_344, 2_992, 2L);
        QualityTilePlanner.Tile nextFull = QualityTilePlanner.selectContinuous(
                1_344, 2_992, 3L);

        assertTrue(full.fullFrame());
        assertEquals(0, top.top());
        assertEquals(2_992, bottom.bottom());
        assertTrue(nextFull.fullFrame());
    }

    private static QualityBackfillCoordinator.BackfillStamp stamp(long sequence, long time, long motion) {
        return new QualityBackfillCoordinator.BackfillStamp(1, 2, "feed", 4, 5, true, time, motion, sequence);
    }

    @Test public void freshConfirmationKeepsTheNextWholeFrameAndCannotLoop() {
        var cadence = new QualityTilePlanner.Cadence();
        for (int i = 3; i <= 4; i++) cadence.next(1344, 2992, stamp(i, i * 360, 2), 7, true);
        var source = stamp(5, 348088, 2);
        var bottom = cadence.next(1344, 2992, source, 7, true);
        assertEquals(539, bottom.top());
        cadence.requestConfirmation(bottom, source, 7);
        var fresh = stamp(6, 348455, 2);
        var repeat = cadence.next(1344, 2992, fresh, 7, true);
        assertEquals(bottom.top(), repeat.top());
        cadence.requestConfirmation(repeat, fresh, 7);
        assertTrue(cadence.next(1344, 2992, stamp(7, 348818, 2), 7, true).fullFrame());
    }

    @Test public void firstCropCannotStarveItsSiblingEvenWhenBothDiscoverNewRegions() {
        var cadence = new QualityTilePlanner.Cadence();
        for (int i = 0; i < 12; i++) {
            var source = stamp(i + 1, 100 + 400 * i, 2);
            var tile = cadence.next(2992, 1344, source, 7, true);
            assertEquals(i % 4 == 0, tile.fullFrame());
            assertEquals(i % 4 == 3 ? 539 : 0, tile.left());
            cadence.requestConfirmation(tile, source, 7);
        }
    }

    @Test public void changedOrDelayedSourceConsumesTheRequestWithoutChangingCadence() {
        for (int i = 0; i < 8; i++) {
            var cadence = new QualityTilePlanner.Cadence();
            cadence.next(1344, 2992, stamp(1, 100, 2), 7, true);
            var source = stamp(2, 500, 2);
            var top = cadence.next(1344, 2992, source, 7, true);
            cadence.requestConfirmation(top, source, 7);
            var next = switch (i) {
                case 0 -> stamp(2, 900, 2);
                case 1 -> stamp(4, 900, 2);
                case 2 -> stamp(3, 500, 2);
                case 3 -> stamp(3, 900, 3);
                case 4 -> new QualityBackfillCoordinator.BackfillStamp(1, 3, "feed", 4, 5, true, 900, 2, 3);
                case 5 -> new QualityBackfillCoordinator.BackfillStamp(1, 2, "feed", 6, 5, true, 900, 2, 3);
                default -> stamp(3, 900, 2);
            };
            assertEquals(539, cadence.next(1344, 2992, next, i == 6 ? 8 : 7, i != 7).top());
            assertTrue(cadence.next(1344, 2992, stamp(4, 1300, 2), 7, true).fullFrame());
            cadence.reset();
            cadence.requestConfirmation(top, source, 7);
            assertTrue(cadence.next(1344, 2992, stamp(3, 900, 2), 7, true).fullFrame());
        }
    }

    @Test public void tileDetectionsMapBackIntoFullFrameCoordinates() {
        QualityTilePlanner.Tile bottom = QualityTilePlanner.select(1_344, 2_992, 3L);
        Detection local = new Detection(
                "FACE_FEMALE", "face", .9f, new BBox(100, 200, 80, 90), true, true,
                Detection.ObservationSource.QUALITY_VISUAL,
                Detection.GeometryQuality.MODEL, null);

        Detection mapped = QualityTilePlanner.toFullFrame(
                List.of(local), bottom, 1_344, 2_992).get(0);

        assertEquals(new BBox(100, bottom.top() + 200, 80, 90), mapped.getBox());
    }
}
