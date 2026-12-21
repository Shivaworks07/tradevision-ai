package com.tradevision.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class YahooRateGuardTest {

    private final AtomicLong nowMs = new AtomicLong(1_800_000_000_000L);
    private final Clock clock = new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
    };
    private final YahooRateGuard guard = new YahooRateGuard(clock);

    @Test
    @DisplayName("Only a 429 starts a pause; other failures do not")
    void onlyA429Pauses() {
        guard.noteFailure(500, null, "x");
        guard.noteFailure(404, null, "x");
        assertThat(guard.isBlocked()).isFalse();

        guard.noteFailure(429, null, "x");
        assertThat(guard.isBlocked()).isTrue();
        assertThat(guard.blockedSecondsLeft()).isEqualTo(60);
    }

    @Test
    @DisplayName("Retry-After wins when Yahoo sends it, capped at 15 minutes")
    void retryAfterIsFollowed() {
        guard.noteFailure(429, "120", "x");
        assertThat(guard.blockedSecondsLeft()).isEqualTo(120);
        assertThat(YahooRateGuard.pauseSeconds(1, 7200L)).isEqualTo(900);
    }

    @Test
    @DisplayName("429s in a row double the pause up to 15 minutes; a good answer starts small again")
    void pauseGrowsAndResets() {
        assertThat(YahooRateGuard.pauseSeconds(1, null)).isEqualTo(60);
        assertThat(YahooRateGuard.pauseSeconds(2, null)).isEqualTo(120);
        assertThat(YahooRateGuard.pauseSeconds(4, null)).isEqualTo(480);
        assertThat(YahooRateGuard.pauseSeconds(9, null)).isEqualTo(900);

        guard.noteFailure(429, null, "x");
        nowMs.addAndGet(61_000);
        assertThat(guard.isBlocked()).isFalse();
        guard.noteFailure(429, null, "x");
        assertThat(guard.blockedSecondsLeft()).isEqualTo(120);

        nowMs.addAndGet(121_000);
        guard.noteSuccess();
        guard.noteFailure(429, null, "x");
        assertThat(guard.blockedSecondsLeft()).isEqualTo(60);
    }

    @Test
    @DisplayName("A shorter new pause never cuts an existing longer one short")
    void keepsTheLaterEnd() {
        guard.noteFailure(429, "600", "x");
        guard.noteFailure(429, "10", "x");
        assertThat(guard.blockedSecondsLeft()).isEqualTo(600);
    }

    @org.junit.jupiter.api.Test
    void browserHeaders_sendABrowserUserAgentAndJson() throws Exception {
        var request = new org.springframework.mock.http.client.MockClientHttpRequest(
            org.springframework.http.HttpMethod.GET, java.net.URI.create("https://query1.finance.yahoo.com/v8/finance/chart/%5ENSEI"));
        YahooRateGuard.browserHeaders().intercept(request, new byte[0],
            (req, body) -> new org.springframework.mock.http.client.MockClientHttpResponse(new byte[0], org.springframework.http.HttpStatus.OK));
        org.assertj.core.api.Assertions.assertThat(request.getHeaders().getFirst("User-Agent")).startsWith("Mozilla/5.0").contains("Chrome/");
        org.assertj.core.api.Assertions.assertThat(request.getHeaders().getAccept()).contains(org.springframework.http.MediaType.APPLICATION_JSON);
    }
}
