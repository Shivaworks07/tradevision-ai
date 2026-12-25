package com.tradevision.service;

import com.tradevision.model.StockBotAccount;
import com.tradevision.model.StockBotTrade;
import com.tradevision.service.broker.dto.Candle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Stop-losses reached between two runs, and the days NSE does not open. */
class StockBotMissedStopTest {

    private StockBotTestKit kit;
    private StockBotService bot;
    private StockBotAccount account;

    @BeforeEach
    void setUp() {
        kit = new StockBotTestKit();
        bot = kit.newBot();
        account = kit.account;
        kit.signal("WAIT", 45, 0, 0);
    }

    private ZonedDateTime at(String day, String hhmm) {
        Instant i = ist(day, hhmm);
        kit.at(i.toString());
        bot.setClock(kit.clock);
        return i.atZone(StockBotService.IST);
    }

    private static Instant ist(String day, String hhmm) {
        return LocalDate.parse(day).atTime(LocalTime.parse(hhmm)).atZone(StockBotService.IST).toInstant();
    }

    private static Candle candle(String day, String hhmm, double open, double low, double close) {
        return new Candle(ist(day, hhmm).toEpochMilli(), open, Math.max(open, close), low, close, 1000);
    }

    /** INDHOTEL as it really traded: on 24 Dec it touched ₹819 and closed at ₹880. */
    private void indhotel(double price, Candle... more) {
        List<Candle> d = new ArrayList<>(List.of(
            candle("2026-12-21", "09:15", 860, 815, 896),
            candle("2026-12-22", "09:15", 891.35, 878.15, 889.05),
            candle("2026-12-23", "09:15", 881.30, 880, 885),
            candle("2026-12-24", "09:15", 885.10, 819, 880)));
        d.addAll(List.of(more));
        when(kit.quotes.quote("INDHOTEL")).thenReturn(Optional.of(
            new StockQuoteService.Quote("INDHOTEL", d, price, kit.clock.instant().getEpochSecond() - 60)));
    }

    private StockBotTrade held(String openedDay, double dayLowAtBuy) {
        StockBotTrade t = new StockBotTrade();
        t.setId("p1");
        t.setUserId("u1");
        t.setStyle(StockBotTrade.SWING);
        t.setSymbol("INDHOTEL");
        t.setQuantity(5);
        t.setEntryPrice(886.30);
        t.setEntryConfirmed(true);
        t.setStopLoss(821.05);
        t.setTarget(984.18);
        t.setDayLowAtBuy(dayLowAtBuy);
        t.setOpenedAt(ist(openedDay, "09:48"));
        kit.store.add(t);
        return t;
    }

