package com.subhub.app.service;

/** One coalesced native scan, with one delayed retry when Android has no active root. */
final class NativeTextDemand {
    enum Scan { FRESH, ROOT_RETRY }

    private Scan pending = Scan.FRESH;
    private long retryAt;

    synchronized void request() {
        pending = Scan.FRESH;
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
        return pending == Scan.ROOT_RETRY ? Math.max(0L, retryAt - now) : 0L;
    }

    synchronized Scan take(long now) {
        if (delay(now) > 0) return null;
        Scan scan = pending;
        pending = null;
        return scan;
    }

    synchronized void missingRoot(Scan scan, long due) {
        if (scan != Scan.FRESH || pending != null) return;
        retryAt = due;
        pending = Scan.ROOT_RETRY;
    }
}
