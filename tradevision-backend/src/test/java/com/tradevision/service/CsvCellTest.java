package com.tradevision.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CsvCellTest {
    @Test void neutralisesFormulasAndLineBreaks() {
        assertThat(TradeCallService.csv("=HYPERLINK(1)")).startsWith("'=");
        assertThat(TradeCallService.csv("@cmd")).isEqualTo("'@cmd");
        assertThat(TradeCallService.csv("a,b\nc")).isEqualTo("ab c");
        assertThat(TradeCallService.csv("BTCUSDT")).isEqualTo("BTCUSDT");
        assertThat(TradeCallService.csv(null)).isEmpty();
    }
}
