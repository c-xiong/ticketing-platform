package com.ticketing.user.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.client.RestClient;

import com.ticketing.user.IntegrationTest;

/** End-to-end over real HTTP: register, login, call a protected endpoint, refresh, reuse, logout. */
@IntegrationTest
class AuthFlowIT {

    @LocalServerPort
    int port;

    RestClient http;
    String email;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (req, res) -> { })   // assert on status ourselves
                .build();
        email = "user-" + UUID.randomUUID() + "@example.com";            // independent of other tests
    }

    // ---------- register ----------

    @Test
    void registerCreatesUserWithRoleUser() {
        ResponseEntity<Map> res = register(email, "password123");

        assertThat(res.getStatusCode().value()).isEqualTo(201);
        assertThat(res.getBody()).containsEntry("email", email).containsEntry("role", "USER");
        assertThat(res.getBody()).doesNotContainKeys("password", "passwordHash");
    }

    @Test
    void duplicateEmailIs409() {
        register(email, "password123");

        ResponseEntity<String> res = post("/api/auth/register", Map.of("email", email.toUpperCase(), "password", "password123"));

        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(res.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void invalidRegistrationIs400() {
        ResponseEntity<String> res = post("/api/auth/register", Map.of("email", "not-an-email", "password", "short"));

        assertThat(res.getStatusCode().value()).isEqualTo(400);
    }

    // ---------- login and the access token ----------

    @Test
    void wrongPasswordIs401WithoutRevealingWhichFieldWasWrong() {
        register(email, "password123");

        ResponseEntity<String> wrongPassword = post("/api/auth/login", Map.of("email", email, "password", "wrong-password"));
        ResponseEntity<String> unknownEmail = post("/api/auth/login", Map.of("email", "nobody@example.com", "password", "password123"));

        assertThat(wrongPassword.getStatusCode().value()).isEqualTo(401);
        assertThat(wrongPassword.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        assertThat(unknownEmail.getStatusCode().value()).isEqualTo(401);
        assertThat(wrongPassword.getBody()).isEqualTo(unknownEmail.getBody());
    }

    @Test
    void accessTokenVerifiesAgainstPublishedJwks() {
        register(email, "password123");
        Login login = login(email, "password123");

        // Verify exactly like another service would: fetch the public key from the JWKS endpoint.
        Jwt jwt = NimbusJwtDecoder.withJwkSetUri("http://localhost:" + port + "/.well-known/jwks.json")
                .build().decode(login.accessToken());

        assertThat(jwt.getHeaders()).containsEntry("alg", "RS256").containsKey("kid");
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("ticketing-user-service");
        assertThat(jwt.getAudience()).containsExactly("ticketing-api");
        assertThat(jwt.getClaimAsStringList("roles")).containsExactly("USER");
        assertThat(jwt.getClaimAsString("email")).isEqualTo(email);
    }

    @Test
    void jwksPublishesNoPrivateKeyMaterial() {
        @SuppressWarnings("unchecked")
        Map<String, Object> jwks = http.get().uri("/.well-known/jwks.json").retrieve().body(Map.class);

        @SuppressWarnings("unchecked")
        Map<String, Object> key = (Map<String, Object>) ((List<?>) jwks.get("keys")).get(0);
        assertThat(key).containsKeys("kty", "n", "e", "kid");
        assertThat(key).doesNotContainKeys("d", "p", "q", "dp", "dq", "qi");   // RSA private parts
    }

    @Test
    void meRequiresAValidToken() {
        register(email, "password123");
        Login login = login(email, "password123");

        assertThat(get("/api/users/me", login.accessToken()).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/api/users/me", null).getStatusCode().value()).isEqualTo(401);
        assertThat(get("/api/users/me", tamper(login.accessToken())).getStatusCode().value()).isEqualTo(401);
    }

    // ---------- refresh rotation, reuse detection, logout ----------

    @Test
    void refreshRotatesTheCookie() {
        register(email, "password123");
        Login first = login(email, "password123");

        Login second = refresh(first.refreshCookie());

        assertThat(second.status()).isEqualTo(200);
        assertThat(second.accessToken()).isNotBlank();
        assertThat(second.refreshCookie()).isNotEqualTo(first.refreshCookie());
    }

    @Test
    void reusingAnOldRefreshTokenRevokesTheWholeSession() {
        register(email, "password123");
        Login first = login(email, "password123");
        Login second = refresh(first.refreshCookie());

        Login replay = refresh(first.refreshCookie());          // attacker replays the old token
        Login afterReplay = refresh(second.refreshCookie());    // the legitimate newest token is dead too

        assertThat(replay.status()).isEqualTo(401);
        assertThat(afterReplay.status()).isEqualTo(401);
    }

    @Test
    void logoutEndsTheSessionAndClearsTheCookie() {
        register(email, "password123");
        Login login = login(email, "password123");

        ResponseEntity<Void> logout = http.post().uri("/api/auth/logout")
                .header(HttpHeaders.COOKIE, "refresh_token=" + login.refreshCookie())
                .retrieve().toBodilessEntity();

        assertThat(logout.getStatusCode().value()).isEqualTo(204);
        assertThat(logout.getHeaders().getFirst(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");
        assertThat(refresh(login.refreshCookie()).status()).isEqualTo(401);
    }

    @Test
    void refreshWithoutCookieOrWithGarbageIs401() {
        assertThat(refresh(null).status()).isEqualTo(401);
        assertThat(refresh("garbage").status()).isEqualTo(401);
        assertThat(refresh(UUID.randomUUID() + ".unknown-secret").status()).isEqualTo(401);
    }

    @Test
    void refreshCookieIsHttpOnlyStrictAndScopedToAuthPath() {
        register(email, "password123");

        String setCookie = post("/api/auth/login", Map.of("email", email, "password", "password123"))
                .getHeaders().getFirst(HttpHeaders.SET_COOKIE);

        assertThat(setCookie).contains("HttpOnly", "SameSite=Strict", "Path=/api/auth");
    }

    // ---------- helpers ----------

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> register(String email, String password) {
        return http.post().uri("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("email", email, "password", password)).retrieve().toEntity(Map.class);
    }

    private ResponseEntity<String> post(String path, Map<String, String> body) {
        return http.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(String.class);
    }

    private ResponseEntity<String> get(String path, String bearer) {
        var req = http.get().uri(path);
        if (bearer != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
        }
        return req.retrieve().toEntity(String.class);
    }

    private Login login(String email, String password) {
        return toLogin(http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("email", email, "password", password)).retrieve().toEntity(Map.class));
    }

    private Login refresh(String refreshCookie) {
        var req = http.post().uri("/api/auth/refresh");
        if (refreshCookie != null) {
            req = req.header(HttpHeaders.COOKIE, "refresh_token=" + refreshCookie);
        }
        return toLogin(req.retrieve().toEntity(Map.class));
    }

    @SuppressWarnings("rawtypes")
    private static Login toLogin(ResponseEntity<Map> res) {
        String setCookie = res.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        String cookie = setCookie == null ? null
                : setCookie.substring("refresh_token=".length(), setCookie.indexOf(';'));
        String token = res.getBody() == null ? null : (String) res.getBody().get("accessToken");
        return new Login(res.getStatusCode().value(), token, cookie);
    }

    /** Flip one character of the payload: the signature no longer matches. */
    private static String tamper(String jwt) {
        String[] parts = jwt.split("\\.");
        char c = parts[1].charAt(5);
        parts[1] = parts[1].substring(0, 5) + (c == 'A' ? 'B' : 'A') + parts[1].substring(6);
        return String.join(".", parts);
    }

    private record Login(int status, String accessToken, String refreshCookie) {
    }
}
