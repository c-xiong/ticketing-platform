package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.ticketing.event.TestJwtConfiguration.TestTokens;
import com.ticketing.event.api.EventPage;
import com.ticketing.event.api.EventResponse;
import com.ticketing.event.cache.EventDetailCache;
import com.ticketing.event.cache.EventDetailCache.Lookup;
import com.ticketing.event.cache.HomepageCache;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/** Cache-aside on a real Redis: hits, eviction on write, cached 404s, and hot-key expiry under concurrency. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class EventCacheIT {

    static final long ORGANIZER = 2101;

    @LocalServerPort
    int port;

    @Autowired TestTokens tokens;
    @Autowired JdbcClient jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired EventDetailCache detailCache;
    @Autowired HomepageCache homepageCache;
    @Autowired MeterRegistry meters;
    @Autowired JsonMapper json;

    EventTestClient client;
    String organizer;

    @BeforeEach
    void setUp() {
        client = new EventTestClient(port);
        organizer = tokens.forUser(ORGANIZER, "ORGANIZER");
    }

    @Test
    void secondReadComesFromTheCacheUntilAnUpdateEvictsIt() {
        long id = client.createPublished(organizer, newEvent("Original", "Basel", daysFromNow(3), List.of()));
        double hitsBefore = hits();

        assertThat(title(id)).isEqualTo("Original");                 // miss: loaded from the database
        // Change the row behind the application's back: a cached read can't see it.
        jdbc.sql("UPDATE events SET title = 'Changed in DB' WHERE id = :id").param("id", id).update();
        assertThat(title(id)).isEqualTo("Original");                 // hit: still the cached copy
        assertThat(hits()).isEqualTo(hitsBefore + 1);

        // A write through the API deletes the key after commit, so the next read sees the database.
        Map current = client.get("/api/events/" + id, null).getBody();
        Map<String, Object> update = newEvent("Updated", "Basel", daysFromNow(3), List.of());
        update.put("version", current.get("version"));
        assertThat(client.put("/api/events/" + id, organizer, update).getStatusCode().value()).isEqualTo(200);
        assertThat(title(id)).isEqualTo("Updated");
    }

    @Test
    void unknownIdIsCachedAsMissingSoRepeatedProbesSkipTheDatabase() {
        long unknown = 900_000_000L + (System.nanoTime() % 1_000_000);

        assertThat(client.get("/api/events/" + unknown, null).getStatusCode().value()).isEqualTo(404);
        assertThat(redis.opsForValue().get(EventDetailCache.key(unknown))).isEqualTo("");   // the cached "missing"
        assertThat(redis.getExpire(EventDetailCache.key(unknown))).isBetween(1L, 120L);     // short null-ttl
        assertThat(client.get("/api/events/" + unknown, null).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void draftIsCachedWithoutContentAndPublishingEvictsIt() {
        long id = ((Number) client.create(organizer, newEvent("Secret", "Bern", daysFromNow(4), List.of()))
                .getBody().get("id")).longValue();

        assertThat(client.get("/api/events/" + id, null).getStatusCode().value()).isEqualTo(404);
        assertThat(redis.opsForValue().get(EventDetailCache.key(id))).isEqualTo("draft:" + ORGANIZER);
        assertThat(client.get("/api/events/" + id, tokens.forUser(9999, "ORGANIZER")).getStatusCode().value()).isEqualTo(404);
        assertThat(client.get("/api/events/" + id, organizer).getStatusCode().value()).isEqualTo(200);   // owner: from DB

        client.post("/api/events/" + id + "/publish", organizer);
        assertThat(client.get("/api/events/" + id, null).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void whenAHotKeyIsMissingOnlyOneOf50ConcurrentRequestsLoadsTheDatabase() throws Exception {
        long id = 800_000_000L + (System.nanoTime() % 1_000_000);
        AtomicInteger loads = new AtomicInteger();
        EventResponse event = new EventResponse(id, 1, "Hot", "", "Zurich", Instant.now(), 10, List.of(), "PUBLISHED", 0, 0);

        List<Lookup> results = concurrently(50, () -> detailCache.get(id, () -> {
            loads.incrementAndGet();
            sleep(200);                        // a slow query: everyone else arrives while it runs
            return new Lookup.Found(event);
        }));

        assertThat(loads.get()).isEqualTo(1);
        assertThat(results).hasSize(50).allMatch(r -> r instanceof Lookup.Found f && f.event().equals(event));
    }

    @Test
    void expiredHomepageIsServedStaleWhileExactlyOneBackgroundRebuildRuns() throws Exception {
        EventPage old = new EventPage(List.of(), null);
        EventPage rebuilt = new EventPage(List.of(new EventResponse(1L, 1, "New", "", "Zurich", Instant.now(), 1,
                List.of(), "PUBLISHED", 0, 0)), null);
        // A homepage entry whose logical expiry is in the past.
        redis.opsForValue().set("event:homepage",
                json.writeValueAsString(Map.of("freshUntil", Instant.now().minusSeconds(5).toString(), "page", old)));
        AtomicInteger rebuilds = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);

        List<EventPage> results = concurrently(30, () -> homepageCache.get(() -> {
            rebuilds.incrementAndGet();
            awaitQuietly(release);                  // keep the rebuild running while all 30 requests are answered
            return rebuilt;
        }));

        assertThat(results).hasSize(30).allMatch(p -> p.equals(old));   // nobody waited for the database
        release.countDown();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(homepageCache.get(() -> old).items()).hasSize(1));
        assertThat(rebuilds.get()).isEqualTo(1);
    }

    @Test
    void hitCounterIsReadableAtTheMetricsEndpointWithoutAToken() {
        long id = client.createPublished(organizer, newEvent("Metrics", "Chur", daysFromNow(3), List.of()));
        title(id);
        title(id);

        ResponseEntity<Map> res = client.get("/actuator/metrics/cache.gets?tag=cache:event-detail&tag=result:hit", null);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody().get("name")).isEqualTo("cache.gets");
    }

    // ---------- helpers ----------

    private String title(long id) {
        ResponseEntity<Map> res = client.get("/api/events/" + id, null);
        return (String) res.getBody().get("title");
    }

    private double hits() {
        return meters.get("cache.gets").tag("cache", "event-detail").tag("result", "hit").counter().count();
    }

    private static <T> List<T> concurrently(int threads, java.util.concurrent.Callable<T> task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();                 // all threads go at the same moment
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
