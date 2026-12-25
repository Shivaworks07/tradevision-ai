package com.tradevision.service;

import com.tradevision.model.StockBotTrade;
import com.tradevision.service.broker.dto.Candle;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * A paper trade's stop-loss that was reached between two of the bot's looks at the price. The bot
 * looks every five minutes, but a real stop order waits at the exchange and sells on a dip of a few
 * seconds. So the lows of the candles since the buy are checked too, and paper loses what a real
 * account would have. Targets are not: a live trade's target is also only checked on each run.
 *
 * @param price where a stop order would have sold: the stop, or the candle's open if it opened below
 * @param low   the low that reached the stop
 * @param at    when: the candle's time, or that day's close when only the day is known
 */
record MissedStop(double price, double low, Instant at) {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);

    /** For a swing trade, from daily candles (the last one is today's, still forming). */
    static Optional<MissedStop> onDays(StockBotTrade t, List<Candle> daily, ZonedDateTime now) {
        if (t.getOpenedAt() == null) return Optional.empty();
        LocalDate bought = day(t.getOpenedAt());
        for (Candle c : daily) {
            LocalDate d = day(Instant.ofEpochMilli(c.time()));
            if (d.isBefore(bought) || !reached(c, t)) continue;
            // On the day of the buy the low may be from before it: it counts only if the day had
            // not been that low yet when the bot bought.
            boolean buyDay = d.equals(bought);
            if (buyDay && t.getDayLowAtBuy() <= t.getStopLoss()) continue;
            Instant at = d.isBefore(now.toLocalDate())
                ? d.atTime(LocalTime.of(15, 30)).atZone(StockBotService.IST).toInstant() : now.toInstant();
            return Optional.of(new MissedStop(buyDay ? t.getStopLoss() : fill(c, t), c.low(), at));
        }
        return Optional.empty();
    }

    /** For an intraday trade, from its own finished candles that started after the buy. */
    static Optional<MissedStop> onCandles(StockBotTrade t, List<Candle> candles) {
        if (t.getOpenedAt() == null) return Optional.empty();
        return candles.stream()
            .filter(c -> c.time() >= t.getOpenedAt().toEpochMilli() && reached(c, t))
            .findFirst()
            .map(c -> new MissedStop(fill(c, t), c.low(), Instant.ofEpochMilli(c.time())));
    }

    String note() {
        return String.format(Locale.ENGLISH, "Fell to ₹%,.2f on %s, between two of the bot's checks. A real stop-loss would have sold there, so this paper trade is closed the same way.",
            low, DAY.format(at.atZone(StockBotService.IST)));
    }

    private static boolean reached(Candle c, StockBotTrade t) { return c.low() > 0 && c.low() <= t.getStopLoss(); }

    private static double fill(Candle c, StockBotTrade t) { return c.open() > 0 ? Math.min(c.open(), t.getStopLoss()) : t.getStopLoss(); }

    private static LocalDate day(Instant at) { return at.atZone(StockBotService.IST).toLocalDate(); }
}
