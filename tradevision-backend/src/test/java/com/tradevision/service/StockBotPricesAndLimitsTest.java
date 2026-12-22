package com.tradevision.service;

import com.tradevision.model.StockBotTrade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Phase 3 of the stock bot: live decisions on Angel One's own price (SB-09), a daily loss limit
 * that counts open losses and estimated charges (SB-08), and a scan that fetches quotes in
 * parallel within a time cap (SB-12). Against the fake Angel One in {@link StockBotTestKit}.
 */
class StockBotPricesAndLimitsTest {

    private StockBotTestKit kit;
    private StockBotTestKit.FakeBroker broker;
    private StockBotService bot;

    @BeforeEach
    void setUp() {
        kit = new StockBotTestKit();
        broker = kit.broker;
        bot = kit.newBot();
    }

    private ZonedDateTime at(String iso) {
        kit.at(iso);
        bot.setClock(kit.clock);
        return Instant.parse(iso).atZone(StockBotService.IST);
    }

    private void wantSbin() {
        kit.goLive();
        kit.favorites.add("SBIN");
        kit.quote("SBIN", 800);
        kit.signal("LONG", 80, 780, 830);
        broker.held = 10;
    }

    // ── SB-09: Angel One's price for live decisions ─────────

    @Test
    void aLiveBuyIsSizedOnAngelOnesPriceNotTheQuote() {
        wantSbin();
        kit.account.setMaxPerTradeInr(8000);
        broker.ltp.put("SBIN-EQ", 810.0);   // quote 800 would buy 10; at 810 only 9 fit

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(broker.placed).containsExactly("BUY 9");
        assertThat(kit.store.get(0).getRequestedQuantity()).isEqualTo(9);
    }

    @Test
    void aLiveBuyIsSkippedWhenAngelOnesPriceIsFarFromTheQuote() {
        wantSbin();
        broker.ltp.put("SBIN-EQ", 820.0);   // 2.5% away: the quote is stale or wrong

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(broker.placed).isEmpty();
        assertThat(kit.store).isEmpty();
        assertThat(kit.account.getLastRunNote()).contains("more than 1.5% from the quote").contains("no new buys");
    }

    @Test
    void aLiveBuyIsSkippedWithoutAPriceFromAngelOne() {
        wantSbin();
        broker.ltpDown = true;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(broker.placed).isEmpty();
        assertThat(kit.store).isEmpty();
        assertThat(kit.account.getLastRunNote()).contains("no price from Angel One");
    }

    @Test
    void aLiveBuyIsSkippedWhenAngelOnesPriceIsAlreadyPastTheStop() {
        wantSbin();
        kit.signal("LONG", 80, 795, 830);
        broker.ltp.put("SBIN-EQ", 793.0);   // within 1.5% of the quote, but below the stop

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(broker.placed).isEmpty();
        assertThat(kit.account.getLastRunNote()).contains("outside the stop-loss and target");
    }

    @Test
    void aLiveTargetIsJudgedOnAngelOnesPrice() {
        kit.goLive();
        StockBotTrade t = kit.liveTrade();
        kit.signal("WAIT", 45, 0, 0);
        kit.quote("SBIN", 835);              // the quote says the target was hit...
        broker.ltp.put("SBIN-EQ", 826.0);    // ...Angel One says it was not

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        assertThat(broker.count("SELL")).isZero();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);

