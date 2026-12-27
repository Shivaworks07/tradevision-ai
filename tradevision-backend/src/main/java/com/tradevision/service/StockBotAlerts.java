package com.tradevision.service;

import com.tradevision.model.StockBotTrade;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Tells the owner of a live trade that the bot has stopped acting on it and a person must look. */
@Component
@RequiredArgsConstructor
public class StockBotAlerts {

    private final UserAlerts alerts;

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
        alerts.send(t.getUserId(), title, body, "/app/stock-bot", "stockbot-" + t.getId());
    }
}
