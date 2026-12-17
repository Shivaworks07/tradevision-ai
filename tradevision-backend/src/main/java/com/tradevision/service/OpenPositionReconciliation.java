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

/** Brings each open position in line with its exchange orders: filled, partly filled, cancelled or unprotected exits. Part of {@link PositionMonitorService}, whose collaborators it uses. */
final class OpenPositionReconciliation {

    private final PositionMonitorService monitor;

    OpenPositionReconciliation(PositionMonitorService monitor) {
        this.monitor = monitor;
    }

    /**
     * Reconciles every open position for a credential against real broker state. This method's
     * loop makes one network-bound exchange call per position (getOcoStatus, or getOrderStatus
     * for an unprotected one), so the reconciliation lock is renewed before every position
     * rather than only once at the start — a credential with many open positions, or even a
     * handful of slow exchange responses, could otherwise exhaust the lease entirely mid-loop,
     * letting a second instance acquire what it believes is a fresh lock on the same credential
     * while this one is still working through the rest of the list. The per-iteration renewal
     * cost (a cheap, local Mongo update) is negligible against the dominant per-iteration cost
     * (the real exchange call), so there's no real trade-off in renewing this often. A lost
     * renewal stops the rest of this loop, the same "stop rather than continue mutating without
     * exclusive ownership confirmed" principle applied throughout this class's reconciliation
     * pass.
     */
    void reconcileOpenPositions(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        // Reconciles every open position, not just ones with an OCO — a position with no OCO,
        // either intentionally unprotected or the survivor of a failed emergency-flatten, is
        // exactly the one that most needs checking.
        List<Position> openPositions = monitor.positionRepo.findByCredentialIdAndStatus(credential.getId(), "OPEN");
        if (openPositions.isEmpty()) return;

        String apiKey = monitor.credentialService.decrypt(credential, true);
        String apiSecret = monitor.credentialService.decrypt(credential, false);
        Optional<RiskProfile> profileOpt = monitor.riskProfileRepo.findByCredentialId(credential.getId());

        for (Position position : openPositions) {
            if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                monitor.log.warn("Could not renew reconciliation lock for credential {} mid-loop in reconcileOpenPositions (before position {}) "
                    + "-- another instance may now own this lock. Stopping the rest of this loop rather than continuing to mutate shared "
                    + "state without exclusive ownership confirmed.", credential.getId(), position.getId());
                return;
            }
            try {
                if (position.getOcoOrderListId() != null) {
                    monitor.reconcileOcoProtectedPosition(credential, adapter, apiKey, apiSecret, position, profileOpt, lockGeneration);
                } else {
                    monitor.reconcileUnprotectedPosition(credential, adapter, apiKey, apiSecret, position, lockGeneration);
                }
            } catch (Exception e) {
                monitor.log.warn("Could not reconcile position {}: {}", position.getId(), e.getMessage());
            }
        }
    }

    // Package-private (not private) so PositionMonitorServiceTest can exercise this directly —
    // money-consequential logic (TP/SL/partial-exit P&L and fill-ledger recording) deserves a
    // focused test without standing up the whole reconcileCredential() chain.
    /**
     * Called whenever the exit OCO list is not (yet) ALL_DONE. The overwhelmingly common reason
     * is completely normal: neither leg has triggered, price is between TP and SL, nothing to
     * do. This only takes action for one specific abnormal case: the STOP_LOSS_LIMIT leg has
     * genuinely triggered (current market price is at or below the recorded stop trigger) but
     * the leg itself is still sitting NEW/PARTIALLY_FILLED, never FILLED — meaning the resting
     * SELL LIMIT (placed at stopTrigger x (1 - the configurable stopLossLimitGapPercent gap) is
     * above a market that kept moving down through it and simply isn't filling. The broker's OCO
     * leg status has no separate "triggered" state to read directly (a triggered stop-limit
     * still reports NEW, same as before it triggered), so comparing live price against the
     * recorded trigger is the only signal available without extra API surface.
     *
     * The response is exactly emergencyFlatten's existing behavior: it checks whether the OCO
     * is still active, cancels it if so, then market-sells whatever is actually held, rather
     * than leaving the position sitting here on every pass re-reading the same stuck EXECUTING
     * status indefinitely.
     */
    void handleStopTriggeredButUnfilled(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret,
                                                  Position position, OcoStatusInfo ocoStatus, long lockGeneration) {
        OcoStatusInfo.Leg stopLeg = ocoStatus.legs().stream()
            .filter(l -> l.type() != null && l.type().toUpperCase().contains("STOP"))
            .findFirst().orElse(null);
        if (stopLeg == null || "FILLED".equalsIgnoreCase(stopLeg.status())) return; // can't identify it, or it already filled -- next pass's ALL_DONE branch (or ongoing EXECUTING) handles it correctly either way

        var entryOrderOpt = position.getEntryOrderId() != null ? monitor.omsOrderRepo.findByCredentialIdAndSymbolAndBrokerOrderId(position.getCredentialId(), position.getSymbol(), position.getEntryOrderId()) : Optional.<Order>empty();
        String blindKey = position.getId() != null ? position.getId() : String.valueOf(position.getOcoOrderListId()); // ConcurrentHashMap sets reject null keys
        if (entryOrderOpt.isEmpty() || entryOrderOpt.get().getStopLossTriggerPrice() == null) {
            // No recorded stop trigger means this watchdog is blind for this position: a stop-limit that
            // triggers but never fills (gap/fast move) would sit here forever with no flatten. That must
            // never be silent -- raise one CRITICAL incident per position (not one per 10s tick) so a
            // human knows this position's stuck-stop protection is not being monitored.
            if (monitor.stopWatchdogBlindPositions.add(blindKey)) {
                monitor.incidentService.raiseCritical(position.getUserId(), credential.getId(), position.getId(), position.getEntryOrderId(),
                    position.getSymbol(), "STOP_WATCHDOG_BLIND",
                    "Cannot monitor " + position.getSymbol() + " for a triggered-but-unfilled stop-limit: no recorded stop trigger price "
                        + (entryOrderOpt.isEmpty() ? "(entry order record not found)" : "(entry order has no stopLossTriggerPrice)")
                        + ". If the stop triggers and does not fill, the automated emergency flatten will NOT fire for this position. "
                        + "Verify its OCO on the exchange manually.");
            }
            return;
        }
        monitor.stopWatchdogBlindPositions.remove(blindKey); // trigger is known again -- allow a future blind spell to alert afresh

        BigDecimal currentPrice;
        try {
            currentPrice = adapter.getCurrentPrice(position.getSymbol(), credential.getMode());
        } catch (Exception e) {
            monitor.log.warn("Could not fetch current price for {} while checking for a stuck-triggered stop leg on position {} (will retry next pass): {}",
                position.getSymbol(), position.getId(), e.getMessage());
            return;
        }
        ProtectionOrders.recordPeak(monitor.mongoTemplate, position, currentPrice);
        BigDecimal stopTrigger = entryOrderOpt.get().getStopLossTriggerPrice();
        if (position.getLockedStopPrice() != null) stopTrigger = stopTrigger.max(position.getLockedStopPrice());
        if (currentPrice.compareTo(stopTrigger) > 0) return; // price is still above the stop trigger -- hasn't triggered, this is the normal resting-OCO case

        if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
            monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before flattening a stuck-triggered stop on position {} "
                + "-- another instance may now own this lock. Aborting before mutating.", credential.getId(), position.getId());
            return;
        }
        String reason = "Stop-loss leg on " + position.getSymbol() + " appears triggered (current price " + currentPrice
            + " is at or below the recorded stop trigger " + stopTrigger + ") but has not filled (leg status " + stopLeg.status()
            + ") -- the resting stop-limit order is likely above a market that gapped or moved fast through it. Cancelling the stuck "
            + "OCO and flattening at market rather than leaving this position falling with no real protection.";
        monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "OCO_STOP_TRIGGERED_UNFILLED", reason);
        monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position, reason);
    }

    void reconcileOcoProtectedPosition(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret,
                                                Position position, Optional<RiskProfile> profileOpt, long lockGeneration) {
        OcoStatusInfo ocoStatus = adapter.getOcoStatus(apiKey, apiSecret, credential.getMode(), position.getOcoOrderListId());
        // A triggered-but-unfilled stop leg sits in the same non-ALL_DONE state as a normal,
        // still-resting OCO (a fast move through stopLimit leaves the resting SELL LIMIT above
        // the market, never filling, list stuck EXECUTING), so this specific condition is
        // detected and acted on here rather than treating every non-ALL_DONE list as "still
        // protected, nothing to do."
        if (!"ALL_DONE".equalsIgnoreCase(ocoStatus.listStatus())) {
            monitor.handleStopTriggeredButUnfilled(credential, adapter, apiKey, apiSecret, position, ocoStatus, lockGeneration);
            return;
        }

        // PARTIALLY_FILLED legs are treated the same as FILLED here (e.g. a leg that expired
        // mid-fill), since the existing exitQty-based partial-close logic a few lines below
        // (filledLeg.executedQty()) already handles "sold less than the full position"
        // correctly — an ALL_DONE list whose stop leg is only PARTIALLY_FILLED must not fall
        // through to handleOcoAllDoneWithNoFill as if nothing sold.
        OcoStatusInfo.Leg filledLeg = ocoStatus.legs().stream()
            .filter(l -> "FILLED".equalsIgnoreCase(l.status()) || "PARTIALLY_FILLED".equalsIgnoreCase(l.status()))
            .findFirst().orElse(null);

        // ALL_DONE only means the order list finished — both legs could be CANCELED with
        // nothing ever sold, including as a result of this application's own cancelOco() calls
        // from syncPositionQuantityIfMismatched/reprotection, not just an external actor. That
        // is fundamentally different from "a leg filled but its price couldn't be verified"
        // (below), which really did sell something.
        // Never assume closed here — verify against the actual base-asset balance first, the
        // same check reconcileUnprotectedPosition already uses.
        if (filledLeg == null) {
            monitor.handleOcoAllDoneWithNoFill(credential, adapter, apiKey, apiSecret, position, lockGeneration);
            return;
        }

        if (filledLeg.price() == null || filledLeg.price().signum() <= 0) {
            // Does not default to entry price here, since that would fabricate a P&L of exactly
            // 0 for a position that may well have lost money. A leg genuinely was reported
            // FILLED here (unlike the null-filledLeg case above, handled separately), so
            // something really did sell, we just can't price it. Marking this closed-unverified
            // is correct: the position is gone, only the P&L is unknown.
            // Captured before atomicCloseUnverifiedPnl mutates position.quantity to zero, so the
            // risk-impact estimate below is against the real, pre-close size — see
            // recordUnverifiedCloseRiskImpact's own javadoc.
            BigDecimal originalQuantity = position.getQuantity();
            monitor.atomicCloseUnverifiedPnl(position);
            monitor.releaseSlotForClosedPosition(position); // no longer open — free the slot regardless of P&L uncertainty
            monitor.releaseExposureForClosedPosition(position);
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "POSITION_CLOSE_UNVERIFIED",
                "OCO " + position.getOcoOrderListId() + " on " + position.getSymbol() + " reports a filled leg but its price "
                    + "could not be resolved — P&L NOT recorded, needs manual reconciliation against Binance's trade history.");
            monitor.recordUnverifiedCloseRiskImpact(position, profileOpt, null, originalQuantity, "OCO leg filled, price unresolved");
            return;
        }

        String closeReason = filledLeg.type() != null && filledLeg.type().toUpperCase().contains("STOP") ? "STOP_LOSS" : "TAKE_PROFIT";

        // Always uses the leg's own confirmed executedQty rather than the full position size,
        // and only fully closes the position when that quantity actually covers it all — if the
        // exchange only filled part of the exit order, the position must stay open with the
        // remainder reprotected, not be marked closed while real coins remain on the exchange.
        BigDecimal exitQty = filledLeg.executedQty();
        if (exitQty == null || exitQty.signum() <= 0) {
            // Price is known here (filledLeg.price(), already validated above the closeReason
            // line), only the quantity is unresolved — captured before mutation, same reasoning
            // as the price-unresolved branch above.
            BigDecimal originalQuantity = position.getQuantity();
            monitor.atomicCloseUnverifiedPnl(position);
            monitor.releaseSlotForClosedPosition(position);
            monitor.releaseExposureForClosedPosition(position);
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "POSITION_CLOSE_UNVERIFIED",
                "OCO leg on " + position.getSymbol() + " reports FILLED but no confirmed executed quantity — P&L NOT recorded, "
                    + "needs manual reconciliation against Binance's actual trade history.");
            monitor.recordUnverifiedCloseRiskImpact(position, profileOpt, filledLeg.price(), originalQuantity, "OCO leg filled, quantity unresolved");
            return;
        }

        BigDecimal exitFee = null;
        try {
            var rules = adapter.getSymbolRules(position.getSymbol(), credential.getMode());
            List<com.tradevision.service.broker.dto.Fill> exitFills = adapter.getFillsForOrder(apiKey, apiSecret, credential.getMode(), position.getSymbol(), filledLeg.orderId());
            exitFee = monitor.positionSafetyService.sumCommissionInQuoteAsset(exitFills, rules.quoteAsset());
            // This one method already handles TP, SL, and partial exits together, making it the
            // natural single point to record all three to the fill ledger. Uses the broker's own
            // order id (filledLeg.orderId()) as the ledger reference rather than an OMS Order.id,
            // since this OCO/exit path is not OMS-driven and has no OMS order to reference —
            // still a real, meaningful identifier, just a different kind than the entry-order
            // path uses. position.getId() is the consistent cross-reference across every fill
            // type (see FillRecord's own javadoc).
            var recorded = monitor.fillLedgerService.recordFills(filledLeg.orderId(), position.getId(), position.getUserId(), position.getCredentialId(),
                position.getSymbol(), "SELL", rules.quoteAsset(), exitFills, exitQty, filledLeg.price());
            // Only ever set to true, never back to false — a historical gap doesn't get
            // retroactively fixed by a later, successful recording. See
            // Position.ledgerRecordingIncomplete's own javadoc.
            int expectedFillRecords = (exitFills != null && !exitFills.isEmpty()) ? exitFills.size()
                : (exitQty != null && exitQty.signum() > 0 ? 1 : 0);
            if (recorded.size() < expectedFillRecords) {
                position.setLedgerRecordingIncomplete(true);
                // The exit fill genuinely happened on the exchange (exitQty/filledLeg.price()
                // are already confirmed), so the position's close/reduction still proceeds
                // normally below; what changes is that further automated trading halts until a
                // human investigates why this ledger write failed.
                String reason = "Fill ledger recording failed for an OCO exit on " + position.getSymbol()
                    + " (expected " + expectedFillRecords + " fill record(s), got " + recorded.size() + ") — the position's "
                    + "own close/reduction still proceeded since the exit genuinely happened on the exchange, but "
                    + "automated trading is halted until this is manually investigated and resolved.";
                profileOpt.ifPresent(p -> monitor.atomicHaltProfile(p, reason));
                monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(),
                    "FILL_LEDGER_RECORDING_FAILED_HALT", reason);
                monitor.incidentService.raiseCritical(position.getUserId(), credential.getId(), position.getId(), filledLeg.orderId(),
                    position.getSymbol(), "FILL_LEDGER_INCOMPLETE", reason);
            }
            // Same commission-conversion wiring as the entry path, so a non-quote-asset
            // commission on the TP/SL leg doesn't stay unconverted and understate realized P&L
            // on exits.
            for (var fillRecord : recorded) {
                try {
                    monitor.fillLedgerService.backfillHistoricalCommissionConversion(fillRecord, rules.quoteAsset(), adapter, credential.getMode());
                } catch (Exception e) {
                    monitor.log.warn("Historical commission backfill failed for exit fill {} (non-fatal): {}", fillRecord.getId(), e.getMessage());
                }
            }
        } catch (Exception e) {
            // Whatever line inside the try above failed (getSymbolRules(), getFillsForOrder(),
            // or recordFills()), the position still proceeds to close/reduce below since the
            // exit genuinely happened on the exchange, but this escalates with the same
            // halt+incident treatment as every other confirmed-fill-but-ledger-gap case in this
            // codebase, rather than only logging a warning and silently skipping the ledger write.
            monitor.log.warn("Could not fetch exit fill fees for position {}: {}", position.getId(), e.getMessage());
            position.setLedgerRecordingIncomplete(true);
            String reason = "Could not record the fill ledger for an OCO exit on " + position.getSymbol()
                + " (" + e.getMessage() + ") — the position's own close/reduction still proceeded since the exit "
                + "genuinely happened on the exchange, but no fee, or ledger data was recorded for this leg at all, "
                + "and automated trading is halted until this is manually investigated and resolved.";
            profileOpt.ifPresent(p -> monitor.atomicHaltProfile(p, reason));
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(),
                "FILL_LEDGER_RECORDING_FAILED_HALT", reason);
            monitor.incidentService.raiseCritical(position.getUserId(), credential.getId(), position.getId(), filledLeg.orderId(),
                position.getSymbol(), "FILL_LEDGER_INCOMPLETE", reason);
        }

        // Uses the same consolidated P&L formula as every other exit path (see
        // RealizedPnlService's own javadoc). position.getQuantity() here is still the
        // pre-reduction value, since this runs before position.setQuantity(...) below.
        var pnlResult = monitor.realizedPnlService.calculate(position.getAvgEntryPrice(), filledLeg.price(), exitQty,
            position.getQuantity(), position.getEntryFeeQuote(), exitFee);
        BigDecimal pnl = pnlResult.realizedPnl();

        boolean fullyClosed = exitQty.compareTo(position.getQuantity()) >= 0;
        if (!fullyClosed) {
            // The OCO only covers a step-size multiple, so a filled exit can leave dust that can
            // never be sold. That is a completed trade, not a partial exit.
            try {
                fullyClosed = PositionSafetyService.isUnsellable(position.getQuantity().subtract(exitQty),
                    adapter.getSymbolRules(position.getSymbol(), credential.getMode()), filledLeg.price());
            } catch (Exception e) {
                monitor.log.warn("Could not load symbol rules to check the remainder of position {}: {}", position.getId(), e.getMessage());
            }
        }

        // Transitions the OCO's OMS Order record to FILLED or PARTIALLY_FILLED here, matching
        // this leg's real outcome, instead of leaving it at ACKNOWLEDGED while the position
        // itself moves on. Non-fatal and additive, like every other OMS bookkeeping call in this
        // class — never allowed to block or delay the real position mutation that follows. See
        // OrderService.recordOcoFillResult's own javadoc.
        try {
            monitor.orderService.recordOcoFillResult(position.getCredentialId(), position.getSymbol(), position.getOcoOrderListId(), fullyClosed);
        } catch (Exception e) {
            monitor.log.warn("OMS recordOcoFillResult failed for OCO {} (non-fatal, additive record only): {}", position.getOcoOrderListId(), e.getMessage());
        }

        if (!fullyClosed) {
            // PARTIAL exit: reduce the position, keep it OPEN, and re-protect the remainder —
            // never silently leave the leftover quantity unprotected or, worse, marked as if it
            // no longer existed.
            BigDecimal remainingQty = position.getQuantity().subtract(exitQty);
            BigDecimal remainingEntryFee = pnlResult.remainingEntryFeeQuote();
            BigDecimal runningPnl = (position.getRealizedPnlQuote() != null ? position.getRealizedPnlQuote() : BigDecimal.ZERO).add(pnl);

            position.setQuantity(remainingQty);
            position.setEntryFeeQuote(remainingEntryFee);
            position.setRealizedPnlQuote(runningPnl);
            // exitFee is already subtracted from pnl above; the dedicated exitFeeQuote field is
            // also accumulated here (not overwritten), the same pattern used in
            // PositionSafetyService's partial-flatten accounting, so a position with multiple
            // partial exits keeps a running total rather than only the last leg's fee.
            if (exitFee != null) {
                BigDecimal priorExitFee = position.getExitFeeQuote() != null ? position.getExitFeeQuote() : BigDecimal.ZERO;
                position.setExitFeeQuote(priorExitFee.add(exitFee));
            }
            position.setOcoOrderListId(null); // the OCO list is ALL_DONE — its protection is consumed, remainder needs fresh protection

            // Position mutations in this class and PositionSafetyService use a targeted atomic
            // conditional update rather than a plain whole-document save, except for the
            // first-ever save of a freshly-constructed position, which has nothing yet in the
            // database to race against.
            // By this point in this method, getOcoStatus, getSymbolRules, and getFillsForOrder
            // have all already run — real network round-trips that, on a slow connection, could
            // collectively approach the lease — so the lock is renewed immediately before this
            // position mutation, the consequential write this method exists to make correctly.
            if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before the partial-exit mutation in "
                    + "reconcileOcoProtectedPosition (position {}) -- another instance may now own this lock. Aborting before mutating.",
                    credential.getId(), position.getId());
                return;
            }
            org.springframework.data.mongodb.core.query.Update partialExitUpdate = new org.springframework.data.mongodb.core.query.Update()
                .set("quantity", remainingQty)
                .set("entryFeeQuote", remainingEntryFee)
                .set("realizedPnlQuote", runningPnl)
                .set("exitFeeQuote", position.getExitFeeQuote())
                .set("ocoOrderListId", (Object) null);
            var partialExitResult = monitor.mongoTemplate.updateFirst(
                new org.springframework.data.mongodb.core.query.Query(
                    org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId()).and("status").is("OPEN")),
                partialExitUpdate, Position.class);
            if (partialExitResult.getModifiedCount() == 0) {
                // Lost the race — some other process already changed this position (closed it,
                // or applied a different mutation) first. Its own side effects already ran;
                // applying this partial-exit's side effects on top would double-count P&L and
                // corrupt the quantity. Stop here, matching the full-close atomic update's own
                // established "lost the race, not a failure" handling right above in this class.
                monitor.log.info("Position {} on {} was already modified by another process before this partial exit could apply — skipping duplicate side effects.",
                    position.getId(), position.getSymbol());
                return;
            }

            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "POSITION_PARTIAL_EXIT",
                "Partial " + closeReason + " on " + position.getSymbol() + ": " + exitQty + " exited at " + filledLeg.price()
                    + " (partial P&L " + pnl + "), " + remainingQty + " remains open and needs fresh protection.");

            if (pnl.signum() < 0 && profileOpt.isPresent()) {
                monitor.riskEngine.recordRealizedLoss(profileOpt.get(), pnl.abs());
            }
            if (profileOpt.isPresent()) {
                monitor.riskEngine.recordAutoTradeOutcome(profileOpt.get(), position.getTriggerSource(), pnl.signum() < 0);
            }

            monitor.reprotectRemainder(credential, adapter, apiKey, apiSecret, position, lockGeneration);
            return;
        }

        position.setStatus("CLOSED");
        position.setExitPrice(filledLeg.price());
        position.setCloseReason(closeReason);
        position.setClosedAt(LocalDateTime.now());
        // Accumulates rather than overwrites, so a prior partial leg's exitFeeQuote is not
        // discarded when this final leg closes the position.
        if (exitFee != null) {
            BigDecimal priorExitFee = position.getExitFeeQuote() != null ? position.getExitFeeQuote() : BigDecimal.ZERO;
            position.setExitFeeQuote(priorExitFee.add(exitFee));
        }
        position.setRealizedPnlQuote((position.getRealizedPnlQuote() != null ? position.getRealizedPnlQuote() : BigDecimal.ZERO).add(pnl));
        // Unsellable dust (if any) stays on the exchange: it was not closed, and the fill ledger
        // will still show it.
        BigDecimal dustLeft = position.getQuantity().subtract(exitQty).max(BigDecimal.ZERO);
        position.setClosedQuantity(position.getQuantity().subtract(dustLeft));
        position.setQuantity(BigDecimal.ZERO);

        // The reconciliation lock prevents two reconciliation passes running concurrently within
        // one instance, but a plain load-modify-save here is still not itself atomic — a second
        // layer of protection matters for anything beyond a single instance. This close
        // transition, the highest-volume, most consequential one, uses a conditional atomic
        // update: it only applies if the document is still "OPEN" at the moment of the write,
        // and only then are the money-consequential side effects (P&L recording, slot release,
        // signal outcome) allowed to run.
        // The full-close path is the other money-consequential write in this method, reached
        // after the same set of network calls as the partial-exit path's renewal check above.
        if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
            monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before the full-close mutation in "
                + "reconcileOcoProtectedPosition (position {}) -- another instance may now own this lock. Aborting before mutating.",
                credential.getId(), position.getId());
            return;
        }
        org.springframework.data.mongodb.core.query.Update update = new org.springframework.data.mongodb.core.query.Update()
            .set("status", "CLOSED")
            .set("exitPrice", position.getExitPrice())
            .set("closeReason", closeReason)
            .set("closedAt", position.getClosedAt())
            .set("exitFeeQuote", position.getExitFeeQuote())
            .set("realizedPnlQuote", position.getRealizedPnlQuote())
            .set("closedQuantity", position.getClosedQuantity())
            .set("quantity", BigDecimal.ZERO)
            .set("ocoOrderListId", position.getOcoOrderListId());
        var result = monitor.mongoTemplate.updateFirst(
            new org.springframework.data.mongodb.core.query.Query(
                org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId()).and("status").is("OPEN")),
            update, Position.class);
        if (result.getModifiedCount() == 0) {
            // Lost the race — some other pass already closed (or otherwise changed) this
            // position first. Its side effects already ran; running them again here would
            // double-count P&L and double-release the slot. Stop here, not a failure.
            monitor.log.info("Position {} on {} was already closed by another process — skipping duplicate close side effects.",
                position.getId(), position.getSymbol());
            return;
        }
        // No positionRepo.save(position) here deliberately — the atomic update above already
        // persisted everything needed. A plain save() of the stale in-memory object afterward
        // would risk overwriting anything a concurrent process changed in between, defeating
        // the entire point of doing this atomically in the first place.
        monitor.releaseSlotForClosedPosition(position); // free the slot now this position is genuinely closed
        monitor.releaseExposureForClosedPosition(position);

        monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "POSITION_CLOSED",
            "Position on " + position.getSymbol() + " closed via " + closeReason + " at " + filledLeg.price()
                + ", realized P&L " + pnl);

        // A fully-closed position's entire fill history should net to approximately zero —
        // everything bought was eventually sold. A genuine mismatch means the ledger and this
        // position disagree about whether it's actually fully closed, worth halting over rather
        // than silently trusting either side. Runs after the position is already closed, since
        // its exchange-side closure is real regardless of what the ledger says — what changes on
        // a mismatch is that further automated trading halts until a human investigates.
        //
        // Without the base asset, a fully-closed position whose entry paid any base-asset
        // commission would net to that commission amount, not zero, producing a false mismatch
        // on ordinary, correct closes. Resolved best-effort; a failure here falls back to the
        // commission-unaware comparison rather than skipping the check entirely.
        String baseAssetForClosedCheck = null;
        try {
            baseAssetForClosedCheck = adapter.getSymbolRules(position.getSymbol(), credential.getMode()).baseAsset();
        } catch (Exception e) {
            monitor.log.debug("Could not resolve base asset for post-close ledger reconciliation on {} ({}) -- falling back to the "
                + "commission-unaware comparison.", position.getSymbol(), e.getMessage());
        }
        try {
            var reconcileResult = monitor.positionLedgerService.reconcilePositionAgainstLedger(position.getId(), dustLeft, baseAssetForClosedCheck);
            if (!reconcileResult.matches()) {
                // The atomic close-update just above already committed quantity=0 to the
                // database, so correcting it now (when the ledger disagrees and is
                // known-complete) needs its own explicit follow-up write. This does not reverse
                // the position's CLOSED status or the slot/exposure release already performed
                // above — that is a bigger operational decision than "what quantity value is
                // honest," and the halt + incident below ensures a human makes that call rather
                // than this code silently re-opening a position mid-flight. See
                // ReconcileResult.resolvedQuantity's own javadoc.
                BigDecimal resolvedQty = reconcileResult.resolvedQuantity(position.isLedgerRecordingIncomplete());
                if (resolvedQty.compareTo(position.getQuantity()) != 0) {
                    position.setQuantity(resolvedQty);
                    // This update's guard is deliberately just "this exact position by id," not
                    // the usual "and status=OPEN" — by this point the atomic close-update above
                    // already committed the CLOSED status, so an OPEN guard would never match
                    // here. What this atomicity protects against here is different too: not
                    // "did someone else close/reopen it concurrently" (already resolved), but
                    // not silently discarding this ledger-driven quantity correction to a plain
                    // save() that could race with some other unrelated write to this same
                    // now-closed document.
                    monitor.mongoTemplate.updateFirst(
                        new org.springframework.data.mongodb.core.query.Query(
                            org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId())),
                        new org.springframework.data.mongodb.core.query.Update().set("quantity", resolvedQty),
                        Position.class);
                }
                String reason = "Position ledger mismatch on close for " + position.getSymbol() + ": the fill ledger's full "
                    + "history for this position nets to " + reconcileResult.ledgerQuantity() + ", not the expected ~0 for a "
                    + "fully closed position — automated trading is halted until this is manually investigated and resolved.";
                profileOpt.ifPresent(p -> monitor.atomicHaltProfile(p, reason));
                monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(),
                    "POSITION_LEDGER_MISMATCH_HALT", reason);
                monitor.incidentService.raiseCritical(position.getUserId(), credential.getId(), position.getId(), filledLeg.orderId(),
                    position.getSymbol(), "POSITION_LEDGER_MISMATCH", reason);
            }
        } catch (Exception e) {
            monitor.log.warn("Position ledger reconciliation check failed for position {} (non-fatal, observability only): {}", position.getId(), e.getMessage());
        }

        monitor.writeRealOutcomeBackToSignal(position, filledLeg.price(), closeReason, pnl, position.getClosedQuantity());

        if (pnl.signum() < 0 && profileOpt.isPresent()) {
            monitor.riskEngine.recordRealizedLoss(profileOpt.get(), pnl.abs());
        }
        if (profileOpt.isPresent()) {
            monitor.riskEngine.recordAutoTradeOutcome(profileOpt.get(), position.getTriggerSource(), pnl.signum() < 0);
        }
    }

    /**
     * Handles an OCO list that reports ALL_DONE with no filled leg found — meaning the list
     * finished without anything actually selling. Both legs being canceled is the common
     * real-world cause, including this application's own cancelOco() calls from a resize.
     * Verifies against real balance before concluding anything: still held means re-protect it
     * (the old OCO is consumed either way, regardless of the reason), confirmed gone means it is
     * genuinely closed by some means outside this backend's own order flow.
     */
    // Package-private (not private) so PositionMonitorServiceTest can exercise this directly —
    // money-consequential logic deserves a focused test without standing up the whole
    // reconcileCredential() chain.
    void handleOcoAllDoneWithNoFill(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret, Position position,
                                     long lockGeneration) {
        var rules = adapter.getSymbolRules(position.getSymbol(), credential.getMode());
        if (rules.baseAsset() == null) {
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "POSITION_CLOSE_UNVERIFIED",
                "OCO " + position.getOcoOrderListId() + " on " + position.getSymbol() + " is ALL_DONE with no filled leg, and the "
                    + "base asset for this symbol is unknown — cannot verify against balance. Needs manual review.");
            return;
        }

        var balances = adapter.getBalance(apiKey, apiSecret, credential.getMode());
        BigDecimal totalHeld = monitor.totalHeldBalance(balances, rules.baseAsset());
        BigDecimal expectedMinimum = monitor.expectedMinimumBalanceForPosition(credential.getId(), position);

        if (totalHeld.compareTo(expectedMinimum.multiply(new BigDecimal("0.98"))) >= 0) {
            // Still genuinely held — the OCO that just went ALL_DONE with nothing filled is
            // consumed regardless of why, so this position needs fresh protection now.
            position.setOcoOrderListId(null);
            monitor.mongoTemplate.updateFirst(
                new org.springframework.data.mongodb.core.query.Query(
                    org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId()).and("status").is("OPEN")),
                new org.springframework.data.mongodb.core.query.Update().set("ocoOrderListId", (Object) null),
                Position.class);
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "OCO_ALL_DONE_NO_FILL_STILL_HELD",
                "OCO " + position.getSymbol() + " went ALL_DONE with no filled leg, and the account's total (free+locked) " + rules.baseAsset()
                    + " holding of " + totalHeld + " still covers this position (" + position.getQuantity() + ") plus any other open "
                    + "positions in the same symbol on this credential — position was NOT closed. Re-protecting rather than assuming it sold.");
            monitor.reprotectRemainder(credential, adapter, apiKey, apiSecret, position, lockGeneration);
            return;
        }

        // Balance confirms it's actually gone — genuinely closed by some means this backend
        // didn't directly observe (manual action on the exchange, liquidation, anything).
        // Captured before atomicCloseUnverifiedPnl mutates position.quantity to zero. profileOpt
        // isn't a parameter of this method, so it's looked up here the same way
        // haltForResizeFailure/haltForProtectionAttemptPersistenceFailure do elsewhere in this
        // class.
        BigDecimal originalQuantity = position.getQuantity();
        monitor.atomicCloseUnverifiedPnl(position);
        monitor.releaseSlotForClosedPosition(position);
        monitor.releaseExposureForClosedPosition(position);
        monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "POSITION_CLOSE_UNVERIFIED",
            "OCO " + position.getSymbol() + " went ALL_DONE with no filled leg, and the account's total (free+locked) " + rules.baseAsset()
                + " holding (" + totalHeld + ", expected at least " + expectedMinimum + " if still held) confirms the position (qty " + position.getClosedQuantity()
                + ") is actually gone — closed outside this backend's own order flow. P&L NOT recorded, needs manual reconciliation "
                + "against Binance's actual trade history.");
        monitor.recordUnverifiedCloseRiskImpact(position, monitor.riskProfileRepo.findByCredentialId(credential.getId()), null, originalQuantity,
            "OCO ALL_DONE with no filled leg, closure confirmed by balance only");
    }

    /**
     * Re-places protection for a position whose quantity just shrank due to a partial exit
     * (the OCO that covered the original quantity is already consumed/ALL_DONE). Looks up the
     * original entry order for its recorded SL/TP prices; if it can't re-protect, emergency-
     * flattens the remainder rather than leaving it naked — same rule as everywhere else.
     */
    void reprotectRemainder(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret, Position position,
                                     long lockGeneration) {
        // A partial exit can leave a remaining quantity below the symbol's own minQty, which
        // neither a re-protection OCO nor an emergency-flatten market sell can actually place
        // (the exchange rejects both below minQty/minNotional). This is checked here, before
        // either attempt, so the position does not sit open forever after both an OCO and an
        // emergency-flatten attempt independently fail on an amount this bot can never sell.
        var symbolRules = adapter.getSymbolRules(position.getSymbol(), credential.getMode());
        if (symbolRules != null && symbolRules.minQty() != null && position.getQuantity().compareTo(symbolRules.minQty()) < 0) {
            position.setStatus("CLOSED");
            position.setCloseReason("DUST_REMAINING");
            position.setClosedAt(LocalDateTime.now());
            monitor.mongoTemplate.updateFirst(
                new org.springframework.data.mongodb.core.query.Query(
                    org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId()).and("status").is("OPEN")),
                new org.springframework.data.mongodb.core.query.Update()
                    .set("status", "CLOSED").set("closeReason", "DUST_REMAINING").set("closedAt", position.getClosedAt()),
                Position.class);
            monitor.releaseSlotForClosedPosition(position);
            monitor.releaseExposureForClosedPosition(position);
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "DUST_REMAINING_AFTER_PARTIAL_EXIT",
                "Remaining " + position.getQuantity() + " " + position.getSymbol() + " after a partial exit is below the symbol's own "
                    + "minimum tradeable quantity (" + symbolRules.minQty() + ") -- cannot be re-protected via OCO or sold via emergency-flatten "
                    + "market order, since both require meeting the same minQty. Marked CLOSED rather than left open forever with an amount this "
                    + "bot can never trade. This dust remains in the account and needs manual handling (e.g. Binance's own convert-small-balances "
                    + "feature) outside this bot's scope.");
            return;
        }

        var entryOrderOpt = position.getEntryOrderId() != null ? monitor.omsOrderRepo.findByCredentialIdAndSymbolAndBrokerOrderId(position.getCredentialId(), position.getSymbol(), position.getEntryOrderId()) : Optional.<Order>empty();
        if (entryOrderOpt.isEmpty() || entryOrderOpt.get().getStopLossTriggerPrice() == null || entryOrderOpt.get().getTakeProfitPrice() == null) {
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_RESIZE_INCOMPLETE",
                "Remaining " + position.getQuantity() + " on " + position.getSymbol() + " after a partial exit has no recorded "
                    + "SL/TP to re-protect with — emergency-flattening rather than leaving it naked.");
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "No SL/TP price recorded to protect the remainder after a partial OCO exit.");
            return;
        }
        Order entryOrder = entryOrderOpt.get();
        BigDecimal stopLimit = entryOrder.getStopLossTriggerPrice().multiply(BigDecimal.ONE.subtract(monitor.resolveStopLossLimitGapPercent(entryOrder)));
        // Timestamp kept in the id basis for the same reason as the resize site: re-protecting
        // the remainder can genuinely be attempted more than once for the same position.
        String listClientOrderId = OrderService.generateClientOrderId("tv-rem", position.getId() + ":REMAINDER:" + System.currentTimeMillis());

        // Same OMS wiring as every other OCO placement site.
        com.tradevision.model.Order remainderOmsOrder;
        try {
            remainderOmsOrder = monitor.orderService.create(position.getUserId(), credential.getId(), position.getId(),
                position.getSignalId(), position.getSymbol(), "SELL", "OCO", position.getQuantity(),
                entryOrder.getTakeProfitPrice(), listClientOrderId);
            // Same TP/SL/role stamping as every other OCO placement site.
            monitor.orderService.recordOrderRole(remainderOmsOrder, "OCO_EXIT");
            remainderOmsOrder.setTakeProfitPrice(entryOrder.getTakeProfitPrice());
            remainderOmsOrder.setStopLossTriggerPrice(entryOrder.getStopLossTriggerPrice());
            remainderOmsOrder.setStopLossLimitPrice(stopLimit);
            remainderOmsOrder.setStopLossLimitGapPercent(monitor.resolveStopLossLimitGapPercent(entryOrder));
            monitor.orderService.markRiskAccepted(remainderOmsOrder);
            monitor.orderService.markSubmitting(remainderOmsOrder);
        } catch (Exception e) {
            monitor.log.warn("OMS setup for remainder OCO re-protection failed (non-fatal, additive record only): {}", e.getMessage());
            remainderOmsOrder = null;
        }

        // This is the real point of no return — once placeExitOco lands, this application no
        // longer has the option not to have placed the order. A lost lease here is handled
        // differently from a simple abort: this position has already had its old OCO
        // consumed/cleared by this point, and the next-pass unprotected-position check only ever
        // closes an unprotected position whose balance is gone, never re-attempting protection
        // for one still genuinely held. A plain early return would leave this position open and
        // naked indefinitely, so emergency-flattening is used instead, matching this method's
        // "protect or flatten, never strand" principle — safe even with the reconciliation lease
        // gone, since emergencyFlatten acquires its own separate, position-specific lock.
        if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
            monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before placeExitOco in reprotectRemainder "
                + "(position {}) -- another instance may now own this lock. Emergency-flattening rather than leaving this position naked.",
                credential.getId(), position.getId());
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "Lost the reconciliation lock immediately before the remainder after a partial exit could be re-protected with an OCO.");
            return;
        }
        // Same pre-submission durability as every other OCO placement site above.
        String protectionAttemptId3 = monitor.createProtectionAttempt(position, listClientOrderId, position.getQuantity(),
            entryOrder.getTakeProfitPrice(), entryOrder.getStopLossTriggerPrice());
        // Same LIVE-scoped halt-before-exchange-call as every other OCO call site above.
        if (protectionAttemptId3 == null && credential.getMode() == BrokerMode.LIVE) {
            monitor.log.error("LIVE credential {} -- could not persist the pre-submission protection record for position {} ({}). The OCO "
                + "exchange call will NOT be made this cycle; halting further autonomous trading on this credential and raising a "
                + "critical incident, since this position is now genuinely unprotected.", credential.getId(), position.getId(), position.getSymbol());
            monitor.haltForProtectionAttemptPersistenceFailure(credential, position);
            monitor.incidentService.raiseCritical(position.getUserId(), position.getCredentialId(), position.getId(), null, position.getSymbol(),
                "PROTECTION_ATTEMPT_PERSISTENCE_FAILED_LIVE_HALT",
                "Could not persist the pre-submission protection record for " + position.getSymbol() + " (position " + position.getId()
                    + ") -- the OCO exchange call was NOT made this cycle. This position is currently UNPROTECTED and this credential "
                    + "has been auto-halted. Manual intervention required: either resolve the underlying database issue and let the "
                    + "next cycle retry, or manually place protection/close this position directly.");
            return;
        }
        // Same exchangeCallStartedAt stamping as every other OCO call site above.
        if (remainderOmsOrder != null) {
            try {
                monitor.orderService.markExchangeCallStarted(remainderOmsOrder);
            } catch (Exception e) {
                monitor.log.warn("Could not stamp exchangeCallStartedAt for remainder OCO order {} (non-fatal, additive record only): {}", remainderOmsOrder.getId(), e.getMessage());
            }
        }
        OcoOrderResult oco = ProtectionOrders.place(monitor.mongoTemplate, adapter, apiKey, apiSecret, credential.getMode(), position,
            entryOrder.getTakeProfitPrice(), entryOrder.getStopLossTriggerPrice(), stopLimit, listClientOrderId);
        monitor.resolveProtectionAttempt(protectionAttemptId3, oco.success());
        // The very first thing after the exchange call succeeds, before any other processing —
        // same as every other OCO placement site above. See createOrphanForOco's own javadoc.
        String orphanId3 = (oco.success() && oco.ocoOrderListId() != null)
            ? monitor.createOrphanForOco(position, oco.ocoOrderListId(), oco.actualProtectedQuantity())
            : null;
        // Same base-asset-fee handling as every other OCO placement site — see
        // Position.protectedQuantity's own field javadoc.
        if (oco.success() && oco.actualProtectedQuantity() != null) {
            position.setProtectedQuantity(oco.actualProtectedQuantity());
        }
        if (remainderOmsOrder != null) {
            try {
                monitor.orderService.recordOcoPlacementResult(remainderOmsOrder, oco);
            } catch (Exception e) {
                monitor.log.warn("OMS recordOcoPlacementResult failed for remainder OCO order {} (non-fatal, additive record only): {}", remainderOmsOrder.getId(), e.getMessage());
            }
        }

        if (oco.success()) {
            monitor.atomicSetOcoPlaced(position, oco.ocoOrderListId(), oco.actualProtectedQuantity(), orphanId3);
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_RESIZED",
                "Remaining " + position.getQuantity() + " on " + position.getSymbol() + " re-protected after a partial exit.");
        } else {
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_RESIZE_FAILED",
                "Could not re-protect remaining " + position.getQuantity() + " on " + position.getSymbol()
                    + " after a partial exit: " + oco.errorMessage() + " — emergency-flattening rather than leaving it naked.");
            // Records a known-but-not-active OCO before flattening, the same as the other
            // placeExitOco failure branches, letting emergencyFlatten's own state machine
            // verify fill state rather than discarding it here.
            if (oco.ocoOrderListId() != null) {
                monitor.atomicSetOcoPlaced(position, oco.ocoOrderListId(), null, orphanId3);
            }
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "Could not re-place protection for the remainder after a partial OCO exit: " + oco.errorMessage());
        }
    }

    /**
     * Reconciles a position with no OCO, which can't be checked via order-list status since
     * there is no order list. The best available signal without a user-data-stream websocket is
     * whether the base-asset balance has dropped below what this position should still hold. If
     * so, something closed it outside this application's own order flow (manual exchange action,
     * a liquidation, anything) — this flags it rather than silently leaving it OPEN forever, but
     * does not fabricate an exit price or P&L that isn't actually known.
     */
    void reconcileUnprotectedPosition(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret,
                                               Position position, long lockGeneration) {
        var rules = adapter.getSymbolRules(position.getSymbol(), credential.getMode());
        if (rules.baseAsset() == null) return;

        var balances = adapter.getBalance(apiKey, apiSecret, credential.getMode());
        BigDecimal totalHeld = monitor.totalHeldBalance(balances, rules.baseAsset());
        BigDecimal expectedMinimum = monitor.expectedMinimumBalanceForPosition(credential.getId(), position);

        if (totalHeld.compareTo(expectedMinimum.multiply(new BigDecimal("0.98"))) < 0) {
            // getSymbolRules and getBalance above are both real network round-trips, so the
            // lock is renewed immediately before this position's consequential close.
            if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before closing unprotected position {} -- "
                    + "another instance may now own this lock. Aborting before mutating.", credential.getId(), position.getId());
                return;
            }
            // Captured before atomicCloseUnverifiedPnl mutates position.quantity to zero. This
            // is a position with no OCO at all, so there is no OCO_EXIT order to fall back to
            // for a worst-case price either — recordUnverifiedCloseRiskImpact makes no estimate
            // and logs why in that case, rather than guessing.
            BigDecimal originalQuantity = position.getQuantity();
            monitor.atomicCloseUnverifiedPnl(position);
            monitor.releaseSlotForClosedPosition(position); // no longer open — free the slot regardless of P&L uncertainty
            monitor.releaseExposureForClosedPosition(position);
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "POSITION_CLOSE_UNVERIFIED",
                "Unprotected position on " + position.getSymbol() + " (qty " + position.getClosedQuantity() + ") — the account's total (free+locked) "
                    + rules.baseAsset() + " holding (" + totalHeld + ", expected at least " + expectedMinimum + " if still held, "
                    + "accounting for any other open positions in this symbol on this credential) is now below that, meaning it "
                    + "closed outside this backend's own order flow. P&L NOT recorded — needs manual reconciliation "
                    + "against Binance's actual trade history.");
            monitor.recordUnverifiedCloseRiskImpact(position, monitor.riskProfileRepo.findByCredentialId(credential.getId()), null, originalQuantity,
                "unprotected position closed, confirmed by balance only");
            return;
        }

        // Everything above only checks whether the balance has disappeared. When the coins are
        // genuinely still here (this branch), the position must not simply stay OPEN with
        // unlimited downside — every reconcile pass resolves this by either re-protecting with
        // a fresh OCO from the entry order's recorded SL/TP, or exiting immediately if that
        // can't be done safely.
        var entryOrderOpt = position.getEntryOrderId() != null ? monitor.omsOrderRepo.findByCredentialIdAndSymbolAndBrokerOrderId(position.getCredentialId(), position.getSymbol(), position.getEntryOrderId()) : Optional.<Order>empty();
        if (entryOrderOpt.isEmpty() || entryOrderOpt.get().getStopLossTriggerPrice() == null || entryOrderOpt.get().getTakeProfitPrice() == null) {
            // No recorded SL/TP to re-protect with at all -- "mark unprotected and hope" is not
            // an acceptable state for real money. Flatten now rather than leave it naked forever.
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_MISSING_NO_SLTP",
                "Position on " + position.getSymbol() + " has no active OCO and no recorded SL/TP price to re-protect it with — "
                    + "emergency-flattening rather than leaving it open and unprotected.");
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "No OCO and no recorded SL/TP price for a genuinely still-held position -- cannot safely re-protect.");
            return;
        }

        BigDecimal stopTrigger = entryOrderOpt.get().getStopLossTriggerPrice();
        BigDecimal currentPrice;
        try {
            currentPrice = adapter.getCurrentPrice(position.getSymbol(), credential.getMode());
        } catch (Exception e) {
            monitor.log.warn("Could not fetch current price for {} while re-protecting unprotected position {} (will retry next pass): {}",
                position.getSymbol(), position.getId(), e.getMessage());
            return;
        }

        if (currentPrice.compareTo(stopTrigger) <= 0) {
            // Price has already moved through (or is exactly at) the recorded stop trigger --
            // placing a new STOP_LOSS_LIMIT order with that same trigger would be rejected by
            // Binance as "would trigger immediately." Exiting at market is the only safe option
            // left, the same handling used for a stuck triggered stop in
            // reconcileOcoProtectedPosition's own handleStopTriggeredButUnfilled.
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_MISSING_PRICE_BELOW_STOP",
                "Position on " + position.getSymbol() + " has no active OCO, and current price " + currentPrice
                    + " is already at or below the recorded stop trigger " + stopTrigger + " — a new stop order at that price would be "
                    + "rejected as already-triggered. Emergency-flattening at market instead of leaving this position falling unprotected.");
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "No OCO, and current price is already through the recorded stop trigger — flattening at market rather than re-placing a stop that would be rejected.");
            return;
        }

        if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
            monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before re-protecting unprotected position {} -- "
                + "another instance may now own this lock. Aborting before mutating.", credential.getId(), position.getId());
            return;
        }
        monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_MISSING_REPLACING",
            "Position on " + position.getSymbol() + " has no active OCO but is genuinely still held (current price " + currentPrice
                + " is still above the recorded stop trigger " + stopTrigger + ") — re-placing protection from the entry order's own recorded SL/TP.");
        // reprotectRemainder already implements exactly this: look up the entry order's SL/TP,
        // place a fresh OCO for position.getQuantity(), or emergency-flatten if that fails --
        // the same mechanism this class already relies on after a partial exit consumes the old
        // OCO. Reused here rather than duplicated, since the two situations ("no OCO because the
        // old one was just consumed" and "no OCO because reconciliation just discovered one is
        // missing") need identical handling from this point on.
        monitor.reprotectRemainder(credential, adapter, apiKey, apiSecret, position, lockGeneration);
    }
}
