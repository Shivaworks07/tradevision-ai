package com.tradevision.service;

import com.tradevision.model.StockBotAccount;
import com.tradevision.model.StockBotAccount.DayCheck;
import com.tradevision.model.StockBotAccount.RunCheck;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class RunDayLogTest {

    static final LocalDate DAY = LocalDate.of(2026, 12, 23);
    static final Instant T1 = Instant.parse("2026-12-23T04:15:00Z"), T2 = T1.plusSeconds(900), T3 = T2.plusSeconds(900);
    final StockBotAccount a = new StockBotAccount();

    static RunCheck block(String text) { return new RunCheck(RunCheck.BLOCK, text); }
    static RunCheck skip(String text) { return new RunCheck(RunCheck.SKIP, text); }

    @Test
    @DisplayName("the morning's reason is still there after later runs say something else")
    void keepsTheMorning() {
        RunDayLog.add(a, List.of(block("Intraday: Only 41% of Nifty 100 stocks trade above today's opening price; the breadth filter needs 50%.")), DAY, T1);
        RunDayLog.add(a, List.of(block("Intraday: Only 38% of Nifty 100 stocks trade above today's opening price; the breadth filter needs 50%.")), DAY, T2);
        RunDayLog.add(a, List.of(new RunCheck(RunCheck.INFO, "Intraday: no new breakout buys after 11:15 AM; open intraday trades are still followed up.")), DAY, T3);

        assertThat(a.getDayLogDate()).isEqualTo("2026-12-23");
        assertThat(a.getDayLog()).hasSize(2);
        DayCheck first = a.getDayLog().get(0);
        assertThat(first.getText()).contains("Only 38%");
        assertThat(first.getFirstAt()).isEqualTo(T1);
        assertThat(first.getLastAt()).isEqualTo(T2);
        assertThat(first.getRuns()).isEqualTo(2);
    }

    @Test
    @DisplayName("the same reason with other stocks or another count is one line; another reason, style or stock is its own")
    void groupsByReason() {
        RunDayLog.add(a, List.of(
            skip("Intraday: Trading under today's VWAP (VWAP filter): TCS ₹2,510."),
            skip("Intraday: 1 breakout on under 1.5x the usual volume."),
            skip("1 buy call under your 75% confidence: TCS 65%."),
            skip("RELIANCE: no price.")), DAY, T1);
        RunDayLog.add(a, List.of(
            skip("Intraday: Trading under today's VWAP (VWAP filter): ITC ₹301.5, PNB ₹138."),
            skip("Intraday: 3 breakouts on under 1.5x the usual volume."),
            skip("4 buy calls under your 75% confidence: LT 70%, ITC 66%."),
            skip("Intraday: 4 buy calls under your 65% confidence: LT 60%."),
            skip("TCS: no price.")), DAY, T2);

        assertThat(a.getDayLog()).extracting(DayCheck::getText).containsExactly(
            "Intraday: Trading under today's VWAP (VWAP filter): ITC ₹301.5, PNB ₹138.",
            "Intraday: 3 breakouts on under 1.5x the usual volume.",
            "4 buy calls under your 75% confidence: LT 70%, ITC 66%.",
            "RELIANCE: no price.",
            "Intraday: 4 buy calls under your 65% confidence: LT 60%.",
            "TCS: no price.");
    }

    @Test
    @DisplayName("a new day starts a new list, waiting notes are left out, and the list stops at its limit")
    void newDayAndLimit() {
        RunDayLog.add(a, List.of(block("The bot is off: no new buys.")), DAY, T1);
        RunDayLog.add(a, IntStream.range(0, 90).mapToObj(i -> skip("S" + (char) ('A' + i % 26) + (char) ('A' + i / 26) + ": no price.")).toList(),
            DAY.plusDays(1), T1.plusSeconds(86_400));
        assertThat(a.getDayLogDate()).isEqualTo("2026-12-24");
        assertThat(a.getDayLog()).hasSize(RunDayLog.MAX_LINES).noneMatch(d -> d.getText().contains("bot is off"));

        StockBotAccount b = new StockBotAccount();
        RunDayLog.add(b, List.of(new RunCheck(RunCheck.INFO, "Intraday: Waiting for the next Nifty 100 scan.")), DAY, T1);
        assertThat(b.getDayLog()).isEmpty();
    }
}
