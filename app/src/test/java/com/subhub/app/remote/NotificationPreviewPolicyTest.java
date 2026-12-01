package com.subhub.app.remote;

import org.junit.Test;
import static org.junit.Assert.*;

public final class NotificationPreviewPolicyTest {
    @Test public void privateOrUnknownDoesNotRevealContent() {
        assertEquals("", NotificationPreviewPolicy.select(false, "reminder", "Stretch break", "Nothing sensitive").title());
        assertEquals("", NotificationPreviewPolicy.select(true, null, "Stretch break", "Nothing sensitive").title());
        assertEquals("", NotificationPreviewPolicy.select(true, "system", "Stretch break", "Nothing sensitive").title());
    }

    @Test public void normalPublicStatusAndReminderExposeOnlyTitles() {
        assertEquals(new NotificationPreviewPolicy.SafePreview("Stretch break", ""),
                NotificationPreviewPolicy.select(true, "reminder", "Stretch break", "Personal details stay out"));
        assertEquals(new NotificationPreviewPolicy.SafePreview("Sync ready", ""),
                NotificationPreviewPolicy.select(true, "status", "Sync ready", "Sensitive body stays out"));
    }

    @Test public void authenticationAndSensitiveTitlesNeverBecomePreviews() {
        for (String title : new String[]{"Security code", "Recovery link", "Passwort bestätigen", "Payment ready",
                "Doctor appointment", "Boarding gate ٣", "Someone@example.com", "Look https://test.example"}) {
            assertEquals(title, "", NotificationPreviewPolicy.select(true, "reminder", title, "").title());
        }
    }

    @Test public void communicationNeverUsesSenderSubjectOrBody() {
        assertEquals(new NotificationPreviewPolicy.SafePreview("New message", ""),
                NotificationPreviewPolicy.select(true, "msg", "New message", "Private message"));
        assertEquals("", NotificationPreviewPolicy.select(true, "email", "Lunch with Alex", "Private email").title());
        assertEquals("", NotificationPreviewPolicy.select(true, "social", "Someone tagged you", "Private post").title());
    }
}
