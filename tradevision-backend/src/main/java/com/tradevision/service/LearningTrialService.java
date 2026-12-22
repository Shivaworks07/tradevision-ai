package com.tradevision.service;

import com.tradevision.config.ShutdownState;
import com.tradevision.model.LearningTrial;
import com.tradevision.model.LearningTrial.Account;
import com.tradevision.model.LearningTrial.Check;
import com.tradevision.model.LearningTrial.Closed;
import com.tradevision.model.LearningTrial.Holding;
import com.tradevision.model.LearningTrial.Order;
import com.tradevision.model.LearningTrial.Point;
import com.tradevision.model.StockCallDay;
import com.tradevision.model.StockCallDay.Call;
import com.tradevision.repository.LearningTrialRepository;
import com.tradevision.repository.StockCallDayRepository;
import com.tradevision.service.NseDailyPrices.Day;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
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
 * Tries a model that learns from the app's own swing calls: each evening it scores the day's buy
 * calls and buys only the ones it likes, on paper, next to an account that buys the way the stock
 * bot does today. See {@link StockCallFinder}, {@link CallLearner} and {@link LearningBook}.
 *
 * <p><b>Learning.</b> Every call's result is kept. A new version is trained on all finished calls,
 * waits {@link #JUDGE_AFTER} trading days while the old one stays in use, and takes over only if
 * its favourite calls from that time did at least as well as the old one's.
 *
 * <p>Paper only, by construction: it reads NSE's public end-of-day file and writes its own
 * collections. It has no account, key or order service, and no bot reads its picks.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LearningTrialService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /** Six months of trading days: under this, results are mostly luck. */
    static final int ENOUGH_DAYS = 125;
    /** Trading days before the first new version is trained, and before each one is judged. */
    static final int FIRST_LESSON_AFTER = 63, JUDGE_AFTER = 125;
    /** Fewer finished calls than this can't tell two versions apart. */
    static final int FEWEST_JUDGED = 500;
    /** Days of calls the bar is set from. */
    private static final int BAR_DAYS = 125;
    /** The confidence today's account asks for. */
    static final double TODAY_CONFIDENCE = 70;
    private static final int LATEST_SHOWN = 30;

    private final LearningTrialRepository repository;
    private final StockCallDayRepository callDays;
    private final NsePriceStore store;
    private final NseDailyPrices prices;
    private final ServerSignalEngine engine;
    private final ShutdownState shutdownState;

    /** Replaced in tests. */
    Clock clock = Clock.system(IST);
    long pauseMs = 250;
    java.util.function.Supplier<CallLearner.Shipped> shipped = CallLearner::shipped;
    private volatile String problem;

    public record Result(String key, double value, double pct, double worstFallPct, Integer held, Integer sold, Integer wonPct) {}
    public record Held(String symbol, String boughtOn, double shares, double entry, double stop, double target, double price, double resultPct) {}
    public record Side(String key, List<Held> holdings, List<String> buying, List<Closed> latest) {}
    public record Learning(String trainedOn, int examples, String challengerTrainedOn, int nextStepIn, int lastCalls, int lastLiked, List<Check> checks) {}
    public record View(String startedOn, String updatedOn, int days, int enoughDays, double startMoney, double todayConfidence, String problem,
                       List<Result> results, List<Side> sides, Learning learning) {}

    /** After NSE's file is out; a quarter hour after the monthly rules' run, so the two don't load prices together. */
    @Scheduled(cron = "0 55 18-23 * * MON-FRI", zone = "Asia/Kolkata", scheduler = "maintenanceScheduler")
    @Scheduled(cron = "0 55 7 * * TUE-SAT", zone = "Asia/Kolkata", scheduler = "maintenanceScheduler")
    public synchronized void run() {
        try {
            LearningTrial trial = repository.findById(LearningTrial.ID).orElse(null);
            if (trial == null) start(); else catchUp(trial);
            problem = null;
        } catch (RuntimeException e) {
            problem = "Today's prices could not be read. The trial carries on from the same day at the next try.";
            log.warn("[LearningTrial] stopped, will try again: {}", e.getMessage());
        }
    }

    /** The first buys need a close whose next open is still to come, or they would be made with hindsight. */
    private void start() {
        LocalDate today = LocalDate.now(clock);
        Day newest = null;
        for (int back = 0; back < 7 && newest == null; back++) newest = day(today.minusDays(back)).orElse(null);
        if (newest == null) throw new IllegalStateException("no price file in the last week");
        if (newest.date().isBefore(today) && !weekend(today) && !LocalTime.now(clock).isBefore(LocalTime.of(9, 0))) return;

        CallLearner.Shipped s = shipped.get();
        List<LocalDate> since = loadPast(newest, s.through());
        for (StockCallDay d : s.recent()) if (!callDays.existsById(d.getDay())) callDays.save(d);
        for (LocalDate d : since) if (!callDays.existsById(d.toString())) callDays.save(findCalls(d, s.edges()));

        LearningTrial t = new LearningTrial();
        t.setStartedOn(newest.date().toString());
        t.setLastDay(t.getStartedOn());
        t.setToday(LearningBook.account());
        t.setModel(LearningBook.account());
        t.getHistory().add(new Point(t.getStartedOn(), LearningBook.START_MONEY, LearningBook.START_MONEY, LearningBook.START_MONEY));
        settle(newest.date());
        t.setInUse(CallLearner.train(s.past(), allCalls(), t.getStartedOn()));
        choose(t);
        repository.save(t);
        log.info("[LearningTrial] started on {} after {} past calls", t.getStartedOn(), t.getInUse().getExamples());
    }

    /** Stores every trading day the finder needs; returns the ones after {@code through}, oldest first. */
    private List<LocalDate> loadPast(Day newest, LocalDate through) {
        List<LocalDate> since = new ArrayList<>();
        int before = 0;
        for (LocalDate d = newest.date(); before < StockCallFinder.DAYS; d = d.minusDays(1)) {
            if (d.isBefore(newest.date().minusDays(900))) throw new IllegalStateException("not enough past price files");
            if (shutdownState.isShuttingDown()) throw new IllegalStateException("shutting down");
            if (!store.has(d)) {
                Optional<Day> day = d.equals(newest.date()) ? Optional.of(newest) : day(d);
                if (day.isEmpty()) continue;
                store.save(day.get());
            }
            if (d.isAfter(through)) since.add(d); else before++;
        }
        return since.reversed();
    }

    private void catchUp(LearningTrial t) {
        LocalDate today = LocalDate.now(clock);
        double[][] edges = null;
        for (LocalDate d = LocalDate.parse(t.getLastDay()).plusDays(1); !d.isAfter(today); d = d.plusDays(1)) {
            if (shutdownState.isShuttingDown()) return;
            // No file: a holiday when a later day has one, else not published yet and asked for again.
            Day day = day(d).orElse(null);
            if (day == null) continue;
            if (edges == null) edges = shipped.get().edges();
            store.save(day);
            callDays.save(findCalls(d, edges));
            LearningBook.play(t, day);
            learn(t);
            choose(t);
            // Last: a crash before this plays the same day again and writes the same prices and calls.
            repository.save(t);
            store.forgetBefore(d.minusDays(700));
        }
    }

    private StockCallDay findCalls(LocalDate d, double[][] edges) {
        List<Call> calls = StockCallFinder.find(store.upTo(d, StockCallFinder.DAYS), engine).stream()
            .map(f -> new Call(f.symbol(), f.isin(), f.confidence(), f.risk(), f.price(), StockCallFinder.bins(f.facts(), edges), null, false)).toList();
        return new StockCallDay(d.toString(), new ArrayList<>(calls));
    }

    /** Trains and judges new versions when their time has come. */
    private void learn(LearningTrial t) {
        t.setDaysSinceCheck(t.getDaysSinceCheck() + 1);
        if (t.getDaysSinceCheck() < (t.getChallenger() == null ? FIRST_LESSON_AFTER : JUDGE_AFTER)) return;
        settle(LocalDate.parse(t.getLastDay()));
        List<StockCallDay> days = allCalls();
        if (t.getChallenger() != null) {
            List<Call> unseen = unseen(days, t.getChallenger().getTrainedOn(), t.getLastDay());
            // Too few to tell: the challenger waits for more.
            if (unseen.size() < FEWEST_JUDGED) return;
            double old = CallLearner.quality(CallLearner.model(t.getInUse()), unseen), fresh = CallLearner.quality(CallLearner.model(t.getChallenger()), unseen);
            t.getChecks().add(new Check(t.getLastDay(), unseen.size(), old, fresh, fresh >= old));
            if (fresh >= old) t.setInUse(t.getChallenger());
        }
        t.setChallenger(CallLearner.train(shipped.get().past(), days, t.getLastDay()));
        t.setDaysSinceCheck(0);
    }

    /**
     * Calls made since {@code from} whose full 60 days are over. Newer ones that already ended are
     * left out: those are mostly quick losses and quick wins, not a fair sample.
     */
    private List<Call> unseen(List<StockCallDay> days, String from, String last) {
        List<LocalDate> traded = store.upTo(LocalDate.parse(last), LearningBook.LONGEST).stream().map(Day::date).toList();
        String complete = traded.get(0).toString();
        return days.stream().filter(d -> d.getDay().compareTo(from) >= 0 && d.getDay().compareTo(complete) < 0)
            .flatMap(d -> d.getCalls().stream()).filter(c -> c.getResultPct() != null).toList();
    }

    /** Works out how calls ended, for those still open whose prices have since come in. */
    private void settle(LocalDate last) {
        List<Day> past = store.upTo(last, StockCallFinder.DAYS);
        for (StockCallDay d : allCalls()) {
            if (d.getCalls().stream().allMatch(c -> c.isUnusable() || c.getResultPct() != null)) continue;
            LocalDate on = LocalDate.parse(d.getDay());
            List<Day> after = past.stream().filter(x -> x.date().isAfter(on)).limit(LearningBook.LONGEST).toList();
            for (Call c : d.getCalls()) {
                if (c.isUnusable() || c.getResultPct() != null) continue;
                Double r = LearningBook.result(c, after);
                if (r != null && r.isNaN()) c.setUnusable(true); else c.setResultPct(r);
            }
            callDays.save(d);
        }
    }

    private List<StockCallDay> allCalls() { return callDays.findAllByOrderByDayDesc(Limit.unlimited()).reversed(); }

    /** Tomorrow's orders for both accounts, from the last day's calls. */
    private void choose(LearningTrial t) {
        List<StockCallDay> recent = callDays.findAllByOrderByDayDesc(Limit.of(BAR_DAYS));
        List<Call> calls = recent.get(0).getCalls();
        BoostedTrees.Model m = CallLearner.model(t.getInUse());
        t.setBar(CallLearner.bar(m, recent));
        List<Call> liked = CallLearner.liked(m, t.getBar(), calls);
        t.setLastCalls(calls.size());
        t.setLastLiked(liked.size());
        LearningBook.order(t.getModel(), liked);
        LearningBook.order(t.getToday(), calls.stream().filter(c -> c.getConfidence() >= TODAY_CONFIDENCE)
            .sorted(Comparator.comparingDouble(Call::getConfidence).reversed()).toList());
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
        LearningTrial t = repository.findById(LearningTrial.ID).orElse(null);
        if (t == null) return new View(null, null, 0, ENOUGH_DAYS, LearningBook.START_MONEY, TODAY_CONFIDENCE, problem, List.of(), List.of(), null);
        Learning learning = new Learning(t.getInUse().getTrainedOn(), t.getInUse().getExamples(),
            t.getChallenger() == null ? null : t.getChallenger().getTrainedOn(),
            Math.max(1, (t.getChallenger() == null ? FIRST_LESSON_AFTER : JUDGE_AFTER) - t.getDaysSinceCheck()),
            t.getLastCalls(), t.getLastLiked(), t.getChecks().reversed());
        return new View(t.getStartedOn(), t.getLastDay(), t.getHistory().size() - 1, ENOUGH_DAYS, LearningBook.START_MONEY, TODAY_CONFIDENCE, problem,
            List.of(result("MODEL", t.getHistory(), Point::getModel, t.getModel()), result("TODAY", t.getHistory(), Point::getToday, t.getToday()),
                result("FUND", t.getHistory(), Point::getFund, null)),
            List.of(side("MODEL", t.getModel()), side("TODAY", t.getToday())), learning);
    }

    private static Side side(String key, Account a) {
        return new Side(key, a.getHoldings().stream().map(LearningTrialService::held).sorted(Comparator.comparingDouble(Held::resultPct).reversed()).toList(),
            a.getToBuy().stream().map(Order::getSymbol).toList(), a.getClosed().reversed().stream().limit(LATEST_SHOWN).toList());
    }

    /** What selling now would leave, charges included. */
    private static Held held(Holding h) {
        double value = h.getShares() * h.getLastPrice();
        return new Held(h.getSymbol(), h.getBoughtOn(), h.getShares(), h.getEntry(), h.getStop(), h.getTarget(), h.getLastPrice(),
            ((value - StockBotCharges.sell(value)) / h.getPaid() - 1) * 100);
    }

    private static Result result(String key, List<Point> history, ToDoubleFunction<Point> of, Account a) {
        double top = 0, worst = 0, now = LearningBook.START_MONEY;
        for (Point p : history) {
            now = of.applyAsDouble(p);
            top = Math.max(top, now);
            worst = Math.min(worst, now / top - 1);
        }
        int sold = a == null ? 0 : a.getClosed().size();
        long won = a == null ? 0 : a.getClosed().stream().filter(c -> c.getProfit() > 0).count();
        return new Result(key, now, (now / LearningBook.START_MONEY - 1) * 100, worst * 100, a == null ? null : a.getHoldings().size(),
            a == null ? null : sold, sold == 0 ? null : (int) Math.round(100.0 * won / sold));
    }
}
