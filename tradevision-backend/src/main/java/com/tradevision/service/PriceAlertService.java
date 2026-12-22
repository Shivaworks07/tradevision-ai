package com.tradevision.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradevision.model.PriceAlert;
import com.tradevision.repository.PriceAlertRepository;
import com.tradevision.service.push.WebPushService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Price alerts a user sets ("tell me when BTC goes below $90,000"). Every 30 seconds the active
 * alerts are checked against Binance's prices for coins and, while NSE is open, Yahoo's for
 * stocks. An alert that is reached fires once: it is switched off atomically (so two checks can
 * never both fire it), and the user gets a push alert on their devices; the app shows it in the
 * bell the next time it polls.
 */
@Service
public class PriceAlertService {

    private static final Logger log = LoggerFactory.getLogger(PriceAlertService.class);
    static final int MAX_ACTIVE_PER_USER = 50;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Pattern STOCK_SYMBOL = Pattern.compile("^\\^?[A-Z0-9&_-]{1,20}(\\.BO)?$");
    private static final Pattern CRYPTO_PAIR = Pattern.compile("^[A-Z0-9]{1,20}USDT$");
    /** Stocks are read at most this often: their prices come from Yahoo, which limits callers. */
    private static final Duration STOCK_EVERY = Duration.ofSeconds(60);

    /** Where prices come from; swapped for a fake in tests. */
    interface Prices {
        /** Last price per Binance pair; pairs Binance doesn't know are left out. */
        Map<String, Double> crypto(Collection<String> pairs);
        Optional<Double> stock(String symbol);
    }

    public record CreateRequest(String market, String symbol, String name, String condition, Double price, String note) {}

    private final PriceAlertRepository alerts;
    private final MongoTemplate mongo;
    private final WebPushService push;
    private final Clock clock;
    Prices prices;
    private Instant lastStockCheck = Instant.EPOCH;

    @Autowired
    public PriceAlertService(PriceAlertRepository alerts, MongoTemplate mongo, WebPushService push, StockQuoteService quotes,
                             @Value("${app.price-alerts.binance-url:https://api.binance.com}") String binanceUrl) {
        this(alerts, mongo, push, new LivePrices(quotes, binanceUrl), Clock.systemUTC());
    }

    PriceAlertService(PriceAlertRepository alerts, MongoTemplate mongo, WebPushService push, Prices prices, Clock clock) {
        this.alerts = alerts;
        this.mongo = mongo;
        this.push = push;
        this.prices = prices;
        this.clock = clock;
    }

    public List<PriceAlert> list(String userId) {
        return alerts.findTop100ByUserIdOrderByCreatedAtDesc(userId);
    }

    /**
     * Saves a new alert after checking the symbol has a price now. An alert whose level is
     * already reached is refused with the current price, since it would fire at once.
     */
    public PriceAlert create(String userId, CreateRequest r) {
        if (r == null) throw new IllegalArgumentException("Missing alert.");
        String market = upper(r.market());
        if (!PriceAlert.STOCK.equals(market) && !PriceAlert.CRYPTO.equals(market)) throw new IllegalArgumentException("Choose stocks or crypto.");
        String condition = upper(r.condition());
        if (!PriceAlert.ABOVE.equals(condition) && !PriceAlert.BELOW.equals(condition)) throw new IllegalArgumentException("Choose above or below.");
        if (r.price() == null || !Double.isFinite(r.price()) || r.price() <= 0 || r.price() > 1e9) throw new IllegalArgumentException("Enter a price above zero.");
        String symbol = upper(r.symbol());
        if (PriceAlert.CRYPTO.equals(market) && !symbol.endsWith("USDT")) symbol = symbol + "USDT";
        if (PriceAlert.STOCK.equals(market)) symbol = symbol.replaceAll("\\.NS$", "");
        if (!(PriceAlert.STOCK.equals(market) ? STOCK_SYMBOL : CRYPTO_PAIR).matcher(symbol).matches()) throw new IllegalArgumentException("Unknown symbol.");
        if (alerts.countByUserIdAndActiveTrue(userId) >= MAX_ACTIVE_PER_USER) {
            throw new IllegalArgumentException("You have " + MAX_ACTIVE_PER_USER + " alerts on. Delete one to add another.");
        }

        Double now = currentPrice(market, symbol)
            .orElseThrow(() -> new IllegalArgumentException("Couldn't get a price for this symbol right now. Try again in a minute."));
        boolean reached = PriceAlert.ABOVE.equals(condition) ? now >= r.price() : now <= r.price();
        if (reached) {
            throw new IllegalArgumentException("It's already " + (PriceAlert.ABOVE.equals(condition) ? "above" : "below")
                + " that: the price is " + money(market, now) + " now.");
        }

        PriceAlert a = new PriceAlert();
        a.setUserId(userId);
        a.setMarket(market);
        a.setSymbol(symbol);
        a.setName(clean(r.name(), 60, PriceAlert.CRYPTO.equals(market) ? symbol.replaceAll("USDT$", "") : symbol));
        a.setCondition(condition);
        a.setPrice(r.price());
        a.setNote(clean(r.note(), 120, null));
        a.setPriceAtCreate(now);
        a.setActive(true);
        a.setCreatedAt(clock.instant());
        return alerts.save(a);
    }

