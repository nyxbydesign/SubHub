package com.subhub.app.remote;

import android.content.*;
import android.os.Build;
import android.provider.Settings;
import com.subhub.app.appmode.*;
import com.subhub.app.penance.*;
import com.subhub.app.service.*;
import com.subhub.app.settings.*;
import com.subhub.app.stats.*;
import org.json.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Explicit numeric projections never serialize private preference stores or session history. */
public final class RemoteTelemetry {
    private final Context context;private final RemoteStore store;
    public RemoteTelemetry(Context context,RemoteStore store){this.context=context.getApplicationContext();this.store=store;}
    public void prepare(RemoteStore.Peer peer) throws Exception {
        prepareRuntime(peer);
        prepareHistory(peer);
    }

    void prepareHistory(RemoteStore.Peer peer) throws Exception {
        if(peer.localRole!=RemoteProtocol.Role.SUB)return;
        StatsRepository repository=new StatsRepository(context);StatsSnapshot stats=repository.load();PenanceManager wallet=new PenanceManager(context);
        JSONObject totals=new JSONObject().put("schema",1).put("currency",wallet.getCurrency())
                .put("protectedSeconds",stats.getTotalProtectedSeconds()).put("serviceSeconds",stats.getTotalSessionSeconds())
                .put("sessions",stats.getSessions()).put("activityEvents",stats.getActivityEvents()).put("censors",stats.getTotalBlocks())
                .put("limitMillis",stats.getLimitedAppMillis()).put("limitStops",stats.getLimitInterventions())
                .put("whispers",stats.getSubliminalImpressions()).put("popups",stats.getPopupImpressions()).put("tamperEvents",stats.getTamperEvents())
                .put("tributes",stats.getTributeEvents()).put("assessedEUR",repository.tributeCents("EUR",false)).put("assessedUSD",repository.tributeCents("USD",false))
                .put("paidEUR",wallet.getTotalPaidCents("EUR")).put("paidUSD",wallet.getTotalPaidCents("USD"))
                .put("currentSeconds",stats.getCurrentSessionSeconds()).put("currentEvents",stats.getCurrentSessionActivityEvents())
                .put("currentCensors",stats.getCurrentSessionBlocks()).put("currentLimitMillis",stats.getCurrentSessionLimitedAppMillis())
                .put("currentLimitStops",stats.getCurrentSessionLimitInterventions()).put("currentWhispers",stats.getCurrentSessionSubliminals())
                .put("currentPopups",stats.getCurrentSessionPopupImpressions()).put("currentTributes",stats.getCurrentSessionTributeEvents())
                .put("currentAssessedEUR",repository.tributeCents("EUR",true)).put("currentAssessedUSD",repository.tributeCents("USD",true));
        publish(peer,RemoteProtocol.Stream.STATS,"summary",totals);
        DailyStatsStore daily=DailyStatsStore.get(context);daily.syncStats(context.getSharedPreferences(StatsRepository.PREFS_NAME,0));daily.syncWallet();
        List<RemoteStore.HistoryRow> history = new ArrayList<>(RemoteProtocol.MAX_BATCH_RECORDS);
        for(Map.Entry<String,Map<String,Long>> row:daily.days("0000-01-01","9999-12-31").entrySet()) {
            history.add(new RemoteStore.HistoryRow(row.getKey(), () -> {
                JSONObject metrics = new JSONObject();
                for (Map.Entry<String, Long> value : row.getValue().entrySet()) metrics.put(value.getKey(), value.getValue());
                return new JSONObject().put("schema", 1).put("day", row.getKey()).put("zone", JSONObject.NULL)
                        .put("metrics", metrics);
            }));
            if (history.size() == RemoteProtocol.MAX_BATCH_RECORDS) flushHistory(peer, RemoteProtocol.Stream.DAILY, history);
        }
        flushHistory(peer, RemoteProtocol.Stream.DAILY, history);
        AppModeManager apps=new AppModeManager(context);AppTimerManager timers=new AppTimerManager(context);timers.checkpointHistory(System.currentTimeMillis());
        for(DailyAppUsageStore.Entry entry:DailyAppUsageStore.get(context).entries()) {
            String key=RemoteProtocol.sha256((entry.epoch+":"+entry.packageName).getBytes(StandardCharsets.UTF_8));
            history.add(new RemoteStore.HistoryRow(key, () -> new JSONObject().put("schema", 1)
                    .put("epoch", entry.epoch).put("day", entry.day).put("zone", entry.zone.isEmpty() ? JSONObject.NULL : entry.zone)
                    .put("package", entry.packageName).put("millis", entry.millis)));
            if (history.size() == RemoteProtocol.MAX_BATCH_RECORDS) flushHistory(peer, RemoteProtocol.Stream.APP_USAGE, history);
        }
        flushHistory(peer, RemoteProtocol.Stream.APP_USAGE, history);
        long usageAt=System.currentTimeMillis();JSONObject effectiveBudgets=new JSONObject();
        JSONObject now=new JSONObject();Map<String,AppTimerManager.UsageSnapshot> usage=timers.snapshots(timers.loadSettings().anyEnabled()?apps.getTimeLimitPackages():Collections.emptySet(),usageAt);
        for(Map.Entry<String,AppTimerManager.UsageSnapshot> entry:usage.entrySet())now.put(entry.getKey(),entry.getKey().isEmpty()?entry.getValue().totalUsedMillis:entry.getValue().appUsedMillis);
        if(timers.loadSettings().perAppEnabled && usage.size()>1) {
            Map<String, ExtraTimeAllowance> credits =
                    ExtraTimeRequests.allowances(context,usage.keySet(),usageAt);
            for(String name:usage.keySet())if(!name.isEmpty()) {
                int dailyMinutes=timers.allowanceMinutes(name);
                long effective=credits.getOrDefault(name,ExtraTimeAllowance.NONE)
                        .individualBudget(dailyMinutes*60_000L);
                effectiveBudgets.put(name,new JSONObject().put("daily",dailyMinutes).put("millis",effective));
            }
        }
        publish(peer,RemoteProtocol.Stream.APP_USAGE,"today",new JSONObject().put("schema",1).put("day",java.time.LocalDate.now().toString()).put("zone",java.time.ZoneId.systemDefault().getId()).put("millis",now).put("effectiveBudgets",effectiveBudgets));
        Map<String, String> catalog = new LinkedHashMap<>();
        for(InstalledAppCatalog.Entry entry:InstalledAppCatalog.load(context)) {
            String label=entry.label.length()>160?entry.label.substring(0,160):entry.label;
            catalog.put(entry.packageName, label);
        }
        store.publishAppCatalog(peer, catalog);
    }

