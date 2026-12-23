package com.tradevision.service;

import com.tradevision.config.ShutdownState;
import com.tradevision.model.LearningTrial;
import com.tradevision.model.LearningTrial.Account;
import com.tradevision.model.LearningTrial.Holding;
import com.tradevision.model.StockCallDay;
import com.tradevision.model.StockCallDay.Call;
import com.tradevision.model.StoredPriceDay;
import com.tradevision.repository.LearningTrialRepository;
import com.tradevision.repository.StockCallDayRepository;
import com.tradevision.repository.StoredPriceDayRepository;
import com.tradevision.service.CallLearner.Example;
import com.tradevision.service.CallLearner.Shipped;
import com.tradevision.service.NseDailyPrices.Bar;
import com.tradevision.service.NseDailyPrices.Day;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Limit;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class LearningTrialTest {

    private static final LocalDate D0 = LocalDate.of(2026, 12, 21);

    private static Bar bar(String symbol, double open, double high, double low, double close) {
        return new Bar(symbol, "INE" + symbol, true, (float) open, (float) high, (float) low, (float) close, 1e8);
    }

    private static Day day(int n, Bar... bars) { return Day.of(D0.plusDays(n), List.of(bars)); }

    private static Call call(String symbol, double risk) {
        return new Call(symbol, "INE" + symbol, 75, risk, 100, new byte[StockCallFinder.FACTS], null, false);
    }

    private static LearningTrial trial(Call... liked) {
        LearningTrial t = new LearningTrial();
        t.setToday(LearningBook.account());
        t.setModel(LearningBook.account());
        LearningBook.order(t.getModel(), List.of(liked));
        return t;
    }

    // ── Trading ─────────────────────────────────────────────────────────────

    @Test
    void buysAtTheNextOpenInEqualSlotsWithTheCallsStopAndTarget() {
        LearningTrial t = trial(call("A", 0.05));
        LearningBook.play(t, day(1, bar("A", 100, 102, 99, 101)));
        Holding h = t.getModel().getHoldings().get(0);
        assertThat(h.getEntry()).isCloseTo(100.1, within(0.001));
        assertThat(h.getStop()).isCloseTo(h.getEntry() * 0.95, within(0.001));
        assertThat(h.getTarget()).isCloseTo(h.getEntry() * 1.075, within(0.001));
        assertThat(h.getPaid()).isBetween(16_400.0, 16_667.0);
        assertThat(h.getPaid() + t.getModel().getCash()).isCloseTo(LearningBook.START_MONEY, within(0.01));
        assertThat(t.getToday().getHoldings()).isEmpty();
        assertThat(t.getModel().getToBuy()).isEmpty();
    }

    @Test
    void sellsAtTheTargetTheStopOrAWorseOpen() {
        LearningTrial t = trial(call("UP", 0.05), call("DOWN", 0.05), call("GAP", 0.05), call("BOTH", 0.05));
        Bar[] flat = {bar("UP", 100, 101, 99, 100), bar("DOWN", 100, 101, 99, 100), bar("GAP", 100, 101, 99, 100), bar("BOTH", 100, 101, 99, 100)};
        LearningBook.play(t, day(1, flat));
        LearningBook.play(t, day(2, bar("UP", 101, 110, 100, 109), bar("DOWN", 99, 100, 94, 96), bar("GAP", 88, 90, 86, 89), bar("BOTH", 100, 110, 90, 100)));
        assertThat(t.getModel().getHoldings()).isEmpty();
        assertThat(t.getModel().getClosed()).extracting(LearningTrial.Closed::getReason).containsExactly("TARGET", "STOP", "STOP", "STOP");
        assertThat(t.getModel().getClosed()).extracting(c -> Math.round(c.getExit())).containsExactly(107L, 95L, 88L, 95L);
        assertThat(t.getModel().getClosed().get(0).getProfit()).isPositive();
        assertThat(LearningBook.worth(t.getModel())).isEqualTo(t.getModel().getCash());
    }

    @Test
    void aStockStuckAtItsLowerLimitCanBeBoughtButNotSold() {
        LearningTrial t = trial(call("LOW", 0.05), call("UP", 0.05));
        LearningBook.play(t, day(1, bar("LOW", 90, 90, 90, 90), bar("UP", 110, 110, 110, 110)));
        assertThat(t.getModel().getHoldings()).singleElement().satisfies(h -> assertThat(h.getSymbol()).isEqualTo("LOW"));
        LearningBook.play(t, day(2, bar("LOW", 81, 81, 81, 81)));   // under the stop, but nobody buys
        assertThat(t.getModel().getHoldings()).singleElement().satisfies(h -> assertThat(h.getLastPrice()).isEqualTo(81));
        LearningBook.play(t, day(3, bar("LOW", 75, 78, 74, 77)));
        assertThat(t.getModel().getHoldings()).isEmpty();
        assertThat(t.getModel().getClosed()).singleElement().satisfies(c -> assertThat(c.getExit()).isCloseTo(74.925, within(0.001)));
    }

    @Test
    void closesAfterSixtyDaysAndFollowsASplitWithoutAProfitOrLoss() {
        LearningTrial t = trial(call("A", 0.1));
        LearningBook.play(t, day(1, bar("A", 1000, 1001, 999, 1000)));
        double before = LearningBook.worth(t.getModel());
        LearningBook.play(t, day(2, bar("A", 500, 501, 499, 500)));
        assertThat(LearningBook.worth(t.getModel())).isCloseTo(before, within(0.01));
        assertThat(t.getModel().getHoldings().get(0).getStop()).isCloseTo(450.45, within(0.01));
        for (int d = 3; d <= 59; d++) LearningBook.play(t, day(d, bar("A", 500, 501, 499, 500)));
        assertThat(t.getModel().getHoldings()).hasSize(1);
        LearningBook.play(t, day(60, bar("A", 500, 501, 499, 500)));
        assertThat(t.getModel().getClosed()).singleElement().satisfies(c -> assertThat(c.getReason()).isEqualTo("TIME"));
    }

    @Test
    void neverHoldsMoreThanFifteenNorTheSameStockTwice() {
        Call[] many = IntStream.range(0, 30).mapToObj(i -> call("S" + i, 0.05)).toArray(Call[]::new);
        LearningTrial t = trial(many);
        assertThat(t.getModel().getToBuy()).hasSize(15);
        LearningBook.play(t, day(1, IntStream.range(0, 30).mapToObj(i -> bar("S" + i, 100, 101, 99, 100)).toArray(Bar[]::new)));
        assertThat(t.getModel().getHoldings()).hasSize(15);
        assertThat(t.getModel().getCash()).isNotNegative();
        t.getModel().getHoldings().remove(14);
        LearningBook.order(t.getModel(), List.of(many));
        assertThat(t.getModel().getToBuy()).extracting(LearningTrial.Order::getSymbol).containsExactly("S14");
    }

    @Test
    void aCallsResultIsItsPercentAfterChargesOrStillOpenOrNeverBuyable() {
        Call c = call("A", 0.05);
        assertThat(LearningBook.result(c, List.of())).isNull();
        assertThat(LearningBook.result(c, List.of(day(1, bar("A", 100, 101, 99, 100))))).isNull();
        assertThat(LearningBook.result(c, List.of(day(1, bar("B", 100, 101, 99, 100))))).isNaN();
        assertThat(LearningBook.result(c, List.of(day(1, bar("A", 100, 108, 99, 107))))).isBetween(6.3, 7.0);
        assertThat(LearningBook.result(c, List.of(day(1, bar("A", 100, 101, 94, 95))))).isBetween(-6.2, -5.5);
    }

    // ── Learning ────────────────────────────────────────────────────────────

    /** Calls whose result depends on one fact: above the middle they win. */
    private static List<Example> examples(int n, int column, long seed) {
        Random r = new Random(seed);
        return IntStream.range(0, n).mapToObj(i -> {
            byte[] f = new byte[StockCallFinder.FACTS];
            for (int k = 0; k < f.length; k++) f[k] = (byte) r.nextInt(BoostedTrees.BINS);
            return new Example(f, (f[column] > 15 ? 3 : -3) + r.nextGaussian() * 8);
        }).toList();
    }

    private static Call finished(Example e) { return new Call("X", "INEX", 60, 0.05, 100, e.facts(), e.pct(), false); }

    @Test
    void learnsAPatternAndFindsNoneInNoise() {
        LearningTrial.Version v = CallLearner.train(examples(20_000, 7, 1), List.of(), "2026-12-21");
        List<Call> unseen = examples(5_000, 7, 2).stream().map(LearningTrialTest::finished).toList();
        assertThat(CallLearner.quality(CallLearner.model(v), unseen)).isBetween(2.3, 4.0);
        assertThat(v.getExamples()).isEqualTo(20_000);

        Random r = new Random(3);
        List<Example> noise = examples(20_000, 7, 4).stream().map(e -> new Example(e.facts(), r.nextGaussian() * 8)).toList();
        assertThat(CallLearner.quality(CallLearner.model(CallLearner.train(noise, List.of(), "2026-12-21")), unseen)).isBetween(-1.5, 1.5);
    }

    @Test
    void likesOnlyTheBestTenthOfCalls() {
        BoostedTrees.Model m = CallLearner.model(CallLearner.train(examples(20_000, 7, 1), List.of(), "2026-12-21"));
        List<Call> calls = examples(2_000, 7, 5).stream().map(LearningTrialTest::finished).toList();
        double bar = CallLearner.bar(m, List.of(new StockCallDay("2026-12-21", calls)));
        List<Call> liked = CallLearner.liked(m, bar, calls);
        assertThat(liked.size()).isBetween(190, 220);
        assertThat(liked).allSatisfy(c -> assertThat(c.getFacts()[7]).isGreaterThan((byte) 15));
        assertThat(m.score(liked.get(0).getFacts())).isGreaterThanOrEqualTo(m.score(liked.get(liked.size() - 1).getFacts()));
    }

    @Test
    void theShippedPastCallsAreCompleteAndSurviveBeingWrittenAgain() throws IOException {
        Shipped s = CallLearner.shipped();
        assertThat(s.edges()).hasNumberOfRows(StockCallFinder.FACTS);
        assertThat(s.past()).hasSizeGreaterThan(50_000).allSatisfy(e -> assertThat(e.pct()).isFinite());
        assertThat(s.recent()).hasSize(130);
        assertThat(s.through()).isAfterOrEqualTo(LocalDate.of(2026, 12, 21));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CallLearner.write(s, out);
        Shipped back = CallLearner.read(new ByteArrayInputStream(out.toByteArray()));
        assertThat(back.recent()).isEqualTo(s.recent());
        assertThat(back.past()).hasSameSizeAs(s.past());
    }

    @Test
    void factsFallIntoTheBinTheirEdgesSay() {
        double[][] edges = new double[StockCallFinder.FACTS][];
        Arrays.fill(edges, new double[]{1, 2, 3});
        double[] facts = new double[StockCallFinder.FACTS];
        facts[1] = 1; facts[2] = 2.5; facts[3] = 9; facts[4] = Double.NaN;
        assertThat(Arrays.copyOf(StockCallFinder.bins(facts, edges), 5)).containsExactly(0, 1, 2, 3, 3);
    }

    /** The shipped edges were cut from facts saved as floats; 0.7 as a float is a little under 0.7, 0.1 a little over. */
    @Test
    void aFactExactlyOnAnEdgeFallsWhereItDidInTheShippedExamples() {
        double[][] edges = new double[StockCallFinder.FACTS][];
        Arrays.fill(edges, new double[]{0.1f, 0.7f});
        double[] facts = new double[StockCallFinder.FACTS];
        facts[0] = 0.1; facts[1] = 0.7; facts[2] = 0.1f; facts[3] = 0.7f;
        assertThat(Arrays.copyOf(StockCallFinder.bins(facts, edges), 4)).containsExactly(1, 2, 1, 2);
    }

    // ── Prices kept in the database ─────────────────────────────────────────

    @Test
    void storedPricesComeBackTheSame() {
        Day d = day(0, bar("A", 1.5, 2.5, 1.25, 2), bar("M&M", 10, 11, 9, 10), new Bar("HELD", "INE8", false, 1, 1, 1, 1, 5e9), new Bar("TINY", "INE9", true, 1, 1, 1, 1, 150_000));
        Day back = NsePriceStore.unpack(D0, NsePriceStore.pack(d));
        assertThat(back.bySymbol()).containsOnlyKeys("A", "M&M", "HELD");
        assertThat(back.find("HELD", "").company()).isFalse();
        assertThat(back.find("M&M", "")).isEqualTo(d.find("M&M", ""));
    }

    /** Less than the examples were made from would show the model different facts each evening. */
    @Test
    void storesEveryStockNotOnlyTheMostTraded() {
        Bar[] many = IntStream.range(0, 2_500).mapToObj(i -> new Bar("C" + i, "INE" + i, true, 1, 1, 1, 1, 200_001 + i)).toArray(Bar[]::new);
        assertThat(NsePriceStore.unpack(D0, NsePriceStore.pack(day(0, many))).bySymbol()).hasSize(2_500);
    }

    // ── The daily job ───────────────────────────────────────────────────────

    private final TreeMap<String, StoredPriceDay> storedPrices = new TreeMap<>();
    private final TreeMap<String, StockCallDay> storedCalls = new TreeMap<>();
    private final LearningTrial[] saved = new LearningTrial[1];
    private final NseDailyPrices prices = mock(NseDailyPrices.class);
    private LocalDate lastFile;

    /** 30 stocks that climb and dip in turn, so the engine makes some buy calls. */
    private Optional<Day> file(LocalDate d) {
        if (d.isAfter(lastFile)) return Optional.empty();
        double t = d.toEpochDay();
        List<Bar> bars = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            double p = 100 + i + 10 * Math.sin(t / 25 + i) + (t % 1000) * 0.02, q = 100 + i + 10 * Math.sin((t - 1) / 25 + i) + (t % 1000) * 0.02;
            bars.add(bar("S" + i, q, Math.max(p, q) + 0.6, Math.min(p, q) - 0.6, p));
        }
        return Optional.of(Day.of(d, bars));
    }

    private LearningTrialService service(LocalDateTime now) {
        StoredPriceDayRepository priceDays = mock(StoredPriceDayRepository.class);
        doAnswer(i -> storedPrices.containsKey(i.<String>getArgument(0))).when(priceDays).existsById(any());
        doAnswer(i -> { StoredPriceDay p = i.getArgument(0); storedPrices.put(p.getDay(), p); return p; }).when(priceDays).save(any());
        doAnswer(i -> storedPrices.headMap(i.getArgument(0), true).descendingMap().values().stream().limit(i.<Limit>getArgument(1).max()).toList())
            .when(priceDays).findByDayLessThanEqualOrderByDayDesc(any(), any());
        StockCallDayRepository callDays = mock(StockCallDayRepository.class);
        doAnswer(i -> storedCalls.containsKey(i.<String>getArgument(0))).when(callDays).existsById(any());
        doAnswer(i -> { StockCallDay c = i.getArgument(0); storedCalls.put(c.getDay(), c); return c; }).when(callDays).save(any());
        doAnswer(i -> {
            Limit limit = i.getArgument(0);
            return storedCalls.descendingMap().values().stream().limit(limit.isLimited() ? limit.max() : Long.MAX_VALUE).toList();
        }).when(callDays).findAllByOrderByDayDesc(any());
        LearningTrialRepository trials = mock(LearningTrialRepository.class);
        doAnswer(i -> Optional.ofNullable(saved[0])).when(trials).findById(any());
        doAnswer(i -> saved[0] = i.getArgument(0)).when(trials).save(any());
        LearningTrialService s = new LearningTrialService(trials, callDays, new NsePriceStore(priceDays), prices, new ServerSignalEngine(), mock(ShutdownState.class));
        ZoneId ist = ZoneId.of("Asia/Kolkata");
        s.clock = Clock.fixed(now.atZone(ist).toInstant(), ist);
        s.pauseMs = 0;
        double[][] edges = new double[StockCallFinder.FACTS][];
        Arrays.fill(edges, new double[]{-0.05, 0, 0.05, 1, 50, 60, 70});
        // The shipped calls end two trading days before the first run.
        StockCallDay recent = new StockCallDay("2026-12-17", new ArrayList<>());
        s.shipped = () -> new Shipped(edges, examples(3_000, 7, 1).stream()
            .map(e -> { byte[] f = e.facts(); for (int k = 0; k < f.length; k++) f[k] %= 8; return e; }).toList(), List.of(recent));
        return s;
    }

    private void files(LocalDate last) {
        lastFile = last;
        doAnswer(i -> file(i.getArgument(0))).when(prices).day(any());
    }

    @Test
    void startsWithPastPricesAndCallsThenPlaysEachNewDayOnce() {
        files(D0);
        service(D0.atTime(18, 55)).run();
        assertThat(saved[0].getStartedOn()).isEqualTo("2026-12-21");
        assertThat(storedPrices).hasSize(StockCallFinder.DAYS + 2);
        assertThat(storedCalls).containsOnlyKeys("2026-12-17", "2026-12-18", "2026-12-21");
        assertThat(saved[0].getHistory()).hasSize(1);
        assertThat(saved[0].getInUse().getExamples()).isGreaterThanOrEqualTo(3_000);

        files(D0.plusDays(2));
        LearningTrialService s = service(D0.plusDays(2).atTime(18, 55));
        s.run();
        s.run();
        LearningTrialService.View v = s.view();
        assertThat(saved[0].getHistory()).extracting(LearningTrial.Point::getDay).containsExactly("2026-12-21", "2026-12-22", "2026-12-23");
        assertThat(v.days()).isEqualTo(2);
        assertThat(v.problem()).isNull();
        assertThat(v.results()).extracting(LearningTrialService.Result::key).containsExactly("MODEL", "TODAY", "FUND");
        assertThat(v.learning().nextStepIn()).isEqualTo(LearningTrialService.FIRST_LESSON_AFTER - 2);
        assertThat(storedCalls).hasSize(5);
    }

    @Test
    void trainsANewVersionButKeepsTheOldOneUntilThereIsEnoughToJudgeBy() {
        files(D0);
        service(D0.atTime(18, 55)).run();
        String first = saved[0].getInUse().getTrainedOn();
        LocalDate later = D0.plusDays(100);
        files(later);
        service(later.atTime(18, 55)).run();
        assertThat(saved[0].getHistory()).hasSizeGreaterThan(65);
        assertThat(saved[0].getInUse().getTrainedOn()).isEqualTo(first);
        assertThat(saved[0].getChallenger()).isNotNull();
        assertThat(saved[0].getChecks()).isEmpty();
        assertThat(storedCalls.values().stream().flatMap(d -> d.getCalls().stream()).filter(c -> c.getResultPct() != null)).isNotEmpty();
        for (Account a : List.of(saved[0].getModel(), saved[0].getToday())) {
            assertThat(a.getHoldings().size()).isLessThanOrEqualTo(LearningBook.SLOTS);
            assertThat(a.getCash()).isNotNegative();
        }
    }

    @Test
    void neverStartsOnCallsWhoseBuyingTimeHasPassedAndSkipsNoDayAfterAFailedRead() {
        files(D0);
        service(D0.plusDays(1).atTime(12, 0)).run();
        assertThat(saved[0]).isNull();
        service(D0.plusDays(1).atTime(7, 55)).run();
        assertThat(saved[0]).isNotNull();

        doThrow(new IllegalStateException("403")).when(prices).day(any());
        LearningTrialService s = service(D0.plusDays(2).atTime(18, 55));
        s.run();
        assertThat(saved[0].getLastDay()).isEqualTo("2026-12-21");
        assertThat(s.view().problem()).contains("could not be read");
    }
}
