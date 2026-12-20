package com.subhub.app.service;

import com.subhub.app.appmode.AppModePolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.function.Supplier;
import java.util.List;

/** Selects the real foreground application window from Accessibility's interactive windows. */
public final class ForegroundWindowResolver {
    private ForegroundWindowResolver() {}

    public static Candidate select(List<Candidate> candidates, String inputMethodPackage) {
        return select(candidates, inputMethodPackage, "");
    }

    public static Candidate select(
            List<Candidate> candidates,
            String inputMethodPackage,
            String preferredPackage) {
        List<Candidate> source = candidates == null ? Collections.emptyList() : candidates;
        String preferred = preferredPackage == null ? "" : preferredPackage.trim();
        Candidate best = null;
        int bestScore = Integer.MIN_VALUE;
        for (Candidate candidate : source) {
            if (candidate == null || !AppModePolicy.shouldAcceptLiveForegroundPackage(
                    candidate.packageName, inputMethodPackage)) continue;
            // A small application-owned overlay can temporarily become Accessibility's focused
            // TYPE_APPLICATION window while the protected app remains plainly visible beneath
            // it. Keep the current protected window until it actually leaves the window list;
            // otherwise recognition tears down for one frame and every censor flashes off.
            int score = score(candidate, preferred);
            if (best == null || score > bestScore) {
                best = candidate;
                bestScore = score;
            }
        }
        return best;
    }

    private static final int PREFERRED = 4_000_000;

    static int rank(boolean focused, boolean active, int layer) {
        return (focused ? 2_000_000 : 0) + (active ? 1_000_000 : 0) + layer;
    }

    private static int score(Candidate candidate, String preferred) {
        return rank(candidate.focused, candidate.active, candidate.layer)
                + (candidate.packageName.equals(preferred) ? PREFERRED : 0);
    }

    interface Windows<T> {
        boolean isApplication(T window);
        int rank(T window);
        Candidate read(T window);
    }

    /** Ranking uses local window metadata. Resolving a root can block in the owning app. */
    static <T> Candidate readApplication(List<T> windows, Windows<T> source,
            String preferredPackage, Supplier<String> inputMethod) {
        if (windows == null) return null;
        String preferred = preferredPackage == null ? "" : preferredPackage.trim();
        int first = -1, ceiling = Integer.MIN_VALUE, applications = 0;
        for (int i = 0; i < windows.size(); i++) {
            T window = windows.get(i);
            if (window == null || !source.isApplication(window)) continue;
            applications++;
            int base = source.rank(window);
            int possible = preferred.isEmpty() ? base : Math.max(base, base + PREFERRED);
            if (first < 0 || possible > ceiling) {
                first = i;
                ceiling = possible;
            }
        }
        if (first < 0) return null;
        Candidate top = source.read(windows.get(first));
        // The earliest possible winner also wins ties. A different package may
        // still lose to a protected application lower in the window stack.
        if (top != null && (applications == 1 || score(top, preferred) == ceiling)
                && AppModePolicy.shouldAcceptLiveForegroundPackage(top.packageName, inputMethod.get())) {
            return top;
        }

        if (applications == 1) return null;
        List<Candidate> candidates = new ArrayList<>(applications);
        for (int i = 0; i < windows.size(); i++) {
            T window = windows.get(i);
            if (window == null || !source.isApplication(window)) continue;
            candidates.add(i == first ? top : source.read(window));
        }
        return select(candidates, inputMethod.get(), preferred);
    }

    public static final class Candidate {
        public final String packageName;
        public final int windowId;
        public final boolean active;
        public final boolean focused;
        public final int layer;

        public Candidate(String packageName, int windowId, boolean active, boolean focused, int layer) {
            this(packageName, windowId, active, focused, layer, 0, 0, 0, 0);
        }

        final int left, top, right, bottom;

        Candidate(String packageName, int windowId, boolean active, boolean focused, int layer,
                int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.packageName = packageName == null ? "" : packageName;
            this.windowId = windowId;
            this.active = active;
            this.focused = focused;
            this.layer = layer;
        }
    }
}
