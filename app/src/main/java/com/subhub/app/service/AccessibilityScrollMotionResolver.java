package com.subhub.app.service;

import android.os.Build;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityRecord;

import androidx.annotation.RequiresApi;

/** Converts Accessibility scroll metadata into immediate screen-pixel overlay motion. */
final class AccessibilityScrollMotionResolver {
    private record NativeOrigin(String owner, long document, int width, int height,
            int range, long cameraBias, long time) {}
    private NativeOrigin origin;
    private String absoluteKey = "";
    private int absoluteX = -1;
    private int absoluteY = -1;
    private String indexKey = "";
    private int firstVisibleIndex = -1;

    synchronized Motion resolve(AccessibilityEvent event, int viewportWidth, int viewportHeight) {
        return resolve(event, viewportWidth, viewportHeight, surfaceKey(event));
    }

    synchronized Motion resolve(
            AccessibilityEvent event,
            int viewportWidth,
            int viewportHeight,
            String resolvedSurfaceKey) {
        return resolve(event, viewportWidth, viewportHeight, resolvedSurfaceKey, -1L, 0L);
    }

    synchronized Motion resolve(AccessibilityEvent event, int viewportWidth, int viewportHeight,
            String resolvedSurfaceKey, long verifiedDocument, long cameraY) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            return Motion.NONE;
        }
        String key = resolvedSurfaceKey == null || resolvedSurfaceKey.isEmpty()
                ? surfaceKey(event) : resolvedSurfaceKey;
        int safeWidth = Math.max(1, viewportWidth);
        int safeHeight = Math.max(1, viewportHeight);
        Motion explicit = explicitMotion(event, safeWidth, safeHeight);
        if (explicit == Motion.DISCONTINUITY) {
            reset();
            return explicit;
        }
        NativeOrigin prior = origin;
        origin = null;
        if (verifiedDocument >= 0L && viewportWidth > 1 && viewportHeight > 1
                && event.getClassName() != null && "android.widget.ScrollView".contentEquals(event.getClassName())
                && event.getRecordCount() == 0 && event.getScrollX() == 0 && event.getMaxScrollX() == 0
                && explicit.dx == 0 && event.getEventTime() > 0L && event.getMaxScrollY() > 0
                && (event.getScrollY() >= 0 || event.getScrollY() == -1 && explicit.dy != 0)
                && event.getScrollY() <= event.getMaxScrollY()) {
            int y = event.getScrollY(), range = event.getMaxScrollY();
            long time = event.getEventTime();
            boolean same = prior != null && prior.owner.equals(key) && prior.document == verifiedDocument
                    && prior.width == viewportWidth && prior.height == viewportHeight && prior.range == range;
            if (same && time <= prior.time) {
                origin = prior;
                return Motion.NONE;
            }
            if (y == -1) {
                // A step from the same verified owner does not change its coordinate origin.
                // Keep the bias, never infer an absolute position from a possibly skipped step.
                if (same) origin = new NativeOrigin(key, verifiedDocument, viewportWidth,
                        viewportHeight, range, prior.cameraBias, time);
                rememberAbsolute(event, key);
                rememberIndex(event, key);
                return explicit;
            }
            // The first event can arrive mid-document. Its last step is the only displacement
            // we know. Thereafter the native position already includes skipped steps and reversals.
            long bias = same ? prior.cameraBias : cameraY - explicit.dy - y;
            long screenDy = cameraY - (bias + y);
            if (Math.abs(screenDy) > 2L * safeHeight) {
                reset();
                return Motion.DISCONTINUITY;
            }
            origin = new NativeOrigin(key, verifiedDocument, viewportWidth, viewportHeight, range, bias, time);
            rememberAbsolute(event, key);
            rememberIndex(event, key);
            if (screenDy == explicit.dy) {
                // Native positions include skipped steps. Bound only matching explicit motion,
                // using producer space even when the camera started mid-document.
                int remaining = screenDy > 0 ? y : range - y;
                return new Motion(0, explicit.dy, explicit.evidence, remaining > 0, remaining);
            }
            // Do not turn a catch-up correction into a new fling.
            return screenDy == 0 ? Motion.NONE
                    : new Motion(0, (int) screenDy, Motion.Evidence.ABSOLUTE, false);
        }
        if (explicit.moved()) {
            rememberAbsolute(event, key);
            rememberIndex(event, key);
            return explicit;
        }

        int currentX = event.getScrollX();
        int currentY = event.getScrollY();
        if (!key.equals(absoluteKey)) {
            absoluteKey = key;
            absoluteX = currentX;
            absoluteY = currentY;
        } else if (currentX >= 0 || currentY >= 0) {
            int contentDx = currentX >= 0 && absoluteX >= 0 ? currentX - absoluteX : 0;
            int contentDy = currentY >= 0 && absoluteY >= 0 ? currentY - absoluteY : 0;
            absoluteX = currentX;
            absoluteY = currentY;
            if (Math.abs(contentDx) <= safeWidth * 2
                    && Math.abs(contentDy) <= safeHeight * 2) {
                Motion absolute = screenMotion(
                        contentDx, contentDy, safeWidth, safeHeight,
                        Motion.Evidence.ABSOLUTE);
                if (absolute.moved()) {
                    rememberIndex(event, key);
                    return absolute;
                }
            }
        }
        Motion indexed = indexedMotion(event, key, safeWidth, safeHeight);
        if (indexed.moved()) rememberAbsolute(event, key);
        return indexed;
    }

    // A generic position or item index cannot say how much of its next step
    // the image already covered. Reacquire only the affected axes. The verified
    // ScrollView origin can instead resolve the residual against the live camera.
    synchronized void frameShift(int dx, int dy) {
        if (dx != 0) absoluteX = -1;
        if (dy != 0) {
            absoluteY = -1;
            firstVisibleIndex = -1;
        }
    }

    synchronized void reset() {
        origin = null;
        absoluteKey = "";
        absoluteX = -1;
        absoluteY = -1;
        indexKey = "";
        firstVisibleIndex = -1;
    }

    enum Admission { LOOKUP, RESET, QUEUED_RESET }

    // Use the dimensions at receipt. An out-of-range record cannot yield a
    // displacement for any producer, but must not overtake an earlier delivery.
    static Admission admission(AccessibilityEvent event, int width, int height, boolean pendingLookup) {
        if (width <= 1 || height <= 1 || Build.VERSION.SDK_INT < Build.VERSION_CODES.P
                || event.getEventType() != AccessibilityEvent.TYPE_VIEW_SCROLLED) return Admission.LOOKUP;
        Admission reset = pendingLookup ? Admission.QUEUED_RESET : Admission.RESET;
        if (oversized(event, width, height)) return reset;
        for (int i = 0; i < event.getRecordCount(); i++) {
            if (oversized(event.getRecord(i), width, height)) return reset;
        }
        return Admission.LOOKUP;
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private static boolean oversized(AccessibilityRecord record, int width, int height) {
        return Math.abs((long) record.getScrollDeltaX()) > 2L * width
                || Math.abs((long) record.getScrollDeltaY()) > 2L * height;
    }

    private static Motion explicitMotion(
            AccessibilityEvent event, int viewportWidth, int viewportHeight) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return Motion.NONE;
        Motion best = motionFromRecord(event, viewportWidth, viewportHeight);
        if (best == Motion.DISCONTINUITY) return best;
        for (int index = 0; index < event.getRecordCount(); index++) {
            Motion candidate = motionFromRecord(
                    event.getRecord(index), viewportWidth, viewportHeight);
            if (candidate == Motion.DISCONTINUITY) return candidate;
            if (candidate.magnitude() > best.magnitude()) best = candidate;
        }
        return best;
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private static Motion motionFromRecord(
            AccessibilityRecord record, int viewportWidth, int viewportHeight) {
        // Truncating a jump invents a camera position and lets old masks re-enter
        // over unrelated content. Retire the scene and reacquire from fresh pixels.
        if (oversized(record, viewportWidth, viewportHeight)) return Motion.DISCONTINUITY;
        return screenMotion(normalizeDelta(record.getScrollDeltaX()), normalizeDelta(record.getScrollDeltaY()),
                viewportWidth, viewportHeight,
                Motion.Evidence.EXPLICIT);
    }

    private static int normalizeDelta(int value) {
        // AccessibilityRecord uses -1 when a producer omitted this property. A one-pixel report
        // is visually irrelevant and indistinguishable from that sentinel.
        return value >= -1 && value <= 1 ? 0 : value;
    }

    private static Motion screenMotion(
            int contentDx,
            int contentDy,
            int viewportWidth,
            int viewportHeight,
            Motion.Evidence evidence) {
        int limitX = Math.max(1, viewportWidth * 2);
        int limitY = Math.max(1, viewportHeight * 2);
        int screenDx = clamp(-contentDx, -limitX, limitX);
        int screenDy = clamp(-contentDy, -limitY, limitY);
        return screenDx == 0 && screenDy == 0
                ? Motion.NONE : new Motion(screenDx, screenDy, evidence);
    }

    private void rememberAbsolute(AccessibilityEvent event, String key) {
        int currentX = event.getScrollX();
        int currentY = event.getScrollY();
        // A delta already moved the camera. Missing coordinates cannot bridge that
        // step when a later event switches back to absolute positions.
        absoluteKey = key;
        absoluteX = currentX;
        absoluteY = currentY;
    }

    private Motion indexedMotion(
            AccessibilityEvent event, String key, int viewportWidth, int viewportHeight) {
        int currentFrom = event.getFromIndex();
        int currentTo = event.getToIndex();
        if (currentFrom < 0 || currentTo < currentFrom) {
            indexKey = key;
            firstVisibleIndex = -1;
            return Motion.NONE;
        }
        if (!key.equals(indexKey) || firstVisibleIndex < 0) {
            indexKey = key;
            firstVisibleIndex = currentFrom;
            return Motion.NONE;
        }
        int itemDelta = currentFrom - firstVisibleIndex;
        firstVisibleIndex = currentFrom;
        if (itemDelta == 0) return Motion.NONE;
        int visibleItems = Math.max(1, currentTo - currentFrom + 1);
        int estimatedItemHeight = Math.max(1, viewportHeight / visibleItems);
        return screenMotion(0, itemDelta * estimatedItemHeight,
                viewportWidth, viewportHeight, Motion.Evidence.INDEXED);
    }

    private void rememberIndex(AccessibilityEvent event, String key) {
        int currentFrom = event.getFromIndex();
        int currentTo = event.getToIndex();
        indexKey = key;
        firstVisibleIndex = currentFrom >= 0 && currentTo >= currentFrom ? currentFrom : -1;
    }

    /** Classify only direct structural positions and unowned vertical delta reports. */
    static ScrollCompanionDeduplicator.WebSample webSample(AccessibilityEvent event,
            AccessibilitySurfaceIdentityResolver.Identity identity, int window, long sourceTime,
            long cameraY, int screenDy) {
        if (!identity.sourcePresent || identity.traversalFailed || window < 0 || identity.windowId != window
                || event.getEventTime() != sourceTime || event.getScrollX() != 0 || event.getMaxScrollX() != 0
                || event.getFromIndex() != -1 || event.getToIndex() != -1) return null;
        boolean position = identity.ownerDepth == 0
                && identity.ownerKind == AccessibilitySurfaceIdentityResolver.OWNER_STRUCTURAL
                && "android.webkit.WebView".equals(event.getClassName())
                && event.getMaxScrollY() > 0 && event.getItemCount() == 0;
        boolean delta = identity.ownerDepth == -1
                && identity.ownerKind == AccessibilitySurfaceIdentityResolver.OWNER_NONE
                && event.getMaxScrollY() == 0 && event.getItemCount() == -1
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && event.getScrollDeltaX() == 0
                && event.getScrollDeltaY() == -screenDy;
        return position || delta
                ? new ScrollCompanionDeduplicator.WebSample(window, cameraY, event.getScrollY(), event.getMaxScrollY())
                : null;
    }

    static String surfaceKey(AccessibilityEvent event) {
        if (event == null) return "";
        String packageName = event.getPackageName() == null
                ? "" : event.getPackageName().toString();
        String className = event.getClassName() == null
                ? "" : event.getClassName().toString();
        return packageName + '|' + event.getWindowId() + '|' + className;
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    static final class Motion {
        enum Evidence {
            NONE,
            EXPLICIT,
            ABSOLUTE,
            INDEXED
        }

        static final Motion NONE = new Motion(0, 0, Evidence.NONE);
        static final Motion DISCONTINUITY = new Motion(0, 0, Evidence.NONE);
        final boolean allowPrediction;
        final int remainingY;
        final int dx;
        final int dy;
        final Evidence evidence;

        Motion(int dx, int dy, Evidence evidence) {
            this(dx, dy, evidence, evidence == Evidence.ABSOLUTE || evidence == Evidence.EXPLICIT);
        }

        private Motion(int dx, int dy, Evidence evidence, boolean allowPrediction) {
            this(dx, dy, evidence, allowPrediction, Integer.MAX_VALUE);
        }

        private Motion(int dx, int dy, Evidence evidence, boolean allowPrediction, int remainingY) {
            this.remainingY = remainingY;
            this.allowPrediction = allowPrediction;
            this.dx = dx;
            this.dy = dy;
            this.evidence = evidence == null ? Evidence.NONE : evidence;
        }

        boolean moved() { return dx != 0 || dy != 0; }
        long magnitude() { return Math.abs((long) dx) + Math.abs((long) dy); }
        boolean authoritative() {
            return evidence == Evidence.EXPLICIT || evidence == Evidence.ABSOLUTE;
        }
    }
}
