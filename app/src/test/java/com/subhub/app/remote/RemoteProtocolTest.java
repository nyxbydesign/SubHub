package com.subhub.app.remote;

import static org.junit.Assert.*;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.zip.GZIPOutputStream;

public class RemoteProtocolTest {
    private static final String DOM = String.join("", Collections.nCopies(64, "a"));
    private static final String SUB = String.join("", Collections.nCopies(64, "b"));

    @Test public void taskNoDeadlineNeedsMatchingSupportFromBothTaskPeers() throws Exception {
        JSONObject legacy = new JSONObject().put("tasksVersion", 1);
        assertFalse(RemoteSession.taskNoDeadlineNegotiated(legacy, true, 1));

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RemoteProtocol.write(output, new JSONObject(legacy.toString()).put("version", 1).put("taskNoDeadlineVersion", 1));
        JSONObject modern = RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray()));
        assertTrue(RemoteSession.taskNoDeadlineNegotiated(modern, true, 1));
        assertFalse(RemoteSession.taskNoDeadlineNegotiated(modern, false, 1));
        assertFalse(RemoteSession.taskNoDeadlineNegotiated(modern, true, 0));
        assertFalse(RemoteSession.taskNoDeadlineNegotiated(modern, true, 2));
        assertFalse(RemoteSession.taskNoDeadlineNegotiated(modern.put("taskNoDeadlineVersion", 2), true, 1));
    }

    @Test public void taskNoDeadlineRejectsInvalidAdvertisedVersions() throws Exception {
        JSONObject frame = new JSONObject();
        assertThrows(SecurityException.class,
                () -> RemoteSession.taskNoDeadlineNegotiated(frame.put("taskNoDeadlineVersion", 0), true, 1));
        assertThrows(SecurityException.class,
                () -> RemoteSession.taskNoDeadlineNegotiated(frame.put("taskNoDeadlineVersion", -1), false, 1));
        assertThrows(JSONException.class,
                () -> RemoteSession.taskNoDeadlineNegotiated(frame.put("taskNoDeadlineVersion", "1"), true, 1));
        assertThrows(JSONException.class,
                () -> RemoteSession.taskNoDeadlineNegotiated(frame.put("taskNoDeadlineVersion", JSONObject.NULL), true, 1));
    }

    @Test public void lateTaskSubmissionsNeedMatchingVersionsOnBothTaskPeers() throws Exception {
        JSONObject legacy = new JSONObject().put("tasksVersion", 1).put("taskNoDeadlineVersion", 1);
        assertFalse(RemoteSession.taskLateSubmissionNegotiated(legacy, true, 1));

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RemoteProtocol.write(output, legacy.put("version", 1).put("taskLateSubmissionVersion", 1));
        JSONObject modern = RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray()));
        assertTrue(RemoteSession.taskLateSubmissionNegotiated(modern, true, 1));
        assertFalse(RemoteSession.taskLateSubmissionNegotiated(modern, false, 1));
        assertFalse(RemoteSession.taskLateSubmissionNegotiated(modern, true, 0));
        assertFalse(RemoteSession.taskLateSubmissionNegotiated(modern, true, 2));
        assertFalse(RemoteSession.taskLateSubmissionNegotiated(modern.put("taskLateSubmissionVersion", 2), true, 1));
    }

    @Test public void lateTaskSubmissionsRejectInvalidAdvertisedVersions() throws Exception {
        JSONObject frame = new JSONObject();
        String version = "taskLateSubmissionVersion";
        assertThrows(SecurityException.class,
                () -> RemoteSession.taskLateSubmissionNegotiated(frame.put(version, 0), true, 1));
        assertThrows(SecurityException.class,
                () -> RemoteSession.taskLateSubmissionNegotiated(frame.put(version, -1), false, 1));
        assertThrows(JSONException.class,
                () -> RemoteSession.taskLateSubmissionNegotiated(frame.put(version, "1"), true, 1));
        assertThrows(JSONException.class,
                () -> RemoteSession.taskLateSubmissionNegotiated(frame.put(version, JSONObject.NULL), true, 1));
    }

    @Test public void canonicalDigestSurvivesObjectKeyOrdering() throws Exception {
        RemoteProtocol.Batch a = batch("{\"b\":2,\"a\":{\"z\":3,\"c\":4}}");
        RemoteProtocol.Batch b = batch("{\"a\":{\"c\":4,\"z\":3},\"b\":2}");
        assertEquals(a.digest(), b.digest());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RemoteProtocol.write(output, a.json());
        RemoteProtocol.Batch parsed = RemoteProtocol.Batch.parse(RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray())));
        assertEquals(a.digest(), parsed.digest());
        assertEquals(a.digest(), RemoteProtocol.Ack.parse(new RemoteProtocol.Ack(parsed).json()).digest);
    }

    @Test public void numericDigestSurvivesRealJsonWireNormalization() throws Exception {
        RemoteProtocol.Batch before=batch("{\"whole\":1.0,\"negativeZero\":-0.0,\"fraction\":0.2,\"exponent\":1e20,\"large\":9223372036854775807,\"nested\":[1.2500,0.0001]}");
        ByteArrayOutputStream output=new ByteArrayOutputStream();RemoteProtocol.write(output,before.json());
        RemoteProtocol.Batch after=RemoteProtocol.Batch.parse(RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray())));
        assertEquals(before.digest(),after.digest());assertEquals(before.digest(),new RemoteProtocol.Ack(after).digest);
        assertEquals(RemoteProtocol.canonical(new JSONObject().put("value",1.0f)),RemoteProtocol.canonical(new JSONObject().put("value",1)));
        assertEquals("0",RemoteProtocol.canonical(-0.0));assertThrows(IllegalArgumentException.class,()->RemoteProtocol.canonical(Double.NaN));
        assertThrows(IllegalArgumentException.class,()->RemoteProtocol.canonical(new java.math.BigDecimal("1e-1000000")));
    }

    @Test public void compressedAndUncompressedFramesCanShareAStream() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RemoteProtocol.write(output, new JSONObject().put("version", 1).put("text", "short"));
        String text = String.join("", Collections.nCopies(9000, "x"));
        RemoteProtocol.write(output, new JSONObject().put("version", 1).put("text", text));
        assertTrue(output.size() < 1000);
        ByteArrayInputStream input = new ByteArrayInputStream(output.toByteArray());
        assertEquals("short", RemoteProtocol.read(input).getString("text"));
        assertEquals(text, RemoteProtocol.read(input).getString("text"));
        assertEquals(0, input.available());
    }

    @Test public void smallRepetitiveStateUsesCompression() throws Exception {
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        String repeated=String.join("",Collections.nCopies(700,"x"));
        RemoteProtocol.write(output,new JSONObject().put("version",1).put("text",repeated));
        assertEquals(1,output.toByteArray()[4]);
        assertEquals(repeated,RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray())).getString("text"));
        output.reset();RemoteProtocol.write(output,new JSONObject().put("version",1).put("type","ack"));
        assertEquals(0,output.toByteArray()[4]);
    }

    @Test public void largerBulkBatchUsesStrongerGzipWithoutChangingTheWireContract() throws Exception {
        String text = "appName=Fixture;duration=123456;label=Sample setting;".repeat(500);
        JSONObject message = new JSONObject().put("version", 1).put("type", "batch").put("text", text);
        ByteArrayOutputStream ordinary = new ByteArrayOutputStream();
        RemoteProtocol.write(ordinary, message);
        ByteArrayOutputStream bulk = new ByteArrayOutputStream();
        RemoteProtocol.writeBulkBatch(bulk, message);
        assertTrue(bulk.size() < ordinary.size());
        assertEquals(1, bulk.toByteArray()[4]);
        assertEquals(text, RemoteProtocol.read(new ByteArrayInputStream(bulk.toByteArray())).getString("text"));

        message.put("text", "fixture".repeat(128));
        ordinary.reset();
        bulk.reset();
        RemoteProtocol.write(ordinary, message);
        RemoteProtocol.writeBulkBatch(bulk, message);
        assertArrayEquals(ordinary.toByteArray(), bulk.toByteArray());
    }

    @Test public void syncProgressCountsFramedAndBinaryBytesWithoutConsumingTheStream() throws Exception {
        JSONObject header = new JSONObject().put("version", 1).put("type", "asset_chunk").put("offset", 0);
        byte[] image = randomBytes(2048);
        PeerSyncDiagnostics.Attempt progress = new PeerSyncDiagnostics.Attempt(PeerSyncDiagnostics.Phase.MEDIA);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PeerMediaFrame.write(progress.observe(bufferedMedia(null, output)), header, image, true);
        assertEquals(new PeerSyncDiagnostics.Progress(PeerSyncDiagnostics.Phase.MEDIA, output.size(), 0), progress.snapshot());

        try (PeerTransport.Connection incoming = progress.observe(bufferedMedia(new ByteArrayInputStream(output.toByteArray()), null))) {
            assertEquals(SUB, incoming.authenticatedPeerIdentity());
            assertTrue(incoming.isDirect());
            assertArrayEquals(image, PeerMediaFrame.read(incoming, RemoteProtocol.read(incoming.input()), true));
            assertEquals(-1, incoming.input().read());
        }
        assertEquals(new PeerSyncDiagnostics.Progress(PeerSyncDiagnostics.Phase.MEDIA, output.size(), output.size()), progress.snapshot());
    }

    @Test public void anOlderBulkCompletionCannotClearNewlyObservedRemoteWork() {
        PeerSyncDiagnostics.Scope state = new PeerSyncDiagnostics.Scope();
        state.expectBulk(true);
        PeerSyncDiagnostics.BulkHint first = state.bulkHint();
        state.expectBulk(true);
        state.bulkCompleted(first, false);
        assertTrue(state.bulkHint().expected());
        state.bulkCompleted(state.bulkHint(), false);
        assertFalse(state.bulkHint().expected());
    }

    @Test public void compressionPolicyBenchmarkUsesBoundedIdenticalJsonFixtures() throws Exception {
        String[] names={"idle","runtime","contract","media"};
        JSONObject[] frames={new JSONObject().put("version",1).put("type","state_ack").put("phase",0),
                new JSONObject().put("version",1).put("type","runtime").put("state",String.join("",Collections.nCopies(25,"running=false;remaining=120;"))),
                new JSONObject().put("version",1).put("type","contract").put("settings",String.join("",Collections.nCopies(100,"feature=enabled;allowance=1800;"))),
                new JSONObject().put("version",1).put("type","asset_chunk").put("data",java.util.Base64.getEncoder().encodeToString(randomBytes(64*1024)))};
        for(int threshold:new int[]{512,1024,4096})for(int level:new int[]{java.util.zip.Deflater.BEST_SPEED,java.util.zip.Deflater.DEFAULT_COMPRESSION}) {
            for(int i=0;i<frames.length;i++) {
                ByteArrayOutputStream output=new ByteArrayOutputStream();
                // Timings are bounded diagnostic samples, never pass/fail thresholds.
                for(int warm=0;warm<4;warm++){output.reset();RemoteProtocol.write(output,frames[i],threshold,level);}
                long started=System.nanoTime();
                for(int round=0;round<16;round++){output.reset();RemoteProtocol.write(output,frames[i],threshold,level);}
                long nanos=(System.nanoTime()-started)/16;
                assertTrue(output.size()<=RemoteProtocol.MAX_FRAME_BYTES+9);
                assertEquals(RemoteProtocol.canonical(frames[i]),RemoteProtocol.canonical(RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray()))));
                System.out.println("WIRE_COMPRESSION "+new JSONObject().put("fixture",names[i]).put("threshold",threshold).put("level",level)
                        .put("plainBytes",RemoteProtocol.canonical(frames[i]).getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                        .put("wireBytes",output.size()).put("encodeNanos",nanos).toString());
            }
        }
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes=new byte[size];new java.util.Random(1701).nextBytes(bytes);return bytes;
    }

    @Test public void binaryMediaIsBoundedAndLeavesSubsequentFramesAligned() throws Exception {
        byte[] image = randomBytes(RemoteAssets.CHUNK_BYTES);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PeerMediaFrame.write(bufferedMedia(null, output), new JSONObject().put("version", 1)
                .put("type", "asset_chunk").put("offset", 0), image, true);
        int binaryBytes = output.size();
        assertTrue(binaryBytes - image.length < 100);
        ByteArrayOutputStream base64 = new ByteArrayOutputStream();
        PeerMediaFrame.write(bufferedMedia(null, base64), new JSONObject().put("version", 1)
                .put("type", "asset_chunk").put("offset", 0), image, false);
        assertTrue(binaryBytes < base64.size());

        RemoteProtocol.write(output, new JSONObject().put("version", 1).put("type", "after_media"));
        ByteArrayInputStream input = new ByteArrayInputStream(output.toByteArray());
        JSONObject header = RemoteProtocol.read(input);
        assertFalse(header.has("data"));
        assertArrayEquals(image, PeerMediaFrame.read(bufferedMedia(input, null), header, true));
        assertEquals("after_media", RemoteProtocol.read(input).getString("type"));
        assertThrows(IOException.class, () -> PeerMediaFrame.read(bufferedMedia(input, null),
                header.put("bytes", RemoteAssets.CHUNK_BYTES + 1), true));
        assertThrows(java.io.EOFException.class, () -> PeerMediaFrame.read(bufferedMedia(input, null),
                header.put("bytes", 1), true));
    }

    private static PeerTransport.Connection bufferedMedia(ByteArrayInputStream input, ByteArrayOutputStream output) {
        return new PeerTransport.Connection() {
            @Override public String authenticatedPeerIdentity() { return SUB; }
            @Override public ByteArrayInputStream input() { return input; }
            @Override public ByteArrayOutputStream output() { return output; }
            @Override public void setReadTimeoutMillis(long timeout) { }
            @Override public boolean isDirect() { return true; }
            @Override public void close() { }
        };
    }

    @Test public void refusesCompressionBombBeforeJsonParsing() throws Exception {
        ByteArrayOutputStream zipped = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(zipped)) { gzip.write(new byte[RemoteProtocol.MAX_FRAME_BYTES + 1]); }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DataOutputStream frame = new DataOutputStream(output);
        frame.writeInt(0x53554831); frame.writeByte(1); frame.writeInt(zipped.size()); frame.write(zipped.toByteArray());
        assertThrows(IOException.class, () -> RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray())));
    }

    @Test public void refusesOversizedHeaderBeforePayloadAllocation() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DataOutputStream frame = new DataOutputStream(output);
        frame.writeInt(0x53554831); frame.writeByte(0); frame.writeInt(Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray())));
    }

    @Test public void refusesUnknownFlagsAndMalformedUtf8() throws Exception {
        for (int flags : new int[]{0, 2}) {
            ByteArrayOutputStream output=new ByteArrayOutputStream();
            DataOutputStream frame=new DataOutputStream(output);
            frame.writeInt(0x53554831);frame.writeByte(flags);frame.writeInt(2);
            frame.write(new byte[]{(byte)0xc3,0x28});
            assertThrows(IOException.class,()->RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray())));
        }
    }

    @Test public void rejectsFractionalAndStringSequenceNumbers() throws Exception {
        JSONObject json = batch("{}").json();
        json.put("through", 1.5);
        assertThrows(org.json.JSONException.class, () -> RemoteProtocol.Batch.parse(json));
        json.put("through", "1");
        assertThrows(org.json.JSONException.class, () -> RemoteProtocol.Batch.parse(json));
    }

    @Test public void allowsCoalescedSequenceHolesButRejectsMissingBoundary() {
        new RemoteProtocol.Batch("generation", RemoteProtocol.Stream.STATS, 0, 8,
                Arrays.asList(new RemoteProtocol.Change(3, "a", "{}", false, 1),
                        new RemoteProtocol.Change(8, "b", "{}", false, 1)));
        assertThrows(IllegalArgumentException.class, () -> new RemoteProtocol.Batch("generation",
                RemoteProtocol.Stream.STATS, 0, 8, Collections.singletonList(new RemoteProtocol.Change(3,"a","{}",false,1))));
    }

    @Test public void rejectsOutOfOrderChangesAndPayloadBearingTombstone() {
        assertThrows(IllegalArgumentException.class, () -> new RemoteProtocol.Batch("generation", RemoteProtocol.Stream.STATS, 0, 3,
                Arrays.asList(new RemoteProtocol.Change(3,"a","{}",false,1),new RemoteProtocol.Change(2,"b","{}",false,1))));
        assertThrows(IllegalArgumentException.class, () -> new RemoteProtocol.Change(1,"a","{\"secret\":1}",true,1));
    }

    @Test public void invitationRoundTripPinsIdentityAndRedactsSecret() {
        PairingInvite invite = PairingInvite.create(DOM,"opaque route+/=",1000);
        PairingInvite parsed = PairingInvite.parse(invite.link(),1001);
        assertEquals(invite.id, parsed.id); assertEquals(invite.route, parsed.route);
        assertEquals(invite.tokenHash(), parsed.tokenHash());
        assertEquals(DOM, parsed.domIdentity);
        assertFalse(invite.toString().contains(invite.secret()));
        assertNotEquals(PairingInvite.fingerprint(DOM,SUB,invite.id),PairingInvite.fingerprint(SUB,DOM,invite.id));
    }

    @Test public void invitationCodeSharesWithoutCustomSchemeAndAcceptsPaste() {
        PairingInvite invite=PairingInvite.create(DOM,"route with spaces +/",1000);
        assertTrue(invite.code().startsWith("pair?"));assertFalse(invite.code().contains("subhubapp://"));
        PairingInvite pasted=PairingInvite.parse("  "+invite.code()+"  ",1001);
        assertEquals(invite.id,pasted.id);assertEquals(invite.tokenHash(),pasted.tokenHash());assertEquals(invite.route,pasted.route);
        assertEquals(invite.link(),pasted.link());
    }

    @Test public void invitationRejectsExpiryDuplicatesAndUntrustedUriForms() {
        PairingInvite invite = PairingInvite.create(DOM,"ticket",1000);
        assertThrows(IllegalArgumentException.class, () -> PairingInvite.parse(invite.link(),invite.expiresAt));
        assertThrows(IllegalArgumentException.class, () -> PairingInvite.parse(invite.link(),0));
        assertThrows(IllegalArgumentException.class, () -> PairingInvite.parse(invite.link().replace("v=1", "v=1&v=1"),1001));
        assertThrows(IllegalArgumentException.class, () -> PairingInvite.parse(invite.link().replace("subhubapp://pair", "https://pair"),1001));
        assertThrows(IllegalArgumentException.class, () -> PairingInvite.parse(invite.link().replace("subhubapp://pair", "subhubapp://pair:123"),1001));
    }

    @Test public void unknownProtocolVersionDoesNotLookLikeAnEmptySync() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RemoteProtocol.write(output, new JSONObject().put("version",2).put("type","batch"));
        assertThrows(IOException.class, () -> RemoteProtocol.read(new ByteArrayInputStream(output.toByteArray())));
    }

    @Test public void untrustedDeviceNamesCannotInjectConfirmationLinesOrBidiControls() {
        assertEquals("Alex",RemoteProtocol.deviceName(" Alex "));
        assertEquals("هاتف",RemoteProtocol.deviceName("هاتف"));
        assertThrows(IllegalArgumentException.class, () -> RemoteProtocol.deviceName("Device\nApproved"));
        assertThrows(IllegalArgumentException.class, () -> RemoteProtocol.deviceName("Device\u202e1234"));
    }

    private static RemoteProtocol.Batch batch(String body) {
        return new RemoteProtocol.Batch("generation", RemoteProtocol.Stream.STATS,0,1,
                Collections.singletonList(new RemoteProtocol.Change(1,"summary",body,false,1000)));
    }
}
