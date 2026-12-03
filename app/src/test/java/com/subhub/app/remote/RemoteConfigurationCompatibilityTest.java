package com.subhub.app.remote;

import com.subhub.app.appmode.AppFeatureScopes;
import com.subhub.app.configuration.ConfigurationSchema;
import com.subhub.app.configuration.ConfigurationSettingCatalog;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class RemoteConfigurationCompatibilityTest {
    @Test public void currentCaptureMetadataWorksOnDevelopmentAndStableBuilds() throws Exception {
        JSONObject value=configuration();
        for(String version:new String[]{"0.6.5-0","0.6.5-dev.1","0.6.5-dev.178","0.6.5","0.6.6"}) {
            assertEquals(RemoteConfiguration.MINIMUM_APP_VERSION,
                    RemoteConfiguration.active(value,version).getJSONObject("contract").getString("minimumAppVersion"));
        }
    }

    @Test public void defaultValidatorUsesTheActualInstalledBuildIdentity() throws Exception {
        JSONObject value=configuration();
        assertEquals(RemoteConfiguration.MINIMUM_APP_VERSION,
                RemoteConfiguration.active(value).getJSONObject("contract").getString("minimumAppVersion"));
    }

    @Test public void olderLinesAndFutureContractRequirementsRemainRejected() throws Exception {
        JSONObject value=configuration();
        for(String version:new String[]{"0.6.4","0.6.4-dev.999"})
            assertThrows(IllegalArgumentException.class,()->RemoteConfiguration.active(value,version));
        value.getJSONObject("contract").put("minimumAppVersion","0.7.0");
        assertThrows(IllegalArgumentException.class,()->RemoteConfiguration.active(value,"0.6.5-dev.178"));
        assertThrows(IllegalArgumentException.class,()->RemoteConfiguration.active(value,"0.6.5"));
    }

    @Test public void aStableMinimumDoesNotAccidentallyAdmitPrereleaseBuilds() throws Exception {
        JSONObject value=configuration();value.getJSONObject("contract").put("minimumAppVersion","0.6.5");
        assertThrows(IllegalArgumentException.class,()->RemoteConfiguration.active(value,"0.6.5-dev.178"));
        assertNotNull(RemoteConfiguration.active(value,"0.6.5"));
    }

    @Test public void installedCandidateCanReadNormalContractsButCannotRelaxTheirVersionRules() throws Exception {
        JSONObject value = configuration();
        assertNotNull(RemoteConfiguration.active(value, "0.9-rc1"));
        JSONObject contract = value.getJSONObject("contract");
        contract.put("minimumAppVersion", "0.9.0-rc1");
        assertNotNull(RemoteConfiguration.active(value, "0.9-rc1"));
        contract.put("minimumAppVersion", "0.9.0");
        assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(value, "0.9-rc1"));
        contract.put("minimumAppVersion", "0.9-rc1");
        assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(value, "0.9.0"));
    }

    @Test public void gagIsOptionalOnLegacyContractsAndScopedToNegotiatedPeers() throws Exception {
        JSONObject legacy = configuration();
        assertNull(GagContractFields.section(RemoteConfiguration.active(legacy)));
        JSONObject supported = GagContractFields.forPeer(legacy, true, false);
        JSONObject defaults = GagContractFields.section(RemoteConfiguration.active(supported));
        assertFalse(defaults.getBoolean("enabled"));
        assertEquals(RemoteProtocol.canonical(legacy),
                RemoteProtocol.canonical(GagContractFields.forPeer(supported, false, true)));
        GagContractFields.section(supported).put("enabled", true).put("mode", "MATCH").put("words", "one\ntwo");
        assertTrue(GagContractFields.section(RemoteConfiguration.active(supported)).getBoolean("enabled"));
        assertThrows(SecurityException.class, () -> GagContractFields.forPeer(supported, false, true));
        assertNull(GagContractFields.section(GagContractFields.forPeer(supported, false, false)));
    }

    @Test public void gagRejectsPartialRulesAndBoundsTheConfigurationLists() throws Exception {
        JSONObject value = GagContractFields.forPeer(configuration(), true, false);
        JSONObject gag = GagContractFields.section(value);
        gag.put("enabled", true).put("mode", "MATCH");
        assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(value));
        gag.put("words", "x".repeat(2049));
        assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(value));
        gag.put("words", "fixture").remove("replacements");
        assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(value));
    }

    @Test public void perWordRulesNeedTheAdditiveCapabilityAndCanWorkWithoutASharedPool() throws Exception {
        JSONObject value = GagContractFields.forPeer(configuration(), true, false);
        assertFalse(GagContractFields.needsPairs(GagContractFields.section(value)));
        JSONObject pairs = new JSONObject().put("one", "first").put("two", "second phrase");
        GagContractFields.section(value).put("enabled", true).put("mode", "MATCH").put("replacements", "")
                .put(GagContractFields.PAIRS, pairs);
        assertNotNull(RemoteConfiguration.active(value));
        assertThrows(SecurityException.class, () -> GagContractFields.forPeer(value, true, false, true));
        assertThrows(SecurityException.class, () -> GagContractFields.forPeer(value, false, false, false));
        assertEquals(RemoteProtocol.canonical(value),
                RemoteProtocol.canonical(GagContractFields.forPeer(value, true, true, true)));
    }

    @Test public void invalidPerWordRulesNeverBecomeAConfiguration() throws Exception {
        JSONObject value = GagContractFields.forPeer(configuration(), true, false);
        JSONObject gag = GagContractFields.section(value).put("mode", "MATCH");
        for (JSONObject invalid : new JSONObject[] {new JSONObject(), new JSONObject().put("a b", "one"),
                new JSONObject().put("one", 1), new JSONObject().put("one", "\n"),
                new JSONObject().put("one", "first").put("ONE", "second")}) {
            gag.put(GagContractFields.PAIRS, invalid);
            assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(value));
        }
        gag.put("words", "One").put(GagContractFields.PAIRS, new JSONObject().put("one", "first"));
        assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(value));
    }

    @Test public void detectsPairedConfigurationInBothTransfersWithoutFlaggingLegacyBatches() throws Exception {
        JSONObject legacy = GagContractFields.forPeer(configuration(), true, false);
        JSONObject paired = new JSONObject(legacy.toString());
        GagContractFields.section(paired).put(GagContractFields.PAIRS, new JSONObject().put("one", "two"));
        for (RemoteProtocol.Stream stream : List.of(RemoteProtocol.Stream.BASELINE, RemoteProtocol.Stream.CONFIGURATION)) {
            assertTrue(GagContractFields.containsRules(batch(stream, legacy)));
            assertFalse(GagContractFields.containsPairs(batch(stream, legacy)));
            assertTrue(GagContractFields.containsPairs(batch(stream, paired)));
        }
        assertFalse(GagContractFields.containsPairs(batch(RemoteProtocol.Stream.STATS, paired)));
    }

    @Test public void richAndLegacyPairDocumentsRetainTheirOwnPeerBoundaries() throws Exception {
        var oldPairs = GagContractFields.Capability.PAIRS;
        var options = GagContractFields.Capability.PAIR_OPTIONS;
        JSONObject basic = GagContractFields.forPeer(configuration(), oldPairs, false);
        GagContractFields.section(basic).put(GagContractFields.PAIRS, new JSONObject().put("god", "Goddess"));
        JSONObject rich = new JSONObject(basic.toString());
        JSONObject pairs = GagContractFields.section(rich).getJSONObject(GagContractFields.PAIRS);
        pairs.put("God", new JSONObject().put("caseSensitive", true)
                .put("options", new JSONArray(List.of("Goddess", "Demoness"))));
        assertNotNull(RemoteConfiguration.active(rich));
        assertEquals(RemoteProtocol.canonical(basic), RemoteProtocol.canonical(GagContractFields.forPeer(basic, oldPairs, true)));
        assertThrows(SecurityException.class, () -> GagContractFields.forPeer(rich, oldPairs, true));
        assertEquals(RemoteProtocol.canonical(rich), RemoteProtocol.canonical(GagContractFields.forPeer(rich, options, true)));
        for (RemoteProtocol.Stream stream : List.of(RemoteProtocol.Stream.BASELINE, RemoteProtocol.Stream.CONFIGURATION)) {
            assertEquals(oldPairs, GagContractFields.requiredByBatch(batch(stream, basic)));
            assertEquals(options, GagContractFields.requiredByBatch(batch(stream, rich)));
        }
        for (Object invalid : List.of(new JSONArray(), new JSONArray().put(1), new JSONArray().put(" "),
                new JSONArray().put("x".repeat(2048)).put("other"))) {
            pairs.getJSONObject("God").put("options", invalid);
            assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(rich));
        }
    }

    @Test public void independentAppScopesNegotiateAndLegacyProjectionCannotChangeEitherScope() throws Exception {
        var censor = new AppFeatureScopes.Scope(false, Set.of("example.chat", "example.reader"));
        var limits = new AppFeatureScopes.Scope(false, Set.of("example.reader", "example.video"));
        JSONObject configuration = configuration();
        JSONObject dual = AppScopeContractFields.withScopes(configuration, censor, limits);
        assertEquals(censor, AppScopeContractFields.censor(RemoteConfiguration.active(dual)));
        assertEquals(limits, AppScopeContractFields.timeLimits(RemoteConfiguration.active(dual)));
        for (RemoteProtocol.Stream stream : List.of(RemoteProtocol.Stream.BASELINE, RemoteProtocol.Stream.CONFIGURATION)) {
            assertFalse(AppScopeContractFields.requiredByBatch(batch(stream, configuration)));
            assertTrue(AppScopeContractFields.requiredByBatch(batch(stream, dual)));
        }

        JSONObject legacy = AppScopeContractFields.forPeer(dual, false, false);
        assertFalse(AppScopeContractFields.scoped(legacy));
        assertEquals(Set.of("example.reader"), RemoteConfiguration.selected(legacy));
        assertThrows(AppScopeContractFields.UpdateRequired.class,
                () -> AppScopeContractFields.forPeer(dual, false, true));
        JSONObject unrelatedEdit = new JSONObject(legacy.toString());
        unrelatedEdit.getJSONObject("contract").put("name", "Renamed contract");
        JSONObject preserved = AppScopeContractFields.retainScopesOnLegacyEdit(unrelatedEdit, dual, censor, limits);
        assertEquals("Renamed contract", preserved.getJSONObject("contract").getString("name"));
        assertTrue(AppScopeContractFields.sameScopes(dual, preserved));

        legacy.getJSONObject("apps").getJSONArray("packages").put("example.unapproved");
        assertThrows(AppScopeContractFields.UpdateRequired.class,
                () -> AppScopeContractFields.retainScopesOnLegacyEdit(legacy, dual, censor, limits));
    }

    @Test public void scopedConfigurationIsStrictAndRetiresOnlyWatchedAppRule() throws Exception {
        JSONObject configuration = configuration();
        var empty = new AppFeatureScopes.Scope(false, Set.of());
        JSONObject dual = AppScopeContractFields.withScopes(configuration, empty, empty);
        JSONObject wallet = dual.getJSONObject("contract").getJSONObject("sections").getJSONObject("wallet");
        wallet.put("rule_watched_app_open_enabled", true).put("rule_new_detection_enabled", true);
        JSONObject activeWallet = RemoteConfiguration.active(dual).getJSONObject("contract")
                .getJSONObject("sections").getJSONObject("wallet");
        assertFalse(activeWallet.getBoolean("rule_watched_app_open_enabled"));
        assertTrue(activeWallet.getBoolean("rule_new_detection_enabled"));
        assertTrue(wallet.getBoolean("rule_watched_app_open_enabled"));

        JSONObject apps = dual.getJSONObject("apps");
        JSONObject censor = apps.getJSONObject(AppScopeContractFields.CENSOR);
        for (Object invalid : List.of(1, "true", JSONObject.NULL)) {
            censor.put("all", invalid);
            assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(dual));
        }
        censor.put("all", false).put("packages", new JSONArray().put("example.reader").put("example.reader"));
        assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(dual));
        censor.put("packages", new JSONArray().put(7));
        assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(dual));
        censor.put("packages", new JSONArray());
        apps.put("all", true);
        assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(dual));
        apps.remove("all");
        apps.remove(AppScopeContractFields.TIME_LIMITS);
        assertThrows(IllegalArgumentException.class, () -> RemoteConfiguration.active(dual));
    }

    private static RemoteProtocol.Batch batch(RemoteProtocol.Stream stream, JSONObject configuration) throws Exception {
        boolean command = stream == RemoteProtocol.Stream.CONFIGURATION;
        JSONObject payload = command ? new JSONObject().put("configuration", configuration) : configuration;
        return new RemoteProtocol.Batch("generation", stream, 0, 1, List.of(new RemoteProtocol.Change(1,
                command ? "desired" : "active", RemoteProtocol.canonical(payload), false, 1000)));
    }

    private static JSONObject configuration() throws Exception {
        JSONObject sections=new JSONObject();
        for(String section:ConfigurationSchema.SECTIONS)sections.put(section,ConfigurationSettingCatalog.defaults(section));
        JSONObject metadata=RemoteConfiguration.currentMetadata("00000000-0000-4000-8000-000000000001",
                "00000000-0000-4000-8000-000000000002","Current configuration",1,1);
        return RemoteConfiguration.fromSections(metadata,sections,new JSONArray(),
                new JSONObject().put("all",false).put("packages",new JSONArray()).put("allowances",new JSONObject()),
                new JSONObject().put("duration",-1).put("minimum",3600000).put("maximum",86400000).put("hidden",false));
    }
}
