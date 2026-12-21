package com.tradevision.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradevision.service.broker.dto.Candle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Daily NSE candles and the latest trade price, from Yahoo's chart API. */
@Service
public class StockQuoteService {

    private static final Logger log = LoggerFactory.getLogger(StockQuoteService.class);

    /** A year of daily candles (the last one is today's, still forming) and the latest trade. */
    public record Quote(String symbol, List<Candle> daily, double price, long lastTradeSec) {}

    private final RestTemplate http;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseUrl;
    private final YahooRateGuard yahoo;

    public StockQuoteService(@Value("${app.yahoo.chart-url:https://query1.finance.yahoo.com/v8/finance/chart/}") String baseUrl,
                             YahooRateGuard yahoo) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(5000);
        f.setReadTimeout(10000);
        this.http = new RestTemplate(f);
        this.http.getInterceptors().add(YahooRateGuard.browserHeaders());
        this.baseUrl = baseUrl;
        this.yahoo = yahoo;
    }

    public Optional<Quote> quote(String symbol) {
        String base = symbol.trim().toUpperCase(Locale.ROOT).replaceAll("\\.NS$", "");
        return daily(base + ".NS", "1y", base);
    }

    /**
     * Daily candles for any Yahoo symbol, such as an index ("^NSEI") or "RELIANCE.NS", over a
     * Yahoo range ("1y", "5y"). Skipped while Yahoo is limiting this server, like quote().
     */
    public Optional<Quote> daily(String yahooSymbol, String range, String label) {
        if (yahoo.isBlocked()) {
            log.debug("[StockBot] {}: skipped, Yahoo is limiting this server for {}s more", label, yahoo.blockedSecondsLeft());
            return Optional.empty();
        }
        try {
            // Passed as a URI, not a String: RestTemplate treats a String as a URI template and encodes
            // it again, so "^NSEI" went out as %255ENSEI and Yahoo found no such symbol.
            String raw = http.getForObject(chartUri(yahooSymbol, range), String.class);
            yahoo.noteSuccess();
            return parse(label, mapper.readTree(raw));
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            yahoo.noteFailure(e.getStatusCode().value(),
                e.getResponseHeaders() != null ? e.getResponseHeaders().getFirst("Retry-After") : null, label);
            log.warn("[StockBot] {}: no quote ({})", label, e.getMessage());
            return Optional.empty();
        } catch (Exception e) {
            log.warn("[StockBot] {}: no quote ({})", label, e.getMessage());
            return Optional.empty();
        }
    }

    /** The chart URL for a Yahoo symbol, encoded once. */
    java.net.URI chartUri(String yahooSymbol, String range) {
        return java.net.URI.create(baseUrl + URLEncoder.encode(yahooSymbol, StandardCharsets.UTF_8).replace("+", "%20")
            + "?range=" + URLEncoder.encode(range, StandardCharsets.UTF_8) + "&interval=1d");
    }

    static Optional<Quote> parse(String symbol, JsonNode chart) {
        JsonNode r = chart == null ? null : chart.path("chart").path("result").path(0);
        if (r == null || r.isMissingNode()) return Optional.empty();
        JsonNode ts = r.path("timestamp");
        JsonNode q = r.path("indicators").path("quote").path(0);
        List<Candle> candles = new ArrayList<>();
        for (int i = 0; i < ts.size(); i++) {
            double close = q.path("close").path(i).asDouble(0);
            if (close <= 0) continue;
            candles.add(new Candle(ts.path(i).asLong() * 1000, q.path("open").path(i).asDouble(close),
                q.path("high").path(i).asDouble(close), q.path("low").path(i).asDouble(close), close,
                q.path("volume").path(i).asDouble(0)));
        }
        JsonNode meta = r.path("meta");
        double price = meta.path("regularMarketPrice").asDouble(0);
        if (price <= 0 && !candles.isEmpty()) price = candles.get(candles.size() - 1).close();
        if (price <= 0 || candles.isEmpty()) return Optional.empty();
        return Optional.of(new Quote(symbol, candles, price, meta.path("regularMarketTime").asLong(0)));
    }
}
