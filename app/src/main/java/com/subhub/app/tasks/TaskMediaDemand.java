package com.subhub.app.tasks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Gives a visible download priority without changing its durable media record or peer protocol. */
final class TaskMediaDemand {
    private static final long WAKE_COOLDOWN_MS = 15_000;
    private static final long PRIORITY_WINDOW_MS = 2 * 60_000;
    private static final long STALLED_PROBE_DELAY_MS = 60_000;
    private static final int PRIORITY_LIMIT = 4;
    private static final int SCOPE_LIMIT = 32;
    private static final int PROGRESS_LIMIT = 32;

    record Selection(List<String> preferred, String after) { }
    enum Phase { WAITING, RECEIVING, STALLED }
    record Progress(long retained, long length, Phase phase, long observedAt) { }
    interface Observation extends AutoCloseable { @Override void close(); }

    private static final class Scope {
        final LinkedHashMap<String, Long> viewed = new LinkedHashMap<>();
        final LinkedHashMap<String, Progress> progress = new LinkedHashMap<>(16, .75f, true);
        Set<String> missing;
        long inventoryVersion;
        long probeAfter;
        String after;
    }

    private final LinkedHashMap<String, Scope> scopes = new LinkedHashMap<>(16, .75f, true);
    private record AttachmentKey(String scope, String hash) { }
    private final Map<AttachmentKey, Set<Runnable>> observers = new HashMap<>();
    private long revision;

    synchronized boolean view(String scope, String hash, long now) {
        Scope state = scope(scope);
        var viewed = state.viewed;
        Long previous = viewed.get(hash);
        if (previous != null && now - previous < WAKE_COOLDOWN_MS) return false;
        viewed.remove(hash);
        viewed.put(hash, now);
        state.probeAfter = 0;
        Progress previousProgress = state.progress.get(hash);
        if (previousProgress != null && previousProgress.phase() == Phase.STALLED)
            state.progress.put(hash, new Progress(previousProgress.retained(), previousProgress.length(), Phase.WAITING, now));
        if (viewed.size() > PRIORITY_LIMIT) viewed.remove(viewed.keySet().iterator().next());
        return true;
    }

    synchronized Selection select(String scope, long now) {
        Scope state = scopes.get(scope);
        if (state == null) return new Selection(List.of(), null);
        state.viewed.values().removeIf(viewed -> now - viewed >= PRIORITY_WINDOW_MS);
        List<String> preferred = new ArrayList<>(state.viewed.keySet());
        Collections.reverse(preferred);
        return new Selection(preferred, state.after);
    }

    synchronized void complete(String scope, String hash) {
        Scope state = scope(scope);
        state.viewed.remove(hash);
        state.progress.remove(hash);
        if (state.missing != null) state.missing.remove(hash);
        state.probeAfter = 0;
        state.inventoryVersion = ++revision;
    }

    synchronized void pageStalled(String scope, String lastAsked, long now) {
        Scope state = scope(scope);
        if (lastAsked != null) state.after = lastAsked;
        state.probeAfter = now + STALLED_PROBE_DELAY_MS;
    }

    synchronized boolean probeAllowed(String scope, long now) {
        Scope state = scopes.get(scope);
        return state == null || now >= state.probeAfter;
    }

    synchronized long inventoryVersion(String scope) { return scope(scope).inventoryVersion; }

    synchronized void invalidateInventory(String scope) {
        Scope state = scope(scope);
        state.missing = null;
        state.inventoryVersion = ++revision;
    }

    synchronized void invalidate(String scope) {
        scopes.remove(scope);
        observers.keySet().removeIf(target -> target.scope().equals(scope));
    }

    synchronized void observeInventory(String scope, long version, Set<String> missing) {
        Scope state = scope(scope);
        if (state.inventoryVersion == version) state.missing = new HashSet<>(missing);
    }

    synchronized long pending(String scope) {
        Scope state = scopes.get(scope);
        return state == null || state.missing == null ? -1 : state.missing.size();
    }

    synchronized Progress progress(String scope, String hash) {
        Scope state = scopes.get(scope);
        return state == null ? null : state.progress.get(hash);
    }

    void progress(String scope, String hash, Progress current) {
        List<Runnable> wake;
        synchronized (this) {
            Scope state = scope(scope);
            Progress old = state.progress.put(hash, current);
            // Only a newly retained chunk proves the sender can supply previously stalled media.
            if (current.phase() == Phase.RECEIVING && current.retained() > (old == null ? 0 : old.retained()))
                state.probeAfter = 0;
            if (state.progress.size() > PROGRESS_LIMIT) state.progress.remove(state.progress.keySet().iterator().next());
            if (current.equals(old)) return;
            Set<Runnable> matching = observers.get(new AttachmentKey(scope, hash));
            wake = matching == null ? List.of() : new ArrayList<>(matching);
        }
        for (Runnable listener : wake) listener.run();
    }

    synchronized Observation observe(String scope, String hash, Runnable change) {
        AttachmentKey key = new AttachmentKey(scope, hash);
        observers.computeIfAbsent(key, ignored -> new HashSet<>()).add(change);
        return () -> stopObserving(key, change);
    }

    private synchronized void stopObserving(AttachmentKey key, Runnable change) {
        Set<Runnable> matching = observers.get(key);
        if (matching != null && matching.remove(change) && matching.isEmpty()) observers.remove(key);
    }

    private Scope scope(String key) {
        Scope scope = scopes.computeIfAbsent(key, ignored -> {
            Scope fresh = new Scope();
            fresh.inventoryVersion = ++revision;
            return fresh;
        });
        if (scopes.size() > SCOPE_LIMIT) scopes.remove(scopes.keySet().iterator().next());
        return scope;
    }
}
