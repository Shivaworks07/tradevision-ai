package com.tradevision.service.angelone;

/** A call Angel One refused or that did not reach it. The message is safe to show the user. */
public class AngelOneException extends RuntimeException {
    private final String errorCode;
    private final boolean sessionExpired;
    private final boolean outcomeUnknown;

    public AngelOneException(String message, String errorCode, boolean sessionExpired) {
        this(message, errorCode, sessionExpired, false);
    }

    public AngelOneException(String message, String errorCode, boolean sessionExpired, boolean outcomeUnknown) {
        super(message);
        this.errorCode = errorCode == null ? "" : errorCode;
        this.sessionExpired = sessionExpired;
        this.outcomeUnknown = outcomeUnknown;
    }

    public String getErrorCode() { return errorCode; }

    /** True when signing in again may fix it (expired or invalid session token). */
    public boolean isSessionExpired() { return sessionExpired; }

    /**
     * True when the request may have reached Angel One and been acted on even though no clear
     * answer came back: a timeout, a dropped connection, a server error (5xx) or an unreadable
     * reply. For an order this means "placed or not, we cannot tell": never treat it as a refusal.
     */
    public boolean isOutcomeUnknown() { return outcomeUnknown; }
}
