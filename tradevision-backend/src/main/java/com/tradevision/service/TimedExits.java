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

/** Exits that a strategy plan or risk limit asks for: maximum hold time, risk exit, end of session. Part of {@link PositionMonitorService}, whose collaborators it uses. */
final class TimedExits {

    private final PositionMonitorService monitor;

    TimedExits(PositionMonitorService monitor) {
        this.monitor = monitor;
    }

    /**
     * Enforces a strategy plan's configured maximum hold time, kept separate from the plan's
     * timeframe: e.g. a 15-minute timeframe means new opportunities are evaluated every
     * 15-minute candle, while a 4-hour max hold means a position is not held longer than 4
     * hours regardless of timeframe. A position whose plan sets maxHoldMinutes, still OPEN past
     * its entry time plus that duration, is emergency-flattened with a specific reason
     * (MAX_HOLD_TIME) rather than silently left open. Runs every reconciliation pass (currently
     * 60 seconds), so a hold-time breach is caught within one pass interval, not exactly on the
     * dot.
     *
     * A position with no planId (pre-multi-plan, or manually triggered) or whose plan has no
     * maxHoldMinutes set is left alone entirely — this rule is opt-in per plan, so it never
     * silently changes behavior for a position whose plan never configured it.
     */
    void enforceMaxHoldTime(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        List<Position> openPositions = monitor.positionRepo.findByCredentialIdAndStatus(credential.getId(), "OPEN");
        if (openPositions.isEmpty()) return;
        String apiKey = monitor.credentialService.decrypt(credential, true);
        String apiSecret = monitor.credentialService.decrypt(credential, false);

        for (Position position : openPositions) {
            if (position.getPlanId() == null || position.getOpenedAt() == null) continue;
            com.tradevision.model.StrategyPlan plan;
            try {
                plan = monitor.strategyPlanRepo.findById(position.getPlanId()).orElse(null);
            } catch (Exception e) {
                monitor.log.warn("Could not look up strategy plan {} for position {} while enforcing max-hold-time (non-fatal, skipping this "
                    + "position this pass): {}", position.getPlanId(), position.getId(), e.getMessage());
                continue;
            }
            if (plan == null || plan.getMaxHoldMinutes() == null || plan.getMaxHoldMinutes() <= 0) continue;

            LocalDateTime deadline = position.getOpenedAt().plusMinutes(plan.getMaxHoldMinutes());
            if (LocalDateTime.now().isBefore(deadline)) continue;

            if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before max-hold-time flatten (position {}) "
                    + "-- another instance may now own this lock. Stopping the rest of this loop.", credential.getId(), position.getId());
                return;
            }
            monitor.log.warn("Position {} ({}) has exceeded its own plan's maxHoldMinutes ({}) -- opened at {}, deadline was {}. "
                + "Emergency-flattening per the plan's own configured exit policy.",
                position.getId(), position.getSymbol(), plan.getMaxHoldMinutes(), position.getOpenedAt(), deadline);
            try {
                // Max-hold-time is a routine, plan-configured exit, not a protection failure —
                // uses exitPosition() so a clean close doesn't halt the whole profile or raise a
                // CRITICAL incident.
                monitor.positionSafetyService.exitPosition(credential, adapter, apiKey, apiSecret, position,
                    "MAX_HOLD_TIME: plan \"" + plan.getName() + "\" (" + plan.getId() + ") configured a maximum hold of "
                        + plan.getMaxHoldMinutes() + " minutes; this position opened at " + position.getOpenedAt()
                        + " and was still open past that deadline.");
            } catch (Exception e) {
                monitor.log.error("Max-hold-time emergency-flatten failed for position {} ({}): {} -- will be retried on the next reconciliation "
                    + "pass.", position.getId(), position.getSymbol(), e.getMessage());
            }
        }
    }

    /**
     * Enforces a plan's "Risk Emergency Exit" option: TP/SL are not the only way out of a
     * position — a plan can opt in (exitOnRiskEmergency, default true) to also flatten its own
     * open positions as soon as the account-level risk engine halts trading. This is more
     * aggressive behavior than the existing account-level kill switch: halt()/tradingHalted only
     * stops new trades from being claimed, it does not touch positions already open
     * (RiskProfileService.halt() itself never calls emergencyFlatten). A plan with this flag set
     * actively closes its own open positions the moment the account is found halted, rather than
     * leaving them open indefinitely under a kill switch that was never designed to flatten
     * anything on its own.
     */
    void enforceRiskEmergencyExit(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        var profileOpt = monitor.riskProfileRepo.findByCredentialId(credential.getId());
        if (profileOpt.isEmpty()) return;
        RiskProfile profile = profileOpt.get();
        if (!profile.isTradingHalted() && !profile.isAutoTradeHalted()) return; // account not halted -- nothing for this check to do

        List<Position> openPositions = monitor.positionRepo.findByCredentialIdAndStatus(credential.getId(), "OPEN");
        if (openPositions.isEmpty()) return;
        String apiKey = monitor.credentialService.decrypt(credential, true);
        String apiSecret = monitor.credentialService.decrypt(credential, false);

        for (Position position : openPositions) {
            if (position.getPlanId() == null) continue; // opt-in per plan -- no plan means no risk-emergency-exit rule to apply
            com.tradevision.model.StrategyPlan plan;
            try {
                plan = monitor.strategyPlanRepo.findById(position.getPlanId()).orElse(null);
            } catch (Exception e) {
                monitor.log.warn("Could not look up strategy plan {} for position {} while enforcing risk-emergency-exit (non-fatal, skipping "
                    + "this position this pass): {}", position.getPlanId(), position.getId(), e.getMessage());
                continue;
            }
            if (plan == null || !plan.isExitOnRiskEmergency()) continue;

            if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before risk-emergency-exit flatten (position "
                    + "{}) -- another instance may now own this lock. Stopping the rest of this loop.", credential.getId(), position.getId());
                return;
            }
            monitor.log.warn("Position {} ({}) belongs to plan \"{}\" with exitOnRiskEmergency enabled, and this account is currently halted "
                + "(tradingHalted={}, autoTradeHalted={}) -- emergency-flattening per the plan's own configured exit policy.",
                position.getId(), position.getSymbol(), plan.getName(), profile.isTradingHalted(), profile.isAutoTradeHalted());
            try {
                monitor.positionSafetyService.emergencyFlatten(credential, adapter, apiKey, apiSecret, position,
                    "RISK_EMERGENCY_EXIT: plan \"" + plan.getName() + "\" (" + plan.getId() + ") has exitOnRiskEmergency enabled, and "
                        + "this account is currently halted (tradingHalted=" + profile.isTradingHalted() + ", autoTradeHalted="
                        + profile.isAutoTradeHalted() + ").");
            } catch (Exception e) {
                monitor.log.error("Risk-emergency-exit flatten failed for position {} ({}): {} -- will be retried on the next reconciliation "
                    + "pass.", position.getId(), position.getSymbol(), e.getMessage());
            }
        }
    }

    /**
     * Enforces end-of-session position closure, scoped per Strategy Plan rather than as an
     * account-wide flatten: e.g. at a plan's configured session end, that plan's positions can
     * close while another plan's positions stay open, depending on each plan's own
     * endOfSessionAction. Every check here is per-position, keyed off that position's own plan.
     *
     * Uses StrategyPlanService.isWithinSession — the same method the scanner uses to decide
     * whether to stop new entries — so the two can never disagree about where the session
     * boundary actually is. A plan with endOfSessionAction=KEEP_OPEN (or sessionMode=ALWAYS_ON,
     * the default) is never touched by this method.
     *
     * Reuses exitPosition/emergencyFlatten, the same hardened mechanism enforceMaxHoldTime and
     * enforceRiskEmergencyExit use, which never infers a full close from a partial fill and
     * instead escalates rather than guessing — reusing it here means end-of-session inherits
     * that safety property rather than needing its own separate implementation of it.
     */
    void enforceEndOfSession(BrokerCredential credential, BrokerAdapter adapter, long lockGeneration) {
        List<Position> openPositions = monitor.positionRepo.findByCredentialIdAndStatus(credential.getId(), "OPEN");
        if (openPositions.isEmpty()) return;
        String apiKey = monitor.credentialService.decrypt(credential, true);
        String apiSecret = monitor.credentialService.decrypt(credential, false);

        for (Position position : openPositions) {
            if (position.getPlanId() == null) continue; // no plan means no session configuration to enforce
            com.tradevision.model.StrategyPlan plan;
            try {
                plan = monitor.strategyPlanRepo.findById(position.getPlanId()).orElse(null);
            } catch (Exception e) {
                monitor.log.warn("Could not look up strategy plan {} for position {} while enforcing end-of-session (non-fatal, skipping this "
                    + "position this pass): {}", position.getPlanId(), position.getId(), e.getMessage());
                continue;
            }
            if (plan == null || plan.getSessionMode() == com.tradevision.model.SessionMode.ALWAYS_ON) continue;
            if (plan.getEndOfSessionAction() != com.tradevision.model.EndOfSessionAction.CLOSE_POSITIONS) continue;
            // A broken session config means the position is left exactly as it is, neither
            // flattened nor assumed safe, with a critical incident raised so a human notices
            // and fixes the plan's configuration, rather than this method guessing in either
            // direction. See StrategyPlanService.isSessionConfigValid's own javadoc.
            if (!monitor.strategyPlanService.isSessionConfigValid(plan)) {
                monitor.log.error("Plan \"{}\" ({}) has an invalid/incomplete session configuration (mode={}, start={}, end={}, timezone={}, "
                    + "days={}) -- position {} left untouched rather than guessing whether to close it. Manual review required.",
                    plan.getName(), plan.getId(), plan.getSessionMode(), plan.getSessionStart(), plan.getSessionEnd(),
                    plan.getSessionTimezone(), plan.getSessionDays(), position.getId());
                monitor.incidentService.raiseCritical(position.getUserId(), credential.getId(), position.getId(), null, position.getSymbol(),
                    "INVALID_SESSION_CONFIG",
                    "Plan \"" + plan.getName() + "\" (" + plan.getId() + ") has an invalid or incomplete session configuration and "
                        + "cannot be evaluated for end-of-session closure. Position " + position.getId() + " was left untouched -- "
                        + "manual review of this plan's own session settings is required.");
                continue;
            }
            if (monitor.strategyPlanService.isWithinSession(plan)) continue; // still inside the session -- nothing to do

            if (!monitor.distributedLockService.renew(credential.getId(), monitor.instanceId, lockGeneration, java.time.Duration.ofSeconds(90))) {
                monitor.log.warn("Could not renew reconciliation lock for credential {} immediately before end-of-session flatten (position {}) "
                    + "-- another instance may now own this lock. Stopping the rest of this loop.", credential.getId(), position.getId());
                return;
            }
            monitor.log.warn("Position {} ({}) belongs to plan \"{}\" ({}), whose own configured trading session has ended -- "
                + "emergency-flattening per endOfSessionAction=CLOSE_POSITIONS. This is scoped to this exact plan only, not an "
                + "account-wide flatten.", position.getId(), position.getSymbol(), plan.getName(), plan.getId());
            try {
                // End-of-session is a routine, plan-configured exit, not a protection failure —
                // uses exitPosition() so a clean close doesn't halt the whole profile or raise a
                // CRITICAL incident.
                monitor.positionSafetyService.exitPosition(credential, adapter, apiKey, apiSecret, position,
                    "END_OF_SESSION: plan \"" + plan.getName() + "\" (" + plan.getId() + ") has endOfSessionAction=CLOSE_POSITIONS, and "
                        + "this plan's own configured trading session (" + plan.getSessionStart() + "-" + plan.getSessionEnd() + " "
                        + plan.getSessionTimezone() + ") has ended.");
            } catch (Exception e) {
                monitor.log.error("End-of-session flatten failed for position {} ({}): {} -- will be retried on the next reconciliation pass "
                    + "rather than falsely marking it closed.", position.getId(), position.getSymbol(), e.getMessage());
            }
        }
    }
}
