package com.tradevision.integration;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A minimal in-process Binance spot API: market orders fill at once at {@link #PRICE}, OCOs rest.
 * A test can make the next order or OCO request lose its reply, with or without the exchange
 * having acted on it.
 */
class FakeBinance implements AutoCloseable {

    static final String PRICE = "50000.00";
    /** Longer than the adapter's 8s read timeout. */
    private static final long LOST_REPLY_MILLIS = 9_500;

    enum Fault { NONE, REPLY_LOST, REQUEST_LOST, REFUSED }

    volatile Fault nextOrderFault = Fault.NONE;
    volatile Fault nextOcoFault = Fault.NONE;
    /** Added to every reply, to stand in for the round trip to the real exchange. */
    volatile long latencyMillis = 0;
    final AtomicLong requests = new AtomicLong();

    /** Every order or OCO placement request received, whatever happened to it. */
    final List<String> orderPosts = new CopyOnWriteArrayList<>();
    final List<String> ocoPosts = new CopyOnWriteArrayList<>();
    final Map<String, Map<String, String>> orders = new ConcurrentHashMap<>();
    final Map<String, Map<String, String>> ocos = new ConcurrentHashMap<>();

    private final AtomicLong ids = new AtomicLong(1000);
    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    FakeBinance() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void reset() {
        orderPosts.clear();
        ocoPosts.clear();
        orders.clear();
        ocos.clear();
        nextOrderFault = Fault.NONE;
        nextOcoFault = Fault.NONE;
    }

    /** A market order the exchange has filled, as if placed before the test began. */
    String fill(String clientOrderId, String side, String quantity) {
        String id = String.valueOf(ids.incrementAndGet());
        orders.put(id, new HashMap<>(Map.of("orderId", id, "clientOrderId", clientOrderId, "side", side,
            "type", "MARKET", "status", "FILLED", "origQty", quantity, "executedQty", quantity)));
        return id;
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        Map<String, String> q = query(exchange.getRequestURI().getRawQuery());
        try {
            requests.incrementAndGet();
            if (latencyMillis > 0) Thread.sleep(latencyMillis);
            switch (method + " " + path) {
                case "GET /api/v3/time" -> reply(exchange, 200, "{\"serverTime\":" + System.currentTimeMillis() + "}");
                case "GET /api/v3/exchangeInfo" -> reply(exchange, 200, "{\"symbols\":[{\"symbol\":\"BTCUSDT\",\"baseAsset\":\"BTC\","
                    + "\"quoteAsset\":\"USDT\",\"filters\":[{\"filterType\":\"PRICE_FILTER\",\"tickSize\":\"0.01\"},"
                    + "{\"filterType\":\"LOT_SIZE\",\"stepSize\":\"0.00001\",\"minQty\":\"0.00001\"},"
                    + "{\"filterType\":\"NOTIONAL\",\"minNotional\":\"5\"}]}]}");
                case "GET /api/v3/ticker/price" -> reply(exchange, 200, "{\"symbol\":\"BTCUSDT\",\"price\":\"" + PRICE + "\"}");
                case "GET /api/v3/account" -> reply(exchange, 200, "{\"canTrade\":true,\"canWithdraw\":false,\"balances\":["
                    + "{\"asset\":\"USDT\",\"free\":\"10000\",\"locked\":\"0\"},{\"asset\":\"BTC\",\"free\":\"0.001\",\"locked\":\"0\"}]}");
                case "GET /api/v3/openOrders" -> reply(exchange, 200, "[]");
                case "POST /api/v3/order" -> placeOrder(exchange, q);
                case "GET /api/v3/order" -> {
                    var order = find(orders, q.get("orderId"), "clientOrderId", q.get("origClientOrderId"));
                    if (order == null) reply(exchange, 400, "{\"code\":-2013,\"msg\":\"Order does not exist.\"}");
                    else reply(exchange, 200, orderJson(order));
                }
                case "GET /api/v3/myTrades" -> {
                    var order = orders.get(q.get("orderId"));
                    reply(exchange, 200, order == null ? "[]" : "[{\"id\":" + order.get("orderId") + ",\"price\":\"" + PRICE
                        + "\",\"qty\":\"" + order.get("executedQty") + "\",\"commission\":\"0\",\"commissionAsset\":\"BNB\",\"time\":"
                        + System.currentTimeMillis() + "}]");
                }
                case "POST /api/v3/orderList/oco" -> placeOco(exchange, q);
                case "GET /api/v3/orderList" -> {
                    var oco = find(ocos, q.get("orderListId"), "listClientOrderId", q.get("origClientOrderId"));
                    if (oco == null) reply(exchange, 400, "{\"code\":-2018,\"msg\":\"Order list does not exist.\"}");
                    else reply(exchange, 200, ocoJson(oco));
                }
                default -> {
                    System.out.println("FakeBinance has no handler for " + method + " " + path);
                    reply(exchange, 404, "{\"code\":-1,\"msg\":\"not simulated\"}");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void placeOrder(HttpExchange exchange, Map<String, String> q) throws IOException, InterruptedException {
        orderPosts.add(q.get("newClientOrderId"));
        Fault fault = nextOrderFault;
        nextOrderFault = Fault.NONE;
        String id = fault == Fault.REQUEST_LOST ? null : fill(q.get("newClientOrderId"), q.get("side"), q.get("quantity"));
        if (fault != Fault.NONE) Thread.sleep(LOST_REPLY_MILLIS);
        if (id != null) reply(exchange, 200, orderJson(orders.get(id)));
        else exchange.close();
    }

    private void placeOco(HttpExchange exchange, Map<String, String> q) throws IOException, InterruptedException {
        ocoPosts.add(q.get("listClientOrderId"));
        Fault fault = nextOcoFault;
        nextOcoFault = Fault.NONE;
        if (fault == Fault.REFUSED) {
            reply(exchange, 400, "{\"code\":-2010,\"msg\":\"Account has insufficient balance for requested action.\"}");
            return;
        }
        String listId = null;
        if (fault != Fault.REQUEST_LOST) {
            listId = String.valueOf(ids.incrementAndGet());
            List<String> legs = new ArrayList<>();
            for (String type : List.of("LIMIT_MAKER", "STOP_LOSS_LIMIT")) {
                String legId = String.valueOf(ids.incrementAndGet());
                orders.put(legId, new HashMap<>(Map.of("orderId", legId, "clientOrderId", "leg-" + legId, "side", "SELL",
                    "type", type, "status", "NEW", "origQty", q.get("quantity"), "executedQty", "0")));
                legs.add(legId);
            }
            ocos.put(listId, Map.of("orderListId", listId, "listClientOrderId", q.getOrDefault("listClientOrderId", ""),
                "legs", String.join(",", legs)));
        }
        if (fault != Fault.NONE) Thread.sleep(LOST_REPLY_MILLIS);
        if (listId != null) reply(exchange, 200, ocoJson(ocos.get(listId)));
        else exchange.close();
    }

    private static Map<String, String> find(Map<String, Map<String, String>> all, String id, String clientKey, String clientId) {
        if (id != null) return all.get(id);
        return all.values().stream().filter(v -> v.get(clientKey).equals(clientId)).findFirst().orElse(null);
    }

    private static String orderJson(Map<String, String> o) {
        String quote = new BigDecimal(o.get("executedQty")).multiply(new BigDecimal(PRICE)).toPlainString();
        return "{\"symbol\":\"BTCUSDT\",\"orderId\":" + o.get("orderId") + ",\"clientOrderId\":\"" + o.get("clientOrderId")
            + "\",\"side\":\"" + o.get("side") + "\",\"type\":\"" + o.get("type") + "\",\"status\":\"" + o.get("status")
            + "\",\"origQty\":\"" + o.get("origQty") + "\",\"executedQty\":\"" + o.get("executedQty")
            + "\",\"cummulativeQuoteQty\":\"" + quote + "\"}";
    }

    private static String ocoJson(Map<String, String> oco) {
        StringJoiner legs = new StringJoiner(",", "[", "]");
        for (String leg : oco.get("legs").split(",")) legs.add("{\"symbol\":\"BTCUSDT\",\"orderId\":" + leg + "}");
        return "{\"symbol\":\"BTCUSDT\",\"orderListId\":" + oco.get("orderListId") + ",\"listClientOrderId\":\""
            + oco.get("listClientOrderId") + "\",\"listStatusType\":\"EXEC_STARTED\",\"listOrderStatus\":\"EXECUTING\",\"orders\":" + legs + "}";
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> result = new HashMap<>();
        if (raw == null) return result;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) result.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return result;
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
