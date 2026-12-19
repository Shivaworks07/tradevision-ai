package com.tradevision.service.broker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradevision.model.BrokerMode;
import com.tradevision.model.BrokerType;
import com.tradevision.service.broker.dto.*;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import com.tradevision.service.ExchangeHealthService;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Binance spot adapter. Only the testnet base URL has actually been exercised —
 * OrderExecutionService/AutoTradeService decide whether LIVE is allowed to be called at all;
 * this class will happily sign requests against either host if asked.
 *
 * Binance auth: HMAC-SHA256 over the query string, using the account's API secret as the HMAC key,
 * sent as a `signature` param alongside a `timestamp`. The API key itself goes in the
 * X-MBX-APIKEY header, never in the query string.
 *
 * Transient failures (429 rate-limit, 418 IP-banned-briefly, 5xx) are retried with exponential
 * backoff + jitter. This is only safe to do blindly for order placement because every order
 * carries a clientOrderId, so a retried placeOrder() that actually succeeded the first time gets
 * rejected by Binance as a duplicate instead of opening a second position. GET/DELETE calls are
 * naturally idempotent regardless.
 */
@Component
public class BinanceBrokerAdapter implements BrokerAdapter {

    private static final Logger log = LoggerFactory.getLogger(BinanceBrokerAdapter.class);
    private static final int MAX_RETRIES = 3;
    /** Longest rate-limit wait worth sitting out on the caller's thread; beyond it the call fails. */
    private static final long MAX_INLINE_RATE_LIMIT_WAIT_SECONDS = 2;
    // 418 (IP auto-ban) and 429 (rate limit) are retried against Binance's own Retry-After
    // header, never with the same generic exponential backoff used for an ordinary 5xx --
    // retrying into an active IP ban is exactly what extends that ban, and retrying into an
    // active rate limit risks tripping the ban in the first place. Fallback durations, used only
    // when Binance's own response is missing the Retry-After header it's documented to normally
    // include -- deliberately conservative (long enough that a genuinely banned/limited IP isn't
    // hammered again seconds later), never a substitute for the real header when present.
    private static final long DEFAULT_BAN_FALLBACK_SECONDS = 120;
    private static final long DEFAULT_RATE_LIMIT_FALLBACK_SECONDS = 60;
    // A Spring singleton bean, so these are genuinely process-wide -- a 418/429 hit by ANY call
    // through this adapter (any credential, any thread) opens the same circuit for every other
    // call, rather than each caller independently discovering and separately backing off from
    // the same real, shared IP-level ban/limit.
    private final AtomicReference<Instant> bannedUntil = new AtomicReference<>(Instant.EPOCH);
    private final AtomicReference<Instant> rateLimitedUntil = new AtomicReference<>(Instant.EPOCH);

    /** True while a ban or rate limit is stopping all REST calls. */
    public boolean isBlocked() {
        Instant now = Instant.now();
        return now.isBefore(bannedUntil.get()) || now.isBefore(rateLimitedUntil.get());
    }

    /** Seconds until REST calls to api.binance.com may resume, or 0 when they may go now. */
    public long blockedSecondsLeft() {
        Instant now = Instant.now();
        Instant until = bannedUntil.get().isAfter(rateLimitedUntil.get()) ? bannedUntil.get() : rateLimitedUntil.get();
        return now.isBefore(until) ? Math.max(1, java.time.Duration.between(now, until).getSeconds()) : 0;
    }

    /**
     * Records a 418 or 429 that some other caller on this server got from api.binance.com (the
     * market-data proxy, the call-result checker). The ban is on this server's IP, so every
     * caller has to stop together: a request sent during a ban makes Binance lengthen it.
     */
    public void noteBlocked(int status, String retryAfterHeader, String body, String path) {
        if (status != 418 && status != 429) return;
        Long retryAfter = null;
        if (retryAfterHeader != null) {
            try { retryAfter = Long.parseLong(retryAfterHeader.trim()); } catch (NumberFormatException ignored) { /* use the body or the default */ }
        }
        long seconds = blockSeconds(status, retryAfter, body, Instant.now());
        Instant until = Instant.now().plusSeconds(seconds);
        AtomicReference<Instant> circuit = status == 418 ? bannedUntil : rateLimitedUntil;
        circuit.accumulateAndGet(until, (a, b) -> a.isAfter(b) ? a : b);
        if (status == 418) {
            log.error("ALERT: Binance returned 418 (IP auto-banned) for {} -- halting ALL REST calls to Binance from this instance "
                + "for {} second(s), until {}.", path, seconds, until);
        } else {
            log.warn("Binance returned 429 (rate limited) for {} -- holding every REST call for {} second(s).", path, seconds);
        }
    }

    private static final java.util.regex.Pattern BANNED_UNTIL = java.util.regex.Pattern.compile("banned until (\\d{12,})");

    /**
     * How long to stay away after a 418 or 429: Binance's Retry-After header when present, else
     * the end time its 418 message states ("IP banned until 1797659097616"), else the default.
     */
    static long blockSeconds(int status, Long retryAfterSeconds, String body, Instant now) {
        if (retryAfterSeconds != null && retryAfterSeconds > 0) return retryAfterSeconds;
        if (body != null) {
            java.util.regex.Matcher m = BANNED_UNTIL.matcher(body);
            if (m.find()) {
                long left = (Long.parseLong(m.group(1)) - now.toEpochMilli() + 999) / 1000;
                if (left > 0) return Math.min(left, 3 * 24 * 3600L);   // Binance's longest ban is three days
            }
        }
        return status == 418 ? DEFAULT_BAN_FALLBACK_SECONDS : DEFAULT_RATE_LIMIT_FALLBACK_SECONDS;
    }

    private static final String TESTNET_BASE = "https://testnet.binance.vision";
    private static final String LIVE_BASE = "https://api.binance.com";

    /** Only the testnet host can be redirected (tests use a simulated exchange); live is fixed. */
    @org.springframework.beans.factory.annotation.Value("${app.binance.testnet-base-url:" + TESTNET_BASE + "}")
    private String testnetBase = TESTNET_BASE;

    private final ExchangeHealthService exchangeHealth;

    public BinanceBrokerAdapter(ExchangeHealthService exchangeHealth) {
        this.exchangeHealth = exchangeHealth;
    }

    private final RestTemplate http = buildRestTemplate();
    private final ObjectMapper mapper = new ObjectMapper();

    // Symbol rules rarely change — cache them for an hour rather than hitting exchangeInfo on every order.
    private final ConcurrentHashMap<String, AtomicReference<CachedRules>> rulesCache = new ConcurrentHashMap<>();
    private record CachedRules(SymbolRules rules, Instant fetchedAt) {}

    // Local clock drift vs. the exchange's clock can push a signed request outside recvWindow
    // and get it silently rejected. Refreshed periodically rather than once at startup, since
    // drift accumulates.
    /**
     * Keyed by base URL (the exact value that distinguishes LIVE from TESTNET at every call site
     * in this class), so each maintains its own, independently-synced offset -- a single shared
     * offset would let a TESTNET time sample get reused for LIVE signing, or vice versa, and a
     * signed, money-moving request should not rely on the two staying close enough for that to
     * not matter.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, AtomicReference<Long>> serverTimeOffsetMsByBase = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, AtomicReference<Instant>> offsetCheckedAtByBase = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public BrokerType getType() {
        return BrokerType.BINANCE;
    }


    @Override
    public AccountPermissions getAccountPermissions(String apiKey, String apiSecret, BrokerMode mode) {
        JsonNode account = signedGet(apiKey, apiSecret, mode, "/api/v3/account", "");
        return new AccountPermissions(
            account.path("canTrade").asBoolean(false),
            account.path("canWithdraw").asBoolean(true),   // default to true (unsafe) if field is ever missing
            account.path("canDeposit").asBoolean(false)
        );
    }

    /**
     * Binance's documented `/api/v3/account` response includes a numeric `uid` field identifying
     * the real account the key belongs to — read from the same response this class already
     * fetches for getAccountPermissions. See BrokerAdapter.getAccountUid's own javadoc.
     */
    @Override
    public String getAccountUid(String apiKey, String apiSecret, BrokerMode mode) {
        JsonNode account = signedGet(apiKey, apiSecret, mode, "/api/v3/account", "");
        JsonNode uidNode = account.path("uid");
        return uidNode.isMissingNode() || uidNode.isNull() ? null : uidNode.asText(null);
    }

    /**
     * The real, key-level permissions via `GET /sapi/v1/account/apiRestrictions`, as opposed to
     * getAccountPermissions' own /api/v3/account.canWithdraw, which is an account-wide flag and
     * not what this specific key is restricted to. Every field defaults to the unsafe reading if
     * the broker's response is ever missing it — see ApiKeyRestrictions' own class javadoc, and
     * BrokerAdapter.getApiKeyRestrictions' own javadoc for the full interface contract.
     */
    @Override
    public ApiKeyRestrictions getApiKeyRestrictions(String apiKey, String apiSecret, BrokerMode mode) {
        JsonNode restrictions = signedGet(apiKey, apiSecret, mode, "/sapi/v1/account/apiRestrictions", "");
        return new ApiKeyRestrictions(
            restrictions.path("ipRestrict").asBoolean(false),                    // default false (unsafe: not restricted)
            restrictions.path("enableWithdrawals").asBoolean(true),              // default true (unsafe)
            restrictions.path("enableInternalTransfer").asBoolean(true),         // default true (unsafe)
            restrictions.path("permitsUniversalTransfer").asBoolean(true),       // default true (unsafe)
            restrictions.path("enableSpotAndMarginTrading").asBoolean(false)     // default false (unsafe: cannot assume trading is enabled)
        );
    }

    @Override
    public List<AssetBalance> getBalance(String apiKey, String apiSecret, BrokerMode mode) {
        JsonNode account = signedGet(apiKey, apiSecret, mode, "/api/v3/account", "");
        List<AssetBalance> balances = new ArrayList<>();
        for (JsonNode b : account.path("balances")) {
            BigDecimal free = new BigDecimal(b.path("free").asText("0"));
            BigDecimal locked = new BigDecimal(b.path("locked").asText("0"));
            if (free.signum() > 0 || locked.signum() > 0) {
                balances.add(new AssetBalance(b.path("asset").asText(), free, locked));
            }
        }
        return balances;
    }

    /**
     * PaperBrokerAdapter is the only adapter ever allowed to receive mode == PAPER — it
     * simulates fills entirely in-memory/Mongo and never calls out to a real exchange. This
     * class talks to the real Binance REST API (testnet or live base URL) for every
     * order-mutating call, so a PAPER-mode request reaching here at all is always a caller bug
     * (some code path resolved the adapter directly instead of going through
     * BrokerCredentialService.adapterForCredential, which is the one place that correctly routes
     * PAPER credentials to PaperBrokerAdapter instead). Failing loudly here is deliberate
     * defense-in-depth against silently placing a "paper" order for real on testnet.
     */
    private static void rejectIfPaper(BrokerMode mode, String operation) {
        if (mode == BrokerMode.PAPER) {
            throw new IllegalStateException("BinanceBrokerAdapter." + operation + " called with BrokerMode.PAPER — "
                + "PAPER credentials must be routed through PaperBrokerAdapter (see "
                + "BrokerCredentialService.adapterForCredential), never directly to the real broker adapter.");
        }
    }

