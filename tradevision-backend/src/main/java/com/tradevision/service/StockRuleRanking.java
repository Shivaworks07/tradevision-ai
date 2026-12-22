package com.tradevision.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradevision.service.NseDailyPrices.Bar;
import com.tradevision.service.NseDailyPrices.Day;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Ranks the 300 most traded NSE companies two ways, from past prices only:
 * <ul>
 *   <li><b>winners</b>: the biggest rise over the past year, leaving out the latest month;</li>
 *   <li><b>model</b>: small decision trees trained on 2013 to November 2026 (rules/stock-model.json)
 *       to order stocks by their next 20 trading days.</li>
 * </ul>
 * The sums mirror the study both rules were chosen with; StockRuleRankingTest holds them to it.
 */
final class StockRuleRanking {

    private StockRuleRanking() {}

    /** Trading days to load: a year for the winners rule plus room for days a stock didn't trade. */
    static final int DAYS = 290;
    static final int UNIVERSE = 300;
    private static final int MIN_DAYS_LISTED = 260;
    private static final float MIN_PRICE = 20;
    private static final int BINS = 32;
    private static final double NAN = Double.NaN;
    /** Price ratios left by share splits and bonus issues. */
    private static final double[] SPLITS = {1 / 2., 1 / 5., 1 / 10., 1 / 3., 1 / 4., 2 / 3., 3 / 4., 3 / 5., 2 / 5., 4 / 5., 5 / 6., 1 / 6.,
        1 / 20., 1 / 8., 5 / 7., 2 / 7., 1 / 7., 1 / 11., 1 / 21., 1 / 9., 1 / 16., 3 / 8., 4 / 7., 1 / 100., 1 / 50., 1 / 15., 1 / 25.,
        1 / 12., 1 / 13., 1 / 26., 1 / 40.};

    /** All three lists hold the day's current symbols, best first ({@code universe}: most traded first). */
    record Ranking(List<Bar> universe, List<Bar> winners, List<Bar> model) {}

    /**
     * Collects the days for {@link #rank}, newest first. Once it has seen 60 days it drops
     * all but the most traded 1,000 shares, which keeps a year of prices small in memory.
     */
    static final class History {
        private static final int FULL_DAYS = 60, KEPT = 1000;
        private final List<Day> days = new ArrayList<>();
        private Set<String> kept;

        void addOlder(Day day) {
            if (days.size() == FULL_DAYS) keepMostTraded();
            days.add(kept == null ? day : trim(day));
        }

        int size() { return days.size(); }

        List<Day> oldestFirst() { return days.reversed(); }

        private void keepMostTraded() {
            Map<String, Double> traded = new HashMap<>();
            for (Day d : days) for (Bar b : d.bySymbol().values()) if (b.company()) traded.merge(b.isin(), b.value(), Double::sum);
            kept = new HashSet<>();
            days.get(0).bySymbol().values().stream().filter(Bar::company)
                .sorted(Comparator.comparingDouble((Bar b) -> -traded.getOrDefault(b.isin(), 0.0))).limit(KEPT)
                .forEach(b -> { kept.add(b.symbol()); kept.add(b.isin()); });
            days.replaceAll(this::trim);
        }

        /** An older name or ISIN of a kept share is remembered too, so it can be followed further back. */
        private Day trim(Day day) {
            List<Bar> bars = day.bySymbol().values().stream().filter(b -> kept.contains(b.symbol()) || kept.contains(b.isin())).toList();
            for (Bar b : bars) { kept.add(b.symbol()); kept.add(b.isin()); }
            return Day.of(day.date(), bars);
        }
    }

    private record Tree(int[] feature, int[] above, double[] value) {}
    private static final List<Tree> MODEL = load();

