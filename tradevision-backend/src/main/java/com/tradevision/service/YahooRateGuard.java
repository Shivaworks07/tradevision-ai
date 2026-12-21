package com.tradevision.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Yahoo answers "429 Too Many Requests" when the server's address sends too much -- on a shared
 * cloud address that can happen even when this app sends little. Every Yahoo caller (the stock
 * bot's quotes, the saved-call checker and the browser proxy) shares this one pause, so they stop
 * together instead of each one keeping the limit alive.
 *
 * The pause follows Yahoo's Retry-After when it sends one. Otherwise it starts at 60 seconds and
 * doubles with each 429 in a row, up to 15 minutes; any successful Yahoo answer resets that.
 */
@Component
public class YahooRateGuard {

    /**
     * Sent on every Yahoo request. Yahoo answers requests that look like a script (Java's default
     * User-Agent, or none) with 429, which paused every Yahoo caller here, the stock bot included.
     */
    public static final String USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36";

    /** Adds the browser User-Agent and a JSON Accept header to a RestTemplate's requests. */
    public static org.springframework.http.client.ClientHttpRequestInterceptor browserHeaders() {
        return (request, body, execution) -> {
            request.getHeaders().set(org.springframework.http.HttpHeaders.USER_AGENT, USER_AGENT);
            if (request.getHeaders().getAccept().isEmpty()) {
                request.getHeaders().setAccept(java.util.List.of(org.springframework.http.MediaType.APPLICATION_JSON));
            }
            return execution.execute(request, body);
        };
    }

    private static final Logger log = LoggerFactory.getLogger(YahooRateGuard.class);
    static final long FIRST_PAUSE_SECONDS = 60;
    static final long MAX_PAUSE_SECONDS = 15 * 60;

    private final Clock clock;
    private final AtomicLong blockedUntilMs = new AtomicLong(0);
    private final AtomicInteger limitsInARow = new AtomicInteger(0);

    public YahooRateGuard() {
        this(Clock.systemUTC());
    }

    YahooRateGuard(Clock clock) {
        this.clock = clock;
    }

    public boolean isBlocked() {
        return clock.millis() < blockedUntilMs.get();
    }

    public long blockedSecondsLeft() {
        long left = blockedUntilMs.get() - clock.millis();
        return left <= 0 ? 0 : (left + 999) / 1000;
    }

    /** Records a Yahoo answer that failed with this status; only 429 starts a pause. */
    public void noteFailure(int status, String retryAfterHeader, String what) {
        if (status != 429) return;
        int streak = limitsInARow.incrementAndGet();
        long seconds = pauseSeconds(streak, parseSeconds(retryAfterHeader));
        long until = clock.millis() + seconds * 1000;
        long kept = blockedUntilMs.accumulateAndGet(until, Math::max);
        log.warn("Yahoo is limiting this server (429 on {}); pausing every Yahoo call for {}s, until {}.",
            what, seconds, Instant.ofEpochMilli(kept));
    }

    /** Any good Yahoo answer ends the run of 429s, so the next pause starts small again. */
    public void noteSuccess() {
        limitsInARow.set(0);
    }

    static long pauseSeconds(int limitsInARow, Long retryAfterSeconds) {
        if (retryAfterSeconds != null && retryAfterSeconds > 0) return Math.min(retryAfterSeconds, MAX_PAUSE_SECONDS);
        long seconds = FIRST_PAUSE_SECONDS << Math.min(Math.max(limitsInARow - 1, 0), 10);
        return Math.min(seconds, MAX_PAUSE_SECONDS);
    }

    private static Long parseSeconds(String header) {
        if (header == null || header.isBlank()) return null;
        try {
            return Long.parseLong(header.trim());
        } catch (NumberFormatException e) {
            return null;   // an HTTP-date form: fall back to the default pause
        }
    }
}
