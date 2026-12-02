package com.subhub.app.points;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.subhub.app.R;
import com.subhub.app.appmode.AppTimerManager;
import com.subhub.app.configuration.FeatureEditorSession;
import com.subhub.app.popup.PopupStormSettings;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteSessionClock;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.settings.SettingsRepository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Temporary, receiver-local runtime overrides. A receipt and its deadline commit together. */
public final class PointsFeaturePauses {
    public static final String CENSOR = "censor";
    public static final String LIMITS = "limits";
    public static final String WHISPERS = "subliminal";
    public static final String POPUPS = "popup";
    public static final String REFRESH_KEY = "points_feature_pause_state";
    public static final String CENSOR_REFRESH_KEY = "points_censor_pause_revision";
    private static final String DATABASE = "points_feature_pauses.db";
    private static final String TABLE = "feature_pauses";
    private static final long MAX_DURATION = 24 * 60 * 60_000L;
    private static volatile PointsFeaturePauses physical;
    private final Context context;
    private final Database database;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable expiry = this::refresh;
    private volatile List<Grant> active = List.of();
    private boolean restored;

    private record Scope(String peer, String generation) {
        Scope(RemoteStore.Peer value) { this(value.identity, value.generation); }
    }

    private record Grant(Scope scope, String id, int features, long deadline) { }

    private PointsFeaturePauses(Context context) {
        this.context = context.getApplicationContext();
        database = new Database(this.context);
    }

    private static synchronized PointsFeaturePauses instance(Context context) {
        if (physical == null) physical = new PointsFeaturePauses(context);
        return physical;
    }

    /** Restore before attaching a physical service, ignoring grants owned by a retired pairing. */
    public static void restore(Context context) {
        if (!context.getDatabasePath(DATABASE).exists()) return;
        try { restoreGrants(context); }
        catch (RuntimeException unavailable) {
            android.util.Log.w("PointsFeaturePauses", "Feature pause recovery is unavailable");
        }
    }

    private static void restoreGrants(Context context) {
        RemoteStore authority = RemoteFeature.get(context).store;
        PointsFeaturePauses state = instance(context);
        synchronized (authority) {
            if (state.restored) return;
            List<Grant> grants = new ArrayList<>();
            RemoteSessionClock.Sample now = RemoteSessionClock.local();
            SQLiteDatabase db = state.database.getReadableDatabase();
            for (RemoteStore.Peer peer : authority.peers(false)) {
                if (peer.localRole != RemoteProtocol.Role.SUB || peer.state != RemoteStore.State.ACTIVE) continue;
                Scope scope = new Scope(peer);
                try (Cursor rows = db.query(TABLE,
                        new String[]{"id", "features", "wall_start", "wall_end", "elapsed_end", "boot"},
                        "peer=? AND generation=? AND (wall_end>? OR (boot=? AND elapsed_end>?))",
                        new String[]{scope.peer, scope.generation, Long.toString(now.wall),
                                Integer.toString(now.boot), Long.toString(now.elapsed)}, null, null, null)) {
                    while (rows.moveToNext()) {
                        long deadline = restoreDeadline(now, rows.getLong(2), rows.getLong(3),
                                rows.getLong(4), rows.getInt(5));
                        if (deadline > now.elapsed)
                            grants.add(new Grant(scope, rows.getString(0), rows.getInt(1), deadline));
                    }
                }
            }
            state.active = Collections.unmodifiableList(grants);
            state.restored = true;
        }
        state.signal();
    }

    static long restoreDeadline(RemoteSessionClock.Sample now, long wallStart, long wallEnd,
            long elapsedEnd, int boot) {
        long duration = wallEnd - wallStart;
        if (duration <= 0 || duration > MAX_DURATION) return 0L;
        if (boot >= 0 && boot == now.boot)
            return elapsedEnd > now.elapsed && elapsedEnd - now.elapsed <= duration ? elapsedEnd : 0L;
        // A reboot cannot restore a pause when the wall clock moved back before its purchase.
        if (now.wall < wallStart || now.wall >= wallEnd) return 0L;
        return now.elapsed + wallEnd - now.wall;
    }

