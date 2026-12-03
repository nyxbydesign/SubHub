package com.subhub.app.people;

import android.content.Context;

/** App integration point for a transport-owned remote repository. */
public final class People {
    private static volatile PersonRepository remote;
    private static volatile java.util.function.BooleanSupplier remoteAuthority = () -> false;
    private static volatile ConnectionUi connectionUi;
    private static volatile java.util.function.UnaryOperator<PersonSnapshot> localProjection=java.util.function.UnaryOperator.identity();
    private static volatile com.subhub.app.security.KeyholderProvider keyholder=new com.subhub.app.security.KeyholderProvider() {
        public State state(){return State.UNAVAILABLE;}
        public String assignedDomName(){return "";}
        public com.subhub.app.security.ControllerAuthenticator.Result verifyCode(String code){return com.subhub.app.security.ControllerAuthenticator.Result.UNAVAILABLE;}
    };
    public static com.subhub.app.security.KeyholderProvider keyholder(){return keyholder;}
    public static void installKeyholder(com.subhub.app.security.KeyholderProvider provider) {
        java.util.Objects.requireNonNull(provider);
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            com.subhub.app.security.ControllerPinManager.lockNow();
            keyholder = provider;
        }
        com.subhub.app.security.ControllerPinManager.isDomModeActive();
    }
    private People() {}

    public static PersonRepository repository(Context context) {
        Context application=context.getApplicationContext();
        LocalPersonRepository local=new LocalPersonRepository(application);
        return new PersonDirectory(new PersonRepository() {
            @Override public java.util.List<PersonId> people(){return
                    com.subhub.app.security.DeviceRolePreferences.supportsSub(application)
                            ? local.people() : java.util.Collections.emptyList();}
            @Override public PersonSnapshot load(PersonId id){return localProjection.apply(local.load(id));}
            @Override public PersonSnapshot loadSummary(PersonId id){return localProjection.apply(local.loadSummary(id));}
            @Override public PersonSnapshot loadForPage(PersonId id, boolean includeContract){
                return localProjection.apply(local.loadForPage(id, includeContract));
            }
        }, remote, new InternalPersonRepository(application));
    }

    static PersonSnapshot localContract(Context context) {
        return localProjection.apply(new LocalPersonRepository(context).loadContract());
    }

    static PersonSnapshot localOverview(Context context) {
        PersonSnapshot result = localProjection.apply(new LocalPersonRepository(context).loadOverview());
        if (result == null || !PersonId.LOCAL.equals(result.id))
            throw new IllegalStateException("Person identity mismatch");
        return result;
    }

    public static void installRemoteRepository(PersonRepository repository) { remote = repository; }
    public static void installConnectionUi(ConnectionUi ui) { connectionUi = ui; }
    public static ConnectionUi connectionUi() { return connectionUi; }
    public static void installLocalProjection(java.util.function.UnaryOperator<PersonSnapshot> projection){localProjection=java.util.Objects.requireNonNull(projection);}

    /** The pairing owner supplies durable authority; UI mode never grants remote permission. */
    public static void installRemoteAuthority(java.util.function.BooleanSupplier authority) {
        synchronized (com.subhub.app.appmode.RuntimeSessionIdentity.LOCK) {
            remoteAuthority = java.util.Objects.requireNonNull(authority);
            com.subhub.app.security.ControllerPinManager.lockNow();
        }
    }

    public static boolean isLocalConfigurationAllowed() {
        try { return !remoteAuthority.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }
}
