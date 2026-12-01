package com.subhub.app.fullaccess;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.File;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Local-only notification history with bounded notification text under the active scope. */
final class FullAccessNotificationHistory extends SQLiteOpenHelper {
    static final long RETENTION_MILLIS = 7 * 24 * 60 * 60_000L;
    private static final int MAX_ROWS = 5000;
    private static final String TABLE = "posted_notifications";
    private static final String FILE = "full-access-notifications.db";
    private static final String[] FIELDS = {"_id", "pkg", "category", "posted_at", "public_title", "public_text",
            "detail_title", "detail_text", "small_icon"};
    private static final Pattern PACKAGE = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)*");

    private final long textSince;
    private final Context context;
    private final boolean demo;

    FullAccessNotificationHistory(Context context) { this(context, false); }

    FullAccessNotificationHistory(Context context, boolean demo) {
        this(context, demo, 0);
    }

    FullAccessNotificationHistory(Context context, boolean demo, long textSince) {
        super(context, path(context, demo).getAbsolutePath(), null, 4);
        this.textSince = textSince;
        this.context = context;
        this.demo = demo;
        setWriteAheadLoggingEnabled(false);
    }

    private static File path(Context context, boolean demo) {
        return new File(context.getNoBackupFilesDir(), demo ? "demo-" + FILE : FILE);
    }

    static void clear(Context context) { clear(context, false); }

    static void clear(Context context, boolean demo) {
        File file = path(context, demo);
        if (file.exists()) SQLiteDatabase.deleteDatabase(file);
    }

    @Override public void onConfigure(SQLiteDatabase database) {
        try (Cursor setting = database.rawQuery("PRAGMA secure_delete = ON", null)) {
            setting.moveToFirst();
        }
    }

    @Override public void onCreate(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE " + TABLE + " ("
                + "_id INTEGER PRIMARY KEY AUTOINCREMENT, epoch INTEGER NOT NULL, "
                + "event_key TEXT NOT NULL, pkg TEXT NOT NULL, category TEXT NOT NULL, "
                + "posted_at INTEGER NOT NULL, public_title TEXT NOT NULL DEFAULT '', "
                + "public_text TEXT NOT NULL DEFAULT '', "
                + "detail_title TEXT NOT NULL DEFAULT '', detail_text TEXT NOT NULL DEFAULT '', "
                + "small_icon TEXT NOT NULL DEFAULT '', UNIQUE(epoch,event_key,posted_at))");
        database.execSQL("CREATE INDEX notification_history_time ON " + TABLE + "(posted_at)");
        createGroupIndex(database);
    }

    @Override public void onUpgrade(SQLiteDatabase database, int oldVersion, int newVersion) {
        if (oldVersion < 1 || oldVersion > 3 || newVersion != 4)
            throw new IllegalStateException("Unsupported notification-history schema");
        if (oldVersion == 1) {
            addTextColumn(database, "public_title");
            addTextColumn(database, "public_text");
        }
        if (oldVersion <= 2) {
            addTextColumn(database, "detail_title");
            addTextColumn(database, "detail_text");
            addTextColumn(database, "small_icon");
        } else {
            // Preserve only the text still approved at the v3 boundary. The unused column remains on older SQLite.
            SharedPreferences consent = demo ? DemoFullAccess.choices(context) : FullAccessDataSources.settings(context);
            long approvedSince = consent.getLong(FullAccessNotificationListener.TEXT_SINCE, 0);
            String token = approvedSince > 0 ? consent.getString("notifications_details_token", "") : "";
            database.execSQL("UPDATE " + TABLE + " SET detail_title='', detail_text='', details_token=''"
                    + " WHERE details_token<>? OR details_token='' OR posted_at<?", new Object[]{token, approvedSince});
        }
        createGroupIndex(database);
    }

    private static void createGroupIndex(SQLiteDatabase database) {
        database.execSQL("CREATE INDEX notification_history_group ON " + TABLE + "(epoch,pkg,posted_at,_id)");
    }

    private static void addTextColumn(SQLiteDatabase database, String column) {
        database.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN " + column + " TEXT NOT NULL DEFAULT ''");
    }

    String previewRevision() {
        return textSince == 0 ? "public" : "text:" + textSince;
    }

    void record(long epoch, String eventKey, String packageName, String category, long time, long now,
            FullAccessNotificationListener.Preview preview) {
        record(epoch, eventKey, packageName, category, time, now, preview, FullAccessNotificationListener.EMPTY, "");
    }

    void record(long epoch, String eventKey, String packageName, String category, long time, long now,
            FullAccessNotificationListener.Preview preview, FullAccessNotificationListener.Preview details, String icon) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            prune(db, now);
            ContentValues row = new ContentValues();
            row.put("epoch", epoch);
            row.put("event_key", eventKey);
            row.put("pkg", packageName);
            row.put("category", category);
            row.put("posted_at", time);
            row.put("public_title", preview.title());
            row.put("public_text", preview.text());
            boolean includeText = textSince > 0 && time >= textSince;
            if (includeText) {
                row.put("detail_title", details.title());
                row.put("detail_text", details.text());
            }
            row.put("small_icon", icon);
            if (db.insertWithOnConflict(TABLE, null, row, SQLiteDatabase.CONFLICT_IGNORE) == -1) {
                // Retained snapshots can enrich an empty field but cannot replace a captured row or its cursor.
                db.execSQL("UPDATE " + TABLE + " SET "
                        + "public_title=COALESCE(NULLIF(public_title,''),?), public_text=COALESCE(NULLIF(public_text,''),?), "
                        + "detail_title=COALESCE(NULLIF(detail_title,''),?), detail_text=COALESCE(NULLIF(detail_text,''),?), "
                        + "small_icon=COALESCE(NULLIF(small_icon,''),?) WHERE epoch=? AND event_key=? AND posted_at=?",
                        new Object[]{preview.title(), preview.text(), includeText ? details.title() : "",
                                includeText ? details.text() : "", icon, epoch, eventKey, time});
            }
            db.execSQL("DELETE FROM " + TABLE + " WHERE _id IN (SELECT _id FROM " + TABLE
                    + " ORDER BY _id DESC LIMIT -1 OFFSET " + MAX_ROWS + ")");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** Collapse rapid reposts in the shared history projection, not the underlying retained data. */
    private static String displayText(String alias, String field) {
        return "CASE WHEN s.text_since>0 AND " + alias + ".posted_at>=s.text_since AND ("
                + alias + ".detail_title<>'' OR " + alias + ".detail_text<>'') THEN "
                + alias + ".detail_" + field + " ELSE " + alias + ".public_" + field + " END";
    }

    static String visibleHistorySql() {
        String title = displayText("n", "title"), body = displayText("n", "text");
        return "WITH scope(epoch,since,text_since) AS (VALUES(CAST(? AS INTEGER),CAST(? AS INTEGER),CAST(? AS INTEGER))), "
                + "visible_history AS (SELECT n.* FROM " + TABLE + " n, scope s "
                + "WHERE n.epoch=s.epoch AND n.posted_at>=s.since AND ("
                + "((" + title + ")='' AND (" + body + ")='') OR NOT EXISTS (SELECT 1 FROM " + TABLE + " d "
                + "WHERE d.epoch=n.epoch AND d.pkg=n.pkg AND d.posted_at>=s.since "
                + "AND d.posted_at BETWEEN n.posted_at-12000 AND n.posted_at "
                + "AND (d.event_key=n.event_key OR d.posted_at>=n.posted_at-2000) "
                + "AND (d.posted_at<n.posted_at OR d._id<n._id) "
                + "AND (" + displayText("d", "title") + ")=(" + title + ") "
                + "AND (" + displayText("d", "text") + ")=(" + body + ")))) ";
    }

    private String[] historyArgs(long epoch, long since, String... other) {
        String[] result = new String[3 + other.length];
        result[0] = Long.toString(epoch);
        result[1] = Long.toString(since);
        result[2] = Long.toString(textSince);
        System.arraycopy(other, 0, result, 3, other.length);
        return result;
    }

    JSONObject page(Context context, long epoch, long beforeId, long since, long now, int limit) throws JSONException {
        SQLiteDatabase db = readDatabase(epoch, now);
        JSONArray rows = new JSONArray();
        long last = -1;
        String next = null;
        try (Cursor cursor = db.rawQuery(visibleHistorySql() + "SELECT " + String.join(",", FIELDS)
                + " FROM visible_history WHERE _id<CAST(? AS INTEGER) ORDER BY _id DESC LIMIT ?",
                historyArgs(epoch, since, Long.toString(beforeId), Integer.toString(limit + 1)))) {
            while (cursor.moveToNext()) {
                if (rows.length() == limit) {
                    next = Long.toString(last);
                    break;
                }
                last = cursor.getLong(0);
                rows.put(item(context, cursor));
            }
        }
        return result(rows, since, next);
    }

    JSONObject groups(Context context, long epoch, String pageCursor, long since, long now, int limit)
            throws JSONException {
        long before = Long.MAX_VALUE;
        String afterPackage = "";
        if (pageCursor != null && !pageCursor.isEmpty()) {
            int separator = pageCursor.indexOf(':');
            if (separator < 1) throw new IllegalArgumentException("Invalid notification group cursor");
            before = FullAccessDataSources.cursor(pageCursor.substring(0, separator), Long.MAX_VALUE, Long.MAX_VALUE);
            afterPackage = requirePackage(pageCursor.substring(separator + 1));
        }
        String beforeKey = Long.toString(before);
        SQLiteDatabase db = readDatabase(epoch, now);
        JSONArray rows = new JSONArray();
        String last = null;
        String next = null;
        // Count and paginate the exact same unique rows displayed inside each app group.
        String query = visibleHistorySql()
                + ", app_groups AS (SELECT pkg, COUNT(*) AS total, MAX(posted_at) AS latest "
                + "FROM visible_history GROUP BY pkg "
                + "HAVING latest<CAST(? AS INTEGER) OR (latest=CAST(? AS INTEGER) AND pkg>?) "
                + "ORDER BY latest DESC, pkg ASC LIMIT ?) "
                + "SELECT g.pkg, g.total, g.latest, n.category, n.public_title, n.public_text, "
                + "n.detail_title, n.detail_text "
                + "FROM app_groups g JOIN visible_history n ON n._id=(SELECT MAX(_id) FROM visible_history "
                + " WHERE pkg=g.pkg AND posted_at=g.latest) ORDER BY g.latest DESC, g.pkg ASC";
        try (Cursor cursor = db.rawQuery(query, historyArgs(epoch, since, beforeKey, beforeKey,
                afterPackage, Integer.toString(limit + 1)))) {
            while (cursor.moveToNext()) {
                if (rows.length() == limit) {
                    next = last;
                    break;
                }
                String packageName = cursor.getString(0);
                long time = cursor.getLong(2);
                JSONObject row = new JSONObject().put("id", packageName)
                        .put("title", FullAccessDataSources.appLabel(context, packageName))
                        .put("count", cursor.getInt(1)).put("time", time).put("detail", cursor.getString(3));
                String appIcon = FullAccessNotificationListener.appIcon(context, packageName);
                if (!appIcon.isEmpty()) row.put("appIcon", appIcon);
                addPreview(row, cursor, time);
                rows.put(row);
                last = time + ":" + packageName;
            }
        }
        return result(rows, since, next);
    }

    JSONObject group(Context context, long epoch, String packageName, String pageCursor, long since, long now,
            int limit) throws JSONException {
        requirePackage(packageName);
        long before = Long.MAX_VALUE;
        long beforeId = Long.MAX_VALUE;
        if (pageCursor != null && !pageCursor.isEmpty()) {
            int separator = pageCursor.indexOf(':');
            if (separator < 1 || separator == pageCursor.length() - 1)
                throw new IllegalArgumentException("Invalid notification cursor");
            before = FullAccessDataSources.cursor(pageCursor.substring(0, separator), Long.MAX_VALUE, Long.MAX_VALUE);
            beforeId = FullAccessDataSources.cursor(pageCursor.substring(separator + 1), Long.MAX_VALUE, Long.MAX_VALUE);
        }
        SQLiteDatabase db = readDatabase(epoch, now);
        JSONArray rows = new JSONArray();
        String beforeKey = Long.toString(before);
        String last = null;
        String next = null;
        try (Cursor cursor = db.rawQuery(visibleHistorySql() + "SELECT " + String.join(",", FIELDS)
                + " FROM visible_history WHERE pkg=? AND "
                + "(posted_at<CAST(? AS INTEGER) OR (posted_at=CAST(? AS INTEGER) AND _id<CAST(? AS INTEGER))) "
                + "ORDER BY posted_at DESC, _id DESC LIMIT ?",
                historyArgs(epoch, since, packageName, beforeKey, beforeKey, Long.toString(beforeId),
                        Integer.toString(limit + 1)))) {
            while (cursor.moveToNext()) {
                if (rows.length() == limit) {
                    next = last;
                    break;
                }
                rows.put(item(context, cursor));
                last = cursor.getLong(3) + ":" + cursor.getLong(0);
            }
        }
        return result(rows, since, next);
    }

    private SQLiteDatabase readDatabase(long epoch, long now) {
        SQLiteDatabase db = getWritableDatabase();
        prune(db, now);
        db.delete(TABLE, "epoch<>?", new String[]{Long.toString(epoch)});
        return db;
    }

    private JSONObject item(Context context, Cursor cursor) throws JSONException {
        JSONObject row = new JSONObject().put("id", Long.toString(cursor.getLong(0)))
                .put("title", FullAccessDataSources.appLabel(context, cursor.getString(1)))
                .put("detail", cursor.getString(2)).put("time", cursor.getLong(3));
        addPreview(row, cursor, cursor.getLong(3));
        String icon = cursor.getString(8);
        if (!icon.isEmpty()) row.put("notificationIcon", icon);
        return row;
    }

    private void addPreview(JSONObject row, Cursor cursor, long time) throws JSONException {
        boolean details = textSince > 0 && time >= textSince
                && (!cursor.getString(6).isEmpty() || !cursor.getString(7).isEmpty());
        String title = cursor.getString(details ? 6 : 4);
        String text = cursor.getString(details ? 7 : 5);
        if (!title.isEmpty()) row.put("notificationTitle", title);
        if (!text.isEmpty()) row.put("notificationText", text);
    }

    private static JSONObject result(JSONArray rows, long since, String next) throws JSONException {
        JSONObject result = FullAccessDataSources.response("ok", rows).put("since", since);
        if (next != null) result.put("nextCursor", next);
        return result;
    }

    private static String requirePackage(String packageName) {
        if (packageName == null || packageName.length() > 255 || !PACKAGE.matcher(packageName).matches())
            throw new IllegalArgumentException("Invalid notification package");
        return packageName;
    }

    private static void prune(SQLiteDatabase database, long now) {
        database.delete(TABLE, "posted_at<? OR posted_at>?",
                new String[]{Long.toString(now - RETENTION_MILLIS), Long.toString(now)});
    }
}
