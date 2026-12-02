package com.subhub.app.atmosphere;

/** A composing word stays exempt from Gag if any part of it was typed during a pause. */
final class GagRulePause {
    private boolean protectedWord;

    void observe(boolean paused, boolean composing) {
        protectedWord = composing && (paused || protectedWord);
    }

    boolean protectedWord() { return protectedWord; }

    boolean bypasses(boolean paused) { return paused || protectedWord; }

    void clear() { protectedWord = false; }
}
