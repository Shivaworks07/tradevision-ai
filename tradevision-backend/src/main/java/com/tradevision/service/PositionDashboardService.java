package com.tradevision.service;

import com.tradevision.dto.PositionSummaryDto;
import com.tradevision.model.BrokerCredential;
import com.tradevision.model.Order;
import com.tradevision.model.Position;
import com.tradevision.repository.PositionRepository;
import com.tradevision.service.broker.BrokerAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Backend support for the position/execution dashboard, including user-facing emergency
 * actions. This is deliberately the only place outside PositionMonitorService/
 * PositionSafetyService themselves that touches position state directly — PositionController
 * stays thin and delegates entirely here, the same pattern used by every other
 * controller/service pair in this codebase. Package-private helpers on BrokerCredentialService
 * (ownedCredential, decrypt, adapterForCredential) are reachable from here because this class
 * lives in the same package; those helpers are intentionally not public so that ownership
 * checks and the LIVE-mode ceremony can't be bypassed by a new controller calling them
 * directly.
 *
 * "Cancel protection" is deliberately not exposed as a standalone action: manually cancelling
 * an OCO without immediately replacing it would leave a real position naked by direct user
 * action, which is exactly the state every other part of this codebase exists to prevent
 * automatically. Emergency Flatten (close the position outright) and Reconcile Now (re-sync
 * against the exchange) are the two actions exposed because both have a well-defined, safe
 * outcome; a bare "remove protection and leave it" does not.
 */
@Service
@RequiredArgsConstructor
public class PositionDashboardService {

