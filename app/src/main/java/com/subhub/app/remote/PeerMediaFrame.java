package com.subhub.app.remote;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.ProtocolException;
import java.util.Base64;
import org.json.JSONException;
import org.json.JSONObject;

/** A bounded binary payload follows its authenticated JSON metadata on the media connection. */
public final class PeerMediaFrame {
    private PeerMediaFrame() { }

    /** Bound the number of unacknowledged chunks independently of the size of the file. */
    public static boolean checkpoint(int chunks, long offset, long total) {
        return chunks % 4 == 0 || offset == total;
    }

    public static void write(PeerTransport.Connection connection, JSONObject header, byte[] bytes, boolean binary)
            throws IOException, JSONException {
        if (bytes.length == 0 || bytes.length > RemoteAssets.CHUNK_BYTES) throw new ProtocolException("Invalid media length");
        if (!binary) {
            RemoteProtocol.write(connection.output(), header.put("data", Base64.getEncoder().encodeToString(bytes)));
            return;
        }
        var output = connection.output();
        RemoteProtocol.writeMediaHeader(output, header.put("bytes", bytes.length));
        output.write(bytes);
        output.flush();
    }

    public static byte[] read(PeerTransport.Connection connection, JSONObject header, boolean binary)
            throws IOException, JSONException {
        return read(connection, header, binary, RemoteAssets.CHUNK_BYTES);
    }

    public static byte[] read(PeerTransport.Connection connection, JSONObject header, boolean binary, int maxBytes)
            throws IOException, JSONException {
        if (!binary) {
            String encoded = header.getString("data");
            if (encoded.length() > (maxBytes + 2) / 3 * 4) throw new ProtocolException("Invalid media length");
            byte[] bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length == 0 || bytes.length > maxBytes || !Base64.getEncoder().encodeToString(bytes).equals(encoded))
                throw new ProtocolException("Invalid media length or encoding");
            return bytes;
        }
        long count = RemoteProtocol.integer(header, "bytes");
        if (count < 1 || count > maxBytes || header.has("data")) throw new ProtocolException("Invalid media length");
        byte[] bytes = new byte[(int) count];
        new DataInputStream(connection.input()).readFully(bytes);
        return bytes;
    }
}
