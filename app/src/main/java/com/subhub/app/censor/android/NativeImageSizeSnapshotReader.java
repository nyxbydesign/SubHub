package com.subhub.app.censor.android;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.graphics.Rect;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import androidx.annotation.RequiresApi;
import com.subhub.app.detection.text.NativeTextReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** Bounded off-main structure/ID reads. No retained nodes, pixels or message text. */
@RequiresApi(34)
public final class NativeImageSizeSnapshotReader implements AutoCloseable {
    public static final int MAXIMUM_NODES = 900;
    public static final long MAXIMUM_READ_MS = 250L;
    private static final int PREFETCH = AccessibilityNodeInfo.FLAG_PREFETCH_ANCESTORS
            | AccessibilityNodeInfo.FLAG_PREFETCH_SIBLINGS
            | AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID
            | AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE;
    private final AccessibilityService service;
    private final AccessibilityWindowReader windows;
    private final AtomicBoolean reading = new AtomicBoolean();
    private final AtomicLong sequence = new AtomicLong();
    private volatile boolean closed, cleanupFailed;

    public NativeImageSizeSnapshotReader(AccessibilityService service) {
        this.service = java.util.Objects.requireNonNull(service);
        windows = new AccessibilityWindowReader(service);
    }

    public NativeImageSizeSnapshot read(NativeImageSizeSnapshot.Source source, String packageName,
            int windowId, BooleanSupplier current, long deadlineMs) {
        long started = SystemClock.uptimeMillis(), id = sequence.incrementAndGet();
        if (closed || cleanupFailed || !reading.compareAndSet(false, true)) {
            return result(NativeImageSizeSnapshot.Status.UNKNOWN_BUSY, null, id, started, Collections.emptyList());
        }
        NativeImageSizeSnapshot.Status status = NativeImageSizeSnapshot.Status.UNKNOWN_PLATFORM;
        NativeImageSizeSnapshot.Scope scope = null;
        List<NativeImageSizeSnapshot.Node> observed = new ArrayList<>();
        Set<AccessibilityNodeInfo> handles = Collections.newSetFromMap(new IdentityHashMap<>());
        NativeTextReader.Tree tree = null;
        try {
            if (Build.VERSION.SDK_INT < 34 || Looper.myLooper() == Looper.getMainLooper()) throw new Unknown(status);
            if (source == null || !source.valid() || current == null) {
                throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_SOURCE);
            }
            long deadline = Math.min(deadlineMs, started + MAXIMUM_READ_MS);
            check(current, deadline);
            AccessibilityServiceInfo info = service.getServiceInfo();
            if (info == null || (info.getCapabilities() & AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT) == 0) {
                throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_PERMISSION);
            }
            int flags = info.flags;
            if ((flags & NativeImageSizePolicy.REQUIRED_NATIVE_FLAGS) != NativeImageSizePolicy.REQUIRED_NATIVE_FLAGS) {
                throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_FLAGS);
            }
            if (service.getMagnificationController().getScale() != 1f) {
                throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_MAGNIFICATION);
            }
            // The service and magnification calls can block while a scroll retires the source.
            check(current, deadline);
            AccessibilityWindowReader.OpenedWindow opened = windows.observeAndOpen(packageName, windowId, source.contentGeneration);
            tree = opened == null ? null : opened.tree;
            AccessibilityWindowReader.Window window = opened == null ? null : opened.window;
            check(current, deadline);
            if (window == null || window.id != windowId) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_WINDOW);
            scope = new NativeImageSizeSnapshot.Scope(source, window.packageName, window.id,
                    window.displayWidth, window.displayHeight,
                    new NativeImageSizeSnapshot.Bounds(window.left, window.top, window.left + window.width, window.top + window.height), flags);
            // getRoot is already an uncached platform query. Invalidate older descendants before
            // batched child reads, rather than issuing one synchronous refresh per reported node.
            // Android can clear the connection cache if this subtree is incomplete; owned handles
            // and NativeTextReader's separate identity cache remain owned by their original readers.
            if (tree.root.getChildCount() > 0 && !service.clearCachedSubtree(tree.root)) {
                throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_NODE);
            }
            check(current, deadline);
            ArrayDeque<Pending> pending = new ArrayDeque<>();
            Set<AccessibilityNodeInfo> addresses = new HashSet<>();
            handles.add(tree.root); addresses.add(tree.root); pending.add(new Pending(tree.root, -1, -1, 0));
            while (!pending.isEmpty()) {
                check(current, deadline);
                if (observed.size() >= MAXIMUM_NODES) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_BUDGET);
                Pending next = pending.removeFirst(); AccessibilityNodeInfo node = next.node;
                if (node.getWindowId() != window.id || node.getPackageName() == null
                        || !window.packageName.contentEquals(node.getPackageName())) {
                    throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_NODE);
                }
                int children = node.getChildCount();
                if (children < 0 || children > MAXIMUM_NODES - observed.size() - pending.size() - 1 || next.depth > 64) {
                    throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_BUDGET);
                }
                CharSequence declaredClass = node.getClassName();
                String className = declaredClass == null ? null : declaredClass.toString();
                if (className == null || className.length() > 256) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_NODE);
                boolean visible = node.isVisibleToUser();
                if (NativeImageSizePolicy.requiresAnalysisForBranch(className, visible, children)) {
                    throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_LAYOUT);
                }
                String resourceId = node.getViewIdResourceName();
                if (resourceId != null && (resourceId.isEmpty() || resourceId.length() > 512)) {
                    throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_NODE);
                }
                Rect screen = new Rect(), inWindow = new Rect(), local = new Rect();
                node.getBoundsInScreen(screen); node.getBoundsInWindow(inWindow);
                // Position is intentionally unused. Normal native View dimensions can remain full when screen bounds clip.
                node.getBoundsInParent(local);
                int parent = observed.size();
                observed.add(new NativeImageSizeSnapshot.Node(next.parent, next.childIndex, children, className, resourceId,
                        visible, opaqueText(node),
                        bounds(screen), bounds(inWindow), bounds(local)));
                for (int childIndex = 0; childIndex < children; childIndex++) {
                    check(current, deadline);
                    AccessibilityNodeInfo child = node.getChild(childIndex, PREFETCH);
                    if (child == null) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_CHILD);
                    handles.add(child);
                    if (!addresses.add(child)) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_CHILD);
                    pending.addLast(new Pending(child, parent, childIndex, next.depth + 1));
                }
                if (node.getChildCount() != children) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_CHILD);
            }
            check(current, deadline);
            AccessibilityServiceInfo finalInfo = service.getServiceInfo();
            if (finalInfo == null || finalInfo.flags != flags) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_FLAGS);
            if (service.getMagnificationController().getScale() != 1f) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_MAGNIFICATION);
            if (!windows.current(window)) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_WINDOW);
            check(current, deadline);
            status = NativeImageSizeSnapshot.Status.COMPLETE_REPORTED_TREE;
        } catch (Unknown failure) { status = failure.status; }
        catch (SecurityException failure) { status = NativeImageSizeSnapshot.Status.UNKNOWN_PERMISSION; }
        catch (RuntimeException failure) { status = NativeImageSizeSnapshot.Status.UNKNOWN_NODE; }
        finally {
            for (AccessibilityNodeInfo handle : handles) if (tree == null || handle != tree.root) {
                try { handle.recycle(); } catch (RuntimeException failure) { cleanupFailed = true; }
            }
            if (tree != null) {
                try { windows.release(tree); } catch (RuntimeException failure) { cleanupFailed = true; }
            }
            if (windows.cleanupFailed()) cleanupFailed = true;
            reading.set(false);
        }
        return result(cleanupFailed ? NativeImageSizeSnapshot.Status.UNKNOWN_CLEANUP : status, scope, id, started, observed);
    }

    private static boolean opaqueText(AccessibilityNodeInfo node) {
        if (node.isPassword()) return true;
        CharSequence text = node.getText();
        if (text == null) return false;
        if (text.length() > 2000) return true;
        if (text instanceof android.text.Spanned && ((android.text.Spanned) text)
                .getSpans(0, text.length(), android.text.style.ReplacementSpan.class).length != 0) return true;
        for (int index = 0; index < text.length(); index++) if (text.charAt(index) == '\ufffc') return true;
        return false;
    }

    private void check(BooleanSupplier current, long deadline) {
        if (closed || !current.getAsBoolean()) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_SOURCE);
        if (SystemClock.uptimeMillis() >= deadline) throw new Unknown(NativeImageSizeSnapshot.Status.UNKNOWN_BUDGET);
    }
    private static NativeImageSizeSnapshot.Bounds bounds(Rect value) {
        return new NativeImageSizeSnapshot.Bounds(value.left, value.top, value.right, value.bottom);
    }
    private static NativeImageSizeSnapshot result(NativeImageSizeSnapshot.Status status,
            NativeImageSizeSnapshot.Scope scope, long id, long started, List<NativeImageSizeSnapshot.Node> nodes) {
        return new NativeImageSizeSnapshot(status, scope, id, started, SystemClock.uptimeMillis(), nodes);
    }
    private static final class Pending {
        final AccessibilityNodeInfo node; final int parent, childIndex, depth;
        Pending(AccessibilityNodeInfo node, int parent, int childIndex, int depth) {
            this.node = node; this.parent = parent; this.childIndex = childIndex; this.depth = depth;
        }
    }
    private static final class Unknown extends RuntimeException {
        final NativeImageSizeSnapshot.Status status;
        Unknown(NativeImageSizeSnapshot.Status status) { this.status = status; }
    }
    @Override public void close() { closed = true; windows.close(); }
    public boolean managedResourcesDrained() { return closed && !reading.get() && !cleanupFailed && windows.managedResourcesDrained(); }
}
