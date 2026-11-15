package com.subhub.app.censor.engine;

/** The short source and delivery window shared by Accessibility companion checks. */
public final class ScrollCompanionTiming {
    private static final long MAX_PAIR_GAP_MS = 32L;

    private ScrollCompanionTiming() { }

    public static boolean timely(long source, long received) {
        return source > 0 && received >= source && received - source <= MAX_PAIR_GAP_MS;
    }

    public static boolean follows(long firstSource, long firstReceived, long source, long received) {
        return source >= firstSource && source - firstSource <= MAX_PAIR_GAP_MS
                && received >= firstReceived && received - firstReceived <= MAX_PAIR_GAP_MS;
    }
}
