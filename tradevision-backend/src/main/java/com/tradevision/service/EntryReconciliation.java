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

/** Turns what the exchange reports about entry orders into positions and protection. Part of {@link PositionMonitorService}, whose collaborators it uses. */
final class EntryReconciliation {

    private final PositionMonitorService monitor;

    EntryReconciliation(PositionMonitorService monitor) {
        this.monitor = monitor;
    }

    void reconcileEntryOrders(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        // Queries are scoped to this credential and status set at the database level via a
        // compound index, rather than loading the full order history and filtering in Java,
        // which would not scale once a user has accumulated many orders.
        //
        // "NEW"/"PARTIALLY_FILLED" (the broker's raw status strings) map to
        // ACKNOWLEDGED/PARTIALLY_FILLED in this OMS's own formal state machine.
        //
        // The query excludes orderRole "OCO_EXIT": an OCO_EXIT order's OMS record stores the
        // broker's orderListId in this same brokerOrderId field once recordOcoPlacementResult()
        // acknowledges it (see that method's own javadoc), and that id is not a valid argument
        // for adapter.getOrderStatus(..., brokerOrderId) — that call expects a real order id,
        // not a list id. orderRole is nullable on records written before this field existed
        // (see Order.orderRole's own field comment), and those legacy null-role records are
        // still real entry orders that must keep being reconciled, so this only excludes the one
        // role value known to hold a list id rather than requiring an exact "ENTRY" match. OCO
        // legs get their own dedicated reconciliation elsewhere in this class
        // (recordOcoFillResult/recordOcoCancelResult, driven off Position's own ocoOrderListId
        // and the user-data-stream/reconcileOpenPositions paths) — they are never polled by this
        // method.
        // Bounded to 2 hours -- an order that never gets a
        // final broker-confirmed status (e.g. it lost a race against the user-data-stream path
        // and the broker later reports "Order does not exist" for it, typically a testnet order
        // aged out of Binance's own history) must stop being retried eventually rather than
        // hammering the broker's API on every reconciliation pass indefinitely. See this query's
        // own javadoc in OrderRepository for the full reasoning.
        List<Order> pendingEntries = monitor.omsOrderRepo.findByCredentialIdAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
                credential.getId(), List.of(OrderStatus.ACKNOWLEDGED, OrderStatus.PARTIALLY_FILLED),
                LocalDateTime.now().minusHours(2)).stream()
            .filter(o -> o.getBrokerOrderId() != null)
            .filter(o -> !"OCO_EXIT".equals(o.getOrderRole()))
            .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
        // This query requires side == "BUY" at the database level, so a flatten/exit SELL order
        // is never rediscovered here as an unresolved "entry" — that would otherwise create a
        // phantom-position loop. EXPIRED is included because a partly filled order can end that
        // way. Orders from the last 2 hours are always re-checked; older ones only while they
        // have a fill and no Position (an outage, or an order recovered from UNKNOWN late).
        // Past ENTRY_ADOPTION_WINDOW nothing is adopted automatically: the coins may since have
        // been sold or moved by hand, and protecting them would sell other holdings.
        LocalDateTime recentCutoff = LocalDateTime.now().minusHours(2);
        for (OrderStatus filledStatus : List.of(OrderStatus.FILLED, OrderStatus.EXPIRED)) {
            pendingEntries.addAll(monitor.omsOrderRepo.findByCredentialIdAndSideAndStatusAndCreatedAtAfterOrderByCreatedAtAsc(
                    credential.getId(), "BUY", filledStatus, LocalDateTime.now().minus(monitor.ENTRY_ADOPTION_WINDOW)).stream()
                .filter(o -> o.getBrokerOrderId() != null)
                .filter(o -> filledStatus != OrderStatus.EXPIRED
                    || (o.getFilledQuantity() != null && o.getFilledQuantity().signum() > 0))
                .filter(o -> (filledStatus == OrderStatus.FILLED && o.getCreatedAt().isAfter(recentCutoff))
                    || (!monitor.isManualTestOrder(o) && monitor.positionRepo.findByCredentialIdAndSymbolAndEntryOrderId(
                        o.getCredentialId(), o.getSymbol(), o.getBrokerOrderId()).isEmpty()))
                .toList());
        }
        if (pendingEntries.isEmpty()) return;

        String apiKey = monitor.credentialService.decrypt(credential, true);
        String apiSecret = monitor.credentialService.decrypt(credential, false);

