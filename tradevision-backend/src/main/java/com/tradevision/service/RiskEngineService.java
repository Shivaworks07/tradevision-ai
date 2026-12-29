package com.tradevision.service;

import com.tradevision.model.Position;
import com.tradevision.model.RiskProfile;
import com.tradevision.repository.PositionRepository;
import com.tradevision.repository.RiskProfileRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * Every check here runs server-side, immediately before an order is placed — never just
 * suggested in the UI. Called from AutoTradeService for signal-triggered orders; the manual
 * test-order path (OrderExecutionService, TESTNET-only — see its own javadoc) deliberately does
 * NOT go through this, since it never places a LIVE order at all.
 *
 * Concurrency is counted from real open Position rows, not inferred from order history, which
 * could never tell an entry apart from its own exit.
 *
 * "What day is it" for the daily-loss-limit reset is resolved against an explicit, configured
 * zone (app.trading.day-zone, default UTC) rather than the JVM process's own ambient default.
 * Crypto spot markets have no single exchange trading-day boundary the way an equities exchange
 * does, so there's no one "correct" zone to hardcode — but an undeclared, ambient one is strictly
 * worse than a deliberately chosen, documented one: a container redeployed with a different TZ
 * environment variable would otherwise silently shift exactly when a live trading credential's
 * daily loss counter resets, with no code change and no record of why. UTC is a neutral,
 * DST-free default matching how this application already timestamps most other things.
 *
 * This explicit-zone handling is scoped deliberately to the one place in this codebase where
 * "which day" genuinely drives financial-safety behavior (the daily-loss-limit reset) — this
 * class's other, and this codebase's many other, plain event-timestamp LocalDateTime.now() usages
 * (calledAt, createdAt, updatedAt, resolvedAt, and similar) stay as LocalDateTime. Those aren't
 * day-boundary decisions, they're just "when did this happen," and every one of them is both
 * written and read back by this same single JVM (this application runs at replicas: 1), so they
 * stay internally self-consistent regardless of which zone the JVM happens to default to.
 */
@Service
@RequiredArgsConstructor
public class RiskEngineService {

    private final PositionRepository positionRepo;
    private final RiskProfileRepository riskProfileRepo;
    private final MongoTemplate mongoTemplate;
    private final com.tradevision.repository.OrderRepository orderRepo;
    private final com.tradevision.repository.BrokerCredentialRepository credentialRepo;
    private final UserAlerts alerts;

    // Explicit, overridable trading-day zone (see this class's own header comment), defaults to
    // UTC. Not final -- @Value is field-injected after construction, same pattern already
    // established elsewhere in this codebase (OtpUtil, EmailService, ProxyController).
    @org.springframework.beans.factory.annotation.Value("${app.trading.day-zone:UTC}")
    private String tradingDayZone;

    /**
     * The one place "what day is it" is actually decided, against an explicit, configured zone
     * instead of the JVM's ambient default (see this class's own header comment). Package-private
     * (not private) so it's directly unit-testable without needing to fake the system clock —
     * see RiskEngineServiceTest.
     */
    LocalDate today() {
        return LocalDate.now(java.time.ZoneId.of(tradingDayZone));
    }

    public record RiskCheckResult(boolean allowed, String reason) {
        public static RiskCheckResult ok() { return new RiskCheckResult(true, null); }
        public static RiskCheckResult reject(String reason) { return new RiskCheckResult(false, reason); }
    }

