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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The stock bot's two trading styles: swing on daily candles, intraday on 5- or 15-minute ones, sold from 3:15 PM. */
class StockBotIntradayTest {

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
        account.setIntradayEnabled(true);
        account.setIntradayMaxPerTradeInr(3000);
        account.setIntradayMinConfidence(65);
        // These tests cover the signal-chosen intraday trades; StockBotBreakoutTest covers breakouts and the market checks.
        account.setIntradayEntry(StockBotAccount.ENTRY_SIGNAL);
        account.setIntradayBreadthFilter(false);
        account.setIntradayVwapFilter(false);
    }

    /** Moves the bot's clock (and so the quotes' last-trade time) to an IST time on Monday 21 Dec. */
    private ZonedDateTime atIst(String hhmm) {
        Instant i = ZonedDateTime.parse("2026-12-21T" + hhmm + ":00+05:30[Asia/Kolkata]").toInstant();
        kit.at(i.toString());
        bot.setClock(kit.clock);
        return i.atZone(StockBotService.IST);
    }

    /** Fresh intraday candles for one stock; their price tells the engine mock which stock it is looking at. */
    private void intraday(String sym, String interval, double price) {
        List<Candle> c = new ArrayList<>();
        for (int i = 0; i < 100; i++) c.add(new Candle(i, price, price, price, price, 500));
        when(kit.quotes.intraday(sym, interval)).thenReturn(Optional.of(
            new StockQuoteService.Quote(sym, c, price, kit.clock.instant().getEpochSecond() - 60)));
    }

    private StockBotTrade openIntraday(String sym, double entry, Instant openedAt) {
        StockBotTrade t = new StockBotTrade();
        t.setId("I-" + sym);
        t.setUserId("u1");
        t.setStyle(StockBotTrade.INTRADAY);
        t.setInterval("15m");
        t.setSymbol(sym);
        t.setQuantity(10);
        t.setRequestedQuantity(10);
        t.setEntryPrice(entry);
        t.setEntryConfirmed(true);
        t.setStopLoss(entry * 0.99);
        t.setTarget(entry * 1.02);
        t.setStatus(StockBotTrade.OPEN);
        t.setOpenedAt(openedAt);
        store.add(t);
        return t;
    }

    @Test
    void intradayBuysOnItsOwnCandlesWithItsOwnLimits() {
        account.setSwingEnabled(false);
        kit.favorites.add("SBIN");
        ZonedDateTime now = atIst("11:00");
        intraday("SBIN", "15m", 800);
        kit.signal("LONG", 67, 795, 812);   // under swing's 70%, over intraday's 65%

        bot.runFor(account, now);

        assertThat(store).hasSize(1);
        StockBotTrade t = store.get(0);
        assertThat(t.getStyle()).isEqualTo(StockBotTrade.INTRADAY);
        assertThat(t.getInterval()).isEqualTo("15m");
        assertThat(t.getQuantity()).isEqualTo(3);   // floor(3000 / 800)
        assertThat(t.isLive()).isFalse();
        verify(kit.quotes, never()).quote("SBIN");    // no daily candles needed without the market filters
        assertThat(account.getLastRunNote()).contains("Intraday: Checked 1 starred stock on 15m candles; bought 1.");
    }

    @Test
    void bothStylesRunSideBySideButNeverHoldTheSameStockTwice() {
        account.setMaxOpenTrades(1);
        account.setIntradayMaxOpenTrades(1);
        account.setIntradayInterval("5m");
        kit.favorites.addAll(List.of("INFY", "TCS"));
        ZonedDateTime now = atIst("11:00");
        kit.quote("INFY", 1500);
        kit.quote("TCS", 1500);
        intraday("INFY", "5m", 1500);
        intraday("TCS", "5m", 1500);
        kit.signal("LONG", 80, 1480, 1530);

        bot.runFor(account, now);

        assertThat(store).hasSize(2);
        assertThat(store).extracting(StockBotTrade::getStyle).containsExactly(StockBotTrade.SWING, StockBotTrade.INTRADAY);
        assertThat(store).extracting(StockBotTrade::getSymbol).doesNotHaveDuplicates();
        assertThat(store.get(1).getInterval()).isEqualTo("5m");
        assertThat(account.getLastRunNote()).contains("Swing: Checked 2 starred stocks; bought 1.")
            .contains("Intraday: Checked 2 starred stocks on 5m candles; bought 1.");

        // An open intraday trade never uses up the swing trades' room, nor the other way round.
        bot.runFor(account, now);
        assertThat(account.getLastRunNote()).contains("Swing: At the limit of 1 open trades.")
            .contains("Intraday: At the limit of 1 open trades.");
    }

    @Test
    void sellsEveryIntradayTradeFromQuarterPastThree() {
        openIntraday("SBIN", 800, atIst("10:00").toInstant());
        intraday("SBIN", "15m", 801);                // between the stop and the target
        kit.signal("NEUTRAL", 40, 0, 0);

        bot.runFor(account, atIst("15:10"));
        intraday("SBIN", "15m", 801);
        assertThat(store.get(0).getStatus()).isEqualTo(StockBotTrade.OPEN);

        ZonedDateTime late = atIst("15:16");
        intraday("SBIN", "15m", 801);
        bot.runFor(account, late);
        StockBotTrade t = store.get(0);
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitReason()).isEqualTo("SQUARE_OFF");
        assertThat(t.getExitPrice()).isEqualTo(801);
        assertThat(t.getPnl()).isEqualTo(10);
    }

    @Test
    void anIntradayTradeLeftFromAnEarlierDayIsSoldAtOnce() {
        openIntraday("SBIN", 800, Instant.parse("2026-12-18T05:00:00Z"));   // last Friday
        ZonedDateTime now = atIst("09:20");
        intraday("SBIN", "15m", 790);
        kit.signal("NEUTRAL", 40, 0, 0);

        bot.runFor(account, now);

        assertThat(store.get(0).getExitReason()).isEqualTo("SQUARE_OFF");
        assertThat(store.get(0).getStatus()).isEqualTo(StockBotTrade.CLOSED);
    }

    @Test
    void intradayTradesHitTheirStopAndTargetOnTheirOwnPrice() {
        openIntraday("AAA", 100, atIst("10:00").toInstant());
        openIntraday("BBB", 200, atIst("10:00").toInstant());
        ZonedDateTime now = atIst("11:00");
        intraday("AAA", "15m", 98.5);   // under its 99 stop
        intraday("BBB", "15m", 205);    // over its 204 target
        kit.signal("NEUTRAL", 40, 0, 0);

        bot.runFor(account, now);

        assertThat(store).extracting(StockBotTrade::getExitReason).containsExactly("STOP", "TARGET");
    }

    @Test
    void noIntradayBuysLateInTheDayOrInLiveMode() {
        account.setSwingEnabled(false);
        kit.favorites.add("SBIN");
        ZonedDateTime late = atIst("14:50");
        intraday("SBIN", "15m", 800);
        kit.signal("LONG", 80, 790, 815);
        bot.runFor(account, late);
        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).anyMatch(c -> c.getText().contains("no new buys after 2:45 PM"));

        kit.goLive();
        bot.runFor(account, atIst("11:00"));
        assertThat(store).isEmpty();
        assertThat(account.getLastRunNote()).contains("runs in paper mode only for now");
    }

    @Test
    void bothStylesOffMeansNoBuys() {
        account.setSwingEnabled(false);
        account.setIntradayEnabled(false);
        kit.favorites.add("SBIN");
        kit.quote("SBIN", 800);
        kit.signal("LONG", 80, 790, 815);
        bot.runFor(account, atIst("11:00"));
        assertThat(store).isEmpty();
        assertThat(account.getLastRunNote()).contains("Swing and intraday trading are both off");
    }

    @Test
    void settingsCheckTheIntradayValues() {
        var ok = new StockBotService.SettingsRequest(null, null, null, 15, null, null, null, null, null,
            null, null, null, null, null, true, true, "5m", 2500.0, 12, 60);
        StockBotAccount a = bot.updateSettings("u1", ok);
        assertThat(a.getMaxOpenTrades()).isEqualTo(15);
        assertThat(a.getIntradayInterval()).isEqualTo("5m");
        assertThat(a.getIntradayMaxPerTradeInr()).isEqualTo(2500);
        assertThat(a.getIntradayMaxOpenTrades()).isEqualTo(12);
        assertThat(a.getIntradayMinConfidence()).isEqualTo(60);

        assertThatThrownBy(() -> bot.updateSettings("u1", new StockBotService.SettingsRequest(null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, "1h", null, null, null)))
            .hasMessageContaining("5 or 15 minutes");
        assertThatThrownBy(() -> bot.updateSettings("u1", new StockBotService.SettingsRequest(null, null, null, 16, null, null,
            null, null, null)))
            .hasMessageContaining("between 1 and 15");

        Map<String, Object> v = bot.view("u1");
        assertThat(v).containsEntry("intradayEnabled", true).containsEntry("intradayInterval", "5m")
            .containsEntry("squareOffAt", "15:15").containsKey("summaryByStyle");
    }

    @Test
    void intradayBrokerageIsATenthOfAPercentBetween5And20Rupees() {
        // Angel One's published rate: lower of ₹20 or 0.1% per order, minimum ₹5; plus 18% GST, STT and exchange fees.
        assertThat(StockBotCharges.intradayBuy(1_000)).isBetween(5.9, 6.1);
        assertThat(StockBotCharges.intradayBuy(5_000) + StockBotCharges.intradaySell(5_000)).isBetween(13.0, 14.5);
        assertThat(StockBotCharges.intradayBuy(100_000)).isBetween(23.6, 31.0);   // brokerage capped at ₹20
    }

    @Test
    void theDailyLossLimitCountsIntradayChargesAtIntradayRates() {
        assertThat(StockBotCharges.intradayBuy(10_000) + StockBotCharges.intradaySell(10_000))
            .isLessThan(StockBotCharges.buy(10_000) + StockBotCharges.sell(10_000));
        StockBotTrade t = new StockBotTrade();
        t.setStyle(StockBotTrade.INTRADAY);
        assertThat(StockBotCharges.sell(t, 10_000)).isEqualTo(StockBotCharges.intradaySell(10_000));
        t.setStyle(null);   // a trade saved before styles existed is a swing trade
        assertThat(StockBotCharges.sell(t, 10_000)).isEqualTo(StockBotCharges.sell(10_000));
    }
}
