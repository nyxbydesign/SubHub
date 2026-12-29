package com.subhub.app.remote;

import android.content.Context;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.people.People;
import com.subhub.app.security.ControllerPinManager;
import com.subhub.app.security.DeviceRolePreferences;
import com.subhub.app.security.KeyholderProvider;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.settings.SettingsRepository;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;

/** Observes current workspace and keyholder authority outside SQL; a displayed or persisted review supplies no authorization. */
final class LocalRelationshipAuthority {
    private final Context context;
    private final RemoteStore store;
    private final FormalRelationshipClock.Source clock;
    static final class Observation {
        private final KeyholderProvider provider;
        private final String scope;
        private final Inputs inputs;
        private final boolean adminActive;
        private final KeyholderProvider.State state;
        private final DeviceRolePreferences.Mode role;
        private final boolean remoteSession, localDomWorkspace;
        private final long workspaceRevision;
        private final FormalRelationshipClock.Sample clock;
        private Observation(KeyholderProvider provider, Inputs inputs, boolean adminActive, FormalRelationshipClock.Sample clock,
                KeyholderProvider.State state, DeviceRolePreferences.Mode role, boolean remoteSession,
                boolean localDomWorkspace, long workspaceRevision) {
            this.provider = provider; this.inputs = inputs; this.adminActive = adminActive;
            this.scope = inputs.scope(adminActive); this.clock = clock;
            this.state = state; this.role = role; this.remoteSession = remoteSession;
            this.localDomWorkspace = localDomWorkspace; this.workspaceRevision = workspaceRevision;
        }
    }
    LocalRelationshipAuthority(Context context, RemoteStore store, FormalRelationshipClock.Source clock) {
        this.context = context.getApplicationContext(); this.store = store; this.clock = clock;
    }
    private static final class Inputs {
        final String chosen; final boolean consent, requested;
        Inputs(String chosen, boolean consent, boolean requested) { this.chosen = chosen; this.consent = consent; this.requested = requested; }
        String scope(boolean adminActive) {
            return digest(new JSONArray().put(chosen).put(consent).put(requested).put(consent && requested && adminActive).toString());
        }
        boolean same(Inputs other) { return consent == other.consent && requested == other.requested && chosen.equals(other.chosen); }
    }
    /** Only fenced local preference values; never calls the effective-policy/platform accessor. */
    private Inputs inputs() {
        JSONArray chosen = new JSONArray();
        for (String feature : new String[]{"censor", "limits", "wallet", "subliminal", "popup", "tasks"})
            chosen.put(feature).put(SubFeaturePolicy.chosen(context, feature));
        boolean consent = context.getSharedPreferences(SubFeaturePolicy.STORE, 0).getBoolean("hardcore_locally_consented", false);
        boolean requested = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0)
                .getBoolean(com.subhub.app.security.HardcoreModeManager.KEY_REQUESTED, false);
        return new Inputs(chosen.toString(), consent, requested);
    }
    static String digest(String value) { return RemoteProtocol.sha256(value.getBytes(StandardCharsets.UTF_8)); }
    Observation observe() { return observe(false,false); }
    Observation observeRead() { return observe(true,true); }
    private Observation observe(boolean readOnly,boolean independentDom) {
        if (Thread.holdsLock(store) || Thread.holdsLock(SubFeaturePolicy.LOCK) || Thread.holdsLock(RuntimeSessionIdentity.LOCK))
            throw new IllegalStateException("Observe local authority outside locks");
        FormalRelationshipClock.Sample before = clock.observe();
        long workspaceRevision=ControllerPinManager.domWorkspaceRevision();
        boolean localDomWorkspace=ControllerPinManager.isLocalDomWorkspaceUnlocked();
        KeyholderProvider provider = People.keyholder();
        boolean remoteSession = ControllerPinManager.isSessionUnlocked();
        // Unknown incoming authority is not a prerequisite for an independently authenticated Dom view.
        KeyholderProvider.State state=independentDom&&localDomWorkspace?KeyholderProvider.State.UNAVAILABLE:provider.state();
        DeviceRolePreferences.Mode role = DeviceRolePreferences.get(context);
        if (!readOnly && (state != KeyholderProvider.State.NONE || !localDomWorkspace
                || role != DeviceRolePreferences.Mode.BOTH))
            throw new SecurityException("Local controller authority required");
        Inputs inputs;
        synchronized (SubFeaturePolicy.LOCK) { inputs = inputs(); }
        // DevicePolicyManager may cross a Binder boundary; acquire it outside every authority lock.
        boolean adminActive = inputs.consent && inputs.requested
                && new com.subhub.app.security.HardcoreModeManager(context).isAdminActive();
        Observation result = new Observation(provider, inputs, adminActive, before, state, role,
                remoteSession, localDomWorkspace, workspaceRevision);
        FormalRelationshipClock.Sample after = clock.observe();
        synchronized (SubFeaturePolicy.LOCK) {
            if (!inputs.same(inputs())) throw new SecurityException("Local consent changed during observation");
        }
        if (!FormalRelationshipClock.consistent(before, after) || after.elapsed - before.elapsed > 5000
                || People.keyholder() != provider || role != DeviceRolePreferences.get(context)
                || remoteSession != ControllerPinManager.isSessionUnlocked()
                || workspaceRevision!=ControllerPinManager.domWorkspaceRevision()
                || localDomWorkspace!=ControllerPinManager.isLocalDomWorkspaceUnlocked())
            throw new SecurityException("Local controller authority changed");
        return result;
    }
    enum NewCommand { KEYHOLDER, ENROLLMENT }
    Observation observeCommand(RemoteProtocol.Role capability,NewCommand command){
        Observation observed=observe(true,capability==RemoteProtocol.Role.DOM&&command==NewCommand.KEYHOLDER);requireCommandInputs(observed,capability,command);return observed;
    }
    private void requireCommandInputs(Observation observed,RemoteProtocol.Role capability,NewCommand command){
        if (capability == RemoteProtocol.Role.DOM ? !supportsDom(observed) : !supportsSub(observed))
            throw new SecurityException("Device capability required");
        if (command == NewCommand.ENROLLMENT) {
            if (observed.state != KeyholderProvider.State.NONE)
                throw new SecurityException("Current keyholder unavailable for enrollment");
            return;
        }
        // The local Dom workspace owns outgoing relationships. Incoming controller operations require OTP.
        if (capability == RemoteProtocol.Role.DOM) {
            if (!observed.localDomWorkspace) throw new SecurityException("Dom workspace required");
            return;
        }
        if (observed.state != KeyholderProvider.State.READY || !observed.remoteSession)
            throw new SecurityException("Keyholder access required");
    }
    void requireCommand(Observation observed,FormalRelationshipClock.Sample now,RemoteProtocol.Role capability,NewCommand command){
        requireRead(observed,now);requireCommandInputs(observed,capability,command);
    }
    /** No platform/provider/Keystore query under these locks; time is a fresh cheap transition sample. */
    void require(Observation observed, FormalRelationshipClock.Sample current) {
        requireRead(observed,current);
        if(observed.state!=KeyholderProvider.State.NONE||!observed.localDomWorkspace
                ||DeviceRolePreferences.get(context)!=DeviceRolePreferences.Mode.BOTH)
            throw new SecurityException("Local controller authority changed");
        FormalRelationshipStore.rejectOtherLegacyDom(store.getWritableDatabase(), "", "");
    }
    void requireRead(Observation observed, FormalRelationshipClock.Sample current) {
        if (!Thread.holdsLock(SubFeaturePolicy.LOCK) || !Thread.holdsLock(store)
                || !Thread.holdsLock(RuntimeSessionIdentity.LOCK)) throw new IllegalStateException("Authority lock order required");
        if (observed == null || People.keyholder() != observed.provider || ControllerPinManager.isSessionUnlocked()!=observed.remoteSession
                || observed.workspaceRevision!=ControllerPinManager.domWorkspaceRevision()
                || observed.localDomWorkspace!=ControllerPinManager.isLocalDomWorkspaceUnlocked()
                || DeviceRolePreferences.get(context) != observed.role
                || !observed.inputs.same(inputs())
                || !observed.scope.equals(observed.inputs.scope(observed.adminActive))
                || !FormalRelationshipClock.consistent(observed.clock, current)
                || current.elapsed - observed.clock.elapsed > 5000)
            throw new SecurityException("Local controller authority changed");
    }
    /** Prepared outside the session monitor; its check reads only already-loaded raw preferences/references. */
    ProfileReadFence prepareProfileFence(Observation observed){
        android.content.SharedPreferences preferences = context.getSharedPreferences(SettingsRepository.PREFERENCES_NAME, 0);
        preferences.contains(DeviceRolePreferences.KEY_MODE);
        return new ProfileReadFence(observed, preferences);
    }
    final class ProfileReadFence {
        private final Observation observed;
        private final android.content.SharedPreferences preferences;
        ProfileReadFence(Observation observed, android.content.SharedPreferences preferences) {
            this.observed = observed; this.preferences = preferences;
        }
        void requireCurrent() {
            if (!Thread.holdsLock(RuntimeSessionIdentity.LOCK)) throw new IllegalStateException("Session-read boundary required");
            DeviceRolePreferences.Mode role;
            try {
                role = DeviceRolePreferences.Mode.valueOf(preferences.getString(DeviceRolePreferences.KEY_MODE, "BOTH"));
            } catch (IllegalArgumentException | ClassCastException invalid) {
                role = DeviceRolePreferences.Mode.BOTH;
            }
            if (People.keyholder() != observed.provider || ControllerPinManager.isSessionUnlocked() != observed.remoteSession
                    || role != observed.role || observed.workspaceRevision != ControllerPinManager.domWorkspaceRevision()
                    || observed.localDomWorkspace != ControllerPinManager.isLocalDomWorkspaceUnlocked())
                throw new SecurityException("Profile read authority changed");
        }
    }
    boolean domView(Observation observed) {
        return supportsDom(observed) && observed.localDomWorkspace;
    }
    boolean supportsDom(Observation observed){return observed.role!=DeviceRolePreferences.Mode.SUB_ONLY;}
    boolean supportsSub(Observation observed){return observed.role!=DeviceRolePreferences.Mode.DOM_ONLY;}
    String snapshotScope(Observation observed){return digest(observed.scope+":"+observed.role.name()+":"+observed.remoteSession+":"+observed.state.name()+":"+observed.localDomWorkspace+":"+observed.workspaceRevision);}
    String observedScope(Observation observed) { return observed.scope; }
    FormalRelationshipClock.Sample anchor(Observation observed) { return observed.clock; }
    boolean sameSource(Observation original, Observation current) {
        return original != null && current != null && original.provider == current.provider
                && original.role == current.role && original.remoteSession == current.remoteSession
                && original.scope.equals(current.scope)
                && original.workspaceRevision==current.workspaceRevision&&original.localDomWorkspace==current.localDomWorkspace;
    }
}
