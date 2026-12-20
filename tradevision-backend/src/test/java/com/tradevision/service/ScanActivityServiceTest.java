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
}
