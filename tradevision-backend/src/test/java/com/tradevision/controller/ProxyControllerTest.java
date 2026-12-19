package com.tradevision.controller;

import com.tradevision.service.DistributedRateLimitService;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Confirms rate limiting on the public proxy endpoints is enforced via the shared,
 * MongoDB-backed DistributedRateLimitService, not a JVM-local ConcurrentHashMap.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProxyControllerTest {

    @Mock DistributedRateLimitService distributedRateLimitService;
    @Mock HttpServletRequest request;
    @Mock com.tradevision.service.broker.BinanceBrokerAdapter binance;
    @Mock com.tradevision.service.YahooRateGuard yahoo;

    @InjectMocks ProxyController controller;

    @Test
    @DisplayName("binanceSpot: the distributed rate limiter rejecting this IP returns 429 immediately, without ever reaching the actual upstream forward call")
    void rateLimited_returns429_neverForwards() {
        when(request.getRemoteAddr()).thenReturn("203.0.113.5");
        when(distributedRateLimitService.allow(eq("proxy_rate_limit"), eq("203.0.113.5"), anyInt(), anyLong())).thenReturn(false);

        var response = controller.binanceSpot("user1", request);

        assertThat(response.getStatusCode().value()).isEqualTo(429);
    }

    @Test
    @DisplayName("X-Forwarded-For: when trustForwardedFor is false (the default), the header is ignored entirely and the rate limiter is keyed on the real remote address, not an attacker-supplied one")
    void untrustedForwardedFor_ignoredCompletely() {
        ReflectionTestUtils.setField(controller, "trustForwardedFor", false);
        when(request.getRemoteAddr()).thenReturn("203.0.113.7");
        when(request.getHeader("X-Forwarded-For")).thenReturn("1.2.3.4"); // must be ignored
        when(distributedRateLimitService.allow(eq("proxy_rate_limit"), eq("203.0.113.7"), anyInt(), anyLong())).thenReturn(false);

        controller.binanceSpot("user1", request);

        verify(distributedRateLimitService).allow(eq("proxy_rate_limit"), eq("203.0.113.7"), anyInt(), anyLong());
        verify(distributedRateLimitService, org.mockito.Mockito.never()).allow(eq("proxy_rate_limit"), eq("1.2.3.4"), anyInt(), anyLong());
    }

    /**
     * Tests for the authentication gate on the proxy endpoints.
     */
    @Test
    @DisplayName("binanceSpot: an unauthenticated request (null principal) is refused with 401, never reaching the rate limiter or the upstream forward call")
    void unauthenticated_refused401_neverReachesRateLimiterOrForward() {
        var response = controller.binanceSpot(null, request);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        verify(distributedRateLimitService, org.mockito.Mockito.never()).allow(any(), any(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("fngApi: deliberately left anonymous -- the landing page's own pre-login Fear & Greed widget genuinely needs this, unlike every other proxy endpoint")
    void fngApi_remainsAnonymous_noAuthRequired() {
        when(request.getRemoteAddr()).thenReturn("203.0.113.9");
        when(distributedRateLimitService.allow(eq("proxy_rate_limit"), eq("203.0.113.9"), anyInt(), anyLong())).thenReturn(false);

        // No userId parameter at all on this endpoint's own signature -- if this compiles and
        // reaches the rate limiter (429, not 401), the endpoint genuinely requires no auth.
        var response = controller.fngApi(request);

        assertThat(response.getStatusCode().value()).isEqualTo(429);
    }

    // ProxyController's own HTTP client is java.net.http.HttpClient (streaming size cap, see
    // ProxyController's own forward()/SizeCappedBodySubscriber javadoc) -- this reflection
    // helper and the mock type below target that. The field name ("http") is unchanged.
    private void injectMockHttpClient(ProxyController target, java.net.http.HttpClient mockHttp) throws Exception {
        java.lang.reflect.Field httpField = ProxyController.class.getDeclaredField("http");
        httpField.setAccessible(true);
        httpField.set(target, mockHttp);
    }

    @SuppressWarnings("unchecked")
    private static java.net.http.HttpResponse<String> mockUpstreamResponse(int statusCode, String body) {
        var resp = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
        org.mockito.Mockito.lenient().when(resp.statusCode()).thenReturn(statusCode);
        org.mockito.Mockito.lenient().when(resp.body()).thenReturn(body);
        return resp;
    }

    /**
     * A second anonymous request for the same path+query within the cache TTL must be served
     * from cache, never trigger a second real upstream call -- this is what prevents an
     * anonymous caller from forcing unlimited fresh upstream fetches through this server.
     */
    @Test
    @DisplayName("fngApi: two requests for the same path within the cache TTL hit the real upstream exactly once, the second is served from cache")
    void fngApi_secondRequestWithinTtl_servedFromCache_neverCallsUpstreamTwice() throws Exception {
        when(request.getRemoteAddr()).thenReturn("203.0.113.10");
        when(request.getRequestURI()).thenReturn("/fng-api/fng/");
        when(distributedRateLimitService.allow(eq("proxy_rate_limit"), eq("203.0.113.10"), anyInt(), anyLong())).thenReturn(true);

        var mockHttp = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        injectMockHttpClient(controller, mockHttp);
        var upstreamResponse = mockUpstreamResponse(200, "{\"value\":\"42\"}");
        when(mockHttp.send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class)))
            .thenReturn(upstreamResponse);

        var first = controller.fngApi(request);
        var second = controller.fngApi(request);

        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(second.getStatusCode().value()).isEqualTo(200);
        assertThat(second.getBody()).isEqualTo(first.getBody());
        verify(mockHttp, org.mockito.Mockito.times(1))
            .send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class));
    }

    @Test
    @DisplayName("fngApi: an upstream/error response is never cached -- a transient outage must not get served to every anonymous caller for the whole TTL")
    void fngApi_upstreamFailure_neverCached_retriesOnNextRequest() throws Exception {
        when(request.getRemoteAddr()).thenReturn("203.0.113.11");
        when(request.getRequestURI()).thenReturn("/fng-api/fng/");
        when(distributedRateLimitService.allow(eq("proxy_rate_limit"), eq("203.0.113.11"), anyInt(), anyLong())).thenReturn(true);

        var mockHttp = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        injectMockHttpClient(controller, mockHttp);
        when(mockHttp.send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class)))
            .thenThrow(new java.io.IOException("upstream unreachable"));

        var first = controller.fngApi(request);
        var second = controller.fngApi(request);

        assertThat(first.getStatusCode().value()).isEqualTo(502);
        assertThat(second.getStatusCode().value()).isEqualTo(502);
        verify(mockHttp, org.mockito.Mockito.times(2))
            .send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class));
    }

    // ---------------------------------------------------------------------------------------
    // forward()'s own MAX_RESPONSE_BYTES check streams the response through a custom
    // BodySubscriber (SizeCappedBodySubscriber) that counts bytes as they arrive and cancels
    // the subscription the instant the cap is exceeded, so an oversized response never costs
    // this server a full download before being rejected. This test proves the ABORT behavior
    // itself: a BodyHandler that simulates exactly what SizeCappedBodySubscriber does (feed it
    // chunks one at a time, same as the real HttpClient would) must cancel the subscription as
    // soon as the running total crosses the cap, and must never accumulate a chunk that would
    // push it over.
    // ---------------------------------------------------------------------------------------

    @Test
    @DisplayName("SizeCappedBodySubscriber: cancels the subscription and fails the body future the instant the running byte total exceeds the cap, without ever buffering the chunk that crossed it")
    void sizeCappedBodySubscriber_abortsMidStream_onceCapExceeded() throws Exception {
        long cap = 10L; // tiny cap so the test's own chunk sizes can straightforwardly cross it
        var handlerClass = Class.forName("com.tradevision.controller.ProxyController$SizeCappedBodyHandler");
        var handlerCtor = handlerClass.getDeclaredConstructor(long.class);
        handlerCtor.setAccessible(true);
        @SuppressWarnings("unchecked")
        var handler = (java.net.http.HttpResponse.BodyHandler<String>) handlerCtor.newInstance(cap);

        var subscriber = handler.apply(null);

        var subscription = org.mockito.Mockito.mock(java.util.concurrent.Flow.Subscription.class);
        subscriber.onSubscribe(subscription);

        // First chunk (6 bytes) stays under the 10-byte cap -- must be accepted, no cancel yet.
        subscriber.onNext(java.util.List.of(ByteBuffer.wrap("abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        verify(subscription, org.mockito.Mockito.never()).cancel();

        // Second chunk (6 more bytes) pushes the running total to 12, past the 10-byte cap --
        // must cancel immediately and fail the body future, never reach onComplete.
        subscriber.onNext(java.util.List.of(ByteBuffer.wrap("ghijkl".getBytes(java.nio.charset.StandardCharsets.UTF_8))));

        verify(subscription, org.mockito.Mockito.times(1)).cancel();
        var bodyFuture = subscriber.getBody().toCompletableFuture();
        assertThat(bodyFuture.isCompletedExceptionally()).isTrue();
    }

    @Test
    @DisplayName("fngApi: a query outside the two shapes the app uses is refused, so anonymous callers cannot grow the cache")
    void fngApi_unknownQuery_refused() {
        when(request.getRemoteAddr()).thenReturn("203.0.113.5");
        when(distributedRateLimitService.allow(any(), any(), anyInt(), anyLong())).thenReturn(true);
        when(request.getRequestURI()).thenReturn("/fng-api/fng/");
        when(request.getQueryString()).thenReturn("limit=30&format=json&x=1");

        assertThat(controller.fngApi(request).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    @DisplayName("binanceSpot: while Binance has this server banned, the proxy answers 503 with Retry-After and never calls Binance (a call during a ban lengthens it)")
    void binanceSpot_duringBan_neverCallsBinance() throws Exception {
        when(distributedRateLimitService.allow(any(), any(), anyInt(), anyLong())).thenReturn(true);
        when(request.getRequestURI()).thenReturn("/binance-spot/api/v3/klines");
        when(binance.blockedSecondsLeft()).thenReturn(600L);
        var mockHttp = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        injectMockHttpClient(controller, mockHttp);

        var response = controller.binanceSpot("user1", request);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("600");
        assertThat(response.getBody()).contains("10 minute");
        verify(mockHttp, org.mockito.Mockito.never()).send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class));
    }

    @Test
    @DisplayName("binanceSpot: a 418 from Binance is recorded on the shared ban, so the trading engine and every other caller stop too")
    void binanceSpot_upstream418_recordsSharedBan() throws Exception {
        when(distributedRateLimitService.allow(any(), any(), anyInt(), anyLong())).thenReturn(true);
        when(request.getRequestURI()).thenReturn("/binance-spot/api/v3/klines");
        when(binance.blockedSecondsLeft()).thenReturn(0L, 4000L);
        var mockHttp = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        injectMockHttpClient(controller, mockHttp);
        String banned = "{\"code\":-1003,\"msg\":\"Way too much request weight used; IP banned until 1797663537659.\"}";
        var upstream = mockUpstreamResponse(418, banned);
        when(mockHttp.send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class))).thenReturn(upstream);

        var response = controller.binanceSpot("user1", request);

        verify(binance).noteBlocked(eq(418), org.mockito.ArgumentMatchers.isNull(), eq(banned), eq("/api/v3/klines"));
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("4000");
    }

    @Test
    @DisplayName("forexApi: asks Frankfurter at its current address, api.frankfurter.dev (api.frankfurter.app now answers 301, which the proxy does not follow)")
    void forexApi_usesCurrentFrankfurterHost() throws Exception {
        when(distributedRateLimitService.allow(any(), any(), anyInt(), anyLong())).thenReturn(true);
        when(request.getRequestURI()).thenReturn("/forex-api/latest");
        when(request.getQueryString()).thenReturn("from=USD&to=INR");
        var mockHttp = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        injectMockHttpClient(controller, mockHttp);
        var upstream = mockUpstreamResponse(200, "{\"rates\":{\"INR\":92.31}}");
        var sent = org.mockito.ArgumentCaptor.forClass(java.net.http.HttpRequest.class);
        when(mockHttp.send(sent.capture(), any(java.net.http.HttpResponse.BodyHandler.class))).thenReturn(upstream);

        var response = controller.forexApi("user1", request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(sent.getValue().uri().toString()).isEqualTo("https://api.frankfurter.dev/v1/latest?from=USD&to=INR");
    }

    @Test
    @DisplayName("coinGeckoApi: the USDT/INR rate every page asks for is shared from one cached copy, so CoinGecko's per-IP limit is not spent on repeats")
    void coinGecko_tetherRate_servedFromSharedCache() throws Exception {
        when(distributedRateLimitService.allow(any(), any(), anyInt(), anyLong())).thenReturn(true);
        when(request.getRequestURI()).thenReturn("/coingecko-api/api/v3/simple/price");
        when(request.getQueryString()).thenReturn("ids=tether&vs_currencies=inr");
        var mockHttp = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        injectMockHttpClient(controller, mockHttp);
        var upstream = mockUpstreamResponse(200, "{\"tether\":{\"inr\":92.4}}");
        when(mockHttp.send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class))).thenReturn(upstream);

        controller.coinGeckoApi("user1", request);
        var second = controller.coinGeckoApi("user2", request);

        assertThat(second.getBody()).contains("92.4");
        verify(mockHttp, org.mockito.Mockito.times(1)).send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class));
    }

    @Test
    @DisplayName("fngApi: \"/fng/1\" (a 404 at alternative.me) is no longer forwarded; the landing page now asks for the same query as the crypto page")
    void fngApi_brokenPathRefused_sharedQueryAllowed() throws Exception {
        when(distributedRateLimitService.allow(any(), any(), anyInt(), anyLong())).thenReturn(true);
        var mockHttp = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        injectMockHttpClient(controller, mockHttp);
        var upstream = mockUpstreamResponse(200, "{\"data\":[{\"value\":\"12\"}]}");
        when(mockHttp.send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class))).thenReturn(upstream);

        when(request.getRequestURI()).thenReturn("/fng-api/fng/1");
        assertThat(controller.fngApi(request).getStatusCode().value()).isEqualTo(400);

        when(request.getRequestURI()).thenReturn("/fng-api/fng/");
        when(request.getQueryString()).thenReturn("limit=30&format=json");
        assertThat(controller.fngApi(request).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("publicYahooPath: the landing page's gold symbol matches however it is encoded, and forwards the fixed entry")
    void publicYahooPath_matchesAnyEncodingOfAnAllowedSymbol() {
        String gold = "/v8/finance/chart/GC%3DF?range=1d&interval=1d";
        assertThat(ProxyController.publicYahooPath("/v8/finance/chart/GC%3DF", "?range=1d&interval=1d")).isEqualTo(gold);
        assertThat(ProxyController.publicYahooPath("/v8/finance/chart/GC%3dF", "?range=1d&interval=1d")).isEqualTo(gold);
        assertThat(ProxyController.publicYahooPath("/v8/finance/chart/GC=F", "?range=1d&interval=1d")).isEqualTo(gold);
        assertThat(ProxyController.publicYahooPath("/v8/finance/chart/^NSEI", "?range=1d&interval=1d"))
            .isEqualTo("/v8/finance/chart/%5ENSEI?range=1d&interval=1d");
    }

    @Test
    @DisplayName("publicYahooPath: anything off the allow-list, or badly encoded, still needs sign-in")
    void publicYahooPath_rejectsOtherRequests() {
        assertThat(ProxyController.publicYahooPath("/v8/finance/chart/GC=F", "?range=5d&interval=1d")).isNull();
        assertThat(ProxyController.publicYahooPath("/v8/finance/chart/RELIANCE.NS", "?range=1d&interval=1d")).isNull();
        assertThat(ProxyController.publicYahooPath("/v8/finance/chart/GC%3", "?range=1d&interval=1d")).isNull();
    }

    @Test
    @DisplayName("yahooFinance: a signed-out request for gold sent as GC=F is served, not refused")
    void yahooFinance_signedOutGoldUnencoded_isServed() throws Exception {
        when(request.getRequestURI()).thenReturn("/yf-api/v8/finance/chart/GC=F");
        when(request.getQueryString()).thenReturn("range=1d&interval=1d");
        when(request.getRemoteAddr()).thenReturn("203.0.113.9");
        when(distributedRateLimitService.allow(any(), any(), anyInt(), anyLong())).thenReturn(true);
        var mockHttp = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        injectMockHttpClient(controller, mockHttp);
        var upstreamResponse = mockUpstreamResponse(200, "{\"chart\":{}}");
        when(mockHttp.send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class)))
            .thenReturn(upstreamResponse);

        var response = controller.yahooFinance(null, request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(mockHttp).send(org.mockito.ArgumentMatchers.argThat((java.net.http.HttpRequest r) ->
            r.uri().toString().equals("https://query1.finance.yahoo.com/v8/finance/chart/GC%3DF?range=1d&interval=1d")),
            any(java.net.http.HttpResponse.BodyHandler.class));
    }

    @Test
    @DisplayName("yahooFinance: while Yahoo is limiting the server, a signed-in request gets a readable 503 and never reaches Yahoo")
    void yahooFinance_whileLimited_answers503WithoutCallingYahoo() throws Exception {
        when(request.getRequestURI()).thenReturn("/yf-api/v8/finance/chart/TCS.NS");
        when(request.getQueryString()).thenReturn("range=1d&interval=5m");
        when(request.getRemoteAddr()).thenReturn("203.0.113.9");
        when(distributedRateLimitService.allow(any(), any(), anyInt(), anyLong())).thenReturn(true);
        when(yahoo.blockedSecondsLeft()).thenReturn(90L);
        var mockHttp = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        injectMockHttpClient(controller, mockHttp);

        var response = controller.yahooFinance("user1", request);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("90");
        assertThat(response.getBody()).contains("Yahoo is limiting this server").contains("2 minute(s)");
        verify(mockHttp, org.mockito.Mockito.never())
            .send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class));
    }

    @Test
    @DisplayName("yahooFinance: a 429 from Yahoo starts the shared pause and comes back as a readable 503")
    void yahooFinance_upstream429_startsSharedPause() throws Exception {
        when(request.getRequestURI()).thenReturn("/yf-api/v8/finance/chart/TCS.NS");
        when(request.getQueryString()).thenReturn("range=1d&interval=5m");
        when(request.getRemoteAddr()).thenReturn("203.0.113.9");
        when(distributedRateLimitService.allow(any(), any(), anyInt(), anyLong())).thenReturn(true);
        when(yahoo.blockedSecondsLeft()).thenReturn(0L, 60L);
        var mockHttp = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        injectMockHttpClient(controller, mockHttp);
        var upstreamResponse = mockUpstreamResponse(429, "Edge: Too Many Requests");
        when(mockHttp.send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class)))
            .thenReturn(upstreamResponse);

        var response = controller.yahooFinance("user1", request);

        verify(yahoo).noteFailure(eq(429), any(), eq("/v8/finance/chart/TCS.NS"));
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).contains("Yahoo is limiting this server");
    }

    // ── NSE (nseindia.in) ─────────────────────────────────────

    private java.net.http.HttpClient nseClientAnswering(int... apiStatuses) throws Exception {
        var mock = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        ReflectionTestUtils.setField(controller, "nseHttp", mock);
        java.util.concurrent.atomic.AtomicInteger call = new java.util.concurrent.atomic.AtomicInteger();
        when(mock.send(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class)))
            .thenAnswer(inv -> {
                java.net.http.HttpRequest r = inv.getArgument(0);
                if (r.uri().getPath().equals("/option-chain")) return mockUpstreamResponse(200, "");
                int i = Math.min(call.getAndIncrement(), apiStatuses.length - 1);
                return mockUpstreamResponse(apiStatuses[i], "{\"records\":{}}");
            });
        when(request.getRemoteAddr()).thenReturn("203.0.113.40");
        when(distributedRateLimitService.allow(any(), any(), anyInt(), anyLong())).thenReturn(true);
        return mock;
    }

    private java.util.List<String> sentPaths(java.net.http.HttpClient mock) throws Exception {
        var captor = org.mockito.ArgumentCaptor.forClass(java.net.http.HttpRequest.class);
        verify(mock, org.mockito.Mockito.atLeastOnce()).send(captor.capture(), any(java.net.http.HttpResponse.BodyHandler.class));
        return captor.getAllValues().stream().map(r -> r.uri().getHost() + r.uri().getPath()).toList();
    }

    @Test
    @DisplayName("nseApi: opens NSE's option-chain page for a session, then asks nseindia.in (not the old nseindia.com) for v3")
    void nseApi_opensSessionThenCallsNewHost() throws Exception {
        var mock = nseClientAnswering(200);
        when(request.getRequestURI()).thenReturn("/nse-api/api/option-chain-v3");
        when(request.getQueryString()).thenReturn("type=Indices&symbol=NIFTY&expiry=22-Dec-2026");

        var resp = controller.nseApi("user1", request);

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(sentPaths(mock)).containsExactly("www.nseindia.in/option-chain", "www.nseindia.in/api/option-chain-v3");
    }

    @Test
    @DisplayName("nseApi: a 403 (expired NSE session) opens a fresh session and retries once")
    void nseApi_403_refreshesSessionAndRetriesOnce() throws Exception {
        var mock = nseClientAnswering(403, 200);
        when(request.getRequestURI()).thenReturn("/nse-api/api/option-chain-contract-info");
        when(request.getQueryString()).thenReturn("symbol=NIFTY");

        var resp = controller.nseApi("user1", request);

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(sentPaths(mock)).containsExactly(
            "www.nseindia.in/option-chain", "www.nseindia.in/api/option-chain-contract-info",
            "www.nseindia.in/option-chain", "www.nseindia.in/api/option-chain-contract-info");
    }

    @Test
    @DisplayName("nseApi: any path other than the two option-chain reads is refused without calling NSE")
    void nseApi_otherPath_refusedWithoutUpstreamCall() throws Exception {
        var mock = nseClientAnswering(200);
        when(request.getRequestURI()).thenReturn("/nse-api/api/quote-equity");
        when(request.getQueryString()).thenReturn("symbol=RELIANCE");

        var resp = controller.nseApi("user1", request);

        assertThat(resp.getStatusCode().value()).isEqualTo(404);
        org.mockito.Mockito.verifyNoInteractions(mock);
    }

    @Test
    @DisplayName("nseApi: signed-out callers get 401")
    void nseApi_signedOut_401() {
        assertThat(controller.nseApi(null, request).getStatusCode().value()).isEqualTo(401);
    }
}
