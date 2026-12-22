package com.tradevision.service;

import com.tradevision.service.broker.dto.Candle;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Replays the call engine over past candles, one trade at a time, and scores each call two ways:
 *
 * <ul>
 *   <li><b>A, all at Target 1</b>: the whole position sells at Target 1 or the stop, which is what
 *       both bots do today.</li>
 *   <li><b>B, half at 1R, then trail</b>: half sells once the price has moved one risk in favour,
 *       the stop on the rest moves to the entry, and then trails one ATR behind the best price
 *       since, until Target 2.</li>
 * </ul>
 *
 * Only candles up to each step are shown to the engine. Entry is the next candle's open, with
 * the call's stop and target distances kept. A candle that touches both the stop and a target
 * counts as the stop. A trade still open after the call's hold period is closed at that candle's
 * close. Results are in R (multiples of the risk), after the round-trip cost.
 */
public final class CallSimulator {

    private CallSimulator() {}

    /** One replayed call. {@code time} is the open time of the candle the call was made on. */
    public record Trade(long time, String direction, double confidence, boolean target1First, boolean stopFirst,
                        double rAllAtTarget, double rHalfAndTrail, int bars) {}

    /** Candles a call is given to play out, from the hold period each timeframe's call names. */
    public static int horizonBars(String timeframe) {
        return switch (timeframe == null ? "" : timeframe.toLowerCase()) {
            case "1h" -> 24;
            case "4h" -> 18;
            case "1d" -> 10;
            default -> 20;
        };
    }

    /** The confidence groups the results are reported in. */
    public static String bucket(double confidence) {
        if (confidence >= 80) return "80+";
        if (confidence >= 70) return "70-80";
        if (confidence >= 60) return "60-70";
        return "<60";
    }

    /**
     * @param window    candles the engine is shown at each step (the live window)
     * @param horizon   candles each trade is given
     * @param cost      the round-trip cost as a fraction of the price (fees plus slippage)
     * @param longOnly  spot bots only buy; sell calls are then not replayed
     */
    public static List<Trade> replay(List<Candle> candles, int window, int horizon, double cost, boolean longOnly,
                                     Function<List<Candle>, ServerSignalEngine.Signal> engine) {
        List<Trade> out = new ArrayList<>();
        if (candles == null || candles.size() <= window + horizon) return out;
        int i = window;
        while (i + horizon <= candles.size()) {
            ServerSignalEngine.Signal s;
            try {
                s = engine.apply(candles.subList(i - window, i));
            } catch (RuntimeException e) {
                i++;
                continue;
            }
            Trade t = s == null ? null : play(candles, i, horizon, cost, longOnly, s);
            if (t == null) { i++; continue; }
            out.add(t);
            i += t.bars();   // one trade at a time: the next call is looked for after this one ends
        }
        return out;
    }

