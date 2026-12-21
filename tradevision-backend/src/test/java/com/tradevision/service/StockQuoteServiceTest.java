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

    /** The index symbol went out as %255ENSEI (encoded twice), so the bot could never read NIFTY. */
    @Test
    void sendsSymbolsEncodedOnceWithABrowserUserAgent() throws Exception {
        StockQuoteService s = new StockQuoteService("https://query1.finance.yahoo.com/v8/finance/chart/", new YahooRateGuard());
        var f = StockQuoteService.class.getDeclaredField("http");
        f.setAccessible(true);
        var server = org.springframework.test.web.client.MockRestServiceServer
            .bindTo((org.springframework.web.client.RestTemplate) f.get(s)).build();
        String body = "{\"chart\":{\"result\":[{\"meta\":{\"regularMarketPrice\":100},\"timestamp\":[1],"
            + "\"indicators\":{\"quote\":[{\"close\":[100]}]}}]}}";
        for (String url : java.util.List.of(
                "https://query1.finance.yahoo.com/v8/finance/chart/%5ENSEI?range=1y&interval=1d",
                "https://query1.finance.yahoo.com/v8/finance/chart/M%26M.NS?range=1y&interval=1d")) {
            server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(java.net.URI.create(url)))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header("User-Agent", YahooRateGuard.USER_AGENT))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(body,
                    org.springframework.http.MediaType.APPLICATION_JSON));
        }

        assertThat(s.daily("^NSEI", "1y", "NIFTY")).isPresent();
        assertThat(s.quote("M&M")).isPresent();
        server.verify();
    }

    /** Intraday asks for five days of 15-minute candles and leaves out the one still forming. */
    @Test
    void intradayReadsFinishedCandlesOnly() throws Exception {
        StockQuoteService s = new StockQuoteService("https://query1.finance.yahoo.com/v8/finance/chart/", new YahooRateGuard());
        var f = StockQuoteService.class.getDeclaredField("http");
        f.setAccessible(true);
        var server = org.springframework.test.web.client.MockRestServiceServer
            .bindTo((org.springframework.web.client.RestTemplate) f.get(s)).build();
        // Candles open at 10:00, 10:15 and 10:30; the last trade was at 10:37, so 10:30 is still forming.
        long t0 = 1_797_000_000L;
        String body = "{\"chart\":{\"result\":[{\"meta\":{\"regularMarketPrice\":101,\"regularMarketTime\":" + (t0 + 37 * 60) + "},"
            + "\"timestamp\":[" + t0 + "," + (t0 + 900) + "," + (t0 + 1800) + "],"
            + "\"indicators\":{\"quote\":[{\"close\":[100,100.5,101]}]}}]}}";
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                java.net.URI.create("https://query1.finance.yahoo.com/v8/finance/chart/SBIN.NS?range=5d&interval=15m")))
            .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(body,
                org.springframework.http.MediaType.APPLICATION_JSON));

        var q = s.intraday("sbin", "15m").orElseThrow();
        assertThat(q.daily()).extracting(c -> c.close()).containsExactly(100.0, 100.5);
        assertThat(q.price()).isEqualTo(101);
        server.verify();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> s.intraday("SBIN", "1h"))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
