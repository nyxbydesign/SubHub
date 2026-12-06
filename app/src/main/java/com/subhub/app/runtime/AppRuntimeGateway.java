package com.subhub.app.runtime;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.people.InternalVisibilityBarrier;
import com.subhub.app.settings.CaptureMethod;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Application boundary for the common physical owner. This facade does not provision, infer IDLE,
 * grant permissions or install itself. The Android owner factory must qualify and install its one
 * physical backend before exposing INTERNAL Start. Until installation, only the preexisting DEVICE
 * entry path exists. After installation, unavailable/pending/rejected results NEVER use that path.
 */
public final class AppRuntimeGateway {
    public enum StartState { ACTIVE, CANCELLED, NOT_READY, OCCUPIED, RECOVERY_REQUIRED, FAILED }
    public enum RearmReason { BOOT, PAUSE_RESTORE, COMMITMENT, EXPIRY, RESUME }
    public enum Mutation { ARM, DISARM, SAVE_ARMED, SAVE_DISARMED, PROJECTION_STARTED, PROJECTION_STOPPED }
    /** New managed physical lifecycle only; ordinary legacy rearm keeps its separate API. */
    public enum ManagedDevicePhase { STARTUP, CLEANUP }

    /** User-selected capture path. The specification grants no authority. */
    public static final class DeviceStartSpec {
        public final CaptureMethod capture;
        private DeviceStartSpec(CaptureMethod capture) {
            this.capture = Objects.requireNonNull(capture);
        }
        public static DeviceStartSpec permanentService(CaptureMethod capture) {
            return new DeviceStartSpec(capture);
        }
    }
    /** The factory derives these from the exact admitted DEVICE config, never from a peer/INTERNAL. */
    public static final class DevicePlan {
        public final CaptureMethod capture;
        public final boolean requiresAccessibility, requiresOverlay, requestNotifications;
        DevicePlan(CaptureMethod capture, boolean accessibility, boolean overlay, boolean notifications) {
            this.capture = Objects.requireNonNull(capture); requiresAccessibility = accessibility;
            requiresOverlay = overlay; requestNotifications = notifications;
        }
    }
    public static final class StartResult {
        public final StartState state;
        public final RuntimeLease.Identity owner;
        StartResult(StartState state, RuntimeLease.Identity owner) {
            this.state = Objects.requireNonNull(state); this.owner = owner;
            if (owner != null && owner.target.kind != RuntimeTarget.Kind.DEVICE)
                throw new SecurityException("Not a DEVICE start result");
            if (state == StartState.ACTIVE && owner == null) throw new IllegalArgumentException("Missing active owner");
        }
    }
    public interface DeviceStart {
        RuntimeLease.Identity identity();
        DeviceStartSpec specification();
        DevicePlan plan();
        CompletableFuture<RuntimeStartAttempt.Prompt> permission(RuntimeStartAttempt.Permission kind);
        /**
         * Invoke only after the exact real callback has returned, including a stale/destroyed host.
         * The factory distinguishes optional notification denial from required permission denial;
         * callers pass the actual grant, never turn it into success themselves. Projection data is
         * accepted only for that prompt and retained process-locally for the one-use service claim.
         * A launcher exception is NOT a result callback or proof no dialog opened: call cancel only.
         */
        CompletableFuture<Boolean> permissionResult(RuntimeStartAttempt.Prompt prompt, boolean granted,
                int resultCode, Intent projectionData);
        /** Completes ACTIVE only after journal/component ACK; not model/first-frame readiness. */
        CompletableFuture<StartResult> start();
        /** Nonblocking fence; outstanding prompts/native resources remain owned until actual return. */
        boolean cancel();
    }
    /** Values shown by the Demo editor after its save acknowledgement. They do not grant Start. */
    public static final class InternalStartSpec {
        public final RuntimeTarget target;
        public final String generation;
        public final long configurationRevision, controllerRevision;
        public InternalStartSpec(String targetId, String generation, long configurationRevision, long controllerRevision) {
            target = RuntimeTarget.internal(targetId);
            if (generation == null || !java.util.UUID.fromString(generation).toString().equals(generation)
                    || configurationRevision < 0 || controllerRevision < 0)
                throw new IllegalArgumentException("Invalid Demo Start revision");
            this.generation = generation;
            this.configurationRevision = configurationRevision;
            this.controllerRevision = controllerRevision;
        }
    }
    /** Exact process-local Demo attempt. No grants or saved-state restoration enter this facade. */
    public interface InternalStart {
        RuntimeLease.Identity identity();
        boolean requiresProjection();
        CompletableFuture<RuntimeStartAttempt.Prompt> permission(RuntimeStartAttempt.Permission kind);
        CompletableFuture<Boolean> permissionResult(RuntimeStartAttempt.Prompt prompt, boolean granted,
                int resultCode, Intent projectionData);
        /** Main thread. Completes only for the exact INTERNAL durable ACTIVE acknowledgement. */
        CompletableFuture<RuntimeLease.Identity> start();
        boolean cancel();
    }
    public enum InternalPhase { IDLE, OCCUPIED, STARTING, ACTIVE, STOPPING, UNAVAILABLE }