    // Used to log non-fatal warnings when a per-symbol rules lookup fails during dashboard assembly.
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PositionDashboardService.class);

    private final PositionRepository positionRepo;
    // Repository for the unified Order (OMS) model — the source of entry-order details
    // (stop-loss/take-profit prices) shown on the dashboard.
    private final com.tradevision.repository.OrderRepository orderRepo;
    private final BrokerCredentialService credentialService;
    private final PositionSafetyService positionSafetyService;
    private final PositionMonitorService positionMonitorService;
    private final com.tradevision.repository.TradingIncidentRepository incidentRepo;
    private final RiskProfileService riskProfileService;

    public record CloseAllResult(int total, int closed, java.util.List<String> notClosed, boolean halted) {}

    /**
     * Stops new trades on this credential, then sells every open position. One failure does not
     * stop the rest. A position counts as closed only if it is no longer open afterwards.
     */
    public CloseAllResult closeAll(String userId, String credentialId) {
        BrokerCredential credential = credentialService.ownedCredentialForExit(userId, credentialId);
        boolean halted = false;
        try {
            riskProfileService.halt(userId, credentialId, "Halted by \"Close all positions\".");
            halted = true;
        } catch (Exception e) {
            // Selling matters more than the halt, so carry on and report it.
            log.warn("Close all: could not halt credential {}: {}", credentialId, e.getMessage());
        }
        java.util.List<Position> open = positionRepo.findByUserIdAndCredentialIdAndStatus(userId, credentialId, "OPEN");
        credentialService.audit(userId, credentialId, credential.getBroker(), "CLOSE_ALL_REQUESTED",
            "User asked to close all " + open.size() + " open position(s).");
        BrokerAdapter adapter = credentialService.adapterForCredential(credential);
        String apiKey = credentialService.decrypt(credential, true);
        String apiSecret = credentialService.decrypt(credential, false);
        java.util.List<String> notClosed = new java.util.ArrayList<>();
        for (Position position : open) {
            try {
                positionSafetyService.exitPosition(credential, adapter, apiKey, apiSecret, position, "Close all requested by user.");
                boolean stillOpen = positionRepo.findById(position.getId())
                    .map(p -> "OPEN".equals(p.getStatus()) || "FLATTENING".equals(p.getStatus())).orElse(false);
                if (stillOpen) notClosed.add(position.getSymbol());
            } catch (Exception e) {
                log.error("Close all: position {} ({}) failed: {}", position.getId(), position.getSymbol(), e.getMessage(), e);
                notClosed.add(position.getSymbol());
            }
        }
        return new CloseAllResult(open.size(), open.size() - notClosed.size(), notClosed, halted);
    }

    /**
     * Returns one page of positions for a credential, most recently opened first. Pagination
     * bounds the response size for credentials that have been auto-trading for a long time and
     * may have accumulated thousands of closed positions; the sort order is explicitly passed
     * via the Pageable's Sort rather than relied on from the query method's name.
     *
     * Trade-off: statusFilter is applied after pagination, to this page's own results, not
     * pushed into the database query itself. As a result, filtering by a specific status on a
     * page dominated by other statuses can return noticeably fewer than `size` results. A
     * caller that needs a complete, filtered view across all positions (not just the most
     * recent page) should page through and filter client-side, or a dedicated filtered query
     * should be added if that need becomes common.
     */
    private static boolean anyStatus(String status) {
        return status == null || status.isBlank() || status.equalsIgnoreCase("ALL");
    }

    public long countPositions(String userId, String credentialId, String status) {
        return anyStatus(status) ? positionRepo.countByUserIdAndCredentialId(userId, credentialId)
            : positionRepo.countByUserIdAndCredentialIdAndStatus(userId, credentialId, status.toUpperCase());
    }

    public List<PositionSummaryDto> listPositions(String userId, String credentialId, String statusFilter, int page, int size) {
        BrokerCredential credential = credentialService.ownedCredential(userId, credentialId); // ownership check — throws if not this user's credential
        var pageable = org.springframework.data.domain.PageRequest.of(Math.max(0, page), Math.min(Math.max(1, size), 200),
            org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "openedAt"));
        // Filtered in the query, not after it, so every page of a filtered list is full.
        List<Position> filtered = anyStatus(statusFilter)
            ? positionRepo.findByUserIdAndCredentialId(userId, credentialId, pageable)
            : positionRepo.findByUserIdAndCredentialIdAndStatus(userId, credentialId, statusFilter.toUpperCase(), pageable);

        // Entry orders are fetched in one batch query for all positions on this page rather
        // than one query per position, then looked up from an in-memory map in toSummary().
        List<String> entryOrderIds = filtered.stream().map(Position::getEntryOrderId).filter(java.util.Objects::nonNull).distinct().toList();
        // The lookup is scoped by credentialId (every position in `filtered` already comes from
        // this single credential) because broker order IDs are only unique within a credential,
        // not globally — the same numeric order ID can exist on different credentials or
        // testnet/live modes. Positions can still span multiple symbols within one credential,
        // so the map below is keyed by symbol+brokerOrderId rather than brokerOrderId alone,
        // and toSummary looks entries up the same way.
        Map<String, Order> entryOrdersById = entryOrderIds.isEmpty() ? Map.of()
            : orderRepo.findByCredentialIdAndBrokerOrderIdIn(credentialId, entryOrderIds).stream()
                .collect(java.util.stream.Collectors.toMap(o -> o.getSymbol() + "|" + o.getBrokerOrderId(), o -> o, (a, b) -> a));

        // Symbol rules (used for dust classification) are fetched once per unique symbol among
        // this page's OPEN positions, since multiple positions commonly share a symbol. Closed
        // positions never need this and are excluded from the batch. Each fetch is individually
        // wrapped so one bad or slow symbol can't take down the rest of this batch or the whole
        // dashboard response.
        var adapter = credentialService.adapterForCredential(credential);
        Map<String, com.tradevision.service.broker.dto.SymbolRules> rulesBySymbol = new java.util.HashMap<>();
        for (String symbol : filtered.stream().filter(p -> "OPEN".equals(p.getStatus())).map(Position::getSymbol).distinct().toList()) {
            try {
                rulesBySymbol.put(symbol, adapter.getSymbolRules(symbol, credential.getMode()));
            } catch (Exception e) {
                log.warn("Could not fetch symbol rules for {} while classifying dashboard protection status (non-fatal, this symbol's "
                    + "own positions fall back to the safer PARTIAL classification rather than DUST): {}", symbol, e.getMessage());
            }
        }

        return filtered.stream().map(p -> toSummary(p, entryOrdersById, rulesBySymbol)).toList();
    }

    /**
     * Classifies how well an open position's quantity is covered by its OCO protection order:
     * FULL (fully covered), DUST_RESIDUAL (a gap exists but is genuinely below the exchange's
     * minQty, so it's dust rather than meaningful naked exposure), PARTIAL (a gap at or above
     * minQty — a real, meaningful residual that the automated safety path separately escalates
     * and flattens, though this read-only dashboard path can observe the position mid-flight
     * before that escalation completes), UNPROTECTED (no OCO at all), or N/A (not an open
     * position, so protection status doesn't apply). When minQty couldn't be fetched for this
     * symbol, an unexplained gap is classified as PARTIAL rather than DUST_RESIDUAL — without a
     * confirmed minQty, the more serious classification is the safer default.
     */
    private String classifyProtection(Position p, com.tradevision.service.broker.dto.SymbolRules rules) {
        if (!"OPEN".equals(p.getStatus())) return "N/A";
        if (coveredPaper(p)) return "FULL";
        if (p.getOcoOrderListId() == null || p.getProtectedQuantity() == null) return "UNPROTECTED";
        BigDecimal residual = p.getQuantity().subtract(p.getProtectedQuantity());
        if (residual.signum() <= 0) return "FULL";
        if (rules != null && rules.minQty() != null && residual.compareTo(rules.minQty()) < 0) return "DUST_RESIDUAL";
        return "PARTIAL";
    }

    /**
     * A paper trade whose simulated stop-loss and target carry no quantity: those placed before the
     * paper adapter reported one. They always cover the whole trade.
     */
    private static boolean coveredPaper(Position p) {
        return p.getMode() == com.tradevision.model.BrokerMode.PAPER && p.getOcoOrderListId() != null && p.getProtectedQuantity() == null;
    }

    private PositionSummaryDto toSummary(Position p, Map<String, Order> entryOrdersById,
                                          Map<String, com.tradevision.service.broker.dto.SymbolRules> rulesBySymbol) {
        // Map key is symbol+brokerOrderId, matching how the batch above is keyed.
        Optional<Order> entryOrder = p.getEntryOrderId() != null
            ? Optional.ofNullable(entryOrdersById.get(p.getSymbol() + "|" + p.getEntryOrderId())) : Optional.empty();

        BigDecimal missingFee = TradingPerformanceService.missingFee(p.getMode(), p);
        return new PositionSummaryDto(
            p.getId(),
            p.getCredentialId(),
            p.getSymbol(),
            p.getMode() != null ? p.getMode().name() : null,
            p.getStatus(),
            p.getQuantity(),
            p.getClosedQuantity(),
            p.getAvgEntryPrice(),
            p.isAvgEntryPriceUnverified(),
            entryOrder.map(Order::getStopLossTriggerPrice).orElse(null),
            entryOrder.map(Order::getTakeProfitPrice).orElse(null),
            // "Protected" requires protectedQuantity to be present and to actually cover the
            // position's real quantity, not just the presence of an OCO order ID — a position
            // can be only partially protected after exchange step-size rounding, and that case
            // must not be reported as fully protected.
            p.getOcoOrderListId() != null && "OPEN".equals(p.getStatus())
                && (coveredPaper(p) || p.getProtectedQuantity() != null && p.getProtectedQuantity().compareTo(p.getQuantity()) >= 0),
            p.getProtectedQuantity(),
            classifyProtection(p, rulesBySymbol.get(p.getSymbol())),
            p.getExitPrice(),
            p.getRealizedPnlQuote() != null ? p.getRealizedPnlQuote().subtract(missingFee) : null,
            p.getEntryFeeQuote(),
            p.getExitFeeQuote(),
            missingFee,
            p.getCloseReason(),
            p.getTriggerSource(),
            p.getOpenedAt(),
            p.getClosedAt()
        );
    }

    /**
     * User-initiated emergency flatten on one specific position. Same PositionSafetyService the
     * automated safety net uses — a manual trigger of the real thing, not a separate parallel
     * "manual close" code path with its own rules.
     */
    public void emergencyFlattenPosition(String userId, String positionId) {
        Position position = positionRepo.findById(positionId)
            .orElseThrow(() -> new IllegalArgumentException("Position not found."));
        if (!userId.equals(position.getUserId())) {
            throw new IllegalArgumentException("Position not found."); // same message as "not found" — don't reveal existence of another user's position
        }
        if (!"OPEN".equals(position.getStatus())) {
            throw new IllegalStateException("This position is not open — nothing to flatten.");
        }

        BrokerCredential credential = credentialService.ownedCredentialForExit(userId, position.getCredentialId());
        BrokerAdapter adapter = credentialService.adapterForCredential(credential);
        String apiKey = credentialService.decrypt(credential, true);
        String apiSecret = credentialService.decrypt(credential, false);

        credentialService.audit(userId, credential.getId(), credential.getBroker(), "MANUAL_EMERGENCY_FLATTEN_REQUESTED",
            "User manually requested emergency flatten for position " + positionId + " on " + position.getSymbol() + ".");
        positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position, "Manually requested by user.");
    }

    /** User-initiated reconciliation — the same reconcileCredential the scheduler and WebSocket listener already trigger, just on demand. */
    public void reconcileNow(String userId, String credentialId) {
        BrokerCredential credential = credentialService.ownedCredential(userId, credentialId);
        credentialService.audit(userId, credentialId, credential.getBroker(), "MANUAL_RECONCILE_REQUESTED",
            "User manually requested reconciliation.");
        positionMonitorService.reconcileCredential(credential);
    }

    /** Returns unresolved trading incidents for a credential, backing the dashboard's "critical" indicator. */
    public java.util.List<com.tradevision.model.TradingIncident> unresolvedIncidents(String userId, String credentialId) {
        credentialService.ownedCredential(userId, credentialId); // ownership check
        return incidentRepo.findByCredentialIdAndResolvedAtIsNullOrderByCreatedAtDesc(credentialId);
    }

    /**
     * Marks an incident as dealt with. Until then it blocks resuming auto-trading and deleting or
     * re-keying the credential, so the person has to say what they checked. Resolving does not
     * itself resume trading: resume runs its own checks and asks for its own code.
     */
    public void resolveIncident(String userId, String incidentId, String note) {
        String resolution = note == null ? "" : note.trim();
        if (resolution.length() < 5) {
            throw new IllegalStateException("Say what you checked or fixed (at least 5 characters).");
        }
        if (resolution.length() > 500) resolution = resolution.substring(0, 500);
        var incident = incidentRepo.findById(incidentId)
            .orElseThrow(() -> new IllegalArgumentException("Incident not found."));
        if (incident.getCredentialId() != null) {
            credentialService.ownedCredential(userId, incident.getCredentialId()); // ownership check
        } else if (!userId.equals(incident.getUserId())) {
            throw new IllegalArgumentException("Incident not found.");
        }
        if (incident.getResolvedAt() != null) return;
        incident.setResolvedAt(java.time.LocalDateTime.now());
        incident.setResolution(resolution);
        incidentRepo.save(incident);
        credentialService.audit(userId, incident.getCredentialId(), null, "INCIDENT_RESOLVED",
            incident.getType() + (incident.getSymbol() != null ? " on " + incident.getSymbol() : "") + " resolved: " + resolution);
    }
}
