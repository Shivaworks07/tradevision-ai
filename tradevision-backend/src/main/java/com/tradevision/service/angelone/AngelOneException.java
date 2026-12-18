package com.tradevision.service.angelone;

/** A call Angel One refused or that did not reach it. The message is safe to show the user. */
public class AngelOneException extends RuntimeException {
    private final String errorCode;
    private final boolean sessionExpired;

    public AngelOneException(String message, String errorCode, boolean sessionExpired) {
        super(message);
        this.errorCode = errorCode == null ? "" : errorCode;
        this.sessionExpired = sessionExpired;
    }

    public String getErrorCode() { return errorCode; }

    /** True when signing in again may fix it (expired or invalid session token). */
    public boolean isSessionExpired() { return sessionExpired; }
}
