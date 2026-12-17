package com.subhub.app.service;

import android.os.Build;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.security.SecureRandom;

/**
 * Resolves the scroll owner of an Accessibility event without retaining Accessibility content.
 *
 * <p>The event source is frequently a recycled child (especially in a RecyclerView or a Chrome
 * WebView accessibility tree), so it is deliberately not used as the surface identity. The
 * nearest scrollable ancestor owns the identity. Only hashed class/ID material crosses the
 * resolver boundary; text, descriptions, bounds, offsets, indexes, timestamps, and raw IDs never
 * leave this class.</p>
 */
final class AccessibilitySurfaceIdentityResolver {
    static final int MAX_PARENT_HOPS = 6;

    static final byte OWNER_NONE = 0;
    static final byte OWNER_UNIQUE_ID = 1;
    static final byte OWNER_VIEW_ID = 2;
    static final byte OWNER_STRUCTURAL = 3;

    static final byte CONFIDENCE_LOW = 0;
    static final byte CONFIDENCE_MEDIUM = 1;
    static final byte CONFIDENCE_HIGH = 2;

    private static final long HASH_SEED_LO = randomSeed(0x9E3779B97F4A7C15L);
    private static final long HASH_SEED_HI = randomSeed(0xD1B54A32D192ED03L);

    /** Resolves an event and recycles the source and every parent obtained during the walk. */
    Identity resolve(AccessibilityEvent event, SerialOwnedLookup.Lease lease) {
        if (event == null) return Identity.empty();
        String packageName = null;
        try {
            CharSequence value = event.getPackageName();
            packageName = value == null ? null : value.toString();
        } catch (RuntimeException ignored) {
            // A transiently invalid Accessibility parcel is an explicitly non-cacheable result.
        }
        int windowId;
        try {
            windowId = event.getWindowId();
        } catch (RuntimeException ignored) {
            windowId = -1;
        }
        AccessibilityNodeInfo source = null;
        try {
            if (!lease.isCurrent()) return null;
            source = event.getSource();
        } catch (RuntimeException ignored) {
            // Keep the low-confidence event fallback below.
        }
        return resolveForNode(windowId, packageName,
                source == null ? null : new AndroidNode(source), lease);
    }

    /**
     * Package-private adapter seam for the service and deterministic tests. Ownership transfers to
     * this method: {@code source} and all parents returned by {@link Node#parent()} are closed.
     */
    Identity resolveForNode(int windowId, String packageName, Node source) {
        return resolveForNode(windowId, packageName, source, null);
    }

