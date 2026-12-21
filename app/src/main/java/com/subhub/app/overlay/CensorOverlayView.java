package com.subhub.app.overlay;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.os.Build;
import android.graphics.RenderNode;
import android.view.Choreographer;
import android.view.View;

import com.subhub.app.R;
import com.subhub.app.capture.CustomImagePool;
import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;
import com.subhub.app.detection.TrackedObject;
import com.subhub.app.detection.RenderSourceReference;
import com.subhub.app.penance.CensorTapTracker;
import com.subhub.app.settings.CensorAppearance;
import com.subhub.app.settings.LockpadArtwork;

import java.util.function.BooleanSupplier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Full-screen, touch-through renderer for every recovered censor style and reverse mode. */
final class CensorOverlayView extends View {
    private static final String MOTION_TAG = "CensorMotion";
    private static final long MOTION_TRACE_INTERVAL_MS = 32L;
    private static final long CONSOLIDATION_TRACE_INTERVAL_MS = 250L;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint diagnosticsFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint diagnosticsText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint nearestPaint = new Paint();
    private final Paint filteredPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint cyanShiftPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint redShiftPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint tapeRedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tapeYellowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint clear = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF drawRect = new RectF();
    private final Rect sourceRect = new Rect();
    private final Rect scratchRect = new Rect();
    private final Rect effectSourceRect = new Rect();
    private final Rect bandSourceRect = new Rect();
    private final RectF effectRect = new RectF();
    private final RectF bandRect = new RectF();
    private final Matrix borderShaderMatrix = new Matrix();
    private final CustomImagePool customImages;
    private CustomImagePool.Drawing artworkDraw;
    private final LegacyRenderDependencies dependencies;
    private final android.os.Handler renderCallbacks = new android.os.Handler(android.os.Looper.getMainLooper());
    private final LockpadArtwork lockpad = new LockpadArtwork();
    private final Map<Integer, SolidRenderLayer> solidRenderLayers = new HashMap<>();
    private final List<LabelPlacement> labelPlacements = new ArrayList<>();
    private final CensorTapTracker tapTracker;
    private final List<BBox> displayedTapRegions = new ArrayList<>();
    private long displayedTapScope;
    private final int[] tapScreenLocation = new int[2];
    private final Rect tapVisibleRect = new Rect();
    private long visualTapScope;
    private long textTapScope;
    private boolean tapSourceLabOwned;
    private long tapSourceScope = Long.MIN_VALUE;
    private boolean visualTapSourceLabOwned;
    private boolean textTapSourceLabOwned;
    private final Runnable refreshDisplayedTapGeometry = this::refreshDisplayedTapGeometry;
    // Main-thread only. Every draw publishes its own hit map. During motion only the
    // deadline moves, so native callback tracking retains a single pending refresh.
    private long tapRefreshDue;

    private void renewTapRefresh(long drawnAt) {
        boolean pending = tapRefreshDue != 0;
        tapRefreshDue = drawnAt + CensorTapTracker.DISPLAY_REFRESH_MILLIS;
        if (!pending) postTapRefresh(CensorTapTracker.DISPLAY_REFRESH_MILLIS);
    }

    private void postTapRefresh(long delay) {
        if (!postRenderDelayed(refreshDisplayedTapGeometry, delay)) tapRefreshDue = 0;
    }

    private void cancelTapRefresh() {
        if (tapRefreshDue == 0) return;
        tapRefreshDue = 0;
        removeRenderCallback(refreshDisplayedTapGeometry);
    }

    private void refreshDisplayedTapGeometry() {
        if (tapRefreshDue == 0) return;
        long remaining = tapRefreshDue - SystemClock.uptimeMillis();
        if (remaining > 0) {
            postTapRefresh(remaining);
            return;
        }
        tapRefreshDue = 0;
        if (isAttachedToWindow() && isShown() && getWindowVisibility() == VISIBLE) invalidate();
        else tapTracker.clearDisplayed(this);
    }

    private List<RenderTrackSnapshot> liveTracks = new ArrayList<>();
    private record OriginShift(long x, long y) {}
    private final Map<RenderSourceReference, OriginShift> originShifts = new java.util.IdentityHashMap<>();
    private List<BooleanSupplier> retirements = Collections.emptyList();
    private List<RenderTrackSnapshot> cachedTracks = new ArrayList<>();
    private List<RenderTrackSnapshot> tracks = new ArrayList<>();
    private List<RenderTrackSnapshot> textTracks = new ArrayList<>();
    private CensorAppearance appearance = CensorAppearance.defaults();
    private int captureWidth = 1;
    private int captureHeight = 1;
    private int textCaptureWidth = 1;
    private int textCaptureHeight = 1;
    private long nativeAttachSequence, nativeDetachedSequence;
    private int nativeAttachDepth, nativeDetachDepth;
    private boolean nativeAttachAfterSeal, nativeHardwareDrawSeen;
    private volatile String lastDrawPath = "none";
    private Bitmap frame;
    private Runnable frameRelease;
    private Bitmap effectScratch;
    private Canvas effectCanvas;
    private Bitmap noiseBitmap;
    private int[] noisePixels;
    private long noiseTick = Long.MIN_VALUE;
    private long lastConsolidationTraceUptime;
    private int lastConsolidationInput = -1;
    private int lastConsolidationOutput = -1;
    private String diagnostics = "";
    private float contentOffsetX;
    private float contentOffsetY;
    private float renderContentOffsetX;
    private float renderContentOffsetY;
    private float renderViewportLeadX;
    private float renderViewportLeadY;
    private final ViewportMotion viewportMotion = new ViewportMotion();
    private final ScrollMotionDiagnostics scrollMotionDiagnostics = new ScrollMotionDiagnostics();
    private final ContinuousTrackSteering visualSteering = new ContinuousTrackSteering();
    private final ContinuousTrackSteering textSteering = new ContinuousTrackSteering();
    private final StableVisualLayout visualLayout = new StableVisualLayout();
    private final PersonCoveragePresentation personCoverage = new PersonCoveragePresentation();
    private Set<Integer> suppressedPersonDecorations = Collections.emptySet();
    private final Runnable expirePersonCoverage = () -> {
        long now = SystemClock.uptimeMillis();
        schedulePersonCoverageExpiry(now);
        postInvalidateOnAnimation();
    };
    private float sourceFrameOffsetX;
    private float sourceFrameOffsetY;
    private RenderSourceReference bitmapReference = RenderSourceReference.UNKNOWN;
    private RenderSourceReference.Origin measuredOrigin;
    private RenderSourceReference currentRenderReference = RenderSourceReference.UNKNOWN;
    private RenderSourceReference activeEffectReference = RenderSourceReference.UNKNOWN;
    private float activeEffectOffsetX, activeEffectOffsetY;
    private final Map<Integer, RenderSourceReference> visualReferences = new HashMap<>();
    private final Map<Integer, RenderSourceReference> textReferences = new HashMap<>();
    private float textContentOffsetX;
    private float textContentOffsetY;
    private boolean worldSpaceTracks;
    private boolean worldSpaceText;
    private long motionSequence;
    private long motionInputUptime;
    private long lastMotionTraceInputUptime;
    private boolean motionDrawPending;
    private boolean motionAnimationWasActive;
    private long borderAnimationTimeOverride = -1L;
    private long renderTimeOverride = -1L;
    private long presentationFrameTimeMillis = -1L;
    private long lastPresentationFrameTimeMillis = -1L;
    private long renderTickMillis;
    private long tracksPublishedAtMillis;
    private long activeRenderTimeMillis;
    private long lastSceneSampleMillis = -1L;
    private float maxExtrapolationMs = 180f;
    private boolean frameCallbackPosted;
    private long frameCallbackGeneration;
    private float activePredictionX;
    private float activePredictionY;
    private final Choreographer.FrameCallback frameCallback = frameTimeNanos -> {
        frameCallbackPosted = false;
        onAnimationFrame(frameTimeNanos / 1_000_000L);
    };

    CensorOverlayView(Context context) { this(context, LegacyRenderDependencies.device(context)); }

    CensorOverlayView(Context context, LegacyRenderDependencies dependencies) {
        super(context);
        this.dependencies = java.util.Objects.requireNonNull(dependencies);
        customImages = dependencies.images;
        tapTracker = dependencies.taps;
        nearestPaint.setFilterBitmap(false);
        cyanShiftPaint.setAlpha(220);
        cyanShiftPaint.setColorFilter(new PorterDuffColorFilter(
                Color.rgb(0, 180, 255), PorterDuff.Mode.SRC_ATOP));
        redShiftPaint.setAlpha(220);
        redShiftPaint.setColorFilter(new PorterDuffColorFilter(
                Color.rgb(255, 0, 80), PorterDuff.Mode.SRC_ATOP));
        tapeRedPaint.setColor(Color.rgb(229, 57, 53));
        tapeRedPaint.setStrokeCap(Paint.Cap.SQUARE);
        tapeYellowPaint.setColor(Color.rgb(243, 211, 59));
        tapeYellowPaint.setStrokeCap(Paint.Cap.SQUARE);
        clear.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(dp(2));
        label.setColor(context.getColor(R.color.text_primary));
        label.setTextAlign(Paint.Align.CENTER);
        label.setTextSize(dp(11));
        label.setFakeBoldText(true);
        label.setShadowLayer(dp(2), 0, dp(1), Color.BLACK);
        diagnosticsFill.setColor(Color.rgb(13, 13, 20));
        diagnosticsFill.setAlpha(225);
        diagnosticsText.setColor(context.getColor(R.color.text_primary));
        diagnosticsText.setTextSize(dp(10));
        diagnosticsText.setFakeBoldText(true);
    }

    void setTracks(
            List<TrackedObject> value,
            int sourceWidth,
            int sourceHeight,
            Bitmap latestFrame) {
        setTracks(value, sourceWidth, sourceHeight, latestFrame, 0, 0);
    }

    void setTracks(
            List<TrackedObject> value,
            int sourceWidth,
            int sourceHeight,
            Bitmap latestFrame,
            int motionX,
            int motionY) {
        setTracks(value, sourceWidth, sourceHeight, latestFrame,
                motionX, motionY, 0, 0, null);
    }

    /**
     * Publishes tracks already projected to the live viewport while retaining a source frame
     * captured at an earlier scroll position for blur, pixelate, and glitch effects.
     */
    void setTracks(
            List<TrackedObject> value,
            int sourceWidth,
            int sourceHeight,
            Bitmap latestFrame,
            int motionX,
            int motionY,
            int sourceMotionX,
            int sourceMotionY) {
        setTracks(value, sourceWidth, sourceHeight, latestFrame, motionX, motionY,
                sourceMotionX, sourceMotionY, null);
    }

    /** Updates settled coverage geometry without discarding the retained effect source frame. */
    void setTracksPreservingFrame(
            List<TrackedObject> value,
            int sourceWidth,
            int sourceHeight,
            int motionX,
            int motionY) {
        setTracks(value, sourceWidth, sourceHeight, frame,
                motionX, motionY, Math.round(sourceFrameOffsetX),
                Math.round(sourceFrameOffsetY), frameRelease);
    }

