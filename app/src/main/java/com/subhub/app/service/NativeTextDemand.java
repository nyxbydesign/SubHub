package com.subhub.app.service;

/** One coalesced native scan, with one delayed retry when Android has no active root. */
final class NativeTextDemand {
    enum Scan { FRESH, ROOT_RETRY }

    static final long CONTENT_QUIET_MS = 80L;
    private static final long MAX_CONTENT_WAIT_MS = 500L;

    private long burstStart = -1L;
    private long lastChange;
    private Scan pending = Scan.FRESH;
    private long retryAt;

    static boolean ownsRoot(String selectedPackage, int selectedWindow, CharSequence rootPackage, int rootWindow) {
        return selectedWindow >= 0 && selectedWindow == rootWindow && !selectedPackage.isEmpty()
                && rootPackage != null && selectedPackage.contentEquals(rootPackage);
    }

    synchronized void request() {
        pending = Scan.FRESH;
    }

    synchronized long contentChanged(long now) {
        if (burstStart < 0L) burstStart = now;
        lastChange = now;
        pending = Scan.FRESH;
        return delay(now);
    }

    synchronized long lastContentChange() { return lastChange; }

    synchronized void resetContent() {
        burstStart = -1L;
        lastChange = 0L;
    }

    // A scroll can arrive and finish lookup before a node refresh returns. Even when
    // the camera has not moved yet, that refresh cannot confirm the earlier scan.
    boolean scrollInterrupted(long scanLookup, long currentLookup) {
        if (scanLookup == currentLookup) return false;
        request();
        return true;
    }

    synchronized boolean pending() {
        return pending != null;
    }

    synchronized long delay(long now) {
        if (pending == Scan.ROOT_RETRY) return Math.max(0L, retryAt - now);
        if (burstStart < 0L) return 0L;
        long quiet = CONTENT_QUIET_MS - (now - lastChange);
        long limit = MAX_CONTENT_WAIT_MS - (now - burstStart);
        return Math.max(0L, Math.min(quiet, limit));
    }

    synchronized Scan take(long now) {
        if (delay(now) > 0) return null;
        Scan scan = pending;
        // A timer wake is advisory. Only the worker claiming this scan ends
        // the burst, so a busy lane cannot keep restarting the quiet period.
        burstStart = -1L;
        pending = null;
        return scan;
    }

    synchronized void missingRoot(Scan scan, long due) {
        if (scan != Scan.FRESH || pending != null) return;
        retryAt = due;
        pending = Scan.ROOT_RETRY;
    }
}
