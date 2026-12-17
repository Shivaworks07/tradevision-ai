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

/** Checks open positions' stops between the main reconciliation passes. Part of {@link PositionMonitorService}, whose collaborators it uses. */
final class ExitProtectionWatchdog {

    private final PositionMonitorService monitor;

    ExitProtectionWatchdog(PositionMonitorService monitor) {
        this.monitor = monitor;
    }

    void watchExitProtectionForCredential(BrokerCredential credential) {
        List<Position> ocoProtectedOpen = monitor.positionRepo.findByCredentialIdAndStatus(credential.getId(), "OPEN").stream()
            .filter(p -> p.getOcoOrderListId() != null)
            .toList();
        if (ocoProtectedOpen.isEmpty()) return; // nothing for this fast pass to check -- avoid acquiring a lock or decrypting credentials for no reason

        java.util.concurrent.locks.ReentrantLock lock = monitor.reconciliationLocks.computeIfAbsent(
            credential.getId(), k -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) {
            monitor.log.debug("Main reconciliation (or another watchdog pass) already in progress for credential {} -- skipping this "
                + "watchdog tick, the next one in 10s will retry.", credential.getId());
            return;
        }
        try {
            var acquireLease = monitor.distributedLockService.tryAcquireWithDiagnosis(credential.getId(), monitor.instanceId, java.time.Duration.ofSeconds(30));
            if (!acquireLease.acquired()) {
                monitor.log.debug("Another application instance currently holds the reconciliation lock for credential {} -- skipping this "
                    + "watchdog tick.", credential.getId());
                return;
            }
            long generation = acquireLease.generation();
            try {
                BrokerAdapter adapter = monitor.credentialService.adapterForCredential(credential);
                if (adapter == null) return;
                String apiKey = monitor.credentialService.decrypt(credential, true);
                String apiSecret = monitor.credentialService.decrypt(credential, false);
                Optional<RiskProfile> profileOpt = monitor.riskProfileRepo.findByCredentialId(credential.getId());
                for (Position position : ocoProtectedOpen) {
                    try {
                        monitor.reconcileOcoProtectedPosition(credential, adapter, apiKey, apiSecret, position, profileOpt, generation);
                    } catch (Exception e) {
                        monitor.log.warn("Exit-protection watchdog check failed for position {} ({}) (non-fatal -- the next 10s tick "
                            + "retries, and the 60s main reconciliation pass remains the authoritative backstop regardless): {}",
                            position.getId(), position.getSymbol(), e.getMessage());
                    }
                }
            } finally {
                monitor.distributedLockService.release(credential.getId(), monitor.instanceId);
            }
        } finally {
            lock.unlock();
        }
    }
}
