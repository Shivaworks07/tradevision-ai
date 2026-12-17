package com.tradevision.integration;

import com.tradevision.dto.PageDto;
import com.tradevision.model.ApiMetric;
import com.tradevision.model.Position;
import com.tradevision.model.TradeCallRecord;
import com.tradevision.model.User;
import com.tradevision.repository.PositionRepository;
import com.tradevision.service.AdminAccountService;
import com.tradevision.service.AdminConsoleService;
import com.tradevision.service.TradeCallService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** The admin screens' queries and the 20-per-page lists against a real MongoDB. */
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("local")
@SpringBootTest(properties = {"app.admin.email=boss@example.com", "app.admin.password=correct-horse-battery"})
class AdminConsoleIntegrationTest {

    @Container
    static MongoDBContainer mongo = new MongoDBContainer(DockerImageName.parse("mongo:7"));

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongo::getReplicaSetUrl);
    }

    @Autowired private MongoTemplate db;
    @Autowired private AdminConsoleService console;
    @Autowired private AdminAccountService adminAccount;
    @Autowired private TradeCallService calls;
    @Autowired private PositionRepository positions;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private com.tradevision.util.OtpUtil otpUtil;
    @Autowired private com.tradevision.service.AuthService authService;

    @BeforeEach
    void clean() {
        for (Class<?> type : new Class<?>[]{User.class, ApiMetric.class, TradeCallRecord.class, Position.class}) {
            db.remove(new Query(), type);
        }
    }

    private User user(int n) {
        User u = new User();
        u.setEmail("user" + n + "@example.com");
        u.setFirstName("User" + n);
        return db.save(u);
    }

    private void call(String userId, String endpoint, long ms, int status) {
        ApiMetric m = new ApiMetric();
        m.setUserId(userId);
        m.setMethod("GET");
        m.setEndpoint(endpoint);
        m.setLatencyMs(ms);
        m.setStatusCode(status);
        m.setError(status >= 400);
        m.setRecordedAt(LocalDateTime.now().minusMinutes(1));
        db.save(m);
    }

    @Test
    void usersArePagedSearchedFilteredAndCounted() {
        User first = null;
        for (int i = 0; i < 25; i++) { User u = user(i); if (first == null) first = u; }
        call(first.getId(), "/api/user/profile", 10, 200);

        var page1 = console.users("", "ALL", 0);
        var page2 = console.users("", "ALL", 1);
        assertThat(page1.items()).hasSize(PageDto.SIZE);
        assertThat(page2.items()).hasSize(5);
        assertThat(page1.total()).isEqualTo(25);
        assertThat(console.users("USER7@", "ALL", 0).items()).hasSize(1);
        assertThat(console.users("(", "ALL", 0).items()).isEmpty();
        assertThat(console.users("", "ACTIVE", 0).items()).singleElement()
            .satisfies(row -> assertThat(row.activeNow()).isTrue());
        assertThat(console.userStats().registered()).isEqualTo(25);
        assertThat(console.userStats().activeNow()).isEqualTo(1);
        assertThat(console.userStats().loggedIn()).isZero();
    }

    @Test
    void envAdminSignsInThenBlockingEndsAUsersSession() {
        org.mockito.Mockito.doReturn("246810").when(otpUtil).generateCode();
        // Password alone: only a code is sent, no session.
        var first = adminAccount.login("boss@example.com", "correct-horse-battery", null, "browser-1");
        assertThat(first.isSuccess()).isTrue();
        assertThat(first.getData()).isEqualTo(java.util.Map.of("codeRequired", true));
        assertThat(console.users("boss@", "ADMIN", 0).items()).isEmpty();
        // The code works only in the browser it was sent to.
        assertThat(adminAccount.login("boss@example.com", "correct-horse-battery", "246810", "browser-2").isSuccess()).isFalse();
        assertThat(adminAccount.login("boss@example.com", "correct-horse-battery", "246810", "browser-1").isSuccess()).isTrue();
        // Single use.
        assertThat(adminAccount.login("boss@example.com", "correct-horse-battery", "246810", "browser-1").isSuccess()).isFalse();
        var admin = console.users("boss@", "ADMIN", 0).items().get(0);
        assertThat(admin.loggedIn()).isTrue();

        User target = user(1);
        long before = target.getTokenVersion();
        console.setBlocked(admin.user().id(), target.getId(), true);

        User blocked = db.findById(target.getId(), User.class);
        assertThat(blocked.isBlocked()).isTrue();
        assertThat(blocked.getTokenVersion()).isEqualTo(before + 1);
        assertThat(console.users("", "BLOCKED", 0).total()).isEqualTo(1);
        assertThat(console.actions(0).items()).singleElement().satisfies(a -> assertThat(a.action()).isEqualTo("BLOCK"));
        assertThat(console.user(target.getId()).account().blocked()).isTrue();
        assertThat(console.system()).containsEntry("databaseUp", true);
    }

    @Test
    void apiTimesAreGroupedByRouteAndErrorsListed() {
        call("x", "/api/positions/credential/64b7f0c2a1b2c3d4e5f60718/incidents", 100, 200);
        call("x", "/api/positions/credential/64b7f0c2a1b2c3d4e5f60719/incidents", 300, 500);
        call("x", "/api/news", 20, 200);

        var report = console.performance(24, "p95", 0);
        assertThat(report.requests()).isEqualTo(3);
        assertThat(report.errors()).isEqualTo(1);
        assertThat(report.endpoints().items()).hasSize(2);
        assertThat(report.endpoints().items().get(0)).satisfies(e -> {
            assertThat(e.endpoint()).isEqualTo("/api/positions/credential/{id}/incidents");
            assertThat(e.calls()).isEqualTo(2);
            assertThat(e.p95Ms()).isEqualTo(300);
        });
        assertThat(console.errors(0).total()).isEqualTo(1);
    }

    @Test
    void trackRecordAndPositionsFilterBeforePaging() {
        for (int i = 0; i < 30; i++) {
            TradeCallRecord c = new TradeCallRecord();
            c.setUserId("trader");
            c.setMarket("CRYPTO");
            c.getOutcome().setResult(i < 22 ? "HIT_T1" : "HIT_SL");
            db.save(c);
            Position p = new Position();
            p.setUserId("trader");
            p.setCredentialId("cred");
            p.setStatus(i < 22 ? "CLOSED" : "OPEN");
            p.setSymbol("SYM" + i + "USDT");
            db.save(p);
        }
        assertThat(page(calls.getHistory("trader", "CRYPTO", "WIN", 0))).satisfies(p -> {
            assertThat(p.items()).hasSize(20);
            assertThat(p.total()).isEqualTo(22);
        });
        assertThat(page(calls.getHistory("trader", "ALL", "LOSS", 0)).total()).isEqualTo(8);
        assertThat(page(calls.getHistory("trader", "STOCK", "ALL", 0)).total()).isZero();
        assertThat(positions.findByUserIdAndCredentialIdAndStatus("trader", "cred", "CLOSED", PageRequest.of(1, 20))).hasSize(2);
        assertThat(positions.countByUserIdAndCredentialIdAndStatus("trader", "cred", "OPEN")).isEqualTo(8);
    }

    private static PageDto<?> page(com.tradevision.dto.ApiResponse<?> response) {
        return (PageDto<?>) response.getData();
    }
}
