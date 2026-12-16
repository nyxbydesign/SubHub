package com.subhub.app.remote;

import static org.junit.Assert.*;

import android.content.Context;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@RunWith(AndroidJUnit4.class)
public class RemoteTransportAndroidTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test public void javaConsumerLoadsNativeLibraryAndPreservesIdentity() throws Exception {
        byte[] seed = seed();
        String identity;
        try (PeerTransport endpoint = IrohPeerTransport.open(context,seed,new String[0],10_000)) {
            identity = endpoint.localIdentity();
            assertEquals(64, identity.length());
        }
        try (PeerTransport endpoint = IrohPeerTransport.open(context,seed,new String[0],10_000)) {
            assertEquals(identity,endpoint.localIdentity());
        }
    }

    @Test public void directEncryptedJavaStreamRoundTrip() throws Exception {
        roundTrip(false);
    }

    @Test public void batchedDeviceAccessFileLeavesAuthenticatedStreamReadyForNextRequest() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        byte[] expected = new byte[9 * FullAccessChannel.CHUNK_BYTES + 73];
        new java.util.Random(27).nextBytes(expected);
        try (PeerTransport viewer = IrohPeerTransport.open(context, seed(), new String[0], 10_000);
                PeerTransport device = IrohPeerTransport.open(context, seed(), new String[0], 10_000)) {
            Future<?> peer = worker.submit(() -> {
                try (PeerTransport.Connection wire = device.accept(10_000)) {
                    assertEquals(viewer.localIdentity(), wire.authenticatedPeerIdentity());
                    JSONObject open = RemoteProtocol.read(wire.input());
                    FullAccessChannel.require(open, FullAccessChannel.REQUEST);
                    assertEquals("download", open.getString("op"));
                    RemoteProtocol.write(wire.output(), FullAccessChannel.frame(FullAccessChannel.RESPONSE).put("status", "transfer"));
                    FullAccessChannel.ChunkOutput output = new FullAccessChannel.ChunkOutput(wire, () -> true);
                    output.write(expected);
                    output.complete();
                    JSONObject next = RemoteProtocol.read(wire.input());
                    assertEquals("list", next.getString("op"));
                    RemoteProtocol.write(wire.output(), FullAccessChannel.frame(FullAccessChannel.RESPONSE).put("status", "ok"));
                    assertEquals(1, wire.input().read());
                }
                return null;
            });
            try (PeerTransport.Connection wire = viewer.connect(device.localIdentity(), device.inviteRoute(), 10_000);
                    FullAccessChannel channel = new FullAccessChannel(wire, "files", new JSONObject().put("status", "ready"),
                            () -> true, () -> {})) {
                assertTrue(wire.isDirect());
                assertEquals(device.localIdentity(), wire.authenticatedPeerIdentity());
                java.io.ByteArrayOutputStream received = new java.io.ByteArrayOutputStream(expected.length);
                channel.transfer(new JSONObject().put("op", "download").put("node", "synthetic"), received);
                assertArrayEquals(expected, received.toByteArray());
                assertEquals("ok", channel.query(new JSONObject().put("op", "list")).getString("status"));
                wire.output().write(1);
                wire.output().flush();
                peer.get(15, TimeUnit.SECONDS);
            }
        } finally {
            worker.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test public void publicRelayEncryptedJavaStreamRoundTrip() throws Exception {
        org.junit.Assume.assumeTrue("Requires the owned emulator UDP-blocked relay gate",
                "true".equals(InstrumentationRegistry.getArguments().getString("require_relay")));
        roundTrip(true);
    }

    @Test public void cancellationReleasesAcceptWithoutClosingEndpoint() throws Exception {
        try (PeerTransport endpoint = IrohPeerTransport.open(context,seed(),new String[0],10_000)) {
            long start = android.os.SystemClock.elapsedRealtime();
            assertThrows(SocketTimeoutException.class, () -> endpoint.accept(200));
            assertTrue(android.os.SystemClock.elapsedRealtime()-start < 3000);
            assertEquals(64,endpoint.localIdentity().length());
            assertFalse(endpoint.inviteRoute().isEmpty());
        }
    }

    @Test public void invitationRouteCannotSubstituteAnotherIdentity() throws Exception {
        try (PeerTransport a = IrohPeerTransport.open(context,seed(),new String[0],10_000);
             PeerTransport b = IrohPeerTransport.open(context,seed(),new String[0],10_000)) {
            assertThrows(IOException.class, () -> b.connect(b.localIdentity(),a.inviteRoute(),1000));
        }
    }

    @Test public void idleStreamReadDeadlineClosesConnection() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (PeerTransport a = IrohPeerTransport.open(context,seed(),new String[0],10_000);
             PeerTransport b = IrohPeerTransport.open(context,seed(),new String[0],10_000)) {
            Future<PeerTransport.Connection> accepting = executor.submit(() -> a.accept(10_000));
            try (PeerTransport.Connection client = b.connect(a.localIdentity(),a.inviteRoute(),10_000);
                 PeerTransport.Connection server = accepting.get(10,TimeUnit.SECONDS)) {
                server.setReadTimeoutMillis(200);
                assertThrows(SocketTimeoutException.class, () -> server.input().read());
            }
        } finally { executor.shutdownNow(); }
    }

    @Test public void frameDeadlineIsNotExtendedByDrippingBytes() throws Exception {
        ExecutorService executor=Executors.newFixedThreadPool(2);
        try(PeerTransport a=IrohPeerTransport.open(context,seed(),new String[0],10_000);
            PeerTransport b=IrohPeerTransport.open(context,seed(),new String[0],10_000)) {
            Future<PeerTransport.Connection> accepting=executor.submit(() -> a.accept(10_000));
            try(PeerTransport.Connection client=b.connect(a.localIdentity(),a.inviteRoute(),10_000);
                PeerTransport.Connection server=accepting.get(10,TimeUnit.SECONDS)) {
                java.io.ByteArrayOutputStream encoded=new java.io.ByteArrayOutputStream();
                RemoteProtocol.write(encoded,new JSONObject().put("version",1).put("value","slow"));
                Future<?> writer=executor.submit(() -> {
                    try {
                        for(byte value:encoded.toByteArray()) {client.output().write(value);client.output().flush();Thread.sleep(100);}
                    } catch(Exception closed) { /* The receiver closes at its absolute frame deadline. */ }
                });
                server.setReadTimeoutMillis(400);long start=android.os.SystemClock.elapsedRealtime();
                assertThrows(SocketTimeoutException.class, () -> RemoteProtocol.read(server.input()));
                assertTrue(android.os.SystemClock.elapsedRealtime()-start<2500);
                writer.get(5,TimeUnit.SECONDS);
            }
        } finally {executor.shutdownNow();}
    }

    private void roundTrip(boolean requireRelay) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        String[] relays = requireRelay ? null : new String[0];
        try (PeerTransport a = IrohPeerTransport.open(context,seed(),relays,15_000);
             PeerTransport b = IrohPeerTransport.open(context,seed(),relays,15_000)) {
            String route = a.inviteRoute();
            if (requireRelay) {
                assertTrue("No public relay route available",IrohTestRoutes.hasRelay(route));
            }
            Future<PeerTransport.Connection> accepting = executor.submit(() -> a.accept(45_000));
            try (PeerTransport.Connection client = b.connect(a.localIdentity(),route,45_000);
                 PeerTransport.Connection server = accepting.get(45,TimeUnit.SECONDS)) {
                assertEquals(a.localIdentity(),client.authenticatedPeerIdentity());
                assertEquals(b.localIdentity(),server.authenticatedPeerIdentity());
                RemoteProtocol.write(client.output(),new JSONObject().put("version",1).put("protectedSeconds",1234));
                JSONObject received = RemoteProtocol.read(server.input());
                assertEquals(1234,received.getLong("protectedSeconds"));
                RemoteProtocol.write(server.output(),received);
                assertEquals(1234,RemoteProtocol.read(client.input()).getLong("protectedSeconds"));
                assertEquals(!requireRelay,client.isDirect());
                assertEquals(!requireRelay,server.isDirect());
            }
        } finally { executor.shutdownNow(); }
    }

    private static byte[] seed() {
        byte[] value = new byte[32]; new SecureRandom().nextBytes(value); return value;
    }
}
