package com.tradevision.service;

import com.tradevision.model.StockBotTrade;
import com.tradevision.service.StockBotTestKit.Place;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * The live (Angel One) order lifecycle against a fake Angel One with a real order book: lost
 * replies, refusals, partial fills, outages, races, restarts, more than one backend instance and
 * the kill switch. No real broker is called.
 */
class StockBotLiveOrdersTest {

    private StockBotTestKit kit;
    private StockBotTestKit.FakeBroker broker;
    private StockBotService bot;

    @BeforeEach
    void setUp() {
        kit = new StockBotTestKit();
        broker = kit.broker;
        kit.goLive();
        bot = kit.newBot();
    }

    private ZonedDateTime at(String iso) {
        kit.at(iso);
        bot.setClock(kit.clock);
        return Instant.parse(iso).atZone(StockBotService.IST);
    }

    private void wantSbin() {
        kit.favorites.add("SBIN");
        kit.quote("SBIN", 800);
        kit.signal("LONG", 80, 780, 830);
        broker.held = 10;   // the user's own 10 shares
    }

    private StockBotTrade only() {
        assertThat(kit.store).hasSize(1);
        return kit.store.get(0);
    }

    // ── Buying ──────────────────────────────────────────────

    @Test
    void aFilledBuyIsProtectedByAGttForExactlyTheFilledShares() {
        wantSbin();

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        StockBotTrade t = only();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getHeldBefore()).isEqualTo(10);
        assertThat(t.getQuantity()).isEqualTo(6);
        assertThat(t.getEntryPrice()).isEqualTo(801.5);
        assertThat(t.getBuyOrderId()).isEqualTo("O1");
        verify(kit.angel).createStopLossGtt(kit.session, kit.sbin, 6, new BigDecimal("780.00"), new BigDecimal("772.2"));
        assertThat(broker.gtts).containsValue(6);
    }

    @Test
    void theOrderTagTellsALostBuyApartFromTheUsersOwnIdenticalOrder() {
        wantSbin();
        // The user bought 6 SBIN themselves today: same symbol, side, product and quantity.
        broker.book.put("U1", broker.order("U1", "complete", "BUY", 6, 6, 799.0));
        broker.buy = Place.ACCEPT_BUT_LOSE_REPLY;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        bot.runFor(kit.account, at("2026-12-21T05:35:00Z"));

        StockBotTrade t = only();
        assertThat(t.isNeedsReview()).isFalse();             // without the tag this would be ambiguous
        assertThat(t.getBuyOrderId()).isEqualTo("O1");
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(broker.count("BUY")).isEqualTo(1);
    }

    @Test
    void tagsAreShortLettersAndDigitsAndEachSellAttemptHasItsOwn() {
        StockBotTrade t = new StockBotTrade();
        t.setId("6766a1b2c3d4e5f60718293a");
        assertThat(StockBotOrders.tag("B", t)).isEqualTo("TVBc3d4e5f60718293a").hasSizeLessThan(20).matches("[A-Za-z0-9]+");
        assertThat(StockBotOrders.tag("S0", t)).hasSizeLessThan(20).startsWith("TVS0");
        assertThat(StockBotOrders.tag("S1", t)).isNotEqualTo(StockBotOrders.tag("S0", t));
    }

    @Test
    void anAcceptedOrderWhoseReplyWasLostIsFoundInTheOrderBookAndNeverBoughtTwice() {
        wantSbin();
        broker.buy = Place.ACCEPT_BUT_LOSE_REPLY;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        StockBotTrade t = only();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.PENDING);
        assertThat(t.getBuyOrderId()).isNull();
        assertThat(t.getNote()).contains("may have gone through");

        broker.buy = Place.FILL;
        bot.runFor(kit.account, at("2026-12-21T05:35:00Z"));   // the call is still a BUY

        assertThat(only().getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getBuyOrderId()).isEqualTo("O1");
        assertThat(t.getQuantity()).isEqualTo(6);
        assertThat(t.getGttRuleId()).isNotNull();
        assertThat(broker.count("BUY")).isEqualTo(1);
    }

    @Test
    void aBuyThatNeverReachedAngelOneIsFailedOnlyAfterTheGracePeriodAndWithNoNewShares() {
        wantSbin();
        broker.buy = Place.LOSE_BEFORE_REACHING;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        bot.runFor(kit.account, at("2026-12-21T05:35:00Z"));   // 5 minutes: still not believed
        assertThat(only().getStatus()).isEqualTo(StockBotTrade.PENDING);
        assertThat(broker.count("BUY")).isEqualTo(1);

        broker.buy = Place.FILL;
        bot.runFor(kit.account, at("2026-12-21T05:41:00Z"));   // 11 minutes: nothing in the book, no shares added

        assertThat(kit.store.get(0).getStatus()).isEqualTo(StockBotTrade.FAILED);
        assertThat(kit.store.get(0).getNote()).contains("no record");
        // Only now may the bot buy SBIN again.
        assertThat(broker.count("BUY")).isEqualTo(2);
    }

    @Test
    void sharesThatAppearWithNoMatchingOrderAreFlaggedNotGuessed() {
        wantSbin();
        broker.buy = Place.LOSE_BEFORE_REACHING;
        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        broker.held = 16;   // shares appeared, but no order matches

        bot.runFor(kit.account, at("2026-12-21T05:41:00Z"));

        StockBotTrade t = kit.store.get(0);
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.PENDING);
        assertThat(t.isNeedsReview()).isTrue();
        assertThat(broker.count("BUY")).isEqualTo(1);
    }

    @Test
    void aRejectedOrderIsFailedWithAngelOnesReasonAndNoStopLoss() {
        wantSbin();
        broker.buy = Place.REJECT_LATER;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(only().getStatus()).isEqualTo(StockBotTrade.FAILED);
        assertThat(only().getNote()).contains("rejected").contains("margin exceeded");
        verify(kit.angel, never()).createStopLossGtt(any(), any(), anyInt(), any(), any());
    }

    @Test
    void anOrderRefusedOutrightIsFailed() {
        wantSbin();
        broker.buy = Place.REFUSE;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(only().getStatus()).isEqualTo(StockBotTrade.FAILED);
        assertThat(only().getNote()).contains("refused").contains("Insufficient funds");
    }

    @Test
    void anUnavailableOrderStatusKeepsTheTradePendingAndBlocksAnotherBuy() {
        wantSbin();
        broker.bookDownAfterPlace = true;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        StockBotTrade t = only();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.PENDING);
        assertThat(t.getBuyOrderId()).isEqualTo("O1");

        bot.runFor(kit.account, at("2026-12-21T05:35:00Z"));   // still down
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.PENDING);
        assertThat(t.getNote()).contains("Could not check with Angel One");

        broker.orderBookDown = false;
        broker.bookDownAfterPlace = false;
        bot.runFor(kit.account, at("2026-12-21T05:40:00Z"));

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(broker.count("BUY")).isEqualTo(1);
    }

    @Test
    void aPartlyFilledThenCancelledBuyKeepsTheFilledSharesAndProtectsThem() {
        wantSbin();
        broker.buy = Place.PARTIAL_THEN_CANCEL;
        broker.partialFill = 4;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        StockBotTrade t = only();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getRequestedQuantity()).isEqualTo(6);
        assertThat(t.getQuantity()).isEqualTo(4);
        assertThat(t.getNote()).contains("Partly filled: 4 of 6");
        verify(kit.angel).createStopLossGtt(eq(kit.session), eq(kit.sbin), eq(4), any(), any());
    }

    @Test
    void aBuyStillOpenAtAngelOneStaysPending() {
        wantSbin();
        broker.buy = Place.STAY_OPEN;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(only().getStatus()).isEqualTo(StockBotTrade.PENDING);
        assertThat(only().getNote()).contains("Waiting for Angel One to fill the buy (open)");
        verify(kit.angel, never()).createStopLossGtt(any(), any(), anyInt(), any(), any());
    }

    @Test
    void buysAreLimitOrdersJustAboveAngelOnesPrice() {
        wantSbin();
        broker.ltp.put("SBIN-EQ", 801.3);   // +0.5% = 805.3065, up to the 0.05 step

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        verify(kit.angel).placeDeliveryLimitOrder(eq(kit.session), eq(kit.sbin), eq("BUY"), eq(6), eq(new BigDecimal("805.35")),
            eq(StockBotOrders.tag("B", only())));
        assertThat(only().getBuyOrderTag()).startsWith("TVB").hasSizeLessThan(20);
        assertThat(StockBotOrders.sellLimit(801.3)).isEqualByComparingTo("793.25");   // -1% = 793.287, down to the step
    }

    @Test
    void aBuyStillUnfilledAfterThreeMinutesIsCancelledBeforeAnyNewBuy() {
        wantSbin();
        broker.buy = Place.STAY_OPEN;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        bot.runFor(kit.account, at("2026-12-21T05:32:00Z"));
        verify(kit.angel, never()).cancelOrder(any(), any(), eq("O1"));

        bot.runFor(kit.account, at("2026-12-21T05:35:00Z"));
        verify(kit.angel).cancelOrder(kit.session, "NORMAL", "O1");
        assertThat(only().getNote()).contains("did not fill within 3 minutes");

        bot.runFor(kit.account, at("2026-12-21T05:40:00Z"));
        StockBotTrade first = kit.store.get(0);
        assertThat(first.getStatus()).isEqualTo(StockBotTrade.FAILED);
        assertThat(first.getNote()).contains("cancelled the buy");
        // The call still says BUY, so the same run tries once more with a fresh order; the
        // cancelled one is settled first, so there is never more than one buy waiting.
        assertThat(kit.store).hasSize(2);
        assertThat(kit.store.get(1).getStatus()).isEqualTo(StockBotTrade.PENDING);
        assertThat(kit.store.get(1).getBuyOrderId()).isEqualTo("O2");
    }

    @Test
    void aSellStillUnfilledAfterThreeMinutesIsCancelledAndTheTradeProtectedAgain() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 835);
        kit.signal("WAIT", 45, 0, 0);
        broker.sell = Place.STAY_OPEN;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSING);

        bot.runFor(kit.account, at("2026-12-21T05:34:00Z"));   // cancel asked for
        bot.runFor(kit.account, at("2026-12-21T05:39:00Z"));   // cancelled, nothing sold

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getQuantity()).isEqualTo(3);
        assertThat(broker.gtts).containsValue(3);   // a fresh stop-loss for the 3 shares
    }

    @Test
    void noSellIsSentWithoutAPriceFromAngelOne() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 700);
        kit.signal("SHORT", 90, 0, 0);   // the signal turned: an exit without a price check
        broker.ltpDown = true;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(broker.count("SELL")).isZero();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(broker.gtts).containsKey("GTT9");
        assertThat(t.getNote()).contains("No price from Angel One");
    }

    @Test
    void aRefusedStopLossIsRetriedOnTheNextRun() {
        wantSbin();
        broker.gttCreateFails = true;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        StockBotTrade t = only();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getGttRuleId()).isNull();
        assertThat(t.getNote()).contains("stop-loss could not be placed");

        broker.gttCreateFails = false;
        kit.signal("WAIT", 45, 0, 0);
        bot.runFor(kit.account, at("2026-12-21T05:35:00Z"));

        assertThat(t.getGttRuleId()).isNotNull();
        assertThat(broker.gtts).containsValue(6);
    }

    // ── Database outage ─────────────────────────────────────

    @Test
    void noOrderIsSentWhenThePendingTradeCannotBeSaved() {
        wantSbin();
        kit.failNextSaves.set(1);

        bot.runLocked(kit.account, at("2026-12-21T05:30:00Z"), new HashMap<>());

        assertThat(broker.count("BUY")).isZero();
        assertThat(kit.store).isEmpty();
    }

    @Test
    void anOrderWhoseIdCouldNotBeSavedIsRecoveredFromTheOrderBook() {
        wantSbin();
        kit.failSaveAfter.set(1);   // the PENDING save works, saving the order id fails

        bot.runLocked(kit.account, at("2026-12-21T05:30:00Z"), new HashMap<>());
        assertThat(broker.count("BUY")).isEqualTo(1);
        // In the database the trade is PENDING with no order id (the in-memory copy got the id, the save didn't).
        StockBotTrade t = only();
        t.setBuyOrderId(null);
        t.setStatus(StockBotTrade.PENDING);
        t.setQuantity(0);
        t.setGttRuleId(null);
        broker.gtts.clear();

        bot.runLocked(kit.account, at("2026-12-21T05:35:00Z"), new HashMap<>());

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getBuyOrderId()).isEqualTo("O1");
        assertThat(broker.count("BUY")).isEqualTo(1);
    }

    @Test
    void noRunWhenTheLockCannotBeTaken() {
        wantSbin();
        kit.locks.down = true;

        bot.runLocked(kit.account, at("2026-12-21T05:30:00Z"), new HashMap<>());

        assertThat(broker.count("BUY")).isZero();
    }

    // ── Selling ─────────────────────────────────────────────

    @Test
    void aTargetSellsOnlyTheBotsSharesAndClosesOnlyOnceAngelOneConfirms() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 835);
        kit.signal("WAIT", 45, 0, 0);
        broker.fillPrice = 834.0;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        verify(kit.angel).cancelGtt(kit.session, "GTT9", "3045");
        // A limit 1% under Angel One's price (835), on the 0.05 step: 826.65.
        verify(kit.angel).placeDeliveryLimitOrder(kit.session, kit.sbin, "SELL", 3, new BigDecimal("826.65"), "TVS0L1");
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitReason()).isEqualTo("TARGET");
        assertThat(t.getExitPrice()).isEqualTo(834.0);          // Angel One's fill, not the quote
        assertThat(t.getPnl()).isEqualTo(102.0);
        assertThat(broker.held).isEqualTo(10);                  // the user's 10 untouched
    }

    @Test
    void aRejectedSellPutsTheTradeBackOpenWithAFreshStopLoss() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 835);
        kit.signal("WAIT", 45, 0, 0);
        broker.sell = Place.REJECT_LATER;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getQuantity()).isEqualTo(3);
        assertThat(t.getSoldQuantity()).isZero();
        assertThat(t.getNote()).contains("rejected the sell");
        assertThat(t.getGttRuleId()).isNotNull().isNotEqualTo("GTT9");
        assertThat(broker.gtts).containsValue(3);
        assertThat(t.getExitAttempts()).isEqualTo(1);
    }

    @Test
    void repeatedFailedExitsFlagTheTradeButKeepItProtected() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 835);
        kit.signal("WAIT", 45, 0, 0);
        broker.sell = Place.REFUSE;

        for (String when : new String[] {"2026-12-21T05:30:00Z", "2026-12-21T05:35:00Z", "2026-12-21T05:40:00Z", "2026-12-21T05:45:00Z"}) {
            bot.runFor(kit.account, at(when));
        }

        assertThat(t.isNeedsReview()).isTrue();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getGttRuleId()).isNotNull();
        assertThat(broker.count("SELL")).isEqualTo(3);           // flagged trades are left alone
    }

    @Test
    void aPartlyFilledSellBooksThatPartAndProtectsTheRest() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 835);
        kit.signal("WAIT", 45, 0, 0);
        broker.sell = Place.PARTIAL_THEN_CANCEL;
        broker.partialFill = 1;
        broker.fillPrice = 834.0;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getSoldQuantity()).isEqualTo(1);
        assertThat(t.getQuantity()).isEqualTo(2);
        assertThat(t.getPnl()).isEqualTo(34.0);
        verify(kit.angel).createStopLossGtt(eq(kit.session), eq(kit.sbin), eq(2), any(), any());
    }

    @Test
    void aSellWhoseReplyWasLostIsConfirmedFromTheOrderBook() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 835);
        kit.signal("WAIT", 45, 0, 0);
        broker.sell = Place.ACCEPT_BUT_LOSE_REPLY;
        broker.fillPrice = 834.0;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSING);

        bot.runFor(kit.account, at("2026-12-21T05:35:00Z"));

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitPrice()).isEqualTo(834.0);
        assertThat(broker.count("SELL")).isEqualTo(1);
    }

    @Test
    void aGttStopUsesAngelOnesFillPriceWhenItCanBeFound() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 790);
        kit.signal("WAIT", 45, 0, 0);
        ZonedDateTime now = at("2026-12-21T05:30:00Z");
        broker.fire("GTT9", "G1", "complete", 3, 776.4);

        bot.runFor(kit.account, now);

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitReason()).isEqualTo("BROKER_STOP");
        assertThat(t.getExitPrice()).isEqualTo(776.4);
        assertThat(t.isExitPriceEstimated()).isFalse();
        assertThat(t.getPnl()).isEqualTo(-70.8);
        verify(kit.angel, never()).placeDeliveryLimitOrder(any(), any(), eq("SELL"), anyInt(), any(), any());
    }

    @Test
    void aGttStopAfterYesterdaysLastRunIsBookedAtTheStopAsAnEstimate() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 790);
        kit.signal("WAIT", 45, 0, 0);
        at("2026-12-21T09:59:00Z");
        broker.fire("GTT9", "G1", "complete", 3, 776.4);
        broker.book.clear();                                        // today's order book no longer has it

        bot.runFor(kit.account, at("2026-12-22T04:00:00Z"));

        assertThat(t.getExitPrice()).isEqualTo(780.0);
        assertThat(t.isExitPriceEstimated()).isTrue();
        assertThat(t.getNote()).contains("exit price taken as the stop");
    }

    @Test
    void aStopLossStuckBelowAGapIsCancelledAndSoldAtMarket() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 760);                                     // gapped below the GTT's 772.2 limit
        kit.signal("WAIT", 45, 0, 0);
        ZonedDateTime now = at("2026-12-21T05:30:00Z");
        broker.fire("GTT9", "GX", "open", 0, 0);
        broker.fillPrice = 759.5;

        bot.runFor(kit.account, now);

        verify(kit.angel).cancelOrder(kit.session, "NORMAL", "GX");
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitReason()).isEqualTo("STOP");
        assertThat(t.getExitPrice()).isEqualTo(759.5);
        assertThat(broker.held).isEqualTo(10);
    }

    @Test
    void noSellWhileTheStopLossCannotBeCancelled() {
        StockBotTrade t = kit.liveTrade();
        kit.quote("SBIN", 835);
        kit.signal("WAIT", 45, 0, 0);
        broker.gttCancelFails = true;

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getGttRuleId()).isEqualTo("GTT9");
        assertThat(broker.count("SELL")).isZero();
        assertThat(t.getNote()).contains("could not be cancelled");
    }

    // ── Races, restarts, instances ──────────────────────────

    @Test
    void aManualSellAndAScheduledExitAtTheSameMomentSellOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            setUp();
            StockBotTrade t = kit.liveTrade();
            kit.quote("SBIN", 835);                                 // the scheduled run wants to take profit too
            kit.signal("WAIT", 45, 0, 0);
            ZonedDateTime now = at("2026-12-21T05:30:00Z");
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            pool.submit(() -> { go.await(); try { bot.closeManually("u1", "L1"); } catch (IllegalStateException ignored) { } return null; });
            pool.submit(() -> { go.await(); bot.runLocked(kit.account, now, new HashMap<>()); return null; });
            go.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

            assertThat(broker.count("SELL")).as("round " + round).isLessThanOrEqualTo(1);
            assertThat(broker.held).as("round " + round).isGreaterThanOrEqualTo(10);   // never the user's shares
        }
    }

    @Test
    void theAtomicClaimLetsOnlyOneExitThroughEvenWithoutTheLock() throws Exception {
        for (int round = 0; round < 20; round++) {
            setUp();
            StockBotTrade t = kit.liveTrade();
            kit.quote("SBIN", 835);
            kit.signal("WAIT", 45, 0, 0);
            ZonedDateTime now = at("2026-12-21T05:30:00Z");
            StockBotService other = kit.newBot();
            other.setClock(kit.clock);
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            pool.submit(() -> { go.await(); bot.runFor(kit.account, now); return null; });
            pool.submit(() -> { go.await(); other.runFor(kit.account, now); return null; });
            go.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

            // Never two sells. With no lock at all the two may both step back; the claim is then
            // followed up a few minutes later, and the trade still ends up sold exactly once.
            assertThat(broker.count("SELL")).as("round " + round).isLessThanOrEqualTo(1);
            bot.runFor(kit.account, at("2026-12-21T05:34:00Z"));
            bot.runFor(kit.account, at("2026-12-21T05:39:00Z"));
            assertThat(broker.count("SELL")).as("round " + round).isEqualTo(1);
            assertThat(t.getStatus()).as("round " + round).isEqualTo(StockBotTrade.CLOSED);
        }
    }

    @Test
    void sellNowIsRefusedWhileTheBotHoldsTheLock() {
        kit.liveTrade();
        at("2026-12-21T05:30:00Z");
        kit.locks.held.put(StockBotService.lockKey("u1"), "another-instance");

        assertThatThrownBy(() -> bot.closeManually("u1", "L1")).hasMessageContaining("checking your trades");
        assertThat(broker.count("SELL")).isZero();
    }

    @Test
    void twoBackendInstancesBuyOnlyOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            setUp();
            wantSbin();
            ZonedDateTime now = at("2026-12-21T05:30:00Z");
            StockBotService second = kit.newBot();
            second.setClock(kit.clock);
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            pool.submit(() -> { go.await(); bot.runLocked(kit.account, now, new HashMap<>()); return null; });
            pool.submit(() -> { go.await(); second.runLocked(kit.account, now, new HashMap<>()); return null; });
            go.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

            assertThat(broker.count("BUY")).as("round " + round).isEqualTo(1);
        }
    }

    @Test
    void aRestartedBackendPicksUpAPendingBuy() {
        wantSbin();
        broker.buy = Place.ACCEPT_BUT_LOSE_REPLY;
        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));
        assertThat(only().getStatus()).isEqualTo(StockBotTrade.PENDING);

        StockBotService restarted = kit.newBot();                  // new process: no session, no memory
        restarted.setClock(kit.clock);
        kit.at("2026-12-21T05:35:00Z");
        restarted.setClock(kit.clock);
        restarted.runFor(kit.account, Instant.parse("2026-12-21T05:35:00Z").atZone(StockBotService.IST));

        assertThat(only().getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(broker.count("BUY")).isEqualTo(1);
    }

    @Test
    void aRestartAfterAnExitWasClaimedButBeforeTheSellGoesBackAndSellsOnce() {
        StockBotTrade t = kit.liveTrade();
        t.setStatus(StockBotTrade.CLOSING);                         // the app died right after the claim
        t.setExitReason("TARGET");
        kit.quote("SBIN", 835);
        kit.signal("WAIT", 45, 0, 0);

        bot.runFor(kit.account, at("2026-12-21T05:30:00Z"));      // reopens it
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        bot.runFor(kit.account, at("2026-12-21T05:35:00Z"));      // and sells it

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(broker.count("SELL")).isEqualTo(1);
    }

    // ── Kill switch ─────────────────────────────────────────

    @Test
    void theKillSwitchStopsNewBuysButKeepsManagingAnOpenTrade() {
        StockBotTrade t = kit.liveTrade();
        kit.favorites.add("INFY");
        kit.quote("INFY", 1500);
        kit.quote("SBIN", 835);                                     // SBIN at its target
        kit.signal("LONG", 90, 1400, 1600);
        at("2026-12-21T05:30:00Z");

        bot.halt("u1", "Something looks wrong");
        assertThat(kit.account.isBotEnabled()).isFalse();
        assertThat(kit.account.getHaltReason()).isEqualTo("Something looks wrong");

        bot.runScheduled();

        assertThat(broker.count("BUY")).isZero();                   // no new buys
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);  // the open trade still took its target
        assertThat(kit.account.getLastRunNote()).contains("Halted by the kill switch");

        bot.updateSettings("u1", new StockBotService.SettingsRequest(true, null, null, null, null, null, null, null, null));
        assertThat(kit.account.getHaltedAt()).isNull();
    }
}
