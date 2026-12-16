package com.subhub.app.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public final class QualityContentionTest {
    private final QualityContention pause = new QualityContention(820997, 2, 4, 55);

    @Test public void onlyALaterSettledViewportRecoversBeforeTimeout() {
        assertTrue(pause.recovered(798213, 2, 4, 74, 74, true, false));
        assertFalse(pause.recovered(798213, 2, 4, 55, 55, true, false));
        assertFalse(pause.recovered(798213, 2, 4, 74, 75, true, false));
        assertFalse(pause.recovered(798213, 2, 4, 74, 74, false, false));
        assertFalse(pause.recovered(798213, 2, 4, 74, 74, true, true));
    }

    @Test public void unrelatedOrExpiredPausesCannotBeRecovered() {
        assertFalse(pause.recovered(798213, 3, 4, 74, 74, true, false));
        assertFalse(pause.recovered(798213, 2, 5, 74, 74, true, false));
        assertFalse(pause.recovered(820997, 2, 4, 74, 74, true, false));
        assertFalse(QualityContention.CLEAR.recovered(798213, 2, 4, 74, 74, true, false));
    }
}
