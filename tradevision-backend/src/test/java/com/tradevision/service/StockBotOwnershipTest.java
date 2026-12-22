package com.tradevision.service;

import com.tradevision.model.StockBotTrade;
import com.tradevision.model.StockBotTrade.Fill;
import com.tradevision.service.StockBotTestKit.Place;
import com.tradevision.service.angelone.AngelOneClient;
import com.tradevision.service.angelone.AngelOneException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the live stock bot may touch at Angel One, and when: never an order or share it cannot
 * prove is its own (R1, R2), nothing once its run lock is lost (R3), and never a second stop-loss
 * while the first may exist (R4). A fake Angel One; no real broker is called.
 */
class StockBotOwnershipTest {

    private static final String T0 = "2026-12-21T05:30:00Z", T5 = "2026-12-21T05:35:00Z",
        T10 = "2026-12-21T05:40:00Z", T15 = "2026-12-21T05:45:00Z", T20 = "2026-12-21T05:50:00Z";
    private static final Set<String> CHANGES = Set.of("placeDeliveryLimitOrder", "createStopLossGtt", "cancelGtt", "cancelOrder");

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

    private void run(String iso) { bot.runLocked(kit.account, at(iso), new HashMap<>()); }

    private void price(double p) { kit.quote("SBIN", p); kit.signal("WAIT", 45, 0, 0); }

    private void wantSbin() {
        kit.favorites.add("SBIN");
        kit.quote("SBIN", 800);
        kit.signal("LONG", 80, 780, 830);
        broker.held = 10;
    }

    private long changesSent() {
        return Mockito.mockingDetails(kit.angel).getInvocations().stream().filter(i -> CHANGES.contains(i.getMethod().getName())).count();
    }

    private static List<String> kinds(StockBotTrade t) { return t.getFills().stream().map(Fill::kind).toList(); }

    // ── R1: only the bot's own orders ───────────────────────

    @Test
    void theUsersOwnOpenSellIsNeverCancelledWhenTheStopLossCannotBe() {
        for (String tag : new String[] {"", "SOMEONEELSE"}) {
            setUp();
            StockBotTrade t = kit.liveTrade();
            price(835);
            broker.gttCancelFails = true;
            broker.book.put("U1", broker.order("U1", "open", "SELL", 3, 0, 0, tag, 840));

            run(T0);

            verify(kit.angel, never()).cancelOrder(any(), any(), anyString());
            assertThat(broker.book.get("U1").status()).isEqualTo("open");
            assertThat(broker.count("SELL")).isZero();
            assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
            assertThat(broker.gtts).containsKey("GTT9");
        }
    }

    @Test
    void ofTwoOpenSellsOnlyTheFiredStopLossOrderIsCancelled() {
        StockBotTrade t = kit.liveTrade();
        price(760);
        ZonedDateTime now = at(T0);
        broker.fire("GTT9", "GX", "open", 0, 0);
        broker.book.put("U1", broker.order("U1", "open", "SELL", 3, 0, 0, "", 765));   // same shares, the user's own price
        broker.fillPrice = 759.5;

        bot.runLocked(kit.account, now, new HashMap<>());

        verify(kit.angel).cancelOrder(kit.session, "NORMAL", "GX");
        verify(kit.angel, never()).cancelOrder(any(), any(), eq("U1"));
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
    }

    @Test
    void twoOrdersThatBothFitTheFiredStopLossAreNeverPickedBetween() {
        StockBotTrade t = kit.liveTrade();
        price(760);
        ZonedDateTime now = at(T0);
        broker.fire("GTT9", "GX", "open", 0, 0);
        broker.book.put("U1", broker.order("U1", "open", "SELL", 3, 0, 0, "", 772.2));

        bot.runLocked(kit.account, now, new HashMap<>());
        run(T5);
        run(T10);

        verify(kit.angel, never()).cancelOrder(any(), any(), anyString());
        assertThat(broker.count("SELL")).isZero();
        assertThat(t.isNeedsReview()).isTrue();
        verify(kit.alerts).needsCheck(any(), anyString());
    }

