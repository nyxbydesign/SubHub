package com.subhub.app.censor.android;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Display source contract against synthetic pixels, independent of either capture engine. */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 30)
public final class AccessibilityDisplaySourceAndroidTest extends BoundAccessibilityFixture {
    private static final int MASK = Color.MAGENTA;
    private static final int MASK_SIZE = 48;

    @Test public void freshDisplayCaptureIncludesAnUnchangedAccessibilityMask() throws Exception {
        assertNull("No capture controller on the fixture connection", boundLease.service.controller);
        try (ActivityScenario<SnapshotSurfaceFixtureActivity> activity =
                     ActivityScenario.launch(SnapshotSurfaceFixtureActivity.class)) {
            AtomicReference<Markers> mounted = new AtomicReference<>();
            activity.onActivity(owner -> {
                FrameLayout root = new FrameLayout(owner);
                Markers markers = new Markers(owner);
                FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(-1, -1);
                layout.setMargins(24, 34, 19, 30);
                root.addView(markers, layout);
                owner.setContentView(root);
                mounted.set(markers);
            });
            Markers markers = mounted.get();
            Rect pose = commit(markers, false);
            Point center = new Point(pose.centerX(), pose.centerY());
            Point edge = new Point(pose.left + pose.width() * 3 / 4, pose.top + pose.height() * 3 / 4);
            assertTrue("Separate inset markers", pose.left > 0 && pose.top > 0
                    && edge.x - center.x > MASK_SIZE / 2 && edge.y - center.y > MASK_SIZE / 2);
            Point display = new Point();
            composed("display-freshness-baseline-composed", center, edge, Color.GREEN, Color.BLUE, display);
            Samples baseline = captureDisplay("display-freshness-baseline-source",
                    pixels -> samples(pixels, display, center, edge));
            assertEquals(Color.BLUE, baseline.edge);
            assertEquals(Color.GREEN, baseline.center);
            long baselineReturned = SystemClock.uptimeMillis();

            Samples probe;
            try (FixedMask mask = new FixedMask(center)) {
                composed("display-freshness-mask-before", center, edge, MASK, Color.BLUE, display);
                SurfaceHolder holder = mask.view.getHolder();
                assertEquals(pose, commit(markers, true));
                composed("display-freshness-challenge-before", center, edge, MASK, Color.RED, display);
                // Android 11 requires strictly more than 1 s even though later releases may allow faster calls.
                SystemClock.sleep(Math.max(0, baselineReturned + 1_020 - SystemClock.uptimeMillis()));
                probe = captureDisplay("display-freshness-challenge-source",
                        pixels -> samples(pixels, display, center, edge));
                composed("display-freshness-challenge-after", center, edge, MASK, Color.RED, display);
                main(() -> {
                    assertTrue("Same visible native mask", mask.view.isAttachedToWindow() && holder.getSurface().isValid());
                    assertEquals(1, mask.creations);
                    assertEquals(0, mask.destructions);
                    assertEquals("One mask post throughout the challenge", 1, mask.posts);
                });
            }
            composed("display-freshness-mask-detached", center, edge, Color.CYAN, Color.RED, display);
            assertEquals("The copied exposed marker must be from the new frame", Color.RED, probe.edge);
            assertEquals("Fresh display center (cyan would indicate clean underlay): 0x"
                    + Integer.toHexString(probe.center), MASK, probe.center);
            assertBinding();
        }
    }

    private static Rect commit(Markers markers, boolean challenged) throws Exception {
        CountDownLatch committed = new CountDownLatch(1);
        AtomicReference<Rect> pose = new AtomicReference<>();
        main(() -> {
            assertTrue(markers.isHardwareAccelerated());
            markers.getViewTreeObserver().registerFrameCommitCallback(() -> markers.post(() -> {
                int[] origin = new int[2];
                markers.getLocationOnScreen(origin);
                pose.set(new Rect(origin[0], origin[1], origin[0] + markers.getWidth(), origin[1] + markers.getHeight()));
                committed.countDown();
            }));
            markers.challenged = challenged;
            markers.invalidate();
        });
        assertTrue("Hardware frame committed", committed.await(4, TimeUnit.SECONDS));
        return pose.get();
    }

