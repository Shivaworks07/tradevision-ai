package com.tradevision.service.angelone;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Angel One SmartAPI over REST: sign-in, account, holdings, orders and GTT stop-losses for NSE
 * cash (delivery) trades. Routes and headers follow Angel One's official smartapi-python client.
 *
 * Every call returns Angel One's {@code data} field or throws {@link AngelOneException} with
 * Angel One's own message. Nothing here logs or keeps a key, PIN, token or one-time code.
 */
@Component
public class AngelOneClient {

    /** Message used when Angel One can't be reached at all (network failure, not a refusal). */
    public static final String UNREACHABLE = "Could not reach Angel One";

    static final String LOGIN        = "/rest/auth/angelbroking/user/v1/loginByPassword";
    static final String PROFILE      = "/rest/secure/angelbroking/user/v1/getProfile";
    static final String RMS          = "/rest/secure/angelbroking/user/v1/getRMS";
    static final String HOLDINGS     = "/rest/secure/angelbroking/portfolio/v1/getHolding";
    static final String SEARCH_SCRIP = "/rest/secure/angelbroking/order/v1/searchScrip";
    static final String PLACE_ORDER  = "/rest/secure/angelbroking/order/v1/placeOrder";
    static final String ORDER_BOOK   = "/rest/secure/angelbroking/order/v1/getOrderBook";
    static final String POSITIONS    = "/rest/secure/angelbroking/order/v1/getPosition";
    static final String GTT_CREATE   = "/gtt-service/rest/secure/angelbroking/gtt/v1/createRule";
    static final String GTT_CANCEL   = "/gtt-service/rest/secure/angelbroking/gtt/v1/cancelRule";
    /** Read-only GTT lookups, as in the SmartAPI docs and smartapi-python (note: no /gtt-service prefix). */
    static final String GTT_DETAILS  = "/rest/secure/angelbroking/gtt/v1/ruleDetails";
    static final String GTT_LIST     = "/rest/secure/angelbroking/gtt/v1/ruleList";
    static final int GTT_PAGE = 50;
    static final int GTT_MAX_PAGES = 20;
    static final String CANCEL_ORDER = "/rest/secure/angelbroking/order/v1/cancelOrder";
    /** Last traded price (smartapi-python's ltpData: exchange, tradingsymbol, symboltoken). */
    static final String LTP          = "/rest/secure/angelbroking/order/v1/getLtpData";

    /** A signed-in session. The JWT is valid for the trading day. */
    public record Session(String apiKey, String jwtToken, String refreshToken) {}

    /** An NSE equity as Angel One names it, e.g. "SBIN-EQ" with symbol token "3045". */
    public record Scrip(String tradingSymbol, String symbolToken) {}

    private final RestTemplate http;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseUrl;
    private final String clientPublicIp;
    private final String clientLocalIp;
    private final String macAddress;

    @Autowired
    public AngelOneClient(@Value("${app.angelone.base-url:https://apiconnect.angelone.in}") String baseUrl,
                          @Value("${app.angelone.client-public-ip:127.0.0.1}") String clientPublicIp,
                          @Value("${app.angelone.client-local-ip:127.0.0.1}") String clientLocalIp,
                          @Value("${app.angelone.mac-address:00:00:00:00:00:00}") String macAddress) {
        this(defaultRestTemplate(), baseUrl, clientPublicIp, clientLocalIp, macAddress);
    }

    AngelOneClient(RestTemplate http, String baseUrl, String clientPublicIp, String clientLocalIp, String macAddress) {
        this.http = http;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.clientPublicIp = clientPublicIp;
        this.clientLocalIp = clientLocalIp;
        this.macAddress = macAddress;
    }

    RestTemplate restTemplate() { return http; }

    private static RestTemplate defaultRestTemplate() {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(7000);
        f.setReadTimeout(15000);
        return new RestTemplate(f);
    }

    // ── Session ─────────────────────────────────────────────

