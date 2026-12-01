package com.subhub.app.remote;

import java.util.Base64;
import org.junit.Test;
import static org.junit.Assert.*;

public final class NotificationPreviewInboxTest {
    private static final String PEER = "a".repeat(64);
    private static final String OTHER = "b".repeat(64);
    private static final long NOW = 200;

    @Test public void backgroundContainsNoKeyOrTextAndExactLiveSourceCanOpen() throws Exception {
        var sender = new NotificationPreviewInbox();
        var recipient = new NotificationPreviewInbox();
        var target = new NotificationPreviewInbox.Scope(PEER, "pair");
        var source = new NotificationPreviewInbox.Scope(OTHER, "pair");
        var envelope = sender.seal(target, 3, 10, "Synthetic preview", "Synthetic detail", NOW,
                sender.sourceVersion());
        var wire = PairedNotificationSignal.signal("pair", envelope);
        assertFalse(wire.toString().contains("Synthetic"));
        assertFalse(wire.has("key"));
        recipient.keep(source, PairedNotificationSignal.readSignal(wire, "pair"), NOW);
        assertEquals(1, recipient.pending(source, NOW).size());
        assertNull(recipient.key(source, 3, envelope.id(), 10, NOW));
        assertNull(sender.key(source, 3, envelope.id(), 10, NOW));
        assertNull(sender.key(target, 4, envelope.id(), 10, NOW));
        assertNull(sender.key(target, 3, envelope.id(), 11, NOW));
        var release = sender.key(target, 3, envelope.id(), 10, NOW);
        assertEquals("Synthetic detail", NotificationPreviewInbox.open("pair", envelope, release.key()).detail());
        assertThrows(Exception.class, () -> NotificationPreviewInbox.open("different", envelope, release.key()));
        byte[] bytes = Base64.getDecoder().decode(envelope.cipher());
        bytes[bytes.length - 1] ^= 1;
        var tampered = new NotificationPreviewInbox.Envelope(envelope.id(), Base64.getEncoder().encodeToString(bytes));
        assertThrows(Exception.class, () -> NotificationPreviewInbox.open("pair", tampered, release.key()));
    }

    @Test public void revokePreventsLateQueuedSealAndExpiryRejectsBothStores() throws Exception {
        var inbox = new NotificationPreviewInbox();
        var scope = new NotificationPreviewInbox.Scope(PEER, "pair");
        long oldVersion = inbox.sourceVersion();
        var envelope = inbox.seal(scope, 3, 10, "Title", "Detail", NOW, oldVersion);
        inbox.keep(scope, envelope, NOW);
        inbox.clearSource();
        assertNull(inbox.key(scope, 3, envelope.id(), 10, NOW));
        assertNull(inbox.seal(scope, 3, 10, "Title", "Detail", NOW, oldVersion));
        assertEquals(0, inbox.deadline(scope, envelope, NOW + NotificationPreviewInbox.TTL_MS));
        var renewed = inbox.seal(scope, 4, 20, "Title", "Detail", NOW, inbox.sourceVersion());
        inbox.remove(scope);
        assertNull(inbox.key(scope, 4, renewed.id(), 20, NOW));
        assertTrue(inbox.pending(scope, NOW).isEmpty());
    }

    @Test public void transientInboxIsBoundedAndDuplicateCannotExtendExpiry() throws Exception {
        var inbox = new NotificationPreviewInbox();
        var scope = new NotificationPreviewInbox.Scope(PEER, "pair");
        for (int i = 0; i <= NotificationPreviewInbox.CAPACITY; i++) {
            var envelope = inbox.seal(scope, 3, 10, "Title", "Detail", NOW, inbox.sourceVersion());
            inbox.keep(scope, envelope, NOW);
            inbox.keep(scope, envelope, NOW + 100);
        }
        assertEquals(NotificationPreviewInbox.CAPACITY, inbox.pending(scope, NOW).size());
        assertTrue(inbox.pending(scope, NOW + NotificationPreviewInbox.TTL_MS).isEmpty());
    }
}
