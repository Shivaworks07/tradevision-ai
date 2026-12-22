package com.tradevision.service;

import com.tradevision.service.broker.dto.Candle;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * The intraday stock bot's opening-range breakout and its two market checks, worked out from
 * finished 5- or 15-minute candles. Replayed over 51 past trading days of Nifty 100 15-minute
 * candles, these rules came out close to zero after Angel One's charges, where the signal engine's
 * calls lost clearly. Too few trades to call it an edge. Paper trading only.
 * <ul>
 *   <li>Opening range: the high and low of the candles from 9:15 to 9:30 AM.</li>
 *   <li>Breakout: the newest finished candle closes above that high on 1.5x or more of the
 *       volume of the 20 candles before it, the candle before it closed at or under the high, and
 *       the price is still above it. Stop at the range's low, target 2x the risk; a range wider
 *       than 2% of the price is too much risk and is skipped.</li>
 *   <li>Breadth: the share of stocks trading above today's opening price.</li>
 *   <li>VWAP: the day's average traded price, weighted by volume.</li>
 * </ul>
 */
final class IntradaySetups {

    private IntradaySetups() {}

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalTime RANGE_START = LocalTime.of(9, 15);
    static final LocalTime RANGE_END = LocalTime.of(9, 30);
    /** No new breakout buys from this time: late breakouts have too little day left to reach their target. */
    static final LocalTime BREAKOUT_LAST_BUY = LocalTime.of(11, 15);
    static final double MIN_VOLUME_RATIO = 1.5;
    static final int VOLUME_LOOKBACK = 20;
    static final double MAX_RISK = 0.02;
    /** A stop closer than this is too tight for 15-minute swings, so it is moved down to this distance. */
    static final double MIN_RISK = 0.004;
    static final double TARGET_R = 2;
    /** The breadth check passes when at least this share of the Nifty 100 trades above its opening price. */
    static final double MIN_BREADTH = 0.6;
    /** Fewer stocks than this with today's candles is too few to judge the market by. */
    static final int MIN_BREADTH_STOCKS = 20;

    record Breakout(double rangeHigh, double rangeLow, double stop, double target, double volumeRatio) {}

    /** Why a stock had no breakout to buy, for the bot's skip notes. */
    enum Miss { NO_RANGE, NO_BREAKOUT, LOW_VOLUME, RANGE_TOO_WIDE }

    /** A breakout to buy, or why there isn't one. */
    record Result(Breakout breakout, Miss miss) {
        static Result of(Miss m) { return new Result(null, m); }
    }

    static LocalDate day(Candle c) { return Instant.ofEpochMilli(c.time()).atZone(IST).toLocalDate(); }
    static LocalTime time(Candle c) { return Instant.ofEpochMilli(c.time()).atZone(IST).toLocalTime(); }

    /** Today's opening-range breakout in finished candles, bought at {@code price}. */
    static Result breakout(List<Candle> finished, double price, LocalDate today) {
        if (finished == null || finished.size() < VOLUME_LOOKBACK + 2) return Result.of(Miss.NO_RANGE);
        int first = -1;
        for (int i = 0; i < finished.size(); i++) {
            Candle c = finished.get(i);
            if (day(c).equals(today) && !time(c).isBefore(RANGE_START)) { first = i; break; }
        }
        if (first < 0 || !time(finished.get(first)).equals(RANGE_START)) return Result.of(Miss.NO_RANGE);
        double high = 0, low = Double.MAX_VALUE;
        int afterRange = -1;
        for (int i = first; i < finished.size(); i++) {
            Candle c = finished.get(i);
            if (!time(c).isBefore(RANGE_END)) { afterRange = i; break; }
            high = Math.max(high, c.high());
            low = Math.min(low, c.low());
        }
        int last = finished.size() - 1;
        if (afterRange < 0 || last < afterRange) return Result.of(Miss.NO_RANGE);   // the range is still forming
        Candle now = finished.get(last), before = finished.get(last - 1);
        if (!(now.close() > high) || before.close() > high || !(price > high)) return Result.of(Miss.NO_BREAKOUT);
        double avg = 0;
        for (int i = last - VOLUME_LOOKBACK; i < last; i++) avg += finished.get(i).volume();
        avg /= VOLUME_LOOKBACK;
        double ratio = avg > 0 ? now.volume() / avg : 0;
        if (ratio < MIN_VOLUME_RATIO) return Result.of(Miss.LOW_VOLUME);
        double risk = price - low;
        if (!(risk > 0) || risk / price > MAX_RISK) return Result.of(Miss.RANGE_TOO_WIDE);
        risk = Math.max(risk, price * MIN_RISK);
        return new Result(new Breakout(high, low, price - risk, price + TARGET_R * risk, ratio), null);
    }

    /** Today's volume-weighted average price over finished candles; empty before today's first one. */
    static OptionalDouble vwap(List<Candle> finished, LocalDate today) {
        double pv = 0, vol = 0;
        for (Candle c : finished) {
            if (!day(c).equals(today) || c.volume() <= 0) continue;
            pv += (c.high() + c.low() + c.close()) / 3 * c.volume();
            vol += c.volume();
        }
        return vol > 0 ? OptionalDouble.of(pv / vol) : OptionalDouble.empty();
    }

    /** The share of these stocks whose newest finished candle closed above today's opening price. */
    static OptionalDouble breadth(Collection<List<Candle>> stocks, LocalDate today) {
        int counted = 0, up = 0;
        for (List<Candle> cs : stocks) {
            Optional<Candle> open = cs.stream().filter(c -> day(c).equals(today)).findFirst();
            if (open.isEmpty() || !day(cs.get(cs.size() - 1)).equals(today)) continue;
            counted++;
            if (cs.get(cs.size() - 1).close() > open.get().open()) up++;
        }
        return counted < MIN_BREADTH_STOCKS ? OptionalDouble.empty() : OptionalDouble.of((double) up / counted);
    }
}
