package com.subhub.app.appmode;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.subhub.app.commitment.CommitmentManager;
import com.subhub.app.commitment.PermanentServiceClock;
import com.subhub.app.configuration.FeatureEditorSession;
import com.subhub.app.penance.HardcoreAutoPayManager;
import com.subhub.app.penance.PaidPauseManager;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemoteProtocol.Role;
import com.subhub.app.remote.RemoteSessionClock;
import com.subhub.app.remote.RemoteSessionNative;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.remote.RemoteStore.Peer;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.StatsRepository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Session pauses suspend effects for an existing permanent session without changing its lifetime. */
public final class SessionPauses {
    public static final String REFRESH_KEY = "session_pause_revision";
    static final String EXPIRY_ACTION = "com.subhub.app.action.SESSION_PAUSE_EXPIRY";
    private static final String DATABASE = "session_pauses.db";
    private static final String TABLE = "session_pauses";
    private static final long MAX_DURATION = 24 * 60 * 60_000L;
    private static final long RECOVERY_RETRY_MILLIS = 15_000L;
    private static volatile SessionPauses physical;
    private final Context context;
    private final Database database;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable expiry = this::refresh;
    private volatile List<Grant> active = List.of();
    private final Recovery recovery = new Recovery();
    private final AtomicBoolean recoveryScheduled = new AtomicBoolean();
    private final Runnable retryRecovery = () -> new Thread(() -> {
        recoveryScheduled.set(false);
        restoreFromDisk();
    }, "subhub-session-pause-recovery").start();

    /** A never-used store admits payment. A failed read can never prove that a pause has ended. */
    static final class Recovery {
        private enum State { UNUSED, UNCERTAIN, LOADED }
        private volatile State state = State.UNUSED;

        void load(Runnable reader) {
            if (state == State.LOADED) return;
            state = State.UNCERTAIN;
            reader.run();
            confirmed();
        }

        void expect() { if (state == State.UNUSED) state = State.UNCERTAIN; }

        void confirmed() { state = State.LOADED; }

        boolean uncertain() { return state == State.UNCERTAIN; }

        boolean blocksPayment(boolean storePresent, boolean paused) {
            State observed = state;
            return paused || observed == State.UNCERTAIN || observed == State.UNUSED && storePresent;
        }
    }

    private record Scope(String peer, String generation) {
        Scope(Peer peer) { this(peer.identity, peer.generation); }
    }

    private record Grant(Scope scope, String id, String session, long deadline) { }

    private SessionPauses(Context context) {
        this.context = context.getApplicationContext();
        database = new Database(this.context);
    }

    private static synchronized SessionPauses get(Context context) {
        if (physical == null) physical = new SessionPauses(context);
        return physical;
    }