        broker.ltp.put("SBIN-EQ", 831.0);
        kit.quote("SBIN", 826);
        broker.fillPrice = 831.0;
        bot.runFor(kit.account, at("2026-12-21T05:35:00Z"));
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitReason()).isEqualTo("TARGET");
    }

    @Test
    void withoutAnAngelOnePriceALiveTradeIsNotSoldOnTheQuote() {
        kit.goLive();
        StockBotTrade t = kit.liveTrade();
        kit.signal("WAIT", 45, 0, 0);
        kit.quote("SBIN", 770);              // below the stop on the quote
        broker.ltpDown = true;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(broker.count("SELL")).isZero();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(broker.gtts).containsKey("GTT9");   // the stop-loss at Angel One still guards it
    }

    // ── SB-08: daily loss with open losses and charges ──────

    private StockBotTrade closedToday(double pnl, double entry, int qty, double exit) {
        StockBotTrade t = new StockBotTrade();
        t.setId("C" + kit.store.size());
        t.setUserId("u1");
        t.setSymbol("X");
        t.setStatus(StockBotTrade.CLOSED);
        t.setEntryPrice(entry);
        t.setQuantity(0);
        t.setSoldQuantity(qty);
        t.setSoldValue(exit * qty);
        t.setExitPrice(exit);
        t.setPnl(pnl);
        t.setOpenedAt(StockBotTestKit.MONDAY_11_IST.minusSeconds(3600));
        t.setClosedAt(StockBotTestKit.MONDAY_11_IST.minusSeconds(600));
        kit.store.add(t);
        return t;
    }

    private void wantInfyOnPaper() {
        kit.favorites.add("INFY");
        kit.quote("INFY", 1200);
        kit.signal("LONG", 80, 1100, 1300);
    }

    @Test
    void anOpenLossCountsTowardsTheDailyLimit() {
        closedToday(-1500, 1000, 10, 850);
        StockBotTrade open = new StockBotTrade();
        open.setId("P1");
        open.setUserId("u1");
        open.setSymbol("RELIANCE");
        open.setStatus(StockBotTrade.OPEN);
        open.setEntryConfirmed(true);
        open.setQuantity(10);
        open.setEntryPrice(1200);
        open.setStopLoss(1100);
        open.setTarget(1300);
        open.setOpenedAt(StockBotTestKit.MONDAY_11_IST.minusSeconds(86_400));   // bought yesterday
        kit.store.add(open);
        kit.quote("RELIANCE", 1150);   // 500 down, not at its stop
        wantInfyOnPaper();

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(kit.store).hasSize(2);   // no INFY buy: -1500 closed, -500 open, plus charges
        assertThat(kit.account.getLastRunNote()).contains("Daily loss limit reached").contains("counting open losses");
    }

    @Test
    void anOpenGainDoesNotHideAClosedLoss() {
        closedToday(-1990, 1000, 10, 801);
        StockBotTrade open = new StockBotTrade();
        open.setId("P2");
        open.setUserId("u1");
        open.setSymbol("TCS");
        open.setStatus(StockBotTrade.OPEN);
        open.setEntryConfirmed(true);
        open.setQuantity(1);
        open.setEntryPrice(3000);
        open.setStopLoss(2800);
        open.setTarget(3600);
        open.setOpenedAt(StockBotTestKit.MONDAY_11_IST.minusSeconds(86_400));
        kit.store.add(open);
        kit.quote("TCS", 3400);   // 400 up on paper
        wantInfyOnPaper();

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        // -1990 alone is inside the 2000 limit; the estimated charges take it past.
        assertThat(kit.store).hasSize(2);
        assertThat(kit.account.getLastRunNote()).contains("Daily loss limit reached");
    }

    @Test
    void aSmallLossLeavesRoomForNewBuys() {
        closedToday(-300, 1000, 2, 850);
        wantInfyOnPaper();

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(kit.store).hasSize(2);
        assertThat(kit.store.get(1).getSymbol()).isEqualTo("INFY");
    }

    @Test
    void chargesFollowTheNseDeliveryRates() {
        // ₹10,000: brokerage ₹10, STT ₹10, NSE ₹0.307, SEBI ₹0.01, stamp ₹1.50, GST 18% of ₹10.317.
        assertThat(StockBotCharges.buy(10_000)).isCloseTo(23.674, within(0.001));
        // The sell has no stamp duty but pays the ₹20 + GST DP charge.
        assertThat(StockBotCharges.sell(10_000)).isCloseTo(45.774, within(0.001));
        // Brokerage is capped at ₹20 an order.
        assertThat(StockBotCharges.buy(100_000) - StockBotCharges.buy(100_000 - 1)).isLessThan(0.01);
        assertThat(StockBotCharges.buy(0)).isZero();
    }

    // ── SB-12: the scan fetches quotes in parallel, within a time cap ──

    @Test
    void theScanFetchesQuotesInParallel() {
        List<String> syms = IntStream.range(0, 24).mapToObj(i -> "S" + i).toList();
        when(kit.quotes.quote(anyString())).thenAnswer(i -> { Thread.sleep(200); return Optional.empty(); });
        Map<String, Optional<StockQuoteService.Quote>> cache = new HashMap<>();

        long started = System.nanoTime();
        bot.prefetch(syms, cache);
        long ms = (System.nanoTime() - started) / 1_000_000;

        assertThat(cache).hasSize(24);
        assertThat(ms).isLessThan(24 * 200 / 2);   // one at a time would take 4.8 s
    }

    @Test
    void aQuoteThatHangsIsSkippedAtTheTimeCap() {
        bot.scanBudget = Duration.ofMillis(300);
        when(kit.quotes.quote("SLOW")).thenAnswer(i -> { Thread.sleep(10_000); return Optional.empty(); });
        when(kit.quotes.quote("FAST")).thenReturn(Optional.empty());
        Map<String, Optional<StockQuoteService.Quote>> cache = new HashMap<>();

        long started = System.nanoTime();
        bot.prefetch(List.of("SLOW", "FAST"), cache);

        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(3_000);
        assertThat(cache).containsKeys("SLOW", "FAST");
        assertThat(cache.get("SLOW")).isEmpty();
    }
}
