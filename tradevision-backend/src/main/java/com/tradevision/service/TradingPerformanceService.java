package com.tradevision.service;

import com.tradevision.model.BrokerCredential;
import com.tradevision.model.BrokerMode;
import com.tradevision.model.Position;
import com.tradevision.repository.PositionRepository;
import com.tradevision.service.broker.PaperBrokerAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * How the bot has actually done on one connection, from its closed positions: net profit after
 * fees, win rate, average win and loss, profit factor and the deepest fall from a peak. The
 * figures use each position's recorded realized P&L, which is already net of the entry and exit
 * fees the exchange (or the paper simulator) charged. A practice trade that carries no fee (the
 * testnet charges none, and older paper trades did not record theirs) has the usual one taken off
 * here, so practice results read like real ones. Returns are given as a percentage only for
 * PAPER connections, whose starting balance is known; a LIVE account's capital is not.
 */
@Service
@RequiredArgsConstructor
public class TradingPerformanceService {

    static final Set<String> CLOSED_STATUSES = Set.of("CLOSED", "CLOSED_UNVERIFIED_PNL", "NAKED_FLATTENED");
    static final Set<String> OPEN_STATUSES = Set.of("OPEN", "FLATTENING");

    /** Binance's standard spot fee, on each of the buy and the sale. */
    static final BigDecimal USUAL_FEE_RATE = new BigDecimal("0.001");

    private final PositionRepository positionRepo;
    private final BrokerCredentialService credentialService;

    public record EquityPoint(LocalDateTime time, BigDecimal cumulativePnl) {}

    public record Performance(
        BrokerMode mode,
        BigDecimal startingCapital,     // null when unknown (LIVE, TESTNET)
        LocalDateTime firstTradeAt,     // when the first counted position opened
        int closedTrades,
        int wins,
        int losses,
        double winRatePct,
        BigDecimal netPnl,              // after fees
        Double netReturnPct,            // netPnl / startingCapital; null without a starting capital
        BigDecimal avgWin,
        BigDecimal avgLoss,             // a positive number
        Double profitFactor,            // gross wins / gross losses; null when there is no loss yet
        BigDecimal expectancy,          // average net result per trade
        BigDecimal feesPaid,            // the fees taken off netPnl, known and estimated
        BigDecimal feesEstimated,       // the part of feesPaid no one charged: practice trades only
        BigDecimal maxDrawdown,         // deepest fall of cumulative net P&L from its peak, positive
        Double maxDrawdownPct,          // of the equity at that peak; null without a starting capital
        int longestLosingStreak,
        int openPositions,
        int unverifiedTrades,           // closed, but the P&L could not be fully verified
        int excludedTrades,             // closed with no recorded P&L, so not counted
        List<EquityPoint> equityCurve
    ) {}

    public Performance performance(String userId, String credentialId) {
        BrokerCredential credential = credentialService.ownedCredential(userId, credentialId); // throws if not this user's
        List<Position> closed = positionRepo.findByUserIdAndCredentialIdAndStatusIn(userId, credentialId, CLOSED_STATUSES);
        int open = (int) positionRepo.countByUserIdAndCredentialIdAndStatusIn(userId, credentialId, OPEN_STATUSES);
        BigDecimal capital = credential.getMode() == BrokerMode.PAPER ? PaperBrokerAdapter.STARTING_BALANCE_USDT : null;
        return summarize(credential.getMode(), capital, closed, open);
    }

