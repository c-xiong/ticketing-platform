package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;

import com.ticketing.event.TestJwtConfiguration.TestTokens;

/** Public search: filters and keyset pagination. Each test uses its own random city to stay independent. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
@SuppressWarnings({"rawtypes", "unchecked"})
class EventSearchIT {

    @LocalServerPort
    int port;

    @Autowired
    TestTokens tokens;

    EventTestClient client;
    String organizer;
    String city;

    @BeforeEach
    void setUp() {
        client = new EventTestClient(port);
        organizer = tokens.forUser(2001, "ORGANIZER");
        city = "City-" + UUID.randomUUID();
    }

    @Test
    void keysetPagingReturnsEveryEventExactlyOnceInOrder() {
        List<Long> created = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            // Several events share a start time, so the id tie-breaker in the cursor matters.
            created.add(client.createPublished(organizer, newEvent("E" + i, city, daysFromNow(5 + i / 3), List.of())));
        }

        List<Long> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            Map page = search("?city=" + city + "&size=10" + (cursor == null ? "" : "&cursor=" + cursor)).getBody();
            ((List<Map>) page.get("items")).forEach(e -> seen.add(((Number) e.get("id")).longValue()));
            cursor = (String) page.get("nextCursor");
            pages++;
        } while (cursor != null);

        assertThat(pages).isEqualTo(3);                              // 10 + 10 + 5
        assertThat(seen).containsExactlyElementsOf(created);         // creation order = (startsAt, id) order here
    }

    @Test
    void onlyPublishedEventsAreListed() {
        long published = client.createPublished(organizer, newEvent("Public", city, daysFromNow(5), List.of()));
        client.create(organizer, newEvent("Draft", city, daysFromNow(5), List.of()));

        assertThat(ids(search("?city=" + city))).containsExactly(published);
    }

    @Test
    void tagFilterMatchesEventsContainingTheTag() {
        long music = client.createPublished(organizer, newEvent("Concert", city, daysFromNow(5), List.of("music", "outdoor")));
        client.createPublished(organizer, newEvent("Talk", city, daysFromNow(6), List.of("tech")));

        assertThat(ids(search("?city=" + city + "&tag=Music"))).containsExactly(music);   // case-insensitive
    }

    @Test
    void dateRangeIsFromInclusiveToExclusive() {
        long inRange = client.createPublished(organizer, newEvent("In", city, daysFromNow(10), List.of()));
        client.createPublished(organizer, newEvent("Out", city, daysFromNow(20), List.of()));

        String from = daysFromNow(9).toString();
        String to = daysFromNow(15).toString();
        assertThat(ids(search("?city=" + city + "&from=" + from + "&to=" + to))).containsExactly(inRange);
    }

    @Test
    void invalidCursorOrSizeIs400() {
        assertThat(search("?cursor=not-a-cursor").getStatusCode().value()).isEqualTo(400);
        assertThat(search("?size=1000").getStatusCode().value()).isEqualTo(400);
    }

    private ResponseEntity<Map> search(String query) {
        return client.get("/api/events" + query, null);
    }

    private static List<Long> ids(ResponseEntity<Map> res) {
        return ((List<Map>) res.getBody().get("items")).stream()
                .map(e -> ((Number) e.get("id")).longValue()).toList();
    }
}
