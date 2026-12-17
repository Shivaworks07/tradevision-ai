package com.tradevision.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LegacyOutcomeMigrationTest {

    @Test
    void earlierRealTrades_countByTheirProfit() {
        assertThat(LegacyOutcomeMigration.resultFor("STOP_LOSS", 1.2)).isEqualTo("HIT_T1"); // trailing stop in profit
        assertThat(LegacyOutcomeMigration.resultFor("TAKE_PROFIT", -0.1)).isEqualTo("HIT_SL");
        assertThat(LegacyOutcomeMigration.resultFor("EMERGENCY_FLATTEN", 0.0)).isEqualTo("BREAKEVEN");
        assertThat(LegacyOutcomeMigration.resultFor("EMERGENCY_FLATTEN", null)).isEqualTo("UNKNOWN");
        assertThat(LegacyOutcomeMigration.resultFor("STOP_LOSS", null)).isEqualTo("HIT_SL");
    }
}
