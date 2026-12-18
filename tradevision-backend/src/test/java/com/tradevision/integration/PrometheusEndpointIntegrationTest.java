package com.tradevision.integration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("local")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "app.metrics.token=test-metrics-token",
    // Spring Boot tests switch metrics export off unless asked.
    "spring.test.metrics.export=true",
    "management.defaults.metrics.export.enabled=true",
    "management.prometheus.metrics.export.enabled=true"
})
class PrometheusEndpointIntegrationTest {

    @Container
    static MongoDBContainer mongo = new MongoDBContainer(DockerImageName.parse("mongo:7"));

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongo::getReplicaSetUrl);
    }

    @LocalServerPort int port;

    private HttpResponse<String> scrape(String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/prometheus"));
        if (authorization != null) request.header("Authorization", authorization);
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("/actuator/prometheus: refused without the token, serves the trading gauges with it")
    void prometheusEndpoint() throws Exception {
        assertThat(scrape(null).statusCode()).isIn(401, 403);
        assertThat(scrape("Bearer wrong").statusCode()).isIn(401, 403);

        var response = scrape("Bearer test-metrics-token");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("tradevision_worker_healthy", "tradevision_positions_open",
            "tradevision_incidents_critical_unresolved", "tradevision_alerts_undelivered",
            "tradevision_binance_blocked", "jvm_memory_used_bytes",
            "tradevision_stockbot_run_age_seconds", "tradevision_stockbot_live_orders_inflight",
            "tradevision_stockbot_live_trades_needs_review", "tradevision_stockbot_run_errors_total");
    }
}