    @Override
    public OrderResult placeOrder(String apiKey, String apiSecret, BrokerMode mode, OrderRequest request) {
        rejectIfPaper(mode, "placeOrder");
        // Per-symbol rejection rate is recorded once here rather than scattered across
        // doPlaceOrder's own multiple return points (validation failures, the success path, the
        // recovery-after-error path) — every path funnels through this single record call, so
        // nothing gets missed.
        OrderResult result = doPlaceOrder(apiKey, apiSecret, mode, request);
        // doPlaceOrder has already returned a real, resolved OrderResult at this point (the
        // order itself is done, for better or worse) -- a failure recording this purely
        // observational per-symbol stat must never turn an already-successful placement into a
        // thrown exception that the caller (AutoTradeService) would treat as "nothing happened."
        try {
            exchangeHealth.recordOrderOutcome(request.symbol(), result.success());
        } catch (Exception e) {
            log.warn("Could not record order outcome for {} (non-fatal, purely observational): {}", request.symbol(), e.getMessage());
        }
        return result;
    }

    private OrderResult doPlaceOrder(String apiKey, String apiSecret, BrokerMode mode, OrderRequest request) {
        if (!"MARKET".equalsIgnoreCase(request.type())) {
            return OrderResult.failure("Only MARKET orders are supported at this stage", null);
        }

        // Round/validate against real exchange filters before sending anything.
        SymbolRules rules;
        try {
            rules = getSymbolRules(request.symbol(), mode);
        } catch (Exception e) {
            return OrderResult.failure("Could not load symbol rules for " + request.symbol() + ": " + e.getMessage(), null);
        }
        BigDecimal quantity = roundDownToStep(request.quantity(), rules.stepSize());
        if (quantity.compareTo(rules.minQty()) < 0) {
            return OrderResult.failure("Quantity " + quantity + " is below " + request.symbol() + "'s minimum " + rules.minQty(), null);
        }

        // A MARKET order's notional is only checked against min/maxNotional when this symbol's
        // own filter says the MARKET order type is actually subject to it
        // (applyMin/MaxNotionalToMarket) -- Binance itself doesn't apply this filter uniformly,
        // and enforcing it unconditionally would reject orders Binance itself would have accepted.
        // Uses getCurrentPrice as the best available pre-submit price reference (this adapter's own
        // established source for "what does this symbol cost right now", already used elsewhere
        // for spread/drawdown checks) -- the real fill price can differ slightly by the time the
        // order actually executes, so this is a pre-submit sanity check, not a guarantee Binance's
        // own final notional check can never still reject.
        try {
            BigDecimal currentPrice = getCurrentPrice(request.symbol(), mode);
            if (currentPrice != null && currentPrice.signum() > 0) {
                BigDecimal notional = quantity.multiply(currentPrice);
                if (rules.applyMinNotionalToMarket() && rules.minNotional().signum() > 0 && notional.compareTo(rules.minNotional()) < 0) {
                    return OrderResult.failure("Order notional " + notional + " is below " + request.symbol()
                        + "'s minimum " + rules.minNotional() + " (at current price " + currentPrice + ")", null);
                }
                if (rules.applyMaxNotionalToMarket() && rules.maxNotional().signum() > 0 && notional.compareTo(rules.maxNotional()) > 0) {
                    return OrderResult.failure("Order notional " + notional + " exceeds " + request.symbol()
                        + "'s maximum " + rules.maxNotional() + " (at current price " + currentPrice + ")", null);
                }
            }
        } catch (Exception e) {
            // Consistent with this method's own fail-open-on-observability philosophy elsewhere
            // (exchangeHealth.recordOrderOutcome's own identical try/catch above): a failed
            // pre-submit PRICE lookup must never block an otherwise-valid order -- Binance
            // itself remains the authoritative final check regardless.
            log.debug("Could not fetch current price for {} to pre-validate notional (non-fatal, Binance's own final check remains authoritative): {}",
                request.symbol(), e.getMessage());
        }

        String query = "symbol=" + enc(request.symbol().toUpperCase())
            + "&side=" + enc(request.side().toUpperCase())
            + "&type=MARKET"
            + "&quantity=" + enc(quantity.toPlainString());
        // Idempotency: a retried call with the same clientOrderId is rejected by Binance as a
        // duplicate instead of silently opening a second position.
        if (request.clientOrderId() != null && !request.clientOrderId().isBlank()) {
            query += "&newClientOrderId=" + enc(request.clientOrderId());
        }

        try {
            JsonNode resp = signedPost(apiKey, apiSecret, mode, "/api/v3/order", query, false); // non-idempotent: places a real order, never auto-retried
            String rawJson = resp.toString();
            String status = resp.path("status").asText("UNKNOWN");
            BigDecimal fillPrice = extractAverageFillPrice(resp);
            List<Fill> fills = extractFills(resp);
            // A response missing executedQty entirely is never treated as "fully filled at the
            // requested quantity" -- that would be exactly the phantom-fill class of bug this
            // codebase is built to avoid everywhere else. Extracted into its own method (below)
            // specifically so this exact logic is directly unit-testable without needing to mock
            // the full HTTP call chain this class has no other way to intercept (RestTemplate is
            // inline-initialized here, matching this codebase's established pattern, and isn't
            // mockable as a result).
            ExecutedQtyResult resolved = resolveExecutedQty(resp, status, quantity, request.symbol());
            return buildOrderResultOrUnknown(resp, rawJson, resolved, fillPrice, request.clientOrderId(), request.symbol(), fills);
        } catch (BinanceApiException e) {
            evictSymbolRulesCacheOnFilterFailure(request.symbol(), mode, e);
            // Don't just trust "the HTTP call threw" as "the order wasn't placed". If we sent a
            // clientOrderId, check with Binance directly before reporting failure — a network
            // timeout can mean the order actually went through and only the response was lost.
            // Relying solely on Binance rejecting a clientOrderId duplicate on a retry is
            // necessary but not sufficient on its own.
            if (request.clientOrderId() != null && !request.clientOrderId().isBlank()) {
                OrderResult recovered = tryRecoverOrderByClientId(apiKey, apiSecret, mode, request.symbol(), request.clientOrderId(),
                    isDefinitiveRejection(e));
                if (recovered != null) return recovered;
            }
            return OrderResult.failure(e.getMessage(), e.rawBody);
        }
    }

    /**
     * Never reports success=true unless Binance's own response actually included an orderId. A
     * malformed or incomplete response (orderId missing/null) must not be trusted downstream as
     * a genuine successful placement -- AutoTradeService stores result.brokerOrderId() directly
     * onto Position.entryOrderId, so a null here would mean a real OPEN position gets created
     * with no way to ever look up its own broker order again. Same "UNKNOWN, not falsely
     * confident" pattern this class's own tryRecoverOrderByClientId uses for its own
     * ambiguous-verification case.
     *
     * Extracted into its own method specifically so this exact check is directly unit-testable
     * without needing to mock the full HTTP call chain this class has no other way to intercept
     * -- same reasoning as resolveExecutedQty's own extraction above.
     */
    private OrderResult buildOrderResultOrUnknown(JsonNode resp, String rawJson, ExecutedQtyResult resolved,
                                                    BigDecimal fillPrice, String fallbackClientOrderId, String symbol, List<Fill> fills) {
        String brokerOrderId = resp.path("orderId").asText(null);
        if (brokerOrderId == null) {
            log.error("Binance order placement response for {} is missing orderId entirely -- cannot trust this as a successful placement. Raw response: {}",
                symbol, rawJson);
            return new OrderResult(false, null, resp.path("clientOrderId").asText(fallbackClientOrderId), "UNKNOWN",
                resolved.executedQty(), fillPrice, rawJson,
                "Broker response was missing orderId -- cannot confirm this order was actually placed.", fills);
        }
        return new OrderResult(true, brokerOrderId, resp.path("clientOrderId").asText(null),
            resolved.status(), resolved.executedQty(), fillPrice, rawJson, null, fills);
    }

    // Error codes with which Binance refuses a new order before it reaches the book:
    // filter failure, excess precision, unknown symbol, new order rejected.
    private static final Set<Integer> ORDER_REFUSED_CODES = Set.of(-1013, -1111, -1121, -2010);

    private boolean isDefinitiveRejection(BinanceApiException e) {
        // -2010 "Duplicate order sent" means an order with this id already exists.
        return e.statusCode == 400 && ORDER_REFUSED_CODES.contains(binanceErrorCode(e))
            && !e.rawBody.contains("Duplicate");
    }

    private int binanceErrorCode(BinanceApiException e) {
        if (e.rawBody == null) return 0;
        try {
            return mapper.readTree(e.rawBody).path("code").asInt();
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            return 0;
        }
    }

