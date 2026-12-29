package com.subhub.app.service;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.RenderSourceReference;

import com.subhub.app.overlay.RevocableRegions;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;

/**
 * Bounded render-only memory for confirmed regions which leave and re-enter a scroll viewport.
 *
 * <p>The cache deliberately stores no pixels. Entries live in fixed parallel arrays, which keeps
 * the steady-state representation small and avoids a boxed map key for every region. A primitive
 * vertical bucket index narrows a near-viewport lookup before the (small) horizontal check. The
 * public query method still has to materialize {@link Detection} values for its caller, but it
 * does not allocate query geometry, map iterators, or per-query anchor strings.</p>
 */
final class ContentSpaceRegionCache {
    static final int MAX_ENTRIES = 2_048;
    static final int MAX_QUERY_RESULTS = 24;
    static final int MAX_METADATA_BYTES = 2 * 1024 * 1024;
    static final long VISUAL_TTL_MS = 30L * 60L * 1_000L;
    static final long ANCHORED_TEXT_TTL_MS = 60L * 60L * 1_000L;

    private static final int REQUIRED_IN_VIEW_CONTRADICTIONS = 2;
    private static final float MATCH_IOU = 0.28f;

    /*
     * A world-space bucket is intentionally coarse. It keeps the table compact while making a
     * normal phone viewport touch only a handful of buckets. Very tall boxes fall back to the
     * bounded broad-phase list instead of making the index unbounded.
     */
    private static final int VERTICAL_BUCKET_SIZE = 512;
    private static final int MAX_BUCKETS_PER_ENTRY = 8;
    private static final int BUCKET_TABLE_CAPACITY = 1 << 12;
    private static final int INDEX_NODE_CAPACITY = MAX_ENTRIES * MAX_BUCKETS_PER_ENTRY;

    /* Conservative Java-heap estimate for dynamic metadata, not a pixel buffer size. */
    // Budget for the timing reference even when many entries share the same source.
    private static final int ENTRY_FIXED_METADATA_BYTES = 80 + 64 + Long.BYTES + 24;
    private static final int RENDER_SOURCE_REFERENCE_METADATA_BYTES = 128;
    private static final int STRING_OBJECT_BYTES = 24;
    private static final int STRING_CHAR_BYTES = 2;
    private static final int MAX_METADATA_STRING_CHARS = 128;
    private static final int MAX_SURFACE_KEY_CHARS = 512;

    private final boolean[] used = new boolean[MAX_ENTRIES];
    private final int[] liveTrackIds = new int[MAX_ENTRIES];
    private final String[] classNames = new String[MAX_ENTRIES];
    private final String[] categories = new String[MAX_ENTRIES];
    private final String[] sourceAnchors = new String[MAX_ENTRIES];
    private final String[] renderAnchors = new String[MAX_ENTRIES];
    private final Visibility[] visibility = new Visibility[MAX_ENTRIES];
    private final float[] confidences = new float[MAX_ENTRIES];
    private final int[] worldXs = new int[MAX_ENTRIES];
    private final int[] worldYs = new int[MAX_ENTRIES];
    private final int[] worldWidths = new int[MAX_ENTRIES];
    private final int[] worldHeights = new int[MAX_ENTRIES];
    private final boolean[] nsfw = new boolean[MAX_ENTRIES];
    private final boolean[] exposed = new boolean[MAX_ENTRIES];
    private final BitSet dormantUntilDeparture = new BitSet(MAX_ENTRIES);
    // Provisional hits can refute an omission, but only confirmed siblings consume an owner.
    private final BitSet detailClaims = new BitSet(MAX_ENTRIES);
    private final boolean[] qualityConfirmedEntries = new boolean[MAX_ENTRIES];
    private final long[] lastEvidenceSourceUptime = new long[MAX_ENTRIES];
    private final CaptureTimeReference[] lastCapture = new CaptureTimeReference[MAX_ENTRIES];
    private final byte[] lastLane = new byte[MAX_ENTRIES];
    private final boolean[] durableHit = new boolean[MAX_ENTRIES];
    private int withdrawnCount;
    private final RenderSourceReference[] renderSourceReferences = new RenderSourceReference[MAX_ENTRIES];
    private final long[] lastSeenUptimeMillis = new long[MAX_ENTRIES];
    private final int[] inViewContradictions = new int[MAX_ENTRIES];
    // Positive for a confirmed detail hit, negative after a full-frame first miss.
    // Zero disables cross-scale reconciliation until the next confirmed detail hit.
    private final long[] detailInput = new long[MAX_ENTRIES];
    // QUALITY can finish before FAST verifies the pixels of the same capture.
    private enum PendingScale { DETAIL_HIT, DETAIL_MISS, WHOLE_MISS }
    private final PendingScale[] pendingScale = new PendingScale[MAX_ENTRIES];
    private final long[] pendingOrigin = new long[MAX_ENTRIES];
    private final int[] entryMetadataBytes = new int[MAX_ENTRIES];

    /* Access order is maintained without LinkedHashMap nodes or boxed Long keys. */
    private final int[] lruPrevious = new int[MAX_ENTRIES];
    private final int[] lruNext = new int[MAX_ENTRIES];
    private int lruHead = -1;
    private int lruTail = -1;
    private int entryCount;

    /* A scene stamp replaces the old per-scene ArrayList<Long> matchedEntries allocation. */
    private final int[] observedSceneStamp = new int[MAX_ENTRIES];
    private int sceneStamp = 1;

    /* Candidate marks deduplicate an entry that spans several vertical buckets. */
    private final int[] candidateStamp = new int[MAX_ENTRIES];
    private final int[] queryCandidateSlots = new int[MAX_ENTRIES];
    private int candidateGeneration = 1;

    /* Primitive vertical index: bucket heads point to doubly-linked node records. */
    private final byte[] bucketState = new byte[BUCKET_TABLE_CAPACITY];
    private final int[] bucketKeys = new int[BUCKET_TABLE_CAPACITY];
    private final int[] bucketHeads = new int[BUCKET_TABLE_CAPACITY];
    private final int[] entryIndexHead = new int[MAX_ENTRIES];
    private final int[] nodeEntrySlots = new int[INDEX_NODE_CAPACITY];
    private final int[] nodeBucketSlots = new int[INDEX_NODE_CAPACITY];
    private final int[] nodeEntryNext = new int[INDEX_NODE_CAPACITY];
    private final int[] nodeNext = new int[INDEX_NODE_CAPACITY];
    private final int[] freeNodes = new int[INDEX_NODE_CAPACITY];
    private int freeNodeCount;
    /* Reused conversion scratch; all public methods are synchronized. */
    private final int[] convertedWorld = new int[4];
    private final int[] inspectedWorld = new int[4];

    private long nextEntryId = 1L;
    private int sourceWidth;
    private int sourceHeight;
    private int viewportWidth;
    private int viewportHeight;
    private record Window(Object context, long x, long y, long query) implements RevocableRegions.Origin {}
    private record Display(Window window, Snapshot reentry, CaptureCamera.Pose pose) {}
    private long querySequence;
    private long lastDepartureQuery;
    private volatile Object context = new Object();
    private volatile Display displayed;
    private long activeDocumentEpoch;
    private String activeSurfaceKey;
    private boolean contextSet;
    private int metadataByteCount;

    ContentSpaceRegionCache() {
        Arrays.fill(bucketHeads, -1);
        Arrays.fill(entryIndexHead, -1);
        Arrays.fill(renderSourceReferences, RenderSourceReference.UNKNOWN);
        resetNodePool();
    }

    synchronized Update observeCommittedScene(
            long documentEpoch,
            String surfaceKey,
            long nowUptimeMillis,
            long cameraX,
            long cameraY,
            int sourceWidth,
            int sourceHeight,
            int currentViewportWidth,
            int currentViewportHeight,
            boolean unifiedScene,
            List<Observation> observations) {
        return observeCommittedScene(documentEpoch, surfaceKey, nowUptimeMillis,
                cameraX, cameraY, sourceWidth, sourceHeight, currentViewportWidth,
                currentViewportHeight, Evidence.full(unifiedScene ? Evidence.COMPLETE : Evidence.NONE,
                        nowUptimeMillis), observations);
    }

