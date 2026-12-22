package com.tradevision.service;

import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipInputStream;

/** NSE's own end-of-day price file ("bhavcopy"): every share and fund traded that day. Public, no key. */
@Component
public class NseDailyPrices {

    private static final String URL = "https://nsearchives.nseindia.com/content/cm/BhavCopy_NSE_CM_0_0_0_%s_F_0000.csv.zip";
    /** A real day lists over 2,000; fewer means a broken file. */
    private static final int FEWEST_ROWS = 500;

    /** One share's day. {@code value} is rupees traded. {@code company} is false for funds and for restricted series. */
    public record Bar(String symbol, String isin, boolean company, float open, float high, float low, float close, double value) {}

    /** One trading day, looked up by symbol or, after a rename, by ISIN. */
    public record Day(LocalDate date, Map<String, Bar> bySymbol, Map<String, Bar> byIsin) {
        public static Day of(LocalDate date, Iterable<Bar> bars) {
            Map<String, Bar> symbols = new HashMap<>(), isins = new HashMap<>();
            for (Bar b : bars) symbols.merge(b.symbol(), b, (x, y) -> y.value() >= x.value() ? y : x);
            for (Bar b : symbols.values()) isins.put(b.isin(), b);
            return new Day(date, symbols, isins);
        }
        Bar find(String symbol, String isin) {
            Bar b = bySymbol.get(symbol);
            return b != null ? b : byIsin.get(isin);
        }
    }

    private final RestTemplate http = http();

    /** The day's prices; empty when NSE has no file for it (a holiday, or not published yet). */
    public Optional<Day> day(LocalDate date) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("User-Agent", YahooRateGuard.USER_AGENT);
        byte[] zip;
        try {
            zip = http.exchange(URL.formatted(date.format(DateTimeFormatter.BASIC_ISO_DATE)), HttpMethod.GET,
                new HttpEntity<>(headers), byte[].class).getBody();
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        }
        try {
            return Optional.of(parse(date, zip == null ? new byte[0] : zip));
        } catch (IOException e) {
            throw new IllegalStateException("NSE's price file for " + date + " could not be read", e);
        }
    }

    static Day parse(LocalDate date, byte[] zip) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            if (in.getNextEntry() == null) throw new IOException("not a zip file");
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String first = r.readLine();
            List<String> head = first == null ? List.of() : Arrays.asList(first.trim().split(","));
            int[] col = java.util.stream.Stream.of("TckrSymb", "ISIN", "SctySrs", "OpnPric", "HghPric", "LwPric", "ClsPric", "TtlTrfVal")
                .mapToInt(head::indexOf).toArray();
            if (Arrays.stream(col).anyMatch(i -> i < 0)) throw new IOException("unexpected columns");
            Map<String, Bar> bars = new HashMap<>();
            for (String line; (line = r.readLine()) != null; ) {
                String[] f = line.split(",", -1);
                if (f.length < head.size()) continue;
                Bar b = bar(f[col[0]].trim(), f[col[1]].trim(), f[col[2]].trim(), f[col[3]], f[col[4]], f[col[5]], f[col[6]], f[col[7]]);
                if (b != null) bars.merge(b.symbol(), b, (x, y) -> y.value() >= x.value() ? y : x);
            }
            if (bars.size() < FEWEST_ROWS) throw new IOException("only " + bars.size() + " shares listed");
            return Day.of(date, bars.values());
        }
    }

    /** Null for bonds and other series, and for rows with no price. */
    static Bar bar(String symbol, String isin, String series, String open, String high, String low, String close, String value) {
        if (!series.equals("EQ") && !series.equals("BE") && !series.equals("BZ")) return null;
        try {
            float o = Float.parseFloat(open), c = Float.parseFloat(close);
            if (!(o > 0) || !(c > 0)) return null;
            // A company's ISIN starts INE (or IN9 for its partly different shares); a fund's starts INF.
            boolean company = series.equals("EQ") && (isin.startsWith("INE") || isin.startsWith("IN9"));
            // The same names come back every day of a year of files: one copy of each is enough.
            return new Bar(symbol.intern(), isin.intern(), company, o, Float.parseFloat(high), Float.parseFloat(low), c, Double.parseDouble(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static RestTemplate http() {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(8000);
        f.setReadTimeout(20000);
        return new RestTemplate(f);
    }
}
