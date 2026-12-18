package com.tradevision.service;

import com.tradevision.service.broker.dto.Candle;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Replays the strategy logic's own decision-making against a given candle sequence, sliding a
 * fixed-size window across it and recording what signal (if any) would have fired at each step.
 * This works because {@code ServerSignalEngine.analyze(List<Candle>)} is a pure, stateless
 * function -- no database reads, no side effects -- so it can be replayed against any candle
 * sequence directly without a separate data-storage subsystem.
 *
 * <p>Scope: this replays the strategy's decisions only, not real order-book depth, slippage, or
 * fill behavior -- {@code PaperBrokerAdapter}'s simulator (see its own class javadoc) is the
 * closer analogue for that, and even that is an approximation rather than a recorded real market.
 * This also does not fetch or store historical candle data itself; the caller supplies the candle
 * sequence, from wherever they already have it (a {@code BrokerAdapter}'s recent-candle fetch, or
 * a caller-provided historical set).
 */
@Service
@RequiredArgsConstructor
public class HistoricalReplayService {

    private final ServerSignalEngine serverSignalEngine;

    public record ReplayResult(long candleTime, ServerSignalEngine.Signal signal) {}

    /**
     * Slides a window of `windowSize` candles across `allCandles`, calling analyze() once per
     * step (as if that step's own window were the most recent data available at that moment),
     * and records every step that produced a real, non-null signal. windowSize should match
     * whatever the live scanner itself typically uses (see AutonomousScannerService's own
     * closedCandles sizing) for the replay to be a meaningful approximation of what the live
     * system would actually have seen.
     */
    public List<ReplayResult> replay(List<Candle> allCandles, int windowSize) {
        if (allCandles == null || allCandles.size() < windowSize) {
            return List.of();
        }
        var results = new ArrayList<ReplayResult>();
        for (int end = windowSize; end <= allCandles.size(); end++) {
            List<Candle> window = allCandles.subList(end - windowSize, end);
            ServerSignalEngine.Signal signal;
            try {
                signal = serverSignalEngine.analyze(window);
            } catch (Exception e) {
                // A genuinely malformed or too-short window at this specific step shouldn't
                // abort the entire replay -- skip this one step and keep going, same "one bad
                // step doesn't poison the whole run" principle a real backtest needs.
                continue;
            }
            // analyze() never returns null; "WAIT" is its convention for "no genuine signal at
            // this step" (see its NEUTRAL/WAIT branches), so filtering on that rather than a
            // null check is what actually excludes no-signal steps.
            if (signal != null && !"WAIT".equals(signal.direction())) {
                results.add(new ReplayResult(window.get(window.size() - 1).time(), signal));
            }
        }
        return results;
    }

    /** Closed candles the autonomous scanner analyzes to discover a signal. */
    public static final int SCAN_WINDOW = AutonomousScannerService.CANDLE_LIMIT - 1;
    /** Closed candles live execution analyzes again; its stop and target are the ones ordered. */
    static final int EXECUTION_WINDOW = NoTradeFilterService.EXECUTION_CANDLE_LIMIT - 1;

    /**
     * A signal live trading would have acted on, at the close of the candle opening at {@code time}.
     * Live requires both the scanner's and the execution window's confidence to reach the
     * threshold; both are returned, so one run at a low threshold can be filtered afterwards for
     * any higher one (the settings comparison in the backtest page does exactly that).
     */
    public record TradableSignal(long time, String signal, double confidence, double stopLoss,
                                 double target1, double target2, double target3, double scanConfidence) {}

    /**
     * The crypto backtest's signal source: the same two-step decision as live autonomous trading.
     * The scanner's window must say LONG (spot only) with enough confidence, then the shorter
     * execution window must agree, and that second result supplies the levels. Only candles up to
     * and including each step are passed to the engine. Default weights are used, because today's
     * learned weights were trained on outcomes that came after these candles.
     */
    public List<TradableSignal> tradableSignals(List<Candle> candles, double minConfidence) {
        var results = new ArrayList<TradableSignal>();
        for (int end = SCAN_WINDOW; end <= candles.size(); end++) {
            var scan = serverSignalEngine.analyze(candles.subList(end - SCAN_WINDOW, end));
            if (!accepted(scan, minConfidence)) continue;
            var exec = serverSignalEngine.analyze(candles.subList(end - EXECUTION_WINDOW, end));
            if (!accepted(exec, minConfidence)) continue;
            results.add(new TradableSignal(candles.get(end - 1).time(), exec.signalLabel(), exec.confidence(),
                exec.stopLoss(), exec.target1(), exec.target2(), exec.target3(), scan.confidence()));
        }
        return results;
    }

    private static boolean accepted(ServerSignalEngine.Signal s, double minConfidence) {
        return "LONG".equals(s.direction()) && Double.isFinite(s.confidence()) && s.confidence() >= minConfidence
            && Double.isFinite(s.stopLoss()) && s.stopLoss() > 0
            && Double.isFinite(s.target1()) && s.target1() > 0;
    }
}