    synchronized Update observeCommittedScene(
            long documentEpoch, String surfaceKey, long nowUptimeMillis,
            long cameraX, long cameraY, int sourceWidth, int sourceHeight,
            int currentViewportWidth, int currentViewportHeight,
            Evidence evidence, List<Observation> observations) {
        if (evidence == null || evidence.sourceUptime < 0
                || evidence.sourceUptime > nowUptimeMillis) return Update.EMPTY;
        if (evidence.inspected != null && (evidence.inspected.getX() < 0
                || evidence.inspected.getY() < 0 || evidence.inspected.getRight() > sourceWidth
                || evidence.inspected.getBottom() > sourceHeight)) return Update.EMPTY;
        String safeSurface = safeSurface(surfaceKey);
        if (safeSurface.isEmpty()) return Update.EMPTY;
        if (!ensureGeometry(sourceWidth, sourceHeight,
                currentViewportWidth, currentViewportHeight)) {
            return new Update(0, 0, 0, true);
        }

        long now = Math.max(0L, nowUptimeMillis);
        int evicted = activateContext(documentEpoch, safeSurface);
        evicted += evictExpired(now, evidence.sourceUptime);
        if (evidence.lane == Evidence.FAST && evidence.capture != null && evidence.inputRun > 0) {
            reconcileScale(evidence);
        }
        int stamp = nextSceneStamp();
        int inserted = 0;
        int updated = 0;

        if (observations != null) {
            if (evidence.lane == Evidence.QUALITY) {
                detailClaims.clear();
                observations = orderDetailHits(observations, cameraX, cameraY);
            }
            for (Observation observation : observations) {
                if (observation == null || observation.screenBox == null
                        || observation.framesMissing != 0) continue;
                String className = safeMetadataString(observation.className);
                String category = safeMetadataString(observation.category);
                String sourceAnchor = safeAnchor(observation.anchorKey);
                if (className == null || category == null
                        || (isAnchoredText(category) && sourceAnchor == null)) continue;
                if (!convertScreenToWorld(observation.screenBox, cameraX, cameraY,
                        this.sourceWidth, this.sourceHeight,
                        this.viewportWidth, this.viewportHeight, convertedWorld)) continue;
                int worldX = convertedWorld[0];
                int worldY = convertedWorld[1];
                int worldWidth = convertedWorld[2];
                int worldHeight = convertedWorld[3];
                int match = findMatch(documentEpoch, safeSurface, observation, observations, evidence, cameraX, cameraY,
                        category, worldX, worldY, worldWidth, worldHeight);
                if (match >= 0) {
                    if (evidence.sourceUptime < lastEvidenceSourceUptime[match]) continue;
                    boolean sameTime = evidence.sourceUptime == lastEvidenceSourceUptime[match];
                    if (sameTime && observedSceneStamp[match] != stamp) {
                        // Only the other lane of this exact screenshot may correct its first result.
                        // A promoted detail hit upgrades authority without moving or renewing a hit.
                        if (evidence.capture == null || evidence.capture != lastCapture[match]
                                || evidence.lane == lastLane[match]) continue;
                        if (durableHit[match]) {
                            if (evidence.lane == Evidence.QUALITY && observation.qualityConfirmed) {
                                detailClaims.set(match);
                                qualityConfirmedEntries[match] = true;
                                detailInput[match] = detailOrigin(evidence);
                            } else if (lastLane[match] == Evidence.QUALITY
                                    && evidence.isFast() && observation.liveTrackId >= 0
                                    && observation.cacheable()) {
                                // Detail finished first. Keep its geometry and lifetime, but let
                                // the confirmed live track carry this region across a camera jump.
                                liveTrackIds[match] = observation.liveTrackId;
                                if (!observation.deferUntilDeparture) dormantUntilDeparture.clear(match);
                                lastLane[match] = Evidence.COMPLETE;
                            }
                            continue;
                        }
                    }
                    if (withdrawn(match)) withdrawnCount--;
                    observedSceneStamp[match] = stamp;
                    detailInput[match] = observation.qualityConfirmed ? detailOrigin(evidence) : 0;
                    recordEvidence(match, evidence, observation.cacheable());
                    inViewContradictions[match] = 0;
                    // A fresh unpromoted hit can contradict a miss, but cannot create a
                    // durable region, move its geometry or renew its positive lifetime.
                    if (!observation.cacheable()) continue;
                    int newBytes = estimateEntryBytes(className, category,
                            sourceAnchor, renderAnchors[match], observation.renderSourceReference);
                    int delta = newBytes - entryMetadataBytes[match];
                    int roomEvictions = ensureAdditionalMetadataRoom(delta, match);
                    if (roomEvictions < 0) continue;
                    evicted += roomEvictions;
                    if (observation.qualityConfirmed) detailClaims.set(match);
                    updateEntry(match, observation, className, category, sourceAnchor,
                            worldX, worldY, worldWidth, worldHeight, now, newBytes);
                    updated++;
                    continue;
                }

                if (!observation.cacheable()) continue;

                int newBytes = estimateEntryBytes(className, category, sourceAnchor, null, observation.renderSourceReference);
                int roomEvictions = ensureInsertRoom(newBytes);
                if (roomEvictions < 0) continue;
                evicted += roomEvictions;
                int slot = findUnusedSlot();
                if (slot < 0) continue; // Defensive: ensureInsertRoom should make one available.
                long entryId = takeEntryId();
                String renderAnchor = "world-cache:" + entryId;
                /* The generated anchor is included in the budget before retaining it. */
                int exactBytes = estimateEntryBytes(className, category, sourceAnchor, renderAnchor, observation.renderSourceReference);
                if (exactBytes > newBytes) {
                    int extra = ensureAdditionalMetadataRoom(exactBytes - newBytes, -1);
                    if (extra < 0) continue;
                    evicted += extra;
                }
                insertEntry(slot, entryId, renderAnchor, observation, className, category,
                        sourceAnchor, worldX, worldY, worldWidth, worldHeight, now, exactBytes);
                observedSceneStamp[slot] = stamp;
                if (observation.qualityConfirmed) detailClaims.set(slot);
                qualityConfirmedEntries[slot] = observation.qualityConfirmed;
                detailInput[slot] = observation.qualityConfirmed ? detailOrigin(evidence) : 0;
                recordEvidence(slot, evidence, true);
                inserted++;
            }
        }

        if (evidence.negativeLane() != Evidence.NONE) {
            long viewLeft = cameraX;
            long viewTop = cameraY;
            long viewRight = safeAdd(cameraX, viewportWidth);
            long viewBottom = safeAdd(cameraY, viewportHeight);
            BBox inspected = evidence.inspected == null
                    ? new BBox(0, 0, sourceWidth, sourceHeight) : evidence.inspected;
            boolean knownCoverage = convertScreenToWorld(inspected, cameraX, cameraY,
                    this.sourceWidth, this.sourceHeight, viewportWidth, viewportHeight, inspectedWorld);
            for (int slot = 0; slot < MAX_ENTRIES; slot++) {
                if (!used[slot] || dormantUntilDeparture.get(slot)
                        || observedSceneStamp[slot] == stamp
                        || evidence.sourceUptime <= lastEvidenceSourceUptime[slot]
                        || evidence.lane == Evidence.FAST && qualityConfirmedEntries[slot]
                        || evidence.lane == Evidence.QUALITY && !qualityConfirmedEntries[slot]
                        || !knownCoverage
                        || evidence.inspected != null && !fullyCovered(slot, inspectedWorld)
                        || !intersects(worldXs[slot], worldYs[slot], worldWidths[slot],
                        worldHeights[slot], viewLeft, viewTop, viewRight, viewBottom)) continue;
                recordEvidence(slot, evidence, false);
                if (mixedScaleMiss(slot, evidence)) continue;
                inViewContradictions[slot]++;
                if (withdrawn(slot)) {
                    // Hide immediately. Keep the bounded slot only for a racing sibling hit.
                    revoke(slot);
                    withdrawnCount++;
                    if (evidence.capture == null) removeEntry(slot);
                    evicted++;
                }
            }
        }
        return new Update(inserted, updated, evicted, false);
    }

    private boolean detailCrop(Evidence evidence) {
        return evidence.lane == Evidence.QUALITY && evidence.inspected != null
                && (evidence.sourceInspection.getWidth() < sourceWidth
                || evidence.sourceInspection.getHeight() < sourceHeight);
    }

    private long detailOrigin(Evidence evidence) {
        return detailCrop(evidence) ? evidence.inputRun : 0;
    }

    // Until the sibling arrives an unverified miss counts normally, including
    // withdrawal. Never refresh a hit or infer a match from equal timestamps.
    private void reconcileScale(Evidence fast) {
        for (int slot = 0; slot < MAX_ENTRIES; slot++) {
            PendingScale pending = pendingScale[slot];
            if (pending == null || lastCapture[slot] != fast.capture || lastLane[slot] != Evidence.QUALITY) continue;
            pendingScale[slot] = null;
            if (pending == PendingScale.DETAIL_HIT) {
                detailInput[slot] = fast.inputRun;
            } else if (Math.abs(pendingOrigin[slot]) == fast.inputRun) {
                if (mixedPair(slot, pendingOrigin[slot], pending == PendingScale.DETAIL_MISS,
                        inViewContradictions[slot] - 1)) {
                    if (withdrawn(slot)) withdrawnCount--;
                    inViewContradictions[slot]--;
                }
            }
        }
    }

