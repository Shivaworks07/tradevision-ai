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
    void placesADeliveryMarketOrder() {
        server.expect(requestTo(BASE + AngelOneClient.PLACE_ORDER))
            .andExpect(method(HttpMethod.POST))
            .andExpect(jsonPath("$.variety").value("NORMAL"))
            .andExpect(jsonPath("$.tradingsymbol").value("SBIN-EQ"))
            .andExpect(jsonPath("$.symboltoken").value("3045"))
            .andExpect(jsonPath("$.transactiontype").value("BUY"))
            .andExpect(jsonPath("$.ordertype").value("MARKET"))
            .andExpect(jsonPath("$.producttype").value("DELIVERY"))
            .andExpect(jsonPath("$.quantity").value("3"))
            .andRespond(withSuccess(ok("{\"orderid\":\"240101000123\"}"), MediaType.APPLICATION_JSON));

        String id = client.placeDeliveryMarketOrder(session, new AngelOneClient.Scrip("SBIN-EQ", "3045"), "BUY", 3);
        assertThat(id).isEqualTo("240101000123");
        assertThatThrownBy(() -> client.placeDeliveryMarketOrder(session, new AngelOneClient.Scrip("SBIN-EQ", "3045"), "BUY", 0))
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
        assertThatThrownBy(() -> client.orderBook(session)).isInstanceOf(AngelOneException.class);
    }
}
