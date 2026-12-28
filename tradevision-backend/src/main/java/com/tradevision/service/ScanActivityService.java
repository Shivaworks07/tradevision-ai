package com.tradevision.service;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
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

    /** One plan's (timeframe's) latest pass. */
    private record Run(Instant at, double minConfidence, Set<String> symbols) {}

    private static final class Activity {
        /** Each timeframe's latest pass: plans on different timeframes (intraday and swing) show side by side. */
        final Map<String, Run> runs = new ConcurrentHashMap<>();
        /** Keyed by coin and timeframe ({@link #key}), so one plan's call never hides another's. */
        final Map<String, CoinCall> coins = new ConcurrentHashMap<>();
        /** Each coin's latest real call, kept so a passing problem doesn't hide it for the rest of the candle. */
        final Map<String, CoinCall> lastCalls = new ConcurrentHashMap<>();
    }

    /** A timeframe not scanned for this long (its plan turned off or removed) drops off the screen. */
    static final java.time.Duration STALE_RUN = java.time.Duration.ofMinutes(10);

    private final Map<String, Activity> byCredential = new ConcurrentHashMap<>();

    private Activity activity(String credentialId) {
        return byCredential.computeIfAbsent(credentialId, k -> new Activity());
    }

    private static String key(String symbol, String timeframe) { return symbol + "|" + timeframe; }

    /** One pass of a plan over its coins. */
    public void recordRun(String credentialId, String timeframe, double minConfidence, Set<String> symbols) {
        Activity a = activity(credentialId);
        a.runs.put(timeframe, new Run(Instant.now(), minConfidence, Set.copyOf(symbols)));
        // Coins taken off this plan's list stop showing their old call.
        a.coins.values().removeIf(c -> timeframe.equals(c.timeframe()) && !symbols.contains(c.symbol()));
        a.lastCalls.values().removeIf(c -> timeframe.equals(c.timeframe()) && !symbols.contains(c.symbol()));
    }

    /** The call worked out for one coin on its latest closed candle (identified by its open time, as Binance does). */
    public void recordCall(String credentialId, String symbol, String timeframe, String direction,
                           double confidence, long candleOpenMillis) {
        CoinCall call = new CoinCall(symbol, timeframe, direction,
            Double.isFinite(confidence) ? confidence : null, Instant.now(), Instant.ofEpochMilli(candleOpenMillis), null);
        Activity a = activity(credentialId);
        a.coins.put(key(symbol, timeframe), call);
        a.lastCalls.put(key(symbol, timeframe), call);
    }

    /**
     * The coin's latest closed candle was already worked out, so there is no new call: show the
     * call made for it, or, when that was made before the server restarted, say so instead of
     * leaving the coin out.
     */
    public void recordAlreadyChecked(String credentialId, String symbol, String timeframe, long candleOpenMillis) {
        Activity a = activity(credentialId);
        Instant candleAt = Instant.ofEpochMilli(candleOpenMillis);
        String k = key(symbol, timeframe);
        CoinCall last = a.lastCalls.get(k);
        if (last != null && candleAt.equals(last.candleAt())) {
            a.coins.put(k, last);
            return;
        }
        CoinCall shown = a.coins.get(k);
        if (shown != null && candleAt.equals(shown.candleAt())) return;
        a.coins.put(k, new CoinCall(symbol, timeframe, null, null, Instant.now(), candleAt,
            "Already checked this candle before the server restarted. The next call comes when the next candle closes."));
    }

    /** No call this time, and why (no price data, too thin to trade, data check failed). */
    public void recordProblem(String credentialId, String symbol, String timeframe, String note) {
        activity(credentialId).coins.put(key(symbol, timeframe), new CoinCall(symbol, timeframe, null, null, Instant.now(), null, note));
    }

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM, h:mm a", Locale.ENGLISH).withZone(ZoneId.of("Asia/Kolkata"));
    private static final String PRICE_JUMP = "the price jumped abnormally in one candle";

    /**
     * A failed data check in plain words, for the screen. The detailed reasons stay in the server log.
     * Most problems pass by themselves, but a price jump ({@code jumpAt}, null for none) keeps the coin out
     * for {@code history}: until its candle has left the price history that each check reads.
     */
    public static String plainQualityNote(List<String> issues, Instant jumpAt, Duration history) {
        Set<String> plain = new java.util.LinkedHashSet<>();
        for (String issue : issues == null ? List.<String>of() : issues) plain.add(plainQualityIssue(issue));
        if (jumpAt != null && plain.remove(PRICE_JUMP)) {
            return "Skipped until about " + WHEN.format(jumpAt.plus(history)) + ": the price jumped abnormally in one candle on "
                + WHEN.format(jumpAt) + ". The bot's calls could be wrong while that candle is in the price history it reads."
                + (plain.isEmpty() ? "" : " Also: " + String.join("; ", plain) + ".");
        }
        if (plain.isEmpty()) plain.add("the price data didn't pass a check");
        return "Skipped this time: " + String.join("; ", plain) + ". It checks again every minute.";
    }

    static String plainQualityIssue(String issue) {
        if (issue == null) return "the price data didn't pass a check";
        if (issue.startsWith("Insufficient candle history")) return "not enough price history";
        if (issue.startsWith("Duplicate candle") || issue.startsWith("Out-of-order")) return "the exchange sent muddled price history";
        if (issue.contains("gap(s) detected")) return "there are gaps in the price history";
        if (issue.startsWith("Most recent candle is")) return "the latest prices are out of date";
        if (issue.startsWith("Abnormal single-candle price jump")) return PRICE_JUMP;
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

    /**
     * Every plan's latest pass together: timeframe lists them all ("15m, 1h and 4h"), watching
     * is every coin any of them watches, and minConfidence the lowest any of them buys at.
     */
    public Status status(String credentialId) {
        Activity a = byCredential.get(credentialId);
        if (a == null) return new Status(null, null, null, List.of(), List.of());
        Instant cutoff = Instant.now().minus(STALE_RUN);
        Instant newest = a.runs.values().stream().map(Run::at).max(Comparator.naturalOrder()).orElse(null);
        Map<String, Run> live = new java.util.TreeMap<>(Comparator.comparingLong(ScanActivityService::minutes).thenComparing(t -> t));
        // A plan's latest pass is shown while it keeps scanning; the newest pass always is (so a
        // scanner that stopped still shows when it last ran).
        a.runs.forEach((tf, r) -> { if (r.at().isAfter(cutoff) || r.at().equals(newest)) live.put(tf, r); });
        if (live.isEmpty()) return new Status(null, null, null, List.of(), List.of());
        Set<String> watching = new TreeSet<>();
        live.values().forEach(r -> watching.addAll(r.symbols()));
        double minConfidence = live.values().stream().mapToDouble(Run::minConfidence).min().orElse(0);
        List<String> tfs = new ArrayList<>(live.keySet());
        String timeframe = tfs.size() == 1 ? tfs.get(0)
            : String.join(", ", tfs.subList(0, tfs.size() - 1)) + " and " + tfs.get(tfs.size() - 1);

        List<CoinCall> coins = new ArrayList<>(a.coins.values().stream().filter(c -> live.containsKey(c.timeframe())).toList());
        // Strongest buy first: that's the one closest to trading.
        coins.sort(Comparator.comparingInt((CoinCall c) -> "LONG".equalsIgnoreCase(c.direction()) ? 0 : c.direction() != null ? 1 : 2)
            .thenComparing(c -> c.confidence() == null ? 0 : -c.confidence())
            .thenComparing(CoinCall::symbol)
            .thenComparingLong(c -> minutes(c.timeframe())));
        return new Status(newest, timeframe, minConfidence, List.copyOf(watching), coins);
    }

    /** A Binance interval ("15m", "4h", "1d", "1w") in minutes, for ordering; unknown ones sort last. */
    static long minutes(String tf) {
        if (tf == null || tf.length() < 2) return Long.MAX_VALUE;
        try {
            long n = Long.parseLong(tf.substring(0, tf.length() - 1));
            return switch (tf.charAt(tf.length() - 1)) {
                case 'm' -> n; case 'h' -> n * 60; case 'd' -> n * 1440; case 'w' -> n * 10080; case 'M' -> n * 43200;
                default -> Long.MAX_VALUE;
            };
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }
}
