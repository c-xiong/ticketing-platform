package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;

import com.ticketing.event.TestJwtConfiguration.TestTokens;
import com.ticketing.event.stats.EventStats;

/** Trending ranking (sorted sets in hourly buckets) and unique visitors (HyperLogLog) on a real Redis. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class EventStatsIT {

    static final long ORGANIZER = 2301;
    static final long OTHER_ORGANIZER = 2302;

    @LocalServerPort
    int port;

    @Autowired TestTokens tokens;
    @Autowired StringRedisTemplate redis;

    EventTestClient client;
    String organizer;

    @BeforeEach
    void setUp() {
        client = new EventTestClient(port);
        organizer = tokens.forUser(ORGANIZER, "ORGANIZER");
        // Other test classes read events too; start the ranking from nothing.
        Set<String> buckets = redis.keys("events:hot:*");
        if (buckets != null && !buckets.isEmpty()) {
            redis.delete(buckets);
        }
    }

    @Test
    void trendingRanksPublishedEventsByViewsInTheWindow() {
        long popular = published("Popular");
        long quieter = published("Quieter");
        long cancelled = published("Cancelled later");
        long draft = ((Number) client.create(organizer, newEvent("Draft", "Bern", daysFromNow(5), List.of()))
                .getBody().get("id")).longValue();
        long old = published("Popular long ago");

        view(popular, 5);
        view(quieter, 3);
        view(cancelled, 10);
        for (int i = 0; i < 4; i++) {   // the owner previewing a draft is not a visit
            assertThat(client.get("/api/events/" + draft, organizer).getStatusCode().value()).isEqualTo(200);
        }
        assertThat(client.post("/api/events/" + cancelled + "/cancel", organizer).getStatusCode().value()).isEqualTo(200);
        // 30 hours ago is outside the 24-hour window, however many views it had.
        redis.opsForZSet().incrementScore(EventStats.hourKey(Instant.now().minus(Duration.ofHours(30))), Long.toString(old), 100);

        List<Map> trending = trending();

        assertThat(trending).extracting(t -> ((Number) ((Map) t.get("event")).get("id")).longValue())
                .containsExactly(popular, quieter);
        assertThat(trending).extracting(t -> ((Number) t.get("views")).longValue()).containsExactly(5L, 3L);
    }

    @Test
    void uniqueVisitorsCountEachVisitorOnceWhileViewsCountEveryRead() {
        long id = published("Counted");
        for (long user = 1; user <= 3; user++) {           // 3 signed-in users, twice each
            String token = tokens.forUser(user, "USER");
            client.get("/api/events/" + id, token);
            client.get("/api/events/" + id, token);
        }
        anonymousView(id, "203.0.113.7");                   // 2 anonymous addresses, 3 reads
        anonymousView(id, "203.0.113.7, 10.0.0.2");         // first X-Forwarded-For entry = the client
        anonymousView(id, "203.0.113.8");
        // Yesterday: user 1 (also seen today) and user 99. Across days, user 1 still counts once.
        redis.opsForHyperLogLog().add(EventStats.visitorsKey(id, Instant.now().minus(Duration.ofDays(1))), "u:1", "u:99");

        ResponseEntity<Map> stats = client.get("/api/events/" + id + "/stats", organizer);

        assertThat(stats.getStatusCode().value()).isEqualTo(200);
        assertThat(stats.getBody()).containsEntry("viewsToday", 9).containsEntry("uniqueVisitorsToday", 5)
                .containsEntry("views", 9).containsEntry("uniqueVisitors", 6).containsEntry("days", 7);
    }

    @Test
    void statisticsAreOnlyForTheOrganizerWhoOwnsTheEvent() {
        long id = published("Private figures");

        assertThat(client.get("/api/events/" + id + "/stats", null).getStatusCode().value()).isEqualTo(401);
        assertThat(client.get("/api/events/" + id + "/stats", tokens.forUser(7, "USER")).getStatusCode().value())
                .isEqualTo(403);
        assertThat(client.get("/api/events/" + id + "/stats", tokens.forUser(OTHER_ORGANIZER, "ORGANIZER"))
                .getStatusCode().value()).isEqualTo(403);
    }

    private long published(String title) {
        return client.createPublished(organizer, newEvent(title, "Bern", daysFromNow(5), List.of()));
    }

    private void view(long id, int times) {
        for (int i = 0; i < times; i++) {
            assertThat(client.get("/api/events/" + id, null).getStatusCode().value()).isEqualTo(200);
        }
    }

    private void anonymousView(long id, String forwardedFor) {
        int status = client.http.get().uri("/api/events/" + id).header("X-Forwarded-For", forwardedFor)
                .retrieve().toBodilessEntity().getStatusCode().value();
        assertThat(status).isEqualTo(200);
    }

    private List<Map> trending() {
        return client.http.get().uri("/api/events/trending?size=10").retrieve().body(List.class);
    }
}
