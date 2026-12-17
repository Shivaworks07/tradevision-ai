package com.tradevision.config;

import com.tradevision.repository.PositionRepository;
import com.tradevision.repository.TradingIncidentRepository;
import com.tradevision.service.broker.BinanceBrokerAdapter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.health.contributor.Status;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/** Trading gauges for Prometheus. Counts only: no user, account or symbol labels. */
@Component
@RequiredArgsConstructor
public class TradingMetrics implements MeterBinder {

    private final TradingWorkerHealthIndicator health;
    private final TradingHeartbeatService heartbeat;
    private final PositionRepository positions;
    private final TradingIncidentRepository incidents;
    private final BinanceBrokerAdapter binance;

    @Override
    public void bindTo(MeterRegistry registry) {
        gauge(registry, "tradevision.worker.healthy", () -> Status.DOWN.equals(health.health().getStatus()) ? 0 : 1);
        gauge(registry, "tradevision.scan.age.seconds", () -> age(heartbeat.getLastScanCompletedAt()));
        gauge(registry, "tradevision.reconciliation.age.seconds", () -> age(heartbeat.getLastReconciliationCompletedAt()));
        gauge(registry, "tradevision.positions.open", () -> positions.countByStatus("OPEN"));
        gauge(registry, "tradevision.incidents.critical.unresolved", () -> incidents.countBySeverityAndResolvedAtIsNull("CRITICAL"));
        gauge(registry, "tradevision.alerts.undelivered", () -> incidents.countByNotificationStatusAndResolvedAtIsNull("DELIVERY_EXHAUSTED"));
        gauge(registry, "tradevision.binance.blocked", () -> binance.isBlocked() ? 1 : 0);
    }

    private static void gauge(MeterRegistry registry, String name, java.util.function.Supplier<Number> value) {
        Gauge.builder(name, value).strongReference(true).register(registry);
    }

    /** NaN until the first cycle completes. */
    private static double age(Instant last) {
        return last == null ? Double.NaN : Duration.between(last, Instant.now()).toSeconds();
    }
}
