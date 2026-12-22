package com.tradevision.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradevision.model.IpoItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Collectors;

/**
 * Fetches live IPO data from InvestorGain's internal JSON API
 * (webnodejs.investorgain.com/cloud/v2/report/data-read/...), the same endpoint InvestorGain's
 * own frontend calls to render its table client-side. Calling that JSON API directly avoids two
 * problems a server-side HTML fetch would otherwise hit: NSE's public pages are blocked at
 * Akamai's edge for cloud datacenter IPs regardless of headers or cookies, and a page whose table
 * is rendered client-side via JavaScript (as InvestorGain's and Chittorgarh's own report pages
 * are) returns an empty shell to a server-side fetch with no rows to parse.
 *
 * <p>Status (OPEN/UPCOMING/CLOSED/LISTED) is always recomputed from the
 * ~Srt_Open/~Srt_Close/~Str_Listing ISO dates rather than trusted from any source text, since
 * dates can't silently go stale the way a cached status label can.
 *
 * <p>InvestorGain no longer publishes GMP, so GMP comes from IPOWatch's home page, which embeds
 * its IPO list (with each issue's GMP) in the page's Next.js data. It only fills in GMP for IPOs
 * InvestorGain lists; if IPOWatch can't be reached the list is still served, without GMP.
 */
@Service
public class IpoService {

    private static final Logger log = LoggerFactory.getLogger(IpoService.class);

    private final RestTemplate http = buildRestTemplate();
    private static final ObjectMapper JSON = new ObjectMapper();

    private volatile List<IpoItem> cache = new ArrayList<>();
    private volatile long lastFetched = 0;
    private volatile String lastError = null;
    private volatile boolean initialFetchDone = false;

    private static final String GMP_URL = "https://ipowatch.in/";
    private static final String API_BASE = "https://webnodejs.investorgain.com/cloud/v2/report/data-read/331/1/7/%d/%d-%02d/0/all?search=&v=21-55";

    public Map<String, Object> getIpos(String statusFilter) {
        if (!initialFetchDone) {
            fetchAll();
            initialFetchDone = true;
        }
        if (System.currentTimeMillis() - lastFetched > 300_000) {
            new Thread(this::fetchAll).start();
        }
        return buildResponse(statusFilter);
    }

    public void fetchAll() {
        try {
            List<IpoItem> fresh = fetchFromInvestorGain();
            applyGmp(fresh);

            LocalDate today = LocalDate.now();
            for (IpoItem ipo : fresh) {
                ipo.setStatus(computeStatus(ipo, today));
                ipo.setFetchedAtMs(System.currentTimeMillis());
            }
            fresh.sort(Comparator.comparing(this::sortKey));

            if (!fresh.isEmpty()) {
                cache = fresh;
                lastFetched = System.currentTimeMillis();
                lastError = null;
                log.info("[IPO] Fetched {} IPOs from InvestorGain", fresh.size());
            } else {
                lastError = "InvestorGain returned zero records";
                log.warn("[IPO] {} -- serving stale cache ({} items)", lastError, cache.size());
            }
        } catch (Exception e) {
            lastError = e.getMessage() != null ? e.getMessage().split("\n")[0] : "unknown error";
            log.warn("[IPO] Fetch failed: {} -- serving stale cache ({} items)", lastError, cache.size());
        }
    }

    private List<IpoItem> fetchFromInvestorGain() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        headers.set("Accept", "application/json, text/plain, */*");
        headers.set("Origin", "https://www.investorgain.com");
        headers.set("Referer", "https://www.investorgain.com/");
        HttpEntity<String> entity = new HttpEntity<>(headers);

        LocalDate now = LocalDate.now();
        // InvestorGain's URL bakes in year + a "financial year" style range
        // (e.g. 2026-27); using the current calendar year for both keeps
        // this correct without a hardcoded value that goes stale next year.
        String url = String.format(API_BASE, now.getYear(), now.getYear(), (now.getYear() + 1) % 100);

        ResponseEntity<String> resp = http.exchange(url, HttpMethod.GET, entity, String.class);
        String json = resp.getBody();
        if (json == null || json.isBlank()) return List.of();

