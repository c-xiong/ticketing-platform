package com.ticketing.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

/**
 * Rate limiting, circuit breaking, time limits and retries, against stub services. Each test uses
 * its own client address (X-Real-IP, as nginx sets it) so that the token buckets don't interfere.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "RATE_LIMIT_RATE=1", "RATE_LIMIT_BURST=3",            // 3 requests at once, then 1 per second
        "REGISTRATION_RATE_LIMIT_RATE=1", "REGISTRATION_RATE_LIMIT_BURST=2",
        "app.resilience.timeout=500ms", "app.resilience.window=4", "app.resilience.min-calls=4",
        "app.resilience.open-for=30s", "app.resilience.max-concurrent-calls=2",
        "spring.cloud.loadbalancer.health-check.interval=500ms"})
@Import(RedisTestConfiguration.class)
class GatewayProtectionIT {

    static final RSAKey SIGNING_KEY = rsaKey();
    static final RSAKey FOREIGN_KEY = rsaKey();                       // not published by "user-service"

    static final HttpServer USER = jwksStub();
    static final AtomicInteger EVENT_CALLS = new AtomicInteger();
    static final AtomicInteger FAIL_NEXT_EVENT_CALLS = new AtomicInteger();
    static final HttpServer EVENT = eventStub();
    static final HttpServer SLOW_NOTIFICATIONS = slowStub(Duration.ofSeconds(3));
    static final int CLOSED_PORT = freePort();                        // ticket-service "down": nothing listens

    @DynamicPropertySource
    static void routes(DynamicPropertyRegistry registry) {
        registry.add("USER_SERVICE_URL", () -> url(USER));
        registry.add("EVENT_SERVICE_1_URL", () -> url(EVENT));
        registry.add("EVENT_SERVICE_2_URL", () -> url(EVENT));
        registry.add("TICKET_SERVICE_URL", () -> "http://localhost:" + CLOSED_PORT);
        registry.add("NOTIFICATION_SERVICE_URL", () -> url(SLOW_NOTIFICATIONS));
    }

    @AfterAll
    static void stopStubs() {
        List.of(USER, EVENT, SLOW_NOTIFICATIONS).forEach(s -> s.stop(0));
    }

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    @Test
    void anAddressGetsItsBurstThenFast429sWhileOtherAddressesAreUnaffected() {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            statuses.add(send("GET", "/api/users/me", "198.51.100.1", null).statusCode());
        }
        assertThat(statuses).containsExactly(200, 200, 200, 429, 429);

        HttpResponse<String> other = send("GET", "/api/users/me", "198.51.100.2", null);
        assertThat(other.statusCode()).isEqualTo(200);
        assertThat(other.headers().firstValue("X-RateLimit-Remaining")).contains("2");
    }

    @Test
    void signedInUsersAreLimitedPerUserButAForgedTokenCountsAgainstTheAddress() {
        String address = "198.51.100.10";
        String alice = token(SIGNING_KEY, "101");
        String bob = token(SIGNING_KEY, "102");

        assertThat(statuses(4, address, alice)).containsExactly(200, 200, 200, 429);
        // Same address, another user: a bucket of its own.
        assertThat(statuses(3, address, bob)).containsExactly(200, 200, 200);
        // Bad signature claiming a fresh user id: limited by address, whose bucket is untouched so far.
        String forged = token(FOREIGN_KEY, "999");
        assertThat(statuses(4, address, forged)).containsExactly(200, 200, 200, 429);
        // ... and now that address is used up for anonymous requests too.
        assertThat(send("GET", "/api/users/me", address, null).statusCode()).isEqualTo(429);
    }

    @Test
    void registrationHasATighterLimitThanReading() {
        String user = token(SIGNING_KEY, "201");
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            statuses.add(send("POST", "/api/events/1/registrations", "198.51.100.20", user).statusCode());
        }
        // Burst 2 (reading allows 3). The bucket refills 1 token/s, so one more may get through
        // if the calls straddle a second; at least two of five are refused either way.
        assertThat(statuses.subList(0, 2)).containsExactly(200, 200);
        assertThat(statuses.stream().filter(s -> s == 429).count()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void aServiceThatIsDownGetsAFast503ProblemAndThenAnOpenCircuit() {
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            // Different addresses: the rate limit is not what this test is about.
            responses.add(send("GET", "/api/orders/mine", "198.51.100." + (30 + i), null));
        }
        assertThat(responses).allSatisfy(r -> {
            assertThat(r.statusCode()).isEqualTo(503);
            assertThat(r.headers().firstValue("Content-Type")).hasValueSatisfying(ct -> assertThat(ct).contains("application/problem+json"));
            assertThat(r.headers().firstValue("Retry-After")).contains("5");
            assertThat(r.body()).contains("ticket-service is temporarily unavailable");
        });
        // After 4 failed calls the breaker opens: later calls don't even try to connect.
        assertThat(responses.getLast().body()).contains("it has been failing");
    }

    @Test
    void aServiceThatHangsIsCutOffAtTheTimeLimit() {
        long start = System.nanoTime();
        HttpResponse<String> response = send("GET", "/api/notifications/mine", "198.51.100.40", null);
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("did not answer in time");
        assertThat(took).isLessThan(Duration.ofMillis(2500));          // the stub would take 3 s
    }

    @Test
    void aGetIsRetriedWithBackoffButAPostIsNot() {
        EVENT_CALLS.set(0);
        FAIL_NEXT_EVENT_CALLS.set(2);
        HttpResponse<String> get = send("GET", "/api/events/7", "198.51.100.50", null);
        assertThat(get.statusCode()).isEqualTo(200);
        assertThat(EVENT_CALLS.get()).isEqualTo(3);                     // two 503s, then success

        EVENT_CALLS.set(0);
        FAIL_NEXT_EVENT_CALLS.set(2);
        String user = token(SIGNING_KEY, "301");
        HttpResponse<String> post = send("POST", "/api/events/7/registrations", "198.51.100.51", user);
        assertThat(post.statusCode()).isEqualTo(503);                   // the service's own answer, passed on
        assertThat(EVENT_CALLS.get()).isEqualTo(1);
        FAIL_NEXT_EVENT_CALLS.set(0);
    }

    @Test
    void aFullBulkheadShedsLoadWithoutOpeningTheCircuit() throws Exception {
        // 10 concurrent calls, at most 2 in flight: the rest are refused at once. Before the fix,
        // those refusals counted as failures and opened the circuit for every client.
        List<java.util.concurrent.CompletableFuture<HttpResponse<String>>> calls = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/events/slow"))
                    .header("X-Real-IP", "198.51.100." + (60 + i)).build();
            calls.add(http.sendAsync(request, HttpResponse.BodyHandlers.ofString()));
        }
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (var call : calls) {
            responses.add(call.get());
        }

        assertThat(responses).filteredOn(r -> r.statusCode() == 200).isNotEmpty();
        assertThat(responses).filteredOn(r -> r.statusCode() == 503)
                .isNotEmpty()
                .allSatisfy(r -> assertThat(r.body()).contains("too many requests to it are in progress"));
        String breakers = send("GET", "/actuator/circuitbreakers", "198.51.100.70", null).body();
        String eventBreaker = breakers.substring(breakers.indexOf("\"event-service\""));
        eventBreaker = eventBreaker.substring(0, eventBreaker.indexOf('}') + 1);
        assertThat(eventBreaker).contains("\"failedCalls\":0").contains("\"state\":\"CLOSED\"");
        assertThat(send("GET", "/api/events/8", "198.51.100.71", null).statusCode()).isEqualTo(200);
    }

    // ---------- helpers ----------

    private List<Integer> statuses(int n, String address, String token) {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            statuses.add(send("GET", "/api/users/me", address, token).statusCode());
        }
        return statuses;
    }

    private HttpResponse<String> send(String method, String path, String address, String token) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("X-Real-IP", address)
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** A token as user-service issues it: RS256, issuer, audience, 15 minutes. */
    private static String token(RSAKey key, String userId) {
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .issuer("ticketing-user-service").audience("ticketing-api").subject(userId)
                    .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(900)))
                    .build();
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAKey rsaKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("k-" + System.nanoTime()).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** user-service: publishes SIGNING_KEY's public half; answers anything else with 200. */
    private static HttpServer jwksStub() {
        String jwks = new JWKSet(SIGNING_KEY.toPublicJWK()).toString();
        return server(exchange -> {
            String path = exchange.getRequestURI().getPath();
            respond(exchange, 200, path.equals("/.well-known/jwks.json") ? jwks : "user-service " + path);
        });
    }

    /** event-service: answers 503 to the next FAIL_NEXT_EVENT_CALLS requests (health checks excepted). */
    private static HttpServer eventStub() {
        return server(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/actuator")) {
                respond(exchange, 200, "{\"status\":\"UP\"}");
                return;
            }
            if (path.endsWith("/slow")) {           // within the time limit, but long enough to overlap
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                respond(exchange, 200, "slow");
                return;
            }
            EVENT_CALLS.incrementAndGet();
            boolean fail = FAIL_NEXT_EVENT_CALLS.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
            respond(exchange, fail ? 503 : 200, fail ? "busy" : "event-service " + path);
        });
    }

    private static HttpServer slowStub(Duration delay) {
        return server(exchange -> {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, "late");
        });
    }

    private static HttpServer server(com.sun.net.httpserver.HttpHandler handler) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", handler);
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String url(HttpServer server) {
        return "http://localhost:" + server.getAddress().getPort();
    }
}
