package com.subhub.app.remote;

/** Scheduling only: no authority, delivery receipt or invitation lifetime is inferred from a delay. */
final class RemoteSyncCadence {
    static final long BACKGROUND_IDLE_MILLIS = 15 * 60_000L;
    static final long BACKGROUND_RETRY_MAX_MILLIS = 15 * 60_000L;
    static final int FAST_CONTINUATIONS = 4;
    private static final long FOREGROUND_IDLE_MILLIS = 30_000L;
    private RemoteSyncCadence() { }

    static long continuationDelay(boolean backgroundConnection, RemoteProtocol.Role role, int fastTurns) {
        long delay = fastTurns < FAST_CONTINUATIONS ? 2_000L : backgroundConnection ? 30_000L : 15_000L;
        // If both sides have work, reserve the earlier slot for Dom, as on a crossed foreground retry.
        return role == RemoteProtocol.Role.SUB ? delay + 3_500L : delay;
    }

    static long delay(boolean backgroundConnection, boolean urgent, boolean success, int failures) {
        if (success) return urgent ? 2_000L : backgroundConnection ? BACKGROUND_IDLE_MILLIS : FOREGROUND_IDLE_MILLIS;
        // A bounded job needs another opportunity within its listening window; pairing and visible
        // work and revocation delivery also retain quick retries. Only the persistent background owner backs off.
        long base = backgroundConnection && !urgent ? 30_000L : 2_000L;
        long cap = backgroundConnection && !urgent ? BACKGROUND_RETRY_MAX_MILLIS : 60_000L;
        return Math.min(cap, base << Math.max(0, Math.min(5, failures - 1)));
    }

    static long transferFailureDelay(boolean visibleMedia, int failures) {
        int exponent = Math.max(1, Math.min(7, failures)) - 1;
        return visibleMedia ? Math.min(15_000L, 2_000L << exponent) : Math.min(300_000L, 5_000L << exponent);
    }

    record TransferRetry(long due, long foregroundDue) {
        static TransferRetry fixed(long due) { return new TransferRetry(due, due); }

        static TransferRetry failure(long at, boolean media, boolean foreground, int failures) {
            long normal = at + transferFailureDelay(false, failures);
            long visible = media ? at + transferFailureDelay(true, failures) : normal;
            return new TransferRetry(foreground ? visible : normal, visible);
        }

        long due(boolean foreground) { return foreground ? foregroundDue : due; }
    }

    static long crossedDialDelay(RemoteProtocol.Role localRole, int failures) {
        long retry = delay(false, false, false, failures);
        // Prefer the Dom on a crossed retry. The offset exceeds a 2s poll and 1s jitter.
        return localRole == RemoteProtocol.Role.SUB ? Math.min(60_000L, retry + 3500L) : retry;
    }

    static long foregroundIdleDelay(RemoteProtocol.Role localRole) {
        // A successful duplex exchange refreshes both deadlines. Leave time for the Dom's poll first.
        return localRole == RemoteProtocol.Role.SUB ? FOREGROUND_IDLE_MILLIS + 5_000L : FOREGROUND_IDLE_MILLIS;
    }
}
