package com.tradevision.service;

import com.tradevision.config.ShutdownState;
import com.tradevision.model.PaperTrialCoin;
import com.tradevision.model.PaperTrialTrade;
import com.tradevision.repository.PaperTrialCoinRepository;
import com.tradevision.repository.PaperTrialTradeRepository;
import com.tradevision.service.HistoricalReplayService.TradableSignal;
import com.tradevision.service.broker.BinanceBrokerAdapter;
import com.tradevision.service.broker.dto.Candle;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class PaperTrialTest {

    private static final long H = 3_600_000L;
    private static final Function<List<Candle>, TradableSignal> NO_CALLS = w -> null;

    /** A flat market at 100 with a 1-wide candle each hour: its average true range is 1. */
    private static List<Candle> flat(int n) {
        List<Candle> c = new ArrayList<>();
        for (int i = 0; i < n; i++) c.add(new Candle(i * H, 100, 100.5, 99.5, 100, 1));
        return c;
    }

    private static void add(List<Candle> c, double open, double high, double low, double close) {
        c.add(new Candle(c.size() * H, open, high, low, close, 1));
    }

    private static PaperTrialCoin at(int lastCandle) {
        PaperTrialCoin coin = new PaperTrialCoin();
        coin.setSymbol("ETHUSDT");
        coin.setLastCandle(lastCandle * H);
        return coin;
    }

    private static Map<Long, Boolean> btc(boolean up, int n) {
        Map<Long, Boolean> m = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) m.put(i * H, up);
        return m;
    }

    private static List<PaperTrialTrade> play(PaperTrialCoin coin, List<Candle> c, boolean btcUp, Function<List<Candle>, TradableSignal> calls) {
        return PaperTrialRules.play(coin, c, btc(btcUp, c.size()), Long.MAX_VALUE, calls);
    }

    @Test
    void theBreakoutBuysAboveTheLastFiftyHighsAndItsStopFollowsThePriceUp() {
        List<Candle> c = flat(400);
        add(c, 100, 102, 100, 102);
        PaperTrialCoin coin = at(399);
        assertThat(play(coin, c, true, NO_CALLS)).isEmpty();
        PaperTrialCoin.Open t = coin.getOpen().get(0);
        assertThat(t.getEntry()).isEqualTo(102);
        double firstStop = t.getStop();
        assertThat(firstStop).isBetween(98.0, 99.0); // three average ranges (a little over 1) below

        add(c, 102, 110.5, 102, 110);
        assertThat(play(coin, c, true, NO_CALLS)).isEmpty();
        double raised = coin.getOpen().get(0).getStop();
        assertThat(raised).isGreaterThan(102);

        add(c, 110, 110, 107, 107);
        play(coin, c, true, NO_CALLS);
        if (!coin.getOpen().isEmpty()) assertThat(coin.getOpen().get(0).getStop()).isGreaterThanOrEqualTo(raised);

        add(c, 107, 107, 90, 91);
        List<PaperTrialTrade> done = play(coin, c, true, NO_CALLS);
        assertThat(done).hasSize(1);
        assertThat(done.get(0).getReason()).isEqualTo("STOP");
        assertThat(done.get(0).getExit()).isGreaterThanOrEqualTo(raised);
        assertThat(done.get(0).getResultPct()).isCloseTo((done.get(0).getExit() / 102 - 1) * 100 - 0.30, within(1e-9));
        assertThat(coin.getOpen()).isEmpty();
    }

    @Test
    void noBreakoutIsBoughtWhileBitcoinIsNotRising() {
        List<Candle> c = flat(400);
        add(c, 100, 102, 100, 102);
        PaperTrialCoin coin = at(399);
        play(coin, c, false, NO_CALLS);
        assertThat(coin.getOpen()).isEmpty();
        assertThat(coin.getLastCandle()).isEqualTo(400 * H);
    }

    @Test
    void aBreakoutThatOpensBelowItsStopIsSoldAtTheOpen() {
        List<Candle> c = flat(400);
        add(c, 100, 102, 100, 102);
        add(c, 90, 91, 89, 90);
        PaperTrialTrade t = play(at(399), c, true, NO_CALLS).get(0);
        assertThat(t.getExit()).isEqualTo(90);
    }

    @Test
    void aCallSellsAtItsStopFirstThenItsTargetThenAfterFiftyCandles() {
        Function<List<Candle>, TradableSignal> buyOnce = w -> w.get(w.size() - 1).time() == 399 * H
            ? new TradableSignal(399 * H, "BUY", 65, 95, 105, 0, 0, 65) : null;
        List<Candle> both = flat(400);
        add(both, 100, 106, 94, 100);
        assertThat(play(at(398), both, false, buyOnce)).singleElement().satisfies(t -> {
            assertThat(t.getReason()).isEqualTo("STOP");
            assertThat(t.getResultPct()).isCloseTo(-5.30, within(1e-9));
            assertThat(t.getConfidence()).isEqualTo(65);
        });
        List<Candle> target = flat(400);
        add(target, 100, 106, 99, 100);
        assertThat(play(at(398), target, false, buyOnce)).singleElement().satisfies(t -> {
            assertThat(t.getReason()).isEqualTo("TARGET");
            assertThat(t.getResultPct()).isCloseTo(4.70, within(1e-9));
        });
        assertThat(play(at(398), flat(449), false, buyOnce)).isEmpty();
        assertThat(play(at(398), flat(450), false, buyOnce)).singleElement()
            .satisfies(t -> assertThat(t.getReason()).isEqualTo("TIME"));
    }

    @Test
    void theNextTradeWaitsForACandleAfterTheOneTheLastEndedOn() {
        Function<List<Candle>, TradableSignal> always = w -> new TradableSignal(0, "BUY", 65, 95, 105, 0, 0, 65);
        List<Candle> c = flat(400);
        add(c, 100, 106, 99, 100);
        PaperTrialCoin coin = at(398);
        assertThat(play(coin, c, false, always)).hasSize(1);
        assertThat(coin.getOpen()).isEmpty();
        add(c, 100, 100.5, 99.5, 100);
        play(coin, c, false, always);
        assertThat(coin.getOpen()).singleElement().satisfies(t -> assertThat(t.getTime()).isEqualTo(401 * H));
    }

    @Test
    void candlesPastTheLastOneKnownForBitcoinWait() {
        PaperTrialCoin coin = at(395);
        PaperTrialRules.play(coin, flat(400), btc(true, 398), 397 * H, NO_CALLS);
        assertThat(coin.getLastCandle()).isEqualTo(397 * H);
    }

    // ── The hourly job ──────────────────────────────────────────────────────

    private final PaperTrialCoinRepository coins = mock(PaperTrialCoinRepository.class);
    private final PaperTrialTradeRepository trades = mock(PaperTrialTradeRepository.class);
    private final BinanceBrokerAdapter binance = mock(BinanceBrokerAdapter.class);
    private final HistoricalReplayService replay = mock(HistoricalReplayService.class);
    private final Map<String, PaperTrialCoin> saved = new LinkedHashMap<>();

    private PaperTrialService service(int hour) {
        PaperTrialService s = new PaperTrialService(coins, trades, binance, replay, new ShutdownState());
        s.pauseMs = 0;
        s.clock = Clock.fixed(Instant.ofEpochMilli(hour * H + 60_000), ZoneOffset.UTC);
        when(coins.findAll()).thenAnswer(i -> new ArrayList<>(saved.values()));
        doAnswer(i -> { PaperTrialCoin c = i.getArgument(0); saved.put(c.getSymbol(), c); return c; }).when(coins).save(any());
        when(replay.tradableSignals(any(), anyDouble())).thenReturn(List.of());
        // The candle of the current hour is still forming, and must not count.
        when(binance.getCandlesFrom(anyString(), eq("1h"), anyLong(), anyInt())).thenAnswer(i -> flat(hour + 1));
        return s;
    }

    @Test
    void theTrialStartsAtTheNewestClosedCandleAndOnlyReadsPublicCandles() {
        PaperTrialService s = service(950);
        s.run();
        assertThat(saved).hasSize(PaperTrialService.COINS.size());
        assertThat(saved.get("BTCUSDT").getLastCandle()).isEqualTo(949 * H);
        assertThat(saved.get("BTCUSDT").getOpen()).isEmpty();
        verify(trades, never()).saveAll(any());

        s.run(); // the same hour again: nothing is due, so nothing is fetched
        verify(binance, atLeast(1)).isBlocked();
        verify(binance, times(PaperTrialService.COINS.size())).getCandlesFrom(anyString(), anyString(), anyLong(), anyInt());
        verifyNoMoreInteractions(binance);
    }

    @Test
    void aCoinThatCannotBeReadKeepsItsPlaceAndTheOthersGoOn() {
        service(950).run();
        PaperTrialService s = service(953);
        when(binance.getCandlesFrom(eq("ETHUSDT"), anyString(), anyLong(), anyInt())).thenThrow(new IllegalStateException("down"));
        s.run();
        assertThat(saved.get("ETHUSDT").getLastCandle()).isEqualTo(949 * H);
        assertThat(saved.get("SOLUSDT").getLastCandle()).isEqualTo(952 * H);
    }

    @Test
    void theViewCountsEachRuleAndTheOpenTradesAfterCosts() {
        PaperTrialCoin eth = at(500);
        eth.setStartPrice(100);
        eth.setLastPrice(110);
        eth.getOpen().add(new PaperTrialCoin.Open("BREAKOUT", 499 * H, 100, 95, 0, 110, 1, 0));
        eth.getOpen().add(new PaperTrialCoin.Open("CALLS", 499 * H, 100, 95, 120, 110, 1, 70));
        saved.put("ETHUSDT", eth);
        PaperTrialService s = service(501);
        when(trades.findAll()).thenReturn(List.of(trade("BREAKOUT", 1, 3), trade("BREAKOUT", 2, -1), trade("CALLS", 3, -2)));
        PaperTrialService.View v = s.view();
        assertThat(v.rules()).containsExactly(new PaperTrialService.RuleResult("BREAKOUT", 2, 50, 1.0, 1),
            new PaperTrialService.RuleResult("CALLS", 1, 0, -2.0, 1));
        assertThat(v.holdingPct()).isCloseTo(10, within(1e-9));
        assertThat(v.open()).singleElement().satisfies(o -> assertThat(o.resultPct()).isCloseTo(9.7, within(1e-9)));
        assertThat(v.latest()).extracting(PaperTrialTrade::getExitTime).containsExactly(2L, 1L);
    }

    @Test
    void theViewIsEmptyBeforeTheFirstRun() {
        PaperTrialService.View v = service(950).view();
        assertThat(v.startedAt()).isNull();
        assertThat(v.rules()).allSatisfy(r -> assertThat(r.avgPct()).isNull());
    }

    private static PaperTrialTrade trade(String rule, long exit, double pct) {
        return new PaperTrialTrade(rule + exit, rule, "ETHUSDT", 0, exit, 100, 101, "STOP", pct, 0);
    }
}
