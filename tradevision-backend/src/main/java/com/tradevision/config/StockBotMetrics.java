package com.tradevision.config;

import com.tradevision.model.StockBotTrade;
import com.tradevision.repository.StockBotAccountRepository;
import com.tradevision.repository.StockBotTradeRepository;
import com.tradevision.service.StockBotService;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The stock bot's gauges for Prometheus, kept apart from the crypto engine's TradingMetrics.
 * Counts only: no user, account or symbol labels. A gauge whose database read fails reports NaN.
 */
@Component
public class StockBotMetrics implements MeterBinder {

    private final StockBotService bot;
    private final StockBotTradeRepository trades;
    private final StockBotAccountRepository accounts;
    private final Instant startedAt = Instant.now();

    public StockBotMetrics(StockBotService bot, StockBotTradeRepository trades, StockBotAccountRepository accounts) {
        this.bot = bot;
        this.trades = trades;
        this.accounts = accounts;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        gauge(registry, "tradevision.stockbot.market.open", () -> bot.marketOpen() ? 1 : 0);
        // Seconds since the scheduled run last finished, or since start before the first run.
        gauge(registry, "tradevision.stockbot.run.age.seconds", () -> {
            Instant last = bot.lastRunCompletedAt();
            return Duration.between(last != null ? last : startedAt, Instant.now()).toSeconds();
        });
        gauge(registry, "tradevision.stockbot.live.trades.active", () -> trades.countByLiveTrueAndStatusIn(StockBotTrade.ACTIVE));
        // Live buys and sells sent to Angel One and not yet settled.
        gauge(registry, "tradevision.stockbot.live.orders.inflight",
            () -> trades.countByLiveTrueAndStatusIn(List.of(StockBotTrade.PENDING, StockBotTrade.CLOSING)));
        gauge(registry, "tradevision.stockbot.live.trades.needs.review",
            () -> trades.countByLiveTrueAndNeedsReviewTrueAndStatusIn(StockBotTrade.ACTIVE));
        gauge(registry, "tradevision.stockbot.halted", accounts::countByBotEnabledFalseAndHaltedAtNotNull);
        FunctionCounter.builder("tradevision.stockbot.run.errors", bot, StockBotService::runErrors).register(registry);
    }

    private static void gauge(MeterRegistry registry, String name, java.util.function.Supplier<Number> value) {
        Gauge.builder(name, () -> {
            try {
                return value.get();
            } catch (RuntimeException e) {
                return Double.NaN;   // the database is unreachable: no number rather than a wrong one
            }
        }).strongReference(true).register(registry);
    }
}
