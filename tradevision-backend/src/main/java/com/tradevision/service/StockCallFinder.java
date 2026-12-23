package com.tradevision.service;

import com.tradevision.service.NseDailyPrices.Bar;
import com.tradevision.service.NseDailyPrices.Day;
import com.tradevision.service.broker.dto.Candle;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * The app's own daily buy calls on the 300 most traded NSE companies, with the facts the learning
 * model judges each by. The model's past examples were made with this same code, so what it
 * learned from and what it sees each evening are measured the same way.
 */
final class StockCallFinder {

    private StockCallFinder() {}

    static final int DAYS = 290, UNIVERSE = 300;
    /** Daily candles the stock bot reads for a call. */
    static final int WINDOW = 248;
    static final double MIN_CONFIDENCE = 55;
    static final int FACTS = 30;
    private static final float MIN_PRICE = 20;
    private static final String[] BULLISH = {"Hammer", "Bullish", "Morning", "Piercing", "Soldiers", "Bottom"};

    /** {@code risk} is the stop's distance as a fraction of the price; the target is 1.5 times as far. */
    record Found(String symbol, String isin, double confidence, double risk, double price, double[] facts) {}

    /** @param days consecutive trading days, oldest first; the calls are those at the last one's close, most traded stock first */
    static List<Found> find(List<Day> days, ServerSignalEngine engine) {
        if (days.size() < DAYS) throw new IllegalArgumentException("only " + days.size() + " days of prices");
        record Traded(Bar bar, double median) {}
        List<Bar> top = days.get(days.size() - 1).bySymbol().values().stream().filter(b -> b.company() && b.close() > MIN_PRICE)
            .map(b -> new Traded(b, medianValue(days, b))).filter(t -> t.median > 0)
            .sorted(Comparator.comparingDouble(Traded::median).reversed().thenComparing(t -> t.bar.symbol())).limit(UNIVERSE).map(Traded::bar).toList();
        List<double[][]> series = top.stream().map(b -> prices(days, b)).toList();
        double[] market = market(series);
        List<Found> out = new ArrayList<>();
        for (int i = 0; i < top.size(); i++) {
            List<Candle> c = candles(series.get(i), days);
            if (c.size() < WINDOW) continue;
            c = c.subList(c.size() - WINDOW, c.size());
            ServerSignalEngine.Signal s = engine.analyze(c);
            double price = c.get(WINDOW - 1).close(), risk = Math.abs(s.entry() - s.stopLoss()) / price;
            if (!"LONG".equals(s.direction()) || s.confidence() < MIN_CONFIDENCE || !(risk > 0) || !(risk < 1)) continue;
            out.add(new Found(top.get(i).symbol(), top.get(i).isin(), s.confidence(), risk, price, facts(c, s, risk, market, days.get(days.size() - 1).date().getDayOfWeek().getValue())));
        }
        return out;
    }

    private static double medianValue(List<Day> days, Bar last) {
        double[] v = new double[60];
        String symbol = last.symbol(), isin = last.isin();
        for (int i = 0; i < 60; i++) {
            Bar b = days.get(days.size() - 1 - i).find(symbol, isin);
            if (b == null) continue;
            v[i] = b.value();
            symbol = b.symbol();
            isin = b.isin();
        }
        Arrays.sort(v);
        return (v[29] + v[30]) / 2;
    }

    /** Split-adjusted open, high, low, close and shares traded, followed back through renames; NaN on a day without a trade. */
    private static double[][] prices(List<Day> days, Bar last) {
        int n = days.size();
        double[][] p = new double[5][n];
        for (double[] a : p) Arrays.fill(a, Double.NaN);
        String symbol = last.symbol(), isin = last.isin();
        double adjust = 1, laterOpen = Double.NaN;
        for (int i = n - 1; i >= 0; i--) {
            Bar b = days.get(i).find(symbol, isin);
            if (b == null) continue;
            symbol = b.symbol();
            isin = b.isin();
            if (!Double.isNaN(laterOpen)) adjust *= StockRuleRanking.splitFactor(laterOpen, b.close());
            laterOpen = b.open();
            p[0][i] = b.open() * adjust;
            p[1][i] = b.high() * adjust;
            p[2][i] = b.low() * adjust;
            p[3][i] = b.close() * adjust;
            p[4][i] = b.value() / p[3][i];
        }
        return p;
    }

    private static List<Candle> candles(double[][] p, List<Day> days) {
        List<Candle> out = new ArrayList<>();
        for (int i = 0; i < p[0].length; i++) {
            if (Double.isNaN(p[3][i])) continue;
            out.add(new Candle(days.get(i).date().atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(), p[0][i], p[1][i], p[2][i], p[3][i], p[4][i]));
        }
        return out;
    }

