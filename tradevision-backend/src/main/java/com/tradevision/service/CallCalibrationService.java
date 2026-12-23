package com.tradevision.service;

import com.tradevision.model.CallCalibration;
import com.tradevision.repository.CallCalibrationRepository;
import com.tradevision.service.broker.BinanceBrokerAdapter;
import com.tradevision.service.broker.dto.Candle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Measures the call engine on past candles, slowly and in the background: about two years of
 * 15-minute candles for five large coins (also grouped into 30-minute, hourly, 4-hour and daily ones) and five years of
 * daily candles for the Nifty 100. Each call is replayed with {@link CallSimulator}, and the
 * results are saved grouped by market, timeframe, direction and confidence, with the most recent
 * year kept apart from the older ones.
 *
 * <p>It runs at most once a week (a check every 6 hours, the first 5 minutes after start-up, since a free server sleeps when idle), or
 * when an admin asks. The candles are read once per run, a page at a time with pauses, and the
 * run stops early if Binance or Yahoo starts limiting the server. Nothing here changes how either
 * bot trades: the results are shown on calls and in a report.
 */
@Service
public class CallCalibrationService {

    private static final Logger log = LoggerFactory.getLogger(CallCalibrationService.class);

    static final List<String> COINS = List.of("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT", "XRPUSDT");
    static final Duration CRYPTO_HISTORY = Duration.ofDays(730);
    static final Duration RECENT = Duration.ofDays(365);
    static final Duration LATELY = Duration.ofDays(90);
    static final Duration EVERY = Duration.ofDays(7);
    /** Binance spot fee per side plus slippage per side, both ways. */
    static final double CRYPTO_COST = 2 * (0.001 + 0.0005);
    /** The stock bot's own charges on a ₹5,000 delivery trade, both ways, as a fraction. */
    static final double STOCK_COST = (StockBotCharges.buy(5000) + StockBotCharges.sell(5000)) / 5000;
    /** About a year of daily candles: what the stock bot reads for each call. */
    static final int STOCK_WINDOW = 248;
    private static final long HOUR = 3_600_000L;
    private static final long BASE = HOUR / 4;
    /** The crypto timeframes measured, each built from the 15-minute candles. */
    private static final Map<String, Long> CRYPTO_TIMEFRAMES = new LinkedHashMap<>();
    static {
        CRYPTO_TIMEFRAMES.put("15m", BASE);
        CRYPTO_TIMEFRAMES.put("30m", 2 * BASE);
        CRYPTO_TIMEFRAMES.put("1h", HOUR);
        CRYPTO_TIMEFRAMES.put("4h", 4 * HOUR);
        CRYPTO_TIMEFRAMES.put("1d", 24 * HOUR);
    }

