package com.subhub.app.update;

import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class SemanticVersionTest {
    @Test public void releaseSortsAfterItsPrerelease() {
        assertTrue(SemanticVersion.parse("v0.4.0")
                .compareTo(SemanticVersion.parse("0.4.0-rc.2")) > 0);
    }

    @Test public void numericPrereleaseIdentifiersSortNumerically() {
        assertTrue(SemanticVersion.parse("0.4.0-beta.10")
                .compareTo(SemanticVersion.parse("0.4.0-beta.2")) > 0);
    }

    @Test public void newerMinorSortsAfterStablePatch() {
        assertTrue(SemanticVersion.parse("0.5.0-alpha.1")
                .compareTo(SemanticVersion.parse("0.4.99")) > 0);
    }

    @Test public void onlyInstalledVersionAcceptsTheShorthandCandidate() {
        SemanticVersion candidate = SemanticVersion.parseInstalled("0.9-rc1");
        assertTrue(candidate.isPrerelease());
        assertEquals(0, candidate.compareTo(SemanticVersion.parse("0.9.0-rc1")));
        assertTrue(candidate.compareTo(SemanticVersion.parse("0.8.0")) > 0);
        assertTrue(candidate.compareTo(SemanticVersion.parse("0.9.0")) < 0);
        SemanticVersion patchCandidate = SemanticVersion.parseInstalled("0.9.1-rc1");
        assertTrue(patchCandidate.compareTo(SemanticVersion.parse("0.9.0")) > 0);
        assertTrue(patchCandidate.compareTo(SemanticVersion.parse("0.9.1")) < 0);
        assertThrows(IllegalArgumentException.class, () -> SemanticVersion.parse("0.9-rc1"));
        for (String invalid : List.of("0.9-rc.1", "0.9-rc0", "0.9-rc01", "0.9-dev.1", "0.9")) {
            assertThrows(IllegalArgumentException.class, () -> SemanticVersion.parseInstalled(invalid));
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void malformedTagIsRejected() {
        SemanticVersion.parse("release-latest");
    }
}