        List<IpoItem> items = new ArrayList<>();
        JsonNode rows = JSON.readTree(json).path("reportTableData");
        if (!rows.isArray()) return List.of();
        for (JsonNode row : rows) {
            Map<String, String> r = new LinkedHashMap<>();
            row.properties().forEach(e -> r.put(e.getKey(), e.getValue().isValueNode() ? e.getValue().asText() : e.getValue().toString()));
            IpoItem ipo = parseRecord(r);
            if (ipo != null) items.add(ipo);
        }
        return items;
    }

    /** Fills in GMP from IPOWatch; a failure there only costs the GMP, never the list. */
    private void applyGmp(List<IpoItem> ipos) {
        if (ipos.isEmpty()) return;
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
            headers.set("Accept", "text/html");
            String page = http.exchange(GMP_URL, HttpMethod.GET, new HttpEntity<>(headers), String.class).getBody();
            Map<String, Double> gmps = parseIpoWatchGmp(page);
            int filled = fillGmp(ipos, gmps, "IPOWatch");
            log.info("[IPO] GMP for {} of {} IPOs from IPOWatch ({} listed there)", filled, ipos.size(), gmps.size());
        } catch (Exception e) {
            log.warn("[IPO] GMP fetch from IPOWatch failed: {}", e.getMessage() != null ? e.getMessage().split("\n")[0] : e.toString());
        }
    }

    private static final Pattern FLIGHT_CHUNK = Pattern.compile("self\\.__next_f\\.push\\(\\[1,(\"(?:[^\"\\\\]++|\\\\.)*+\")\\]\\)");

    /**
     * IPO name key → GMP in rupees, from IPOWatch's home page. The page embeds its list as Next.js
     * flight data: JSON strings pushed to {@code self.__next_f}, which joined together hold
     * {@code "initialIpos":[{"name":…,"gmp":6,"gmpDisplay":"₹6.00",…}]}. A GMP shown as "—" is not
     * published yet and is left out, so it reads as unknown rather than zero. Package-private for tests.
     */
    static Map<String, Double> parseIpoWatchGmp(String page) throws Exception {
        Map<String, Double> out = new LinkedHashMap<>();
        if (page == null) return out;
        StringBuilder data = new StringBuilder();
        Matcher m = FLIGHT_CHUNK.matcher(page);
        while (m.find()) data.append(JSON.readValue(m.group(1), String.class));
        String key = "\"initialIpos\":";
        int at = data.indexOf(key);
        if (at < 0) return out;
        JsonNode list;
        try (var parser = JSON.getFactory().createParser(data.substring(at + key.length()))) {
            list = JSON.readTree(parser);
        }
        if (list == null || !list.isArray()) return out;
        for (JsonNode ipo : list) {
            String name = ipo.path("name").asText("");
            String shown = ipo.path("gmpDisplay").asText("");
            JsonNode gmp = ipo.path("gmp");
            if (name.isBlank() || !gmp.isNumber() || !shown.contains("₹")) continue;
            out.put(nameKey(name), gmp.asDouble());
        }
        return out;
    }

    /** Sets GMP (and its % of the price) on IPOs that have none, matched by name. Returns how many. */
    static int fillGmp(List<IpoItem> ipos, Map<String, Double> gmps, String source) {
        int filled = 0;
        for (IpoItem ipo : ipos) {
            if (ipo.getGmp() != null) continue;
            Double gmp = matchByName(gmps, ipo.getCompany());
            if (gmp == null) continue;
            ipo.setGmp(gmp);
            double price = ipo.getPriceMax();
            ipo.setGmpPct(price > 0 ? Math.round((gmp / price) * 1000.0) / 10.0 : null);
            ipo.setGmpSource(source);
            filled++;
        }
        return filled;
    }

    private static final Set<String> NAME_NOISE = Set.of("ipo", "ltd", "limited", "the", "sme", "invit", "reit", "trust");

    /** Lower-case words of a company name without punctuation or words like "Ltd", "IPO" or "InvIT". */
    static String nameKey(String name) {
        if (name == null) return "";
        return Arrays.stream(name.toLowerCase(Locale.ROOT).replace("&", " and ").split("[^a-z0-9]+"))
            .filter(w -> !w.isEmpty() && !NAME_NOISE.contains(w))
            .collect(Collectors.joining(" "));
    }

    /**
     * The value for this company: the same name key, or else the only key that is the other's
     * leading words ("Ecofuel Systems" for "Ecofuel Systems India"). Two such candidates → none,
     * rather than a guess.
     */
    static Double matchByName(Map<String, Double> byKey, String company) {
        String k = nameKey(company);
        if (k.isEmpty()) return null;
        if (byKey.containsKey(k)) return byKey.get(k);
        Double found = null;
        int hits = 0;
        for (var e : byKey.entrySet()) {
            String o = e.getKey();
            if (o.isEmpty()) continue;
            if (o.startsWith(k + " ") || k.startsWith(o + " ")) { found = e.getValue(); hits++; }
        }
        return hits == 1 ? found : null;
    }

    /** One InvestorGain row (column name → raw value, often HTML) as an IPO. Package-private for tests. */
    IpoItem parseRecord(Map<String, String> r) {
        String nameHtml = r.get("~ipo_name");
        if (nameHtml == null || nameHtml.isBlank()) nameHtml = plain(r.get("Name"));
        if (nameHtml == null || nameHtml.isBlank()) return null;

        String category = r.get("~IPO_Category"); // "IPO" or "SME"
        String nameBlock = r.get("Name"); // contains the exchange badge text
        String exchange = "Mainboard";
        if (nameBlock != null) {
            if (nameBlock.contains("NSE SME")) exchange = "NSE SME";
            else if (nameBlock.contains("BSE SME")) exchange = "BSE SME";
            else if ("SME".equals(category)) exchange = "SME";
        }

        Double price = number(plain(column(r, "Price")));
        Double gmp   = gmpValue(column(r, "GMP")); // null when the source shows "--" (no grey market yet)
        Double gmpPct = null;
        if (gmp != null && price != null && price > 0) {
            gmpPct = Math.round((gmp / price) * 1000.0) / 10.0;
        }

        IpoItem ipo = new IpoItem();
        ipo.setCompany(plain(nameHtml));
        ipo.setSymbol(toSymbol(plain(nameHtml)));
        ipo.setPriceMin(price != null ? price : 0);
        ipo.setPriceMax(price != null ? price : 0);
        ipo.setGmp(gmp);
        ipo.setGmpPct(gmpPct);
        // ISO dates — already unambiguous, no year-inference needed unlike
        // the short "D-Mon" display strings elsewhere in this same payload.
        ipo.setOpenDate(r.get("~Srt_Open"));
        ipo.setCloseDate(r.get("~Srt_Close"));
        ipo.setListingDate(r.get("~Str_Listing"));
        Double lot = number(plain(column(r, "Lot")));
        ipo.setLotSize(lot != null ? lot.intValue() : 0);
        ipo.setCategory(category != null ? category : "");
        ipo.setIssueSize(plain(column(r, "IPO Size")));
        ipo.setExchange(exchange);
        String sub = column(r, "Sub");
        ipo.setSubscription(subscriptionTimes(plain(sub != null ? sub : column(r, "Subscription"))));
        ipo.setDetails(details(r));
        // The source's own 1-5 rating, written as that many fire emoji.
        String rating = plain(column(r, "Rating"));
        if (rating == null) rating = r.entrySet().stream().filter(e -> plain(e.getKey()).endsWith("Rating"))
            .map(e -> plain(e.getValue())).findFirst().orElse(null);
        int fires = rating == null ? 0 : rating.split("\uD83D\uDD25", -1).length - 1;
        ipo.setRating(fires > 0 ? fires : null);
        ipo.setSource("InvestorGain");
        return ipo;
    }

    /**
     * The value of the column whose name is {@code name}, or starts with it followed by a space or
     * "(" ("Price (₹)", "IPO Size (₹ in cr)", "GMP(₹)"). The low/high GMP range and the GMP update
     * time are their own columns, never the GMP itself.
     */
    static String column(Map<String, String> r, String name) {
        if (r.containsKey(name)) return r.get(name);
        String want = name.toLowerCase(Locale.ROOT);
        for (var e : r.entrySet()) {
            String k = e.getKey().toLowerCase(Locale.ROOT).trim();
            if (k.startsWith("~") || !k.startsWith(want)) continue;
            String rest = k.substring(want.length());
            if (!(rest.isEmpty() || rest.startsWith(" ") || rest.startsWith("("))) continue;
            if (rest.contains("l/h") || rest.contains("updat")) continue;
            return e.getValue();
        }
        return null;
    }

    /** Every column the source shows (not its internal "~" ones), as plain text, for the IPO's detail view. */
    private Map<String, String> details(Map<String, String> r) {
        Map<String, String> out = new LinkedHashMap<>();
        for (var e : r.entrySet()) {
            String k = e.getKey();
            if (k.startsWith("~") || k.equalsIgnoreCase("Name")) continue;
            String v = plain(e.getValue());
            if (v == null || v.isBlank() || v.equals("--") || v.equals("-")) continue;
            out.put(plain(k), v.length() > 120 ? v.substring(0, 120) + "…" : v);
        }
        return out;
    }

    // ── Status: always computed, never trusted from source text ──
    private String computeStatus(IpoItem ipo, LocalDate today) {
        LocalDate open    = parseIsoDate(ipo.getOpenDate());
        LocalDate close   = parseIsoDate(ipo.getCloseDate());
        LocalDate listing = parseIsoDate(ipo.getListingDate());

        if (listing != null && !today.isBefore(listing)) return "LISTED";
        if (close   != null && today.isAfter(close))      return "CLOSED";
        if (open    != null && close != null
                && !today.isBefore(open) && !today.isAfter(close)) return "OPEN";
        if (open    != null && today.isBefore(open))      return "UPCOMING";
        return "UNKNOWN";
    }

    private LocalDate parseIsoDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return LocalDate.parse(raw.trim()); } catch (DateTimeParseException e) { return null; }
    }

    private String sortKey(IpoItem ipo) {
        int rank = switch (ipo.getStatus()) {
            case "OPEN" -> 0; case "UPCOMING" -> 1; case "CLOSED" -> 2; case "LISTED" -> 3; default -> 4;
        };
        return rank + "_" + (ipo.getOpenDate() != null ? ipo.getOpenDate() : "9999-99-99");
    }

    private Map<String, Object> buildResponse(String statusFilter) {
        List<IpoItem> filtered = cache;
        if (statusFilter != null && !statusFilter.isBlank() && !"ALL".equalsIgnoreCase(statusFilter)) {
            filtered = cache.stream()
                    .filter(i -> statusFilter.equalsIgnoreCase(i.getStatus()))
                    .collect(Collectors.toList());
        }
        boolean stale = System.currentTimeMillis() - lastFetched > 900_000;
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ipos",         filtered);
        resp.put("total",        filtered.size());
        resp.put("lastUpdated",  lastFetched);
        resp.put("stale",        stale);
        if (lastError != null) resp.put("warning", lastError);
        resp.put("gmpDisclaimer", "GMP is unofficial grey-market data, not a regulated figure — for reference only.");
        return resp;
    }

    // ── parsing helpers ────────────────────────────────────────
    private static final Pattern TAGS = Pattern.compile("<[^>]*>");
    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(?:(\\d{1,7})|[xX]([0-9a-fA-F]{1,6}));");
    private static final Pattern FIRST_NUMBER = Pattern.compile("-?\\d[\\d,]*(?:\\.\\d+)?");

    /** HTML cell → plain text: tags dropped, rupee and other entities decoded, spaces collapsed. */
    static String plain(String html) {
        if (html == null) return null;
        String t = TAGS.matcher(html.replace("<br>", " ").replace("<br/>", " ").replace("<br />", " ")).replaceAll("");
        t = t.replace("&#8377;", "₹").replace("&#x20B9;", "₹").replace("&amp;", "&").replace("&nbsp;", " ")
             .replace("&#39;", "'").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">");
        // Numeric entities too: the source writes its rating as fire emoji, "&#128293;".
        t = NUMERIC_ENTITY.matcher(t).replaceAll(m -> {
            try {
                int cp = m.group(1) != null ? Integer.parseInt(m.group(1)) : Integer.parseInt(m.group(2), 16);
                return Matcher.quoteReplacement(new String(Character.toChars(cp)));
            } catch (IllegalArgumentException e) { return Matcher.quoteReplacement(m.group()); }
        });
        return t.replaceAll("\\s+", " ").trim();
    }

    /** The first number in some text ("₹1,234.50 Cr" → 1234.5), or null. */
    static Double number(String text) {
        if (text == null) return null;
        Matcher m = FIRST_NUMBER.matcher(text);
        if (!m.find()) return null;
        try { return Double.parseDouble(m.group().replace(",", "")); } catch (NumberFormatException e) { return null; }
    }

    /**
     * The grey-market premium in rupees from the GMP cell, in any of the forms the source has used:
     * "&#8377;<b>25</b> (19.69%)", "<b>&#8377;25</b>", "₹25 (19.69%)", "25", "-12" or a plain number.
     * "--" (no grey market yet) gives null, never 0.
     */
    static Double gmpValue(String gmpHtml) {
        String t = plain(gmpHtml);
        if (t == null || t.isEmpty()) return null;
        t = t.replace("₹", "").replace("Rs.", "").replace("Rs", "").trim();
        if (t.startsWith("--") || t.startsWith("NA") || t.startsWith("N/A")) return null;
        // The number before any "(x%)" is the premium; a lone percentage is not.
        int paren = t.indexOf('(');
        String head = paren >= 0 ? t.substring(0, paren) : t;
        if (head.contains("%")) return null;
        return number(head);
    }

    /** Times subscribed from the "Sub" cell ("12.34x", "1.5 times"), or null before bidding starts. */
    static Double subscriptionTimes(String text) {
        if (text == null || text.isBlank() || text.startsWith("-")) return null;
        return number(text);
    }

    private String toSymbol(String company) {
        String clean = company.replaceAll("[^A-Za-z ]", "").trim().toUpperCase().replaceAll("\\s+", "");
        return clean.substring(0, Math.min(10, clean.length()));
    }

    private RestTemplate buildRestTemplate() {
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(8000);
        factory.setReadTimeout(10000);
        return new RestTemplate(factory);
    }
}