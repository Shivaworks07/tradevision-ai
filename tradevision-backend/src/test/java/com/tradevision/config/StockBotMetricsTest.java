package com.tradevision.config;

import com.tradevision.model.StockBotTrade;
import com.tradevision.repository.StockBotAccountRepository;
import com.tradevision.repository.StockBotTradeRepository;
import com.tradevision.service.StockBotService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StockBotMetricsTest {

    private final StockBotService bot = mock(StockBotService.class);
    private final StockBotTradeRepository trades = mock(StockBotTradeRepository.class);
    private final StockBotAccountRepository accounts = mock(StockBotAccountRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private double gauge(String name) { return registry.get(name).gauge().value(); }

    @Test
    void reportsLiveTradesOrdersInFlightReviewsHaltsAndErrors() {
        when(trades.countByLiveTrueAndStatusIn(StockBotTrade.ACTIVE)).thenReturn(3L);
        when(trades.countByLiveTrueAndStatusIn(List.of(StockBotTrade.PENDING, StockBotTrade.CLOSING))).thenReturn(1L);
        when(trades.countByLiveTrueAndNeedsReviewTrueAndStatusIn(StockBotTrade.ACTIVE)).thenReturn(2L);
        when(accounts.countByBotEnabledFalseAndHaltedAtNotNull()).thenReturn(1L);
        when(bot.marketOpen()).thenReturn(true);
        when(bot.runErrors()).thenReturn(4L);
        when(bot.lastRunCompletedAt()).thenReturn(Instant.now().minusSeconds(120));

        new StockBotMetrics(bot, trades, accounts).bindTo(registry);

        assertThat(gauge("tradevision.stockbot.live.trades.active")).isEqualTo(3);
        assertThat(gauge("tradevision.stockbot.live.orders.inflight")).isEqualTo(1);
        assertThat(gauge("tradevision.stockbot.live.trades.needs.review")).isEqualTo(2);
        assertThat(gauge("tradevision.stockbot.halted")).isEqualTo(1);
        assertThat(gauge("tradevision.stockbot.market.open")).isEqualTo(1);
        assertThat(gauge("tradevision.stockbot.run.age.seconds")).isBetween(119.0, 125.0);
        assertThat(registry.get("tradevision.stockbot.run.errors").functionCounter().count()).isEqualTo(4);
    }

    @Test
    void aRunAgeExistsBeforeTheFirstRunAndADatabaseFailureIsNoNumber() {
        when(trades.countByLiveTrueAndStatusIn(StockBotTrade.ACTIVE)).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        new StockBotMetrics(bot, trades, accounts).bindTo(registry);

        assertThat(gauge("tradevision.stockbot.run.age.seconds")).isBetween(0.0, 5.0);   // counted from start
        assertThat(gauge("tradevision.stockbot.live.trades.active")).isNaN();
    }
}
