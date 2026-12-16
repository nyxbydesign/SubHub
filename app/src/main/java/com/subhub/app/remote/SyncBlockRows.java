package com.subhub.app.remote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** Positional wire rows using a schema agreed by the caller's sync capability. */
public final class SyncBlockRows {
    private final String[] columns;
    private final long objectOverhead;

    public SyncBlockRows(String... columns) {
        if (columns.length == 0) throw new IllegalArgumentException("Empty sync block schema");
        this.columns = columns.clone();
        Set<String> seen = new HashSet<>();
        long overhead = 2L + columns.length - 1;
        for (String column : this.columns) {
            if (column == null || column.isEmpty() || !seen.add(column))
                throw new IllegalArgumentException("Invalid sync block schema");
            overhead += utf8Bytes(JSONObject.quote(column)) + 1L;
        }
        objectOverhead = overhead;
    }

    /** Returns null for an empty page or a row shape that needs the existing object format. */
    public JSONArray encode(JSONArray rows) {
        if (rows.length() == 0) return null;
        JSONArray packed = new JSONArray();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || row.length() != columns.length) return null;
            JSONArray values = new JSONArray();
            for (String column : columns) {
                if (!row.has(column)) return null;
                values.put(row.opt(column));
            }
            packed.put(values);
        }
        return packed;
    }

    /** Restores object rows before existing validation, digest calculation and persistence. */
    public JSONArray decode(JSONArray packed, int maxRows, int maxRowBytes, int maxPageBytes)
            throws IOException, JSONException {
        long pageBytes = 2;
        if (packed.length() > maxRows || pageBytes > maxPageBytes)
            throw new IOException("Expanded sync block page exceeds limit");
        JSONArray restored = new JSONArray();
        for (int i = 0; i < packed.length(); i++) {
            JSONArray values = packed.optJSONArray(i);
            if (values == null || values.length() != columns.length)
                throw new IOException("Invalid sync block row shape");

            if (i > 0) pageBytes++;
            long rowBytes = objectOverhead;
            for (int column = 0; column < columns.length; column++) {
                rowBytes += utf8Bytes(RemoteProtocol.canonical(values.get(column)));
                if (rowBytes > maxRowBytes || pageBytes + rowBytes > maxPageBytes)
                    throw new IOException("Expanded sync block row exceeds limit");
            }
            pageBytes += rowBytes;
            JSONObject row = new JSONObject();
            for (int column = 0; column < columns.length; column++) row.put(columns[column], values.get(column));
            restored.put(row);
        }
        return restored;
    }

    /** Chooses the smaller framed update and returns the bytes already encoded for the connection. */
    public static byte[] encodeSmallerInteractive(JSONObject full, JSONObject packed) throws IOException {
        ByteArrayOutputStream fullWire = new ByteArrayOutputStream();
        RemoteProtocol.write(fullWire, full);
        ByteArrayOutputStream packedWire = new ByteArrayOutputStream();
        RemoteProtocol.write(packedWire, packed);
        return (packedWire.size() < fullWire.size() ? packedWire : fullWire).toByteArray();
    }

    private static int utf8Bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }
}
