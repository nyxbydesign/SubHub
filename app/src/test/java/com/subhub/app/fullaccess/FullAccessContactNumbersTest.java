package com.subhub.app.fullaccess;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.assertEquals;

public final class FullAccessContactNumbersTest {
    @Test public void copiesOnlyNumbersAndKeepsFormatting() {
        assertEquals(List.of("+49 (89) 123-456", "0049 123 456"),
                FullAccessContactNumbers.visible(" mail@example.test\n+49 (89) 123-456\n0049 123 456\n+49 (89) 123-456"));
    }

    @Test public void rejectsEmailNamesBlankAndPunctuation() {
        assertEquals(List.of(), FullAccessContactNumbers.visible("\n123@example.test\n--()\nClara 123\n+1\n"));
    }
}
