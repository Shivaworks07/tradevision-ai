package com.tradevision.service;

import com.tradevision.model.StockBotTrade;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.push.WebPushService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Tells the owner of a live trade, by phone/browser alert and email, that the bot has stopped
 * acting on it and a person must look. Sent in the background; a failed alert never affects the
 * trade.
 */
@Component
public class StockBotAlerts {

    private static final Logger log = LoggerFactory.getLogger(StockBotAlerts.class);

    private final WebPushService push;
    private final EmailService email;
    private final UserRepository users;
    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "stockbot-alerts");
        t.setDaemon(true);
        return t;
    });

    public StockBotAlerts(WebPushService push, EmailService email, UserRepository users) {
        this.push = push;
        this.email = email;
        this.users = users;
    }

    /** The bot could not work out a trade's state and leaves it alone until the user checks it. */
    public void needsCheck(StockBotTrade t, String why) {
        send(t, "Check your " + t.getSymbol() + " trade", why
            + " The bot will not sell these shares until you check them and press Mark checked on the Stock bot page.");
    }

    /** A trade waiting for the user's check has fallen to its stop-loss: nobody else is watching it. */
    public void belowStop(StockBotTrade t, double price) {
        send(t, t.getSymbol() + " is below its stop-loss", String.format(java.util.Locale.ROOT,
            "%s is at ₹%.2f, below the stop-loss of ₹%.2f. This trade is waiting for your check, so the bot is not selling it. "
                + "Look at it in the Angel One app now.", t.getSymbol(), price, t.getStopLoss()));
    }

    private void send(StockBotTrade t, String title, String body) {
        try {
            pool.submit(() -> {
                try { push.sendToUser(t.getUserId(), title, body, "/app/stock-bot", "stockbot-" + t.getId()); }
                catch (RuntimeException e) { log.warn("[StockBot] alert for trade {} not pushed: {}", t.getId(), e.getMessage()); }
                try { users.findById(t.getUserId()).ifPresent(u -> email.sendAlert(u.getEmail(), "TradeVision 360: " + title, body)); }
                catch (RuntimeException e) { log.warn("[StockBot] alert for trade {} not emailed: {}", t.getId(), e.getMessage()); }
            });
        } catch (RuntimeException e) {
            log.warn("[StockBot] alert for trade {} not sent: {}", t.getId(), e.getMessage());
        }
    }

    @jakarta.annotation.PreDestroy
    void stop() { pool.shutdown(); }
}
