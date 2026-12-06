package com.ticketing.event;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Seat contention with the Redis gate (Lua reservation) in front of the database. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.registration.strategy=redis", "app.jobs.enabled=false"})
@Import({TestcontainersConfiguration.class, TestJwtConfiguration.class})
class RedisSeatContentionIT extends SeatContentionTests {

    @Override
    boolean mayGiveUpUnderContention() {
        return false;
    }
}