    /** Signs in with the client code, the account PIN and the current authenticator code. */
    public Session login(String apiKey, String clientCode, String pin, String totp) {
        ObjectNode body = mapper.createObjectNode();
        body.put("clientcode", clientCode);
        body.put("password", pin);
        body.put("totp", totp);
        JsonNode data = call(HttpMethod.POST, LOGIN, apiKey, null, body);
        String jwt = text(data, "jwtToken");
        if (jwt.isEmpty()) throw new AngelOneException("Angel One did not return a session token", "", false);
        return new Session(apiKey, jwt, text(data, "refreshToken"));
    }

    public JsonNode profile(Session s) { return call(HttpMethod.GET, PROFILE, s.apiKey(), s.jwtToken(), null); }

    /** Funds and margins: {@code availablecash}, {@code net}, and so on. */
    public JsonNode funds(Session s) { return call(HttpMethod.GET, RMS, s.apiKey(), s.jwtToken(), null); }

    /** Delivery holdings; an empty array when there are none. */
    public JsonNode holdings(Session s) {
        JsonNode data = call(HttpMethod.GET, HOLDINGS, s.apiKey(), s.jwtToken(), null);
        return data == null || data.isNull() ? mapper.createArrayNode() : data;
    }

    public JsonNode orderBook(Session s) {
        JsonNode data = call(HttpMethod.GET, ORDER_BOOK, s.apiKey(), s.jwtToken(), null);
        return data == null || data.isNull() ? mapper.createArrayNode() : data;
    }

    /** The NSE cash-market listing ("RELIANCE-EQ") for a symbol, if Angel One has one. */
    public Optional<Scrip> findNseEquity(Session s, String symbol) {
        String wanted = symbol.toUpperCase(Locale.ROOT) + "-EQ";
        ObjectNode body = mapper.createObjectNode();
        body.put("exchange", "NSE");
        body.put("searchscrip", symbol.toUpperCase(Locale.ROOT));
        JsonNode data = call(HttpMethod.POST, SEARCH_SCRIP, s.apiKey(), s.jwtToken(), body);
        if (data != null && data.isArray()) {
            for (JsonNode row : data) {
                if (wanted.equalsIgnoreCase(text(row, "tradingsymbol")) && !text(row, "symboltoken").isEmpty()) {
                    return Optional.of(new Scrip(text(row, "tradingsymbol"), text(row, "symboltoken")));
                }
            }
        }
        return Optional.empty();
    }

    // ── Orders ──────────────────────────────────────────────