    private boolean mixedScaleMiss(int slot, Evidence evidence) {
        long origin = detailInput[slot];
        if (origin == 0) return false;
        detailInput[slot] = 0;
        if (evidence.lane != Evidence.QUALITY) return false;
        boolean detail = detailCrop(evidence);
        if (evidence.inputRun == 0 && evidence.capture != null) {
            pendingScale[slot] = detail ? PendingScale.DETAIL_MISS : PendingScale.WHOLE_MISS;
            pendingOrigin[slot] = origin;
        }
        return evidence.inputRun == Math.abs(origin)
                && mixedPair(slot, origin, detail, inViewContradictions[slot]);
    }

    private boolean mixedPair(int slot, long origin, boolean detail, int priorMisses) {
        if (priorMisses == 0) {
            detailInput[slot] = detail ? origin : -origin;
            return false;
        }
        // A broad pass can miss a subject repeatedly found in a higher-resolution tile.
        // Count that mixed pair once, without refreshing the hit. Even identical FAST
        // pixels do not prove the full source is unchanged, so the next miss still wins.
        return detail == (origin < 0);
    }

    private void recordEvidence(int slot, Evidence evidence, boolean durable) {
        pendingScale[slot] = durable && evidence.capture != null && evidence.inputRun == 0
                && qualityConfirmedEntries[slot] && detailCrop(evidence) ? PendingScale.DETAIL_HIT : null;
        lastEvidenceSourceUptime[slot] = evidence.sourceUptime;
        lastCapture[slot] = evidence.capture;
        lastLane[slot] = (byte) evidence.lane;
        durableHit[slot] = durable;
    }

    private boolean withdrawn(int slot) {
        return inViewContradictions[slot] >= REQUIRED_IN_VIEW_CONTRADICTIONS;
    }

    private boolean fullyCovered(int slot, int[] coverage) {
        return worldXs[slot] >= coverage[0] && worldYs[slot] >= coverage[1]
                && (long) worldXs[slot] + worldWidths[slot] <= (long) coverage[0] + coverage[2]
                && (long) worldYs[slot] + worldHeights[slot] <= (long) coverage[1] + coverage[3];
    }

    /** A moving FAST hit can own its detail sibling even when an omission cannot retire coverage. */
    static final class Evidence {
        static final int NONE = 0, FAST = 1, QUALITY = 2, COMPLETE = 3, FAST_HIT_ONLY = 4;
        final int lane;
        final long sourceUptime;
        final BBox inspected;
        // A whole inset window is still a whole-frame pass after mapping to display coordinates.
        final BBox sourceInspection;
        final CaptureTimeReference capture;
        final long inputRun;

        private Evidence(int lane, long sourceUptime, BBox inspected) {
            this(lane, sourceUptime, inspected, null, 0);
        }

        private Evidence(int lane, long sourceUptime, BBox inspected, CaptureTimeReference capture, long inputRun) {
            this(lane, sourceUptime, inspected, capture, inputRun, inspected);
        }

        private Evidence(int lane, long sourceUptime, BBox inspected, CaptureTimeReference capture,
                long inputRun, BBox sourceInspection) {
            this.sourceInspection = sourceInspection;
            this.inputRun = inputRun;
            this.lane = lane; this.sourceUptime = sourceUptime; this.inspected = inspected;
            this.capture = capture;
        }

        // The API stamp orders screenshots. Only the shared capture instance joins the two lanes.
        Evidence fromCapture(CaptureTimeReference source) {
            return new Evidence(lane, source.valid ? source.reportedUptimeMillis : -1L, inspected, source,
                    inputRun, sourceInspection);
        }

        boolean isFast() {
            return lane == FAST || lane == FAST_HIT_ONLY;
        }

        int negativeLane() {
            return lane == FAST_HIT_ONLY ? NONE : lane;
        }

        static Evidence full(int lane, long sourceUptime) {
            if (lane != NONE && lane != FAST && lane != FAST_HIT_ONLY && lane != COMPLETE) {
                throw new IllegalArgumentException("Full evidence must name a valid lane");
            }
            return new Evidence(lane, sourceUptime, null);
        }

        Evidence withFastInput(long run) {
            return lane == FAST && run > 0 ? new Evidence(lane, sourceUptime, inspected, capture,
                    run, sourceInspection) : this;
        }

        Evidence inWindow(CaptureViewport viewport) {
            if (viewport == CaptureViewport.FULL || negativeLane() == NONE) return this;
            BBox local = inspected == null
                    ? new BBox(0, 0, viewport.width(), viewport.height()) : inspected;
            BBox covered = viewport.inspected(local);
            return covered.getArea() > 0 ? new Evidence(lane, sourceUptime, covered, capture, inputRun, sourceInspection)
                    : new Evidence(NONE, sourceUptime, null, capture, 0);
        }

        static Evidence quality(long sourceUptime, BBox inspected) {
            return quality(sourceUptime, inspected, 0);
        }

        static Evidence quality(long sourceUptime, BBox inspected, long inputRun) {
            if (inspected == null || inspected.getArea() <= 0) {
                throw new IllegalArgumentException("Quality evidence needs an inspected crop");
            }
            return new Evidence(QUALITY, sourceUptime, inspected, null, Math.max(0, inputRun));
        }
    }

    /** Main only, after the renderer accepts the geometry. A discarded query covers no pixels. */
    void markDisplayed(List<Detection> regions) {
        Window window = regions instanceof Snapshot snapshot ? snapshot.window : null;
        Display last = displayed;
        if (last != null && last.window == window) return;
        displayed = window == null ? null : new Display(window, null, null);
    }

    /** Only the scroll renderer can adopt a return window, without transient quality additions. */
    void markReentered(List<Detection> regions, CaptureCamera.Pose pose) {
        if (regions instanceof Snapshot snapshot && snapshot.window != null
                && snapshot.window.x == pose.x() && snapshot.window.y == pose.y()) {
            displayed = new Display(snapshot.window, snapshot, pose);
        } else {
            displayed = null;
        }
    }

    /** Advance only the accepted display pose. The snapshot keeps its original coordinate basis. */
    void markShifted(int dx, int dy, CaptureCamera.Pose applied) {
        Display last = displayed;
        if (last == null || last.reentry == null || last.pose.generation() + 1 != applied.generation()
                || last.pose.x() - dx != applied.x() || last.pose.y() - dy != applied.y()) return;
        displayed = new Display(last.window, last.reentry, applied);
    }

    /** A FAST worker may have finished its cache lookup before main scrolled back into view. */
    List<Detection> selectForFast(List<Detection> prepared, CaptureCamera.Pose aligned,
            CaptureCamera.Pose live) {
        Display last = displayed;
        if (last == null || last.reentry == null || aligned.generation() >= live.generation()
                || !last.pose.equals(live) || !(prepared instanceof Snapshot queued)
                || queued.window == null) return prepared;
        Window active = last.window;
        if (active.context != context || active.context != queued.window.context
                || active.query <= queued.window.query
                || queued.window.x != aligned.x() || queued.window.y != aligned.y()) return prepared;
        return last.reentry;
    }

    synchronized boolean needsViewportQuery(long document, String surface, long cameraX, long cameraY,
            int width, int height, int displayWidth, int displayHeight) {
        if (size() == 0) return false;
        Display last = displayed;
        Window window = last == null ? null : last.window;
        return window == null || window.context != context || window.query < lastDepartureQuery
                || document != activeDocumentEpoch || !activeSurfaceKey.equals(surface)
                || !geometryMatches(width, height, displayWidth, displayHeight)
                || Math.abs(cameraX - window.x) >= Math.max(96L, viewportWidth / 3L)
                || Math.abs(cameraY - window.y) >= Math.max(96L, viewportHeight / 3L)
                || nextDeparted(0, cameraX, cameraY) >= 0;
    }

