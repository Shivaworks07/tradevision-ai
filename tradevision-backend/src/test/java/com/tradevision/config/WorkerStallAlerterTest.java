package com.tradevision.config;

import com.tradevision.model.BrokerCredential;
import com.tradevision.model.BrokerMode;
import com.tradevision.repository.BrokerCredentialRepository;
import com.tradevision.service.IncidentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class WorkerStallAlerterTest {

    private BrokerCredential credential(String userId, BrokerMode mode) {
        BrokerCredential c = new BrokerCredential();
        c.setUserId(userId);
        c.setMode(mode);
        c.setActive(true);
        return c;
    }

    @Test
    @DisplayName("alerts each LIVE account once per stall, and again after a recovery")
    void alertsOncePerStall() {
        var health = mock(TradingWorkerHealthIndicator.class);
        var repo = mock(BrokerCredentialRepository.class);
        var incidents = mock(IncidentService.class);
        var alerter = new WorkerStallAlerter(health, repo, incidents, new ShutdownState());
        when(repo.findAll()).thenReturn(List.of(credential("live", BrokerMode.LIVE), credential("live", BrokerMode.LIVE),
            credential("test", BrokerMode.TESTNET)));
        Health down = Health.down().withDetail("reason", "Stale worker(s): position reconciliation").build();
        when(health.health()).thenReturn(down, down, Health.up().build(), down);

        for (int i = 0; i < 4; i++) alerter.check();

        verify(incidents, times(2)).raiseCritical(eq("live"), isNull(), isNull(), isNull(), isNull(),
            eq("TRADING_WORKER_UNHEALTHY"), contains("position reconciliation"));
        verify(incidents, times(2)).raiseCritical(any(), any(), any(), any(), any(), any(), any());
    }
}
