package com.tradevision.integration;

import com.tradevision.repository.FeedbackRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a caller without a session can and cannot reach, through the real security filter chain.
 * Guards against the principal of an unauthenticated request turning into the string
 * "anonymousUser" again, which once let every "userId == null" check pass anonymous callers,
 * turning the market-data proxies into an open proxy.
 */
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("local")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AnonymousAccessIntegrationTest {

    @Container
    static MongoDBContainer mongo = new MongoDBContainer(DockerImageName.parse("mongo:7"));

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongo::getReplicaSetUrl);
    }

    @LocalServerPort int port;
    @Autowired FeedbackRepository feedbackRepo;

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("Proxies other than the landing page's fixed requests answer 401 without a session")
    void proxiesNeedASession() throws Exception {
        assertThat(get("/binance-spot/api/v3/time").statusCode()).isEqualTo(401);
        assertThat(get("/binance-futures/fapi/v1/time").statusCode()).isEqualTo(401);
        assertThat(get("/nse-api/api/marketStatus").statusCode()).isEqualTo(401);
        assertThat(get("/coingecko-api/api/v3/ping").statusCode()).isEqualTo(401);
        // Yahoo and Frankfurter are reachable only for the landing page's own requests.
        assertThat(get("/yf-api/v8/finance/chart/AAPL?range=1y&interval=1d").statusCode()).isEqualTo(401);
        assertThat(get("/forex-api/latest?from=EUR&to=JPY").statusCode()).isEqualTo(401);
    }

    @Test
    @DisplayName("Signed-in endpoints answer 401, not 403, so the browser knows to refresh its session")
    void signedInEndpointsAnswer401() throws Exception {
        assertThat(get("/api/user/profile").statusCode()).isEqualTo(401);
        assertThat(get("/api/auth/profile").statusCode()).isEqualTo(401);
        assertThat(get("/api/calls/stats").statusCode()).isEqualTo(401);
    }

    @Test
    @DisplayName("Public endpoints stay public, and client mistakes are 4xx, not 500")
    void publicEndpointsAndClientErrors() throws Exception {
        assertThat(get("/actuator/health").statusCode()).isEqualTo(200);
        assertThat(get("/api/auth/check-email?email=nobody@example.com").statusCode()).isEqualTo(200);
        assertThat(get("/api/auth/check-email").statusCode()).isEqualTo(400);
        assertThat(get("/fng-api/not-an-allowed-query").statusCode()).isEqualTo(400);
    }

    @Test
    @DisplayName("Anonymous feedback is stored without a user id, not under \"anonymousUser\"")
    void anonymousFeedbackHasNoUserId() throws Exception {
        var response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/feedback"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"title\":\"Hello\",\"description\":\"From a visitor\"}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(feedbackRepo.findAll()).anySatisfy(f -> {
            assertThat(f.getTitle()).isEqualTo("Hello");
            assertThat(f.getUserId()).isNull();
        });
    }
}