    /** Readout for one visible Demo generation. Only an active owner can be selected for End. */
    public static final class InternalStatus {
        public final InternalPhase phase;
        public final RuntimeLease.Identity owner;
        InternalStatus(InternalPhase phase, RuntimeLease.Identity owner) {
            this.phase = Objects.requireNonNull(phase);
            if ((phase == InternalPhase.ACTIVE) != (owner != null)
                    || owner != null && owner.target.kind != RuntimeTarget.Kind.INTERNAL)
                throw new IllegalArgumentException("Invalid Demo runtime status");
            this.owner = owner;
        }
    }
    public interface DeviceMutationPermit extends AutoCloseable {
        /** Holds exact counted DEVICE authority through the actual synchronous mutation return. */
        @Override void close();
    }
    public static final class DeviceAdmissionException extends SecurityException {
        private static final long serialVersionUID = 1L;
        public DeviceAdmissionException(String message) { super(message); }
    }
    /** Implemented only by the physical Android owner factory; no public setter or fallback hook. */
    interface Backend {
        CompletableFuture<DeviceStart> deviceStart(DeviceStartSpec specification);
        default CompletableFuture<InternalStart> internalStart(InternalStartSpec specification) {
            CompletableFuture<InternalStart> result = new CompletableFuture<>();
            result.completeExceptionally(new DeviceAdmissionException("Demo Start is unavailable"));
            return result;
        }
        default CompletableFuture<Boolean> endLocalDevice(RuntimeSessionIdentity.ComponentObservation expected,
                long controllerRevision, boolean asSub) { return CompletableFuture.completedFuture(false); }
        default CompletableFuture<InternalStatus> internalStatus(InternalStartSpec specification) {
            return CompletableFuture.completedFuture(new InternalStatus(InternalPhase.UNAVAILABLE, null));
        }
        default CompletableFuture<Boolean> endInternal(InternalStartSpec specification, RuntimeLease.Identity owner) {
            return CompletableFuture.completedFuture(false);
        }
        default CompletableFuture<InternalVisibilityBarrier.Permit> internalVisibility(Context physical,
                InternalVisibilityBarrier.Request request) {
            CompletableFuture<InternalVisibilityBarrier.Permit> refused = new CompletableFuture<>();
            refused.completeExceptionally(new InternalVisibilityBarrier.UnavailableException());
            return refused;
        }
        default CompletableFuture<Boolean> retireDemoForLocalDomRemoval(com.subhub.app.people.InternalSubData expected) {
            return CompletableFuture.completedFuture(false);
        }
        /**
         * expected is actual immutable component evidence, not authority or a caller-trusted string.
         * Verify current exact DEVICE lease + actual component identities. Hold counted authority
         * until admittedLegacyAction returns; its child service/OS actions retain their own leases.
         * Unknown/missing legacy ownership enters explicit recovery, never an IDLE reservation.
         */
        CompletableFuture<StartResult> rearmDevice(RearmReason reason,
                RuntimeSessionIdentity.ComponentObservation expected, Runnable admittedLegacyAction);
        /** Short main-safe capability check only; never journal IO, waiting or acquiring RuntimeMutex. */
        DeviceMutationPermit admitDeviceMutation(Mutation mutation);
        default DeviceMutationPermit admitManagedDeviceMutation(RuntimeLease.Identity expected,
                Mutation mutation, ManagedDevicePhase phase) {
            throw new DeviceAdmissionException("Managed DEVICE lifecycle authority is unavailable");
        }
        /** Required before installation; absent routing must fail, never revive the legacy path. */
        default ServiceAccess serviceAccess() { throw new DeviceAdmissionException("Service ownership is not qualified"); }
    }
    private static volatile AppRuntimeGateway installed;
    static final RuntimeMutex PHYSICAL_MUTEX = new RuntimeMutex(RuntimeSessionIdentity.LOCK);
    private static final RuntimeInstallationBarrier BOOTSTRAP = new RuntimeInstallationBarrier(PHYSICAL_MUTEX);
    private static Application bootstrapApplication;
    private static RuntimeInstallationBarrier.Installation preparedInstallation;
    private static final java.util.concurrent.atomic.AtomicBoolean demoVisibilityPending =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final Application application;
    private final Backend backend;
    private AppRuntimeGateway(Application application, Backend backend) {
        this.application = Objects.requireNonNull(application); this.backend = Objects.requireNonNull(backend);
    }
    static synchronized RuntimeInstallationBarrier.Installation prepareInstallation(Application application) {
        bindPhysicalApplication(application);
        // Owner worker holds PHYSICAL_MUTEX, closes admission before independent quiescence proof.
        RuntimeInstallationBarrier.Installation proof = BOOTSTRAP.prepareInstallation();
        if (proof != null) preparedInstallation = proof;
        return proof;
    }
    static synchronized void install(Application application, Backend qualifiedBackend,
            RuntimeInstallationBarrier.Installation proof) {
        bindPhysicalApplication(application);
        if (installed != null) throw new IllegalStateException("Physical runtime gateway already installed");
        if (proof == null || proof != preparedInstallation)
            throw new SecurityException("Installation proof is not from the physical bootstrap barrier");
        AppRuntimeGateway value = new AppRuntimeGateway(application, qualifiedBackend);
        proof.installed();
        installed = value;
    }
    static synchronized void restoreLegacy(Application application, Backend exact,
            RuntimeInstallationBarrier.Installation proof) {
        bindPhysicalApplication(application);
        if (installed == null || installed.backend != exact || preparedInstallation != proof)
            throw new SecurityException("Different Demo runtime installation");
        proof.restoreLegacy();
        installed = null;
        preparedInstallation = null;
    }

