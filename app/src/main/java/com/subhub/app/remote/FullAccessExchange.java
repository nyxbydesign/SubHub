package com.subhub.app.remote;

import android.content.Context;
import android.os.Build;

import com.subhub.app.fullaccess.FullAccessDataSources;
import com.subhub.app.fullaccess.FullAccessFiles;
import com.subhub.app.fullaccess.FullAccessScreen;
import com.subhub.app.fullaccess.FullAccessVideo;

import org.json.JSONObject;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Opt-in live requests outside the durable synchronization protocol. */
final class FullAccessExchange {
    @FunctionalInterface interface AppBlockControl {
        String apply(String app, Boolean block);
    }
    private static final Set<String> SCOPES = Set.of("contacts", "notifications", "sms", "apps", "files", "screen", "device_status");
    private static final int MAX_JPEG = 512 * 1024;

    private FullAccessExchange() { }

    static boolean validScope(String scope) { return scope != null && SCOPES.contains(scope); }

    interface NotificationPreviewKeys {
        NotificationPreviewInbox.Released key(String event);
        boolean current();
    }

    static void serve(Context context, PeerTransport.Connection connection, String scope, BooleanSupplier current,
            BooleanSupplier foreground, boolean screenRequestStates, Consumer<AutoCloseable> ownSource) throws Exception {
        serve(context, connection, scope, current, foreground, screenRequestStates, false, ownSource);
    }

    static void serve(Context context, PeerTransport.Connection connection, String scope, BooleanSupplier current,
            BooleanSupplier foreground, boolean screenRequestStates, boolean screenVideoRequested,
            Consumer<AutoCloseable> ownSource) throws Exception {
        serve(context, connection, scope, current, foreground, screenRequestStates, screenVideoRequested, ownSource, null);
    }

    static void serve(Context context, PeerTransport.Connection connection, String scope, BooleanSupplier current,
            BooleanSupplier foreground, boolean screenRequestStates, boolean screenVideoRequested,
            Consumer<AutoCloseable> ownSource, AppBlockControl appBlocks) throws Exception {
        serve(context, connection, scope, current, foreground, screenRequestStates, screenVideoRequested,
                ownSource, appBlocks, null);
    }

