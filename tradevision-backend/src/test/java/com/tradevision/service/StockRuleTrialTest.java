package com.tradevision.service;

import com.tradevision.config.ShutdownState;
import com.tradevision.model.StockRuleTrial;
import com.tradevision.model.StockRuleTrial.Holding;
import com.tradevision.model.StockRuleTrial.Portfolio;
import com.tradevision.repository.StockRuleTrialRepository;
import com.tradevision.service.NseDailyPrices.Bar;
import com.tradevision.service.NseDailyPrices.Day;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StockRuleTrialTest {

    private static final LocalDate D0 = LocalDate.of(2026, 12, 22);

    private static Bar bar(String symbol, double open, double close) {
        return new Bar(symbol, "INE" + symbol, true, (float) open, (float) Math.max(open, close) + 1, (float) Math.min(open, close) - 1, (float) close, 1e8);
    }

    private static Day day(int n, Bar... bars) { return Day.of(D0.plusDays(n), List.of(bars)); }

    private static StockRuleRanking.Ranking ranking(Bar... best) { return new StockRuleRanking.Ranking(List.of(best), List.of(best), List.of(best)); }

    private static Portfolio winners(StockRuleTrial t) { return t.getPortfolios().get(0); }

    // ── Trading ─────────────────────────────────────────────────────────────

    @Test
    void buysAtTheNextOpenWithChargesAndNeverSpendsMoreThanItHas() {
        StockRuleTrial t = StockRuleBook.start(day(0, bar("A", 100, 100)), ranking(bar("A", 100, 100), bar("B", 200, 200)));
        StockRuleBook.play(t, day(1, bar("A", 110, 120), bar("B", 200, 190), bar(StockRuleBook.FUND, 250, 260)), () -> null);
        Portfolio p = winners(t);
        assertThat(p.getHoldings()).extracting(Holding::getSymbol).containsExactly("A", "B");
        Holding a = p.getHoldings().get(0);
        assertThat(a.getEntry()).isCloseTo(110.11, within(0.001));
        assertThat(a.getShares()).isEqualTo(Math.floor(a.getShares())).isGreaterThan(1100);
        assertThat(p.getCash()).isBetween(0.0, 400.0);
        double held = a.getShares() * 120 + p.getHoldings().get(1).getShares() * 190;
        assertThat(t.getHistory().get(1).getWinners()).isCloseTo(p.getCash() + held, within(0.01));
        assertThat(p.getHoldings().stream().mapToDouble(Holding::getPaid).sum() + p.getCash()).isCloseTo(StockRuleBook.START_MONEY, within(0.01));
        assertThat(t.getHistory().get(1).getFund()).isCloseTo(StockRuleBook.START_MONEY * 260 / 250, within(0.01));
        assertThat(t.getHistory().get(1).getAverage()).isCloseTo(StockRuleBook.START_MONEY * (120.0 / 110 + 0.95) / 2, within(0.1));
    }

    @Test
    void aStockThatDidNotTradeOrWasLockedIsNotBought() {
        StockRuleTrial t = StockRuleBook.start(day(0, bar("A", 100, 100)), ranking(bar("A", 100, 100), bar("B", 100, 100), bar("C", 100, 100)));
        Bar locked = new Bar("B", "INEB", true, 105, 105, 105, 105, 1e6);
        StockRuleBook.play(t, day(1, bar("A", 100, 100), locked), () -> null);
        assertThat(winners(t).getHoldings()).extracting(Holding::getSymbol).containsExactly("A");
        assertThat(winners(t).getToBuy()).isEmpty();
    }

    @Test
    void aStockStuckAtItsLowerLimitIsBoughtAsARealOrderWouldBe() {
        StockRuleTrial t = StockRuleBook.start(day(0, bar("A", 100, 100)), ranking(bar("A", 100, 100), bar("OLD", 100, 100), bar("QUIET", 100, 100), bar("SPLIT", 100, 100)));
        winners(t).getToBuy().get(1).setClose(0);   // saved before the close was kept: judged as then
        StockRuleBook.play(t, day(1, one("A", 80), one("OLD", 80), one("QUIET", 99.5), one("SPLIT", 50)), () -> null);
        assertThat(winners(t).getHoldings()).singleElement().satisfies(h -> {
            assertThat(h.getSymbol()).isEqualTo("A");
            assertThat(h.getEntry()).isCloseTo(80.08, within(0.001));
        });
    }

    /** One price all day. */
    private static Bar one(String symbol, double price) {
        float p = (float) price;
        return new Bar(symbol, "INE" + symbol, true, p, p, p, p, 1e6);
    }

    @Test
    void aShareDearerThanOneSliceOfTheMoneyIsPassedOver() {
        StockRuleTrial t = StockRuleBook.start(day(0, bar("A", 100, 100)), ranking(bar("DEAR", 140_000, 140_000), bar("A", 100, 100)));
        assertThat(winners(t).getToBuy()).extracting(StockRuleTrial.Pick::getSymbol).containsExactly("A");
    }

    @Test
    void picksAgainAfterTwentyDaysKeepingWhatIsStillInTheTopForty() {
        Bar[] first = IntStream.range(0, 20).mapToObj(i -> bar("S" + i, 100, 100)).toArray(Bar[]::new);
        StockRuleTrial t = StockRuleBook.start(day(0, first), ranking(first));
        for (int d = 1; d < 20; d++) StockRuleBook.play(t, day(d, first), () -> { throw new AssertionError("not a pick day"); });
        // S0 falls to place 41, S1 to place 40; the rest stay on top.
        List<Bar> next = new ArrayList<>(List.of(first).subList(2, 20));
        for (int i = 0; next.size() < 39; i++) next.add(bar("N" + i, 100, 100));
        next.add(first[1]);
        next.add(first[0]);
        StockRuleBook.play(t, day(20, first), () -> ranking(next.toArray(Bar[]::new)));
        assertThat(winners(t).getHoldings()).filteredOn(Holding::isLeaving).extracting(Holding::getSymbol).containsExactly("S0");
        assertThat(winners(t).getToBuy()).extracting(StockRuleTrial.Pick::getSymbol).containsExactly("N0");

        List<Bar> open = new ArrayList<>(List.of(first));
        open.set(0, bar("S0", 130, 90));
        open.add(bar("N0", 50, 50));
        StockRuleBook.play(t, day(21, open.toArray(Bar[]::new)), () -> null);
        Portfolio p = winners(t);
        assertThat(p.getHoldings()).hasSize(20).extracting(Holding::getSymbol).contains("N0", "S1").doesNotContain("S0");
        assertThat(p.getClosed()).singleElement().satisfies(c -> {
            assertThat(c.getExit()).isCloseTo(129.87, within(0.01));
            assertThat(c.getResultPct()).isBetween(28.5, 29.8);
        });
        assertThat(p.getCash()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void aLeavingStockStuckAtItsLowerLimitIsSoldWhenItTradesAgain() {
        StockRuleTrial t = StockRuleBook.start(day(0, bar("A", 100, 100)), ranking(bar("A", 100, 100)));
        StockRuleBook.play(t, day(1, bar("A", 100, 100)), () -> null);
        winners(t).getHoldings().get(0).setLeaving(true);
        StockRuleBook.play(t, day(2, new Bar("A", "INEA", true, 90, 90, 90, 90, 1e5)), () -> null);
        assertThat(winners(t).getHoldings()).singleElement().satisfies(h -> assertThat(h.getLastPrice()).isEqualTo(90));
        StockRuleBook.play(t, day(3), () -> null);
        assertThat(winners(t).getHoldings()).hasSize(1);
        StockRuleBook.play(t, day(4, bar("A", 85, 86)), () -> null);
        assertThat(winners(t).getHoldings()).isEmpty();
        assertThat(winners(t).getClosed()).singleElement().satisfies(c -> assertThat(c.getProfit()).isNegative());
    }

    @Test
    void aSplitOrRenameIsNeitherAProfitNorALoss() {
        StockRuleTrial t = StockRuleBook.start(day(0, bar("A", 1000, 1000)), ranking(bar("A", 1000, 1000)));
        StockRuleBook.play(t, day(1, bar("A", 1000, 1000)), () -> null);
        double before = StockRuleBook.worth(winners(t)), shares = winners(t).getHoldings().get(0).getShares();
        Bar renamedAndSplit = new Bar("NEW", "INEA", true, 500, 505, 495, 500, 1e8);
        StockRuleBook.play(t, day(2, renamedAndSplit), () -> null);
        Holding h = winners(t).getHoldings().get(0);
        assertThat(h.getSymbol()).isEqualTo("NEW");
        assertThat(h.getShares()).isEqualTo(shares * 2);
        assertThat(h.getEntry()).isCloseTo(500.5, within(0.01));
        assertThat(StockRuleBook.worth(winners(t))).isCloseTo(before, within(0.01));
    }

    @Test
    void aCrashIsNeverTakenForASplit() {
        assertThat(StockRuleRanking.splitFactor(75, 100)).isEqualTo(1);
        assertThat(StockRuleRanking.splitFactor(80, 100)).isEqualTo(1);
        assertThat(StockRuleRanking.splitFactor(50.5, 100)).isEqualTo(0.5);
        assertThat(StockRuleRanking.splitFactor(20, 100)).isEqualTo(0.2);
        assertThat(StockRuleRanking.splitFactor(1010, 100)).isEqualTo(10);
        assertThat(StockRuleRanking.splitFactor(110, 100)).isEqualTo(1);
    }

    // ── Picking ─────────────────────────────────────────────────────────────

    /** 290 days of 40 companies; company i drifts by (i - 20) hundredths of a percent a day. */
    private static StockRuleRanking.History history() {
        StockRuleRanking.History h = new StockRuleRanking.History();
        for (int d = StockRuleRanking.DAYS - 1; d >= 0; d--) {
            List<Bar> bars = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                double p = 100 * Math.pow(1 + (i - 20) * 1e-4, d);
                // C39 split 1:1 on day 200 and was called OLD39 before day 100.
                if (i == 39 && d < 200) p *= 2;
                bars.add(new Bar(i == 39 && d < 100 ? "OLD39" : "C" + i, "INE" + i, true, (float) p, (float) p * 1.01f, (float) p * 0.99f, (float) p, 1e8 + i));
            }
            bars.add(new Bar("FUND", "INF1", false, 100, 101, 99, (float) (100 * Math.pow(1.01, d)), 9e9));
            if (d > 280) bars.add(new Bar("IPO", "INE99", true, 100, 101, 99, 100, 9e9));
            h.addOlder(Day.of(D0.minusDays(StockRuleRanking.DAYS - d), bars));
        }
        return h;
    }

    @Test
    void ranksTheYearsBiggestRisersFirstAcrossSplitsAndRenamesAndLeavesOutFundsAndNewListings() {
        StockRuleRanking.Ranking r = StockRuleRanking.rank(history().oldestFirst());
        assertThat(r.winners()).hasSize(40);
        assertThat(r.winners().stream().map(Bar::symbol).limit(3)).containsExactly("C39", "C38", "C37");
        assertThat(r.universe()).extracting(Bar::symbol).doesNotContain("FUND", "IPO").startsWith("C39");
        assertThat(r.model()).hasSize(40);
    }

    @Test
    void refusesToRankOnTooFewDays() {
        assertThatThrownBy(() -> StockRuleRanking.rank(history().oldestFirst().subList(0, 100))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void placesAreEvenlySpreadAndTiesShareOne() {
        assertThat(StockRuleRanking.percentile(new double[]{3, 1, 1, Double.NaN, 9})).containsExactly(0.25, -0.125, -0.125, Double.NaN, 0.5);
    }

    // ── NSE's file ──────────────────────────────────────────────────────────

    private static byte[] zip(String csv) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            z.putNextEntry(new ZipEntry("x.csv"));
            z.write(csv.getBytes());
        }
        return out.toByteArray();
    }

    @Test
    void readsNsesFileAndRefusesABrokenOne() throws IOException {
        StringBuilder csv = new StringBuilder("TradDt,ISIN,TckrSymb,SctySrs,OpnPric,HghPric,LwPric,ClsPric,TtlTrfVal\n");
        for (int i = 0; i < 600; i++) csv.append("2026-12-22,INE").append(i).append("A,S").append(i).append(",EQ,10,11,9,10.5,1000\n");
        csv.append("2026-12-22,INF1,NIFTYBEES,EQ,250,251,249,250.5,1000\n2026-12-22,INE9,BOND,GS,100,100,100,100,5\n2026-12-22,INE8,NOPRICE,EQ,,,,,\n2026-12-22,INE7X,RESTRICTED,BE,5,5,5,5,1\n");
        Day d = NseDailyPrices.parse(D0, zip(csv.toString()));
        assertThat(d.bySymbol()).hasSize(602).doesNotContainKeys("BOND", "NOPRICE");
        assertThat(d.bySymbol().get("S1").company()).isTrue();
        assertThat(d.bySymbol().get("NIFTYBEES").company()).isFalse();
        assertThat(d.bySymbol().get("RESTRICTED").company()).isFalse();
        assertThat(d.find("GONE", "INE5A").symbol()).isEqualTo("S5");
        assertThatThrownBy(() -> NseDailyPrices.parse(D0, zip("TradDt,ISIN\n"))).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> NseDailyPrices.parse(D0, "<html>".getBytes())).isInstanceOf(IOException.class);
    }

    // ── The daily job ───────────────────────────────────────────────────────

    private final AtomicReference<StockRuleTrial> saved = new AtomicReference<>();
    private final NseDailyPrices prices = mock(NseDailyPrices.class);

    private StockRuleTrialService service(LocalDateTime now) {
        StockRuleTrialRepository repo = mock(StockRuleTrialRepository.class);
        when(repo.findById(StockRuleTrial.ID)).thenAnswer(i -> Optional.ofNullable(saved.get()));
        doAnswer(i -> { saved.set(i.getArgument(0)); return i.getArgument(0); }).when(repo).save(any());
        StockRuleTrialService s = new StockRuleTrialService(repo, prices, mock(ShutdownState.class));
        ZoneId ist = ZoneId.of("Asia/Kolkata");
        s.clock = Clock.fixed(now.atZone(ist).toInstant(), ist);
        s.pauseMs = 0;
        return s;
    }

    private void filesUpTo(LocalDate last, LocalDate... holidays) {
        doAnswer(i -> {
            LocalDate d = i.getArgument(0);
            if (d.isAfter(last) || List.of(holidays).contains(d)) return Optional.empty();
            return Optional.of(Day.of(d, IntStream.range(0, 30).mapToObj(k -> bar("S" + k, 100, 100)).toList()));
        }).when(prices).day(any());
    }

    @Test
    void startsOnTodaysCloseThenCatchesUpOverAHoliday() {
        filesUpTo(D0);
        service(D0.atTime(18, 40)).run();
        assertThat(saved.get().getStartedOn()).isEqualTo("2026-12-22");
        assertThat(winners(saved.get()).getToBuy()).hasSize(20);
        assertThat(winners(saved.get()).getHoldings()).isEmpty();

        // The 23rd isn't out yet: nothing changes. Then the 25th is a holiday and the 26th-27th a weekend.
        service(D0.plusDays(1).atTime(18, 40)).run();
        assertThat(saved.get().getLastDay()).isEqualTo("2026-12-22");
        filesUpTo(LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 25));
        StockRuleTrialService s = service(LocalDateTime.of(2026, 12, 28, 19, 40));
        s.run();
        assertThat(saved.get().getHistory()).extracting(StockRuleTrial.Point::getDay)
            .containsExactly("2026-12-22", "2026-12-23", "2026-12-24", "2026-12-28");
        StockRuleTrialService.View v = s.view();
        assertThat(v.days()).isEqualTo(3);
        assertThat(v.nextPickIn()).isEqualTo(17);
        assertThat(v.results()).extracting(StockRuleTrialService.Result::key).containsExactly("WINNERS", "MODEL", "FUND", "AVERAGE");
        assertThat(v.rules().get(0).holdings()).hasSize(20).allSatisfy(h -> assertThat(h.resultPct()).isNegative());
        assertThat(v.problem()).isNull();
        verify(prices, never()).day(LocalDate.of(2026, 12, 26));
    }

    @Test
    void neverStartsOnPicksWhoseBuyingTimeHasPassed() {
        filesUpTo(D0);
        assertThat(D0.plusDays(1).getDayOfWeek()).isEqualTo(DayOfWeek.WEDNESDAY);
        service(D0.plusDays(1).atTime(18, 40)).run();
        assertThat(saved.get()).isNull();
        service(D0.plusDays(1).atTime(7, 40)).run();
        assertThat(saved.get()).isNotNull();
    }

    @Test
    void aFailedReadSkipsNoDayAndIsShown() {
        filesUpTo(D0);
        service(D0.atTime(18, 40)).run();
        doThrow(new IllegalStateException("403")).when(prices).day(D0.plusDays(1));
        StockRuleTrialService s = service(D0.plusDays(2).atTime(18, 40));
        s.run();
        assertThat(saved.get().getLastDay()).isEqualTo("2026-12-22");
        assertThat(s.view().problem()).contains("could not be read");
    }
}
