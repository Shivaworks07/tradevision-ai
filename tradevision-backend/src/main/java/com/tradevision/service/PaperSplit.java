package com.tradevision.service;

import com.tradevision.model.StockBotTrade;
import com.tradevision.service.broker.dto.Candle;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * A share split or bonus issue while a paper trade is held for days. The price falls overnight and
 * the holder gets more shares, so without this the trade would show a loss that never happened, and
 * a stop-loss would sell on it.
 */
final class PaperSplit {

    private PaperSplit() {}

    /**
     * Puts the trade in today's shares when its buy price no longer fits the day it was bought on.
     * Works whether the price history is already adjusted for the split or not yet, and changes
     * nothing when asked again.
     *
     * @return true when the trade was changed; the caller saves it
     */
    static boolean follow(StockBotTrade t, List<Candle> daily) {
        if (t.getOpenedAt() == null || t.getQuantity() < 1) return false;
        LocalDate bought = day(t.getOpenedAt());
        double low = 0, high = 0, lastClose = 0;
        for (Candle c : daily) {
            LocalDate d = day(Instant.ofEpochMilli(c.time()));
            if (d.isBefore(bought) || !(c.low() > 0)) continue;
            if (lastClose == 0) {
                if (!d.equals(bought)) return false;   // the history no longer reaches back to the buy
                low = c.low();
                high = c.high();
            } else {
                double f = StockRuleRanking.splitFactor(c.open(), lastClose);
                low *= f;
                high *= f;
            }
            lastClose = c.close();
        }
        double entry = t.getEntryPrice();
        if (lastClose == 0 || entry >= low * 0.99 && entry <= high * 1.01) return false;
        double f = StockRuleRanking.splitFactor((low + high) / 2, entry);
        int shares = (int) Math.floor(t.getQuantity() / f + 1e-6);
        if (f == 1 || shares < 1) return false;
        t.setEntryPrice(StockBotService.round2(entry * t.getQuantity() / shares));   // what was paid stays the same
        t.setStopLoss(StockBotService.round2(t.getStopLoss() * f));
        t.setTarget(StockBotService.round2(t.getTarget() * f));
        t.setDayLowAtBuy(t.getDayLowAtBuy() * f);
        t.setQuantity(shares);
        t.setRequestedQuantity(shares);
        t.setNote("Split or bonus issue: the shares and prices were adjusted.");
        return true;
    }

    private static LocalDate day(Instant at) { return at.atZone(StockBotService.IST).toLocalDate(); }
}
