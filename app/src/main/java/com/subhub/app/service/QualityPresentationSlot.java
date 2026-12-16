package com.subhub.app.service;

/** One replaceable presentation, not a durable detection cache. Identity is the publication fence. */
final class QualityPresentationSlot<T, B> {
    private T value;
    private T displayed;
    private B basis;

    synchronized T get() { return value; }
    synchronized T displayed() { return displayed; }
    synchronized B basis() { return basis; }

    /** A FAST-only display may provide a basis before any optional refinement arrives. */
    synchronized void markDisplayed(T source, B restoreBasis) {
        basis = java.util.Objects.requireNonNull(restoreBasis);
        displayed = source;
    }

    synchronized void clearDisplay() {
        displayed = null;
        basis = null;
    }

    /** Release exactly this source and return only the geometry it actually overlaid. */
    synchronized B expire(T source) {
        if (source == null) return null;
        if (value == source) value = null;
        if (displayed != source) return null;
        B restore = basis;
        clearDisplay();
        return restore;
    }

    synchronized T getAndSet(T replacement) {
        T previous = value;
        value = replacement;
        return previous;
    }

    synchronized boolean compareAndSet(T expected, T replacement) {
        if (value != expected) return false;
        value = replacement;
        return true;
    }

    /** Current-only evidence survives fast reads; world-cache handoffs remain single-use. */
    synchronized boolean acquire(T expected, boolean retain) {
        if (value != expected) return false;
        if (!retain) value = null;
        return true;
    }
}