    @Test
    void aDipToTheStopOnAnEarlierDayClosesTheTradeAsOfThatDay() {
        StockBotTrade t = held("2026-12-22", 0);
        ZonedDateTime monday = at("2026-12-28", "11:00");
        indhotel(884, candle("2026-12-28", "09:15", 881, 879, 884));

        bot.runFor(account, monday);

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitReason()).isEqualTo("STOP");
        assertThat(t.getExitPrice()).isEqualTo(821.05);
        assertThat(t.getPnl()).isEqualTo(-326.25);
        assertThat(t.getClosedAt()).isEqualTo(ist("2026-12-24", "15:30"));
        assertThat(t.getNote()).contains("₹819.00 on 24 Dec");
    }

    @Test
    void aStockThatOpensUnderTheStopIsSoldAtTheOpen() {
        StockBotTrade t = held("2026-12-24", 850);
        ZonedDateTime monday = at("2026-12-28", "11:00");
        kit.quote("INDHOTEL", 830);
        when(kit.quotes.quote("INDHOTEL")).thenReturn(Optional.of(new StockQuoteService.Quote("INDHOTEL",
            List.of(candle("2026-12-28", "09:15", 800, 795, 830)), 830, kit.clock.instant().getEpochSecond() - 60)));

        bot.runFor(account, monday);

        assertThat(t.getExitPrice()).isEqualTo(800);
        assertThat(t.getClosedAt()).isEqualTo(monday.toInstant());
    }

    @Test
    void aPriceStillUnderTheStopIsSoldAtThatPriceAsBefore() {
        StockBotTrade t = held("2026-12-22", 0);
        ZonedDateTime now = at("2026-12-24", "11:00");
        indhotel(820);

        bot.runFor(account, now);

        assertThat(t.getExitPrice()).isEqualTo(820);
        assertThat(t.getNote()).isNull();
    }

    @Test
    void theDaysLowFromBeforeTheBuyIsNotAStop() {
        // Already down to ₹819 when the bot bought, or bought before the bot kept that low.
        StockBotTrade before = held("2026-12-24", 819);
        ZonedDateTime now = at("2026-12-24", "14:00");
        indhotel(880);
        bot.runFor(account, now);
        assertThat(before.getStatus()).isEqualTo(StockBotTrade.OPEN);
        before.setDayLowAtBuy(0);
        bot.runFor(account, now);
        assertThat(before.getStatus()).isEqualTo(StockBotTrade.OPEN);

        // The day's low was ₹880 at the buy, so ₹819 came after it.
        before.setDayLowAtBuy(880);
        bot.runFor(account, now);
        assertThat(before.getExitReason()).isEqualTo("STOP");
        assertThat(before.getExitPrice()).isEqualTo(821.05);
    }

    @Test
    void aBuyRemembersTheDaysLow() {
        kit.favorites.add("INDHOTEL");
        account.setMinConfidence(60);
        kit.signal("LONG", 80, 821.05, 984.18);
        ZonedDateTime now = at("2026-12-24", "11:00");
        List<Candle> d = new ArrayList<>();
        for (int i = 0; i < 80; i++) d.add(candle(LocalDate.parse("2026-12-24").minusDays(79 - i).toString(), "09:15", 885, 870, 886));
        when(kit.quotes.quote("INDHOTEL")).thenReturn(Optional.of(
            new StockQuoteService.Quote("INDHOTEL", d, 886, kit.clock.instant().getEpochSecond() - 60)));

        bot.runFor(account, now);

        assertThat(kit.store).singleElement().satisfies(t -> assertThat(t.getDayLowAtBuy()).isEqualTo(870));
    }

    @Test
    void anIntradayStopReachedInsideACandleIsSoldThere() {
        StockBotTrade t = held("2026-12-24", 0);
        t.setStyle(StockBotTrade.INTRADAY);
        t.setInterval("15m");
        ZonedDateTime closing = at("2026-12-24", "15:16");
        when(kit.quotes.intraday("INDHOTEL", "15m")).thenReturn(Optional.of(new StockQuoteService.Quote("INDHOTEL", List.of(
            candle("2026-12-24", "09:30", 880, 815, 885),     // before the buy at 9:48
            candle("2026-12-24", "13:00", 880, 819, 878)), 879, kit.clock.instant().getEpochSecond() - 60)));

        bot.runFor(account, closing);

        assertThat(t.getExitReason()).isEqualTo("STOP");       // not the 3:15 PM sale at ₹879
        assertThat(t.getExitPrice()).isEqualTo(821.05);
        assertThat(t.getClosedAt()).isEqualTo(ist("2026-12-24", "13:00"));
    }

    @Test
    void aLiveTradeIsLeftToItsStopOrderAtAngelOne() {
        assertThat(MissedStop.onDays(held("2026-12-22", 0), List.of(candle("2026-12-24", "09:15", 885, 819, 880)),
            at("2026-12-28", "11:00"))).isPresent();
        kit.store.clear();
        kit.goLive();
        StockBotTrade live = kit.liveTrade();
        live.setOpenedAt(ist("2026-12-22", "10:00"));
        ZonedDateTime monday = at("2026-12-28", "11:00");
        when(kit.quotes.quote("SBIN")).thenReturn(Optional.of(new StockQuoteService.Quote("SBIN",
            List.of(candle("2026-12-24", "09:15", 800, 770, 805)), 805, kit.clock.instant().getEpochSecond() - 60)));

        bot.runFor(account, monday);

        assertThat(live.getExitReason()).isNull();
    }

    // ── Exchange holidays ───────────────────────────────────

    private void lastTraded(Instant nifty, Instant reliance) {
        List<Candle> c = List.of(candle("2026-12-24", "09:15", 100, 99, 100));
        when(kit.quotes.daily(eq("^NSEI"), anyString(), anyString())).thenReturn(nifty == null ? Optional.empty()
            : Optional.of(new StockQuoteService.Quote("NIFTY 50", c, 100, nifty.getEpochSecond())));
        when(kit.quotes.quote("RELIANCE")).thenReturn(Optional.of(new StockQuoteService.Quote("RELIANCE", c, 100, reliance.getEpochSecond())));
    }

    @Test
    void onAHolidayTheRunSaysNseIsClosedAndLooksNoFurther() {
        kit.favorites.add("SBIN");
        ZonedDateTime christmas = at("2026-12-25", "11:00");
        lastTraded(ist("2026-12-24", "15:30"), ist("2026-12-24", "15:29"));

        bot.runFor(account, christmas);

        assertThat(account.getLastRunNote()).isEqualTo(
            "NSE is closed today (its last trading day was 24 Dec). The bot waits for the next trading day.");
        assertThat(account.getLastRunChecks()).hasSize(1);
        verify(kit.quotes, never()).quote("SBIN");
        verify(kit.engine, never()).analyze(any(List.class));
    }

    @Test
    void oneLateOrMissingPriceIsNotAHoliday() {
        kit.favorites.add("SBIN");
        ZonedDateTime now = at("2026-12-24", "11:00");
        lastTraded(ist("2026-12-23", "15:30"), ist("2026-12-24", "10:58"));
        bot.runFor(account, now);
        assertThat(account.getLastRunNote()).doesNotContain("closed today");

        bot = kit.newBot();
        lastTraded(null, ist("2026-12-23", "15:30"));
        bot.runFor(account, now);
        assertThat(account.getLastRunNote()).doesNotContain("closed today");
    }
}
