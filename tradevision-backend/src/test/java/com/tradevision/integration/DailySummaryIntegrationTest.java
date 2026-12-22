package com.tradevision.integration;

import com.tradevision.model.BrokerCredential;
import com.tradevision.model.BrokerMode;
import com.tradevision.model.BrokerType;
import com.tradevision.model.Position;
import com.tradevision.model.User;
import com.tradevision.repository.BrokerCredentialRepository;
import com.tradevision.repository.PositionRepository;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.DailySummaryService;
import com.tradevision.service.EmailService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The daily results email against a real database: it goes out once a day from 08:00 IST, only to
 * people who turned it on, and a failed send is tried again on the next run.
 */
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("local")
@SpringBootTest
class DailySummaryIntegrationTest {

    @Container
    static MongoDBContainer mongo = new MongoDBContainer(DockerImageName.parse("mongo:7"));

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongo::getReplicaSetUrl);
    }

    @Autowired DailySummaryService service;
    @Autowired com.tradevision.service.WeeklyReportService weekly;
    @Autowired UserRepository users;
    @Autowired BrokerCredentialRepository credentials;
    @Autowired PositionRepository positions;
    @MockitoBean EmailService email;

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private void at(int y, int m, int d, int h, int min) {
        ReflectionTestUtils.setField(service, "clock",
            Clock.fixed(ZonedDateTime.of(y, m, d, h, min, 0, 0, IST).toInstant(), ZoneId.of("UTC")));
    }

    private static LocalDateTime istToServer(int y, int m, int d, int h) {
        return LocalDateTime.of(y, m, d, h, 0).atZone(IST).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
    }

    private String userId;

    @BeforeEach
    void seed() {
        users.deleteAll();
        credentials.deleteAll();
        positions.deleteAll();
        User user = new User();
        user.setId(UUID.randomUUID().toString());
        user.setEmail("trader@example.com");
        user.setFirstName("Asha");
        user.setDailySummaryEmail(true);
        users.save(user);
        userId = user.getId();

        User optedOut = new User();
        optedOut.setId(UUID.randomUUID().toString());
        optedOut.setEmail("quiet@example.com");
        users.save(optedOut);

        BrokerCredential c = new BrokerCredential();
        c.setId("cred-1");
        c.setUserId(userId);
        c.setBroker(BrokerType.BINANCE);
        c.setMode(BrokerMode.PAPER);
        c.setKeyHint("paper");
        credentials.save(c);

        positions.save(closed(istToServer(2026, 12, 16, 22), "500"));   // the day before: in the totals only
        positions.save(closed(istToServer(2026, 12, 17, 10), "120.5"));  // on the reported day
        positions.save(closed(istToServer(2026, 12, 17, 23), "-40"));    // on the reported day, late evening IST
        positions.save(closed(istToServer(2026, 12, 18, 1), "70"));      // after it: totals only
    }

    private Position closed(LocalDateTime when, String pnl) {
        Position p = new Position();
        p.setUserId(userId);
        p.setCredentialId("cred-1");
        p.setMode(BrokerMode.PAPER);
        p.setSymbol("BTCUSDT");
        p.setStatus("CLOSED");
        p.setOpenedAt(when.minusHours(2));
        p.setClosedAt(when);
        p.setRealizedPnlQuote(new BigDecimal(pnl));
        return p;
    }

    @Test
    @DisplayName("Sends once a day from 08:00 IST, only to people who turned it on, about the previous IST day")
    void sendsOncePerDay() {
        when(email.sendAlert(any(), any(), any())).thenReturn(true);

        at(2026, 12, 18, 7, 59);
        service.sendDue();
        verify(email, never()).sendAlert(any(), any(), any());

        at(2026, 12, 18, 8, 5);
        service.sendDue();
        var body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(email).sendAlert(eq("trader@example.com"), eq("Your TradeVision 360 results for Thu 17 Dec 2026"), body.capture());
        assertThat(body.getValue())
            .contains("Hi Asha")
            .contains("BINANCE · PAPER · paper")
            .contains("That day: 2 trades closed (1 won, 1 lost), net +80.50 USDT.")
            .contains("So far: 4 trades, 75.00% won, net +650.50 USDT (+0.65%)")
            .contains("Open now: 0 positions.");

        at(2026, 12, 18, 8, 35);
        service.sendDue();
        verify(email, times(1)).sendAlert(any(), any(), any()); // not twice the same day
        assertThat(users.findById(userId).orElseThrow().getDailySummarySentOn()).isEqualTo(LocalDate.of(2026, 12, 18));

        at(2026, 12, 19, 8, 1);
        service.sendDue();
        verify(email, times(2)).sendAlert(eq("trader@example.com"), any(), any());
        verify(email, never()).sendAlert(eq("quiet@example.com"), any(), any());
    }

    @Test
    @DisplayName("A failed send is tried again on the next run")
    void failedSendIsRetried() {
        when(email.sendAlert(any(), any(), any())).thenReturn(false, true);
        at(2026, 12, 18, 9, 0);
        service.sendDue();
        assertThat(users.findById(userId).orElseThrow().getDailySummarySentOn()).isNull();
        service.sendDue();
        verify(email, times(2)).sendAlert(eq("trader@example.com"), any(), any());
        assertThat(users.findById(userId).orElseThrow().getDailySummarySentOn()).isEqualTo(LocalDate.of(2026, 12, 18));
    }

    @Test
    @DisplayName("The weekly report goes out once for a weekend, only to people who turned it on, and a failed send is retried")
    void weeklyReportOncePerWeek() {
        ReflectionTestUtils.setField(weekly, "clock", Clock.fixed(ZonedDateTime.of(2026, 12, 19, 9, 5, 0, 0, IST).toInstant(), ZoneId.of("UTC")));
        weekly.sendDue();
        verify(email, never()).sendAlert(any(), any(), any());   // daily is on, weekly is not

        User user = users.findById(userId).orElseThrow();
        user.setWeeklyReportEmail(true);
        users.save(user);
        when(email.sendAlert(any(), any(), any())).thenReturn(false, true);
        weekly.sendDue();
        assertThat(users.findById(userId).orElseThrow().getWeeklyReportSentFor()).isNull();
        weekly.sendDue();
        weekly.sendDue();

        var body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(email, times(2)).sendAlert(eq("trader@example.com"), eq("Your TradeVision 360 bots: week of 12 Dec to 18 Dec 2026"), body.capture());
        assertThat(body.getValue()).contains("CRYPTO BOT (paper, paper)")
            .contains("That week: 4 trades closed (3 won, 1 lost), +650.50 USDT.")
            .contains("Too early to judge");
        assertThat(users.findById(userId).orElseThrow().getWeeklyReportSentFor()).isEqualTo(LocalDate.of(2026, 12, 19));
    }
}
