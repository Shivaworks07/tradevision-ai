package com.tradevision.service;

import com.tradevision.model.BrokerMode;
import com.tradevision.service.broker.BinanceBrokerAdapter;
import com.tradevision.service.broker.dto.Candle;
import com.tradevision.util.IndicatorMath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The market around a trade: whether NIFTY and BTC are above their 50-day averages, how a stock
 * did against NIFTY, and how much of it trades a day. Both bots use it for their optional market
 * filters, and the screens show it next to the calls. Each index is fetched at most once every
 * 30 minutes for the whole server.
 */
@Service
public class MarketContextService {

    private static final Logger log = LoggerFactory.getLogger(MarketContextService.class);
    private static final Duration CACHE_FOR = Duration.ofMinutes(30);
    /** About a month and three months of trading days. */
    public static final int MONTH_BARS = 21, QUARTER_BARS = 63;
    /** The liquidity filter's floor: ₹10 crore traded a day on average over 20 days. */
    public static final double MIN_TURNOVER_INR = 10_00_00_000;

    /**
     * An index's trend from its daily closes. {@code change1m}/{@code change3m} are fractions
     * (0.05 = 5%).
     */
    public record Trend(String name, double close, double ema20, double ema50, double change1m, double change3m, long asOf) {
        public boolean belowEma50() { return close < ema50; }
    }

    private record Cached(Optional<Trend> trend, Instant at) {}

    private final StockQuoteService quotes;
    private final BinanceBrokerAdapter binance;
    private final Clock clock;
    private final AtomicReference<Cached> nifty = new AtomicReference<>();
    private final AtomicReference<Cached> btc = new AtomicReference<>();

    @Autowired
    public MarketContextService(StockQuoteService quotes, BinanceBrokerAdapter binance) {
        this(quotes, binance, Clock.systemUTC());
    }

    MarketContextService(StockQuoteService quotes, BinanceBrokerAdapter binance, Clock clock) {
        this.quotes = quotes;
        this.binance = binance;
        this.clock = clock;
    }

    /** NIFTY 50's daily trend, or empty when Yahoo can't be read right now. */
    public Optional<Trend> nifty() {
        return cached(nifty, () -> quotes.daily("^NSEI", "1y", "NIFTY")
            .flatMap(q -> trend("NIFTY 50", q.daily())));
    }

    /** Bitcoin's daily trend from Binance's public candles, or empty when Binance can't be read. */
    public Optional<Trend> btc() {
        return cached(btc, () -> {
            if (binance.isBlocked()) return Optional.empty();
            try {
                List<Candle> d = binance.getRecentCandles("BTCUSDT", "1d", 120, BrokerMode.LIVE);
                // The last daily candle is still forming.
                return trend("Bitcoin", d.size() > 1 ? d.subList(0, d.size() - 1) : d);
            } catch (Exception e) {
                log.debug("BTC trend unavailable: {}", e.getMessage());
                return Optional.empty();
            }
        });
    }

    /** A failed read is cached too, for a shorter time, so a Yahoo or Binance outage isn't hammered. */
    private Optional<Trend> cached(AtomicReference<Cached> ref, Supplier<Optional<Trend>> load) {
        Instant now = clock.instant();
        Cached c = ref.get();
        if (c != null && c.at().plus(c.trend().isPresent() ? CACHE_FOR : Duration.ofMinutes(5)).isAfter(now)) return c.trend();
        Optional<Trend> t;
        try { t = load.get(); } catch (Exception e) { t = Optional.empty(); }
        ref.set(new Cached(t, now));
        return t;
    }

    /** Needs 50 daily closes for the 50-day average. */
    public static Optional<Trend> trend(String name, List<Candle> daily) {
        if (daily == null || daily.size() < 50) return Optional.empty();
        Candle last = daily.get(daily.size() - 1);
        return Optional.of(new Trend(name, last.close(), IndicatorMath.ema(daily, 20), IndicatorMath.ema(daily, 50),
            change(daily, MONTH_BARS), change(daily, QUARTER_BARS), last.time()));
    }

    /** The change in close over the last {@code bars} candles, as a fraction; 0 with too few. */
    public static double change(List<Candle> daily, int bars) {
        if (daily == null || daily.size() <= bars) return 0;
        double then = daily.get(daily.size() - 1 - bars).close();
        return then > 0 ? daily.get(daily.size() - 1).close() / then - 1 : 0;
    }

    /** A stock's 3-month change less NIFTY's, as a fraction: above 0 means it beat NIFTY. */
    public static double strengthVsNifty(List<Candle> stockDaily, Trend nifty) {
        return change(stockDaily, QUARTER_BARS) - nifty.change3m();
    }

    /** The average rupee value traded a day over the last 20 candles. */
    public static double averageTurnover(List<Candle> daily) {
        if (daily == null || daily.isEmpty()) return 0;
        int from = Math.max(0, daily.size() - 20);
        double sum = 0;
        for (int i = from; i < daily.size(); i++) sum += daily.get(i).close() * daily.get(i).volume();
        return sum / (daily.size() - from);
    }
}
