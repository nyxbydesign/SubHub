package com.subhub.app.points;

import android.content.Context;

import com.subhub.app.remote.PeerTransport;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** A bounded optional bulk phase for a Dom's current shop preview images. */
public final class PointsShopIconPeer {
    public static final String CAPABILITY = "pointsShopIconsVersion";
    public static final String HEAD = "pointsShopIconsHead";
    public static final int VERSION = 1;

    @FunctionalInterface interface Receipt {
        void save(String expected, String accepted) throws Exception;
    }

    public static String head(Context context, RemoteStore store, RemoteStore.Peer peer) {
        return PointsRepository.shopIconsHead(context, store, peer);
    }

    public static void clearLegacyPreview(Context context, RemoteStore store, RemoteStore.Peer peer) {
        String old = PointsRepository.shopIconsSnapshot(context, store, peer);
        if (!old.isEmpty()) PointsRepository.acceptShopIcons(context, store, peer, old, "");
    }

    public static boolean exchange(Context context, RemoteStore store, PeerTransport.Connection connection,
            RemoteStore.Peer peer, long deadline, Runnable requireActive) throws Exception {
        requireActive.run();
        String snapshot = PointsRepository.shopIconsSnapshot(context, store, peer);
        return exchange(connection, peer.identity, peer.generation, peer.localRole, deadline, requireActive,
                snapshot, PointsIconImage::isValid,
                (expected, accepted) -> PointsRepository.acceptShopIcons(context, store, peer, expected, accepted));
    }

    static boolean exchange(PeerTransport.Connection connection, String peerIdentity, String generation,
            RemoteProtocol.Role role, long deadline, Runnable requireActive, String packed,
            Predicate<String> validImage, Receipt receipt) throws Exception {
        var wire = new PointsShopIconPeer(connection, peerIdentity, generation, deadline, requireActive);
        wire.check();
        PointsShopIcons snapshot = PointsShopIcons.unpack(packed);
        if (role == RemoteProtocol.Role.DOM) {
            wire.write("points_shop_icons", snapshot.manifest());
            JSONArray wanted = wire.read("points_shop_icons_want").getJSONArray("digests");
            wire.write("points_shop_icons_page", snapshot.page(wanted));
            return false;
        }
        Map<String, String> offered = PointsShopIcons.readManifest(wire.read("points_shop_icons"));
        List<String> wanted = snapshot.wanted(offered);
        wire.write("points_shop_icons_want", new JSONObject().put("digests", new JSONArray(wanted)));
        PointsShopIcons accepted = snapshot.accept(offered, wanted, wire.read("points_shop_icons_page"), validImage);
        wire.check();
        receipt.save(packed, accepted.pack());
        return !wanted.isEmpty() && !accepted.wanted(offered).isEmpty();
    }

    private final PeerTransport.Connection connection;
    private final String peerIdentity, generation;
    private final long deadline;
    private final Runnable requireActive;

    private PointsShopIconPeer(PeerTransport.Connection connection, String peerIdentity, String generation,
            long deadline, Runnable requireActive) {
        this.connection = connection;
        this.peerIdentity = peerIdentity;
        this.generation = generation;
        this.deadline = deadline;
        this.requireActive = requireActive;
    }

    private void write(String type, JSONObject payload) throws Exception {
        connection.setReadTimeoutMillis(check());
        RemoteProtocol.write(connection.output(), new JSONObject().put("version", RemoteProtocol.VERSION)
                .put("generation", generation).put("type", type).put("payload", payload));
    }

    private JSONObject read(String type) throws Exception {
        connection.setReadTimeoutMillis(check());
        JSONObject message = RemoteProtocol.read(connection.input());
        check();
        if (!type.equals(message.get("type")) || !generation.equals(message.get("generation")))
            throw new SecurityException("Unexpected Points shop icon frame");
        return message.getJSONObject("payload");
    }

    private long check() throws SocketTimeoutException {
        if (!peerIdentity.equals(connection.authenticatedPeerIdentity())) throw new SecurityException("Points peer mismatch");
        requireActive.run();
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new SocketTimeoutException("Points shop icon transfer expired");
        return Math.min(10_000L, Math.max(1L, remaining / 1_000_000L));
    }
}
