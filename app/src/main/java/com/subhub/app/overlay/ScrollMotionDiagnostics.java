package com.subhub.app.overlay;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Allocation-free draw sampling; JSON is produced only for an explicit dumpsys request. */
final class ScrollMotionDiagnostics {
    static final int CAPACITY = 256;
    private final long[] time = new long[CAPACITY], sequence = new long[CAPACITY];
    private final float[] x = new float[CAPACITY], y = new float[CAPACITY];
    private final float[] authorityX = new float[CAPACITY], authorityY = new float[CAPACITY];
    private final long[] drawStart = new long[CAPACITY], publication = new long[CAPACITY];
    private final long[] holds = new long[CAPACITY];
    private long samples, rejectedFrames, layerRevision, heldTicks;

    void layersPublished() { layerRevision++; }

    // Only the animation invalidation was skipped. Other producers can still request a draw.
    void heldAnimationTick() { heldTicks++; }

    void record(long drawStartUptime, long presentationTime, float renderedX, float renderedY,
            float eventX, float eventY, long inputSequence) {
        if (!Float.isFinite(renderedX) || !Float.isFinite(renderedY)
                || !Float.isFinite(eventX) || !Float.isFinite(eventY)) {
            rejectedFrames++;
            return;
        }
        int index = (int) (samples++ % CAPACITY);
        time[index] = presentationTime;
        drawStart[index] = drawStartUptime;
        publication[index] = layerRevision;
        holds[index] = heldTicks;
        x[index] = renderedX;
        y[index] = renderedY;
        authorityX[index] = eventX;
        authorityY[index] = eventY;
        sequence[index] = inputSequence;
    }

    void clear() { samples = rejectedFrames = layerRevision = heldTicks = 0; }

    JSONObject encode(long now) throws JSONException {
        int count = (int) Math.min(samples, CAPACITY);
        JSONArray frames = new JSONArray();
        for (long sample = samples - count; sample < samples; sample++) {
            int index = (int) (sample % CAPACITY);
            frames.put(new JSONArray().put(time[index]).put(x[index]).put(y[index])
                    .put(authorityX[index]).put(authorityY[index]).put(sequence[index])
                    .put(drawStart[index]).put(publication[index]).put(holds[index]));
        }
        return new JSONObject().put("schemaVersion", 2)
                .put("clock", "render-evaluation-uptime-ms-not-photon-time")
                .put("fields", new JSONArray().put("timeMs").put("renderX").put("renderY")
                        .put("eventX").put("eventY").put("inputSequence")
                        .put("drawStartMs").put("layerRevision").put("heldAnimationTicks"))
                .put("heldAnimationTicks", heldTicks).put("layerRevision", layerRevision)
                .put("observedAtUptimeMs", now).put("totalFrames", samples)
                .put("rejectedFrames", rejectedFrames)
                .put("retainedFrames", count).put("truncated", samples > count)
                .put("frames", frames);
    }
}
