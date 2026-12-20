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

/**
 * Polls broker state to keep local order/position records and risk accounting in sync with
 * what actually happened on the exchange:
 *
 *  - Entry orders still marked NEW get their real status via getOrderStatus(brokerOrderId) —
 *    ground truth by id, not a symbol-matching guess.
 *  - Open Positions with a protective OCO get polled via getOcoStatus(orderListId); once the
 *    list reports done, the position is closed with a real exit price and the P&L is computed
 *    and pushed into RiskEngineService.recordRealizedLoss, which is what actually drives the
 *    daily-loss kill switch.
 *
 * This is a polling-based implementation rather than a broker websocket user-data stream;
 * switching to a push-based feed would be a larger architectural change and is left for later.
 */
@Service
@RequiredArgsConstructor
public class PositionMonitorService {

    private final java.util.concurrent.ExecutorService watchdogConnections = daemonPool(4, "stop-watchdog-");
    /** Exchange reads only; nothing that changes state runs on these threads. */
    final java.util.concurrent.ExecutorService exchangeReads = daemonPool(8, "stop-read-");

    private static java.util.concurrent.ExecutorService daemonPool(int size, String name) {
        return java.util.concurrent.Executors.newFixedThreadPool(size, Thread.ofPlatform().daemon().name(name, 0).factory());
    }

    @jakarta.annotation.PreDestroy
    void shutDownWatchdogPools() {
        watchdogConnections.shutdown();
        exchangeReads.shutdown();
    }

    static final Logger log = LoggerFactory.getLogger(PositionMonitorService.class);
    /** Caps how many records recoverStuckProtectionAttempts and recoverOrphanedOcos process per cycle, so a large backlog can't make one recovery pass unbounded. */
    static final int RECOVERY_BATCH_SIZE = 200;
    // Configurable stop-limit gap used wherever this codebase derives a stop-limit price from a
    // stop-trigger price (initial placement, resize, late-fill discovery, entry-order-remainder
    // OCO placement) so widening the gap via application.properties takes effect consistently
    // everywhere, not just at initial placement.
    @org.springframework.beans.factory.annotation.Value("${app.trading.stop-loss-limit-gap-percent:0.005}")
    BigDecimal stopLossLimitGapPercent;

    /**
     * Resolves the stop-limit gap to use for a given order. Prefers the gap stamped on the
     * order record at its original placement time over the live config value, so that a config
     * change made while a position is open doesn't cause a later resize or re-placement to use
     * a different gap than the position's original OCO. Falls back to the live config value
     * only for a pre-existing record written before this field existed.
     */
    BigDecimal resolveStopLossLimitGapPercent(com.tradevision.model.Order order) {
        return order.getStopLossLimitGapPercent() != null ? order.getStopLossLimitGapPercent() : stopLossLimitGapPercent;
    }

    final BrokerCredentialRepository credentialRepo;
    // Repository for the unified OMS Order model, used for entry-order reconciliation.
    final com.tradevision.repository.OrderRepository omsOrderRepo;
    /**
     * Durable record of an emergency-flatten intent, written before submitting the exchange
     * sell so a crash between submission and confirmation can still be recovered correctly.
     */
    final com.tradevision.repository.FlattenAttemptRepository flattenAttemptRepo;
    final com.tradevision.repository.OrphanedOcoRepository orphanedOcoRepo;
    /**
     * Durable pre-submission record for an OCO placement, written before the exchange call so
     * that a crash between submitting the OCO and persisting its result locally can still be
     * recovered rather than leaving the position's protection state ambiguous.
     */
    final com.tradevision.repository.ProtectionAttemptRepository protectionAttemptRepo;
    final com.tradevision.repository.StrategyPlanRepository strategyPlanRepo;
    final StrategyPlanService strategyPlanService;
    final PositionRepository positionRepo;
    final org.springframework.data.mongodb.core.MongoTemplate mongoTemplate;
    final PositionSlotReservationService slotReservationService;
    final ExposureReservationService exposureReservationService;
    final com.tradevision.config.ShutdownState shutdownState;
    final IncidentService incidentService;
    final BrokerKeyHealthService brokerKeyHealth;

    /** Positions already alerted as "stuck-stop watchdog blind" (see handleStopTriggeredButUnfilled), so the 10s watchdog doesn't re-raise every tick. */
    final java.util.Set<String> stopWatchdogBlindPositions = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Provides request/operation-scoped execution context, full context in ExecutionContext's own class javadoc. */
    final ExecutionContextService executionContextService;
    final com.tradevision.config.StartupState startupState;
    final com.tradevision.config.TradingHeartbeatService heartbeatService;
    final FillLedgerService fillLedgerService;
    // Counts per-credential reconciliation failures. Reset to 0 immediately before the startup
    // reconciliation pass (see reconcileOnStartup) and read once that pass completes to decide
    // TRADING_ENABLED vs RECONCILIATION_FAILED, so trading stays disabled until startup
    // reconciliation has actually succeeded. Also incremented by later periodic cycles sharing
    // the same catch block, which is harmless since nothing reads the counter again after the
    // startup pass has already consumed it.
    final java.util.concurrent.atomic.AtomicInteger reconciliationFailureCount = new java.util.concurrent.atomic.AtomicInteger(0);
    final PositionSafetyService positionSafetyService;
    final RiskProfileRepository riskProfileRepo;
    final com.tradevision.repository.TradeCallRepository callRepo;
    // Feeds the ML learner from this service's own real, broker-confirmed fill outcomes (see
    // writeRealOutcomeBackToSignal), rather than relying solely on inferred outcomes elsewhere.
    final MLWeightService mlWeightService;
    final BrokerCredentialService credentialService;
    final RiskEngineService riskEngine;
    final List<BrokerAdapter> adapters;
    // Single, consolidated implementation of OCO/TP/SL/partial-exit P&L calculations, used so
    // every realized-P&L computation in this class shares the same verified formula.
    final RealizedPnlService realizedPnlService;
    // Cross-checks a closed position's full fill history against the expected net-zero
    // reconciliation, escalating a genuine mismatch to a halt rather than letting it pass silently.
    final PositionLedgerService positionLedgerService;
    // Creates and tracks the real OMS Order record for every OCO placement site in this class
    // (resize, late-fill protection, remainder re-protection), keeping the OMS authoritative.
    final OrderService orderService;

    Map<com.tradevision.model.BrokerType, BrokerAdapter> adapterMap;
    final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock> reconciliationLocks
        = new java.util.concurrent.ConcurrentHashMap<>();
    // Provides the real, cross-process reconciliation lock needed to run this service safely
    // across multiple instances. instanceId is generated once per JVM at startup — stable for
    // this process's whole lifetime and distinct from every other instance's id, which is
    // exactly what a lock "owner" identifier needs to be.
    final DistributedLockService distributedLockService;
    final String instanceId = java.util.UUID.randomUUID().toString();

    // Exposes this instance's lock-owner id so a test or external caller can acquire a real
    // distributed lock under the same identity this service uses internally (e.g. before
    // calling a method that renews against that lock).
    public String getInstanceId() {
        return instanceId;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000, scheduler = "reconciliationScheduler")
    public void reconcile() {
        doReconcile();
    }

