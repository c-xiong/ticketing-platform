package com.ticketing.event;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Seat contention with the conditional strategy (UPDATE ... WHERE remaining > 0). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.registration.strategy=conditional")
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
class ConditionalSeatContentionIT extends SeatContentionTests {

    @Override
    boolean mayGiveUpUnderContention() {
        return false;
    }
}
