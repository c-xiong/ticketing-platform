package com.ticketing.event;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Seat contention with the pessimistic strategy (SELECT ... FOR UPDATE). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.registration.strategy=pessimistic")
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
class PessimisticSeatContentionIT extends SeatContentionTests {

    @Override
    boolean mayGiveUpUnderContention() {
        return false;
    }
}
