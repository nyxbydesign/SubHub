package com.subhub.app.fullaccess;

import android.content.Context;
import com.subhub.app.appmode.AppTimerManager;
import com.subhub.app.people.PersonId;
import com.subhub.app.remote.RemoteConfiguration;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemoteFeaturePolicy;
import com.subhub.app.remote.RemotePersonRepository;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.security.ControllerPinManager;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Shares the existing paired contract editor's scope and authority; never alters Android packages. */
final class FullAccessAppActions {
    private FullAccessAppActions() { }

    record State(boolean all, boolean included, boolean limits, boolean customMinutes, int minutes) { }

    static State read(Context context, PersonId target, String pkg) throws Exception {
        RemoteFeature feature = RemoteFeature.get(context);
        RemoteStore.Peer peer = new RemotePersonRepository(context, feature).peer(target);
        return state(feature, peer, feature.contracts.editing(peer), pkg);
    }

    static State save(Context context, PersonId target, String pkg, State expected, Integer minutes,
            long workspace, BooleanSupplier current) throws Exception {
        RemoteFeature feature = RemoteFeature.get(context);
        RemoteStore.Peer peer = new RemotePersonRepository(context, feature).peer(target);
        JSONObject saved = feature.contracts.saveCurrentEdit(peer, workspace, base -> {
            if (!current.getAsBoolean()) throw new SecurityException("Device Access view closed");
            State latest = state(feature, peer, base, pkg);
            if (!ControllerPinManager.isDomWorkspaceUnlocked() || !expected.equals(latest))
                throw new SecurityException("The app configuration changed");
            JSONObject draft = new JSONObject(base.toString());
            JSONObject apps = draft.getJSONObject("apps");
            if (minutes == null) {
                if (latest.all()) throw new IllegalStateException("All apps are managed");
                Set<String> selected = new TreeSet<>(RemoteConfiguration.selected(base));
                if (latest.included()) selected.remove(pkg);
                else selected.add(pkg);
                apps.put("packages", new JSONArray(selected));
            } else {
                if (!latest.limits() || !(latest.all() || latest.included()) || minutes < 1 || minutes > 1440)
                    throw new SecurityException("App limit editing is unavailable");
                apps.getJSONObject("allowances").put(pkg, minutes);
            }
            return draft;
        });
        feature.kick();
        return state(feature, peer, saved, pkg);
    }

    private static State state(RemoteFeature feature, RemoteStore.Peer peer, JSONObject document, String pkg)
            throws Exception {
        if (!ControllerPinManager.isDomWorkspaceUnlocked() || !FullAccessAppsSource.validPackages(pkg)
                || pkg.indexOf(',') >= 0)
            throw new SecurityException("App controls are unavailable");
        JSONObject apps = document.getJSONObject("apps");
        JSONObject limits = document.getJSONObject("contract").getJSONObject("sections").getJSONObject("limits");
        JSONObject allowances = apps.getJSONObject("allowances");
        return new State(apps.getBoolean("all"), RemoteConfiguration.selected(document).contains(pkg),
                limits.optBoolean(AppTimerManager.KEY_PER_APP_ENABLED)
                        && RemoteFeaturePolicy.remoteAllowed(feature.store, peer, "limits"),
                allowances.has(pkg),
                allowances.optInt(pkg, limits.optInt(AppTimerManager.KEY_PER_APP_MINUTES, 30)));
    }
}
