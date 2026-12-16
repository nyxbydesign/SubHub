package com.subhub.app.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.subhub.app.appmode.AppTimerManager;
import com.subhub.app.atmosphere.GagParticipation;
import com.subhub.app.penance.PenanceManager;
import com.subhub.app.points.PointsFeaturePauses;
import com.subhub.app.popup.PopupStormSettings;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.FeatureModuleManager;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.settings.SharedPreferenceTestRestore;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The real paired receiver publishes supported targets independently of current configuration. */
@RunWith(AndroidJUnit4.class)
public final class PointsPauseFeaturesAndroidTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test public void advertisesAndPausesDisabledButConsentedFeaturesInOneGrant() throws Exception {
        try (RemoteExtraTimeUiFixture fixture = RemoteExtraTimeUiFixture.setupSub(context);
                AutoCloseable gag = admitGagTarget()) {
            RemoteStore.Peer dom = RemoteFeature.get(context).store.peers(false).stream().findFirst().orElseThrow();
            PenanceManager wallet = new PenanceManager(context);
            long now = System.currentTimeMillis();
            int quotedTribute = wallet.quoteExtraTimeRequest(now);
            assertEquals(100, quotedTribute);
            assertEquals(quotedTribute, wallet.recordExtraTimeRequest("before-points-pause", quotedTribute, wallet.getCurrency(), now));
            assertEquals(1, wallet.snapshot(now).getEvents().size());

            SharedPreferences settings = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
            assertTrue(settings.edit().putBoolean(FeatureModuleManager.KEY_CENSOR_ENABLED, false)
                    .putBoolean(FeatureModuleManager.KEY_SUBLIMINAL_ENABLED, false)
                    .putBoolean(PopupStormSettings.K_ENABLED, false)
                    .putBoolean(AppTimerManager.KEY_PER_APP_ENABLED, false)
                    .putBoolean(AppTimerManager.KEY_TOTAL_ENABLED, false).commit());

            SharedPreferences consent = context.getSharedPreferences(SubFeaturePolicy.STORE, 0);
            assertTrue(consent.edit().putBoolean("censor", true).putBoolean("limits", true)
                    .putBoolean("subliminal", true).putBoolean("popup", true).putBoolean("wallet", true).commit());
            List<String> features = List.of(PointsFeaturePauses.CENSOR, PointsFeaturePauses.LIMITS,
                    PointsFeaturePauses.TRIBUTES, PointsFeaturePauses.WHISPERS, PointsFeaturePauses.POPUPS,
                    PointsFeaturePauses.GAG);
            assertEquals(Set.copyOf(features), PointsFeaturePauses.options(context, dom).keySet());
            assertTrue(consent.edit().putBoolean("wallet", false).commit());
            assertFalse(PointsFeaturePauses.options(context, dom).containsKey(PointsFeaturePauses.TRIBUTES));

            String reward = UUID.randomUUID().toString();
            try {
                assertFalse(PointsFeaturePauses.apply(context, dom, reward, features, 1));
                for (String feature : features) assertFalse(feature, PointsFeaturePauses.paused(context, feature));
                assertTrue(consent.edit().putBoolean("wallet", true).commit());
                assertTrue(PointsFeaturePauses.apply(context, dom, reward, features, 1));
                assertTrue(PointsFeaturePauses.apply(context, dom, reward, features, 1));
                for (String feature : features) assertTrue(feature, PointsFeaturePauses.paused(context, feature));
                assertFalse(settings.getBoolean(FeatureModuleManager.KEY_SUBLIMINAL_ENABLED, true));
                assertFalse(settings.getBoolean(PopupStormSettings.K_ENABLED, true));
                assertTrue(consent.getBoolean("wallet", false));
                assertEquals(0, wallet.quoteExtraTimeRequest(now + 1));
                assertThrows(IllegalArgumentException.class, () -> wallet.recordExtraTimeRequest(
                        "during-points-pause", quotedTribute, wallet.getCurrency(), now + 1));
                assertEquals(0, wallet.recordExtraTimeRequest(
                        "during-points-pause", 0, wallet.getCurrency(), now + 1));
                assertEquals(1, wallet.snapshot(now + 1).getEvents().size());
            } finally {
                PointsFeaturePauses.revoked(context, dom.identity, dom.generation);
                File database = context.getDatabasePath("points_feature_pauses.db");
                if (database.isFile()) {
                    try (SQLiteDatabase grants = SQLiteDatabase.openDatabase(
                            database.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE)) {
                        grants.delete("feature_pauses", "peer=? AND generation=? AND id=?",
                                new String[]{dom.identity, dom.generation, reward});
                    }
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            }
        }
    }

    private AutoCloseable admitGagTarget() {
        SharedPreferences participation = context.getSharedPreferences(GagParticipation.STORE, 0);
        Map<String, ?> before = new LinkedHashMap<>(participation.getAll());
        assertTrue(participation.edit().putBoolean("enabled", true).commit());
        return () -> SharedPreferenceTestRestore.restore(participation, before);
    }
}
