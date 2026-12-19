package com.tradevision.service;

import com.tradevision.config.StartupState;
import org.springframework.stereotype.Component;

/**
 * The stock bot's account-level guards, kept apart from the crypto engine's: per-user limits on
 * Angel One sign-ins (SEC-01), the emailed code needed to switch to live trading (SB-13), and
 * whether the database confirmed one stock bot account per user (PLAT-01).
 */
@Component
public class StockBotSafety {

    /** OTP purpose for switching the stock bot to live; separate from the crypto step-up codes. */
    static final String LIVE_OTP_PURPOSE = "STOCK_LIVE_STEPUP";
    static final String SIGN_IN_LIMIT = "stock_bot_signin_by_user";
    static final long SIGN_IN_WINDOW_SEC = 15 * 60;
    /** Sign-ins with new details (connect) per user per window. Angel One locks an account after repeated wrong PINs. */
    static final int CONNECT_PER_WINDOW = 5;
    /** Test sign-ins and live-switch PIN checks per user per window. */
    static final int CHECKS_PER_WINDOW = 10;

    private final DistributedRateLimitService rateLimits;
    private final AuthService auth;
    private final StartupState startup;

    public StockBotSafety(DistributedRateLimitService rateLimits, AuthService auth, StartupState startup) {
        this.rateLimits = rateLimits;
        this.auth = auth;
        this.startup = startup;
    }

    /** Throws when this user has tried to sign in to Angel One too often lately. */
    public void checkConnectRate(String userId) {
        check(userId + ":connect", CONNECT_PER_WINDOW);
    }

    /** Throws when this user has run too many sign-in tests or live-switch PIN checks lately. */
    public void checkSignInCheckRate(String userId) {
        check(userId + ":check", CHECKS_PER_WINDOW);
    }

    private void check(String key, int max) {
        if (!rateLimits.allow(SIGN_IN_LIMIT, key, max, SIGN_IN_WINDOW_SEC)) {
            throw new IllegalStateException("Too many Angel One sign-in attempts. Wait 15 minutes and try again.");
        }
    }

    /** Emails (or texts) the user a one-time code for switching the stock bot to live. */
    public void sendLiveOtp(String userId) {
        var resp = auth.sendStepUpOtp(userId, LIVE_OTP_PURPOSE);
        if (!resp.isSuccess()) throw new IllegalArgumentException(String.valueOf(resp.getMessage()));
    }

    /** Checks and uses up the live-switch code. Throws IllegalArgumentException when it is missing, wrong or expired. */
    public void verifyLiveOtp(String userId, String code) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("Enter the code we sent to your email to turn on live trading.");
        }
        auth.verifyStepUpOtp(userId, LIVE_OTP_PURPOSE, code.trim());
    }

    /** False when the one-account-per-user index could not be confirmed: live buys pause until it is fixed. */
    public boolean liveBuysAllowed() {
        return startup.isStockBotIndexesOk();
    }
}
