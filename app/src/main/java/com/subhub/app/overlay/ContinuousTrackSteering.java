package com.subhub.app.overlay;

import com.subhub.app.detection.BBox;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Persistent display-time geometry steering keyed by stable tracker identity.
 *
 * <p>Detector publications update measured targets; they never replace the currently displayed
 * geometry. Viewport prediction is deliberately handled only by {@link ViewportMotion}. A second
 * predictor here used to push boxes beyond detector geometry and then pull them back, creating the
 * conspicuous late "prettier pass" even after the page had stopped.</p>
 */
final class ContinuousTrackSteering {
    private static final float POSITION_RESPONSE_TIME_MS = 30f;
    private static final float SIZE_RESPONSE_TIME_MS = 36f;
    private static final float POSITION_EPSILON = 0.0004f;
    private static final float SIZE_EPSILON = 0.0003f;

    private final Map<Integer, State> states = new HashMap<>();

    /** A reflow owns its new extent immediately. Translation still follows the display clock. */
    void updateTextTarget(int id, BBox box, int width, int height, long nowMillis) {
        BBox drawn = position(id, width, height, nowMillis);
        if (drawn == null || drawn.getRight() <= box.getX() || box.getRight() <= drawn.getX()
                || drawn.getBottom() <= box.getY() || box.getBottom() <= drawn.getY()) {
            forget(id);
            updateTarget(id, box, width, height, nowMillis, false);
            return;
        }

        // Compare successive observations, not the intermediate pixels of a moving caption.
        State state = states.get(id);
        boolean resizeX = anchoredResize(state.targetCenterX, state.targetWidth,
                width, box.getX(), box.getWidth());
        boolean resizeY = anchoredResize(state.targetCenterY, state.targetHeight,
                height, box.getY(), box.getHeight());
        updateTarget(id, box, width, height, nowMillis, false);
        if (resizeX) {
            state.currentCenterX = state.targetCenterX;
            state.currentWidth = state.targetWidth;
        }
        if (resizeY) {
            state.currentCenterY = state.targetCenterY;
            state.currentHeight = state.targetHeight;
        }
    }

    private static boolean anchoredResize(float center, float extent, int dimension, int start, int size) {
        int pixels = Math.max(1, dimension);
        int priorSize = Math.max(1, Math.round(extent * pixels));
        if (priorSize == size) return false;
        int priorStart = Math.round(center * pixels - priorSize * .5f);
        long shift = (long) start - priorStart;
        long change = (long) size - priorSize;
        // A centered line can alternate between odd and even pixel sizes.
        return shift == 0 || shift + change == 0 || Math.abs(2 * shift + change) <= 1;
    }

    void updateTarget(
            int id,
            BBox box,
            int sourceWidth,
            int sourceHeight,
            long nowMillis,
            boolean unusedPredictMotion) {
        if (box == null) return;
        float width = Math.max(1, sourceWidth);
        float height = Math.max(1, sourceHeight);
        float targetWidth = box.getWidth() / width;
        float targetHeight = box.getHeight() / height;
        float targetCenterX = (box.getX() + box.getWidth() * 0.5f) / width;
        float targetCenterY = (box.getY() + box.getHeight() * 0.5f) / height;
        State state = states.get(id);
        if (state == null) {
            states.put(id, new State(targetCenterX, targetCenterY,
                    targetWidth, targetHeight, nowMillis));
            return;
        }
        state.updateTarget(targetCenterX, targetCenterY, targetWidth, targetHeight, nowMillis);
    }

    BBox position(int id, int sourceWidth, int sourceHeight, long nowMillis) {
        State state = states.get(id);
        if (state == null) return null;
        state.advance(nowMillis);
        int width = Math.max(1, sourceWidth);
        int height = Math.max(1, sourceHeight);
        int boxWidth = Math.max(1, Math.round(state.currentWidth * width));
        int boxHeight = Math.max(1, Math.round(state.currentHeight * height));
        int x = Math.round(state.currentCenterX * width - boxWidth * 0.5f);
        int y = Math.round(state.currentCenterY * height - boxHeight * 0.5f);
        return new BBox(x, y, boxWidth, boxHeight);
    }

