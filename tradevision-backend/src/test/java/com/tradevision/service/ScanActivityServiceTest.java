package com.tradevision.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ScanActivityServiceTest {

    private final ScanActivityService activity = new ScanActivityService();

    @Test
    @DisplayName("status: nothing recorded yet -> no last run and no coins, not an error")
    void empty() {
        var s = activity.status("cred1");
        assertThat(s.lastRunAt()).isNull();
        assertThat(s.watching()).isEmpty();
        assertThat(s.coins()).isEmpty();
    }

    @Test
    @DisplayName("status: strongest buy call first, then other calls, then coins with no call")
    void ordering() {
        activity.recordRun("cred1", "1h", 70, Set.of("BTCUSDT", "ETHUSDT", "SOLUSDT", "ONDOUSDT"));
        activity.recordCall("cred1", "SOLUSDT", "1h", "SHORT", 80, 0);
        activity.recordCall("cred1", "BTCUSDT", "1h", "LONG", 62, 0);
        activity.recordCall("cred1", "ETHUSDT", "1h", "LONG", 74, 0);
        activity.recordProblem("cred1", "ONDOUSDT", "1h", "Not enough price history.");

        var s = activity.status("cred1");

        assertThat(s.coins()).extracting(ScanActivityService.CoinCall::symbol)
            .containsExactly("ETHUSDT", "BTCUSDT", "SOLUSDT", "ONDOUSDT");
        assertThat(s.watching()).containsExactly("BTCUSDT", "ETHUSDT", "ONDOUSDT", "SOLUSDT");
        assertThat(s.minConfidence()).isEqualTo(70);
    }

    @Test
    @DisplayName("recordRun: a coin taken off the list stops showing its old call; other connections are separate")
    void removedCoinDropped() {
        activity.recordRun("cred1", "1h", 70, Set.of("BTCUSDT", "ONDOUSDT"));
        activity.recordCall("cred1", "ONDOUSDT", "1h", "LONG", 50, 0);
        activity.recordRun("cred1", "1h", 70, Set.of("BTCUSDT"));

        assertThat(activity.status("cred1").coins()).isEmpty();
        assertThat(activity.status("cred2").lastRunAt()).isNull();
    }

    @Test
    @DisplayName("recordAlreadyChecked: after a restart the coin still shows, with a note, instead of being left out")
    void alreadyCheckedBeforeRestart() {
        activity.recordRun("cred1", "1h", 70, Set.of("ETHUSDT"));
        activity.recordAlreadyChecked("cred1", "ETHUSDT", "1h", 3_600_000L);

        var c = activity.status("cred1").coins().get(0);
        assertThat(c.symbol()).isEqualTo("ETHUSDT");
        assertThat(c.direction()).isNull();
        assertThat(c.candleAt()).isEqualTo(java.time.Instant.ofEpochMilli(3_600_000L));
        assertThat(c.note()).contains("before the server restarted");
    }

    @Test
    @DisplayName("recordAlreadyChecked: a passing problem doesn't hide the call made for this same candle")
    void alreadyCheckedRestoresCall() {
        activity.recordRun("cred1", "1h", 70, Set.of("BTCUSDT"));
        activity.recordCall("cred1", "BTCUSDT", "1h", "LONG", 66, 3_600_000L);
        activity.recordProblem("cred1", "BTCUSDT", "1h", "Skipped this time: thin trading.");
        activity.recordAlreadyChecked("cred1", "BTCUSDT", "1h", 3_600_000L);

        var c = activity.status("cred1").coins().get(0);
        assertThat(c.direction()).isEqualTo("LONG");
        assertThat(c.confidence()).isEqualTo(66);
        assertThat(c.note()).isNull();
    }

    @Test
    @DisplayName("plainQualityNote: data-check reasons in plain words, each said once")
    void plainQualityNote() {
        String note = ScanActivityService.plainQualityNote(java.util.List.of(
            "Order book depth imbalance: bid/ask ratio 63.2x within the top 20 levels (bid qty 75.2260, ask qty 1.1901) — possible thin or one-sided liquidity",
            "Spread too wide: 0.900% (bid 1, ask 2) exceeds the 0.50% threshold",
            "Spread too wide: 0.950% (bid 1, ask 2) exceeds the 0.50% threshold"));
        assertThat(note).isEqualTo("Skipped this time: buyers and sellers are very lopsided right now (thin trading); "
            + "the gap between the buy and sell price is too wide. It checks again every minute.");
        assertThat(ScanActivityService.plainQualityNote(java.util.List.of("Something new"))).contains("Something new");
    }
}
