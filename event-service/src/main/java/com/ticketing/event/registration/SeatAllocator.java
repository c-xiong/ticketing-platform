package com.ticketing.event.registration;

/**
 * Takes one seat of an event, or reports that none is left.
 * Implementations differ only in how they stay correct when many requests arrive at once.
 * Must be called inside a transaction: if the registration insert fails afterwards, the
 * rollback gives the seat back.
 */
public interface SeatAllocator {

    /** @return true if a seat was taken, false if the event is sold out. */
    boolean tryTake(long eventId);
}