    synchronized List<Detection> queryNearAsScreenDetections(
            long documentEpoch,
            String surfaceKey,
            long nowUptimeMillis,
            long cameraX,
            long cameraY,
            int sourceWidth,
            int sourceHeight,
            int currentViewportWidth,
            int currentViewportHeight) {
        String safeSurface = safeSurface(surfaceKey);
        if (safeSurface.isEmpty()) return Collections.emptyList();
        if (!geometryMatches(sourceWidth, sourceHeight,
                currentViewportWidth, currentViewportHeight)) {
            /* Geometry changes are a hard fence, including query-only rotation changes. */
            if (viewportWidth != 0 || viewportHeight != 0) {
                setGeometry(sourceWidth, sourceHeight, currentViewportWidth, currentViewportHeight);
                clearEntries();
            }
            return Collections.emptyList();
        }
        activateContext(documentEpoch, safeSurface);
        evictExpired(Math.max(0L, nowUptimeMillis), -1L);
        if (size() == 0) return Collections.emptyList();
        Window window = new Window(context, cameraX, cameraY, ++querySequence);
        for (int slot = nextDeparted(0, cameraX, cameraY); slot >= 0;
                slot = nextDeparted(slot + 1, cameraX, cameraY)) {
            dormantUntilDeparture.clear(slot);
            // An unpresented query must not consume the only refresh for a resumed mask.
            lastDepartureQuery = window.query;
        }

        long horizontalMargin = Math.max(viewportWidth / 2L, 1L);
        long verticalMargin = Math.max(viewportHeight * 2L, 1L);
        long nearLeft = safeSubtract(cameraX, horizontalMargin);
        long nearTop = safeSubtract(cameraY, verticalMargin);
        long nearRight = safeAdd(cameraX, (long) viewportWidth + horizontalMargin);
        long nearBottom = safeAdd(cameraY, (long) viewportHeight + verticalMargin);

        int stamp = nextCandidateGeneration();
        int candidateCount = 0;
        long minBucketLong = floorDiv(nearTop, VERTICAL_BUCKET_SIZE);
        long maxBucketLong = floorDiv(Math.max(nearTop, nearBottom - 1L), VERTICAL_BUCKET_SIZE);
        if (maxBucketLong - minBucketLong + 1L <= BUCKET_TABLE_CAPACITY) {
            for (long bucket = minBucketLong; bucket <= maxBucketLong; bucket++) {
                int bucketSlot = findBucketSlot(saturatingInt(bucket), false);
                if (bucketSlot < 0) continue;
                for (int node = bucketHeads[bucketSlot]; node >= 0; node = nodeNext[node]) {
                    int slot = nodeEntrySlots[node];
                    if (candidateStamp[slot] == stamp) continue;
                    candidateStamp[slot] = stamp;
                    if (!used[slot] || suppressed(slot)
                            || !intersects(worldXs[slot], worldYs[slot], worldWidths[slot],
                            worldHeights[slot], nearLeft, nearTop, nearRight, nearBottom)) continue;
                    queryCandidateSlots[candidateCount++] = slot;
                }
            }
        } else {
            /* A malformed/huge viewport should remain bounded and correct, not loop forever. */
            for (int slot = 0; slot < MAX_ENTRIES; slot++) {
                if (candidateStamp[slot] == stamp) continue;
                candidateStamp[slot] = stamp;
                if (!used[slot] || suppressed(slot)
                        || !intersects(worldXs[slot], worldYs[slot], worldWidths[slot],
                        worldHeights[slot], nearLeft, nearTop, nearRight, nearBottom)) continue;
                queryCandidateSlots[candidateCount++] = slot;
            }
        }

        /* Entries too tall for the bucket index are a bounded broad-phase fallback. */
        for (int slot = 0; slot < MAX_ENTRIES; slot++) {
            if (!used[slot] || candidateStamp[slot] == stamp || !isBroadPhase(slot)
                    || suppressed(slot)
                    || !intersects(worldXs[slot], worldYs[slot], worldWidths[slot],
                    worldHeights[slot], nearLeft, nearTop, nearRight, nearBottom)) continue;
            candidateStamp[slot] = stamp;
            queryCandidateSlots[candidateCount++] = slot;
        }

        // The result cap must never let offscreen prefetch displace an entry which is already
        // visible. The first pass emits current-viewport coverage; the second fills spare slots
        // with near history so the renderer can move it in without another inference pass.
        long viewLeft = cameraX;
        long viewTop = cameraY;
        long viewRight = safeAdd(cameraX, viewportWidth);
        long viewBottom = safeAdd(cameraY, viewportHeight);
        Snapshot result = null;
        for (int visibilityPass = 0; visibilityPass < 2; visibilityPass++) {
            boolean wantVisible = visibilityPass == 0;
            for (int index = 0; index < candidateCount; index++) {
                int slot = queryCandidateSlots[index];
                boolean visible = intersects(worldXs[slot], worldYs[slot], worldWidths[slot],
                        worldHeights[slot], viewLeft, viewTop, viewRight, viewBottom);
                if (visible != wantVisible) continue;
                if (result == null) result = new Snapshot(MAX_QUERY_RESULTS, window);
                if (visibility[slot] == null) visibility[slot] = new Visibility();
                result.append(toScreenDetection(slot, cameraX, cameraY), visibility[slot]);
                touch(slot);
                if (result.size() >= MAX_QUERY_RESULTS) return result;
            }
        }
        // An empty neighborhood still covers the current window when entries exist farther away.
        return result == null ? new Snapshot(0, window) : result;
    }

    synchronized int clear() {
        int removed = size();
        clearEntries();
        sourceWidth = 0;
        sourceHeight = 0;
        viewportWidth = 0;
        viewportHeight = 0;
        activeDocumentEpoch = 0L;
        activeSurfaceKey = null;
        contextSet = false;
        metadataByteCount = 0;
        return removed;
    }

    synchronized int size() { return entryCount - withdrawnCount; }

    /** Conservative live metadata estimate; it never exceeds {@link #MAX_METADATA_BYTES}. */
    synchronized int metadataBytes() { return metadataByteCount; }

    static BBox screenToWorld(
            BBox screen,
            long cameraX,
            long cameraY,
            int sourceWidth,
            int sourceHeight,
            int viewportWidth,
            int viewportHeight) {
        if (screen == null) return null;
        double scaleX = Math.max(1, viewportWidth) / (double) Math.max(1, sourceWidth);
        double scaleY = Math.max(1, viewportHeight) / (double) Math.max(1, sourceHeight);
        return new BBox(
                saturatingInt(Math.round(screen.getX() * scaleX + cameraX)),
                saturatingInt(Math.round(screen.getY() * scaleY + cameraY)),
                Math.max(1, saturatingInt(Math.round(screen.getWidth() * scaleX))),
                Math.max(1, saturatingInt(Math.round(screen.getHeight() * scaleY))));
    }

    static BBox worldToScreen(
            BBox world,
            long cameraX,
            long cameraY,
            int sourceWidth,
            int sourceHeight,
            int viewportWidth,
            int viewportHeight) {
        if (world == null) return null;
        double scaleX = Math.max(1, sourceWidth) / (double) Math.max(1, viewportWidth);
        double scaleY = Math.max(1, sourceHeight) / (double) Math.max(1, viewportHeight);
        return new BBox(
                saturatingInt(Math.round(((double) world.getX() - cameraX) * scaleX)),
                saturatingInt(Math.round(((double) world.getY() - cameraY) * scaleY)),
                Math.max(1, saturatingInt(Math.round(world.getWidth() * scaleX))),
                Math.max(1, saturatingInt(Math.round(world.getHeight() * scaleY))));
    }

    private Detection toScreenDetection(int slot, long cameraX, long cameraY) {
        double scaleX = sourceWidth / (double) viewportWidth;
        double scaleY = sourceHeight / (double) viewportHeight;
        BBox screen = new BBox(
                saturatingInt(Math.round(((double) worldXs[slot] - cameraX) * scaleX)),
                saturatingInt(Math.round(((double) worldYs[slot] - cameraY) * scaleY)),
                Math.max(1, saturatingInt(Math.round(worldWidths[slot] * scaleX))),
                Math.max(1, saturatingInt(Math.round(worldHeights[slot] * scaleY))));
        return new Detection(
                classNames[slot], categories[slot], confidences[slot], screen,
                nsfw[slot], exposed[slot],
                Detection.ObservationSource.EXACT_GEOMETRY,
                Detection.GeometryQuality.EXACT, renderAnchors[slot])
                .withRenderSourceReference(renderSourceReferences[slot]);
    }

    // A worker can retire a cache entry while an earlier query waits for the UI.
    // The handoff reads only these flags, never the mutable cache or its lock.
    private static final class Visibility implements java.util.function.BooleanSupplier {
        volatile boolean revoked;
        @Override public boolean getAsBoolean() { return revoked; }
    }

    private void revoke(int slot) {
        Visibility current = visibility[slot];
        if (current != null) current.revoked = true;
        visibility[slot] = null;
    }

    private static final class Snapshot extends AbstractList<Detection> implements RevocableRegions {
        @Override public Window origin() { return window; }
        @Override public Visibility retirement(int index) { return guards[index]; }

        final Detection[] regions;
        final Visibility[] guards;
        int count;

        final Window window;

        Snapshot(int capacity, Window window) {
            this.window = window;
            regions = new Detection[capacity];
            guards = new Visibility[capacity];
        }

        private void append(Detection region, Visibility guard) {
            guards[count] = guard;
            regions[count++] = region;
        }

        @Override public int size() { return count; }
        @Override public Detection get(int index) {
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException();
            return regions[index];
        }
    }

    static List<Detection> withAdditions(List<Detection> base, List<Detection> additions) {
        if (additions.isEmpty()) return base;
        Snapshot result = new Snapshot(base.size() + additions.size(),
                base instanceof Snapshot source ? source.window : null);
        for (int i = 0; i < base.size(); i++) {
            result.append(base.get(i), base instanceof Snapshot snapshot ? snapshot.guards[i] : null);
        }
        // Temporary additions retain their independent display and expiry checks.
        for (Detection addition : additions) result.append(addition, null);
        return result;
    }