    void offsetAll(float normalizedDx, float normalizedDy, long nowMillis) {
        if (normalizedDx == 0f && normalizedDy == 0f) return;
        for (State state : states.values()) {
            state.advance(nowMillis);
            state.currentCenterX += normalizedDx;
            state.currentCenterY += normalizedDy;
            state.targetCenterX += normalizedDx;
            state.targetCenterY += normalizedDy;
        }
    }

    void retain(Set<Integer> activeIds) {
        states.keySet().retainAll(activeIds);
    }

    void clear() {
        states.clear();
    }

    void forget(int id) { states.remove(id); }

    boolean isAnimating(long nowMillis) {
        for (State state : states.values()) {
            state.advance(nowMillis);
            if (state.isAnimating()) return true;
        }
        return false;
    }

    /** A display callback may check for remaining work without advancing the next draw. */
    boolean atTargets() {
        for (State state : states.values()) {
            if (state.currentCenterX != state.targetCenterX || state.currentCenterY != state.targetCenterY
                    || state.currentWidth != state.targetWidth || state.currentHeight != state.targetHeight) {
                return false;
            }
        }
        return true;
    }

    int size() {
        return states.size();
    }

    private static final class State {
        private float currentCenterX;
        private float currentCenterY;
        private float currentWidth;
        private float currentHeight;
        private float targetCenterX;
        private float targetCenterY;
        private float targetWidth;
        private float targetHeight;
        private long lastSampleMillis;

        State(
                float centerX,
                float centerY,
                float width,
                float height,
                long nowMillis) {
            currentCenterX = targetCenterX = centerX;
            currentCenterY = targetCenterY = centerY;
            currentWidth = targetWidth = width;
            currentHeight = targetHeight = height;
            lastSampleMillis = nowMillis;
        }

        void updateTarget(
                float centerX,
                float centerY,
                float width,
                float height,
                long nowMillis) {
            advance(nowMillis);
            targetCenterX = centerX;
            targetCenterY = centerY;
            targetWidth = Math.max(SIZE_EPSILON, width);
            targetHeight = Math.max(SIZE_EPSILON, height);
        }

        void advance(long nowMillis) {
            long elapsed = Math.max(0L, nowMillis - lastSampleMillis);
            if (elapsed <= 0L) return;
            float positionAlpha = 1f - (float) Math.exp(-elapsed / POSITION_RESPONSE_TIME_MS);
            float sizeAlpha = 1f - (float) Math.exp(-elapsed / SIZE_RESPONSE_TIME_MS);
            currentCenterX += (targetCenterX - currentCenterX) * positionAlpha;
            currentCenterY += (targetCenterY - currentCenterY) * positionAlpha;
            currentWidth += (targetWidth - currentWidth) * sizeAlpha;
            currentHeight += (targetHeight - currentHeight) * sizeAlpha;
            if (Math.abs(targetCenterX - currentCenterX) <= POSITION_EPSILON) {
                currentCenterX = targetCenterX;
            }
            if (Math.abs(targetCenterY - currentCenterY) <= POSITION_EPSILON) {
                currentCenterY = targetCenterY;
            }
            if (Math.abs(targetWidth - currentWidth) <= SIZE_EPSILON) {
                currentWidth = targetWidth;
            }
            if (Math.abs(targetHeight - currentHeight) <= SIZE_EPSILON) {
                currentHeight = targetHeight;
            }
            lastSampleMillis = nowMillis;
        }

        boolean isAnimating() {
            return Math.abs(targetCenterX - currentCenterX) > POSITION_EPSILON
                    || Math.abs(targetCenterY - currentCenterY) > POSITION_EPSILON
                    || Math.abs(targetWidth - currentWidth) > SIZE_EPSILON
                    || Math.abs(targetHeight - currentHeight) > SIZE_EPSILON;
        }
    }
}