    public RiskCheckResult check(RiskProfile profile, String symbol, BigDecimal orderQuoteValue) {
        if (profile.isTradingHalted()) {
            return RiskCheckResult.reject("Kill switch is active for this credential" +
                (profile.getHaltReason() != null ? ": " + profile.getHaltReason() : "."));
        }

        resetDailyCounterIfNewDay(profile);

        if (profile.getDailyLossLimitQuote() != null && profile.getDailyLossLimitQuote().signum() > 0
                && profile.getDailyRealizedLossQuote() != null
                && profile.getDailyRealizedLossQuote().compareTo(profile.getDailyLossLimitQuote()) >= 0) {
            haltForDailyLoss(profile);
            tellDailyLossHalt(profile, profile.getDailyRealizedLossQuote());
            return RiskCheckResult.reject("Daily loss limit reached — auto-trading halted for today.");
        }

        if (profile.getMaxPositionQuoteAmount() != null && profile.getMaxPositionQuoteAmount().signum() > 0
                && orderQuoteValue.compareTo(profile.getMaxPositionQuoteAmount()) > 0) {
            return RiskCheckResult.reject("Order value " + orderQuoteValue + " exceeds max position size "
                + profile.getMaxPositionQuoteAmount());
        }

        // Caps new entry orders within a rolling 1-hour window — a cheap, read-based check, same
        // limitation as the concurrent-trades pre-filter below (not the atomicity-guaranteeing
        // gate for a genuine multi-instance race, just an early, honest rejection for an
        // obviously-over-limit signal). Counts OrderRepository rows, not TradeCallRecord signals
        // — deliberately: a signal that never actually resulted in an order placement (rejected
        // earlier in this same check, or by a symbol/confidence/direction filter before reaching
        // here) never should have counted against this limit in the first place.
        if (profile.getMaxOrdersPerHour() > 0) {
            long recentOrders = orderRepo.countByCredentialIdAndCreatedAtAfter(profile.getCredentialId(), LocalDateTime.now().minusHours(1));
            if (recentOrders >= profile.getMaxOrdersPerHour()) {
                return RiskCheckResult.reject("Order frequency limit reached: " + recentOrders + " orders in the last hour (limit "
                    + profile.getMaxOrdersPerHour() + ") — possible runaway entry behavior.");
            }
        }

        // This is a cheap, read-based pre-filter — fast, but NOT what prevents the multi-instance
        // race (two concurrent reads here could both pass before either writes). The
        // authoritative, atomicity-guaranteeing gate is PositionSlotReservationService.reserve(),
        // called by AutoTradeService right before order placement. This check exists purely to
        // reject obviously-over-limit signals early without spending a Mongo round-trip on the
        // atomic path every time.
        long openPositions = positionRepo.findByUserIdAndCredentialIdAndStatus(
            profile.getUserId(), profile.getCredentialId(), "OPEN").size();

        if (openPositions >= profile.getMaxConcurrentTrades()) {
            return RiskCheckResult.reject("Max concurrent open positions (" + profile.getMaxConcurrentTrades() + ") already reached.");
        }

        // Portfolio-level exposure across every open position on this credential, not just the
        // size of the one order being checked right now.
        //
        // A position can legitimately be status=OPEN with avgEntryPrice still null (entry
        // filled, price unverifiable, emergency flatten failed). quantity × avgEntryPrice would
        // NPE on that position. It still correctly counts toward the concurrent-trade check
        // above (that only needs quantity to exist, not price), but is excluded from the
        // dollar-exposure sums specifically — there's no honest way to value a position at an
        // unknown price, and guessing would be worse than undercounting it here (the position is
        // already halting new trades via tradingHalted regardless, so this isn't the only safety
        // net for it).
        List<Position> openPositionRows = positionRepo.findByUserIdAndCredentialIdAndStatus(
            profile.getUserId(), profile.getCredentialId(), "OPEN");
        List<Position> pricedPositionRows = openPositionRows.stream()
            .filter(p -> !p.isAvgEntryPriceUnverified() && p.getAvgEntryPrice() != null)
            .toList();

        if (profile.getMaxTotalExposureQuote() != null && profile.getMaxTotalExposureQuote().signum() > 0) {
            BigDecimal currentExposure = pricedPositionRows.stream()
                .map(p -> p.getQuantity().multiply(p.getAvgEntryPrice()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal projectedExposure = currentExposure.add(orderQuoteValue);
            if (projectedExposure.compareTo(profile.getMaxTotalExposureQuote()) > 0) {
                return RiskCheckResult.reject("This order would bring total open exposure to " + projectedExposure
                    + ", above the portfolio cap of " + profile.getMaxTotalExposureQuote());
            }
        }

        // Per-symbol cap on top of the total — stops one symbol eating the whole exposure
        // budget across several separate signals.
        if (profile.getMaxSymbolExposureQuote() != null && profile.getMaxSymbolExposureQuote().signum() > 0) {
            BigDecimal symbolExposure = pricedPositionRows.stream()
                .filter(p -> p.getSymbol().equalsIgnoreCase(symbol))
                .map(p -> p.getQuantity().multiply(p.getAvgEntryPrice()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal projectedSymbolExposure = symbolExposure.add(orderQuoteValue);
            if (projectedSymbolExposure.compareTo(profile.getMaxSymbolExposureQuote()) > 0) {
                return RiskCheckResult.reject("This order would bring " + symbol + " exposure to " + projectedSymbolExposure
                    + ", above the per-symbol cap of " + profile.getMaxSymbolExposureQuote());
            }
        }

        // User-defined correlation-group caps (see RiskProfile's own javadoc for the scope note
        // — this is a manual proxy, not computed correlation). Inert unless the user has
        // actually configured a group.
        //
        // This remains a plain read-then-compare, not the atomic reservation
        // ExposureReservationService gives total/symbol exposure above — doing that for an
        // arbitrary number of user-configured, possibly-overlapping groups is a larger piece of
        // work than this check's own simple cap enforcement.
        if (profile.getCorrelationGroups() != null) {
            for (var entry : profile.getCorrelationGroups().entrySet()) {
                String groupName = entry.getKey();
                var groupSymbols = entry.getValue();
                if (groupSymbols == null || !groupSymbols.contains(symbol)) continue;
                BigDecimal cap = profile.getCorrelationGroupCaps() != null ? profile.getCorrelationGroupCaps().get(groupName) : null;
                if (cap == null || cap.signum() <= 0) continue;

                BigDecimal groupExposure = pricedPositionRows.stream()
                    .filter(p -> groupSymbols.contains(p.getSymbol()))
                    .map(p -> p.getQuantity().multiply(p.getAvgEntryPrice()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
                BigDecimal projectedGroupExposure = groupExposure.add(orderQuoteValue);
                if (projectedGroupExposure.compareTo(cap) > 0) {
                    return RiskCheckResult.reject("This order would bring correlation group \"" + groupName + "\" exposure to "
                        + projectedGroupExposure + ", above its cap of " + cap);
                }
            }
        }

        return RiskCheckResult.ok();
    }

    /**
     * Called by PositionMonitorService when a signal-triggered position actually closes, using
     * real realized P&L.
     *
     * The daily-loss counter is updated via an atomic Mongo increment rather than a
     * read-modify-write, since the database itself serializes concurrent $inc operations on the
     * same document — the same guarantee PositionSlotReservationService relies on elsewhere.
     * Two concurrent losing exits incrementing a plain in-memory/read-then-write counter could
     * otherwise silently overwrite one another, understating the daily-loss counter that's
     * supposed to be the hard stop for this credential. consecutiveOrderFailures
     * (AutoTradeService) and peakEquityQuote (PositionMonitorService.checkDrawdown) use the same
     * atomic-increment/atomic-max pattern for the same reason.
     */

    // Spring Data's ad-hoc Update mapping stores a raw BigDecimal as a String unless converted to
    // Decimal128 here, even with @Field(targetType = FieldType.DECIMAL128) on the model field —
    // same root cause and fix as ExposureReservationService.toDecimal128. Skipping this
    // conversion produces a non-numeric value MongoDB's $inc rejects outright.
    private org.bson.types.Decimal128 toDecimal128(BigDecimal value) {
        return value == null ? null : new org.bson.types.Decimal128(value);
    }

    /** Halts trading when today's realised losses plus what open positions are currently losing reach the daily limit. */
    public void enforceDailyLoss(RiskProfile profile, BigDecimal openLossQuote) {
        BigDecimal limit = profile.getDailyLossLimitQuote();
        if (profile.isTradingHalted() || limit == null || limit.signum() <= 0) return;
        resetDailyCounterIfNewDay(profile);
        BigDecimal realized = profile.getDailyRealizedLossQuote() != null ? profile.getDailyRealizedLossQuote() : BigDecimal.ZERO;
        if (realized.add(openLossQuote).compareTo(limit) >= 0) {
            haltForDailyLoss(profile, "Daily loss limit reached on " + today() + " (realised " + realized.toPlainString()
                + " + open positions " + openLossQuote.toPlainString() + ", limit " + limit.toPlainString() + ")");
            tellDailyLossHalt(profile, realized.add(openLossQuote));
        }
    }

    public void recordRealizedLoss(RiskProfile profile, BigDecimal lossQuoteAmount) {
        if (lossQuoteAmount.signum() <= 0) return;

        LocalDate today = today();

        // Atomic day-rollover: only resets if the stored date isn't already today — conditioned
        // in the query itself, not read-then-compare-then-write.
        mongoTemplate.updateFirst(
            new Query(where("id").is(profile.getId()).and("dailyTrackedDate").ne(today)),
            new Update().set("dailyTrackedDate", today).set("dailyRealizedLossQuote", toDecimal128(BigDecimal.ZERO)),
            RiskProfile.class);

        // Atomic increment. returnNew gives back the authoritative POST-increment value — the
        // halt decision below is evaluated against what the database actually holds after this
        // specific increment landed, not a value that might already be stale.
        RiskProfile updated = mongoTemplate.findAndModify(
            new Query(where("id").is(profile.getId())),
            new Update().inc("dailyRealizedLossQuote", toDecimal128(lossQuoteAmount)),
            FindAndModifyOptions.options().returnNew(true),
            RiskProfile.class);
        if (updated == null) return; // profile no longer exists — nothing to record against

        // Keep the caller's in-memory object consistent, since some callers keep using `profile` afterward.
        profile.setDailyTrackedDate(updated.getDailyTrackedDate());
        profile.setDailyRealizedLossQuote(updated.getDailyRealizedLossQuote());

        if (updated.getDailyLossLimitQuote() != null && updated.getDailyLossLimitQuote().signum() > 0
                && updated.getDailyRealizedLossQuote().compareTo(updated.getDailyLossLimitQuote()) >= 0) {
            haltForDailyLoss(profile);
            // Another trade that closes at a loss after the bot has already stopped is not news.
            if (!updated.isTradingHalted()) tellDailyLossHalt(profile, updated.getDailyRealizedLossQuote());
        }
    }

    /**
     * Strategy-level consecutive-loss breaker: halts autonomous (SIGNAL-driven) trading once too
     * many signal-triggered trades in a row have lost money. See RiskProfile's own field
     * comments for exactly what triggerSource="SIGNAL" does and doesn't mean. Call once a
     * position's real outcome is known, for every closed position regardless of trigger source —
     * this method itself decides whether triggerSource makes it relevant, so callers don't need
     * their own SIGNAL/MANUAL branching before calling it.
     */
    public void recordAutoTradeOutcome(RiskProfile profile, String triggerSource, boolean isLoss) {
        if (!"SIGNAL".equalsIgnoreCase(triggerSource)) return; // the separate manual-order path never affects or resets this counter

        if (!isLoss) {
            // A win or break-even breaks the streak — atomic, unconditional reset.
            mongoTemplate.updateFirst(
                new Query(where("id").is(profile.getId())),
                new Update().set("consecutiveAutoTradeLosses", 0),
                RiskProfile.class);
            profile.setConsecutiveAutoTradeLosses(0);
            return;
        }

        RiskProfile updated = mongoTemplate.findAndModify(
            new Query(where("id").is(profile.getId())),
            new Update().inc("consecutiveAutoTradeLosses", 1),
            FindAndModifyOptions.options().returnNew(true),
            RiskProfile.class);
        if (updated == null) return; // profile no longer exists

        profile.setConsecutiveAutoTradeLosses(updated.getConsecutiveAutoTradeLosses());

        if (updated.getMaxConsecutiveAutoTradeLosses() > 0
                && updated.getConsecutiveAutoTradeLosses() >= updated.getMaxConsecutiveAutoTradeLosses()
                && !updated.isAutoTradeHalted()) {
            haltAutoTradeForConsecutiveLosses(profile, updated.getConsecutiveAutoTradeLosses());
        }
    }

    private void haltAutoTradeForConsecutiveLosses(RiskProfile profile, int lossCount) {
        profile.setAutoTradeHalted(true);
        profile.setAutoTradeHaltReason(lossCount + " bot trades in a row lost money. No new buys until you press Resume.");
        // Targeted $set, same reasoning as haltForDailyLoss — never a full-document save.
        mongoTemplate.updateFirst(
            new Query(where("id").is(profile.getId())),
            new Update().set("autoTradeHalted", true).set("autoTradeHaltReason", profile.getAutoTradeHaltReason()),
            RiskProfile.class);
        alerts.send(profile.getUserId(), "Crypto bot paused", lossCount + " trades in a row lost money on your " + accountName(profile)
            + " account, so the bot has stopped buying. It still looks after open trades. To let it buy again, "
            + "press Resume on the Bot Connection page.", "/app/broker", "bot-paused-" + profile.getCredentialId());
    }

    /** What the user calls the connection; plain "crypto" when it can't be looked up, so that the alert still goes out. */
    private String accountName(RiskProfile profile) {
        try {
            return credentialRepo.findById(profile.getCredentialId())
                .map(c -> "Binance " + c.getMode().name().toLowerCase(java.util.Locale.ROOT)).orElse("crypto");
        } catch (RuntimeException e) {
            return "crypto";
        }
    }

    private void resetDailyCounterIfNewDay(RiskProfile profile) {
        LocalDate today = today();
        if (!today.equals(profile.getDailyTrackedDate())) {
            // Only reset a row that still holds an earlier day. This profile object can be a
            // stale snapshot: if another thread has already recorded a loss for today
            // (recordRealizedLoss moves the row to today first), an unconditional reset would
            // erase that loss and let trading continue past the daily loss limit.
            var reset = mongoTemplate.updateFirst(
                new Query(where("id").is(profile.getId()).and("dailyTrackedDate").ne(today)),
                new Update().set("dailyTrackedDate", today).set("dailyRealizedLossQuote", toDecimal128(BigDecimal.ZERO)),
                RiskProfile.class);
            if (reset != null && reset.getMatchedCount() == 0) {
                RiskProfile current = mongoTemplate.findById(profile.getId(), RiskProfile.class);
                if (current != null && today.equals(current.getDailyTrackedDate())) {
                    profile.setDailyTrackedDate(today);
                    profile.setDailyRealizedLossQuote(current.getDailyRealizedLossQuote() != null
                        ? current.getDailyRealizedLossQuote() : BigDecimal.ZERO);
                    return;
                }
            }
            profile.setDailyTrackedDate(today);
            profile.setDailyRealizedLossQuote(BigDecimal.ZERO);
        }
    }

    private void haltForDailyLoss(RiskProfile profile) {
        haltForDailyLoss(profile, "Daily loss limit reached on " + today());
    }

    private void haltForDailyLoss(RiskProfile profile, String reason) {
        profile.setTradingHalted(true);
        profile.setHaltReason(reason);
        profile.setUpdatedAt(LocalDateTime.now());
        // Targeted $set on just these three fields, not a full-document save — avoids stomping
        // any other field a concurrent operation (e.g. the circuit breaker) might have changed
        // on this same profile between when it was loaded and now.
        mongoTemplate.updateFirst(
            new Query(where("id").is(profile.getId())),
            new Update().set("tradingHalted", true).inc("safetyStateVersion", 1).set("haltReason", profile.getHaltReason()).set("updatedAt", profile.getUpdatedAt()),
            RiskProfile.class);
    }

    private static final java.time.format.DateTimeFormatter DAY_TIME =
        java.time.format.DateTimeFormatter.ofPattern("d MMM, h:mm a", java.util.Locale.ENGLISH);

    /** Tells the user why the bot stopped. Without this, a halt with no trade open showed only on the page. */
    private void tellDailyLossHalt(RiskProfile profile, BigDecimal lost) {
        String nextDay = today().plusDays(1).atStartOfDay(java.time.ZoneId.of(tradingDayZone))
            .withZoneSameInstant(java.time.ZoneId.of("Asia/Kolkata")).format(DAY_TIME);
        alerts.send(profile.getUserId(), "Crypto bot stopped: daily loss limit",
            "Today's losses on your " + accountName(profile) + " account reached " + amount(lost) + ", and your daily limit is "
                + amount(profile.getDailyLossLimitQuote()) + ", so the bot has stopped buying. It still looks after open trades. "
                + "To let it buy again, press Resume on the Bot Connection page after " + nextDay
                + " (IST), when the count starts again. Resumed before that, it stops again at the next buy.",
            "/app/broker", "bot-daily-loss-" + profile.getCredentialId());
    }

    private static String amount(BigDecimal v) {
        return v.setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
