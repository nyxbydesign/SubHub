package com.subhub.app.remote;

import org.junit.Test;
import static org.junit.Assert.*;

public final class NotificationPreviewPolicyTest {
    @Test public void transportsOrdinaryTitlesAndBodiesWithoutCategoryInput() {
        assertEquals(new NotificationPreviewPolicy.SafePreview("Lunch with Alex", "See you at noon"),
                NotificationPreviewPolicy.select("Lunch with Alex", "See you at noon"));
        assertEquals(new NotificationPreviewPolicy.SafePreview("Delivery", "Parcel 23 is ready"),
                NotificationPreviewPolicy.select("Delivery", "Parcel 23 is ready"));
    }

    @Test public void boundsTextWithoutSplittingSurrogatePair() {
        assertEquals("a".repeat(119), NotificationPreviewPolicy.select("a".repeat(119) + "📬", "").title());
        assertEquals("b".repeat(360), NotificationPreviewPolicy.select("", "b".repeat(361)).detail());
    }

    @Test public void emptySanitizedContentStaysEmpty() {
        assertEquals(new NotificationPreviewPolicy.SafePreview("", ""), NotificationPreviewPolicy.select("", ""));
    }
}
