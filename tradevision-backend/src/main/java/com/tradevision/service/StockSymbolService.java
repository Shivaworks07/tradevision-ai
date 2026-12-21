package com.tradevision.service;

import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import java.util.*;
import java.util.regex.*;

@Service
public class StockSymbolService {

    private final RestTemplate http = buildRestTemplate();

    // NSE's own bulk equity list is blocked by Akamai for Render/cloud IPs
    // (403 from errors.edgesuite.net at the edge, not from NSE itself — not
    // fixable with headers from a server IP). Yahoo Finance's search endpoint
    // is used instead: no bulk universe, but genuinely searches all NSE-listed
    // symbols Yahoo indexes, per query, live.
    public Map<String, Object> search(String query, int limit) {
        List<Map<String, String>> results = new ArrayList<>();
        String warning = null;

        if (query != null && !query.isBlank()) {
            try {
                results = searchYahoo(query, limit);
            } catch (Exception e) {
                warning = e.getMessage() != null ? e.getMessage().split("\n")[0] : "search failed";
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("results", results);
        resp.put("total", results.size());
        resp.put("stale", false);
        if (warning != null) resp.put("warning", warning);
        return resp;
    }

    private List<Map<String, String>> searchYahoo(String query, int limit) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.set("User-Agent", YahooRateGuard.USER_AGENT);

        String url = "https://query1.finance.yahoo.com/v1/finance/search?q="
                + java.net.URLEncoder.encode(query, "UTF-8")
                + "&quotesCount=" + limit + "&newsCount=0";

        // A URI, not a String, so the already-encoded query isn't encoded a second time.
        ResponseEntity<String> resp = http.exchange(java.net.URI.create(url), HttpMethod.GET, new HttpEntity<>(headers), String.class);
        String json = resp.getBody();
        if (json == null || json.isBlank()) return List.of();
        return parseResults(json);
    }

    /** Yahoo search JSON → one row per Indian-listed company. Package-private for tests. */
    static List<Map<String, String>> parseResults(String json) {
        // Yahoo lists most companies twice, once per exchange (RELIANCE.NS and RELIANCE.BO, or the
        // BSE code 500325.BO). One row per company: the NSE ticker when it has one, with the
        // exchanges it trades on; a BSE-only stock keeps its .BO ticker so its prices load.
        Map<String, Map<String, String>> byName = new LinkedHashMap<>();
        Matcher objs = Pattern.compile("\\{[^{}]*\"exchange\"[^{}]*\\}").matcher(json);
        while (objs.find()) {
            String obj = objs.group();
            String exchange = jsonStr(obj, "exchange");
            // NSI = NSE, BSE = BSE — filter to Indian exchanges only
            if (exchange == null || !(exchange.equals("NSI") || exchange.equals("BSE"))) continue;

            String symbol = jsonStr(obj, "symbol");
            String name   = jsonStr(obj, "longname", "shortname");
            if (symbol == null || name == null) continue;

            boolean nse = exchange.equals("NSI");
            String key = name.trim().toLowerCase(Locale.ROOT);
            Map<String, String> item = byName.get(key);
            if (item == null) {
                item = new LinkedHashMap<>();
                item.put("symbol", nse ? symbol.replace(".NS", "") : symbol);
                item.put("name", name);
                item.put("exchange", nse ? "NSE" : "BSE");
                byName.put(key, item);
            } else if (!item.get("exchange").contains(nse ? "NSE" : "BSE")) {
                if (nse) item.put("symbol", symbol.replace(".NS", ""));   // NSE ticker preferred
                item.put("exchange", "NSE · BSE");
            }
        }
        return new ArrayList<>(byName.values());
    }

    private static String jsonStr(String obj, String... keys) {
        for (String key : keys) {
            Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(obj);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    private RestTemplate buildRestTemplate() {
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(8000);
        factory.setReadTimeout(10000);
        return new RestTemplate(factory);
    }
}