    public boolean delete(String userId, String id) {
        return alerts.findByIdAndUserId(id, userId).map(a -> { alerts.delete(a); return true; }).orElse(false);
    }

    private Optional<Double> currentPrice(String market, String symbol) {
        if (PriceAlert.CRYPTO.equals(market)) return Optional.ofNullable(prices.crypto(List.of(symbol)).get(symbol));
        return prices.stock(symbol);
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 60_000, scheduler = "maintenanceScheduler")
    public void scheduledCheck() {
        try { check(); } catch (Exception e) { log.warn("[ALERTS] Check failed: {}", e.getMessage()); }
    }

    /** Checks every active alert once; returns how many fired. */
    int check() {
        List<PriceAlert> active = alerts.findByActiveTrue();
        if (active.isEmpty()) return 0;
        Map<String, List<PriceAlert>> byMarket = active.stream().collect(Collectors.groupingBy(PriceAlert::getMarket));
        int fired = 0;

        List<PriceAlert> coins = byMarket.getOrDefault(PriceAlert.CRYPTO, List.of());
        if (!coins.isEmpty()) {
            Map<String, Double> last = prices.crypto(coins.stream().map(PriceAlert::getSymbol).collect(Collectors.toCollection(TreeSet::new)));
            for (PriceAlert a : coins) fired += fireIfReached(a, last.get(a.getSymbol())) ? 1 : 0;
        }

        List<PriceAlert> stocks = byMarket.getOrDefault(PriceAlert.STOCK, List.of());
        Instant now = clock.instant();
        if (!stocks.isEmpty() && nseOpen(now) && Duration.between(lastStockCheck, now).compareTo(STOCK_EVERY) >= 0) {
            lastStockCheck = now;
            Map<String, Optional<Double>> last = new HashMap<>();
            for (PriceAlert a : stocks) {
                Double p = last.computeIfAbsent(a.getSymbol(), prices::stock).orElse(null);
                fired += fireIfReached(a, p) ? 1 : 0;
            }
        }
        return fired;
    }

    /** NSE's regular session, 9:15 to 15:30 IST on weekdays. On a holiday prices don't move, so nothing fires. */
    static boolean nseOpen(Instant t) {
        ZonedDateTime z = t.atZone(IST);
        if (z.getDayOfWeek() == DayOfWeek.SATURDAY || z.getDayOfWeek() == DayOfWeek.SUNDAY) return false;
        LocalTime lt = z.toLocalTime();
        return !lt.isBefore(LocalTime.of(9, 15)) && !lt.isAfter(LocalTime.of(15, 30));
    }

