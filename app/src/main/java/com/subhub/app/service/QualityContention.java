package com.subhub.app.service;

/** A busy execution gate can recover on a later settled viewport before its timeout. */
record QualityContention(long until, long epoch, long document, long generation) {
    static final QualityContention CLEAR = new QualityContention(0L, -1L, -1L, -1L);

    boolean recovered(long now, long frameEpoch, long frameDocument, long sourceGeneration,
            long currentGeneration, boolean settled, boolean uncertain) {
        return now < until && frameEpoch == epoch && frameDocument == document
                && settled && !uncertain && sourceGeneration > generation
                && sourceGeneration == currentGeneration;
    }
}