    /** Cancellation is distinct from a missing owner. A partial path must never become an identity. */
    Identity resolveForNode(int windowId, String packageName, Node source, SerialOwnedLookup.Lease lease) {
        int count = 0, ownerDepth = -1;
        long sourceLo = 0L, sourceHi = 0L;
        long ownerLo = 0L, ownerHi = 0L, ownerClassLo = 0L, ownerClassHi = 0L;
        byte ownerKind = OWNER_NONE;
        long pathLo = HASH_SEED_LO ^ 0xA24BAED4963EE407L;
        long pathHi = HASH_SEED_HI ^ 0x3C79AC492BA7B653L;
        Node current = source;
        boolean traversalFailed = false;
        try {
            while (current != null && count <= MAX_PARENT_HOPS) {
                if (lease != null && !lease.isCurrent()) return null;
                // Unowned events use only the source class. Recycled children never contribute
                // identifiers to the path, which starts at the nearest scrollable owner.
                String sourceClass = count == 0 ? current.className() : null;
                if (count == 0) {
                    sourceLo = hashString(sourceClass, HASH_SEED_LO);
                    sourceHi = hashString(sourceClass, HASH_SEED_HI);
                }
                if (ownerDepth >= 0 || current.isScrollable()) {
                    String name = count == 0 ? sourceClass : current.className();
                    long classLo = count == 0 ? sourceLo : hashString(name, HASH_SEED_LO);
                    long classHi = count == 0 ? sourceHi : hashString(name, HASH_SEED_HI);
                    String id = current.uniqueId();
                    byte kind = OWNER_UNIQUE_ID;
                    if (id == null || id.isEmpty()) {
                        id = current.viewId();
                        kind = id == null || id.isEmpty() ? OWNER_NONE : OWNER_VIEW_ID;
                    }
                    long idLo = kind == OWNER_NONE ? 0L : hashString(id, HASH_SEED_LO);
                    long idHi = kind == OWNER_NONE ? 0L : hashString(id, HASH_SEED_HI);
                    if (ownerDepth < 0) {
                        ownerDepth = count;
                        ownerKind = kind;
                        ownerLo = idLo;
                        ownerHi = idHi;
                        ownerClassLo = classLo;
                        ownerClassHi = classHi;
                    }
                    pathLo = mix(mix(mix(pathLo, classLo), idLo), kind);
                    pathHi = mix(mix(mix(pathHi, classHi), idHi), kind);
                }
                count++;
                if (count > MAX_PARENT_HOPS) break;
                // Each parent can block in another process. Once fenced, finish only the call in flight.
                if (lease != null && !lease.isCurrent()) return null;
                Node next = current.parent();
                close(current);
                current = next == current ? null : next;
            }
        } catch (RuntimeException ignored) {
            // Broken provider trees must never turn an unstable source into reusable cache state.
            traversalFailed = true;
        } finally {
            close(current);
        }

        if (lease != null && !lease.isCurrent()) return null;
        long packageLo = hashString(packageName, HASH_SEED_LO);
        long packageHi = hashString(packageName, HASH_SEED_HI);
        if (ownerDepth < 0) {
            long fallbackLo = mix(packageLo ^ windowId, sourceLo);
            long fallbackHi = mix(packageHi ^ windowId, sourceHi);
            return new Identity(windowId, fallbackHi, fallbackLo,
                    0L, 0L, OWNER_NONE, CONFIDENCE_LOW, false,
                    source != null, count, -1, traversalFailed);
        }

        byte confidence = ownerKind == OWNER_UNIQUE_ID ? CONFIDENCE_HIGH
                : ownerKind == OWNER_VIEW_ID ? CONFIDENCE_MEDIUM : CONFIDENCE_LOW;
        long tokenLo = mix(mix(packageLo, windowId), ownerLo);
        tokenLo = mix(tokenLo, ownerClassLo);
        tokenLo = mix(tokenLo, pathLo);
        long tokenHi = mix(mix(packageHi, windowId), ownerHi);
        tokenHi = mix(tokenHi, ownerClassHi);
        tokenHi = mix(tokenHi, pathHi);
        boolean knownPackage = packageName != null && !packageName.isEmpty();
        boolean stableWindow = windowId >= 0;
        if (traversalFailed || !knownPackage || !stableWindow) confidence = CONFIDENCE_LOW;
        boolean cacheable = !traversalFailed && knownPackage && stableWindow
                && (ownerKind == OWNER_UNIQUE_ID || ownerKind == OWNER_VIEW_ID);
        return new Identity(windowId, tokenHi, tokenLo, ownerHi, ownerLo,
                ownerKind == OWNER_NONE ? OWNER_STRUCTURAL : ownerKind,
                confidence, cacheable, source != null, count, ownerDepth, traversalFailed);
    }

    private static void close(Node node) {
        if (node != null) node.close();
    }

    private static long randomSeed(long fallback) {
        try {
            return new SecureRandom().nextLong() ^ fallback;
        } catch (RuntimeException ignored) {
            return System.nanoTime() ^ fallback;
        }
    }

    private static long hashString(String value, long seed) {
        long hash = seed ^ 0xCBF29CE484222325L;
        if (value == null) return mix(hash, 0L);
        hash = mix(hash, value.length());
        for (int index = 0; index < value.length(); index++) {
            hash = mix(hash, value.charAt(index));
        }
        return hash;
    }

