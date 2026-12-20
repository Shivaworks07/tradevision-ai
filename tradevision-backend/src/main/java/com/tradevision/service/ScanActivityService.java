package com.tradevision.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the crypto scanner last did for each connection, for the screen: when it last ran, which
 * coins it watches, and the latest call it worked out for each coin, including the ones it
 * didn't act on (a sell call, or a buy under the minimum confidence). The decision list only
 * shows calls that reached the bot's checks, so without this an empty list can't tell "nothing
 * strong enough" from "not running".
 *
 * Kept in memory: it's a live view, it is rebuilt within one scan after a restart, and nothing
 * the bot decides reads it.
 */
@Service
public class ScanActivityService {

    /** The latest call worked out for one coin, or why there was none. */
    public record CoinCall(String symbol, String timeframe, String direction, Double confidence,
                           Instant checkedAt, Instant candleAt, String note) {}

    /** One connection's scanner activity. {@code lastRunAt} is null when it hasn't run since the server started. */
    public record Status(Instant lastRunAt, String timeframe, Double minConfidence, List<String> watching,
                         List<CoinCall> coins) {}

    private static final class Activity {
        volatile Instant lastRunAt;
        volatile String timeframe;
        volatile Double minConfidence;
        volatile List<String> watching = List.of();
        final Map<String, CoinCall> coins = new ConcurrentHashMap<>();
        /** Each coin's latest real call, kept so a passing problem doesn't hide it for the rest of the candle. */
        final Map<String, CoinCall> lastCalls = new ConcurrentHashMap<>();
    }

    private final Map<String, Activity> byCredential = new ConcurrentHashMap<>();

    private Activity activity(String credentialId) {
        return byCredential.computeIfAbsent(credentialId, k -> new Activity());
    }

    /** One pass of a plan over its coins. */
    public void recordRun(String credentialId, String timeframe, double minConfidence, Set<String> symbols) {
        Activity a = activity(credentialId);
        a.lastRunAt = Instant.now();
        a.timeframe = timeframe;
        a.minConfidence = minConfidence;
        a.watching = List.copyOf(new TreeSet<>(symbols));
        // Coins taken off the list stop showing their old call.
        a.coins.keySet().retainAll(symbols);
        a.lastCalls.keySet().retainAll(symbols);
    }

    /** The call worked out for one coin on its latest closed candle (identified by its open time, as Binance does). */
    public void recordCall(String credentialId, String symbol, String timeframe, String direction,
                           double confidence, long candleOpenMillis) {
        CoinCall call = new CoinCall(symbol, timeframe, direction,
            Double.isFinite(confidence) ? confidence : null, Instant.now(), Instant.ofEpochMilli(candleOpenMillis), null);
        Activity a = activity(credentialId);
        a.coins.put(symbol, call);
        a.lastCalls.put(symbol, call);
    }

    /**
     * The coin's latest closed candle was already worked out, so there is no new call: show the
     * call made for it, or, when that was made before the server restarted, say so instead of
     * leaving the coin out.
     */
    public void recordAlreadyChecked(String credentialId, String symbol, String timeframe, long candleOpenMillis) {
        Activity a = activity(credentialId);
        Instant candleAt = Instant.ofEpochMilli(candleOpenMillis);
        CoinCall last = a.lastCalls.get(symbol);
        if (last != null && candleAt.equals(last.candleAt()) && timeframe.equals(last.timeframe())) {
            a.coins.put(symbol, last);
            return;
        }
        CoinCall shown = a.coins.get(symbol);
        if (shown != null && candleAt.equals(shown.candleAt())) return;
        a.coins.put(symbol, new CoinCall(symbol, timeframe, null, null, Instant.now(), candleAt,
            "Already checked this candle before the server restarted. The next call comes when the next candle closes."));
    }

    /** No call this time, and why (no price data, too thin to trade, data check failed). */
    public void recordProblem(String credentialId, String symbol, String timeframe, String note) {
        activity(credentialId).coins.put(symbol, new CoinCall(symbol, timeframe, null, null, Instant.now(), null, note));
    }

    /** A failed data check in plain words, for the screen. The detailed reasons stay in the server log. */
    public static String plainQualityNote(List<String> issues) {
        Set<String> plain = new java.util.LinkedHashSet<>();
        for (String issue : issues == null ? List.<String>of() : issues) plain.add(plainQualityIssue(issue));
        if (plain.isEmpty()) plain.add("the price data didn't pass a check");
        return "Skipped this time: " + String.join("; ", plain) + ". It checks again every minute.";
    }

    static String plainQualityIssue(String issue) {
        if (issue == null) return "the price data didn't pass a check";
        if (issue.startsWith("Insufficient candle history")) return "not enough price history";
        if (issue.startsWith("Duplicate candle") || issue.startsWith("Out-of-order")) return "the exchange sent muddled price history";
        if (issue.contains("gap(s) detected")) return "there are gaps in the price history";
        if (issue.startsWith("Most recent candle is")) return "the latest prices are out of date";
        if (issue.startsWith("Abnormal single-candle price jump")) return "the price jumped abnormally in one candle";
        if (issue.startsWith("Volume anomaly")) return "trading spiked abnormally on the latest candle";
        if (issue.startsWith("Spread too wide")) return "the gap between the buy and sell price is too wide";
        if (issue.startsWith("Could not verify spread")) return "couldn't check the gap between the buy and sell price";
        if (issue.startsWith("Exchange clock drift")) return "the exchange's clock is out of step";
        if (issue.startsWith("Could not verify exchange clock")) return "couldn't check the exchange's clock";
        if (issue.startsWith("Order book has no bids") || issue.startsWith("Order book depth reports zero")) return "nobody is buying or nobody is selling right now";
        if (issue.startsWith("Order book depth imbalance")) return "buyers and sellers are very lopsided right now (thin trading)";
        if (issue.startsWith("Could not verify order book")) return "couldn't check the order book";
        return issue;
    }

    public Status status(String credentialId) {
        Activity a = byCredential.get(credentialId);
        if (a == null) return new Status(null, null, null, List.of(), List.of());
        List<CoinCall> coins = new ArrayList<>(a.coins.values());
        // Strongest buy first: that's the one closest to trading.
        coins.sort(Comparator.comparingInt((CoinCall c) -> "LONG".equalsIgnoreCase(c.direction()) ? 0 : c.direction() != null ? 1 : 2)
            .thenComparing(c -> c.confidence() == null ? 0 : -c.confidence())
            .thenComparing(CoinCall::symbol));
        return new Status(a.lastRunAt, a.timeframe, a.minConfidence, a.watching, coins);
    }
}
