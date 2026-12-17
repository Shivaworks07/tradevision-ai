package com.tradevision.config;

import com.tradevision.model.BrokerCredential;
import com.tradevision.model.BrokerMode;
import com.tradevision.repository.BrokerCredentialRepository;
import com.tradevision.service.IncidentService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Pushes the trading-worker health check to the people whose money depends on it: without this, a
 * stuck reconciliation loop only shows up if something happens to be polling /actuator/health.
 * Cannot report the death of the whole process -- that needs a monitor outside it.
 */
@Component
@RequiredArgsConstructor
public class WorkerStallAlerter {

    private final TradingWorkerHealthIndicator health;
    private final BrokerCredentialRepository credentialRepo;
    private final IncidentService incidentService;
    private final ShutdownState shutdownState;

    private boolean alerted;

    // On the maintenance pool, so a stuck trading or watchdog thread cannot also block the alert.
    @Scheduled(fixedDelay = 60_000, initialDelay = 120_000, scheduler = "maintenanceScheduler")
    public void check() {
        if (shutdownState.isShuttingDown()) return;
        Health current = health.health();
        if (!Status.DOWN.equals(current.getStatus())) {
            alerted = false; // recovered: the next stall alerts again
            return;
        }
        if (alerted) return;
        String reason = String.valueOf(current.getDetails().get("reason"));
        credentialRepo.findAll().stream()
            .filter(c -> c.isActive() && c.getMode() == BrokerMode.LIVE)
            .map(BrokerCredential::getUserId)
            .distinct()
            .forEach(userId -> incidentService.raiseCritical(userId, null, null, null, null, "TRADING_WORKER_UNHEALTHY",
                "The trading worker is unhealthy, so open LIVE positions may not be monitored. Check them on Binance. " + reason));
        alerted = true;
    }
}
