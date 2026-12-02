package com.subhub.app.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.appmode.SessionPauses;
import com.subhub.app.penance.PaidPauseManager;
import com.subhub.app.penance.PenanceManager;
import com.subhub.app.stats.StatsRepository;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.UUID;

/** Uses an isolated role fixture and the real native Start, pause and Stop writes. */
@RunWith(AndroidJUnit4.class)
public final class PointsSessionRuntimeAndroidTest {
    private static final String DATABASE = "session_pauses.db";
    private static final String TABLE = "session_pauses";
    private static final String KEY = "peer=? AND generation=? AND id=?";
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test public void appliedPauseKeepsPermanentSessionAndReplayingKeepsTheOriginalDeadline() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context)) {
            RemoteStore.Peer dom = RemoteFeature.get(context).store.peers(false).stream().findFirst().orElseThrow();
            fixture.switchDom();
            RemoteStore.Peer sub = RemoteFeature.get(context).store.peers(false).stream().findFirst().orElseThrow();
            assertEquals(dom.generation, sub.generation);
            fixture.switchSub();

            AppModeManager mode = new AppModeManager(context);
            StatsRepository statistics = RemoteSessionNative.statistics(context);
            RemoteSessionNative device = RemoteSessionNative.get(context);
            String reward = UUID.randomUUID().toString();
            String manual = UUID.randomUUID().toString();
            String[] key = {dom.identity, dom.generation, reward};
            String[] manualKey = {dom.identity, dom.generation, manual};
            // Disarm the Limits fixture normally so a retained synthetic statistics session is closed.
            assertTrue(mode.isArmed());
            mode.setArmed(false);
            assertFalse(mode.isArmed());
            assertEquals("", statistics.activeSessionIdentity());

            try {
                RemoteSessionClock.Sample now = RemoteSessionClock.observe(context);
                RemoteSessionCommands.Request start = RemoteSessionCommands.Request.start(UUID.randomUUID().toString(),
                        dom.identity, sub.identity, dom.generation, 1, 0, now.wall, now.wall + 60_000L,
                        RuntimeSessionIdentity.observe(context, now).idleFence, RemoteSessionCommands.Duration.permanent());
                RemoteSessionNative.PreparedStart prepared = RemoteSessionNative.prepare(start, now);
                assertTrue(device.commitPreparedStart(prepared, RemoteSessionClock.local()));
                String session = prepared.statistics.identity;
                assertEquals(session, SessionPauses.target(context, dom));
                assertTrue(mode.isEffectivelyArmed(System.currentTimeMillis()));
                assertFalse(SessionPauses.apply(context, dom, reward, UUID.randomUUID().toString(), 1));

                assertTrue(SessionPauses.apply(context, dom, reward, session, 1));
                long deadline = deadline(key);
                assertTrue(mode.isArmed());
                assertFalse(mode.isEffectivelyArmed(System.currentTimeMillis()));
                assertEquals(session, statistics.activeSessionIdentity());
                assertEquals(session, SessionPauses.target(context, dom));
                assertTrue(SessionPauses.apply(context, dom, reward, session, 1));
                assertEquals(deadline, deadline(key));

                assertTrue(SessionPauses.applyRemote(context, dom, manual, session, 2));
                assertTrue(SessionPauses.appliedRemote(context, dom, manual, session, 2));
                long manualDeadline = deadline(manualKey);
                assertTrue(manualDeadline > deadline);

                // Model the durable Wallet receipt without calling a payment provider.
                SharedPreferences wallet = context.getSharedPreferences(PenanceManager.PREFS_NAME, 0);
                assertTrue(wallet.edit().putString("paid_pause_session_identity", UUID.randomUUID().toString())
                        .putString("paid_pause_permanent_session", session)
                        .putLong("paid_pause_active_until", System.currentTimeMillis() + 60_000L).commit());
                PaidPauseManager paidPause = new PaidPauseManager(context);
                paidPause.configure(true, 500, 15);
                assertTrue(paidPause.isActive());
                paidPause.finish();
                assertFalse(paidPause.isActive());
                assertTrue(SessionPauses.paused(context));
                assertEquals(session, statistics.activeSessionIdentity());

                RemoteSessionClock.Sample ending = RemoteSessionClock.observe(context);
                RemoteSessionCommands.Request stop = RemoteSessionCommands.Request.stop(UUID.randomUUID().toString(),
                        dom.identity, sub.identity, dom.generation, 2, 0, ending.wall, ending.wall + 60_000L,
                        RuntimeSessionIdentity.observe(context, ending).identity);
                assertTrue(device.commitPreparedStop(device.prepareStop(stop, ending), RemoteSessionClock.local()));
                assertEquals("", statistics.activeSessionIdentity());
                assertTrue(SessionPauses.apply(context, dom, reward, session, 1));
                assertFalse(mode.isArmed());
                assertTrue(SessionPauses.appliedRemote(context, dom, manual, session, 2));
                assertEquals(manualDeadline, deadline(manualKey));
                assertEquals("", SessionPauses.target(context, dom));
                assertEquals(deadline, deadline(key));
            } finally {
                SessionPauses.revoked(context, dom.identity, dom.generation);
                File database = context.getDatabasePath(DATABASE);
                if (database.isFile()) {
                    try (SQLiteDatabase grants = SQLiteDatabase.openDatabase(
                            database.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE)) {
                        grants.delete(TABLE, KEY, key);
                        grants.delete(TABLE, KEY, manualKey);
                    }
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            }
        }
    }

    private long deadline(String[] key) {
        try (SQLiteDatabase grants = SQLiteDatabase.openDatabase(
                context.getDatabasePath(DATABASE).getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
                Cursor row = grants.query(TABLE, new String[]{"elapsed_end"}, KEY, key, null, null, null)) {
            assertTrue(row.moveToFirst());
            return row.getLong(0);
        }
    }
}
