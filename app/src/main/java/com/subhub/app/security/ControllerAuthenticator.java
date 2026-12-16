package com.subhub.app.security;

/** Result of checking a paired peer's controller code. */
public final class ControllerAuthenticator {
    public enum Result { SUCCESS, INVALID, THROTTLED, UNAVAILABLE }

    private ControllerAuthenticator() {}

}
