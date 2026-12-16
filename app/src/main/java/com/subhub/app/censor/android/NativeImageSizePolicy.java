package com.subhub.app.censor.android;

/** Whole native-image bounds plus conservative captured-raster evidence, independent of client identity. */
public final class NativeImageSizePolicy {
    public static final int MINIMUM_SIDE_AT_320 = 24;
    // INCLUDE_NOT_IMPORTANT_VIEWS | REPORT_VIEW_IDS | RETRIEVE_INTERACTIVE_WINDOWS.
    public static final int REQUIRED_NATIVE_FLAGS = 2 | 16 | 64;
    public enum Decision { TEXT_ONLY_BELOW_MINIMUM, ANALYZE_WHOLE_IMAGE, UNKNOWN_ANALYZE }
    public enum Reason { BELOW_MINIMUM, WHOLE_IMAGE, MISSING_SNAPSHOT, INCOMPLETE_TREE, SOURCE_CHANGED,
        TIMING_UNKNOWN, GEOMETRY_UNKNOWN, FLAGS_UNKNOWN, PARTIAL_IMAGE, TREE_CHANGED,
        UNSUPPORTED_CLIENT, UNQUALIFIED_LAYOUT, RASTER_UNKNOWN, UNEXPLAINED_RASTER }
    private NativeImageSizePolicy() { }

    /** API request/receipt times are ordering evidence, not a compositor pixel clock. */
    public static final class Capture {
        public final NativeImageSizeSnapshot.Scope scope;
        public final long requestId, dispatchedMs, callbackMs;
        public final int width, height;
        public final boolean windowCapture, sourceCurrent;
        public Capture(NativeImageSizeSnapshot.Scope scope, long requestId, long dispatchedMs, long callbackMs,
                int width, int height, boolean windowCapture, boolean sourceCurrent) {
            this.scope = scope; this.requestId = requestId; this.dispatchedMs = dispatchedMs; this.callbackMs = callbackMs;
            this.width = width; this.height = height; this.windowCapture = windowCapture; this.sourceCurrent = sourceCurrent;
        }
    }

    public static final class Result {
        public final Decision decision;
        public final Reason reason;
        public final String layoutReason;
        public final int imageCount, minimumSourceSide;
        private Result(Decision decision, Reason reason, int count, int minimum) {
            this(decision, reason, count, minimum, reason.name());
        }
        private Result(Decision decision, Reason reason, int count, int minimum, String layoutReason) {
            this.decision = decision; this.reason = reason; imageCount = count; minimumSourceSide = minimum;
            this.layoutReason = layoutReason;
        }
        public boolean requiresImageAnalysis() { return decision != Decision.TEXT_ONLY_BELOW_MINIMUM; }
    }

    public static Result evaluate(NativeImageSizeSnapshot before, Capture capture,
            NativeImageSizeSnapshot after, long maxAgeMs) {
        return evaluate(before, capture, after, maxAgeMs, null);
    }

    public static Result evaluate(NativeImageSizeSnapshot before, Capture capture,
            NativeImageSizeSnapshot after, long maxAgeMs, NativeImageRasterWitness.Raster raster) {
        int minimum = minimum(capture);
        if (after == null) return unknown(Reason.MISSING_SNAPSHOT, 0, minimum);
        Result rejected = rejectBefore(before, capture, maxAgeMs, minimum);
        if (rejected != null) return rejected;
        if (!after.completeReportedTree()) return unknown(Reason.INCOMPLETE_TREE, 0, minimum);
        if (!before.scope.same(after.scope)) return unknown(Reason.SOURCE_CHANGED, 0, minimum);
        if (capture.callbackMs > after.startedMs || after.finishedMs - capture.dispatchedMs > maxAgeMs) {
            return unknown(Reason.TIMING_UNKNOWN, 0, minimum);
        }
        if (before.nodes.size() != after.nodes.size()) return unknown(Reason.TREE_CHANGED, 0, minimum);
        for (int index = 0; index < after.nodes.size(); index++) {
            NativeImageSizeSnapshot.Node node = after.nodes.get(index), previous = before.nodes.get(index);
            if (node == null || previous == null || !sameNode(previous, node)) return unknown(Reason.TREE_CHANGED, 0, minimum);
        }
        return inspectLayout(after, capture, minimum, raster);
    }