    private final CallCalibrationRepository repo;
    private final BinanceBrokerAdapter binance;
    private final StockQuoteService quotes;
    private final ServerSignalEngine engine;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "call-calibration");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    /** Pauses between reads, so a run never bursts at Binance (a page of klines weighs 2 of 6,000 a minute) or Yahoo. */
    long binancePauseMs = 300;
    long yahooPauseMs = 1500;

    @Autowired
    public CallCalibrationService(CallCalibrationRepository repo, BinanceBrokerAdapter binance,
                                  StockQuoteService quotes, ServerSignalEngine engine) {
        this(repo, binance, quotes, engine, Clock.systemUTC());
    }

    CallCalibrationService(CallCalibrationRepository repo, BinanceBrokerAdapter binance, StockQuoteService quotes,
                           ServerSignalEngine engine, Clock clock) {
        this.repo = repo;
        this.binance = binance;
        this.quotes = quotes;
        this.engine = engine;
        this.clock = clock;
    }

    public Optional<CallCalibration> latest() {
        return repo.findById(CallCalibration.LATEST);
    }

    private volatile CallCalibration cached;
    private volatile Instant cachedAt = Instant.EPOCH;

    /**
     * The measured group of a call, when that kind of call has been losing lately: for the bots'
     * "skip setups losing lately" switch. Read from the database at most every 10 minutes. Empty
     * when nothing has been measured, so with no record the switch skips nothing.
     */
    public Optional<CallCalibration.Group> losingLately(String market, String timeframe, String direction, double confidence) {
        if (cachedAt.isBefore(clock.instant().minus(Duration.ofMinutes(10)))) {
            try {
                cached = latest().orElse(null);
            } catch (RuntimeException e) {
                log.warn("[Calibration] could not read the measured record: {}", e.getMessage());
            }
            cachedAt = clock.instant();
        }
        CallCalibration c = cached;
        if (c == null || c.getGroups() == null) return Optional.empty();
        String tf = timeframe == null ? "" : timeframe.toLowerCase(Locale.ROOT);
        String bucket = CallSimulator.bucket(confidence);
        return c.getGroups().stream()
            .filter(g -> g.market().equals(market) && g.timeframe().equals(tf) && g.direction().equals(direction)
                && g.bucket().equals(bucket) && g.losingLately())
            .findFirst();
    }

    public boolean isRunning() { return running.get(); }

    /**
     * Runs when the last finished run is a week old, or there has been none. A run that read nothing
     * is tried again at the next check, and one that got only coins or only stocks after a day.
     */
    @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT6H")
    public void runIfDue() {
        Optional<CallCalibration> last = latest();
        boolean due = last.map(c -> c.getFinishedAt() == null || CallCalibration.FAILED.equals(c.getStatus())
                // A first run cut short (the server slept or restarted) is tried again after two hours.
                ? c.getStartedAt() == null || c.getStartedAt().isBefore(clock.instant().minus(Duration.ofHours(2)))
                : c.getFinishedAt().isBefore(clock.instant().minus(missesAMarket(c) ? Duration.ofDays(1) : EVERY))
                    || !coversEveryTimeframe(c))
            .orElse(true);
        if (due) start();
    }

    private static boolean missesAMarket(CallCalibration c) {
        return c.getGroups().stream().map(CallCalibration.Group::market).distinct().count() == 1;
    }

    /** False for a result that has crypto groups but not on every timeframe: an older version measured fewer. */
    private static boolean coversEveryTimeframe(CallCalibration c) {
        Set<String> has = c.getGroups().stream().filter(g -> "CRYPTO".equals(g.market()))
            .map(CallCalibration.Group::timeframe).collect(Collectors.toSet());
        return has.isEmpty() || has.containsAll(CRYPTO_TIMEFRAMES.keySet());
    }

    /** Starts a run in the background; false if one is already running. */
    public boolean start() {
        if (!running.compareAndSet(false, true)) return false;
        worker.submit(() -> {
            try {
                run();
            } catch (Exception e) {
                log.warn("[Calibration] run failed: {}", e.getMessage(), e);
            } finally {
                running.set(false);
            }
        });
        return true;
    }

    /** One full run, in the calling thread. */
    void run() {
        Optional<CallCalibration> previous = latest();
        Instant started = clock.instant();
        if (previous.isEmpty()) {
            // The first run: say it has started. Later runs leave the last results readable meanwhile.
            CallCalibration placeholder = new CallCalibration();
            placeholder.setId(CallCalibration.LATEST);
            placeholder.setStatus(CallCalibration.RUNNING);
            placeholder.setStartedAt(started);
            placeholder.setMessage("Measuring past calls; this takes a few minutes.");
            repo.save(placeholder);
        }

        List<CallCalibration.Group> groups = new ArrayList<>();
        List<CallCalibration.ExitComparison> exits = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        try {
            measureCrypto(groups, exits, notes);
            measureStocks(groups, exits, notes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            notes.add("The run was stopped before it finished.");
        }
        CallCalibration done = new CallCalibration();
        done.setId(CallCalibration.LATEST);
        done.setStartedAt(started);
        done.setFinishedAt(clock.instant());
        done.setGroups(groups);
        done.setExits(exits);
        done.setNotes(notes);
        done.setStatus(groups.isEmpty() ? CallCalibration.FAILED : CallCalibration.DONE);
        done.setMessage(groups.isEmpty() ? "No past candles could be read; the next run tries again."
            : "Measured " + groups.stream().mapToInt(g -> g.all().trades()).sum() + " past calls.");
        if (groups.isEmpty() && previous.isPresent() && !previous.get().getGroups().isEmpty()) {
            // Keep the last good results rather than replace them with nothing; the next check retries.
            CallCalibration keep = previous.get();
            keep.setMessage("The last run could read no past candles, so these are the results from before.");
            repo.save(keep);
        } else {
            repo.save(done);
        }
        log.info("[Calibration] {} ({})", done.getMessage(), Duration.between(started, done.getFinishedAt()));
    }

    private void measureCrypto(List<CallCalibration.Group> groups, List<CallCalibration.ExitComparison> exits,
                               List<String> notes) throws InterruptedException {
        Map<String, List<CallSimulator.Trade>> byTf = new LinkedHashMap<>();
        long lastTime = 0;
        int coins = 0;
        for (String coin : COINS) {
            List<Candle> past = past(coin);
            if (past.size() < 4000) {
                notes.add(coin + ": not enough past candles could be read (" + past.size() + ").");
                continue;
            }
            coins++;
            lastTime = Math.max(lastTime, past.get(past.size() - 1).time());
            for (Map.Entry<String, Long> tf : CRYPTO_TIMEFRAMES.entrySet()) {
                List<Candle> c = tf.getValue() == BASE ? past : CallSimulator.aggregate(past, BASE, tf.getValue());
                byTf.computeIfAbsent(tf.getKey(), k -> new ArrayList<>())
                    .addAll(replay(c, HistoricalReplayService.SCAN_WINDOW, tf.getKey(), CRYPTO_COST));
            }
        }
        if (coins == 0) return;
        long recentFrom = lastTime - RECENT.toMillis();
        notes.add("Crypto: " + coins + " coins, 15-minute candles over about two years to "
            + Instant.ofEpochMilli(lastTime).toString().substring(0, 10)
            + ", also grouped into 30-minute, hourly, 4-hour and daily ones. Costs: 0.1% fee and 0.05% slippage each way.");
        long latelyFrom = lastTime - LATELY.toMillis();
        byTf.forEach((tf, trades) -> summarise("CRYPTO", tf, trades, recentFrom, latelyFrom, groups, exits));
    }

    private void measureStocks(List<CallCalibration.Group> groups, List<CallCalibration.ExitComparison> exits,
                               List<String> notes) throws InterruptedException {
        List<CallSimulator.Trade> trades = new ArrayList<>();
        long lastTime = 0;
        int read = 0;
        for (String sym : NseUniverse.NIFTY_100) {
            Optional<StockQuoteService.Quote> q = quotes.daily(sym + ".NS", "5y", sym);
            Thread.sleep(yahooPauseMs);
            if (q.isEmpty() || q.get().daily().size() < STOCK_WINDOW + 100) continue;
            List<Candle> daily = q.get().daily();
            read++;
            lastTime = Math.max(lastTime, daily.get(daily.size() - 1).time());
            trades.addAll(replay(daily, STOCK_WINDOW, "1d", STOCK_COST));
        }
        if (read == 0) {
            notes.add("NSE stocks: Yahoo gave no past prices this run.");
            return;
        }
        notes.add(String.format(Locale.ROOT,
            "NSE stocks: %d of the Nifty 100, daily candles over about five years to %s. Costs: the stock bot's own "
                + "charges on a ₹5,000 delivery trade, %.2f%% both ways.",
            read, Instant.ofEpochMilli(lastTime).toString().substring(0, 10), STOCK_COST * 100));
        summarise("STOCK", "1d", trades, lastTime - RECENT.toMillis(), lastTime - LATELY.toMillis(), groups, exits);
    }

    private List<CallSimulator.Trade> replay(List<Candle> candles, int window, String tf, double cost) {
        Function<List<Candle>, ServerSignalEngine.Signal> analyze = engine::analyze;
        return CallSimulator.replay(candles, window, CallSimulator.horizonBars(tf), cost, false, analyze);
    }

    /** About two years of finished 15-minute candles, a page of 1,000 at a time. */
    List<Candle> past(String coin) throws InterruptedException {
        long now = clock.millis();
        long from = now - CRYPTO_HISTORY.toMillis();
        List<Candle> out = new ArrayList<>();
        while (from < now) {
            if (binance.isBlocked()) break;
            List<Candle> page;
            try {
                page = binance.getCandlesFrom(coin, "15m", from, 1000);
            } catch (RuntimeException e) {
                break;
            }
            Thread.sleep(binancePauseMs);
            if (page.isEmpty()) break;
            for (Candle c : page) if (c.time() + BASE <= now) out.add(c);
            long next = page.get(page.size() - 1).time() + BASE;
            if (next <= from || page.size() < 1000) break;
            from = next;
        }
        return out;
    }

    static void summarise(String market, String tf, List<CallSimulator.Trade> trades, long recentFrom, long latelyFrom,
                          List<CallCalibration.Group> groups, List<CallCalibration.ExitComparison> exits) {
        if (trades.isEmpty()) return;
        Map<String, List<CallSimulator.Trade>> byKey = trades.stream().collect(Collectors.groupingBy(
            t -> t.direction() + "|" + CallSimulator.bucket(t.confidence()), LinkedHashMap::new, Collectors.toList()));
        byKey.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            String[] k = e.getKey().split("\\|");
            List<CallSimulator.Trade> ts = e.getValue();
            groups.add(new CallCalibration.Group(market, tf, k[0], k[1], recentFrom, CallSimulator.Stats.of(ts),
                CallSimulator.Stats.of(ts.stream().filter(t -> t.time() < recentFrom).toList()),
                CallSimulator.Stats.of(ts.stream().filter(t -> t.time() >= recentFrom).toList()),
                CallSimulator.Stats.of(ts.stream().filter(t -> t.time() >= latelyFrom).toList())));
        });
        CallSimulator.Stats older = CallSimulator.Stats.of(trades.stream().filter(t -> t.time() < recentFrom).toList());
        CallSimulator.Stats recent = CallSimulator.Stats.of(trades.stream().filter(t -> t.time() >= recentFrom).toList());
        exits.add(new CallCalibration.ExitComparison(market, tf, older, recent, exitVerdict(older, recent)));
    }

    /**
     * Which way of selling did better: only "better" when it did in both the older years and the
     * held-out recent year, by at least 0.05R a trade, and with 30 trades or more in each.
     */
    static String exitVerdict(CallSimulator.Stats older, CallSimulator.Stats recent) {
        if (older.trades() < 30 || recent.trades() < 30) return "Too few calls to compare yet.";
        double dOld = older.avgRHalfAndTrail() - older.avgRAllAtTarget();
        double dNew = recent.avgRHalfAndTrail() - recent.avgRAllAtTarget();
        if (dOld >= 0.05 && dNew >= 0.05) {
            return String.format(Locale.ROOT, "Half at 1R and trailing did better in both periods (%+.2fR and %+.2fR a trade).", dOld, dNew);
        }
        if (dOld <= -0.05 && dNew <= -0.05) {
            return String.format(Locale.ROOT, "Selling all at Target 1 did better in both periods (%+.2fR and %+.2fR a trade).", -dOld, -dNew);
        }
        return "Neither way of selling did clearly better in both periods: keep selling all at Target 1.";
    }
}
