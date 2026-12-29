package com.subhub.app.service;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;

import java.util.ArrayList;
import java.util.List;

/** Maps a window screenshot to the display-normalized basis used by the tracker and overlay.
 * The detector still sees the unmodified window. Native text already uses display coordinates. */
record CaptureViewport(int left, int top, int width, int height, int displayWidth, int displayHeight) {
    static final CaptureViewport FULL = new CaptureViewport(0, 0, 1, 1, 1, 1);

    /** Screen placement is available before the first buffer, including native text startup. */
    record Basis(int width, int height, CaptureViewport projection, ForegroundWindowResolver.Candidate owner) {
        static final Basis EMPTY = new Basis(1, 1, FULL, null);

        private static boolean placed(ForegroundWindowResolver.Candidate window) {
            return window != null && window.windowId >= 0
                    && window.right > window.left && window.bottom > window.top;
        }

        Basis observe(ForegroundWindowResolver.Candidate next) {
            return placed(owner) || !placed(next) ? this : new Basis(width, height, projection, next);
        }

        Basis captured(int w, int h, CaptureViewport mapping, ForegroundWindowResolver.Candidate source) {
            return new Basis(w, h, mapping, placed(source) ? source : owner);
        }

        boolean moved(ForegroundWindowResolver.Candidate next) {
            // The active-root fallback identifies an app without reporting a rectangle.
            // Missing bounds and changes of focus/layer are not evidence of movement.
            return placed(owner) && placed(next) && owner.windowId == next.windowId
                    && owner.packageName.equals(next.packageName)
                    && (owner.left != next.left || owner.top != next.top
                    || owner.right != next.right || owner.bottom != next.bottom);
        }
    }

    static CaptureViewport resolve(int left, int top, int right, int bottom, int width, int height,
            int displayWidth, int displayHeight) {
        if (width <= 0 || height <= 0) return null;
        if (width == displayWidth && height == displayHeight) return FULL;
        if (left < 0 || top < 0 || right > displayWidth || bottom > displayHeight
                || right - left != width || bottom - top != height) return null;
        return new CaptureViewport(left, top, width, height, displayWidth, displayHeight);
    }

    /** Full-display pixels need no inset. A crop needs the same placement at both endpoints. */
    static CaptureViewport window(ForegroundWindowResolver.Candidate owner,
            int windowId, String packageName, int width, int height, int displayWidth, int displayHeight,
            java.util.function.BooleanSupplier placementUnchanged) {
        if (owner == null || windowId < 0 || owner.windowId != windowId
                || owner.packageName.isEmpty() || !owner.packageName.equals(packageName)) return null;
        CaptureViewport viewport = resolve(owner.left, owner.top, owner.right, owner.bottom,
                width, height, displayWidth, displayHeight);
        if (viewport == null || viewport == FULL) return viewport;
        return placementUnchanged.getAsBoolean() ? viewport : null;
    }

    BBox map(BBox box) {
        if (this == FULL) return box;
        int x = (int) Math.floor((left + (double) box.getX()) * width / displayWidth);
        int y = (int) Math.floor((top + (double) box.getY()) * height / displayHeight);
        int right = (int) Math.ceil((left + (double) box.getRight()) * width / displayWidth);
        int bottom = (int) Math.ceil((top + (double) box.getBottom()) * height / displayHeight);
        return new BBox(x, y, right - x, bottom - y);
    }

    // Coverage can round outward. A miss can only contradict pixels strictly
    // inside the inspected crop, so round the evidence in the other direction.
    BBox inspected(BBox box) {
        if (this == FULL) return box;
        int x = (int) Math.ceil((left + (double) box.getX()) * width / displayWidth);
        int y = (int) Math.ceil((top + (double) box.getY()) * height / displayHeight);
        int right = (int) Math.floor((left + (double) box.getRight()) * width / displayWidth);
        int bottom = (int) Math.floor((top + (double) box.getBottom()) * height / displayHeight);
        return new BBox(x, y, right - x, bottom - y);
    }

    List<Detection> map(List<Detection> detections) {
        if (this == FULL || detections.isEmpty()) return detections;
        List<Detection> mapped = new ArrayList<>(detections.size());
        for (Detection d : detections) {
            Detection copy = new Detection(d.getClassName(), d.getCategory(), d.getConfidence(),
                    map(d.getBox()), d.isNsfw(), d.isExposed(), d.getSource(), d.getGeometryQuality(),
                    d.getAnchorKey()).withRenderSourceReference(d.getRenderSourceReference());
            copy.setTrackId(d.getTrackId());
            mapped.add(copy);
        }
        return mapped;
    }

    /** Takes ownership of model-sized effect pixels only after inference. */
    Bitmap alignEffect(Bitmap pixels) {
        if (pixels == null || this == FULL) return pixels;
        try {
            int w = pixels.getWidth(), h = pixels.getHeight();
            Bitmap aligned = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            try {
                float sx = (float) w / displayWidth, sy = (float) h / displayHeight;
                new Canvas(aligned).drawBitmap(pixels, null,
                        new RectF(left * sx, top * sy, (left + width) * sx, (top + height) * sy),
                        new Paint(Paint.FILTER_BITMAP_FLAG));
                return aligned;
            } catch (RuntimeException | Error failure) {
                aligned.recycle();
                throw failure;
            }
        } finally {
            pixels.recycle();
        }
    }
}
