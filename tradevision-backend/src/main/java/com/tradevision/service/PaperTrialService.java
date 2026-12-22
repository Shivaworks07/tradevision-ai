package com.tradevision.service;

import com.tradevision.config.ShutdownState;
import com.tradevision.model.PaperTrialCoin;
import com.tradevision.model.PaperTrialTrade;
import com.tradevision.repository.PaperTrialCoinRepository;
import com.tradevision.repository.PaperTrialTradeRepository;
import com.tradevision.service.broker.BinanceBrokerAdapter;
import com.tradevision.service.broker.dto.Candle;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tries the 1-hour breakout rule on new prices, next to today's buy calls on the same coins and
 * hours, to see whether it earns anything before any bot uses it. See {@link PaperTrialRules}.
 *
 * <p>Paper only, by construction: it reads public candles and writes its own two collections. It
 * has no account, key or order service, and no bot reads its trades.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaperTrialService {

    static final String BTC = "BTCUSDT";
    static final List<String> COINS = List.of(BTC, "ETHUSDT", "SOLUSDT", "XRPUSDT", "DOGEUSDT", "LINKUSDT", "NEARUSDT",
        "INJUSDT", "FETUSDT", "APTUSDT", "BNBUSDT", "ADAUSDT", "AVAXUSDT", "LTCUSDT", "SUIUSDT", "ARBUSDT");
    /** Fewer finished trades than this say more about luck than about a rule. */
    static final int ENOUGH_TRADES = 200;
    private static final long HOUR = PaperTrialRules.HOUR;
    /** Candles read before the first new one, so the 200 EMA has settled. */
    static final int WARM_UP = 900;
    private static final int LATEST_SHOWN = 30;

    private final PaperTrialCoinRepository coins;
    private final PaperTrialTradeRepository trades;
    private final BinanceBrokerAdapter binance;
    private final HistoricalReplayService replay;
    private final ShutdownState shutdownState;

    /** Replaced in tests. */
    Clock clock = Clock.systemUTC();
    long pauseMs = 200;

    public record OpenTrade(String symbol, long time, double entry, double stop, double price, double resultPct) {}
    public record RuleResult(String rule, int closed, Integer winPct, Double avgPct, int open) {}
    public record View(Long startedAt, Long updatedAt, int coins, int enoughTrades, double costPct, Double holdingPct,
                       List<RuleResult> rules, List<OpenTrade> open, List<PaperTrialTrade> latest) {}

    /** Plays any hour that has closed since the last run. After downtime it catches up in order. */
    @Scheduled(fixedDelay = 10 * 60_000, initialDelay = 240_000, scheduler = "maintenanceScheduler")
    public void run() {
        long lastClosed = clock.millis() / HOUR * HOUR - HOUR;
        Map<String, PaperTrialCoin> saved = new HashMap<>();
        coins.findAll().forEach(c -> saved.put(c.getSymbol(), c));
        List<String> due = COINS.stream().filter(s -> !saved.containsKey(s) || saved.get(s).getLastCandle() < lastClosed).toList();
        if (due.isEmpty()) return;
        long oldest = due.stream().filter(saved::containsKey).mapToLong(s -> saved.get(s).getLastCandle()).min().orElse(lastClosed);
        List<Candle> btc = candles(BTC, oldest);
        if (btc.isEmpty()) return;
        Map<Long, Boolean> btcUp = PaperTrialRules.rising(btc);
        long btcLast = btc.get(btc.size() - 1).time();
        for (String symbol : due) {
            if (shutdownState.isShuttingDown()) return;
            try {
                PaperTrialCoin coin = saved.get(symbol);
                List<Candle> c = BTC.equals(symbol) ? btc : candles(symbol, coin == null ? lastClosed : coin.getLastCandle());
                if (c.isEmpty()) continue;
                if (coin == null) {
                    coins.save(start(symbol, c.get(c.size() - 1)));
                    continue;
                }
                List<PaperTrialTrade> done = PaperTrialRules.play(coin, c, btcUp, btcLast, this::call);
                // Trades first: a crash in between plays the same candles again and writes the same trades.
                trades.saveAll(done);
                coins.save(coin);
            } catch (RuntimeException e) {
                log.warn("[PaperTrial] {} skipped this time: {}", symbol, e.getMessage());
            }
        }
    }

    /** A new coin starts at the newest closed candle: only prices after it count. */
    private static PaperTrialCoin start(String symbol, Candle newest) {
        PaperTrialCoin coin = new PaperTrialCoin();
        coin.setSymbol(symbol);
        coin.setStartedAt(newest.time() + HOUR);
        coin.setStartPrice(newest.close());
        coin.setLastCandle(newest.time());
        coin.setLastPrice(newest.close());
        return coin;
    }

    private HistoricalReplayService.TradableSignal call(List<Candle> window) {
        var s = replay.tradableSignals(window, PaperTrialRules.CALL_CONFIDENCE);
        return s.isEmpty() ? null : s.get(s.size() - 1);
    }

    /**
     * Closed hourly candles from {@link #WARM_UP} before {@code lastCandle} to now. Empty when
     * Binance can't be read or a page is missing, so an hour is never played on half the prices.
     */
    private List<Candle> candles(String symbol, long lastCandle) {
        List<Candle> out = new ArrayList<>();
        long from = lastCandle - WARM_UP * HOUR;
        while (true) {
            if (binance.isBlocked()) return List.of();
            List<Candle> page;
            try {
                page = binance.getCandlesFrom(symbol, "1h", from, 1000);
                Thread.sleep(pauseMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return List.of();
            } catch (RuntimeException e) {
                return List.of();
            }
            for (Candle c : page) if (c.time() + HOUR <= clock.millis()) out.add(c);
            if (page.size() < 1000) return out;
            from = page.get(page.size() - 1).time() + HOUR;
        }
    }

    /** The trial so far. */
    public View view() {
        List<PaperTrialCoin> all = coins.findAll();
        List<PaperTrialTrade> closed = trades.findAll();
        List<RuleResult> rules = new ArrayList<>();
        for (String rule : List.of(PaperTrialRules.BREAKOUT, PaperTrialRules.CALLS)) {
            double[] r = closed.stream().filter(t -> rule.equals(t.getRule())).mapToDouble(PaperTrialTrade::getResultPct).toArray();
            long wins = Arrays.stream(r).filter(v -> v > 0).count();
            int open = (int) all.stream().flatMap(c -> c.getOpen().stream()).filter(t -> rule.equals(t.getRule())).count();
            rules.add(new RuleResult(rule, r.length, r.length == 0 ? null : (int) Math.round(100.0 * wins / r.length),
                r.length == 0 ? null : Arrays.stream(r).average().orElse(0), open));
        }
        List<OpenTrade> open = all.stream().flatMap(c -> c.getOpen().stream()
                .filter(t -> PaperTrialRules.BREAKOUT.equals(t.getRule()))
                .map(t -> new OpenTrade(c.getSymbol(), t.getTime() + HOUR, t.getEntry(), t.getStop(), c.getLastPrice(),
                    (c.getLastPrice() / t.getEntry() - 1) * 100 - PaperTrialRules.COST_PCT)))
            .sorted(Comparator.comparingLong(OpenTrade::time).reversed()).toList();
        List<PaperTrialTrade> latest = closed.stream().filter(t -> PaperTrialRules.BREAKOUT.equals(t.getRule()))
            .sorted(Comparator.comparingLong(PaperTrialTrade::getExitTime).reversed()).limit(LATEST_SHOWN).toList();
        return new View(all.isEmpty() ? null : all.stream().mapToLong(PaperTrialCoin::getStartedAt).min().getAsLong(),
            all.isEmpty() ? null : all.stream().mapToLong(PaperTrialCoin::getLastCandle).max().getAsLong() + HOUR,
            all.size(), ENOUGH_TRADES, PaperTrialRules.COST_PCT,
            all.isEmpty() ? null : all.stream().mapToDouble(c -> (c.getLastPrice() / c.getStartPrice() - 1) * 100).average().getAsDouble(),
            rules, open, latest);
    }
}