    public static boolean paused(Context context, String feature) {
        PointsFeaturePauses state = physical;
        if (state == null || state.active.isEmpty() || FeatureEditorSession.internal(context)) return false;
        int target = bit(feature);
        long now = SystemClock.elapsedRealtime();
        for (Grant grant : state.active)
            if ((grant.features & target) != 0 && grant.deadline > now) return true;
        return false;
    }

    public static Map<String, String> options(Context context, RemoteStore.Peer peer) {
        if (!localSub(context, peer)) return Map.of();
        RemoteStore authority = RemoteFeature.get(context).store;
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authority) {
                if (!active(authority, peer)) return Map.of();
                return configuredFeatures(context);
            }
        }
    }

    private static Map<String, String> configuredFeatures(Context context) {
        Map<String, String> result = new LinkedHashMap<>();
        SharedPreferences settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        if (SubFeaturePolicy.allowed(context, CENSOR)
                && settings.getBoolean(FeatureModuleManager.KEY_CENSOR_ENABLED, true))
            result.put(CENSOR, context.getString(R.string.nav_censor));
        if (SubFeaturePolicy.allowed(context, LIMITS)
                && (settings.getBoolean(AppTimerManager.KEY_PER_APP_ENABLED, false)
                    || settings.getBoolean(AppTimerManager.KEY_TOTAL_ENABLED, false)))
            result.put(LIMITS, context.getString(R.string.nav_limits));
        if (SubFeaturePolicy.allowed(context, WHISPERS)
                && settings.getBoolean(FeatureModuleManager.KEY_SUBLIMINAL_ENABLED, false))
            result.put(WHISPERS, context.getString(R.string.overview_whispers));
        if (SubFeaturePolicy.allowed(context, POPUPS)
                && settings.getBoolean(PopupStormSettings.K_ENABLED, false))
            result.put(POPUPS, context.getString(R.string.popup_title));
        return result;
    }

    public static boolean apply(Context context, RemoteStore.Peer peer,
            String requestId, List<String> features, int minutes) {
        if (!localSub(context, peer) || minutes < 1 || minutes > 1440 || features.isEmpty()
                || features.size() > 4 || !isRequestId(requestId))
            return false;
        int selected = 0;
        for (String feature : features) {
            int target = bit(feature);
            if (target == 0 || (selected & target) != 0) return false;
            selected |= target;
        }
        if (context.getDatabasePath(DATABASE).exists()) restoreGrants(context);
        PointsFeaturePauses state = instance(context);
        RemoteStore authority = RemoteFeature.get(context).store;
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (authority) {
                if (!active(authority, peer)) return false;
                SQLiteDatabase db = state.database.getWritableDatabase();
                Scope scope = new Scope(peer);
                try (Cursor row = db.query(TABLE,
                        new String[]{"features", "wall_start", "wall_end", "elapsed_end", "boot"},
                        "peer=? AND generation=? AND id=?",
                        new String[]{scope.peer, scope.generation, requestId}, null, null, null)) {
                    if (row.moveToFirst()) {
                        if (row.getInt(0) != selected || row.getLong(2) - row.getLong(1) != minutes * 60_000L)
                            throw new IllegalStateException("Different previously applied feature pause");
                        RemoteSessionClock.Sample now = RemoteSessionClock.local();
                        long deadline = restoreDeadline(now, row.getLong(1), row.getLong(2), row.getLong(3), row.getInt(4));
                        if (deadline > now.elapsed && state.add(new Grant(scope, requestId, selected, deadline), now.elapsed))
                            state.signal();
                        return true;
                    }
                }
                if (!configuredFeatures(context).keySet().containsAll(features)) return false;
                RemoteSessionClock.Sample now = RemoteSessionClock.local();
                if (now.wall <= 0) throw new IllegalStateException("Feature pause clock unavailable");
                long duration = minutes * 60_000L;
                long deadline = now.elapsed + duration;
                ContentValues row = new ContentValues();
                row.put("peer", scope.peer);
                row.put("generation", scope.generation);
                row.put("id", requestId);
                row.put("features", selected);
                row.put("wall_start", now.wall);
                row.put("wall_end", now.wall + duration);
                row.put("elapsed_end", deadline);
                row.put("boot", now.boot);
                db.insertOrThrow(TABLE, null, row);
                state.add(new Grant(scope, requestId, selected, deadline), now.elapsed);
                state.restored = true;
            }
        }
        state.signal();
        return true;
    }

    private static boolean localSub(Context context, RemoteStore.Peer peer) {
        return peer != null && peer.localRole == RemoteProtocol.Role.SUB && peer.state == RemoteStore.State.ACTIVE
                && DeviceRolePreferences.supportsSub(context) && !FeatureEditorSession.internal(context);
    }

    private static boolean active(RemoteStore authority, RemoteStore.Peer selected) {
        RemoteStore.Peer current = authority.peer(selected.identity, selected.generation);
        return current != null && current.state == RemoteStore.State.ACTIVE
                && current.localRole == RemoteProtocol.Role.SUB;
    }

    private static boolean isRequestId(String value) {
        try { return value != null && UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private synchronized boolean add(Grant grant, long now) {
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
        PointsFeaturePauses state = physical;
        if (state != null && state.context == context.getApplicationContext()
                && state.remove(new Scope(identity, generation))) state.signal();
    }

    private synchronized boolean remove(Scope scope) {
        List<Grant> next = new ArrayList<>();
        for (Grant grant : active) if (!grant.scope.equals(scope)) next.add(grant);
        if (next.size() == active.size()) return false;
        active = Collections.unmodifiableList(next);
        return true;
    }

    private void signal() {
        main.post(this::refresh);
    }

    private synchronized List<Grant> prune(long now) {
        List<Grant> next = new ArrayList<>();
        for (Grant grant : active) if (grant.deadline > now) next.add(grant);
        if (next.size() != active.size()) active = Collections.unmodifiableList(next);
        return active;
    }

    private void refresh() {
        long now = SystemClock.elapsedRealtime();
        long next = Long.MAX_VALUE;
        int mask = 0;
        for (Grant grant : prune(now)) {
            mask |= grant.features;
            next = Math.min(next, grant.deadline);
        }
        main.removeCallbacks(expiry);
        if (next != Long.MAX_VALUE) main.postDelayed(expiry, next - now);

        SharedPreferences settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        int previous = settings.getInt(REFRESH_KEY, 0);
        if (previous == mask) return;
        SharedPreferences.Editor change = settings.edit().putInt(REFRESH_KEY, mask);
        if (((previous ^ mask) & bit(CENSOR)) != 0)
            change.putLong(CENSOR_REFRESH_KEY, settings.getLong(CENSOR_REFRESH_KEY, 0L) + 1L);
        change.apply();
    }

    private static int bit(String feature) {
        return switch (feature) {
            case CENSOR -> 1;
            case LIMITS -> 2;
            case WHISPERS -> 4;
            case POPUPS -> 8;
            default -> 0;
        };
    }

    private static final class Database extends SQLiteOpenHelper {
        Database(Context context) { super(context, DATABASE, null, 1); }
        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE " + TABLE + "(peer TEXT NOT NULL,generation TEXT NOT NULL,id TEXT NOT NULL,"
                    + "features INTEGER NOT NULL,wall_start INTEGER NOT NULL,wall_end INTEGER NOT NULL,"
                    + "elapsed_end INTEGER NOT NULL,boot INTEGER NOT NULL,PRIMARY KEY(peer,generation,id))");
        }
        @Override public void onUpgrade(SQLiteDatabase db, int from, int to) {
            throw new IllegalStateException("Unexpected feature pause database migration");
        }
    }
}