    static void serve(Context context, PeerTransport.Connection connection, String scope, BooleanSupplier current,
            BooleanSupplier foreground, boolean screenRequestStates, boolean screenVideoRequested,
            Consumer<AutoCloseable> ownSource, AppBlockControl appBlocks, NotificationPreviewKeys previewKeys) throws Exception {
        if (!current.getAsBoolean()) {
            RemoteProtocol.write(connection.output(), FullAccessChannel.frame(FullAccessChannel.OPENED)
                    .put("status", "disabled"));
            // Let the viewer read the status before retiring the connection.
            RemoteProtocol.read(connection.input());
            return;
        }
        boolean video = "screen".equals(scope) && screenVideoRequested && Build.VERSION.SDK_INT >= 29;
        FullAccessDataSources.ReadSession pages = new FullAccessDataSources.ReadSession();
        FullAccessFiles.Session files = null;
        FullAccessScreen.Session screen = null;
        try {
            if ("files".equals(scope)) {
                files = FullAccessFiles.open(context, current);
                ownSource.accept(files);
            }
            write(connection, FullAccessChannel.frame(FullAccessChannel.OPENED).put("status", "ready")
                    .put("detailVersion", FullAccessChannel.DETAIL_VERSION)
                    .put(FullAccessChannel.DASHBOARD, "device_status".equals(scope))
                    .put(FullAccessVideo.CAPABILITY, video)
                    .put("lazyContactPhotos", "contacts".equals(scope)).put("lazyAppUsage", "apps".equals(scope))
                    .put(com.subhub.app.fullaccess.LaunchBlocks.CAPABILITY, "apps".equals(scope) && appBlocks != null)
                    .put(NotificationPreviewInbox.CAPABILITY, "notifications".equals(scope) && previewKeys != null), current);
            while (current.getAsBoolean()) {
                connection.setReadTimeoutMillis("screen".equals(scope) ? 4_000 : 12_000);
                JSONObject request = RemoteProtocol.read(connection.input());
                FullAccessChannel.require(request, FullAccessChannel.REQUEST);
                String operation = FullAccessChannel.text(request, "op");
                if (FullAccessChannel.DASHBOARD.equals(operation) && "device_status".equals(scope)) {
                    if (!FullAccessChannel.text(request, "node").isEmpty()
                            || !FullAccessChannel.text(request, "cursor").isEmpty())
                        throw new IOException("Invalid Device Access dashboard request");
                    JSONObject previews = FullAccessDataSources.dashboard(context);
                    respond(connection, new JSONObject().put("status", "ok").put("pages", previews),
                            () -> current.getAsBoolean() && FullAccessDataSources.dashboardCurrent(context, previews));
                } else if ("notifications".equals(scope) && previewKeys != null
                        && NotificationPreviewInbox.REQUEST_KEY.equals(operation)) {
                    String event = FullAccessChannel.text(request, "node");
                    if (!event.matches("[0-9a-f]{32}") || !FullAccessChannel.text(request, "cursor").isEmpty())
                        throw new IOException("Invalid preview request");
                    var released = current.getAsBoolean() && previewKeys.current() ? previewKeys.key(event) : null;
                    if (released == null) respond(connection, new JSONObject().put("status", "unavailable"), current);
                    else try {
                        respond(connection, new JSONObject().put("status", "ok")
                                .put("key", Base64.getEncoder().encodeToString(released.key())),
                                () -> current.getAsBoolean() && previewKeys.current()
                                        && released.observedExpiry() > android.os.SystemClock.elapsedRealtime());
                    } finally { java.util.Arrays.fill(released.key(), (byte) 0); }
                } else if ("apps".equals(scope) && appBlocks != null
                        && ("launch_block_status".equals(operation) || "launch_block".equals(operation)
                        || "launch_unblock".equals(operation))) {
                    if (!current.getAsBoolean()) throw new IOException("Device Access was revoked");
                    String app = FullAccessChannel.text(request, "node");
                    if (!FullAccessChannel.text(request, "cursor").isEmpty())
                        throw new IOException("Invalid app action");
                    Boolean next = "launch_block_status".equals(operation) ? null
                            : Boolean.valueOf("launch_block".equals(operation));
                    String status = appBlocks.apply(app, next);
                    respond(connection, new JSONObject().put("status", status), current);
                } else if ("files".equals(scope) && "keepalive".equals(operation)) {
                    respond(connection, new JSONObject().put("status", "ready"), current);
                } else if (files != null) {
                    String node = FullAccessChannel.text(request, "node");
                    if ("list".equals(operation)) {
                        respond(connection, files.list(node, FullAccessChannel.text(request, "cursor")), current);
                    } else if (FullAccessChannel.transferOp(operation)) {
                        transfer(connection, files, node, operation, current);
                    } else {
                        throw new IOException("Invalid file operation");
                    }
                } else if (video && screen != null && "video".equals(operation) && screen.videoReady()) {
                    respond(connection, new JSONObject().put("status", "video"), current);
                    streamVideo(connection, screen);
                    return;
                } else if ("screen".equals(scope) && "frame".equals(operation)) {
                    if (screen == null) {
                        screen = FullAccessScreen.open(context, current, foreground, video);
                        ownSource.accept(screen);
                    }
                    JSONObject response = new JSONObject().put("status", screen.statusForViewer(screenRequestStates));
                    if (video && screen.videoReady()) response.put("status", "video_ready");
                    byte[] image = screen.takeLatest();
                    if (image != null && image.length > 0 && image.length <= MAX_JPEG)
                        response.put("image", Base64.getEncoder().encodeToString(image));
                    respond(connection, response, current);
                } else {
                    String node = FullAccessChannel.text(request, "node");
                    if (!FullAccessDataSources.supportsRead(scope, operation, node))
                        throw new IOException("Invalid Full Access view operation");
                    JSONObject page = FullAccessDataSources.page(context, scope, operation, node,
                            FullAccessChannel.text(request, "cursor"), pages);
                    if ("device_status".equals(scope) && "ok".equals(page.optString("status"))) {
                        respond(connection, page, () -> current.getAsBoolean()
                                && FullAccessDataSources.isScopeEnabled(context, scope)
                                && (!page.has("foregroundApp") || FullAccessDataSources.hasUsageAccess(context)));
                    } else {
                        respond(connection, page, current);
                    }
                }
            }
        } finally {
            if (screen != null) screen.close();
            if (files != null) files.close();
        }
    }

    private static void streamVideo(PeerTransport.Connection connection, FullAccessScreen.Session screen) throws Exception {
        DataOutputStream wire = new DataOutputStream(connection.output());
        while (true) {
            // nextVideoPacket checks the exact grant after waiting for a packet and returns only END on loss.
            FullAccessVideo.Packet packet = screen.nextVideoPacket();
            connection.setReadTimeoutMillis(FullAccessVideo.TIMEOUT_MS);
            FullAccessVideo.write(wire, packet);
            if (packet.kind() == FullAccessVideo.END) return;
        }
    }

    private static void transfer(PeerTransport.Connection connection, FullAccessFiles.Session files,
            String node, String operation, BooleanSupplier current) throws Exception {
        String mime;
        try { mime = files.mime(node, operation); }
        catch (IOException | RuntimeException unavailable) {
            respond(connection, new JSONObject().put("status", "unavailable"), current);
            return;
        }
        respond(connection, new JSONObject().put("status", "transfer").put("mime", mime), current);
        FullAccessChannel.ChunkOutput output = new FullAccessChannel.ChunkOutput(connection, current);
        files.transfer(node, operation, output);
        output.complete();
    }

    private static void respond(PeerTransport.Connection connection, JSONObject response,
            BooleanSupplier current) throws Exception {
        write(connection, response.put("type", FullAccessChannel.RESPONSE)
                .put("version", FullAccessChannel.VERSION), current);
    }

    private static void write(PeerTransport.Connection connection, JSONObject response,
            BooleanSupplier current) throws IOException {
        if (!current.getAsBoolean()) throw new IOException("Full Access view closed");
        connection.setReadTimeoutMillis(8_000);
        RemoteProtocol.write(connection.output(), response);
    }
}
