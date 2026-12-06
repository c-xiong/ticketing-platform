package com.ticketing.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.sun.net.httpserver.HttpServer;

/**
 * Routing and load balancing against stub "services": small HTTP servers that answer every
 * request with their own name, so the test can see which instance served it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.cloud.loadbalancer.health-check.interval=500ms",
                "RATE_LIMIT_RATE=10000", "RATE_LIMIT_BURST=10000"})   // routing is tested here, not limits
@Import(RedisTestConfiguration.class)
class GatewayRoutingIT {

    static final HttpServer USER = stub("user-service");
    static final HttpServer EVENT_A = stub("event-service-A");
    static final HttpServer EVENT_B = stub("event-service-B");

    @DynamicPropertySource
    static void routes(DynamicPropertyRegistry registry) {
        registry.add("USER_SERVICE_URL", () -> url(USER));
        registry.add("EVENT_SERVICE_1_URL", () -> url(EVENT_A));
        registry.add("EVENT_SERVICE_2_URL", () -> url(EVENT_B));
    }

    @AfterAll
    static void stopStubs() {
        List.of(USER, EVENT_A, EVENT_B).forEach(s -> s.stop(0));
    }

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    @Test
    void authAndJwksGoToUserService() {
        assertThat(get("/api/auth/login")).isEqualTo("user-service /api/auth/login");
        assertThat(get("/.well-known/jwks.json")).isEqualTo("user-service /.well-known/jwks.json");
    }

    @Test
    void eventRequestsAreSpreadRoundRobinOverBothInstances() {
        // The health checker needs a moment to mark both instances as up.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(servedBy(10)).containsOnlyKeys("event-service-A", "event-service-B"));

        Map<String, Long> counts = servedBy(100);
        assertThat(counts.get("event-service-A")).isEqualTo(50);   // round robin: exactly half each
        assertThat(counts.get("event-service-B")).isEqualTo(50);
        assertThat(get("/api/registrations/mine")).endsWith(" /api/registrations/mine");
    }

    @Test
    void healthPathIsRewrittenToActuator() {
        assertThat(get("/health/user")).isEqualTo("user-service /actuator/health");
    }

    // ---------- helpers ----------

    private Map<String, Long> servedBy(int requests) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            names.add(get("/api/events/1").split(" ")[0]);
        }
        return names.stream().collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
    }

    private String get(String path) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();
            return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Answers every request with "<name> <path>". */
    private static HttpServer stub(String name) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                byte[] body = (name + " " + exchange.getRequestURI().getPath()).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String url(HttpServer server) {
        return "http://localhost:" + server.getAddress().getPort();
    }
}