    /** The 300 stocks' average change over 1, 5, 20 and 60 days, the share above their 50-day average, and how jumpy the last 20 days were. */
    private static double[] market(List<double[][]> series) {
        int last = series.isEmpty() ? 0 : series.get(0)[3].length - 1;
        double[] m = new double[6];
        int[] back = {1, 5, 20, 60};
        for (int k = 0; k < back.length; k++) m[k] = averageChange(series, last, back[k]);
        int above = 0;
        for (double[][] s : series) {
            double[] c = Arrays.stream(s[3], last - 49, last + 1).filter(v -> !Double.isNaN(v)).toArray();
            if (c.length >= 40 && s[3][last] > Arrays.stream(c).average().orElse(0)) above++;
        }
        m[4] = series.isEmpty() ? Double.NaN : (double) above / series.size();
        double[] daily = new double[20];
        for (int i = 0; i < 20; i++) daily[i] = averageChange(series, last - i, 1);
        double mean = Arrays.stream(daily).average().orElse(0);
        m[5] = Math.sqrt(Arrays.stream(daily).map(v -> (v - mean) * (v - mean)).sum() / 19);
        return m;
    }

    private static double averageChange(List<double[][]> series, int at, int back) {
        return series.stream().mapToDouble(s -> s[3][at] / s[3][at - back] - 1).filter(v -> !Double.isNaN(v)).map(v -> Math.clamp(v, -0.9, 3)).average().orElse(Double.NaN);
    }

    /** The order is fixed: saved examples depend on it. */
    private static double[] facts(List<Candle> c, ServerSignalEngine.Signal s, double risk, double[] market, int weekday) {
        int last = c.size() - 1;
        double price = c.get(last).close(), high = c.stream().mapToDouble(Candle::high).max().orElse(price), low = c.stream().mapToDouble(Candle::low).min().orElse(price);
        double range = c.get(last).high() - c.get(last).low();
        long patterns = s.patterns().stream().filter(p -> Arrays.stream(BULLISH).anyMatch(p::contains)).count();
        double r20 = change(c, 20), r60 = change(c, 60);
        return new double[]{s.confidence(), s.bullScore(), s.bearScore(), s.net(), s.atrPercent(), s.rsi14(), s.macdBull() ? 1 : 0, s.volumeRatio(),
            patterns, risk / (s.atrPercent() / 100), change(c, 1), change(c, 5), r20, r60, change(c, last), price / average(c, 20) - 1,
            price / average(c, 50) - 1, price / average(c, 100) - 1, price / high - 1, price / low - 1, range > 0 ? (price - c.get(last).low()) / range : 0.5,
            market[0], market[1], market[2], market[3], market[4], market[5], r20 - market[2], r60 - market[3], weekday};
    }

    private static double change(List<Candle> c, int back) { return c.get(c.size() - 1).close() / c.get(c.size() - 1 - back).close() - 1; }

    private static double average(List<Candle> c, int days) {
        return c.subList(c.size() - days, c.size()).stream().mapToDouble(Candle::close).average().orElse(Double.NaN);
    }

    /** The values that cut each fact into {@link BoostedTrees#BINS} about equally full bins. */
    static double[][] edges(List<double[]> facts) {
        double[][] out = new double[FACTS][];
        for (int f = 0; f < FACTS; f++) {
            int col = f;
            double[] v = facts.stream().mapToDouble(x -> x[col]).filter(x -> !Double.isNaN(x)).sorted().toArray();
            List<Double> e = new ArrayList<>();
            for (int b = 1; b < BoostedTrees.BINS; b++) {
                double x = v[(int) ((long) v.length * b / BoostedTrees.BINS)];
                if (e.isEmpty() || x > e.get(e.size() - 1)) e.add(x);
            }
            out[f] = e.stream().mapToDouble(Double::doubleValue).toArray();
        }
        return out;
    }

    static byte[] bins(double[] facts, double[][] edges) {
        byte[] out = new byte[FACTS];
        for (int f = 0; f < FACTS; f++) {
            // The edges were cut from facts saved as floats: a fact exactly on one must be rounded the same way.
            int at = Double.isNaN(facts[f]) ? edges[f].length : Arrays.binarySearch(edges[f], (float) facts[f]);
            out[f] = (byte) (at >= 0 ? Math.min(at + (Double.isNaN(facts[f]) ? 0 : 1), edges[f].length) : -at - 1);
        }
        return out;
    }
}
