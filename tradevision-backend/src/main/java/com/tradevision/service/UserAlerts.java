package com.tradevision.service;

import com.tradevision.repository.UserRepository;
import com.tradevision.service.push.WebPushService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Tells one user something by phone/browser alert and email. Sent in the background; a failed alert never affects the caller. */
@Component
public class UserAlerts {

    private static final Logger log = LoggerFactory.getLogger(UserAlerts.class);

    private final WebPushService push;
    private final EmailService email;
    private final UserRepository users;
    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "user-alerts");
        t.setDaemon(true);
        return t;
    });

    public UserAlerts(WebPushService push, EmailService email, UserRepository users) {
        this.push = push;
        this.email = email;
        this.users = users;
    }

    /**
     * @param url the page a tap on the alert opens
     * @param tag alerts with the same tag replace each other on the device
     */
    public void send(String userId, String title, String body, String url, String tag) {
        try {
            pool.submit(() -> {
                try { push.sendToUser(userId, title, body, url, tag); }
                catch (RuntimeException e) { log.warn("Alert {} not pushed: {}", tag, e.getMessage()); }
                try { users.findById(userId).ifPresent(u -> email.sendAlert(u.getEmail(), "TradeVision 360: " + title, body)); }
                catch (RuntimeException e) { log.warn("Alert {} not emailed: {}", tag, e.getMessage()); }
            });
        } catch (RuntimeException e) {
            log.warn("Alert {} not sent: {}", tag, e.getMessage());
        }
    }

    @jakarta.annotation.PreDestroy
    void stop() { pool.shutdown(); }
}
