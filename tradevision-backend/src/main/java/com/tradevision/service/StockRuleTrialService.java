package com.tradevision.service;

import com.tradevision.config.ShutdownState;
import com.tradevision.model.StockRuleTrial;
import com.tradevision.model.StockRuleTrial.Closed;
import com.tradevision.model.StockRuleTrial.Holding;
import com.tradevision.model.StockRuleTrial.Point;
import com.tradevision.model.StockRuleTrial.Portfolio;
import com.tradevision.repository.StockRuleTrialRepository;
import com.tradevision.service.NseDailyPrices.Day;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.ToDoubleFunction;

/**
 * Tries two monthly stock rules on new prices next to a NIFTY 50 fund and the average stock. See
 * {@link StockRuleBook} for how it trades and {@link StockRuleRanking} for how it picks.
 *
 * <p>Paper only, by construction: it reads NSE's public end-of-day file and writes its own
 * document. It has no account, key or order service, and no bot reads its picks.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockRuleTrialService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /** Six months of trading days: under this, results are mostly luck. */
    static final int ENOUGH_DAYS = 125;
    private static final int LATEST_SHOWN = 30;

    private final StockRuleTrialRepository repository;
    private final NseDailyPrices prices;
    private final ShutdownState shutdownState;

    /** Replaced in tests. */
    Clock clock = Clock.system(IST);
    long pauseMs = 250;
    private volatile String problem;

    public record Result(String key, double value, double pct, double worstFallPct, Integer held, Integer sold, Integer wonPct) {}
    public record Held(String symbol, String boughtOn, double shares, double entry, double price, double resultPct, boolean leaving) {}
    public record Rule(String key, List<Held> holdings, List<String> buying, List<Closed> latest) {}
    public record View(String startedOn, String updatedOn, int days, int enoughDays, int nextPickIn, double startMoney, String problem,
                       List<Result> results, List<Rule> rules) {}

    /** NSE publishes the day's file in the evening; the morning run is for a file that came late. */
    @Scheduled(cron = "0 40 18-23 * * MON-FRI", zone = "Asia/Kolkata", scheduler = "maintenanceScheduler")
    @Scheduled(cron = "0 40 7 * * TUE-SAT", zone = "Asia/Kolkata", scheduler = "maintenanceScheduler")
    public synchronized void run() {
        try {
            StockRuleTrial trial = repository.findById(StockRuleTrial.ID).orElse(null);
            if (trial == null) start(); else catchUp(trial);
            problem = null;
        } catch (RuntimeException e) {
            problem = "NSE's price file could not be read. The trial carries on from the same day at the next try.";
            log.warn("[StockRuleTrial] stopped, will try again: {}", e.getMessage());
        }
    }

    /** The first picks need a close whose next open is still to come, or they would be made with hindsight. */
    private void start() {
        LocalDate today = LocalDate.now(clock);
        Day newest = null;
        for (int back = 0; back < 7 && newest == null; back++) newest = day(today.minusDays(back)).orElse(null);
        if (newest == null) throw new IllegalStateException("no price file in the last week");
        boolean marketOpenedSince = newest.date().isBefore(today) && !weekend(today) && !LocalTime.now(clock).isBefore(LocalTime.of(9, 0));
        if (marketOpenedSince) return;
        repository.save(StockRuleBook.start(newest, rank(newest)));
        log.info("[StockRuleTrial] started on {}", newest.date());
    }

    private void catchUp(StockRuleTrial trial) {
        LocalDate today = LocalDate.now(clock);
        for (LocalDate d = LocalDate.parse(trial.getLastDay()).plusDays(1); !d.isAfter(today); d = d.plusDays(1)) {
            if (shutdownState.isShuttingDown()) return;
            // No file: a holiday when a later day has one, else not published yet and asked for again.
            Day day = day(d).orElse(null);
            if (day == null) continue;
            StockRuleBook.play(trial, day, () -> rank(day));
            repository.save(trial);
        }
    }

    private StockRuleRanking.Ranking rank(Day newest) {
        StockRuleRanking.History days = new StockRuleRanking.History();
        days.addOlder(newest);
        for (LocalDate d = newest.date().minusDays(1); days.size() < StockRuleRanking.DAYS; d = d.minusDays(1)) {
            if (d.isBefore(newest.date().minusDays(500))) throw new IllegalStateException("not enough past price files");
            if (shutdownState.isShuttingDown()) throw new IllegalStateException("shutting down");
            day(d).ifPresent(days::addOlder);
        }
        return StockRuleRanking.rank(days.oldestFirst());
    }

    private Optional<Day> day(LocalDate d) {
        if (weekend(d)) return Optional.empty();
        try {
            Thread.sleep(pauseMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
        return prices.day(d);
    }

    private static boolean weekend(LocalDate d) {
        return d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY;
    }

    /** The trial so far. */
    public View view() {
        StockRuleTrial t = repository.findById(StockRuleTrial.ID).orElse(null);
        if (t == null) return new View(null, null, 0, ENOUGH_DAYS, 0, StockRuleBook.START_MONEY, problem, List.of(), List.of());
        List<Result> results = new ArrayList<>();
        for (Portfolio p : t.getPortfolios()) {
            int sold = p.getClosed().size();
            long won = p.getClosed().stream().filter(c -> c.getProfit() > 0).count();
            results.add(result(p.getRule(), t.getHistory(), StockRuleBook.WINNERS.equals(p.getRule()) ? Point::getWinners : Point::getModel,
                p.getHoldings().size(), sold, sold == 0 ? null : (int) Math.round(100.0 * won / sold)));
        }
        results.add(result("FUND", t.getHistory(), Point::getFund, null, null, null));
        results.add(result("AVERAGE", t.getHistory(), Point::getAverage, null, null, null));
        List<Rule> rules = t.getPortfolios().stream().map(p -> new Rule(p.getRule(),
            p.getHoldings().stream().map(StockRuleTrialService::held).sorted(Comparator.comparingDouble(Held::resultPct).reversed()).toList(),
            p.getToBuy().stream().map(StockRuleTrial.Pick::getSymbol).toList(),
            p.getClosed().reversed().stream().limit(LATEST_SHOWN).toList())).toList();
        return new View(t.getStartedOn(), t.getLastDay(), t.getHistory().size() - 1, ENOUGH_DAYS,
            StockRuleBook.PICK_EVERY - t.getDaysSincePick(), StockRuleBook.START_MONEY, problem, results, rules);
    }

    /** What selling now would leave, charges included. */
    private static Held held(Holding h) {
        double value = h.getShares() * h.getLastPrice();
        return new Held(h.getSymbol(), h.getBoughtOn(), h.getShares(), h.getEntry(), h.getLastPrice(),
            ((value - StockBotCharges.sell(value)) / h.getPaid() - 1) * 100, h.isLeaving());
    }

    private static Result result(String key, List<Point> history, ToDoubleFunction<Point> of, Integer held, Integer sold, Integer wonPct) {
        double top = 0, worst = 0, now = StockRuleBook.START_MONEY;
        for (Point p : history) {
            now = of.applyAsDouble(p);
            top = Math.max(top, now);
            worst = Math.min(worst, now / top - 1);
        }
        return new Result(key, now, (now / StockRuleBook.START_MONEY - 1) * 100, worst * 100, held, sold, wonPct);
    }
}
