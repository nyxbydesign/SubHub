package com.subhub.app.commitment;

/** Bounds used when decoding historical timed service records. */
public final class PactDuration {
    public static final long MIN = 30L * 60_000;
    public static final long MAX = 30L * 24 * 60 * 60_000;
    private PactDuration() { }
    public static void validate(long minimum, long maximum) {
        if (minimum < MIN || maximum > MAX || maximum < minimum) throw new IllegalArgumentException("Use an ordered range between 30 minutes and 30 days");
    }
    static long retirementTime(long started, long end, long duration, long now, String pact) {
        if (started <= 0 || end <= started || now <= 0 || duration < MIN || duration > MAX
                || end - started != duration || !pact.isEmpty() && !pact.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            return 0;
        return Math.max(started, Math.min(end, now));
    }

}
