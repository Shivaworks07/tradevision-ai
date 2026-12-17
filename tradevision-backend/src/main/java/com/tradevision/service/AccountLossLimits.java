package com.tradevision.service;

import com.tradevision.model.BrokerCredential;
import com.tradevision.model.BrokerMode;
import com.tradevision.model.Order;
import com.tradevision.model.OrderStatus;
import com.tradevision.model.Position;
import com.tradevision.model.RiskProfile;
import com.tradevision.repository.BrokerCredentialRepository;
import com.tradevision.repository.PositionRepository;
import com.tradevision.repository.RiskProfileRepository;
import com.tradevision.service.broker.BrokerAdapter;
import com.tradevision.service.broker.dto.OcoOrderResult;
import com.tradevision.service.broker.dto.OcoStatusInfo;
import com.tradevision.service.broker.dto.OrderStatusInfo;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Halts a connection that reaches its daily loss or drawdown limit. Part of {@link PositionMonitorService}, whose collaborators it uses. */
final class AccountLossLimits {

    private final PositionMonitorService monitor;

    AccountLossLimits(PositionMonitorService monitor) {
        this.monitor = monitor;
    }

    /**
     * Checks mark-to-market drawdown against the configured limit and halts trading if breached.
     * Equity is free+locked quote-asset balance plus the current market value of every open
     * position on this credential — an underwater open position moves the drawdown number
     * immediately rather than only once it closes, which matters for a risk breaker meant to
     * catch trouble early.
     *
     * This assumes every open position's symbol quotes in the same asset as drawdownQuoteAsset
     * (e.g. every enabled symbol is a *USDT pair when drawdownQuoteAsset is USDT) — a position
     * quoted in a different asset would need a currency conversion this does not perform. This
     * is the same implicit assumption RiskEngineService's exposure caps already make when they
     * sum quantity × avgEntryPrice across positions without checking quote-asset consistency.
     * If any open position's current price can't be fetched, the whole check is skipped for
     * this cycle rather than computing equity from a partial position list, since a partial
     * number could understate or overstate drawdown depending on which position was excluded.
     *
     * This does not attempt full account valuation (non-bot holdings on this credential, other
     * assets genuinely part of the account's net worth) or deposit/withdrawal detection — both
     * would require classifying every balance change over time as either trading P&L or an
     * external capital flow, which this application has no infrastructure for (no
     * balance-history ledger, no deposit/withdrawal webhook or polling). Concretely: a deposit
     * into this account still raises peakEquityQuote as if it were trading profit, a withdrawal
     * can still trip the drawdown halt as if it were a trading loss, and peakEquityQuote is
     * never reset — these remain open gaps that would need capital-flow tracking to close.
     */
    // Package-private (not private) so PositionMonitorServiceTest can exercise this directly,
    // without standing up the whole reconcileCredential() call chain (order/OCO reconciliation,
    // symbol rules, etc.) just to test the drawdown math in isolation.
    void checkDailyLoss(BrokerCredential credential, BrokerAdapter adapter) {
        RiskProfile profile = monitor.riskProfileRepo.findByCredentialId(credential.getId()).orElse(null);
        if (profile == null || profile.isTradingHalted() || profile.getDailyLossLimitQuote() == null
                || profile.getDailyLossLimitQuote().signum() <= 0) return;

        BigDecimal openLoss = BigDecimal.ZERO;
        for (Position p : monitor.positionRepo.findByUserIdAndCredentialIdAndStatus(credential.getUserId(), credential.getId(), "OPEN")) {
            if (p.isAvgEntryPriceUnverified() || p.getAvgEntryPrice() == null) continue; // already flagged for manual review
            BigDecimal price;
            try {
                price = adapter.getCurrentPrice(p.getSymbol(), credential.getMode());
            } catch (Exception e) {
                // Same stance as the drawdown check: if the loss cannot be measured, stop new trades.
                String reason = "Daily loss check could not price open position " + p.getSymbol() + " (" + e.getMessage() + ").";
                monitor.atomicHaltProfile(profile, reason);
                monitor.incidentService.raiseCritical(profile.getUserId(), credential.getId(), p.getId(), null,
                    p.getSymbol(), "DAILY_LOSS_PRICING_UNAVAILABLE", reason);
                return;
            }
            BigDecimal fee = p.getEntryFeeQuote() != null ? p.getEntryFeeQuote() : BigDecimal.ZERO;
            BigDecimal pnl = price.subtract(p.getAvgEntryPrice()).multiply(p.getQuantity()).subtract(fee);
            if (pnl.signum() < 0) openLoss = openLoss.add(pnl.negate());
        }
        monitor.riskEngine.enforceDailyLoss(profile, openLoss);
    }

