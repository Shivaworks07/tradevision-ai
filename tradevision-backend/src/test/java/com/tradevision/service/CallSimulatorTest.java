package com.tradevision.service;

import com.tradevision.model.CallCalibration;
import com.tradevision.repository.CallCalibrationRepository;
import com.tradevision.service.broker.BinanceBrokerAdapter;
import com.tradevision.service.broker.dto.Candle;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CallSimulatorTest {

    private static Candle bar(long t, double o, double h, double l, double c) { return new Candle(t, o, h, l, c, 1); }

    /** A buy at 100 with the stop at 98 (risk 2), Target 1 at 103 and Target 2 at 106, ATR 1%. */
    private static ServerSignalEngine.Signal buy(double confidence) {
        return new ServerSignalEngine.Signal("LONG", "BUY", confidence, 100, 98, 103, 106, 109, 0, 0, 0, 1.0);
    }

    @Test
    void sellingAllAtTargetOneTakesTheTargetOrTheStop() {
        List<Candle> c = List.of(bar(0, 100, 101, 99.5, 100.5), bar(1, 100.5, 103.2, 100, 103), bar(2, 103, 104, 102, 103));
        CallSimulator.Trade t = CallSimulator.play(c, 0, 3, 0, false, buy(72));
        assertThat(t.target1First()).isTrue();
        assertThat(t.rAllAtTarget()).isEqualTo(1.5);
        assertThat(t.bars()).isEqualTo(2);

        // A candle that touches both counts as the stop.
        CallSimulator.Trade both = CallSimulator.play(List.of(bar(0, 100, 104, 97, 100)), 0, 1, 0, false, buy(72));
        assertThat(both.stopFirst()).isTrue();
        assertThat(both.rAllAtTarget()).isEqualTo(-1);
        assertThat(both.rHalfAndTrail()).isEqualTo(-1);
    }

    @Test
    void halfAtOneRThenTrailsOneAtrBehindTheBestPrice() {
        // 1R (102) on the first candle; the best price reaches 105, then the trail at 104 is hit.
        List<Candle> c = List.of(bar(0, 100, 102.2, 99.5, 102), bar(1, 102, 105, 101.8, 104.8), bar(2, 104.8, 104.9, 103.5, 103.8));
        CallSimulator.Trade t = CallSimulator.play(c, 0, 3, 0, false, buy(72));
        // half +1R, half (104 - 100) / 2 = +2R
        assertThat(t.rHalfAndTrail()).isCloseTo(1.5, offset(1e-9));
        // A: Target 1 (103) on the second candle.
        assertThat(t.rAllAtTarget()).isEqualTo(1.5);

        // After 1R the stop on the rest sits at the entry (here the 3% ATR trail is below it): a fall
        // back gives half of +1R.
        var wideAtr = new ServerSignalEngine.Signal("LONG", "BUY", 72, 100, 98, 103, 106, 109, 0, 0, 0, 3.0);
        List<Candle> back = List.of(bar(0, 100, 102.1, 99.5, 101.5), bar(1, 101.5, 101.6, 99.0, 99.5));
        assertThat(CallSimulator.play(back, 0, 2, 0, false, wideAtr).rHalfAndTrail()).isCloseTo(0.5, offset(1e-9));
    }

    @Test
    void entersAtTheNextOpenKeepingTheDistancesAndSubtractsCosts() {
        // Opens at 110: stop 108, Target 1 113. A 0.4% round trip is 0.44 / 2 = 0.22R.
        List<Candle> c = List.of(bar(0, 110, 113.5, 109, 113));
        CallSimulator.Trade t = CallSimulator.play(c, 0, 1, 0.004, false, buy(72));
        assertThat(t.rAllAtTarget()).isCloseTo(1.5 - 0.22, offset(1e-9));
        // Timed out: closed at the last candle's close.
        CallSimulator.Trade out = CallSimulator.play(List.of(bar(0, 100, 101, 99, 101)), 0, 1, 0, false, buy(72));
        assertThat(out.rAllAtTarget()).isCloseTo(0.5, offset(1e-9));
        assertThat(out.target1First() || out.stopFirst()).isFalse();
    }

    @Test
    void replaysOneTradeAtATimeAndShowsTheEngineOnlyPastCandles() {
        List<Candle> c = new ArrayList<>();
        for (int i = 0; i < 40; i++) c.add(bar(i, 100, 103.5, 99.5, 100));   // every candle reaches Target 1
        List<Integer> seen = new ArrayList<>();
        List<CallSimulator.Trade> ts = CallSimulator.replay(c, 10, 5, 0, false, w -> {
            seen.add((int) w.get(w.size() - 1).time());
            return buy(65);
        });
        // The call on candles 0-9 enters at candle 10's open and wins on it; the next call is made at 11.
        assertThat(seen.subList(0, 3)).containsExactly(9, 10, 11);
        assertThat(ts).hasSize(26);
        assertThat(ts.get(0).time()).isEqualTo(9);
        assertThat(CallSimulator.Stats.of(ts).target1Pct()).isEqualTo(100.0);

        assertThat(CallSimulator.replay(c, 10, 5, 0, true,
            w -> new ServerSignalEngine.Signal("SHORT", "SELL", 70, 100, 102, 97, 94, 91, 0, 0, 0, 1))).isEmpty();
    }

    @Test
    void groupsHourlyCandlesIntoFullLongerOnes() {
        long h = 3_600_000L;
        List<Candle> hourly = new ArrayList<>();
        for (int i = 2; i < 13; i++) hourly.add(new Candle(i * h, i, i + 0.5, i - 0.5, i + 0.1, 10));
        List<Candle> four = CallSimulator.aggregate(hourly, h, 4 * h);
        // Hours 2-3 and 12 don't make a full 4-hour candle.
        assertThat(four).hasSize(2);
        assertThat(four.get(0)).isEqualTo(new Candle(4 * h, 4, 7.5, 3.5, 7.1, 40));
    }

    @Test
    void bucketsAndHorizons() {
        assertThat(List.of(55.0, 60.0, 79.9, 80.0).stream().map(CallSimulator::bucket))
            .containsExactly("<60", "60-70", "70-80", "80+");
        assertThat(CallSimulator.horizonBars("1h")).isEqualTo(24);
        assertThat(CallSimulator.horizonBars("1D")).isEqualTo(10);
    }

    @Test
    void comparesExitsOnlyWhenBothPeriodsAgree() {
        CallSimulator.Stats a = new CallSimulator.Stats(40, 20, 15, 50.0, 0.10, 0.20);
        CallSimulator.Stats b = new CallSimulator.Stats(40, 20, 15, 50.0, 0.10, 0.02);
        assertThat(CallCalibrationService.exitVerdict(a, a)).startsWith("Half at 1R and trailing did better in both periods (+0.10R");
        assertThat(CallCalibrationService.exitVerdict(a, b)).startsWith("Neither way");
        assertThat(CallCalibrationService.exitVerdict(new CallSimulator.Stats(5, 1, 1, 20.0, 0, 0), a)).startsWith("Too few");
    }

    @Test
    void aRunReadsCandlesPageByPageAndSavesGroupedResults() throws Exception {
        CallCalibrationRepository repo = mock(CallCalibrationRepository.class);
        BinanceBrokerAdapter binance = mock(BinanceBrokerAdapter.class);
        StockQuoteService quotes = mock(StockQuoteService.class);
        when(repo.findById(CallCalibration.LATEST)).thenReturn(Optional.empty());
        Instant now = Instant.parse("2026-12-19T00:00:00Z");
        long h = 3_600_000L, start = now.toEpochMilli() - CallCalibrationService.CRYPTO_HISTORY.toMillis();
        // A gentle zigzag, so the real engine makes some calls.
        when(binance.getCandlesFrom(anyString(), eq("15m"), anyLong(), anyInt())).thenAnswer(inv -> {
            long from = inv.getArgument(2);
            List<Candle> page = new ArrayList<>();
            for (int i = 0; i < 1000; i++) {
                long t = from + i * h / 4;
                if (t >= now.toEpochMilli()) break;
                double p = 100 + 10 * Math.sin((t - start) / (h * 40.0)) + ((t / h) % 7) * 0.3;
                page.add(new Candle(t, p, p * 1.01, p * 0.99, p * 1.002, 1000 + (t / h) % 13 * 100));
            }
            return page;
        });
        when(quotes.daily(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        CallCalibrationService svc = new CallCalibrationService(repo, binance, quotes, new ServerSignalEngine(),
            Clock.fixed(now, ZoneOffset.UTC));
        svc.binancePauseMs = 0;
        svc.yahooPauseMs = 0;

        svc.run();

        ArgumentCaptor<CallCalibration> saved = ArgumentCaptor.forClass(CallCalibration.class);
        verify(repo, atLeastOnce()).save(saved.capture());
        assertThat(saved.getAllValues().get(0).getStatus()).isEqualTo(CallCalibration.RUNNING);
        CallCalibration done = saved.getValue();
        assertThat(done.getStatus()).isEqualTo(CallCalibration.DONE);
        assertThat(done.getGroups()).isNotEmpty().allMatch(g -> g.market().equals("CRYPTO"));
        assertThat(done.getExits()).extracting(CallCalibration.ExitComparison::timeframe).containsExactly("15m", "30m", "1h", "4h", "1d");
        assertThat(done.getNotes()).anyMatch(n -> n.startsWith("Crypto: 5 coins"))
            .anyMatch(n -> n.startsWith("NSE stocks: Yahoo gave no past prices"));
        // The last 90 days are counted apart, inside the last year.
        assertThat(done.getGroups()).allMatch(g -> g.lately() != null && g.lately().trades() <= g.recent().trades());
        // 70,080 quarter hours read a page of 1,000 at a time: 71 pages a coin.
        verify(binance, org.mockito.Mockito.times(71 * 5)).getCandlesFrom(anyString(), eq("15m"), anyLong(), anyInt());
    }

    @Test
    void findsTheKindOfCallLosingLatelyFromTheSavedRecord() {
        CallCalibrationRepository repo = mock(CallCalibrationRepository.class);
        CallCalibration c = new CallCalibration();
        var bad = new CallSimulator.Stats(45, 10, 30, 22.2, -0.3, -0.2);
        var good = new CallSimulator.Stats(45, 30, 10, 66.7, 0.4, 0.5);
        c.setGroups(List.of(new CallCalibration.Group("CRYPTO", "1h", "LONG", "70-80", 0, good, good, good, bad),
            new CallCalibration.Group("CRYPTO", "1h", "LONG", "80+", 0, good, good, good, good)));
        when(repo.findById(CallCalibration.LATEST)).thenReturn(Optional.of(c));
        CallCalibrationService svc = new CallCalibrationService(repo, mock(BinanceBrokerAdapter.class),
            mock(StockQuoteService.class), new ServerSignalEngine(), Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC));
        assertThat(svc.losingLately("CRYPTO", "1H", "LONG", 75)).isPresent();
        assertThat(svc.losingLately("CRYPTO", "1h", "LONG", 85)).isEmpty();
        assertThat(svc.losingLately("STOCK", "1d", "LONG", 75)).isEmpty();
        // Read once, then from memory for 10 minutes.
        verify(repo, org.mockito.Mockito.times(1)).findById(CallCalibration.LATEST);
    }

    @Test
    void runsWhenThereIsNoResultOrItIsAWeekOld() {
        CallCalibrationRepository repo = mock(CallCalibrationRepository.class);
        Instant now = Instant.parse("2026-12-19T00:00:00Z");
        CallCalibrationService svc = org.mockito.Mockito.spy(new CallCalibrationService(repo, mock(BinanceBrokerAdapter.class),
            mock(StockQuoteService.class), new ServerSignalEngine(), Clock.fixed(now, ZoneOffset.UTC)));
        org.mockito.Mockito.doReturn(true).when(svc).start();

        CallCalibration fresh = new CallCalibration();
        fresh.setFinishedAt(now.minus(java.time.Duration.ofDays(2)));
        when(repo.findById(CallCalibration.LATEST)).thenReturn(Optional.of(fresh));
        svc.runIfDue();
        verify(svc, org.mockito.Mockito.never()).start();

        fresh.setFinishedAt(now.minus(java.time.Duration.ofDays(8)));
        svc.runIfDue();
        when(repo.findById(CallCalibration.LATEST)).thenReturn(Optional.empty());
        svc.runIfDue();
        verify(svc, org.mockito.Mockito.times(2)).start();
    }

    /** A failed run used to count as this week's run, so a passing outage left the record empty for seven days. */
    @Test
    void aRunThatReadNothingIsTriedAgainAtTheNextCheckAndHalfAResultAfterADay() {
        CallCalibrationRepository repo = mock(CallCalibrationRepository.class);
        Instant now = Instant.parse("2026-12-19T00:00:00Z");
        CallCalibrationService svc = org.mockito.Mockito.spy(new CallCalibrationService(repo, mock(BinanceBrokerAdapter.class),
            mock(StockQuoteService.class), new ServerSignalEngine(), Clock.fixed(now, ZoneOffset.UTC)));
        org.mockito.Mockito.doReturn(true).when(svc).start();
        CallCalibration c = new CallCalibration();
        c.setStatus(CallCalibration.FAILED);
        c.setStartedAt(now.minus(java.time.Duration.ofHours(6)));
        c.setFinishedAt(now.minus(java.time.Duration.ofHours(6)));
        when(repo.findById(CallCalibration.LATEST)).thenReturn(Optional.of(c));
        svc.runIfDue();
        verify(svc, org.mockito.Mockito.times(1)).start();

        // Not over and over when the server restarts often.
        c.setStartedAt(now.minus(java.time.Duration.ofHours(1)));
        svc.runIfDue();
        verify(svc, org.mockito.Mockito.times(1)).start();

        var st = new CallSimulator.Stats(45, 30, 10, 66.7, 0.4, 0.5);
        c.setStatus(CallCalibration.DONE);
        c.setGroups(List.of(new CallCalibration.Group("STOCK", "1d", "LONG", "70-80", 0, st, st, st, st)));
        svc.runIfDue();
        verify(svc, org.mockito.Mockito.times(1)).start();
        c.setFinishedAt(now.minus(java.time.Duration.ofHours(25)));
        svc.runIfDue();
        verify(svc, org.mockito.Mockito.times(2)).start();
    }

    @Test
    void runsAgainEarlyWhenTheSavedResultMissesATimeframe() {
        CallCalibrationRepository repo = mock(CallCalibrationRepository.class);
        Instant now = Instant.parse("2026-12-19T00:00:00Z");
        CallCalibrationService svc = org.mockito.Mockito.spy(new CallCalibrationService(repo, mock(BinanceBrokerAdapter.class),
            mock(StockQuoteService.class), new ServerSignalEngine(), Clock.fixed(now, ZoneOffset.UTC)));
        org.mockito.Mockito.doReturn(true).when(svc).start();
        var st = new CallSimulator.Stats(45, 30, 10, 66.7, 0.4, 0.5);
        CallCalibration c = new CallCalibration();
        c.setFinishedAt(now.minus(java.time.Duration.ofDays(1)));
        c.setGroups(java.util.stream.Stream.of("1h", "4h", "1d")
            .map(tf -> new CallCalibration.Group("CRYPTO", tf, "LONG", "70-80", 0, st, st, st, st)).toList());
        when(repo.findById(CallCalibration.LATEST)).thenReturn(Optional.of(c));
        svc.runIfDue();
        verify(svc, org.mockito.Mockito.times(1)).start();

        c.setGroups(java.util.stream.Stream.of("15m", "30m", "1h", "4h", "1d")
            .map(tf -> new CallCalibration.Group("CRYPTO", tf, "LONG", "70-80", 0, st, st, st, st)).toList());
        svc.runIfDue();
        verify(svc, org.mockito.Mockito.times(1)).start();
    }
}
