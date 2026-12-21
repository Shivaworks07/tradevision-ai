package com.tradevision.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.ByteBuffer;
import com.tradevision.service.DistributedRateLimitService;
import lombok.RequiredArgsConstructor;

/**
 * Server-side proxy for external market-data APIs (Binance, Yahoo Finance, Frankfurter/ECB,
 * Fear & Greed, NSE India, CoinGecko). In production (served from the Spring Boot jar), Angular
 * can't use the dev-time ng proxy, so this controller forwards the request and returns the
 * upstream response directly.
 *
 * Restricted to GET only, since all six destinations are read-only public market data with no
 * legitimate reason to forward POST/PUT/DELETE. Guarded by a per-IP rate limit, connect/read
 * timeouts, and a response-size cap, so this can't be used to tie up a server thread or pull
 * down an oversized payload, or to get this server's IP rate-limited/blocked by an upstream
 * provider's anti-abuse systems (which would also break this app's own legitimate calls sharing
 * that IP).
 */
@RestController
@RequiredArgsConstructor
public class ProxyController {

    private static final Logger log = LoggerFactory.getLogger(ProxyController.class);
    /**
     * Uses the JDK's java.net.http.HttpClient with a custom streaming BodySubscriber
     * (SizeCappedBodySubscriber, below) rather than RestTemplate, so the response-size cap is
     * enforced as bytes arrive: the download is aborted mid-flight the instant MAX_RESPONSE_BYTES
     * is exceeded, instead of only checking length after the entire body has already been
     * buffered into memory. HttpClient has been a JDK-bundled API since Java 11, so no new
     * dependency is needed.
     */
    private final java.net.http.HttpClient http = buildHttpClient();

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 8_000;
    private static final long MAX_RESPONSE_BYTES = 2_000_000; // 2MB — every real response from these six APIs is tiny by comparison
    // 60 requests per 60-second window: a per-IP limit generous enough for legitimate UI
    // polling, restrictive enough that this server can't be trivially used as an open
    // proxy/resource amplifier. Tune based on real traffic.
    private static final int MAX_REQUESTS_PER_WINDOW = 60;
    private static final long WINDOW_MS = 60_000;

    // Backed by MongoDB so the rate limit is shared across every replica, rather than each
    // instance enforcing its own independent count (which would multiply the effective limit by
    // the replica count). Uses a fixed-window counter, trading some precision versus a true
    // sliding window for simplicity on infrastructure this codebase already has.
    private final DistributedRateLimitService distributedRateLimitService;

    // Holds this server's shared Binance ban/rate-limit state, so the proxy stops with the
    // trading engine during a ban instead of extending it.
    private final com.tradevision.service.broker.BinanceBrokerAdapter binance;
    // Yahoo limits this server's address for every caller at once, the stock bot included.
    private final com.tradevision.service.YahooRateGuard yahoo;

    // Trusting X-Forwarded-For unconditionally would let an attacker hitting this app directly
    // (no reverse proxy in front) set any value and get a fresh rate-limit bucket per request.
    // Defaults to false; set true only when genuinely deployed behind infra (a load balancer,
    // Nginx, etc.) that sets this header itself.
    @Value("${app.proxy.trust-forwarded-for:false}")
    private boolean trustForwardedFor;
    /**
     * Restricts which source IPs X-Forwarded-For is trusted from once trustForwardedFor is
     * enabled, so that flag alone doesn't trust the header from any source. Comma-separated
     * CIDRs (e.g. "10.0.0.0/8,172.16.0.0/12"); left blank, any source is trusted once the flag
     * is on, since only the deployment's operator knows its real proxy/LB source range(s).
     */
    @Value("${app.proxy.trusted-proxy-cidrs:}")
    private String trustedProxyCidrs;

    /**
     * Signed-in users are counted per user, with room for the screens' real load (the stocks
     * screen alone reads one Yahoo chart per listed stock, about 35 requests as it opens), so
     * colleagues behind one office or mobile-carrier IP do not share, and exhaust, one
     * allowance. Callers without a session are counted per IP and can only reach the landing
     * page's few cached requests.
     */
    private static final int MAX_REQUESTS_PER_USER_PER_WINDOW = 300;

