package com.tradevision.service;

import com.tradevision.model.StockBotAccount;
import com.tradevision.model.StockBotTrade;
import com.tradevision.service.NseDailyPrices.Bar;
import com.tradevision.service.broker.dto.Candle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The stock bot's monthly trades: the model's 20 best stocks, picked again every 20 trading days, paper only. */
class StockBotMonthlyTest {

    private static final LocalDate FRIDAY = LocalDate.of(2026, 12, 18), MONDAY = FRIDAY.plusDays(3);

    private StockBotTestKit kit;
    private StockBotService bot;
    private StockModelPicks picks;
    private ZonedDateTime now;
    private final Map<String, Integer> daysSince = new HashMap<>();

    @BeforeEach
    void setUp() {
        kit = new StockBotTestKit();
        when(kit.quotes.quote(anyString())).thenReturn(Optional.empty());
        when(kit.quotes.daily(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        picks = mock(StockModelPicks.class);
        when(picks.latest(any())).thenReturn(Optional.empty());
        when(picks.tradingDaysSince(anyString())).thenAnswer(i -> daysSince.getOrDefault((String) i.getArgument(0), 0));
        start();
        kit.account.setSwingEnabled(false);
        kit.account.setMonthlyEnabled(true);
        at(MONDAY, "09:35");
    }

    private void start() {
        bot = kit.newBot();
        bot.setMonthly(new StockBotMonthly(kit.trades, picks));
    }

    private void at(LocalDate day, String hhmm) {
        now = ZonedDateTime.parse(day + "T" + hhmm + ":00+05:30[Asia/Kolkata]");
        kit.at(now.toInstant().toString());
        bot.setClock(kit.clock);
    }

    private void run() { bot.runFor(kit.account(), now); }

    /** Yesterday's close and today's candle so far; the newest price is {@code price}. */
    private void price(String sym, double lastClose, double low, double high, double price) {
        List<Candle> days = List.of(candle(now.toLocalDate().minusDays(1), lastClose, lastClose, lastClose, lastClose),
            candle(now.toLocalDate(), price, high, low, price));
        when(kit.quotes.quote(sym)).thenReturn(Optional.of(new StockQuoteService.Quote(sym, days, price, now.toEpochSecond() - 60)));
    }

    private void price(String sym, double price) { price(sym, price, price * 0.99, price * 1.01, price); }

    private static Candle candle(LocalDate d, double open, double high, double low, double close) {
        return new Candle(d.atTime(9, 15).atZone(StockBotService.IST).toInstant().toEpochMilli(), open, high, low, close, 1000);
    }

    private static Bar bar(String sym, double close) { return new Bar(sym, "INE" + sym, true, (float) close, (float) close, (float) close, (float) close, 1e9); }

    /** The model's ranking, best first: S1 is the best. All close at ₹100. */
    private static List<Bar> best(int from, int to) { return new ArrayList<>(IntStream.rangeClosed(from, to).mapToObj(i -> bar("S" + i, 100)).toList()); }

    private void picked(LocalDate day, List<Bar> best) { when(picks.latest(any())).thenReturn(Optional.of(new StockModelPicks.Picks(day, best))); }

    private List<StockBotTrade> open() { return kit.store.stream().filter(t -> "OPEN".equals(t.getStatus())).toList(); }

    private StockBotTrade trade(String sym) { return kit.store.stream().filter(t -> sym.equals(t.getSymbol())).findFirst().orElseThrow(); }

    private void buyFirstTwenty() {
        picked(FRIDAY, best(1, 60));
        IntStream.rangeClosed(1, 60).forEach(i -> price("S" + i, 100));
        run();
    }

    // ── Picking and buying ──────────────────────────────────

    @Test
    void buysTheModelsTwentyBestOnPaperWithoutAStopOrTarget() {
        buyFirstTwenty();
        assertThat(open()).hasSize(20).extracting(StockBotTrade::getSymbol)
            .containsExactlyElementsOf(IntStream.rangeClosed(1, 20).mapToObj(i -> "S" + i).toList());
        StockBotTrade t = trade("S3");
        assertThat(t.isLive()).isFalse();
        assertThat(t.isMonthly()).isTrue();
        assertThat(t.getQuantity()).isEqualTo(125);   // ₹12,500 at ₹100
        assertThat(t.getSignal()).isEqualTo("Model's no. 3");
        assertThat(t.getStopLoss()).isZero();
        assertThat(t.getTarget()).isZero();
        assertThat(kit.account.getMonthlyPickedOn()).isEqualTo("2026-12-18");
        assertThat(kit.account.getLastRunNote()).contains("Monthly: picked from the close on 18 Dec: keeping 0, selling 0, buying 20.")
            .contains("Monthly: bought 20.");

        run();   // the next run neither buys again nor takes a missing target as reached
        assertThat(kit.store).hasSize(20).allMatch(x -> "OPEN".equals(x.getStatus()));
    }

    @Test
    void aStockTooDearForOneShareGivesItsPlaceToTheNext() {
        List<Bar> best = best(1, 30);
        best.set(1, bar("DEAR", 12_400));   // one share fits today, but not after a small rise
        picked(FRIDAY, best);
        IntStream.rangeClosed(1, 30).forEach(i -> price("S" + i, 100));
        price("DEAR", 12_400);
        run();
        assertThat(open()).hasSize(20).extracting(StockBotTrade::getSymbol).doesNotContain("DEAR").contains("S21");
    }

    @Test
    void aStockWithNoPriceOrNoSellersIsTriedAgainThatDayAndThenLeftOut() {
        picked(FRIDAY, best(1, 20));
        IntStream.rangeClosed(1, 18).forEach(i -> price("S" + i, 100));
        price("S19", 100, 110, 110, 110);   // locked at its upper limit
        run();
        assertThat(open()).hasSize(18);
        assertThat(kit.account.getMonthlyToBuy()).extracting(StockBotAccount.MonthlyPick::getSymbol).containsExactly("S19", "S20");

        at(MONDAY, "13:00");
        IntStream.rangeClosed(1, 18).forEach(i -> price("S" + i, 100));
        price("S20", 100);
        price("S19", 100, 110, 110, 110);
        run();
        assertThat(open()).hasSize(19).extracting(StockBotTrade::getSymbol).contains("S20");

        at(MONDAY.plusDays(1), "09:35");
        price("S19", 111);
        run();
        assertThat(open()).hasSize(19);
        assertThat(kit.account.getMonthlyToBuy()).isEmpty();
        assertThat(kit.account.getLastRunChecks()).anyMatch(c -> c.getText().contains("left out until the next picks") && c.getText().contains("S19"));
    }

    @Test
    void aRunCutShortNeverBuysAStockTwice() {
        picked(FRIDAY, best(1, 20));
        IntStream.rangeClosed(1, 20).forEach(i -> price("S" + i, 100));
        kit.failSaveAfter.set(7);   // the database goes away after seven buys, before the run is saved
        assertThatThrownBy(this::run).hasMessageContaining("MongoDB unavailable");
        assertThat(open()).hasSize(7);
        run();
        assertThat(open()).hasSize(20).extracting(StockBotTrade::getSymbol).doesNotHaveDuplicates();
    }

    @Test
    void waitsForPricesTheModelCanRank() {
        run();
        assertThat(kit.store).isEmpty();
        assertThat(kit.account.getMonthlyPickedOn()).isNull();
        assertThat(kit.account.getLastRunNote()).contains("the model can't pick yet");
    }

    @Test
    void makesNoPicksBeforeHalfPastNineWithTheBotOffOrInLiveMode() {
        picked(FRIDAY, best(1, 20));
        IntStream.rangeClosed(1, 20).forEach(i -> price("S" + i, 100));
        at(MONDAY, "09:20");
        run();
        at(MONDAY, "15:12");
        run();
        at(MONDAY, "10:00");
        kit.account.setBotEnabled(false);
        run();
        kit.account.setBotEnabled(true);
        kit.goLive();
        run();
        assertThat(kit.store).isEmpty();
        assertThat(kit.broker.placed).isEmpty();
        assertThat(kit.account.getLastRunNote()).contains("Monthly: runs in paper mode only");
    }

    // ── Picking again ───────────────────────────────────────

    @Test
    void afterTwentyTradingDaysItSellsWhatLeftTheBestFortyAndRefills() {
        buyFirstTwenty();
        LocalDate later = MONDAY.plusDays(28), close = later.minusDays(3);
        daysSince.put("2026-12-18", 19);
        // S1 falls out of the best 40, S2 is now 40th and stays, S3 has a new name.
        List<Bar> next = best(4, 20);
        IntStream.rangeClosed(21, 41).forEach(i -> next.add(bar("S" + i, 100)));
        next.add(38, new Bar("RENAMED", "INES3", true, 100, 100, 100, 100, 1e9));
        next.add(39, bar("S2", 100));
        next.add(bar("S1", 100));
        picked(close, next);
        at(later, "09:35");
        IntStream.rangeClosed(1, 60).forEach(i -> price("S" + i, 110));
        price("RENAMED", 110);
        run();
        assertThat(kit.store).hasSize(20).allMatch(t -> "OPEN".equals(t.getStatus()));   // a day early: nothing yet

        daysSince.put("2026-12-18", 20);
        run();
        StockBotTrade sold = trade("S1");
        assertThat(sold.getStatus()).isEqualTo("CLOSED");
        assertThat(sold.getExitReason()).isEqualTo("REPICK");
        assertThat(sold.getPnl()).isEqualTo(1250);
        assertThat(open()).hasSize(20).extracting(StockBotTrade::getSymbol).contains("S2", "RENAMED", "S21").doesNotContain("S1", "S3", "S22");
        assertThat(kit.account.getMonthlyPickedOn()).isEqualTo(close.toString());
        assertThat(kit.account.getLastRunNote()).contains("keeping 19, selling 1, buying 1.");
    }

    @Test
    void aStockStuckAtItsLowerLimitIsSoldOnALaterDayEvenWithTheBotOff() {
        buyFirstTwenty();
        daysSince.put("2026-12-18", 20);
        LocalDate later = MONDAY.plusDays(28);
        picked(later.minusDays(3), best(2, 60));
        at(later, "09:35");
        IntStream.rangeClosed(2, 60).forEach(i -> price("S" + i, 100));
        price("S1", 100, 90, 90, 90);
        run();
        assertThat(trade("S1").getStatus()).isEqualTo("OPEN");
        assertThat(trade("S1").isLeaving()).isTrue();

        kit.account.setBotEnabled(false);
        at(later.plusDays(1), "09:20");
        price("S1", 90, 84, 88, 85);
        run();
        assertThat(trade("S1").getStatus()).isEqualTo("CLOSED");
        assertThat(trade("S1").getExitPrice()).isEqualTo(85);
    }

    @Test
    void turningItOnAgainPicksOnTheNextRunAndKeepsWhatIsStillGood() {
        buyFirstTwenty();
        bot.updateSettings("u1", settings(false, null));
        bot.closeManually("u1", trade("S1").getId());
        run();
        assertThat(open()).hasSize(19);
        bot.updateSettings("u1", settings(true, 20_000.0));
        assertThat(kit.account.getMonthlyPickedOn()).isNull();
        run();
        assertThat(open()).hasSize(20);
        assertThat(open().stream().filter(t -> "S1".equals(t.getSymbol())).findFirst().orElseThrow().getQuantity()).isEqualTo(200);
        assertThatThrownBy(() -> bot.updateSettings("u1", settings(null, 500.0))).hasMessageContaining("Monthly amount per stock");
    }

    private static StockBotService.SettingsRequest settings(Boolean monthly, Double perStock) {
        return new StockBotService.SettingsRequest(null, null, null, null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, monthly, perStock);
    }

    // ── Kept apart from the other styles ────────────────────

    @Test
    void monthlyTradesTakeNoRoomStockOrLossLimitFromSwingTrades() {
        kit.account.setSwingEnabled(true);
        kit.account.setMaxOpenTrades(1);
        kit.account.setDailyLossLimitInr(100);
        for (int i = 1; i <= 20; i++) {   // held at a loss far over the daily limit
            StockBotTrade t = new StockBotTrade();
            t.setId("M" + i);
            t.setUserId("u1");
            t.setStyle(StockBotTrade.MONTHLY);
            t.setSymbol(i == 1 ? "SBIN" : "S" + i);
            t.setQuantity(100);
            t.setEntryPrice(1000);
            t.setSplitCheckedOn(MONDAY.toString());
            t.setStatus(i == 2 ? StockBotTrade.CLOSED : StockBotTrade.OPEN);
            t.setClosedAt(i == 2 ? now.toInstant() : null);
            t.setPnl(i == 2 ? -5000 : 0);
            kit.store.add(t);
        }
        kit.account.setMonthlyPickedOn("2026-12-18");
        kit.favorites.add("SBIN");
        kit.quote("SBIN", 800);
        kit.signal("LONG", 80, 780, 830);
        run();
        assertThat(kit.store.stream().filter(StockBotTrade::isSwing)).hasSize(1).allMatch(t -> "SBIN".equals(t.getSymbol()));
        assertThat(kit.account.getLastRunNote()).contains("Swing: Checked 1 starred stock; bought 1.");
        assertThat(open()).hasSize(20);
    }

    @Test
    void theScreenCountsMonthlyTradesOnTheirOwnAndShowsEveryOpenOne() {
        List<StockBotTrade> all = new ArrayList<>();
        for (int i = 0; i < 130; i++) all.add(closed("I" + i, StockBotTrade.INTRADAY));
        StockBotTrade old = closed("OLD", StockBotTrade.MONTHLY);
        old.setStatus(StockBotTrade.OPEN);
        all.add(old);
        all.add(closed("DONE", StockBotTrade.MONTHLY));
        when(kit.trades.findByUserIdOrderByOpenedAtDesc(Mockito.eq("u1"), any())).thenReturn(all);
        kit.account.setMonthlyPickedOn("2026-12-18");
        daysSince.put("2026-12-18", 8);

        Map<String, Object> v = bot.view("u1");

        assertThat(v).containsEntry("monthlyEnabled", true).containsEntry("monthlyPerStockInr", 12_500.0).containsEntry("monthlyStocks", 20)
            .containsEntry("monthlyPickedOn", "2026-12-18").containsEntry("monthlyNextPickIn", 12);
        @SuppressWarnings("unchecked") var shown = (List<StockBotTrade>) v.get("trades");
        assertThat(shown).hasSize(101).contains(old);   // the 100 newest that ended, and every open one
        @SuppressWarnings("unchecked") var by = (Map<String, Map<String, Object>>) v.get("summaryByStyle");
        assertThat(by.get("MONTHLY")).containsEntry("open", 1).containsEntry("closed", 1);
        assertThat(by.get("INTRADAY")).containsEntry("closed", 130);
        assertThat(by.get("SWING")).containsEntry("open", 0).containsEntry("closed", 0);
    }

    private static StockBotTrade closed(String sym, String style) {
        StockBotTrade t = new StockBotTrade();
        t.setId(sym);
        t.setStyle(style);
        t.setSymbol(sym);
        t.setStatus(StockBotTrade.CLOSED);
        t.setSoldQuantity(1);
        t.setSoldValue(100);
        t.setEntryPrice(100);
        return t;
    }

    // ── Splits ──────────────────────────────────────────────

    private static StockBotTrade heldSince(LocalDate day, double entry, int shares) {
        StockBotTrade t = new StockBotTrade();
        t.setOpenedAt(day.atTime(10, 0).atZone(StockBotService.IST).toInstant());
        t.setEntryPrice(entry);
        t.setQuantity(shares);
        t.setStopLoss(entry * 0.9);
        t.setTarget(entry * 1.2);
        return t;
    }

    @Test
    void aSplitIsFollowedOnceWhetherOrNotTheHistoryIsAdjustedYet() {
        List<Candle> raw = List.of(candle(FRIDAY, 1000, 1020, 980, 1010), candle(MONDAY, 505, 512, 500, 508));
        List<Candle> adjusted = List.of(candle(FRIDAY, 500, 510, 490, 505), candle(MONDAY, 505, 512, 500, 508));
        for (List<Candle> first : List.of(raw, adjusted)) {
            StockBotTrade t = heldSince(FRIDAY, 1000, 7);
            assertThat(PaperSplit.follow(t, first)).isTrue();
            assertThat(t.getQuantity()).isEqualTo(14);
            assertThat(t.getEntryPrice()).isEqualTo(500);
            assertThat(t.getStopLoss()).isEqualTo(450);
            assertThat(t.getTarget()).isEqualTo(600);
            assertThat(PaperSplit.follow(t, raw)).isFalse();
            assertThat(PaperSplit.follow(t, adjusted)).isFalse();
        }
    }

    @Test
    void aBonusThatLeavesPartOfAShareKeepsWhatWasPaid() {
        StockBotTrade t = heldSince(FRIDAY, 900, 5);   // one free share for every two: 7.5 shares
        assertThat(PaperSplit.follow(t, List.of(candle(FRIDAY, 900, 910, 890, 900), candle(MONDAY, 600, 610, 595, 605)))).isTrue();
        assertThat(t.getQuantity()).isEqualTo(7);
        assertThat(t.getEntryPrice() * 7).isBetween(4499.9, 4500.1);
        assertThat(PaperSplit.follow(t, List.of(candle(FRIDAY, 600, 607, 593, 600), candle(MONDAY, 600, 610, 595, 605)))).isFalse();
    }

    @Test
    void aRealCrashIsNeverTakenForASplit() {
        StockBotTrade t = heldSince(FRIDAY, 1000, 7);
        assertThat(PaperSplit.follow(t, List.of(candle(FRIDAY, 1000, 1020, 980, 1000), candle(MONDAY, 760, 780, 750, 755)))).isFalse();
        assertThat(PaperSplit.follow(t, List.of(candle(MONDAY, 500, 510, 490, 505)))).isFalse();   // no price for the day of the buy
        assertThat(t.getQuantity()).isEqualTo(7);
    }

    @Test
    void aSwingTradeIsNotStoppedOutByASplit() {
        kit.account.setSwingEnabled(true);
        kit.account.setMonthlyEnabled(false);
        StockBotTrade t = heldSince(FRIDAY, 1000, 7);
        t.setId("SW");
        t.setUserId("u1");
        t.setSymbol("SBIN");
        t.setStatus(StockBotTrade.OPEN);
        kit.store.add(t);
        List<Candle> days = List.of(candle(FRIDAY, 1000, 1020, 980, 1010), candle(MONDAY, 505, 512, 500, 508));
        when(kit.quotes.quote("SBIN")).thenReturn(Optional.of(new StockQuoteService.Quote("SBIN", days, 508, now.toEpochSecond() - 60)));
        run();
        assertThat(trade("SBIN").getStatus()).isEqualTo("OPEN");
        assertThat(trade("SBIN").getQuantity()).isEqualTo(14);
    }

    // ── The ranking ─────────────────────────────────────────

    @Test
    void ranksOnceADayAndOnlyFromRecentPrices() {
        NsePriceStore store = mock(NsePriceStore.class);
        StockModelPicks real = new StockModelPicks(store);
        assertThat(real.latest(MONDAY)).isEmpty();
        when(store.newest()).thenReturn(Optional.of(MONDAY.minusDays(6)));
        assertThat(real.latest(MONDAY)).isEmpty();
        when(store.newest()).thenReturn(Optional.of(FRIDAY));
        when(store.upTo(any(), Mockito.anyInt())).thenReturn(List.of());
        assertThat(real.latest(MONDAY)).isEmpty();   // too few days stored to rank

        List<NseDailyPrices.Day> days = new ArrayList<>();
        for (int i = 0; i < 290; i++) {
            double p = 100 + i;
            days.add(NseDailyPrices.Day.of(FRIDAY.minusDays(289 - i), List.of(
                new Bar("UP", "INEUP", true, (float) p, (float) p + 1, (float) p - 1, (float) p, 1e9),
                new Bar("DOWN", "INEDOWN", true, 500 - i, 501 - i, 499 - i, 500 - i, 1e9))));
        }
        when(store.upTo(FRIDAY, 290)).thenReturn(days);
        assertThat(real.latest(MONDAY).orElseThrow().best()).extracting(Bar::symbol).containsExactlyInAnyOrder("UP", "DOWN");
        assertThat(real.latest(MONDAY).orElseThrow().day()).isEqualTo(FRIDAY);
        Mockito.verify(store, Mockito.times(2)).upTo(any(), Mockito.anyInt());
    }
}
