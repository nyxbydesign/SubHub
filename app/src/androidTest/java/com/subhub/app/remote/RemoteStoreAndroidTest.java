package com.subhub.app.remote;

import static org.junit.Assert.*;

import android.content.Context;
import android.database.sqlite.SQLiteConstraintException;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.points.PointsPeer;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

@RunWith(AndroidJUnit4.class)
public class RemoteStoreAndroidTest {
    private static final String DOM = repeat('a'), SUB = repeat('b'), SUB2 = repeat('c');
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final List<String> databases = new ArrayList<>();
    private final List<RemoteStore> stores = new ArrayList<>();
    private RemoteStore dom, sub;
    private String generation;

    @Before public void setup() {
        dom = store(); sub = store(); generation = pair(dom,sub,SUB);
    }
    @After public void cleanup() {
        for (RemoteStore store : stores) store.close();
        for (String name : databases) context.deleteDatabase(name);
    }

    @Test public void metadataSkipsEqualRowsAndPreservesPointsRevisionThroughFailure() {
        String capability = PointsPeer.CAPABILITY, error = "connection_error", missing = "missing";
        String pending = "fixture_metadata_rollback";
        var db = dom.getWritableDatabase();
        long revision = dom.pointsPresentationRevision();
        db.beginTransaction();
        try (var changes = db.compileStatement("SELECT changes()")) {
            assertEquals(missing, dom.metadata(SUB, generation, error, missing));
            dom.putMetadata(SUB, generation, error, "");
            assertEquals("An empty value creates an absent row", 1L, changes.simpleQueryForLong());
            assertEquals("", dom.metadata(SUB, generation, error, missing));
            dom.putMetadata(SUB, generation, error, "");
            assertEquals("An equal empty value skips the write", 0L, changes.simpleQueryForLong());

            dom.putMetadata(SUB, generation, capability, "1");
            assertEquals(1L, changes.simpleQueryForLong());
            dom.putMetadata(SUB, generation, capability, "1");
            assertEquals("An equal Points value skips the write", 0L, changes.simpleQueryForLong());
            assertEquals("An equal Points write still invalidates presentation", revision + 2, dom.pointsPresentationRevision());
            dom.putMetadata(SUB, generation, capability, "0");
            assertEquals("A changed Points value replaces the row", 1L, changes.simpleQueryForLong());
            assertEquals("0", dom.metadata(SUB, generation, capability, missing));
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }

        db.beginTransaction();
        try (var changes = db.compileStatement("SELECT changes()")) {
            dom.putMetadata(SUB, generation, capability, "1");
            assertEquals(1L, changes.simpleQueryForLong());
            dom.putMetadata(SUB, generation, error, "offline");
            assertEquals(1L, changes.simpleQueryForLong());
            dom.putMetadata(SUB, generation, pending, "staged");
            assertEquals(1L, changes.simpleQueryForLong());
            assertThrows(SQLiteConstraintException.class, () -> dom.putMetadata(SUB, generation, capability, null));
            assertEquals("A failed Points update still invalidates presentation", revision + 5, dom.pointsPresentationRevision());
            assertThrows(SQLiteConstraintException.class, () -> dom.putMetadata(null, generation, capability, "1"));
            assertThrows(SQLiteConstraintException.class, () -> dom.putMetadata(SUB, null, capability, "1"));
            assertThrows(SQLiteConstraintException.class, () -> dom.putMetadata(SUB, generation, null, "1"));
            assertEquals("Failed Points writes still invalidate presentation", revision + 7, dom.pointsPresentationRevision());
            assertEquals("1", dom.metadata(SUB, generation, capability, missing));
            assertEquals("offline", dom.metadata(SUB, generation, error, missing));
            assertEquals("staged", dom.metadata(SUB, generation, pending, missing));
        } finally { db.endTransaction(); }
        assertEquals("0", dom.metadata(SUB, generation, capability, missing));
        assertEquals("", dom.metadata(SUB, generation, error, missing));
        assertEquals(missing, dom.metadata(SUB, generation, pending, missing));
        assertEquals(revision + 7, dom.pointsPresentationRevision());
    }

