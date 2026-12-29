package com.subhub.app.subliminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.text.Layout;
import android.util.TypedValue;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.overlay.CensorTapFixtureActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class WhisperOverlayLayoutAndroidTest {
    private static final String PHRASE =
            "Keep your own pace while every word of this sample stays on the screen.";

    @Test public void fullPhraseStaysInsideBottomAndSideBoundsAcrossResize() {
        AtomicReference<Fixture> fixtureRef = new AtomicReference<>();
        try (ActivityScenario<CensorTapFixtureActivity> scenario =
                     ActivityScenario.launch(CensorTapFixtureActivity.class)) {
            scenario.onActivity(activity -> fixtureRef.set(new Fixture(activity)));
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            scenario.onActivity(activity -> {
                Fixture fixture = fixtureRef.get();
                float preferred = fixture.preferredPx();
                fixture.box.setPhrase("Short", 1f, 1f);
                fixture.layoutSize(290, 500);
                int shortWidth = fixture.box.message().getWidth();
                fixture.box.setPhrase(PHRASE, 1f, 1f);
                fixture.layoutSize(290, 500);
                assertTrue("The nonzero screen origin exercises screen-to-local conversion",
                        fixture.screenOrigin[0] > 0 && fixture.screenOrigin[1] > 0);
                fixture.assertDrawnWithinSafeFrame("lower-right", 1f, 1f);
                assertTrue("The new phrase was remeasured, independent of the old edge position",
                        fixture.box.message().getWidth() > shortWidth);
                assertEquals(preferred, fixture.box.message().getTextSize(), 0.1f);

                fixture.box.setPhrase(PHRASE, 0f, 1f);
                fixture.layoutSize(169, 116);
                fixture.assertDrawnWithinSafeFrame("small-lower-left", 0f, 1f);
                assertTrue("A large accessibility font must fit the shortened viewport",
                        fixture.box.message().getTextSize() < preferred);

                fixture.layoutSize(290, 500);
                fixture.assertDrawnWithinSafeFrame("restored-lower-left", 0f, 1f);
                assertEquals("Temporary shrink must not carry over to the expanded viewport",
                        preferred, fixture.box.message().getTextSize(), 0.1f);
            });
        }
    }

    private static final class Fixture {
        private final WhisperOverlayLayout box;
        private final Rect visibleOnScreen = new Rect();
        private final int[] screenOrigin = new int[2];

        Fixture(Activity activity) {
            Configuration scaled = new Configuration(activity.getResources().getConfiguration());
            scaled.fontScale = 1.8f;
            Context context = activity.createConfigurationContext(scaled);
            box = new WhisperOverlayLayout(context, activity.getSystemService(WindowManager.class)) {
                @Override void readVisibleFrameOnScreen(Rect result) {
                    super.readVisibleFrameOnScreen(result);
                    getLocationOnScreen(screenOrigin);
                    // This fixture adds blocked screen space to the platform's actual visible frame.
                    if (!result.intersect(screenOrigin[0] + dp(11), screenOrigin[1] + dp(8),
                            screenOrigin[0] + getWidth() - dp(21),
                            screenOrigin[1] + getHeight() - dp(24))) result.setEmpty();
                    visibleOnScreen.set(result);
                }
            };
            box.setPreferredTextSizeSp(28);
            box.message().setAlpha(1f);
            FrameLayout host = new FrameLayout(activity);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(dp(290), dp(500));
            params.leftMargin = dp(15);
            params.topMargin = dp(19);
            host.addView(box, params);
            activity.setContentView(host);
        }

        float preferredPx() {
            return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 28,
                    box.getResources().getDisplayMetrics());
        }

        void layoutSize(int widthDp, int heightDp) {
            int width = dp(widthDp), height = dp(heightDp);
            box.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            box.layout(box.getLeft(), box.getTop(), box.getLeft() + width, box.getTop() + height);
        }

        void assertDrawnWithinSafeFrame(String witness, float horizontal, float vertical) {
            Rect expected = new Rect(visibleOnScreen);
            expected.offset(-screenOrigin[0], -screenOrigin[1]);
            expected.inset(Math.min(dp(24), expected.width() / 4),
                    Math.min(dp(24), expected.height() / 4));
            TextView message = box.message();
            Rect child = new Rect(message.getLeft(), message.getTop(),
                    message.getRight(), message.getBottom());
            Bitmap draw = Bitmap.createBitmap(box.getWidth(), box.getHeight(), Bitmap.Config.ARGB_8888);
            try {
                box.draw(new Canvas(draw));
                saveWitness(witness, draw);
                assertTrue(witness + " child " + child + " must be contained in " + expected,
                        !child.isEmpty() && expected.contains(child));
                assertEquals(horizontal == 0f ? expected.left : expected.right,
                        horizontal == 0f ? child.left : child.right);
                assertEquals(vertical == 0f ? expected.top : expected.bottom,
                        vertical == 0f ? child.top : child.bottom);
                assertFullTextFit(message);
                assertDrawnPixelsWithin(draw, child, expected);
            } finally {
                draw.recycle();
            }
        }

        private int dp(int value) {
            return Math.round(value * box.getResources().getDisplayMetrics().density);
        }

        private void saveWitness(String witness, Bitmap draw) {
            String run = InstrumentationRegistry.getArguments().getString("evidence_run");
            if (run == null || !run.matches("[a-zA-Z0-9._-]{1,100}")) return;
            File directory = new File(box.getContext().getFilesDir(), "whisper-overlay/" + run);
            File file = new File(directory, witness + ".png");
            try {
                if (!directory.isDirectory() && !directory.mkdirs())
                    throw new IOException("Unable to create the native draw evidence directory");
                if (!file.createNewFile()) throw new IOException("Draw evidence already exists");
                try (FileOutputStream stream = new FileOutputStream(file)) {
                    if (!draw.compress(Bitmap.CompressFormat.PNG, 100, stream))
                        throw new IOException("Unable to save the native draw");
                }
            } catch (IOException failure) {
                throw new AssertionError(failure);
            }
        }
    }

    private static void assertFullTextFit(TextView message) {
        Layout text = message.getLayout();
        assertTrue("The full phrase must wrap, including beyond the former two-line cap",
                text.getLineCount() > 2);
        assertEquals(PHRASE.length(), text.getLineEnd(text.getLineCount() - 1));
        int width = message.getWidth() - message.getPaddingLeft() - message.getPaddingRight();
        int height = message.getHeight() - message.getPaddingTop() - message.getPaddingBottom();
        assertTrue(text.getHeight() <= height);
        for (int line = 0; line < text.getLineCount(); line++) {
            assertEquals(0, text.getEllipsisCount(line));
            assertTrue(text.getLineMax(line) <= width);
        }
    }

    private static void assertDrawnPixelsWithin(Bitmap draw, Rect child, Rect expected) {
        int count = 0;
        Rect paint = new Rect();
        int[] row = new int[draw.getWidth()];
        for (int y = 0; y < draw.getHeight(); y++) {
            draw.getPixels(row, 0, row.length, 0, y, row.length, 1);
            for (int x = 0; x < row.length; x++) {
                if (Color.alpha(row[x]) == 0) continue;
                paint.union(x, y, x + 1, y + 1);
                count++;
            }
        }
        assertTrue("The native draw must contain the selected phrase", count > 100);
        assertTrue("The text and shadow must stay inside the positioned child and usable frame",
                child.contains(paint) && expected.contains(paint));
    }
}