    private boolean fireIfReached(PriceAlert a, Double price) {
        if (price == null || price <= 0) return false;
        boolean reached = PriceAlert.ABOVE.equals(a.getCondition()) ? price >= a.getPrice() : price <= a.getPrice();
        if (!reached) return false;
        // Only the check that switches it off fires it.
        PriceAlert won = mongo.findAndModify(
            Query.query(Criteria.where("_id").is(a.getId()).and("active").is(true)),
            new Update().set("active", false).set("triggeredAt", clock.instant()).set("triggeredPrice", price),
            FindAndModifyOptions.options().returnNew(true), PriceAlert.class);
        if (won == null) return false;
        String dir = PriceAlert.ABOVE.equals(a.getCondition()) ? "above" : "below";
        String title = "🔔 " + a.getName() + " is " + dir + " " + money(a.getMarket(), a.getPrice());
        String body = "Now " + money(a.getMarket(), price) + (a.getNote() != null ? " · " + a.getNote() : "") + ". Tap to open.";
        String url = PriceAlert.CRYPTO.equals(a.getMarket())
            ? "/app/crypto?coin=" + a.getSymbol().replaceAll("USDT$", "")
            : "/app/stocks?open=" + URLEncoder.encode(a.getSymbol(), StandardCharsets.UTF_8);
        try { push.sendToUser(a.getUserId(), title, body, url, "price-" + a.getId()); }
        catch (RuntimeException e) { log.warn("[ALERTS] Push for alert {} failed: {}", a.getId(), e.getMessage()); }
        log.info("[ALERTS] {} {} {} reached at {}", a.getSymbol(), dir, a.getPrice(), price);
        return true;
    }

    static String money(String market, double v) {
        String sym = PriceAlert.CRYPTO.equals(market) ? "$" : "₹";
        int decimals = v >= 100 ? 2 : v >= 1 ? 4 : 8;
        String s = String.format(Locale.ENGLISH, "%,." + decimals + "f", v);
        if (s.contains(".")) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return sym + s;
    }

    private static String upper(String s) { return s == null ? "" : s.trim().toUpperCase(Locale.ROOT); }

    private static String clean(String s, int max, String fallback) {
        if (s == null || s.isBlank()) return fallback;
        String t = s.replaceAll("[\\p{Cntrl}<>]", "").trim();
        return t.isEmpty() ? fallback : t.length() <= max ? t : t.substring(0, max);
    }

    /** Binance's public ticker for coins; Yahoo through StockQuoteService (and its rate guard) for stocks. */
    static final class LivePrices implements Prices {
        private static final ObjectMapper JSON = new ObjectMapper();
        private final StockQuoteService quotes;
        private final RestTemplate http;
        private final String binanceUrl;

        LivePrices(StockQuoteService quotes, String binanceUrl) {
            this.quotes = quotes;
            this.binanceUrl = binanceUrl.replaceAll("/+$", "");
            SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
            f.setConnectTimeout(5000);
            f.setReadTimeout(10000);
            this.http = new RestTemplate(f);
        }

        @Override
        public Map<String, Double> crypto(Collection<String> pairs) {
            Map<String, Double> out = new HashMap<>();
            if (pairs.isEmpty()) return out;
            try {
                out.putAll(fetch(pairs));
            } catch (Exception e) {
                // Binance refuses the whole batch when one pair is unknown (delisted): ask one by one.
                for (String p : pairs) {
                    try { out.putAll(fetch(List.of(p))); } catch (Exception ignored) { /* unknown pair */ }
                }
            }
            return out;
        }

        private Map<String, Double> fetch(Collection<String> pairs) throws Exception {
            String list = pairs.stream().map(p -> "\"" + p + "\"").collect(Collectors.joining(",", "[", "]"));
            URI uri = URI.create(binanceUrl + "/api/v3/ticker/price?symbols=" + URLEncoder.encode(list, StandardCharsets.UTF_8));
            JsonNode rows = JSON.readTree(http.getForObject(uri, String.class));
            Map<String, Double> out = new HashMap<>();
            for (JsonNode r : rows) out.put(r.path("symbol").asText(), r.path("price").asDouble());
            return out;
        }

        @Override
        public Optional<Double> stock(String symbol) {
            String yahoo = symbol.startsWith("^") || symbol.contains(".") ? symbol : symbol + ".NS";
            return quotes.daily(yahoo, "5d", symbol).map(StockQuoteService.Quote::price).filter(p -> p > 0);
        }
    }
}
