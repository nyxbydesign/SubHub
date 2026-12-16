package com.subhub.app.censor.android;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Immutable native ID/hierarchy/geometry observations; no pixels or message text. */
public final class NativeImageSizeSnapshot {
    public enum Status {
        COMPLETE_REPORTED_TREE, UNKNOWN_SOURCE, UNKNOWN_PLATFORM, UNKNOWN_PERMISSION,
        UNKNOWN_WINDOW, UNKNOWN_FLAGS, UNKNOWN_MAGNIFICATION, UNKNOWN_BUDGET,
        UNKNOWN_NODE, UNKNOWN_CHILD, UNKNOWN_CLEANUP, UNKNOWN_BUSY, UNKNOWN_CLIENT, UNKNOWN_LAYOUT
    }

    /** Existing source owner, immutable configuration and monotonic invalidation counters. */
    public static final class Source {
        public final Object identity, configuration;
        public final long captureEpoch, documentEpoch, contentGeneration, motionGeneration;
        public Source(Object identity, Object configuration, long captureEpoch, long documentEpoch,
                long contentGeneration, long motionGeneration) {
            this.identity = identity; this.configuration = configuration;
            this.captureEpoch = captureEpoch; this.documentEpoch = documentEpoch;
            this.contentGeneration = contentGeneration; this.motionGeneration = motionGeneration;
        }
        boolean valid() { return identity != null && configuration != null && captureEpoch >= 0
                && documentEpoch >= 0 && contentGeneration >= 0 && motionGeneration >= 0; }
        public boolean same(Source other) {
            return other != null && identity == other.identity && configuration == other.configuration
                    && captureEpoch == other.captureEpoch && documentEpoch == other.documentEpoch
                    && contentGeneration == other.contentGeneration && motionGeneration == other.motionGeneration;
        }
    }

    public static final class Bounds {
        public final int left, top, right, bottom;
        public Bounds(int left, int top, int right, int bottom) {
            this.left = left; this.top = top; this.right = right; this.bottom = bottom;
        }
        public long width() { return (long) right - left; }
        public long height() { return (long) bottom - top; }
        public boolean positive() { return width() > 0 && height() > 0; }
        public boolean contains(Bounds other) { return other != null && positive() && other.positive()
                && left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom; }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Bounds)) return false;
            Bounds value = (Bounds) other;
            return left == value.left && top == value.top && right == value.right && bottom == value.bottom;
        }
        @Override public int hashCode() { return Objects.hash(left, top, right, bottom); }
    }

    public static final class Scope {
        public final Source source;
        /** Foreground identity is a capture fence only, never image classification. */
        public final String packageName;
        public final int windowId, displayWidth, displayHeight, serviceFlags;
        public final Bounds window;
        Scope(Source source, String packageName, int windowId, int displayWidth, int displayHeight,
                Bounds window, int serviceFlags) {
            this.source = source; this.packageName = packageName; this.windowId = windowId;
            this.displayWidth = displayWidth; this.displayHeight = displayHeight;
            this.window = window; this.serviceFlags = serviceFlags;
        }
        boolean valid() { return source != null && source.valid() && packageName != null && !packageName.isEmpty()
                && windowId >= 0 && displayWidth > 0 && displayHeight > 0 && window != null
                && new Bounds(0, 0, displayWidth, displayHeight).contains(window); }
        public boolean same(Scope other) { return other != null && valid() && other.valid()
                && source.same(other.source) && packageName.equals(other.packageName) && windowId == other.windowId
                && displayWidth == other.displayWidth && displayHeight == other.displayHeight
                && window.equals(other.window) && serviceFlags == other.serviceFlags; }
    }

    /** Local positions are never screen positions; only qualified native local dimensions are used. */
    public static final class Node {
        public final int parent, childIndex, children;
        public final String className;
        public final String resourceId;
        public final boolean visible, opaqueText;
        public final Bounds screen, window, local;
        Node(int parent, int childIndex, int children, String className, boolean visible, boolean opaqueText,
                Bounds screen, Bounds window, Bounds local) {
            this(parent, childIndex, children, className, null, visible, opaqueText, screen, window, local);
        }
        Node(int parent, int childIndex, int children, String className, String resourceId, boolean visible,
                boolean opaqueText, Bounds screen, Bounds window, Bounds local) {
            this.parent = parent; this.childIndex = childIndex; this.children = children;
            this.className = className; this.visible = visible; this.opaqueText = opaqueText;
            this.resourceId = resourceId;
            this.screen = screen; this.window = window; this.local = local;
        }
    }

    public final Status status;
    public final Scope scope;
    public final long readId, startedMs, finishedMs;
    public final List<Node> nodes;
    NativeImageSizeSnapshot(Status status, Scope scope, long readId, long startedMs, long finishedMs, List<Node> nodes) {
        this.status = Objects.requireNonNull(status); this.scope = scope; this.readId = readId;
        this.startedMs = startedMs; this.finishedMs = finishedMs;
        this.nodes = Collections.unmodifiableList(new ArrayList<>(nodes));
    }
    public boolean completeReportedTree() {
        if (status != Status.COMPLETE_REPORTED_TREE || scope == null || !scope.valid()
                || readId <= 0 || startedMs < 0 || finishedMs < startedMs || nodes.isEmpty() || nodes.size() > 900) return false;
        int[] children = new int[nodes.size()];
        for (int index = 0; index < nodes.size(); index++) {
            Node node = nodes.get(index);
            if (node == null || node.children < 0 || node.children >= nodes.size()) return false;
            if (index == 0) {
                if (node.parent != -1 || node.childIndex != -1) return false;
            } else if (node.parent < 0 || node.parent >= index || node.childIndex != children[node.parent]++) return false;
        }
        for (int index = 0; index < nodes.size(); index++) if (children[index] != nodes.get(index).children) return false;
        return true;
    }
}
