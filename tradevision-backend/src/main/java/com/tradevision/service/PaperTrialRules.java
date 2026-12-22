package com.tradevision.service;

import com.tradevision.model.PaperTrialCoin;
import com.tradevision.model.PaperTrialTrade;
import com.tradevision.service.broker.dto.Candle;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The two rules the paper trial compares, on 1-hour candles, buys only, one trade per coin and
 * rule at a time. Both enter at the close of the candle that gave the signal.
 *
 * <ul>
 *   <li><b>BREAKOUT</b>: the close is above the high of the 50 candles before it while Bitcoin is
 *       rising (its close and 50 EMA above its 200 EMA). The stop starts 3 ATR below the entry and
 *       follows 3 ATR behind the highest close. No target.</li>
 *   <li><b>CALLS</b>: today's buy calls with 60% confidence or more, sold at Target 1, the stop,
 *       or after 50 candles.</li>
 * </ul>
 *
 * A candle that touches both the stop and the target counts as the stop, and one that opens below
 * the breakout's stop is sold at that open.
 */
final class PaperTrialRules {

    private PaperTrialRules() {}

    static final String BREAKOUT = "BREAKOUT";
    static final String CALLS = "CALLS";
    static final double CALL_CONFIDENCE = 60;
    static final int CALL_HOLD = 50;
    static final int BREAKOUT_WINDOW = 50;
    static final double TRAIL_ATR = 3;
    /** Binance fee and slippage, both ways, as a percent of the money put in. */
    static final double COST_PCT = 0.30;
    static final long HOUR = 3_600_000L;

    /**
     * Plays every candle after {@code coin.lastCandle} and moves the coin on, returning the trades
     * that finished. Stops early at a candle later than the last one known for Bitcoin.
     *
     * @param candles closed candles, oldest first, with enough before the new ones for the averages
     * @param btcUp   by candle open time, whether Bitcoin was rising at its close
     * @param calls   today's call on the candles given to it (the last one is the newest), or null
     */
    static List<PaperTrialTrade> play(PaperTrialCoin coin, List<Candle> candles, Map<Long, Boolean> btcUp,
                                      long btcLast, Function<List<Candle>, HistoricalReplayService.TradableSignal> calls) {
        List<PaperTrialTrade> done = new ArrayList<>();
        double[] atr = atr(candles);
        for (int i = 0; i < candles.size(); i++) {
            Candle c = candles.get(i);
            if (c.time() <= coin.getLastCandle()) continue;
            if (c.time() > btcLast) break;
            boolean breakoutFree = true, callsFree = true;
            for (Iterator<PaperTrialCoin.Open> it = coin.getOpen().iterator(); it.hasNext(); ) {
                PaperTrialCoin.Open t = it.next();
                PaperTrialTrade closed = advance(coin.getSymbol(), t, c, atr[i]);
                if (closed != null) { done.add(closed); it.remove(); }
                // Not free on the candle it closed on either: the next entry waits for a later one.
                if (BREAKOUT.equals(t.getRule())) breakoutFree = false; else callsFree = false;
            }
            if (breakoutFree && i >= BREAKOUT_WINDOW && atr[i] > 0 && btcUp.getOrDefault(c.time(), false)
                    && c.close() > highBefore(candles, i)) {
                coin.getOpen().add(new PaperTrialCoin.Open(BREAKOUT, c.time(), c.close(),
                    c.close() - TRAIL_ATR * atr[i], 0, c.close(), 0, 0));
            }
            if (callsFree && i + 1 >= HistoricalReplayService.SCAN_WINDOW) {
                var s = calls.apply(candles.subList(i + 1 - HistoricalReplayService.SCAN_WINDOW, i + 1));
                if (s != null && s.stopLoss() < c.close() && s.target1() > c.close()) {
                    coin.getOpen().add(new PaperTrialCoin.Open(CALLS, c.time(), c.close(),
                        s.stopLoss(), s.target1(), c.close(), 0, s.confidence()));
                }
            }
            coin.setLastCandle(c.time());
            coin.setLastPrice(c.close());
        }
        return done;
    }

    /** Plays one candle on an open trade; the finished trade when it closed, else null. */
    private static PaperTrialTrade advance(String symbol, PaperTrialCoin.Open t, Candle c, double atr) {
        t.setBars(t.getBars() + 1);
        if (BREAKOUT.equals(t.getRule())) {
            if (c.low() <= t.getStop()) return close(symbol, t, c, Math.min(t.getStop(), c.open()), "STOP");
            t.setHighest(Math.max(t.getHighest(), c.close()));
            t.setStop(Math.max(t.getStop(), t.getHighest() - TRAIL_ATR * atr));
            return null;
        }
        if (c.low() <= t.getStop()) return close(symbol, t, c, t.getStop(), "STOP");
        if (c.high() >= t.getTarget()) return close(symbol, t, c, t.getTarget(), "TARGET");
        return t.getBars() >= CALL_HOLD ? close(symbol, t, c, c.close(), "TIME") : null;
    }

    private static PaperTrialTrade close(String symbol, PaperTrialCoin.Open t, Candle c, double price, String reason) {
        return new PaperTrialTrade(t.getRule() + "-" + symbol + "-" + t.getTime(), t.getRule(), symbol, t.getTime() + HOUR,
            c.time() + HOUR, t.getEntry(), price, reason, (price / t.getEntry() - 1) * 100 - COST_PCT, t.getConfidence());
    }

    private static double highBefore(List<Candle> candles, int i) {
        double h = 0;
        for (int k = i - BREAKOUT_WINDOW; k < i; k++) h = Math.max(h, candles.get(k).high());
        return h;
    }

    /** Whether Bitcoin was rising at the close of each candle. */
    static Map<Long, Boolean> rising(List<Candle> btc) {
        Map<Long, Boolean> up = new HashMap<>();
        double e50 = 0, e200 = 0;
        for (int i = 0; i < btc.size(); i++) {
            double c = btc.get(i).close();
            e50 = i == 0 ? c : e50 + (c - e50) * 2 / 51;
            e200 = i == 0 ? c : e200 + (c - e200) * 2 / 201;
            up.put(btc.get(i).time(), c > e200 && e50 > e200);
        }
        return up;
    }

    /** Wilder's 14-candle average true range at each candle. */
    private static double[] atr(List<Candle> candles) {
        double[] a = new double[candles.size()];
        for (int i = 1; i < a.length; i++) {
            Candle c = candles.get(i);
            double before = candles.get(i - 1).close();
            double tr = Math.max(c.high() - c.low(), Math.max(Math.abs(c.high() - before), Math.abs(c.low() - before)));
            a[i] = i == 1 ? tr : a[i - 1] + (tr - a[i - 1]) / 14;
        }
        return a;
    }
}
