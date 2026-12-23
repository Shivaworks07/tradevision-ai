package com.tradevision.service;

import com.tradevision.model.StockBotAccount;
import com.tradevision.model.StockBotTrade;
import com.tradevision.service.broker.dto.Candle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.tradevision.service.IntradaySetupsTest.mon;
import static com.tradevision.service.IntradaySetupsTest.withFriday;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Intraday opening-range breakouts, the breadth, VWAP and 1-hour checks, and P&L after charges. */
class StockBotBreakoutTest {

    private StockBotTestKit kit;
    private StockBotService bot;
    private StockBotAccount account;
    private List<StockBotTrade> store;

    @BeforeEach
    void setUp() {
        kit = new StockBotTestKit();
        bot = kit.newBot();
        account = kit.account;
        store = kit.store;
        account.setSwingEnabled(false);
        account.setIntradayEnabled(true);
        account.setIntradayMaxPerTradeInr(5000);
        account.setIntradayBreadthFilter(false);
        account.setIntradayVwapFilter(false);
        kit.favorites.add("SBIN");
        kit.signal("SHORT", 90, 0, 0);   // breakouts don't use the signal engine's calls
    }

    private ZonedDateTime atIst(String hhmm) {
        Instant i = ZonedDateTime.parse("2026-12-21T" + hhmm + ":00+05:30[Asia/Kolkata]").toInstant();
        kit.at(i.toString());
        bot.setClock(kit.clock);
        return i.atZone(StockBotService.IST);
    }

    private void candles(String sym, List<Candle> cs, double price) {
        when(kit.quotes.intraday(sym, "15m")).thenReturn(Optional.of(
            new StockQuoteService.Quote(sym, cs, price, kit.clock.instant().getEpochSecond() - 60)));
    }

    /** SBIN breaks out of its 100.20 to 101 opening range on the 9:45 candle, on 3x volume. */
    private void sbinBreaksOut() {
        candles("SBIN", withFriday(
            mon(9, 15, 100.5, 101, 100.2, 100.6, 1000),
            mon(9, 30, 100.6, 100.9, 100.4, 100.5, 1000),
            mon(9, 45, 100.5, 102.1, 100.5, 102, 3000)), 102);
    }

    @Test
    void newAccountsBuyBreakoutsWithTheMarketChecksOn() {
        StockBotAccount fresh = new StockBotAccount();
        assertThat(fresh.intradayBuysBreakouts()).isTrue();
        assertThat(fresh.isIntradayBreadthFilter()).isTrue();
        assertThat(fresh.isIntradayVwapFilter()).isTrue();
        assertThat(fresh.isIntradayHourTrendFilter()).isFalse();
    }

    @Test
    void buysTheBreakoutWithItsStopAtTheRangeLow() {
        ZonedDateTime now = atIst("10:05");
        sbinBreaksOut();

        bot.runFor(account, now);

        assertThat(store).hasSize(1);
        StockBotTrade t = store.get(0);
        assertThat(t.getSetup()).isEqualTo(StockBotAccount.ENTRY_BREAKOUT);
        assertThat(t.isBreakout()).isTrue();
        assertThat(t.getEntryPrice()).isEqualTo(102);
        assertThat(t.getStopLoss()).isEqualTo(100.2);
        assertThat(t.getTarget()).isEqualTo(105.6);
        assertThat(t.getQuantity()).isEqualTo(49);
        assertThat(t.getSignal()).startsWith("Opening-range breakout above 101.00");
        assertThat(account.getLastRunNote()).contains("on 15m candles for opening-range breakouts; bought 1.");
    }

    @Test
    void noBreakoutBuysAfterQuarterPastElevenOrTwiceInADay() {
        sbinBreaksOut();
        bot.runFor(account, atIst("11:20"));
        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).anyMatch(c -> c.getText().contains("no new breakout buys after 11:15 AM"));
        assertThat(account.getDayLog()).anyMatch(c -> c.getText().contains("no new breakout buys after 11:15 AM") && c.getRuns() == 1);

