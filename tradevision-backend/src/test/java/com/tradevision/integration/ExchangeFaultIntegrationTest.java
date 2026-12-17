package com.tradevision.integration;

import com.tradevision.model.*;
import com.tradevision.repository.*;
import com.tradevision.service.CredentialEncryptionService;
import com.tradevision.service.OrderService;
import com.tradevision.service.PositionMonitorService;
import com.tradevision.service.broker.BinanceBrokerAdapter;
import com.tradevision.service.broker.dto.OrderRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** What happens when the exchange's reply is lost, or the application dies mid-order. */
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("local")
@SpringBootTest
class ExchangeFaultIntegrationTest {

    private static final FakeBinance EXCHANGE = new FakeBinance();
    private static final BigDecimal QTY = new BigDecimal("0.00100");
    private static final BigDecimal TAKE_PROFIT = new BigDecimal("52000.00");
    private static final BigDecimal STOP = new BigDecimal("49000.00");
    private static final BigDecimal STOP_LIMIT = new BigDecimal("48900.00");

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

    @Autowired BinanceBrokerAdapter adapter;
    @Autowired OrderService orderService;
    @Autowired PositionMonitorService positionMonitor;
    @Autowired CredentialEncryptionService encryption;
    @Autowired BrokerCredentialRepository credentials;
    @Autowired RiskProfileRepository profiles;
    @Autowired OrderRepository orders;
    @Autowired PositionRepository positions;

    @BeforeEach
    void reset() {
        EXCHANGE.reset();
    }

    private static String clientId() {
        return "tv-e-" + UUID.randomUUID().toString().substring(0, 20);
    }

    @Test
    @DisplayName("Entry reply lost: the fill is found by client order id and the order is sent only once")
    void entryReplyLost() {
        String id = clientId();
        EXCHANGE.nextOrderFault = FakeBinance.Fault.REPLY_LOST;

        var result = adapter.placeOrder("key", "secret", BrokerMode.TESTNET, new OrderRequest("BTCUSDT", "BUY", "MARKET", QTY, id));

        assertThat(result.success()).isTrue();
        assertThat(result.status()).isEqualTo("FILLED");
        assertThat(result.executedQty()).isEqualByComparingTo(QTY);
        assertThat(EXCHANGE.orderPosts).containsExactly(id);
    }

    @Test
    @DisplayName("Entry request never arrives: reported as unknown, not as filled, and not re-sent")
    void entryRequestLost() {
        String id = clientId();
        EXCHANGE.nextOrderFault = FakeBinance.Fault.REQUEST_LOST;

        var result = adapter.placeOrder("key", "secret", BrokerMode.TESTNET, new OrderRequest("BTCUSDT", "BUY", "MARKET", QTY, id));

        assertThat(result.success()).isFalse();
        assertThat(result.status()).isEqualTo("UNKNOWN");
        assertThat(EXCHANGE.orderPosts).containsExactly(id);
    }

    @Test
    @DisplayName("Stop-loss reply lost: the resting OCO is found and a second one is not placed")
    void ocoReplyLost() {
        String id = clientId();
        EXCHANGE.nextOcoFault = FakeBinance.Fault.REPLY_LOST;

        var result = adapter.placeExitOco("key", "secret", BrokerMode.TESTNET, "BTCUSDT", QTY, TAKE_PROFIT, STOP, STOP_LIMIT, id);

        assertThat(result.success()).isTrue();
        assertThat(result.ocoOrderListId()).isIn(EXCHANGE.ocos.keySet());
        assertThat(EXCHANGE.ocoPosts).containsExactly(id);
    }

    @Test
    @DisplayName("Stop-loss refused by the exchange: a confirmed failure, so the position can be closed, not 'unknown'")
    void ocoRefused() {
        EXCHANGE.nextOcoFault = FakeBinance.Fault.REFUSED;

        var result = adapter.placeExitOco("key", "secret", BrokerMode.TESTNET, "BTCUSDT", QTY, TAKE_PROFIT, STOP, STOP_LIMIT, clientId());

        assertThat(result.success()).isFalse();
        assertThat(result.verificationUncertain()).isFalse();
        assertThat(EXCHANGE.ocos).isEmpty();
    }

    @Test
    @DisplayName("Application dies after sending a buy: on recovery the position is adopted and protected, without buying again")
    void diedAfterSendingBuy() {
        String userId = "u-" + UUID.randomUUID();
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

        // What is on record at the moment of the crash: the order was marked as sent, nothing more.
        String id = clientId();
        Order order = orderService.create(userId, credential.getId(), null, "signal-1", "BTCUSDT", "BUY", "MARKET", QTY,
            new BigDecimal(FakeBinance.PRICE), id);
        order.setOrderRole("ENTRY");
        order.setTakeProfitPrice(TAKE_PROFIT);
        order.setStopLossTriggerPrice(STOP);
        order.setStatus(OrderStatus.SUBMITTING);
        order.setCreatedAt(LocalDateTime.now().minusMinutes(6));
        order.setExchangeCallStartedAt(LocalDateTime.now().minusMinutes(6));
        orders.save(order);
        String exchangeOrderId = EXCHANGE.fill(id, "BUY", QTY.toPlainString());

        orderService.recoverStuckSubmittingOrders();
        positionMonitor.reconcileCredential(credential);
        positionMonitor.reconcileCredential(credential);

        var open = positions.findByCredentialIdAndStatus(credential.getId(), "OPEN");
        assertThat(open).hasSize(1);
        assertThat(open.get(0).getEntryOrderId()).isEqualTo(exchangeOrderId);
        assertThat(open.get(0).getQuantity()).isEqualByComparingTo(QTY);
        assertThat(open.get(0).getOcoOrderListId()).isIn(EXCHANGE.ocos.keySet());
        assertThat(EXCHANGE.ocoPosts).hasSize(1);
        assertThat(EXCHANGE.orderPosts).isEmpty();
    }
}
