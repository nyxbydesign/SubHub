package com.subhub.app.atmosphere;

import static org.junit.Assert.*;
import org.junit.Test;

public class KeyboardOptionsTest {
    @Test public void defaultsKeepBilingualAndExistingControls() {
        assertEquals(KeyboardOptions.BILINGUAL, KeyboardOptions.Number.LANGUAGE.initial);
        assertEquals("qwertyuiop", KeyboardOptions.letterRows(KeyboardOptions.BILINGUAL)[0]);
        assertEquals("gag_words/words.tsv", KeyboardOptions.dictionaryAsset(KeyboardOptions.BILINGUAL));
        assertEquals("de", KeyboardOptions.languageTag(KeyboardOptions.BILINGUAL, "de"));
        assertTrue(KeyboardOptions.Toggle.SUGGESTIONS.initial);
        assertTrue(KeyboardOptions.Toggle.CLIPBOARD.initial);
        assertFalse(KeyboardOptions.Toggle.NUMBER_ROW.initial);
    }

    @Test public void singleLanguageKeepsLayoutAndDictionaryTogether() {
        assertEquals("qwertzuiopü", KeyboardOptions.letterRows(KeyboardOptions.GERMAN)[0]);
        assertTrue(KeyboardOptions.letterRows(KeyboardOptions.GERMAN)[1].contains("öä"));
        assertEquals("de", KeyboardOptions.languageTag(KeyboardOptions.GERMAN, "en"));
        assertEquals("gag_words/words-de.tsv", KeyboardOptions.dictionaryAsset(KeyboardOptions.GERMAN));
        assertEquals("en", KeyboardOptions.languageTag(KeyboardOptions.ENGLISH, "de"));
        assertEquals("gag_words/words-en.tsv", KeyboardOptions.dictionaryAsset(KeyboardOptions.ENGLISH));
        assertTrue(GagKeyAlternatives.forLetter("ü", "", false).isEmpty());
    }

    @Test public void preventsOutOfBoundsSizingAndParsesArgb() {
        var width = KeyboardOptions.Number.WIDTH;
        assertEquals(width.min, width.clamp(Integer.MIN_VALUE));
        assertEquals(width.max, width.clamp(Integer.MAX_VALUE));
        assertEquals(18, KeyboardOptions.scaleLabel(24, 75));
        assertEquals(0xff563491, KeyboardOptions.parseColor("#563491", false));
        assertEquals(0x80563491, KeyboardOptions.parseColor("#80563491", true));
        assertThrows(IllegalArgumentException.class, () -> KeyboardOptions.parseColor("#80563491", false));
        assertThrows(IllegalArgumentException.class, () -> KeyboardOptions.parseColor("#00nothex", true));
    }
}
