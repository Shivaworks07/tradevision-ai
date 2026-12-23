package com.tradevision.service;

import com.tradevision.model.LearningTrial.Version;
import com.tradevision.model.StockCallDay;
import com.tradevision.model.StockCallDay.Call;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * What the learning model learns from and how it is judged: the results of past calls, first the
 * ones shipped with the app (rules/stock-calls.bin.gz, replayed from NSE prices since 2013), then
 * every call the app makes from there on.
 */
final class CallLearner {

    private CallLearner() {}

    /** The model likes the best tenth of calls; two versions are compared on their best fifth, to have enough calls. */
    private static final double LIKED = 0.1, COMPARED = 0.2;

    record Example(byte[] facts, double pct) {}

    /** @param recent the newest days complete, to carry on from; {@code past} is every fourth day before those */
    record Shipped(double[][] edges, List<Example> past, List<StockCallDay> recent) {
        LocalDate through() { return LocalDate.parse(recent.get(recent.size() - 1).getDay()); }
    }

    static Version train(List<Example> past, List<StockCallDay> days, String on) {
        List<Example> all = new ArrayList<>(past);
        days.stream().flatMap(CallLearner::examples).forEach(all::add);
        double[] sorted = all.stream().mapToDouble(Example::pct).sorted().toArray();
        double low = sorted[sorted.length / 100], high = sorted[sorted.length - 1 - sorted.length / 100];
        // One freak result must not teach a rule: the top and bottom hundredth are levelled.
        double[] y = all.stream().mapToDouble(e -> Math.clamp(e.pct, low, high)).toArray();
        BoostedTrees.Model m = BoostedTrees.train(all.stream().map(Example::facts).toArray(byte[][]::new), y, LocalDate.parse(on).toEpochDay());
        return new Version(on, all.size(), m.base(), m.columns(), m.above(), m.leaves());
    }

    private static Stream<Example> examples(StockCallDay day) {
        return day.getCalls().stream().filter(c -> c.getResultPct() != null).map(c -> new Example(c.getFacts(), c.getResultPct()));
    }

    static BoostedTrees.Model model(Version v) { return new BoostedTrees.Model(v.getBase(), v.getColumns(), v.getAbove(), v.getLeaves()); }

    /** The score that only the best tenth of these calls reach. */
    static double bar(BoostedTrees.Model m, List<StockCallDay> days) {
        double[] s = days.stream().flatMap(d -> d.getCalls().stream()).mapToDouble(c -> m.score(c.getFacts())).sorted().toArray();
        return s.length == 0 ? Double.POSITIVE_INFINITY : s[(int) (s.length * (1 - LIKED))];
    }

    /** The calls that reach the bar, best first. */
    static List<Call> liked(BoostedTrees.Model m, double bar, List<Call> calls) {
        record Scored(Call call, double score) {}
        return calls.stream().map(c -> new Scored(c, m.score(c.getFacts()))).filter(s -> s.score >= bar)
            .sorted(Comparator.comparingDouble(Scored::score).reversed()).map(Scored::call).toList();
    }

    /** The average result of the fifth of these finished calls the version likes best. */
    static double quality(BoostedTrees.Model m, List<Call> finished) {
        return finished.stream().sorted(Comparator.comparingDouble((Call c) -> -m.score(c.getFacts())))
            .limit(Math.max(1, (long) (finished.size() * COMPARED))).mapToDouble(Call::getResultPct).average().orElse(0);
    }

    static Shipped shipped() {
        try (InputStream in = CallLearner.class.getResourceAsStream("/rules/stock-calls.bin.gz")) {
            return read(in);
        } catch (IOException e) {
            throw new IllegalStateException("The past calls could not be read", e);
        }
    }

    static Shipped read(InputStream from) throws IOException {
        DataInputStream in = new DataInputStream(new GZIPInputStream(from, 1 << 16));
        double[][] edges = new double[StockCallFinder.FACTS][];
        for (int f = 0; f < edges.length; f++) {
            edges[f] = new double[in.readInt()];
            for (int i = 0; i < edges[f].length; i++) edges[f][i] = in.readDouble();
        }
        List<Example> past = new ArrayList<>();
        for (int n = in.readInt(); n > 0; n--) past.add(new Example(in.readNBytes(StockCallFinder.FACTS), in.readFloat()));
        List<StockCallDay> recent = new ArrayList<>();
        for (int d = in.readInt(); d > 0; d--) {
            StockCallDay day = new StockCallDay(in.readUTF(), new ArrayList<>());
            for (int n = in.readInt(); n > 0; n--) {
                Call c = new Call(in.readUTF(), in.readUTF(), in.readDouble(), in.readDouble(), in.readDouble(), in.readNBytes(StockCallFinder.FACTS), null, false);
                double r = in.readDouble();
                if (Double.isInfinite(r)) c.setUnusable(true); else if (!Double.isNaN(r)) c.setResultPct(r);
                day.getCalls().add(c);
            }
            recent.add(day);
        }
        return new Shipped(edges, past, recent);
    }

    /** Writes the shipped file; used when it is made again from a longer history. */
    static void write(Shipped s, OutputStream to) throws IOException {
        GZIPOutputStream gzip = new GZIPOutputStream(to);
        DataOutputStream out = new DataOutputStream(gzip);
        for (double[] e : s.edges) {
            out.writeInt(e.length);
            for (double v : e) out.writeDouble(v);
        }
        out.writeInt(s.past.size());
        for (Example e : s.past) { out.write(e.facts); out.writeFloat((float) e.pct); }
        out.writeInt(s.recent.size());
        for (StockCallDay d : s.recent) {
            out.writeUTF(d.getDay());
            out.writeInt(d.getCalls().size());
            for (Call c : d.getCalls()) {
                out.writeUTF(c.getSymbol());
                out.writeUTF(c.getIsin());
                out.writeDouble(c.getConfidence());
                out.writeDouble(c.getRisk());
                out.writeDouble(c.getPrice());
                out.write(c.getFacts());
                out.writeDouble(c.isUnusable() ? Double.POSITIVE_INFINITY : c.getResultPct() == null ? Double.NaN : c.getResultPct());
            }
        }
        out.flush();
        gzip.finish();
    }
}
