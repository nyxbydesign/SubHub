package com.subhub.app.appmode;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** Pure foreground-package decision policy for battery-aware accessibility capture. */
public final class AppModePolicy {
    private AppModePolicy() {}

    public static boolean shouldRecognize(boolean armed,
            Set<String> includedPackages,
            String foregroundPackage, String ownPackage, String inputMethodPackage) {
        return participates(armed, foregroundPackage, ownPackage, inputMethodPackage)
                && includedPackages != null && includedPackages.contains(clean(foregroundPackage));
    }

    public static boolean participates(boolean armed, String foregroundPackage, String ownPackage,
            String inputMethodPackage) {
        if (!armed) return false;
        String foreground = clean(foregroundPackage);
        if ("com.android.settings".equals(foreground)
                || "com.google.android.settings".equals(foreground)
                || isTransientSystemSurface(foreground)
                || foreground.equals(clean(ownPackage)) || foreground.equals(clean(inputMethodPackage))) {
            return false;
        }
        return !foreground.isEmpty();
    }

    /** Never enforce time limits on device escape and permission surfaces. */
    public static boolean shouldLimit(boolean armed,
            Set<String> includedPackages,
            String foregroundPackage, String ownPackage, String inputMethodPackage, String homePackage) {
        return shouldLimit(armed, includedPackages != null && includedPackages.contains(clean(foregroundPackage)),
                foregroundPackage, ownPackage, inputMethodPackage, homePackage);
    }

    public static boolean shouldLimit(boolean armed, boolean included,
            String foregroundPackage, String ownPackage, String inputMethodPackage, String homePackage) {
        String foreground = clean(foregroundPackage);
        return included && !foreground.equals(clean(homePackage))
                && participates(armed, foreground, ownPackage, inputMethodPackage);
    }

    public static boolean isAppVisit(String foregroundPackage, String ownPackage, String inputMethodPackage,
            String homePackage) {
        String foreground = clean(foregroundPackage);
        return !foreground.equals(clean(homePackage)) && !foreground.equals(clean(ownPackage))
                && shouldAcceptLiveForegroundPackage(foreground, inputMethodPackage);
    }

    public static boolean shouldAcceptForegroundEvent(
            String packageName, String className, String ownPackage, String inputMethodPackage) {
        String candidate = clean(packageName);
        if (candidate.isEmpty() || candidate.equals(clean(inputMethodPackage))
                || isTransientSystemSurface(candidate)) return false;
        if (!candidate.equals(clean(ownPackage))) return true;
        // Accessibility overlays are hosted by this package too. Only Activity window events are
        // genuine foreground transitions; package-owned overlay views must not stop recognition.
        String candidateClass = clean(className);
        return candidateClass.startsWith(clean(ownPackage) + ".")
                && candidateClass.endsWith("Activity");
    }

    /**
     * A package reported by the active Accessibility root is stronger evidence than an event. The
     * app's own non-focusable overlay cannot own that root, so the own package here means the user
     * actually opened SubHub and recognition must sleep. System chrome and keyboards remain
     * transient surfaces over the app underneath them.
     */
    public static boolean shouldAcceptLiveForegroundPackage(
            String packageName, String inputMethodPackage) {
        String candidate = clean(packageName);
        return !candidate.isEmpty()
                && !candidate.equals(clean(inputMethodPackage))
                && !isTransientSystemSurface(candidate);
    }

    public static Set<String> sanitizePackages(Set<String> packages) {
        if (packages == null || packages.isEmpty()) return Collections.emptySet();
        Set<String> result = new LinkedHashSet<>();
        for (String value : packages) {
            String clean = clean(value);
            if (clean.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) result.add(clean);
        }
        return Collections.unmodifiableSet(result);
    }

    private static boolean isSystemSurface(String packageName) {
        return "android".equals(packageName) || "com.android.systemui".equals(packageName);
    }

    /**
     * Windows owned by Android chrome do not replace the app underneath them. Treating a
     * notification shade, heads-up notification, volume panel, or permission sheet as a real
     * foreground transition suspends selected-app recognition without a guaranteed return event.
     */
    private static boolean isTransientSystemSurface(String packageName) {
        return isSystemSurface(packageName)
                || "com.android.permissioncontroller".equals(packageName)
                || "com.google.android.permissioncontroller".equals(packageName);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }
}
