package com.subhub.app.capture;

/** Producer timestamps have meaning only within one uninterrupted reader sequence. */
public final class ImageTime {
    private final Object sequence;
    public final long timestampNanos;

    private ImageTime(Object sequence, long timestampNanos) {
        this.sequence = sequence;
        this.timestampNanos = timestampNanos;
    }

    /** Zero means there is no usable motion interval between these observations. */
    public long elapsedSince(ImageTime older) {
        return older != null && sequence == older.sequence && older.timestampNanos > 0
                && timestampNanos > older.timestampNanos ? timestampNanos - older.timestampNanos : 0L;
    }

    /** Owned by one serial reader, including frames that never reach inference. */
    public static final class Clock {
        private Object sequence = new Object();
        private long previous;

        public ImageTime observe(long nanos) {
            if (nanos <= previous || nanos <= 0) sequence = new Object();
            previous = nanos;
            return new ImageTime(sequence, nanos);
        }
    }
}