    public static String target(Context context, Peer peer) {
        if (!localSub(context, peer)) return "";
        RemoteStore authority = RemoteFeature.get(context).store;
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authority) {
                if (!active(authority, peer)) return "";
                synchronized (RuntimeSessionIdentity.LOCK) {
                    return currentPermanentSessionLocked(context, peer);
                }
            }
        }
    }

    /** The raw session stays active during either pause. The statistics ID identifies its exact start. */
    public static String currentPermanentSessionLocked(Context context) {
        return currentPermanentSessionLocked(context, null);
    }

    private static String currentPermanentSessionLocked(Context context, Peer peer) {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK)) throw new IllegalStateException("Runtime transaction required");
        if (FeatureEditorSession.internal(context) || CommitmentManager.hasRetiringTimedSession(context)) return "";
        SharedPreferences main = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        if (!main.getBoolean(AppModeManager.KEY_ARMED, false)) return "";
        String statistics = currentStatistics(context);
        if (!SessionExpiryAlarms.validIdentity(statistics)) return "";
        if (!main.getString(StatsRepository.NATIVE_OWNER_KEY, "").isEmpty())
            return RemoteSessionNative.ownsPermanentSession(context, statistics, peer) ? statistics : "";
        String owner = main.getString(AppModeManager.KEY_MANAGED_DEVICE_SESSION, "");
        return PermanentServiceClock.matchesActiveManagedOrigin(context, owner, statistics) ? statistics : "";
    }

    /** The telemetry exchange already resolved the active authenticated peer. */
    public static String observeTarget(Context context, Peer peer) {
        if (!localSub(context, peer)) return "";
        synchronized (RuntimeSessionIdentity.LOCK) {
            return currentPermanentSessionLocked(context, peer);
        }
    }

    /** Points and direct Dom commands use identical durable grants. */
    public static boolean applyRemote(Context context, Peer peer, String requestId, String target, int minutes) {
        return apply(context, peer, requestId, target, minutes);
    }

    public static boolean appliedRemote(Context context, Peer peer, String requestId, String target, int minutes) {
        if (!validRequest(context, peer, requestId, target, minutes)
                || !context.getDatabasePath(DATABASE).exists()) return false;
        RemoteStore authority = RemoteFeature.get(context).store;
        synchronized (authority) {
            if (!active(authority, peer)) return false;
            SQLiteDatabase db = get(context).database.getReadableDatabase();
            try (Cursor row = receipt(db, new Scope(peer), requestId)) {
                if (!row.moveToFirst()) return false;
                checkReceipt(row, target, minutes * 60_000L);
                return true;
            }
        }
    }

    public static boolean apply(Context context, Peer peer, String requestId, String exactTarget, int minutes) {
        if (!validRequest(context, peer, requestId, exactTarget, minutes)) return false;
        SessionPauses state = get(context);
        RemoteStore authority = RemoteFeature.get(context).store;
        long duration = minutes * 60_000L;
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authority) {
                if (!active(authority, peer)) return false;
                synchronized (RuntimeSessionIdentity.LOCK) {
                    long now = SystemClock.elapsedRealtime();
                    if (state.recovery.uncertain() || context.getDatabasePath(DATABASE).exists()) {
                        try {
                            state.restoreLocked(authority);
                        } catch (RuntimeException unavailable) {
                            state.scheduleRecovery();
                            throw unavailable;
                        }
                    }
                    SQLiteDatabase db;
                    try {
                        db = state.database.getWritableDatabase();
                    } catch (RuntimeException unavailable) {
                        if (context.getDatabasePath(DATABASE).exists()) {
                            state.recovery.expect();
                            if (state.recovery.uncertain()) state.scheduleRecovery();
                        }
                        throw unavailable;
                    }
                    Scope scope = new Scope(peer);
                    try (Cursor row = receipt(db, scope, requestId)) {
                        if (row.moveToFirst()) {
                            checkReceipt(row, exactTarget, duration);
                            RemoteSessionClock.Sample clock = RemoteSessionClock.local();
                            long deadline = restoreDeadline(clock, row.getLong(1), row.getLong(2),
                                    row.getLong(3), row.getInt(4));
                            if (deadline > clock.elapsed && exactTarget.equals(currentPermanentSessionLocked(context, peer))
                                    && state.addLocked(new Grant(scope, requestId, exactTarget, deadline), now)) {
                                RuntimeSessionIdentity.changed();
                                state.signal();
                            }
                            return true;
                        }
                    }
                    if (!exactTarget.equals(currentPermanentSessionLocked(context, peer))) return false;
                    RemoteSessionClock.Sample clock = RemoteSessionClock.local();
                    if (clock.wall <= 0L || clock.elapsed < now)
                        throw new IllegalStateException("Session pause clock unavailable");
                    long deadline = clock.elapsed + duration;
                    ContentValues row = new ContentValues();
                    row.put("peer", scope.peer);
                    row.put("generation", scope.generation);
                    row.put("id", requestId);
                    row.put("session", exactTarget);
                    row.put("wall_start", clock.wall);
                    row.put("wall_end", clock.wall + duration);
                    row.put("elapsed_end", deadline);
                    row.put("boot", clock.boot);
                    db.insertOrThrow(TABLE, null, row);
                    state.addLocked(new Grant(scope, requestId, exactTarget, deadline), now);
                    state.recovery.confirmed();
                    RuntimeSessionIdentity.changed();
                }
            }
        }
        state.signal();
        return true;
    }

    private static boolean validRequest(Context context, Peer peer, String id, String target, int minutes) {
        return localSub(context, peer) && minutes >= 1 && minutes <= 1440
                && SessionExpiryAlarms.validIdentity(id) && SessionExpiryAlarms.validIdentity(target);
    }

    private static Cursor receipt(SQLiteDatabase db, Scope scope, String id) {
        return db.query(TABLE, new String[]{"session", "wall_start", "wall_end", "elapsed_end", "boot"},
                "peer=? AND generation=? AND id=?", new String[]{scope.peer, scope.generation, id},
                null, null, null);
    }

    private static void checkReceipt(Cursor row, String target, long duration) {
        if (!target.equals(row.getString(0)) || row.getLong(2) - row.getLong(1) != duration)
            throw new IllegalStateException("Different previously applied session pause");
    }

    /** Hot runtime read. Neither a stale grant nor a paid pause can arm a stopped session. */
    public static boolean paused(Context context) {
        if (FeatureEditorSession.internal(context)) return false;
        SessionPauses state = physical;
        String paid = PaidPauseManager.activePermanentTarget(context);
        if (paid.isEmpty() && (state == null || state.active.isEmpty())) return false;
        if (!context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0)
                .getBoolean(AppModeManager.KEY_ARMED, false)) return false;
        String session = currentStatistics(context);
        if (session.isEmpty()) return false;
        if (session.equals(paid)) return true;
        if (state == null || state.context != context.getApplicationContext()) return false;
        long now = SystemClock.elapsedRealtime();
        for (Grant grant : state.active)
            if (session.equals(grant.session) && grant.deadline > now) return true;
        return false;
    }

    private static String currentStatistics(Context context) {
        return context.getSharedPreferences(StatsRepository.PREFS_NAME, 0).getString("active_session_identity", "");
    }

    private static boolean localSub(Context context, Peer peer) {
        return peer != null && peer.localRole == Role.SUB && peer.state == RemoteStore.State.ACTIVE
                && DeviceRolePreferences.supportsSub(context) && !FeatureEditorSession.internal(context);
    }

    private static boolean active(RemoteStore authority, Peer peer) {
        Peer current = authority.peer(peer.identity, peer.generation);
        return current != null && current.state == RemoteStore.State.ACTIVE && current.localRole == Role.SUB;
    }

    /** An unreadable existing store blocks new automatic payments without changing manual recovery. */
    public static boolean blocksAutomaticPayment(Context context) {
        synchronized (RuntimeSessionIdentity.LOCK) {
            if (paused(context)) return true;
            Context application = context.getApplicationContext();
            if (!(application instanceof android.app.Application)) return false;
            SessionPauses state = physical;
            boolean present = context.getDatabasePath(DATABASE).exists();
            if (state == null || state.context != application) return present;
            return state.recovery.blocksPayment(present, false);
        }
    }

    /** Restore before attaching capture. A retired pairing or changed session never resumes a pause. */
    public static void restore(Context context) {
        if (!context.getDatabasePath(DATABASE).exists()) {
            if (PaidPauseManager.hasPermanentPause(context)) runtimeChanged(context);
            return;
        }
        get(context).restoreFromDisk();
    }

    private void restoreFromDisk() {
        synchronized (RuntimeSessionIdentity.LOCK) { recovery.expect(); }
        try {
            RemoteStore authority = RemoteFeature.get(context).store;
            synchronized (authority) {
                synchronized (RuntimeSessionIdentity.LOCK) { restoreLocked(authority); }
            }
            signal();
        } catch (RuntimeException unavailable) {
            if (scheduleRecovery())
                android.util.Log.w("SessionPauses", "Session pause recovery is unavailable");
        }
    }

    private boolean scheduleRecovery() {
        if (!recoveryScheduled.compareAndSet(false, true)) return false;
        main.postDelayed(retryRecovery, RECOVERY_RETRY_MILLIS);
        return true;
    }

    private void restoreLocked(RemoteStore authority) {
        recovery.load(() -> readActiveGrants(authority));
    }

    private void readActiveGrants(RemoteStore authority) {
        if (!context.getDatabasePath(DATABASE).isFile())
            throw new IllegalStateException("Session pause storage is missing");
        List<Grant> grants = new ArrayList<>();
        RemoteSessionClock.Sample clock = RemoteSessionClock.local();
        SQLiteDatabase db = database.getReadableDatabase();
        for (Peer peer : authority.peers(false)) {
            if (!localSub(context, peer)) continue;
            Scope scope = new Scope(peer);
            String session = currentPermanentSessionLocked(context, peer);
            if (session.isEmpty()) continue;
            try (Cursor rows = db.query(TABLE,
                    new String[]{"id", "wall_start", "wall_end", "elapsed_end", "boot"},
                    "peer=? AND generation=? AND session=? AND (wall_end>? OR (boot=? AND elapsed_end>?))",
                    new String[]{scope.peer, scope.generation, session, Long.toString(clock.wall),
                            Integer.toString(clock.boot), Long.toString(clock.elapsed)}, null, null, null)) {
                while (rows.moveToNext()) {
                    long deadline = restoreDeadline(clock, rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getInt(4));
                    if (deadline > clock.elapsed) grants.add(new Grant(scope, rows.getString(0), session, deadline));
                }
            }
        }
        active = Collections.unmodifiableList(grants);
    }

    static long restoreDeadline(RemoteSessionClock.Sample now, long wallStart, long wallEnd,
            long elapsedEnd, int boot) {
        long duration = wallEnd - wallStart;
        if (duration <= 0L || duration > MAX_DURATION) return 0L;
        if (boot >= 0 && boot == now.boot)
            return elapsedEnd > now.elapsed && elapsedEnd - now.elapsed <= duration ? elapsedEnd : 0L;
        if (now.wall < wallStart || now.wall >= wallEnd) return 0L;
        return now.elapsed + wallEnd - now.wall;
    }

    private boolean addLocked(Grant grant, long now) {
        List<Grant> next = new ArrayList<>();
        for (Grant row : active) {
            if (row.scope.equals(grant.scope) && row.id.equals(grant.id)) return false;
            if (row.deadline > now) next.add(row);
        }
        next.add(grant);
        active = Collections.unmodifiableList(next);
        return true;
    }

    public static void revoked(Context context, String identity, String generation) {
        SessionPauses state = physical;
        if (state == null || state.context != context.getApplicationContext()) return;
        boolean changed;
        synchronized (RuntimeSessionIdentity.LOCK) {
            Scope scope = new Scope(identity, generation);
            List<Grant> next = new ArrayList<>();
            for (Grant grant : state.active) if (!grant.scope.equals(scope)) next.add(grant);
            changed = next.size() != state.active.size();
            if (changed) {
                state.active = Collections.unmodifiableList(next);
                RuntimeSessionIdentity.changed();
            }
        }
        if (changed) state.signal();
    }

    static void expiryAlarm(Context context) {
        SessionPauses state = physical;
        if (state == null) restore(context);
        else if (state.context == context.getApplicationContext()) state.refresh();
    }

    public static void runtimeChanged(Context context) {
        Context application = context.getApplicationContext();
        if (application instanceof android.app.Application) get(application).signal();
    }

    private void signal() {
        main.post(this::refresh);
    }

    private void refresh() {
        long now = SystemClock.elapsedRealtime();
        long paid = PaidPauseManager.permanentRemainingMillis(context);
        if (paid == 0L) new PaidPauseManager(context).finishPermanentIfDue();
        long next = paid > 0L ? now + paid : Long.MAX_VALUE;
        synchronized (RuntimeSessionIdentity.LOCK) {
            List<Grant> unexpired = new ArrayList<>();
            for (Grant grant : active) {
                if (grant.deadline <= now) continue;
                next = Math.min(next, grant.deadline);
                unexpired.add(grant);
            }
            if (unexpired.size() != active.size()) {
                active = Collections.unmodifiableList(unexpired);
                RuntimeSessionIdentity.changed();
            }
        }
        main.removeCallbacks(expiry);
        if (next != Long.MAX_VALUE) main.postDelayed(expiry, next - now);
        scheduleExpiryAlarm(next);
        notifyRuntime(context);
    }

    private void scheduleExpiryAlarm(long deadline) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        if (alarms == null) return;
        Intent intent = new Intent(context, SessionPauseExpiryReceiver.class).setAction(EXPIRY_ACTION);
        boolean due = deadline != Long.MAX_VALUE;
        PendingIntent callback = PendingIntent.getBroadcast(context, 0, intent,
                PendingIntent.FLAG_IMMUTABLE | (due ? PendingIntent.FLAG_UPDATE_CURRENT : PendingIntent.FLAG_NO_CREATE));
        if (callback == null) return;
        try {
            if (due) alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, callback);
            else {
                alarms.cancel(callback);
                callback.cancel();
            }
        } catch (RuntimeException unavailable) {
            // Foreground reconciliation and the in-process timer still enforce the durable deadline.
            android.util.Log.w("SessionPauses", "Session pause expiry alarm unavailable");
        }
    }

    private static void notifyRuntime(Context context) {
        SharedPreferences settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        settings.edit().putLong(REFRESH_KEY, settings.getLong(REFRESH_KEY, 0L) + 1L).apply();
        // Keep consent and its current checkout. The policy removes only unsubmitted claims.
        HardcoreAutoPayManager.schedule(context);
    }

    private static final class Database extends SQLiteOpenHelper {
        Database(Context context) {
            super(context, DATABASE, null, 1, ignored -> {
                throw new SQLiteException("Session pause storage is corrupt");
            });
        }
        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE " + TABLE + "(peer TEXT NOT NULL,generation TEXT NOT NULL,id TEXT NOT NULL,"
                    + "session TEXT NOT NULL,wall_start INTEGER NOT NULL,wall_end INTEGER NOT NULL,"
                    + "elapsed_end INTEGER NOT NULL,boot INTEGER NOT NULL,PRIMARY KEY(peer,generation,id))");
        }
        @Override public void onUpgrade(SQLiteDatabase db, int from, int to) {
            throw new IllegalStateException("Unexpected session pause database migration");
        }
    }
}
