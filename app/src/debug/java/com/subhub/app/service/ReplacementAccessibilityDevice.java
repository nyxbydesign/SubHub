package com.subhub.app.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.appmode.ForegroundAppState;
import com.subhub.app.censor.android.AccessibilityWindowReader;
import com.subhub.app.censor.android.CensorProductSession;
import com.subhub.app.censor.android.CensorScreenState;
import com.subhub.app.censor.android.ProductCensorQualification;
import com.subhub.app.censor.engine.SceneEngine;
import com.subhub.app.detection.DetectorConfig;
import com.subhub.app.diagnostics.CensorLabCensorSession;
import com.subhub.app.diagnostics.CensorLabLog;
import com.subhub.app.diagnostics.CensorLabRecorder;
import com.subhub.app.diagnostics.DiagnosticsRepository;
import com.subhub.app.penance.CensorTapTracker;
import com.subhub.app.penance.PenanceChargeNotifier;
import com.subhub.app.penance.PenanceInfraction;
import com.subhub.app.penance.PenanceManager;
import com.subhub.app.popup.PopupStormManager;
import com.subhub.app.runtime.AppRuntimeGateway;
import com.subhub.app.security.HardcoreSettingsGuard;
import com.subhub.app.settings.SettingsRepository;
import com.subhub.app.stats.DailyDurationRecorder;
import com.subhub.app.stats.StatsRepository;
import com.subhub.app.subliminal.SubliminalOverlayController;

/** Owned-emulator Accessibility fixture for testing a session without the ordinary pipeline. */
@RequiresApi(34)
public final class ReplacementAccessibilityDevice implements ScreenshotAccessibilityService.QualificationDevice {
    private static final String TAG = "ScreenshotA11y";
    private static final String DIAGNOSTICS_MODE = "Accessibility screenshot";

