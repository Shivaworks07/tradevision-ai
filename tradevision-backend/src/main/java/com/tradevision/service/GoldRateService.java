package com.tradevision.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.HtmlUtils;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * India's gold rate as Goodreturns publishes it, before GST and making charges. Read from two tables of its public
 * gold rate page: today's price by weight, and the last ten days, which gives the date and the day's change.
 */
@Slf4j
@Service
public class GoldRateService {

    static final String URL = "https://www.goodreturns.in/gold-rates/";
    /** An older rate is not shown at all: the site has stopped updating, or can't be read any more. */
    private static final int OLDEST_DAYS = 5;
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.ENGLISH);
    private static final Pattern CELL = Pattern.compile("<t[dh][^>]*>(.*?)</t[dh]>", Pattern.DOTALL);
    private static final Pattern PRICE = Pattern.compile("₹\\s*([\\d,]+)");
    private static final Pattern PRICE_AND_CHANGE = Pattern.compile("₹\\s*([\\d,]+)\\s*\\(([+-]?[\\d,]+)\\)");

    /** Rupees for 10 grams; {@code changePct} is 24K against the day before. */
    public record GoldRate(LocalDate date, double k24, double k22, double k18, double changePct, String source, String sourceUrl) {}

    private final RestTemplate http = http();
    private volatile GoldRate latest;

    /** The last published rate; null until one was read, and when it is too old to show. */
    public GoldRate latest() {
        return fresh(latest, LocalDate.now(INDIA));
    }

    static GoldRate fresh(GoldRate r, LocalDate today) {
        return r == null || r.date().isBefore(today.minusDays(OLDEST_DAYS)) ? null : r;
    }

    @Scheduled(fixedDelay = 1_800_000, initialDelay = 15_000, scheduler = "maintenanceScheduler")
    void refresh() {
        try {
            HttpHeaders headers = new HttpHeaders();
            // Says what it is; the site refuses Java's default name.
            headers.set("User-Agent", "Mozilla/5.0 (compatible; GoldRateReader/1.0)");
            headers.set("Accept", "text/html");
            latest = parse(http.exchange(URL, HttpMethod.GET, new HttpEntity<>(headers), String.class).getBody());
        } catch (RuntimeException e) {
            log.warn("[Gold] Rate not read, keeping the last one: {}", e.getMessage() == null ? e.toString() : e.getMessage().split("\n")[0]);
        }
    }

    /** Throws when the page doesn't hold the rate as expected, so that a changed page never shows as a wrong price. */
    static GoldRate parse(String page) {
        List<String> ten = rows(page, "Today Gold Price Per Gram in India").stream()
            .filter(r -> r.size() == 4 && r.get(0).equals("10")).findFirst()
            .orElseThrow(() -> new IllegalStateException("no price for 10 grams on the page"));
        List<String> day = rows(page, "Gold Rate in India for Last 10 Days").stream()
            .filter(r -> r.size() == 3 && PRICE_AND_CHANGE.matcher(r.get(1)).find()).findFirst()
            .orElseThrow(() -> new IllegalStateException("no daily rate on the page"));
        double k24 = price(ten.get(1)), k22 = price(ten.get(2)), k18 = price(ten.get(3));
        Matcher m = PRICE_AND_CHANGE.matcher(day.get(1));
        m.find();
        double gram = number(m.group(1)), change = number(m.group(2));
        // The two tables must agree, and the purities keep their proportions, or a column has moved.
        if (!near(gram * 10, k24) || !near(k22 / k24, 22 / 24.0) || !near(k18 / k24, 18 / 24.0))
            throw new IllegalStateException("the rates on the page don't fit together: " + ten + " " + day);
        return new GoldRate(LocalDate.parse(day.get(0), DAY), k24, k22, k18, change / (gram - change) * 100, "Goodreturns", URL);
    }

    private static boolean near(double a, double b) { return Math.abs(a / b - 1) < 0.01; }

    /** The price in a cell; on a day it moved, the change follows it: "₹1,25,950 (-1,310)". */
    private static double price(String cell) {
        Matcher m = PRICE.matcher(cell);
        if (!m.find()) throw new IllegalStateException("no price in: " + cell);
        return number(m.group(1));
    }

    private static double number(String s) { return Double.parseDouble(s.replaceAll("[^\\d.-]", "")); }

    /** The rows of the first table under a heading, each cell as plain text. */
    private static List<List<String>> rows(String page, String heading) {
        List<List<String>> out = new ArrayList<>();
        int at = page == null ? -1 : page.indexOf(heading), start = at < 0 ? -1 : page.indexOf("<table", at), end = start < 0 ? -1 : page.indexOf("</table>", start);
        if (end < 0) return out;
        for (String row : page.substring(start, end).split("<tr")) {
            List<String> cells = new ArrayList<>();
            Matcher m = CELL.matcher(row);
            while (m.find()) cells.add(HtmlUtils.htmlUnescape(m.group(1).replaceAll("<[^>]*>", " ")).replaceAll("\\s+", " ").trim());
            out.add(cells);
        }
        return out;
    }

    private static RestTemplate http() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(8000);
        factory.setReadTimeout(10000);
        return new RestTemplate(factory);
    }
}
