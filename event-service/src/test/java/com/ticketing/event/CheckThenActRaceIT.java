package com.ticketing.event;

import static com.ticketing.event.EventTestClient.daysFromNow;
import static com.ticketing.event.EventTestClient.newEvent;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.event.TestJwtConfiguration.TestTokens;

/**
 * Why "read the count, check it in Java, then write" is broken, shown deterministically.
 *
 * Two transactions both read remaining = 1 before either writes (a CyclicBarrier forces that
 * interleaving instead of hoping for it). The naive version then sells the last seat twice.
 * The conditional UPDATE, given exactly the same interleaving, sells it once.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
class CheckThenActRaceIT {

    @LocalServerPort
    int port;

    @Autowired
    TestTokens tokens;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    /** Thread-safe counter: both racing threads call it. */
    private final AtomicLong nextUserId = new AtomicLong(500_000);

    @Test
    void naiveCheckThenActSellsTheLastSeatTwice() throws Exception {
        long eventId = eventWithOneSeat();
        CyclicBarrier bothHaveRead = new CyclicBarrier(2);

        Runnable naive = () -> tx.executeWithoutResult(status -> {
            int remaining = remaining(eventId);                 // 1. read: both transactions see 1
            await(bothHaveRead);                                // (force: nobody writes before both read)
            if (remaining > 0) {                                // 2. check in Java: both pass
                jdbc.sql("UPDATE event_seats SET remaining = :r WHERE event_id = :id")   // 3. write 1 - 1
                        .param("r", remaining - 1).param("id", eventId).update();
                insertRegistration(eventId);
            }
        });
        runTogether(naive, naive);

        assertThat(registrations(eventId)).as("one seat, two registrations: oversold").isEqualTo(2);
        assertThat(remaining(eventId)).isZero();
    }

    @Test
    void conditionalUpdateSellsTheLastSeatOnceUnderTheSameInterleaving() throws Exception {
        long eventId = eventWithOneSeat();
        CyclicBarrier bothHaveRead = new CyclicBarrier(2);

        Runnable conditional = () -> tx.executeWithoutResult(status -> {
            remaining(eventId);                                 // same read as above, now irrelevant
            await(bothHaveRead);
            int rows = jdbc.sql("UPDATE event_seats SET remaining = remaining - 1 WHERE event_id = :id AND remaining > 0")
                    .param("id", eventId).update();
            if (rows == 1) {                                    // the second one waits for the row lock,
                insertRegistration(eventId);                    // then re-checks remaining > 0: 0 rows
            }
        });
        runTogether(conditional, conditional);

        assertThat(registrations(eventId)).isEqualTo(1);
        assertThat(remaining(eventId)).isZero();
    }

    // ---------- helpers ----------

    private long eventWithOneSeat() {
        Map<String, Object> body = newEvent("Last seat", "Lugano", daysFromNow(15), List.of());
        body.put("capacity", 1);
        return new EventTestClient(port).createPublished(tokens.forUser(9100, "ORGANIZER"), body);
    }

    private int remaining(long eventId) {
        return jdbc.sql("SELECT remaining FROM event_seats WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private int registrations(long eventId) {
        return jdbc.sql("SELECT count(*) FROM registrations WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    /** A different user every call, so the unique constraint is not what stops the second sale. */
    private void insertRegistration(long eventId) {
        jdbc.sql("INSERT INTO registrations (event_id, user_id) VALUES (:e, :u)")
                .param("e", eventId).param("u", nextUserId.incrementAndGet()).update();
    }

    private static void runTogether(Runnable a, Runnable b) throws Exception {
        CompletableFuture.allOf(CompletableFuture.runAsync(a), CompletableFuture.runAsync(b))
                .get(10, TimeUnit.SECONDS);
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
