package com.tradevision.service.angelone;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AngelOneClientTest {

    private static final String BASE = "https://angel.test";
    private MockRestServiceServer server;
    private AngelOneClient client;
    private final AngelOneClient.Session session = new AngelOneClient.Session("key-1", "jwt-1", "refresh-1");

    @BeforeEach
    void setUp() {
        RestTemplate rt = new RestTemplate();
        server = MockRestServiceServer.bindTo(rt).build();
        client = new AngelOneClient(rt, BASE + "/", "203.0.113.7", "10.0.0.2", "aa:bb:cc:dd:ee:ff");
    }

    private static String ok(String data) {
        return "{\"status\":true,\"message\":\"SUCCESS\",\"errorcode\":\"\",\"data\":" + data + "}";
    }

    @Test
    void signsInWithTheClientCodePinAndOneTimeCode() {
        server.expect(requestTo(BASE + AngelOneClient.LOGIN))
            .andExpect(method(HttpMethod.POST))
            .andExpect(header("X-PrivateKey", "key-1"))
            .andExpect(header("X-UserType", "USER"))
            .andExpect(header("X-SourceID", "WEB"))
            .andExpect(header("X-ClientPublicIP", "203.0.113.7"))
            .andExpect(jsonPath("$.clientcode").value("A123"))
            .andExpect(jsonPath("$.password").value("1234"))
            .andExpect(jsonPath("$.totp").value("654321"))
            .andRespond(withSuccess(ok("{\"jwtToken\":\"jwt-9\",\"refreshToken\":\"r-9\",\"feedToken\":\"f\"}"),
                MediaType.APPLICATION_JSON));

        AngelOneClient.Session s = client.login("key-1", "A123", "1234", "654321");

        assertThat(s.jwtToken()).isEqualTo("jwt-9");
        assertThat(s.refreshToken()).isEqualTo("r-9");
        server.verify();
    }

    @Test
    void aRefusedSignInCarriesAngelOnesMessage() {
        server.expect(requestTo(BASE + AngelOneClient.LOGIN))
            .andRespond(withSuccess("{\"status\":false,\"message\":\"Invalid totp\",\"errorcode\":\"AB1050\",\"data\":null}",
                MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.login("key-1", "A123", "1234", "000000"))
            .isInstanceOf(AngelOneException.class)
            .hasMessage("Invalid totp")
            .satisfies(e -> assertThat(((AngelOneException) e).isSessionExpired()).isFalse());
    }

    @Test
    void anExpiredTokenIsReportedAsASessionError() {
        server.expect(requestTo(BASE + AngelOneClient.RMS))
            .andExpect(header("Authorization", "Bearer jwt-1"))
            .andRespond(withSuccess("{\"status\":false,\"message\":\"Invalid Token\",\"errorcode\":\"AG8001\"}",
                MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.funds(session))
            .isInstanceOfSatisfying(AngelOneException.class, e -> assertThat(e.isSessionExpired()).isTrue());

        server.reset();
        server.expect(requestTo(BASE + AngelOneClient.RMS)).andRespond(withStatus(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> client.funds(session))
            .isInstanceOfSatisfying(AngelOneException.class, e -> assertThat(e.isSessionExpired()).isTrue());
    }

    @Test
    void findsTheNseCashListingAmongSearchResults() {
        server.expect(requestTo(BASE + AngelOneClient.SEARCH_SCRIP))
            .andExpect(jsonPath("$.exchange").value("NSE"))
            .andExpect(jsonPath("$.searchscrip").value("SBIN"))
            .andRespond(withSuccess(ok("[{\"exchange\":\"NSE\",\"tradingsymbol\":\"SBIN-BL\",\"symboltoken\":\"1\"},"
                + "{\"exchange\":\"NSE\",\"tradingsymbol\":\"SBIN-EQ\",\"symboltoken\":\"3045\"}]"), MediaType.APPLICATION_JSON));

        assertThat(client.findNseEquity(session, "sbin")).contains(new AngelOneClient.Scrip("SBIN-EQ", "3045"));
    }

    @Test
    void placesADeliveryLimitOrderValidForTheDay() {
        server.expect(requestTo(BASE + AngelOneClient.PLACE_ORDER))
            .andExpect(method(HttpMethod.POST))
            .andExpect(jsonPath("$.variety").value("NORMAL"))
            .andExpect(jsonPath("$.tradingsymbol").value("SBIN-EQ"))
            .andExpect(jsonPath("$.symboltoken").value("3045"))
            .andExpect(jsonPath("$.transactiontype").value("BUY"))
            .andExpect(jsonPath("$.ordertype").value("LIMIT"))
            .andExpect(jsonPath("$.price").value("804.55"))
            .andExpect(jsonPath("$.duration").value("DAY"))
            .andExpect(jsonPath("$.ordertag").value("TVBabc123"))
            .andExpect(jsonPath("$.producttype").value("DELIVERY"))
            .andExpect(jsonPath("$.quantity").value("3"))
            .andRespond(withSuccess(ok("{\"orderid\":\"240101000123\"}"), MediaType.APPLICATION_JSON));

        String id = client.placeDeliveryLimitOrder(session, new AngelOneClient.Scrip("SBIN-EQ", "3045"), "BUY", 3, new BigDecimal("804.55"), "TVBabc123");
        assertThat(id).isEqualTo("240101000123");
        assertThatThrownBy(() -> client.placeDeliveryLimitOrder(session, new AngelOneClient.Scrip("SBIN-EQ", "3045"), "BUY", 0, BigDecimal.TEN, null))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void createsAGttStopLossThatSellsTheHolding() {
        server.expect(requestTo(BASE + AngelOneClient.GTT_CREATE))
            .andExpect(jsonPath("$.transactiontype").value("SELL"))
            .andExpect(jsonPath("$.producttype").value("DELIVERY"))
            .andExpect(jsonPath("$.qty").value(3))
            .andExpect(jsonPath("$.triggerprice").value(780.5))
            .andExpect(jsonPath("$.price").value(772.7))
            .andExpect(jsonPath("$.timeperiod").value(365))
            .andRespond(withSuccess(ok("{\"id\":\"77\"}"), MediaType.APPLICATION_JSON));

        String id = client.createStopLossGtt(session, new AngelOneClient.Scrip("SBIN-EQ", "3045"), 3,
            new BigDecimal("780.5"), new BigDecimal("772.7"));
        assertThat(id).isEqualTo("77");
        server.verify();
    }

    @Test
    void readsHoldings() {
        server.expect(requestTo(BASE + AngelOneClient.HOLDINGS))
            .andRespond(withSuccess(ok("[{\"tradingsymbol\":\"SBIN-EQ\",\"symboltoken\":\"3045\",\"quantity\":3,"
                + "\"averageprice\":801.2,\"ltp\":812.4}]"), MediaType.APPLICATION_JSON));
        assertThat(client.holdingList(session))
            .containsExactly(new AngelOneClient.Holding("SBIN-EQ", "3045", 3, 801.2, 812.4));

        server.reset();
        server.expect(requestTo(BASE + AngelOneClient.HOLDINGS))
            .andRespond(withSuccess(ok("null"), MediaType.APPLICATION_JSON));
        assertThat(client.holdingList(session)).isEmpty();
    }

    @Test
    void anUnreachableOrUnreadableReplyIsAnAngelOneError() {
        server.expect(requestTo(BASE + AngelOneClient.ORDER_BOOK))
            .andRespond(withSuccess("<html>gateway</html>", MediaType.TEXT_HTML));
        assertThatThrownBy(() -> client.orderBook(session))
            .isInstanceOfSatisfying(AngelOneException.class, e -> assertThat(e.isOutcomeUnknown()).isTrue());
    }

    @Test
    void aServerErrorOrTimeoutLeavesTheOrderOutcomeUnknown() {
        server.expect(requestTo(BASE + AngelOneClient.PLACE_ORDER)).andRespond(withStatus(HttpStatus.BAD_GATEWAY));
        assertThatThrownBy(() -> client.placeDeliveryLimitOrder(session, new AngelOneClient.Scrip("SBIN-EQ", "3045"), "BUY", 3, BigDecimal.TEN, null))
            .isInstanceOfSatisfying(AngelOneException.class, e -> assertThat(e.isOutcomeUnknown()).isTrue());

        server.reset();
        server.expect(requestTo(BASE + AngelOneClient.PLACE_ORDER))
            .andRespond(r -> { throw new java.net.SocketTimeoutException("Read timed out"); });
        assertThatThrownBy(() -> client.placeDeliveryLimitOrder(session, new AngelOneClient.Scrip("SBIN-EQ", "3045"), "BUY", 3, BigDecimal.TEN, null))
            .isInstanceOfSatisfying(AngelOneException.class, e -> assertThat(e.isOutcomeUnknown()).isTrue());
    }

    @Test
    void aPlainRefusalIsAKnownOutcome() {
        server.expect(requestTo(BASE + AngelOneClient.PLACE_ORDER))
            .andRespond(withSuccess("{\"status\":false,\"message\":\"Insufficient funds\",\"errorcode\":\"AB4036\"}",
                MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.placeDeliveryLimitOrder(session, new AngelOneClient.Scrip("SBIN-EQ", "3045"), "BUY", 3, BigDecimal.TEN, null))
            .isInstanceOfSatisfying(AngelOneException.class, e -> {
                assertThat(e.isOutcomeUnknown()).isFalse();
                assertThat(e.getMessage()).isEqualTo("Insufficient funds");
            });
    }

    @Test
    void readsOrderStatusFillsAndAveragePriceFromTheOrderBook() {
        String book = "[{\"orderid\":\"O1\",\"status\":\"complete\",\"orderstatus\":\"complete\",\"tradingsymbol\":\"SBIN-EQ\","
            + "\"transactiontype\":\"BUY\",\"producttype\":\"DELIVERY\",\"ordertype\":\"MARKET\",\"quantity\":\"3\","
            + "\"filledshares\":\"3\",\"unfilledshares\":\"0\",\"averageprice\":801.5,\"text\":\"\",\"variety\":\"NORMAL\"},"
            + "{\"orderid\":\"O2\",\"status\":\"cancelled\",\"tradingsymbol\":\"SBIN-EQ\",\"transactiontype\":\"SELL\","
            + "\"producttype\":\"DELIVERY\",\"ordertype\":\"MARKET\",\"quantity\":\"5\",\"filledshares\":\"2\","
            + "\"unfilledshares\":\"3\",\"averageprice\":\"799.25\",\"text\":\"IOC cancelled\",\"variety\":\"NORMAL\"},"
            + "{\"orderid\":\"O3\",\"status\":\"open\",\"tradingsymbol\":\"SBIN-EQ\",\"transactiontype\":\"SELL\","
            + "\"producttype\":\"DELIVERY\",\"ordertype\":\"MARKET\",\"quantity\":\"1\",\"filledshares\":\"0\",\"averageprice\":0}]";
        server.expect(requestTo(BASE + AngelOneClient.ORDER_BOOK)).andRespond(withSuccess(ok(book), MediaType.APPLICATION_JSON));
        java.util.List<AngelOneClient.OrderInfo> orders = client.orders(session);
        assertThat(orders).hasSize(3);
        AngelOneClient.OrderInfo o1 = orders.get(0), o2 = orders.get(1), o3 = orders.get(2);
        assertThat(o1.isFinal()).isTrue();
        assertThat(o1.filled()).isEqualTo(3);
        assertThat(o1.averagePrice()).isEqualTo(801.5);
        assertThat(o2.isFinal()).isTrue();
        assertThat(o2.filled()).isEqualTo(2);
        assertThat(o2.averagePrice()).isEqualTo(799.25);
        assertThat(o2.reason()).isEqualTo("IOC cancelled");
        assertThat(o3.isFinal()).isFalse();
        assertThat(o3.filled()).isZero();

        server.reset();
        server.expect(requestTo(BASE + AngelOneClient.ORDER_BOOK)).andRespond(withSuccess(ok(book), MediaType.APPLICATION_JSON));
        assertThat(client.orderStatus(session, "O2").status()).isEqualTo("cancelled");
        server.reset();
        server.expect(requestTo(BASE + AngelOneClient.ORDER_BOOK)).andRespond(withSuccess(ok("null"), MediaType.APPLICATION_JSON));
        assertThat(client.orderStatus(session, "O9")).isNull();
    }

    @Test
    void readsAngelOnesLastTradedPrice() {
        server.expect(requestTo(BASE + AngelOneClient.LTP))
            .andExpect(method(HttpMethod.POST))
            .andExpect(jsonPath("$.exchange").value("NSE"))
            .andExpect(jsonPath("$.tradingsymbol").value("SBIN-EQ"))
            .andExpect(jsonPath("$.symboltoken").value("3045"))
            .andRespond(withSuccess(ok("{\"exchange\":\"NSE\",\"tradingsymbol\":\"SBIN-EQ\",\"symboltoken\":\"3045\","
                + "\"open\":801,\"high\":812,\"low\":798,\"close\":800,\"ltp\":806.35}"), MediaType.APPLICATION_JSON));
        assertThat(client.ltp(session, "SBIN-EQ", "3045")).isEqualTo(806.35);

        server.reset();
        server.expect(requestTo(BASE + AngelOneClient.LTP)).andRespond(withSuccess(ok("null"), MediaType.APPLICATION_JSON));
        assertThat(client.ltp(session, "SBIN-EQ", "3045")).isZero();
    }

    @Test
    void cancelsAnOrderByVarietyAndId() {
        server.expect(requestTo(BASE + AngelOneClient.CANCEL_ORDER))
            .andExpect(method(HttpMethod.POST))
            .andExpect(jsonPath("$.variety").value("NORMAL"))
            .andExpect(jsonPath("$.orderid").value("O3"))
            .andRespond(withSuccess(ok("{\"orderid\":\"O3\"}"), MediaType.APPLICATION_JSON));
        client.cancelOrder(session, "NORMAL", "O3");
        server.verify();
    }

    @Test
    void readsOneStopLossRuleByItsId() {
        // The documented reply, which carries no id of its own.
        server.expect(requestTo(BASE + AngelOneClient.GTT_DETAILS))
            .andExpect(jsonPath("$.id").value("77"))
            .andRespond(withSuccess(ok("{\"status\":\"SENTTOEXCHANGE\",\"createddate\":\"2026-12-20T09:19:51Z\",\"updateddate\":\"2026-12-21T10:28:01Z\","
                + "\"tradingsymbol\":\"SBIN-EQ\",\"symboltoken\":\"3045\",\"exchange\":\"NSE\",\"transactiontype\":\"SELL\","
                + "\"producttype\":\"DELIVERY\",\"price\":\"772.2\",\"qty\":\"3\",\"triggerprice\":\"780\",\"disclosedqty\":\"3\"}"), MediaType.APPLICATION_JSON));

        AngelOneClient.GttRule r = client.gttRule(session, "77");

        assertThat(r.id()).isEqualTo("77");
        assertThat(r.isFired()).isTrue();
        assertThat(r.quantity()).isEqualTo(3);
        assertThat(r.triggerPrice()).isEqualTo(780);
        assertThat(r.price()).isEqualTo(772.2);
        assertThat(r.updatedDate()).startsWith("2026-12-21");
    }

    @Test
    void aRuleWithNoStatusIsNoAnswer() {
        server.expect(requestTo(BASE + AngelOneClient.GTT_DETAILS)).andRespond(withSuccess(ok("null"), MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.gttRule(session, "77"))
            .isInstanceOfSatisfying(AngelOneException.class, e -> assertThat(e.isOutcomeUnknown()).isTrue());
    }

    @Test
    void readsEveryPageOfTheStopLossList() {
        String row = "{\"id\":%d,\"status\":\"NEW\",\"tradingsymbol\":\"SBIN-EQ\",\"transactiontype\":\"SELL\",\"producttype\":\"DELIVERY\",\"qty\":1}";
        StringBuilder full = new StringBuilder("[");
        for (int i = 0; i < AngelOneClient.GTT_PAGE; i++) full.append(i == 0 ? "" : ",").append(row.formatted(i));
        server.expect(requestTo(BASE + AngelOneClient.GTT_LIST)).andExpect(jsonPath("$.page").value(1)).andExpect(jsonPath("$.status[0]").value("NEW"))
            .andRespond(withSuccess(ok(full + "]"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + AngelOneClient.GTT_LIST)).andExpect(jsonPath("$.page").value(2))
            .andRespond(withSuccess(ok("[" + row.formatted(99) + "]"), MediaType.APPLICATION_JSON));

        var rules = client.gttRules(session);

        assertThat(rules).hasSize(AngelOneClient.GTT_PAGE + 1);
        assertThat(rules.get(AngelOneClient.GTT_PAGE).id()).isEqualTo("99");
        server.verify();
    }

    @Test
    void anUnreadableSecondPageFailsTheWholeList() {
        String row = "{\"id\":1,\"status\":\"NEW\"}";
        server.expect(requestTo(BASE + AngelOneClient.GTT_LIST))
            .andRespond(withSuccess(ok("[" + String.join(",", java.util.Collections.nCopies(AngelOneClient.GTT_PAGE, row)) + "]"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + AngelOneClient.GTT_LIST)).andRespond(withSuccess("<html>", MediaType.TEXT_HTML));
        assertThatThrownBy(() -> client.gttRules(session)).isInstanceOf(AngelOneException.class);   // never a short list
    }

    @Test
    void aYesWithNoIdIsAnUnknownOutcomeNotARefusal() {
        AngelOneClient.Scrip sbin = new AngelOneClient.Scrip("SBIN-EQ", "3045");
        server.expect(requestTo(BASE + AngelOneClient.PLACE_ORDER)).andRespond(withSuccess(ok("{}"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + AngelOneClient.GTT_CREATE)).andRespond(withSuccess(ok("{}"), MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.placeDeliveryLimitOrder(session, sbin, "BUY", 3, BigDecimal.TEN, "T1"))
            .isInstanceOfSatisfying(AngelOneException.class, e -> assertThat(e.isOutcomeUnknown()).isTrue());
        assertThatThrownBy(() -> client.createStopLossGtt(session, sbin, 3, BigDecimal.TEN, BigDecimal.ONE))
            .isInstanceOfSatisfying(AngelOneException.class, e -> assertThat(e.isOutcomeUnknown()).isTrue());
    }
}