    private static long mix(long first, long second) {
        long value = first ^ (second + 0x9E3779B97F4A7C15L
                + (first << 6) + (first >>> 2));
        value ^= value >>> 30;
        value *= 0xBF58476D1CE4E5B9L;
        value ^= value >>> 27;
        value *= 0x94D049BB133111EBL;
        return value ^ (value >>> 31);
    }

    /** Ephemeral node view; implementations must not expose text or content descriptions. */
    interface Node {
        boolean isScrollable();
        String uniqueId();
        String viewId();
        String className();
        Node parent();
        void close();
    }

    /** Primitive, privacy-safe identity retained by the service/cache. */
    static final class Identity {
        private static final Identity EMPTY = new Identity(
                -1, 0L, 0L, 0L, 0L, OWNER_NONE, CONFIDENCE_LOW, false);

        final int windowId;
        final long tokenHi;
        final long tokenLo;
        final long ownerHi;
        final long ownerLo;
        final byte ownerKind;
        final byte confidence;
        final boolean cacheable;
        final boolean sourcePresent, traversalFailed;
        final int nodeCount, ownerDepth;

        private Identity(
                int windowId,
                long tokenHi,
                long tokenLo,
                long ownerHi,
                long ownerLo,
                byte ownerKind,
                byte confidence,
                boolean cacheable) {
            this(windowId, tokenHi, tokenLo, ownerHi, ownerLo, ownerKind, confidence,
                    cacheable, false, 0, -1, false);
        }

        private Identity(int windowId, long tokenHi, long tokenLo, long ownerHi, long ownerLo,
                byte ownerKind, byte confidence, boolean cacheable,
                boolean sourcePresent, int nodeCount, int ownerDepth, boolean traversalFailed) {
            this.windowId = windowId;
            this.tokenHi = tokenHi;
            this.tokenLo = tokenLo;
            this.ownerHi = ownerHi;
            this.ownerLo = ownerLo;
            this.ownerKind = ownerKind;
            this.confidence = confidence;
            this.cacheable = cacheable;
            this.sourcePresent = sourcePresent;
            this.nodeCount = nodeCount;
            this.ownerDepth = ownerDepth;
            this.traversalFailed = traversalFailed;
        }

        static Identity empty() { return EMPTY; }

        boolean isCacheable() { return cacheable; }
        boolean isLowConfidence() { return confidence == CONFIDENCE_LOW; }

        /** A salted token suitable for allowlisted telemetry; it is not a raw identifier. */
        long telemetryToken() {
            return mix(tokenLo ^ HASH_SEED_LO, tokenHi ^ HASH_SEED_HI);
        }

        boolean sameSurface(Identity other) {
            return other != null
                    && windowId == other.windowId
                    && ownerKind == other.ownerKind
                    && tokenHi == other.tokenHi
                    && tokenLo == other.tokenLo;
        }

        @Override
        public String toString() {
            return "surface:" + Long.toUnsignedString(telemetryToken(), 16)
                    + ":confidence=" + confidence + ":cacheable=" + cacheable;
        }
    }

    private static final class AndroidNode implements Node {
        private AccessibilityNodeInfo node;

        private AndroidNode(AccessibilityNodeInfo node) {
            this.node = node;
        }

        @Override
        public boolean isScrollable() {
            return node != null && node.isScrollable();
        }

        @Override
        public String uniqueId() {
            if (node == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null;
            return node.getUniqueId();
        }

        @Override
        public String viewId() {
            return node == null ? null : node.getViewIdResourceName();
        }

        @Override
        public String className() {
            if (node == null || node.getClassName() == null) return null;
            return node.getClassName().toString();
        }

        @Override
        public Node parent() {
            if (node == null) return null;
            AccessibilityNodeInfo parent;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                parent = node.getParent(AccessibilityNodeInfo.FLAG_PREFETCH_ANCESTORS);
            } else {
                parent = node.getParent();
            }
            return parent == null ? null : new AndroidNode(parent);
        }

        @Override
        public void close() {
            AccessibilityNodeInfo value = node;
            node = null;
            if (value != null) value.recycle();
        }
    }
}
