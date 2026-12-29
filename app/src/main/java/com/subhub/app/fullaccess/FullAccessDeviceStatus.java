package com.subhub.app.fullaccess;

import android.app.KeyguardManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.PowerManager;
import androidx.core.content.ContextCompat;
import org.json.JSONException;
import org.json.JSONObject;

/** One explicitly shared status snapshot. Never retains usage events or app history. */
final class FullAccessDeviceStatus {
    private static final long LOOKBACK_MILLIS = 30 * 60_000L;
    private static final int MAX_EVENTS = 2_048;

    private FullAccessDeviceStatus() { }

    static JSONObject snapshot(Context context, long sharedSince, long now) throws JSONException {
        JSONObject value = new JSONObject().put("status", "ok");
        Intent battery = ContextCompat.registerReceiver(context, null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED);
        if (battery != null && battery.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) {
            int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 0);
            int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
            int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
            if (level >= 0 && scale > 0 && level <= scale) {
                value.put("batteryPercent", Math.round(100f * level / scale));
                value.put("charge", switch (status) {
                    case BatteryManager.BATTERY_STATUS_CHARGING -> "charging";
                    case BatteryManager.BATTERY_STATUS_FULL -> "full";
                    case BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING ->
                            plugged > 0 ? "plugged" : "not_charging";
                    default -> "unknown";
                });
            }
        }
        String screen = screen(context);
        String app = "on".equals(screen) ? foregroundLabel(context, Math.max(sharedSince, now - LOOKBACK_MILLIS), now) : "";
        String currentScreen = screen(context);
        value.put("screen", currentScreen);
        if (screen.equals(currentScreen) && !app.isEmpty() && FullAccessAppsSource.hasUsageAccess(context))
            value.put("foregroundApp", app);
        return value;
    }

    private static String screen(Context context) {
        PowerManager power = context.getSystemService(PowerManager.class);
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        if (power == null) return "unknown";
        if (!power.isInteractive()) return "off";
        if (keyguard == null) return "unknown";
        return keyguard.isKeyguardLocked() ? "locked" : "on";
    }

    private static String foregroundLabel(Context context, long since, long now) {
        if (since >= now || !FullAccessAppsSource.hasUsageAccess(context)) return "";
        UsageStatsManager manager = context.getSystemService(UsageStatsManager.class);
        if (manager == null) return "";
        try {
            UsageEvents events = manager.queryEvents(since, now);
            if (events == null) return "";
            UsageEvents.Event entry = new UsageEvents.Event();
            String active = "";
            String activeClass = "";
            int examined = 0;
            while (events.getNextEvent(entry)) {
                if (++examined > MAX_EVENTS) return "";
                String pkg = entry.getPackageName();
                String component = entry.getClassName();
                int type = entry.getEventType();
                if (type == UsageEvents.Event.MOVE_TO_FOREGROUND && pkg != null && component != null) {
                    active = pkg;
                    activeClass = component;
                } else if (type == UsageEvents.Event.SCREEN_NON_INTERACTIVE
                        || type == UsageEvents.Event.KEYGUARD_SHOWN
                        || type == UsageEvents.Event.MOVE_TO_BACKGROUND && active.equals(pkg)
                            && activeClass.equals(component)) {
                    active = "";
                    activeClass = "";
                }
            }
            if (active.isEmpty()) return "";
            PackageManager packages = context.getPackageManager();
            String label = packages.getApplicationLabel(packages.getApplicationInfo(active, 0)).toString()
                    .replaceAll("[\\p{C}]", " ").trim();
            return label.substring(0, label.offsetByCodePoints(0, Math.min(64, label.codePointCount(0, label.length()))));
        } catch (PackageManager.NameNotFoundException | SecurityException unavailable) {
            return "";
        }
    }
}
