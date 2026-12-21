package com.tradevision.service;

import com.tradevision.model.TradeCallRecord;
import com.tradevision.model.TradeOutcome;
import com.tradevision.repository.OrderRepository;
import com.tradevision.repository.TradeCallRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Covers CallResultUpdater's atomic conditional update, which avoids racing with a real
 * position outcome being written concurrently.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CallResultUpdaterTest {

    @Mock TradeCallRepository callRepo;
    @Mock OrderRepository orderRepo;
    @Mock MongoTemplate mongoTemplate;
    @Mock com.tradevision.config.ShutdownState shutdownState;
    @Mock com.tradevision.service.broker.BinanceBrokerAdapter binance;
    @Mock YahooRateGuard yahoo;

    @InjectMocks CallResultUpdater updater;

    private TradeCallRecord call;

    @BeforeEach
    void setup() {
        call = new TradeCallRecord();
        call.setId("call1");
        call.setSymbol("BTCUSDT");
        call.setDirection("LONG");
        // These 5 fields are BigDecimal.
        call.setEntryPrice(java.math.BigDecimal.valueOf(100.0));
        call.setStopLoss(java.math.BigDecimal.valueOf(90.0));
        call.setTarget1(java.math.BigDecimal.valueOf(110.0));
        call.setTarget2(java.math.BigDecimal.valueOf(120.0));
        call.setTarget3(java.math.BigDecimal.valueOf(130.0));
        call.setOutcome(new TradeOutcome());
    }

    @Test
    @DisplayName("updateResult: applies the theoretical result via an ATOMIC conditional update (outcome.result still PENDING), not a plain unconditional save")
    void updateResult_appliesViaAtomicConditionalUpdate() {
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(TradeCallRecord.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1, 1L, null));

        updater.updateResult(call, 111.0); // crosses target1

        ArgumentCaptor<Query> queryCaptor = ArgumentCaptor.forClass(Query.class);
        verify(mongoTemplate).updateFirst(queryCaptor.capture(), any(Update.class), eq(TradeCallRecord.class));
        assertThat(queryCaptor.getValue().getQueryObject().toString()).contains("call1").contains("PENDING");
        // The plain, unconditional save must never be used for this path.
        verify(callRepo, never()).save(any());
    }

    @Test
    @DisplayName("updateResult never touches MLWeightService, win or lose -- its ticker-crossing threshold check is a guess against whatever entry/SL/target this call was saved with (client-suppliable via POST /api/calls/save), never a real broker fill, so it must never feed the global, unscoped-by-user ML weights every live signal reads from. Only PositionMonitorService.writeRealOutcomeBackToSignal (a genuine, verified fill) may do that.")
    void updateResult_neverRecordsMLOutcome_evenOnAppliedResult() {
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(TradeCallRecord.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1, 1L, null));

        updater.updateResult(call, 111.0); // crosses target1 -> HIT_T1, applied

        // No MLWeightService dependency exists on this class at all any more -- nothing to verify
        // beyond the fact that the real outcome write still went through.
        verify(mongoTemplate).updateFirst(any(Query.class), any(Update.class), eq(TradeCallRecord.class));
    }

    @Test
    @DisplayName("updateResult: losing the atomic race (a real outcome was written between price-fetch and this save) does NOT throw and does not retry -- it's silently, correctly skipped")
    void updateResult_lostRace_skippedSilently() {
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(TradeCallRecord.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1, 0L, null)); // lost the race

        // Must not throw.
        updater.updateResult(call, 111.0);

        verify(callRepo, never()).save(any());
    }

    @Test
    @DisplayName("updateResult: no price threshold crossed -- never even attempts the update")
    void updateResult_noThresholdCrossed_neverAttemptsUpdate() {
        updater.updateResult(call, 105.0); // between entry and target1 -- no result

        verify(mongoTemplate, never()).updateFirst(any(), any(), eq(TradeCallRecord.class));
        verify(callRepo, never()).save(any());
    }

    @Test
    @DisplayName("updatePendingCalls: does nothing at all when the process is shutting down")
    void updatePendingCalls_shuttingDown_doesNothing() {
        when(shutdownState.isShuttingDown()).thenReturn(true);

        updater.updatePendingCalls();

        verify(callRepo, never()).findByOutcome_ResultOrderByCalledAtDesc(any(), any());
    }

    @Test
    @DisplayName("updatePendingCalls queries oldest-pending-first (ASC), not newest-first -- a backlog beyond the page size actually drains")
    void updatePendingCalls_queriesOldestPendingFirst() {
        when(callRepo.findByOutcome_ResultOrderByLastCheckedAtAscCalledAtAsc(eq("PENDING"), any()))
            .thenReturn(java.util.List.of());

        updater.updatePendingCalls();

        verify(callRepo).findByOutcome_ResultOrderByLastCheckedAtAscCalledAtAsc(eq("PENDING"), any());
        verify(callRepo, never()).findByOutcome_ResultOrderByCalledAtDesc(any(), any());
    }

    // ── point-in-time price -> actual high/low range over the elapsed window ─────────

    @Test
    @DisplayName("updateResultFromRange -- a LONG call whose range never touched SL or T1 applies nothing")
    void updateResultFromRange_long_noThresholdTouched_appliesNothing() {
        updater.updateResultFromRange(call, 108.0, 95.0); // between entry(100) and target1(110)/stopLoss(90)

        verify(mongoTemplate, never()).updateFirst(any(), any(), eq(TradeCallRecord.class));
    }

    @Test
    @DisplayName("updateResultFromRange -- a LONG call whose range's HIGH touched target1, even though the period's current/closing price never did, still applies HIT_T1 (a spike-and-revert is not invisible)")
    void updateResultFromRange_long_highTouchedTargetEvenThoughItReverted_appliesHitTarget() {
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(TradeCallRecord.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1, 1L, null));

        // Price spiked up to 111 (past target1=110) at some point in the window, then fell back
        // to 102 by "now" -- a single point-in-time check at 102 would see nothing crossed.
        updater.updateResultFromRange(call, 111.0, 102.0);

        ArgumentCaptor<Update> updateCaptor = ArgumentCaptor.forClass(Update.class);
        verify(mongoTemplate).updateFirst(any(Query.class), updateCaptor.capture(), eq(TradeCallRecord.class));
        assertThat(updateCaptor.getValue().getUpdateObject().toString()).contains("HIT_T1");
    }

    @Test
    @DisplayName("updateResultFromRange -- a LONG call whose range dipped to the stop loss is reported as HIT_SL even if the same window's high also touched a target (conservative: SL always wins when both are ambiguously possible)")
    void updateResultFromRange_long_bothStopAndTargetInRange_stopLossTakesPrecedence() {
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(TradeCallRecord.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1, 1L, null));

        // Both the stop loss (90) and target1 (110) fall inside [85, 115] -- can't know which was
        // touched first from a high/low pair alone, so the conservative outcome (SL) is reported.
        updater.updateResultFromRange(call, 115.0, 85.0);

        ArgumentCaptor<Update> updateCaptor = ArgumentCaptor.forClass(Update.class);
        verify(mongoTemplate).updateFirst(any(Query.class), updateCaptor.capture(), eq(TradeCallRecord.class));
        assertThat(updateCaptor.getValue().getUpdateObject().toString()).contains("HIT_SL");
    }

    @Test
    @DisplayName("updateResultFromRange -- a SHORT call's stop loss is checked against the period HIGH, and its targets against the period LOW (direction-correct, mirrored from the LONG case)")
    void updateResultFromRange_short_usesCorrectSideOfRangeForEachThreshold() {
        call.setDirection("SHORT");
        call.setEntryPrice(java.math.BigDecimal.valueOf(100.0));
        call.setStopLoss(java.math.BigDecimal.valueOf(110.0));
        call.setTarget1(java.math.BigDecimal.valueOf(90.0));
        call.setTarget2(java.math.BigDecimal.valueOf(80.0));
        call.setTarget3(java.math.BigDecimal.valueOf(70.0));
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(TradeCallRecord.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1, 1L, null));

        // High never reached the stop (110); low dipped to target1 (90).
        updater.updateResultFromRange(call, 105.0, 89.0);

        ArgumentCaptor<Update> updateCaptor = ArgumentCaptor.forClass(Update.class);
        verify(mongoTemplate).updateFirst(any(Query.class), updateCaptor.capture(), eq(TradeCallRecord.class));
        assertThat(updateCaptor.getValue().getUpdateObject().toString()).contains("HIT_T1");
    }

    @Test
    @DisplayName("fetchPriceRange -- parses a Binance klines array into the max-high/min-low across every returned candle, not just the last one")
    void fetchPriceRange_binanceKlines_computesMaxHighMinLowAcrossAllCandles() throws Exception {
        call.setMarket("CRYPTO");
        call.setCalledAt(java.time.LocalDateTime.now().minusHours(2));
        var restTemplateField = CallResultUpdater.class.getDeclaredField("restTemplate");
        restTemplateField.setAccessible(true);
        var mockHttp = org.mockito.Mockito.mock(RestTemplate.class);
        // restTemplate is `final`, but not static -- reflection can still overwrite a plain final
        // instance field in Java 21 (same technique already established in this codebase's own
        // BinanceBrokerAdapterTest.injectMockRestTemplate).
        restTemplateField.set(updater, mockHttp);
        // Three candles: highs 105/108/103, lows 99/101/97 -- true range across all three is
        // high=108, low=97, neither of which is the last candle's own high/low alone.
        String klinesJson = "[[0,\"100\",\"105\",\"99\",\"104\",\"1\"],"
            + "[0,\"104\",\"108\",\"101\",\"106\",\"1\"],"
            + "[0,\"106\",\"103\",\"97\",\"100\",\"1\"]]";
        when(mockHttp.getForObject(org.mockito.ArgumentMatchers.contains("api.binance.com"), eq(String.class)))
            .thenReturn(klinesJson);

        var range = updater.fetchPriceRange(call);

        assertThat(range).isNotNull();
        assertThat(range.high()).isEqualTo(108.0);
        assertThat(range.low()).isEqualTo(97.0);
    }

    @Test
    @DisplayName("fetchPriceRange (stocks) -- asks Yahoo for prices from the call's own time and ignores candles that opened before it")
    void fetchPriceRange_yahoo_onlyCandlesFromTheCallOnward() throws Exception {
        call.setMarket("STOCK");
        call.setSymbol("M&M");
        var calledAt = java.time.LocalDateTime.now().minusHours(3);
        call.setCalledAt(calledAt);
        long fromSec = calledAt.atZone(java.time.ZoneId.systemDefault()).toEpochSecond();
        var restTemplateField = CallResultUpdater.class.getDeclaredField("restTemplate");
        restTemplateField.setAccessible(true);
        var mockHttp = org.mockito.Mockito.mock(RestTemplate.class);
        restTemplateField.set(updater, mockHttp);
        // The first candle opened before the call (its 120 high / 80 low must not count).
        String chart = "{\"chart\":{\"result\":[{\"timestamp\":[" + (fromSec - 300) + "," + (fromSec + 60) + "," + (fromSec + 360) + "],"
            + "\"indicators\":{\"quote\":[{\"high\":[120,104,106],\"low\":[80,99,null]}]}}]}}";
        ArgumentCaptor<java.net.URI> url = ArgumentCaptor.forClass(java.net.URI.class);
        when(mockHttp.getForObject(url.capture(), eq(String.class))).thenReturn(chart);

        var range = updater.fetchPriceRange(call);

        // Encoded exactly once: & in the symbol is %26, not left raw or encoded twice.
        assertThat(url.getValue().toString()).contains("/chart/M%26M.NS?period1=" + fromSec).contains("&interval=5m");
        assertThat(range).isNotNull();
        assertThat(range.high()).isEqualTo(106.0);
        assertThat(range.low()).isEqualTo(99.0);
    }

    @Test
    @DisplayName("fetchPriceRange (index) -- a NIFTY 50 call is checked against ^NSEI itself, not a made-up ^NSEI.NS")
    void fetchPriceRange_index_usesTheIndexTicker() throws Exception {
        call.setMarket("STOCK");
        call.setSymbol("^NSEI");
        call.setCalledAt(java.time.LocalDateTime.now().minusHours(3));
        var restTemplateField = CallResultUpdater.class.getDeclaredField("restTemplate");
        restTemplateField.setAccessible(true);
        var mockHttp = org.mockito.Mockito.mock(RestTemplate.class);
        restTemplateField.set(updater, mockHttp);
        ArgumentCaptor<java.net.URI> url = ArgumentCaptor.forClass(java.net.URI.class);
        when(mockHttp.getForObject(url.capture(), eq(String.class))).thenReturn("{\"chart\":{\"result\":[]}}");

        updater.fetchPriceRange(call);

        assertThat(url.getValue().toString()).contains("/chart/%5ENSEI?period1=").doesNotContain(".NS");
    }

    @Test
    @DisplayName("updatePendingCalls closes a pending WAIT call as EXPIRED instead of scoring it as a SHORT")
    void updatePendingCalls_waitCall_expiresWithoutPriceCheck() {
        var w = new com.tradevision.model.TradeCallRecord();
        w.setId("w1"); w.setDirection("WAIT"); w.setMarket("CRYPTO"); w.setSymbol("BTC");
        w.setCalledAt(java.time.LocalDateTime.now().minusHours(1));
        when(callRepo.findByOutcome_ResultOrderByLastCheckedAtAscCalledAtAsc(eq("PENDING"), any()))
            .thenReturn(java.util.List.of(w));
        when(orderRepo.existsBySignalId("w1")).thenReturn(false);

        updater.updatePendingCalls();

        ArgumentCaptor<Update> updates = ArgumentCaptor.forClass(Update.class);
        verify(mongoTemplate, org.mockito.Mockito.atLeastOnce()).updateFirst(any(Query.class), updates.capture(), eq(TradeCallRecord.class));
        assertThat(updates.getAllValues().stream().map(u -> u.getUpdateObject().toString()))
            .anySatisfy(u -> assertThat(u).contains("EXPIRED"))
            .noneSatisfy(u -> assertThat(u).contains("HIT_"));
    }

    @Test
    @DisplayName("updatePendingCalls stamps each call it looks at, so the next run moves on to others")
    void updatePendingCalls_stampsLastChecked() {
        var call = new com.tradevision.model.TradeCallRecord();
        call.setId("c1");
        when(callRepo.findByOutcome_ResultOrderByLastCheckedAtAscCalledAtAsc(eq("PENDING"), any()))
            .thenReturn(java.util.List.of(call));
        when(orderRepo.existsBySignalId("c1")).thenReturn(true);

        updater.updatePendingCalls();

        org.assertj.core.api.Assertions.assertThat(call.getLastCheckedAt()).isNotNull();
    }

    @Test
    @DisplayName("fetchPriceRange (crypto) -- sends nothing to Binance while it has this server banned, and checks the call again on a later run")
    void fetchPriceRange_binanceBanned_sendsNothing() throws Exception {
        call.setMarket("CRYPTO");
        call.setCalledAt(java.time.LocalDateTime.now().minusHours(2));
        var restTemplateField = CallResultUpdater.class.getDeclaredField("restTemplate");
        restTemplateField.setAccessible(true);
        var mockHttp = org.mockito.Mockito.mock(RestTemplate.class);
        restTemplateField.set(updater, mockHttp);
        when(binance.isBlocked()).thenReturn(true);

        assertThat(updater.fetchPriceRange(call)).isNull();
        org.mockito.Mockito.verifyNoInteractions(mockHttp);
    }

    @Test
    @DisplayName("fetchPriceRange (crypto) -- a 418 from Binance is recorded on the shared ban, so the trading engine stops too")
    void fetchPriceRange_binance418_recordsSharedBan() throws Exception {
        call.setMarket("CRYPTO");
        call.setCalledAt(java.time.LocalDateTime.now().minusHours(2));
        var restTemplateField = CallResultUpdater.class.getDeclaredField("restTemplate");
        restTemplateField.setAccessible(true);
        var mockHttp = org.mockito.Mockito.mock(RestTemplate.class);
        restTemplateField.set(updater, mockHttp);
        String body = "{\"code\":-1003,\"msg\":\"IP banned until 1797663537659.\"}";
        when(mockHttp.getForObject(org.mockito.ArgumentMatchers.contains("api.binance.com"), eq(String.class)))
            .thenThrow(org.springframework.web.client.HttpClientErrorException.create(
                org.springframework.http.HttpStatusCode.valueOf(418), "I'm a teapot", new org.springframework.http.HttpHeaders(),
                body.getBytes(java.nio.charset.StandardCharsets.UTF_8), java.nio.charset.StandardCharsets.UTF_8));

        assertThat(updater.fetchPriceRange(call)).isNull();
        verify(binance).noteBlocked(eq(418), org.mockito.ArgumentMatchers.isNull(), eq(body), eq("/api/v3/klines"));
    }

    @Test
    @DisplayName("fetchPriceRange (stock) -- while Yahoo is limiting the server, no request is sent; the call is checked on a later run")
    void fetchPriceRange_stockWhileYahooLimited_sendsNothing() throws Exception {
        call.setMarket("STOCK");
        call.setSymbol("TCS");
        call.setCalledAt(java.time.LocalDateTime.now().minusHours(2));
        var restTemplateField = CallResultUpdater.class.getDeclaredField("restTemplate");
        restTemplateField.setAccessible(true);
        var mockHttp = org.mockito.Mockito.mock(RestTemplate.class);
        restTemplateField.set(updater, mockHttp);
        when(yahoo.isBlocked()).thenReturn(true);

        assertThat(updater.fetchPriceRange(call)).isNull();
        org.mockito.Mockito.verifyNoInteractions(mockHttp);
    }

    @Test
    @DisplayName("fetchPriceRange (stock) -- a 429 from Yahoo is recorded on the shared pause, so the stock bot backs off too")
    void fetchPriceRange_yahoo429_recordsSharedPause() throws Exception {
        call.setMarket("STOCK");
        call.setSymbol("KOTAKBANK");
        call.setCalledAt(java.time.LocalDateTime.now().minusHours(2));
        var restTemplateField = CallResultUpdater.class.getDeclaredField("restTemplate");
        restTemplateField.setAccessible(true);
        var mockHttp = org.mockito.Mockito.mock(RestTemplate.class);
        restTemplateField.set(updater, mockHttp);
        var headers = new org.springframework.http.HttpHeaders();
        headers.set("Retry-After", "30");
        when(mockHttp.getForObject(org.mockito.ArgumentMatchers.<java.net.URI>argThat(u -> u.toString().contains("finance.yahoo.com")), eq(String.class)))
            .thenThrow(org.springframework.web.client.HttpClientErrorException.create(
                org.springframework.http.HttpStatusCode.valueOf(429), "Too Many Requests", headers,
                "Edge: Too Many Requests".getBytes(java.nio.charset.StandardCharsets.UTF_8), java.nio.charset.StandardCharsets.UTF_8));

        assertThat(updater.fetchPriceRange(call)).isNull();
        verify(yahoo).noteFailure(429, "30", "KOTAKBANK.NS");
    }
}