        for (Order order : pendingEntries) {
            if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                monitor.log.warn("Could not renew reconciliation lock for credential {} mid-loop in reconcileEntryOrders (before order {}) -- "
                    + "another instance may now own this lock. Stopping the rest of this loop rather than continuing to mutate shared "
                    + "state without exclusive ownership confirmed.", credential.getId(), order.getId());
                return;
            }
            try {
                OrderStatusInfo status = adapter.getOrderStatus(apiKey, apiSecret, credential.getMode(), order.getSymbol(), order.getBrokerOrderId());
                // Order.status is this OMS's own formal OrderStatus enum, mapped from the raw
                // broker status string via mapBrokerStatusToOrderStatus. The update is routed
                // through orderService.reconcileStatusFromBroker so the OMS's own
                // transition-legality check and atomic conditional update are respected, rather
                // than mutating order.status directly and saving the whole document. A lost race
                // or an illegal broker-reported status transition is caught below and logged,
                // the same way every other non-fatal, retry-next-cycle failure in this codebase
                // is handled rather than crashing the whole reconciliation pass over one order.
                OrderStatus mappedStatus = monitor.mapBrokerStatusToOrderStatus(status.status());
                BigDecimal reconciledAvgPrice = (status.executedQty() != null && status.executedQty().signum() > 0)
                    ? status.avgPrice() : null;
                try {
                    monitor.orderService.reconcileStatusFromBroker(order, mappedStatus, reconciledAvgPrice);
                } catch (IllegalStateException e) {
                    monitor.log.warn("Could not reconcile order {} ({}) to broker-reported status {} via the OMS ({}) -- leaving its stored "
                            + "status unchanged rather than writing an unvalidated one; will be retried on the next reconciliation pass.",
                        order.getId(), order.getSymbol(), mappedStatus, e.getMessage());
                }

                // Spot MARKET orders resolve synchronously and don't accumulate further fills
                // later, but the recovery path (verify-before-declaring-failure after a lost
                // response) can query a status snapshot that turns out to differ from what the
                // Position was originally sized with. If the confirmed executedQty doesn't match
                // the linked Position's quantity, the Position is corrected and its protection
                // resized, rather than just updating the order row and leaving the
                // position/OCO silently wrong.
                // A manual test order (placed via OrderExecutionService.placeTestOrder,
                // clientOrderId prefixed "manual-") has no linked Position by design, and must
                // be distinguished from a genuinely orphaned bot entry so it isn't adopted as a
                // late-discovered bot position and flattened. isManualTestOrder() lets this loop
                // skip manual orders entirely; bot entries (clientOrderId "tv-s-...") are
                // unaffected and still get recovered normally.
                if (status.executedQty() != null && status.executedQty().signum() > 0 && !monitor.isManualTestOrder(order)) {
                    monitor.syncPositionQuantityIfMismatched(credential, adapter, apiKey, apiSecret, order, status.executedQty(), lockGeneration);
                }
            } catch (Exception e) {
                monitor.log.warn("Could not fetch order status for {} ({}): {}", order.getSymbol(), order.getBrokerOrderId(), e.getMessage());
            }
        }
    }

    /**
     * Maps the broker's raw order-status string to this OMS's formal OrderStatus enum. Covers
     * Binance's documented status values (NEW, PARTIALLY_FILLED, FILLED, CANCELED,
     * PENDING_CANCEL, REJECTED, EXPIRED) plus this adapter's own "UNKNOWN" fallback when the
     * field is missing from the response. A genuinely unrecognized value maps to UNKNOWN rather
     * than silently defaulting to something that could be misread as a normal, resolved state.
     */
    OrderStatus mapBrokerStatusToOrderStatus(String brokerStatus) {
        if (brokerStatus == null) return OrderStatus.UNKNOWN;
        return switch (brokerStatus) {
            case "NEW" -> OrderStatus.ACKNOWLEDGED;
            case "PARTIALLY_FILLED" -> OrderStatus.PARTIALLY_FILLED;
            case "FILLED" -> OrderStatus.FILLED;
            case "CANCELED", "CANCELLED" -> OrderStatus.CANCELLED;
            case "PENDING_CANCEL" -> OrderStatus.CANCEL_PENDING;
            case "REJECTED" -> OrderStatus.REJECTED;
            case "EXPIRED" -> OrderStatus.EXPIRED;
            default -> OrderStatus.UNKNOWN;
        };
    }

    // Package-private (not private) so PositionMonitorServiceTest can exercise this directly —
    // money-consequential logic deserves a focused test without standing up the whole
    // reconcileCredential() chain.
    void syncPositionQuantityIfMismatched(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret,
                                                    Order order, BigDecimal confirmedExecutedQty, long lockGeneration) {
        // Scoped by credentialId/symbol (both already on the Order this reconciliation pass is
        // processing) since broker order IDs are only unique within a credential and symbol —
        // a same-numbered entry order id belonging to a different credential or symbol must
        // never be matched to the wrong Position here.
        Optional<Position> positionOpt = monitor.positionRepo.findByCredentialIdAndSymbolAndEntryOrderId(
            order.getCredentialId(), order.getSymbol(), order.getBrokerOrderId());
        if (positionOpt.isEmpty()) {
            // AutoTradeService correctly refuses to create a Position when executedQty comes
            // back 0/null at order-placement time, but the order row is still saved. If the
            // order subsequently fills on the exchange's side with no Position ever created,
            // real coins would otherwise sit on the exchange with no Position, no protection,
            // and nothing watching them — so a late-discovered fill with no matching Position
            // creates one here instead of being left unaccounted for.
            monitor.createPositionForLateDiscoveredFill(credential, adapter, apiKey, apiSecret, order, confirmedExecutedQty, lockGeneration);
            return;
        }
        Position position = positionOpt.get();
        if (!"OPEN".equals(position.getStatus())) return;
        BigDecimal appliedQty = position.getEntryExecutedQuantity();
        if (appliedQty != null && confirmedExecutedQty.compareTo(appliedQty) <= 0) return; // nothing newly filled
        if (appliedQty == null && position.getQuantity().compareTo(confirmedExecutedQty) == 0) return; // already correct

        BigDecimal oldQty = position.getQuantity();
        BigDecimal oldAvgEntry = position.getAvgEntryPrice();

        // The real fills for this order are pulled to compute the actual quantity-weighted
        // average entry price and total commission, the same way a broker statement would —
        // updating quantity alone and leaving avgEntryPrice at whatever the first partial fill
        // priced it at would leave every P&L, exposure, and risk calculation downstream of this
        // position silently wrong.
        BigDecimal newAvgEntry = oldAvgEntry;
        BigDecimal newEntryFee = position.getEntryFeeQuote();
        boolean priceVerified = false;
        // confirmedExecutedQty here is the gross quantity from order status and needs the same
        // net-of-commission treatment as createPositionForLateDiscoveredFill before being
        // trusted as the actual position size, or the re-placed OCO below would size itself
        // against coins the wallet doesn't actually have.
        BigDecimal netQuantity = confirmedExecutedQty;
        try {
            List<com.tradevision.service.broker.dto.Fill> fills =
                adapter.getFillsForOrder(apiKey, apiSecret, credential.getMode(), position.getSymbol(), order.getBrokerOrderId());
            if (!fills.isEmpty()) {
                BigDecimal totalQty = BigDecimal.ZERO, totalCost = BigDecimal.ZERO;
                for (var f : fills) { totalQty = totalQty.add(f.qty()); totalCost = totalCost.add(f.qty().multiply(f.price())); }
                if (totalQty.signum() > 0) {
                    newAvgEntry = totalCost.divide(totalQty, 8, java.math.RoundingMode.HALF_UP);
                    var rules = adapter.getSymbolRules(position.getSymbol(), credential.getMode());
                    newEntryFee = monitor.positionSafetyService.sumCommissionInQuoteAsset(fills, rules.quoteAsset());
                    var netResult = monitor.positionSafetyService.computeNetQuantity(confirmedExecutedQty, fills, rules.baseAsset());
                    netQuantity = netResult.netBaseQty();
                    priceVerified = true;
                }
            }
        } catch (Exception e) {
            monitor.log.warn("Could not fetch fills to recompute avg entry price for position {}: {}", position.getId(), e.getMessage());
        }

        if (appliedQty != null && priceVerified) {
            // Add only what is new, so an earlier partial exit is not undone.
            BigDecimal added = confirmedExecutedQty.subtract(appliedQty);
            BigDecimal fee = confirmedExecutedQty.subtract(netQuantity);
            BigDecimal addedFee = fee.multiply(added).divide(confirmedExecutedQty, 8, java.math.RoundingMode.UP);
            netQuantity = oldQty.add(added).subtract(addedFee);
        } else if (appliedQty == null && priceVerified
                && (netQuantity.compareTo(oldQty) == 0 || position.getRealizedPnlQuote() != null)) {
            // A position from before entryExecutedQuantity existed: either it already matches the
            // fills net of fee, or it has been partly sold. Record what the order filled and leave
            // the position and its protection alone.
            position.setEntryExecutedQuantity(confirmedExecutedQty);
            monitor.mongoTemplate.updateFirst(
                new org.springframework.data.mongodb.core.query.Query(
                    org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId()).and("status").is("OPEN")),
                new org.springframework.data.mongodb.core.query.Update().set("entryExecutedQuantity", confirmedExecutedQty),
                Position.class);
            return;
        }

        // The quantity is independently confirmed (order status, not fills) and always safe to
        // apply. The price is only "corrected" when fills were actually retrieved — if that
        // lookup failed, this records that honestly instead of quietly reusing the old value
        // while claiming success in the audit trail.
        position.setQuantity(netQuantity);
        position.setEntryExecutedQuantity(confirmedExecutedQty);
        position.setAvgEntryPrice(newAvgEntry);
        position.setEntryFeeQuote(newEntryFee);
        position.setAvgEntryPriceUnverified(!priceVerified);
        // Uses an atomic conditional update scoped to status=OPEN rather than a plain
        // whole-document save, consistent with every other position mutation in this class.
        monitor.mongoTemplate.updateFirst(
            new org.springframework.data.mongodb.core.query.Query(
                org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId()).and("status").is("OPEN")),
            new org.springframework.data.mongodb.core.query.Update()
                .set("quantity", netQuantity).set("avgEntryPrice", newAvgEntry)
                .set("entryFeeQuote", newEntryFee).set("avgEntryPriceUnverified", !priceVerified)
                .set("entryExecutedQuantity", confirmedExecutedQty),
            Position.class);
        if (priceVerified) {
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "POSITION_QUANTITY_CORRECTED",
                "Position " + position.getId() + " on " + position.getSymbol() + " quantity corrected from " + oldQty
                    + " to " + netQuantity + " (net of any base-asset commission), avgEntryPrice " + oldAvgEntry + " -> " + newAvgEntry
                    + " after order status reconciliation.");
        } else {
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "POSITION_QUANTITY_CORRECTED_PRICE_UNVERIFIED",
                "Position " + position.getId() + " on " + position.getSymbol() + " quantity corrected from " + oldQty
                    + " to " + confirmedExecutedQty + ", but the average entry price could NOT be independently verified "
                    + "(fills lookup failed) — still using the prior value of " + oldAvgEntry + ", flagged unverified. "
                    + "P&L for this position is provisional until reconciled.");
        }

        if (position.getOcoOrderListId() == null) return; // unprotected position — nothing sized wrong to fix

        // Renewed immediately before cancelOco, the first real exchange-mutating call in this
        // method following the quantity-correction mutation above.
        if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
            monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before cancelOco in "
                + "syncPositionQuantityIfMismatched (position {}) -- another instance may now own this lock. Aborting before mutating.",
                credential.getId(), position.getId());
            return;
        }
        // The existing OCO protects the OLD (wrong) quantity — it must be replaced, not left mismatched.
        OcoOrderResult cancelResult = adapter.cancelOco(apiKey, apiSecret, credential.getMode(), position.getSymbol(), position.getOcoOrderListId());
        // Updates the OCO's OMS Order record for the cancel too, not just placement. Non-fatal
        // by design, like every other OMS bookkeeping call in this class — a bug here must never
        // affect the real cancel/re-place flow this method is responsible for.
        try {
            monitor.orderService.recordOcoCancelResult(position.getCredentialId(), position.getSymbol(), position.getOcoOrderListId(), cancelResult);
        } catch (Exception e) {
            monitor.log.warn("OMS recordOcoCancelResult failed for OCO {} (non-fatal, additive record only): {}", position.getOcoOrderListId(), e.getMessage());
        }
        if (!cancelResult.success()) {
            // NOT emergency-flattening here: cancellation failing likely means the old OCO is
            // still active, still protecting SOME quantity (just not the corrected one) — this
            // is under-protected, not naked. Flattening blind could collide with a still-live
            // OCO order. Flagged CRITICAL for manual review rather than guessing at an action.
            //
            // Halts further autonomous trading on this credential (rather than flattening, for
            // the same reason as above) while the protection quantity stays mismatched against
            // the real position: new positions stop being opened while the existing, still-live
            // OCO is left alone for manual reconciliation.
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_RESIZE_FAILED",
                "CRITICAL: could not cancel mis-sized OCO " + position.getOcoOrderListId() + " on " + position.getSymbol()
                    + " after a quantity correction (" + oldQty + " -> " + confirmedExecutedQty + "): " + cancelResult.errorMessage()
                    + " — MANUAL INTERVENTION REQUIRED, protection quantity does not match actual position.");
            monitor.haltForResizeFailure(credential, position);
            return;
        }

        if (order.getStopLossTriggerPrice() == null || order.getTakeProfitPrice() == null) {
            // The old OCO is now cancelled and there is no price data to re-place it with — this
            // position is genuinely naked, so it is flattened rather than left unprotected.
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_RESIZE_INCOMPLETE",
                "Mis-sized OCO on " + position.getSymbol() + " was cancelled but no SL/TP price was recorded to re-place it with — "
                    + "emergency-flattening rather than leaving it naked.");
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "No SL/TP price recorded to resize protection with after a partial-fill quantity correction.");
            return;
        }

        BigDecimal stopLimit = order.getStopLossTriggerPrice().multiply(BigDecimal.ONE.subtract(monitor.resolveStopLossLimitGapPercent(order)));
        // The client id basis includes a timestamp (unlike the entry OCO's deterministic id)
        // since a resize can genuinely be attempted more than once for the same position (a
        // retry after a prior resize failure), and each attempt needs its own distinct id
        // rather than colliding with a previous attempt's id at the exchange as a false
        // duplicate.
        String newListClientOrderId = OrderService.generateClientOrderId("tv-r", position.getId() + ":RESIZE:" + System.currentTimeMillis());

        // The resize's OCO placement gets a real OMS Order record too, the same three-phase,
        // non-fatal setup used at every other OCO placement site.
        com.tradevision.model.Order resizeOmsOrder;
        try {
            resizeOmsOrder = monitor.orderService.create(order.getUserId(), credential.getId(), position.getId(),
                position.getSignalId(), position.getSymbol(), "SELL", "OCO", position.getQuantity(),
                order.getTakeProfitPrice(), newListClientOrderId);
            // Stamps the OMS record with the real TP/SL prices and role, consistent with every
            // other OCO placement site.
            monitor.orderService.recordOrderRole(resizeOmsOrder, "OCO_EXIT");
            resizeOmsOrder.setTakeProfitPrice(order.getTakeProfitPrice());
            resizeOmsOrder.setStopLossTriggerPrice(order.getStopLossTriggerPrice());
            resizeOmsOrder.setStopLossLimitPrice(stopLimit);
            resizeOmsOrder.setStopLossLimitGapPercent(monitor.resolveStopLossLimitGapPercent(order));
            monitor.orderService.markRiskAccepted(resizeOmsOrder);
            monitor.orderService.markSubmitting(resizeOmsOrder);
        } catch (Exception e) {
            monitor.log.warn("OMS setup for OCO resize failed (non-fatal, additive record only): {}", e.getMessage());
            resizeOmsOrder = null;
        }

        // position.getQuantity() here is netQuantity (set above), the commission-adjusted
        // figure, not the gross confirmedExecutedQty.
        // A lost lease at this point is handled differently from a simple abort: cancelOco above
        // already consumed the old OCO, so this position now has no protection at all, and the
        // next-pass unprotected-position check never re-attempts protection for a still-held
        // position, only closes one whose balance is already gone. Emergency-flattening instead
        // of a plain early return follows this method's "protect or flatten, never strand"
        // principle, and is safe even with the reconciliation lease gone since emergencyFlatten
        // acquires its own separate, position-specific lock.
        if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
            monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before placeExitOco in "
                + "syncPositionQuantityIfMismatched (position {}) -- another instance may now own this lock. Emergency-flattening rather "
                + "than leaving this position naked (its old OCO was already cancelled above).", credential.getId(), position.getId());
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "Lost the reconciliation lock immediately after cancelling this position's old, mismatched-quantity OCO, before a "
                    + "correctly-sized replacement could be placed.");
            return;
        }
        // Created with the same listClientOrderId about to be sent, before the exchange call
        // itself, so a crash between this and the exchange call still leaves a durable
        // pre-submission trace (createOrphanForOco below only runs after the exchange call
        // succeeds, so it alone would not cover a crash before that).
        String protectionAttemptId1 = monitor.createProtectionAttempt(position, newListClientOrderId, position.getQuantity(),
            order.getTakeProfitPrice(), order.getStopLossTriggerPrice());
        // Scoped to LIVE specifically: if the pre-submission record couldn't be persisted and
        // the process then crashed before the position's OCO fields were recorded, a real,
        // active exchange-side OCO could exist with no durable local trace at all, so the OCO
        // call is not made this cycle for LIVE. For TESTNET/PAPER, no real money is at risk, so
        // the OCO call still proceeds even without this record.
        if (protectionAttemptId1 == null && credential.getMode() == BrokerMode.LIVE) {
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
        // Stamped here, immediately before the real network call, the same discipline as
        // AutoTradeService's entry-order call site — see Order.exchangeCallStartedAt's own
        // field javadoc.
        if (resizeOmsOrder != null) {
            try {
                monitor.orderService.markExchangeCallStarted(resizeOmsOrder);
            } catch (Exception e) {
                monitor.log.warn("Could not stamp exchangeCallStartedAt for OCO resize order {} (non-fatal, additive record only): {}", resizeOmsOrder.getId(), e.getMessage());
            }
        }
        OcoOrderResult newOco = ProtectionOrders.place(monitor.mongoTemplate, adapter, apiKey, apiSecret, credential.getMode(), position,
            order.getTakeProfitPrice(), order.getStopLossTriggerPrice(), stopLimit, newListClientOrderId);
        monitor.resolveProtectionAttempt(protectionAttemptId1, newOco.success());
        // This is the first thing that happens after the exchange call succeeds, before OMS
        // recording or any other processing that could throw and abandon this operation with no
        // durable trace. See createOrphanForOco's own javadoc.
        String orphanId = (newOco.success() && newOco.ocoOrderListId() != null)
            ? monitor.createOrphanForOco(position, newOco.ocoOrderListId(), newOco.actualProtectedQuantity())
            : null;
        // The OCO's real protected quantity can be smaller than the position's own quantity due
        // to base-asset fees — see Position.protectedQuantity's own field javadoc.
        if (newOco.success() && newOco.actualProtectedQuantity() != null) {
            position.setProtectedQuantity(newOco.actualProtectedQuantity());
        }
        if (resizeOmsOrder != null) {
            try {
                monitor.orderService.recordOcoPlacementResult(resizeOmsOrder, newOco);
            } catch (Exception e) {
                monitor.log.warn("OMS recordOcoPlacementResult failed for OCO resize order {} (non-fatal, additive record only): {}", resizeOmsOrder.getId(), e.getMessage());
            }
        }

        if (newOco.success()) {
            monitor.atomicSetOcoPlaced(position, newOco.ocoOrderListId(), newOco.actualProtectedQuantity(), orphanId);
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_RESIZED",
                "OCO on " + position.getSymbol() + " re-placed at corrected quantity " + confirmedExecutedQty + ".");
        } else {
            // Old OCO is cancelled, new one failed — genuinely naked now. Same rule as everywhere else.
            monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_RESIZE_FAILED",
                "Cancelled mis-sized OCO on " + position.getSymbol() + " but could NOT re-place it at the corrected "
                    + "quantity " + confirmedExecutedQty + ": " + newOco.errorMessage() + " — emergency-flattening rather than leaving it naked.");
            // A "failed" placement can still carry a real ocoOrderListId from recovery — this is
            // recorded on the position before flattening so emergencyFlatten's own OCO-aware
            // state machine verifies actual fill state rather than this path discarding it.
            if (newOco.ocoOrderListId() != null) {
                monitor.atomicSetOcoPlaced(position, newOco.ocoOrderListId(), null, orphanId);
            }
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "Could not re-place resized protection after a partial-fill quantity correction: " + newOco.errorMessage());
        }
    }

    /**
     * Creates and protects a Position for an order that AutoTradeService correctly refused to
     * open a position for at placement time (executedQty was 0/null then), but which
     * reconciliation has now confirmed actually filled. Reuses the same fills-based
     * weighted-average pricing and unverified-price handling (status="OPEN" +
     * avgEntryPriceUnverified) used everywhere else — this is the same position-creation logic
     * AutoTradeService itself uses, just triggered from a later discovery point.
     */
    // Package-private (not private) so PositionMonitorServiceTest can exercise this directly —
    // money-consequential logic deserves a focused test without standing up the whole
    // reconciliation chain.
    void createPositionForLateDiscoveredFill(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret,
                                                       Order order, BigDecimal confirmedExecutedQty, long lockGeneration) {
        // This method must never create a Position from a SELL order, regardless of which
        // upstream query or caller handed it one — an entry Position must only ever be created
        // from a BUY. Without this check, a genuine emergency-flatten SELL rediscovered by the
        // query above could be recorded and priced as if it were a brand-new BUY entry, creating
        // a phantom Position whose "entry price" was literally the previous position's own exit
        // price. That phantom position's own emergency-flatten would then place another real
        // SELL, rediscovered the same way next cycle — a self-sustaining infinite
        // loop. Never silently reinterpret a SELL as a BUY here under any circumstance; a SELL
        // reaching this method at all means something upstream let it through and needs its own
        // investigation, but this method's own job either way is simply to do nothing and
        // return, not guess.
        if (!"BUY".equals(order.getSide())) {
            monitor.log.warn("createPositionForLateDiscoveredFill called for order {} on {} whose side is {}, not BUY -- refusing to create "
                + "a Position from it. This order is very likely a genuine exit (an emergency/naked-flatten SELL, for instance) that "
                + "reconcileEntryOrders' own side-filtered query should already exclude; reaching this guard at all means some other "
                + "caller or a future change let a non-BUY order through. No Position created, nothing else done for this order here.",
                order.getBrokerOrderId(), order.getSymbol(), order.getSide());
            return;
        }
        // A late-discovered fill creates real coins regardless of whether a slot is available
        // now, since the original order's own reservation was already released when its
        // executedQty first came back 0/null. A fresh slot/exposure reservation is taken here;
        // if the cap is already full, this emergency-flattens rather than silently exceeding
        // maxConcurrentTrades/exposure caps.
        var profileOpt = monitor.riskProfileRepo.findByCredentialId(credential.getId());
        int maxConcurrent = profileOpt.map(RiskProfile::getMaxConcurrentTrades).orElse(1);
        var slotResult = monitor.slotReservationService.reserve(credential.getId(), maxConcurrent, null, credential.getMode() == BrokerMode.LIVE);
        boolean slotReserved = slotResult.reserved();
        String slotReservationId = slotResult.reservationId();

        BigDecimal avgEntry = null;
        BigDecimal entryFee = null;
        boolean priceVerified = false;
        // The Position object itself isn't constructed until later in this method (after fill
        // fetching, net-quantity computation, and the slot/exposure over-limit check below), so
        // its id is pre-assigned here. This lets the fill-ledger recording below reference the
        // real, final position id immediately, and the eventual Position object just reuses
        // this same id when it's constructed.
        String positionId = java.util.UUID.randomUUID().toString();
        // Declared here, alongside positionId, for the same reason — needs to be visible both
        // where fill ledger recording happens (below) and later where the Position/flattenTarget
        // objects are actually constructed and this flag gets applied to whichever one is used.
        boolean ledgerRecordingIncomplete = false;
        // netQuantity flows through everything below — the flatten-target quantity if limits are
        // exceeded, the exposure reservation amount, and the final position quantity — rather
        // than the gross confirmedExecutedQty, so exposure is not over-counted by the commission
        // amount on top of the eventual OCO sizing.
        BigDecimal netQuantity = confirmedExecutedQty;
        // The reconcilePositionAgainstLedger call further below needs the same base asset
        // computeNetQuantity uses, but `rules` is a local declared inside the
        // `if (totalQty.signum() > 0)` block just below and out of scope by the time this
        // method reaches that reconcile call. Captured into this outer-scoped holder right
        // where rules is actually resolved.
        String baseAssetForLedgerReconcile = null;
        try {
            List<com.tradevision.service.broker.dto.Fill> fills =
                adapter.getFillsForOrder(apiKey, apiSecret, credential.getMode(), order.getSymbol(), order.getBrokerOrderId());
            if (!fills.isEmpty()) {
                BigDecimal totalQty = BigDecimal.ZERO, totalCost = BigDecimal.ZERO;
                for (var f : fills) { totalQty = totalQty.add(f.qty()); totalCost = totalCost.add(f.qty().multiply(f.price())); }
                if (totalQty.signum() > 0) {
                    avgEntry = totalCost.divide(totalQty, 8, java.math.RoundingMode.HALF_UP);
                    var rules = adapter.getSymbolRules(order.getSymbol(), credential.getMode());
                    baseAssetForLedgerReconcile = rules.baseAsset();
                    entryFee = monitor.positionSafetyService.sumCommissionInQuoteAsset(fills, rules.quoteAsset());
                    // Records the same fill data AutoTradeService's entry path already records
                    // for a normal entry, just discovered later. Uses the pre-generated
                    // positionId since the Position object itself doesn't exist yet.
                    var recorded = monitor.fillLedgerService.recordFills(order.getBrokerOrderId(), positionId, order.getUserId(), credential.getId(),
                        order.getSymbol(), "BUY", rules.quoteAsset(), fills, confirmedExecutedQty, avgEntry);
                    // The Position object doesn't exist yet here either, so this flag is tracked
                    // with the same pre-generated-id pattern and applied once the Position is
                    // constructed — see Position.ledgerRecordingIncomplete's own javadoc.
                    int expectedFillRecords = (fills != null && !fills.isEmpty()) ? fills.size()
                        : (confirmedExecutedQty != null && confirmedExecutedQty.signum() > 0 ? 1 : 0);
                    ledgerRecordingIncomplete = recorded.size() < expectedFillRecords;
                    if (ledgerRecordingIncomplete) {
                        // A late-discovered fill is treated the same as a normal entry's first
                        // ledger write failing — see AutoTradeService's entry-path handling for
                        // this same case.
                        String reason = "Fill ledger recording failed for a late-discovered position on " + order.getSymbol()
                            + " (expected " + expectedFillRecords + " fill record(s), got " + recorded.size() + ") — the position "
                            + "itself was still created since the fill genuinely happened on the exchange, but automated "
                            + "trading is halted until this is manually investigated and resolved.";
                        profileOpt.ifPresent(p -> monitor.atomicHaltProfile(p, reason));
                        monitor.credentialService.audit(order.getUserId(), credential.getId(), credential.getBroker(),
                            "FILL_LEDGER_RECORDING_FAILED_HALT", reason);
                        monitor.incidentService.raiseCritical(order.getUserId(), credential.getId(), positionId, order.getBrokerOrderId(),
                            order.getSymbol(), "FILL_LEDGER_INCOMPLETE", reason);
                    }
                    // Same commission-conversion wiring as AutoTradeService's own entry path — a
                    // late-discovered fill is still an entry, and its commission deserves the
                    // same accounting treatment. See FillLedgerService.backfillHistoricalCommissionConversion's own javadoc.
                    for (var fillRecord : recorded) {
                        try {
                            monitor.fillLedgerService.backfillHistoricalCommissionConversion(fillRecord, rules.quoteAsset(), adapter, credential.getMode());
                        } catch (Exception e) {
                            monitor.log.warn("Historical commission backfill failed for fill {} (non-fatal): {}", fillRecord.getId(), e.getMessage());
                        }
                    }
                    var netResult = monitor.positionSafetyService.computeNetQuantity(confirmedExecutedQty, fills, rules.baseAsset());
                    netQuantity = netResult.netBaseQty();
                    if (netResult.baseAssetCommission().signum() > 0) {
                        monitor.credentialService.audit(order.getUserId(), credential.getId(), credential.getBroker(), "BASE_ASSET_COMMISSION_DEDUCTED",
                            "Late-discovered fill for order " + order.getBrokerOrderId() + " on " + order.getSymbol() + " paid "
                                + netResult.baseAssetCommission() + " " + rules.baseAsset() + " in commission — position quantity "
                                + "recorded as " + netQuantity + " (gross fill was " + confirmedExecutedQty + "), not the gross figure.");
                    }
                    priceVerified = true;
                }
            }
        } catch (Exception e) {
            monitor.log.warn("Could not fetch fills to price a late-discovered fill for order {}: {}", order.getBrokerOrderId(), e.getMessage());
        }

        // Exposure reservation, same reasoning as the slot above: best-effort using whatever
        // price could be verified, skipped entirely if unverified, consistent with how exposure
        // tracking excludes unverified-price positions everywhere else (see
        // releaseExposureForClosedPosition). Also atomically reserves any matching correlation
        // group, the same mechanism as AutoTradeService's own entry-reservation call site.
        boolean exposureReserved = true;
        BigDecimal exposureAmount = null;
        // Declared at this wider scope so the rollback below can release the exact reservation
        // by id, not a recomputed amount.
        String exposureReservationId = null;
        if (priceVerified && profileOpt.isPresent()) {
            exposureAmount = netQuantity.multiply(avgEntry);
            var exposureResult = monitor.exposureReservationService.reserve(credential.getId(), order.getSymbol(), exposureAmount,
                profileOpt.get().getMaxTotalExposureQuote(), profileOpt.get().getMaxSymbolExposureQuote(),
                profileOpt.get().getCorrelationGroups(), profileOpt.get().getCorrelationGroupCaps(), null, credential.getMode() == BrokerMode.LIVE);
            exposureReserved = exposureResult.allowed();
            exposureReservationId = exposureResult.reservationId();
        }

        if (!slotReserved || !exposureReserved) {
            monitor.credentialService.audit(order.getUserId(), credential.getId(), credential.getBroker(), "LATE_FILL_EXCEEDS_LIMITS",
                "Order " + order.getBrokerOrderId() + " on " + order.getSymbol() + " confirmed filled (" + netQuantity
                    + " net of commission) but " + (!slotReserved ? "the concurrent-trade slot limit" : "the exposure limit")
                    + " was already at capacity when this was discovered — emergency-flattening rather than silently exceeding it.");
            Position flattenTarget = new Position();
            // Reuses the same pre-generated id the fillLedgerService.recordFills() call above
            // already referenced, so the ledger record correctly points at whichever Position
            // object actually ends up persisted, regardless of which branch this method takes.
            flattenTarget.setId(positionId);
            flattenTarget.setLedgerRecordingIncomplete(ledgerRecordingIncomplete);
            flattenTarget.setUserId(order.getUserId());
            flattenTarget.setCredentialId(credential.getId());
            flattenTarget.setBroker(credential.getBroker());
            flattenTarget.setMode(credential.getMode());
            flattenTarget.setSymbol(order.getSymbol());
            flattenTarget.setQuantity(netQuantity);
            flattenTarget.setEntryOrderId(order.getBrokerOrderId());
            flattenTarget.setStatus("OPEN");
            // A position created here was discovered by reconciliation, not a live placement
            // decision — "LATE_FILL_DISCOVERED" is this codebase's domain term for exactly
            // that, matching the normal (under-limit) branch below.
            flattenTarget.setTriggerSource("LATE_FILL_DISCOVERED");
            flattenTarget.setAvgEntryPriceUnverified(!priceVerified);
            if (priceVerified) flattenTarget.setAvgEntryPrice(avgEntry);
            monitor.positionRepo.save(flattenTarget);
            if (slotReserved) monitor.slotReservationService.release(slotReservationId); // give back whichever one WAS reserved
            // Releases the exact reservation by id, not a recomputed amount.
            if (exposureReserved && exposureReservationId != null) monitor.exposureReservationService.release(exposureReservationId);
            // emergencyFlatten below uses flattenTarget.getQuantity() to decide how much to
            // sell, so this reconciliation against the ledger runs before that call — a genuine
            // mismatch here means the flatten is about to act on a quantity the ledger
            // disagrees with, and that should be caught first.
            try {
                var reconcileResult = monitor.positionLedgerService.reconcilePositionAgainstLedger(positionId, netQuantity, baseAssetForLedgerReconcile);
                if (!reconcileResult.matches()) {
                    // flattenTarget is about to be handed to emergencyFlatten() below, so
                    // correcting its quantity before that call means the flatten itself acts on
                    // the ledger's figure, not a locally-computed one it disagreed with. See
                    // ReconcileResult.resolvedQuantity's own javadoc.
                    BigDecimal resolvedQty = reconcileResult.resolvedQuantity(flattenTarget.isLedgerRecordingIncomplete());
                    if (resolvedQty.compareTo(flattenTarget.getQuantity()) != 0) {
                        flattenTarget.setQuantity(resolvedQty);
                    }
                    String reason = "Position ledger mismatch on a late-discovered, over-limit fill for " + order.getSymbol()
                        + ": the fill ledger reconstructs " + reconcileResult.ledgerQuantity() + " for this position, but "
                        + netQuantity + " was believed correct (and is about to be used for an emergency flatten) — "
                        + "automated trading is halted until this is manually investigated and resolved.";
                    profileOpt.ifPresent(p -> monitor.atomicHaltProfile(p, reason));
                    monitor.credentialService.audit(order.getUserId(), credential.getId(), credential.getBroker(),
                        "POSITION_LEDGER_MISMATCH_HALT", reason);
                    monitor.incidentService.raiseCritical(order.getUserId(), credential.getId(), positionId, order.getBrokerOrderId(),
                        order.getSymbol(), "POSITION_LEDGER_MISMATCH", reason);
                }
            } catch (Exception e) {
                monitor.log.warn("Position ledger reconciliation check failed for late-discovered over-limit fill on order {} (non-fatal, observability only): {}", order.getBrokerOrderId(), e.getMessage());
            }
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, flattenTarget,
                "Late-discovered fill exceeds concurrent-trade or exposure limits.");
            return;
        }

        Position position = new Position();
        // Reuses the id the fill-ledger recording already referenced, same as flattenTarget above.
        position.setId(positionId);
        position.setLedgerRecordingIncomplete(ledgerRecordingIncomplete);
        position.setUserId(order.getUserId());
        position.setCredentialId(credential.getId());
        position.setBroker(credential.getBroker());
        position.setMode(credential.getMode());
        position.setSymbol(order.getSymbol());
        position.setQuantity(netQuantity);
        position.setEntryExecutedQuantity(confirmedExecutedQty);
        position.setEntryOrderId(order.getBrokerOrderId());
        position.setSignalId(order.getSignalId());
        // This position was discovered here, by reconciliation, not by a live placement
        // decision, so triggerSource is set to the domain term for that rather than copied from
        // order.getTriggerSource() — copying it would mislabel a position as user-initiated
        // whenever the triggering order itself was.
        position.setTriggerSource("LATE_FILL_DISCOVERED");
        position.setOpenedAt(LocalDateTime.now()); // approximate — the real fill time isn't available from here, only that it's confirmed now
        position.setEntryFeeQuote(entryFee);
        position.setStatus("OPEN");
        position.setSlotReservationId(slotReservationId);
        position.setExposureReservationId(exposureReservationId);

        // netQuantity is derived from the same fills already recorded to the Fill Ledger above
        // (fillLedgerService.recordFills(...)), so the ledger's independent reconstruction can
        // cross-check this quantity, the same cross-check already wired at entry, OCO-close, and
        // flatten-close. Runs once here, before whichever branch below actually persists the
        // position, since the quantity itself doesn't differ between them.
        try {
            var reconcileResult = monitor.positionLedgerService.reconcilePositionAgainstLedger(positionId, netQuantity, baseAssetForLedgerReconcile);
            if (!reconcileResult.matches()) {
                // Derived before the position is first saved below — see
                // ReconcileResult.resolvedQuantity's own javadoc.
                BigDecimal resolvedQty = reconcileResult.resolvedQuantity(position.isLedgerRecordingIncomplete());
                if (resolvedQty.compareTo(position.getQuantity()) != 0) {
                    position.setQuantity(resolvedQty);
                }
                String reason = "Position ledger mismatch on a late-discovered fill for " + order.getSymbol()
                    + ": the fill ledger reconstructs " + reconcileResult.ledgerQuantity() + " for this position, but "
                    + netQuantity + " was believed correct — automated trading is halted until this is manually "
                    + "investigated and resolved.";
                profileOpt.ifPresent(p -> monitor.atomicHaltProfile(p, reason));
                monitor.credentialService.audit(order.getUserId(), credential.getId(), credential.getBroker(),
                    "POSITION_LEDGER_MISMATCH_HALT", reason);
                monitor.incidentService.raiseCritical(order.getUserId(), credential.getId(), positionId, order.getBrokerOrderId(),
                    order.getSymbol(), "POSITION_LEDGER_MISMATCH", reason);
            }
        } catch (Exception e) {
            monitor.log.warn("Position ledger reconciliation check failed for late-discovered fill on order {} (non-fatal, observability only): {}", order.getBrokerOrderId(), e.getMessage());
        }

        if (!priceVerified) {
            position.setAvgEntryPriceUnverified(true);
            monitor.positionRepo.save(position);
            monitor.credentialService.audit(order.getUserId(), credential.getId(), credential.getBroker(), "LATE_FILL_DISCOVERED_UNVERIFIED_PRICE",
                "Order " + order.getBrokerOrderId() + " on " + order.getSymbol() + " confirmed filled (" + confirmedExecutedQty
                    + ") on a later reconciliation pass, but entry price could not be verified — emergency-flattening rather than "
                    + "leaving an unpriced, unprotected position undiscovered any longer.");
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "Late-discovered fill with no verifiable entry price to protect it against.");
            return;
        }

        position.setAvgEntryPrice(avgEntry);
        monitor.positionRepo.save(position);
        monitor.credentialService.audit(order.getUserId(), credential.getId(), credential.getBroker(), "LATE_FILL_DISCOVERED",
            "Order " + order.getBrokerOrderId() + " on " + order.getSymbol() + " confirmed filled (" + confirmedExecutedQty
                + " @ " + avgEntry + ") on a later reconciliation pass after initially showing no confirmed quantity — "
                + "position created and being protected now.");

        if (order.getStopLossTriggerPrice() == null || order.getTakeProfitPrice() == null) {
            monitor.credentialService.audit(order.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_RESIZE_INCOMPLETE",
                "No SL/TP recorded on order " + order.getBrokerOrderId() + " to protect this late-discovered fill with — emergency-flattening.");
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "No SL/TP price recorded to protect a late-discovered fill.");
            return;
        }

        BigDecimal stopLimit = order.getStopLossTriggerPrice().multiply(BigDecimal.ONE.subtract(monitor.resolveStopLossLimitGapPercent(order)));
        // Timestamp kept in the id basis for the same reason as the resize site: a retry of this
        // method for the same underlying order already gets a fresh position id (generated at
        // the top of this method), but the timestamp is extra, harmless insurance against any
        // scenario where that isn't true.
        String listClientOrderId = OrderService.generateClientOrderId("tv-l", position.getId() + ":LATEFILL:" + System.currentTimeMillis());

        // Same OMS wiring as every other OCO placement site.
        com.tradevision.model.Order lateFillOmsOrder;
        try {
            lateFillOmsOrder = monitor.orderService.create(order.getUserId(), credential.getId(), position.getId(),
                position.getSignalId(), position.getSymbol(), "SELL", "OCO", position.getQuantity(),
                order.getTakeProfitPrice(), listClientOrderId);
            // Same TP/SL/role stamping as every other OCO placement site.
            monitor.orderService.recordOrderRole(lateFillOmsOrder, "OCO_EXIT");
            lateFillOmsOrder.setTakeProfitPrice(order.getTakeProfitPrice());
            lateFillOmsOrder.setStopLossTriggerPrice(order.getStopLossTriggerPrice());
            lateFillOmsOrder.setStopLossLimitPrice(stopLimit);
            lateFillOmsOrder.setStopLossLimitGapPercent(monitor.resolveStopLossLimitGapPercent(order));
            monitor.orderService.markRiskAccepted(lateFillOmsOrder);
            monitor.orderService.markSubmitting(lateFillOmsOrder);
        } catch (Exception e) {
            monitor.log.warn("OMS setup for late-fill OCO placement failed (non-fatal, additive record only): {}", e.getMessage());
            lateFillOmsOrder = null;
        }

        // Sizing the exit OCO off the gross confirmedExecutedQty rather than netQuantity would
        // make the exchange reject the OCO outright (selling more than the account actually
        // holds), or worse, partially fill it unpredictably. position.getQuantity() is
        // netQuantity here (set above at position creation), so using it directly keeps this
        // consistent with what's actually recorded.
        // A lost lease at this point is handled differently from a simple abort: this position
        // was just created by this same method call, has no existing OCO to fall back on, and
        // the next-pass unprotected-position check only ever closes an unprotected position
        // whose balance is already gone — it never re-attempts protection for one that's still
        // genuinely held. A plain early return here would leave this position open and
        // completely naked indefinitely. Emergency-flattening instead follows this method's
        // "protect or flatten, never strand" principle, and is safe to do even with the
        // reconciliation lease gone since emergencyFlatten acquires its own separate,
        // position-specific lock ("flatten:" + position.getId()), independent of this
        // credential-level lease.
        if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
            monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before placeExitOco in "
                + "createPositionForLateDiscoveredFill (position {}) -- another instance may now own this lock. Emergency-flattening "
                + "rather than leaving this newly-created position naked.", credential.getId(), position.getId());
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "Lost the reconciliation lock immediately before this late-discovered fill could be protected with an OCO.");
            return;
        }
        // Same pre-submission durability as the resize-OCO call site above.
        String protectionAttemptId2 = monitor.createProtectionAttempt(position, listClientOrderId, position.getQuantity(),
            order.getTakeProfitPrice(), order.getStopLossTriggerPrice());
        // Same LIVE-scoped halt-before-exchange-call as the resize-OCO call site above — see
        // haltForProtectionAttemptPersistenceFailure's own javadoc.
        if (protectionAttemptId2 == null && credential.getMode() == BrokerMode.LIVE) {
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
        // Same exchangeCallStartedAt stamping as the resize-OCO call site above.
        if (lateFillOmsOrder != null) {
            try {
                monitor.orderService.markExchangeCallStarted(lateFillOmsOrder);
            } catch (Exception e) {
                monitor.log.warn("Could not stamp exchangeCallStartedAt for late-fill OCO order {} (non-fatal, additive record only): {}", lateFillOmsOrder.getId(), e.getMessage());
            }
        }
        OcoOrderResult oco = ProtectionOrders.place(monitor.mongoTemplate, adapter, apiKey, apiSecret, credential.getMode(), position,
            order.getTakeProfitPrice(), order.getStopLossTriggerPrice(), stopLimit, listClientOrderId);
        monitor.resolveProtectionAttempt(protectionAttemptId2, oco.success());
        // The very first thing after the exchange call succeeds, before any other processing —
        // same as the resize-OCO call site above. See createOrphanForOco's own javadoc.
        String orphanId2 = (oco.success() && oco.ocoOrderListId() != null)
            ? monitor.createOrphanForOco(position, oco.ocoOrderListId(), oco.actualProtectedQuantity())
            : null;
        // Same base-asset-fee handling as every other OCO placement site — see
        // Position.protectedQuantity's own field javadoc.
        if (oco.success() && oco.actualProtectedQuantity() != null) {
            position.setProtectedQuantity(oco.actualProtectedQuantity());
        }
        if (lateFillOmsOrder != null) {
            try {
                monitor.orderService.recordOcoPlacementResult(lateFillOmsOrder, oco);
            } catch (Exception e) {
                monitor.log.warn("OMS recordOcoPlacementResult failed for late-fill OCO order {} (non-fatal, additive record only): {}", lateFillOmsOrder.getId(), e.getMessage());
            }
        }

        if (oco.success()) {
            monitor.atomicSetOcoPlaced(position, oco.ocoOrderListId(), oco.actualProtectedQuantity(), orphanId2);
            monitor.credentialService.audit(order.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_RESIZED",
                "Late-discovered fill on " + position.getSymbol() + " now protected with a fresh OCO.");
        } else {
            monitor.credentialService.audit(order.getUserId(), credential.getId(), credential.getBroker(), "PROTECTION_RESIZE_FAILED",
                "Could not protect late-discovered fill on " + position.getSymbol() + ": " + oco.errorMessage()
                    + " — emergency-flattening rather than leaving it naked.");
            // Records a known-but-not-active OCO before flattening, the same as the other
            // placeExitOco failure branches, letting emergencyFlatten's own state machine
            // verify fill state rather than discarding it here.
            if (oco.ocoOrderListId() != null) {
                monitor.atomicSetOcoPlaced(position, oco.ocoOrderListId(), null, orphanId2);
            }
            monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                "Could not place protection for a late-discovered fill: " + oco.errorMessage());
        }
    }
}
