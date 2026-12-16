package com.subhub.app.service;

import android.graphics.Bitmap;
import android.graphics.Color;
import org.junit.Test;
import static org.junit.Assert.*;

public final class CaptureViewportAndroidTest {
    @Test public void effectPixelsOccupyOnlyTheCapturedWindow() {
        Bitmap source = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888);
        source.eraseColor(Color.BLUE);
        assertSame(source, CaptureViewport.FULL.alignEffect(source));
        assertFalse(source.isRecycled());
        var crop = CaptureViewport.resolve(100, 50, 300, 450, 200, 400, 400, 500);
        Bitmap mapped = crop.alignEffect(source);
        try {
            assertTrue(source.isRecycled());
            assertEquals(0, mapped.getPixel(24, 45));
            assertEquals(0, mapped.getPixel(50, 19));
            assertEquals(Color.BLUE, mapped.getPixel(25, 20));
            assertEquals(Color.BLUE, mapped.getPixel(74, 179));
            assertEquals(0, mapped.getPixel(75, 179));
            assertEquals(0, mapped.getPixel(55, 180));
        } finally {
            mapped.recycle();
        }
    }
}
