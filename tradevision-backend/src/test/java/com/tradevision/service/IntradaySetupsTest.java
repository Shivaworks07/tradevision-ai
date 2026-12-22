package com.tradevision.service;

import com.tradevision.service.broker.dto.Candle;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class IntradaySetupsTest {

    static final LocalDate FRI = LocalDate.of(2026, 12, 18), MON = LocalDate.of(2026, 12, 21);

    static long at(LocalDate d, int h, int m) {
        return d.atTime(LocalTime.of(h, m)).atZone(IntradaySetups.IST).toInstant().toEpochMilli();
    }

    /** Three quiet days (Wednesday to Friday) of 15-minute candles at 100, then Monday's candles as given (from 9:15). */
    static List<Candle> withFriday(Candle... monday) {
        List<Candle> cs = new ArrayList<>();
        for (LocalDate d : List.of(FRI.minusDays(2), FRI.minusDays(1), FRI)) {
            for (int i = 0; i < 25; i++) cs.add(new Candle(at(d, 9, 15) + i * 15 * 60_000L, 100, 100.1, 99.9, 100, 1000));
        }
        cs.addAll(List.of(monday));
        return cs;
    }

    static Candle mon(int h, int m, double o, double hi, double lo, double c, double v) {
        return new Candle(at(MON, h, m), o, hi, lo, c, v);
    }

    @Test
    void buysTheFirstCloseAboveTheOpeningRangeOnStrongVolume() {
        List<Candle> cs = withFriday(
            mon(9, 15, 100.5, 101, 100.2, 100.6, 1000),
            mon(9, 30, 100.6, 100.9, 100.4, 100.5, 1000),
            mon(9, 45, 100.5, 102.1, 100.5, 102, 3000));
        IntradaySetups.Result r = IntradaySetups.breakout(cs, 102, MON);
        assertThat(r.miss()).isNull();
        assertThat(r.breakout().rangeHigh()).isEqualTo(101);
        assertThat(r.breakout().stop()).isEqualTo(100.2);
        assertThat(r.breakout().target()).isCloseTo(102 + 2 * 1.8, within(1e-9));
        assertThat(r.breakout().volumeRatio()).isGreaterThan(2.5);
    }

    @Test
    void noBuyWhileTheRangeFormsOrAfterTheBreakoutCandle() {
        assertThat(IntradaySetups.breakout(withFriday(mon(9, 15, 100.5, 101, 100.2, 100.6, 1000)), 101.5, MON).miss())
            .isEqualTo(IntradaySetups.Miss.NO_RANGE);
        // The candle before already closed above the high: this is not the breakout candle.
        List<Candle> late = withFriday(
            mon(9, 15, 100.5, 101, 100.2, 100.6, 1000),
            mon(9, 30, 100.6, 101.5, 100.5, 101.4, 3000),
            mon(9, 45, 101.4, 102.1, 101.3, 102, 3000));
        assertThat(IntradaySetups.breakout(late, 102, MON).miss()).isEqualTo(IntradaySetups.Miss.NO_BREAKOUT);
        // Without Monday's 9:15 candle there is no opening range.
        assertThat(IntradaySetups.breakout(withFriday(mon(9, 30, 100, 101, 99, 100, 1000), mon(9, 45, 100, 102, 100, 102, 3000)), 102, MON).miss())
            .isEqualTo(IntradaySetups.Miss.NO_RANGE);
    }

    @Test
    void skipsWeakVolumeAndWideRangesAndWidensATightStop() {
        assertThat(IntradaySetups.breakout(withFriday(
            mon(9, 15, 100.5, 101, 100.2, 100.6, 1000),
            mon(9, 45, 100.5, 102.1, 100.5, 102, 1200)), 102, MON).miss()).isEqualTo(IntradaySetups.Miss.LOW_VOLUME);
        assertThat(IntradaySetups.breakout(withFriday(
            mon(9, 15, 100.5, 101, 97, 100.6, 1000),
            mon(9, 30, 100.5, 102.1, 100.5, 102, 3000)), 102, MON).miss()).isEqualTo(IntradaySetups.Miss.RANGE_TOO_WIDE);
        IntradaySetups.Result tight = IntradaySetups.breakout(withFriday(
            mon(9, 15, 100.9, 101, 100.9, 100.95, 1000),
            mon(9, 30, 100.95, 101.2, 100.95, 101.1, 3000)), 101.1, MON);
        assertThat(tight.breakout().stop()).isCloseTo(101.1 * (1 - IntradaySetups.MIN_RISK), within(1e-9));
    }

    @Test
    void vwapIsTodaysVolumeWeightedPrice() {
        List<Candle> cs = withFriday(mon(9, 15, 100, 103, 100, 102, 1000), mon(9, 30, 102, 102, 99, 99, 3000));
        // (101.67 * 1000 + 100 * 3000) / 4000
        assertThat(IntradaySetups.vwap(cs, MON).getAsDouble()).isCloseTo((101.666666667 * 1000 + 100 * 3000) / 4000, within(1e-6));
        assertThat(IntradaySetups.vwap(cs, LocalDate.of(2026, 12, 22))).isEmpty();
    }

    @Test
    void breadthCountsStocksAboveTheirOpenAndNeedsEnoughOfThem() {
        List<List<Candle>> stocks = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            double close = i < 21 ? 101 : 99;
            stocks.add(withFriday(mon(9, 15, 100, 101, 99, 100, 1000), mon(9, 30, 100, 101, 99, close, 1000)));
        }
        assertThat(IntradaySetups.breadth(stocks, MON).getAsDouble()).isCloseTo(0.7, within(1e-9));
        assertThat(IntradaySetups.breadth(stocks.subList(0, 19), MON)).isEmpty();
        // A stock with no candle today yet is not counted.
        assertThat(IntradaySetups.breadth(List.of(withFriday()), MON)).isEmpty();
    }
}
