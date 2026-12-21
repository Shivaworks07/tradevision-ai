package com.tradevision.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StockSymbolServiceTest {

    @Test
    @DisplayName("a company on NSE and BSE is one result with both exchanges; a BSE-only one keeps its .BO ticker")
    void oneRowPerCompany() {
        String json = "{\"quotes\":["
            + "{\"symbol\":\"RELIANCE.NS\",\"exchange\":\"NSI\",\"longname\":\"Reliance Industries Limited\"},"
            + "{\"symbol\":\"RELIANCE.BO\",\"exchange\":\"BSE\",\"longname\":\"Reliance Industries Limited\"},"
            + "{\"symbol\":\"500325.BO\",\"exchange\":\"BSE\",\"longname\":\"Reliance Industries Limited\"},"
            + "{\"symbol\":\"SMALLCO.BO\",\"exchange\":\"BSE\",\"shortname\":\"Small Co Ltd\"},"
            + "{\"symbol\":\"RELI\",\"exchange\":\"NYQ\",\"longname\":\"Some US Co\"}]}";

        List<Map<String, String>> r = StockSymbolService.parseResults(json);

        assertThat(r).hasSize(2);
        assertThat(r.get(0)).containsEntry("symbol", "RELIANCE").containsEntry("exchange", "NSE · BSE");
        assertThat(r.get(1)).containsEntry("symbol", "SMALLCO.BO").containsEntry("exchange", "BSE");
    }

    @Test
    @DisplayName("when BSE comes first, the NSE ticker still wins")
    void nseTickerPreferred() {
        String json = "{\"quotes\":["
            + "{\"symbol\":\"532540.BO\",\"exchange\":\"BSE\",\"longname\":\"Tata Consultancy Services Limited\"},"
            + "{\"symbol\":\"TCS.NS\",\"exchange\":\"NSI\",\"longname\":\"Tata Consultancy Services Limited\"}]}";
        assertThat(StockSymbolService.parseResults(json)).singleElement()
            .satisfies(m -> assertThat(m).containsEntry("symbol", "TCS").containsEntry("exchange", "NSE · BSE"));
    }
}