    static List<Detection> retainSnapshot(List<Detection> base) {
        return base instanceof Snapshot ? base : Collections.unmodifiableList(new ArrayList<>(base));
    }

    static List<Detection> forDisplay(List<Detection> prepared) {
        if (!(prepared instanceof Snapshot snapshot)) return prepared;
        Snapshot kept = null;
        for (int i = 0; i < snapshot.count; i++) {
            Visibility guard = snapshot.guards[i];
            if (guard != null && guard.revoked) {
                if (kept == null) {
                    kept = new Snapshot(snapshot.count - 1, snapshot.window);
                    for (int j = 0; j < i; j++) kept.append(snapshot.regions[j], snapshot.guards[j]);
                }
            } else if (kept != null) {
                kept.append(snapshot.regions[i], guard);
            }
        }
        return kept == null ? prepared : kept;
    }

    private boolean ensureGeometry(int requestedSourceWidth, int requestedSourceHeight,
            int requestedViewportWidth, int requestedViewportHeight) {
        int safeSourceWidth = Math.max(1, requestedSourceWidth);
        int safeSourceHeight = Math.max(1, requestedSourceHeight);
        int safeViewportWidth = Math.max(1, requestedViewportWidth);
        int safeViewportHeight = Math.max(1, requestedViewportHeight);
        if (viewportWidth == 0 || viewportHeight == 0) {
            setGeometry(safeSourceWidth, safeSourceHeight, safeViewportWidth, safeViewportHeight);
            return true;
        }
        if (sourceWidth == safeSourceWidth && sourceHeight == safeSourceHeight
                && viewportWidth == safeViewportWidth && viewportHeight == safeViewportHeight) {
            return true;
        }
        clearEntries();
        setGeometry(safeSourceWidth, safeSourceHeight, safeViewportWidth, safeViewportHeight);
        return false;
    }

    private boolean geometryMatches(int requestedSourceWidth, int requestedSourceHeight,
            int requestedViewportWidth, int requestedViewportHeight) {
        return sourceWidth == Math.max(1, requestedSourceWidth)
                && sourceHeight == Math.max(1, requestedSourceHeight)
                && viewportWidth == Math.max(1, requestedViewportWidth)
                && viewportHeight == Math.max(1, requestedViewportHeight);
    }

    private void setGeometry(int requestedSourceWidth, int requestedSourceHeight,
            int requestedViewportWidth, int requestedViewportHeight) {
        sourceWidth = Math.max(1, requestedSourceWidth);
        sourceHeight = Math.max(1, requestedSourceHeight);
        viewportWidth = Math.max(1, requestedViewportWidth);
        viewportHeight = Math.max(1, requestedViewportHeight);
    }

    private int activateContext(long documentEpoch, String surfaceKey) {
        int removed = 0;
        if (!contextSet) {
            contextSet = true;
        } else if (activeDocumentEpoch != documentEpoch
                || !activeSurfaceKey.equals(surfaceKey)) {
            removed = size();
            clearEntries();
        }
        activeDocumentEpoch = documentEpoch;
        if (activeSurfaceKey == null || !activeSurfaceKey.equals(surfaceKey)) {
            if (activeSurfaceKey != null) metadataByteCount -= estimateStringBytes(activeSurfaceKey);
            activeSurfaceKey = surfaceKey;
            metadataByteCount += estimateStringBytes(activeSurfaceKey);
        }
        return removed;
    }

    private int evictExpired(long nowUptimeMillis, long incomingSource) {
        int removed = 0;
        for (int slot = 0; slot < MAX_ENTRIES; slot++) {
            if (!used[slot]) continue;
            if (withdrawn(slot) && (incomingSource > lastEvidenceSourceUptime[slot]
                    || nowUptimeMillis - lastEvidenceSourceUptime[slot] > QualityBackfillCoordinator.DEFAULT_MAX_AGE_MS)) {
                removeEntry(slot);
                continue; // Already counted at withdrawal.
            }
            long lastSeen = lastSeenUptimeMillis[slot];
            long age = nowUptimeMillis >= lastSeen ? nowUptimeMillis - lastSeen : 0L;
            long ttl = isAnchoredText(categories[slot]) && sourceAnchors[slot] != null
                    ? ANCHORED_TEXT_TTL_MS : VISUAL_TTL_MS;
            if (age > ttl) {
                if (!withdrawn(slot)) removed++;
                removeEntry(slot);
            }
        }
        return removed;
    }

    private record DetailHit(Observation observation, float overlap) {}

    // Rank confirmed hits against the previous window before any sibling moves an entry.
    // Two boxes retained by the model can overlap more than the cache's reentry threshold.
    private List<Observation> orderDetailHits(List<Observation> batch, long cameraX, long cameraY) {
        if (batch.size() < 2 || entryCount == 0) return batch;
        int confirmed = 0;
        for (Observation hit : batch) {
            if (hit != null && hit.qualityConfirmed && ++confirmed == 2) break;
        }
        if (confirmed < 2) return batch;
        List<Observation> ordered = new ArrayList<>(batch.size());
        List<DetailHit> ranked = new ArrayList<>();
        for (Observation hit : batch) {
            if (hit == null || !hit.qualityConfirmed) {
                ordered.add(hit);
                continue;
            }
            float best = 0f;
            if (convertScreenToWorld(hit.screenBox, cameraX, cameraY, sourceWidth, sourceHeight,
                    viewportWidth, viewportHeight, convertedWorld)) {
                for (int slot = lruHead; slot >= 0; slot = lruNext[slot]) {
                    if (!sameFamily(categories[slot], hit.category)) continue;
                    best = Math.max(best, intersectionOverUnion(worldXs[slot], worldYs[slot],
                            worldWidths[slot], worldHeights[slot], convertedWorld[0], convertedWorld[1],
                            convertedWorld[2], convertedWorld[3]));
                    if (best == 1f) break;
                }
            }
            ranked.add(new DetailHit(hit, best));
        }
        ranked.sort((left, right) -> Float.compare(right.overlap, left.overlap));
        for (DetailHit hit : ranked) ordered.add(hit.observation);
        return ordered;
    }

    // Geometry can reconnect a retired track under a new ID. It cannot replace an owner
    // that still appears in this batch, even when the neighbor is processed first.
    private boolean reservedForOtherTrack(int slot, Observation incoming, List<Observation> batch,
            Evidence evidence, long cameraX, long cameraY, float overlap) {
        if (evidence.lane == Evidence.QUALITY) return detailClaims.get(slot);
        int owner = liveTrackIds[slot];
        if (incoming.liveTrackId < 0 || owner == incoming.liveTrackId || batch.size() < 2) return false;
        boolean detailFirst = evidence.isFast() && evidence.capture != null
                && lastCapture[slot] == evidence.capture && lastLane[slot] == Evidence.QUALITY
                && durableHit[slot];
        if (owner < 0 && !detailFirst) return false;
        for (Observation other : batch) {
            if (other == null || other.liveTrackId < 0 || other.liveTrackId == incoming.liveTrackId
                    || other.framesMissing != 0 || !sameFamily(categories[slot], other.category)) continue;
            if (other.liveTrackId == owner) return true;
            if (!detailFirst || !other.cacheable()) continue;
            // An unclaimed detail result belongs to the closest confirmed sibling in this
            // screenshot. Use the same rounded world coordinates as the main overlap search.
            if (!convertScreenToWorld(other.screenBox, cameraX, cameraY, sourceWidth, sourceHeight,
                    viewportWidth, viewportHeight, inspectedWorld)) continue;
            float score = intersectionOverUnion(worldXs[slot], worldYs[slot], worldWidths[slot],
                    worldHeights[slot], inspectedWorld[0], inspectedWorld[1], inspectedWorld[2], inspectedWorld[3]);
            if (score > overlap || score == overlap && other.liveTrackId < incoming.liveTrackId) return true;
        }
        return false;
    }

