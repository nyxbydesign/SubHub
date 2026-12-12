package com.subhub.app.tasks;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.*;
import com.subhub.app.remote.RemoteProtocol;
import org.json.*;
import java.util.*;

/** A projection, its outgoing journal and its receive cursor commit in one SQLite transaction. */
public final class TaskStore extends SQLiteOpenHelper {
    public static final int PAGE_SIZE = 24;
    private static final Object LOCK = new Object();
    private final Object lock;
    private final InternalTaskDatabase internalDatabase;
    private final java.util.concurrent.CopyOnWriteArrayList<Runnable> observers =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.concurrent.atomic.AtomicBoolean notification = new java.util.concurrent.atomic.AtomicBoolean();
    public TaskStore(Context context) { super(context, "subhub_tasks.db", null, 1); lock = LOCK; internalDatabase = null; }

    TaskStore(Context physical, com.subhub.app.internal.InternalStorageScope internal,
            android.content.SharedPreferences evidence, Runnable initialAdmission) throws java.io.IOException {
        super(physical, null, null, 1);
        lock = new Object();
        internalDatabase = InternalTaskDatabase.open(internal, evidence, initialAdmission, this::onCreate);
    }
    @Override public SQLiteDatabase getWritableDatabase() {
        return internalDatabase == null ? super.getWritableDatabase() : internalDatabase.database();
    }
    @Override public SQLiteDatabase getReadableDatabase() {
        return internalDatabase == null ? super.getReadableDatabase() : internalDatabase.database();
    }
    @Override public synchronized void close() {
        if (internalDatabase == null) super.close(); else internalDatabase.close();
    }

    interface Observation extends AutoCloseable { @Override void close(); }

    Observation observe(Runnable observer) {
        observers.add(Objects.requireNonNull(observer));
        return () -> observers.remove(observer);
    }

