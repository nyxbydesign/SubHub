package com.subhub.app.atmosphere;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class GagRulePauseTest {
    @Test public void compositionOverlappingPauseStaysProtectedUntilNextWord() {
        GagRulePause pause = new GagRulePause();
        pause.observe(false, true);
        assertFalse(pause.bypasses(false));

        pause.observe(true, true);
        assertTrue(pause.bypasses(true));
        pause.observe(false, true);
        assertTrue(pause.bypasses(false));

        pause.clear();
        pause.observe(false, true);
        assertFalse(pause.bypasses(false));
    }

    @Test public void pauseBetweenWordsDoesNotExemptTheNextWord() {
        GagRulePause pause = new GagRulePause();
        pause.observe(true, false);
        assertTrue(pause.bypasses(true));
        pause.observe(false, true);
        assertFalse(pause.bypasses(false));
    }

    @Test public void resumingRulesDuringPasteKeepsOnlyTheOverlappingTokenLiteral() {
        GagRulePause pause = new GagRulePause();
        pause.observe(true, true);
        pause.observe(false, true);
        GagRules rules = new GagRules(GagRules.Mode.INTERVAL, 2, Set.of(), List.of("mmph"));
        List<String> matched = new ArrayList<>();
        String composing = "bo";
        String result = GagClipboard.applyWords(composing + "undary next word", composing.length(), token -> {
            matched.add(token);
            return rules.complete(token, bound -> 0);
        });

        assertTrue(pause.protectedWord());
        assertEquals(List.of("next", "word"), matched);
        assertEquals("boundary next mmph", result);
    }
}