    /**
     * A matching second tree cannot rescue an ineligible first tree or shrink a large image.
     * A changed tree requires analysis too. Only return a final decision here when both cases
     * require the detector. Null means the caller still needs a second read and a raster check.
     */
    public static Result analysisRequiredBeforeConfirmation(NativeImageSizeSnapshot before,
            Capture capture, long maxAgeMs) {
        int minimum = minimum(capture);
        Result rejected = rejectBefore(before, capture, maxAgeMs, minimum);
        if (rejected != null) return rejected;
        Result layout = inspectLayout(before, capture, minimum, null);
        return layout.reason == Reason.RASTER_UNKNOWN || !layout.requiresImageAnalysis() ? null : layout;
    }

    private static int minimum(Capture capture) {
        return capture == null || capture.scope == null ? 0
                : (int) (((long) Math.max(capture.scope.displayWidth, capture.scope.displayHeight)
                * MINIMUM_SIDE_AT_320 + 319L) / 320L);
    }

    private static Result rejectBefore(NativeImageSizeSnapshot before, Capture capture, long maxAgeMs, int minimum) {
        if (before == null || capture == null) return unknown(Reason.MISSING_SNAPSHOT, 0, minimum);
        if (!before.completeReportedTree()) return unknown(Reason.INCOMPLETE_TREE, 0, minimum);
        if (!capture.sourceCurrent || capture.scope == null || !before.scope.same(capture.scope)) return unknown(Reason.SOURCE_CHANGED, 0, minimum);
        if (maxAgeMs <= 0 || before.finishedMs > capture.dispatchedMs || capture.dispatchedMs > capture.callbackMs
                || capture.callbackMs - before.startedMs > maxAgeMs
                || capture.requestId < 0) {
            return unknown(Reason.TIMING_UNKNOWN, 0, minimum);
        }
        if (!capture.windowCapture || capture.width != capture.scope.window.width()
                || capture.height != capture.scope.window.height()) return unknown(Reason.GEOMETRY_UNKNOWN, 0, minimum);
        if ((capture.scope.serviceFlags & REQUIRED_NATIVE_FLAGS) != REQUIRED_NATIVE_FLAGS) {
            return unknown(Reason.FLAGS_UNKNOWN, 0, minimum);
        }
        return null;
    }

    private static Result inspectLayout(NativeImageSizeSnapshot after, Capture capture, int minimum,
            NativeImageRasterWitness.Raster raster) {
        java.util.List<Integer> attachments = new java.util.ArrayList<>();
        java.util.List<NativeImageSizeSnapshot.Bounds> masks = new java.util.ArrayList<>();
        java.util.List<NativeImageSizeSnapshot.Bounds> textRegions = new java.util.ArrayList<>();
        for (int index = 0; index < after.nodes.size(); index++) {
            NativeImageSizeSnapshot.Node node = after.nodes.get(index);
            if (!node.visible) continue;
            if (requiresAnalysisForBranch(node.className, node.visible, node.children)) {
                return unknown(Reason.UNQUALIFIED_LAYOUT, 0, minimum);
            }
            boolean image = "android.widget.ImageView".equals(node.className) || "android.widget.ImageButton".equals(node.className);
            boolean text = "android.widget.TextView".equals(node.className) || "android.widget.EditText".equals(node.className)
                    || "android.widget.Button".equals(node.className) || "android.widget.CheckedTextView".equals(node.className);
            if (image) {
                attachments.add(index);
            } else if (text) {
                if (node.opaqueText || !whole(after, index, capture)
                        || node.window.height() > (long) minimum * 3
                        || node.window.width() * node.window.height() * 5 > (long) capture.width * capture.height) {
                    return unknown(Reason.UNQUALIFIED_LAYOUT, 0, minimum);
                }
                if (node.local.width() < minimum || node.local.height() < minimum) masks.add(node.window);
                else textRegions.add(node.window);
            } else if (container(node.className)) {
                if (!whole(after, index, capture)) return unknown(Reason.GEOMETRY_UNKNOWN, 0, minimum);
            } else {
                // Only genuinely small whole opaque decorations may be ignored. Large unknowns retain models.
                if (!whole(after, index, capture)
                        || node.local.width() >= minimum && node.local.height() >= minimum) {
                    return unknown(Reason.UNQUALIFIED_LAYOUT, 0, minimum);
                }
                masks.add(node.window);
            }
        }
        int images = 0;
        boolean large = false;
        NativeImageSizeSnapshot.Bounds localWindow = new NativeImageSizeSnapshot.Bounds(0, 0, capture.width, capture.height);
        for (int index : attachments) {
            if (index >= after.nodes.size()) return unknown(Reason.UNQUALIFIED_LAYOUT, images, minimum);
            NativeImageSizeSnapshot.Node node = after.nodes.get(index);
            if (!node.visible) continue;
            images++;
            if (node.window == null || node.screen == null || node.local == null
                    || !localWindow.contains(node.window) || !node.local.positive()
                    || node.local.width() != node.window.width() || node.local.height() != node.window.height()
                    || !screenMatchesWindow(node, capture.scope)
                    || !ancestorsContain(after, index, node.window)) return unknown(Reason.PARTIAL_IMAGE, images, minimum);
            boolean above = node.local.width() >= minimum && node.local.height() >= minimum;
            large |= above;
            if (!above) masks.add(node.window);
        }
        if (!large) {
            if (raster == null || !raster.compatible(capture.width, capture.height)) return unknown(Reason.RASTER_UNKNOWN, images, minimum);
            if (!NativeImageRasterWitness.explained(raster, masks, textRegions, minimum)) {
                return unknown(Reason.UNEXPLAINED_RASTER, images, minimum);
            }
        }
        return new Result(large ? Decision.ANALYZE_WHOLE_IMAGE : Decision.TEXT_ONLY_BELOW_MINIMUM,
                large ? Reason.WHOLE_IMAGE : Reason.BELOW_MINIMUM, images, minimum);
    }