    void setTracks(
            List<TrackedObject> value,
            int sourceWidth,
            int sourceHeight,
            Bitmap latestFrame,
            int motionX,
            int motionY,
            int sourceMotionX,
            int sourceMotionY,
            Runnable latestFrameRelease) {
        noteVisualTapSource();
        if (worldSpaceTracks) {
            visualSteering.clear();
            visualLayout.clear();
        }
        worldSpaceTracks = false;
        originShifts.clear();
        advancePersonFrame();
        List<RenderTrackSnapshot> snapshots = new ArrayList<>(value.size());
        for (TrackedObject track : value) snapshots.add(RenderTrackSnapshot.from(track));
        tracksPublishedAtMillis = SystemClock.uptimeMillis();
        ViewportMotion.Position displayedViewport = viewportMotion.position(tracksPublishedAtMillis);
        int displayWidth = Math.max(1, getWidth() > 0 ? getWidth() : sourceWidth);
        int displayHeight = Math.max(1, getHeight() > 0 ? getHeight() : sourceHeight);
        visualSteering.offsetAll(
                (displayedViewport.x - motionX) / displayWidth,
                (displayedViewport.y - motionY) / displayHeight,
                tracksPublishedAtMillis);
        captureWidth = Math.max(1, sourceWidth);
        captureHeight = Math.max(1, sourceHeight);
        Set<Integer> visualIds = new HashSet<>();
        for (RenderTrackSnapshot track : snapshots) {
            visualIds.add(track.id());
            updateSteeringReference(visualSteering, visualReferences, track);
            visualSteering.updateTarget(track.id(), track.box(), captureWidth, captureHeight,
                    tracksPublishedAtMillis, true);
        }
        visualSteering.retain(visualIds);
        visualReferences.keySet().retainAll(visualIds);
        liveTracks = snapshots;
        retirements = Collections.emptyList();
        cachedTracks = Collections.emptyList();
        tracks = snapshots;
        contentOffsetX = motionX;
        contentOffsetY = motionY;
        viewportMotion.rebase(contentOffsetX, contentOffsetY, tracksPublishedAtMillis);
        motionAnimationWasActive = false;
        sourceFrameOffsetX = sourceMotionX;
        sourceFrameOffsetY = sourceMotionY;
        bitmapReference = RenderSourceReference.UNKNOWN;
        if (frame != latestFrame) {
            releaseFrame();
            frame = latestFrame;
            frameRelease = latestFrameRelease;
        } else if (latestFrameRelease != null) {
            frameRelease = latestFrameRelease;
        }
        Set<Integer> activeIds = new HashSet<>();
        for (RenderTrackSnapshot track : tracks) activeIds.add(track.id());
        for (RenderTrackSnapshot track : textTracks) activeIds.add(track.id());
        solidRenderLayers.keySet().retainAll(activeIds);
        customImages.retainAssignments(activeIds);
        publishLayers(tracksPublishedAtMillis);
    }

    /**
     * Publishes Accessibility tracks in one stable content space. Viewport events move only the
     * camera; detector publication never rebases or translates existing renderer geometry.
     */
    void setWorldTracks(
            List<TrackedObject> value,
            int sourceWidth,
            int sourceHeight,
            Bitmap latestFrame,
            long trackCameraX,
            long trackCameraY,
            long sourceCameraX,
            long sourceCameraY,
            int viewportWidth,
            int viewportHeight,
            Runnable latestFrameRelease) {
        setWorldTracksAndCache(value, Collections.emptyList(), sourceWidth, sourceHeight,
                latestFrame, trackCameraX, trackCameraY, sourceCameraX, sourceCameraY,
                viewportWidth, viewportHeight, latestFrameRelease);
    }

    /** Publishes one immutable union; cached regions never become tracker or stats authority. */
    void setWorldTracksAndCache(
            List<TrackedObject> value,
            List<Detection> cachedRegions,
            int sourceWidth,
            int sourceHeight,
            Bitmap latestFrame,
            long trackCameraX,
            long trackCameraY,
            long sourceCameraX,
            long sourceCameraY,
            int viewportWidth,
            int viewportHeight,
            Runnable latestFrameRelease) {
        setWorldTracksAndCache(value, cachedRegions, sourceWidth, sourceHeight, latestFrame,
                trackCameraX, trackCameraY, sourceCameraX, sourceCameraY,
                viewportWidth, viewportHeight, latestFrameRelease, RenderSourceReference.UNKNOWN);
    }

    void setWorldTracksAndCache(List<TrackedObject> value, List<Detection> cachedRegions,
            int sourceWidth, int sourceHeight, Bitmap latestFrame,
            long trackCameraX, long trackCameraY, long sourceCameraX, long sourceCameraY,
            int viewportWidth, int viewportHeight, Runnable latestFrameRelease,
            RenderSourceReference sourceReference) {
        noteVisualTapSource();
        advancePersonFrame();
        if (!worldSpaceTracks) {
            visualSteering.clear();
            visualLayout.clear();
        }
        // Held tracks keep the correction of their own observation, even across a
        // new publication. Cache and text already carry independent world coordinates.
        if (sourceReference != null && sourceReference.isUnmeasuredFrame()
                && (sourceCameraX != trackCameraX || sourceCameraY != trackCameraY)) {
            originShifts.putIfAbsent(sourceReference, new OriginShift(
                    sourceCameraX - trackCameraX, sourceCameraY - trackCameraY));
        }
        Set<RenderSourceReference> retained = originShifts.isEmpty() ? null : new HashSet<>();
        List<RenderTrackSnapshot> snapshots = new ArrayList<>(value.size());
        for (TrackedObject track : value) {
            OriginShift shift = originShifts.get(track.getRenderSourceReference());
            if (shift != null) retained.add(track.getRenderSourceReference());
            snapshots.add(RenderTrackSnapshot.fromWorld(
                    track, shift == null ? trackCameraX : trackCameraX + shift.x(),
                    shift == null ? trackCameraY : trackCameraY + shift.y(),
                    sourceWidth, sourceHeight, viewportWidth, viewportHeight));
        }
        tracksPublishedAtMillis = SystemClock.uptimeMillis();
        captureWidth = Math.max(1, sourceWidth);
        captureHeight = Math.max(1, sourceHeight);
        if (retained != null) originShifts.keySet().retainAll(retained);
        // Keep original head/body membership for cache refreshes. Feeding previously merged
        // rectangles back into grouping loses head anchors and can bridge neighboring people.
        liveTracks = Collections.unmodifiableList(snapshots);
        List<RenderTrackSnapshot> cachedSnapshots = snapshotCache(cachedRegions,
                trackCameraX, trackCameraY, sourceWidth, sourceHeight, viewportWidth, viewportHeight);
        cachedTracks = cachedSnapshots;
        tracks = visualLayout.update(mergedVisualTracks(liveTracks, cachedTracks),
                appearance.getSizePadding(), tracksPublishedAtMillis);
        updateVisualSteeringForDisplay(tracksPublishedAtMillis);
        traceVisualConsolidation(
                snapshots.size() + (cachedRegions == null ? 0 : cachedRegions.size()),
                tracks.size(), snapshots.size(), liveTracks.size(),
                cachedRegions == null ? 0 : cachedRegions.size(), cachedTracks.size());
        worldSpaceTracks = true;
        // World geometry minus this absolute source camera maps back into the retained bitmap.
        sourceFrameOffsetX = sourceCameraX;
        sourceFrameOffsetY = sourceCameraY;
        bitmapReference = sourceReference;
        if (frame != latestFrame) {
            releaseFrame();
            frame = latestFrame;
            frameRelease = latestFrameRelease;
        } else if (latestFrameRelease != null) {
            frameRelease = latestFrameRelease;
        }
        Set<Integer> activeIds = new HashSet<>();
        for (RenderTrackSnapshot track : tracks) activeIds.add(track.id());
        for (RenderTrackSnapshot track : textTracks) activeIds.add(track.id());
        solidRenderLayers.keySet().retainAll(activeIds);
        customImages.retainAssignments(activeIds);
        publishLayers(tracksPublishedAtMillis);
    }

    /** Replaces only render memory; live tracks, source frame, tracker, and stats remain untouched. */
    void setWorldCacheRegions(
            List<Detection> cachedRegions,
            int sourceWidth,
            int sourceHeight,
            long cacheCameraX,
            long cacheCameraY,
            int viewportWidth,
            int viewportHeight) {
        if (!worldSpaceTracks) return;
        // Replacing render memory cannot make a retained Lab scene become normal content.
        visualTapSourceLabOwned |= tapSourceLabOwned || dependencies.labActive();
        List<RenderTrackSnapshot> cachedSnapshots = snapshotCache(cachedRegions,
                cacheCameraX, cacheCameraY, sourceWidth, sourceHeight, viewportWidth, viewportHeight);
        replaceCachedTracks(cachedSnapshots, cachedRegions == null ? 0 : cachedRegions.size());
    }

