package com.tradevision.service;

import com.tradevision.model.RiskProfile;
import com.tradevision.service.broker.dto.Candle;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class MarketFiltersTest {

    private static List<Candle> closes(int n, double start, double step, double volume) {
        List<Candle> out = new ArrayList<>();
        for (int i = 0; i < n; i++) { double c = start + i * step; out.add(new Candle(i, c, c, c, c, volume)); }
        return out;
    }

    @Test
    void readsATrendAndAStocksStrengthAndTurnover() {
        List<Candle> rising = closes(100, 100, 1, 0);
        MarketContextService.Trend t = MarketContextService.trend("X", rising).orElseThrow();
        assertThat(t.belowEma50()).isFalse();
        assertThat(t.change1m()).isCloseTo(199.0 / 178 - 1, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(MarketContextService.trend("X", closes(49, 100, 1, 0))).isEmpty();
        assertThat(MarketContextService.trend("X", closes(100, 200, -1, 0)).orElseThrow().belowEma50()).isTrue();

        // Flat for months against an index up 10%: 10 points weaker.
        assertThat(MarketContextService.strengthVsNifty(closes(100, 50, 0, 0),
            new MarketContextService.Trend("N", 1, 1, 1, 0, 0.10, 0))).isCloseTo(-0.10, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(MarketContextService.averageTurnover(closes(30, 1000, 0, 2000))).isEqualTo(2_000_000);
    }

    @Test
    void springKnowsWhichConstructorToUse() throws Exception {
        // With a second, test-only constructor Spring needs to be told; without it the app doesn't start.
        assertThat(MarketContextService.class
            .getConstructor(StockQuoteService.class, com.tradevision.service.broker.BinanceBrokerAdapter.class)
            .isAnnotationPresent(org.springframework.beans.factory.annotation.Autowired.class)).isTrue();
    }

    @Test
    void listsOnlyAnnouncedEventsByMarket() {
        assertThat(MarketEvents.on(LocalDate.of(2027, 2, 5), MarketEvents.STOCK)).map(MarketEvents.Event::name).contains("RBI policy decision");
        assertThat(MarketEvents.on(LocalDate.of(2027, 2, 5), MarketEvents.CRYPTO)).isEmpty();
        assertThat(MarketEvents.on(LocalDate.of(2027, 10, 27), MarketEvents.CRYPTO)).isEmpty();   // a strategy meeting, no decision
        assertThat(MarketEvents.upcoming(LocalDate.of(2027, 12, 1), 5)).extracting(MarketEvents.Event::date)
            .containsExactly(LocalDate.of(2027, 12, 10));
    }

    @Test
    void theCryptoBotsFiltersBlockOtherCoinsWhileBtcFallsAndOnEventDays() {
        AutoTradeService svc = mock(AutoTradeService.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        MarketContextService market = mock(MarketContextService.class);
        svc.setMarketContext(market);
        RiskProfile p = new RiskProfile();
        LocalDate plainDay = LocalDate.of(2027, 1, 20);

        when(market.btc()).thenReturn(Optional.of(new MarketContextService.Trend("Bitcoin", 90_000, 92_000, 95_000, 0, 0, 0)));
        assertThat(svc.marketFilterBlock(p, "ETHUSDT", plainDay)).isNull();          // both filters off

        p.setBtcTrendFilter(true);
        assertThat(svc.marketFilterBlock(p, "ETHUSDT", plainDay))
            .isEqualTo("BTC is below its 50-day average ($90,000 against $95,000): no buys of other coins while the BTC trend filter is on.");
        assertThat(svc.marketFilterBlock(p, "BTCUSDT", plainDay)).isNull();          // BTC's own call already reads its trend

        when(market.btc()).thenReturn(Optional.empty());
        assertThat(svc.marketFilterBlock(p, "SOLUSDT", plainDay)).startsWith("BTC's prices couldn't be read");

        p.setBtcTrendFilter(false);
        p.setEventDayPause(true);
        assertThat(svc.marketFilterBlock(p, "BTCUSDT", LocalDate.of(2027, 1, 27)))
            .isEqualTo("US Federal Reserve rate decision today: no new buys (event-day pause).");
        assertThat(BotDecisionService.level("REJECTED_BTC_TREND")).isEqualTo("BLOCK");
    }

    @Test
    void theCryptoBotSkipsCallsOfAKindThatHasBeenLosingLatelyOnlyWithTheSwitchOn() {
        AutoTradeService svc = mock(AutoTradeService.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        CallCalibrationService cal = mock(CallCalibrationService.class);
        var lately = new CallSimulator.Stats(40, 12, 25, 30.0, -0.12, -0.1);
        when(cal.losingLately("CRYPTO", "1h", "LONG", 72)).thenReturn(Optional.of(new com.tradevision.model.CallCalibration.Group(
            "CRYPTO", "1h", "LONG", "70-80", 0, lately, lately, lately, lately)));
        RiskProfile p = new RiskProfile();
        assertThat(svc.losingSetupSkip(p, "1h", "LONG", 72)).isNull();     // no record wired yet
        svc.setCalibration(cal);
        assertThat(svc.losingSetupSkip(p, "1h", "LONG", 72)).isNull();     // switch off
        p.setSkipLosingSetups(true);
        assertThat(svc.losingSetupSkip(p, "1h", "LONG", 72)).isEqualTo(
            "Buy calls on 1h with 70-80% confidence have been losing lately (-0.12R a trade over 40 calls in the last 90 days): skipped.");
        assertThat(svc.losingSetupSkip(p, "1h", "LONG", 85)).isNull();     // another kind
        assertThat(BotDecisionService.level("REJECTED_LOSING_SETUP")).isEqualTo("SKIP");
    }

    @Test
    void losingLatelyNeedsThirtyRecentCallsLosingOnAverage() {
        var g = (java.util.function.BiFunction<Integer, Double, com.tradevision.model.CallCalibration.Group>) (n, r) ->
            new com.tradevision.model.CallCalibration.Group("CRYPTO", "1h", "LONG", "70-80", 0, null, null, null,
                new CallSimulator.Stats(n, 0, 0, 0.0, r, r));
        assertThat(g.apply(30, -0.01).losingLately()).isTrue();
        assertThat(g.apply(29, -0.5).losingLately()).isFalse();
        assertThat(g.apply(60, 0.0).losingLately()).isFalse();
        assertThat(new com.tradevision.model.CallCalibration.Group("CRYPTO", "1h", "LONG", "70-80", 0, null, null, null, null)
            .losingLately()).isFalse();   // saved before "lately" existed
    }
}