    private int findMatch(long documentEpoch, String surfaceKey, Observation observation,
            List<Observation> batch, Evidence evidence, long cameraX, long cameraY,
            String category, int worldX, int worldY, int worldWidth, int worldHeight) {
        /* Context is activated before this call; the arguments fence future API changes. */
        if (!contextSet || activeDocumentEpoch != documentEpoch
                || activeSurfaceKey == null || !activeSurfaceKey.equals(surfaceKey)) return -1;
        int stamp = nextCandidateGeneration();
        int best = -1;
        float bestIou = 0f;
        long minBucket = floorDiv(worldY, VERTICAL_BUCKET_SIZE);
        long maxBucket = floorDiv(safeAdd(worldY, worldHeight) - 1L, VERTICAL_BUCKET_SIZE);
        if (maxBucket - minBucket + 1L <= MAX_BUCKETS_PER_ENTRY) {
            for (long bucket = minBucket; bucket <= maxBucket; bucket++) {
                int bucketSlot = findBucketSlot(saturatingInt(bucket), false);
                if (bucketSlot < 0) continue;
                for (int node = bucketHeads[bucketSlot]; node >= 0; node = nodeNext[node]) {
                    int candidate = nodeEntrySlots[node];
                    if (candidateStamp[candidate] == stamp) continue;
                    candidateStamp[candidate] = stamp;
                    if (!used[candidate] || !sameFamily(categories[candidate], category)) continue;
                    if (observation.liveTrackId >= 0
                            && liveTrackIds[candidate] == observation.liveTrackId) {
                        touch(candidate);
                        return candidate;
                    }
                    float iou = intersectionOverUnion(worldXs[candidate], worldYs[candidate],
                            worldWidths[candidate], worldHeights[candidate],
                            worldX, worldY, worldWidth, worldHeight);
                    if (iou >= MATCH_IOU && iou > bestIou
                            && !reservedForOtherTrack(candidate, observation, batch, evidence, cameraX, cameraY, iou)) {
                        best = candidate;
                        bestIou = iou;
                    }
                }
            }
        } else {
            for (int candidate = 0; candidate < MAX_ENTRIES; candidate++) {
                if (!used[candidate] || !sameFamily(categories[candidate], category)) continue;
                if (observation.liveTrackId >= 0
                        && liveTrackIds[candidate] == observation.liveTrackId) {
                    touch(candidate);
                    return candidate;
                }
                float iou = intersectionOverUnion(worldXs[candidate], worldYs[candidate],
                        worldWidths[candidate], worldHeights[candidate],
                        worldX, worldY, worldWidth, worldHeight);
                if (iou >= MATCH_IOU && iou > bestIou
                        && !reservedForOtherTrack(candidate, observation, batch, evidence, cameraX, cameraY, iou)) {
                    best = candidate;
                    bestIou = iou;
                }
            }
        }
        /* A stable tracker identity remains authoritative across a large camera jump. */
        if (observation.liveTrackId >= 0) {
            for (int candidate = 0; candidate < MAX_ENTRIES; candidate++) {
                if (used[candidate] && sameFamily(categories[candidate], category)
                        && liveTrackIds[candidate] == observation.liveTrackId) {
                    touch(candidate);
                    return candidate;
                }
            }
        }
        /* Very tall cached boxes intentionally live outside normal buckets. */
        for (int candidate = 0; candidate < MAX_ENTRIES; candidate++) {
            if (!used[candidate] || candidateStamp[candidate] == stamp || !isBroadPhase(candidate)
                    || !sameFamily(categories[candidate], category)) continue;
            candidateStamp[candidate] = stamp;
            if (observation.liveTrackId >= 0
                    && liveTrackIds[candidate] == observation.liveTrackId) {
                touch(candidate);
                return candidate;
            }
            float iou = intersectionOverUnion(worldXs[candidate], worldYs[candidate],
                    worldWidths[candidate], worldHeights[candidate],
                    worldX, worldY, worldWidth, worldHeight);
            if (iou >= MATCH_IOU && iou > bestIou
                    && !reservedForOtherTrack(candidate, observation, batch, evidence, cameraX, cameraY, iou)) {
                best = candidate;
                bestIou = iou;
            }
        }
        if (best >= 0 && evidence.isFast() && observation.liveTrackId >= 0 && observation.cacheable()
                && batch.size() > 1 && entryCount > 1 && !isAnchoredText(category)) {
            best = reserveSoleReturn(best, observation, batch, evidence.sourceUptime, cameraX, cameraY, convertedWorld);
        }
        if (best >= 0) touch(best);
        return best;
    }

    // After both tracks have left the viewport, neither returning ID owns its old slot.
    // If one hit can use either anchor but its neighbor can use only the shared one,
    // take the alternative before either geometry changes. Never widen the overlap gate.
    private int reserveSoleReturn(int shared, Observation incoming, List<Observation> batch,
            long sourceTime, long cameraX, long cameraY, int[] incomingWorld) {
        if (suppressed(shared) || liveTrackIds[shared] < 0 || lastEvidenceSourceUptime[shared] >= sourceTime) {
            return shared;
        }
        Observation neighbor = null;
        for (Observation other : batch) {
            if (other == null || other == incoming || other.framesMissing != 0
                    || !sameFamily(incoming.category, other.category)) continue;
            // Do not infer a pairing for a larger group or a provisional observation.
            if (neighbor != null || other.liveTrackId < 0 || other.liveTrackId == incoming.liveTrackId
                    || !other.cacheable() || safeMetadataString(other.className) == null) return shared;
            neighbor = other;
        }
        if (neighbor == null || !convertScreenToWorld(neighbor.screenBox, cameraX, cameraY,
                sourceWidth, sourceHeight, viewportWidth, viewportHeight, inspectedWorld)
                || overlapWith(shared, inspectedWorld) < MATCH_IOU) return shared;

        int alternate = -1;
        for (int slot = lruHead; slot >= 0; slot = lruNext[slot]) {
            if (slot == shared || !sameFamily(categories[slot], incoming.category)) continue;
            // A live owner, another option for the neighbor, or a contested alternative
            // leaves the normal identity and geometry rules in charge.
            if (liveTrackIds[slot] == neighbor.liveTrackId || overlapWith(slot, inspectedWorld) >= MATCH_IOU) {
                return shared;
            }
            if (overlapWith(slot, incomingWorld) < MATCH_IOU) continue;
            if (alternate >= 0 || liveTrackIds[slot] < 0 || suppressed(slot)
                    || lastEvidenceSourceUptime[slot] >= sourceTime) return shared;
            alternate = slot;
        }
        return alternate < 0 ? shared : alternate;
    }

    private float overlapWith(int slot, int[] world) {
        return intersectionOverUnion(worldXs[slot], worldYs[slot], worldWidths[slot], worldHeights[slot],
                world[0], world[1], world[2], world[3]);
    }

    private void insertEntry(int slot, long entryId, String renderAnchor,
            Observation observation, String className, String category, String sourceAnchor,
            int worldX, int worldY, int worldWidth, int worldHeight,
            long nowUptimeMillis, int bytes) {
        used[slot] = true;
        dormantUntilDeparture.set(slot, observation.deferUntilDeparture);
        inViewContradictions[slot] = 0;
        entryCount++;
        liveTrackIds[slot] = observation.liveTrackId;
        confidences[slot] = Float.isNaN(observation.confidence)
                ? 0f : observation.confidence;
        classNames[slot] = className;
        categories[slot] = category;
        sourceAnchors[slot] = sourceAnchor;
        renderAnchors[slot] = renderAnchor;
        entryMetadataBytes[slot] = bytes;
        metadataByteCount += bytes;
        updateEntryValues(slot, observation, worldX, worldY, worldWidth, worldHeight,
                nowUptimeMillis);
        lruPrevious[slot] = lruTail;
        lruNext[slot] = -1;
        if (lruTail >= 0) lruNext[lruTail] = slot;
        else lruHead = slot;
        lruTail = slot;
        addToIndex(slot);
    }

    private void updateEntry(int slot, Observation observation, String className, String category,
            String sourceAnchor, int worldX, int worldY, int worldWidth, int worldHeight,
            long nowUptimeMillis, int bytes) {
        metadataByteCount += bytes - entryMetadataBytes[slot];
        entryMetadataBytes[slot] = bytes;
        classNames[slot] = className;
        categories[slot] = category;
        sourceAnchors[slot] = sourceAnchor;
        removeFromIndex(slot);
        if (observation.liveTrackId >= 0 || liveTrackIds[slot] < 0) {
            liveTrackIds[slot] = observation.liveTrackId;
        }
        if (!observation.deferUntilDeparture) dormantUntilDeparture.clear(slot);
        qualityConfirmedEntries[slot] |= observation.qualityConfirmed;
        updateEntryValues(slot, observation, worldX, worldY, worldWidth, worldHeight,
                nowUptimeMillis);
        inViewContradictions[slot] = 0;
        touch(slot);
        addToIndex(slot);
    }

    private void updateEntryValues(int slot, Observation observation,
            int worldX, int worldY, int worldWidth, int worldHeight,
            long nowUptimeMillis) {
        if (!Float.isNaN(observation.confidence)) {
            confidences[slot] = Math.max(confidences[slot], observation.confidence);
        }
        worldXs[slot] = worldX;
        worldYs[slot] = worldY;
        worldWidths[slot] = worldWidth;
        worldHeights[slot] = worldHeight;
        renderSourceReferences[slot] = observation.renderSourceReference;
        nsfw[slot] = observation.nsfw;
        exposed[slot] = observation.exposed;
        lastSeenUptimeMillis[slot] = nowUptimeMillis;
    }

