package com.tradevision.integration;

import com.tradevision.model.*;
import com.tradevision.repository.*;
import com.tradevision.service.CredentialEncryptionService;
import com.tradevision.service.PositionMonitorService;
import com.tradevision.service.broker.BinanceBrokerAdapter;
import com.tradevision.util.JwtUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Speed and load, measured rather than guessed. Results are printed on lines starting with LOAD.
 * The exchange is simulated with a fixed reply delay, so the figures show how this application
 * scales, not how fast Binance is. The limits asserted are deliberately loose: the point is to
 * catch a large regression and to keep the numbers visible in CI.
 */
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("local")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LoadIntegrationTest {

    private static final FakeBinance EXCHANGE = new FakeBinance();
    private static final BigDecimal QTY = new BigDecimal("0.00100");
    private static final int LATENCY_MILLIS = 20;

    @Container
    static MongoDBContainer mongo = new MongoDBContainer(DockerImageName.parse("mongo:7"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongo::getReplicaSetUrl);
        registry.add("app.binance.testnet-base-url", EXCHANGE::url);
    }

    @AfterAll
    static void stop() {
        EXCHANGE.close();
    }

    @Value("${local.server.port}") int port;
    @Autowired BinanceBrokerAdapter adapter;
    @Autowired PositionMonitorService positionMonitor;
    @Autowired CredentialEncryptionService encryption;
    @Autowired BrokerCredentialRepository credentials;
    @Autowired RiskProfileRepository profiles;
    @Autowired PositionRepository positions;
    @Autowired OrderRepository orders;
    @Autowired UserRepository users;
    @Autowired JwtUtil jwt;

    private BrokerCredential protectedPosition(String userId) {
        BrokerCredential credential = new BrokerCredential();
        credential.setId(UUID.randomUUID().toString());
        credential.setUserId(userId);
        credential.setBroker(BrokerType.BINANCE);
        credential.setMode(BrokerMode.TESTNET);
        credential.setEncryptedApiKey(encryption.encrypt("key", credential.getId() + ":apiKey"));
        credential.setEncryptedApiSecret(encryption.encrypt("secret", credential.getId() + ":apiSecret"));
        credentials.save(credential);

        RiskProfile profile = new RiskProfile();
        profile.setUserId(userId);
        profile.setCredentialId(credential.getId());
        profiles.save(profile);

        var oco = adapter.placeExitOco("key", "secret", BrokerMode.TESTNET, "BTCUSDT", QTY, new BigDecimal("52000.00"),
            new BigDecimal("49000.00"), new BigDecimal("48900.00"), "tv-l-" + UUID.randomUUID().toString().substring(0, 20));
        Position position = new Position();
        position.setUserId(userId);
        position.setCredentialId(credential.getId());
        position.setSymbol("BTCUSDT");
        position.setStatus("OPEN");
        position.setQuantity(QTY);
        position.setEntryExecutedQuantity(QTY);
        position.setAvgEntryPrice(new BigDecimal(FakeBinance.PRICE));
        position.setOcoOrderListId(oco.ocoOrderListId());
        position.setProtectedQuantity(QTY);
        position.setOpenedAt(LocalDateTime.now());
        position.setEntryOrderId("entry-" + UUID.randomUUID());
        positions.save(position);

        Order entry = new Order();
        entry.setUserId(userId);
        entry.setCredentialId(credential.getId());
        entry.setClientOrderId(position.getEntryOrderId());
        entry.setBrokerOrderId(position.getEntryOrderId());
        entry.setSymbol("BTCUSDT");
        entry.setStopLossTriggerPrice(new BigDecimal("49000.00"));
        entry.setTakeProfitPrice(new BigDecimal("52000.00"));
        orders.save(entry);
        return credential;
    }

    private static long millisFor(Runnable work) {
        long start = System.nanoTime();
        work.run();
        return (System.nanoTime() - start) / 1_000_000;
    }

    @Test
    @DisplayName("load: monitoring passes over 10, 50 and 100 protected positions, and concurrent API reads")
    void monitoringAndApiUnderLoad() throws Exception {
        String userId = "load-" + UUID.randomUUID();
        List<BrokerCredential> all = new ArrayList<>();
        for (int target : new int[] {10, 50, 100}) {
            EXCHANGE.latencyMillis = 0;
            while (all.size() < target) all.add(protectedPosition(userId));
            EXCHANGE.latencyMillis = LATENCY_MILLIS;

            EXCHANGE.requests.set(0);
            long reconcile = millisFor(() -> all.forEach(positionMonitor::reconcileCredential));
            long reconcileRequests = EXCHANGE.requests.get();
            EXCHANGE.requests.set(0);
            long watchdog = millisFor(positionMonitor::watchExitProtection);
            System.out.printf("LOAD watchdog positions=%d exchangeRequests=%d%n", target, EXCHANGE.requests.get());
            System.out.printf("LOAD monitoring positions=%d exchangeDelayMs=%d reconcileMs=%d exchangeRequests=%d stopWatchdogMs=%d%n",
                target, LATENCY_MILLIS, reconcile, reconcileRequests, watchdog);
            assertThat(reconcile).isLessThan(target * 2_000L);
        }
        // Nothing was closed or bought while measuring.
        for (BrokerCredential credential : all) {
            assertThat(positions.findByCredentialIdAndStatus(credential.getId(), "OPEN")).hasSize(1);
        }
        assertThat(EXCHANGE.orderPosts).isEmpty();

        EXCHANGE.latencyMillis = 0;
        User user = new User();
        user.setId(userId);
        users.save(user);
        String token = jwt.generateToken("load", userId, user.getTokenVersion());
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/positions/" + all.get(0).getId()))
            .header("Authorization", "Bearer " + token).GET().build();
        HttpClient client = HttpClient.newHttpClient();
        List<Long> times = Collections.synchronizedList(new ArrayList<>());
        var pool = Executors.newFixedThreadPool(25);
        long wall = millisFor(() -> {
            List<Future<?>> running = new ArrayList<>();
            for (int i = 0; i < 1_000; i++) {
                running.add(pool.submit(() -> {
                    long start = System.nanoTime();
                    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    times.add((System.nanoTime() - start) / 1_000_000);
                    assertThat(response.statusCode()).isEqualTo(200);
                    return null;
                }));
            }
            for (Future<?> f : running) {
                try {
                    f.get();
                } catch (Exception e) {
                    throw new AssertionError("request failed", e);
                }
            }
        });
        pool.shutdown();
        List<Long> sorted = times.stream().sorted().toList();
        System.out.printf("LOAD api requests=%d concurrency=25 perSecond=%d p50Ms=%d p95Ms=%d maxMs=%d%n",
            sorted.size(), sorted.size() * 1000L / Math.max(1, wall), sorted.get(sorted.size() / 2),
            sorted.get(sorted.size() * 95 / 100), sorted.get(sorted.size() - 1));
        assertThat(sorted.get(sorted.size() * 95 / 100)).isLessThan(5_000L);
    }
}
