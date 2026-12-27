package com.tradevision.service;

import com.tradevision.model.User;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.push.WebPushService;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class UserAlertsTest {

    @Test
    void send_failedPush_stillEmails() {
        WebPushService push = mock(WebPushService.class);
        EmailService email = mock(EmailService.class);
        UserRepository users = mock(UserRepository.class);
        User u = new User();
        u.setEmail("a@example.com");
        when(users.findById("u1")).thenReturn(Optional.of(u));
        doThrow(new RuntimeException("no network")).when(push).sendToUser(any(), any(), any(), any(), any());
        UserAlerts alerts = new UserAlerts(push, email, users);

        alerts.send("u1", "Crypto bot paused", "3 trades in a row lost money.", "/app/broker", "bot-paused-c1");

        verify(push, timeout(5000)).sendToUser("u1", "Crypto bot paused", "3 trades in a row lost money.", "/app/broker", "bot-paused-c1");
        verify(email, timeout(5000)).sendAlert("a@example.com", "TradeVision 360: Crypto bot paused", "3 trades in a row lost money.");
        alerts.stop();
    }
}
