package com.subhub.app.detection.text;

import com.subhub.app.detection.BBox;
import com.subhub.app.detection.Detection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Fuses native-text and visual boxes before tracking to prevent duplicate strikes. */
public final class DetectionFusion {
    private DetectionFusion() {}

    @SafeVarargs
    public static List<Detection> merge(List<Detection> visual, List<Detection>... textSources) {
        List<Detection> merged = new ArrayList<>(visual == null
                ? Collections.emptyList() : visual);
        if (textSources == null) return merged;
        for (List<Detection> source : textSources) {
            if (source == null) continue;
            for (Detection candidate : source) addOrFuse(merged, candidate, merged.size());
        }
        return merged;
    }

    /** Both sources have already passed their own confirmation and share a viewport. */
    public static List<Detection> mergeConfirmedText(
            List<Detection> nativeLines, List<Detection> ocrLines, int width, int height) {
        List<Detection> merged = new ArrayList<>(nativeLines.size() + ocrLines.size());
        for (Detection row : nativeLines) mergeLine(merged, row, width, height);
        for (Detection line : ocrLines) mergeLine(merged, line, width, height);
        return merged;
    }

    private static void mergeLine(List<Detection> merged, Detection line, int width, int height) {
        // Compare original extents. At a scrolling edge a narrow strip can look
        // completely contained by the neighboring row.
        BBox observed = line.worldLayerExtent(width, height);
        int match = -1;
        float best = 0f;
        boolean tied = false;
        for (int i = 0; i < merged.size(); i++) {
            Detection row = merged.get(i);
            if (distinctAnchors(row, line)) continue;
            BBox extent = row.worldLayerExtent(width, height);
            if (!overlapEnough(extent, observed, true)) continue;
            float overlap = observed.intersectionOverUnion(extent);
            if (overlap > best) {
                match = i;
                best = overlap;
                tied = false;
            } else if (overlap == best) {
                tied = true;
            }
        }
        // An ambiguous OCR bridge must not replace either confirmed row.
        if (tied) return;
        if (match < 0) {
            merged.add(line);
            return;
        }
        Detection row = merged.get(match);
        Detection fused = mergedDetection(row, line);
        // Only a unique majority overlap can carry the native identity into OCR.
        if (best > .5f && row.getSource() == Detection.ObservationSource.ACCESSIBILITY
                && row.getAnchorKey() != null && fused.getAnchorKey() == null
                && fused.getSource() == Detection.ObservationSource.OCR) {
            fused = fused.withObservation(fused.getSource(), fused.getGeometryQuality(), row.getAnchorKey());
        }
        merged.set(match, fused);
    }

    /** The text layer already resolved line identities. Only compare against images here. */
    public static List<Detection> mergeWithImages(List<Detection> images, List<Detection> lines) {
        if (images.isEmpty()) return lines;
        if (lines.isEmpty()) return images;
        List<Detection> merged = new ArrayList<>(images);
        for (Detection line : lines) addOrFuse(merged, line, images.size());
        return merged;
    }

    private static void addOrFuse(List<Detection> merged, Detection candidate, int limit) {
        if (candidate == null) return;
        for (int index = 0; index < limit; index++) {
            Detection existing = merged.get(index);
            if (!shouldFuse(existing, candidate)) continue;
            merged.set(index, mergedDetection(existing, candidate));
            return;
        }
        merged.add(candidate);
    }

    private static Detection mergedDetection(Detection first, Detection second) {
        Detection preferred = preferredObservation(first, second);
        // A caption has its own display layer. Combining evidence for one strike must
        // not expand the image mask or discard its clipped extent on a reversal.
        return preferred.supportedBy(preferred == first ? second : first);
    }

    private static boolean isText(Detection detection) {
        return detection != null && "text_smut".equals(detection.getCategory());
    }

    private static boolean isOcr(Detection detection) {
        return detection != null && detection.getClassName() != null
                && detection.getClassName().startsWith("TEXT_SMUT_OCR_");
    }

    private static boolean shouldFuse(Detection first, Detection second) {
        boolean textPair = isText(first) && isText(second);
        if (textPair && distinctAnchors(first, second)) return false;
        return overlapEnough(first.getBox(), second.getBox(), textPair);
    }

    private static boolean distinctAnchors(Detection first, Detection second) {
        return first.getAnchorKey() != null && second.getAnchorKey() != null
                && !first.getAnchorKey().equals(second.getAnchorKey());
    }

    private static boolean overlapEnough(BBox first, BBox second, boolean textPair) {
        long smaller = Math.min(first.getArea(), second.getArea());
        return smaller > 0 && (float) intersection(first, second) / smaller >= (textPair ? .25f : .70f);
    }

    private static Detection preferredObservation(Detection first, Detection second) {
        if (!isText(first) || !isText(second)) return isText(first) ? second : first;
        int firstQuality = first.getGeometryQuality().ordinal();
        int secondQuality = second.getGeometryQuality().ordinal();
        if (firstQuality != secondQuality) return firstQuality > secondQuality ? first : second;
        if (isOcr(first) != isOcr(second)) return isOcr(first) ? first : second;
        long smaller = Math.min(first.getBox().getArea(), second.getBox().getArea());
        long larger = Math.max(first.getBox().getArea(), second.getBox().getArea());
        if (smaller > 0L && larger >= smaller * 2L) {
            return first.getBox().getArea() <= second.getBox().getArea() ? first : second;
        }
        // Stable source order wins ties. This prevents tiny detector jitter from changing the
        // chosen rectangle when the same line appears in several overlapping windows.
        return first;
    }

    private static long intersection(BBox first, BBox second) {
        int left = Math.max(first.getX(), second.getX());
        int top = Math.max(first.getY(), second.getY());
        int right = Math.min(first.getRight(), second.getRight());
        int bottom = Math.min(first.getBottom(), second.getBottom());
        return right <= left || bottom <= top ? 0L : (long) (right - left) * (bottom - top);
    }
}