    private final ScreenshotAccessibilityService host;
    private final AppRuntimeGateway.LegacyWork admission;
    private final Runnable retired;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CensorTapTracker tapTracker = CensorTapTracker.shared();
    private volatile boolean running;
    private volatile boolean recognitionActive;
    private volatile String foregroundPackage = "";
    private String guardForegroundPackage = "";
    private int applicationWindow = -1;
    private boolean closing, connectingSession, cleanupFailed, guardRefreshQueued;
    private boolean receiverRegistered, preferencesRegistered;
    private SettingsRepository settings;
    private CensorScreenState screen;
    private long screenGeneration;
    private CensorProductSession session;
    private CensorLabCensorSession.Subscription labSubscription;
    private AccessibilityAppLimits limits;
    private AccessibilityCensoredTaps censoredTaps;
    private PenanceManager penance;
    private HardcoreSettingsGuard hardcore;
    private SubliminalOverlayController whispers;
    private PopupStormManager.ServiceParticipation popupParticipation;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!running) return;
            String action = intent.getAction();
            if (PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(action)) {
                session.powerPolicyChanged();
            } else {
                limits.resetUsage();
                refreshScreen(action);
                reevaluateRecognition();
            }
        }
    };

    private final SharedPreferences.OnSharedPreferenceChangeListener preferencesChanged =
            (preferences, key) -> {
                if (!DiagnosticsRepository.PREF_OVERLAY.equals(key)) main.post(() -> reload(key));
            };

    private final Runnable timer = new Runnable() {
        @Override public void run() {
            if (!running) return;
            try {
                long now = System.currentTimeMillis();
                limits.account(now);
                if (!limits.enforce(foregroundPackage, now)) reevaluateRecognition();
                reevaluateWhispers();
                refreshHardcore();
            } catch (RuntimeException failure) { reportFailure("Replacement timer failed", failure); }
            finally { if (running) main.postDelayed(this, 1_000L); }
        }
    };

    public ReplacementAccessibilityDevice(ScreenshotAccessibilityService host,
            AppRuntimeGateway.LegacyWork admission, Runnable retired) {
        this.host = host;
        this.admission = admission;
        this.retired = retired;
    }

    @Override public void start() {
        MainThreadSampler.startIfArmed(host);
        settings = new SettingsRepository(host);
        screen = new CensorScreenState(host);
        screenGeneration = screen.generation();
        penance = new PenanceManager(host);
        limits = new AccessibilityAppLimits(host, new StatsRepository(host), this::suspendForAppLimit, false);
        censoredTaps = new AccessibilityCensoredTaps(host, penance, tapTracker);
        hardcore = HardcoreSettingsGuard.forDeviceOwner(host);
        whispers = new SubliminalOverlayController(host);
        AccessibilityServiceCadence.apply(host, settings.loadDetectorConfig());
        IntentFilter filter = new IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        ContextCompat.registerReceiver(host, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
        settings.preferences().registerOnSharedPreferenceChangeListener(preferencesChanged);
        preferencesRegistered = true;
        connect();
        session.setPopupHintOwner(null);
        connectingSession = false;
        labSubscription = CensorLabCensorSession.observe(() -> main.post(this::labChanged));
        running = true;
        session.request();
        durationChanged();
        main.post(timer);
    }

    private void connect() {
        long connection = com.subhub.app.diagnostics.ReplacementEngineTelemetry.nextConnection();
        session = ProductCensorQualification.connect(host, tapTracker, new CensorProductSession.Observer() {
            @Override public void nativeReadCostStarted(com.subhub.app.censor.engine.NativeReadCost.Start value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.nativeCostStart(connection, value));
            }
            @Override public void nativeReadCost(com.subhub.app.censor.engine.NativeReadCost value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.nativeCost(connection, value));
            }
            @Override public void nativeTextAccepted(com.subhub.app.censor.engine.NativeTextFrame value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.nativeRead(connection, value));
            }
            @Override public void trace(com.subhub.app.censor.engine.CensorEngine.Trace value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.trace(connection, value));
            }
            @Override public void scrollReceived(com.subhub.app.censor.engine.ScrollMotionLedger.Receipt value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.scroll(connection, value));
            }
            @Override public void posted(com.subhub.app.censor.android.SnapshotCensorSurface.Post value) {
                if (CensorLabRecorder.isActive()) CensorLabLog.i(TAG,
                        com.subhub.app.diagnostics.ReplacementEngineTelemetry.post(connection, value));
            }
            @Override public void foreground(AccessibilityWindowReader.Window window) {
                if (running) acceptForeground(window);
            }
            @Override public void activeChanged(boolean active) {
                if (!running && active) return;
                recognitionActive = active;
                durationChanged();
                if (active) DiagnosticsRepository.begin(DIAGNOSTICS_MODE, settings.loadDetectorConfig().getInferenceResolution());
                else DiagnosticsRepository.stop(DIAGNOSTICS_MODE);
            }
            @Override public void providerReady(SceneEngine.Lane lane, String provider, long millis) {
                if (lane == SceneEngine.Lane.FAST) {
                    DetectorConfig config = settings.loadDetectorConfig();
                    DiagnosticsRepository.ready(DIAGNOSTICS_MODE, provider, config.getModelFilename(), Math.min(320, config.getInferenceResolution()));
                }
            }
            @Override public void modelUnavailable(SceneEngine.Lane lane) {
                DiagnosticsRepository.fail(DIAGNOSTICS_MODE, new IllegalStateException("Replacement " + lane + " model unavailable"));
            }
            @Override public void sessionFailure(Throwable failure) { DiagnosticsRepository.fail(DIAGNOSTICS_MODE, failure); }
            @Override public void accounting(CensorProductSession.AccountingResult result) {
                if (result.status == CensorProductSession.AccountingStatus.UNACKNOWLEDGED
                        || result.status == CensorProductSession.AccountingStatus.UNCERTAIN) {
                    Log.w(TAG, "Replacement accounting quarantined phase=" + result.phase.name());
                }
            }
            @Override public void dwell(CensorProductSession.DwellResult result) {
                if (result.status == CensorProductSession.AccountingStatus.UNCERTAIN) {
                    Log.w(TAG, "Replacement dwell accounting quarantined");
                }
            }
        }, () -> connectingSession = true);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!running || event == null) return;
        try {
            refreshScreen(null);
            int type = event.getEventType();
            String packageName = event.getPackageName() == null ? "" : event.getPackageName().toString();
            boolean window = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED;
            if (window) limits.account(System.currentTimeMillis());
            routeEvent(event, type, packageName, window);
        } catch (RuntimeException failure) { reportFailure("Replacement Accessibility event failed", failure); }
    }

    private void routeEvent(AccessibilityEvent event, int type, String packageName, boolean window) {
        boolean current = packageName.equals(foregroundPackage);
        boolean content = type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
        boolean click = type == AccessibilityEvent.TYPE_VIEW_CLICKED;
        String route = window ? "FOREGROUND" : type == AccessibilityEvent.TYPE_VIEW_SCROLLED && current ? "SCROLL"
                : content ? (current ? "CONTENT" : "REQUEST") : click ? "CLICK" : "NONE";
        long receivedAt = SystemClock.uptimeMillis();
        ProductCensorQualification.observeFixtureInput(session, type, event.getContentChangeTypes(), event.getWindowId(),
                event.getEventTime(), receivedAt, route, false);
        try {
            if (!packageName.isEmpty()) guardForegroundPackage = packageName;
            if (window || HardcoreSettingsGuard.isSettingsPackage(packageName) && (content || click)) {
                queueHardcoreRefresh(window ? 0L : 32L);
            }
            if (window) {
                String className = event.getClassName() == null ? "" : event.getClassName().toString();
                session.foregroundEvent(packageName, className, event.getWindowId(), type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
            } else if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED && current) session.scrolled(event);
            else if (content && current) session.contentChanged(event.getWindowId(), event.getContentChangeTypes());
            else if (content) session.request();
            else if (click) censoredTaps.record(event, packageName, foregroundPackage, applicationWindow, recognitionActive);
        } finally {
            ProductCensorQualification.observeFixtureInput(session, type, event.getContentChangeTypes(), event.getWindowId(),
                    event.getEventTime(), receivedAt, route, true);
        }
    }

    private void acceptForeground(AccessibilityWindowReader.Window window) {
        String packageName = window == null ? "" : window.packageName;
        long now = System.currentTimeMillis();
        if (!packageName.equals(foregroundPackage)) {
            limits.account(now);
            limits.foregroundChanged(packageName);
            foregroundPackage = packageName;
            applicationWindow = -1;
            ForegroundAppState.update(packageName);
            durationChanged();
            if (!CensorLabCensorSession.isActive() && new AppModeManager(host).getIncludedPackages().contains(packageName)) {
                int charged = penance.recordInfraction(PenanceInfraction.WATCHED_APP_OPEN, 1, now);
                PenanceChargeNotifier.show(host, penance, PenanceInfraction.WATCHED_APP_OPEN, charged, now);
            }
            tapTracker.clear();
            reevaluateWhispers();
        }
        // This callback runs before controller.start. stop() invalidates that admission.
        if (limits.enforce(foregroundPackage, now) || !limits.effectsAllowed()) session.stop();
        applicationWindow = window == null ? -1 : window.id;
        guardForegroundPackage = packageName;
        syncPopupParticipation();
    }

    private void suspendForAppLimit() {
        session.stop();
        recognitionActive = false;
        durationChanged();
        tapTracker.clear();
        reevaluateWhispers();
        withdrawPopups();
    }

    private void reevaluateRecognition() {
        refreshScreen(null);
        if (screen.eligible() && limits.effectsAllowed()) session.request();
        else session.stop();
    }

    private void refreshScreen(String action) {
        screen.refresh(action);
        if (action != null || screenGeneration != screen.generation()) {
            screenGeneration = screen.generation();
            durationChanged();
        }
        if (!screen.eligible()) {
            withdrawPopups();
            whispers.setEligible(false);
            tapTracker.clear();
        }
        session.screenStateChanged(action);
    }

    private void reload(String key) {
        if (!running) return;
        AccessibilityServiceCadence.apply(host, settings.loadDetectorConfig());
        if (key == null) session.ownershipChanged();
        else session.settingsChanged(key);
        if (popupParticipation != null) popupParticipation.manager().reloadSettings(host);
        whispers.updateSettings();
        syncPopupParticipation();
        reevaluateWhispers();
        durationChanged();
    }

    private void labChanged() {
        if (!running) return;
        limits.resetUsage();
        tapTracker.clear();
        session.ownershipChanged();
        syncPopupParticipation();
        reevaluateWhispers();
    }

    private boolean effectsEligible() {
        return running && limits.effectsAllowed() && !foregroundPackage.isEmpty()
                && !HardcoreSettingsGuard.isSettingsPackage(foregroundPackage) && foregroundPackage.equals(observedForeground());
    }

    private void syncPopupParticipation() {
        if (popupParticipation != null && popupParticipation.independentResourcesDrained()) {
            popupParticipation = null;
            session.setPopupHintOwner(null);
        }
        boolean projectionOwnsPopup = settings.loadCaptureMethod() == com.subhub.app.settings.CaptureMethod.SCREEN_RECORDING
                && ScreenCaptureService.isRunning();
        boolean eligible = !projectionOwnsPopup && effectsEligible() && new AppModeManager(host).shouldShowPopups(foregroundPackage);
        if (eligible && !cleanupFailed && popupParticipation == null) {
            popupParticipation = PopupStormManager.get().startIndependentService(host, this);
            if (popupParticipation != null) session.setPopupHintOwner(popupParticipation.manager());
        } else if (!eligible) withdrawPopups();
    }

    private void withdrawPopups() {
        if (popupParticipation == null) return;
        PopupStormManager.get().retireIndependentService(popupParticipation);
        if (session != null) session.setPopupHintOwner(null);
    }

    private void reevaluateWhispers() {
        if (running) whispers.setEligible(effectsEligible() && new AppModeManager(host).shouldShowSubliminal(foregroundPackage));
    }

    private void queueHardcoreRefresh(long delayMillis) {
        if (guardRefreshQueued) return;
        guardRefreshQueued = main.postDelayed(() -> {
            guardRefreshQueued = false;
            refreshHardcore();
        }, delayMillis);
    }

    private void refreshHardcore() {
        if (running) AccessibilityDeviceWindows.refreshHardcoreGuard(host, hardcore, guardForegroundPackage);
    }

    @Override public boolean running() { return running; }
    @Override public boolean recognitionActive() { return running && recognitionActive; }
    @Override public boolean runtimeActive() { return recognitionActive() && screen.eligible(); }
    @Override public int boundPid() { return running ? Process.myPid() : -1; }

    @Override public String observedForeground() {
        if (!running || !screen.eligible()) return "";
        try {
            ForegroundWindowResolver.Candidate observed =
                    AccessibilityDeviceWindows.application(host, recognitionActive ? foregroundPackage : "");
            return observed == null ? "" : observed.packageName;
        } catch (RuntimeException unavailable) { return ""; }
    }

    @Override public void retire() {
        if (closing) return;
        closing = true;
        running = false;
        recognitionActive = false;
        main.removeCallbacksAndMessages(null);
        if (hardcore != null) hardcore.seal();
        if (session != null) dispose(session::stop);
        if (whispers != null) dispose(() -> whispers.setEligible(false));
        dispose(this::withdrawPopups);
        if (receiverRegistered) dispose(() -> host.unregisterReceiver(receiver));
        if (preferencesRegistered) dispose(() -> settings.preferences().unregisterOnSharedPreferenceChangeListener(preferencesChanged));
        if (labSubscription != null) dispose(labSubscription::close);
        ForegroundAppState.clear();
        if (limits != null) dispose(() -> limits.account(System.currentTimeMillis()));
        dispose(ReplacementAccessibilityDevice::durationChanged);
        main.post(this::closeFromMainQueue);
    }

    private void closeFromMainQueue() {
        if (session != null) dispose(session::close);
        if (hardcore != null) dispose(hardcore::closeFromFreshMainQueue);
        if (whispers != null) dispose(whispers::close);
        if (!cleanupFailed && !connectingSession) awaitDrain();
    }

    private void dispose(Runnable action) {
        try { action.run(); }
        catch (RuntimeException | Error failure) {
            cleanupFailed = true;
            reportFailure("Replacement Accessibility cleanup is unconfirmed", failure);
        }
    }

    private void awaitDrain() {
        if ((session != null && !session.managedResourcesDrained())
                || (popupParticipation != null && !popupParticipation.independentResourcesDrained())
                || (hardcore != null && !hardcore.managedResourcesDrained())
                || (whispers != null && !whispers.managedResourcesDrained())) {
            main.postDelayed(this::awaitDrain, 32L);
            return;
        }
        if (session != null) ProductCensorQualification.disconnected(session);
        admission.close();
        retired.run();
    }

    private static void durationChanged() {
        DailyDurationRecorder.changed(System.currentTimeMillis(), SystemClock.elapsedRealtime());
    }

    private static void reportFailure(String message, Throwable failure) {
        DiagnosticsRepository.fail(DIAGNOSTICS_MODE, failure);
        Log.e(TAG, message, failure);
    }
}
