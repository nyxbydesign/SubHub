package com.subhub.app.censor.android;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;

import java.util.function.BooleanSupplier;

/** Screen eligibility is independent of the remembered app and the enclosing service session. */
public final class CensorScreenState {
    private final BooleanSupplier sample;
    private boolean screenOff, sampleKnown;
    private long generation = 1;
    // A commit holding a motion lock cannot wait on a refresh doing system IPC.
    private volatile long eligibleGeneration = -1L;

    public CensorScreenState(Context context) { this(() -> sampleInteractiveUnlocked(context)); }
    CensorScreenState(BooleanSupplier sample) {
        this.sample = sample;
        if (sampled()) eligibleGeneration = generation;
    }

    public static boolean interactiveUnlocked(Context context) {
        try { return sampleInteractiveUnlocked(context); }
        catch (RuntimeException unavailable) { return false; }
    }

    private static boolean sampleInteractiveUnlocked(Context context) {
        PowerManager power = context.getSystemService(PowerManager.class);
        if (power == null) throw new IllegalStateException("Power service unavailable");
        if (!power.isInteractive()) return false;
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        if (keyguard == null) throw new IllegalStateException("Keyguard service unavailable");
        return !keyguard.isKeyguardLocked();
    }

    private boolean sampled() {
        try {
            boolean interactiveUnlocked = sample.getAsBoolean();
            sampleKnown = true;
            return interactiveUnlocked;
        } catch (RuntimeException unavailable) {
            sampleKnown = false;
            return false;
        }
    }

    /** OFF is an immediate fence; ON and USER_PRESENT still require a current unlocked sample. */
    public synchronized boolean refresh(String action) {
        boolean previous = eligibleGeneration >= 0;
        eligibleGeneration = -1L;
        if (Intent.ACTION_SCREEN_OFF.equals(action)) screenOff = true;
        else if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) screenOff = false;
        boolean eligible = !screenOff && sampled();
        if (previous != eligible || Intent.ACTION_SCREEN_OFF.equals(action)) generation++;
        if (eligible) eligibleGeneration = generation;
        return previous != eligible;
    }

    /** Return this refresh's verdict without a second platform call on the event thread. */
    public synchronized boolean refreshAndCheckEligibility(String action) {
        refresh(action);
        return eligibleGeneration >= 0;
    }

    public boolean eligible() {
        // Worker reads must not hold up the service's OFF or lock observation.
        // isCurrent samples afresh and rejects a generation change during that read.
        return isCurrent(generation());
    }

    /** The heartbeat can reconcile an unknown sample without admitting screen effects. */
    public synchronized boolean needsReconciliation() { return !screenOff && !sampleKnown; }
    public synchronized long generation() { return generation; }
    /** Revalidate a completed positive sample only. An unresolved refresh fails closed. */
    public boolean acceptsSample(long observed) {
        return observed >= 0 && eligibleGeneration == observed;
    }

    public boolean isCurrent(long observed) {
        synchronized (this) {
            if (!acceptsSample(observed)) return false;
        }
        // A platform read may block. Let screen-off and other readers revoke this generation
        // while it runs. A late sample can neither revive it nor invalidate a newer generation.
        boolean unlocked, known;
        try { unlocked = sample.getAsBoolean(); known = true; }
        catch (RuntimeException unavailable) { unlocked = false; known = false; }
        synchronized (this) {
            if (!acceptsSample(observed)) return false;
            sampleKnown = known;
            if (!unlocked) {
                eligibleGeneration = -1L;
                generation++;
            }
            return unlocked;
        }
    }
}