    void checkDrawdown(BrokerCredential credential, BrokerAdapter adapter) {
        Optional<RiskProfile> profileOpt = monitor.riskProfileRepo.findByCredentialId(credential.getId());
        if (profileOpt.isEmpty()) return;
        RiskProfile profile = profileOpt.get();
        if (profile.getMaxDrawdownPercent() <= 0 || profile.getDrawdownQuoteAsset() == null) return;

        String apiKey = monitor.credentialService.decrypt(credential, true);
        String apiSecret = monitor.credentialService.decrypt(credential, false);
        var balances = adapter.getBalance(apiKey, apiSecret, credential.getMode());
        // free+locked, not free alone: quote-asset locked in a resting LIMIT order, a pending
        // operation's margin/collateral leg, or reserved by the exchange for any other reason is
        // still this account's own money, just not currently free to spend. Treating it as zero
        // could both fabricate a drawdown breach that never really happened (funds "vanish" from
        // equity the moment they're locked, "reappear" when unlocked) and mask a genuine one
        // (real losses hiding behind funds never counted toward the peak to begin with).
        BigDecimal quoteBalance = balances.stream()
            .filter(b -> b.asset().equalsIgnoreCase(profile.getDrawdownQuoteAsset()))
            .map(b -> b.free().add(b.locked() != null ? b.locked() : BigDecimal.ZERO))
            .findFirst().orElse(null);
        if (quoteBalance == null) return;

        List<Position> openPositions = monitor.positionRepo.findByUserIdAndCredentialIdAndStatus(
            credential.getUserId(), credential.getId(), "OPEN");
        BigDecimal openPositionsMarketValue = BigDecimal.ZERO;
        for (Position p : openPositions) {
            try {
                BigDecimal currentPrice = adapter.getCurrentPrice(p.getSymbol(), credential.getMode());
                openPositionsMarketValue = openPositionsMarketValue.add(p.getQuantity().multiply(currentPrice));
            } catch (Exception e) {
                // Inability to price an open position is treated as a risk event, not a free
                // pass: halts new trading and raises an incident, rather than silently skipping
                // the entire drawdown check cycle. Drawdown protection must stay active during
                // exactly the kind of market-data disruption (an exchange outage, a network
                // partition) that also makes real losses more likely. Existing exchange-side
                // protection (OCO stop-loss/take-profit orders already placed on the exchange)
                // is left completely untouched, since those don't depend on this application
                // being able to price anything right now.
                monitor.log.error("Could not price open position {} ({}) for mark-to-market drawdown -- treating this as a risk event, "
                    + "not skipping the check: {}", p.getId(), p.getSymbol(), e.getMessage());
                String reason = "Drawdown check could not price open position " + p.getSymbol() + " (" + e.getMessage() + ") -- "
                    + "unable to calculate real current equity, so new autonomous trading is halted until pricing is confirmed "
                    + "working again. Existing exchange-side stop-loss/take-profit protection on open positions is unaffected.";
                monitor.atomicHaltProfile(profile, reason);
                monitor.credentialService.audit(profile.getUserId(), credential.getId(), credential.getBroker(), "DRAWDOWN_PRICING_FAILED_HALT", reason);
                monitor.incidentService.raiseCritical(profile.getUserId(), credential.getId(), p.getId(), null,
                    p.getSymbol(), "DRAWDOWN_PRICING_UNAVAILABLE", reason);
                return;
            }
        }
        BigDecimal currentEquity = quoteBalance.add(openPositionsMarketValue);

        // MongoDB's $max operator applies "update only if the new value is greater" atomically
        // in one step, avoiding the read-modify-write race a conditional query would have.
        monitor.mongoTemplate.updateFirst(
            new org.springframework.data.mongodb.core.query.Query(org.springframework.data.mongodb.core.query.Criteria.where("id").is(profile.getId())),
            new org.springframework.data.mongodb.core.query.Update().max("peakEquityQuote", currentEquity),
            RiskProfile.class);
        RiskProfile refreshed = monitor.mongoTemplate.findOne(
            new org.springframework.data.mongodb.core.query.Query(org.springframework.data.mongodb.core.query.Criteria.where("id").is(profile.getId())),
            RiskProfile.class);
        if (refreshed == null) return; // profile deleted concurrently — nothing further to check
        profile.setPeakEquityQuote(refreshed.getPeakEquityQuote());

        if (profile.getPeakEquityQuote() == null || currentEquity.compareTo(profile.getPeakEquityQuote()) >= 0) {
            return; // at or above peak — no drawdown to evaluate
        }

        BigDecimal peak = profile.getPeakEquityQuote();
        if (peak.signum() <= 0) return;
        double drawdownPct = peak.subtract(currentEquity).divide(peak, 6, java.math.RoundingMode.HALF_UP).doubleValue() * 100.0;

        if (drawdownPct >= profile.getMaxDrawdownPercent() && !profile.isTradingHalted()) {
            profile.setTradingHalted(true);
            profile.setHaltReason("Max drawdown reached: " + String.format("%.1f", drawdownPct)
                + "% below peak mark-to-market equity of " + peak + " " + profile.getDrawdownQuoteAsset()
                + " (limit " + profile.getMaxDrawdownPercent() + "%). Current: " + quoteBalance + " free+locked " + profile.getDrawdownQuoteAsset()
                + " + " + openPositionsMarketValue + " in open positions = " + currentEquity + ".");
            monitor.mongoTemplate.updateFirst(
                new org.springframework.data.mongodb.core.query.Query(org.springframework.data.mongodb.core.query.Criteria.where("id").is(profile.getId())),
                new org.springframework.data.mongodb.core.query.Update().set("tradingHalted", true).inc("safetyStateVersion", 1).set("haltReason", profile.getHaltReason()),
                RiskProfile.class);
            monitor.credentialService.audit(credential.getUserId(), credential.getId(), credential.getBroker(),
                "DRAWDOWN_HALT", profile.getHaltReason());
            monitor.incidentService.raiseCritical(credential.getUserId(), credential.getId(), null, null,
                null, "RISK_LIMIT_BREACH", profile.getHaltReason());
        }
    }
}