    private int ensureInsertRoom(int candidateBytes) {
        if (candidateBytes > MAX_METADATA_BYTES) return -1;
        int removed = 0;
        while (entryCount >= MAX_ENTRIES
                || (long) metadataByteCount + candidateBytes > MAX_METADATA_BYTES) {
            int victim = lruHead;
            if (victim < 0) return -1;
            if (!withdrawn(victim)) removed++;
            removeEntry(victim);
        }
        return removed;
    }

    private int ensureAdditionalMetadataRoom(int additionalBytes, int protectedSlot) {
        if (additionalBytes <= 0) return 0;
        int removed = 0;
        while ((long) metadataByteCount + additionalBytes > MAX_METADATA_BYTES) {
            int victim = lruHead;
            if (victim == protectedSlot) victim = lruNext[victim];
            if (victim < 0) return -1;
            if (!withdrawn(victim)) removed++;
            removeEntry(victim);
        }
        return removed;
    }

    private int findUnusedSlot() {
        for (int slot = 0; slot < MAX_ENTRIES; slot++) if (!used[slot]) return slot;
        return -1;
    }

    private void removeEntry(int slot) {
        if (!used[slot]) return;
        removeFromIndex(slot);
        if (withdrawn(slot)) withdrawnCount--;
        revoke(slot);
        lastCapture[slot] = null;
        pendingScale[slot] = null;
        detailInput[slot] = 0;
        int previous = lruPrevious[slot];
        int next = lruNext[slot];
        if (previous >= 0) lruNext[previous] = next;
        else lruHead = next;
        if (next >= 0) lruPrevious[next] = previous;
        else lruTail = previous;
        metadataByteCount -= entryMetadataBytes[slot];
        entryMetadataBytes[slot] = 0;
        classNames[slot] = null;
        categories[slot] = null;
        sourceAnchors[slot] = null;
        renderAnchors[slot] = null;
        renderSourceReferences[slot] = RenderSourceReference.UNKNOWN;
        liveTrackIds[slot] = -1;
        confidences[slot] = 0f;
        dormantUntilDeparture.clear(slot);
        inViewContradictions[slot] = 0;
        used[slot] = false;
        entryCount--;
    }

    private int clearEntries() {
        // Old handoffs can finish after a reset, even with identical surface and dimensions.
        context = new Object();
        displayed = null;
        int removed = size();
        for (int slot = 0; slot < MAX_ENTRIES; slot++) {
            revoke(slot);
            classNames[slot] = null;
            categories[slot] = null;
            sourceAnchors[slot] = null;
            renderAnchors[slot] = null;
            renderSourceReferences[slot] = RenderSourceReference.UNKNOWN;
            liveTrackIds[slot] = -1;
            confidences[slot] = 0f;
            inViewContradictions[slot] = 0;
            used[slot] = false;
            entryMetadataBytes[slot] = 0;
        }
        dormantUntilDeparture.clear();
        Arrays.fill(lastCapture, null);
        Arrays.fill(pendingScale, null);
        Arrays.fill(detailInput, 0);
        withdrawnCount = 0;
        entryCount = 0;
        lruHead = -1;
        lruTail = -1;
        Arrays.fill(bucketState, (byte) 0);
        Arrays.fill(bucketHeads, -1);
        Arrays.fill(entryIndexHead, -1);
        resetNodePool();
        metadataByteCount = contextSet && activeSurfaceKey != null
                ? estimateStringBytes(activeSurfaceKey) : 0;
        return removed;
    }

    private void touch(int slot) {
        if (!used[slot] || lruTail == slot) return;
        int previous = lruPrevious[slot];
        int next = lruNext[slot];
        if (previous >= 0) lruNext[previous] = next;
        else lruHead = next;
        if (next >= 0) lruPrevious[next] = previous;
        lruPrevious[slot] = lruTail;
        lruNext[slot] = -1;
        if (lruTail >= 0) lruNext[lruTail] = slot;
        lruTail = slot;
    }

    private void addToIndex(int slot) {
        entryIndexHead[slot] = -1;
        long firstBucket = floorDiv(worldYs[slot], VERTICAL_BUCKET_SIZE);
        long lastBucket = floorDiv(safeAdd(worldYs[slot], worldHeights[slot]) - 1L,
                VERTICAL_BUCKET_SIZE);
        long span = lastBucket - firstBucket + 1L;
        if (span <= 0L || span > MAX_BUCKETS_PER_ENTRY || span > INDEX_NODE_CAPACITY
                || span > freeNodeCount) return;
        for (long bucket = firstBucket; bucket <= lastBucket; bucket++) {
            int bucketSlot = findBucketSlot(saturatingInt(bucket), true);
            if (bucketSlot < 0) {
                removeIndexNodes(slot);
                return;
            }
            int node = allocateNode();
            if (node < 0) {
                removeIndexNodes(slot);
                return;
            }
            nodeEntrySlots[node] = slot;
            nodeBucketSlots[node] = bucketSlot;
            nodeEntryNext[node] = entryIndexHead[slot];
            nodeNext[node] = bucketHeads[bucketSlot];
            if (bucketHeads[bucketSlot] >= 0) {
                /* The bucket chain uses nodeNext only; predecessor is found on removal. */
            }
            bucketHeads[bucketSlot] = node;
            entryIndexHead[slot] = node;
        }
    }

    private void removeFromIndex(int slot) {
        removeIndexNodes(slot);
    }

    private void removeIndexNodes(int slot) {
        int node = entryIndexHead[slot];
        while (node >= 0) {
            int nextEntryNode = nodeEntryNext[node];
            int bucketSlot = nodeBucketSlots[node];
            int bucketPrevious = findBucketNodePrevious(bucketSlot, node);
            int bucketNext = nodeNext[node];
            if (bucketPrevious >= 0) nodeNext[bucketPrevious] = bucketNext;
            else if (bucketHeads[bucketSlot] == node) bucketHeads[bucketSlot] = bucketNext;
            if (bucketHeads[bucketSlot] < 0 && bucketState[bucketSlot] == 1) {
                bucketState[bucketSlot] = 2; // tombstone keeps open-addressing probes correct
            }
            releaseNode(node);
            node = nextEntryNode;
        }
        entryIndexHead[slot] = -1;
    }

    private int findBucketNodePrevious(int bucketSlot, int targetNode) {
        int previous = -1;
        for (int node = bucketHeads[bucketSlot]; node >= 0; node = nodeNext[node]) {
            if (node == targetNode) return previous;
            previous = node;
        }
        return -1;
    }

    private boolean isBroadPhase(int slot) {
        long firstBucket = floorDiv(worldYs[slot], VERTICAL_BUCKET_SIZE);
        long lastBucket = floorDiv(safeAdd(worldYs[slot], worldHeights[slot]) - 1L,
                VERTICAL_BUCKET_SIZE);
        return lastBucket - firstBucket + 1L > MAX_BUCKETS_PER_ENTRY
                || entryIndexHead[slot] < 0;
    }

    private int allocateNode() {
        if (freeNodeCount == 0) return -1;
        return freeNodes[--freeNodeCount];
    }

    private void releaseNode(int node) {
        freeNodes[freeNodeCount++] = node;
    }

    private void resetNodePool() {
        freeNodeCount = INDEX_NODE_CAPACITY;
        for (int node = 0; node < INDEX_NODE_CAPACITY; node++) freeNodes[node] = node;
    }

    private int findBucketSlot(int key, boolean create) {
        int index = mixBucketKey(key) & (BUCKET_TABLE_CAPACITY - 1);
        int firstTombstone = -1;
        for (int probe = 0; probe < BUCKET_TABLE_CAPACITY; probe++) {
            byte state = bucketState[index];
            if (state == 0) {
                if (!create) return -1;
                int target = firstTombstone >= 0 ? firstTombstone : index;
                bucketState[target] = 1;
                bucketKeys[target] = key;
                bucketHeads[target] = -1;
                return target;
            }
            if (state == 1 && bucketKeys[index] == key) return index;
            if (state == 2 && firstTombstone < 0) firstTombstone = index;
            index = (index + 1) & (BUCKET_TABLE_CAPACITY - 1);
        }
        if (create && firstTombstone >= 0) {
            bucketState[firstTombstone] = 1;
            bucketKeys[firstTombstone] = key;
            bucketHeads[firstTombstone] = -1;
            return firstTombstone;
        }
        return -1;
    }

    private static int mixBucketKey(int key) {
        int value = key * 0x9E3779B9;
        value ^= value >>> 16;
        return value;
    }

    private int nextSceneStamp() {
        if (++sceneStamp == 0) {
            Arrays.fill(observedSceneStamp, 0);
            sceneStamp = 1;
        }
        return sceneStamp;
    }

    private int nextCandidateGeneration() {
        if (++candidateGeneration == 0) {
            Arrays.fill(candidateStamp, 0);
            candidateGeneration = 1;
        }
        return candidateGeneration;
    }

