package com.subhub.app.censor.android;

import static org.junit.Assert.*;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public final class NativeImageSizePolicyTest {
    private final Object owner = new Object(), configuration = new Object();
    private NativeImageSizeSnapshot.Bounds box(int x, int y, int w, int h) {
        return new NativeImageSizeSnapshot.Bounds(x, y, x + w, y + h);
    }
    private NativeImageSizeSnapshot.Scope scope(long content) {
        return new NativeImageSizeSnapshot.Scope(new NativeImageSizeSnapshot.Source(owner, configuration, 7, 11, content, 13),
                "arbitrary.installed.app", 17, 320, 640, box(0, 0, 320, 640), NativeImageSizePolicy.REQUIRED_NATIVE_FLAGS);
    }
    private NativeImageSizeSnapshot.Node node(int parent, int ordinal, int children, String name, NativeImageSizeSnapshot.Bounds bounds) {
        return new NativeImageSizeSnapshot.Node(parent, ordinal, children, name, true, false, bounds, bounds, bounds);
    }
    private NativeImageSizeSnapshot.Node root(int children) { return node(-1, -1, children, "android.widget.FrameLayout", box(0, 0, 320, 640)); }
    private List<NativeImageSizeSnapshot.Node> image(String name, int w, int h) {
        return Arrays.asList(root(1), node(0, 0, 0, name, box(20, 180, w, h)));
    }
    private NativeImageSizeSnapshot snapshot(NativeImageSizeSnapshot.Scope scope, List<NativeImageSizeSnapshot.Node> nodes, boolean before) {
        return new NativeImageSizeSnapshot(NativeImageSizeSnapshot.Status.COMPLETE_REPORTED_TREE, scope, before ? 1 : 2,
                before ? 100 : 140, before ? 110 : 150, nodes);
    }
    private NativeImageSizePolicy.Capture capture(NativeImageSizeSnapshot.Scope scope) {
        return new NativeImageSizePolicy.Capture(scope, 3, 120, 130, 320, 640, true, true);
    }
    private NativeImageRasterWitness.Raster flat() {
        int[] pixels = new int[160 * 320]; Arrays.fill(pixels, 0xffffffff);
        return new NativeImageRasterWitness.Raster(pixels, 160, 320, 320, 640);
    }
    private NativeImageRasterWitness.Raster photo() {
        int[] pixels = new int[160 * 320];
        for (int y = 0; y < 320; y++) for (int x = 0; x < 160; x++) pixels[y * 160 + x] =
                0xff000000 | (((x * 9 + y * 5) & 255) << 16) | (((x * 3 + y * 11) & 255) << 8) | ((x * 7 + y * 13) & 255);
        return new NativeImageRasterWitness.Raster(pixels, 160, 320, 320, 640);
    }
    private NativeImageSizePolicy.Result evaluate(List<NativeImageSizeSnapshot.Node> nodes, NativeImageRasterWitness.Raster raster) {
        NativeImageSizeSnapshot.Scope scope = scope(5);
        return NativeImageSizePolicy.evaluate(snapshot(scope, nodes, true), capture(scope), snapshot(scope, nodes, false), 1000, raster);
    }
    @Test public void earlyBranchRejectionAgreesWithCompleteLayoutsAndNeverSkipsAnalysis() {
        for (String name : Arrays.asList("android.webkit.WebView", "android.widget.ImageView",
                "android.view.View", "android.widget.TextView", "custom.Group")) {
            assertTrue(NativeImageSizePolicy.requiresAnalysisForBranch(name, true, 1));
            assertFalse(NativeImageSizePolicy.requiresAnalysisForBranch(name, false, 1));
            assertFalse(NativeImageSizePolicy.requiresAnalysisForBranch(name, true, 0));
            assertTrue(evaluate(Arrays.asList(root(1), node(0, 0, 1, name, box(0, 0, 40, 40)),
                    node(1, 0, 0, "android.widget.ImageView", box(0, 0, 30, 30))), flat()).requiresImageAnalysis());
        }
        assertFalse(NativeImageSizePolicy.requiresAnalysisForBranch("android.widget.FrameLayout", true, 1));
        assertFalse(evaluate(image("android.widget.ImageView", 30, 30), flat()).requiresImageAnalysis());
        var scope = scope(5);
        var partial = new NativeImageSizeSnapshot(NativeImageSizeSnapshot.Status.UNKNOWN_LAYOUT,
                scope, 1, 100, 110, Collections.singletonList(root(1)));
        assertTrue(NativeImageSizePolicy.analysisRequiredBeforeConfirmation(partial, capture(scope), 1000)
                .requiresImageAnalysis());
    }

    @Test public void secondReadIsOnlyAvoidedWhenEveryOutcomeRequiresAnalysis() {
        NativeImageSizeSnapshot.Scope scope = scope(5);
        NativeImageSizeSnapshot small = snapshot(scope, image("android.widget.ImageView", 47, 47), true);
        NativeImageSizeSnapshot large = snapshot(scope, image("android.widget.ImageView", 48, 48), true);
        NativeImageSizeSnapshot opaque = snapshot(scope, image("android.view.View", 120, 120), true);
        NativeImageSizeSnapshot broken = snapshot(scope, Collections.singletonList(root(2)), true);
        for (NativeImageSizeSnapshot before : Arrays.asList(large, opaque, broken, null)) {
            NativeImageSizePolicy.Result early = NativeImageSizePolicy.analysisRequiredBeforeConfirmation(
                    before, capture(scope), 1000);
            assertNotNull(early);
            assertTrue(early.requiresImageAnalysis());
            for (NativeImageSizeSnapshot after : Arrays.asList(snapshot(scope, large.nodes, false),
                    snapshot(scope, small.nodes, false), snapshot(scope, opaque.nodes, false), null)) {
                assertTrue(NativeImageSizePolicy.evaluate(before, capture(scope), after, 1000, flat()).requiresImageAnalysis());
            }
        }
        assertNull(NativeImageSizePolicy.analysisRequiredBeforeConfirmation(small, capture(scope), 1000));
        assertTrue(NativeImageSizePolicy.evaluate(small, capture(scope),
                snapshot(scope, large.nodes, false), 1000, flat()).requiresImageAnalysis());
        assertTrue(NativeImageSizePolicy.evaluate(small, capture(scope),
                snapshot(scope, small.nodes, false), 1000, photo()).requiresImageAnalysis());
        assertFalse(NativeImageSizePolicy.evaluate(small, capture(scope),
                snapshot(scope, small.nodes, false), 1000, flat()).requiresImageAnalysis());
    }

    @Test public void smallWholeNativeImageSkipsOnlyWithCapturedRaster() {
        assertFalse(evaluate(image("android.widget.ImageView", 47, 47), flat()).requiresImageAnalysis());
        assertEquals(NativeImageSizePolicy.Reason.RASTER_UNKNOWN, evaluate(image("android.widget.ImageView", 47, 47), null).reason);
    }
    @Test public void wholeThresholdAndPaddedLargeImageAlwaysAnalyzeWithoutRaster() {
        assertEquals(NativeImageSizePolicy.Decision.ANALYZE_WHOLE_IMAGE, evaluate(image("android.widget.ImageView", 48, 48), null).decision);
        assertEquals(NativeImageSizePolicy.Decision.ANALYZE_WHOLE_IMAGE, evaluate(image("android.widget.ImageView", 200, 200), flat()).decision);
        assertEquals(NativeImageSizePolicy.Decision.ANALYZE_WHOLE_IMAGE, evaluate(image("android.widget.ImageButton", 200, 200), null).decision);
    }
    @Test public void smallAvatarsEmojiAndReplyBoundsDoNotRequireImageModels() {
        List<NativeImageSizeSnapshot.Node> nodes = Arrays.asList(root(3),
                node(0, 0, 0, "android.widget.ImageView", box(8, 8, 40, 40)),
                node(0, 1, 0, "android.widget.TextView", box(55, 8, 220, 60)),
                node(0, 2, 0, "android.widget.TextView", box(55, 72, 80, 100)));
        int[] pixels = new int[160 * 320]; Arrays.fill(pixels, 0xff202020);
        for (int y = 4; y < 24; y++) for (int x = 4; x < 24; x++) pixels[y * 160 + x] = 0xff000000 | ((x * y * 137) & 0xffffff);
        assertFalse(evaluate(nodes, new NativeImageRasterWitness.Raster(pixels, 160, 320, 320, 640)).requiresImageAnalysis());
    }
    @Test public void ordinaryNativeContainerPhotoBackgroundKeepsModelsDespiteSmallImage() {
        assertEquals(NativeImageSizePolicy.Reason.UNEXPLAINED_RASTER,
                evaluate(image("android.widget.ImageView", 40, 40), photo()).reason);
    }
    @Test public void noReportedImagesNeedsIndependentRasterWitness() {
        List<NativeImageSizeSnapshot.Node> nodes = Collections.singletonList(root(0));
        assertTrue(evaluate(nodes, null).requiresImageAnalysis());
        assertFalse(evaluate(nodes, flat()).requiresImageAnalysis());
        assertTrue(evaluate(nodes, photo()).requiresImageAnalysis());
    }
    @Test public void wrongOrCroppedRasterCannotSupplyCoverage() {
        assertEquals(NativeImageSizePolicy.Reason.RASTER_UNKNOWN, evaluate(Collections.singletonList(root(0)),
                new NativeImageRasterWitness.Raster(new int[100], 10, 10, 320, 640)).reason);
        assertEquals(NativeImageSizePolicy.Reason.RASTER_UNKNOWN, evaluate(Collections.singletonList(root(0)),
                new NativeImageRasterWitness.Raster(new int[160 * 320], 160, 320, 321, 640)).reason);
    }
    @Test public void largeCustomCanvasAndWebSurfaceRetainModels() {
        assertTrue(evaluate(image("android.view.View", 120, 120), flat()).requiresImageAnalysis());
        assertTrue(evaluate(image("android.webkit.WebView", 120, 120), flat()).requiresImageAnalysis());
        assertFalse(evaluate(image("custom.Decoration", 40, 40), flat()).requiresImageAnalysis());
    }
    @Test public void hugeTextOrMasksCoveringMostWindowCannotHideRaster() {
        assertTrue(evaluate(image("android.widget.TextView", 300, 300), flat()).requiresImageAnalysis());
        java.util.ArrayList<NativeImageSizeSnapshot.Node> nodes = new java.util.ArrayList<>(); nodes.add(root(5));
        for (int i = 0; i < 5; i++) nodes.add(node(0, i, 0, "android.widget.TextView", box(0, i * 120, 320, 120)));
        assertEquals(NativeImageSizePolicy.Reason.UNEXPLAINED_RASTER, evaluate(nodes, flat()).reason);
    }
    @Test public void clippedWholeImageRemainsUnknown() {
        List<NativeImageSizeSnapshot.Node> nodes = Arrays.asList(root(1),
                new NativeImageSizeSnapshot.Node(0, 0, 0, "android.widget.ImageView", true, false,
                        box(20, 180, 24, 24), box(20, 180, 24, 24), box(0, 0, 200, 200)));
        assertEquals(NativeImageSizePolicy.Reason.PARTIAL_IMAGE, evaluate(nodes, flat()).reason);
    }
    @Test public void changedSourceAndTreeInvalidateEarlierNoImageObservation() {
        List<NativeImageSizeSnapshot.Node> nodes = image("android.widget.ImageView", 40, 40);
        NativeImageSizeSnapshot.Scope before = scope(5), after = scope(6);
        assertEquals(NativeImageSizePolicy.Reason.SOURCE_CHANGED,
                NativeImageSizePolicy.evaluate(snapshot(before, nodes, true), capture(before), snapshot(after, nodes, false), 1000, flat()).reason);
        assertEquals(NativeImageSizePolicy.Reason.TREE_CHANGED,
                NativeImageSizePolicy.evaluate(snapshot(before, nodes, true), capture(before), snapshot(before, image("android.widget.ImageView", 80, 80), false), 1000, flat()).reason);
    }
    @Test public void invalidCaptureOrderingAndWindowGeometryStayUnknown() {
        NativeImageSizeSnapshot.Scope scope = scope(5); List<NativeImageSizeSnapshot.Node> nodes = Collections.singletonList(root(0));
        assertEquals(NativeImageSizePolicy.Reason.TIMING_UNKNOWN, NativeImageSizePolicy.evaluate(snapshot(scope, nodes, true),
                new NativeImageSizePolicy.Capture(scope, 3, 90, 130, 320, 640, true, true), snapshot(scope, nodes, false), 1000, flat()).reason);
        assertEquals(NativeImageSizePolicy.Reason.GEOMETRY_UNKNOWN, NativeImageSizePolicy.evaluate(snapshot(scope, nodes, true),
                new NativeImageSizePolicy.Capture(scope, 3, 120, 130, 320, 639, true, true), snapshot(scope, nodes, false), 1000, flat()).reason);
    }
    @Test public void clippedOrMismatchedContainerCannotAcquireTextOnlyAuthority() {
        List<NativeImageSizeSnapshot.Node> nodes = Arrays.asList(root(1),
                new NativeImageSizeSnapshot.Node(0, 0, 0, "android.widget.FrameLayout", true, false,
                        box(20, 180, 24, 24), box(20, 180, 24, 24), box(0, 0, 200, 200)));
        assertEquals(NativeImageSizePolicy.Reason.GEOMETRY_UNKNOWN, evaluate(nodes, flat()).reason);
    }
    @Test public void opaqueReplacementOrPasswordTextCannotBeMasked() {
        NativeImageSizeSnapshot.Bounds bounds = box(20, 180, 100, 100);
        assertEquals(NativeImageSizePolicy.Reason.UNQUALIFIED_LAYOUT, evaluate(Arrays.asList(root(1),
                new NativeImageSizeSnapshot.Node(0, 0, 0, "android.widget.TextView", true, true, bounds, bounds, bounds)), flat()).reason);
    }

    @Test public void imageBackgroundInsideOrdinaryTextBoundsRetainsAnalysis() {
        int[] pixels = whitePixels();
        for (int y = 90; y < 150; y++) for (int x = 10; x < 70; x++) {
            pixels[y * 160 + x] = 0xff000000 | ((x * 19 & 255) << 16) | ((y * 23 & 255) << 8) | (x * y & 255);
        }
        assertEquals(NativeImageSizePolicy.Reason.UNEXPLAINED_RASTER,
                evaluate(image("android.widget.TextView", 120, 120), raster(pixels)).reason);
        for (int y = 90; y < 150; y++) for (int x = 10; x < 70; x++) pixels[y * 160 + x] = 0xff808080;
        assertTrue("A fill inside the text box cannot replace its surrounding reference",
                evaluate(image("android.widget.TextView", 120, 120), raster(pixels)).requiresImageAnalysis());
    }

    @Test public void minorityLowPaletteCompoundImageInsideWideTextBoundsRetainsAnalysis() {
        int[] pixels = whitePixels();
        // A 60x60 source image occupies only one tenth of the 300x120 text view.
        for (int y = 105; y < 135; y++) for (int x = 85; x < 115; x++) {
            pixels[y * 160 + x] = ((x / 2 + y / 2) & 1) == 0 ? 0xff000000 : 0xffffffff;
        }
        assertEquals(NativeImageSizePolicy.Reason.UNEXPLAINED_RASTER,
                evaluate(image("android.widget.TextView", 300, 120), raster(pixels)).reason);
    }

    @Test public void disconnectedMonochromeMarksInsideWideTextBoundsRetainAnalysis() {
        for (int lowerRow : new int[]{106, 130}) {
            int[] pixels = whitePixels();
            for (int top : new int[]{100, lowerRow}) for (int left : new int[]{30, 100}) {
                for (int y = top; y < top + 2; y++) for (int x = left; x < left + 2; x++) pixels[y * 160 + x] = 0xff000000;
            }
            NativeImageSizePolicy.Result result = evaluate(image("android.widget.TextView", 300, 120), raster(pixels));
            if (lowerRow == 130) {
                assertEquals("Separated marks still span144x64 source pixels against a48pixel cutoff",
                        NativeImageSizePolicy.Reason.UNEXPLAINED_RASTER, result.reason);
            } else {
                assertFalse("The same sparse ink in a144x16 source-pixel line remains eligible", result.requiresImageAnalysis());
            }
        }
    }

    @Test public void ordinaryAntialiasedSinglePaintGlyphsRemainEligible() {
        for (int color : new int[]{0xff000000, 0xff2050a0}) {
            int[] pixels = whitePixels();
            for (int left = 18; left < 100; left += 8) for (int y = 95; y < 104; y++) {
                for (int x = left; x < left + 3; x++) pixels[y * 160 + x] = color;
                pixels[y * 160 + left + 3] = 0xff000000 | (((((color >> 16) & 255) + 255) / 2) << 16)
                        | (((((color >> 8) & 255) + 255) / 2) << 8) | (((color & 255) + 255) / 2);
            }
            assertFalse(evaluate(image("android.widget.TextView", 220, 60), raster(pixels)).requiresImageAnalysis());
        }
    }

    @Test public void wholeSmallTextRegionUsesTheSameMinimumAsSmallImageViews() {
        int[] pixels = whitePixels();
        for (int y = 90; y < 110; y++) for (int x = 10; x < 30; x++) pixels[y * 160 + x] = 0xff000000 | (x * y * 7919 & 0xffffff);
        assertFalse(evaluate(image("android.widget.TextView", 40, 40), raster(pixels)).requiresImageAnalysis());
    }

    @Test public void overlappingLargeTextBoundsCannotSplitOmissionAuthority() {
        List<NativeImageSizeSnapshot.Node> nodes = Arrays.asList(root(2),
                node(0, 0, 0, "android.widget.TextView", box(20, 180, 120, 100)),
                node(0, 1, 0, "android.widget.TextView", box(80, 180, 120, 100)));
        assertEquals(NativeImageSizePolicy.Reason.UNEXPLAINED_RASTER, evaluate(nodes, flat()).reason);
    }

    private int[] whitePixels() {
        int[] pixels = new int[160 * 320]; Arrays.fill(pixels, 0xffffffff); return pixels;
    }
    private NativeImageRasterWitness.Raster raster(int[] pixels) {
        return new NativeImageRasterWitness.Raster(pixels, 160, 320, 320, 640);
    }
}