    /** Returns a real OrderResult if the order actually exists on Binance despite the placement
     *  call throwing, a status="UNKNOWN" OrderResult if we genuinely can't tell either way (the
     *  verification query itself failed), or null only when Binance positively confirms the
     *  order never existed. */
    private OrderResult tryRecoverOrderByClientId(String apiKey, String apiSecret, BrokerMode mode, String symbol, String clientOrderId,
                                                  boolean placementRejected) {
        try {
            String query = "symbol=" + enc(symbol.toUpperCase()) + "&origClientOrderId=" + enc(clientOrderId);
            JsonNode resp = signedGet(apiKey, apiSecret, mode, "/api/v3/order", query);
            if (resp.path("orderId").isMissingNode()) return null; // Binance positively confirms: never existed
            String claimedStatus = resp.path("status").asText("UNKNOWN");
            // Reuses the same, already-hardened resolveExecutedQty rather than parsing
            // executedQty separately here, so every parse path in this file shares one set of
            // missing/out-of-range protections instead of two independently-maintained ones that
            // could drift -- a recovered response genuinely claiming FILLED but missing
            // executedQty must get the same UNKNOWN downgrade as every other parse path in this
            // file, not a contradictory status=FILLED with executedQty=0.
            // requestedQty is unknown at this recovery point (this is a lookup, not a placement
            // with a known request quantity to bound against) -- pass the parsed value itself as
            // its own upper bound, so resolveExecutedQty's own "> requested" sanity check never
            // spuriously rejects a value it has no independent way to bound here.
            BigDecimal rawExecutedQty = new BigDecimal(resp.path("executedQty").asText("0"));
            var resolved = resolveExecutedQty(resp, claimedStatus, rawExecutedQty.max(BigDecimal.ZERO), symbol);
            BigDecimal cumQuote = new BigDecimal(resp.path("cummulativeQuoteQty").asText("0"));
            BigDecimal fillPrice = resolved.executedQty().signum() > 0 ? cumQuote.divide(resolved.executedQty(), 8, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            log.info("Recovered order state for clientOrderId {} after a placement-call error: status={}", clientOrderId, resolved.status());
            return new OrderResult(true, resp.path("orderId").asText(null), clientOrderId, resolved.status(), resolved.executedQty(), fillPrice, resp.toString(), null);
        } catch (Exception e) {
            // Binance reports a missing order as an error (-2013), not as a response without an
            // orderId. It only proves absence when the placement itself was definitively refused:
            // after a timeout or 5xx the lookup can simply be ahead of the order.
            if (placementRejected && e instanceof BinanceApiException lookup && binanceErrorCode(lookup) == -2013) {
                return null;
            }
            // This branch means the verification query itself failed — the order's real state on
            // the exchange is genuinely unknown, not confirmed absent, which is NOT the same
            // thing as "Binance confirms this order never existed" (line above), so the two must
            // never be collapsed into the same return value. Returning a distinguishable
            // status="UNKNOWN" result lets the caller halt for manual review instead of
            // releasing the slot/exposure reservation as if nothing happened, which could let a
            // second trade start while this one is still genuinely unresolved on the exchange.
            log.warn("Could not verify order state for clientOrderId {} after a placement-call error: {}", clientOrderId, e.getMessage());
            return new OrderResult(false, null, clientOrderId, "UNKNOWN", null, null, null,
                "Order placement failed AND its real state could not be verified: " + e.getMessage(), java.util.List.of());
        }
    }

    private record ExecutedQtyResult(BigDecimal executedQty, String status) {}

    /**
     * The extracted, directly-testable core of this adapter's fill-quantity verification. Never
     * infers full execution from a missing executedQty field — defaults to zero instead,
     * matching every other executedQty parse in this file. Also validates the field IS present
     * against sanity bounds: negative or impossibly-large (greater than what was actually
     * requested) values are exactly as untrustworthy as a missing field. Either failure mode
     * downgrades status to UNKNOWN regardless of what Binance's own status field separately
     * claimed — UNKNOWN already has real, built downstream handling in this codebase
     * (AutoTradeService raises a CRITICAL incident and halts the profile on it), so routing a
     * fabricated-fill risk into that existing safety path is the right fit rather than inventing
     * a new one.
     */
    private ExecutedQtyResult resolveExecutedQty(JsonNode resp, String claimedStatus, BigDecimal requestedQty, String symbol) {
        if (!resp.hasNonNull("executedQty")) {
            log.warn("Binance order response for {} is missing executedQty entirely (claimed status: {}) -- refusing to infer full execution from an absent field, treating as UNKNOWN.",
                symbol, claimedStatus);
            return new ExecutedQtyResult(BigDecimal.ZERO, "UNKNOWN");
        }
        BigDecimal executedQty = new BigDecimal(resp.path("executedQty").asText("0"));
        if (executedQty.signum() < 0 || executedQty.compareTo(requestedQty) > 0) {
            log.warn("Binance executedQty {} for a {} order of {} is outside [0, requested] -- refusing to trust it, treating as UNKNOWN.",
                executedQty, symbol, requestedQty);
            return new ExecutedQtyResult(BigDecimal.ZERO, "UNKNOWN");
        }
        return new ExecutedQtyResult(executedQty, claimedStatus);
    }

    /**
     * Same verify-before-declaring-failure pattern as tryRecoverOrderByClientId, for OCOs.
     * Never returns null: a confirmed absence (Binance positively confirms no OCO exists) is a
     * genuine OcoOrderResult.failure(...), safe to treat as "no OCO exists," while a
     * verification-query failure is OcoOrderResult.uncertain(...), which must not be treated the
     * same way — see OcoOrderResult's own class javadoc for why that distinction matters to its
     * one caller.
     */
    private OcoOrderResult tryRecoverOcoByListClientOrderId(String apiKey, String apiSecret, BrokerMode mode, String listClientOrderId,
                                                            BinanceApiException refusal) {
        try {
            // The lookup parameter is origClientOrderId, even though placement calls it listClientOrderId.
            String query = "origClientOrderId=" + enc(listClientOrderId);
            JsonNode resp = signedGet(apiKey, apiSecret, mode, "/api/v3/orderList", query);
            if (resp.path("orderListId").isMissingNode()) {
                // Binance positively confirms: no OCO exists under this client id at all. This
                // is a genuine, confirmed absence -- safe to treat as an ordinary failed
                // placement, not the "uncertain" state this fix exists to separate out.
                return OcoOrderResult.failure("Binance confirms no OCO exists for listClientOrderId " + listClientOrderId, resp.toString());
            }
            String listStatus = resp.path("listOrderStatus").asText("UNKNOWN");
            String orderListId = resp.path("orderListId").asText(null);
            log.info("Recovered OCO state for listClientOrderId {} after a placement-call error: listOrderStatus={}",
                listClientOrderId, listStatus);
            // Only reports success when listOrderStatus is genuinely "EXECUTING" (actively
            // protecting), never merely because some OCO record was found. "ALL_DONE" could mean
            // a leg already FILLED (the position may already be partially or fully closed) or
            // REJECTED (protection never actually activated) — both are real failures to report
            // as such, not silently treated as success.
            if ("EXECUTING".equalsIgnoreCase(listStatus)) {
                return new OcoOrderResult(true, orderListId, resp.toString(), null);
            }
            // Not active — but the orderListId is still returned (with success=false) so the
            // caller can record it on the position and let emergencyFlatten's own OCO-aware
            // state machine verify actual fill state before ever selling, rather than the caller
            // treating "not active" as "nothing exists to worry about".
            return new OcoOrderResult(false, orderListId, resp.toString(),
                "OCO recovered but listOrderStatus=" + listStatus + ", not active protection — needs verification before any flatten.");
        } catch (Exception e) {
            // Binance refused the placement and has no such list: nothing is protecting the position.
            if (refusal != null && e instanceof BinanceApiException lookup
                    && (binanceErrorCode(lookup) == -2013 || String.valueOf(lookup.rawBody).contains("does not exist"))) {
                return OcoOrderResult.failure(refusal.getMessage(), refusal.rawBody);
            }
            log.warn("Could not verify OCO state for listClientOrderId {} after a placement-call error: {}", listClientOrderId, e.getMessage());
            // The verification query itself failing is genuinely NOT the same as Binance
            // confirming absence. A real, active OCO might exist that this specific check simply
            // couldn't reach right now (a transient network issue, for instance).
            return OcoOrderResult.uncertain("Could not verify OCO state for listClientOrderId " + listClientOrderId
                + " after a placement-call error: " + e.getMessage(), null);
        }
    }

    @Override
    public OrderResult cancelOrder(String apiKey, String apiSecret, BrokerMode mode, String symbol, String brokerOrderId) {
        rejectIfPaper(mode, "cancelOrder");
        String query = "symbol=" + enc(symbol.toUpperCase()) + "&orderId=" + enc(brokerOrderId);
        try {
            JsonNode resp = signedDelete(apiKey, apiSecret, mode, "/api/v3/order", query);
            return new OrderResult(true, resp.path("orderId").asText(null), resp.path("clientOrderId").asText(null),
                resp.path("status").asText("CANCELED"), null, null, resp.toString(), null);
        } catch (BinanceApiException e) {
            return OrderResult.failure(e.getMessage(), e.rawBody);
        }
    }

    @Override
    public List<OpenOrderInfo> getOpenOrders(String apiKey, String apiSecret, BrokerMode mode) {
        return getOpenOrdersInternal(apiKey, apiSecret, mode, "");
    }

    @Override
    public List<OpenOrderInfo> getOpenOrders(String apiKey, String apiSecret, BrokerMode mode, String symbol) {
        // The cheaper query -- Binance's own documented weight for GET /api/v3/openOrders is far
        // higher without a symbol filter (a full-account sweep) than with one. See
        // BrokerAdapter's own javadoc.
        return getOpenOrdersInternal(apiKey, apiSecret, mode, "symbol=" + enc(symbol.toUpperCase()));
    }

    private List<OpenOrderInfo> getOpenOrdersInternal(String apiKey, String apiSecret, BrokerMode mode, String query) {
        JsonNode orders = signedGet(apiKey, apiSecret, mode, "/api/v3/openOrders", query);
        List<OpenOrderInfo> result = new ArrayList<>();
        for (JsonNode o : orders) {
            // Binance returns orderListId on every entry, using -1 (not absent) to mean "not part
            // of any order list". Normalize that sentinel to null here so PositionSafetyService's
            // ownership check can do a plain non-null comparison against Position.ocoOrderListId
            // without every call site having to know about Binance's own "-1 means none" convention.
            String orderListId = o.path("orderListId").asText(null);
            if (orderListId == null || "-1".equals(orderListId)) {
                orderListId = null;
            }
            result.add(new OpenOrderInfo(
                o.path("orderId").asText(null),
                orderListId,
                o.path("symbol").asText(),
                o.path("side").asText(),
                o.path("status").asText(),
                new BigDecimal(o.path("origQty").asText("0")),
                new BigDecimal(o.path("price").asText("0")),
                o.path("clientOrderId").asText(null)
            ));
        }
        return result;
    }

    @Override
    public OcoOrderResult placeExitOco(String apiKey, String apiSecret, BrokerMode mode, String symbol,
                                        BigDecimal quantity, BigDecimal takeProfitPrice,
                                        BigDecimal stopLossTriggerPrice, BigDecimal stopLossLimitPrice,
                                        String listClientOrderId) {
        return placeOco(apiKey, apiSecret, mode, symbol, quantity, takeProfitPrice, stopLossTriggerPrice,
            stopLossLimitPrice, listClientOrderId, null).result();
    }

    @Override
    public TrailingOco placeTrailingExitOco(String apiKey, String apiSecret, BrokerMode mode, String symbol,
            BigDecimal quantity, BigDecimal takeProfitPrice, BigDecimal stopLossTriggerPrice,
            BigDecimal stopLossLimitPrice, String listClientOrderId, int trailingDeltaBips) {
        return placeOco(apiKey, apiSecret, mode, symbol, quantity, takeProfitPrice, stopLossTriggerPrice,
            stopLossLimitPrice, listClientOrderId, trailingDeltaBips);
    }

    private TrailingOco placeOco(String apiKey, String apiSecret, BrokerMode mode, String symbol,
            BigDecimal quantity, BigDecimal takeProfitPrice, BigDecimal stopLossTriggerPrice,
            BigDecimal stopLossLimitPrice, String listClientOrderId, Integer trailingDeltaBips) {
        rejectIfPaper(mode, "placeExitOco");
        SymbolRules rules;
        try {
            rules = getSymbolRules(symbol, mode);
        } catch (Exception e) {
            return fixedStop(OcoOrderResult.failure("Could not load symbol rules for " + symbol + ": " + e.getMessage(), null));
        }
        BigDecimal roundedQty = roundDownToStep(quantity, rules.stepSize());
        BigDecimal tp = roundToTick(takeProfitPrice, rules.tickSize());
        BigDecimal stopTrigger = roundToTick(stopLossTriggerPrice, rules.tickSize());
        BigDecimal stopLimit = roundToTick(stopLossLimitPrice, rules.tickSize());

        // Both OCO legs' own notional (roundedQty * each leg's own limit price) are checked
        // against this symbol's minNotional before submission. Both legs of an OCO are real
        // LIMIT-family orders (LIMIT_MAKER take-profit, STOP_LOSS_LIMIT stop) -- Binance's own
        // NOTIONAL/MIN_NOTIONAL filter always applies to LIMIT orders regardless of
        // applyMinToMarket (that flag only ever exempts MARKET orders). This matters because
        // this application only ever calls placeExitOco AFTER a real entry fill, to protect an
        // already-open position -- an OCO rejected by Binance at this point doesn't just fail a
        // pre-trade check, it leaves a real, already-filled position with no protective exit in
        // place at all, forcing PositionMonitorService's own unprotected-position recovery path
        // (a forced flatten or a degraded, unverified state) instead of the clean protection this
        // call was supposed to install. Checking both legs' own notional here, before ever
        // reaching the network, converts that into an ordinary, recoverable "OCO placement
        // failed" result the existing retry/recovery machinery already handles, instead of a
        // live position silently losing its safety net.
        if (rules.minNotional().signum() > 0) {
            BigDecimal tpNotional = roundedQty.multiply(tp);
            if (tpNotional.compareTo(rules.minNotional()) < 0) {
                return fixedStop(OcoOrderResult.failure("OCO take-profit leg notional " + tpNotional + " is below " + symbol
                    + "'s minimum " + rules.minNotional() + " -- refusing to submit an OCO Binance would reject, "
                    + "leaving this position temporarily unprotected instead of silently attempting it.", null));
            }
            BigDecimal slNotional = roundedQty.multiply(stopLimit);
            if (slNotional.compareTo(rules.minNotional()) < 0) {
                return fixedStop(OcoOrderResult.failure("OCO stop-loss leg notional " + slNotional + " is below " + symbol
                    + "'s minimum " + rules.minNotional() + " -- refusing to submit an OCO Binance would reject, "
                    + "leaving this position temporarily unprotected instead of silently attempting it.", null));
            }
        }
        // Both OCO leg prices must fall within [currentPrice * multiplierDown, currentPrice *
        // multiplierUp] or Binance rejects the whole OCO outright (PERCENT_PRICE_BY_SIDE).
        // Binance's own documented semantics: multiplierDown is itself already the fractional
        // lower-bound multiplier (e.g. 0.95 for "no more than 5% below"), applied by
        // multiplication exactly like multiplierUp — dividing by multiplierDown instead would,
        // for any multiplierDown < 1, produce a lowerBound ABOVE currentPrice (and often above
        // upperBound too, inverting the band entirely and rejecting essentially every valid
        // OCO), so this method's own unit test (placeExitOco_placesOco_whenWithinAllBounds)
        // specifically asserts a genuinely valid, in-band OCO is not rejected. Uses
        // getCurrentPrice as the reference price -- an honestly-disclosed approximation of
        // Binance's own actual reference (a weighted average price this adapter has no other
        // established source for), same reasoning as doPlaceOrder's own identical notional
        // pre-check above: a pre-submit sanity check, not a guarantee against Binance's own
        // final rejection.
        if (rules.multiplierUp().signum() > 0 && rules.multiplierDown().signum() > 0) {
            try {
                BigDecimal currentPrice = getCurrentPrice(symbol, mode);
                if (currentPrice != null && currentPrice.signum() > 0) {
                    BigDecimal upperBound = currentPrice.multiply(rules.multiplierUp());
                    BigDecimal lowerBound = currentPrice.multiply(rules.multiplierDown());
                    if (tp.compareTo(upperBound) > 0 || tp.compareTo(lowerBound) < 0) {
                        return fixedStop(OcoOrderResult.failure("OCO take-profit price " + tp + " for " + symbol
                            + " falls outside the exchange's allowed band [" + lowerBound + ", " + upperBound
                            + "] around the current price " + currentPrice + " -- refusing to submit an OCO Binance would reject.", null));
                    }
                    if (stopLimit.compareTo(upperBound) > 0 || stopLimit.compareTo(lowerBound) < 0) {
                        return fixedStop(OcoOrderResult.failure("OCO stop-loss limit price " + stopLimit + " for " + symbol
                            + " falls outside the exchange's allowed band [" + lowerBound + ", " + upperBound
                            + "] around the current price " + currentPrice + " -- refusing to submit an OCO Binance would reject.", null));
                    }
                }
            } catch (Exception e) {
                log.debug("Could not fetch current price for {} to pre-validate PERCENT_PRICE_BY_SIDE (non-fatal, Binance's own final check remains authoritative): {}",
                    symbol, e.getMessage());
            }
        }

        // POST /api/v3/order/oco is deprecated and removed from the Testnet REST docs; this uses
        // the replacement POST /api/v3/orderList/oco, which has a different "above"/"below"
        // parameter shape, not just a renamed endpoint. For a SELL-side exit OCO (closing a
        // long): per Binance's own error messages ("A take profit order in a sell OCO must be
        // above", "A stop loss order in a sell OCO must be below"), the take-profit leg is
        // "above" and the stop-loss leg is "below".
        //
        // This has been verified against Binance's published API docs, but this environment has
        // no network path to binance.com/testnet.binance.vision, so this exact request has never
        // actually been fired at a real Binance server. Test this against Spot Testnet before
        // trusting it with an order.
        String base = "symbol=" + enc(symbol.toUpperCase())
            + "&side=SELL"
            + "&quantity=" + enc(roundedQty.toPlainString())
            + "&aboveType=LIMIT_MAKER"
            + "&abovePrice=" + enc(tp.toPlainString());
        // listClientOrderId is a real, documented, optional param on this endpoint — "a new
        // order list with the same listClientOrderId is accepted only when the previous one is
        // filled or completely expired." Without this, a lost response after a successful OCO
        // placement would have no reliable way to be told apart from a genuine failure.
        String clientId = (listClientOrderId != null && !listClientOrderId.isBlank())
            ? "&listClientOrderId=" + enc(listClientOrderId) : "";
        // Binance gives OCO legs random ids unless told otherwise. Tagging them as ours lets the
        // emergency flatten tell a leftover leg apart from an order the user placed by hand.
        if (listClientOrderId != null && listClientOrderId.startsWith("tv-") && listClientOrderId.length() <= 34) {
            clientId += "&aboveClientOrderId=" + enc(listClientOrderId + "-a") + "&belowClientOrderId=" + enc(listClientOrderId + "-b");
        }

        if (trailingDeltaBips != null) {
            // A market stop with no stopPrice: it starts trailing immediately. With a stopPrice,
            // Binance would only start trailing after the price had fallen to it, and a fixed limit
            // price would be left behind as the trigger moved up.
            String trailing = base + "&belowType=STOP_LOSS&belowTrailingDelta=" + trailingDeltaBips + clientId;
            try {
                JsonNode resp = signedPost(apiKey, apiSecret, mode, "/api/v3/orderList/oco", trailing, false);
                return new TrailingOco(buildOcoResultOrFailure(resp, symbol, roundedQty), true);
            } catch (BinanceApiException e) {
                if (!isRefusedRequest(e)) return new TrailingOco(recoverOco(apiKey, apiSecret, mode, symbol, listClientOrderId, e), true);
                log.warn("Binance refused a trailing stop for {} ({} bips): {} -- placing a fixed stop instead.",
                    symbol, trailingDeltaBips, e.getMessage());
            }
        }

        String query = base
            + "&belowType=STOP_LOSS_LIMIT"
            + "&belowPrice=" + enc(stopLimit.toPlainString())
            + "&belowStopPrice=" + enc(stopTrigger.toPlainString())
            + "&belowTimeInForce=GTC"
            + clientId;
        try {
            JsonNode resp = signedPost(apiKey, apiSecret, mode, "/api/v3/orderList/oco", query, false); // non-idempotent: places a real OCO, never auto-retried
            // Same mandatory-broker-ID verification as doPlaceOrder's own identical check above.
            return fixedStop(buildOcoResultOrFailure(resp, symbol, roundedQty));
        } catch (BinanceApiException e) {
            return fixedStop(recoverOco(apiKey, apiSecret, mode, symbol, listClientOrderId, e));
        }
    }

    private static TrailingOco fixedStop(OcoOrderResult result) {
        return new TrailingOco(result, false);
    }

    /** A 400 that means nothing was placed: not an unknown execution status, not a duplicate. */
    private boolean isRefusedRequest(BinanceApiException e) {
        int code = binanceErrorCode(e);
        return e.statusCode == 400 && code != 0 && code != -1006 && code != -1007
            && e.rawBody != null && !e.rawBody.contains("Duplicate");
    }

    private OcoOrderResult recoverOco(String apiKey, String apiSecret, BrokerMode mode, String symbol,
            String listClientOrderId, BinanceApiException e) {
        evictSymbolRulesCacheOnFilterFailure(symbol, mode, e);
        // Verify before declaring failure, same pattern as entry-order recovery — a lost
        // response doesn't mean the OCO wasn't created. tryRecoverOcoByListClientOrderId
        // never returns null -- it always returns a genuine result, including the
        // "uncertain" state -- so this simply returns it directly, no null check needed.
        if (listClientOrderId != null && !listClientOrderId.isBlank()) {
            return tryRecoverOcoByListClientOrderId(apiKey, apiSecret, mode, listClientOrderId, isRefusedRequest(e) ? e : null);
        }
        return OcoOrderResult.failure(e.getMessage(), e.rawBody);
    }

    private OcoOrderResult buildOcoResultOrFailure(JsonNode resp, String symbol, BigDecimal roundedQty) {
        String ocoOrderListId = resp.path("orderListId").asText(null);
        if (ocoOrderListId == null) {
            log.error("Binance OCO placement response for {} is missing orderListId entirely -- cannot trust this as a successful placement. Raw response: {}",
                symbol, resp.toString());
            return OcoOrderResult.failure("Broker response was missing orderListId -- cannot confirm this OCO was actually placed.", resp.toString());
        }
        return new OcoOrderResult(true, ocoOrderListId, resp.toString(), null, roundedQty);
    }

    @Override
    public OrderStatusInfo getOrderStatus(String apiKey, String apiSecret, BrokerMode mode, String symbol, String brokerOrderId) {
        String query = "symbol=" + enc(symbol.toUpperCase()) + "&orderId=" + enc(brokerOrderId);
        JsonNode resp = signedGet(apiKey, apiSecret, mode, "/api/v3/order", query);
        return new OrderStatusInfo(
            resp.path("status").asText("UNKNOWN"),
            new BigDecimal(resp.path("executedQty").asText("0")),
            resp.path("cummulativeQuoteQty").asDouble(0) > 0 && resp.path("executedQty").asDouble(0) > 0
                ? new BigDecimal(resp.path("cummulativeQuoteQty").asText("0"))
                    .divide(new BigDecimal(resp.path("executedQty").asText("1")), 8, RoundingMode.HALF_UP)
                : BigDecimal.ZERO,
            resp.toString()
        );
    }

    /**
     * origClientOrderId is a real, documented parameter on the same GET /api/v3/order endpoint
     * getOrderStatus already uses. See BrokerAdapter's own interface javadoc for why this lookup
     * matters for stuck-FLATTENING recovery.
     */
    @Override
    public OrderStatusInfo getOrderStatusByClientOrderId(String apiKey, String apiSecret, BrokerMode mode, String symbol, String clientOrderId) {
        String query = "symbol=" + enc(symbol.toUpperCase()) + "&origClientOrderId=" + enc(clientOrderId);
        JsonNode resp = signedGet(apiKey, apiSecret, mode, "/api/v3/order", query);
        return new OrderStatusInfo(
            resp.path("status").asText("UNKNOWN"),
            new BigDecimal(resp.path("executedQty").asText("0")),
            resp.path("cummulativeQuoteQty").asDouble(0) > 0 && resp.path("executedQty").asDouble(0) > 0
                ? new BigDecimal(resp.path("cummulativeQuoteQty").asText("0"))
                    .divide(new BigDecimal(resp.path("executedQty").asText("1")), 8, RoundingMode.HALF_UP)
                : BigDecimal.ZERO,
            resp.toString()
        );
    }

    @Override
    public String getOcoListStatus(String apiKey, String apiSecret, BrokerMode mode, String orderListId) {
        // One request, where getOcoStatus also has to query each leg.
        return signedGet(apiKey, apiSecret, mode, "/api/v3/orderList", "orderListId=" + enc(orderListId))
            .path("listOrderStatus").asText("UNKNOWN");
    }

    @Override
    public OcoStatusInfo getOcoStatus(String apiKey, String apiSecret, BrokerMode mode, String orderListId) {
        JsonNode resp = signedGet(apiKey, apiSecret, mode, "/api/v3/orderList", "orderListId=" + enc(orderListId));
        return parseOcoStatusResponse(apiKey, apiSecret, mode, resp, orderListId);
    }

    /**
     * Uses Binance's real, documented origClientOrderId parameter on the same GET
     * /api/v3/orderList endpoint getOcoStatus above already uses — see this method's own
     * interface javadoc and ProtectionAttempt's own class javadoc for why this lookup matters.
     * Shares the exact same response-parsing logic as getOcoStatus (extracted into
     * parseOcoStatusResponse below) since the response shape is identical regardless of which
     * query parameter located it.
     */
    @Override
    public OcoStatusInfo getOcoStatusByClientOrderId(String apiKey, String apiSecret, BrokerMode mode, String listClientOrderId) {
        JsonNode resp = signedGet(apiKey, apiSecret, mode, "/api/v3/orderList", "origClientOrderId=" + enc(listClientOrderId));
        return parseOcoStatusResponse(apiKey, apiSecret, mode, resp, listClientOrderId);
    }

    private OcoStatusInfo parseOcoStatusResponse(String apiKey, String apiSecret, BrokerMode mode, JsonNode resp, String queryedBy) {
        String symbol = resp.path("symbol").asText(null);
        List<OcoStatusInfo.Leg> legs = new ArrayList<>();
        for (JsonNode o : resp.path("orders")) {
            // The orderList response only gives {symbol, orderId, clientOrderId} per leg —
            // status/price/executedQty are NOT actually present in it. Defaulting those to
            // UNKNOWN/0 without querying further would risk an "exitPrice = entry price, P&L =
            // 0" misreading, so each leg's real status is queried individually instead of
            // trusting fields that were never really there.
            String legOrderId = o.path("orderId").asText(null);
            if (legOrderId == null || symbol == null) continue;
            try {
                JsonNode legResp = signedGet(apiKey, apiSecret, mode, "/api/v3/order", "symbol=" + enc(symbol) + "&orderId=" + enc(legOrderId));
                legs.add(parseOcoLeg(legOrderId, legResp));
            } catch (Exception e) {
                log.warn("Could not resolve OCO leg {} for orderList {}: {}", legOrderId, queryedBy, e.getMessage());
                // symbol deliberately left null (not the query symbol) -- this leg's own identity
                // was never actually confirmed by the exchange, so auto-attach verification must
                // treat it as incomplete data, not silently assume it matches.
                legs.add(new OcoStatusInfo.Leg(legOrderId, "UNKNOWN", "UNKNOWN", "UNKNOWN", BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null));
            }
        }
        return new OcoStatusInfo(resp.path("orderListId").asText(null), resp.path("listOrderStatus").asText("UNKNOWN"), legs, resp.toString());
    }


    /**
     * The per-leg parsing logic (avgPrice division, status/side/type extraction), extracted
     * from getOcoStatus so it's directly unit-testable without needing to mock the real network
     * calls (signedGet) that method also makes — the same kind of "given real Binance response
     * JSON, does this produce the right internal representation" question resolveExecutedQty
     * already answers for fills, now answerable for OCO legs too.
     */
    private OcoStatusInfo.Leg parseOcoLeg(String legOrderId, JsonNode legResp) {
        BigDecimal executedQty = new BigDecimal(legResp.path("executedQty").asText("0"));
        BigDecimal cumQuote = new BigDecimal(legResp.path("cummulativeQuoteQty").asText("0"));
        BigDecimal avgPrice = executedQty.signum() > 0 ? cumQuote.divide(executedQty, 8, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        // origQty is present in this response (GET /api/v3/order) and is needed to verify the
        // leg's quantity when auto-attaching a recovered OCO to a position.
        BigDecimal origQty = new BigDecimal(legResp.path("origQty").asText("0"));
        // symbol is read from this leg's own order-detail response, not merely assumed from the
        // query parameter used to fetch it -- this is the exchange's own confirmation of which
        // symbol this specific leg actually belongs to, which auto-attach verification needs.
        String legSymbol = legResp.path("symbol").asText(null);
        return new OcoStatusInfo.Leg(
            legOrderId,
            legResp.path("side").asText("UNKNOWN"),
            legResp.path("type").asText("UNKNOWN"),
            legResp.path("status").asText("UNKNOWN"),
            avgPrice,
            executedQty,
            origQty,
            legSymbol
        );
    }

    @Override
    public SymbolRules getSymbolRules(String symbol, BrokerMode mode) {
        // Cache key includes mode — testnet and live are fetched and cached separately, never
        // conflated.
        String key = symbol.toUpperCase() + ":" + mode;
        AtomicReference<CachedRules> ref = rulesCache.computeIfAbsent(key, k -> new AtomicReference<>());
        CachedRules cached = ref.get();
        if (cached != null && cached.fetchedAt().isAfter(Instant.now().minusSeconds(3600))) {
            return cached.rules();
        }
        String path = "/api/v3/exchangeInfo?symbol=" + symbol.toUpperCase();
        try {
            // Same circuit-aware path every signed call uses — see publicGet's own javadoc.
            JsonNode root = publicGet(mode, path);
            JsonNode symbolNode = root.path("symbols").get(0);
            String baseAsset = symbolNode.path("baseAsset").asText(null);
            String quoteAsset = symbolNode.path("quoteAsset").asText(null);
            BigDecimal tickSize = BigDecimal.ONE, stepSize = BigDecimal.ONE, minQty = BigDecimal.ZERO, minNotional = BigDecimal.ZERO;
            // maxNotional, the applyMinToMarket/applyMaxToMarket flags, and PERCENT_PRICE_BY_SIDE
            // are all parsed here so doPlaceOrder/placeExitOco can enforce them pre-submit rather
            // than discovering a rejection only after attempting to place a real order or OCO —
            // see those methods' own comments for where each one is actually enforced.
            BigDecimal maxNotional = BigDecimal.ZERO;
            boolean applyMinNotionalToMarket = false, applyMaxNotionalToMarket = false;
            BigDecimal multiplierUp = BigDecimal.ZERO, multiplierDown = BigDecimal.ZERO;
            for (JsonNode f : symbolNode.path("filters")) {
                switch (f.path("filterType").asText()) {
                    case "PRICE_FILTER" -> tickSize = new BigDecimal(f.path("tickSize").asText("1"));
                    case "LOT_SIZE" -> {
                        stepSize = new BigDecimal(f.path("stepSize").asText("1"));
                        minQty = new BigDecimal(f.path("minQty").asText("0"));
                    }
                    // Also honors MARKET_LOT_SIZE, the filter that actually applies to MARKET
                    // orders specifically — LOT_SIZE alone can be looser than what a market order
                    // is really allowed. If present, it tightens (never loosens) the step/min-qty
                    // already read from LOT_SIZE.
                    case "MARKET_LOT_SIZE" -> {
                        BigDecimal marketStep = new BigDecimal(f.path("stepSize").asText("0"));
                        BigDecimal marketMinQty = new BigDecimal(f.path("minQty").asText("0"));
                        if (marketStep.signum() > 0 && marketStep.compareTo(stepSize) > 0) stepSize = marketStep;
                        if (marketMinQty.compareTo(minQty) > 0) minQty = marketMinQty;
                    }
                    case "MIN_NOTIONAL", "NOTIONAL" -> {
                        minNotional = new BigDecimal(f.path("minNotional").asText("0"));
                        // Binance's own two filter shapes: the legacy MIN_NOTIONAL has no
                        // maxNotional/applyMaxToMarket at all (only applyToMarket, for the min);
                        // the current NOTIONAL filter has both applyMinToMarket/applyMaxToMarket
                        // separately. asText defaults keep this correct either way.
                        if (f.hasNonNull("maxNotional")) maxNotional = new BigDecimal(f.path("maxNotional").asText("0"));
                        boolean applyToMarket = f.path("applyToMarket").asBoolean(false);
                        applyMinNotionalToMarket = f.path("applyMinToMarket").asBoolean(applyToMarket);
                        applyMaxNotionalToMarket = f.path("applyMaxToMarket").asBoolean(false);
                    }
                    case "PERCENT_PRICE_BY_SIDE", "PERCENT_PRICE" -> {
                        multiplierUp = new BigDecimal(f.path("multiplierUp").asText("0"));
                        multiplierDown = new BigDecimal(f.path("multiplierDown").asText("0"));
                    }
                    default -> {
                        // MAX_NUM_ALGO_ORDERS is deliberately not enforced client-side here —
                        // this application's own execution model (position-slot reservations
                        // already cap it to at most one open entry order and one open OCO per
                        // position, enforced well before this adapter is ever reached) makes
                        // hitting Binance's own account-wide algo-order cap structurally
                        // unlikely. A real client-side check would need to query open-order-count
                        // pre-submit.
                    }
                }
            }
            SymbolRules rules = new SymbolRules(symbol.toUpperCase(), baseAsset, quoteAsset, tickSize, stepSize, minQty, minNotional,
                decimalPlaces(tickSize), decimalPlaces(stepSize), maxNotional, applyMinNotionalToMarket, applyMaxNotionalToMarket,
                multiplierUp, multiplierDown);
            ref.set(new CachedRules(rules, Instant.now()));
            return rules;
        } catch (Exception e) {
            // e.getMessage() on this catch can be a raw upstream HTTP/JSON error body straight
            // from Binance (or an internal client-library detail) -- never safe to hand back to
            // a client verbatim (see GlobalExceptionHandler.handleBadState's own contract that
            // every IllegalStateException message is safe, hand-authored, user-facing text).
            // Logged in full server-side; the client gets a clean, generic message with no
            // embedded upstream/internal detail. Every other "Failed to fetch ..." catch in this
            // class below follows the identical pattern, for the identical reason -- not
            // re-explained at each site.
            log.error("Failed to load exchange rules for {} ({}): {}", symbol, mode, e.getMessage(), e);
            throw new IllegalStateException("Failed to load exchange rules for " + symbol + ". Please try again shortly.");
        }
    }

    /**
     * This symbol-rules cache is otherwise trusted for a full hour (see getSymbolRules' own TTL
     * check) -- if Binance itself just rejected a real order/OCO with error code -1013 ("Filter
     * failure"), that's a direct signal this application's own cached filters are wrong or stale
     * right now, not up to an hour from now. Evicting here means the very next attempt (whatever
     * retry/recovery path the caller takes) re-fetches fresh filters instead of repeating the
     * same now-known-wrong validation against the same stale cache. Deliberately does NOT retry
     * the failed order/OCO itself here -- that placement was already sent (non-idempotent, per
     * this class's own established pattern for real order/OCO submission) and its own caller
     * already has dedicated recovery logic for exactly that.
     */
    private void evictSymbolRulesCacheOnFilterFailure(String symbol, BrokerMode mode, BinanceApiException e) {
        Integer code = extractBinanceErrorCode(e.rawBody);
        if (code != null && code == -1013) {
            String key = symbol.toUpperCase() + ":" + mode;
            boolean evicted = rulesCache.remove(key) != null;
            log.warn("Binance rejected an order for {} ({}) with error code -1013 (filter failure) -- {} symbol-rules cache entry for this "
                + "symbol/mode so the next attempt re-fetches current filters instead of repeating the same stale validation.",
                symbol, mode, evicted ? "evicted the" : "no cached entry found to evict (already fresh, or never cached) for the");
        }
    }

    /** Extracts Binance's own {"code": -1013, "msg": "..."} error code from a raw error response body, or null if absent/unparseable. */
    private Integer extractBinanceErrorCode(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) return null;
        try {
            JsonNode node = mapper.readTree(rawBody);
            return node.hasNonNull("code") ? node.path("code").asInt() : null;
        } catch (Exception ex) {
            return null;
        }
    }

    @Override
    public BigDecimal getCurrentPrice(String symbol, BrokerMode mode) {
        // This and the other public market-data endpoints below route to the correct base URL
        // for `mode` -- testnet and live are genuinely different markets (different liquidity,
        // different prices), so a TESTNET credential's orders must be risk-checked and
        // price-validated against testnet market data, not LIVE.
        String path = "/api/v3/ticker/price?symbol=" + symbol.toUpperCase();
        try {
            // Routed through the same circuit-aware path every signed call uses -- see
            // publicGet's own javadoc.
            JsonNode root = publicGet(mode, path);
            return new BigDecimal(root.path("price").asText("0"));
        } catch (Exception e) {
            log.error("Failed to fetch current price for {} ({}): {}", symbol, mode, e.getMessage(), e);
            throw new IllegalStateException("Failed to fetch current price for " + symbol + ". Please try again shortly.");
        }
    }

    /**
     * BrokerAdapter.getClockDriftMs() takes no mode parameter -- it exists purely to feed
     * MarketDataQualityService's drift monitoring, not request-signing correctness (which
     * syncServerTime handles per-base). Reports the LIVE base's own offset specifically, since
     * that's the more safety-relevant one to monitor for drift, rather than whichever base
     * happened to sync most recently. Falls back to 0 if LIVE has never been synced yet
     * (e.g. a credential that has only ever used TESTNET).
     */
    @Override
    public long getClockDriftMs() {
        var liveOffset = serverTimeOffsetMsByBase.get(LIVE_BASE);
        return liveOffset != null ? liveOffset.get() : 0L;
    }

    @Override
    public OrderBookDepth getOrderBookDepth(String symbol, BrokerMode mode, int limit) {
        String path = "/api/v3/depth?symbol=" + symbol.toUpperCase() + "&limit=" + limit;
        try {
            // Routed through the same circuit-aware path every signed call uses -- see publicGet's own javadoc.
            JsonNode root = publicGet(mode, path);
            List<OrderBookDepth.PriceLevel> bids = new ArrayList<>();
            for (JsonNode b : root.path("bids")) {
                bids.add(new OrderBookDepth.PriceLevel(new BigDecimal(b.get(0).asText("0")), new BigDecimal(b.get(1).asText("0"))));
            }
            List<OrderBookDepth.PriceLevel> asks = new ArrayList<>();
            for (JsonNode a : root.path("asks")) {
                asks.add(new OrderBookDepth.PriceLevel(new BigDecimal(a.get(0).asText("0")), new BigDecimal(a.get(1).asText("0"))));
            }
            return new OrderBookDepth(bids, asks);
        } catch (Exception e) {
            log.error("Failed to fetch order book depth for {} ({}): {}", symbol, mode, e.getMessage(), e);
            throw new IllegalStateException("Failed to fetch order book depth for " + symbol + ". Please try again shortly.");
        }
    }

    @Override
    public SpreadInfo getSpread(String symbol, BrokerMode mode) {
        String path = "/api/v3/ticker/bookTicker?symbol=" + symbol.toUpperCase();
        try {
            // Routed through the same circuit-aware path every signed call uses -- see publicGet's own javadoc.
            JsonNode root = publicGet(mode, path);
            BigDecimal bid = new BigDecimal(root.path("bidPrice").asText("0"));
            BigDecimal ask = new BigDecimal(root.path("askPrice").asText("0"));
            if (bid.signum() <= 0 || ask.signum() <= 0) return new SpreadInfo(bid, ask, 100.0);
            double mid = bid.add(ask).doubleValue() / 2.0;
            double spreadPct = ask.subtract(bid).doubleValue() / mid * 100.0;
            return new SpreadInfo(bid, ask, spreadPct);
        } catch (Exception e) {
            log.error("Failed to fetch spread for {} ({}): {}", symbol, mode, e.getMessage(), e);
            throw new IllegalStateException("Failed to fetch spread for " + symbol + ". Please try again shortly.");
        }
    }

    @Override
    public List<Candle> getRecentCandles(String symbol, String interval, int limit, BrokerMode mode) {
        String path = "/api/v3/klines?symbol=" + symbol.toUpperCase() + "&interval=" + interval + "&limit=" + limit;
        try {
            // Routed through the same circuit-aware path every signed call uses -- see publicGet's own javadoc.
            JsonNode root = publicGet(mode, path);
            List<Candle> candles = new ArrayList<>();
            for (JsonNode k : root) {
                candles.add(new Candle(
                    k.get(0).asLong(),
                    k.get(1).asDouble(), k.get(2).asDouble(), k.get(3).asDouble(), k.get(4).asDouble(),
                    k.get(5).asDouble()
                ));
            }
            return candles;
        } catch (Exception e) {
            log.error("Failed to fetch candles for {} ({}): {}", symbol, mode, e.getMessage(), e);
            throw new IllegalStateException("Failed to fetch candles for " + symbol + ". Please try again shortly.");
        }
    }

    /**
     * Public klines from {@code startTimeMs} on, at most {@code limit} (Binance allows 1000), for
     * reading past candles page by page. Not part of {@code BrokerAdapter}: only the call
     * measurement uses it.
     */
    public List<Candle> getCandlesFrom(String symbol, String interval, long startTimeMs, int limit) {
        String path = "/api/v3/klines?symbol=" + symbol.toUpperCase() + "&interval=" + interval
            + "&startTime=" + startTimeMs + "&limit=" + Math.min(1000, Math.max(1, limit));
        try {
            JsonNode root = publicGet(BrokerMode.LIVE, path);
            List<Candle> candles = new ArrayList<>();
            for (JsonNode k : root) {
                candles.add(new Candle(k.get(0).asLong(), k.get(1).asDouble(), k.get(2).asDouble(),
                    k.get(3).asDouble(), k.get(4).asDouble(), k.get(5).asDouble()));
            }
            return candles;
        } catch (Exception e) {
            log.warn("Failed to fetch past candles for {}: {}", symbol, e.getMessage());
            throw new IllegalStateException("Failed to fetch candles for " + symbol + ".");
        }
    }

    // ── internals ─────────────────────────────────────────────────────────

    private BigDecimal roundDownToStep(BigDecimal value, BigDecimal step) {
        if (step == null || step.signum() <= 0) return value;
        return value.divide(step, 0, RoundingMode.DOWN).multiply(step).stripTrailingZeros();
    }

    private BigDecimal roundToTick(BigDecimal value, BigDecimal tick) {
        if (tick == null || tick.signum() <= 0) return value;
        return value.divide(tick, 0, RoundingMode.HALF_UP).multiply(tick).stripTrailingZeros();
    }

    private int decimalPlaces(BigDecimal value) {
        String plain = value.stripTrailingZeros().toPlainString();
        int dot = plain.indexOf('.');
        return dot < 0 ? 0 : plain.length() - dot - 1;
    }

    private BigDecimal extractAverageFillPrice(JsonNode orderResponse) {
        JsonNode fills = orderResponse.path("fills");
        if (!fills.isArray() || fills.isEmpty()) return BigDecimal.ZERO;
        BigDecimal totalQty = BigDecimal.ZERO, totalCost = BigDecimal.ZERO;
        for (JsonNode f : fills) {
            BigDecimal qty = new BigDecimal(f.path("qty").asText("0"));
            BigDecimal price = new BigDecimal(f.path("price").asText("0"));
            totalQty = totalQty.add(qty);
            totalCost = totalCost.add(qty.multiply(price));
        }
        return totalQty.signum() == 0 ? BigDecimal.ZERO : totalCost.divide(totalQty, 8, RoundingMode.HALF_UP);
    }

    /** Real per-fill commission, straight from the order placement response. tradeId is
     *  extracted defensively (see Fill's own javadoc for why) — present or absent, never
     *  assumed. executedAt uses the order's own transactTime as the best available
     *  approximation; the embedded fills array itself carries no per-fill timestamp in any
     *  source checked. */
    private List<Fill> extractFills(JsonNode orderResponse) {
        List<Fill> result = new ArrayList<>();
        java.time.LocalDateTime orderTransactTime = orderResponse.path("transactTime").isMissingNode() ? null
            : java.time.Instant.ofEpochMilli(orderResponse.path("transactTime").asLong())
                .atZone(java.time.ZoneOffset.UTC).toLocalDateTime();
        for (JsonNode f : orderResponse.path("fills")) {
            result.add(new Fill(
                new BigDecimal(f.path("price").asText("0")),
                new BigDecimal(f.path("qty").asText("0")),
                new BigDecimal(f.path("commission").asText("0")),
                f.path("commissionAsset").asText(null),
                f.path("tradeId").isMissingNode() ? null : f.path("tradeId").asText(),
                orderTransactTime
            ));
        }
        return result;
    }

    @Override
    public OcoOrderResult cancelOco(String apiKey, String apiSecret, BrokerMode mode, String symbol, String orderListId) {
        rejectIfPaper(mode, "cancelOco");
        String query = "symbol=" + enc(symbol.toUpperCase()) + "&orderListId=" + enc(orderListId);
        try {
            JsonNode resp = signedDelete(apiKey, apiSecret, mode, "/api/v3/orderList", query);
            return new OcoOrderResult(true, resp.path("orderListId").asText(null), resp.toString(), null);
        } catch (BinanceApiException e) {
            return OcoOrderResult.failure(e.getMessage(), e.rawBody);
        }
    }

    @Override
    public List<Fill> getFillsForOrder(String apiKey, String apiSecret, BrokerMode mode, String symbol, String orderId) {
        try {
            JsonNode resp = signedGet(apiKey, apiSecret, mode, "/api/v3/myTrades", "symbol=" + enc(symbol.toUpperCase()) + "&orderId=" + enc(orderId));
            List<Fill> result = new ArrayList<>();
            for (JsonNode t : resp) {
                // myTrades reliably returns both id and time per Binance's own docs, unlike the
                // order-response embedded fills array's tradeId ambiguity.
                java.time.LocalDateTime executedAt = t.path("time").isMissingNode() ? null
                    : java.time.Instant.ofEpochMilli(t.path("time").asLong()).atZone(java.time.ZoneOffset.UTC).toLocalDateTime();
                result.add(new Fill(
                    new BigDecimal(t.path("price").asText("0")),
                    new BigDecimal(t.path("qty").asText("0")),
                    new BigDecimal(t.path("commission").asText("0")),
                    t.path("commissionAsset").asText(null),
                    t.path("id").isMissingNode() ? null : t.path("id").asText(),
                    executedAt
                ));
            }
            return result;
        } catch (Exception e) {
            log.warn("Could not fetch fills for order {} on {}: {}", orderId, symbol, e.getMessage());
            return List.of();
        }
    }

    /**
     * A public, unsigned market-data call (no apiKey/apiSecret needed, same as getCurrentPrice
     * and getRecentCandles above) against the same /api/v3/exchangeInfo endpoint getSymbolRules
     * already uses for a single symbol — called WITHOUT the ?symbol= parameter, which returns
     * every symbol on the exchange in one response. See BrokerAdapter's own interface javadoc
     * for how this feeds a dynamic strategy universe.
     */
    @Override
    public List<String> getAllTradableUsdtSymbols(BrokerMode mode) {
        String path = "/api/v3/exchangeInfo";
        try {
            // Routed through the same circuit-aware path every signed call uses -- see publicGet's own javadoc.
            JsonNode root = publicGet(mode, path);
            List<String> symbols = new ArrayList<>();
            for (JsonNode s : root.path("symbols")) {
                if ("TRADING".equals(s.path("status").asText())
                        && "USDT".equals(s.path("quoteAsset").asText())
                        && s.path("isSpotTradingAllowed").asBoolean(false)) {
                    symbols.add(s.path("symbol").asText());
                }
            }
            return symbols;
        } catch (Exception e) {
            log.error("Failed to fetch tradable USDT symbols ({}): {}", mode, e.getMessage(), e);
            throw new IllegalStateException("Failed to fetch tradable USDT symbols. Please try again shortly.");
        }
    }

    /**
     * /api/v3/ticker/24hr called WITHOUT a symbol -- returns every symbol's 24hr stats in one
     * response (a heavier call than the single-symbol form -- weight 40 vs 1, per Binance's own
     * documented rate-limit weighting -- but still one call rather than hundreds).
     */
    @Override
    public List<com.tradevision.service.broker.dto.TickerStats> getAll24hrTickers(BrokerMode mode) {
        String path = "/api/v3/ticker/24hr";
        try {
            // Routed through the same circuit-aware path every signed call uses -- see publicGet's own javadoc.
            JsonNode root = publicGet(mode, path);
            List<com.tradevision.service.broker.dto.TickerStats> tickers = new ArrayList<>();
            for (JsonNode t : root) {
                tickers.add(new com.tradevision.service.broker.dto.TickerStats(
                    t.path("symbol").asText(),
                    new BigDecimal(t.path("quoteVolume").asText("0")),
                    new BigDecimal(t.path("priceChangePercent").asText("0")),
                    new BigDecimal(t.path("bidPrice").asText("0")),
                    new BigDecimal(t.path("askPrice").asText("0"))
                ));
            }
            return tickers;
        } catch (Exception e) {
            log.error("Failed to fetch 24hr tickers ({}): {}", mode, e.getMessage(), e);
            throw new IllegalStateException("Failed to fetch 24hr tickers. Please try again shortly.");
        }
    }

    /**
     * A public, unsigned market-data call (no apiKey/apiSecret needed, same pattern as
     * getAllTradableUsdtSymbols/getAll24hrTickers above) against /api/v3/klines with an explicit
     * startTime/endTime window at the fill's own timestamp. A 1-minute interval is used
     * regardless of the position's own trading timeframe, since this is asking "what was this
     * asset actually worth at this exact moment," not analyzing a trend. See BrokerAdapter's own
     * interface javadoc for how this feeds historical commission conversion.
     */
    @Override
    public java.math.BigDecimal getHistoricalPrice(String symbol, long timestampMillis, BrokerMode mode) {
        String path = "/api/v3/klines?symbol=" + symbol.toUpperCase() + "&interval=1m&startTime=" + timestampMillis
            + "&endTime=" + (timestampMillis + 60_000L) + "&limit=1";
        try {
            // Routed through the same circuit-aware path every signed call uses -- see publicGet's own javadoc.
            JsonNode root = publicGet(mode, path);
            if (!root.isArray() || root.isEmpty()) {
                // No candle exists for this exact window (e.g. a timestamp Binance has no
                // historical data for at all) -- genuinely unknown, never a fabricated guess.
                return null;
            }
            // Kline close price is index 4, same field position as getRecentCandles above.
            return new java.math.BigDecimal(root.get(0).get(4).asText());
        } catch (Exception e) {
            log.warn("Could not fetch historical price for {} at {} ({}): {} -- treating as genuinely unknown, not a fabricated value.",
                symbol, timestampMillis, mode, e.getMessage());
            return null;
        }
    }

    private JsonNode signedGet(String apiKey, String apiSecret, BrokerMode mode, String path, String extraParams) {
        return call(apiKey, apiSecret, mode, HttpMethod.GET, path, extraParams, true);
    }

    // /api/v3/order and /api/v3/orderList/oco are NOT safe to blindly retry. Binance's
    // newClientOrderId/listClientOrderId dedup only rejects a retry while the original
    // order/list is still open -- once it has filled, it is no longer open, and an identical
    // resend after a read-timeout is accepted as a genuine second order/OCO. An 8s read timeout
    // (buildRestTemplate) during real exchange latency could therefore silently 2-4x a position.
    // This overload lets a caller mark a POST as non-idempotent so call() makes exactly ONE
    // attempt and never resends it -- the caller's own verify-by-clientOrderId recovery (already
    // in place for both placeOrder and placeExitOco) is what handles an ambiguous outcome, and it
    // runs BEFORE any second network request is ever made, not after.
    private JsonNode signedPost(String apiKey, String apiSecret, BrokerMode mode, String path, String extraParams, boolean idempotent) {
        return call(apiKey, apiSecret, mode, HttpMethod.POST, path, extraParams, idempotent);
    }

    private JsonNode signedDelete(String apiKey, String apiSecret, BrokerMode mode, String path, String extraParams) {
        // Cancels are safe to retry: worst case a retried cancel finds the order already gone
        // and Binance returns an "unknown order" error, which every caller here already treats
        // as a normal (if uncertain) outcome -- never a duplicate money-moving side effect the
        // way a resent order-placement POST would be.
        return call(apiKey, apiSecret, mode, HttpMethod.DELETE, path, extraParams, true);
    }

    private JsonNode call(String apiKey, String apiSecret, BrokerMode mode, HttpMethod method, String path, String extraParams, boolean idempotent) {
        java.util.function.Supplier<JsonNode> request = () -> executeCall(apiKey, apiSecret, mode, method, path, extraParams);
        try {
            return withCircuitBreakerAndRetry(apiKey, path, idempotent, request);
        } catch (BinanceApiException e) {
            if (binanceErrorCode(e) != -1021) throw e;
            // Rejected for its timestamp, so nothing was executed: resync the clock and send once more.
            offsetCheckedAtByBase.remove(mode == BrokerMode.LIVE ? LIVE_BASE : testnetBase);
            return withCircuitBreakerAndRetry(apiKey, path, idempotent, request);
        }
    }

    /**
     * The shared circuit-check-then-retry loop, used by both signed requests
     * (call()/executeCall() below) and every public, unsigned market-data method (getCurrentPrice,
     * getSymbolRules, getOrderBookDepth, getSpread, getRecentCandles, getAllTradableUsdtSymbols,
     * getAll24hrTickers, getHistoricalPrice). Routing every Binance call -- signed or public --
     * through this one shared loop matters in both directions: a public call made while the
     * shared circuit is already open (because a signed call from this same process was just
     * 418/429'd) must not fire straight at Binance, undermining the entire point of a
     * process-wide circuit by letting one banned/rate-limited IP keep getting hammered by "just"
     * market-data requests and extending its own ban; and a 418/429 received on a public call
     * must open the same circuit so every signed call right after it knows the IP is already in
     * trouble.
     */
    private JsonNode withCircuitBreakerAndRetry(String healthKey, String path, boolean idempotent, java.util.function.Supplier<JsonNode> action) {
        int attempt = 0;
        while (true) {
            // Fail fast, before making any real network call at all, while either circuit is
            // still open -- this is what stops all REST traffic for the ban/rate-limit duration,
            // not just this one caller's own retry loop.
            Instant now = Instant.now();
            Instant banUntil = bannedUntil.get();
            if (now.isBefore(banUntil)) {
                throw new BinanceApiException("Binance IP ban (418) still in effect for "
                    + java.time.Duration.between(now, banUntil).getSeconds() + " more second(s) -- refusing to make any further "
                    + "REST call to Binance until it lifts. (path=" + path + ")", null, 418);
            }
            Instant rateLimitUntil = rateLimitedUntil.get();
            if (now.isBefore(rateLimitUntil)) {
                throw new BinanceApiException("Binance rate limit (429) still in effect for "
                    + java.time.Duration.between(now, rateLimitUntil).getSeconds() + " more second(s) -- refusing to make any "
                    + "further REST call to Binance until it lifts. (path=" + path + ")", null, 429);
            }

            long startedAt = System.currentTimeMillis();
            try {
                JsonNode result = action.get();
                safeRecordHealth(healthKey, true, System.currentTimeMillis() - startedAt);
                return result;
            } catch (BinanceApiException e) {
                safeRecordHealth(healthKey, false, System.currentTimeMillis() - startedAt);
                attempt++;

                if (e.statusCode == 418) {
                    // A 418 means Binance has IP-banned this instance. Never retried within this
                    // call, regardless of idempotency or remaining attempts -- retrying into an
                    // active ban would only extend it. The circuit opened below is what protects
                    // every OTHER call (including any retry a caller might attempt) for the rest
                    // of the ban.
                    long banSeconds = blockSeconds(418, e.retryAfterSeconds, e.rawBody, Instant.now());
                    Instant newBanUntil = Instant.now().plusSeconds(banSeconds);
                    bannedUntil.accumulateAndGet(newBanUntil, (a, b) -> a.isAfter(b) ? a : b);
                    log.error("ALERT: Binance returned 418 (IP auto-banned) for {} -- halting ALL REST calls to Binance from this "
                        + "instance for {} second(s), until {}. This is a critical exchange-connectivity failure requiring operator "
                        + "attention (a banned IP means no order placement, no cancellation, no reconciliation for every credential, "
                        + "until it lifts): {}", path, banSeconds, newBanUntil, e.getMessage());
                    throw e;
                }
                if (e.statusCode == 429) {
                    // A 429 means Binance is rate-limiting this instance. Retried for an
                    // idempotent call within MAX_RETRIES (matching this method's existing retry
                    // budget for every other retryable status), waiting for Binance's own stated
                    // Retry-After duration rather than a generic exponential guess -- and every
                    // OTHER concurrent call is also held back by the same circuit set here, not
                    // just this one.
                    long waitSeconds = e.retryAfterSeconds != null ? e.retryAfterSeconds : DEFAULT_RATE_LIMIT_FALLBACK_SECONDS;
                    Instant newRateLimitUntil = Instant.now().plusSeconds(waitSeconds);
                    rateLimitedUntil.set(newRateLimitUntil);
                    log.warn("Binance returned 429 (rate limited) for {} -- opening the shared circuit for {} second(s) (per "
                        + "Retry-After), until {}: {}", path, waitSeconds, newRateLimitUntil, e.getMessage());
                    // The circuit above already holds every caller back. Sleeping out a long wait
                    // would also stall whatever this thread does next, such as watching stops.
                    if (!idempotent || attempt > MAX_RETRIES || waitSeconds > MAX_INLINE_RATE_LIMIT_WAIT_SECONDS) throw e;
                    try {
                        Thread.sleep(waitSeconds * 1000L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                    continue; // retry now that the honored Retry-After wait has elapsed
                }

                boolean retryable = idempotent && e.statusCode >= 500;
                if (!retryable || attempt > MAX_RETRIES) {
                    if (!idempotent && attempt == 1) {
                        log.warn("Binance call to {} failed (status {}) on its one and only allowed attempt -- this call is "
                            + "non-idempotent (places a real order), so it is never automatically resent. The caller's own "
                            + "verify-by-clientOrderId recovery decides what actually happened: {}", path, e.statusCode, e.getMessage());
                    }
                    throw e;
                }
                long backoffMs = (long) (Math.pow(2, attempt) * 500) + ThreadLocalRandom.current().nextLong(0, 250);
                log.warn("Binance call to {} failed (status {}), retry {}/{} after {}ms: {}",
                    path, e.statusCode, attempt, MAX_RETRIES, backoffMs, e.getMessage());
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /**
     * Health/metrics recording must never be able to turn an exchange call that already
     * succeeded (or already failed for its own reason) into a different outcome. Wrapped here,
     * at the single shared call site both the success and failure paths go through, rather than
     * inside ExchangeHealthService itself, so this is guaranteed for every caller of this adapter.
     */
    private void safeRecordHealth(String apiKey, boolean success, long latencyMs) {
        try {
            exchangeHealth.record(apiKey, success, latencyMs);
        } catch (Exception e) {
            log.warn("Could not record exchange health (non-fatal, purely observational -- must never affect the outcome of a real "
                + "exchange call): {}", e.getMessage());
        }
    }

    /**
     * Records Binance's X-MBX-USED-WEIGHT-1M response header, which tracks REST request weight
     * used in the current rolling minute (see ExchangeHealthService for the full citation). This
     * is tracked per-IP, not per-key, which is why this method takes no apiKey parameter.
     */
    private void recordUsedWeightFromHeaders(HttpHeaders headers) {
        if (headers == null) return;
        String weight = headers.getFirst("X-MBX-USED-WEIGHT-1M");
        if (weight == null) return;
        try {
            exchangeHealth.recordUsedWeight(Integer.parseInt(weight));
        } catch (NumberFormatException ignored) {
            // Malformed header value — never worth failing the actual API call over.
        }
    }

    private JsonNode executeCall(String apiKey, String apiSecret, BrokerMode mode, HttpMethod method, String path, String extraParams) {
        String base = mode == BrokerMode.LIVE ? LIVE_BASE : testnetBase;
        long timestamp = System.currentTimeMillis() + syncServerTime(base);
        String params = (extraParams.isEmpty() ? "" : extraParams + "&") + "timestamp=" + timestamp + "&recvWindow=5000";
        String signature = hmacSha256(apiSecret, params);
        String url = base + path + "?" + params + "&signature=" + signature;

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-MBX-APIKEY", apiKey);
        HttpEntity<Void> entity = new HttpEntity<>(headers);
        return executeHttpRequest(method, url, entity);
    }

    /**
     * The public-endpoint counterpart to executeCall above -- same host selection, same response
     * handling, just no signature/API-key header, since Binance's public market-data endpoints
     * need neither. `path` carries its own leading "?query=string", built by each public method
     * below.
     */
    private JsonNode executePublicCall(BrokerMode mode, String path) {
        String base = mode == BrokerMode.LIVE ? LIVE_BASE : testnetBase;
        return executeHttpRequest(HttpMethod.GET, base + path, HttpEntity.EMPTY);
    }

    /**
     * The actual HTTP call plus Binance-error-to-BinanceApiException translation, shared by
     * executeCall (signed) and executePublicCall (public) so both go through the exact same
     * response/error handling -- including the X-MBX-USED-WEIGHT-1M bookkeeping and the
     * Retry-After-aware 418/429 translation that withCircuitBreakerAndRetry's circuit logic
     * depends on -- rather than two independently-maintained copies that could drift apart.
     */
    private JsonNode executeHttpRequest(HttpMethod method, String url, HttpEntity<?> entity) {
        try {
            ResponseEntity<String> resp = http.exchange(url, method, entity, String.class);
            // Records request-weight usage in the one shared call path most signed requests
            // (including order placement) go through.
            recordUsedWeightFromHeaders(resp.getHeaders());
            return mapper.readTree(resp.getBody());
        } catch (HttpStatusCodeException e) {
            // Same header is present on an error response too — arguably the more important
            // moment to capture it, since a 429 specifically means the limit was just hit.
            recordUsedWeightFromHeaders(e.getResponseHeaders());
            String body = e.getResponseBodyAsString();
            String msg = body;
            try {
                JsonNode err = mapper.readTree(body);
                msg = "Binance error " + err.path("code").asText() + ": " + err.path("msg").asText(body);
            } catch (Exception ignored) { /* fall back to raw body */ }
            // Read here, where the real response headers are still in scope -- this is Binance's
            // own authoritative answer for how long a 418/429 back-off should actually last.
            Long retryAfterSeconds = null;
            String retryAfterHeader = e.getResponseHeaders() != null ? e.getResponseHeaders().getFirst("Retry-After") : null;
            if (retryAfterHeader != null) {
                try {
                    retryAfterSeconds = Long.parseLong(retryAfterHeader.trim());
                } catch (NumberFormatException ignored) { /* malformed header -- caller falls back to its own default */ }
            }
            throw new BinanceApiException(msg, body, e.getStatusCode().value(), retryAfterSeconds);
        } catch (RestClientException | com.fasterxml.jackson.core.JsonProcessingException e) {
            // Network-level failure (timeout, connection reset, DNS) — no HTTP status to read.
            // Treat as retryable by using a synthetic 503, since these are transient failures.
            //
            // RestClientException's real-world subclass here, ResourceAccessException (what
            // Spring's RestTemplate throws on a genuine I/O failure), builds its message as
            // "I/O error on <method> request for \"<url>\": <cause>" -- and `url` is this
            // adapter's fully-built, SIGNED request URL: every order parameter plus the
            // HMAC-SHA256 signature itself. e.getMessage() must never be used directly here,
            // since BinanceApiException's message flows through
            // OrderResult/OcoOrderResult.errorMessage() into Order.failureReason (persisted),
            // TradingIncident.message (persisted, emailed to the account owner, and sent to any
            // user-configured webhook URL), and the audit chain -- none of which should ever see
            // a live, replayable signed request. The HTTP-error-response branch just above this
            // one is unaffected -- it only ever carries Binance's own response body, never the
            // request URL.
            log.warn("Binance request failed (network-level, no HTTP status): {}", e.toString(), e);
            throw new BinanceApiException("Binance request failed: " + sanitizedNetworkFailureReason(e), null, 503);
        }
    }

    /**
     * Returns a description of a network-level failure that is safe to persist, email, or send
     * to a webhook -- never the exception's own top-level message, which embeds the full signed
     * request URL for RestClientException's real-world subclasses. Prefers the root cause's own
     * message (a genuine I/O failure's cause -- e.g. SocketTimeoutException/ConnectException --
     * describes the failure itself, such as "Read timed out" or "Connection refused", never the
     * URL), falling back to just the exception's simple class name if there is no cause or its
     * message is empty. The full, unsanitized exception (including its URL-bearing message) is
     * still logged in full, server-side only, by the caller just above this.
     */
    private String sanitizedNetworkFailureReason(Exception e) {
        Throwable cause = e.getCause();
        if (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()) {
            return cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
        return e.getClass().getSimpleName();
    }

    /**
     * The single entry point every public Binance call (getCurrentPrice, getSymbolRules,
     * getOrderBookDepth, getSpread, getRecentCandles, getAllTradableUsdtSymbols,
     * getAll24hrTickers, getHistoricalPrice) goes through, so none of them can bypass
     * withCircuitBreakerAndRetry's shared circuit check and retry logic. `path` is exactly what
     * each of those methods builds (leading "?query=string" included), `healthKey` is the
     * literal "PUBLIC_ENDPOINT" string they record health under, and the retry is marked
     * idempotent (true) since every one of these is a plain GET with no side effects, same as
     * signedGet/signedDelete above.
     */
    private JsonNode publicGet(BrokerMode mode, String path) {
        return withCircuitBreakerAndRetry("PUBLIC_ENDPOINT", path, true, () -> executePublicCall(mode, path));
    }

    /** Periodically resyncs against exchange server time (public endpoint, no auth) rather than trusting the local clock indefinitely. */
    private long syncServerTime(String base) {
        var offsetRef = serverTimeOffsetMsByBase.computeIfAbsent(base, b -> new AtomicReference<>(0L));
        var checkedAtRef = offsetCheckedAtByBase.computeIfAbsent(base, b -> new AtomicReference<>(Instant.EPOCH));
        if (checkedAtRef.get().isBefore(Instant.now().minusSeconds(300))) {
            try {
                long sentAt = System.currentTimeMillis();
                ResponseEntity<String> resp = http.exchange(base + "/api/v3/time", HttpMethod.GET, HttpEntity.EMPTY, String.class);
                long serverTime = mapper.readTree(resp.getBody()).path("serverTime").asLong(System.currentTimeMillis());
                // The server read its clock about half way through the round trip.
                offsetRef.set(serverTime - (sentAt + System.currentTimeMillis()) / 2);
                checkedAtRef.set(Instant.now());
            } catch (Exception e) {
                // Leave the previous offset in place — a stale offset is safer than crashing every signed call on a transient failure.
            }
        }
        return offsetRef.get();
    }

    /**
     * Binance requires signed request payloads to be percent-encoded BEFORE the signature is
     * computed, or the server rejects the request with -1022 INVALID_SIGNATURE. Applied to every
     * dynamic parameter value in every query string built below; static literal values (MARKET,
     * SELL, GTC) contain no characters that would ever change under encoding, but are passed
     * through the same path for consistency rather than special-cased.
     */
    private String enc(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String hmacSha256(String secret, String data) {        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] hash = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign Binance request", e);
        }
    }

    private RestTemplate buildRestTemplate() {
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(8000);
        factory.setReadTimeout(8000);
        return new RestTemplate(factory);
    }

    /** Internal only — callers see OrderResult/AccountPermissions, never this exception directly,
     *  except getAccountPermissions/getBalance which let it propagate (caller decides how to surface it). */
    static class BinanceApiException extends RuntimeException {
        final String rawBody;
        final int statusCode;
        // Binance's documented contract for both 418 and 429 responses includes a Retry-After
        // header (seconds) telling the caller exactly how long to back off, rather than the
        // generic exponential backoff (attempt^2 * 500ms) used for ordinary 5xx failures. Null
        // when the header was absent or unparseable.
        final Long retryAfterSeconds;
        BinanceApiException(String message, String rawBody, int statusCode) {
            this(message, rawBody, statusCode, null);
        }
        BinanceApiException(String message, String rawBody, int statusCode, Long retryAfterSeconds) {
            super(message);
            this.rawBody = rawBody;
            this.statusCode = statusCode;
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }
}
