package com.subhub.app.remote;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.action.ViewActions.swipeUp;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withTagValue;
import static com.subhub.app.NativeUiActions.revealAboveNavigation;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.*;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.*;
import android.graphics.Rect;
import android.net.Uri;
import android.provider.MediaStore;
import android.view.*;
import android.widget.*;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.Until;
import com.subhub.app.R;
import com.subhub.app.appmode.AppModeActivity;
import com.subhub.app.atmosphere.AtmosphereActivity;
import com.subhub.app.configuration.FeatureEditorSession;
import com.subhub.app.people.*;
import com.subhub.app.popup.PopupStormActivity;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.settings.SettingsActivity;
import com.subhub.app.stats.StatsActivity;
import com.subhub.app.subliminal.SubliminalSettingsActivity;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(AndroidJUnit4.class)
public class RemoteEditorAndroidTest {
    @Rule public final org.junit.rules.RuleChain fixtures = org.junit.rules.RuleChain
            .outerRule(new com.subhub.app.security.KeyholderPresentationAndroidTest.IntegrationFixture())
            .around(new com.subhub.app.UiAutomationStateRule());
    private Context context;private RemoteFeature feature,previous;private RemoteStore source;private RemoteStore.Peer peer;private String database,generation;private java.lang.reflect.Field singleton;
    @Before public void setup()throws Exception {
        context=InstrumentationRegistry.getInstrumentation().getTargetContext();UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        assertTrue(context.getSharedPreferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME,0).edit()
                .putString(com.subhub.app.security.DeviceRolePreferences.KEY_MODE,com.subhub.app.security.DeviceRolePreferences.Mode.BOTH.name()).commit());
        assertTrue(ControllerPinManager.setPin(context,"2468"));
        assertTrue(ControllerPinManager.verify(context,"2468"));ControllerPinManager.enterDomMode();
        database="editor-"+UUID.randomUUID();feature=new RemoteFeature(context,new RemoteStore(context,database+".db"));source=new RemoteStore(context,database+"source.db");
        char[] a=new char[64],b=new char[64];Arrays.fill(a,'a');Arrays.fill(b,'b');String dom=new String(a),sub=new String(b);
        PairingInvite invite=PairingInvite.create(dom,"ticket",1000);generation=invite.id;TimedPairingFixture.activeDom(feature.store, invite, sub, "Fixture Sub");TimedPairingFixture.activeSub(source, invite, sub, "Dom");peer=feature.store.peer(sub,generation);
        JSONObject doc=RemoteConfigurationAndroidTest.configuration();doc.getJSONObject("apps").getJSONArray("packages").put("com.android.settings");doc.getJSONObject("apps").getJSONObject("allowances").put("com.android.settings",37);
        source.publish(dom,generation,RemoteProtocol.Stream.BASELINE,"active",doc,false,1);feature.store.receive(sub,source.nextBatch(dom,generation,RemoteProtocol.Stream.BASELINE));
        source.publish(dom,generation,RemoteProtocol.Stream.APP_CATALOG,"com.android.settings",new JSONObject().put("label","Settings"),false,1);feature.store.receive(sub,source.nextBatch(dom,generation,RemoteProtocol.Stream.APP_CATALOG));
        singleton=RemoteFeature.class.getDeclaredField("instance");singleton.setAccessible(true);previous=(RemoteFeature)singleton.get(null);singleton.set(null,feature);
    }
    @After public void cleanup()throws Exception {singleton.set(null,previous);feature.shutdownForTest();source.close();context.deleteDatabase(database+".db");context.deleteDatabase(database+"source.db");File assets=new File(context.getNoBackupFilesDir(),"remote-assets/"+peer.identity+"/"+generation);if(assets.isDirectory())try(java.util.stream.Stream<java.nio.file.Path> paths=java.nio.file.Files.walk(assets.toPath())){for(java.nio.file.Path path:paths.sorted(Comparator.reverseOrder()).toArray(java.nio.file.Path[]::new))java.nio.file.Files.delete(path);}ControllerPinManager.enterSubMode();}
    @Test @SdkSuppress(minSdkVersion = 29)
    public void pairedAppsNavigationSelectsAnAppAndPreservesTheExistingAllowance() throws Exception {
        String addedPackage = "com.example.fixture.browser";
        String dom = source.peers(false).get(0).identity;
        feature.store.putMetadata(peer.identity, generation, AppScopeContractFields.VERSION, "1");
        JSONObject baseline = RemoteConfigurationAndroidTest.configuration();
        JSONObject scopes = baseline.getJSONObject("apps");
        scopes.remove("all");
        scopes.remove("packages");
        JSONObject selected = new JSONObject().put("all", false)
                .put("packages", new JSONArray(List.of("com.android.settings")));
        scopes.put("censor", selected).put("timeLimits", new JSONObject(selected.toString()));
        scopes.getJSONObject("allowances").put("com.android.settings", 37);
        source.publish(dom, generation, RemoteProtocol.Stream.BASELINE, "active", baseline, false, 2);
        feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.BASELINE));
        source.publish(dom, generation, RemoteProtocol.Stream.APP_CATALOG, addedPackage,
                new JSONObject().put("label", "Fixture Browser"), false, 2);
        feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.APP_CATALOG));
        People.installRemoteRepository(new RemotePersonRepository(context, feature));
        People.installRemoteAuthority(feature::controlsLocal);
        People.installConnectionUi(new RemoteUi());
        String person = RemotePersonRepository.id(peer).value();
        SharedPreferences local = context.getSharedPreferences(
                com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME, 0);
        Map<String, ?> before = new HashMap<>(local.getAll());
        Instrumentation instrument = InstrumentationRegistry.getInstrumentation();
        Intent profile = new Intent(context, PersonActivity.class).putExtra(PersonRoutes.EXTRA_PERSON_ID, person);
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(profile)) {
            tapPairedProfileAction(page, "person_tab:contracts");
            Instrumentation.ActivityMonitor monitor =
                    instrument.addMonitor(LocalAppsActivity.class.getName(), null, false);
            LocalAppsActivity apps = null;
            try {
                tapPairedProfileAction(page, "person_apps");
                apps = (LocalAppsActivity) monitor.waitForActivityWithTimeout(5_000);
                assertNotNull("Paired Contract must open the shared Apps editor", apps);
                assertEquals(person, PersonRoutes.requireId(apps.getIntent()).value());
                LocalAppsActivity editor = apps;
                AtomicReference<CheckBox> choice = new AtomicReference<>();
                await(() -> {
                    instrument.runOnMainSync(() -> choice.set(editor.getWindow().getDecorView()
                            .findViewWithTag("included:" + addedPackage)));
                    return choice.get() != null;
                });
                instrument.runOnMainSync(() -> {
                    View panel = editor.findViewById(R.id.person_apps_panel);
                    assertEquals("person_apps:" + person, panel.getTag());
                    assertEquals(context.getString(R.string.person_apps_title),
                            ((TextView) editor.findViewById(R.id.primary_header_title)).getText().toString());
                    assertTrue(((CheckBox) panel.findViewWithTag("included:com.android.settings")).isChecked());
                    assertFalse(choice.get().isChecked());
                    assertTrue(choice.get().isEnabled());
                    View body = editor.findViewById(R.id.role_page_body);
                    assertNull(find(body, "Import contract"));
                    assertNull(body.findViewById(R.id.button_add_censor_images));
                    assertNull(find(body, context.getString(
                            com.subhub.app.configuration.ConfigurationSettingCatalog.field("modules", "module_censor_enabled").label)));
                });
                inspectLayout(editor, "paired-apps");
                assertNull(feature.store.latestCommand(peer.identity, generation));
                onView(withTagValue(is("included:" + addedPackage))).perform(revealAboveNavigation(), click());
                await(() -> feature.store.latestCommand(peer.identity, generation) != null);
            } finally {
                instrument.removeMonitor(monitor);
                if (apps != null) instrument.runOnMainSync(apps::finish);
            }
        }
        RemoteStore.Command command = feature.store.latestCommand(peer.identity, generation);
        JSONObject configuration = new JSONObject(command.body).getJSONObject("configuration");
        JSONObject savedApps = configuration.getJSONObject("apps");
        assertEquals(RemoteStore.CommandState.QUEUED, command.state);
        assertEquals(Set.of("com.android.settings", addedPackage),
                AppScopeContractFields.censor(configuration).selected());
        assertEquals(Set.of("com.android.settings"), AppScopeContractFields.timeLimits(configuration).selected());
        assertEquals(37, savedApps.getJSONObject("allowances").getInt("com.android.settings"));
        assertFalse(AppScopeContractFields.censor(configuration).all());
        assertFalse(AppScopeContractFields.timeLimits(configuration).all());
        assertEquals(before, local.getAll());
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void pairedCensorDropdownScrollsToAppsBelowItsHeightCapAndSavesTheSelection() throws Exception {
        String dom = source.peers(false).get(0).identity;
        feature.store.putMetadata(peer.identity, generation, AppScopeContractFields.VERSION, "1");
        JSONObject baseline = RemoteConfigurationAndroidTest.configuration();
        JSONObject scopes = baseline.getJSONObject("apps");
        scopes.remove("all");
        scopes.remove("packages");
        JSONObject selected = new JSONObject().put("all", false)
                .put("packages", new JSONArray(List.of("com.android.settings")));
        scopes.put("censor", selected).put("timeLimits", new JSONObject(selected.toString()));
        source.publish(dom, generation, RemoteProtocol.Stream.BASELINE, "active", baseline, false, 2);
        feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.BASELINE));
        String packagePrefix = "com.example.fixture.app";
        for (int index = 1; index <= 8; index++)
            source.publish(dom, generation, RemoteProtocol.Stream.APP_CATALOG, packagePrefix + index,
                    new JSONObject().put("label", "Test app " + index), false, 2);
        feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.APP_CATALOG));
        SharedPreferences local = context.getSharedPreferences(
                com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME, 0);
        Map<String, ?> before = new HashMap<>(local.getAll());
        String lastApp = packagePrefix + "8";
        try (ActivityScenario<SettingsActivity> page = ActivityScenario.launch(pairedIntent(SettingsActivity.class))) {
            onView(withTagValue(is("censor_apps_settings"))).perform(revealAboveNavigation(), click());
            await(() -> {
                AtomicReference<Boolean> ready = new AtomicReference<>(false);
                page.onActivity(editor -> {
                    ListView list = editor.findViewById(R.id.app_list);
                    ready.set(list.getCount() == 9 && list.getHeight() > 0 && list.canScrollVertically(1));
                });
                return ready.get();
            });
            page.onActivity(editor -> {
                ListView list = editor.findViewById(R.id.app_list);
                assertTrue(list.getHeight() <= PersonUi.dp(editor, 336));
                assertNull(list.findViewWithTag("included:" + lastApp));
            });
            assertNull(feature.store.latestCommand(peer.identity, generation));
            onView(withId(R.id.app_list)).perform(revealAboveNavigation(), swipeUp());
            onView(withTagValue(is("included:" + lastApp))).perform(revealAboveNavigation(), click());
            await(() -> feature.store.latestCommand(peer.identity, generation) != null);
        }
        RemoteStore.Command command = feature.store.latestCommand(peer.identity, generation);
        JSONObject saved = new JSONObject(command.body).getJSONObject("configuration");
        assertEquals(Set.of("com.android.settings", lastApp), AppScopeContractFields.censor(saved).selected());
        assertEquals(Set.of("com.android.settings"), AppScopeContractFields.timeLimits(saved).selected());
        assertEquals(before, local.getAll());
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void pairedContractKeepsManageAppsAboveAnExpandablePreview() throws Exception {
        String dom = source.peers(false).get(0).identity;
        JSONObject doc = RemoteConfigurationAndroidTest.configuration();
        JSONArray apps = doc.getJSONObject("apps").getJSONArray("packages");
        for (int index = 1; index <= 6; index++) apps.put("com.example.fixture.app" + index);
        source.publish(dom, generation, RemoteProtocol.Stream.BASELINE, "active", doc, false, 2);
        feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.BASELINE));
        People.installRemoteRepository(new RemotePersonRepository(context, feature));
        People.installRemoteAuthority(feature::controlsLocal);
        People.installConnectionUi(new RemoteUi());
        Intent route = new Intent(context, PersonActivity.class)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID, RemotePersonRepository.id(peer).value())
                .putExtra("person_section", "contracts");
        try (ActivityScenario<PersonActivity> page = ActivityScenario.launch(route)) {
            await(() -> {
                AtomicReference<Boolean> ready = new AtomicReference<>();
                page.onActivity(a -> ready.set(a.hasWindowFocus() && a.findViewById(android.R.id.content)
                        .findViewWithTag("person_contract_apps_disclosure") != null));
                return ready.get();
            });
            checkContractAppPreview(page, 3);
            tapPairedProfileAction(page, "person_contract_apps_disclosure");
            checkContractAppPreview(page, 6);
            page.recreate();
            await(() -> {
                AtomicReference<Boolean> ready = new AtomicReference<>();
                page.onActivity(a -> ready.set(a.hasWindowFocus() && a.findViewById(android.R.id.content)
                        .findViewWithTag("person_contract_apps_disclosure") != null));
                return ready.get();
            });
            checkContractAppPreview(page, 6);
            tapPairedProfileAction(page, "person_contract_apps_disclosure");
            checkContractAppPreview(page, 3);
            assertNull(feature.store.latestCommand(peer.identity, generation));
        }
    }

    private void checkContractAppPreview(ActivityScenario<PersonActivity> page, int visible) {
        page.onActivity(a -> {
            View root = a.findViewById(android.R.id.content);
            LinearLayout scope = root.findViewWithTag("person_contract_scope");
            LinearLayout rows = root.findViewWithTag("person_contract_app_rows");
            View allowedFeatures = root.findViewWithTag("person_allowed_features");
            View manage = scope.findViewWithTag("person_apps");
            LinearLayout contract = (LinearLayout) scope.getParent();
            assertNotNull(allowedFeatures);
            LinearLayout body = (LinearLayout) contract.getParent();
            View permissions = (View) allowedFeatures.getParent();
            assertSame(body, permissions.getParent());
            assertTrue(body.indexOfChild(contract) < body.indexOfChild(permissions));
            assertTrue(manage.isClickable());
            assertTrue(scope.indexOfChild(manage) < scope.indexOfChild(rows));
            for (int index = 1; index <= 6; index++) {
                View icon = rows.findViewWithTag("contract_app_icon:com.example.fixture.app" + index);
                if (index <= visible) assertNotNull(icon); else assertNull(icon);
            }
        });
    }

    private void tapPairedProfileAction(ActivityScenario<PersonActivity> page, String tag) throws Exception {
        try {
            await(() -> {
                AtomicReference<Boolean> ready = new AtomicReference<>(false);
                page.onActivity(activity -> {
                    View root = activity.getWindow().getDecorView();
                    View action = root.findViewWithTag(tag);
                    ready.set(activity.hasWindowFocus() && action != null && action.isShown()
                            && action.isEnabled() && action.isClickable()
                            && action.isLaidOut() && !root.isLayoutRequested());
                });
                return ready.get();
            });
            onView(withTagValue(is(tag))).perform(revealAboveNavigation(), click());
        } catch (Exception | AssertionError failure) {
            try {
                File directory = new File(context.getFilesDir(), "remote-editor-failures");
                assertTrue(directory.isDirectory() || directory.mkdirs());
                String name = tag.replace(':', '-');
                UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
                assertTrue(device.takeScreenshot(new File(directory, name + ".png")));
                device.dumpWindowHierarchy(new File(directory, name + ".xml"));
            } catch (Exception | AssertionError captureFailure) {
                failure.addSuppressed(captureFailure);
            }
            throw new AssertionError("Could not tap paired profile action " + tag, failure);
        }
    }
    @Test public void rapidInputCoalescesAndClosingFlushesTheLastValidEdit() throws Exception {
        try (ActivityScenario<AppModeActivity> page = openPairedLimits()) {
            waitForAllowance(page);
            page.onActivity(activity -> {
                EditText input = allowanceEditor(activity);
                input.setText("5");
                input.setText("53");
            });
            page.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
            await(() -> feature.store.latestCommand(peer.identity, generation) != null);
            RemoteStore.Command command = feature.store.latestCommand(peer.identity, generation);
            assertEquals(1, command.revision);
            assertEquals(53, configuredAllowance(new JSONObject(command.body).getJSONObject("configuration")));
        }
    }

    @Test public void newerEditsRemainVisibleAndDurableWhileFirstCommandIsPending() throws Exception {
        try (ActivityScenario<AppModeActivity> page = openPairedLimits()) {
            waitForAllowance(page);
            page.onActivity(activity -> allowanceEditor(activity).setText("42"));
            await(() -> feature.store.latestCommand(peer.identity, generation) != null);
            page.onActivity(activity -> allowanceEditor(activity).setText("53"));
            await(() -> configuredAllowance(feature.contracts.editing(peer)) == 53);
            assertEquals(1, feature.store.latestCommand(peer.identity, generation).revision);
            page.recreate();
            waitForAllowance(page);
            page.onActivity(activity -> assertEquals("53", allowanceEditor(activity).getText().toString()));
        }
    }

    @Test public void automaticSaveRetainsTheFocusedEditorAndCursor() throws Exception {
        try (ActivityScenario<AppModeActivity> page = openPairedLimits()) {
            waitForAllowance(page);
            AtomicReference<EditText> original = new AtomicReference<>();
            page.onActivity(activity -> {
                EditText input = allowanceEditor(activity);
                original.set(input);
                assertTrue(input.requestFocus());
                input.setText("53");
                input.setSelection(1);
            });
            await(() -> feature.store.latestCommand(peer.identity, generation) != null);
            page.onActivity(activity -> {
                assertSame(original.get(), allowanceEditor(activity));
                assertTrue(original.get().hasFocus());
                assertEquals(1, original.get().getSelectionStart());
                assertEquals("53", original.get().getText().toString());
            });
        }
    }

    private ActivityScenario<AppModeActivity> openPairedLimits() throws Exception {
        JSONObject baseline = feature.contracts.current(peer);
        baseline.getJSONObject("contract").getJSONObject("sections").getJSONObject("limits")
                .put("app_timer_per_app_enabled", true);
        String dom = source.peers(false).get(0).identity;
        source.publish(dom, generation, RemoteProtocol.Stream.BASELINE, "active", baseline, false, 2);
        feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.BASELINE));
        return ActivityScenario.launch(pairedIntent(AppModeActivity.class));
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void capturePairedLimitsWithTwoDailyAllowances() throws Exception {
        Map<String, Integer> allowances = new LinkedHashMap<>();
        allowances.put("com.android.chrome", 20);
        allowances.put("com.android.vending", 10);
        JSONObject baseline = feature.contracts.current(peer);
        JSONObject apps = baseline.getJSONObject("apps");
        apps.put("packages", new JSONArray(allowances.keySet()));
        apps.put("allowances", new JSONObject(allowances));
        JSONObject limits = baseline.getJSONObject("contract").getJSONObject("sections").getJSONObject("limits");
        limits.put("app_timer_per_app_enabled", true);
        limits.put("app_timer_total_enabled", false);
        String dom = source.peers(false).get(0).identity;
        Map<String, String> labels = new LinkedHashMap<>();
        android.content.pm.PackageManager packages = context.getPackageManager();
        for (String app : allowances.keySet()) {
            String label = packages.getApplicationLabel(packages.getApplicationInfo(app, 0)).toString();
            labels.put(app, label);
            source.publish(dom, generation, RemoteProtocol.Stream.APP_CATALOG, app,
                    new JSONObject().put("label", label), false, 2);
        }
        feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.APP_CATALOG));
        source.publish(dom, generation, RemoteProtocol.Stream.BASELINE, "active", baseline, false, 2);
        feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.BASELINE));
        try (ActivityScenario<AppModeActivity> page = ActivityScenario.launch(pairedIntent(AppModeActivity.class))) {
            await(() -> {
                AtomicReference<Boolean> ready = new AtomicReference<>(false);
                page.onActivity(activity -> {
                    View root = activity.getWindow().getDecorView();
                    ready.set(labels.entrySet().stream().allMatch(app -> {
                        EditText input = root.findViewWithTag("limit:" + app.getKey());
                        return input != null && activity.getString(R.string.app_timer_allowance_accessibility,
                                app.getValue()).contentEquals(input.getContentDescription());
                    }));
                });
                return ready.get();
            });
            onView(withId(R.id.per_app_allowances_list)).perform(revealAboveNavigation());
            page.onActivity(activity -> {
                ViewGroup rows = activity.findViewById(R.id.per_app_allowances_list);
                assertEquals("Two allowance rows and their separator", 3, rows.getChildCount());
                for (Map.Entry<String, Integer> app : allowances.entrySet()) {
                    EditText input = rows.findViewWithTag("limit:" + app.getKey());
                    assertTrue(input.isShown());
                    assertEquals(app.getValue().toString(), input.getText().toString());
                }
            });
            inspectLayout(page, "dom-limits");
        }
    }

    private Intent pairedIntent(Class<? extends Activity> destination) {
        return new Intent(context, destination)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID, RemotePersonRepository.id(peer).value());
    }

    private static EditText allowanceEditor(AppModeActivity activity) {
        return activity.getWindow().getDecorView().findViewWithTag("limit:com.android.settings");
    }

    private void waitForAllowance(ActivityScenario<AppModeActivity> page) throws Exception {
        await(() -> {
            AtomicReference<Boolean> ready = new AtomicReference<>(false);
            page.onActivity(activity -> {
                EditText input = allowanceEditor(activity);
                ready.set(FeatureEditorSession.remote(activity) && input != null && input.isEnabled());
            });
            return ready.get();
        });
    }

    private static int configuredAllowance(JSONObject configuration) throws JSONException {
        return configuration.getJSONObject("apps").getJSONObject("allowances").getInt("com.android.settings");
    }

    @Test public void atmosphereRouteOpensSubliminalAndRoleLossClosesEditor() throws Exception {
        try (ActivityScenario<AtmosphereActivity> page = ActivityScenario.launch(pairedIntent(AtmosphereActivity.class))) {
            AtomicReference<View> whispers = new AtomicReference<>();
            page.onActivity(activity -> whispers.set(activity.findViewById(R.id.whispers_card)));
            tapView(whispers.get());
            await(() -> {
                AtomicReference<Boolean> visible = new AtomicReference<>(false);
                page.onActivity(activity -> {
                    View toggle = activity.findViewById(R.id.switch_whispers);
                    visible.set(toggle != null && toggle.isShown());
                });
                return visible.get();
            });
            page.onActivity(activity -> {
                assertTrue(FeatureEditorSession.remote(activity));
                assertEquals(RemotePersonRepository.id(peer), PersonRoutes.requireId(activity.getIntent()));
            });
            page.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
            ControllerPinManager.enterSubMode();
            page.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
            await(() -> page.getState() == androidx.lifecycle.Lifecycle.State.DESTROYED);
            assertNull(feature.store.latestCommand(peer.identity, generation));
        }
    }
    @Test public void pairedCensorSettingsOmitPeerAppsAndPopupActions() {
        try (ActivityScenario<SettingsActivity> page = ActivityScenario.launch(pairedIntent(SettingsActivity.class))) {
            page.onActivity(activity -> {
                assertTrue(FeatureEditorSession.remote(activity));
                assertNotNull(activity.findViewById(R.id.button_add_censor_images));
                assertNull(activity.findViewById(R.id.button_add_folder));
                assertNull(activity.findViewById(R.id.person_apps_panel));
            });
        }
    }
    @Test @SdkSuppress(minSdkVersion = 29)
    public void removingCensorArtworkPreservesPopupArtworkAndPendingPickerGroup() throws Exception {
        byte[] bytes = artworkFixture(0xffd19bff);
        String hash = RemoteProtocol.sha256(bytes);
        RemoteContracts.ingest(feature.contracts.assets(peer), hash, bytes.length, new ByteArrayInputStream(bytes));
        JSONObject document = feature.contracts.current(peer);
        JSONObject contract = document.getJSONObject("contract");
        contract.getJSONObject("sections").getJSONObject("censor").put("censor_type", "custom");
        JSONArray assets = contract.getJSONArray("assets");
        for (String group : List.of("censor", "popup")) {
            assets.put(new JSONObject().put("path", "assets/" + group + "/fixture.png")
                    .put("hash", hash).put("length", bytes.length));
        }
        String dom = source.peers(false).get(0).identity;
        source.publish(dom, generation, RemoteProtocol.Stream.BASELINE, "active", document, false, 2);
        feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.BASELINE));
        try (ActivityScenario<SettingsActivity> page = ActivityScenario.launch(pairedIntent(SettingsActivity.class))) {
            onView(withId(R.id.button_appearance_details)).perform(scrollTo(), click());
            AtomicReference<View> delete = new AtomicReference<>();
            await(() -> {
                page.onActivity(activity -> {
                    View row = activity.findViewById(R.id.censor_images_list)
                            .findViewWithTag("censor-image:assets/censor/fixture.png");
                    delete.set(row == null ? null : find(row, context.getString(R.string.delete)));
                });
                return delete.get() != null && delete.get().isEnabled();
            });
            tapView(delete.get());
            await(() -> feature.store.latestCommand(peer.identity, generation) != null);
            JSONArray kept = latestArtworkCommand();
            assertEquals(1, kept.length());
            assertEquals("assets/popup/fixture.png", kept.getJSONObject(0).getString("path"));
        }
        importPopupArtworkAcrossRecreation();
    }

    private void importPopupArtworkAcrossRecreation() throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 29) throw new AssertionError("Requires API 29");
        RemoteStore.Command pending = feature.store.latestCommand(peer.identity, generation);
        assertNotNull(pending);
        assertTrue(pending.pending());
        byte[] bytes = artworkFixture(0xff20304b);
        String hash = RemoteProtocol.sha256(bytes);
        String name = database + ".png";
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, "image/png");
        values.put(MediaStore.Downloads.RELATIVE_PATH, "Download/");
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        ContentResolver resolver = context.getApplicationContext().getContentResolver();
        Uri image = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        assertNotNull(image);
        try (AutoCloseable cleanup = () -> assertEquals(1, resolver.delete(image, null, null))) {
            try (OutputStream output = resolver.openOutputStream(image)) {
                assertNotNull(output);
                output.write(bytes);
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            assertEquals(1, resolver.update(image, values, null, null));
            Instrumentation instrument = InstrumentationRegistry.getInstrumentation();
            UiDevice device = UiDevice.getInstance(instrument);
            try (ActivityScenario<AtmosphereActivity> page = ActivityScenario.launch(pairedIntent(AtmosphereActivity.class))) {
                AtomicReference<AtmosphereActivity> original = new AtomicReference<>();
                AtomicReference<View> target = new AtomicReference<>();
                page.onActivity(activity -> {
                    original.set(activity);
                    target.set(activity.findViewById(R.id.popup_storm_card));
                });
                tapView(target.get());
                page.onActivity(activity -> target.set(activity.findViewById(R.id.button_add_folder)));
                tapView(target.get());
                assertTrue(device.wait(Until.hasObject(By.desc("Show roots")), 10_000));
                instrument.runOnMainSync(() -> original.get().recreate());
                instrument.waitForIdleSync();
                device.findObject(By.desc("Show roots")).click();
                BySelector downloads = By.res("android:id/title").text("Downloads");
                assertTrue("Downloads root is missing", device.wait(Until.hasObject(downloads), 10_000));
                device.findObject(downloads).click();
                assertTrue(device.wait(Until.gone(By.text("Open from")), 10_000));
                BySelector tile = By.descStartsWith(name + ", ");
                assertTrue("Synthetic image is missing from Downloads", device.wait(Until.hasObject(tile), 15_000));
                String picker = device.getCurrentPackageName();
                assertTrue("Unexpected document picker " + picker,
                        "com.google.android.documentsui".equals(picker) || "com.android.documentsui".equals(picker));
                device.findObject(tile).longClick();
                var select = device.wait(Until.findObject(By.res(picker, "action_menu_select")), 10_000);
                assertNotNull("Document picker did not select the synthetic image", select);
                select.click();
                assertTrue("Picker did not return to Popup Storm",
                        device.wait(Until.hasObject(By.res("com.subhub.app", "button_add_folder")), 10_000));
                page.onActivity(activity -> assertNotSame(original.get(), activity));
                try {
                    await(() -> artworkAssets(feature.contracts.editing(peer)).length() == 2);
                } catch (AssertionError pendingArtwork) {
                    AtomicReference<String> viewState = new AtomicReference<>();
                    page.onActivity(activity -> {
                        TextView status = activity.findViewById(R.id.library_count);
                        View add = activity.findViewById(R.id.button_add_folder);
                        viewState.set("focus=" + activity.hasWindowFocus() + ", addEnabled=" + add.isEnabled()
                                + ", library=" + status.getText());
                    });
                    throw new AssertionError("Popup artwork draft has " + artworkAssets(feature.contracts.editing(peer)).length()
                            + " assets after picker return, " + viewState.get()
                            + ", foreground=" + device.getCurrentPackageName(), pendingArtwork);
                }
                assertEquals(pending.id, feature.store.latestCommand(peer.identity, generation).id);
                assertEquals(1, latestArtworkCommand().length());
                JSONObject receipt = new JSONObject().put("schema", 1).put("id", pending.id)
                        .put("revision", pending.revision).put("state", "APPLIED")
                        .put("appliedRevision", pending.revision).put("reason", "");
                feature.store.acceptResult(peer.identity, generation, receipt);
                feature.contracts.process(peer);
                await(() -> latestArtworkCommand().length() == 2);
                assertEquals(pending.revision + 1, feature.store.latestCommand(peer.identity, generation).revision);
                JSONArray saved = latestArtworkCommand();
                assertEquals("assets/popup/fixture.png", saved.getJSONObject(0).getString("path"));
                JSONObject added = saved.getJSONObject(1);
                assertTrue(added.getString("path").startsWith("assets/popup/"));
                assertEquals(hash, added.getString("hash"));
            }
        }
    }

    private JSONArray latestArtworkCommand() throws JSONException {
        JSONObject body = new JSONObject(feature.store.latestCommand(peer.identity, generation).body);
        return artworkAssets(body.getJSONObject("configuration"));
    }

    private static JSONArray artworkAssets(JSONObject configuration) throws JSONException {
        return configuration.getJSONObject("contract").getJSONArray("assets");
    }

    private static byte[] artworkFixture(int color) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(48, 48,
                android.graphics.Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(color);
            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output));
            return output.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }


    @Test @androidx.test.filters.SdkSuppress(minSdkVersion=29)
    public void pairedScreensFitCurrentDisplayAndFontConfiguration()throws Exception {
        try (ActivityScenario<SettingsActivity> page = ActivityScenario.launch(pairedIntent(SettingsActivity.class))) {
            onView(withId(R.id.button_appearance_details)).perform(scrollTo(), click());
            inspectLayout(page, "contract-censor");
        }
        try(ActivityScenario<RemoteConnectionActivity> page=ActivityScenario.launch(new Intent(context,RemoteConnectionActivity.class).putExtra(PersonRoutes.EXTRA_PERSON_ID,RemotePersonRepository.id(peer).value()))){inspectLayout(page,"connection");}
        try (ActivityScenario<StatsActivity> page = ActivityScenario.launch(pairedIntent(StatsActivity.class))) {
            inspectLayout(page, "stats");
        }
    }
    private <T extends Activity> void inspectLayout(ActivityScenario<T> page,String name)throws Exception {
        AtomicReference<T> activity = new AtomicReference<>();
        page.onActivity(activity::set);
        inspectLayout(activity.get(), name);
    }

    private void inspectLayout(Activity activity, String name) throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 29) throw new AssertionError("Requires API 29");
        Instrumentation instrument = InstrumentationRegistry.getInstrumentation();
        await(() -> {
            AtomicReference<Boolean> settled = new AtomicReference<>(false);
            instrument.runOnMainSync(() -> {
                View root = activity.getWindow().getDecorView();
                settled.set(activity.hasWindowFocus() && root.isLaidOut() && !root.isLayoutRequested());
            });
            return settled.get();
        });
        android.content.res.Configuration display = activity.getResources().getConfiguration();
        android.os.Bundle arguments = InstrumentationRegistry.getArguments();
        String width = arguments.getString("shell_expected_width_dp");
        String font = arguments.getString("shell_expected_font_scale");
        if (width != null) assertEquals(Integer.parseInt(width), display.screenWidthDp);
        if (font != null) assertEquals(Float.parseFloat(font), display.fontScale, .01f);
        java.util.concurrent.CountDownLatch frame = new java.util.concurrent.CountDownLatch(1);
        instrument.runOnMainSync(() -> {
            View root = activity.getWindow().getDecorView();
            root.getViewTreeObserver().registerFrameCommitCallback(frame::countDown);
            root.invalidate();
        });
        assertTrue("No hardware frame commit", frame.await(5, java.util.concurrent.TimeUnit.SECONDS));
        List<String> failures = new ArrayList<>();
        instrument.runOnMainSync(() -> inspectText(activity.findViewById(android.R.id.content), failures));
        String configuration=display.screenWidthDp+"-"+display.fontScale;
        File directory=new File(context.getFilesDir(),"remote-layout/"+configuration+"-"+database);assertTrue(directory.isDirectory()||directory.mkdirs());UiDevice device=UiDevice.getInstance(instrument);assertTrue(device.takeScreenshot(new File(directory,name+".png")));
        try(OutputStream out=new FileOutputStream(new File(directory,name+".json"))){out.write(new JSONArray(failures).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));}assertTrue(failures.toString(),failures.isEmpty());
    }
    private static void inspectText(View root,List<String> failures) {
        if(!root.isShown())return;
        if(root instanceof TextView&&root.getHeight()>0){TextView text=(TextView)root;android.text.Layout layout=text.getLayout();if(layout!=null&&text.getText().length()>0){
            int width=text.getWidth()-text.getCompoundPaddingLeft()-text.getCompoundPaddingRight(),height=text.getHeight()-text.getCompoundPaddingTop()-text.getCompoundPaddingBottom();
            int drawn=root instanceof EditText?layout.getLineBottom(0)-layout.getLineTop(0):layout.getHeight();if(drawn>height+1)failures.add("Clipped height: "+text.getText());
            if(!(root instanceof EditText))for(int line=0;line<layout.getLineCount();line++)if(layout.getLineMax(line)>width+1||layout.getEllipsisCount(line)>0){failures.add("Clipped width: "+text.getText());break;}
        }}
        if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++)inspectText(((ViewGroup)root).getChildAt(i),failures);
    }
    private static EditText firstEditor(View root){if(root instanceof EditText)return (EditText)root;if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++){EditText found=firstEditor(((ViewGroup)root).getChildAt(i));if(found!=null)return found;}return null;}


    @Test public void sharedNativeFeaturePagesUseRemoteDraftsAndPreserveDomDeviceState() throws Exception {
        SharedPreferences local=context.getSharedPreferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME,0);
        SharedPreferences wallet=context.getSharedPreferences(com.subhub.app.penance.PenanceManager.PREFS_NAME,0);
        Map<String,?> before=new HashMap<>(local.getAll()),walletBefore=new HashMap<>(wallet.getAll());
        Class<?>[] destinations={com.subhub.app.settings.SettingsActivity.class,com.subhub.app.appmode.AppModeActivity.class,
                com.subhub.app.penance.PenanceActivity.class,com.subhub.app.subliminal.SubliminalSettingsActivity.class,
                com.subhub.app.popup.PopupStormActivity.class,com.subhub.app.people.LocalAppsActivity.class};
        for(Class<?> destination:destinations)try(ActivityScenario<?> page=ActivityScenario.launch(new Intent(context,destination)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID,RemotePersonRepository.id(peer).value()))) {
            page.onActivity(a->{
                assertTrue(destination.getSimpleName(),com.subhub.app.configuration.FeatureEditorSession.remote(a));
                assertNull(a.findViewById(android.R.id.content).findViewWithTag("feature_editor_apply"));
                assertNotNull(a.findViewById(android.R.id.content).findViewWithTag("remote_configuration_save_status"));
                View navigation=a.findViewById(R.id.bottom_navigation);
                assertTrue(navigation==null || navigation.getVisibility()==View.GONE);
                if (a instanceof com.subhub.app.appmode.AppModeActivity) {
                    assertEquals(View.GONE, a.findViewById(R.id.timer_card).getVisibility());
                    assertEquals(View.GONE, a.findViewById(R.id.limits_combined_usage).getVisibility());
                    View manage = a.findViewById(R.id.limits_manage_apps);
                    View rows = a.findViewById(R.id.per_app_allowances_list);
                    assertSame(manage.getParent(), rows.getParent());
                    ViewGroup parent = (ViewGroup) rows.getParent();
                    assertTrue(parent.indexOfChild(manage) < parent.indexOfChild(rows));
                }
                android.content.Context draft=com.subhub.app.configuration.FeatureEditorSession.context(a);
                assertNotSame(local,draft.getSharedPreferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME,0));
                draft.getSharedPreferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME,0).edit().putString("local_only_witness","remote draft").commit();
            });
            page.recreate();
            page.onActivity(a->assertTrue(com.subhub.app.configuration.FeatureEditorSession.remote(a)));
        }
        assertEquals(before,local.getAll());assertEquals(walletBefore,wallet.getAll());
        assertNull(feature.store.latestCommand(peer.identity,generation));
    }
    @Test public void pairedAtmosphereOpensGagAndQueuesRulesForThatSub() throws Exception {
        feature.store.putMetadata(peer.identity, generation, GagContractFields.VERSION, "1");
        Intent route = new Intent(context, com.subhub.app.atmosphere.AtmosphereActivity.class)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID, RemotePersonRepository.id(peer).value());
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        try (ActivityScenario<com.subhub.app.atmosphere.AtmosphereActivity> page = ActivityScenario.launch(route)) {
            AtomicReference<View> button = new AtomicReference<>();
            page.onActivity(activity -> button.set(activity.findViewById(R.id.gag_card)));
            tapView(button.get());
            androidx.test.uiautomator.BySelector toggle = androidx.test.uiautomator.By.res(
                    context.getPackageName(), "gag_enabled");
            assertTrue(device.wait(androidx.test.uiautomator.Until.hasObject(toggle), 5000));
            page.onActivity(activity -> {
                assertNull(activity.findViewById(R.id.gag_keyboard_settings));
                assertEquals(View.GONE, activity.findViewById(R.id.gag_rules_button).getVisibility());
                assertEquals(View.VISIBLE, activity.findViewById(R.id.gag_rules_content).getVisibility());
                assertGagModeFields(activity, false, false);
                assertTrue(activity.findViewById(R.id.gag_replacements).isShown());
                assertFalse(((com.subhub.app.util.StateToggle) activity.findViewById(R.id.gag_enabled)).isChecked());
            });
            device.findObject(toggle).click();
            await(() -> feature.store.latestCommand(peer.identity, generation) != null);
            JSONObject command = new JSONObject(feature.store.latestCommand(peer.identity, generation).body);
            assertTrue(GagContractFields.section(command.getJSONObject("configuration")).getBoolean("enabled"));
            page.onActivity(activity -> button.set(activity.findViewById(R.id.gag_every_n)));
            tapView(button.get());
            page.onActivity(activity -> assertGagModeFields(activity, true, false));
            page.onActivity(activity -> button.set(activity.findViewById(R.id.gag_specific)));
            tapView(button.get());
            page.onActivity(activity -> assertGagModeFields(activity, false, true));
        } finally {
            if (device.hasObject(androidx.test.uiautomator.By.res(context.getPackageName(), "gag_enabled")))
                device.pressBack();
        }
    }

    private static void assertGagModeFields(android.app.Activity activity, boolean intervalActive, boolean wordsActive) {
        View interval = activity.findViewById(R.id.gag_interval);
        View words = activity.findViewById(R.id.gag_words);
        assertEquals(intervalActive, interval.isShown());
        assertEquals(wordsActive, words.isShown());
    }

    @Test public void sharedCensorNativeSelectionAppliesOnlyToItsPairedIdentity() throws Exception {
        SharedPreferences local=context.getSharedPreferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME,0);
        Map<String,?> before=new HashMap<>(local.getAll());
        try(ActivityScenario<com.subhub.app.settings.SettingsActivity> page=ActivityScenario.launch(new Intent(context,com.subhub.app.settings.SettingsActivity.class)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID,RemotePersonRepository.id(peer).value()))) {
            AtomicReference<View> selection=new AtomicReference<>();
            page.onActivity(a -> {
                View filters = a.findViewById(R.id.censor_filter_rules);
                View appearance = a.findViewById(R.id.censor_appearance);
                View capture = a.findViewById(R.id.censor_capture_section);
                ViewGroup parent = (ViewGroup) filters.getParent();
                assertSame(parent, appearance.getParent());
                assertTrue(parent.indexOfChild(appearance) < parent.indexOfChild(filters));
                assertSame(parent, capture.getParent().getParent());
                assertTrue(parent.indexOfChild((View) capture.getParent()) < parent.indexOfChild(filters));
                assertNull(a.findViewById(R.id.censor_photo_tools));
                selection.set(a.findViewById(R.id.button_capture_details));
            });
            tapView(selection.get());
            page.onActivity(a -> assertTrue(a.findViewById(R.id.capture_options_content).isShown()));
            tapView(selection.get());
            page.onActivity(a->selection.set(a.findViewById(R.id.button_appearance_details)));tapView(selection.get());
            page.onActivity(a->selection.set(a.findViewById(R.id.radio_blur)));tapView(selection.get());
            page.recreate();
            page.onActivity(a->{assertTrue(((RadioButton)a.findViewById(R.id.radio_blur)).isChecked());});
            await(()->feature.store.latestCommand(peer.identity,generation)!=null);
        }
        JSONObject saved=new JSONObject(feature.store.latestCommand(peer.identity,generation).body).getJSONObject("configuration");
        assertEquals("blur",saved.getJSONObject("contract").getJSONObject("sections").getJSONObject("censor").getString("censor_type"));
        assertEquals(before,local.getAll());
    }
    @Test public void sharedStatisticsPageUsesMirroredHistoryWithoutReadingLocalTotals() throws Exception {
        var local = context.getSharedPreferences(com.subhub.app.stats.StatsRepository.PREFS_NAME, 0);
        Map<String, ?> before = new HashMap<>(local.getAll());
        try (ActivityScenario<StatsActivity> page = ActivityScenario.launch(pairedIntent(StatsActivity.class))) {
            await(() -> statsContains(page, R.string.daily_unavailable) && statsContains(page, R.string.role_stale_data));
            page.onActivity(a -> {
                assertNotNull(a.findViewById(R.id.daily_statistics_panel));
                assertEquals(View.GONE, a.findViewById(R.id.bottom_navigation).getVisibility());
                assertNotNull(find(a.findViewById(R.id.stats_lifetime_summary), a.getString(R.string.role_unknown_data)));
            });
            String day = java.time.LocalDate.now().toString();
            String dom = source.peers(false).get(0).identity;
            JSONObject metrics = new JSONObject().put("service_ms", 3_661_000).put("assessed_EUR", 123)
                    .put("photos", 4).put("videos", 5).put("limit_stops", 2);
            source.publish(dom, generation, RemoteProtocol.Stream.DAILY, day, new JSONObject()
                    .put("schema", 1).put("day", day).put("zone", JSONObject.NULL).put("metrics", metrics), false, 1);
            feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.DAILY));
            source.publish(dom, generation, RemoteProtocol.Stream.STATS, "summary",
                    CachedPeerReadModelAndroidTest.summary(), false, 1);
            feature.store.receive(peer.identity, source.nextBatch(dom, generation, RemoteProtocol.Stream.STATS));
            feature.store.putMetadata(peer.identity, generation, "confirmed_STATS", Long.toString(System.currentTimeMillis()));

            await(() -> dailyMetricEndsWith(page, com.subhub.app.stats.StatsSnapshot.formatDuration(3661)));
            await(() -> statsContains(page, R.string.profile_stats_feature_totals)
                    && !statsContains(page, R.string.role_stale_data));
            assertFalse(statsContains(page, R.string.daily_unavailable));
            checkDailyMetric(page, R.string.daily_assessed_eur, com.subhub.app.penance.WalletCurrency.format("EUR", 123) + " EUR");
            var counts = java.text.NumberFormat.getIntegerInstance();
            checkDailyMetric(page, R.string.daily_photos, counts.format(4));
            checkDailyMetric(page, R.string.daily_videos, counts.format(5));
            File directory = new File(context.getFilesDir(), "remote-editor-evidence");
            directory.mkdirs();
            assertTrue(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    .takeScreenshot(new File(directory, "daily-stats.png")));

            page.onActivity(a -> {
                ScrollView scroll = statsScroll(a);
                scroll.scrollTo(0, 200);
                assertTrue(scroll.getScrollY() > 0);
            });
            page.recreate();
            await(() -> statsView(page, a -> statsScroll(a).getScrollY() > 0) && dailyMetricEndsWith(page, counts.format(5)));
            feature.store.putMetadata(peer.identity, generation, "confirmed_STATS",
                    Long.toString(System.currentTimeMillis() - 31 * 60_000));
            await(() -> statsContains(page, R.string.role_stale_data));
        }
        assertEquals(before, local.getAll());
    }

    private static boolean statsView(ActivityScenario<StatsActivity> page, java.util.function.Predicate<StatsActivity> check) {
        AtomicReference<Boolean> found = new AtomicReference<>();
        page.onActivity(activity -> found.set(check.test(activity)));
        return found.get();
    }

    private static boolean statsContains(ActivityScenario<StatsActivity> page, int label) {
        return statsView(page, a -> {
            View view = find(statsScroll(a), a.getString(label));
            return view != null && view.isShown();
        });
    }

    private static boolean dailyMetricEndsWith(ActivityScenario<StatsActivity> page, String value) {
        return statsView(page, a -> {
            TextView result = a.findViewById(R.id.daily_day_summary);
            return result != null && result.getText().toString().endsWith(" · " + value);
        });
    }

    private void checkDailyMetric(ActivityScenario<StatsActivity> page, int label, String value) throws Exception {
        page.onActivity(a -> {
            Spinner filter = a.findViewById(R.id.daily_metric_filter);
            for (int position = 0; position < filter.getCount(); position++) {
                if (!a.getString(label).equals(filter.getItemAtPosition(position))) continue;
                filter.setSelection(position);
                return;
            }
            fail("Missing daily metric");
        });
        await(() -> dailyMetricEndsWith(page, value));
    }

    @Test public void sharedWhispersEnableIsQueuedWithoutChangingTheDomModule() throws Exception {
        JSONObject saved=nativeToggle(com.subhub.app.subliminal.SubliminalSettingsActivity.class,R.id.switch_whispers);
        assertTrue(saved.getJSONObject("contract").getJSONObject("sections").getJSONObject("modules").getBoolean("module_subliminal_enabled"));
    }
    @Test public void sharedPopupEnableDoesNotStartOrConfigureTheDomRuntime() throws Exception {
        boolean running=com.subhub.app.popup.PopupStormManager.get().isRunning();
        JSONObject saved=nativeToggle(com.subhub.app.popup.PopupStormActivity.class,R.id.switch_popup_storm);
        assertTrue(saved.getJSONObject("contract").getJSONObject("sections").getJSONObject("popup").getBoolean("popup_storm_enabled"));
        assertEquals(running,com.subhub.app.popup.PopupStormManager.get().isRunning());
    }
    @Test public void sharedTributeRuleSavesWithoutOpeningOrChangingPaymentCredentials() throws Exception {
        JSONObject saved=nativeToggle(com.subhub.app.penance.PenanceActivity.class,R.id.rule_tap_enabled);
        assertTrue(saved.getJSONObject("contract").getJSONObject("sections").getJSONObject("wallet")
                .getBoolean("rule_"+com.subhub.app.penance.PenanceInfraction.CENSORED_TAP.preferenceKey()+"_enabled"));
    }
    @Test public void editorDerivedFilesSurviveRecreationAndCloseWithoutDeletingPeerAssets() throws Exception {
        byte[] original={17,23,42};String hash=RemoteProtocol.sha256(original);RemoteAssets assets=feature.contracts.assets(peer);
        assets.reserve(hash,original.length);assets.append(hash,0,original);assets.finish(hash);
        AtomicReference<File> cacheRoot=new AtomicReference<>(),derived=new AtomicReference<>();
        try(ActivityScenario<com.subhub.app.settings.SettingsActivity> page=ActivityScenario.launch(new Intent(context,com.subhub.app.settings.SettingsActivity.class)
                .putExtra(PersonRoutes.EXTRA_PERSON_ID,RemotePersonRepository.id(peer).value()))) {
            page.onActivity(activity->{try {
                Context draft=com.subhub.app.configuration.FeatureEditorSession.context(activity);
                File files=draft.getFilesDir();cacheRoot.set(files.getParentFile());File file=new File(files,"storage-derived.bin");
                try(OutputStream out=new FileOutputStream(file)){out.write(new byte[]{1,2,3});}derived.set(file);
            }catch(IOException failure){throw new AssertionError(failure);}});
            assertTrue(derived.get().isFile());page.recreate();
            page.onActivity(activity->{try {
                assertEquals(cacheRoot.get(),com.subhub.app.configuration.FeatureEditorSession.context(activity).getFilesDir().getParentFile());
                com.subhub.app.storage.DisposableCache.startup(context.getCacheDir(),System.currentTimeMillis());assertTrue(derived.get().isFile());
            }catch(IOException failure){throw new AssertionError(failure);}});
        }
        await(()->!cacheRoot.get().exists());assertTrue(assets.isComplete(hash));
        try(InputStream input=assets.open(hash)){byte[] bytes=new byte[original.length];assertEquals(original.length,input.read(bytes));assertArrayEquals(original,bytes);}
    }

    private JSONObject nativeToggle(Class<?> target,int toggle) throws Exception {
        Map<String,?> before=new HashMap<>(context.getSharedPreferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME,0).getAll());
        Map<String,?> wallet=new HashMap<>(context.getSharedPreferences(com.subhub.app.penance.PenanceManager.PREFS_NAME,0).getAll());
        try(ActivityScenario<?> page=ActivityScenario.launch(new Intent(context,target).putExtra(PersonRoutes.EXTRA_PERSON_ID,RemotePersonRepository.id(peer).value()))) {
            AtomicReference<View> view=new AtomicReference<>();page.onActivity(a->view.set(a.findViewById(toggle)));tapView(view.get());
            await(()->feature.store.latestCommand(peer.identity,generation)!=null);
        }
        assertEquals(before,context.getSharedPreferences(com.subhub.app.settings.SettingsRepository.PREFERENCES_NAME,0).getAll());
        assertEquals(wallet,context.getSharedPreferences(com.subhub.app.penance.PenanceManager.PREFS_NAME,0).getAll());
        return new JSONObject(feature.store.latestCommand(peer.identity,generation).body).getJSONObject("configuration");
    }

    @Test public void peerNameChangesKeepRelationshipAndPersonIdentitiesStable() throws Exception {
        PersonId id=RemotePersonRepository.id(peer);
        feature.store.updateDisplayName(peer.identity,generation,"Updated Sub");
        assertEquals(id,RemotePersonRepository.id(feature.store.peer(peer.identity,generation)));
        assertEquals("Updated Sub",new RemotePersonRepository(context,feature).load(id).name);
        assertEquals(generation,feature.store.peer(peer.identity,generation).generation);
    }

    private static ScrollView statsScroll(StatsActivity activity) {
        ScrollView scroll = activity.findViewById(R.id.role_page_scroll);
        assertNotNull(scroll);
        return scroll;
    }
    private void tapView(View view)throws Exception {
        assertNotNull("Native tap target is missing",view);
        android.app.Instrumentation instrument=InstrumentationRegistry.getInstrumentation();
        AtomicReference<Rect> bounds=new AtomicReference<>();
        instrument.runOnMainSync(()->view.requestRectangleOnScreen(new Rect(0,0,view.getWidth(),view.getHeight()),true));
        instrument.waitForIdleSync();
        instrument.runOnMainSync(()->{Rect r=new Rect();if(view.getGlobalVisibleRect(r))bounds.set(r);});
        if(bounds.get()==null){
            File directory=new File(context.getFilesDir(),"remote-editor-failures");directory.mkdirs();
            UiDevice device=UiDevice.getInstance(instrument);device.takeScreenshot(new File(directory,"native-tap.png"));
            device.dumpWindowHierarchy(new File(directory,"native-tap.xml"));
            fail("Native tap target is not visible: "+view.getClass().getSimpleName());
        }
        assertTrue(UiDevice.getInstance(instrument).click(bounds.get().centerX(),bounds.get().centerY()));
        instrument.waitForIdleSync();
    }
    private static View find(View root,String text){if(root instanceof TextView&&text.contentEquals(((TextView)root).getText()))return root;if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++){View value=find(((ViewGroup)root).getChildAt(i),text);if(value!=null)return value;}return null;}
    private interface Check{boolean ready()throws Exception;}
    private void await(Check check)throws Exception {long deadline=android.os.SystemClock.uptimeMillis()+15_000;while(!check.ready()&&android.os.SystemClock.uptimeMillis()<deadline)Thread.sleep(50);assertTrue(check.ready());}
}
