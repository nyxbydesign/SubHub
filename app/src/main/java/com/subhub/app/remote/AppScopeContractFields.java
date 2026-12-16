package com.subhub.app.remote;

import com.subhub.app.appmode.AppFeatureScopes;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;

/** Negotiated Censor and Time Limits scopes. The legacy shape only has one shared scope. */
public final class AppScopeContractFields {
    public static final String VERSION = "app_scopes_version";
    static final String WIRE_VERSION = "appScopesVersion";
    static final String UPDATE_REQUIRED = "Update the paired app to edit Censor or Time Limits apps";
    public static final String CENSOR = "censor";
    public static final String TIME_LIMITS = "timeLimits";

    private AppScopeContractFields() { }

    static final class UpdateRequired extends SecurityException {
        UpdateRequired() { super(UPDATE_REQUIRED); }
    }

    public static boolean capability(RemoteStore store, RemoteStore.Peer peer) {
        return "1".equals(store.metadata(peer.identity, peer.generation, VERSION, "0"));
    }

    public static boolean scoped(JSONObject configuration) throws JSONException {
        JSONObject apps = configuration.getJSONObject("apps");
        return apps.has(CENSOR) || apps.has(TIME_LIMITS);
    }

    static void validate(JSONObject apps) throws JSONException {
        if (apps.has(CENSOR) || apps.has(TIME_LIMITS)) {
            RemoteConfiguration.keys(apps, CENSOR, TIME_LIMITS, "allowances");
            parseScope(apps.getJSONObject(CENSOR), true);
            parseScope(apps.getJSONObject(TIME_LIMITS), true);
        } else {
            RemoteConfiguration.keys(apps, "all", "packages", "allowances");
            parseScope(apps, false);
        }
    }

    private static AppFeatureScopes.Scope parseScope(JSONObject value, boolean nested) throws JSONException {
        if (nested) RemoteConfiguration.keys(value, "all", "packages");
        if (!(value.get("all") instanceof Boolean)) throw new IllegalArgumentException("Invalid app scope");
        JSONArray packages = value.getJSONArray("packages");
        if (packages.length() > 512) throw new IllegalArgumentException("Too many selected apps");
        Set<String> selected = new LinkedHashSet<>();
        for (int index = 0; index < packages.length(); index++) {
            if (!(packages.get(index) instanceof String name))
                throw new IllegalArgumentException("Invalid app identity");
            if (!selected.add(RemoteConfiguration.packageName(name)))
                throw new IllegalArgumentException("Duplicate app selection");
        }
        return new AppFeatureScopes.Scope(value.getBoolean("all"), selected);
    }

    public static AppFeatureScopes.Scope censor(JSONObject configuration) throws JSONException {
        return scope(configuration, CENSOR);
    }

    public static AppFeatureScopes.Scope timeLimits(JSONObject configuration) throws JSONException {
        return scope(configuration, TIME_LIMITS);
    }

    private static AppFeatureScopes.Scope scope(JSONObject configuration, String key) throws JSONException {
        JSONObject apps = configuration.getJSONObject("apps");
        return scoped(configuration) ? parseScope(apps.getJSONObject(key), true) : parseScope(apps, false);
    }

    private static JSONObject encodeScope(AppFeatureScopes.Scope scope) throws JSONException {
        return new JSONObject().put("all", scope.all())
                .put("packages", new JSONArray(new TreeSet<>(scope.selected())));
    }

    public static JSONObject apps(AppFeatureScopes.Scope censor, AppFeatureScopes.Scope timeLimits,
            JSONObject allowances) throws JSONException {
        return new JSONObject().put(CENSOR, encodeScope(censor)).put(TIME_LIMITS, encodeScope(timeLimits))
                .put("allowances", allowances);
    }

    static JSONObject withScopes(JSONObject configuration, AppFeatureScopes.Scope censor,
            AppFeatureScopes.Scope timeLimits) throws JSONException {
        JSONObject copy = new JSONObject(configuration.toString());
        JSONObject allowances = copy.getJSONObject("apps").getJSONObject("allowances");
        return copy.put("apps", apps(censor, timeLimits, allowances));
    }

    static JSONObject normalized(JSONObject configuration) throws JSONException {
        return withScopes(configuration, censor(configuration), timeLimits(configuration));
    }

    static boolean sameScopes(JSONObject a, JSONObject b) throws JSONException {
        return censor(a).equals(censor(b)) && timeLimits(a).equals(timeLimits(b));
    }

    /**
     * An old Dom can read the common coverage and edit unrelated settings. Its command must
     * return that same projection, never replacing either scope on an upgraded Sub.
     */
    static JSONObject forPeer(JSONObject configuration, boolean supported, boolean editing) throws JSONException {
        if (supported) return normalized(configuration);
        AppFeatureScopes.Scope censor = censor(configuration), timeLimits = timeLimits(configuration);
        if (editing && !censor.equals(timeLimits)) throw new UpdateRequired();
        JSONObject copy = new JSONObject(configuration.toString());
        JSONObject allowances = copy.getJSONObject("apps").getJSONObject("allowances");
        return copy.put("apps", encodeScope(common(censor, timeLimits)).put("allowances", allowances));
    }

    private static AppFeatureScopes.Scope common(AppFeatureScopes.Scope first, AppFeatureScopes.Scope second) {
        if (first.equals(second)) return first;
        if (first.all() && !second.all()) return second;
        if (!first.all() && second.all()) return first;
        Set<String> shared = new LinkedHashSet<>(first.selected());
        shared.retainAll(second.selected());
        return new AppFeatureScopes.Scope(first.all() && second.all(), shared);
    }

    static JSONObject retainScopesOnLegacyEdit(JSONObject document, JSONObject previous,
            AppFeatureScopes.Scope censor, AppFeatureScopes.Scope timeLimits) throws JSONException {
        AppFeatureScopes.Scope advertised = previous == null || previous.optJSONObject("apps") == null
                ? common(censor, timeLimits)
                : common(censor(previous), timeLimits(previous));
        if (!advertised.equals(censor(document))) throw new UpdateRequired();
        return withScopes(document, censor, timeLimits);
    }

    static boolean requiredByBatch(RemoteProtocol.Batch batch) throws JSONException {
        if (batch.stream != RemoteProtocol.Stream.BASELINE && batch.stream != RemoteProtocol.Stream.CONFIGURATION)
            return false;
        for (RemoteProtocol.Change change : batch.changes) {
            if (change.deleted) continue;
            JSONObject payload = new JSONObject(change.body);
            JSONObject configuration = batch.stream == RemoteProtocol.Stream.BASELINE
                    ? payload : payload.optJSONObject("configuration");
            if (configuration != null && configuration.optJSONObject("apps") != null && scoped(configuration))
                return true;
        }
        return false;
    }
}
