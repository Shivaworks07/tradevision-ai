package com.tradevision.service;

import com.tradevision.model.BrokerCredential;
import com.tradevision.model.BrokerMode;
import com.tradevision.model.Position;
import com.tradevision.repository.PositionRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TradingPerformanceServiceTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 1, 10, 0);
    private static final BigDecimal CAPITAL = new BigDecimal("100000");

    private static Position closed(int day, String pnl, String entryFee, String exitFee) {
        Position p = new Position();
        p.setStatus("CLOSED");
        p.setOpenedAt(T0.plusDays(day));
        p.setClosedAt(T0.plusDays(day).plusHours(5));
        p.setRealizedPnlQuote(pnl == null ? null : new BigDecimal(pnl));
        p.setEntryFeeQuote(entryFee == null ? null : new BigDecimal(entryFee));
        p.setExitFeeQuote(exitFee == null ? null : new BigDecimal(exitFee));
        return p;
    }

    @Test
    void summarize_computesNetResultsInClosingOrder() {
        // Given out of order on purpose: the curve and streaks follow closing time.
        var trades = List.of(
            closed(3, "-200", "5", "5"),
            closed(0, "1000", "10", "10"),
            closed(1, "-500", "10", "10"),
            closed(2, "-300", "10", null),
            closed(4, "400", null, null));

        var r = TradingPerformanceService.summarize(BrokerMode.PAPER, CAPITAL, trades, 2);

        assertThat(r.closedTrades()).isEqualTo(5);
        assertThat(r.wins()).isEqualTo(2);
        assertThat(r.losses()).isEqualTo(3);
        assertThat(r.winRatePct()).isEqualTo(40.0);
        assertThat(r.netPnl()).isEqualByComparingTo("400");
        assertThat(r.netReturnPct()).isEqualTo(0.4);
        assertThat(r.avgWin()).isEqualByComparingTo("700");
        assertThat(r.avgLoss()).isEqualByComparingTo("333.33");
        assertThat(r.profitFactor()).isEqualTo(1.4);          // 1400 / 1000
        assertThat(r.expectancy()).isEqualByComparingTo("80");
        assertThat(r.feesPaid()).isEqualByComparingTo("60");
        // Peak +1000 after the first trade, then down to 0: a 1000 drawdown, 1000/101000 of equity.
        assertThat(r.maxDrawdown()).isEqualByComparingTo("1000");
        assertThat(r.maxDrawdownPct()).isEqualTo(0.99);
        assertThat(r.longestLosingStreak()).isEqualTo(3);
        assertThat(r.openPositions()).isEqualTo(2);
        assertThat(r.firstTradeAt()).isEqualTo(T0);
        assertThat(r.equityCurve()).extracting(p -> p.cumulativePnl().intValue())
            .containsExactly(1000, 500, 200, 0, 400);
    }

    @Test
    void summarize_countsUnverifiedAndSkipsTradesWithoutPnl() {
        Position unverified = closed(0, "-50", null, null);
        unverified.setStatus("CLOSED_UNVERIFIED_PNL");
        var r = TradingPerformanceService.summarize(BrokerMode.PAPER, CAPITAL,
            List.of(unverified, closed(1, null, null, null)), 0);

        assertThat(r.closedTrades()).isEqualTo(1);
        assertThat(r.unverifiedTrades()).isEqualTo(1);
        assertThat(r.excludedTrades()).isEqualTo(1);
        assertThat(r.profitFactor()).isEqualTo(0.0);       // no win: 0 / 50
        assertThat(r.losses()).isEqualTo(1);
    }

    @Test
    void summarize_withoutStartingCapital_givesNoPercentages() {
        var r = TradingPerformanceService.summarize(BrokerMode.LIVE, null, List.of(closed(0, "-10", null, null)), 0);
        assertThat(r.netReturnPct()).isNull();
        assertThat(r.maxDrawdownPct()).isNull();
        assertThat(r.maxDrawdown()).isEqualByComparingTo("10");
    }

    /** A trade with its prices and quantity, as every real closed position has. */
    private static Position priced(String pnl, String qty, String entry, String exit, String entryFee, String exitFee) {
        Position p = closed(0, pnl, entryFee, exitFee);
        p.setClosedQuantity(new BigDecimal(qty));
        p.setAvgEntryPrice(new BigDecimal(entry));
        p.setExitPrice(new BigDecimal(exit));
        return p;
    }

    @Test
    void practiceTradesThatWereChargedNoFeeHaveTheUsualOneTakenOff() {
        // The testnet's XRP trade: bought for 195.98, sold for 202.83, and a sale fee of zero.
        var xrp = priced("6.8445", "253.5", "0.7731", "0.8001", null, "0");

        var r = TradingPerformanceService.summarize(BrokerMode.TESTNET, null, List.of(xrp), 0);
        assertThat(r.netPnl()).isEqualByComparingTo("6.45");      // 6.8445 - 0.1% of 398.81
        assertThat(r.feesPaid()).isEqualByComparingTo("0.40");
        assertThat(r.feesEstimated()).isEqualByComparingTo("0.40");

        // A live trade's result is what the exchange really charged.
        var live = TradingPerformanceService.summarize(BrokerMode.LIVE, null, List.of(xrp), 0);
        assertThat(live.netPnl()).isEqualByComparingTo("6.84");
        assertThat(live.feesEstimated()).isEqualByComparingTo("0");
    }

    @Test
    void aFeeAlreadyRecordedIsNotTakenOffTwice() {
        // Bought before paper trades recorded their fee, sold after: only the buy's is missing.
        var half = priced("9.80", "2", "100", "105", null, "0.21");
        var both = priced("9.59", "2", "100", "105", "0.20", "0.21");

        assertThat(TradingPerformanceService.missingFee(BrokerMode.PAPER, half)).isEqualByComparingTo("0.2");
        assertThat(TradingPerformanceService.missingFee(BrokerMode.PAPER, both)).isEqualByComparingTo("0");
    }

    @Test
    void aWinSmallerThanTheFeeIsALoss() {
        var r = TradingPerformanceService.summarize(BrokerMode.TESTNET, null, List.of(priced("0.10", "1", "100", "100.10", null, "0")), 0);
        assertThat(r.wins()).isZero();
        assertThat(r.netPnl()).isEqualByComparingTo("-0.10");
    }

    @Test
    void summarize_noTrades_isAllZero() {
        var r = TradingPerformanceService.summarize(BrokerMode.PAPER, CAPITAL, List.of(), 0);
        assertThat(r.closedTrades()).isZero();
        assertThat(r.winRatePct()).isZero();
        assertThat(r.netPnl()).isEqualByComparingTo("0");
        assertThat(r.profitFactor()).isNull();
        assertThat(r.firstTradeAt()).isNull();
        assertThat(r.equityCurve()).isEmpty();
    }

    @Test
    void performance_paperUsesStartingBalance_andChecksOwnership() {
        var repo = mock(PositionRepository.class);
        var credentials = mock(BrokerCredentialService.class);
        var credential = new BrokerCredential();
        credential.setMode(BrokerMode.PAPER);
        when(credentials.ownedCredential("u1", "c1")).thenReturn(credential);
        when(repo.findByUserIdAndCredentialIdAndStatusIn(eq("u1"), eq("c1"), any())).thenReturn(List.of(closed(0, "250", null, null)));
        when(repo.countByUserIdAndCredentialIdAndStatusIn(eq("u1"), eq("c1"), any())).thenReturn(1L);

        var r = new TradingPerformanceService(repo, credentials).performance("u1", "c1");

        assertThat(r.startingCapital()).isEqualByComparingTo("100000");
        assertThat(r.netReturnPct()).isEqualTo(0.25);
        assertThat(r.openPositions()).isEqualTo(1);
        verify(repo).findByUserIdAndCredentialIdAndStatusIn("u1", "c1", TradingPerformanceService.CLOSED_STATUSES);

        when(credentials.ownedCredential("u2", "c1")).thenThrow(new IllegalArgumentException("No active broker credential"));
        assertThatThrownBy(() -> new TradingPerformanceService(repo, credentials).performance("u2", "c1"))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
