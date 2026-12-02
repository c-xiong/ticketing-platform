package com.ticketing.event;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Seat contention with the optimistic strategy (version check + retry). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.registration.strategy=optimistic")
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
class OptimisticSeatContentionIT extends SeatContentionTests {

    @Override
    boolean mayGiveUpUnderContention() {
        return true;
    }
}