    /** @param days consecutive trading days, oldest first; the ranking is as of the last one's close */
    static Ranking rank(List<Day> days) {
        if (days.size() < MIN_DAYS_LISTED) throw new IllegalArgumentException("only " + days.size() + " days of prices");
        record Row(Bar bar, double median, double[] features) {}
        List<Row> rows = new ArrayList<>();
        for (Bar b : days.get(days.size() - 1).bySymbol().values()) {
            if (!b.company() || !(b.close() > MIN_PRICE)) continue;
            Series s = new Series(days, b);
            if (s.seen < MIN_DAYS_LISTED || !s.tradedLast20) continue;
            double median = s.median(s.v, 60);
            if (median > 0) rows.add(new Row(b, median, s.features(median)));
        }
        rows.sort(Comparator.comparingDouble(Row::median).reversed());
        List<Row> top = rows.subList(0, Math.min(UNIVERSE, rows.size()));
        double[][] ranked = new double[top.size()][Series.FEATURES];
        for (int f = 0; f < Series.FEATURES; f++) {
            int col = f;
            double[] r = percentile(top.stream().mapToDouble(x -> x.features[col]).toArray());
            for (int i = 0; i < r.length; i++) ranked[i][f] = r[i];
        }
        double[] rise = top.stream().mapToDouble(x -> x.features[Series.MOM_12_1]).map(v -> Double.isNaN(v) ? -9 : v).toArray();
        double[] score = Arrays.stream(ranked).mapToDouble(StockRuleRanking::score).toArray();
        return new Ranking(top.stream().map(Row::bar).toList(), order(rise).map(i -> top.get(i).bar).toList(), order(score).map(i -> top.get(i).bar).toList());
    }

    private static java.util.stream.Stream<Integer> order(double[] v) {
        return IntStream.range(0, v.length).boxed().sorted(Comparator.comparingDouble((Integer i) -> -v[i]));
    }

    /** Each value's place among the others, -0.5 (lowest) to 0.5; ties share a place, missing stays missing. */
    static double[] percentile(double[] v) {
        double[] sorted = Arrays.stream(v).filter(x -> !Double.isNaN(x)).sorted().toArray();
        return Arrays.stream(v).map(x -> {
            if (Double.isNaN(x)) return NAN;
            int below = lower(sorted, x), upTo = below;
            while (upTo < sorted.length && sorted[upTo] == x) upTo++;
            return (below + 1 + upTo) / 2.0 / sorted.length - 0.5;
        }).toArray();
    }