    private boolean rateLimited(HttpServletRequest req) {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof String userId) {
            return !distributedRateLimitService.allow("proxy_rate_limit_user", userId, MAX_REQUESTS_PER_USER_PER_WINDOW, WINDOW_MS / 1000);
        }
        String ip = com.tradevision.util.ClientIpResolver.resolve(req, trustForwardedFor, trustedProxyCidrs);
        return !distributedRateLimitService.allow("proxy_rate_limit", ip, MAX_REQUESTS_PER_WINDOW, WINDOW_MS / 1000);
    }

    private ResponseEntity<String> rateLimitResponse() {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .body("{\"error\":\"Too many proxy requests — try again shortly.\"}");
    }

    // The MongoDB-backed counter (proxy_rate_limit collection, one document per IP) is bounded
    // by a TTL index on that collection, which expires a stale IP's rate-limit document
    // automatically rather than needing an application-level periodic sweep.

    // Before sign-in the landing page calls /fng-api/** and a fixed handful of Yahoo and
    // Frankfurter requests (PUBLIC_YAHOO, PUBLIC_FOREX); those are allow-listed and cached. Every
    // other request here comes from signed-in screens and requires a session.
    private ResponseEntity<String> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("{\"error\":\"Authentication required.\"}");
    }

    // ── Binance Spot ──────────────────────────────────────────
    @GetMapping("/binance-spot/**")
    public ResponseEntity<String> binanceSpot(@org.springframework.security.core.annotation.AuthenticationPrincipal String userId, HttpServletRequest req) {
        if (userId == null) return unauthorized();
        if (rateLimited(req)) return rateLimitResponse();
        String path = req.getRequestURI().replace("/binance-spot", "");
        String qs   = req.getQueryString() != null ? "?" + req.getQueryString() : "";
        // Binance bans this server's IP, not one user: while a ban or rate limit is on, a request
        // sent anyway makes Binance lengthen it for the trading engine too.
        long wait = binance.blockedSecondsLeft();
        if (wait > 0) return binanceBlocked(wait);
        ResponseEntity<String> resp = forward("https://api.binance.com" + path + qs, req, null);
        int status = resp.getStatusCode().value();
        if (status == 418 || status == 429) {
            binance.noteBlocked(status, resp.getHeaders().getFirst(HttpHeaders.RETRY_AFTER), resp.getBody(), path);
            return binanceBlocked(Math.max(1, binance.blockedSecondsLeft()));
        }
        return resp;
    }

    private ResponseEntity<String> binanceBlocked(long seconds) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .header(HttpHeaders.RETRY_AFTER, String.valueOf(seconds))
            .contentType(MediaType.APPLICATION_JSON)
            .body("{\"error\":\"Binance is limiting this server. Try again in " + Math.max(1, (seconds + 59) / 60) + " minute(s).\"}");
    }

    // ── Binance Futures ───────────────────────────────────────
    @GetMapping("/binance-futures/**")
    public ResponseEntity<String> binanceFutures(@org.springframework.security.core.annotation.AuthenticationPrincipal String userId, HttpServletRequest req) {
        if (userId == null) return unauthorized();
        if (rateLimited(req)) return rateLimitResponse();
        String path = req.getRequestURI().replace("/binance-futures", "");
        String qs   = req.getQueryString() != null ? "?" + req.getQueryString() : "";
        return forward("https://fapi.binance.com" + path + qs, req, null);
    }

    // ── Yahoo Finance ─────────────────────────────────────────
    @GetMapping("/yf-api/**")
    public ResponseEntity<String> yahooFinance(@org.springframework.security.core.annotation.AuthenticationPrincipal String userId, HttpServletRequest req) {
        if (rateLimited(req)) return rateLimitResponse();
        String path = req.getRequestURI().replace("/yf-api", "");
        String qs   = req.getQueryString() != null ? "?" + req.getQueryString() : "";
        String url = "https://query1.finance.yahoo.com" + path + qs;
        if (userId == null) {
            String allowed = publicYahooPath(path, qs);
            return allowed != null ? noteYahoo(cachedForward("https://query1.finance.yahoo.com" + allowed, req), allowed) : unauthorized();
        }
        long wait = yahoo.blockedSecondsLeft();
        if (wait > 0) return yahooBlocked(wait);
        return noteYahoo(forward(url, req, null), path);
    }

    /** Tells the shared Yahoo guard how Yahoo answered; a 429 becomes a readable 503 with Retry-After. */
    private ResponseEntity<String> noteYahoo(ResponseEntity<String> resp, String path) {
        int status = resp.getStatusCode().value();
        if (status == 429) {
            yahoo.noteFailure(status, resp.getHeaders().getFirst(HttpHeaders.RETRY_AFTER), path);
            return yahooBlocked(Math.max(1, yahoo.blockedSecondsLeft()));
        }
        if (status >= 200 && status < 300) yahoo.noteSuccess();
        return resp;
    }

    private ResponseEntity<String> yahooBlocked(long seconds) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .header(HttpHeaders.RETRY_AFTER, String.valueOf(seconds))
            .contentType(MediaType.APPLICATION_JSON)
            .body("{\"error\":\"Yahoo is limiting this server. Try again in " + Math.max(1, (seconds + 59) / 60) + " minute(s).\"}");
    }

    // ── Forex / ECB ───────────────────────────────────────────
    @GetMapping("/forex-api/**")
    public ResponseEntity<String> forexApi(@org.springframework.security.core.annotation.AuthenticationPrincipal String userId, HttpServletRequest req) {
        if (rateLimited(req)) return rateLimitResponse();
        String path = req.getRequestURI().replace("/forex-api", "/v1");
        String qs   = req.getQueryString() != null ? "?" + req.getQueryString() : "";
        String url = "https://api.frankfurter.dev" + path + qs;
        if (userId == null) {
            return PUBLIC_FOREX.contains(path + qs) ? cachedForward(url, req) : unauthorized();
        }
        return forward(url, req, null);
    }

    // ── Fear & Greed Index ────────────────────────────────────
    // Deliberately left anonymous, since this is the one endpoint the landing page calls before
    // login. To avoid an anonymous caller triggering a fresh upstream fetch on every request,
    // responses are cached server-side: alternative.me's Fear & Greed value only changes once a
    // day, so at most one real upstream call happens per cache window, no matter how many
    // anonymous callers hit this endpoint. The per-IP rate limit above still applies on top as
    // defense in depth. Cache key is the full request path+query (the upstream API takes an
    // optional "limit"/"format" param) so different query shapes don't collide; a 60-second TTL
    // keeps the widget feeling live while collapsing bursts of anonymous traffic.
    private static final long FNG_CACHE_TTL_MS = 60_000;
    private static final java.util.Set<String> FNG_ALLOWED =
        java.util.Set.of("/fng/", "/fng/?limit=30&format=json");   // "/fng/1" is a 404 at alternative.me
    private final java.util.concurrent.ConcurrentHashMap<String, FngCacheEntry> fngCache = new java.util.concurrent.ConcurrentHashMap<>();

    private record FngCacheEntry(ResponseEntity<String> response, long cachedAtMs) {
        boolean isFresh(long nowMs) {
            return nowMs - cachedAtMs < FNG_CACHE_TTL_MS;
        }
    }

    @GetMapping("/fng-api/**")
    public ResponseEntity<String> fngApi(HttpServletRequest req) {
        if (rateLimited(req)) return rateLimitResponse();
        String path = req.getRequestURI().replace("/fng-api", "");
        String qs   = req.getQueryString() != null ? "?" + req.getQueryString() : "";
        // Only the two requests the frontend makes. Anything else would become a new cache entry.
        if (!FNG_ALLOWED.contains(path + qs)) {
            return ResponseEntity.badRequest().body("{\"error\":\"Unsupported Fear & Greed query\"}");
        }
        String url = "https://api.alternative.me" + path + qs;

        return cachedForward(url, req);
    }

    /**
     * The landing page, shown before sign-in, also reads NIFTY, SENSEX and gold from Yahoo and
     * USD/INR from Frankfurter. A caller without a session may make exactly these requests
     * (raw path and query, as the browser sends them) and gets the shared 60-second cached copy;
     * anything else on those proxies needs a signed-in user.
     */
    static final java.util.Set<String> PUBLIC_YAHOO = java.util.Set.of(
        "/v8/finance/chart/%5ENSEI?range=1d&interval=1d",
        "/v8/finance/chart/%5EBSESN?range=1d&interval=1d",
        "/v8/finance/chart/GC%3DF?range=1d&interval=1d");
    /** PUBLIC_YAHOO keyed by its decoded form ("GC=F"), so any encoding of the same symbol matches. */
    private static final java.util.Map<String, String> PUBLIC_YAHOO_BY_DECODED = PUBLIC_YAHOO.stream()
        .collect(java.util.stream.Collectors.toUnmodifiableMap(ProxyController::decodeOrNull, e -> e));

    /**
     * The allow-listed Yahoo path for a signed-out request, or null. A browser, proxy or CDN may
     * send "GC=F", "GC%3DF" or "GC%3dF" for the same symbol, so paths are compared decoded and
     * the fixed, correctly encoded allow-list entry is what gets forwarded and cached.
     */
    static String publicYahooPath(String path, String qs) {
        String decoded = decodeOrNull(path + qs);
        return decoded == null ? null : PUBLIC_YAHOO_BY_DECODED.get(decoded);
    }

    private static String decodeOrNull(String s) {
        try {
            return org.springframework.web.util.UriUtils.decode(s, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    static final java.util.Set<String> PUBLIC_FOREX = java.util.Set.of("/v1/latest?from=USD&to=INR");
    static final java.util.Set<String> COINGECKO_SHARED = java.util.Set.of("/api/v3/simple/price?ids=tether&vs_currencies=inr");

    /** Serves a fixed, allow-listed public request from a short server-side cache. */
    private ResponseEntity<String> cachedForward(String url, HttpServletRequest req) {
        long now = System.currentTimeMillis();
        FngCacheEntry cached = fngCache.get(url);
        if (cached != null && cached.isFresh(now)) {
            return cached.response();
        }

        ResponseEntity<String> resp = forward(url, req, null);
        // Only cache genuine success -- never cache a rate-limit/upstream-failure response, or a
        // transient outage would get "stuck" and served to every anonymous caller for the TTL.
        if (resp.getStatusCode().is2xxSuccessful()) {
            fngCache.put(url, new FngCacheEntry(resp, now));
        }
        return resp;
    }

    // ── NSE India ─────────────────────────────────────────────
    // NSE moved from nseindia.com to nseindia.in (the old host answers 301, and the old
    // option-chain-indices/-equities paths now redirect to /not-found). The option chain is now
    // two calls: option-chain-contract-info?symbol=X for the expiry dates, then
    // option-chain-v3?type=Indices|Equity&symbol=X&expiry=DD-Mon-YYYY for one expiry's strikes.
    // NSE only answers a session that has first opened one of its pages, so this keeps NSE's
    // cookies in its own client and opens the option-chain page first, and again on 401/403.
    static final String NSE_BASE = "https://www.nseindia.in";
    static final java.util.Set<String> NSE_PATHS = java.util.Set.of("/api/option-chain-contract-info", "/api/option-chain-v3");
    private static final java.util.Map<String, String> NSE_HEADERS = java.util.Map.of(
        "User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36",
        "Accept-Language", "en-US,en;q=0.9",
        "Referer", NSE_BASE + "/option-chain");
    private java.net.http.HttpClient nseHttp = java.net.http.HttpClient.newBuilder()
        .connectTimeout(java.time.Duration.ofMillis(CONNECT_TIMEOUT_MS))
        .cookieHandler(new java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL))
        .build();
    private volatile long nseSessionAt;
    private static final long NSE_SESSION_MS = 10 * 60_000;

    @GetMapping("/nse-api/**")
    public ResponseEntity<String> nseApi(@org.springframework.security.core.annotation.AuthenticationPrincipal String userId, HttpServletRequest req) {
        if (userId == null) return unauthorized();
        if (rateLimited(req)) return rateLimitResponse();
        String path = req.getRequestURI().replace("/nse-api", "");
        if (!NSE_PATHS.contains(path)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body("{\"error\":\"Not an NSE path this app reads.\"}");
        }
        String qs = req.getQueryString() != null ? "?" + req.getQueryString() : "";
        String url = NSE_BASE + path + qs;
        if (System.currentTimeMillis() - nseSessionAt > NSE_SESSION_MS) openNseSession();
        ResponseEntity<String> resp = forward(nseHttp, url, NSE_HEADERS);
        int code = resp.getStatusCode().value();
        if (code == 401 || code == 403) {
            openNseSession();
            resp = forward(nseHttp, url, NSE_HEADERS);
        }
        return resp;
    }

    /** Opens NSE's option-chain page so its session cookies land in nseHttp's cookie store. */
    private void openNseSession() {
        try {
            var page = java.net.http.HttpRequest.newBuilder(URI.create(NSE_BASE + "/option-chain"))
                .GET().timeout(java.time.Duration.ofMillis(READ_TIMEOUT_MS));
            NSE_HEADERS.forEach(page::header);
            page.setHeader("Accept", "text/html");
            nseHttp.send(page.build(), java.net.http.HttpResponse.BodyHandlers.discarding());
            nseSessionAt = System.currentTimeMillis();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("NSE session page failed: {}", e.toString());
        }
    }

    // ── CoinGecko ─────────────────────────────────────────────
    // Proxied through the backend, matching the pattern for every other external API this app
    // routes through here, rather than calling api.coingecko.com directly from the browser and
    // having to widen the CSP to allow a third-party domain directly.
    @GetMapping("/coingecko-api/**")
    public ResponseEntity<String> coinGeckoApi(@org.springframework.security.core.annotation.AuthenticationPrincipal String userId, HttpServletRequest req) {
        if (userId == null) return unauthorized();
        if (rateLimited(req)) return rateLimitResponse();
        String path = req.getRequestURI().replace("/coingecko-api", "");
        String qs   = req.getQueryString() != null ? "?" + req.getQueryString() : "";
        String url = "https://api.coingecko.com" + path + qs;
        // The USDT/INR rate is the same for everyone and every page asks for it, while
        // CoinGecko's free tier limits this server's IP; one shared copy a minute is plenty.
        return COINGECKO_SHARED.contains(path + qs) ? cachedForward(url, req) : forward(url, req, null);
    }

    // ── Helper ────────────────────────────────────────────────
    private ResponseEntity<String> forward(String url, HttpServletRequest req, String body) {
        return forward(http, url, java.util.Map.of("User-Agent", com.tradevision.service.YahooRateGuard.USER_AGENT));
    }

    private ResponseEntity<String> forward(java.net.http.HttpClient client, String url, java.util.Map<String, String> headers) {
        try {
            var builder = java.net.http.HttpRequest.newBuilder()
                .uri(URI.create(url))
                .GET()
                .timeout(java.time.Duration.ofMillis(READ_TIMEOUT_MS))
                .header("Accept", "application/json");
            headers.forEach(builder::header);
            java.net.http.HttpRequest request = builder.build();

            // The cap is enforced inside the streaming subscriber below -- by the time send()
            // returns (successfully or not), either the whole body arrived under
            // MAX_RESPONSE_BYTES, or the download was already aborted mid-stream.
            java.net.http.HttpResponse<String> resp = client.send(request, new SizeCappedBodyHandler(MAX_RESPONSE_BYTES));

            HttpHeaders respHeaders = new HttpHeaders();
            respHeaders.setContentType(MediaType.APPLICATION_JSON);
            // Passed on so a caller told to slow down (429) knows for how long.
            if (resp.headers() != null) {
                resp.headers().firstValue(HttpHeaders.RETRY_AFTER).ifPresent(v -> respHeaders.set(HttpHeaders.RETRY_AFTER, v));
            }
            return ResponseEntity.status(resp.statusCode())
                .headers(respHeaders)
                .body(resp.body());

        } catch (Exception e) {
            if (isResponseTooLarge(e)) {
                return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body("{\"error\":\"Upstream response too large to proxy.\"}");
            }
            // This proxy is reachable by anonymous callers for some routes, so the raw upstream
            // error message is never returned to the client -- only an opaque reference id,
            // with the real detail logged server-side.
            String refId = "TV-" + java.util.UUID.randomUUID().toString().substring(0, 8).toUpperCase();
            log.error("Proxy request to {} failed [{}]: {}", url, refId, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body("{\"error\":\"Proxy request failed. Reference ID: " + refId + "\"}");
        }
    }

    /** Walks the full cause chain (java.net.http.HttpClient wraps a BodySubscriber failure in
     *  an IOException) looking for the specific marker thrown by SizeCappedBodySubscriber below. */
    private boolean isResponseTooLarge(Throwable e) {
        Throwable current = e;
        int depth = 0;
        while (current != null && depth < 10) {
            if (current instanceof ResponseTooLargeException) return true;
            current = current.getCause();
            depth++;
        }
        return false;
    }

    private static final class ResponseTooLargeException extends RuntimeException {
        ResponseTooLargeException() {
            super("Upstream response exceeded the proxy's byte cap", null, false, false); // no stack trace needed -- this is a control-flow signal, not a real error
        }
    }

    /** Streaming response-size cap: a java.net.http.HttpResponse.BodyHandler that hands out a
     *  SizeCappedBodySubscriber per request, so the byte limit is enforced as data arrives, not
     *  after the fact. */
    private static final class SizeCappedBodyHandler implements java.net.http.HttpResponse.BodyHandler<String> {
        private final long maxBytes;

        SizeCappedBodyHandler(long maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public java.net.http.HttpResponse.BodySubscriber<String> apply(java.net.http.HttpResponse.ResponseInfo responseInfo) {
            return new SizeCappedBodySubscriber(maxBytes);
        }
    }

    /** The actual streaming cap. Counts bytes as each chunk is delivered by the HTTP client and,
     *  the moment the running total exceeds maxBytes, cancels the upstream subscription (aborting
     *  the in-flight download immediately) and fails the body future with ResponseTooLargeException
     *  -- never buffers a single byte past the cap, unlike the prior RestTemplate-based approach
     *  this replaces, which had already fully downloaded and buffered the whole oversized body
     *  before its own after-the-fact length check ever ran. */
    private static final class SizeCappedBodySubscriber implements java.net.http.HttpResponse.BodySubscriber<String> {
        private final long maxBytes;
        private final java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        private final java.util.concurrent.CompletableFuture<String> result = new java.util.concurrent.CompletableFuture<>();
        private java.util.concurrent.Flow.Subscription subscription;
        private long receivedBytes = 0;

        SizeCappedBodySubscriber(long maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(java.util.List<ByteBuffer> buffers) {
            for (ByteBuffer bb : buffers) {
                int chunkLen = bb.remaining();
                receivedBytes += chunkLen;
                if (receivedBytes > maxBytes) {
                    // Abort mid-stream: never finish buffering (or even keep receiving) a
                    // response that has already exceeded the cap.
                    subscription.cancel();
                    result.completeExceptionally(new ResponseTooLargeException());
                    return;
                }
                byte[] chunk = new byte[chunkLen];
                bb.get(chunk);
                buffer.write(chunk, 0, chunk.length);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            result.complete(buffer.toString(java.nio.charset.StandardCharsets.UTF_8));
        }

        @Override
        public java.util.concurrent.CompletionStage<String> getBody() {
            return result;
        }
    }

    private java.net.http.HttpClient buildHttpClient() {
        return java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofMillis(CONNECT_TIMEOUT_MS))
            .build();
    }
}
