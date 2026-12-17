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

/** Finishes work a crash or lost reply left half done: flattens, protection attempts, orphaned OCOs. Part of {@link PositionMonitorService}, whose collaborators it uses. */
final class InterruptedWorkRecovery {

    private final PositionMonitorService monitor;

    InterruptedWorkRecovery(PositionMonitorService monitor) {
        this.monitor = monitor;
    }

    /**
     * Recovers a position left stuck in FLATTENING by a process crash mid-flatten.
     * PositionSafetyService.attemptFlatten transitions OPEN->FLATTENING atomically before its
     * first real exchange call, but a crash between that transition and the flatten's real
     * outcome being recorded would otherwise leave the position silently stuck forever, with no
     * code path watching for it. A normal, successful flatten resolves synchronously within the
     * same request, in seconds; this reconciliation pass runs every 60 seconds, so any position
     * still found in FLATTENING here is already a strong, sufficient signal something went
     * wrong, with no separate time threshold needed.
     *
     * Deliberately does not automatically retry the sell itself. Re-entering the sell flow from
     * a FLATTENING starting state (rather than attemptFlatten's OPEN starting assumption) would
     * either duplicate meaningful parts of that method's logic, or fail outright since the
     * position is already FLATTENING, not OPEN. An automated retry on top of an ambiguous,
     * already-once-failed state risks introducing a new bug rather than being a safe default.
     * Instead, this determines the actual outcome from ground truth and either resolves the
     * position to the correct terminal state or escalates for manual attention, never guessing.
     *
     * Resolution looks up this position's most recent flatten attempt order and queries the
     * exchange for that specific order's real status by clientOrderId — ground truth about this
     * exact order, rather than an inference from account-wide balance that could have moved for
     * unrelated reasons (manual exchange activity, another process, an asset transfer). Balance
     * is used only as a fallback, when no order record can be found at all or the exchange-side
     * lookup itself fails.
     */
    void recoverStuckFlattening(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        List<Position> stuck = monitor.positionRepo.findByCredentialIdAndStatus(credential.getId(), "FLATTENING");
        if (stuck.isEmpty()) return;
        String apiKey = monitor.credentialService.decrypt(credential, true);
        String apiSecret = monitor.credentialService.decrypt(credential, false);
        for (Position position : stuck) {
            // Each stuck position here can involve up to two network-bound exchange calls (the
            // order-status lookup, and the balance fallback), so the lock is renewed per
            // position in this loop rather than only once at the start of the method — the
            // same discipline reconcileOpenPositions applies for the same reason.
            if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                monitor.log.warn("Could not renew reconciliation lock for credential {} mid-loop in recoverStuckFlattening (before position {}) "
                    + "-- another instance may now own this lock. Stopping the rest of this loop rather than continuing to mutate shared "
                    + "state without exclusive ownership confirmed.", credential.getId(), position.getId());
                return;
            }
            try {
                List<Order> flattenOrders = monitor.omsOrderRepo.findByPositionIdAndOrderRoleOrderByCreatedAtDesc(position.getId(), "FLATTEN");
                Boolean confirmedFilled = null; // null = no definitive order-level answer, fall back to balance
                // When no OMS Order record exists at all for this position's flatten (the OMS
                // setup itself failed at submission time, a known, accepted non-fatal case in
                // attemptFlatten), this falls back to the minimal, durable FlattenAttempt record
                // instead of skipping straight to the weaker balance heuristic — the same
                // definitive, order-status-level answer the OMS-Order path provides, just
                // sourced from the lighter-weight record when the fuller one never got created.
                String mostRecentFlattenClientOrderId = null;
                if (!flattenOrders.isEmpty() && flattenOrders.get(0).getClientOrderId() != null) {
                    mostRecentFlattenClientOrderId = flattenOrders.get(0).getClientOrderId();
                } else {
                    try {
                        var attempts = monitor.flattenAttemptRepo.findByPositionIdOrderByCreatedAtDesc(position.getId());
                        if (!attempts.isEmpty()) {
                            mostRecentFlattenClientOrderId = attempts.get(0).getClientOrderId();
                            monitor.log.info("No OMS Order record found for stuck-FLATTENING position {} -- using the durable FlattenAttempt "
                                + "record's own clientOrderId ({}) instead of falling straight to the balance heuristic.",
                                position.getId(), mostRecentFlattenClientOrderId);
                        }
                    } catch (Exception e) {
                        monitor.log.warn("Could not query FlattenAttempt records for position {}: {}", position.getId(), e.getMessage());
                    }
                }
                // Both the OMS Order and the FlattenAttempt record can be missing if Mongo was
                // unavailable at exactly the wrong moment while the real exchange sell still
                // succeeded, since attemptFlatten's FlattenAttempt insert is itself best-effort
                // (a naked position is considered more dangerous than an unrecorded emergency
                // sell). To recover without relying on either durable record surviving,
                // attemptFlatten's clientOrderId is deterministic
                // (generateClientOrderId("tv-flat", positionId + ":FLATTEN:" + flattenEpisode +
                // ":" + attempt), always attempt 0 or 1), so recovery can independently re-derive
                // it and query the exchange directly. flattenEpisode is included in the basis
                // since the same position can legitimately go through more than one flatten
                // episode over its lifetime (a recovered partial flatten can put it back to
                // OPEN); this stuck position is already loaded with its current, durably-stamped
                // flattenEpisode value, which is the one attemptFlatten used for this attempt.
                if (mostRecentFlattenClientOrderId == null) {
                    for (int attempt = 1; attempt >= 0; attempt--) {
                        String derivedId = com.tradevision.service.OrderService.generateClientOrderId("tv-flat",
                            position.getId() + ":FLATTEN:" + position.getFlattenEpisode() + ":" + attempt);
                        try {
                            var derivedStatus = adapter.getOrderStatusByClientOrderId(apiKey, apiSecret, credential.getMode(),
                                position.getSymbol(), derivedId);
                            if (derivedStatus != null && derivedStatus.status() != null) {
                                mostRecentFlattenClientOrderId = derivedId;
                                monitor.log.info("No OMS Order or FlattenAttempt record found for stuck-FLATTENING position {} -- "
                                    + "independently re-derived and confirmed a real order at the deterministic clientOrderId {} "
                                    + "(attempt {}), instead of falling straight to the balance heuristic.",
                                    position.getId(), derivedId, attempt);
                                break;
                            }
                        } catch (Exception e) {
                            // Genuinely no order exists at this derived id (or the query itself
                            // failed) -- try the other attempt number before giving up.
                        }
                    }
                }
                BigDecimal partialExecutedQty = null;
                BigDecimal partialAvgPrice = null;
                if (mostRecentFlattenClientOrderId != null) {
                    try {
                        var orderStatus = adapter.getOrderStatusByClientOrderId(apiKey, apiSecret, credential.getMode(),
                            position.getSymbol(), mostRecentFlattenClientOrderId);
                        // A broker-reported FILLED status means the requested order filled, not
                        // necessarily that the whole position was sold — a flatten sell capped
                        // below the real position size (e.g. free balance < internal quantity)
                        // can fully fill its own smaller target while the real position still
                        // has a genuine remainder. A FILLED order whose executedQty is less than
                        // the real position size is therefore routed through the same
                        // partial-handling path below used for a PARTIALLY_FILLED status, reusing
                        // its remaining-quantity math. confirmedFilled is only ever set true when
                        // executedQty is genuinely positive and covers the whole real position —
                        // a null, zero, or negative executedQty (which can happen on a malformed
                        // or field-missing broker response) falls through with confirmedFilled
                        // left null, which the "no order-level truth" branch further below
                        // correctly treats as STUCK_FLATTENING_UNKNOWN + halt rather than
                        // inferring a full close.
                        if ("FILLED".equalsIgnoreCase(orderStatus.status())) {
                            if (orderStatus.executedQty() != null && orderStatus.executedQty().signum() > 0
                                    && orderStatus.executedQty().compareTo(position.getQuantity()) < 0) {
                                partialExecutedQty = orderStatus.executedQty();
                                partialAvgPrice = orderStatus.avgPrice();
                            } else if (orderStatus.executedQty() != null && orderStatus.executedQty().signum() > 0
                                    && orderStatus.executedQty().compareTo(position.getQuantity()) >= 0) {
                                confirmedFilled = true;
                            }
                            // executedQty null, zero, or negative: confirmedFilled stays null --
                            // genuinely no usable order-level truth, never inferred as a full close.
                        } else if ("CANCELED".equalsIgnoreCase(orderStatus.status()) || "REJECTED".equalsIgnoreCase(orderStatus.status())
                                || "EXPIRED".equalsIgnoreCase(orderStatus.status())) {
                            confirmedFilled = false;
                        } else if ("PARTIALLY_FILLED".equalsIgnoreCase(orderStatus.status())
                                && orderStatus.executedQty() != null && orderStatus.executedQty().signum() > 0) {
                            partialExecutedQty = orderStatus.executedQty();
                            partialAvgPrice = orderStatus.avgPrice();
                        }
                        // Any other real status (NEW, UNKNOWN, or a PARTIALLY_FILLED with no
                        // usable executedQty) is genuinely ambiguous at the order level --
                        // left null, falls through to the balance-based fallback below
                        // rather than guessing.
                    } catch (Exception e) {
                        monitor.log.warn("Could not query exchange order status by clientOrderId for stuck-FLATTENING position {} ({}): {} "
                            + "-- falling back to balance as supporting evidence.", position.getId(), position.getSymbol(), e.getMessage());
                    }
                }

                if (partialExecutedQty != null) {
                    BigDecimal remaining = position.getQuantity().subtract(partialExecutedQty);
                    var symbolRules = adapter.getSymbolRules(position.getSymbol(), credential.getMode());
                    boolean isDust = symbolRules.minQty() != null && remaining.compareTo(symbolRules.minQty()) < 0;
                    // closedQuantity accumulates across separate flatten attempts rather than
                    // being overwritten by this leg's own amount, since multiple emergency-flatten
                    // attempts across separate crashes/restarts is a real scenario this recovery
                    // method exists to handle: attempt 1 sells 0.4 (recorded), the process
                    // crashes again mid-attempt-2, attempt 2's recovery sells another 0.2 —
                    // closedQuantity must end up 0.6, the real cumulative total, not 0.2.
                    // Position.closedQuantity is a single running total for the position, not a
                    // per-leg log, so every downstream consumer expects it to be cumulative.
                    BigDecimal cumulativeClosedQuantity = (position.getClosedQuantity() != null ? position.getClosedQuantity() : BigDecimal.ZERO)
                        .add(partialExecutedQty);
                    monitor.log.warn("Recovered position {} ({}) stuck in FLATTENING -- the exchange's own order status confirms a PARTIAL "
                        + "fill: {} of {} sold, {} remaining{}. Correcting quantity accounting rather than closing the whole position. "
                        + "Cumulative closedQuantity across all flatten attempts on this position: {}.",
                        position.getId(), position.getSymbol(), partialExecutedQty, position.getQuantity(), remaining,
                        isDust ? " (below minQty, treated as dust)" : "", cumulativeClosedQuantity);
                    monitor.mongoTemplate.updateFirst(
                        new org.springframework.data.mongodb.core.query.Query(
                            org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId()).and("status").is("FLATTENING")),
                        isDust
                            ? new org.springframework.data.mongodb.core.query.Update()
                                .set("status", "CLOSED_UNVERIFIED_PNL").set("closedAt", LocalDateTime.now())
                                .set("closedQuantity", cumulativeClosedQuantity).set("quantity", BigDecimal.ZERO)
                            : new org.springframework.data.mongodb.core.query.Update()
                                .set("status", "OPEN").set("closedQuantity", cumulativeClosedQuantity)
                                .set("quantity", remaining).set("avgEntryPriceUnverified", true),
                        Position.class);
                    monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(),
                        "STUCK_FLATTENING_RECOVERED_PARTIAL",
                        "Position " + position.getSymbol() + " (" + position.getId() + ") was found stuck in FLATTENING with a "
                            + "confirmed PARTIAL fill (" + partialExecutedQty + " of " + position.getQuantity() + " at avg price "
                            + partialAvgPrice + "; cumulative closedQuantity across all flatten attempts on this position: "
                            + cumulativeClosedQuantity + "). " + (isDust
                                ? "Remaining " + remaining + " is below the symbol's own minQty -- marked closed as dust residual."
                                : "Remaining " + remaining + " is still economically significant -- position quantity corrected, left "
                                    + "OPEN and unprotected. This P&L is approximate (order-status-level executedQty/avgPrice, not a full "
                                    + "fill-by-fill fee breakdown) -- needs manual review."));
                    monitor.incidentService.raiseCritical(position.getUserId(), credential.getId(), position.getId(), null, position.getSymbol(),
                        "STUCK_FLATTENING_PARTIAL_UNPROTECTED",
                        "Position " + position.getSymbol() + " (" + position.getId() + ") recovered from stuck FLATTENING with a "
                            + "confirmed partial fill -- " + (isDust ? "remaining quantity is dust and was closed automatically."
                                : "remaining " + remaining + " is still open and genuinely unprotected. Manual review required: this "
                                    + "application does not automatically retry a sell from an already-once-failed, ambiguous state."));
                    if (!isDust) {
                        monitor.riskProfileRepo.findByCredentialId(credential.getId()).ifPresent(p -> monitor.atomicHaltProfile(p,
                            "Position " + position.getSymbol() + " stuck in FLATTENING recovered with an unprotected partial-fill "
                                + "remainder — halted pending manual review."));
                    }
                    continue;
                }

