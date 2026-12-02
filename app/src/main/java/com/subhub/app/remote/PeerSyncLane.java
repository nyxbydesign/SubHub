package com.subhub.app.remote;

/** Whether this authenticated exchange carries durable updates, attachment bytes, or both. */
public enum PeerSyncLane {
    COMBINED(true, true),
    INTERACTIVE(true, false),
    BULK(false, true);

    private static final int BULK_CHUNK_BURST = 8;
    public final boolean updates;
    public final boolean media;

    /** Yield large transfers to the next attachment type and peer after a durable checkpoint. */
    public int chunkLimit(int combinedLimit) {
        return this == BULK ? BULK_CHUNK_BURST : combinedLimit;
    }

    PeerSyncLane(boolean updates, boolean media) {
        this.updates = updates;
        this.media = media;
    }
}