    static Performance summarize(BrokerMode mode, BigDecimal capital, List<Position> closed, int openPositions) {
        List<Position> counted = closed.stream()
            .filter(p -> p.getRealizedPnlQuote() != null && p.getClosedAt() != null)
            .sorted(Comparator.comparing(Position::getClosedAt))
            .toList();
        int excluded = closed.size() - counted.size();
        int unverified = (int) counted.stream().filter(p -> "CLOSED_UNVERIFIED_PNL".equals(p.getStatus())).count();

        BigDecimal net = BigDecimal.ZERO, grossWin = BigDecimal.ZERO, grossLoss = BigDecimal.ZERO;
        BigDecimal fees = BigDecimal.ZERO, estimated = BigDecimal.ZERO;
        BigDecimal peak = BigDecimal.ZERO, maxDd = BigDecimal.ZERO;
        Double maxDdPct = capital != null ? 0.0 : null;
        int wins = 0, losses = 0, streak = 0, longestStreak = 0;
        List<EquityPoint> curve = new ArrayList<>();

        for (Position p : counted) {
            BigDecimal missingFee = missingFee(mode, p);
            estimated = estimated.add(missingFee);
            fees = fees.add(missingFee);
            BigDecimal pnl = p.getRealizedPnlQuote().subtract(missingFee);
            net = net.add(pnl);
            if (pnl.signum() > 0) {
                wins++;
                grossWin = grossWin.add(pnl);
                streak = 0;
            } else {
                losses++;
                grossLoss = grossLoss.add(pnl.negate());
                longestStreak = Math.max(longestStreak, ++streak);
            }
            if (p.getEntryFeeQuote() != null) fees = fees.add(p.getEntryFeeQuote());
            if (p.getExitFeeQuote() != null) fees = fees.add(p.getExitFeeQuote());

            peak = peak.max(net);
            BigDecimal drawdown = peak.subtract(net);
            if (drawdown.compareTo(maxDd) > 0) maxDd = drawdown;
            if (capital != null) {
                BigDecimal peakEquity = capital.add(peak);
                if (peakEquity.signum() > 0) maxDdPct = Math.max(maxDdPct, pct(drawdown, peakEquity));
            }
            curve.add(new EquityPoint(p.getClosedAt(), money(net)));
        }

        int n = counted.size();
        LocalDateTime first = counted.stream().map(Position::getOpenedAt).filter(Objects::nonNull)
            .min(Comparator.naturalOrder()).orElse(null);
        return new Performance(
            mode, capital, first, n, wins, losses,
            n == 0 ? 0 : round(wins * 100.0 / n),
            money(net),
            capital != null && capital.signum() > 0 ? pct(net, capital) : null,
            wins == 0 ? BigDecimal.ZERO : money(grossWin.divide(BigDecimal.valueOf(wins), 8, RoundingMode.HALF_UP)),
            losses == 0 ? BigDecimal.ZERO : money(grossLoss.divide(BigDecimal.valueOf(losses), 8, RoundingMode.HALF_UP)),
            grossLoss.signum() == 0 ? null : round(grossWin.divide(grossLoss, 8, RoundingMode.HALF_UP).doubleValue()),
            n == 0 ? BigDecimal.ZERO : money(net.divide(BigDecimal.valueOf(n), 8, RoundingMode.HALF_UP)),
            money(fees),
            money(estimated),
            money(maxDd),
            maxDdPct == null ? null : round(maxDdPct),
            longestStreak, openPositions, unverified, excluded, curve);
    }

    /**
     * The usual fee on each side of a closed practice trade that has none recorded; zero for a
     * live trade, whose result is what the exchange really charged.
     */
    static BigDecimal missingFee(BrokerMode mode, Position p) {
        if ((mode != BrokerMode.PAPER && mode != BrokerMode.TESTNET) || p.getClosedQuantity() == null) return BigDecimal.ZERO;
        return missingFee(p.getEntryFeeQuote(), p.getAvgEntryPrice(), p.getClosedQuantity())
            .add(missingFee(p.getExitFeeQuote(), p.getExitPrice(), p.getClosedQuantity()));
    }

    private static BigDecimal missingFee(BigDecimal recorded, BigDecimal price, BigDecimal quantity) {
        if (price == null || (recorded != null && recorded.signum() > 0)) return BigDecimal.ZERO;
        return price.multiply(quantity).multiply(USUAL_FEE_RATE);
    }

    private static double pct(BigDecimal part, BigDecimal whole) {
        return round(part.multiply(BigDecimal.valueOf(100)).divide(whole, 8, RoundingMode.HALF_UP).doubleValue());
    }

    private static BigDecimal money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