                BigDecimal freeBalance = null;
                var rules = adapter.getSymbolRules(position.getSymbol(), credential.getMode());
                // Balance is fetched here only as supporting context for whoever investigates
                // manually. "Balance < minQty" cannot mathematically prove this exact flatten
                // order filled, since manual trading, a transfer, another application, another
                // worker, or any other unrelated balance movement could produce the identical
                // observation, so it must never drive the resolvedFilled decision itself.
                if (confirmedFilled == null && rules.baseAsset() != null) {
                    var balances = adapter.getBalance(apiKey, apiSecret, credential.getMode());
                    freeBalance = balances.stream()
                        .filter(b -> b.asset().equalsIgnoreCase(rules.baseAsset()))
                        .map(com.tradevision.service.broker.dto.AssetBalance::free)
                        .findFirst().orElse(BigDecimal.ZERO);
                }
                // resolvedFilled is never inferred from balance — only a genuine, order-level
                // FILLED confirmation can close a position from this recovery path. No
                // order-level truth at all is treated the same as a confirmed non-fill: never
                // auto-close, always escalate.
                boolean resolvedFilled = confirmedFilled != null && confirmedFilled;
                boolean noOrderLevelTruthAtAll = confirmedFilled == null;
                String evidenceBasis = confirmedFilled != null
                    ? "the exchange's own definitive order status for this specific flatten attempt"
                    : "no order-level truth available at all (no flatten order on record, or the exchange lookup itself failed) -- "
                        + "account balance (" + freeBalance + ") is supporting context only, and per this application's own policy is "
                        + "never sufficient on its own to prove this exact flatten order filled";