    @Test
    void theUsersIdenticalBuyIsNeverTakenForALostOne() {
        wantSbin();
        broker.buy = Place.LOSE_BEFORE_REACHING;
        run(T0);
        broker.book.put("U2", broker.order("U2", "open", "BUY", 6, 0, 0));

        run(T5);
        run(T15);

        StockBotTrade t = kit.store.get(0);
        assertThat(broker.book.get("U2").status()).isEqualTo("open");
        assertThat(t.getBuyOrderId()).isNull();
        assertThat(t.isNeedsReview()).isTrue();
        assertThat(t.getNote()).contains("without the bot's tag");
        assertThat(broker.count("BUY")).isEqualTo(1);
    }

    @Test
    void anEarlierSellOfTheSameTradeIsNeverTakenForALostNewOne() {
        StockBotTrade t = kit.liveTrade();
        price(835);
        broker.sell = Place.REJECT_LATER;
        run(T0);                                     // TVS0…: rejected
        broker.sell = Place.LOSE_BEFORE_REACHING;
        t.setExitAttempts(0);                        // as after "Mark checked"
        run(T5);

        run(T10);

        assertThat(t.getSellOrderTag()).startsWith("TVS1");
        assertThat(t.getSellOrderId()).isNull();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSING);   // still looking, not "rejected"
    }

    // ── R2: the bot's own fills ─────────────────────────────

    @Test
    void sellingYourOwnSharesLeavesTheBotsTradeAndStopLossAlone() {
        StockBotTrade t = kit.liveTrade();
        price(800);
        broker.held = 10;                            // the user sold 3 of their own 10
        broker.book.put("U3", broker.order("U3", "complete", "SELL", 3, 3, 805));

        run(T0);

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getQuantity()).isEqualTo(3);
        assertThat(t.getGttRuleId()).isEqualTo("GTT9");
        assertThat(broker.gtts).containsEntry("GTT9", 3);
        assertThat(t.getNote()).contains("3 SBIN shares were sold outside the bot; they count as your own");

        price(835);
        run(T5);
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(broker.held).isEqualTo(7);        // the bot sold exactly its own 3
    }

    @Test
    void buyingMoreByHandDoesNotHideThatTheStopLossSoldTheBotsShares() {
        StockBotTrade t = kit.liveTrade();
        price(790);
        ZonedDateTime now = at(T0);
        broker.fire("GTT9", "GX", "complete", 3, 779);
        broker.held += 3;                            // the user bought 3 by hand straight after
        broker.book.put("U4", broker.order("U4", "complete", "BUY", 3, 3, 778));

        bot.runLocked(kit.account, now, new HashMap<>());

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitReason()).isEqualTo("BROKER_STOP");
        assertThat(t.getExitPrice()).isEqualTo(779);
        assertThat(kinds(t)).containsExactly(Fill.BUY, Fill.STOP);
        assertThat(broker.count("SELL")).isZero();
        assertThat(broker.held).isEqualTo(13);
    }

    @Test
    void sharesSoldByHandDownToFewerThanTheBotsAreBookedAndTheirStopLossRemoved() {
        StockBotTrade t = kit.liveTrade();
        price(800);
        broker.held = 0;                             // the user sold everything, the bot's 3 included
        broker.book.put("U5", broker.order("U5", "complete", "SELL", 13, 13, 806));

        run(T0);

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitReason()).isEqualTo("MANUAL");
        assertThat(kinds(t)).containsExactly(Fill.BUY, Fill.HAND);
        assertThat(broker.gtts).isEmpty();           // nothing left that could sell shares bought later
    }

    @Test
    void someOfTheBotsSharesSoldByHandLeaveAStopLossForTheRestOnly() {
        StockBotTrade t = kit.liveTrade();
        price(800);
        broker.held = 2;
        broker.book.put("U5", broker.order("U5", "complete", "SELL", 11, 11, 806));

        run(T0);

        assertThat(t.getQuantity()).isEqualTo(2);
        assertThat(t.ownedByFills()).isEqualTo(2);
        assertThat(broker.gtts.values()).containsExactly(2);
    }

    @Test
    void missingSharesThatNoSellExplainsAreAskedAboutNotBooked() {
        StockBotTrade t = kit.liveTrade();
        price(800);
        broker.held = 0;

        run(T0);
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.isNeedsReview()).isFalse();     // Angel One may just be behind
        run(T5);
        run(T10);

        assertThat(t.isNeedsReview()).isTrue();
        assertThat(t.getSoldQuantity()).isZero();
        assertThat(broker.gtts).containsKey("GTT9");
    }

    @Test
    void aPassingGlitchInTheHoldingsChangesNothing() {
        StockBotTrade t = kit.liveTrade();
        price(800);
        broker.held = 0;
        run(T0);
        broker.held = 13;
        run(T5);

        assertThat(t.getMismatchSince()).isNull();
        assertThat(t.isNeedsReview()).isFalse();
        assertThat(t.getQuantity()).isEqualTo(3);
    }

    @Test
    void aPartlyFilledStopLossIsBookedOnceAndTheRestSoldAtTodaysPrice() {
        StockBotTrade t = kit.liveTrade();
        price(760);
        ZonedDateTime now = at(T0);
        broker.fire("GTT9", "GX", "open", 1, 772.2);
        broker.fillPrice = 759;

        bot.runLocked(kit.account, now, new HashMap<>());

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(kinds(t)).containsExactly(Fill.BUY, Fill.STOP, Fill.SELL);
        assertThat(t.getFills().get(2).shares()).isEqualTo(2);
        assertThat(t.getSoldQuantity()).isEqualTo(3);
        assertThat(broker.held).isEqualTo(10);
    }

    @Test
    void aSlowCancelOfTheStuckStopLossIsWaitedForBeforeSelling() {
        StockBotTrade t = kit.liveTrade();
        price(760);
        ZonedDateTime now = at(T0);
        broker.fire("GTT9", "GX", "open", 0, 0);
        Mockito.doNothing().when(kit.angel).cancelOrder(any(), any(), anyString());   // asked for, not done yet

        bot.runLocked(kit.account, now, new HashMap<>());
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSING);
        assertThat(broker.count("SELL")).isZero();

        broker.fire("GTT9", "GX", "complete", 3, 772.2);   // it filled after all
        run(T5);

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitReason()).isEqualTo("BROKER_STOP");
        assertThat(broker.count("SELL")).isZero();
        assertThat(broker.held).isEqualTo(10);
    }

    @Test
    void aStopLossFromYesterdayIsNotAssumedSoldWhenTheHoldingsDoNotShowIt() {
        StockBotTrade t = kit.liveTrade();
        price(760);
        at("2026-12-21T09:59:00Z");
        broker.fire("GTT9", "GX", "open", 0, 0);
        broker.book.clear();
        broker.book.put("U1", broker.order("U1", "open", "SELL", 3, 0, 0, "", 772.2));   // today's, the user's

        run("2026-12-22T04:00:00Z");
        run("2026-12-22T04:11:00Z");

        verify(kit.angel, never()).cancelOrder(any(), any(), anyString());
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.isNeedsReview()).isTrue();
    }

    @Test
    void sharesSoldWhileTheStopLossCannotBeReadAreNotCalledTheUsers() {
        StockBotTrade t = kit.liveTrade();
        price(800);
        ZonedDateTime now = at(T0);
        broker.fire("GTT9", "GX", "complete", 3, 779);   // the bot's 3 of 13
        broker.gttListDown = true;

        bot.runLocked(kit.account, now, new HashMap<>());
        assertThat(t.getNote()).doesNotContain("your own");
        broker.gttListDown = false;
        run(T5);

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitPrice()).isEqualTo(779);
    }

    @Test
    void aStopLossStatusTheBotDoesNotKnowIsAskedAbout() {
        StockBotTrade t = kit.liveTrade();
        price(835);
        at(T0);
        broker.rules.put("GTT9", broker.rule("GTT9", "TRIGGERED", 3, 780, 772.2));

        run(T0);
        run(T10);

        assertThat(t.isNeedsReview()).isTrue();
        assertThat(t.getNote()).contains("TRIGGERED");
        assertThat(changesSent()).isZero();
    }

    @Test
    void aRecordThatDoesNotAddUpStopsTheBot() {
        StockBotTrade t = kit.liveTrade();
        t.getFills().add(new Fill("O1", Fill.BUY, 5, 800, false, null));   // but quantity says 3
        price(835);

        run(T0);

        assertThat(t.isNeedsReview()).isTrue();
        assertThat(changesSent()).isZero();
    }

    // ── R3: the run lock ────────────────────────────────────

    /** Loses the lock at every possible moment of a run; from then on nothing may change at Angel One. */
    private void losingTheLockAtAnyMomentStopsEverything(Runnable world, String when) {
        for (int losesAt = 1; losesAt <= 12; losesAt++) {
            setUp();
            world.run();
            ZonedDateTime now = at(when);
            AtomicInteger asked = new AtomicInteger();
            long[] sentWhenLost = {-1};
            int lose = losesAt;
            bot.runFor(kit.account, now, new HashMap<>(), new StockBotOrders.Lease(() -> {
                if (asked.incrementAndGet() < lose) return true;
                if (sentWhenLost[0] < 0) sentWhenLost[0] = changesSent();
                return false;
            }, 1));
            if (sentWhenLost[0] < 0) return;   // the run needed fewer checks than this: every moment was tried
            assertThat(changesSent()).as("lock lost at check " + losesAt).isEqualTo(sentWhenLost[0]);
            assertThat(asked.get()).as("the run went on after losing the lock at check " + losesAt).isEqualTo(losesAt);
            assertThat(kit.account.getLastRunNote()).contains("another run took over");
        }
        throw new AssertionError("a run asked more than 12 times; raise the limit");
    }

    @Test
    void nothingIsSentAfterTheLockIsLostDuringABuy() {
        losingTheLockAtAnyMomentStopsEverything(this::wantSbin, T0);
    }

    @Test
    void nothingIsSentAfterTheLockIsLostDuringAnExit() {
        losingTheLockAtAnyMomentStopsEverything(() -> { kit.liveTrade(); price(835); }, T0);
    }

    @Test
    void nothingIsSentAfterTheLockIsLostWhileCancellingAStuckStopLoss() {
        losingTheLockAtAnyMomentStopsEverything(() -> { kit.liveTrade(); price(760); at(T0); broker.fire("GTT9", "GX", "open", 0, 0); }, T0);
    }

    @Test
    void nothingIsSentAfterTheLockIsLostWhileRestoringAStopLoss() {
        losingTheLockAtAnyMomentStopsEverything(() -> { kit.liveTrade(); price(835); broker.sell = Place.REJECT_LATER; }, T0);
    }

    @Test
    void nothingIsSentAfterTheLockIsLostWhileCancellingASlowSell() {
        losingTheLockAtAnyMomentStopsEverything(() -> {
            StockBotTrade t = kit.liveTrade();
            price(835);
            broker.sell = Place.STAY_OPEN;
            bot.runFor(kit.account, at(T0));
            t.setFence(0);
        }, T5);
    }

    @Test
    void aLeaseThatExpiresWhileTheStopLossIsBeingPlacedNeverLeavesTwo() {
        StockBotTrade t = kit.liveTrade();
        t.setGttRuleId(null);
        broker.gtts.clear();
        broker.rules.clear();
        price(800);
        ZonedDateTime now = at(T0);
        StockBotService other = kit.newBot();
        other.setClock(kit.clock);
        AtomicBoolean once = new AtomicBoolean();
        AtomicInteger next = new AtomicInteger();
        when(kit.angel.createStopLossGtt(any(), any(), anyInt(), any(BigDecimal.class), any(BigDecimal.class))).thenAnswer(i -> {
            // The first instance stalls inside this call; its lease runs out and the second one runs in full.
            if (once.compareAndSet(false, true)) {
                kit.locks.expire(StockBotService.lockKey("u1"));
                other.runLocked(kit.account, now, new HashMap<>());
            }
            String id = "N" + next.incrementAndGet();
            broker.gtts.put(id, 3);
            broker.rules.put(id, broker.rule(id, "NEW", 3, 780, 772.2));
            return id;
        });

        bot.runLocked(kit.account, now, new HashMap<>());
        assertThat(broker.gtts).hasSize(1);
        assertThat(t.getGttRuleId()).isNull();       // the first instance's save was refused: it had lost the lock

        kit.at(T5);
        other.setClock(kit.clock);
        other.runLocked(kit.account, Instant.parse(T5).atZone(StockBotService.IST), new HashMap<>());
        assertThat(broker.gtts).hasSize(1);
        assertThat(t.getGttRuleId()).isEqualTo("N1");   // found in Angel One's list and taken over
    }

    @Test
    void aLeaseThatExpiresWhileSellingIsRecoveredByAnotherInstanceWithoutASecondSell() {
        StockBotTrade t = kit.liveTrade();
        price(835);
        ZonedDateTime now = at(T0);
        StockBotService other = kit.newBot();
        other.setClock(kit.clock);
        AtomicBoolean once = new AtomicBoolean();
        when(kit.angel.placeDeliveryLimitOrder(any(), any(), eq("SELL"), anyInt(), any(), any())).thenAnswer(i -> {
            broker.placed.add("SELL 3");
            String tag = i.getArgument(5);
            if (once.compareAndSet(false, true)) {
                kit.locks.expire(StockBotService.lockKey("u1"));
                other.runLocked(kit.account, now, new HashMap<>());   // before the order shows in the book
            }
            broker.book.put("S1", broker.order("S1", "complete", "SELL", 3, 3, 834, tag));
            broker.held -= 3;
            return "S1";
        });

        bot.runLocked(kit.account, now, new HashMap<>());
        kit.at(T5);
        other.setClock(kit.clock);
        other.runLocked(kit.account, Instant.parse(T5).atZone(StockBotService.IST), new HashMap<>());

        assertThat(broker.count("SELL")).isEqualTo(1);
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getSoldQuantity()).isEqualTo(3);
        assertThat(broker.held).isEqualTo(10);
    }

    @Test
    void sellNowStopsWhenItsLeaseIsLost() {
        StockBotTrade t = kit.liveTrade();
        price(800);
        at(T0);
        when(kit.angel.heldQuantity(any(), anyString())).thenAnswer(i -> { kit.locks.expire(StockBotService.lockKey("u1")); return 13; });

        assertThatThrownBy(() -> bot.closeManually("u1", "L1")).hasMessageContaining("interrupted");

        assertThat(changesSent()).isZero();
        assertThat(t.getGttRuleId()).isEqualTo("GTT9");
    }

    @Test
    void aRunWhoseLeaseExpiredDoesNotReleaseTheNextHoldersLockInTheSameProcess() {
        kit.liveTrade();
        price(800);
        String key = StockBotService.lockKey("u1");
        ZonedDateTime now = at(T0);
        long[] next = {0};
        when(kit.angel.heldQuantity(any(), anyString())).thenAnswer(i -> {
            if (next[0] == 0) {
                kit.locks.expire(key);
                next[0] = kit.locks.tryAcquireWithDiagnosis(key, bot.instanceId, StockBotService.LOCK_LEASE).generation();   // "Sell now"
            }
            return 13;
        });

        bot.runLocked(kit.account, now, new HashMap<>());

        assertThat(kit.locks.renew(key, bot.instanceId, next[0], StockBotService.LOCK_LEASE)).isTrue();
    }

    // ── R4: a stop-loss with no clear answer ────────────────

    private StockBotTrade unprotected() {
        StockBotTrade t = kit.liveTrade();
        t.setGttRuleId(null);
        broker.gtts.clear();
        broker.rules.clear();
        price(800);
        return t;
    }

    @Test
    void aStopLossWhoseReplyWasLostIsFoundInAngelOnesListAndNeverPlacedTwice() {
        StockBotTrade t = unprotected();
        broker.gttReplyLost = true;
        run(T0);
        assertThat(t.getGttRuleId()).isNull();
        assertThat(t.getGttRequestedAt()).isNotNull();
        assertThat(t.isNeedsReview()).isFalse();

        broker.gttReplyLost = false;
        run(T5);

        assertThat(broker.gtts).hasSize(1);
        assertThat(broker.gtts).containsKey(t.getGttRuleId());
        assertThat(t.getGttRequestedAt()).isNull();
        verify(kit.angel, times(1)).createStopLossGtt(any(), any(), anyInt(), any(), any());
    }

    @Test
    void aStopLossThatNeverReachedAngelOneIsPlacedAgainOnlyOnceTheListHasHadTimeToShowIt() {
        StockBotTrade t = unprotected();
        broker.gttLostBeforeReaching = true;
        run(T0);
        broker.gttLostBeforeReaching = false;

        run(T5);
        assertThat(broker.gtts).isEmpty();
        run(T10);

        assertThat(broker.gtts).hasSize(1);
        assertThat(t.getGttRuleId()).isNotNull();
    }

    @Test
    void noSecondStopLossWhileTheListCannotBeReadAndTheUserIsAlerted() {
        StockBotTrade t = unprotected();
        broker.gttReplyLost = true;
        broker.gttListDown = true;
        run(T0);
        broker.gttReplyLost = false;

        run(T5);
        run(T10);

        assertThat(broker.gtts).hasSize(1);
        assertThat(t.isNeedsReview()).isTrue();
        verify(kit.alerts).needsCheck(any(), anyString());
    }

    @Test
    void markCheckedChecksAngelOnesListBeforePlacingAStopLoss() {
        StockBotTrade t = unprotected();
        broker.gttReplyLost = true;
        broker.gttListDown = true;
        run(T0);
        run(T10);
        assertThat(t.isNeedsReview()).isTrue();
        broker.gttReplyLost = false;
        broker.gttListDown = false;

        at(T15);
        bot.markChecked("u1", "L1");
        run(T15);

        assertThat(broker.gtts).hasSize(1).containsKey(t.getGttRuleId());
    }

    @Test
    void aStopLossAngelOneListsWithoutAnIdIsLeftInPlaceAndTheUserToldWhatToDo() {
        StockBotTrade t = unprotected();
        broker.gttReplyLost = true;
        broker.gttListHasNoIds = true;                // the documented reply shows no id
        run(T0);
        broker.gttReplyLost = false;
        run(T5);

        assertThat(broker.gtts).hasSize(1);
        assertThat(t.isNeedsReview()).isTrue();
        assertThat(t.getNote()).contains("is in place").contains("Delete it").contains("Mark checked");

        broker.gtts.clear();                          // the user deletes it and presses Mark checked
        broker.rules.clear();
        at(T15);
        bot.markChecked("u1", "L1");
        run(T15);
        assertThat(broker.gtts).hasSize(1).containsKey(t.getGttRuleId());
        assertThat(t.isNeedsReview()).isFalse();
    }

    @Test
    void theUsersOwnDifferentStopLossRulesAreNotTakenForTheBots() {
        StockBotTrade t = unprotected();
        at(T0);
        broker.rules.put("U1", broker.rule("U1", "NEW", 10, 780, 772.2));   // other shares
        broker.rules.put("U2", broker.rule("U2", "NEW", 3, 775, 770));      // other prices
        broker.gttLostBeforeReaching = true;
        run(T0);
        broker.gttLostBeforeReaching = false;
        run(T10);

        assertThat(t.getGttRuleId()).isNotNull().isNotIn("U1", "U2");
        assertThat(broker.rules.get("U1").status()).isEqualTo("NEW");
    }

    @Test
    void sharesAreNotSoldWhileAnUnseenStopLossMayExist() {
        StockBotTrade t = unprotected();
        broker.gttReplyLost = true;
        broker.gttListDown = true;
        run(T0);
        price(835);
        run(T5);
        assertThat(broker.count("SELL")).isZero();
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        assertThat(t.getExitAttempts()).isZero();

        broker.gttListDown = false;
        run("2026-12-21T05:38:00Z");

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);   // found it, cancelled it, sold once
        assertThat(broker.gtts).isEmpty();
        assertThat(broker.count("SELL")).isEqualTo(1);
    }

    @Test
    void aStopLossDeletedAtAngelOneIsPlacedAgain() {
        StockBotTrade t = kit.liveTrade();
        price(800);
        at(T0);
        broker.gtts.clear();
        broker.rules.put("GTT9", broker.rule("GTT9", "CANCELLED", 3, 780, 772.2));

        run(T0);

        assertThat(t.getGttRuleId()).isNotNull().isNotEqualTo("GTT9");
        assertThat(broker.gtts).hasSize(1);
    }

    @Test
    void aFlaggedTradeBelowItsStopLossAlertsTheUserOnceADayAndIsNotSold() {
        StockBotTrade t = kit.liveTrade();
        t.setNeedsReview(true);
        price(700);

        run(T0);
        run(T5);
        verify(kit.alerts, times(1)).belowStop(any(), anyDouble());
        assertThat(broker.count("SELL")).isZero();

        run("2026-12-22T05:30:00Z");
        verify(kit.alerts, times(2)).belowStop(any(), anyDouble());
        assertThat(t.isNeedsReview()).isTrue();
    }

    @Test
    void theBotStillExitsWhenOnlyTheRuleLookupIsDown() {
        StockBotTrade t = kit.liveTrade();
        price(835);
        broker.gttListDown = true;                    // cancelling still works, which proves the rule had not fired

        run(T0);

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(broker.gtts).isEmpty();
    }

    @Test
    void anUnreadablePriceStillLeavesTheTradeProtected() {
        StockBotTrade t = unprotected();
        when(kit.angel.ltp(any(), anyString(), anyString())).thenThrow(new AngelOneException(AngelOneClient.UNREACHABLE, "", false, true));

        run(T0);

        assertThat(t.getGttRuleId()).isNotNull();
    }

    // ── Changes the user makes while a run is under way ─────

    @Test
    void theKillSwitchPressedDuringARunStopsItsBuysAndIsNotUndoneWhenTheRunEnds() {
        wantSbin();
        // Pressed while the run is reading prices.
        when(kit.engine.analyze(any(List.class))).thenAnswer(i -> {
            bot.halt("u1", "Stop now");
            return new ServerSignalEngine.Signal("LONG", "BUY", 80, 0, 780, 830, 846, 863, 0, 0, 0);
        });
        ZonedDateTime now = at(T0);

        bot.runLocked(kit.account(), now, new HashMap<>());

        assertThat(broker.count("BUY")).isZero();
        assertThat(kit.account.isBotEnabled()).isFalse();
        assertThat(kit.account.getHaltReason()).isEqualTo("Stop now");
        assertThat(kit.account.getLastRunAt()).isNotNull();
        assertThat(kit.account.getLastRunNote()).contains("Halted by the kill switch");
    }

    @Test
    void settingsChangedDuringARunAreKept() {
        price(800);
        kit.favorites.add("SBIN");
        when(kit.engine.analyze(any(List.class))).thenAnswer(i -> {
            bot.updateSettings("u1", new StockBotService.SettingsRequest(null, false, 9000.0, null, null, null, null, null, null));
            return new ServerSignalEngine.Signal("WAIT", "NEUTRAL", 45, 0, 0, 0, 0, 0, 0, 0, 0);
        });
        ZonedDateTime now = at(T0);

        bot.runLocked(kit.account(), now, new HashMap<>());

        assertThat(kit.account.getMaxPerTradeInr()).isEqualTo(9000);
        assertThat(kit.account.isLive()).isFalse();
    }

    @Test
    void aRefusedSignInStillPausesTheBot() {
        wantSbin();
        when(kit.angel.login(any(), any(), any(), any())).thenThrow(new AngelOneException("Invalid PIN", "AB1007", false));

        bot.runLocked(kit.account(), at(T0), new HashMap<>());

        assertThat(kit.account.isBotEnabled()).isFalse();
        assertThat(kit.account.getLastError()).contains("Invalid PIN").contains("paused");
    }
}