    /** Coalesce committed ledger, peer status and attachment changes into one UI invalidation. */
    void changed() {
        if (observers.isEmpty() || !notification.compareAndSet(false, true)) return;
        main.post(() -> {
            notification.set(false);
            for (Runnable observer : observers) observer.run();
        });
    }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE projections(scope TEXT PRIMARY KEY,body TEXT NOT NULL)");
        db.execSQL("CREATE TABLE journal(scope TEXT NOT NULL,seq INTEGER NOT NULL,body TEXT NOT NULL,PRIMARY KEY(scope,seq))");
        db.execSQL("CREATE TABLE receipts(scope TEXT NOT NULL,seq INTEGER NOT NULL,body TEXT NOT NULL,PRIMARY KEY(scope,seq))");
        db.execSQL("CREATE TABLE cursors(scope TEXT PRIMARY KEY,received INTEGER NOT NULL DEFAULT 0,acked INTEGER NOT NULL DEFAULT 0,offered INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE effects(scope TEXT NOT NULL,id TEXT NOT NULL,kind TEXT NOT NULL,body TEXT NOT NULL,done INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(scope,id,kind))");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Unsupported Tasks database version");
    }

    void removeLocalDomScopes(Set<String> scopes) {
        if (internalDatabase != null) throw new IllegalStateException("Physical Tasks store required");
        synchronized (lock) {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                for (String scope : scopes) {
                    if (!scope.matches("[0-9a-f]{64}_[A-Za-z0-9_-]{1,128}"))
                        throw new SecurityException("Invalid retired Tasks scope");
                    for (String table : new String[]{"projections", "journal", "receipts", "cursors", "effects"})
                        db.delete(table, "scope=?", new String[]{scope});
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
        changed();
    }
    public TaskEngine load(String scope) throws JSONException {
        synchronized (lock) { return load(getReadableDatabase(), scope); }
    }
    private TaskEngine load(SQLiteDatabase db, String scope) throws JSONException {
        try (Cursor c = db.rawQuery("SELECT body FROM projections WHERE scope=?", new String[]{scope})) {
            if (c.moveToFirst()) return TaskEngine.parse(new JSONObject(c.getString(0)));
        }
        if (internalDatabase != null) requireUnusedInternalScope(db, scope);
        return new TaskEngine();
    }
    private static void requireUnusedInternalScope(SQLiteDatabase db, String scope) {
        // A missing owned projection is only an empty initial state when no durable history
        // or cursor progress exists. Never rebuild it from a later CREATE and lose prior tasks.
        try (Cursor rows = db.rawQuery("SELECT 1 FROM journal WHERE scope=? "
                + "UNION ALL SELECT 1 FROM receipts WHERE scope=? "
                + "UNION ALL SELECT 1 FROM effects WHERE scope=? "
                + "UNION ALL SELECT 1 FROM cursors WHERE scope=? AND (received<>0 OR acked<>0 OR offered<>0) LIMIT 1",
                new String[]{scope, scope, scope, scope})) {
            if (rows.moveToFirst()) throw new SQLiteDatabaseCorruptException("Internal Tasks projection is missing");
        }
    }
    public boolean append(String scope, TaskAction action, boolean actorDom, boolean notifyDom) throws JSONException {
        return append(scope, action, actorDom, notifyDom, 0, true);
    }

    boolean append(String scope, TaskAction action, boolean actorDom, boolean notifyDom,
            long resumeAfter, boolean lateSubmissionsSupported) throws JSONException {
        return append(scope, action, actorDom, notifyDom, false, resumeAfter, lateSubmissionsSupported);
    }

    boolean appendInternal(String scope, TaskAction action, boolean actorDom) throws JSONException {
        return appendInternal(scope, action, actorDom, 0);
    }

    boolean appendInternal(String scope, TaskAction action, boolean actorDom, long resumeAfter) throws JSONException {
        if (internalDatabase == null || !InternalTaskBackend.DATA_SCOPE.equals(scope))
            throw new SecurityException("Internal Task store required");
        return append(scope, action, actorDom, !actorDom, !actorDom, resumeAfter, true);
    }

    private boolean append(String scope, TaskAction action, boolean actorDom, boolean notifyDom,
            boolean automaticApproval, long resumeAfter, boolean lateSubmissionsSupported) throws JSONException {
        synchronized (lock) {
            SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
            boolean committed = false;
            try {
                TaskEngine engine = load(db, scope);
                if ((action.kind == TaskAction.Kind.EDIT || action.kind == TaskAction.Kind.REVISE)
                        && engine.action(action.id) == null)
                    engine.requireEditable(action, System.currentTimeMillis());
                if (!actorDom) engine.requireCompletionPolicy(action, resumeAfter, lateSubmissionsSupported);
                if (!engine.apply(action, actorDom)) { db.setTransactionSuccessful(); return false; }
                appendJournal(db, scope, engine, action);
                if (automaticApproval) autoApprove(db, scope, engine, action);
                save(db, scope, engine); effects(db, scope, action, engine, notifyDom);
                db.setTransactionSuccessful(); committed = true; return true;
            } finally {
                db.endTransaction();
                if (committed) changed();
            }
        }
    }
    boolean recordPointsForgiveness(String scope, String occurrenceId, String requestId,
            boolean apply, boolean domReceipt) throws JSONException {
        synchronized (lock) {
            SQLiteDatabase db = getWritableDatabase();
            TaskEngine engine = load(db, scope);
            boolean existing = apply ? engine.pointsForgivenessApplied(occurrenceId, requestId)
                    : engine.pointsForgivenessPrepared(occurrenceId, requestId);
            if (existing) return true;
            if (!engine.recordPointsForgiveness(occurrenceId, requestId, System.currentTimeMillis(), apply, domReceipt))
                return false;
            save(db, scope, engine);
            if (apply) changed();
            return true;
        }
    }

    /** Strict sequence and retry-content checks apply before acknowledging a peer page. */
    public long receive(String scope, JSONArray rows, boolean actorDom, boolean notifyDom) throws JSONException {
        return receive(scope, rows, actorDom, notifyDom, false);
    }

    long receive(String scope, JSONArray rows, boolean actorDom, boolean notifyDom, boolean edits) throws JSONException {
        return receive(scope, rows, actorDom, notifyDom, edits, false);
    }

    long receive(String scope, JSONArray rows, boolean actorDom, boolean notifyDom, boolean edits,
            boolean refusalCosts) throws JSONException {
        return receive(scope, rows, actorDom, notifyDom, edits, refusalCosts, false);
    }

    long receive(String scope, JSONArray rows, boolean actorDom, boolean notifyDom, boolean edits,
            boolean refusalCosts, boolean revisions) throws JSONException {
        return receive(scope, rows, actorDom, notifyDom, edits, refusalCosts, revisions, false);
    }

    long receive(String scope, JSONArray rows, boolean actorDom, boolean notifyDom, boolean edits,
            boolean refusalCosts, boolean revisions, boolean pointsRewards) throws JSONException {
        return receive(scope, rows, actorDom, notifyDom, edits, refusalCosts, revisions, pointsRewards, false);
    }

    long receive(String scope, JSONArray rows, boolean actorDom, boolean notifyDom, boolean edits,
            boolean refusalCosts, boolean revisions, boolean pointsRewards, boolean noDeadline) throws JSONException {
        return receive(scope, rows, actorDom, notifyDom, edits, refusalCosts, revisions, pointsRewards, noDeadline, false);
    }

    long receive(String scope, JSONArray rows, boolean actorDom, boolean notifyDom, boolean edits,
            boolean refusalCosts, boolean revisions, boolean pointsRewards, boolean noDeadline, boolean lateSubmissions)
            throws JSONException {
        if (rows.length() > PAGE_SIZE) throw new JSONException("Too many task actions");
        synchronized (lock) {
            SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
            boolean committed = false;
            try {
                long through = cursor(db, scope, "received");
                long previous = through;
                TaskEngine engine = load(db, scope);
                if (!refusalCosts && engine.hasPricedRefusals())
                    throw new SecurityException("Task refusal points were not negotiated");
                if (!revisions && engine.hasRevisions())
                    throw new SecurityException("Task schedule revisions were not negotiated");
                if (!pointsRewards && engine.hasPublishedPositiveRewards())
                    throw new SecurityException("Task reward terms were not negotiated");
                if (!noDeadline && engine.hasTermsWithoutDeadline())
                    throw new SecurityException("Tasks without a deadline were not negotiated");
                if (!lateSubmissions && engine.hasTermsAllowingLateSubmission())
                    throw new SecurityException("Late task submissions were not negotiated");
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    long seq = RemoteProtocol.integer(row, "seq");
                    JSONObject body = row.getJSONObject("action");
                    JSONObject definition = body.optJSONObject("definition");
                    if (!lateSubmissions && definition != null && definition.has("allowLateSubmission"))
                        throw new SecurityException("Late task submissions were not negotiated");
                    String canonical = RemoteProtocol.canonical(body);
                    if (seq > 0 && seq <= through) {
                        try (Cursor c = db.rawQuery("SELECT body FROM receipts WHERE scope=? AND seq=?", new String[]{scope, Long.toString(seq)})) {
                            if (!c.moveToFirst() || !canonical.equals(c.getString(0))) throw new SecurityException("Conflicting task replay");
                        }
                        continue;
                    }
                    if (seq != through + 1) throw new SecurityException("Task sequence gap or unrequested replay");
                    TaskAction action = TaskAction.parse(body);
                    if (action.editWire() && !edits) throw new SecurityException("Task edits were not negotiated");
                    if (action.kind == TaskAction.Kind.REVISE && !revisions)
                        throw new SecurityException("Task schedule revisions were not negotiated");
                    if (action.definition != null && (action.definition.autoApprove
                            || action.definition.pointsReward > 0
                                && !(actorDom && revisions && pointsRewards && engine.publishesReward(action))))
                        throw new SecurityException("Unexpected task author policy");
                    if (!refusalCosts && action.definition != null && action.definition.pointsRefusalCost > 0)
                        throw new SecurityException("Task refusal points were not negotiated");
                    if (!noDeadline && action.definition != null && !action.definition.hasDeadline())
                        throw new SecurityException("Tasks without a deadline were not negotiated");
                    if (engine.applyJournalAction(action, actorDom)) {
                        if (!actorDom && notifyDom) autoApprove(db, scope, engine, action);
                        effects(db, scope, action, engine, notifyDom);
                    }
                    db.execSQL("INSERT INTO receipts(scope,seq,body) VALUES(?,?,?)", new Object[]{scope, seq, canonical});
                    through = seq;
                }
                save(db, scope, engine); ensureCursor(db, scope);
                db.execSQL("UPDATE cursors SET received=? WHERE scope=?", new Object[]{through, scope});
                db.setTransactionSuccessful(); committed = through != previous; return through;
            } finally {
                db.endTransaction();
                if (committed) changed();
            }
        }
    }
    private static void save(SQLiteDatabase db, String scope, TaskEngine engine) throws JSONException {
        ContentValues row = new ContentValues(); row.put("scope", scope); row.put("body", engine.json().toString());
        db.replaceOrThrow("projections", null, row);
    }

    private static void appendJournal(SQLiteDatabase db, String scope, TaskEngine engine, TaskAction action)
            throws JSONException {
        ContentValues row = new ContentValues();
        row.put("scope", scope);
        row.put("seq", Math.addExact(outgoingThrough(db, scope), 1));
        row.put("body", action.wireJson(engine.publishesReward(action)).toString());
        db.insertOrThrow("journal", null, row);
    }

    /** Persist the author’s normal approval and its outbox entry with the submission. */
    private static void autoApprove(SQLiteDatabase db, String scope, TaskEngine engine, TaskAction submission)
            throws JSONException {
        if (submission.kind != TaskAction.Kind.SUBMIT || !engine.canAppendAction()) return;
        long now = System.currentTimeMillis();
        TaskEngine.Occurrence occurrence = engine.occurrence(submission.taskId, submission.date, now);
        if (occurrence.submission == null || !occurrence.submission.id.equals(submission.id)
                || !engine.canAutoApprove(occurrence)) return;
        TaskAction approval = new TaskAction(UUID.randomUUID().toString(), occurrence.task.id, TaskAction.Kind.ACCEPT,
                occurrence.date, now, "", submission.id, List.of(), null);
        engine.apply(approval, true);
        appendJournal(db, scope, engine, approval);
        effects(db, scope, approval, engine, false);
    }

    private static void effects(SQLiteDatabase db, String scope, TaskAction action, TaskEngine engine, boolean notifyDom) throws JSONException {
        if (action.kind == TaskAction.Kind.EDIT || action.kind == TaskAction.Kind.REVISE) return;
        if (action.cancellation()) {
            List<String> retired = new ArrayList<>();
            try (Cursor rows = db.rawQuery("SELECT id,body FROM effects WHERE scope=? AND done=0", new String[]{scope})) {
                while (rows.moveToNext()) {
                    TaskAction pending = TaskAction.parse(new JSONObject(rows.getString(1)));
                    if (engine.cancelled(pending.taskId, pending.date)) retired.add(rows.getString(0));
                }
            }
            for (String id : retired) db.execSQL("UPDATE effects SET done=1 WHERE scope=? AND id=?", new Object[]{scope, id});
        }
        if (notifyDom && (action.kind == TaskAction.Kind.SUBMIT || action.kind == TaskAction.Kind.OUTSIDE)) {
            TaskEngine.Occurrence current = engine.occurrence(action.taskId, action.date, action.at);
            if (current.status == TaskEngine.Status.PENDING && current.submission != null && current.submission.id.equals(action.id))
                effect(db, scope, action.id, "notification", action.json());
        }
        if (!notifyDom && (action.kind == TaskAction.Kind.CREATE || action.cancellation()
                || action.kind == TaskAction.Kind.ACCEPT || action.kind == TaskAction.Kind.DENY
                || action.kind == TaskAction.Kind.TIMEOUT && engine.occurrence(action.taskId, action.date, action.at).status == TaskEngine.Status.TIMED_OUT))
            effect(db, scope, action.id, "sub_notification", action.json());
        if (action.date != null) {
            TaskEngine.Occurrence occurrence = engine.occurrence(action.taskId, action.date, action.at);
            if (engine.needsFailureAssessment(occurrence)) {
                TaskAction source = occurrence.lateSubmission() ? occurrence.submission : action;
                effect(db, scope, occurrence.id, "failure", source.json());
            }
        }
    }
    private static void effect(SQLiteDatabase db, String scope, String id, String kind, JSONObject body) {
        ContentValues row = new ContentValues(); row.put("scope", scope); row.put("id", id);
        row.put("kind", kind); row.put("body", body.toString());
        db.insertWithOnConflict("effects", null, row, SQLiteDatabase.CONFLICT_IGNORE);
    }
    /** A started occurrence has one durable local effect, independent of refreshes and repeated sweeps. */
    public void started(String scope, TaskEngine.Occurrence row, long now) throws JSONException {
        synchronized (lock) {
            if (row.status != TaskEngine.Status.ACTIVE || row.task.isExpired(row.date, now)) return;
            TaskAction marker = new TaskAction("start_" + UUID.nameUUIDFromBytes(row.id.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    row.task.id, TaskAction.Kind.TIMEOUT, row.date, now, "", "", Collections.emptyList(), null);
            effect(getWritableDatabase(), scope, row.id, "sub_started", marker.json());
        }
    }
    public JSONArray outgoing(String scope, long remoteThrough) throws JSONException {
        return outgoing(scope, remoteThrough, false);
    }

    JSONArray outgoing(String scope, long remoteThrough, boolean refusalCosts) throws JSONException {
        return outgoing(scope, remoteThrough, refusalCosts, true);
    }

    long outgoingThrough(String scope) {
        synchronized (lock) { return outgoingThrough(getReadableDatabase(), scope); }
    }

    private static long outgoingThrough(SQLiteDatabase db, String scope) {
        try (Cursor row = db.rawQuery("SELECT MAX(seq) FROM journal WHERE scope=?", new String[]{scope})) {
            return row.moveToFirst() && !row.isNull(0) ? row.getLong(0) : 0;
        }
    }

    JSONArray outgoing(String scope, long remoteThrough, boolean refusalCosts, boolean offerPage) throws JSONException {
        return outgoing(scope, remoteThrough, refusalCosts, offerPage, false);
    }

    JSONArray outgoing(String scope, long remoteThrough, boolean refusalCosts, boolean offerPage, boolean revisions)
            throws JSONException {
        return outgoing(scope, remoteThrough, refusalCosts, offerPage, revisions, false);
    }

    JSONArray outgoing(String scope, long remoteThrough, boolean refusalCosts, boolean offerPage, boolean revisions,
            boolean pointsRewards) throws JSONException {
        return outgoing(scope, remoteThrough, refusalCosts, offerPage, revisions, pointsRewards, false);
    }

    JSONArray outgoing(String scope, long remoteThrough, boolean refusalCosts, boolean offerPage, boolean revisions,
            boolean pointsRewards, boolean noDeadline) throws JSONException {
        return outgoing(scope, remoteThrough, refusalCosts, offerPage, revisions, pointsRewards, noDeadline, false);
    }

    JSONArray outgoing(String scope, long remoteThrough, boolean refusalCosts, boolean offerPage, boolean revisions,
            boolean pointsRewards, boolean noDeadline, boolean lateSubmissions) throws JSONException {
        synchronized (lock) {
            SQLiteDatabase db = getWritableDatabase();
            if (!lateSubmissions && load(db, scope).hasTermsAllowingLateSubmission())
                throw new SecurityException("Late task submissions were not negotiated");
            long acknowledged = cursor(db, scope, "acked");
            if (remoteThrough < acknowledged || remoteThrough > cursor(db, scope, "offered")
                    || remoteThrough > outgoingThrough(db, scope))
                throw new SecurityException("Invalid task receipt");
            JSONArray rows = new JSONArray(); long offered = remoteThrough;
            int bytes = 0;
            if (offerPage) {
                try (Cursor c = db.rawQuery("SELECT seq,body FROM journal WHERE scope=? AND seq>? ORDER BY seq LIMIT " + PAGE_SIZE,
                        new String[]{scope, Long.toString(remoteThrough)})) {
                    while (c.moveToNext()) {
                        long seq = c.getLong(0);
                        JSONObject action = new JSONObject(c.getString(1));
                        JSONObject definition = action.optJSONObject("definition");
                        if (!revisions && TaskAction.Kind.REVISE.name().equals(action.optString("kind")))
                            throw new SecurityException("Task schedule revisions were not negotiated");
                        if ((!revisions || !pointsRewards) && definition != null && definition.has("pointsReward"))
                            throw new SecurityException("Task reward terms were not negotiated");
                        if (!refusalCosts && definition != null && definition.has("pointsRefusalCost"))
                            throw new SecurityException("Task refusal points were not negotiated");
                        if (!noDeadline && definition != null
                                && RemoteProtocol.integer(definition, "duration") == TaskDefinition.NO_DURATION_MILLIS)
                            throw new SecurityException("Tasks without a deadline were not negotiated");
                        if (!lateSubmissions && definition != null && definition.has("allowLateSubmission"))
                            throw new SecurityException("Late task submissions were not negotiated");
                        JSONObject row = new JSONObject().put("seq", seq).put("action", action);
                        int size = RemoteProtocol.recordBytes(row);
                        if (rows.length() > 0 && bytes + size > RemoteProtocol.UPDATE_PAGE_BYTES) break;
                        if (size >= RemoteProtocol.MAX_FRAME_BYTES - RemoteProtocol.UPDATE_PAGE_BYTES)
                            throw new JSONException("Stored task action exceeds the frame limit");
                        rows.put(row);
                        offered = seq;
                        bytes += size;
                    }
                }
            }
            if (remoteThrough != acknowledged || offered > remoteThrough) {
                ensureCursor(db, scope);
                db.execSQL("UPDATE cursors SET acked=?,offered=MAX(offered,?) WHERE scope=?",
                        new Object[]{remoteThrough, offered, scope});
            }
            return rows;
        }
    }
    boolean hasOutgoingAfter(String scope, long through) {
        synchronized (lock) {
            try (Cursor row = getReadableDatabase().rawQuery("SELECT 1 FROM journal WHERE scope=? AND seq>? LIMIT 1",
                    new String[]{scope, Long.toString(through)})) {
                return row.moveToFirst();
            }
        }
    }

    long pendingPeerActions(String scope) {
        synchronized (lock) {
            try (Cursor row = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM journal WHERE scope=?"
                    + " AND seq>COALESCE((SELECT acked FROM cursors WHERE scope=?),0)", new String[]{scope, scope})) {
                return row.moveToFirst() ? row.getLong(0) : 0;
            }
        }
    }
    public long received(String scope) { synchronized (lock) { return cursor(getReadableDatabase(), scope, "received"); } }
    private static long cursor(SQLiteDatabase db, String scope, String field) {
        try (Cursor c = db.rawQuery("SELECT " + field + " FROM cursors WHERE scope=?", new String[]{scope})) {
            return c.moveToFirst() ? c.getLong(0) : 0;
        }
    }
    private static void ensureCursor(SQLiteDatabase db, String scope) {
        db.execSQL("INSERT OR IGNORE INTO cursors(scope) VALUES(?)", new Object[]{scope});
    }
    public static final class Effect {
        public final String id, kind;
        public final TaskAction action;
        Effect(String id, String kind, TaskAction action) { this.id = id; this.kind = kind; this.action = action; }
    }
    public List<Effect> pending(String scope) throws JSONException { return pending(scope, false); }
    public List<Effect> pendingNotices(String scope) throws JSONException { return pending(scope, true); }
    /** Internal-only bounded pagination. The callback is borrowed from the current admitted command,
     * never stored. A rowid is only a cursor, never an authority or effect-completion receipt. */
    List<InternalTaskEffectDrain.Pending<Effect>> pendingEffects(String scope, boolean failures,
            long afterRowId, int limit, Runnable currentAdmission) throws JSONException {
        if(internalDatabase==null||!"internal_sub".equals(scope))throw new SecurityException("Not the internal task scope");
        if(afterRowId<0||limit<=0||limit>InternalTaskEffectDrain.MAX_PER_PASS)
            throw new IllegalArgumentException("Invalid internal effect page");
        Objects.requireNonNull(currentAdmission).run();
        List<InternalTaskEffectDrain.Pending<Effect>> result=new ArrayList<>();
        effectPage(scope,failures,afterRowId,false,limit,result);
        currentAdmission.run(); // No authorization callback is invoked while holding SQL/store locks.
        if(result.size()<limit&&afterRowId>0) {
            effectPage(scope,failures,afterRowId,true,limit-result.size(),result);
            currentAdmission.run();
        }
        return Collections.unmodifiableList(result);
    }
    private void effectPage(String scope,boolean failures,long after,boolean wrap,int limit,
            List<InternalTaskEffectDrain.Pending<Effect>> result) throws JSONException {
        synchronized(lock) {
            // Never fall back to scanning completed history if an owned index is unavailable.
            String sql="SELECT rowid,id,kind,body FROM effects INDEXED BY "
                    +(failures?InternalTaskDatabase.FAILURE_INDEX:InternalTaskDatabase.NOTICE_INDEX)
                    +" WHERE scope=? AND done=0 AND kind "
                    +(failures?"=":"<>")+" 'failure' AND rowid "+(wrap?"<=":">")+" ? ORDER BY rowid LIMIT ?";
            try(Cursor rows=getReadableDatabase().rawQuery(sql,new String[]{scope,Long.toString(after),Integer.toString(limit)})) {
                while(rows.moveToNext())result.add(new InternalTaskEffectDrain.Pending<>(rows.getLong(0),
                        new Effect(rows.getString(1),rows.getString(2),TaskAction.parse(new JSONObject(rows.getString(3))))));
            }
        }
    }
    private List<Effect> pending(String scope, boolean notices) throws JSONException {
        synchronized (lock) {
            List<Effect> result = new ArrayList<>();
            try (Cursor c = getReadableDatabase().rawQuery("SELECT id,kind,body FROM effects WHERE scope=? AND done=0 AND kind " + (notices ? "LIKE" : "NOT LIKE") + " 'sub_%' ORDER BY rowid", new String[]{scope})) {
                while (c.moveToNext()) result.add(new Effect(c.getString(0), c.getString(1), TaskAction.parse(new JSONObject(c.getString(2)))));
            }
            return result;
        }
    }
    public void done(String scope, Effect effect) {
        synchronized (lock) {
            getWritableDatabase().execSQL("UPDATE effects SET done=1 WHERE scope=? AND id=? AND kind=?",
                    new Object[]{scope, effect.id, effect.kind});
        }
    }
}
