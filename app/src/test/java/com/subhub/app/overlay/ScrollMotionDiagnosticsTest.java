package com.subhub.app.overlay;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class ScrollMotionDiagnosticsTest {
    @Test public void frameFixtureRoundTripsRenderedAndEventCoordinatesSeparately() throws Exception {
        ScrollMotionDiagnostics recorder = new ScrollMotionDiagnostics();
        recorder.layersPublished();
        recorder.record(982, 1000, 1.5f, -33.25f, 0, -20, 3);
        JSONObject parsed = new JSONObject(recorder.encode(1010).toString());
        assertEquals(2, parsed.getInt("schemaVersion"));
        assertEquals(1, parsed.getInt("totalFrames"));
        assertEquals(1, parsed.getInt("retainedFrames"));
        assertFalse(parsed.getBoolean("truncated"));
        String[] fields = {"timeMs", "renderX", "renderY", "eventX", "eventY",
                "inputSequence", "drawStartMs", "layerRevision", "heldAnimationTicks"};
        assertEquals(fields.length, parsed.getJSONArray("fields").length());
        for (int i = 0; i < fields.length; i++) {
            assertEquals(fields[i], parsed.getJSONArray("fields").getString(i));
        }
        var frame = parsed.getJSONArray("frames").getJSONArray(0);
        assertEquals(9, frame.length());
        assertEquals(982, frame.getLong(6));
        assertEquals(1, frame.getLong(7));
        assertEquals(0, frame.getLong(8));
        assertEquals(1000, parsed.getJSONArray("frames").getJSONArray(0).getLong(0));
        assertEquals(-33.25, parsed.getJSONArray("frames").getJSONArray(0).getDouble(2), .001);
        assertEquals(-20, parsed.getJSONArray("frames").getJSONArray(0).getDouble(4), .001);
    }

    @Test public void ringTruncationIsExplicitAndRetainsChronologicalOrder() throws Exception {
        ScrollMotionDiagnostics recorder = new ScrollMotionDiagnostics();
        for (int index = 0; index < 300; index++) {
            if (index % 10 == 0) recorder.layersPublished();
            recorder.record(index * 8L, index * 8L + 16, 0, -index, 0, 0, index / 10);
            recorder.heldAnimationTick();
        }
        JSONObject parsed = new JSONObject(recorder.encode(2400).toString());
        assertEquals(300, parsed.getInt("totalFrames"));
        assertEquals(256, parsed.getInt("retainedFrames"));
        assertTrue(parsed.getBoolean("truncated"));
        var first = parsed.getJSONArray("frames").getJSONArray(0);
        assertEquals(44 * 8L + 16, first.getLong(0));
        assertEquals(44 * 8L, first.getLong(6));
        assertEquals(5, first.getLong(7));
        assertEquals(44, first.getLong(8));
        assertEquals(300, parsed.getLong("heldAnimationTicks"));
        assertEquals(299, parsed.getJSONArray("frames").getJSONArray(255).getLong(8));
        assertEquals(299 * 8L + 16, parsed.getJSONArray("frames").getJSONArray(255).getLong(0));
        recorder.clear();
        assertEquals(0, recorder.encode(3000).getLong("layerRevision"));
        assertEquals(0, recorder.encode(3000).getLong("heldAnimationTicks"));
        recorder.record(3000, 3000, 0, -1, 0, 0, 1);
        assertEquals(1, recorder.encode(3001).getInt("totalFrames"));
        assertFalse(recorder.encode(3001).getBoolean("truncated"));
    }

    @Test public void noFramesAreMissingEvidenceNotZeroJitter() throws Exception {
        ScrollMotionDiagnostics recorder = new ScrollMotionDiagnostics();
        recorder.record(1, 1, 0, Float.NaN, 0, 0, 1);
        assertEquals(0, recorder.encode(1).getJSONArray("frames").length());
        assertEquals(1, recorder.encode(1).getLong("rejectedFrames"));
    }
}
