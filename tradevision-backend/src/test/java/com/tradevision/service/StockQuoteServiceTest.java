package com.tradevision.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StockQuoteServiceTest {

    @Test
    void readsDailyCandlesAndTheLatestTradeSkippingEmptyDays() throws Exception {
        String json = "{\"chart\":{\"result\":[{\"meta\":{\"regularMarketPrice\":1234.5,\"regularMarketTime\":1797831000},"
            + "\"timestamp\":[1,2,3],\"indicators\":{\"quote\":[{\"open\":[10,null,12],\"high\":[11,null,13],"
            + "\"low\":[9,null,11],\"close\":[10.5,null,12.5],\"volume\":[100,null,300]}]}}]}}";
        var q = StockQuoteService.parse("TCS", new ObjectMapper().readTree(json)).orElseThrow();
        assertThat(q.price()).isEqualTo(1234.5);
        assertThat(q.lastTradeSec()).isEqualTo(1797831000L);
        assertThat(q.daily()).hasSize(2);
        assertThat(q.daily().get(1).close()).isEqualTo(12.5);
        assertThat(q.daily().get(1).time()).isEqualTo(3000L);
    }

    @Test
    void anEmptyOrErrorReplyGivesNoQuote() throws Exception {
        assertThat(StockQuoteService.parse("X", new ObjectMapper().readTree("{\"chart\":{\"result\":null,\"error\":{}}}"))).isEmpty();
        assertThat(StockQuoteService.parse("X", null)).isEmpty();
    }
}
