package com.tradevision.service;

import com.tradevision.model.TradeCallRecord;
import com.tradevision.model.TradeOutcome;
import com.tradevision.repository.TradeCallRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.domain.PageRequest;

/**
 * Periodically resolves PENDING trade calls by comparing their stop-loss/target levels against
 * real market price history. Uses this class's own SLF4J logger throughout -- println bypasses
 * logging.level entirely (can't be turned down in production, isn't captured by any log
 * aggregator that scrapes SLF4J/Logback output specifically, and carries none of the correlation
 * id CorrelationIdFilter injects into every other log line for the same request). No PII here
 * (symbol/price/result only), so no masking is needed in this class specifically.
 */
@Service
@RequiredArgsConstructor
public class CallResultUpdater {
    private static final Logger log = LoggerFactory.getLogger(CallResultUpdater.class);
    private final TradeCallRepository callRepo;
    /** Used to check whether a signal was actually auto-traded (via OrderRepository.existsBySignalId), so a real broker-backed outcome is never overwritten by a guess. */
    private final com.tradevision.repository.OrderRepository orderRepo;
    // Backs the atomic guard in updateResult below.
    private final org.springframework.data.mongodb.core.MongoTemplate mongoTemplate;
    // This class's own two result paths (the ticker-crossing TP/SL guess in updateResult, and
    // the 30-day-EXPIRED sweep above) are never backed by a real broker fill -- see both call
    // sites' own comments for the full reasoning -- so neither may feed the global,
    // unscoped-by-user ML weights every live signal reads from. That write happens only from
    // PositionMonitorService.writeRealOutcomeBackToSignal, the one place a real, verified fill is
    // actually known.
    /** Gates this scheduled task on shutdown, same as every other @Scheduled method in this codebase. */
    private final com.tradevision.config.ShutdownState shutdownState;
    // Binance bans this server's IP for every caller at once; checking crypto calls during a ban
    // would lengthen it for the trading engine, so these wait until it lifts.
    private final com.tradevision.service.broker.BinanceBrokerAdapter binance;
    // Same for Yahoo: a 429 there pauses the stock bot's quotes too, so stock calls wait it out.
    private final YahooRateGuard yahoo;
    private final RestTemplate restTemplate = yahooReady(new RestTemplate());

    private static RestTemplate yahooReady(RestTemplate rt) {
        rt.getInterceptors().add(YahooRateGuard.browserHeaders());
        return rt;
    }
    private final ObjectMapper mapper = new ObjectMapper();

    // Spaces out this method's own outbound requests to each market data provider (Binance
    // klines, Yahoo chart) so a post-restart backlog of up to 50 PENDING calls can't fire that
    // many blocking REST calls back-to-back in a few hundred milliseconds. 50 calls * 250ms is
    // still well inside this scheduled task's own 5-minute period, and spreads the burst out
    // instead of risking a provider-side weight/rate-limit ban (observed in production as a
    // Binance 418 "Way too much request weight used" response) on the very first run after a
    // deploy, when the backlog is largest.
    private static final long PROVIDER_REQUEST_THROTTLE_MS = 250;

