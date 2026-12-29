package com.subhub.app.internal;

import static org.junit.Assert.*;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public final class InternalStorageTest {
    @Test public void targetNeverAliasesLocalOrPeer() { InternalStorageChecks.targetNeverAliasesLocalOrPeer(); }
    @Test public void binaryCodecPreservesAllPreferenceTypes() { InternalStorageChecks.binaryCodecPreservesAllPreferenceTypes(); }
    @Test public void binaryCodecRejectsCorruptionTruncationAndExtraBytes() { InternalStorageChecks.binaryCodecRejectsCorruptionTruncationAndExtraBytes(); }
    @Test public void invalidFieldsAndUnicodeFailBeforeAcknowledgement() { InternalStorageChecks.invalidFieldsAndUnicodeFailBeforeAcknowledgement(); }
    @Test public void visibilityRotatesGenerationAndRetainsData() { InternalStorageChecks.visibilityRotatesGenerationAndRetainsData(); }
    @Test public void configurationSavesAdvanceWithoutWaitingForNextSession() { InternalStorageChecks.configurationSavesAdvanceWithoutWaitingForNextSession(); }
    @Test public void staleGenerationAndFullRecordWritesConflict() { InternalStorageChecks.staleGenerationAndFullRecordWritesConflict(); }
    @Test public void uncertainCommitNeverPublishesEvenIfBackendMemoryChanged() { InternalStorageChecks.uncertainCommitNeverPublishesEvenIfBackendMemoryChanged(); }
    @Test public void definiteFailurePublishesNothingAndPreservesReadableState() { InternalStorageChecks.definiteFailurePublishesNothingAndPreservesReadableState(); }
    @Test public void listenersRunAfterTransactionsAndDoNotReclassifySavedData() { InternalStorageChecks.listenersRunAfterTransactionsAndDoNotReclassifySavedData(); }
    @Test public void exhaustedAndInvalidTransitionsFailClosed() { InternalStorageChecks.exhaustedAndInvalidTransitionsFailClosed(); }
    @Test public void semanticValidatorPreventsVisibilityOverCorruptConfiguration() { InternalStorageChecks.semanticValidatorPreventsVisibilityOverCorruptConfiguration(); }
    @Test public void noOpWritesDoNotInventAcknowledgedRevisions() { InternalStorageChecks.noOpWritesDoNotInventAcknowledgedRevisions(); }
    @Test public void totalEncodingSizeIsBoundedDuringWrites() { InternalStorageChecks.totalEncodingSizeIsBoundedDuringWrites(); }
    @Test public void diskRoundTripRetainsOwnedNamespacesAndNeverTouchesSibling() throws Exception { InternalStorageChecks.diskRoundTripRetainsOwnedNamespacesAndNeverTouchesSibling(); }
    @Test public void missingEstablishedRecordAndLockNeverReseed() throws Exception { InternalStorageChecks.missingEstablishedRecordAndLockNeverReseed(); }
    @Test public void corruptEstablishedRecordNeverReseeds() throws Exception { InternalStorageChecks.corruptEstablishedRecordNeverReseeds(); }
    @Test public void pathsAndSymlinksCannotAliasSiblingData() throws Exception { InternalStorageChecks.pathsAndSymlinksCannotAliasSiblingData(); }
    @Test public void concurrentBackendsCompareTheEntireExpectedRecord() throws Exception { InternalStorageChecks.concurrentBackendsCompareTheEntireExpectedRecord(); }
    @Test public void trustedPhysicalParentAliasIsCanonicalizedOnlyAtBoundary() throws Exception { InternalStorageChecks.trustedPhysicalParentAliasIsCanonicalizedOnlyAtBoundary(); }
    @Test public void ownedRootSymlinkIsNeverCanonicalizedIntoSiblingData() throws Exception { InternalStorageChecks.ownedRootSymlinkIsNeverCanonicalizedIntoSiblingData(); }
    @Test public void lazyOwnedDirectoryCreationIsConcurrentAndRejectsNonDirectories() throws Exception { InternalStorageChecks.lazyOwnedDirectoryCreationIsConcurrentAndRejectsNonDirectories(); }

    @Test public void interruptedReadDoesNotPoisonTheStoreButCorruptionDoes() {
        InternalSubRecord record = InternalSubStore.initial(new InternalProfile("Demo Sub", "", "", "", 0), Map.of());
        AtomicReference<IOException> failure = new AtomicReference<>();
        InternalSubStore store = new InternalSubStore(new InternalSubStore.Backend() {
            @Override public InternalSubRecord read() throws IOException {
                IOException current = failure.get();
                if (current != null) throw current;
                return record;
            }
            @Override public InternalSubStore.Outcome compareAndSet(InternalSubRecord expected, InternalSubRecord next) {
                throw new AssertionError("A read must not write");
            }
        });
        ClosedByInterruptException interrupt = new ClosedByInterruptException();
        failure.set(interrupt);
        try {
            assertSame(interrupt, assertThrows(InternalSubStore.ReadInterruptedException.class, store::read).getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
        failure.set(null);
        assertEquals(record, store.read());

        IOException corruption = new IOException("Invalid durable profile");
        failure.set(corruption);
        Thread.currentThread().interrupt();
        try {
            assertSame(corruption, assertThrows(InternalSubStore.PersistenceException.class, store::read).getCause());
        } finally { Thread.interrupted(); }
        failure.set(null);
        assertEquals(InternalSubStore.Outcome.UNCERTAIN,
                assertThrows(InternalSubStore.PersistenceException.class, store::read).outcome);
    }
}
