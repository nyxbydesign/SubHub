package com.subhub.app.remote;

import android.content.Context;
import android.content.SharedPreferences;
import com.subhub.app.appmode.AppFeatureScopes;
import com.subhub.app.configuration.ConfigurationSchema;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.SettingsRepository;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Full snapshots must preserve every feature the receiving Sub has opted out of. */
public final class RemoteFeaturePolicy {
    private RemoteFeaturePolicy() { }
    public static void requireAllowed(Context context, JSONObject proposed, JSONObject previous) throws Exception {
        JSONObject sections = proposed.getJSONObject("contract").getJSONObject("sections");
        SharedPreferences main = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, Context.MODE_PRIVATE);
        for (String feature : SubFeaturePolicy.FEATURES) {
            if (SubFeaturePolicy.chosen(context, feature)) continue;
            JSONObject current = ConfigurationSchema.captureSection(context, feature);
            JSONObject requested = sections.getJSONObject(feature);
            if ("censor".equals(feature)) {
                // Older peers can echo a stale flag. Phrase collections remain fully consent-checked.
                current.remove(SettingsRepository.KEY_SHOW_TEXT);
                requested = new JSONObject(requested.toString());
                requested.remove(SettingsRepository.KEY_SHOW_TEXT);
            }
            if (!RemoteProtocol.canonical(current).equals(RemoteProtocol.canonical(requested)))
                throw new SecurityException("Feature disabled by Sub");
            if ("censor".equals(feature) || "subliminal".equals(feature)) {
                String key = "censor".equals(feature) ? "module_censor_enabled" : "module_subliminal_enabled";
                JSONObject modules = ConfigurationSchema.captureSection(context, "modules");
                if (!modules.get(key).equals(sections.getJSONObject("modules").get(key)))
                    throw new SecurityException("Feature disabled by Sub");
            }
            if ("censor".equals(feature)
                    && !AppFeatureScopes.censor(main).equals(AppScopeContractFields.censor(proposed)))
                throw new SecurityException("Feature disabled by Sub");
            if ("limits".equals(feature)) {
                if (!AppFeatureScopes.timeLimits(main).equals(AppScopeContractFields.timeLimits(proposed)))
                    throw new SecurityException("Feature disabled by Sub");
                JSONObject currentApps = previous == null ? new JSONObject() : previous.getJSONObject("apps");
                if (!RemoteProtocol.canonical(currentApps.optJSONObject("allowances") == null ? new JSONObject() : currentApps.getJSONObject("allowances"))
                        .equals(RemoteProtocol.canonical(proposed.getJSONObject("apps").getJSONObject("allowances"))))
                    throw new SecurityException("Feature disabled by Sub");
            }
            if (("censor".equals(feature) || "popup".equals(feature))
                    && !assets(previous, feature).equals(assets(proposed, feature)))
                throw new SecurityException("Feature disabled by Sub");
        }
    }
    private static List<String> assets(JSONObject doc, String feature) throws Exception {
        List<String> result = new ArrayList<>();
        if (doc == null) return result;
        JSONArray refs = doc.getJSONObject("contract").getJSONArray("assets");
        for (int index = 0; index < refs.length(); index++) {
            JSONObject ref = refs.getJSONObject(index);
            if (ref.getString("path").startsWith("assets/" + feature + "/")) result.add(RemoteProtocol.canonical(ref));
        }
        Collections.sort(result);
        return result;
    }
    public static boolean remoteAllowed(RemoteStore store, RemoteStore.Peer peer, String section) {
        if (GagContractFields.SECTION.equals(section)) return GagContractFields.supported(store, peer);
        JSONObject runtime = store.mirrored(peer.identity, peer.generation, RemoteProtocol.Stream.RUNTIME, "current");
        if (runtime == null || !runtime.has("featureConsent")) return true;
        JSONObject consent = runtime.optJSONObject("featureConsent");
        if (consent == null) return false;
        if ("atmosphere".equals(section)) return consent.optBoolean("subliminal", false)
                || consent.optBoolean("popup", false) || GagContractFields.supported(store, peer);
        return !SubFeaturePolicy.FEATURES.contains(section) || consent.optBoolean(section, false);
    }
}