    private List<RenderTrackSnapshot> snapshotCache(List<Detection> regions,
            long cameraX, long cameraY, int sourceWidth, int sourceHeight,
            int viewportWidth, int viewportHeight) {
        int count = regions == null ? 0 : regions.size();
        List<RenderTrackSnapshot> snapshots = new ArrayList<>(count);
        RevocableRegions guarded = regions instanceof RevocableRegions r ? r : null;
        List<BooleanSupplier> signals = guarded == null ? Collections.emptyList() : new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Detection cached = regions.get(i);
            if (cached == null) continue;
            snapshots.add(RenderTrackSnapshot.fromWorldCacheDetection(cached, cameraX, cameraY,
                    sourceWidth, sourceHeight, viewportWidth, viewportHeight));
            if (guarded != null) signals.add(guarded.retirement(i));
        }
        retirements = signals;
        return snapshots;
    }

    void clearWorldCache() {
        retirements = Collections.emptyList();
        if (worldSpaceTracks && !cachedTracks.isEmpty()) replaceCachedTracks(Collections.emptyList(), 0);
    }

    void removeRetiredRegions() {
        // Only inspect the current world geometry. A delayed wake cannot replay an older camera.
        if (!worldSpaceTracks) return;
        int previous = cachedTracks.size();
        for (int i = retirements.size() - 1; i >= 0; i--) {
            BooleanSupplier retired = retirements.get(i);
            if (retired != null && retired.getAsBoolean()) {
                retirements.remove(i);
                cachedTracks.remove(i);
            }
        }
        if (cachedTracks.size() != previous) replaceCachedTracks(cachedTracks, cachedTracks.size());
    }

    private void replaceCachedTracks(List<RenderTrackSnapshot> cachedSnapshots, int requested) {
        cachedTracks = cachedSnapshots;
        long nowMillis = SystemClock.uptimeMillis();
        tracks = visualLayout.update(mergedVisualTracks(liveTracks, cachedTracks),
                appearance.getSizePadding(), nowMillis);
        updateVisualSteeringForDisplay(nowMillis);
        traceVisualConsolidation(
                liveTracks.size() + requested, tracks.size(), liveTracks.size(), liveTracks.size(),
                requested, cachedTracks.size());
        retainRenderAssignments();
        publishLayers(nowMillis);
    }

    private void updateVisualSteeringForDisplay(long nowMillis) {
        Set<Integer> visualIds = new HashSet<>();
        for (RenderTrackSnapshot track : tracks) {
            // Layout already owns the complete footprint, including singletons.
            // Steering an ignored target would keep posting frames after the camera stops.
            if (track.isCached() || track.isConsolidated()) continue;
            visualIds.add(track.id());
            updateSteeringReference(visualSteering, visualReferences, track);
            visualSteering.updateTarget(track.id(), track.box(), captureWidth, captureHeight,
                    nowMillis, true);
        }
        visualSteering.retain(visualIds);
        visualReferences.keySet().retainAll(visualIds);
    }

    private static void updateSteeringReference(ContinuousTrackSteering steering,
            Map<Integer, RenderSourceReference> references, RenderTrackSnapshot track) {
        RenderSourceReference previous = references.put(track.id(), track.reference());
        if (previous != null && !previous.sameBasis(track.reference())) steering.forget(track.id());
    }

    private void traceVisualConsolidation(
            int inputCount,
            int outputCount,
            int rawLiveCount,
            int selectedLiveCount,
            int rawCacheCount,
            int selectedCacheCount) {
        if (inputCount <= outputCount || !dependencies.motionTracing()) return;
        long now = SystemClock.uptimeMillis();
        if (inputCount == lastConsolidationInput
                && outputCount == lastConsolidationOutput
                && now - lastConsolidationTraceUptime < CONSOLIDATION_TRACE_INTERVAL_MS) return;
        lastConsolidationTraceUptime = now;
        lastConsolidationInput = inputCount;
        lastConsolidationOutput = outputCount;
        dependencies.trace(MOTION_TAG, "CONSOLIDATE input=" + inputCount
                + " output=" + outputCount
                + " merged=" + (inputCount - outputCount)
                + " rawLive=" + rawLiveCount
                + " selectedLive=" + selectedLiveCount
                + " rawCache=" + rawCacheCount
                + " selectedCache=" + selectedCacheCount);
    }

    int admittedCachedRegionCount(List<Detection> candidates) {
        int count = 0;
        for (RenderTrackSnapshot snapshot : tracks) {
            if (!snapshot.isCached()) continue;
            for (Detection candidate : candidates) {
                // Count only the requested anchored cache entries, not independent one-hit quality
                // regions which may share the presentation list in an experimental pipeline.
                if (candidate != null && candidate.getAnchorKey() != null
                        && !candidate.getAnchorKey().isEmpty()
                        && snapshot.sourceId() == RenderTrackSnapshot.stableCacheId(candidate, candidate.getBox())) {
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    private static List<RenderTrackSnapshot> mergedVisualTracks(
            List<RenderTrackSnapshot> live, List<RenderTrackSnapshot> cached) {
        if (cached == null || cached.isEmpty()) return live;
        List<RenderTrackSnapshot> merged = new ArrayList<>(live.size() + cached.size());
        merged.addAll(live);
        merged.addAll(cached);
        return merged;
    }

    void dumpRenderLayout(java.io.PrintWriter writer) {
        try {
            writer.println("SUBHUB_RENDER_LAYOUT " + RenderLayoutDiagnostics.encode(
                    liveTracks, cachedTracks, tracks, visualLayout, captureWidth, captureHeight,
                    getWidth(), getHeight(), appearance.getSizePadding(), contentOffsetX, contentOffsetY)
                    .put("lastDrawPath", lastDrawPath)
                    .put("motion", scrollMotionDiagnostics.encode(SystemClock.uptimeMillis())));
        } catch (org.json.JSONException failure) {
            writer.println("SUBHUB_RENDER_LAYOUT_ERROR invalid-numeric-state");
        }
    }

    private void retainRenderAssignments() {
        Set<Integer> activeIds = new HashSet<>();
        for (RenderTrackSnapshot track : tracks) activeIds.add(track.id());
        for (RenderTrackSnapshot track : textTracks) activeIds.add(track.id());
        solidRenderLayers.keySet().retainAll(activeIds);
        customImages.retainAssignments(activeIds);
    }

    void setWorldTracksPreservingFrame(
            List<TrackedObject> value,
            int sourceWidth,
            int sourceHeight,
            long trackCameraX,
            long trackCameraY,
            int viewportWidth,
            int viewportHeight) {
        setWorldTracksAndCache(value, Collections.emptyList(), sourceWidth, sourceHeight, frame,
                trackCameraX, trackCameraY,
                Math.round(sourceFrameOffsetX), Math.round(sourceFrameOffsetY),
                viewportWidth, viewportHeight, frameRelease, bitmapReference);
    }

    private void installTextLayers(List<RenderTrackSnapshot> snapshots,
            int sourceWidth, int sourceHeight, long nowMillis) {
        textCaptureWidth = Math.max(1, sourceWidth);
        textCaptureHeight = Math.max(1, sourceHeight);
        Set<Integer> ids = RenderTrackSnapshot.assignTextIds(snapshots);
        for (RenderTrackSnapshot track : snapshots) {
            updateSteeringReference(textSteering, textReferences, track);
            textSteering.updateTextTarget(track.id(), track.box(), textCaptureWidth, textCaptureHeight, nowMillis);
        }
        textSteering.retain(ids);
        textReferences.keySet().retainAll(ids);
        textTracks = snapshots;
    }

    void setTextDetections(
            List<Detection> detections,
            int sourceWidth,
            int sourceHeight,
            int motionX,
            int motionY) {
        noteTextTapSource();
        if (worldSpaceText) textSteering.clear();
        worldSpaceText = false;
        List<RenderTrackSnapshot> snapshots = new ArrayList<>(detections.size());
        for (Detection detection : detections) {
            if (detection != null) snapshots.add(RenderTrackSnapshot.fromTextDetection(detection));
        }
        long nowMillis = SystemClock.uptimeMillis();
        ViewportMotion.Position displayedViewport = viewportMotion.position(nowMillis);
        float oldDisplayedTextX = textContentOffsetX
                + displayedViewport.x - contentOffsetX;
        float oldDisplayedTextY = textContentOffsetY
                + displayedViewport.y - contentOffsetY;
        int displayWidth = Math.max(1, getWidth() > 0 ? getWidth() : sourceWidth);
        int displayHeight = Math.max(1, getHeight() > 0 ? getHeight() : sourceHeight);
        textSteering.offsetAll(
                (oldDisplayedTextX - motionX) / displayWidth,
                (oldDisplayedTextY - motionY) / displayHeight,
                nowMillis);
        installTextLayers(snapshots, sourceWidth, sourceHeight, nowMillis);
        textContentOffsetX = motionX;
        textContentOffsetY = motionY;
        Set<Integer> activeIds = new HashSet<>();
        for (RenderTrackSnapshot track : tracks) activeIds.add(track.id());
        for (RenderTrackSnapshot track : textTracks) activeIds.add(track.id());
        solidRenderLayers.keySet().retainAll(activeIds);
        customImages.retainAssignments(activeIds);
        publishLayers(SystemClock.uptimeMillis());
    }

    void setWorldTextDetections(
            List<Detection> detections,
            int sourceWidth,
            int sourceHeight,
            long cameraX,
            long cameraY,
            int viewportWidth,
            int viewportHeight) {
        noteTextTapSource();
        if (!worldSpaceText) textSteering.clear();
        List<RenderTrackSnapshot> snapshots = new ArrayList<>(detections.size());
        for (Detection detection : detections) {
            if (detection != null) {
                snapshots.add(RenderTrackSnapshot.fromWorldTextDetection(
                        detection, cameraX, cameraY,
                        sourceWidth, sourceHeight, viewportWidth, viewportHeight));
            }
        }
        long nowMillis = SystemClock.uptimeMillis();
        installTextLayers(snapshots, sourceWidth, sourceHeight, nowMillis);
        worldSpaceText = true;
        Set<Integer> activeIds = new HashSet<>();
        for (RenderTrackSnapshot track : tracks) activeIds.add(track.id());
        for (RenderTrackSnapshot track : textTracks) activeIds.add(track.id());
        solidRenderLayers.keySet().retainAll(activeIds);
        customImages.retainAssignments(activeIds);
        publishLayers(nowMillis);
    }

    private void publishLayers(long nowMillis) {
        lastSceneSampleMillis = -1L;
        scrollMotionDiagnostics.layersPublished();
        if (tracks.isEmpty() && textTracks.isEmpty()) {
            hideLayers();
            return;
        }
        setVisibility(VISIBLE);
        // Publication already runs on the UI thread. Dirty the next traversal immediately,
        // just as an event offset does, without waiting for another animation callback.
        invalidate();
        scheduleNextFrame(nowMillis);
    }

    private void hideLayers() {
        lastSceneSampleMillis = -1L;
        motionDrawPending = false;
        motionAnimationWasActive = false;
        presentationFrameTimeMillis = -1L;
        setVisibility(INVISIBLE);
        stopFrameCallback();
    }

    void setNativeScrollSpline(boolean enabled) {
        lastSceneSampleMillis = -1L;
        viewportMotion.setNativeSpline(enabled, getResources().getDisplayMetrics().density,
                android.view.ViewConfiguration.getScrollFriction(), SystemClock.uptimeMillis());
    }

    void offsetContent(int deltaX, int deltaY) {
        offsetContent(deltaX, deltaY, true);
    }

    void offsetContent(int deltaX, int deltaY, boolean authoritative) {
        offsetContent(deltaX, deltaY, authoritative, SystemClock.uptimeMillis());
    }

    void offsetContent(
            int deltaX,
            int deltaY,
            boolean authoritative,
            long effectiveUptimeMillis) {
        offsetContent(deltaX, deltaY, authoritative, effectiveUptimeMillis, Integer.MAX_VALUE, OverlayController.MotionSource.EVENT);
    }

    void offsetContent(int deltaX, int deltaY, boolean authoritative,
            long effectiveUptimeMillis, int remainingY, OverlayController.MotionSource source) {
        long nowMillis = SystemClock.uptimeMillis();
        contentOffsetX += deltaX;
        contentOffsetY += deltaY;
        textContentOffsetX += deltaX;
        textContentOffsetY += deltaY;
        // Event-source time belongs to the capture-phase timeline. Presentation cannot begin
        // before this callback reaches the overlay, so anchoring animation in historical time
        // compresses or entirely skips its first visible segment when delivery is delayed.
        viewportMotion.addDelta(deltaX, deltaY, nowMillis,
                Math.max(1, getWidth()), Math.max(1, getHeight()), authoritative,
                effectiveUptimeMillis, remainingY);
        noteMotionInput(source.traceName, deltaX, deltaY, true);
        if (tracks.isEmpty() && textTracks.isEmpty()) return;
        // This mutation already runs on the UI thread. postInvalidateOnAnimation() waits for a
        // Choreographer callback before invalidating and can miss the immediately upcoming
        // traversal, producing the measured two-frame input-to-draw delay. Mark this traversal
        // dirty now; scheduleNextFrame() still owns all follow-up prediction/settle ticks.
        invalidate();
        scheduleNextFrame(SystemClock.uptimeMillis());
    }

    boolean measureViewport(float x, float y, long readStart, long sourceMillis) {
        return measureViewport(x, y, readStart, sourceMillis, null);
    }

    boolean measureViewport(float x, float y, long readStart, long sourceMillis,
            RenderSourceReference.Origin origin) {
        if (!worldSpaceTracks) return false;
        long now = SystemClock.uptimeMillis();
        int interval = renderTickMillis > 0L ? (int) renderTickMillis : 16;
        ViewportMotion.Position previous = viewportMotion.position(now);
        boolean accepted = viewportMotion.measurePresentation(x, y, readStart, sourceMillis, now,
                Math.max(1, getWidth()), Math.max(1, getHeight()), interval);
        if (accepted) {
            lastSceneSampleMillis = -1L;
            if (!java.util.Objects.equals(measuredOrigin, origin)) clearPersonCoverage();
            measuredOrigin = origin;
            if (Math.abs(x - previous.x) > .5f || Math.abs(y - previous.y) > .5f
                    || viewportMotion.isAnimating(now)) {
                noteMotionInput("anchor-absolute", x - previous.x, y - previous.y, false);
                invalidate();
                scheduleNextFrame(now);
            }
        }
        return accepted;
    }

    void clearMeasuredViewport() {
        clearPersonCoverage();
        measuredOrigin = null;
        currentRenderReference = RenderSourceReference.UNKNOWN;
        long now = SystemClock.uptimeMillis();
        lastSceneSampleMillis = -1L;
        viewportMotion.clearMeasuredPresentation(now);
        invalidate();
        scheduleNextFrame(now);
    }

    /** Hide all censor pixels without treating an empty track list as reverse-mode content. */
    void clearContent() {
        tapTracker.clearDisplayed(this);
        cancelTapRefresh();
        clearPersonCoverage();
        long nowMillis = SystemClock.uptimeMillis();
        // Renderer snapshots may be immutable or shared by a consolidation result.
        liveTracks = Collections.emptyList();
        retirements = Collections.emptyList();
        cachedTracks = Collections.emptyList();
        tracks = Collections.emptyList();
        textTracks = Collections.emptyList();
        visualSteering.clear();
        textSteering.clear();
        visualLayout.clear();
        solidRenderLayers.clear();
        contentOffsetX = 0;
        contentOffsetY = 0;
        textContentOffsetX = 0;
        textContentOffsetY = 0;
        worldSpaceTracks = false;
        originShifts.clear();
        worldSpaceText = false;
        viewportMotion.reset(0f, 0f, nowMillis);
        scrollMotionDiagnostics.clear();
        measuredOrigin = null;
        currentRenderReference = RenderSourceReference.UNKNOWN;
        bitmapReference = RenderSourceReference.UNKNOWN;
        visualReferences.clear();
        textReferences.clear();
        motionAnimationWasActive = false;
        sourceFrameOffsetX = 0;
        sourceFrameOffsetY = 0;
        releaseFrame();
        customImages.retainAssignments(new HashSet<>());
        hideLayers();
        invalidate();
    }

    void setAppearance(CensorAppearance value) {
        long now = SystemClock.uptimeMillis();
        CensorAppearance.Type previous = appearance.getType();
        appearance = value;
        visualLayout.clear();
        if (worldSpaceTracks) {
            tracks = visualLayout.update(mergedVisualTracks(liveTracks, cachedTracks),
                    appearance.getSizePadding(), now);
            visualSteering.clear();
            updateVisualSteeringForDisplay(now);
        }
        solidRenderLayers.clear();
        cyanShiftPaint.setColorFilter(new PorterDuffColorFilter(
                value.getEffectPalette().first(), PorterDuff.Mode.SRC_ATOP));
        redShiftPaint.setColorFilter(new PorterDuffColorFilter(
                value.getEffectPalette().second(), PorterDuff.Mode.SRC_ATOP));
        tapeRedPaint.setColor(value.getEffectPalette().second());
        tapeYellowPaint.setColor(value.getEffectPalette().third());
        if (value.getType() == CensorAppearance.Type.CUSTOM
                || previous == CensorAppearance.Type.CUSTOM) {
            dependencies.appearanceChanged(this::postInvalidate);
        }
        postInvalidateOnAnimation();
        scheduleNextFrame(SystemClock.uptimeMillis());
    }

    /** The originating packet's ownership survives recording stop and later redraws. */
    void setTapSourceLabOwned(boolean labOwned) { setTapSource(labOwned, tapTracker.scope()); }

    void setTapSource(boolean labOwned, long sourceScope) {
        tapSourceLabOwned = labOwned;
        tapSourceScope = sourceScope;
    }

    private void noteVisualTapSource() {
        visualTapScope = tapSourceScope == Long.MIN_VALUE ? tapTracker.scope() : tapSourceScope;
        visualTapSourceLabOwned = tapSourceLabOwned || dependencies.labActive();
    }

    private void noteTextTapSource() {
        textTapScope = tapSourceScope == Long.MIN_VALUE ? tapTracker.scope() : tapSourceScope;
        textTapSourceLabOwned = tapSourceLabOwned || dependencies.labActive();
    }

    void setDiagnostics(String value) {
        diagnostics = value == null ? "" : value;
        invalidate();
    }

    void setBorderAnimationTimeForTest(long uptimeMillis) {
        borderAnimationTimeOverride = Math.max(0L, uptimeMillis);
    }

    void setRenderTimeForTest(long uptimeMillis) {
        renderTimeOverride = Math.max(0L, uptimeMillis);
    }

    void setMaxExtrapolationMs(float value) {
        maxExtrapolationMs = Math.max(0f, value);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!dependencies.tryNormal(() -> {
            customImages.draw(drawing -> {
                if (canvas.isHardwareAccelerated() && !nativeHardwareDrawSeen) {
                    nativeHardwareDrawSeen = true;
                    if (dependencies.ordinaryAccessibility()) customImages.abandonSubmittedImages();
                }
                artworkDraw = drawing;
                try { drawAdmitted(canvas); }
                finally { artworkDraw = null; }
            });
        })) dependencies.deferRendering();
    }

    /** A fresh current-scene redraw after a busy gate, not replay of stale frame callback data. */
    void reconcileRendering() {
        long now = SystemClock.uptimeMillis();
        schedulePersonCoverageExpiry(now);
        invalidate();
        scheduleNextFrame(now);
    }

    private void drawAdmitted(Canvas canvas) {
        // A session change during this draw cannot relabel already collected geometry.
        displayedTapScope = tapTracker.scope();
        displayedTapRegions.clear();
        // A busy gate can defer a traversal past its intended vsync. Sample once so every
        // mask, decoration and label uses the same pose even when drawing spans several ticks.
        long drawStart = SystemClock.uptimeMillis();
        // A later traversal can target an earlier vsync. Do not rewind the same
        // motion and layers, or carry a future pose across fresh observations.
        if (renderTimeOverride >= 0L) {
            activeRenderTimeMillis = renderTimeOverride;
        } else {
            activeRenderTimeMillis = Math.max(lastSceneSampleMillis,
                    Math.max(drawStart, presentationFrameTimeMillis));
            lastSceneSampleMillis = activeRenderTimeMillis;
        }
        presentationFrameTimeMillis = -1L;
        ViewportMotion.Position viewport = viewportMotion.position(activeRenderTimeMillis);
        if (viewportMotion.isMeasuredPresentationMode()
                && !viewportMotion.hasMeasuredPresentation(activeRenderTimeMillis)) {
            // The estimator's 48-64ms fade still contains expired anchor displacement. It is
            // not event prediction and must not enter the UNKNOWN-reference fallback path.
            viewport = new ViewportMotion.Position(contentOffsetX, contentOffsetY);
        }
        renderContentOffsetX = viewport.x;
        renderContentOffsetY = viewport.y;
        renderViewportLeadX = viewport.x - contentOffsetX;
        renderViewportLeadY = viewport.y - contentOffsetY;
        scrollMotionDiagnostics.record(drawStart, activeRenderTimeMillis, viewport.x, viewport.y,
                contentOffsetX, contentOffsetY, motionSequence);
        currentRenderReference = measuredOrigin != null
                && viewportMotion.hasMeasuredPresentation(activeRenderTimeMillis)
                ? RenderSourceReference.known(measuredOrigin, activeRenderTimeMillis,
                        renderViewportLeadX, renderViewportLeadY)
                : RenderSourceReference.UNKNOWN;
        activeEffectReference = RenderSourceReference.UNKNOWN;
        activeEffectOffsetX = renderContentOffsetX;
        activeEffectOffsetY = renderContentOffsetY;
        updatePersonDecorations();
        boolean layers = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && canUseSolidRenderLayers(canvas);
        if (appearance.isReverseMode()) drawReverse(canvas);
        else drawNormal(canvas, layers);
        lastDrawPath = layers ? "hardware-layers" : canvas.isHardwareAccelerated() ? "hardware" : "software";
        publishDisplayedTapGeometry();
        drawDiagnostics(canvas);
        traceRenderedMotion(viewportMotion.isAnimating(activeRenderTimeMillis));
        scheduleNextFrame(activeRenderTimeMillis);
    }

    private void recordDisplayedTapRegion(RectF rect, boolean textRegion) {
        long sourceScope = textRegion ? textTapScope : visualTapScope;
        boolean labOwned = textRegion ? textTapSourceLabOwned : visualTapSourceLabOwned;
        if (labOwned || sourceScope != displayedTapScope || rect.isEmpty()) return;
        // All effects cover these two intersecting interior strips. Rounded transparent corners
        // are deliberately excluded: target bounds cannot prove a touch inside those corners.
        float radius = Math.min(dp(8), Math.min(rect.width(), rect.height()) / 2f);
        addDisplayedTapRect(rect.left + radius, rect.top, rect.right - radius, rect.bottom);
        addDisplayedTapRect(rect.left, rect.top + radius, rect.right, rect.bottom - radius);
    }

    private void addDisplayedTapRect(float left, float top, float right, float bottom) {
        int x = (int) Math.ceil(left), y = (int) Math.ceil(top);
        int endX = (int) Math.floor(right), endY = (int) Math.floor(bottom);
        if (endX > x && endY > y) displayedTapRegions.add(new BBox(x, y, endX - x, endY - y));
    }

    private void publishDisplayedTapGeometry() {
        if (!isAttachedToWindow() || !isShown() || getWindowVisibility() != VISIBLE
                || dependencies.labActive() || !getLocalVisibleRect(tapVisibleRect)) {
            cancelTapRefresh();
            tapTracker.clearDisplayed(this);
            return;
        }
        getLocationOnScreen(tapScreenLocation);
        BBox viewport = new BBox(tapVisibleRect.left + tapScreenLocation[0],
                tapVisibleRect.top + tapScreenLocation[1], tapVisibleRect.width(), tapVisibleRect.height());
        List<BBox> screenRegions = new ArrayList<>(displayedTapRegions.size());
        for (BBox box : displayedTapRegions) {
            int left = Math.max(viewport.getX(), box.getX() + tapScreenLocation[0]);
            int top = Math.max(viewport.getY(), box.getY() + tapScreenLocation[1]);
            int right = Math.min(viewport.getRight(), box.getRight() + tapScreenLocation[0]);
            int bottom = Math.min(viewport.getBottom(), box.getBottom() + tapScreenLocation[1]);
            if (right > left && bottom > top) screenRegions.add(new BBox(left, top, right - left, bottom - top));
        }
        if (screenRegions.isEmpty()) {
            cancelTapRefresh();
            synchronized (tapTracker) {
                if (displayedTapScope == tapTracker.scope()) tapTracker.withdrawDisplayed(this);
            }
            return;
        }
        long drawnAt = SystemClock.uptimeMillis();
        tapTracker.publishDisplayed(this, displayedTapScope, screenRegions, viewport, drawnAt, false);
        renewTapRefresh(drawnAt);
    }

    private void drawDiagnostics(Canvas canvas) {
        if (diagnostics.isEmpty()) return;
        String[] lines = diagnostics.split("\\n", 3);
        float padding = dp(10);
        float lineHeight = dp(15);
        float width = 0;
        for (String line : lines) width = Math.max(width, diagnosticsText.measureText(line));
        float left = dp(12);
        float top = dp(32);
        RectF panel = new RectF(left, top, left + width + padding * 2,
                top + lines.length * lineHeight + padding * 2);
        canvas.drawRoundRect(panel, dp(8), dp(8), diagnosticsFill);
        diagnosticsFill.setColor(getContext().getColor(R.color.accent));
        diagnosticsFill.setAlpha(255);
        canvas.drawRoundRect(new RectF(panel.left, panel.top, panel.left + dp(3), panel.bottom),
                dp(2), dp(2), diagnosticsFill);
        diagnosticsFill.setColor(Color.rgb(13, 13, 20));
        diagnosticsFill.setAlpha(225);
        float baseline = panel.top + padding - diagnosticsText.ascent();
        for (String line : lines) {
            canvas.drawText(line, panel.left + padding, baseline, diagnosticsText);
            baseline += lineHeight;
        }
    }

    private void drawNormal(Canvas canvas, boolean layers) {
        boolean solid = appearance.getType() == CensorAppearance.Type.BOX;
        int save = solid ? canvas.save() : 0;
        if (solid) canvas.clipRect(0, 0, getWidth(), getHeight());
        float scaleX = (float) getWidth() / captureWidth;
        float scaleY = (float) getHeight() / captureHeight;
        float ageMs = renderAgeMillis();
        for (RenderTrackSnapshot track : visualPaintOrder()) {
            BBox base = baseVisualBox(track, ageMs);
            // Coverage expansion is not object motion: keep effect sampling aligned to pixels.
            activePredictionX = (base.getX() - track.box().getX()) * scaleX;
            activePredictionY = (base.getY() - track.box().getY()) * scaleY;
            drawMask(canvas, track, expandVisualBox(track, base), scaleX, scaleY,
                    false, layers);
        }
        activePredictionX = 0f;
        activePredictionY = 0f;
        if (!textTracks.isEmpty()) {
            float savedX = renderContentOffsetX, savedY = renderContentOffsetY;
            if (!worldSpaceText) {
                renderContentOffsetX = textContentOffsetX + renderViewportLeadX;
                renderContentOffsetY = textContentOffsetY + renderViewportLeadY;
            }
            float textScaleX = (float) getWidth() / textCaptureWidth;
            float textScaleY = (float) getHeight() / textCaptureHeight;
            for (RenderTrackSnapshot track : textTracks) {
                drawMask(canvas, track, textBox(track), textScaleX, textScaleY,
                        true, layers);
            }
            renderContentOffsetX = savedX;
            renderContentOffsetY = savedY;
        }
        if (solid) canvas.restoreToCount(save);
        drawOverlayLabels(canvas);
    }

    private void drawMask(Canvas canvas, RenderTrackSnapshot track, BBox box,
            float scaleX, float scaleY, boolean text, boolean layers) {
        boolean world = text ? worldSpaceText : worldSpaceTracks;
        boolean textPadding = text || "text_smut".equals(track.category());
        // A solid mask keeps its original corners across the viewport edge. Effects
        // that sample a source bitmap still need its clipped destination rectangle.
        if (appearance.getType() == CensorAppearance.Type.BOX) {
            projectTrackRect(track, box, scaleX, scaleY, textPadding,
                    renderContentOffsetX, renderContentOffsetY, world);
        } else {
            setTrackRect(track, box, scaleX, scaleY, textPadding,
                    renderContentOffsetX, renderContentOffsetY, world);
        }
        if (drawRect.isEmpty()) return;
        boolean decorate = text || !suppressedPersonDecorations.contains(track.id());
        if (layers) {
            drawSolidLayer(canvas, track.id(), decorate);
        } else {
            drawEffect(canvas, drawRect, track.id(), text ? appearance.getType() : effectTypeFor(track),
                    appearance.getIntensity());
            if (appearance.isShowBorder() && decorate) drawBorder(canvas, drawRect);
        }
        recordDisplayedTapRegion(drawRect, text);
    }

    private CensorAppearance.Type effectTypeFor(RenderTrackSnapshot track) {
        // Cached geometry has no matching source pixels. Preserve Glitch's existing
        // opaque noise fallback rather than replacing its artwork with a flat palette color.
        if (track.isCached() && appearance.getType() == CensorAppearance.Type.GLITCH) {
            return CensorAppearance.Type.STATIC;
        }
        return track.isCached() && appearance.requiresSourceFrame()
                ? CensorAppearance.Type.BOX : appearance.getType();
    }

    @SuppressLint("NewApi") // Called only for a hardware canvas on API 29 or newer.
    private void drawSolidLayer(Canvas canvas, int id, boolean decorate) {
        // Clip the translated layer, not its rounded shape. A changing intersection
        // would create new corners and rerecord the node at every viewport edge.
        int width = Math.max(1, Math.round(drawRect.width()));
        int height = Math.max(1, Math.round(drawRect.height()));
        SolidRenderLayer layer = solidRenderLayers.get(id);
        if (layer == null || layer.width != width || layer.height != height
                || layer.decorations != decorate) {
            layer = recordSolidLayer(id, width, height, decorate);
            solidRenderLayers.put(id, layer);
        }
        int left = Math.round(drawRect.left);
        int top = Math.round(drawRect.top);
        layer.node.setPosition(left, top, left + width, top + height);
        canvas.drawRenderNode(layer.node);
        drawRect.set(left, top, left + width, top + height);
    }

    @SuppressLint("NewApi")
    private SolidRenderLayer recordSolidLayer(int stableId, int width, int height, boolean decorate) {
        RenderNode node = new RenderNode("censor-" + stableId);
        node.setPosition(0, 0, width, height);
        Canvas recording = node.beginRecording(width, height);
        RectF local = new RectF(0f, 0f, width, height);
        drawSolid(recording, local, appearance.getIntensity());
        if (appearance.isShowBorder() && decorate) drawBorder(recording, local);
        node.endRecording();
        return new SolidRenderLayer(node, width, height, decorate);
    }

    private boolean canUseSolidRenderLayers(Canvas canvas) {
        return canvas.isHardwareAccelerated()
                && !appearance.isReverseMode()
                && appearance.getType() == CensorAppearance.Type.BOX
                && !appearance.isAnimateBorder();
    }

    private void drawReverse(Canvas canvas) {
        // Reverse detections describe revealed holes, not censored targets. Do not attribute
        // clicks from those bounds; a future complement-region contract can prove that case.
        RectF whole = new RectF(0, 0, getWidth(), getHeight());
        int layer = canvas.saveLayer(whole, null);
        CensorAppearance.Type type = appearance.getType();
        if (type == CensorAppearance.Type.BOX
                || type == CensorAppearance.Type.CUSTOM) type = CensorAppearance.Type.PIXELATE;
        activePredictionX = 0f;
        activePredictionY = 0f;
        drawEffect(canvas, whole, 0, type, appearance.getReverseStrength());

        float scaleX = (float) getWidth() / captureWidth;
        float scaleY = (float) getHeight() / captureHeight;
        List<RectF> holes = new ArrayList<>();
        float ageMs = renderAgeMillis();
        for (RenderTrackSnapshot track : tracks) {
            BBox predicted = visualBox(track, ageMs);
            setTrackRect(track, predicted, scaleX, scaleY,
                    "text_smut".equals(track.category()),
                    renderContentOffsetX, renderContentOffsetY, worldSpaceTracks);
            RectF hole = new RectF(drawRect);
            holes.add(hole);
            drawShape(canvas, hole, clear);
        }
        if (!textTracks.isEmpty()) {
            float savedOffsetX = renderContentOffsetX;
            float savedOffsetY = renderContentOffsetY;
            renderContentOffsetX = worldSpaceText ? savedOffsetX
                    : textContentOffsetX + renderViewportLeadX;
            renderContentOffsetY = worldSpaceText ? savedOffsetY
                    : textContentOffsetY + renderViewportLeadY;
            float textScaleX = (float) getWidth() / textCaptureWidth;
            float textScaleY = (float) getHeight() / textCaptureHeight;
            for (RenderTrackSnapshot track : textTracks) {
                setTrackRect(track, textBox(track), textScaleX, textScaleY, true,
                        renderContentOffsetX, renderContentOffsetY, worldSpaceText);
                RectF hole = new RectF(drawRect);
                holes.add(hole);
                drawShape(canvas, hole, clear);
            }
            renderContentOffsetX = savedOffsetX;
            renderContentOffsetY = savedOffsetY;
        }
        canvas.restoreToCount(layer);
        if (appearance.isShowBorder()) {
            for (RectF hole : holes) drawBorder(canvas, hole);
        }
    }

    private void setPaddedRect(BBox box, float scaleX, float scaleY, boolean textRegion) {
        float padding = textRegion
                ? Math.min(0.025f, appearance.getSizePadding())
                : appearance.getSizePadding();
        float horizontal = box.getWidth() * padding * scaleX;
        float vertical = box.getHeight() * padding * scaleY;
        drawRect.set(
                Math.max(0, box.getX() * scaleX - horizontal),
                Math.max(0, box.getY() * scaleY - vertical),
                Math.min(getWidth(), box.getRight() * scaleX + horizontal),
                Math.min(getHeight(), box.getBottom() * scaleY + vertical));
    }

    private void setTrackRect(RenderTrackSnapshot track, BBox box, float scaleX, float scaleY,
            boolean textRegion, float offsetX, float offsetY, boolean worldSpace) {
        projectTrackRect(track, box, scaleX, scaleY, textRegion, offsetX, offsetY, worldSpace);
        if (worldSpace && !drawRect.isEmpty()) drawRect.intersect(0, 0, getWidth(), getHeight());
    }

    private void projectTrackRect(
            RenderTrackSnapshot track,
            BBox box,
            float scaleX,
            float scaleY,
            boolean textRegion,
            float offsetX,
            float offsetY,
            boolean worldSpace) {
        if (worldSpace) {
            offsetX = RenderCoordinates.offsetX(contentOffsetX, offsetX,
                    track.reference(), currentRenderReference);
            offsetY = RenderCoordinates.offsetY(contentOffsetY, offsetY,
                    track.reference(), currentRenderReference);
        }
        activeEffectReference = track.reference();
        activeEffectOffsetX = offsetX;
        activeEffectOffsetY = offsetY;
        if (!worldSpace) {
            setPaddedRect(box, scaleX, scaleY, textRegion);
            drawRect.offset(offsetX, offsetY);
            return;
        }
        float padding = track.paddingApplied() ? 0f : textRegion
                ? Math.min(0.025f, appearance.getSizePadding())
                : appearance.getSizePadding();
        float horizontal = box.getWidth() * padding * scaleX;
        float vertical = box.getHeight() * padding * scaleY;
        // Apply the camera before clipping. Clipping a world box first destroys offscreen state
        // and is the reason a translated track cannot faithfully re-enter the viewport.
        float left = box.getX() * scaleX + offsetX - horizontal;
        float top = box.getY() * scaleY + offsetY - vertical;
        float right = box.getRight() * scaleX + offsetX + horizontal;
        float bottom = box.getBottom() * scaleY + offsetY + vertical;
        if (right <= 0f || bottom <= 0f || left >= getWidth() || top >= getHeight()) {
            drawRect.setEmpty();
            return;
        }
        drawRect.set(left, top, right, bottom);
        // Keep oversized merged or heavily padded layers bounded by the display.
        if (drawRect.width() > getWidth() || drawRect.height() > getHeight()) {
            drawRect.intersect(0, 0, getWidth(), getHeight());
        }
    }

    private void drawEffect(
            Canvas canvas,
            RectF rect,
            int stableId,
            CensorAppearance.Type type,
            int intensity) {
        switch (type) {
            case PIXELATE:
                if (!drawPixelatedFrame(canvas, rect, intensity)) drawSolid(canvas, rect, intensity);
                break;
            case BLUR:
                if (!drawBlurredFrame(canvas, rect, intensity)
                        && !drawPixelatedFrame(canvas, rect, intensity)) drawSolid(canvas, rect, intensity);
                break;
            case CUSTOM:
                if (!drawCustom(canvas, rect, stableId)) drawSolid(canvas, rect, intensity);
                break;
            case STATIC:
                drawStatic(canvas, rect, stableId, intensity);
                break;
            case GLITCH:
                drawGlitch(canvas, rect, stableId, intensity);
                break;
            case TAPE:
                drawTape(canvas, rect, stableId, intensity);
                break;
            case ERROR_POPUP:
                drawErrorPopup(canvas, rect);
                break;
            case BOX:
            default:
                drawSolid(canvas, rect, intensity);
                break;
        }
    }

    private void drawSolid(Canvas canvas, RectF rect, int intensity) {
        fill.setShader(null);
        fill.setColor(appearance.getEffectPalette().first());
        fill.setAlpha(255);
        canvas.drawRoundRect(rect, dp(8), dp(8), fill);
    }

    private boolean drawPixelatedFrame(Canvas canvas, RectF rect, int intensity) {
        if (!prepareSourceRect(rect)) return false;
        int clamped = Math.max(1, Math.min(100, intensity));
        int minimum = Math.max(1, Math.min(sourceRect.width(), sourceRect.height()));
        float fraction = (clamped - 1) / 99f;
        int minimumBlock = Math.max(3, Math.round(minimum * .025f));
        int maximumBlock = Math.max(minimumBlock + 1, Math.round(minimum * .45f));
        int block = Math.max(2, Math.min(minimum,
                Math.round(minimumBlock + (maximumBlock - minimumBlock)
                        * fraction * fraction)));
        int smallWidth = Math.min(192, Math.max(1,
                (int) Math.ceil(sourceRect.width() / (float) block)));
        int smallHeight = Math.min(192, Math.max(1,
                (int) Math.ceil(sourceRect.height() / (float) block)));
        ensureScratch(smallWidth, smallHeight);
        scratchRect.set(0, 0, smallWidth, smallHeight);
        effectCanvas.drawBitmap(frame, sourceRect, scratchRect, filteredPaint);
        canvas.drawBitmap(effectScratch, scratchRect, rect, nearestPaint);
        return true;
    }

    private boolean drawBlurredFrame(Canvas canvas, RectF rect, int intensity) {
        if (!prepareSourceRect(rect)) return false;
        int clamped = Math.max(1, Math.min(100, intensity));
        int divisor = Math.max(2, Math.round(2 + (clamped - 1) / 99f * 18f));
        int smallWidth = Math.min(192, Math.max(1, sourceRect.width() / divisor));
        int smallHeight = Math.min(192, Math.max(1, sourceRect.height() / divisor));
        ensureScratch(smallWidth, smallHeight);
        scratchRect.set(0, 0, smallWidth, smallHeight);
        effectCanvas.drawBitmap(frame, sourceRect, scratchRect, filteredPaint);
        canvas.drawBitmap(effectScratch, scratchRect, rect, filteredPaint);
        return true;
    }

    private void ensureScratch(int width, int height) {
        if (effectScratch != null && !effectScratch.isRecycled()
                && effectScratch.getWidth() >= width && effectScratch.getHeight() >= height) return;
        if (effectScratch != null && !effectScratch.isRecycled()) effectScratch.recycle();
        effectScratch = Bitmap.createBitmap(Math.max(1, width), Math.max(1, height),
                Bitmap.Config.ARGB_8888);
        effectCanvas = new Canvas(effectScratch);
    }

    private boolean drawCustom(Canvas canvas, RectF rect, int stableId) {
        CustomImagePool.PreparedImage prepared = artworkDraw == null ? null : artworkDraw.imageFor(stableId);
        Bitmap bitmap = prepared == null ? null : prepared.bitmap();
        if (bitmap == null || bitmap.isRecycled()) return false;
        Rect source = prepared.cropFor(rect.width() / Math.max(1f, rect.height()));
        canvas.drawBitmap(bitmap, source, rect, bitmapPaint);
        return true;
    }

    private void drawStatic(Canvas canvas, RectF rect, int stableId, int intensity) {
        long tick = activeRenderTimeMillis / 90L;
        if (noiseBitmap == null) {
            noiseBitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888);
            noisePixels = new int[128 * 128];
        }
        if (noiseTick != tick) {
            int clamped = Math.max(1, Math.min(100, intensity));
            float contrast = .35f + clamped / 100f * .65f;
            long seed = tick * 6364136223846793005L + stableId * 1103515245L;
            for (int index = 0; index < noisePixels.length; index++) {
                seed = seed * 6364136223846793005L + 1442695040888963407L;
                int raw = (int) ((seed >>> 56) & 0xff);
                int value = Math.max(0, Math.min(255,
                        Math.round(128 * (1f - contrast) + raw * contrast)));
                noisePixels[index] = blendColor(appearance.getEffectPalette().first(),
                        appearance.getEffectPalette().second(), value / 255f);
            }
            noiseBitmap.setPixels(noisePixels, 0, 128, 0, 0, 128, 128);
            noiseTick = tick;
        }
        int cell = Math.max(2, Math.min(7, 7 - Math.max(1, Math.min(100, intensity)) / 20));
        int cellsWide = Math.min(128, Math.max(1, (int) Math.ceil(rect.width() / cell)));
        int cellsHigh = Math.min(128, Math.max(1, (int) Math.ceil(rect.height() / cell)));
        effectSourceRect.set(0, 0, cellsWide, cellsHigh);
        canvas.drawBitmap(noiseBitmap, effectSourceRect, rect, nearestPaint);
        fill.setShader(null);
        fill.setColor(appearance.getEffectPalette().first());
        fill.setAlpha(70);
        float scanline = Math.max(4, cell * 2f);
        for (float y = rect.top; y < rect.bottom; y += scanline) {
            canvas.drawRect(rect.left, y, rect.right, Math.min(rect.bottom, y + 1f), fill);
        }
    }

    private void drawGlitch(Canvas canvas, RectF rect, int stableId, int intensity) {
        if (!prepareSourceRect(rect)) {
            drawStatic(canvas, rect, stableId, intensity);
            return;
        }
        int save = canvas.save();
        canvas.clipRect(rect);
        fill.setShader(null);
        fill.setColor(Color.rgb(7, 5, 12));
        fill.setAlpha(255);
        canvas.drawRect(rect, fill);
        float strength = Math.max(1, Math.min(100, intensity)) / 100f;
        float shift = Math.max(3f, (.05f + .10f * strength) * rect.width());
        effectRect.set(rect);
        effectRect.offset(-shift, 0);
        canvas.drawBitmap(frame, sourceRect, effectRect, cyanShiftPaint);
        effectRect.set(rect);
        effectRect.offset(shift, 0);
        canvas.drawBitmap(frame, sourceRect, effectRect, redShiftPaint);
        int bands = Math.max(6, Math.round(8 + strength * 10));
        int sourceBandHeight = Math.max(3, sourceRect.height() / 11);
        long tick = activeRenderTimeMillis / 90L;
        for (int band = 0; band < bands; band++) {
            int available = Math.max(1, sourceRect.height() - sourceBandHeight);
            int sourceTop = sourceRect.top + hashInt(
                    tick + stableId * 131L + band * 31L) % available;
            int sourceBottom = Math.min(sourceRect.bottom, sourceTop + sourceBandHeight);
            float topRatio = (sourceTop - sourceRect.top) / (float) sourceRect.height();
            float bottomRatio = (sourceBottom - sourceRect.top) / (float) sourceRect.height();
            float offset = ((band % 3) - 1) * shift;
            bandSourceRect.set(sourceRect.left, sourceTop, sourceRect.right, sourceBottom);
            bandRect.set(rect.left + offset, rect.top + rect.height() * topRatio,
                    rect.right + offset, rect.top + rect.height() * bottomRatio);
            canvas.drawBitmap(frame, bandSourceRect, bandRect, bitmapPaint);
            fill.setColor(appearance.getEffectPalette().third());
            fill.setAlpha(175);
            canvas.drawRect(rect.left, bandRect.top, rect.right, bandRect.bottom, fill);
        }
        canvas.restoreToCount(save);
    }

    private void drawTape(Canvas canvas, RectF rect, int stableId, int intensity) {
        int save = canvas.save();
        canvas.clipRect(rect);
        if (prepareSourceRect(rect)) {
            bitmapPaint.setAlpha(70);
            canvas.drawBitmap(frame, sourceRect, rect, bitmapPaint);
            bitmapPaint.setAlpha(255);
        }
        fill.setShader(null);
        fill.setColor(appearance.getEffectPalette().first());
        fill.setAlpha(210);
        canvas.drawRect(rect, fill);
        float spacing = Math.max(16f, Math.min(52f,
                50f - Math.max(1, Math.min(100, intensity)) * .25f));
        float shift = (activeRenderTimeMillis / 25f + stableId * 7f) % spacing;
        tapeRedPaint.setStrokeWidth(Math.max(5f, spacing / 3f));
        tapeYellowPaint.setStrokeWidth(Math.max(3f, spacing / 5f));
        float rise = rect.height() * .45f;
        for (float x = rect.left - rect.width(); x < rect.right + rect.width(); x += spacing) {
            canvas.drawLine(x + shift, rect.bottom, x + shift + rise, rect.top, tapeRedPaint);
        }
        for (float x = rect.left - rect.width() + spacing / 2f;
             x < rect.right + rect.width(); x += spacing) {
            canvas.drawLine(x + shift, rect.bottom, x + shift + rise, rect.top, tapeYellowPaint);
        }
        canvas.restoreToCount(save);
    }

    private void drawErrorPopup(Canvas canvas, RectF rect) {
        lockpad.draw(canvas, rect, appearance.getEffectPalette(), activeRenderTimeMillis);
    }

    private static long mix(long seed) {
        long first = (seed ^ (seed >>> 33)) * -49064778989728563L;
        long second = (first ^ (first >>> 33)) * -4265267296055464877L;
        return second ^ (second >>> 33);
    }

    private static int hashInt(long seed) {
        return (int) (mix(seed) & 0x7fffffffL);
    }

    private static int blendColor(int from, int to, float fraction) {
        float value = Math.max(0f, Math.min(1f, fraction));
        return Color.rgb(
                Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * value),
                Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * value),
                Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * value));
    }

    private void drawBorder(Canvas canvas, RectF rect) {
        if (rect.isEmpty()) return;
        border.setStrokeWidth(dp(2));
        border.setShader(null);
        border.setColor(appearance.getBorderColor());
        border.setAlpha(255);
        long animationTime = borderAnimationTimeOverride >= 0L
                ? borderAnimationTimeOverride : activeRenderTimeMillis;
        float phase = appearance.isAnimateBorder()
                ? (animationTime % 4000L) / 4000f * 360f : 0f;
        int save = canvas.save();
        canvas.clipRect(rect);
        switch (appearance.getBorderEffect()) {
            case GLOW:
                for (int step = 4; step >= 1; step--) {
                    border.setStrokeWidth(dp(2 + step * 2));
                    border.setAlpha(30 + step * 12);
                    drawShape(canvas, rect, border);
                }
                border.setStrokeWidth(dp(2));
                border.setAlpha(255);
                break;
            case GRADIENT:
                LinearGradient gradient = new LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
                        appearance.getGradientStart(), appearance.getGradientEnd(), Shader.TileMode.CLAMP);
                borderShaderMatrix.setRotate(phase, rect.centerX(), rect.centerY());
                gradient.setLocalMatrix(borderShaderMatrix);
                border.setShader(gradient);
                break;
            case RAINBOW:
                SweepGradient rainbow = new SweepGradient(rect.centerX(), rect.centerY(),
                        new int[]{Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN,
                                Color.BLUE, Color.MAGENTA, Color.RED}, null);
                borderShaderMatrix.setRotate(phase, rect.centerX(), rect.centerY());
                rainbow.setLocalMatrix(borderShaderMatrix);
                border.setShader(rainbow);
                break;
            case CLASSIC:
            default:
                break;
        }
        drawShape(canvas, rect, border);
        canvas.restoreToCount(save);
        border.setShader(null);
        border.setAlpha(255);
    }

    private void drawShape(Canvas canvas, RectF rect, Paint paint) {
        if (appearance.isReverseMode()
                && "ellipse".equals(appearance.getReverseCutoutShape())) canvas.drawOval(rect, paint);
        else if (appearance.isReverseMode()
                && "rounded".equals(appearance.getReverseCutoutShape())) {
            canvas.drawRoundRect(rect, Math.min(rect.width(), rect.height()) * 0.22f,
                    Math.min(rect.width(), rect.height()) * 0.22f, paint);
        } else canvas.drawRoundRect(rect, dp(8), dp(8), paint);
    }

    /** Paints every label after every censor so no later box can bury earlier text. */
    private void drawOverlayLabels(Canvas canvas) {
        if (!appearance.isShowText()) return;
        labelPlacements.clear();
        float scaleX = (float) getWidth() / captureWidth;
        float scaleY = (float) getHeight() / captureHeight;
        float ageMs = renderAgeMillis();
        for (RenderTrackSnapshot track : tracks) {
            if (suppressedPersonDecorations.contains(track.id())) continue;
            BBox predicted = visualBox(track, ageMs);
            setTrackRect(track, predicted, scaleX, scaleY,
                    "text_smut".equals(track.category()),
                    renderContentOffsetX, renderContentOffsetY, worldSpaceTracks);
            addLabelPlacement(drawRect, track.id());
        }

        float textScaleX = (float) getWidth() / textCaptureWidth;
        float textScaleY = (float) getHeight() / textCaptureHeight;
        float textOffsetX = worldSpaceText ? renderContentOffsetX
                : textContentOffsetX + renderViewportLeadX;
        float textOffsetY = worldSpaceText ? renderContentOffsetY
                : textContentOffsetY + renderViewportLeadY;
        for (RenderTrackSnapshot track : textTracks) {
            setTrackRect(track, textBox(track), textScaleX, textScaleY, true,
                    textOffsetX, textOffsetY, worldSpaceText);
            addLabelPlacement(drawRect, track.id());
        }

        // Bands are below all glyphs. Even two overlapping censors can no longer cover one
        // another's label with their artwork or label background.
        fill.setShader(null);
        fill.setColor(Color.BLACK);
        fill.setAlpha(205);
        for (LabelPlacement placement : labelPlacements) {
            canvas.drawRoundRect(placement.band, dp(5), dp(5), fill);
        }
        for (LabelPlacement placement : labelPlacements) {
            resetLabelPaint();
            label.setTextSize(placement.textSize);
            int save = canvas.save();
            if (appearance.getType() == CensorAppearance.Type.ERROR_POPUP) {
                canvas.clipRect(placement.band);
            }
            canvas.drawText(placement.text, placement.x, placement.baseline, label);
            canvas.restoreToCount(save);
        }
    }

    private void addLabelPlacement(RectF source, int stableId) {
        if (source.width() < dp(32) || source.height() < dp(16)) return;
        RectF rect = new RectF(source);
        boolean lockpadLabel = appearance.getType() == CensorAppearance.Type.ERROR_POPUP;
        if (lockpadLabel) {
            LockpadArtwork.labelBounds(source, rect);
            if (rect.isEmpty()) return;
        }
        float maximumWidth = lockpadLabel ? rect.width() - dp(10)
                : Math.max(dp(18), rect.width() - dp(10));
        float minimumSize = dp(7);
        float heightFraction = lockpadLabel ? .60f : .20f;
        float maximumSize = Math.min(dp(14), Math.max(minimumSize, rect.height() * heightFraction));
        resetLabelPaint();
        label.setTextSize(minimumSize);
        if (lockpadLabel && (maximumWidth <= 0f
                || label.descent() - label.ascent() > rect.height())) return;
        String selected = CensorLabelLayout.selectPhrase(
                appearance.getPhrases(), stableId, maximumWidth, label::measureText);
        label.setTextSize(maximumSize);
        float measured = label.measureText(selected);
        float fittedSize = measured <= maximumWidth || measured <= 0f
                ? maximumSize : Math.max(minimumSize,
                maximumSize * maximumWidth / measured);
        label.setTextSize(fittedSize);
        String fitted = CensorLabelLayout.ellipsize(
                selected, maximumWidth, label::measureText);
        float bandHeight = Math.min(rect.height(),
                Math.max(dp(18), fittedSize * 1.65f));
        RectF band = new RectF(rect.left, rect.centerY() - bandHeight / 2f,
                rect.right, rect.centerY() + bandHeight / 2f);
        float baseline = rect.centerY() - (label.ascent() + label.descent()) / 2f;
        labelPlacements.add(new LabelPlacement(
                band, rect.centerX(), baseline, fittedSize, fitted));
    }

    private void resetLabelPaint() {
        label.setColor(getContext().getColor(R.color.text_primary));
        label.setTextSize(dp(11));
        label.setTextAlign(Paint.Align.CENTER);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setFakeBoldText(true);
        label.setShadowLayer(dp(2), 0, dp(1), Color.BLACK);
    }

    private boolean prepareSourceRect(RectF destination) {
        if (frame == null || frame.isRecycled() || getWidth() <= 0 || getHeight() <= 0) return false;
        if (!RenderCoordinates.canSample(activeEffectReference, bitmapReference)) return false;
        // The retained frame predates any compensated scroll. Sample the original source pixels
        // while drawing them at the translated destination so blur/pixelate/glitch remain stable.
        double biasX = activeEffectReference.correctionX(bitmapReference);
        double biasY = activeEffectReference.correctionY(bitmapReference);
        float sourceLeft = RenderCoordinates.source(destination.left, activeEffectOffsetX,
                sourceFrameOffsetX, activePredictionX, biasX);
        float sourceTop = RenderCoordinates.source(destination.top, activeEffectOffsetY,
                sourceFrameOffsetY, activePredictionY, biasY);
        float sourceRight = RenderCoordinates.source(destination.right, activeEffectOffsetX,
                sourceFrameOffsetX, activePredictionX, biasX);
        float sourceBottom = RenderCoordinates.source(destination.bottom, activeEffectOffsetY,
                sourceFrameOffsetY, activePredictionY, biasY);
        int left = Math.max(0, Math.min(frame.getWidth() - 1,
                Math.round(sourceLeft / getWidth() * frame.getWidth())));
        int top = Math.max(0, Math.min(frame.getHeight() - 1,
                Math.round(sourceTop / getHeight() * frame.getHeight())));
        int right = Math.max(left + 1, Math.min(frame.getWidth(),
                Math.round(sourceRight / getWidth() * frame.getWidth())));
        int bottom = Math.max(top + 1, Math.min(frame.getHeight(),
                Math.round(sourceBottom / getHeight() * frame.getHeight())));
        sourceRect.set(left, top, right, bottom);
        return true;
    }

    private boolean isAnimated() {
        return appearance.isShowBorder() && appearance.isAnimateBorder()
                || appearance.getType() == CensorAppearance.Type.STATIC
                || appearance.getType() == CensorAppearance.Type.GLITCH
                || appearance.getType() == CensorAppearance.Type.TAPE
                || appearance.getType() == CensorAppearance.Type.ERROR_POPUP;
    }

    private float renderAgeMillis() {
        return Math.max(0f, activeRenderTimeMillis - tracksPublishedAtMillis);
    }

    /** Called immediately after publishing the matching raw frame, on the main thread. */
    long beginPersonCoverage(List<Detection> selected, List<Detection> support,
            long capturedAt, long cameraX, long cameraY, int viewportWidth, int viewportHeight,
            RenderSourceReference reference) {
        removeRenderCallback(expirePersonCoverage);
        long now = SystemClock.uptimeMillis();
        long token = personCoverage.begin(liveTracks, selected, support, captureWidth, captureHeight,
                capturedAt, now, worldSpaceTracks, cameraX, cameraY,
                viewportWidth, viewportHeight, reference);
        schedulePersonCoverageExpiry(now);
        postInvalidateOnAnimation();
        return token;
    }

    boolean refinePersonCoverage(long token,
            List<com.subhub.app.detection.PersonBox> people) {
        boolean applied = personCoverage.refine(token, people, SystemClock.uptimeMillis());
        if (applied) {
            schedulePersonCoverageExpiry(SystemClock.uptimeMillis());
            postInvalidateOnAnimation();
        }
        return applied;
    }

    void clearPersonCoverage() {
        removeRenderCallback(expirePersonCoverage);
        personCoverage.clear();
        postInvalidateOnAnimation();
    }

    private void schedulePersonCoverageExpiry(long now) {
        removeRenderCallback(expirePersonCoverage);
        long delay = personCoverage.nextRefreshDelay(now);
        if (delay > 0L) postRenderDelayed(expirePersonCoverage, delay);
    }

    private void advancePersonFrame() {
        removeRenderCallback(expirePersonCoverage);
        personCoverage.advanceFrame();
    }

    private List<RenderTrackSnapshot> visualPaintOrder() {
        if (suppressedPersonDecorations.isEmpty()) return tracks;
        // Paint the enclosing owner last so a duplicate fill cannot erase its border.
        List<RenderTrackSnapshot> ordered = new ArrayList<>(tracks.size());
        for (RenderTrackSnapshot track : tracks) {
            if (suppressedPersonDecorations.contains(track.id())) ordered.add(track);
        }
        for (RenderTrackSnapshot track : tracks) {
            if (!suppressedPersonDecorations.contains(track.id())) ordered.add(track);
        }
        return ordered;
    }

    private void updatePersonDecorations() {
        suppressedPersonDecorations = Collections.emptySet();
        if (appearance.isReverseMode() || !personCoverage.hasActiveCoverage(activeRenderTimeMillis)) return;
        List<BBox> base = new ArrayList<>(tracks.size());
        List<BBox> expanded = new ArrayList<>(tracks.size());
        float age = renderAgeMillis();
        for (RenderTrackSnapshot track : tracks) {
            BBox box = baseVisualBox(track, age);
            base.add(box);
            expanded.add(expandVisualBox(track, box));
        }
        suppressedPersonDecorations = PersonDecorationLayout.suppressed(tracks, base, expanded);
    }

    private BBox visualBox(RenderTrackSnapshot track, float ageMs) {
        return expandVisualBox(track, baseVisualBox(track, ageMs));
    }

    private BBox expandVisualBox(RenderTrackSnapshot track, BBox current) {
        return personCoverage.expand(track, current,
                worldSpaceTracks ? visualLayout.memberIds(track.id()) : Collections.emptyList(),
                activeRenderTimeMillis);
    }

    private BBox baseVisualBox(RenderTrackSnapshot track, float ageMs) {
        if (usesContinuousSteering()) {
            BBox steered = visualSteering.position(
                    track.id(), captureWidth, captureHeight, activeRenderTimeMillis);
            if (steered != null) return track.preserveGroupCoverage(steered);
        }
        return track.predict(ageMs, maxExtrapolationMs);
    }

    private BBox textBox(RenderTrackSnapshot track) {
        if (usesContinuousSteering()) {
            BBox steered = textSteering.position(
                    track.id(), textCaptureWidth, textCaptureHeight, activeRenderTimeMillis);
            if (steered != null) return steered;
        }
        return track.box();
    }

    private boolean usesContinuousSteering() {
        // Accessibility owns viewport movement and disables raw detector extrapolation. Its
        // geometry corrections still need persistent display-time steering. MediaProjection keeps
        // its existing velocity-prediction path until it receives a separately profiled pass.
        return maxExtrapolationMs <= 0.01f;
    }

    private boolean hasActiveSteering(long nowMillis) {
        return usesContinuousSteering()
                && (visualSteering.isAnimating(nowMillis)
                || textSteering.isAnimating(nowMillis));
    }

    private boolean hasActivePrediction(long nowMillis) {
        float ageMs = nowMillis - tracksPublishedAtMillis;
        if (ageMs >= maxExtrapolationMs) return false;
        for (RenderTrackSnapshot track : tracks) {
            if (track.canPredict(ageMs, maxExtrapolationMs)) return true;
        }
        return false;
    }

    private void scheduleNextFrame(long nowMillis) {
        if (!dependencies.open() || frameCallbackPosted || !isAttachedToWindow()
                || tracks.isEmpty() && textTracks.isEmpty()
                || (!isAnimated() && !hasActivePrediction(nowMillis)
                && !viewportMotion.isAnimating(nowMillis)
                && !hasActiveSteering(nowMillis)
                && !motionDrawPending)) return;
        frameCallbackPosted = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            postExpectedPresentationCallback(++frameCallbackGeneration);
        } else {
            if (!dependencies.tracksNativeRetirement()) Choreographer.getInstance().postFrameCallback(frameCallback);
            else dependencies.callbacks.<Long>dispatch(frameCallback, value -> deliverFrameCallback(() -> frameCallback.doFrame(value)), callback -> {
                Choreographer.getInstance().postFrameCallback(callback::accept); return true;
            });
        }
    }

    @SuppressLint("NewApi")
    private void postExpectedPresentationCallback(long generation) {
        java.util.function.Consumer<Choreographer.FrameData> action = vsyncData -> {
            if (!frameCallbackPosted || generation != frameCallbackGeneration) return;
            frameCallbackPosted = false;
            onAnimationFrame(vsyncData.getPreferredFrameTimeline()
                    .getExpectedPresentationTimeNanos() / 1_000_000L);
        };
        if (!dependencies.tracksNativeRetirement()) Choreographer.getInstance().postVsyncCallback(action::accept);
        else dependencies.callbacks.<Choreographer.FrameData>dispatch(frameCallback, value -> deliverFrameCallback(() -> action.accept(value)), callback -> {
            Choreographer.getInstance().postVsyncCallback(callback::accept); return true;
        });
    }

    private void onAnimationFrame(long frameTimeMillis) {
        notePresentationFrame(frameTimeMillis);
        // Keep sampling through a capped forecast. Only the animation's own invalidation
        // is optional; publication, tap refresh and expiry still dirty the view directly.
        if (canHoldMotionFrame(Math.max(frameTimeMillis, SystemClock.uptimeMillis()))) {
            scrollMotionDiagnostics.heldAnimationTick();
        } else {
            invalidate();
        }
        scheduleNextFrame(frameTimeMillis);
    }

    boolean canHoldMotionFrame(long time) {
        if (motionDrawPending || !motionAnimationWasActive || !usesContinuousSteering()
                || appearance.getType() != CensorAppearance.Type.BOX || isAnimated()
                || viewportMotion.isMeasuredPresentationMode() || !viewportMotion.isAnimating(time)
                || personCoverage.hasActiveCoverage(activeRenderTimeMillis)) return false;
        ViewportMotion.Position pose = viewportMotion.position(time);
        return pose.x == renderContentOffsetX && pose.y == renderContentOffsetY
                && visualSteering.atTargets() && textSteering.atTargets();
    }

    private void notePresentationFrame(long frameTimeMillis) {
        long delta = lastPresentationFrameTimeMillis <= 0L
                ? 0L : frameTimeMillis - lastPresentationFrameTimeMillis;
        renderTickMillis = delta > 0L && delta <= 50L ? delta : 0L;
        lastPresentationFrameTimeMillis = frameTimeMillis;
        presentationFrameTimeMillis = frameTimeMillis;
    }

    private void noteMotionInput(String source, float dx, float dy, boolean forceTrace) {
        long now = SystemClock.uptimeMillis();
        lastSceneSampleMillis = -1L;
        motionSequence++;
        motionInputUptime = now;
        // An empty scene still advances both cameras, but owns no future draw.
        motionDrawPending = !tracks.isEmpty() || !textTracks.isEmpty();
        if ((forceTrace || now - lastMotionTraceInputUptime >= MOTION_TRACE_INTERVAL_MS)
                && dependencies.motionTracing()) {
            lastMotionTraceInputUptime = now;
            dependencies.trace(MOTION_TAG, "INPUT seq=" + motionSequence + " source=" + source
                    + " dx=" + Math.round(dx) + " dy=" + Math.round(dy)
                    + " prediction="
                    + Math.round(viewportMotion.predictionAmplitude().x) + ','
                    + Math.round(viewportMotion.predictionAmplitude().y)
                    + " predictionPeakMs=" + viewportMotion.predictionPeakMillis()
                    + " visualCount=" + tracks.size() + " textCount=" + textTracks.size());
        }
    }

    private void traceRenderedMotion(boolean animationActive) {
        boolean drawn = motionDrawPending;
        boolean settled = motionAnimationWasActive && !animationActive;
        motionDrawPending = false;
        motionAnimationWasActive = animationActive;
        if ((!drawn && !settled) || !dependencies.motionTracing()) return;
        long now = SystemClock.uptimeMillis();
        long presentationTime = activeRenderTimeMillis;
        if (drawn) {
            dependencies.trace(MOTION_TAG, "DRAW seq=" + motionSequence + " inputToDrawMs="
                    + Math.max(0L, now - motionInputUptime)
                    + " drawClock=uptime inputToPresentationMs="
                    + Math.max(0L, presentationTime - motionInputUptime) + " visual="
                    + Math.round(renderContentOffsetX) + ',' + Math.round(renderContentOffsetY)
                    + " text=" + Math.round(textContentOffsetX + renderViewportLeadX) + ','
                    + Math.round(textContentOffsetY + renderViewportLeadY)
                    + " viewportLead=" + Math.round(renderViewportLeadX) + ','
                    + Math.round(renderViewportLeadY)
                    + " renderTickMs=" + renderTickMillis);
        }
        if (settled) {
            dependencies.trace(MOTION_TAG, "SETTLED seq=" + motionSequence + " inputToSettledMs="
                    + Math.max(0L, now - motionInputUptime)
                    + " visual=" + Math.round(renderContentOffsetX) + ','
                    + Math.round(renderContentOffsetY));
        }
    }

    private void stopFrameCallback() {
        if (!frameCallbackPosted) return;
        frameCallbackGeneration++;
        if (dependencies.tracksNativeRetirement()) dependencies.callbacks.cancel(frameCallback);
        else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Choreographer.getInstance().removeFrameCallback(frameCallback);
        }
        frameCallbackPosted = false;
    }

    private void removeRenderCallback(Runnable action) {
        if (dependencies.tracksNativeRetirement()) dependencies.callbacks.cancel(action);
        else removeCallbacks(action);
    }

    private void deliverFrameCallback(Runnable action) {
        if (!dependencies.tryNormal(action)) {
            frameCallbackPosted = false; // This native delivery was consumed; retain fresh demand.
            dependencies.deferRendering();
        }
    }

    private boolean postRenderDelayed(Runnable action, long delay) {
        if (!dependencies.tracksNativeRetirement()) return postDelayed(action, delay);
        return dependencies.callbacks.dispatch(action, ignored -> {
            if (!dependencies.tryNormal(action)) {
                // Delivery consumed this wake. A reconciled draw must be able to rearm it.
                if (action == refreshDisplayedTapGeometry) tapRefreshDue = 0;
                dependencies.deferRendering();
            }
        }, callback -> renderCallbacks.postDelayed(() -> callback.accept(null), delay));
    }

    void release() { release(true); }

    private void release(boolean terminal) {
        try { releaseResources(terminal); }
        catch (RuntimeException | Error uncertain) { dependencies.cleanupUncertain(); throw uncertain; }
    }

    private void releaseResources(boolean terminal) {
        if (terminal && dependencies.tracksNativeRetirement()) dependencies.close();
        tapTracker.clearDisplayed(this);
        cancelTapRefresh();
        clearPersonCoverage();
        stopFrameCallback();
        releaseFrame();
        if (mayRecycleViewBitmap() && effectScratch != null && !effectScratch.isRecycled()) effectScratch.recycle();
        effectScratch = null;
        effectCanvas = null;
        if (mayRecycleViewBitmap() && noiseBitmap != null && !noiseBitmap.isRecycled()) noiseBitmap.recycle();
        noiseBitmap = null;
        noisePixels = null;
        if (terminal) customImages.close();
        else dependencies.transientArtworkRetirement();
        visualSteering.clear();
        textSteering.clear();
        visualLayout.clear();
        visualReferences.clear();
        textReferences.clear();
        measuredOrigin = null;
        currentRenderReference = RenderSourceReference.UNKNOWN;
        bitmapReference = RenderSourceReference.UNKNOWN;
        solidRenderLayers.clear();
    }

    private void releaseFrame() {
        Bitmap owned = frame;
        Runnable release = frameRelease;
        frame = null;
        frameRelease = null;
        if (owned == null || owned.isRecycled()) return;
        if (release != null) release.run();
        else if (mayRecycleViewBitmap()) owned.recycle();
    }

    private boolean mayRecycleViewBitmap() {
        return !dependencies.nativeRetiring() && !(dependencies.ordinaryAccessibility() && nativeHardwareDrawSeen);
    }

    @Override
    protected void onAttachedToWindow() {
        nativeAttachDepth++;
        nativeAttachSequence = Math.addExact(nativeAttachSequence, 1);
        if (dependencies.nativeRetiring()) nativeAttachAfterSeal = true;
        try {
            super.onAttachedToWindow();
            if (nativeAttachSequence > 1 && dependencies.ordinaryAccessibility() && dependencies.open()
                    && appearance.getType() == CensorAppearance.Type.CUSTOM) {
                dependencies.appearanceChanged(this::postInvalidate);
            }
            scheduleNextFrame(SystemClock.uptimeMillis());
        }
        finally { nativeAttachDepth--; }
    }

    @Override
    protected void onDetachedFromWindow() {
        nativeDetachDepth++; boolean returned = false;
        try {
            if (dependencies.nativeRetiring()) {
                // Detach precedes RenderThread destruction. Only fence/unpublish here; the fresh
                // removal call must actually return before terminal resource references retire.
                tapTracker.clearDisplayed(this); cancelTapRefresh(); stopFrameCallback();
            } else {
                // Existing same-owner transient detach/re-attach semantics remain unchanged.
                release(!dependencies.tracksNativeRetirement() || !dependencies.open());
            }
            super.onDetachedFromWindow(); returned = true;
        } finally {
            nativeDetachDepth--;
            if (returned) nativeDetachedSequence = nativeAttachSequence;
        }
    }
    boolean nativeWindowCallbacksRetired() {
        return nativeAttachDepth == 0 && nativeDetachDepth == 0 && !nativeAttachAfterSeal
                && nativeDetachedSequence == nativeAttachSequence;
    }
    long nativeAttachSequence() { return nativeAttachSequence; }
    boolean neverHadNativeWindowOrDraw() { return nativeAttachSequence == 0 && !nativeHardwareDrawSeen; }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (tapTracker != null && !isShown()) {
            tapTracker.clearDisplayed(this);
            cancelTapRefresh();
        }
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (tapTracker != null && visibility != VISIBLE) {
            tapTracker.clearDisplayed(this);
            cancelTapRefresh();
        }
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private static final class SolidRenderLayer {
        private final RenderNode node;
        private final int width;
        private final int height;

        private final boolean decorations;

        private SolidRenderLayer(RenderNode node, int width, int height, boolean decorations) {
            this.node = node;
            this.width = width;
            this.height = height;
            this.decorations = decorations;
        }
    }

    private static final class LabelPlacement {
        private final RectF band;
        private final float x;
        private final float baseline;
        private final float textSize;
        private final String text;

        private LabelPlacement(
                RectF band,
                float x,
                float baseline,
                float textSize,
                String text) {
            this.band = band;
            this.x = x;
            this.baseline = baseline;
            this.textSize = textSize;
            this.text = text;
        }
    }
}