        StockBotTrade sold = new StockBotTrade();
        sold.setUserId("u1");
        sold.setStyle(StockBotTrade.INTRADAY);
        sold.setSymbol("SBIN");
        sold.setStatus(StockBotTrade.CLOSED);
        sold.setOpenedAt(atIst("09:50").toInstant());
        sold.setClosedAt(atIst("10:00").toInstant());
        store.add(sold);
        ZonedDateTime now = atIst("10:05");
        sbinBreaksOut();
        bot.runFor(account, now);
        assertThat(store).hasSize(1);
        assertThat(account.getLastRunChecks()).anyMatch(c -> c.getText().contains("already traded intraday today"));
    }

    @Test
    void aBreakoutTradeIgnoresSellCallsButASignalTradeDoesNot() {
        ZonedDateTime now = atIst("10:05");
        for (String sym : List.of("AAA", "BBB")) {
            StockBotTrade t = new StockBotTrade();
            t.setId("I-" + sym);
            t.setUserId("u1");
            t.setStyle(StockBotTrade.INTRADAY);
            t.setInterval("15m");
            t.setSymbol(sym);
            t.setQuantity(10);
            t.setEntryPrice(100);
            t.setEntryConfirmed(true);
            t.setStopLoss(98);
            t.setTarget(104);
            t.setStatus(StockBotTrade.OPEN);
            t.setOpenedAt(atIst("09:50").toInstant());
            t.setSetup(sym.equals("AAA") ? StockBotAccount.ENTRY_BREAKOUT : StockBotAccount.ENTRY_SIGNAL);
            store.add(t);
            List<Candle> cs = new ArrayList<>();
            for (int i = 0; i < 100; i++) cs.add(new Candle(i, 100, 100, 100, 100, 500));
            candles(sym, cs, 100.5);
        }
        candles("SBIN", withFriday(), 100);

        bot.runFor(account, now);

        assertThat(store.get(0).getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(store.get(1).getExitReason()).isEqualTo("SIGNAL");
    }

    /** {@code up} of the Nifty 100 trade above today's opening price, the rest under it. */
    private void market(int up) {
        List<String> nifty = NseUniverse.NIFTY_100;
        for (int i = 0; i < nifty.size(); i++) {
            double close = i < up ? 101 : 99;
            candles(nifty.get(i), withFriday(mon(9, 15, 100, 100.5, 99.5, 100, 1000), mon(9, 30, 100, 101, 99, close, 1000)), close);
        }
    }

    @Test
    void theBreadthCheckWaitsForMostStocksToRise() {
        account.setIntradayBreadthFilter(true);
        ZonedDateTime now = atIst("10:05");
        market(30);
        sbinBreaksOut();
        bot.runFor(account, now);
        assertThat(store).isEmpty();
        assertThat(account.getLastRunNote()).contains("Only 31% of Nifty 100 stocks trade above today's opening price");   // 30, and SBIN breaking out

        // A new reading after ten minutes, with most stocks up.
        now = atIst("10:20");
        market(80);
        sbinBreaksOut();
        bot.runFor(account, now);
        assertThat(store).hasSize(1);
        assertThat(account.getLastRunChecks()).anyMatch(c -> c.getText().contains("% of Nifty 100 stocks trade above today's opening price (breadth filter passed)"));
    }

    @Test
    void theVwapCheckSkipsStocksTradingUnderIt() {
        account.setIntradayVwapFilter(true);
        ZonedDateTime now = atIst("10:05");
        sbinBreaksOut();
        bot.runFor(account, now);
        assertThat(store).hasSize(1);   // 102 is above the day's VWAP of about 101.1

        store.clear();
        account.setIntradayEntry(StockBotAccount.ENTRY_SIGNAL);
        kit.signal("LONG", 80, 99, 103);
        candles("SBIN", withFriday(mon(9, 15, 104, 104, 100, 100, 5000), mon(9, 30, 100, 101, 99.5, 100.5, 1000),
            mon(9, 45, 100.5, 101, 100, 100.8, 1000)), 100.8);
        bot.runFor(account, now);
        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).anyMatch(c -> c.getText().contains("Trading under today's VWAP (VWAP filter): SBIN"));
    }

    @Test
    void theHourTrendCheckNeedsABuyCallOnHourlyCandlesToo() {
        account.setIntradayHourTrendFilter(true);
        ZonedDateTime now = atIst("10:05");
        sbinBreaksOut();
        List<Candle> hours = new ArrayList<>();
        for (int i = 0; i < 70; i++) hours.add(new Candle(i, 100, 100, 100, 100, 9000));
        when(kit.quotes.hourly("SBIN")).thenReturn(Optional.of(
            new StockQuoteService.Quote("SBIN", hours, 102, kit.clock.instant().getEpochSecond() - 60)));
        bot.runFor(account, now);
        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).anyMatch(c -> c.getText().contains("No buy call on 1-hour candles (1-hour trend filter): SBIN"));

        when(kit.engine.analyze(argThat(l -> l != null && l.size() == 70))).thenReturn(new ServerSignalEngine.Signal(
            "LONG", "BUY", 70, 0, 99, 104, 105, 106, 0, 0, 0));
        bot.runFor(account, now);
        assertThat(store).hasSize(1);
    }

    @Test
    void theBreakoutScanRunsOnceForEachFinishedCandle() {
        Instant scanned = atIst("09:46").toInstant();   // the 9:30 candle has closed and settled
        assertThat(StockBotService.candleScanDue(null, scanned, "15m")).isTrue();
        assertThat(StockBotService.candleScanDue(scanned, atIst("09:51").toInstant(), "15m")).isFalse();
        assertThat(StockBotService.candleScanDue(scanned, atIst("10:00").toInstant(), "15m")).isFalse();   // just closed
        assertThat(StockBotService.candleScanDue(scanned, atIst("10:01").toInstant(), "15m")).isTrue();
        // A late scan doesn't push the next one back, and 5-minute candles are scanned every 5 minutes.
        assertThat(StockBotService.candleScanDue(atIst("09:59").toInstant(), atIst("10:02").toInstant(), "15m")).isTrue();
        assertThat(StockBotService.candleScanDue(scanned, atIst("09:51").toInstant(), "5m")).isTrue();
    }

    @Test
    void hourlyCandlesAreReadOnlyWhenTheCheckIsOn() {
        ZonedDateTime now = atIst("10:05");
        sbinBreaksOut();
        bot.runFor(account, now);
        verify(kit.quotes, never()).hourly(anyString());
        verify(kit.quotes, never()).intraday(eq("RELIANCE"), eq("15m"));   // no breadth reading with the check off
    }

    @Test
    void settingsAndScreenCarryTheNewChoicesAndTheResultAfterCharges() {
        var req = new StockBotService.SettingsRequest(null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, "signal", false, false, true);
        StockBotAccount a = bot.updateSettings("u1", req);
        assertThat(a.getIntradayEntry()).isEqualTo(StockBotAccount.ENTRY_SIGNAL);
        assertThat(a.isIntradayBreadthFilter()).isFalse();
        assertThat(a.isIntradayHourTrendFilter()).isTrue();
        assertThatThrownBy(() -> bot.updateSettings("u1", new StockBotService.SettingsRequest(null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, "GAP", null, null, null)))
            .hasMessageContaining("BREAKOUT or SIGNAL");

        StockBotTrade t = new StockBotTrade();
        t.setId("C1");
        t.setUserId("u1");
        t.setStyle(StockBotTrade.INTRADAY);
        t.setSymbol("SBIN");
        t.setStatus(StockBotTrade.CLOSED);
        t.setEntryPrice(100);
        t.setQuantity(50);
        t.setSoldQuantity(50);
        t.setSoldValue(5050);
        t.setExitPrice(101);
        t.setPnl(50);
        when(kit.trades.findByUserIdOrderByOpenedAtDesc(eq("u1"), org.mockito.ArgumentMatchers.any())).thenReturn(List.of(t));

        Map<String, Object> v = bot.view("u1");
        double charges = StockBotCharges.intradayBuy(5000) + StockBotCharges.intradaySell(5050);
        assertThat(v).containsEntry("intradayEntry", "SIGNAL").containsEntry("intradayHourTrendFilter", true)
            .containsEntry("breakoutLastBuy", "11:15");
        @SuppressWarnings("unchecked") Map<String, Object> sum = (Map<String, Object>) v.get("summary");
        assertThat((double) sum.get("charges")).isEqualTo(StockBotService.round2(charges));
        assertThat((double) sum.get("netPnl")).isEqualTo(StockBotService.round2(50 - charges));
        assertThat(sum).containsEntry("netWins", 1);
        @SuppressWarnings("unchecked") Map<String, Double> perTrade = (Map<String, Double>) v.get("tradeCharges");
        assertThat(perTrade.keySet()).isEqualTo(Set.of("C1"));
    }
}
