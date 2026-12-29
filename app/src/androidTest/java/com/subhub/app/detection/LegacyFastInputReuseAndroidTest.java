package com.subhub.app.detection;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.detection.DetectionEngine.LegacyFastScope;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class LegacyFastInputReuseAndroidTest {
    @Test
    public void exactRasterReuseRunsNativeOnPixelShapeAndScopeChanges() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        DetectorConfig config = DetectorConfig.builder().inferenceResolution(320).build();
        Bitmap frame = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888);
        frame.eraseColor(Color.BLACK);
        LegacyFastScope scope = new LegacyFastScope(1, 1, 1);
        try (DetectionEngine engine = new DetectionEngine(context, config)) {
            engine.initializeForProvider("CPU");
            engine.detectLegacyFast(frame, 320, 320, null, scope, () -> true);
            assertFalse(engine.wasLastRunReused());
            assertEquals(1L, engine.legacyFastNativeRuns());
            engine.detectLegacyFast(frame, 320, 320, null, scope, () -> true);
            assertTrue(engine.wasLastRunReused());
            assertEquals(1L, engine.legacyFastNativeRuns());
            assertEquals(1L, engine.legacyFastReuses());

            frame.setPixel(319, 319, Color.WHITE);
            engine.detectLegacyFast(frame, 320, 320, null, scope, () -> true);
            assertFalse(engine.wasLastRunReused());
            assertEquals(2L, engine.legacyFastNativeRuns());
            engine.detectLegacyFast(frame, 320, 320, new int[] {160, 320}, scope, () -> true);
            assertEquals(3L, engine.legacyFastNativeRuns());

            LegacyFastScope newWindow = new LegacyFastScope(1, 1, 2);
            int[] shape = {160, 320};
            engine.detectLegacyFast(frame, 320, 320, shape, newWindow, () -> true);
            assertEquals(4L, engine.legacyFastNativeRuns());
            engine.detectLegacyFast(frame, 320, 320, shape, newWindow, () -> false);
            assertEquals(5L, engine.legacyFastNativeRuns());
            engine.detectLegacyFast(frame, 320, 320, shape, newWindow, () -> true);
            assertEquals(6L, engine.legacyFastNativeRuns());
            assertEquals(1L, engine.legacyFastReuses());
        } finally {
            frame.recycle();
        }
    }
}