                if (resolvedFilled) {
                    monitor.log.warn("Recovered position {} ({}) stuck in FLATTENING -- {} confirms the sell went through. Marking closed.",
                        position.getId(), position.getSymbol(), evidenceBasis);
                    // Order matters here: confirm exchange truth first (resolvedFilled, above),
                    // then atomically close the Position, then release the exact reservation
                    // IDs (both release*() helpers are idempotent, so this is safe even if
                    // another reconciliation path already released either one), then mark
                    // ExecutionContext CLOSED. Without releasing the reservations and marking
                    // ExecutionContext closed, both reservation records would stay durably
                    // active against a position that no longer exists.
                    monitor.mongoTemplate.updateFirst(
                        new org.springframework.data.mongodb.core.query.Query(
                            org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId()).and("status").is("FLATTENING")),
                        new org.springframework.data.mongodb.core.query.Update()
                            .set("status", "CLOSED_UNVERIFIED_PNL").set("closedAt", LocalDateTime.now())
                            .set("closedQuantity", position.getQuantity()).set("quantity", BigDecimal.ZERO),
                        Position.class);
                    monitor.releaseSlotForClosedPosition(position); // also marks the ExecutionContext CLOSED (shared close point)
                    monitor.releaseExposureForClosedPosition(position);
                    monitor.credentialService.audit(position.getUserId(), credential.getId(), credential.getBroker(), "STUCK_FLATTENING_RECOVERED_CLOSED",
                        "Position " + position.getSymbol() + " (" + position.getId() + ") was found stuck in FLATTENING by this "
                            + "reconciliation pass -- " + evidenceBasis + ". Marked closed.");
                } else {
                    String incidentType = noOrderLevelTruthAtAll ? "STUCK_FLATTENING_UNKNOWN" : "STUCK_FLATTENING_UNRESOLVED";
                    monitor.log.error("Recovered position {} ({}) stuck in FLATTENING -- {}{} This position is genuinely unprotected. Escalating "
                        + "rather than automatically retrying.", position.getId(), position.getSymbol(), evidenceBasis,
                        noOrderLevelTruthAtAll ? "" : " shows the sell did NOT go through.");
                    monitor.incidentService.raiseCritical(position.getUserId(), credential.getId(), position.getId(), null, position.getSymbol(),
                        incidentType,
                        "Position " + position.getSymbol() + " (" + position.getId() + ") was found stuck in FLATTENING by this "
                            + "reconciliation pass, and " + evidenceBasis + " -- this position is genuinely unprotected. Manual review "
                            + "required: this application does not automatically retry a sell from an already-once-failed, ambiguous state, "
                            + "and does not infer a fill from account balance alone when order-level truth is unavailable.");
                    monitor.riskProfileRepo.findByCredentialId(credential.getId()).ifPresent(p -> monitor.atomicHaltProfile(p,
                        "Position " + position.getSymbol() + " stuck in FLATTENING with an unresolved, unprotected sell — halted pending manual review."));
                }
            } catch (Exception e) {
                monitor.log.error("Could not verify exchange state for position {} ({}) stuck in FLATTENING: {} -- leaving it stuck for the next "
                    + "reconciliation pass rather than guessing its real state.", position.getId(), position.getSymbol(), e.getMessage());
            }
        }
    }

    /**
     * Recovers orphaned OCO records — OCOs that were successfully placed on the exchange but
     * whose local position update may not have been durably recorded. For each unresolved
     * orphan on this credential: if the position it was meant for still exists, is still OPEN,
     * and has no OCO recorded, the original failure was likely just a transient race, so this
     * re-attempts the same atomic set now, which should succeed this time. Otherwise the
     * position genuinely can't take this OCO back (closed, deleted, or already protected by a
     * different one since), so the remaining question is the exchange's own truth about this
     * specific orphaned OCO: still active and genuinely dangling (escalated, since a live,
     * unattached order affecting this account's real balance is a real risk) or already resolved
     * on its own (no further action needed, since Binance's OCO legs are mutually exclusive, so
     * a naturally filled/canceled leg needs nothing further).
     */
    /**
     * Recovery half of the pre-submission ProtectionAttempt mechanism (see its own class
     * javadoc): finds any attempt genuinely stuck in SUBMITTING, meaning the exchange call never
     * got a chance to resolve it locally, most likely because this process crashed somewhere
     * between creating the record and receiving the exchange's response, and asks the exchange
     * directly, by the deterministic client id this record has always had, what actually
     * happened.
     *
     * If the exchange confirms an OCO genuinely exists and is still active for this client id,
     * but this application's position has no matching ocoOrderListId recorded (the crash
     * happened before that could be set), this escalates for manual investigation rather than
     * attempting full automated re-attachment, since that would need the real orderListId, which
     * is not currently exposed as its own field. Escalating with the exact listClientOrderId is
     * still a meaningful capability, since without it this scenario would leave no durable trace
     * anywhere in this application.
     */
    void recoverStuckProtectionAttempts(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        var cutoff = LocalDateTime.now().minusMinutes(2);
        // Bounded to RECOVERY_BATCH_SIZE per reconciliation cycle, oldest-first, so the most
        // overdue attempts get processed first and a large backlog on one credential can't make
        // one reconciliation cycle process every stuck record across all of history in a single
        // pass. Any remainder is picked up on the next scheduled pass.
        var pageable = org.springframework.data.domain.PageRequest.of(0, monitor.RECOVERY_BATCH_SIZE,
            org.springframework.data.domain.Sort.by("createdAt").ascending());
        List<com.tradevision.model.ProtectionAttempt> stuck = monitor.protectionAttemptRepo.findByStatusAndCreatedAtBefore("SUBMITTING", cutoff, pageable);
        stuck = stuck.stream().filter(a -> credential.getId().equals(a.getCredentialId())).toList();
        if (stuck.isEmpty()) return;
        String apiKey = monitor.credentialService.decrypt(credential, true);
        String apiSecret = monitor.credentialService.decrypt(credential, false);
        for (var attempt : stuck) {
            if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                monitor.log.warn("Could not renew reconciliation lock for credential {} mid-loop in recoverStuckProtectionAttempts (before "
                    + "attempt {}) -- another instance may now own this lock. Stopping the rest of this loop.", credential.getId(), attempt.getId());
                return;
            }
            try {
                Position position = monitor.positionRepo.findById(attempt.getPositionId()).orElse(null);
                // A non-null position.getOcoOrderListId() only proves the position has some OCO
                // recorded, not that it is the one this attempt placed or that it is still
                // active — an old OCO can finish (ALL_DONE) just as a new ProtectionAttempt is
                // created for a fresh OCO, and a crash before the new OCO is recorded would
                // otherwise leave the stale old orderListId looking like valid proof of
                // protection. So when the position has a recorded OCO, its status is verified as
                // genuinely still active on the exchange before trusting it; a stale,
                // already-finished OCO falls through to the identity check below instead.
                if (position != null && position.getOcoOrderListId() != null) {
                    boolean recordedOcoStillActive;
                    try {
                        var recordedOcoStatus = adapter.getOcoStatus(apiKey, apiSecret, credential.getMode(), position.getOcoOrderListId());
                        recordedOcoStillActive = recordedOcoStatus != null && !"ALL_DONE".equalsIgnoreCase(recordedOcoStatus.listStatus());
                    } catch (Exception e) {
                        monitor.log.warn("Could not verify position {}'s own recorded OCO {} against the exchange while resolving stuck "
                            + "ProtectionAttempt {} -- treating it as unverified rather than assuming it's still active.",
                            position.getId(), position.getOcoOrderListId(), attempt.getId(), e.getMessage());
                        recordedOcoStillActive = false;
                    }
                    if (recordedOcoStillActive) {
                        monitor.resolveProtectionAttempt(attempt.getId(), true);
                        continue;
                    }
                    monitor.log.warn("ProtectionAttempt {} (position {}, {}): the position's own recorded OCO {} is stale (not genuinely active "
                        + "on the exchange) -- not trusting it as proof of protection for this attempt. Checking this attempt's own "
                        + "client id directly instead.", attempt.getId(), position.getId(), attempt.getSymbol(), position.getOcoOrderListId());
                }
                var ocoStatus = adapter.getOcoStatusByClientOrderId(apiKey, apiSecret, credential.getMode(), attempt.getListClientOrderId());
                if ("REJECT".equalsIgnoreCase(ocoStatus.listStatus()) || ocoStatus.legs().isEmpty()) {
                    // Binance has no record of this client id at all -- the exchange call
                    // genuinely never went through (crashed before it could even be sent, or the
                    // request itself failed outright). Nothing to reconcile.
                    monitor.resolveProtectionAttempt(attempt.getId(), false);
                    continue;
                }
                // Resolution order: attempt auto-attach first, auto-cancel second, and escalate
                // to a human only as the last resort when neither can be safely confirmed — see
                // OcoStatusInfo's own class javadoc for how the exchange-assigned orderListId
                // needed for auto-attach is obtained.
                if (ocoStatus.orderListId() == null) {
                    // A real OCO exists (legs are present), but its own exchange-assigned id
                    // still couldn't be extracted -- genuinely can't attach or cancel it without
                    // that id. This is the one case that must still escalate immediately: there
                    // is no safe automated action possible without the id itself.
                    monitor.log.error("ProtectionAttempt {} (position {}, {}): a real OCO exists for client id {} but its own exchange-assigned "
                        + "orderListId could not be extracted from the exchange's own response -- cannot safely auto-attach or "
                        + "auto-cancel without it. Escalating.", attempt.getId(), attempt.getPositionId(), attempt.getSymbol(), attempt.getListClientOrderId());
                    monitor.incidentService.raiseCritical(attempt.getUserId(), attempt.getCredentialId(), attempt.getPositionId(), null, attempt.getSymbol(),
                        "PROTECTION_ATTEMPT_STUCK_WITH_REAL_OCO",
                        "A real OCO exists on the exchange under client id " + attempt.getListClientOrderId() + " for " + attempt.getSymbol()
                            + " (position " + attempt.getPositionId() + "), but its own exchange-assigned orderListId could not be "
                            + "extracted from the exchange's own response. Manual reconciliation required: look up this exact client id "
                            + "directly on Binance (GET /api/v3/orderList with origClientOrderId=" + attempt.getListClientOrderId()
                            + ") to find the real orderListId, then attach or cancel it manually.");
                    continue;
                }

                boolean ocoGenuinelyFinished = "ALL_DONE".equalsIgnoreCase(ocoStatus.listStatus());
                boolean positionCanTakeThisOco = position != null && "OPEN".equals(position.getStatus())
                    && position.getOcoOrderListId() == null && !ocoGenuinelyFinished;

                if (positionCanTakeThisOco) {
                    // The protected quantity is derived from the recovered OCO's own SELL
                    // leg(s), the same real number the normal (non-recovery) OCO path trusts via
                    // OcoOrderResult.actualProtectedQuantity, rather than assumed to equal the
                    // position's own recorded quantity — the exchange's real SELL leg quantity
                    // can differ due to base-asset fees, step-size rounding, or exchange
                    // quantity normalization.
                    java.math.BigDecimal recoveredProtectedQuantity = ocoStatus.legs().stream()
                        .filter(leg -> "SELL".equalsIgnoreCase(leg.side()) && leg.origQty() != null && leg.origQty().signum() > 0)
                        .map(com.tradevision.service.broker.dto.OcoStatusInfo.Leg::origQty)
                        .findFirst()
                        .orElse(position.getQuantity()); // no leg carried a usable origQty at all -- fall back to the position's own figure rather than protecting zero
                    if (recoveredProtectedQuantity.compareTo(position.getQuantity()) != 0) {
                        monitor.log.warn("ProtectionAttempt {} (position {}, {}): recovered OCO's own real protected quantity ({}) differs from "
                            + "the position's own recorded quantity ({}) -- using the exchange's real figure, consistent with the normal "
                            + "(non-recovery) OCO path's own actualProtectedQuantity handling.",
                            attempt.getId(), attempt.getPositionId(), attempt.getSymbol(), recoveredProtectedQuantity, position.getQuantity());
                    }
                    // Step 1: auto-attach. The position is OPEN, unprotected, and this OCO is a
                    // real, still-active order this exact ProtectionAttempt was submitting --
                    // the safe, correct action is to durably record it, not ask a human to do
                    // this exact lookup-and-attach by hand.
                    boolean attached = monitor.atomicSetOcoPlaced(position, ocoStatus.orderListId(), recoveredProtectedQuantity, null);
                    if (attached) {
                        position.setProtectedQuantity(recoveredProtectedQuantity); // consistent with the normal OCO path's own in-memory update
                        monitor.log.warn("ProtectionAttempt {} (position {}, {}): auto-attached the real, active OCO (orderListId {}) found on "
                            + "the exchange under this attempt's own client id {} -- the crash-window scenario this mechanism exists to "
                            + "surface, resolved automatically.", attempt.getId(), attempt.getPositionId(), attempt.getSymbol(),
                            ocoStatus.orderListId(), attempt.getListClientOrderId());
                        monitor.credentialService.audit(attempt.getUserId(), attempt.getCredentialId(), credential.getBroker(), "PROTECTION_ATTEMPT_AUTO_ATTACHED",
                            "ProtectionAttempt " + attempt.getId() + " on " + attempt.getSymbol() + " (position " + attempt.getPositionId()
                                + "): automatically attached OCO " + ocoStatus.orderListId() + ", found active on the exchange under this "
                                + "attempt's own client id after a crash prevented recording it initially.");
                        monitor.resolveProtectionAttempt(attempt.getId(), true);
                        continue;
                    }
                    // atomicSetOcoPlaced's own failure path already raised OCO_PLACED_BUT_NOT_RECORDED
                    // and its own new orphan record -- falls through to the cancel/halt branches
                    // below, since attach did not actually succeed.
                    monitor.log.warn("ProtectionAttempt {} (position {}, {}): auto-attach did not actually succeed (the position likely changed "
                        + "concurrently) -- falling through to the auto-cancel branch.", attempt.getId(), attempt.getPositionId(), attempt.getSymbol());
                }

                if (!ocoGenuinelyFinished) {
                    // Step 2: auto-attach was either unsafe (position closed/already protected)
                    // or didn't actually succeed -- the position no longer needs (or can no
                    // longer safely take) this OCO, so the safe action is to cancel the real,
                    // still-active order rather than leave it dangling indefinitely.
                    try {
                        var cancelResult = adapter.cancelOco(apiKey, apiSecret, credential.getMode(), attempt.getSymbol(), ocoStatus.orderListId());
                        var verifyStatus = adapter.getOcoStatus(apiKey, apiSecret, credential.getMode(), ocoStatus.orderListId());
                        if (cancelResult.success() || "ALL_DONE".equalsIgnoreCase(verifyStatus.listStatus())) {
                            monitor.log.warn("ProtectionAttempt {} (position {}, {}): auto-cancelled OCO {} -- the position could not safely take "
                                + "it (closed, already protected by a different OCO, or auto-attach failed), and the exchange itself now "
                                + "confirms it's no longer active.", attempt.getId(), attempt.getPositionId(), attempt.getSymbol(), ocoStatus.orderListId());
                            monitor.credentialService.audit(attempt.getUserId(), attempt.getCredentialId(), credential.getBroker(), "PROTECTION_ATTEMPT_AUTO_CANCELLED",
                                "ProtectionAttempt " + attempt.getId() + " on " + attempt.getSymbol() + " (position " + attempt.getPositionId()
                                    + "): automatically cancelled OCO " + ocoStatus.orderListId() + " -- the position could not safely "
                                    + "take it, and the exchange confirms it's no longer active.");
                            monitor.resolveProtectionAttempt(attempt.getId(), false);
                            continue;
                        }
                        monitor.log.error("ProtectionAttempt {} (position {}, {}): attempted to auto-cancel OCO {}, but the exchange still confirms "
                            + "it as active (verify status {}) -- cancellation could not be confirmed. Escalating.",
                            attempt.getId(), attempt.getPositionId(), attempt.getSymbol(), ocoStatus.orderListId(), verifyStatus.listStatus());
                    } catch (Exception e) {
                        monitor.log.error("ProtectionAttempt {} (position {}, {}): auto-cancel of OCO {} itself failed: {} -- cannot confirm the "
                            + "order is genuinely gone. Escalating.", attempt.getId(), attempt.getPositionId(), attempt.getSymbol(),
                            ocoStatus.orderListId(), e.getMessage());
                    }
                }

                // Step 3 (final branch, not the first): neither auto-attach nor auto-cancel
                // could be safely confirmed, so this escalates to a hard halt and a critical
                // incident as the last resort, not the default response.
                monitor.log.error("ProtectionAttempt {} (position {}, {}) has been stuck in SUBMITTING for over 2 minutes. A real OCO exists "
                    + "under its own client id {} (orderListId {}, list status {}), but neither auto-attach nor auto-cancel could be "
                    + "safely confirmed. This is exactly the crash-window scenario ProtectionAttempt exists to surface.",
                    attempt.getId(), attempt.getPositionId(), attempt.getSymbol(), attempt.getListClientOrderId(), ocoStatus.orderListId(), ocoStatus.listStatus());
                monitor.incidentService.raiseCritical(attempt.getUserId(), attempt.getCredentialId(), attempt.getPositionId(), null, attempt.getSymbol(),
                    "PROTECTION_ATTEMPT_STUCK_WITH_REAL_OCO",
                    "A real OCO (orderListId " + ocoStatus.orderListId() + ") exists on the exchange under client id "
                        + attempt.getListClientOrderId() + " for " + attempt.getSymbol() + " (position " + attempt.getPositionId()
                        + "), but this application could neither safely auto-attach it to the position nor safely confirm cancelling it. "
                        + "Manual reconciliation required directly on the exchange.");
                // Deliberately NOT marking this resolved -- it stays SUBMITTING so a human
                // fixing it manually (or a future reconciliation pass) can still find it, same
                // "stays unresolved until the dangerous condition is actually gone" principle as
                // OrphanedOco's own escalation branch above.
            } catch (Exception e) {
                monitor.log.warn("Could not check stuck ProtectionAttempt {} (position {}, {}) against the exchange: {} -- leaving it in "
                    + "SUBMITTING for the next reconciliation pass rather than guessing.",
                    attempt.getId(), attempt.getPositionId(), attempt.getSymbol(), e.getMessage());
            }
        }
    }

    void recoverOrphanedOcos(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        var pageable = org.springframework.data.domain.PageRequest.of(0, monitor.RECOVERY_BATCH_SIZE,
            org.springframework.data.domain.Sort.by("createdAt").ascending());
        List<com.tradevision.model.OrphanedOco> orphans = monitor.orphanedOcoRepo.findByCredentialIdAndResolvedFalse(credential.getId(), pageable);
        if (orphans.isEmpty()) return;
        String apiKey = monitor.credentialService.decrypt(credential, true);
        String apiSecret = monitor.credentialService.decrypt(credential, false);
        for (com.tradevision.model.OrphanedOco orphan : orphans) {
            if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                monitor.log.warn("Could not renew reconciliation lock for credential {} mid-loop in recoverOrphanedOcos (before orphan {}) -- "
                    + "another instance may now own this lock. Stopping the rest of this loop rather than continuing to mutate shared "
                    + "state without exclusive ownership confirmed.", credential.getId(), orphan.getId());
                return;
            }
            try {
                Position position = monitor.positionRepo.findById(orphan.getPositionId()).orElse(null);
                // Before auto-attaching an orphaned OCO to a position, its identity is verified
                // against the exchange's live status: the OCO must still be active, every leg
                // must be a SELL, and the leg quantity must not meaningfully exceed the
                // position's own quantity. "OCO belongs to this credential" is already
                // structurally guaranteed, since this adapter/apiKey/apiSecret are scoped to one
                // credential and no code path here could return another credential's OCO — the
                // remaining checks (symbol, side, quantity, active status) are what actually
                // need verifying before trusting an auto-attach with real money.
                var ocoStatus = adapter.getOcoStatus(apiKey, apiSecret, credential.getMode(), orphan.getOcoOrderListId());
                if (position != null && "OPEN".equals(position.getStatus()) && position.getOcoOrderListId() == null) {
                    java.util.List<String> verificationFailures = new java.util.ArrayList<>();
                    // Fail closed on status: only a known, explicitly-accepted active status is
                    // trusted enough to auto-attach real protection to a position. Rejecting just
                    // "ALL_DONE" and silently trusting everything else would also trust "REJECT",
                    // a malformed/unexpected status string, or "UNKNOWN" (the adapter's own
                    // fallback when the exchange response itself didn't carry the field) -- none
                    // of which mean "genuinely active" either.
                    if (!"EXECUTING".equalsIgnoreCase(ocoStatus.listStatus())) {
                        verificationFailures.add("OCO is not in a known, explicitly-accepted active status (listStatus="
                            + ocoStatus.listStatus() + ", expected EXECUTING)");
                    }
                    if (ocoStatus.legs().isEmpty()) {
                        // No leg data at all means symbol, side, and quantity can't be verified --
                        // previously this was waved through as "nothing to check", which is
                        // exactly backwards: no data to verify is a reason to refuse, not a reason
                        // to skip the checks.
                        verificationFailures.add("OCO has no leg data at all -- cannot verify symbol, side, or quantity");
                    } else {
                        boolean allLegsMatchSymbol = true;
                        boolean allLegsAreSell = true;
                        boolean anyLegIncomplete = false;
                        java.math.BigDecimal maxLegQuantity = java.math.BigDecimal.ZERO;
                        for (var leg : ocoStatus.legs()) {
                            if (leg.symbol() == null || leg.side() == null || leg.origQty() == null) {
                                anyLegIncomplete = true;
                                continue;
                            }
                            if (!leg.symbol().equalsIgnoreCase(position.getSymbol())) allLegsMatchSymbol = false;
                            if (!"SELL".equalsIgnoreCase(leg.side())) allLegsAreSell = false;
                            if (leg.origQty().compareTo(maxLegQuantity) > 0) maxLegQuantity = leg.origQty();
                        }
                        if (anyLegIncomplete) {
                            verificationFailures.add("at least one OCO leg is missing symbol, side, or quantity data -- cannot verify its identity");
                        }
                        if (!allLegsMatchSymbol) {
                            verificationFailures.add("at least one OCO leg's symbol does not match this position's own symbol (" + position.getSymbol() + ")");
                        }
                        if (!allLegsAreSell) {
                            verificationFailures.add("at least one OCO leg is not SELL -- this OCO cannot be a valid exit protection for a long position");
                        }
                        if (position.getQuantity() != null && maxLegQuantity.signum() > 0
                            && maxLegQuantity.compareTo(position.getQuantity().multiply(BigDecimal.valueOf(1.02))) > 0) {
                            // Allow a small (2%) tolerance for legitimate step-size/normalization
                            // differences (see OcoStatusInfo.Leg.origQty's own field javadoc) --
                            // only a genuinely larger mismatch (this OCO protects meaningfully
                            // MORE than this position actually holds) is a real identity concern.
                            verificationFailures.add("OCO quantity (" + maxLegQuantity + ") exceeds the position's own actual quantity ("
                                + position.getQuantity() + ") by more than a reasonable tolerance");
                        }
                    }
                    if (!verificationFailures.isEmpty()) {
                        monitor.log.error("Orphaned OCO {} (position {}, {}): auto-attach verification failed -- {}. NOT auto-attaching; "
                            + "escalating for manual review instead.", orphan.getOcoOrderListId(), orphan.getPositionId(), orphan.getSymbol(),
                            String.join("; ", verificationFailures));
                        monitor.incidentService.raiseCritical(orphan.getUserId(), orphan.getCredentialId(), orphan.getPositionId(), null, orphan.getSymbol(),
                            "ORPHANED_OCO_AUTO_ATTACH_VERIFICATION_FAILED",
                            "Orphaned OCO " + orphan.getOcoOrderListId() + " for position " + orphan.getPositionId() + " (" + orphan.getSymbol()
                                + ") looked eligible for auto-attach (position OPEN, no OCO recorded), but failed exchange-side identity "
                                + "verification: " + String.join("; ", verificationFailures) + ". NOT auto-attached -- manual review required.");
                        continue;
                    }
                    monitor.log.warn("Orphaned OCO {} (position {}, {}): the position is still OPEN and still has no OCO recorded -- the "
                        + "original failure was a transient race, not a genuinely lost update. Re-attempting the same atomic set now.",
                        orphan.getOcoOrderListId(), orphan.getPositionId(), orphan.getSymbol());
                    // Deliberately passes null, not orphan.getId(), even though this orphan
                    // already exists: this call site immediately calls markOrphanResolved(orphan,
                    // ...) right below regardless of outcome, which itself does its own
                    // orphanedOcoRepo.save(orphan) -- reusing this orphan's own id here would mean
                    // atomicSetOcoPlaced's own delete-on-success deletes it, then
                    // markOrphanResolved's save() immediately re-creates the same document, just
                    // to mark it resolved. Not harmful, but wasteful and confusing. This call site
                    // never had the crash-window problem createOrphanForOco's own new callers
                    // exist to close anyway -- it's already re-processing an existing, durable
                    // orphan record, not placing a fresh, previously-untracked OCO.
                    boolean attached = monitor.atomicSetOcoPlaced(position, orphan.getOcoOrderListId(), orphan.getProtectedQuantity(), null);
                    if (attached) {
                        monitor.markOrphanResolved(orphan, "Re-attached to position " + orphan.getPositionId()
                            + " on a later reconciliation pass -- the position was still OPEN and unprotected.");
                    } else {
                        // If the update genuinely failed (e.g. the position closed concurrently
                        // between the read above and the update), atomicSetOcoPlaced already
                        // raised OCO_PLACED_BUT_NOT_RECORDED and created its own new orphan
                        // record for it. This original orphan record is left unresolved rather
                        // than marked resolved=true, so the still-genuinely-active exchange OCO
                        // doesn't silently disappear from future recovery passes.
                        monitor.log.warn("Re-attachment of orphaned OCO {} to position {} did not actually succeed (the position likely closed "
                            + "concurrently) -- leaving this orphan record unresolved so a future reconciliation pass keeps finding it.",
                            orphan.getOcoOrderListId(), orphan.getPositionId());
                    }
                    continue;
                }

                // The position can't take this OCO back (closed, gone, or already protected by
                // a different one) -- the only remaining question is this specific OCO's own
                // real state on the exchange.
                if (!"ALL_DONE".equalsIgnoreCase(ocoStatus.listStatus())) {
                    // Stays resolved=false so this orphan keeps being found and re-checked by
                    // every future pass until the exchange confirms it's actually done —
                    // "resolved" means the dangerous condition is gone, not merely that this
                    // application has looked at it once. Re-alerting is deduplicated: a fresh
                    // critical incident only fires on first escalation or once escalatedAt is
                    // over an hour stale, not on every single pass for the same known problem.
                    boolean shouldAlert = !orphan.isEscalated()
                        || orphan.getEscalatedAt() == null
                        || orphan.getEscalatedAt().isBefore(LocalDateTime.now().minusHours(1));
                    monitor.log.error("Orphaned OCO {} (position {}, {}) is STILL ACTIVE on the exchange, and this application's own database "
                        + "has no position to attach it to. This is a real, live order that can still affect this account's own actual "
                        + "balance.{}", orphan.getOcoOrderListId(), orphan.getPositionId(), orphan.getSymbol(),
                        shouldAlert ? " Escalating for manual action." : " Already escalated recently -- not re-alerting.");
                    if (shouldAlert) {
                        monitor.incidentService.raiseCritical(orphan.getUserId(), orphan.getCredentialId(), orphan.getPositionId(), null, orphan.getSymbol(),
                            "ORPHANED_OCO_STILL_ACTIVE",
                            "OCO " + orphan.getOcoOrderListId() + " for " + orphan.getSymbol() + " is still active on the exchange (list "
                                + "status " + ocoStatus.listStatus() + "), but this application has no position it can be durably attached "
                                + "to. Manual action required directly on the exchange: this application will not automatically cancel or "
                                + "otherwise act on an order it cannot durably track. This orphan will keep being re-checked on every future "
                                + "reconciliation pass until the exchange itself confirms it's no longer active.");
                        orphan.setEscalated(true);
                        orphan.setEscalatedAt(LocalDateTime.now());
                        monitor.orphanedOcoRepo.save(orphan);
                    }
                } else {
                    monitor.log.info("Orphaned OCO {} (position {}, {}) is no longer active on the exchange (list status ALL_DONE) -- no further "
                        + "action needed.", orphan.getOcoOrderListId(), orphan.getPositionId(), orphan.getSymbol());
                    monitor.markOrphanResolved(orphan, "Confirmed no longer active on the exchange (list status ALL_DONE) -- resolved on its own, "
                        + "no action needed.");
                }
            } catch (Exception e) {
                monitor.log.warn("Could not resolve orphaned OCO {} (position {}, {}): {} -- leaving it unresolved for the next reconciliation "
                    + "pass rather than guessing.", orphan.getOcoOrderListId(), orphan.getPositionId(), orphan.getSymbol(), e.getMessage());
            }
        }
    }

    void markOrphanResolved(com.tradevision.model.OrphanedOco orphan, String resolution) {
        orphan.setResolved(true);
        orphan.setResolvedAt(LocalDateTime.now());
        orphan.setResolution(resolution);
        monitor.orphanedOcoRepo.save(orphan);
    }
}
