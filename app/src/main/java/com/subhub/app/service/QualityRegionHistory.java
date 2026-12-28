package com.subhub.app.service;

import com.subhub.app.service.QualityBackfillCoordinator.BackfillRegion;
import com.subhub.app.service.QualityBackfillCoordinator.BackfillStamp;
import com.subhub.app.service.QualityBackfillCoordinator.ObservationResult;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.subhub.app.service.QualityBackfillCoordinator.sameCategoryFamily;
import static com.subhub.app.service.QualityBackfillCoordinator.sameFence;
import static com.subhub.app.service.QualityBackfillCoordinator.worldIou;

/** World-space evidence only. The coordinator serializes access and owns the source pixels. */
final class QualityRegionHistory {
    private static final int NONE = -1, TIED = -2, RESERVED = -3;

    private static final class Candidate {
        final BackfillStamp first;
        BackfillRegion region;
        long seenAt;
        boolean confirmed;

        Candidate(BackfillStamp first, BackfillRegion region, long now) {
            this.first = first;
            this.region = region;
            seenAt = now;
        }
    }

    private final Candidate[] candidates;
    private final float minimumIou;
    private final long lifetime;
    private int size;

    // Reserve all matches before a new region can evict an older one in the same screenshot.
    private final Matches[] matches;
    private final int[] preferredRegion;
    private final float[] bestOverlap;

    QualityRegionHistory(int capacity, long lifetime, float minimumIou) {
        this.lifetime = lifetime;
        this.minimumIou = minimumIou;
        candidates = new Candidate[capacity];
        matches = new Matches[capacity];
        preferredRegion = new int[capacity];
        bestOverlap = new float[capacity];
    }

    int size() { return size; }

    void clear() {
        Arrays.fill(candidates, null);
        size = 0;
    }

    ObservationResult observe(BackfillStamp source, long now, List<BackfillRegion> regions) {
        for (int i = 0; i < candidates.length; i++) {
            if (candidates[i] != null && now - candidates[i].seenAt > lifetime) {
                candidates[i] = null;
                size--;
            }
        }
        if (regions == null || regions.isEmpty()) return ObservationResult.accepted(0, 0, 0, null);
        List<BackfillRegion> batch = distinctRegions(regions);
        assign(source, batch);

        int matched = 0, promoted = 0;
        List<BackfillRegion> ready = null;
        for (int i = 0; i < batch.size(); i++) {
            BackfillRegion region = batch.get(i);
            int slot = matches[i].assigned;
            if (slot == NONE) {
                slot = insertionSlot();
                if (candidates[slot] == null) size++;
                candidates[slot] = new Candidate(source, region, now);
                preferredRegion[slot] = RESERVED;
                continue;
            }

            matched++;
            Candidate candidate = candidates[slot];
            candidate.region = region;
            candidate.seenAt = now;
            if (!candidate.confirmed && candidate.first.captureSequence != source.captureSequence) {
                candidate.confirmed = true;
                promoted++;
            }
            if (candidate.confirmed) {
                if (ready == null) ready = new ArrayList<>();
                ready.add(region);
            }
        }
        return ObservationResult.accepted(batch.size(), matched, promoted, ready);
    }

    private List<BackfillRegion> distinctRegions(List<BackfillRegion> input) {
        float duplicateIou = Math.max(.70f, minimumIou);
        List<BackfillRegion> batch = new ArrayList<>(Math.min(input.size(), candidates.length));
        int inspected = 0;
        nextRegion:
        for (BackfillRegion region : input) {
            if (inspected++ >= candidates.length) break;
            if (region == null) continue;
            for (int i = 0; i < batch.size(); i++) {
                BackfillRegion other = batch.get(i);
                if (sameCategoryFamily(other.category, region.category)
                        && worldIou(other.worldBox, region.worldBox) >= duplicateIou) continue nextRegion;
            }
            batch.add(region);
        }
        return batch;
    }

    // Keep only eligible pairs. A chain of ties must never recompute geometry on every round.
    private static final class Matches {
        final int[] slots;
        final float[] scores;
        int count, preferred, assigned;

        Matches(int capacity) {
            slots = new int[capacity];
            scores = new float[capacity];
        }
    }

    /** Reserve the strongest unambiguous proposals before resolving any remaining ties. */
    private void assign(BackfillStamp source, List<BackfillRegion> batch) {
        Arrays.fill(preferredRegion, NONE);
        for (int i = 0; i < batch.size(); i++) {
            BackfillRegion region = batch.get(i);
            if (matches[i] == null) matches[i] = new Matches(candidates.length);
            Matches row = matches[i];
            row.assigned = NONE;
            row.count = 0;
            for (int j = 0; j < candidates.length; j++) {
                Candidate candidate = candidates[j];
                if (candidate == null || !sameFence(candidate.first, source)
                        || !sameCategoryFamily(candidate.region.category, region.category)) continue;
                float score = worldIou(candidate.region.worldBox, region.worldBox);
                if (score < minimumIou) continue;
                row.slots[row.count] = j;
                row.scores[row.count++] = score;
            }
        }

        int remaining = Math.min(size, batch.size());
        while (remaining > 0) {
            Arrays.fill(bestOverlap, -1f);
            for (int i = 0; i < batch.size(); i++) {
                Matches row = matches[i];
                if (row.assigned != NONE) continue;
                float best = -1f;
                row.preferred = NONE;
                for (int at = 0; at < row.count; at++) {
                    int j = row.slots[at];
                    if (preferredRegion[j] == RESERVED) continue;
                    float score = row.scores[at];
                    if (score >= best) {
                        row.preferred = score == best ? TIED : j;
                        best = score;
                    }
                    if (score > bestOverlap[j]) {
                        preferredRegion[j] = NONE;
                        bestOverlap[j] = score;
                    }
                }
                // A region tied across slots has no claim yet. A unique choice can resolve
                // that tie, but cannot displace a stronger overlap in another row.
                int choice = row.preferred;
                if (choice >= 0 && best == bestOverlap[choice]) {
                    preferredRegion[choice] = preferredRegion[choice] == NONE ? i : TIED;
                }
            }

            int before = remaining;
            for (int i = 0; i < batch.size(); i++) {
                Matches row = matches[i];
                int slot = row.preferred;
                if (row.assigned == NONE && slot >= 0 && preferredRegion[slot] == i) {
                    row.assigned = slot;
                    preferredRegion[slot] = RESERVED;
                    remaining--;
                }
            }
            if (remaining == before) return;
        }
    }

    private int insertionSlot() {
        int oldest = NONE;
        for (int i = 0; i < candidates.length; i++) {
            if (candidates[i] == null) return i;
            if (preferredRegion[i] == RESERVED) continue;
            if (oldest == NONE || candidates[i].seenAt < candidates[oldest].seenAt) oldest = i;
        }
        // At most capacity observations are admitted, each reserving exactly one slot.
        return oldest;
    }
}