    public static CompletableFuture<InternalStart> openInternalStart(Context source, InternalStartSpec specification) {
        Context physical = Objects.requireNonNull(source).getApplicationContext();
        if (!(physical instanceof Application application)) throw new SecurityException("Physical application required");
        AppRuntimeGateway current = current(application);
        return current == null ? AndroidRuntimeFactory.openTemporaryDemo(application, specification)
                : current.internalStart(specification);
    }
    static void resumeLegacyAccessibility(Application physical) {
        if (installed == null && BOOTSTRAP.legacyAdmissionOpen())
            com.subhub.app.service.ScreenshotAccessibilityService.resumeLegacySource(physical);
    }
    /** Reconcile only the prior DEVICE owner linked to the persisted timed retirement. */
    public static boolean verifyRetiredTimedDeviceOwner(Context context, String identity, boolean finishing) {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK)) throw new IllegalStateException("Runtime transaction required");
        if (!(context.getApplicationContext() instanceof Application) || current(context) != null || !legacyMutationAllowed()
                || !com.subhub.app.commitment.CommitmentManager.matchesRetiredManagedDeviceOwner(context, identity, finishing))
            return false;
        try (SQLiteRuntimeOwnerBackend journal = new SQLiteRuntimeOwnerBackend(context.getApplicationContext())) {
            RuntimeOwnerStore.Record record = journal.read();
            if (record.phase == RuntimeOwnerStore.Phase.IDLE) return finishing;
            if (record.owner.target.kind != RuntimeTarget.Kind.DEVICE || !identity.equals(record.owner.session)
                    || record.owner.origin.kind != RuntimeOrigin.Kind.LOCAL_UI) return false;
            if (!finishing) return true;
            return journal.compareAndSet(record, RuntimeOwnerStore.Record.idle(Math.addExact(record.revision, 1)))
                    == RuntimeOwnerStore.Outcome.COMMITTED;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** For legacy transitions whose full synchronous body holds the shared session lock. */
    public static boolean legacyMutationAllowed() {
        if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK)) throw new IllegalStateException("Runtime lock required");
        return BOOTSTRAP.legacyAdmissionOpen();
    }

    public static CompletableFuture<InternalVisibilityBarrier.Permit> prepareDemoVisibility(Context physical,
            InternalVisibilityBarrier.Request request) {
        AppRuntimeGateway gateway = physical == null ? null : current(physical);
        return gateway == null ? prepareInitialDemoVisibility(physical)
                : gateway.backend.internalVisibility(physical, request);
    }

    public static CompletableFuture<Boolean> retireDemoForLocalDomRemoval(Context source,
            com.subhub.app.people.InternalSubData expected) {
        Context physical = source.getApplicationContext();
        if (!(physical instanceof Application application)
                || !com.subhub.app.security.DeviceRolePreferences.isLocalDomCleanupAuthorized(physical))
            return CompletableFuture.completedFuture(false);
        AppRuntimeGateway gateway = current(physical);
        if (gateway != null) return gateway.backend.retireDemoForLocalDomRemoval(expected);
        try {
            return CompletableFuture.completedFuture(PHYSICAL_MUTEX.runtime(() -> {
                if (current(physical) != null || !BOOTSTRAP.legacyAdmissionOpen()) return false;
                var registry = physical.getSharedPreferences(RuntimeJournalMigration.REGISTRY, 0);
                String original = registry.getString(RuntimeJournalMigration.ORIGINAL_GENERATION, "");
                String receipt = registry.getString(RuntimeJournalMigration.RECEIPT, "");
                if (RuntimeJournalMigration.matchesEstablishedReceipt(receipt, original)) {
                    try (SQLiteRuntimeOwnerBackend journal = new SQLiteRuntimeOwnerBackend(physical)) {
                        RuntimeOwnerStore.Record record = journal.read();
                        return record.owner == null || record.owner.target.kind == RuntimeTarget.Kind.DEVICE;
                    }
                }
                if (!receipt.isEmpty() && !RuntimeJournalMigration.firstCreationReceipt(original).equals(receipt)) return false;
                try { SQLiteRuntimeOwnerBackend.requireNoOwnerEvidence(application); return true; }
                catch (android.system.ErrnoException unavailable) { return false; }
            }));
        } catch (RuntimeException unavailable) { return CompletableFuture.completedFuture(false); }
    }
    private static synchronized void bindPhysicalApplication(Application application) {
        Objects.requireNonNull(application);
        if (bootstrapApplication == null) bootstrapApplication = application;
        else if (bootstrapApplication != application) throw new SecurityException("Different physical application");
    }
    /**
     * Inactive migration counting only, not start/role/permission authority. Existing legacy starts
     * retain this before their first action, fork before every asynchronous handoff, and close each
     * child only after its exact actual callback/resource return. A thrown dispatch is not proof.
     * Known installed/failed/preparing state refuses rather than falling back to legacy behavior.
     */
    public static LegacyWork beginLegacyWork(Context physical) {
        LegacyWork work = tryBeginLegacyWork(physical);
        if (work == null) throw new DeviceAdmissionException("Common runtime requires an admitted DEVICE continuation");
        return work;
    }
    /** Null only when legacy admission has closed. It never authorizes a managed transition. */
    public static LegacyWork tryBeginLegacyWork(Context physical) {
        Context context = Objects.requireNonNull(physical).getApplicationContext();
        Application application = context instanceof Application ? (Application) context
                : com.subhub.app.remote.RemoteSessionNative.legacyFixtureApplication(context);
        if (application == null) throw new SecurityException("Physical application required");
        bindPhysicalApplication(application);
        RuntimeInstallationBarrier.LegacyWork counted = BOOTSTRAP.tryLegacyWork();
        return counted == null ? null : new LegacyWork(counted);
    }
    /** Allows profile-only edits before the first owner journal has ever been provisioned. */
    private static CompletableFuture<InternalVisibilityBarrier.Permit> prepareInitialDemoVisibility(Context physical) {
        CompletableFuture<InternalVisibilityBarrier.Permit> response = new CompletableFuture<>();
        if (!(physical instanceof Application) || android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
                || !demoVisibilityPending.compareAndSet(false, true)) {
            response.completeExceptionally(new InternalVisibilityBarrier.UnavailableException());
            return response;
        }
        LegacyWork ticket = null;
        try {
            ticket = beginLegacyWork(physical);
            android.content.SharedPreferences registry = physical.getSharedPreferences(RuntimeJournalMigration.REGISTRY, 0);
            String original = registry.getString(RuntimeJournalMigration.ORIGINAL_GENERATION, "");
            String receipt = registry.getString(RuntimeJournalMigration.RECEIPT, "");
            if (!"ready".equals(registry.getString(RuntimeJournalMigration.PROFILE_STATE, "")))
                throw new InternalVisibilityBarrier.UnavailableException();
            if (RuntimeJournalMigration.firstCreationReceipt(original).equals(receipt)) {
                SQLiteRuntimeOwnerBackend.requireNoOwnerEvidence((Application) physical);
            } else if (RuntimeJournalMigration.matchesEstablishedReceipt(receipt, original)) {
                try (SQLiteRuntimeOwnerBackend journal = new SQLiteRuntimeOwnerBackend(physical)) {
                    if (journal.read().phase != RuntimeOwnerStore.Phase.IDLE)
                        throw new InternalVisibilityBarrier.UnavailableException();
                }
            } else throw new InternalVisibilityBarrier.UnavailableException();
            LegacyWork exact = ticket;
            response.complete(new InternalVisibilityBarrier.Permit() {
                @Override public void requireCurrent() {
                    if (!demoVisibilityPending.get() || installed != null)
                        throw new SecurityException("Initial Demo visibility no longer owns admission");
                }
                @Override public CompletableFuture<Void> complete(InternalVisibilityBarrier.Completion completion) {
                    CompletableFuture<Void> result = new CompletableFuture<>();
                    if (completion.outcome == InternalVisibilityBarrier.Outcome.UNCERTAIN) {
                        result.completeExceptionally(new IllegalStateException("Demo visibility needs reconciliation"));
                        return result;
                    }
                    exact.close();
                    demoVisibilityPending.set(false);
                    result.complete(null);
                    return result;
                }
            });
        } catch (RuntimeException | android.system.ErrnoException failure) {
            if (ticket != null) ticket.close();
            demoVisibilityPending.set(false);
            response.completeExceptionally(new InternalVisibilityBarrier.UnavailableException());
        }
        return response;
    }
    public static final class LegacyWork implements AutoCloseable {
        private final RuntimeInstallationBarrier.LegacyWork counted;
        private LegacyWork(RuntimeInstallationBarrier.LegacyWork counted) { this.counted = counted; }
        public LegacyWork fork() { return new LegacyWork(counted.fork()); }
        public LegacyPermission permission() { return new LegacyPermission(fork()); }
        @Override public void close() { counted.close(); }
    }
    /** A preinstall permission owns both actual launch return and its exact result callback. */
    public static final class LegacyPermission {
        private final LegacyWork counted;
        private boolean launched, launchReturned, resultReturned, closed;
        private LegacyPermission(LegacyWork counted) { this.counted = counted; }
        public boolean launch(Runnable action) {
            Objects.requireNonNull(action);
            synchronized (this) { if (closed || launched) return false; launched = true; }
            try { action.run(); return true; }
            finally {
                boolean release;
                synchronized (this) { launchReturned = true; release = retireIfReturned(); }
                if (release) counted.close();
            }
        }
        public boolean cancelBeforeLaunch() {
            synchronized (this) { if (launched || closed) return false; closed = true; }
            counted.close(); return true;
        }
        /** Call after the exact real callback returns, not on launcher exception/Activity removal. */
        public void resultReturned() {
            boolean release;
            synchronized (this) {
                if (!launched || resultReturned) throw new SecurityException("Different or repeated legacy permission result");
                resultReturned = true; release = retireIfReturned();
            }
            if (release) counted.close();
        }
        private boolean retireIfReturned() {
            if (!closed && launchReturned && resultReturned) { closed = true; return true; }
            return false;
        }
    }
    /** Cached facade only. null means this inactive integration has not installed a common gateway. */
    public static AppRuntimeGateway current(Context physical) {
        Context application = Objects.requireNonNull(physical).getApplicationContext();
        if (!(application instanceof Application)) throw new SecurityException("Physical application required");
        AppRuntimeGateway value = installed;
        if (value != null && value.application != application) throw new SecurityException("Different physical application");
        return value;
    }
    /** Null only before installation. Failure of an installed route never means legacy fallback. */
    public static ServiceAccess services(Context physical) {
        AppRuntimeGateway gateway = current(physical);
        if (gateway == null) return null;
        ServiceAccess result = Objects.requireNonNull(gateway.backend.serviceAccess());
        if (result.application != gateway.application) throw new SecurityException("Different physical service access");
        return result;
    }
    /**
     * Typed service ingress onto the same serial owner lane. Receipts mean the gateway method
     * actually returned, not that its later main delivery, native resource or service drained.
     * The transport/selection registry obligations remain with that exact factory throughout.
     */
    public static final class ServiceAccess {
        private final Application application;
        private final com.subhub.app.service.RuntimeCaptureHost.Gateway gateway;
        private final java.util.concurrent.Executor owner;
        private final java.util.function.Consumer<Throwable> failureFence;
        ServiceAccess(Application application, com.subhub.app.service.RuntimeCaptureHost.Gateway gateway,
                java.util.concurrent.Executor owner, java.util.function.Consumer<Throwable> failureFence) {
            this.application=Objects.requireNonNull(application); this.gateway=Objects.requireNonNull(gateway);
            this.owner=Objects.requireNonNull(owner); this.failureFence=Objects.requireNonNull(failureFence);
        }
        public CompletableFuture<Void> accessibilityConnected(com.subhub.app.service.RuntimeCaptureHost.Connection connection,
                com.subhub.app.service.RuntimeCaptureHost.Completion completion) {
            Objects.requireNonNull(connection);Objects.requireNonNull(completion);
            return dispatch(()->gateway.accessibilityConnected(connection,completion));
        }
        public CompletableFuture<Void> claimProjection(com.subhub.app.service.RuntimeCaptureHost.Connection connection,
                String token,com.subhub.app.service.RuntimeCaptureHost.Completion completion) {
            Objects.requireNonNull(connection);Objects.requireNonNull(token);Objects.requireNonNull(completion);
            return dispatch(()->gateway.claimProjection(connection,token,completion));
        }
        public CompletableFuture<Void> disconnected(com.subhub.app.service.RuntimeCaptureHost.Connection connection) {
            Objects.requireNonNull(connection);return dispatch(()->gateway.disconnected(connection));
        }
        public CompletableFuture<Void> rejected(com.subhub.app.service.RuntimeCaptureHost.Connection connection,
                com.subhub.app.service.RuntimeCaptureHost.Request request,com.subhub.app.service.RuntimeCaptureHost.Rejection reason) {
            Objects.requireNonNull(connection);Objects.requireNonNull(request);Objects.requireNonNull(reason);
            return dispatch(()->gateway.rejected(connection,request,reason));
        }
        public CompletableFuture<Void> attachmentDrained(com.subhub.app.service.RuntimeCaptureHost.Connection connection,
                com.subhub.app.service.RuntimeCaptureHost.Selection selection) {
            Objects.requireNonNull(connection);Objects.requireNonNull(selection);
            return dispatch(()->gateway.attachmentDrained(connection,selection));
        }
        private CompletableFuture<Void> dispatch(Runnable action) {
            Ingress ingress=new Ingress(action);
            Throwable failed=null;
            try {owner.execute(ingress::run);}
            catch(RuntimeException|Error uncertain){failed=uncertain;fence(uncertain);}
            ingress.dispatched(failed);return ingress.result;
        }
        private void fence(Throwable failure) {
            // A broken observer must not convert unknown dispatch into an admitted success.
            try {failureFence.accept(failure);}catch(RuntimeException|Error observerFailure){
                if(observerFailure!=failure)try{failure.addSuppressed(observerFailure);}catch(RuntimeException|Error ignored){/* Failure receipt still wins. */}
            }
        }
        private final class Ingress {
            final Runnable action;final CompletableFuture<Void> result=new CompletableFuture<>();
            final java.util.concurrent.atomic.AtomicBoolean entered=new java.util.concurrent.atomic.AtomicBoolean();
            boolean returned,dispatched,completed;Throwable actionFailure,dispatchFailure;
            Ingress(Runnable action){this.action=action;result.whenComplete((v,f)->{if(result.isCancelled())fence(new java.util.concurrent.CancellationException("Service ingress response withdrawn"));});}
            void run(){
                if(!entered.compareAndSet(false,true))return;
                Throwable failure=null;
                try {action.run();}catch(RuntimeException|Error failed){failure=failed;fence(failed);}
                synchronized(this){actionFailure=failure;returned=true;}finish();
            }
            void dispatched(Throwable failure){synchronized(this){dispatchFailure=failure;dispatched=true;}finish();}
            void finish(){
                Throwable failure;
                synchronized(this){
                    if(completed||!dispatched||!returned&&dispatchFailure==null)return;
                    completed=true;failure=dispatchFailure!=null?dispatchFailure:actionFailure;
                }
                if(failure==null)result.complete(null);else result.completeExceptionally(failure);
            }
        }
    }
    public CompletableFuture<DeviceStart> deviceStart(DeviceStartSpec specification) {
        return Objects.requireNonNull(backend.deviceStart(Objects.requireNonNull(specification)));
    }
    public CompletableFuture<InternalStart> internalStart(InternalStartSpec specification) {
        return Objects.requireNonNull(backend.internalStart(Objects.requireNonNull(specification)));
    }
    public CompletableFuture<InternalStatus> internalStatus(InternalStartSpec specification) {
        return Objects.requireNonNull(backend.internalStatus(Objects.requireNonNull(specification)));
    }
    public CompletableFuture<Boolean> endInternal(InternalStartSpec specification, RuntimeLease.Identity owner) {
        return Objects.requireNonNull(backend.endInternal(Objects.requireNonNull(specification), Objects.requireNonNull(owner)));
    }
    /** Completes true only when the exact local DEVICE owner has durably retired. */
    public CompletableFuture<Boolean> endLocalDevice(RuntimeSessionIdentity.ComponentObservation expected,
            long controllerRevision) {
        return Objects.requireNonNull(backend.endLocalDevice(Objects.requireNonNull(expected), controllerRevision, false));
    }

    public CompletableFuture<Boolean> endSubDevice(RuntimeSessionIdentity.ComponentObservation expected,
            long controllerRevision) {
        return Objects.requireNonNull(backend.endLocalDevice(Objects.requireNonNull(expected), controllerRevision, true));
    }
    public CompletableFuture<StartResult> rearmDevice(RearmReason reason,
            RuntimeSessionIdentity.ComponentObservation expected, Runnable admittedLegacyAction) {
        return Objects.requireNonNull(backend.rearmDevice(Objects.requireNonNull(reason),
                Objects.requireNonNull(expected), Objects.requireNonNull(admittedLegacyAction)));
    }
    /**
     * Entry writers call this before entering their existing Runtime lock and hold it through all
     * writes/synchronous effects. Installed mode rejects a missing exact continuation capability;
     * a normal role flag, captured signature or active DEVICE ID alone is insufficient.
     */
    public static DeviceMutationPermit admitDeviceMutation(Context physical, Mutation mutation) {
        Objects.requireNonNull(mutation);
        // Registered debug fixtures keep their stores isolated. Even these exact scopes cannot
        // acquire the installed gateway or continue through a sealed legacy boundary.
        Context scope = Objects.requireNonNull(physical).getApplicationContext();
        if (!(scope instanceof Application)
                && com.subhub.app.remote.RemoteSessionNative.legacyFixtureApplication(scope) != null) {
            LegacyWork counted = beginLegacyWork(physical);
            return counted::close;
        }
        AppRuntimeGateway gateway = current(physical);
        if (gateway == null) {
            LegacyWork counted = beginLegacyWork(physical);
            return counted::close;
        }
        return Objects.requireNonNull(gateway.backend.admitDeviceMutation(mutation));
    }
    /**
     * Strict new managed lifecycle boundary. A copied identity only constrains comparison; the
     * installed backend must find an already-held exact executable phase/owner continuation.
     * Unlike generic old setters, managed transitions can never use preinstallation legacy work.
     */
    public static DeviceMutationPermit admitManagedDeviceMutation(Context physical,RuntimeLease.Identity expected,
            Mutation mutation,ManagedDevicePhase phase) {
        Objects.requireNonNull(expected);Objects.requireNonNull(mutation);Objects.requireNonNull(phase);
        if(expected.target.kind!=RuntimeTarget.Kind.DEVICE)throw new DeviceAdmissionException("Not a DEVICE lifecycle owner");
        AppRuntimeGateway gateway=current(physical);
        if(gateway==null)throw new DeviceAdmissionException("Managed DEVICE lifecycle requires the installed owner");
        return Objects.requireNonNull(gateway.backend.admitManagedDeviceMutation(expected,mutation,phase));
    }

}
