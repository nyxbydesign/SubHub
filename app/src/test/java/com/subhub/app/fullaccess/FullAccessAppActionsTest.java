package com.subhub.app.fullaccess;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class FullAccessAppActionsTest {
    private static final String APP = "example.newapp";

    @Test public void addIncludesOnceAndEditDoesNotDuplicate() throws Exception {
        JSONObject apps = new JSONObject().put("packages", new JSONArray().put("example.existing"))
                .put("allowances", new JSONObject().put("example.existing", 20));
        FullAccessAppActions.writeLimit(apps,
                new FullAccessAppActions.State(false, false, true, false, 30), APP, 45);
        assertEquals(APP, apps.getJSONArray("packages").getString(1));
        assertEquals(45, apps.getJSONObject("allowances").getInt(APP));

        FullAccessAppActions.writeLimit(apps,
                new FullAccessAppActions.State(false, true, true, true, 45), APP, 60);
        assertEquals(2, apps.getJSONArray("packages").length());
        assertEquals(60, apps.getJSONObject("allowances").getInt(APP));
        assertEquals(20, apps.getJSONObject("allowances").getInt("example.existing"));
    }

    @Test public void addingAnAppLimitNeverAddsItToCensor() throws Exception {
        JSONObject censor = new JSONObject().put("all", false).put("packages", new JSONArray().put("example.reader"));
        JSONObject limits = new JSONObject().put("all", false).put("packages", new JSONArray());
        JSONObject apps = new JSONObject().put("censor", censor).put("timeLimits", limits)
                .put("allowances", new JSONObject());
        FullAccessAppActions.writeLimit(apps, new FullAccessAppActions.State(false, false, true, false, 30), APP, 45);
        assertEquals("example.reader", censor.getJSONArray("packages").getString(0));
        assertEquals(1, censor.getJSONArray("packages").length());
        assertEquals(APP, limits.getJSONArray("packages").getString(0));
        assertEquals(45, apps.getJSONObject("allowances").getInt(APP));
    }

    @Test public void allAppsDoesNotChangeSelectionAndDisabledLimitDoesNotMutate() throws Exception {
        JSONObject apps = new JSONObject().put("packages", new JSONArray()).put("allowances", new JSONObject());
        FullAccessAppActions.writeLimit(apps, new FullAccessAppActions.State(true, false, true, false, 30), APP, 12);
        assertEquals(0, apps.getJSONArray("packages").length());
        assertThrows(SecurityException.class, () -> FullAccessAppActions.writeLimit(apps,
                new FullAccessAppActions.State(false, false, false, false, 30), "example.denied", 12));
        assertEquals(0, apps.getJSONArray("packages").length());
        assertEquals(1, apps.getJSONObject("allowances").length());
    }
}