    private static int lower(double[] sorted, double x) {
        int lo = 0, hi = sorted.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (sorted[mid] < x) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    private static double score(double[] ranks) {
        int[] bin = new int[ranks.length];
        for (int i = 0; i < bin.length; i++) bin[i] = Math.clamp((int) (((Double.isNaN(ranks[i]) ? 0 : ranks[i]) + 0.5) * BINS), 0, BINS - 1);
        double sum = 0;
        for (Tree t : MODEL) {
            int node = 0;
            for (int level = 1; level <= t.feature.length; level = level * 2 + 1) {
                int at = level / 2 + node;
                node = node * 2 + (bin[t.feature[at]] > t.above[at] ? 1 : 0);
            }
            sum += t.value[node];
        }
        return sum;
    }

    private static List<Tree> load() {
        try (InputStream in = StockRuleRanking.class.getResourceAsStream("/rules/stock-model.json")) {
            List<Tree> out = new ArrayList<>();
            for (JsonNode t : new ObjectMapper().readTree(in).get("trees"))
                out.add(new Tree(ints(t.get("f")), ints(t.get("a")), doubles(t.get("v"))));
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("The stock model could not be read", e);
        }
    }

    private static int[] ints(JsonNode n) { return IntStream.range(0, n.size()).map(i -> n.get(i).asInt()).toArray(); }
    private static double[] doubles(JsonNode n) { return IntStream.range(0, n.size()).mapToDouble(i -> n.get(i).asDouble()).toArray(); }

    /**
     * What to multiply older prices by when a stock opens at {@code open} after closing at
     * {@code lastClose}: 1 normally, 0.5 after a 1:1 bonus. A drop that could be a real crash
     * (less than 29%) is never called a split, so a loss is never hidden.
     */
    static double splitFactor(double open, double lastClose) {
        double g = open / lastClose;
        if (g > 0 && g < 0.71) {
            double best = SPLITS[0];
            for (double r : SPLITS) if (Math.abs(g / r - 1) < Math.abs(g / best - 1)) best = r;
            if (best < 0.7 && Math.abs(g / best - 1) < 0.07) return best;
        } else if (g > 1.9) {
            double m = Math.rint(g);
            if (Math.abs(g / m - 1) < 0.07) return m;
        }
        return 1;
    }

    /** One stock's split-adjusted days, followed back through renames. */
    private static final class Series {
        static final int FEATURES = 18, MOM_12_1 = 4;
        final int n;
        final double[] o, h, l, c, v, cf, r1;
        int seen;
        boolean tradedLast20 = true;

        Series(List<Day> days, Bar last) {
            n = days.size();
            o = nan(); h = nan(); l = nan(); c = nan(); v = new double[n]; cf = nan(); r1 = nan();
            String symbol = last.symbol(), isin = last.isin();
            for (int i = n - 1; i >= 0; i--) {
                Bar b = days.get(i).find(symbol, isin);
                if (b == null) {
                    if (i >= n - 20) tradedLast20 = false;
                    continue;
                }
                symbol = b.symbol();
                isin = b.isin();
                o[i] = b.open(); h[i] = b.high(); l[i] = b.low(); c[i] = b.close(); v[i] = b.value();
                seen++;
            }
            double prev = NAN;
            double[] factor = new double[n];
            for (int i = 0; i < n; i++) {
                factor[i] = Double.isNaN(o[i]) || Double.isNaN(prev) ? 1 : splitFactor(o[i], prev);
                if (!Double.isNaN(c[i])) prev = c[i];
            }
            double adj = 1;
            for (int i = n - 1; i >= 0; i--) {
                o[i] *= adj; h[i] *= adj; l[i] *= adj; c[i] *= adj;
                adj *= factor[i];
            }
            int gap = 0;
            for (int i = 0; i < n; i++) {
                gap = Double.isNaN(c[i]) ? gap + 1 : 0;
                cf[i] = gap == 0 ? c[i] : i > 0 && gap <= 5 ? cf[i - 1] : NAN;
                if (i > 0) r1[i] = cf[i] / cf[i - 1] - 1;
            }
        }

        private double[] nan() { double[] a = new double[n]; Arrays.fill(a, NAN); return a; }

        /** In the order the model was trained with. */
        double[] features(double median) {
            double[] up = nan(), down = nan(), high = nan(), overnight = nan(), intraday = nan(), illiquid = nan(), range = nan();
            for (int i = 0; i < n; i++) {
                double open = Double.isNaN(o[i]) ? cf[i] : o[i];
                up[i] = Double.isNaN(r1[i]) ? NAN : Math.max(r1[i], 0);
                down[i] = Double.isNaN(r1[i]) ? NAN : -Math.min(r1[i], 0);
                high[i] = Double.isNaN(h[i]) ? cf[i] : h[i];
                if (i > 0) overnight[i] = open / cf[i - 1] - 1;
                intraday[i] = cf[i] / open - 1;
                illiquid[i] = v[i] > 0 ? Math.abs(r1[i]) / v[i] : NAN;
                range[i] = (h[i] - l[i]) / c[i];
            }
            double now = cf[n - 1], gain = mean(up, 14), loss = mean(down, 14);
            return new double[]{past(5), past(21), past(63), past(126), cf[n - 22] / cf[n - 253] - 1, std(r1, 21), std(r1, 126),
                now / max(high, 250) - 1, now / mean(cf, 50) - 1, now / mean(cf, 200) - 1, gain / (gain + loss), mean(v, 5) / median, median,
                mean(illiquid, 60), max(r1, 21), mean(overnight, 60), mean(intraday, 60), mean(range, 21)};
        }

        private double past(int days) { return cf[n - 1] / cf[n - 1 - days] - 1; }

        /** The known values among the last {@code w}; empty when under 80% are known. */
        private double[] window(double[] a, int w) {
            double[] k = Arrays.stream(a, n - w, n).filter(x -> !Double.isNaN(x)).toArray();
            return k.length < (int) (w * 0.8) ? new double[0] : k;
        }

        private double mean(double[] a, int w) { return Arrays.stream(window(a, w)).average().orElse(NAN); }
        private double max(double[] a, int w) { return Arrays.stream(window(a, w)).max().orElse(NAN); }

        private double std(double[] a, int w) {
            double[] k = window(a, w);
            double m = Arrays.stream(k).average().orElse(NAN);
            return Math.sqrt(Arrays.stream(k).map(x -> (x - m) * (x - m)).sum() / (k.length - 1));
        }

        double median(double[] a, int w) {
            double[] k = window(a, w);
            Arrays.sort(k);
            int m = k.length / 2;
            return k.length == 0 ? NAN : k.length % 2 == 1 ? k[m] : (k[m - 1] + k[m]) / 2;
        }
    }
}