    private void flushHistory(RemoteStore.Peer peer, RemoteProtocol.Stream stream, List<RemoteStore.HistoryRow> rows)
            throws Exception {
        store.publishHistoryBatch(peer, stream, rows);
        rows.clear();
    }

    void prepareRuntime(RemoteStore.Peer peer) throws Exception {
        if (peer.localRole != RemoteProtocol.Role.SUB) return;
        AppModeManager apps = new AppModeManager(context);
        SharedPreferences session=context.getSharedPreferences(StatsRepository.PREFS_NAME,0);
        boolean screen=ScreenCaptureService.isRunning(),recognition=ScreenshotAccessibilityService.isRecognitionActive();
        android.view.accessibility.AccessibilityManager accessibility=(android.view.accessibility.AccessibilityManager)context.getSystemService(Context.ACCESSIBILITY_SERVICE);
        boolean enabled=false;
        if(accessibility!=null)for(android.accessibilityservice.AccessibilityServiceInfo info:accessibility.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK))
            if(info.getResolveInfo()!=null && info.getResolveInfo().serviceInfo!=null && context.getPackageName().equals(info.getResolveInfo().serviceInfo.packageName))enabled=true;
        JSONObject runtime=new JSONObject().put("schema",1).put("observedAt",System.currentTimeMillis()).put("device",Build.MODEL)
                .put("serviceActive",com.subhub.app.appmode.RuntimeSessionIdentity.active(context)).put("endSessionSupported",true).put("sessionIdentity",com.subhub.app.appmode.RuntimeSessionIdentity.current(context)).put("screenCapture",screen).put("recognitionActive",recognition)
                .put("accessibilityBound",ScreenshotAccessibilityService.isRunning()).put("accessibilityEnabled",enabled).put("overlayPermission",Settings.canDrawOverlays(context))
                .put("notifications",Build.VERSION.SDK_INT<33 || context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)==android.content.pm.PackageManager.PERMISSION_GRANTED)
                .put("armed",apps.isArmed()).put("paused",new PaidPauseManager(context).isActive()
                        || com.subhub.app.appmode.SessionPauses.paused(context)).put("sessionStart",session.getLong("active_session_start_ms",0))
                .put("sessionEnd",0L).put("appliedRevision",Long.parseLong(store.metadata(peer.identity,peer.generation,"applied_revision","0")));
        JSONObject consent = new JSONObject();
        for (String feature : com.subhub.app.security.SubFeaturePolicy.FEATURES)
            consent.put(feature, com.subhub.app.security.SubFeaturePolicy.allowed(context, feature));
        runtime.put("featureConsent", consent);
        if (RemotePauseCommands.supports(store, peer))
            runtime.put("pauseTarget", SessionPauses.observeTarget(context, peer));
        runtime.put("hardcoreEnabled", new com.subhub.app.security.HardcoreModeManager(context).isEnabled());
        runtime.put("blackmailEnabled", com.subhub.app.fullaccess.FullAccessGrant.epoch(
                context, peer.identity, peer.generation) > 0);
        publish(peer,RemoteProtocol.Stream.RUNTIME,"current",runtime);
    }
    public static boolean validSummary(JSONObject value) {
        String[] numeric={"protectedSeconds","serviceSeconds","sessions","activityEvents","censors","limitMillis","limitStops","whispers","popups","tamperEvents","tributes","assessedEUR","assessedUSD","paidEUR","paidUSD","currentSeconds","currentEvents","currentCensors","currentLimitMillis","currentLimitStops","currentWhispers","currentPopups","currentTributes","currentAssessedEUR","currentAssessedUSD"};
        try{if(value==null || RemoteProtocol.integer(value,"schema")!=1 || !(value.get("currency") instanceof String))return false;
            for(String key:numeric)if(RemoteProtocol.integer(value,key)<0)return false;return true;
        }catch(JSONException|IllegalArgumentException invalid){return false;}
    }
    public static boolean validRuntime(JSONObject value) {
        try{if(value==null || RemoteProtocol.integer(value,"schema")!=1 || !(value.get("device") instanceof String))return false;
            for(String key:new String[]{"observedAt","sessionStart","sessionEnd","appliedRevision"})if(RemoteProtocol.integer(value,key)<0)return false;
            for(String key:new String[]{"serviceActive","screenCapture","recognitionActive","accessibilityBound","accessibilityEnabled","overlayPermission","notifications","armed","paused"})if(!(value.get(key) instanceof Boolean))return false;
            if (value.has("featureConsent")) {
                JSONObject consent = value.getJSONObject("featureConsent");
                if (consent.length() != com.subhub.app.security.SubFeaturePolicy.FEATURES.size()) return false;
                for (String key : com.subhub.app.security.SubFeaturePolicy.FEATURES)
                    if (!(consent.get(key) instanceof Boolean)) return false;
            }
            if(value.has("endSessionSupported") && !(value.get("endSessionSupported") instanceof Boolean))return false;
            if(value.has("hardcoreEnabled") && !(value.get("hardcoreEnabled") instanceof Boolean))return false;
            if(value.has("blackmailEnabled") && !(value.get("blackmailEnabled") instanceof Boolean))return false;
            if(value.has("sessionIdentity") && (!(value.get("sessionIdentity") instanceof String) || !value.getString("sessionIdentity").matches("([0-9a-f]{64})?")))return false;
            if (value.has("pauseTarget")) {
                Object target = value.get("pauseTarget");
                if (!(target instanceof String identity) || !identity.isEmpty() && !RemotePauseCommands.validIdentity(identity)) return false;
            }
            return true;
        }catch(JSONException|IllegalArgumentException invalid){return false;}
    }
    private void publish(RemoteStore.Peer peer,RemoteProtocol.Stream stream,String key,JSONObject body) {
        store.publish(peer.identity,peer.generation,stream,key,body,false,System.currentTimeMillis());
    }
}
