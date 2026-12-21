package com.subhub.app.censor.android;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import androidx.annotation.RequiresApi;
import com.subhub.app.censor.engine.CensorEngine;
import com.subhub.app.penance.CensorTapTracker;
import com.subhub.app.runtime.AppRuntimeGateway;
import com.subhub.app.service.ScreenshotAccessibilityService;

/** Release builds have no emulator preferences, observer registry or alternate device owner. */
public final class ProductCensorQualification {
    private ProductCensorQualification() { }

    public static boolean enabled(Context context) { return false; }

    @RequiresApi(34)
    public static ScreenshotAccessibilityService.QualificationDevice device(
            ScreenshotAccessibilityService host, AppRuntimeGateway.LegacyWork admission, Runnable retired) {
        throw new UnsupportedOperationException("Debug build required");
    }

    @RequiresApi(34)
    public static CensorProductSession connect(AccessibilityService service, CensorTapTracker taps,
            CensorProductSession.Observer observer) {
        throw new UnsupportedOperationException("Debug build required");
    }

    static void nativeConfirmationPending(CensorEngine.NativeTextInput input) { }

    public static void observeFixtureInput(CensorProductSession selected, int type, int contentTypes, int windowId,
            long sourceAt, long receivedAt, String route, boolean completed) { }
}
