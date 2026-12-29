package com.subhub.app.atmosphere;

import static org.junit.Assert.*;
import org.junit.Test;

public class KeyboardOptionsTest {
    @Test public void defaultsUseEnglishQwertyAndKeepBilingualAvailable() {
        int language = KeyboardOptions.Number.LANGUAGE.initial;
        assertEquals(KeyboardOptions.ENGLISH, language);
        assertEquals("qwertyuiop", KeyboardOptions.letterRows(language)[0]);
        assertEquals("gag_words/words-en.tsv", KeyboardOptions.dictionaryAsset(language));
        assertEquals("en", KeyboardOptions.languageTag(language, "de"));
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

    @Test public void preventsOutOfBoundsSizing() {
        var width = KeyboardOptions.Number.WIDTH;
        assertEquals(width.min, width.clamp(Integer.MIN_VALUE));
        assertEquals(width.max, width.clamp(Integer.MAX_VALUE));
        assertEquals(18, KeyboardOptions.scaleLabel(24, 75));
    }

    @Test public void preciseNumberAcceptsBoundsButRejectsOutOfRangeAndInvalidInput() {
        assertEquals(75, KeyboardOptions.Number.WIDTH.parseExact(" 75 "));
        assertEquals(100, KeyboardOptions.Number.WIDTH.parseExact("100"));
        assertEquals(0, KeyboardOptions.Number.ARTWORK_OPACITY.parseExact("0"));
        assertThrows(IllegalArgumentException.class, () -> KeyboardOptions.Number.WIDTH.parseExact("74"));
        assertThrows(IllegalArgumentException.class, () -> KeyboardOptions.Number.WIDTH.parseExact("101"));
        assertThrows(IllegalArgumentException.class, () -> KeyboardOptions.Number.WIDTH.parseExact("88.25"));
        assertThrows(IllegalArgumentException.class, () -> KeyboardOptions.Number.WIDTH.parseExact(""));
        assertThrows(IllegalArgumentException.class, () -> KeyboardOptions.Number.WIDTH.parseExact("3000000000"));
    }
}