    private static Samples samples(Bitmap pixels, Point display, Point center, Point edge) {
        assertEquals(display.x, pixels.getWidth());
        assertEquals(display.y, pixels.getHeight());
        return new Samples(pixels.getPixel(center.x, center.y), pixels.getPixel(edge.x, edge.y));
    }

    private void composed(String label, Point center, Point edge, int expectedCenter, int expectedEdge, Point display)
            throws Exception {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        Bitmap last = null;
        try {
            do {
                if (last != null) last.recycle();
                last = ui.takeScreenshot();
                assertNotNull("Physical display snapshot", last);
                if (display.x == 0) display.set(last.getWidth(), last.getHeight());
                Samples actual = samples(last, display, center, edge);
                if (actual.center == expectedCenter && actual.edge == expectedEdge) return;
                SystemClock.sleep(20);
            } while (SystemClock.uptimeMillis() < deadline);
            Samples actual = samples(last, display, center, edge);
            assertEquals(label + " exposed color", expectedEdge, actual.edge);
            assertEquals(label + " center color", expectedCenter, actual.center);
        } finally {
            if (last != null && !last.isRecycled()) {
                try { save(last, label); } finally { last.recycle(); }
            }
        }
    }

    private static final class Samples {
        final int center, edge;
        Samples(int center, int edge) { this.center = center; this.edge = edge; }
    }

    private static final class Markers extends View {
        private final Paint paint = new Paint();
        private boolean challenged;

        Markers(Context context) { super(context); }

        @Override protected void onDraw(Canvas canvas) {
            canvas.drawColor(Color.DKGRAY);
            marker(canvas, getWidth() / 2, getHeight() / 2, challenged ? Color.CYAN : Color.GREEN);
            marker(canvas, getWidth() * 3 / 4, getHeight() * 3 / 4, challenged ? Color.RED : Color.BLUE);
        }

        private void marker(Canvas canvas, int x, int y, int color) {
            paint.setColor(color);
            canvas.drawRect(x - 10, y - 10, x + 10, y + 10, paint);
        }
    }

    private final class FixedMask implements AutoCloseable, SurfaceHolder.Callback {
        final WindowManager manager = boundLease.service.getSystemService(WindowManager.class);
        final SurfaceView view;
        int creations, posts, destructions;

        FixedMask(Point center) {
            AtomicReference<SurfaceView> attached = new AtomicReference<>();
            main(() -> {
                SurfaceView surface = new SurfaceView(boundLease.service);
                surface.setZOrderOnTop(true);
                surface.getHolder().setFormat(PixelFormat.TRANSLUCENT);
                surface.getHolder().addCallback(this);
                WindowManager.LayoutParams window = new WindowManager.LayoutParams(MASK_SIZE, MASK_SIZE,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT);
                window.gravity = Gravity.TOP | Gravity.LEFT;
                window.setFitInsetsTypes(0);
                window.x = center.x - MASK_SIZE / 2;
                window.y = center.y - MASK_SIZE / 2;
                manager.addView(surface, window);
                attached.set(surface);
            });
            view = attached.get();
        }

        @Override public void surfaceCreated(SurfaceHolder holder) { creations++; }

        @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            Canvas canvas = holder.lockCanvas();
            if (canvas == null) return;
            try { canvas.drawColor(MASK); }
            finally { holder.unlockCanvasAndPost(canvas); }
            posts++;
        }

        @Override public void surfaceDestroyed(SurfaceHolder holder) { destructions++; }

        @Override public void close() {
            main(() -> manager.removeViewImmediate(view));
        }
    }
}