    @Scheduled(fixedDelay = 300000, scheduler = "maintenanceScheduler")
    public void updatePendingCalls() {
        if (shutdownState.isShuttingDown()) return;
        // Least recently checked first: most calls stay PENDING for days, so picking by age would
        // look at the same 50 every run and never reach the rest.
        List<TradeCallRecord> pending = callRepo.findByOutcome_ResultOrderByLastCheckedAtAscCalledAtAsc("PENDING", PageRequest.of(0, 50));
        for (TradeCallRecord call : pending) {
            try {
                call.setLastCheckedAt(LocalDateTime.now());
                mongoTemplate.updateFirst(
                    new org.springframework.data.mongodb.core.query.Query(
                        org.springframework.data.mongodb.core.query.Criteria.where("id").is(call.getId())),
                    new org.springframework.data.mongodb.core.query.Update().set("lastCheckedAt", call.getLastCheckedAt()),
                    TradeCallRecord.class);
                // If this call was actually auto-traded, its real outcome comes from
                // PositionMonitorService's broker reconciliation — this theoretical
                // ticker-crossing check must never overwrite that with a guessed result. (It
                // also shouldn't normally get the chance to, since PositionMonitorService
                // writes the real outcome back onto the call when a linked position closes —
                // but this guard is the actual enforcement.)
                if (orderRepo.existsBySignalId(call.getId())) {
                    continue;
                }
                if (call.getCalledAt().isBefore(LocalDateTime.now().minusDays(30))) {
                    TradeOutcome o = call.getOutcome() != null ? call.getOutcome() : new TradeOutcome();
                    o.setResult("EXPIRED"); o.setResolvedAt(LocalDateTime.now());
                    // Same atomic-conditional pattern as updateResult's own identical update
                    // below, same reasoning -- a plain callRepo.save() here could overwrite a
                    // real outcome written between this loop iteration's own existsBySignalId()
                    // check above and this save.
                    var expiredUpdateResult = mongoTemplate.updateFirst(
                        new org.springframework.data.mongodb.core.query.Query(
                            org.springframework.data.mongodb.core.query.Criteria.where("id").is(call.getId())
                                .and("outcome.result").is("PENDING")),
                        new org.springframework.data.mongodb.core.query.Update().set("outcome", o),
                        TradeCallRecord.class);
                    // An EXPIRED result still counts toward totalCalls (the warm-up threshold)
                    // even though it affects neither wins nor losses (see
                    // MLWeightService.recordOutcome's own isWin/loss logic). This whole branch
                    // is reached precisely for calls with no linked real order (the
                    // existsBySignalId guard above already sent every order-backed call down a
                    // different path), which includes every call saved via POST /api/calls/save
                    // with arbitrary client-supplied RSI/MACD/pattern features that simply aged
                    // out unresolved. The global, unscoped per-symbol ML weights that every
                    // user's live signal-scoring reads from must only ever learn from real,
                    // broker-confirmed fills -- see PositionMonitorService.
                    // writeRealOutcomeBackToSignal, the one place that does this. "EXPIRED"
                    // never counts as a win or a loss in MLWeightService's own isWin/loss logic
                    // anyway (neither startsWith "HIT_T" nor equals "HIT_SL").
                    continue;
                }
                // A WAIT call has no position to score (it was being treated as a SHORT); calls
                // like that can no longer be saved, and any older one is closed as expired.
                if (!"LONG".equals(call.getDirection()) && !"SHORT".equals(call.getDirection())) {
                    TradeOutcome o = call.getOutcome() != null ? call.getOutcome() : new TradeOutcome();
                    o.setResult("EXPIRED"); o.setResolvedAt(LocalDateTime.now());
                    mongoTemplate.updateFirst(
                        new org.springframework.data.mongodb.core.query.Query(
                            org.springframework.data.mongodb.core.query.Criteria.where("id").is(call.getId())
                                .and("outcome.result").is("PENDING")),
                        new org.springframework.data.mongodb.core.query.Update().set("outcome", o),
                        TradeCallRecord.class);
                    continue;
                }
                PriceRange range = fetchPriceRange(call);
                // Throttle AFTER the real network call, not before -- a call resolved by one of
                // the continue branches above (already order-backed, or EXPIRED) never touches
                // the network at all and shouldn't be slowed down waiting on this provider's own
                // rate limit.
                try {
                    Thread.sleep(PROVIDER_REQUEST_THROTTLE_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return; // shutting down or interrupted -- don't keep firing requests
                }
                if (range == null) continue;
                updateResultFromRange(call, range.high(), range.low());
            } catch (Exception e) {
                log.warn("[Updater] {}: {}", call.getSymbol(), e.getMessage());
            }
        }
    }

    /**
     * The highest and lowest price actually reached over an interval, not a single instant.
     * Package-private (record, not private class) purely so its accessors are directly usable
     * from CallResultUpdaterTest without needing a real network call.
     */
    record PriceRange(double high, double low) {}

    /**
     * Fetching a single current spot price every 5 minutes and comparing that one instant
     * against stopLoss/target1/2/3 would miss a real price spike or crash that touched a target
     * or the stop loss and reverted before the next 5-minute check, silently misreporting a
     * call's actual outcome. Fetches the real high/low actually reached across the whole window
     * from the call's own calledAt to now instead, via each market's own OHLC
     * candle data (Binance klines for crypto; Yahoo's chart quote arrays for stocks), and
     * updateResultFromRange below evaluates crossing against those actual extremes.
     *
     * Interval size is picked per elapsed duration to stay within each provider's own per-request
     * candle-count ceiling (Binance klines: 1000 max) while still covering the full window in one
     * call -- a coarser interval for an older, longer-open call trades finer intra-candle
     * resolution for coverage of the whole elapsed window, which is still strictly more accurate
     * than a single point-in-time price for that same call.
     */
    PriceRange fetchPriceRange(TradeCallRecord call) {
        try {
            long calledAtMillis = call.getCalledAt()
                .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
            long elapsedMs = System.currentTimeMillis() - calledAtMillis;
            long elapsedHours = elapsedMs / 3_600_000L;

            if ("CRYPTO".equals(call.getMarket())) {
                // Handles both symbol formats this class actually sees: the manual trade-call
                // UI's display style ("BTC/USDT") and the autonomous scanner's raw exchange
                // format ("BTCUSDT", confirmed by AutonomousScannerService's own log lines --
                // e.g. "skipping BTCUSDT"). The old unconditional "+ USDT" assumed every symbol
                // arrived without the quote asset already attached, so a scanner-sourced call
                // got turned into "BTCUSDTUSDT" here and Binance rejected it with "Invalid
                // symbol" on every single range check for that call.
                String raw = call.getSymbol().replace("/", "");
                String sym = raw.toUpperCase().endsWith("USDT") ? raw : raw + "USDT";
                // Chosen so the full elapsed window fits comfortably under Binance's own 1000-
                // candle-per-request ceiling: 288 5m candles/day, 168 1h candles/week, 180 4h
                // candles for the full 30-day expiry window this class already enforces above.
                String interval = elapsedHours < 24 ? "5m" : elapsedHours < 24 * 7 ? "1h" : "4h";
                if (binance.isBlocked()) return null;   // tried again on a later run, once the ban lifts
                String resp;
                try {
                    resp = restTemplate.getForObject(
                        "https://api.binance.com/api/v3/klines?symbol=" + sym + "&interval=" + interval
                            + "&startTime=" + calledAtMillis + "&limit=1000", String.class);
                } catch (org.springframework.web.client.HttpStatusCodeException e) {
                    binance.noteBlocked(e.getStatusCode().value(),
                        e.getResponseHeaders() != null ? e.getResponseHeaders().getFirst("Retry-After") : null,
                        e.getResponseBodyAsString(), "/api/v3/klines");
                    throw e;
                }
                return rangeFromBinanceKlines(mapper.readTree(resp));
            } else if ("STOCK".equals(call.getMarket())) {
                // An index (^NSEI, ^BSESN) or a ticker that already names its exchange is used as it is.
                String sym = call.getSymbol().startsWith("^") || call.getSymbol().contains(".")
                    ? call.getSymbol() : call.getSymbol() + ".NS";
                // Only candles from the call's own time onward: a fixed range (1d/5d/1mo) also
                // covered prices from before the call was saved, which could mark a target or the
                // stop as hit by a move that happened before the call existed.
                long fromSec = calledAtMillis / 1000;
                long toSec = System.currentTimeMillis() / 1000;
                String interval = elapsedHours < 24 * 5 ? "5m" : "1h";
                if (yahoo.isBlocked()) return null;   // tried again on a later run, once the pause ends
                String resp;
                try {
                    resp = restTemplate.getForObject(java.net.URI.create(
                        "https://query1.finance.yahoo.com/v8/finance/chart/"
                            + java.net.URLEncoder.encode(sym, java.nio.charset.StandardCharsets.UTF_8) + "?period1=" + fromSec
                            + "&period2=" + toSec + "&interval=" + interval), String.class);
                } catch (org.springframework.web.client.HttpStatusCodeException e) {
                    yahoo.noteFailure(e.getStatusCode().value(),
                        e.getResponseHeaders() != null ? e.getResponseHeaders().getFirst("Retry-After") : null, sym);
                    throw e;
                }
                yahoo.noteSuccess();
                return rangeFromYahooChart(mapper.readTree(resp), fromSec);
            }
        } catch (Exception e) {
            log.warn("[Updater] {}: failed to fetch price range ({})", call.getSymbol(), e.getMessage());
        }
        return null;
    }

    private PriceRange rangeFromBinanceKlines(JsonNode klines) {
        if (!klines.isArray() || klines.isEmpty()) return null;
        double high = Double.NEGATIVE_INFINITY;
        double low = Double.POSITIVE_INFINITY;
        for (JsonNode k : klines) {
            // Kline array layout: [openTime, open, high, low, close, volume, ...] -- same field
            // positions BinanceBrokerAdapter.getRecentCandles already relies on elsewhere.
            high = Math.max(high, k.get(2).asDouble());
            low = Math.min(low, k.get(3).asDouble());
        }
        if (Double.isInfinite(high) || Double.isInfinite(low)) return null;
        return new PriceRange(high, low);
    }

    /** High and low of the candles that start at or after {@code fromSec}; earlier candles are ignored. */
    PriceRange rangeFromYahooChart(JsonNode chart, long fromSec) {
        JsonNode quote = chart.at("/chart/result/0/indicators/quote/0");
        if (quote.isMissingNode()) return null;
        JsonNode times = chart.at("/chart/result/0/timestamp");
        JsonNode highs = quote.path("high");
        JsonNode lows = quote.path("low");
        double high = Double.NEGATIVE_INFINITY;
        double low = Double.POSITIVE_INFINITY;
        for (int i = 0; i < highs.size(); i++) {
            // A candle that opened before the call also holds prices from before it.
            if (times.isArray() && i < times.size() && times.get(i).asLong() < fromSec) continue;
            JsonNode h = highs.get(i), l = i < lows.size() ? lows.get(i) : null;
            if (h != null && !h.isNull()) high = Math.max(high, h.asDouble());
            if (l != null && !l.isNull()) low = Math.min(low, l.asDouble());
        }
        if (Double.isInfinite(high) || Double.isInfinite(low)) {
            // Every bar in range was null (e.g. a market holiday) -- fall back to the single
            // current price from the chart's own meta block rather than reporting nothing.
            double current = chart.at("/chart/result/0/meta/regularMarketPrice").asDouble(0);
            if (current <= 0) return null;
            return new PriceRange(current, current);
        }
        return new PriceRange(high, low);
    }

    /**
     * See fetchPriceRange's own comment above. Evaluates crossing
     * against the actual high/low reached over the window, not a single price. Stop-loss is
     * always checked first regardless of whether a target was also touched in the same window --
     * deliberately conservative, since a candle's high/low alone can't say which was touched
     * FIRST, and a trading-outcome report should never overstate a result it can't actually
     * verify. Delegates to updateResult(call, price) with the exact boundary value that was
     * crossed (stopLoss/target1/2/3) rather than re-implementing the same precedence and PnL
     * logic a second time -- passing the boundary value itself makes updateResult's own
     * comparisons trivially true for that same outcome, so there's exactly one place this
     * decision logic lives.
     */
    void updateResultFromRange(TradeCallRecord call, double periodHigh, double periodLow) {
        boolean isLong = "LONG".equals(call.getDirection());
        double stopLoss = call.getStopLoss().doubleValue();
        double target1 = call.getTarget1().doubleValue();
        double target2 = call.getTarget2().doubleValue();
        double target3 = call.getTarget3().doubleValue();

        Double decisivePrice = null;
        if (isLong) {
            if (periodLow <= stopLoss) decisivePrice = stopLoss;
            else if (periodHigh >= target3) decisivePrice = target3;
            else if (periodHigh >= target2) decisivePrice = target2;
            else if (periodHigh >= target1) decisivePrice = target1;
        } else {
            if (periodHigh >= stopLoss) decisivePrice = stopLoss;
            else if (periodLow <= target3) decisivePrice = target3;
            else if (periodLow <= target2) decisivePrice = target2;
            else if (periodLow <= target1) decisivePrice = target1;
        }
        if (decisivePrice != null) {
            updateResult(call, decisivePrice);
        }
    }

    // Package-private, not private, specifically so the atomic-update guard below is directly
    // testable without needing a real network call through fetchPrice() -- restTemplate here is
    // a real, non-mockable inline-initialized field, not a constructor-injected dependency a
    // test could swap out.
    void updateResult(TradeCallRecord call, double price) {
        boolean isLong = "LONG".equals(call.getDirection());
        TradeOutcome o = call.getOutcome() != null ? call.getOutcome() : new TradeOutcome();
        String result = null;
        // These fields are BigDecimal -- .doubleValue() here converts at this method's own
        // internal-comparison boundary, deliberately not cascading into the shared
        // PnlCalculator utility below (used by TradeCallService too) or TradeOutcome's own
        // Double fields. See TradeCallRecord's own field comment.
        double stopLoss = call.getStopLoss().doubleValue();
        double target1 = call.getTarget1().doubleValue();
        double target2 = call.getTarget2().doubleValue();
        double target3 = call.getTarget3().doubleValue();
        if (isLong) {
            if (price <= stopLoss) result="HIT_SL";
            else if (price >= target3) result="HIT_T3";
            else if (price >= target2) result="HIT_T2";
            else if (price >= target1) result="HIT_T1";
        } else {
            if (price >= stopLoss) result="HIT_SL";
            else if (price <= target3) result="HIT_T3";
            else if (price <= target2) result="HIT_T2";
            else if (price <= target1) result="HIT_T1";
        }
        if (result != null) {
            o.setResult(result); o.setExitPrice(price); o.setResolvedAt(LocalDateTime.now());
            if (call.getEntryPrice().doubleValue() > 0) {
                // The single, shared PnL computation (also used by TradeCallService) rather
                // than duplicating the formula here. See PnlCalculator's own class javadoc.
                var pnl = com.tradevision.util.PnlCalculator.compute(call.getEntryPrice().doubleValue(), price, stopLoss, isLong);
                o.setPnlPct(pnl.pnlPct());
                o.setPnlR(pnl.pnlR());
            }
            call.setOutcome(o);
            // The guard at the top of updatePendingCalls() only checks existsBySignalId() once,
            // at the start of this call's own loop iteration. Between that check and this save,
            // fetchPrice() makes a real, potentially slow network call -- if a real trade
            // executes and PositionMonitorService writes the actual outcome onto this same call
            // during that exact window, a plain callRepo.save(call) here would silently
            // overwrite it with this theoretical, ticker-crossing-based guess. An atomic
            // conditional update instead, re-checked fresh at the moment of the actual write,
            // not trusted from when the loop iteration started: only applies if outcome.result
            // is still "PENDING" in the database right now. A real outcome write landing in
            // that window means this update simply doesn't apply -- "lost the race, and that's
            // correct."
            var updateResult = mongoTemplate.updateFirst(
                new org.springframework.data.mongodb.core.query.Query(
                    org.springframework.data.mongodb.core.query.Criteria.where("id").is(call.getId())
                        .and("outcome.result").is("PENDING")),
                new org.springframework.data.mongodb.core.query.Update().set("outcome", o),
                TradeCallRecord.class);
            if (updateResult.getModifiedCount() == 0) {
                log.info("[Updater] {}: skipped applying theoretical result {} -- this call's real outcome was written by "
                    + "something else during price-fetch.", call.getSymbol(), result);
                return;
            }
            // This method's own guessed result (a plain price-vs-SL/target comparison against
            // whatever entry/SL/target values the call was saved with -- client-suppliable,
            // never verified against a real fill) never feeds the global, unscoped per-symbol ML
            // weights that every user's live signal-scoring reads from -- that learner only ever
            // hears about real, broker-confirmed fills, via
            // PositionMonitorService.writeRealOutcomeBackToSignal. This method still writes the
            // theoretical result onto the call's own outcome (above) -- that's real, useful
            // history for the user who saved the call -- it just doesn't feed the shared learner.
            log.info("[Updater] {} -> {} @{}", call.getSymbol(), result, price);
        }
    }
}
