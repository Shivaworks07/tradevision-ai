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
    }

    /** The call worked out for one coin on its latest closed candle (identified by its open time, as Binance does). */
    public void recordCall(String credentialId, String symbol, String timeframe, String direction,
                           double confidence, long candleOpenMillis) {
        activity(credentialId).coins.put(symbol, new CoinCall(symbol, timeframe, direction,
            Double.isFinite(confidence) ? confidence : null, Instant.now(), Instant.ofEpochMilli(candleOpenMillis), null));
    }

    /** No call this time, and why (no price data, too thin to trade, data check failed). */
    public void recordProblem(String credentialId, String symbol, String timeframe, String note) {
        activity(credentialId).coins.put(symbol, new CoinCall(symbol, timeframe, null, null, Instant.now(), null, note));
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