    @Test public void acknowledgementAdvancesOnlyAfterDurableReceipt() throws Exception {
        sub.publish(DOM,generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("protectedSeconds",12),false,1000);
        RemoteProtocol.Batch sent = sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS);
        assertEquals(0,sent.after);
        RemoteProtocol.Ack ack = dom.receive(SUB,sent);
        assertEquals(0,sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS).after);
        sub.acknowledge(DOM,ack);
        RemoteProtocol.Batch next = sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS);
        assertEquals(1,next.after); assertTrue(next.changes.isEmpty());
        assertEquals(12,dom.mirrored(SUB,generation,RemoteProtocol.Stream.STATS,"summary").getLong("protectedSeconds"));
    }

    @Test public void lostAckAndNewerCoalescedUpdatesAreSafe() throws Exception {
        sub.publish(DOM,generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",1),false,1000);
        RemoteProtocol.Batch first = sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS);
        dom.receive(SUB,first);
        sub.publish(DOM,generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",2),false,1001);
        RemoteProtocol.Batch retry = sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS);
        sub.acknowledge(DOM,dom.receive(SUB,retry));
        dom.receive(SUB,first);
        assertEquals(2,dom.mirrored(SUB,generation,RemoteProtocol.Stream.STATS,"summary").getLong("count"));
    }

    @Test public void updateDuringOutstandingAckIsNotLost() throws Exception {
        sub.publish(DOM,generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",1),false,1000);
        RemoteProtocol.Batch first = sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS);
        RemoteProtocol.Ack ack = dom.receive(SUB,first);
        sub.publish(DOM,generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",2),false,1001);
        sub.acknowledge(DOM,ack);
        RemoteProtocol.Batch next = sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS);
        assertEquals(1,next.after); assertEquals(2,next.through);
        assertEquals(2,new JSONObject(next.changes.get(0).body).getInt("count"));
    }

    @Test public void pendingProbeDoesNotReplaceAnOutstandingOffer() throws Exception {
        RemoteProtocol.Stream stream = RemoteProtocol.Stream.STATS;
        assertFalse(sub.hasPendingBatch(DOM, generation, stream));
        sub.publish(DOM, generation, stream, "summary", new JSONObject().put("count", 1), false, 1000);
        assertTrue(sub.hasPendingBatch(DOM, generation, stream));
        RemoteProtocol.Batch first = sub.nextBatch(DOM, generation, stream);
        RemoteProtocol.Ack firstReceipt = dom.receive(SUB, first);

        sub.publish(DOM, generation, stream, "summary", new JSONObject().put("count", 2), false, 1001);
        assertTrue(sub.hasPendingBatch(DOM, generation, stream));
        sub.acknowledge(DOM, firstReceipt);
        assertTrue(sub.hasPendingBatch(DOM, generation, stream));
        RemoteProtocol.Batch second = sub.nextBatch(DOM, generation, stream);
        assertEquals(1, second.after);
        assertEquals(2, second.through);
        sub.acknowledge(DOM, dom.receive(SUB, second));
        assertFalse(sub.hasPendingBatch(DOM, generation, stream));
        assertThrows(SecurityException.class,
                () -> sub.hasPendingBatch(DOM, generation, RemoteProtocol.Stream.CONFIGURATION));
    }

    @Test public void duplicateAndDeletionSurviveDatabaseReopen() throws Exception {
        sub.publish(DOM,generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",1),false,1000);
        RemoteProtocol.Batch batch = sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS);
        dom.receive(SUB,batch); dom.receive(SUB,batch);
        assertEquals(1,dom.mirror(SUB,generation,RemoteProtocol.Stream.STATS).size());
        String name = databases.get(0); dom.close();
        dom = new RemoteStore(context,name); stores.add(dom);
        dom.receive(SUB,batch);
        sub.acknowledge(DOM,new RemoteProtocol.Ack(batch));
        sub.publish(DOM,generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject(),true,1001);
        RemoteProtocol.Batch deletion = sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS);
        sub.acknowledge(DOM,dom.receive(SUB,deletion));
        assertNull(dom.mirrored(SUB,generation,RemoteProtocol.Stream.STATS,"summary"));
    }

    @Test public void authorityAndGenerationCannotBeSelectedByPayload() {
        assertThrows(SecurityException.class, () -> sub.publish(DOM,generation,RemoteProtocol.Stream.CONFIGURATION,"active",new JSONObject(),false,1000));
        RemoteProtocol.Batch wrongRole = new RemoteProtocol.Batch(generation,RemoteProtocol.Stream.STATS,0,1,
                Collections.singletonList(new RemoteProtocol.Change(1,"summary","{}",false,1000)));
        assertThrows(SecurityException.class, () -> sub.receive(DOM,wrongRole));
        RemoteProtocol.Batch wrongGeneration = new RemoteProtocol.Batch("other",RemoteProtocol.Stream.STATS,0,1,
                Collections.singletonList(new RemoteProtocol.Change(1,"summary","{}",false,1000)));
        assertThrows(SecurityException.class, () -> dom.receive(SUB,wrongGeneration));
    }

    @Test public void multipleSubsHaveIndependentMirrorsAndAcknowledgements() throws Exception {
        RemoteStore secondSub = store(); String secondGeneration = pair(dom,secondSub,SUB2);
        sub.publish(DOM,generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",1),false,1000);
        secondSub.publish(DOM,secondGeneration,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",99),false,1000);
        RemoteProtocol.Batch first = sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS);
        sub.acknowledge(DOM,dom.receive(SUB,first));
        dom.receive(SUB2,secondSub.nextBatch(DOM,secondGeneration,RemoteProtocol.Stream.STATS));
        assertEquals(1,dom.mirrored(SUB,generation,RemoteProtocol.Stream.STATS,"summary").getInt("count"));
        assertEquals(99,dom.mirrored(SUB2,secondGeneration,RemoteProtocol.Stream.STATS,"summary").getInt("count"));
        assertEquals(0,secondSub.nextBatch(DOM,secondGeneration,RemoteProtocol.Stream.STATS).after);
    }

    @Test public void subCannotGainAnotherDomWithoutRevocation() {
        PairingInvite other = PairingInvite.create(SUB2,"ticket",1000);
        assertThrows(android.database.sqlite.SQLiteConstraintException.class, () -> TimedPairingFixture.stageSub(sub, other, "Other Dom"));
        sub.revoke(DOM,generation);
        TimedPairingFixture.activeSub(sub, other, SUB, "Other Dom");
        assertTrue(sub.isRemotelyControlled());
        assertEquals(2,sub.peers(true).size());
    }

    @Test public void revokedPairCannotSendAndArchivedHistoryRemains() throws Exception {
        sub.publish(DOM,generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",5),false,1000);
        RemoteProtocol.Batch batch = sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS);
        dom.receive(SUB,batch); dom.revoke(SUB,generation);
        assertThrows(SecurityException.class, () -> dom.receive(SUB,batch));
        assertEquals(5,dom.mirrored(SUB,generation,RemoteProtocol.Stream.STATS,"summary").getInt("count"));
        assertEquals(RemoteStore.State.REVOKED,dom.peer(SUB,generation).state);
    }

    @Test public void invitationRequiresMatchingSecretAndCandidateAndCannotBeReused() {
        PairingInvite invite = PairingInvite.create(DOM,"ticket",1000);
        PairingLifecycleClock.Source clock = TimedPairingFixture.clock(invite);
        FormalRelationshipClock.Sample sample = clock.observe();
        dom.saveTimedInvite(invite, sample, clock);
        assertThrows(SecurityException.class, () -> dom.bindTimedInvite(invite.id, SUB2, "wrong", sample, clock));
        dom.bindTimedInvite(invite.id, SUB2, invite.tokenHash(), sample, clock);
        assertThrows(SecurityException.class, () -> dom.bindTimedInvite(invite.id, SUB, invite.tokenHash(), sample, clock));
        TimedPairingFixture.approveDom(dom, invite, SUB2, "Second Sub", "", clock);
        assertThrows(SecurityException.class, () -> dom.bindTimedInvite(invite.id, SUB2, invite.tokenHash(), sample, clock));
    }

    @Test public void failedOutboxWriteRollsBackSourceRecordAndRevision() throws Exception {
        sub.getWritableDatabase().execSQL("CREATE TRIGGER refuse_outbox BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT,'fixture storage failure'); END");
        assertThrows(android.database.sqlite.SQLiteException.class, () -> sub.publish(DOM,generation,
                RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",1),false,1000));
        sub.getWritableDatabase().execSQL("DROP TRIGGER refuse_outbox");
        assertEquals(1,sub.publish(DOM,generation,RemoteProtocol.Stream.STATS,"summary",new JSONObject().put("count",1),false,1000));
        assertEquals(1,sub.nextBatch(DOM,generation,RemoteProtocol.Stream.STATS).changes.size());
    }

    @Test public void versionOneUpgradePreservesPairingOutboxAndAcknowledgement() throws Exception {
        String name="remote-legacy-"+UUID.randomUUID()+".db";databases.add(name);
        try(android.database.sqlite.SQLiteDatabase db=context.openOrCreateDatabase(name,0,null)) {
            db.execSQL("CREATE TABLE peers(peer TEXT NOT NULL,generation TEXT NOT NULL,name TEXT NOT NULL,local_role TEXT NOT NULL,state TEXT NOT NULL,last_sync INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(peer,generation))");
            db.execSQL("CREATE UNIQUE INDEX active_remote_identity ON peers(peer) WHERE state IN ('PENDING','ACTIVE')");
            db.execSQL("CREATE UNIQUE INDEX one_dom_per_sub ON peers(local_role) WHERE local_role='SUB' AND state IN ('PENDING','ACTIVE')");
            db.execSQL("CREATE TABLE invites(id TEXT PRIMARY KEY,token_hash TEXT NOT NULL,expires INTEGER NOT NULL,candidate TEXT,approved INTEGER NOT NULL DEFAULT 0,consumed INTEGER NOT NULL DEFAULT 0)");
            for(String table:new String[]{"local_objects","outbox","remote_objects"}) {
                db.execSQL("CREATE TABLE "+table+"(peer TEXT NOT NULL,generation TEXT NOT NULL,stream TEXT NOT NULL,item TEXT NOT NULL,seq INTEGER NOT NULL,body TEXT NOT NULL,deleted INTEGER NOT NULL,observed INTEGER NOT NULL,PRIMARY KEY(peer,generation,stream,item))");
            }
            db.execSQL("CREATE TABLE outgoing(peer TEXT NOT NULL,generation TEXT NOT NULL,stream TEXT NOT NULL,next_seq INTEGER NOT NULL DEFAULT 0,acked INTEGER NOT NULL DEFAULT 0,offered INTEGER NOT NULL DEFAULT 0,digest TEXT,PRIMARY KEY(peer,generation,stream))");
            db.execSQL("CREATE TABLE incoming(peer TEXT NOT NULL,generation TEXT NOT NULL,stream TEXT NOT NULL,through_seq INTEGER NOT NULL,PRIMARY KEY(peer,generation,stream))");
            db.execSQL("CREATE TABLE commands(peer TEXT NOT NULL,generation TEXT NOT NULL,id TEXT NOT NULL,revision INTEGER NOT NULL,status TEXT NOT NULL,body TEXT NOT NULL,PRIMARY KEY(peer,generation,id))");
            db.execSQL("INSERT INTO peers VALUES(?,'legacy','Dom','SUB','ACTIVE',123)",new Object[]{DOM});
            db.execSQL("INSERT INTO outgoing VALUES(?,'legacy','STATS',2,1,1,NULL)",new Object[]{DOM});
            db.execSQL("INSERT INTO outbox VALUES(?,'legacy','STATS','summary',2,'{\"count\":7}',0,1000)",new Object[]{DOM});
            db.execSQL("INSERT INTO local_objects SELECT * FROM outbox");db.setVersion(1);
        }
        RemoteStore upgraded=new RemoteStore(context,name);stores.add(upgraded);
        assertTrue(upgraded.isRemotelyControlled());assertEquals("",upgraded.peer(DOM,"legacy").route);
        assertEquals(123,upgraded.peer(DOM,"legacy").lastSyncedAt);
        RemoteProtocol.Batch pending=upgraded.nextBatch(DOM,"legacy",RemoteProtocol.Stream.STATS);
        assertEquals(1,pending.after);assertEquals(2,pending.through);assertEquals(7,new JSONObject(pending.changes.get(0).body).getInt("count"));
        assertEquals("missing",upgraded.metadata(DOM,"legacy","applied_revision","missing"));
    }

    private String pair(RemoteStore dom,RemoteStore sub,String subIdentity) {
        PairingInvite invite = PairingInvite.create(DOM,"ticket",1000);
        TimedPairingFixture.activeDom(dom, invite, subIdentity, "Sub");
        TimedPairingFixture.activeSub(sub, invite, subIdentity, "Dom");
        return invite.id;
    }
    private RemoteStore store() {
        String name = "remote-test-" + UUID.randomUUID() + ".db"; databases.add(name);
        RemoteStore store = new RemoteStore(context,name); stores.add(store); return store;
    }
    private static String repeat(char value) { return String.join("",Collections.nCopies(64,Character.toString(value))); }
}