    /** Plays one call from the open of candle {@code at}; null when the call can't be traded. */
    static Trade play(List<Candle> c, int at, int horizon, double cost, boolean longOnly, ServerSignalEngine.Signal s) {
        boolean lng = "LONG".equals(s.direction());
        if (!lng && (!"SHORT".equals(s.direction()) || longOnly)) return null;
        double risk = Math.abs(s.entry() - s.stopLoss());
        double t1d = Math.abs(s.target1() - s.entry());
        if (!(risk > 0) || !(t1d > 0) || !Double.isFinite(risk) || !Double.isFinite(t1d)) return null;
        if (lng ? s.stopLoss() >= s.entry() || s.target1() <= s.entry() : s.stopLoss() <= s.entry() || s.target1() >= s.entry()) return null;
        double t2d = Math.max(t1d, Math.abs(s.target2() - s.entry()));
        double entry = c.get(at).open();
        if (!(entry > 0)) return null;
        double dir = lng ? 1 : -1;
        double stop = entry - dir * risk, t1 = entry + dir * t1d, oneR = entry + dir * risk, t2 = entry + dir * t2d;
        double atr = s.atrPercent() > 0 ? s.atrPercent() / 100 * entry : risk;
        double costR = cost * entry / risk;

        // A: all at Target 1.
        double rA = Double.NaN;
        boolean t1First = false, stopFirst = false;
        int barsA = horizon;
        for (int k = 0; k < horizon; k++) {
            Candle b = c.get(at + k);
            if (lng ? b.low() <= stop : b.high() >= stop) { rA = -1; stopFirst = true; barsA = k + 1; break; }
            if (lng ? b.high() >= t1 : b.low() <= t1) { rA = t1d / risk; t1First = true; barsA = k + 1; break; }
        }
        if (Double.isNaN(rA)) rA = dir * (c.get(at + horizon - 1).close() - entry) / risk;

        // B: half at 1R, the rest trailing one ATR behind the best price since, capped at Target 2.
        double rB = Double.NaN;
        int k = 0;
        for (; k < horizon; k++) {
            Candle b = c.get(at + k);
            if (lng ? b.low() <= stop : b.high() >= stop) { rB = -1; break; }
            if (lng ? b.high() >= oneR : b.low() <= oneR) break;
        }
        if (Double.isNaN(rB)) {
            if (k >= horizon) {
                rB = dir * (c.get(at + horizon - 1).close() - entry) / risk;
            } else {
                double best = lng ? c.get(at + k).high() : c.get(at + k).low();
                double exit = Double.NaN;
                for (int j = k + 1; j < horizon && Double.isNaN(exit); j++) {
                    Candle b = c.get(at + j);
                    double trail = lng ? Math.max(entry, best - atr) : Math.min(entry, best + atr);
                    if (lng ? b.low() <= trail : b.high() >= trail) exit = trail;
                    else if (lng ? b.high() >= t2 : b.low() <= t2) exit = t2;
                    best = lng ? Math.max(best, b.high()) : Math.min(best, b.low());
                }
                if (Double.isNaN(exit)) exit = c.get(at + horizon - 1).close();
                rB = 0.5 + 0.5 * dir * (exit - entry) / risk;
            }
        }
        long time = at > 0 ? c.get(at - 1).time() : c.get(at).time();
        return new Trade(time, s.direction(), s.confidence(), t1First, stopFirst, rA - costR, rB - costR, barsA);
    }

    /** Totals for a set of replayed calls. */
    public record Stats(int trades, int target1First, int stopFirst, Double target1Pct, double avgRAllAtTarget,
                        double avgRHalfAndTrail) {
        public static Stats of(List<Trade> ts) {
            int n = ts.size();
            int w = (int) ts.stream().filter(Trade::target1First).count();
            int l = (int) ts.stream().filter(Trade::stopFirst).count();
            double a = ts.stream().mapToDouble(Trade::rAllAtTarget).average().orElse(0);
            double b = ts.stream().mapToDouble(Trade::rHalfAndTrail).average().orElse(0);
            return new Stats(n, w, l, n == 0 ? null : round(100.0 * w / n, 1), round(a, 3), round(b, 3));
        }
    }

    static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }

    /** Groups candles of {@code baseMs} into longer ones aligned to UTC, as Binance's own are; incomplete ones are left out. */
    public static List<Candle> aggregate(List<Candle> candles, long baseMs, long periodMs) {
        List<Candle> out = new ArrayList<>();
        long start = Long.MIN_VALUE;
        double o = 0, h = 0, l = 0, cl = 0, v = 0;
        int count = 0;
        int expected = (int) (periodMs / baseMs);
        for (Candle c : candles) {
            long p = Math.floorDiv(c.time(), periodMs) * periodMs;
            if (p != start) {
                if (count == expected) out.add(new Candle(start, o, h, l, cl, v));
                start = p; o = c.open(); h = c.high(); l = c.low(); v = 0; count = 0;
            }
            h = Math.max(h, c.high());
            l = Math.min(l, c.low());
            cl = c.close();
            v += c.volume();
            count++;
        }
        if (count == expected) out.add(new Candle(start, o, h, l, cl, v));
        return out;
    }
}
