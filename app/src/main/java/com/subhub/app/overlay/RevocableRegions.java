package com.subhub.app.overlay;

import com.subhub.app.detection.Detection;

import java.util.List;
import java.util.function.BooleanSupplier;

/** A cache handoff whose individual masks may retire after the renderer copies their geometry. */
public interface RevocableRegions extends List<Detection> {
    /** Null for temporary coverage with its own expiry. The signal never retains source pixels. */
    BooleanSupplier retirement(int index);
}
