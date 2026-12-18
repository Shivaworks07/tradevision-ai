package com.tradevision.integration;

import com.tradevision.model.User;
import com.tradevision.repository.UserRepository;
import com.tradevision.util.JwtUtil;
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
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The CSRF cookie a signed-in browser holds has to survive its own requests. Every signed-in
 * request used to delete it: SessionManagementFilter took each request authenticated from the
 * access-token cookie for a fresh sign-in and reset the CSRF token, so the browser's next
 * POST/PUT/DELETE carried no token and was refused (and the refusal reached it as a 401).
 */
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("local")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CsrfSessionIntegrationTest {

    @Container
    static MongoDBContainer mongo = new MongoDBContainer(DockerImageName.parse("mongo:7"));

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongo::getReplicaSetUrl);
    }

    @LocalServerPort int port;
    @Autowired UserRepository users;
    @Autowired JwtUtil jwt;

    private final HttpClient client = HttpClient.newHttpClient();

    private String signedInUserToken() {
        User user = new User();
        user.setId(UUID.randomUUID().toString());
        users.save(user);
        return jwt.generateToken("csrf", user.getId(), user.getTokenVersion());
    }

    private HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder at(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private static List<String> xsrfSetCookies(HttpResponse<?> r) {
        return r.headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith("XSRF-TOKEN=")).toList();
    }

    private String freshCsrfToken() throws Exception {
        String cookie = xsrfSetCookies(send(at("/"))).getFirst();
        return cookie.substring("XSRF-TOKEN=".length(), cookie.indexOf(';'));
    }

    @Test
    @DisplayName("A signed-in request leaves the CSRF cookie in place, so the next POST is accepted")
    void signedInRequestsKeepTheCsrfCookie() throws Exception {
        String access = signedInUserToken();
        String csrf = freshCsrfToken();
        String cookies = "tv_access_token=" + access + "; XSRF-TOKEN=" + csrf;

        var profile = send(at("/api/user/profile").header("Cookie", cookies).GET());
        assertThat(profile.statusCode()).isEqualTo(200);
        assertThat(xsrfSetCookies(profile)).noneMatch(c -> c.startsWith("XSRF-TOKEN=;"));

        // Twice in a row with the same token: both pass CSRF and sign-in, and fail only on the
        // deliberately empty body (400).
        for (int i = 0; i < 2; i++) {
            var post = send(at("/api/backtest/signals").header("Cookie", cookies).header("X-XSRF-TOKEN", csrf)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")));
            assertThat(post.statusCode()).isEqualTo(400);
            assertThat(xsrfSetCookies(post)).noneMatch(c -> c.startsWith("XSRF-TOKEN=;"));
        }
    }

    @Test
    @DisplayName("A refused CSRF token is a 403, not a 401 that would send the browser to refresh its session")
    void missingCsrfTokenIs403() throws Exception {
        String access = signedInUserToken();
        String csrf = freshCsrfToken();
        var post = send(at("/api/backtest/signals").header("Cookie", "tv_access_token=" + access + "; XSRF-TOKEN=" + csrf)
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")));
        assertThat(post.statusCode()).isEqualTo(403);
    }

    @Test
    @DisplayName("Without a session the answer is still 401")
    void noSessionIsStill401() throws Exception {
        assertThat(send(at("/api/user/profile").GET()).statusCode()).isEqualTo(401);
    }
}