    // Every visible branch in an eligible layout must be a supported container.
    // A partial walk can require analysis, never grant permission to skip it.
    static boolean requiresAnalysisForBranch(String name, boolean visible, int children) {
        return visible && children > 0 && !container(name);
    }

    private static boolean container(String name) {
        return "android.widget.FrameLayout".equals(name) || "android.widget.LinearLayout".equals(name)
                || "android.widget.RelativeLayout".equals(name) || "android.widget.ScrollView".equals(name)
                || "android.widget.HorizontalScrollView".equals(name) || "android.widget.ListView".equals(name)
                || "android.view.ViewGroup".equals(name) || "androidx.recyclerview.widget.RecyclerView".equals(name)
                || "androidx.constraintlayout.widget.ConstraintLayout".equals(name)
                || "androidx.core.widget.NestedScrollView".equals(name);
    }
    private static boolean whole(NativeImageSizeSnapshot snapshot, int index, Capture capture) {
        NativeImageSizeSnapshot.Node node = snapshot.nodes.get(index);
        return node.local != null && node.window != null && node.screen != null && node.local.positive()
                && node.local.width() == node.window.width() && node.local.height() == node.window.height()
                && new NativeImageSizeSnapshot.Bounds(0, 0, capture.width, capture.height).contains(node.window)
                && screenMatchesWindow(node, capture.scope) && ancestorsContain(snapshot, index, node.window);
    }

    private static boolean sameNode(NativeImageSizeSnapshot.Node a, NativeImageSizeSnapshot.Node b) {
        if (a.parent != b.parent || a.childIndex != b.childIndex || a.children != b.children
                || a.visible != b.visible || !java.util.Objects.equals(a.className, b.className)
                || !java.util.Objects.equals(a.resourceId, b.resourceId)) return false;
        return !a.visible || a.opaqueText == b.opaqueText && java.util.Objects.equals(a.local, b.local)
                && java.util.Objects.equals(a.window, b.window) && java.util.Objects.equals(a.screen, b.screen);
    }
    private static boolean screenMatchesWindow(NativeImageSizeSnapshot.Node node, NativeImageSizeSnapshot.Scope scope) {
        return (long) scope.window.left + node.window.left == node.screen.left
                && (long) scope.window.top + node.window.top == node.screen.top
                && (long) scope.window.left + node.window.right == node.screen.right
                && (long) scope.window.top + node.window.bottom == node.screen.bottom;
    }
    private static boolean ancestorsContain(NativeImageSizeSnapshot snapshot, int index, NativeImageSizeSnapshot.Bounds image) {
        int parent = snapshot.nodes.get(index).parent, depth = 0;
        while (parent >= 0) {
            if (parent >= index || ++depth > 64) return false;
            NativeImageSizeSnapshot.Node node = snapshot.nodes.get(parent);
            if (node == null || node.window == null || !node.window.contains(image)) return false;
            index = parent; parent = node.parent;
        }
        return true;
    }
    private static Result unknown(Reason reason, int images, int minimum) {
        return new Result(Decision.UNKNOWN_ANALYZE, reason, images, minimum);
    }
}
