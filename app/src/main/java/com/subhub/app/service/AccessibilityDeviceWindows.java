package com.subhub.app.service;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.AppModePolicy;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.HardcoreModeManager;
import com.subhub.app.security.HardcoreSettingsGuard;

import java.util.List;

/** Application window observations for device Accessibility effects. */
final class AccessibilityDeviceWindows {
    private AccessibilityDeviceWindows() { }

    private static final ForegroundWindowResolver.Windows<AccessibilityWindowInfo> APPLICATIONS =
            new ForegroundWindowResolver.Windows<>() {
        @Override public boolean isApplication(AccessibilityWindowInfo window) {
            return window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION;
        }

        @Override public int rank(AccessibilityWindowInfo window) {
            return ForegroundWindowResolver.rank(window.isFocused(), window.isActive(), window.getLayer());
        }

        @Override public ForegroundWindowResolver.Candidate read(AccessibilityWindowInfo window) {
            AccessibilityNodeInfo root = window.getRoot();
            try {
                String packageName = root != null && root.getPackageName() != null
                        ? root.getPackageName().toString() : "";
                android.graphics.Rect bounds = new android.graphics.Rect();
                window.getBoundsInScreen(bounds);
                return new ForegroundWindowResolver.Candidate(packageName, window.getId(),
                        window.isActive(), window.isFocused(), window.getLayer(),
                        bounds.left, bounds.top, bounds.right, bounds.bottom);
            } finally {
                if (root != null) root.recycle();
            }
        }
    };

    static ForegroundWindowResolver.Candidate application(AccessibilityService host, String preferredPackage) {
        AppModeManager mode = new AppModeManager(host);
        ForegroundWindowResolver.Candidate selected = ForegroundWindowResolver.readApplication(
                host.getWindows(), APPLICATIONS, preferredPackage, mode::inputMethodPackage);
        if (selected != null) return selected;

        // Some OEMs briefly omit the interactive-window list during transitions. Keep the old
        // active-root fallback for that narrow gap; the next event/tick will retry the full list.
        AccessibilityNodeInfo root = host.getRootInActiveWindow();
        try {
            String packageName = root != null && root.getPackageName() != null
                    ? root.getPackageName().toString() : "";
            if (!AppModePolicy.shouldAcceptLiveForegroundPackage(
                    packageName, mode.inputMethodPackage())) return null;
            return new ForegroundWindowResolver.Candidate(
                    packageName, root.getWindowId(), true, true, 0);
        } finally {
            if (root != null) root.recycle();
        }
    }

    /** API 34+ window screenshot callback. Check only geometry, without another content-tree query. */
    @androidx.annotation.RequiresApi(34)
    static boolean samePlacement(AccessibilityService host, ForegroundWindowResolver.Candidate owner) {
        List<AccessibilityWindowInfo> windows = host.getWindows();
        if (windows == null) return false;
        boolean found = false;
        for (AccessibilityWindowInfo window : windows) {
            if (window == null || window.getId() != owner.windowId) continue;
            if (found || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) return false;
            android.graphics.Rect bounds = new android.graphics.Rect();
            window.getBoundsInScreen(bounds);
            if (bounds.left != owner.left || bounds.top != owner.top
                    || bounds.right != owner.right || bounds.bottom != owner.bottom) return false;
            found = true;
        }
        return found;
    }

    static void refreshHardcoreGuard(AccessibilityService host, HardcoreSettingsGuard guard, String expectedPackage) {
        if (guard == null) return;
        boolean hardcore = new HardcoreModeManager(host).isEnabled();
        boolean domMode = ControllerPinManager.isDomModeActive();
        if (!hardcore || domMode) {
            guard.clear();
            return;
        }
        // Window-state events can be coalesced while Settings restores a Compose page. In
        // Hardcore/Sub mode, resolve the actual application window instead of trusting
        // host.getRootInActiveWindow(): once our concealment overlay is attached, some Android builds
        // report that overlay as the active root while navigating from App info to Storage.
        AccessibilityNodeInfo root = settingsRoot(host);
        if (root == null) root = host.getRootInActiveWindow();
        try {
            String activePackage = root != null && root.getPackageName() != null
                    ? root.getPackageName().toString() : expectedPackage;
            guard.refresh(activePackage, root);
        } finally {
            if (root != null) root.recycle();
        }
    }

    private static AccessibilityNodeInfo settingsRoot(AccessibilityService host) {
        List<AccessibilityWindowInfo> available = host.getWindows();
        if (available == null || available.isEmpty()) return null;
        AccessibilityNodeInfo bestRoot = null;
        int bestScore = Integer.MIN_VALUE;
        for (AccessibilityWindowInfo window : available) {
            if (window == null || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                continue;
            }
            AccessibilityNodeInfo candidate = window.getRoot();
            if (candidate == null) continue;
            String packageName = candidate.getPackageName() == null
                    ? "" : candidate.getPackageName().toString();
            int score = (window.isActive() ? 1_000 : 0)
                    + (window.isFocused() ? 500 : 0)
                    + (HardcoreSettingsGuard.isSettingsPackage(packageName) ? 100 : 0)
                    + window.getLayer();
            if (score > bestScore) {
                if (bestRoot != null) bestRoot.recycle();
                bestRoot = candidate;
                bestScore = score;
            } else {
                candidate.recycle();
            }
        }
        return bestRoot;
    }
}
