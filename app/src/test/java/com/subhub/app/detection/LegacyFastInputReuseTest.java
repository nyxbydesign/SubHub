package com.subhub.app.detection;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.subhub.app.detection.DetectionEngine.LegacyFastScope;
import com.subhub.app.detection.ModelInputReuse.Key;
import java.util.List;
import org.junit.Test;

public final class LegacyFastInputReuseTest {
    private final ModelInputReuse reuse = new ModelInputReuse();
    private final LegacyFastScope scope = new LegacyFastScope(5L, 7L, 3);
    private final Object session = new Object();
    private final DetectorConfig config = DetectorConfig.builder().build();
    private final Key key = new Key(scope, session, config, "original.onnx", "CPU", 80, 160, 2, 2);

    @Test public void qualityRequiresRepeatedExactObservationsBeforeFreshReplay() {
        var crop = new DetectionEngine.QualityScope(5, 7, 3, 10, 80, 200, 0, 40);
        var key = new Key(crop, session, config, "original.onnx", "NNAPI", 80, 160, 2, 2);
        int[] pixels = {1, 2, 3, 4};
        long generation = reuse.generation();
        Detection face = new Detection("FACE", "face", .91f, new BBox(10, 30, 20, 20), false, false);
        reuse.remember(generation, key, pixels, List.of());
        assertNull(reuse.lookup(generation, key, pixels));
        reuse.remember(generation, key, pixels, List.of(face));
        assertNull(reuse.lookup(generation, key, pixels));
        reuse.remember(generation, key, pixels, List.of(face));
        face.setTrackId(7);
        assertEquals(-1, reuse.lookup(generation, key, pixels).get(0).getTrackId());
        var other = new DetectionEngine.QualityScope(5, 7, 3, 11, 80, 200, 0, 40);
        assertNull(reuse.lookup(generation, new Key(other, session, config,
                "original.onnx", "NNAPI", 80, 160, 2, 2), pixels));
        assertNull(reuse.lookup(generation, key, pixels));
        reuse.remember(generation, key, pixels, List.of());
        reuse.remember(generation, key, pixels, List.of());
        assertTrue(reuse.lookup(generation, key, pixels).isEmpty());
        pixels[0]++;
        assertNull(reuse.lookup(generation, key, pixels));
    }

    @Test
    public void aSinglePreparedPixelChangeMissesAndCannotRecoverAnOlderObservation() {
        int[] pixels = {1, 2, 3, 4};
        long generation = reuse.generation();
        reuse.remember(generation, key, pixels, List.of());
        assertTrue(reuse.lookup(generation, key, pixels).isEmpty());

        pixels[3] = 5;
        assertNull(reuse.lookup(generation, key, pixels));
        pixels[3] = 4;
        assertNull(reuse.lookup(generation, key, pixels));
    }

    @Test
    public void identicalPixelsRequireTheSameCaptureAndModelInputMapping() {
        int[] pixels = {1, 2, 3, 4};
        List<Key> differentKeys = List.of(
                new Key(new LegacyFastScope(6L, 7L, 3), session, config, "original.onnx", "CPU", 80, 160, 2, 2),
                new Key(new LegacyFastScope(5L, 8L, 3), session, config, "original.onnx", "CPU", 80, 160, 2, 2),
                new Key(new LegacyFastScope(5L, 7L, 4), session, config, "original.onnx", "CPU", 80, 160, 2, 2),
                new Key(scope, new Object(), config, "original.onnx", "CPU", 80, 160, 2, 2),
                new Key(scope, session, config.toBuilder().build(), "original.onnx", "CPU", 80, 160, 2, 2),
                new Key(scope, session, config, "updated.onnx", "CPU", 80, 160, 2, 2),
                new Key(scope, session, config, "original.onnx", "NNAPI", 80, 160, 2, 2),
                new Key(scope, session, config, "original.onnx", "CPU", 81, 160, 2, 2),
                new Key(scope, session, config, "original.onnx", "CPU", 80, 160, 1, 4));
        long generation = reuse.generation();
        for (Key different : differentKeys) {
            reuse.remember(generation, key, pixels, List.of());
            assertNull(reuse.lookup(generation, different, pixels));
        }
    }

    @Test
    public void replayCannotMutateRetainedObservationsOrCarryATrackId() {
        int[] pixels = {1, 2, 3, 4};
        long generation = reuse.generation();
        Detection original = new Detection("FACE_FEMALE", "face", .84f, new BBox(4, 9, 41, 52), false, true);
        reuse.remember(generation, key, pixels, List.of(original));
        original.setTrackId(30);

        Detection replay = reuse.lookup(generation, key, pixels).get(0);
        assertNotSame(original, replay);
        assertEquals(-1, replay.getTrackId());
        assertEquals(original.getBox(), replay.getBox());
        assertEquals(original.getConfidence(), replay.getConfidence(), 0f);
        replay.setTrackId(44);
        assertEquals(-1, reuse.lookup(generation, key, pixels).get(0).getTrackId());
    }

    @Test
    public void invalidationPreventsAnInFlightRunFromRestoringItsInput() {
        int[] pixels = {1, 2, 3, 4};
        long oldGeneration = reuse.generation();
        reuse.remember(oldGeneration, key, pixels, List.of());
        reuse.clear();
        reuse.remember(oldGeneration, key, pixels, List.of());
        assertNull(reuse.lookup(reuse.generation(), key, pixels));
    }
}