    /**
     * Reconciles against real broker state as soon as the app is up, rather than waiting for
     * the scheduler's initial delay. This does not provide full crash-survivability (there is
     * no persisted event log or replay of missed signals) — it just closes the specific, cheap
     * gap where open positions would otherwise sit unverified for a while after every restart.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void reconcileOnStartup() {
        log.info("Running immediate position/order reconciliation on startup.");
        startupState.markReconciling();
        reconciliationFailureCount.set(0);
        doReconcile();
        startupState.markComplete(reconciliationFailureCount.get() == 0);
    }

    /**
     * Fast watchdog pass that re-checks OCO-protected positions for a triggered-but-unfilled
     * stop-limit leg every 10 seconds, rather than waiting for the main 60-second reconciliation
     * cadence. It calls the same detection logic as the main reconciliation path
     * (reconcileOcoProtectedPosition / handleStopTriggeredButUnfilled), scoped to only the OPEN
     * positions that actually have a live OCO — the rest of full reconciliation (entry-order
     * reconciliation, orphaned-OCO recovery, stuck-protection-attempt recovery, max-hold/
     * end-of-session/risk-exit enforcement) stays on the slower cadence since running all of
     * that every 10 seconds would multiply broker API load for no safety benefit; none of those
     * other steps are as time-critical as a fast-moving stop-loss.
     *
     * Uses the same per-credential locking as the main reconciliation path (the JVM-local
     * reconciliationLocks entry, then the distributed lock) so the two can never mutate the
     * same credential's positions concurrently — whichever is already running for a given
     * credential, the other simply skips that credential for this cycle and retries on its own
     * next tick.
     */
    @Scheduled(fixedDelay = 10_000, initialDelay = 20_000, scheduler = "watchdogScheduler")
    public void watchExitProtection() {
        if (shutdownState.isShuttingDown()) return;
        // Connections are independent (each has its own locks), so a slow one does not delay the rest.
        List<java.util.concurrent.Future<?>> running = new java.util.ArrayList<>();
        for (BrokerCredential credential : credentialRepo.findAll()) {
            if (!credential.isActive() && !positionRepo.existsByCredentialIdAndStatusIn(credential.getId(), java.util.Set.of("OPEN"))) {
                continue;
            }
            if (shutdownState.isShuttingDown()) return;
            running.add(watchdogConnections.submit(() -> {
            try {
                if (shutdownState.isShuttingDown()) return;
                watchExitProtectionForCredential(credential);
            } catch (Exception e) {
                log.warn("Exit-protection watchdog pass failed for credential {} (non-fatal -- the next 10s tick retries, and the "
                    + "60s main reconciliation pass remains the authoritative backstop regardless): {}", credential.getId(), e.getMessage());
            }
            }));
        }
        for (java.util.concurrent.Future<?> task : running) {
            try {
                task.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (java.util.concurrent.ExecutionException e) {
                log.warn("Exit-protection watchdog task failed: {}", e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
            }
        }
    }

    void watchExitProtectionForCredential(BrokerCredential credential) {
        new ExitProtectionWatchdog(this).watchExitProtectionForCredential(credential);
    }

    /**
     * Estimates the minimum account balance that should still be held if a position is
     * genuinely still open. Comparing a position's quantity against raw free balance alone
     * conflates several distinct things: coins locked in other open orders (free alone
     * understates real holdings), and coins belonging to this credential's other open
     * positions in the same symbol, which compete for the same balance pool. This computation
     * uses free+locked as the account's actual total holding, and subtracts what this
     * credential's other open positions in the same symbol should account for, isolating what
     * should remain for the position actually being checked.
     *
     * Known limitation: this cannot distinguish coins the user holds for reasons unrelated to
     * this bot (e.g. personal holdings in the same asset) from the bot's own position, since
     * spot balances are fungible and the exchange has no way to tag which coins belong to which
     * bot position. A full per-position asset ledger would be needed to close that gap
     * completely; this balance-based check is a practical approximation, not a full solution.
     */
    BigDecimal expectedMinimumBalanceForPosition(String credentialId, Position position) {
        List<Position> otherOpenPositionsSameSymbol = positionRepo.findByCredentialIdAndStatus(credentialId, "OPEN").stream()
            .filter(p -> !p.getId().equals(position.getId()))
            .filter(p -> p.getSymbol().equalsIgnoreCase(position.getSymbol()))
            .toList();
        BigDecimal othersQuantity = otherOpenPositionsSameSymbol.stream()
            .map(Position::getQuantity)
            .filter(java.util.Objects::nonNull)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        return position.getQuantity().add(othersQuantity);
    }

    /** Total account holding (free+locked) for an asset, used instead of free alone — see expectedMinimumBalanceForPosition's javadoc. */
    BigDecimal totalHeldBalance(List<com.tradevision.service.broker.dto.AssetBalance> balances, String asset) {
        return balances.stream()
            .filter(b -> b.asset().equalsIgnoreCase(asset))
            .map(b -> (b.free() != null ? b.free() : BigDecimal.ZERO).add(b.locked() != null ? b.locked() : BigDecimal.ZERO))
            .findFirst().orElse(BigDecimal.ZERO);
    }

    /**
     * Releases a position's exposure reservation once it is genuinely closed. Exposure stays
     * reserved for a position's entire OPEN lifetime, not just the brief order-placement
     * window, mirroring how slotReservationService.release() works. Uses closedQuantity (not
     * quantity, which is already zeroed by the time this runs) and avgEntryPrice as the best
     * available estimate of what the reservation represented. A position with an
     * unverified/unknown entry price releases nothing here, since there is no reliable dollar
     * figure to release; the periodic reconcile() call self-heals any resulting drift, the same
     * way it already does for the slot count.
     */
    void releaseExposureForClosedPosition(Position position) {
        // Prefer releasing the exact reservation by id when the position has one, since the
        // recomputed quantity*avgEntryPrice value can legitimately differ from the original
        // quantity*livePrice reservation. Positions that predate the reservation-id field fall
        // back to the amount-based approximation below.
        if (position.getExposureReservationId() != null) {
            exposureReservationService.release(position.getExposureReservationId());
            return;
        }
        if (position.getAvgEntryPrice() == null || position.isAvgEntryPriceUnverified()) return;
        BigDecimal qty = position.getClosedQuantity() != null ? position.getClosedQuantity() : position.getQuantity();
        if (qty == null || qty.signum() <= 0) return;
        exposureReservationService.release(position.getCredentialId(), position.getSymbol(), qty.multiply(position.getAvgEntryPrice()));
    }

    /**
     * Releases a position's slot reservation(s) once it is genuinely closed, using the same
     * id-first/fallback pattern as releaseExposureForClosedPosition for both slot-reservation
     * tiers. Centralized here since this method is called from every close-time site in this
     * class, so a slot release can't be missed at any individual call site.
     */
    void releaseSlotForClosedPosition(Position position) {
        if (position.getSlotReservationId() != null) {
            slotReservationService.release(position.getSlotReservationId());
        } else {
            slotReservationService.releaseByKey(position.getCredentialId());
        }
        if (position.getPlanSlotReservationId() != null) {
            slotReservationService.release(position.getPlanSlotReservationId());
        }
        // This is the shared release point reached from every close path in this class, making
        // it the one place that reliably marks an execution's lifecycle CLOSED regardless of
        // which specific close path triggered it.
        executionContextService.recordClosedByPositionId(position.getId());
    }

    void doReconcile() {
        // Stops a new reconciliation cycle from starting once shutdown has begun — see
        // ShutdownState's own javadoc for exact scope (doesn't interrupt work already in
        // progress, only prevents new work from starting).
        if (shutdownState.isShuttingDown()) {
            log.info("Shutdown in progress — skipping this reconciliation cycle.");
            return;
        }
        if (adapterMap == null) {
            adapterMap = adapters.stream().collect(Collectors.toMap(BrokerAdapter::getType, Function.identity()));
        }
        java.util.Set<String> stillReconciled = new java.util.HashSet<>();
        for (BrokerCredential credential : credentialRepo.findAll()) {
            // Inactive credentials still skip reconciliation unless they have positions in a
            // state this application is still responsible for (OPEN, FLATTENING,
            // NAKED_FLATTENED, CLOSED_UNVERIFIED_PNL). Deactivating a credential stops new
            // autonomous entries (AutoTradeService.evaluateForProfile / AutonomousScannerService
            // gate on the same active flag) but must not also abandon monitoring of whatever
            // that credential already had open — positions and OCOs keep existing and changing
            // state on the real exchange regardless of this application's active flag, and this
            // reconciliation pass is the only way the application observes that. Any remedial
            // action reconcileCredential takes (re-protecting a naked position, an
            // exit-policy-driven flatten) is the same safety machinery already run
            // unconditionally for active credentials' open positions — nothing special is
            // introduced for inactive ones, it simply isn't skipped when still needed. Reuses
            // the same status set BrokerCredentialService.refuseIfCredentialHasOpenWork and
            // RiskProfileService.emergencyRevokeAll use for "this application is still actively
            // responsible for this position".
            if (!credential.isActive() && !positionRepo.existsByCredentialIdAndStatusIn(credential.getId(),
                    java.util.Set.of("OPEN", "FLATTENING", "NAKED_FLATTENED", "CLOSED_UNVERIFIED_PNL"))) {
                continue;
            }
            if (shutdownState.isShuttingDown()) return; // stop starting new per-credential work mid-loop too
            stillReconciled.add(credential.getId());
            reconcileCredential(credential);
        }
        // A credential that failed and has since been removed or deleted is no longer paused:
        // there is nothing left to reconcile for it.
        startupState.retainFailedCredentials(stillReconciled);
        // Recorded once the cycle actually completes (or runs out of credentials to process) —
        // a cycle with no work to do still counts as a healthy heartbeat.
        heartbeatService.recordReconciliationCompleted();
    }

    /**
     * Public entry point so BinanceUserDataStreamService can trigger an immediate targeted
     * reconciliation the moment a real-time executionReport/listStatus event arrives, instead of
     * waiting for the next scheduled pass. Reuses this exact method rather than having the
     * WebSocket service duplicate P&L/fee computation independently, so there is one source of
     * truth for how a close is priced regardless of which path noticed it first.
     *
     * This method can be called concurrently from three independent triggers (the scheduled
     * poll, the startup listener, and the WebSocket event listener), so a tryLock-and-skip guard
     * ensures only one reconciliation runs per credential at a time: if one is already in
     * progress, a new trigger is simply dropped rather than run concurrently, since the
     * position/order state isn't going anywhere and whichever trigger fires next picks up the
     * same work safely. Skipping rather than blocking is deliberate — a WebSocket event thread
     * shouldn't sit waiting behind a REST reconciliation pass that could take a few seconds.
     *
     * A JVM-local lock is checked first since it's cheap and avoids a database round-trip for
     * the common same-process contention case, and a distributed lock backed by MongoDB's
     * unique _id constraint is then acquired before reconciliation actually proceeds, giving
     * real inter-process mutual exclusion so this is safe to run across multiple replicas.
     */
    public void reconcileCredential(BrokerCredential credential) {
        // The shutdown check in doReconcile() only gates the @Scheduled entry point;
        // BinanceUserDataStreamService calls this public method directly on every
        // executionReport/listStatus/outboundAccountPosition event, bypassing that check. This
        // check is placed here instead so both callers (the scheduled sweep and the WebSocket
        // listener) are covered by the same one check, rather than duplicating it elsewhere —
        // a fill notification arriving during shutdown should not trigger a full reconciliation
        // pass, including OCO placement or emergency-flattening.
        if (shutdownState.isShuttingDown()) {
            log.debug("Shutdown in progress -- skipping this reconciliation trigger for credential {}.", credential.getId());
            return;
        }
        java.util.concurrent.locks.ReentrantLock lock = reconciliationLocks.computeIfAbsent(
            credential.getId(), k -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) {
            log.debug("Reconciliation already in progress for credential {} — skipping this trigger.", credential.getId());
            return;
        }
        try {
            // tryAcquireWithDiagnosis() returns the exact generation written by this
            // acquisition's own insert, avoiding a separate currentGeneration() query that could
            // race against a concurrent change to the lock's generation.
            var acquireLease = distributedLockService.tryAcquireWithDiagnosis(credential.getId(), instanceId, java.time.Duration.ofSeconds(90));
            if (!acquireLease.acquired()) {
                log.debug("Another application instance currently holds the reconciliation lock for credential {} — skipping this trigger.", credential.getId());
                return;
            }
            long generation = acquireLease.generation();
            try {
                reconcileCredentialLocked(credential, generation);
            } finally {
                distributedLockService.release(credential.getId(), instanceId);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Creates a durable pre-submission record of an about-to-be-placed OCO, with the same
     * listClientOrderId that will be sent to the exchange. Called before adapter.placeExitOco()
     * at every real call site, so that if the exchange call succeeds but this process crashes
     * before the result is recorded, there is still a durable trace of the intent. Returns the
     * saved attempt's id, or null if even this save failed — a failed save here is non-fatal and
     * never blocks the real, about-to-happen exchange operation.
     *
     * This method, along with resolveProtectionAttempt/createOrphanForOco/atomicSetOcoPlaced/
     * haltForProtectionAttemptPersistenceFailure below, is package-private so that
     * AutoTradeService (same package) can reuse this same hardened sequence for its own
     * entry-OCO placement rather than duplicating it with the drift risk that would imply.
     */
    String createProtectionAttempt(Position position, String listClientOrderId, java.math.BigDecimal quantity,
                                            java.math.BigDecimal takeProfitPrice, java.math.BigDecimal stopLossPrice) {
        var attempt = new com.tradevision.model.ProtectionAttempt();
        attempt.setUserId(position.getUserId());
        attempt.setCredentialId(position.getCredentialId());
        attempt.setPositionId(position.getId());
        attempt.setSymbol(position.getSymbol());
        attempt.setListClientOrderId(listClientOrderId);
        attempt.setQuantity(quantity);
        attempt.setTakeProfitPrice(takeProfitPrice);
        attempt.setStopLossPrice(stopLossPrice);
        try {
            protectionAttemptRepo.save(attempt);
            return attempt.getId();
        } catch (Exception e) {
            log.error("Could not persist the pre-submission ProtectionAttempt record for listClientOrderId {} on position {} BEFORE "
                + "even calling the exchange (non-fatal -- proceeding regardless -- but this specific crash-recovery mechanism will have "
                + "no record if this process crashes before the exchange call completes): {}",
                listClientOrderId, position.getId(), e.getMessage());
            return null;
        }
    }

    /**
     * Marks a pre-submission ProtectionAttempt record resolved once the exchange has actually
     * responded, one way or the other. A null attemptId (the create above failed) is a no-op —
     * nothing to resolve.
     */
    void resolveProtectionAttempt(String attemptId, boolean succeeded) {
        if (attemptId == null) return;
        try {
            var update = new org.springframework.data.mongodb.core.query.Update()
                .set("status", succeeded ? "ACTIVE" : "FAILED").set("resolvedAt", LocalDateTime.now());
            mongoTemplate.updateFirst(
                new org.springframework.data.mongodb.core.query.Query(org.springframework.data.mongodb.core.query.Criteria.where("id").is(attemptId)),
                update, com.tradevision.model.ProtectionAttempt.class);
        } catch (Exception e) {
            log.warn("Could not resolve ProtectionAttempt {} to {} (non-fatal -- a stale SUBMITTING record here just means the "
                + "recovery sweep re-checks it against the exchange on its next pass, which is safe and idempotent): {}",
                attemptId, succeeded ? "ACTIVE" : "FAILED", e.getMessage());
        }
    }

    /** position id + OCO id pairs whose orphan-persistence failure has already been escalated in this process. */
    final java.util.Set<String> orphanPersistenceEscalations = java.util.concurrent.ConcurrentHashMap.newKeySet();

    String createOrphanForOco(Position position, String ocoOrderListId, java.math.BigDecimal protectedQuantity) {
        var orphan = new com.tradevision.model.OrphanedOco();
        orphan.setUserId(position.getUserId());
        orphan.setCredentialId(position.getCredentialId());
        orphan.setPositionId(position.getId());
        orphan.setSymbol(position.getSymbol());
        orphan.setOcoOrderListId(ocoOrderListId);
        orphan.setProtectedQuantity(protectedQuantity);
        try {
            orphanedOcoRepo.save(orphan);
            return orphan.getId();
        } catch (Exception e) {
            log.error("Could not persist the safety-net OrphanedOco record for OCO {} on position {} immediately after the exchange call "
                + "succeeded (non-fatal -- proceeding regardless -- but if this process crashes before atomicSetOcoPlaced's own position "
                + "update below completes, this orphan will have NO durable trace at all): {}",
                ocoOrderListId, position.getId(), e.getMessage());
            // By the time this method runs, the exchange OCO call has already succeeded — there
            // is no remaining exchange call to refuse or skip, since the money-moving action has
            // already happened. The only thing left to do is make sure a human learns
            // immediately that this position may now have no durable local trace of its own
            // protection. For LIVE specifically, escalate loudly and halt further new trading on
            // this credential; the existing position is left exactly as-is rather than
            // flattened, since the OCO may well still be genuinely active on the exchange and
            // flattening blind here risks colliding with a real, live order. The credential is
            // looked up by id here rather than threaded through as a parameter, since this
            // method has multiple call sites nested deep in other methods, and a lookup here
            // avoids a wider cascade through all of them for this rare failure path.
            credentialRepo.findById(position.getCredentialId()).ifPresent(credential -> {
                // atomicSetOcoPlaced() retries this save when it gets no orphan id back, so the same failure
                // can reach here twice -- halt and page once per position+OCO, not once per attempt.
                if (orphanPersistenceEscalations.size() > 1000) orphanPersistenceEscalations.clear();
                if (credential.getMode() == BrokerMode.LIVE
                        && orphanPersistenceEscalations.add(position.getId() + ":" + ocoOrderListId)) {
                    haltForProtectionAttemptPersistenceFailure(credential, position);
                    incidentService.raiseCritical(position.getUserId(), position.getCredentialId(), position.getId(), null, position.getSymbol(),
                        "ORPHANED_OCO_PERSISTENCE_FAILED_LIVE_HALT",
                        "A real OCO (" + ocoOrderListId + ") was successfully placed on the exchange for " + position.getSymbol()
                            + " (position " + position.getId() + "), but this application could not persist the safety-net "
                            + "OrphanedOco record for it immediately afterward. If this process crashes before the position's own OCO "
                            + "fields are recorded, this application may have no durable local trace of a real, active exchange-side "
                            + "OCO at all. This credential has been auto-halted for further NEW trading. Manual verification "
                            + "required: confirm this OCO's real state directly against the exchange.");
                }
            });
            return null;
        }
    }

    /**
     * Atomically records that an OCO was placed for this position, and verifies the update
     * actually matched a document rather than assuming success. If the OCO succeeded on the
     * exchange but this update matches zero documents (e.g. the position was already closed by
     * a concurrent process between the caller's read and this write), that is a dangerous
     * asymmetry — the exchange operation genuinely succeeded, so this raises a critical incident
     * rather than silently proceeding as if local state were in sync.
     *
     * orphanId is the id of an orphan record that createOrphanForOco() already created and
     * persisted at the real call site, immediately after the exchange response and before any
     * OMS recording or other processing that could throw — this keeps a durable trace even if a
     * crash happens between the exchange confirming success and this method running. On success
     * this method deletes the now-redundant orphan record; on failure it leaves the orphan in
     * place, already durable and queryable by recoverOrphanedOcos. A null orphanId (the caller
     * couldn't supply one, or its own save failed) falls back to creating one here as a last
     * resort.
     *
     * Returns true only when the position update genuinely modified a document. Callers that
     * take a further action predicated on success (such as marking an orphan resolved) must
     * check this return value first — otherwise a position that closed concurrently could have
     * its still-active exchange OCO incorrectly marked resolved and dropped from recovery.
     */
    boolean atomicSetOcoPlaced(Position position, String ocoOrderListId, java.math.BigDecimal protectedQuantity, String orphanId) {
        if (orphanId == null) {
            orphanId = createOrphanForOco(position, ocoOrderListId, protectedQuantity);
        }

        var update = new org.springframework.data.mongodb.core.query.Update()
            .set("ocoOrderListId", ocoOrderListId).set("ocoPlacedAt", LocalDateTime.now());
        if (protectedQuantity != null) update.set("protectedQuantity", protectedQuantity);
        var result = mongoTemplate.updateFirst(
            new org.springframework.data.mongodb.core.query.Query(
                org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId()).and("status").is("OPEN")),
            update, Position.class);
        position.setOcoOrderListId(ocoOrderListId);
        position.recordOcoPlaced();
        // Recorded regardless of the local database update's outcome just below — the real OCO
        // genuinely exists on the exchange either way, which is the fact this traceability
        // layer exists to reflect. See ExecutionContext's own class javadoc.
        executionContextService.recordProtectedByPositionId(position.getId(), null, ocoOrderListId);
        if (result.getModifiedCount() == 0) {
            log.error("A real OCO ({}) was successfully placed on the exchange for position {} ({}), but the local database update to "
                + "record it matched ZERO documents -- the position may have already been closed/reconciled by a concurrent process. "
                + "Binance now believes this OCO is active; this application's own database does not durably reflect that.",
                ocoOrderListId, position.getId(), position.getSymbol());
            incidentService.raiseCritical(position.getUserId(), position.getCredentialId(), position.getId(), null, position.getSymbol(),
                "OCO_PLACED_BUT_NOT_RECORDED",
                "A real, active OCO (" + ocoOrderListId + ") exists on the exchange for " + position.getSymbol() + " (position "
                    + position.getId() + "), but the local database update to record it matched zero documents -- likely because this "
                    + "position was already closed by a concurrent process. Manual reconciliation required: verify this OCO's real state "
                    + "against the exchange directly, since this application's own database cannot be trusted to reflect it. A durable "
                    + "OrphanedOco record was already created for this before the update was even attempted -- recoverOrphanedOcos will "
                    + "find and process it on the next reconciliation pass.");
            // The orphan record (created by createOrphanForOco, immediately after the exchange
            // call, before this method even ran) is the structured, queryable record
            // recoverOrphanedOcos() needs — nothing further to create here.
        } else if (orphanId != null) {
            // The position update succeeded, so the safety-net orphan record is now redundant —
            // the position itself durably tracks this OCO going forward. Deleted so
            // recoverOrphanedOcos never wastes a pass re-checking something that was never
            // actually orphaned.
            try {
                orphanedOcoRepo.deleteById(orphanId);
            } catch (Exception e) {
                log.warn("Could not delete the now-redundant safety-net OrphanedOco record {} for OCO {} on position {} (non-fatal -- "
                    + "recoverOrphanedOcos will simply find it, see it's already properly attached to an OPEN position with this exact "
                    + "OCO id, and resolve it harmlessly on the next pass): {}",
                    orphanId, ocoOrderListId, position.getId(), e.getMessage());
            }
        }
        return result.getModifiedCount() > 0;
    }

    /**
     * Shared helper that atomically closes a position with unverified P&L (status, closedAt,
     * closedQuantity, quantity=0), used at both call sites in reconcileOcoProtectedPosition
     * where the exit price or exit quantity can't be resolved.
     *
     * Reads position.getQuantity() itself and applies both the atomic database update and the
     * in-memory mutation, so this must be called before any other code mutates
     * position.quantity — callers must not set closedQuantity/quantity themselves first, since
     * doing so would cause this helper to record closedQuantity=0.
     */
    void atomicCloseUnverifiedPnl(Position position) {
        BigDecimal originalQuantity = position.getQuantity();
        mongoTemplate.updateFirst(
            new org.springframework.data.mongodb.core.query.Query(
                org.springframework.data.mongodb.core.query.Criteria.where("id").is(position.getId()).and("status").is("OPEN")),
            new org.springframework.data.mongodb.core.query.Update()
                .set("status", "CLOSED_UNVERIFIED_PNL").set("closedAt", LocalDateTime.now())
                .set("closedQuantity", originalQuantity).set("quantity", BigDecimal.ZERO),
            Position.class);
        position.setStatus("CLOSED_UNVERIFIED_PNL");
        position.setClosedAt(LocalDateTime.now());
        position.setClosedQuantity(originalQuantity);
        position.setQuantity(BigDecimal.ZERO);
    }

    /**
     * Feeds an unverified position close into the risk engine's daily loss total and
     * consecutive-loss streak, which are the circuit breakers that stop autonomous trading after
     * a run of bad outcomes. An unverified close (a market move that lands an OCO leg on an
     * unparsable/missing price field, or a position closed by some means outside this backend's
     * normal order flow) is a realistic, non-exotic event for a live account, so it must still
     * count toward risk accounting rather than silently contributing zero.
     *
     * This does not attempt full account valuation or deposit/withdrawal detection for equity
     * purposes — see checkDrawdown for that, which is a separate, larger concern.
     *
     * Resolution order:
     *   1. A genuinely known exit price (an OCO leg's confirmed fill price, when only the
     *      quantity was unresolved) is used directly — this is real, not an estimate.
     *   2. Otherwise, this looks up the position's most recent OCO_EXIT order for its
     *      stopLossTriggerPrice: a real, already-persisted number this application chose as the
     *      worst acceptable loss on this position, used here as a conservative worst-case floor
     *      for risk-accounting purposes only.
     *   3. If neither is available, this makes no estimate and logs why, rather than guessing —
     *      an honestly-disclosed gap is preferable to a silently wrong number.
     * Position.realizedPnlQuote is deliberately left untouched either way — this only feeds the
     * RiskProfile-level counters, never fabricates the position's own authoritative P&L record,
     * which still needs manual reconciliation.
     */
    void recordUnverifiedCloseRiskImpact(Position position, Optional<RiskProfile> profileOpt,
                                                   BigDecimal knownExitPrice, BigDecimal exitQty, String context) {
        if (profileOpt.isEmpty() || exitQty == null || exitQty.signum() <= 0 || position.getAvgEntryPrice() == null) return;
        BigDecimal exitPrice = knownExitPrice;
        boolean estimated = false;
        if (exitPrice == null || exitPrice.signum() <= 0) {
            Order ocoExitOrder = omsOrderRepo.findByPositionIdAndOrderRoleOrderByCreatedAtDesc(position.getId(), "OCO_EXIT").stream()
                .filter(o -> o.getStopLossTriggerPrice() != null && o.getStopLossTriggerPrice().signum() > 0)
                .findFirst().orElse(null);
            if (ocoExitOrder == null) {
                log.warn("Could not record a risk-engine impact for the unverified close of position {} ({}, {}) -- no exit price is "
                    + "known and no OCO_EXIT order with a recorded stopLossTriggerPrice exists for this position either. This close's "
                    + "real P&L impact (if any) is NOT reflected in this credential's own daily loss total or loss streak -- a known, "
                    + "disclosed gap rather than a fabricated number.", position.getId(), position.getSymbol(), context);
                return;
            }
            exitPrice = ocoExitOrder.getStopLossTriggerPrice();
            estimated = true;
        }
        var pnlResult = realizedPnlService.calculate(position.getAvgEntryPrice(), exitPrice, exitQty, exitQty, position.getEntryFeeQuote(), null);
        BigDecimal pnl = pnlResult.realizedPnl();
        log.warn("Unverified close of position {} ({}, {}): a {} realized-P&L impact of {} was recorded against the risk engine's own "
            + "daily loss total/loss streak ONLY (exit price {} @ qty {}) -- Position.realizedPnlQuote itself is deliberately left "
            + "unset; this is a risk-accounting safeguard, not a substitute for the manual reconciliation this close still needs.",
            position.getId(), position.getSymbol(), context, estimated ? "ESTIMATED worst-case (stop-loss price)" : "confirmed", pnl,
            exitPrice, exitQty);
        if (pnl.signum() < 0) {
            riskEngine.recordRealizedLoss(profileOpt.get(), pnl.abs());
        }
        riskEngine.recordAutoTradeOutcome(profileOpt.get(), position.getTriggerSource(), pnl.signum() < 0);
    }

    /**
     * Atomically sets the halt flag and reason on a risk profile, used from the many
     * failure-escalation branches throughout this file. Uses a targeted field update rather than
     * a full-object save, so this can't silently overwrite a concurrent write to other fields on
     * the same profile (dailyRealizedLossQuote, consecutiveOrderFailures, peakEquityQuote,
     * liveAutoTradeAuthorized, autoTradeHalted). Centralized here rather than duplicated at each
     * call site to avoid the maintenance risk of several independent copies of the same pattern.
     */
    void atomicHaltProfile(RiskProfile profile, String reason) {
        if (profile == null) return;
        profile.setTradingHalted(true);
        profile.setHaltReason(reason);
        mongoTemplate.updateFirst(
            new org.springframework.data.mongodb.core.query.Query(
                org.springframework.data.mongodb.core.query.Criteria.where("id").is(profile.getId())),
            new org.springframework.data.mongodb.core.query.Update().set("tradingHalted", true).inc("safetyStateVersion", 1).set("haltReason", reason),
            RiskProfile.class);
    }

    void reconcileCredentialLocked(BrokerCredential credential, long lockGeneration) {
        // adapterForCredential is the one place that correctly special-cases PAPER credentials
        // to the simulated adapter — every adapter lookup for a specific credential must go
        // through it rather than the local adapterMap, which only holds real, Spring-discovered
        // adapters and has no concept of BrokerMode.PAPER. Resolving a PAPER credential through
        // adapterMap directly would reconcile it against the real exchange's testnet, where its
        // simulated OCO ids would never be found.
        BrokerAdapter adapter = credentialService.adapterForCredential(credential);
        if (adapter == null) return;
        try {
            // The lock was acquired fresh by this method's own caller moments ago, so this
            // renewal check is primarily defensive against unexpected delay between acquisition
            // and this point (slow adapterMap initialization, JVM scheduling). The invariant is
            // unconditional: no position/order mutation should proceed unless a current lock is
            // held, and this covers the first mutation-capable step (reconcileEntryOrders)
            // before it runs, matching the renewal checks further down in this method for the
            // steps that follow.
            if (!distributedLockService.renew(credential.getId(), instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                log.warn("Could not renew reconciliation lock for credential {} before this pass's own first mutation-capable step "
                    + "(reconcileEntryOrders) -- stopping before any mutation in this pass runs at all.", credential.getId());
                return;
            }
            reconcileEntryOrders(credential, adapter, lockGeneration);
            // Recovers a position left stuck in FLATTENING by a process crash mid-flatten; see
            // recoverStuckFlattening's own javadoc. Same renewal-check discipline as every other
            // mutation-capable step in this method.
            if (!distributedLockService.renew(credential.getId(), instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                log.warn("Could not renew reconciliation lock for credential {} before recoverStuckFlattening -- stopping this pass.",
                    credential.getId());
                return;
            }
            recoverStuckFlattening(credential, adapter, lockGeneration);
            // Recovers orphaned OCO records; see recoverOrphanedOcos's own javadoc. Same
            // renewal-check discipline as every other mutation-capable step in this method.
            if (!distributedLockService.renew(credential.getId(), instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                log.warn("Could not renew reconciliation lock for credential {} before recoverOrphanedOcos -- stopping this pass.",
                    credential.getId());
                return;
            }
            recoverOrphanedOcos(credential, adapter, lockGeneration);
            // Recovers stuck ProtectionAttempt records; see ProtectionAttempt's own class
            // javadoc. Same renewal-check discipline as every other mutation-capable step in
            // this method.
            if (!distributedLockService.renew(credential.getId(), instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                log.warn("Could not renew reconciliation lock for credential {} before recoverStuckProtectionAttempts -- stopping this pass.",
                    credential.getId());
                return;
            }
            recoverStuckProtectionAttempts(credential, adapter, lockGeneration);
            // Enforces each plan's configured max-hold-time exit; see enforceMaxHoldTime's own javadoc.
            if (!distributedLockService.renew(credential.getId(), instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                log.warn("Could not renew reconciliation lock for credential {} before enforceMaxHoldTime -- stopping this pass.",
                    credential.getId());
                return;
            }
            enforceMaxHoldTime(credential, adapter, lockGeneration);
            // Enforces the plan's Risk Emergency Exit option; see enforceRiskEmergencyExit's own javadoc.
            if (!distributedLockService.renew(credential.getId(), instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                log.warn("Could not renew reconciliation lock for credential {} before enforceRiskEmergencyExit -- stopping this pass.",
                    credential.getId());
                return;
            }
            enforceRiskEmergencyExit(credential, adapter, lockGeneration);
            // Enforces end-of-session exit, scoped per Strategy Plan rather than flattening the whole account; see enforceEndOfSession's own javadoc.
            if (!distributedLockService.renew(credential.getId(), instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                log.warn("Could not renew reconciliation lock for credential {} before enforceEndOfSession -- stopping this pass.",
                    credential.getId());
                return;
            }
            enforceEndOfSession(credential, adapter, lockGeneration);
            // Stops this reconciliation pass rather than continuing when the lock can't be
            // renewed, since most of this pass's mutations are already atomic conditional
            // updates — stopping early just leaves the remaining positions unreconciled until
            // the next scheduled pass 60 seconds later, which is safe. Continuing after a
            // genuinely lost lease risks a second instance that now believes it owns the lock
            // mutating the same positions concurrently, which is the worse failure mode.
            if (!distributedLockService.renew(credential.getId(), instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                log.warn("Could not renew reconciliation lock for credential {} mid-pass -- another instance may now believe it owns this "
                    + "lock and could be concurrently mutating the same positions. Stopping this pass rather than continuing to mutate shared "
                    + "state without exclusive ownership confirmed -- the next scheduled pass will pick up whatever this one didn't finish.",
                    credential.getId());
                return;
            }
            reconcileOpenPositions(credential, adapter, lockGeneration);
            if (!distributedLockService.renew(credential.getId(), instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                log.warn("Could not renew reconciliation lock for credential {} mid-pass (after reconcileOpenPositions) -- stopping this "
                    + "pass for the same reason as the earlier renewal check.", credential.getId());
                return;
            }
            checkDailyLoss(credential, adapter);
            checkDrawdown(credential, adapter);
            // Self-heals the distributed slot-reservation counter against the real Position
            // count, catching any missed release() from an exception elsewhere.
            List<Position> openPositionsForCredential = positionRepo.findByCredentialIdAndStatus(credential.getId(), "OPEN");
            slotReservationService.reconcile(credential.getId(), openPositionsForCredential.size());

            // Self-heals the exposure reservation the same way — computed from real OPEN
            // positions with a known, verified entry price (matching the same exclusion
            // releaseExposureForClosedPosition applies), catching any drift from rounding, a
            // missed release, or an exception elsewhere.
            BigDecimal actualTotalExposure = BigDecimal.ZERO;
            java.util.Map<String, BigDecimal> actualSymbolExposure = new java.util.HashMap<>();
            for (Position p : openPositionsForCredential) {
                if (p.getAvgEntryPrice() == null || p.isAvgEntryPriceUnverified() || p.getQuantity() == null) continue;
                BigDecimal value = p.getQuantity().multiply(p.getAvgEntryPrice());
                actualTotalExposure = actualTotalExposure.add(value);
                actualSymbolExposure.merge(p.getSymbol(), value, BigDecimal::add);
            }
            // Group exposure is self-healed the same way as total/symbol exposure, computed
            // from the same real OPEN positions, so a drift on a correlation-group reservation
            // has the same self-healing safety net as total/symbol exposure does.
            java.util.Map<String, BigDecimal> actualGroupExposure = new java.util.HashMap<>();
            var profileForGroups = riskProfileRepo.findByCredentialId(credential.getId());
            if (profileForGroups.isPresent() && profileForGroups.get().getCorrelationGroups() != null) {
                for (var groupEntry : profileForGroups.get().getCorrelationGroups().entrySet()) {
                    BigDecimal groupTotal = actualSymbolExposure.entrySet().stream()
                        .filter(e -> groupEntry.getValue() != null && groupEntry.getValue().contains(e.getKey()))
                        .map(java.util.Map.Entry::getValue)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                    actualGroupExposure.put(groupEntry.getKey(), groupTotal);
                }
            }
            exposureReservationService.reconcile(credential.getId(), actualTotalExposure, actualSymbolExposure, actualGroupExposure);
            // This credential's reconciliation attempt just ran to completion, so it is cleared
            // from the per-credential autonomous-trading block list, regardless of whether it
            // was previously on it. Since this method runs every periodic reconciliation cycle
            // for every active credential, a credential that previously failed (e.g. a revoked
            // key) recovers automatically, with no restart, the moment its reconciliation
            // succeeds again — see StartupState.isCredentialTradingEnabled's own javadoc.
            startupState.markCredentialReconciled(credential.getId(), true);
            brokerKeyHealth.reconcileSucceeded(credential);
        } catch (Exception e) {
            log.warn("Reconciliation failed for credential {}: {}", credential.getId(), e.getMessage());
            reconciliationFailureCount.incrementAndGet();
            // A key the exchange refuses outright is shown to its owner and emailed once; other
            // failures (network, rate limits) are transient and stay in the log.
            brokerKeyHealth.reconcileFailed(credential, e);
            // Only this credential is blocked from autonomous trading until a later
            // reconciliation attempt for it succeeds — every other credential (this user's
            // other credentials, and every other user's) is unaffected by this one failure.
            // See StartupState.isCredentialTradingEnabled's own javadoc.
            startupState.markCredentialReconciled(credential.getId(), false);
        }
    }

    void recoverStuckFlattening(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        new InterruptedWorkRecovery(this).recoverStuckFlattening(credential, adapter, lockGeneration);
    }

    void recoverStuckProtectionAttempts(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        new InterruptedWorkRecovery(this).recoverStuckProtectionAttempts(credential, adapter, lockGeneration);
    }

    void recoverOrphanedOcos(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        new InterruptedWorkRecovery(this).recoverOrphanedOcos(credential, adapter, lockGeneration);
    }

    void markOrphanResolved(com.tradevision.model.OrphanedOco orphan, String resolution) {
        new InterruptedWorkRecovery(this).markOrphanResolved(orphan, resolution);
    }

    void enforceMaxHoldTime(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        new TimedExits(this).enforceMaxHoldTime(credential, adapter, lockGeneration);
    }

    void enforceRiskEmergencyExit(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        new TimedExits(this).enforceRiskEmergencyExit(credential, adapter, lockGeneration);
    }

    void enforceEndOfSession(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        new TimedExits(this).enforceEndOfSession(credential, adapter, lockGeneration);
    }

    /**
     * Reconciles pending entry orders against real broker status. Each entry order in this
     * method's loop can involve a real, network-bound getOrderStatus call, so the reconciliation
     * lock is renewed before every order in the loop rather than only once at the start, the
     * same discipline reconcileOpenPositions applies for the same reason.
     */
    static final java.time.Duration ENTRY_ADOPTION_WINDOW = java.time.Duration.ofDays(7);

    void reconcileEntryOrders(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        new EntryReconciliation(this).reconcileEntryOrders(credential, adapter, lockGeneration);
    }

    OrderStatus mapBrokerStatusToOrderStatus(String brokerStatus) {
        return new EntryReconciliation(this).mapBrokerStatusToOrderStatus(brokerStatus);
    }

    /** Manual test orders carry a "manual-" client order id (OrderExecutionService.placeTestOrder); bot entries use "tv-s-...". */
    static boolean isManualTestOrder(Order order) {
        return order != null && order.getClientOrderId() != null && order.getClientOrderId().startsWith("manual-");
    }

    void syncPositionQuantityIfMismatched(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret,
                                                    Order order, BigDecimal confirmedExecutedQty, long lockGeneration) {
        new EntryReconciliation(this).syncPositionQuantityIfMismatched(credential, adapter, apiKey, apiSecret, order, confirmedExecutedQty, lockGeneration);
    }

    public void createPositionForLateDiscoveredFill(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret,
                                                       Order order, BigDecimal confirmedExecutedQty, long lockGeneration) {
        new EntryReconciliation(this).createPositionForLateDiscoveredFill(credential, adapter, apiKey, apiSecret, order, confirmedExecutedQty, lockGeneration);
    }

    void reconcileOpenPositions(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        new OpenPositionReconciliation(this).reconcileOpenPositions(credential, adapter, lockGeneration);
    }

    void handleStopTriggeredButUnfilled(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret,
                                                  Position position, OcoStatusInfo ocoStatus, long lockGeneration) {
        new OpenPositionReconciliation(this).handleStopTriggeredButUnfilled(credential, adapter, apiKey, apiSecret, position, ocoStatus, lockGeneration);
    }

    void reconcileOcoProtectedPosition(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret,
                                                Position position, Optional<RiskProfile> profileOpt, long lockGeneration) {
        new OpenPositionReconciliation(this).reconcileOcoProtectedPosition(credential, adapter, apiKey, apiSecret, position, profileOpt, lockGeneration);
    }

    void handleOcoAllDoneWithNoFill(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret, Position position,
                                     long lockGeneration) {
        new OpenPositionReconciliation(this).handleOcoAllDoneWithNoFill(credential, adapter, apiKey, apiSecret, position, lockGeneration);
    }

    void reprotectRemainder(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret, Position position,
                                     long lockGeneration) {
        new OpenPositionReconciliation(this).reprotectRemainder(credential, adapter, apiKey, apiSecret, position, lockGeneration);
    }

    /**
     * Writes the real, broker-confirmed outcome of an auto-traded position back onto its
     * originating TradeCallRecord, so the signal's recorded result reflects what actually
     * happened on the exchange rather than a theoretical guess from ticker-crossing checks.
     *
     * closedQuantity must be passed explicitly by the caller rather than read from
     * position.getQuantity(), since by the time this runs that field is always zero (set
     * earlier in the same close transition). Using the caller-supplied value with BigDecimal
     * division, plus an explicit finite check before persisting, avoids ever computing or
     * storing an Infinity/NaN pnlPct on production trade accounting.
     */
    // Package-private (not private) so PositionMonitorServiceTest can exercise this directly, in
    // isolation, without driving the entire reconciliation chain just to reach it.
    void writeRealOutcomeBackToSignal(Position position, java.math.BigDecimal exitPrice, String closeReason,
                                               java.math.BigDecimal pnl, java.math.BigDecimal closedQuantity) {
        if (position.getSignalId() == null) return;
        callRepo.findById(position.getSignalId()).ifPresent(call -> {
            var outcome = call.getOutcome() != null ? call.getOutcome() : new com.tradevision.model.TradeOutcome();
            // Win or loss over the whole position, including any earlier partial exits.
            java.math.BigDecimal totalPnl = position.getRealizedPnlQuote() != null ? position.getRealizedPnlQuote() : pnl;
            outcome.setResult(com.tradevision.model.TradeOutcome.resultForPnl(totalPnl));
            outcome.setCloseReason(closeReason);
            java.math.BigDecimal tradedQuantity = closedQuantity != null && position.getEntryExecutedQuantity() != null
                ? closedQuantity.max(position.getEntryExecutedQuantity()) : closedQuantity;
            outcome.setExitPrice(exitPrice.doubleValue());
            outcome.setResolvedAt(LocalDateTime.now());
            // call.getEntryPrice() is BigDecimal, so this computes the P&L percentage directly
            // without a double-to-BigDecimal wrapper conversion.
            if (call.getEntryPrice().signum() > 0 && closedQuantity != null && closedQuantity.signum() > 0) {
                java.math.BigDecimal notional = call.getEntryPrice().multiply(tradedQuantity);
                java.math.BigDecimal pnlPctExact = totalPnl.divide(notional, 8, java.math.RoundingMode.HALF_UP)
                    .multiply(java.math.BigDecimal.valueOf(100));
                double pnlPct = pnlPctExact.doubleValue();
                // Explicit finite check before persisting — never trust that upstream math (or a
                // future change to how pnl/notional get computed) can't produce a bad value.
                if (Double.isFinite(pnlPct)) {
                    outcome.setPnlPct(Math.round(pnlPct * 1000.0) / 1000.0);
                } else {
                    log.error("Refusing to persist non-finite pnlPct ({}) for signal {} — pnl={}, notional={}. Leaving pnlPct unset rather than corrupting analytics.",
                        pnlPct, position.getSignalId(), pnl, notional);
                }
            }
            if (call.getCalledAt() != null) {
                long minutes = java.time.Duration.between(call.getCalledAt(), LocalDateTime.now()).toMinutes();
                outcome.setDurationMinutes(minutes);
            }
            call.setOutcome(outcome);
            callRepo.save(call);

            // This is the one place in the codebase where a signal's outcome is backed by a
            // real, broker-confirmed fill — this method only runs from a genuine position close,
            // driven by filledLeg/pnl this reconciliation pass just verified against the
            // exchange. Feeding mlWeightService.recordOutcome from here, keyed off this method's
            // own real, verified pnl sign rather than the close reason string (a clean
            // MAX_HOLD_TIME/END_OF_SESSION exit near breakeven counts as neither a win nor a
            // loss, consistent with the EXPIRED case), means only real, executed outcomes reach
            // the learner, whose weights are
            // scoped to this user and broker mode.
            var mode = call.getFeatures() == null ? null
                : credentialRepo.findById(position.getCredentialId()).map(BrokerCredential::getMode).orElse(null);
            if (mode != null) {
                try {
                    String mlResult = totalPnl.signum() > 0 ? "HIT_T1" : (totalPnl.signum() < 0 ? "HIT_SL" : closeReason);
                    mlWeightService.recordOutcome(position.getUserId(), mode, call.getMarket(), call.getSymbol(), mlResult,
                        "LONG".equals(call.getDirection()), call.getFeatures().getRsi(), call.getFeatures().isMacdBull(),
                        call.getFeatures().getPatterns(), call.getFeatures().getVolumeRatio());
                } catch (Exception e) {
                    log.warn("ML weight recording failed for real outcome on signal {} (non-fatal, additive only): {}",
                        position.getSignalId(), e.getMessage());
                }
            }
        });
    }

    void reconcileUnprotectedPosition(BrokerCredential credential, BrokerAdapter adapter, String apiKey, String apiSecret,
                                               Position position, long lockGeneration) {
        new OpenPositionReconciliation(this).reconcileUnprotectedPosition(credential, adapter, apiKey, apiSecret, position, lockGeneration);
    }

    void checkDailyLoss(BrokerCredential credential, BrokerAdapter adapter) {
        new AccountLossLimits(this).checkDailyLoss(credential, adapter);
    }

    void checkDrawdown(BrokerCredential credential, BrokerAdapter adapter) {
        new AccountLossLimits(this).checkDrawdown(credential, adapter);
    }

    /** Halts new autonomous trading on this credential without touching the existing (still-live)
     *  OCO — deliberately not calling PositionSafetyService.emergencyFlatten here, since the old
     *  OCO cancellation just failed and may still be active; flattening blind risks colliding
     *  with a live order. */
    void haltForResizeFailure(BrokerCredential credential, Position position) {
        riskProfileRepo.findByCredentialId(credential.getId()).ifPresent(profile -> {
            if (profile.isTradingHalted()) return;
            String reason = "Auto-halted: could not cancel the mis-sized OCO " + position.getOcoOrderListId() + " on "
                + position.getSymbol() + " after a quantity correction -- the existing OCO may still be active on the exchange, "
                + "so no automatic action (flatten or re-place) was attempted. This position's protection quantity does not "
                + "match its actual quantity and needs manual reconciliation.";
            profile.setTradingHalted(true);
            profile.setHaltReason(reason);
            profile.setUpdatedAt(LocalDateTime.now());
            mongoTemplate.updateFirst(
                new org.springframework.data.mongodb.core.query.Query(
                    org.springframework.data.mongodb.core.query.Criteria.where("id").is(profile.getId())),
                new org.springframework.data.mongodb.core.query.Update()
                    .set("tradingHalted", true).inc("safetyStateVersion", 1).set("haltReason", reason).set("updatedAt", profile.getUpdatedAt()),
                RiskProfile.class);
        });
    }

    /** Same atomic halt mechanism as haltForResizeFailure above, for a LIVE credential whose
     *  pre-submission ProtectionAttempt record could not be persisted, meaning the OCO exchange
     *  call for it must not be made at all — see createProtectionAttempt's own callers for the
     *  skip logic this halt accompanies. */
    void haltForProtectionAttemptPersistenceFailure(BrokerCredential credential, Position position) {
        riskProfileRepo.findByCredentialId(credential.getId()).ifPresent(profile -> {
            if (profile.isTradingHalted()) return;
            String reason = "Auto-halted: could not persist the pre-submission protection record for " + position.getSymbol()
                + " -- the OCO exchange call was NOT made, since doing so without a durable local record first would leave this "
                + "application with no way to recover it after a crash. This position is currently UNPROTECTED and needs manual attention.";
            profile.setTradingHalted(true);
            profile.setHaltReason(reason);
            profile.setUpdatedAt(LocalDateTime.now());
            mongoTemplate.updateFirst(
                new org.springframework.data.mongodb.core.query.Query(
                    org.springframework.data.mongodb.core.query.Criteria.where("id").is(profile.getId())),
                new org.springframework.data.mongodb.core.query.Update()
                    .set("tradingHalted", true).inc("safetyStateVersion", 1).set("haltReason", reason).set("updatedAt", profile.getUpdatedAt()),
                RiskProfile.class);
        });
    }
}
