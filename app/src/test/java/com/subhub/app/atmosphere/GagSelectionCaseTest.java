package com.subhub.app.atmosphere;

import java.util.Locale;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public final class GagSelectionCaseTest {
    @Test public void shiftChangesOnlyTheFirstLetterAndSkipsLeadingSymbols() {
        assertEquals(" … 😀 Über Café", GagSelectionCase.change(" … 😀 über Café", Locale.GERMAN, false));
        assertEquals("   4 😀", GagSelectionCase.change("   4 😀", Locale.ROOT, false));
        assertEquals("𐐀 and", GagSelectionCase.change("𐐨 and", Locale.ROOT, false));
    }

    @Test public void capsLockUsesLocaleAndHandlesLengthChanges() {
        assertEquals("STRASSE CAFÉ", GagSelectionCase.change("straße café", Locale.GERMAN, true));
        assertEquals("İSTANBUL I", GagSelectionCase.change("istanbul ı", Locale.forLanguageTag("tr"), true));
    }

    @Test public void selectionUsesAbsoluteOffsetsAndRejectsWrongOrCollapsedRanges() {
        assertEquals(new GagSelectionCase.Selection(12, 16, "über"),
                GagSelectionCase.slice("  über ", 10, 6, 2));
        assertNull(GagSelectionCase.slice("text", 0, 0, 0));
        assertNull(GagSelectionCase.slice("text", 0, 0, 9));
        assertNull(GagSelectionCase.slice("text", Integer.MAX_VALUE, 0, 2));
        assertNull(GagSelectionCase.slice("x".repeat(16_385), 0, 0, 16_385));
    }
}