    private long takeEntryId() {
        long id = nextEntryId++;
        if (id <= 0L) {
            nextEntryId = 2L;
            id = 1L;
        }
        return id;
    }

    private static boolean isAnchoredText(String category) {
        return category != null && ("text_smut".equals(category)
                || category.startsWith("text_"));
    }

    private static boolean sameFamily(String first, String second) {
        if (first == null || second == null) return false;
        return first.equals(second)
                || first.startsWith("face_") && second.startsWith("face_");
    }

    // A short reversal may cross a mask edge without leaving the prefetched window.
    // Checking for departure is read-only. Only the cache query admits the returned masks.
    private int nextDeparted(int from, long cameraX, long cameraY) {
        long right = safeAdd(cameraX, viewportWidth);
        long bottom = safeAdd(cameraY, viewportHeight);
        for (int slot = dormantUntilDeparture.nextSetBit(from); slot >= 0;
                slot = dormantUntilDeparture.nextSetBit(slot + 1)) {
            if (!intersects(worldXs[slot], worldYs[slot], worldWidths[slot], worldHeights[slot],
                    cameraX, cameraY, right, bottom)) return slot;
        }
        return -1;
    }

    private boolean suppressed(int slot) {
        return withdrawn(slot) || dormantUntilDeparture.get(slot);
    }

    private static boolean intersects(int x, int y, int width, int height,
            long left, long top, long right, long bottom) {
        long entryRight = safeAdd(x, width);
        long entryBottom = safeAdd(y, height);
        return entryRight > left && x < right && entryBottom > top && y < bottom;
    }

    private static float intersectionOverUnion(
            int firstX, int firstY, int firstWidth, int firstHeight,
            int secondX, int secondY, int secondWidth, int secondHeight) {
        long left = Math.max((long) firstX, secondX);
        long top = Math.max((long) firstY, secondY);
        long right = Math.min(safeAdd(firstX, firstWidth), safeAdd(secondX, secondWidth));
        long bottom = Math.min(safeAdd(firstY, firstHeight), safeAdd(secondY, secondHeight));
        if (right <= left || bottom <= top) return 0f;
        long intersection = (right - left) * (bottom - top);
        long firstArea = (long) firstWidth * firstHeight;
        long secondArea = (long) secondWidth * secondHeight;
        long union = firstArea + secondArea - intersection;
        return union > 0L ? (float) intersection / union : 0f;
    }

    private static boolean convertScreenToWorld(BBox screen,
            long cameraX, long cameraY,
            int sourceWidth, int sourceHeight,
            int viewportWidth, int viewportHeight,
            int[] output) {
        if (screen == null || screen.getArea() <= 0L || output == null || output.length < 4) return false;
        double scaleX = Math.max(1, viewportWidth) / (double) Math.max(1, sourceWidth);
        double scaleY = Math.max(1, viewportHeight) / (double) Math.max(1, sourceHeight);
        output[0] = saturatingInt(Math.round(screen.getX() * scaleX + cameraX));
        output[1] = saturatingInt(Math.round(screen.getY() * scaleY + cameraY));
        output[2] = Math.max(1, saturatingInt(Math.round(screen.getWidth() * scaleX)));
        output[3] = Math.max(1, saturatingInt(Math.round(screen.getHeight() * scaleY)));
        return output[2] > 0 && output[3] > 0;
    }

    private static int estimateEntryBytes(String className, String category,
            String sourceAnchor, String renderAnchor,
            RenderSourceReference renderSourceReference) {
        long bytes = ENTRY_FIXED_METADATA_BYTES
                + estimateStringBytes(className)
                + estimateStringBytes(category)
                + estimateStringBytes(sourceAnchor)
                + estimateStringBytes(renderAnchor)
                + estimateRenderSourceReferenceBytes(renderSourceReference);
        return bytes >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) bytes;
    }

    private static int estimateRenderSourceReferenceBytes(RenderSourceReference reference) {
        return reference != null && reference.isKnown()
                ? RENDER_SOURCE_REFERENCE_METADATA_BYTES : 0;
    }

    private static int estimateStringBytes(String value) {
        if (value == null) return 0;
        long bytes = STRING_OBJECT_BYTES + (long) value.length() * STRING_CHAR_BYTES;
        return bytes >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) bytes;
    }

    private static String safeMetadataString(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_METADATA_STRING_CHARS) return null;
        return value;
    }

    private static String safeAnchor(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_METADATA_STRING_CHARS) return null;
        return value;
    }

    private static String safeSurface(String value) {
        if (value == null) return "";
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) <= ' ') start++;
        while (end > start && value.charAt(end - 1) <= ' ') end--;
        if (start == end || end - start > MAX_SURFACE_KEY_CHARS) return "";
        return start == 0 && end == value.length() ? value : value.substring(start, end);
    }

    private static long floorDiv(long value, long divisor) {
        return Math.floorDiv(value, divisor);
    }

    private static long safeAdd(long first, long second) {
        if (second > 0L && first > Long.MAX_VALUE - second) return Long.MAX_VALUE;
        if (second < 0L && first < Long.MIN_VALUE - second) return Long.MIN_VALUE;
        return first + second;
    }

    private static long safeSubtract(long first, long second) {
        if (second > 0L && first < Long.MIN_VALUE + second) return Long.MIN_VALUE;
        if (second < 0L && first > Long.MAX_VALUE + second) return Long.MAX_VALUE;
        return first - second;
    }

    private static int saturatingInt(long value) {
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, value));
    }

    static final class Observation {
        final int liveTrackId;
        final String className;
        final String category;
        final float confidence;
        final BBox screenBox;
        final boolean nsfw;
        final boolean exposed;
        final int framesTracked;
        final int framesMissing;
        final boolean qualityConfirmed;
        final String anchorKey;
        final boolean deferUntilDeparture;
        final RenderSourceReference renderSourceReference;

        Observation(
                int liveTrackId,
                String className,
                String category,
                float confidence,
                BBox screenBox,
                boolean nsfw,
                boolean exposed,
                int framesTracked,
                int framesMissing,
                boolean qualityConfirmed) {
            this(liveTrackId, className, category, confidence, screenBox, nsfw, exposed,
                    framesTracked, framesMissing, qualityConfirmed, null, false,
                    RenderSourceReference.UNKNOWN);
        }

        Observation(
                int liveTrackId,
                String className,
                String category,
                float confidence,
                BBox screenBox,
                boolean nsfw,
                boolean exposed,
                int framesTracked,
                int framesMissing,
                boolean qualityConfirmed,
                String anchorKey) {
            this(liveTrackId, className, category, confidence, screenBox, nsfw, exposed,
                    framesTracked, framesMissing, qualityConfirmed, anchorKey, false,
                    RenderSourceReference.UNKNOWN);
        }

        Observation(
                int liveTrackId,
                String className,
                String category,
                float confidence,
                BBox screenBox,
                boolean nsfw,
                boolean exposed,
                int framesTracked,
                int framesMissing,
                boolean qualityConfirmed,
                String anchorKey,
                boolean deferUntilDeparture) {
            this(liveTrackId, className, category, confidence, screenBox, nsfw, exposed,
                    framesTracked, framesMissing, qualityConfirmed, anchorKey,
                    deferUntilDeparture, RenderSourceReference.UNKNOWN);
        }

        Observation(
                int liveTrackId,
                String className,
                String category,
                float confidence,
                BBox screenBox,
                boolean nsfw,
                boolean exposed,
                int framesTracked,
                int framesMissing,
                boolean qualityConfirmed,
                String anchorKey,
                boolean deferUntilDeparture,
                RenderSourceReference renderSourceReference) {
            this.liveTrackId = liveTrackId;
            this.className = className;
            this.category = category;
            this.confidence = confidence;
            this.screenBox = screenBox;
            this.nsfw = nsfw;
            this.exposed = exposed;
            this.framesTracked = framesTracked;
            this.framesMissing = framesMissing;
            this.qualityConfirmed = qualityConfirmed;
            this.anchorKey = anchorKey;
            this.deferUntilDeparture = deferUntilDeparture;
            this.renderSourceReference = renderSourceReference == null
                    ? RenderSourceReference.UNKNOWN : renderSourceReference;
        }

        boolean cacheable() {
            return screenBox != null && screenBox.getArea() > 0L
                    && category != null
                    && framesMissing == 0
                    && (framesTracked >= 2 || qualityConfirmed)
                    && (!isAnchoredText(category) || anchorKey != null);
        }

    }

    static final class Update {
        static final Update EMPTY = new Update(0, 0, 0, false);
        final int inserted;
        final int updated;
        final int evicted;
        final boolean viewportReset;

        Update(int inserted, int updated, int evicted, boolean viewportReset) {
            this.inserted = inserted;
            this.updated = updated;
            this.evicted = evicted;
            this.viewportReset = viewportReset;
        }
    }
}