    /** A market order for delivery (CNC) on NSE. Returns Angel One's order id. */
    /**
     * Places a NORMAL delivery LIMIT order, valid for the day. The bot sends no market orders:
     * under Angel One's SEBI algo rules (April 2026) API orders must not be market or IOC, so a
     * protective limit price is used instead. {@code orderTag} (optional; SmartAPI's documented
     * "ordertag", under 20 characters) comes back in the order book, so an order whose reply was
     * lost can be told apart from any other order.
     */
    public String placeDeliveryLimitOrder(Session s, Scrip scrip, String side, int quantity, BigDecimal price, String orderTag) {
        if (quantity <= 0) throw new IllegalArgumentException("Quantity must be at least 1");
        if (price == null || price.signum() <= 0) throw new IllegalArgumentException("A limit order needs a price");
        if (orderTag != null && !orderTag.matches("^[A-Za-z0-9]{1,19}$")) {
            throw new IllegalArgumentException("An order tag is 1 to 19 letters or digits");
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("variety", "NORMAL");
        body.put("tradingsymbol", scrip.tradingSymbol());
        body.put("symboltoken", scrip.symbolToken());
        body.put("transactiontype", side);
        body.put("exchange", "NSE");
        body.put("ordertype", "LIMIT");
        body.put("producttype", "DELIVERY");
        body.put("duration", "DAY");
        body.put("price", price.toPlainString());
        body.put("squareoff", "0");
        body.put("stoploss", "0");
        body.put("quantity", String.valueOf(quantity));
        if (orderTag != null) body.put("ordertag", orderTag);
        JsonNode data = call(HttpMethod.POST, PLACE_ORDER, s.apiKey(), s.jwtToken(), body);
        String id = text(data, "orderid");
        if (id.isEmpty()) throw new AngelOneException("Angel One did not return an order id", "", false, true);   // it said yes: the order may exist
        return id;
    }

    /**
     * A GTT rule that sells the holding if the price falls to the trigger: the stop-loss stays at
     * Angel One even when this app is down. Valid for a year. Returns the rule id.
     */
    public String createStopLossGtt(Session s, Scrip scrip, int quantity, BigDecimal triggerPrice, BigDecimal limitPrice) {
        ObjectNode body = mapper.createObjectNode();
        body.put("tradingsymbol", scrip.tradingSymbol());
        body.put("symboltoken", scrip.symbolToken());
        body.put("exchange", "NSE");
        body.put("producttype", "DELIVERY");
        body.put("transactiontype", "SELL");
        body.put("price", limitPrice);
        body.put("qty", quantity);
        body.put("disclosedqty", quantity);
        body.put("triggerprice", triggerPrice);
        body.put("timeperiod", 365);
        JsonNode data = call(HttpMethod.POST, GTT_CREATE, s.apiKey(), s.jwtToken(), body);
        String id = text(data, "id");
        if (id.isEmpty()) throw new AngelOneException("Angel One did not return a GTT rule id", "", false, true);   // it said yes: the rule may exist
        return id;
    }

    public void cancelGtt(Session s, String ruleId, String symbolToken) {
        ObjectNode body = mapper.createObjectNode();
        body.put("id", ruleId);
        body.put("symboltoken", symbolToken);
        body.put("exchange", "NSE");
        call(HttpMethod.POST, GTT_CANCEL, s.apiKey(), s.jwtToken(), body);
    }

    /**
     * A GTT rule as Angel One reports it. {@code status} is upper case: NEW and ACTIVE rules wait
     * for their trigger, SENTTOEXCHANGE means the rule fired and its order was sent, CANCELLED is
     * gone. The documented replies carry no rule id, so {@code id} is "" when Angel One sent none.
     */
    public record GttRule(String id, String status, String tradingSymbol, String side, String productType,
                          int quantity, double triggerPrice, double price, String createdDate, String updatedDate) {
        public boolean isWaiting() { return "NEW".equals(status) || "ACTIVE".equals(status); }
        public boolean isFired() { return "SENTTOEXCHANGE".equals(status); }
        public boolean isCancelled() { return "CANCELLED".equals(status); }
    }

    /** One GTT rule by its id. Throws when Angel One gives no readable answer: never guess a rule's state. */
    public GttRule gttRule(Session s, String ruleId) {
        ObjectNode body = mapper.createObjectNode();
        body.put("id", ruleId);
        JsonNode data = call(HttpMethod.POST, GTT_DETAILS, s.apiKey(), s.jwtToken(), body);
        if (data != null && data.isArray()) data = data.path(0);
        GttRule r = gtt(data);
        if (r.status().isEmpty()) throw new AngelOneException("Angel One gave no status for the stop-loss", "", false, true);
        return new GttRule(ruleId, r.status(), r.tradingSymbol(), r.side(), r.productType(), r.quantity(),
            r.triggerPrice(), r.price(), r.createdDate(), r.updatedDate());
    }

    /**
     * Every GTT rule on the account, in any status. All pages are read, because a missing rule is
     * taken to mean "it was never created": an incomplete list throws instead.
     */
    public List<GttRule> gttRules(Session s) {
        List<GttRule> out = new ArrayList<>();
        for (int page = 1; page <= GTT_MAX_PAGES; page++) {
            ObjectNode body = mapper.createObjectNode();
            for (String st : List.of("NEW", "CANCELLED", "ACTIVE", "SENTTOEXCHANGE", "FORALL")) body.withArray("status").add(st);
            body.put("page", page);
            body.put("count", GTT_PAGE);
            JsonNode data = call(HttpMethod.POST, GTT_LIST, s.apiKey(), s.jwtToken(), body);
            int rows = 0;
            if (data != null && data.isArray()) {
                for (JsonNode r : data) { out.add(gtt(r)); rows++; }
            } else if (data != null && data.isObject() && !data.isEmpty()) {
                out.add(gtt(data));   // the docs show a single rule as an object
                rows = 1;
            }
            if (rows < GTT_PAGE) return out;
        }
        throw new AngelOneException("The GTT list is too long to check fully", "", false, true);
    }

    private static GttRule gtt(JsonNode r) {
        return new GttRule(text(r, "id"), text(r, "status").toUpperCase(Locale.ROOT), text(r, "tradingsymbol"),
            text(r, "transactiontype").toUpperCase(Locale.ROOT), text(r, "producttype").toUpperCase(Locale.ROOT),
            r == null ? 0 : r.path("qty").asInt(0), r == null ? 0 : r.path("triggerprice").asDouble(0),
            r == null ? 0 : r.path("price").asDouble(0), text(r, "createddate"), text(r, "updateddate"));
    }

    /** Today's positions; an empty array when there are none. */
    public JsonNode positions(Session s) {
        JsonNode data = call(HttpMethod.GET, POSITIONS, s.apiKey(), s.jwtToken(), null);
        return data == null || data.isNull() ? mapper.createArrayNode() : data;
    }

    /**
     * Shares of one stock held for delivery: settled and T1 holdings plus today's delivery
     * buys. Used to tell whether the GTT stop-loss has already sold a bot position.
     */
    public int heldQuantity(Session s, String tradingSymbol) {
        int held = 0;
        for (JsonNode h : holdings(s)) {
            if (tradingSymbol.equalsIgnoreCase(text(h, "tradingsymbol"))) {
                held += h.path("quantity").asInt(0) + h.path("t1quantity").asInt(0);
            }
        }
        for (JsonNode p : positions(s)) {
            if (tradingSymbol.equalsIgnoreCase(text(p, "tradingsymbol"))
                    && "DELIVERY".equalsIgnoreCase(text(p, "producttype"))) {
                held += p.path("netqty").asInt(0);
            }
        }
        return Math.max(0, held);
    }

    /**
     * Today's order book, parsed. Field names follow Angel One's official SDKs (smartapigo's
     * {@code Order}: orderid, status, filledshares, unfilledshares, averageprice, text, ...).
     */
    public List<OrderInfo> orders(Session s) {
        List<OrderInfo> out = new ArrayList<>();
        for (JsonNode o : orderBook(s)) {
            out.add(new OrderInfo(text(o, "orderid"), text(o, "status").toLowerCase(Locale.ROOT),
                text(o, "tradingsymbol"), text(o, "transactiontype").toUpperCase(Locale.ROOT),
                text(o, "producttype").toUpperCase(Locale.ROOT), text(o, "ordertype").toUpperCase(Locale.ROOT),
                o.path("quantity").asInt(0), o.path("filledshares").asInt(0), o.path("unfilledshares").asInt(0),
                o.path("averageprice").asDouble(0), text(o, "text"), text(o, "variety"), text(o, "ordertag"),
                o.path("price").asDouble(0)));
        }
        return out;
    }

    /** One order from the order book, or null when it is not there. */
    public OrderInfo orderStatus(Session s, String orderId) {
        for (OrderInfo o : orders(s)) {
            if (orderId.equals(o.orderId())) return o;
        }
        return null;
    }

    /**
     * One order-book row. {@code status} is Angel One's, lower case: "complete", "rejected" and
     * "cancelled" are final; anything else ("open", "pending", "trigger pending", "validation
     * pending", ...) means the order may still fill.
     */
    public record OrderInfo(String orderId, String status, String tradingSymbol, String side, String productType,
                            String orderType, int quantity, int filledShares, int unfilledShares,
                            double averagePrice, String reason, String variety, String orderTag,
                            double limitPrice) {
        public boolean isFinal() {
            return "complete".equals(status) || "rejected".equals(status) || "cancelled".equals(status);
        }
        /** Shares that filled. A "complete" order with no filledshares field filled in full. */
        public int filled() {
            if (filledShares > 0) return filledShares;
            return "complete".equals(status) ? quantity : 0;
        }
    }

    /**
     * Angel One's last traded price for an NSE listing, or 0 when Angel One gave none. The live
     * bot decides its stops, targets and order sizes on this rather than a third-party feed.
     */
    public double ltp(Session s, String tradingSymbol, String symbolToken) {
        ObjectNode body = mapper.createObjectNode();
        body.put("exchange", "NSE");
        body.put("tradingsymbol", tradingSymbol);
        body.put("symboltoken", symbolToken);
        JsonNode data = call(HttpMethod.POST, LTP, s.apiKey(), s.jwtToken(), body);
        double ltp = data == null ? 0 : data.path("ltp").asDouble(0);
        return Double.isFinite(ltp) && ltp > 0 ? ltp : 0;
    }

    /** Cancels an order that has not fully filled yet. */
    public void cancelOrder(Session s, String variety, String orderId) {
        ObjectNode body = mapper.createObjectNode();
        body.put("variety", variety == null || variety.isBlank() ? "NORMAL" : variety);
        body.put("orderid", orderId);
        call(HttpMethod.POST, CANCEL_ORDER, s.apiKey(), s.jwtToken(), body);
    }

    /** Quantity held (delivery) per Angel One trading symbol. */
    public List<Holding> holdingList(Session s) {
        List<Holding> out = new ArrayList<>();
        for (JsonNode h : holdings(s)) {
            out.add(new Holding(text(h, "tradingsymbol"), text(h, "symboltoken"),
                h.path("quantity").asInt(0), h.path("averageprice").asDouble(0), h.path("ltp").asDouble(0)));
        }
        return out;
    }

    public record Holding(String tradingSymbol, String symbolToken, int quantity, double averagePrice, double ltp) {}

    // ── HTTP ────────────────────────────────────────────────

    private JsonNode call(HttpMethod method, String path, String apiKey, String jwt, JsonNode body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setAccept(List.of(MediaType.APPLICATION_JSON));
        h.set("X-UserType", "USER");
        h.set("X-SourceID", "WEB");
        h.set("X-ClientLocalIP", clientLocalIp);
        h.set("X-ClientPublicIP", clientPublicIp);
        h.set("X-MACAddress", macAddress);
        h.set("X-PrivateKey", apiKey);
        if (jwt != null) h.setBearerAuth(jwt);
        String raw;
        try {
            ResponseEntity<String> resp = http.exchange(baseUrl + path, method,
                new HttpEntity<>(body == null ? null : body.toString(), h), String.class);
            raw = resp.getBody();
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            JsonNode err = parse(e.getResponseBodyAsString());
            String msg = err == null ? "" : text(err, "message");
            String code = err == null ? "" : text(err, "errorcode");
            boolean session = status == 401 || status == 403 || isSessionError(code);
            // A 5xx says nothing about whether the request was carried out.
            boolean unknown = status >= 500;
            throw new AngelOneException(msg.isEmpty() ? "Angel One returned HTTP " + status : msg, code, session, unknown);
        } catch (ResourceAccessException e) {
            // Timed out or the connection dropped: the request may still have been carried out.
            throw new AngelOneException(UNREACHABLE, "", false, true);
        }
        JsonNode json = parse(raw);
        if (json == null) throw new AngelOneException("Angel One sent an unreadable reply", "", false, true);
        if (!json.path("status").asBoolean(false) && !json.path("success").asBoolean(false)) {
            String code = text(json, "errorcode");
            String msg = text(json, "message");
            throw new AngelOneException(msg.isEmpty() ? "Angel One refused the request" : msg, code, isSessionError(code));
        }
        return json.path("data");
    }

    /** AG8001-AG8003: invalid or expired token; sign in again. */
    static boolean isSessionError(String code) {
        return code != null && code.startsWith("AG800");
    }

    private JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return mapper.readTree(raw); } catch (Exception e) { return null; }
    }

    private static String text(JsonNode n, String field) {
        if (n == null) return "";
        JsonNode v = n.path(field);
        return v.isMissingNode() || v.isNull() ? "" : v.asText("");
    }
}
