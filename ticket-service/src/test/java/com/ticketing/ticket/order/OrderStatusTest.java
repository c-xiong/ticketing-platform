package com.ticketing.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class OrderStatusTest {

    @Test
    void aPendingOrderCanBeConfirmedOrCancelled() {
        assertThat(OrderStatus.PENDING_PAYMENT.canMoveTo(OrderStatus.CONFIRMED)).isTrue();
        assertThat(OrderStatus.PENDING_PAYMENT.canMoveTo(OrderStatus.CANCELLED)).isTrue();
    }

    @Test
    void confirmedAndCancelledAreFinal() {
        for (OrderStatus done : new OrderStatus[] {OrderStatus.CONFIRMED, OrderStatus.CANCELLED}) {
            assertThat(done.isFinal()).isTrue();
            for (OrderStatus next : OrderStatus.values()) {
                assertThat(done.canMoveTo(next)).as(done + " → " + next).isFalse();
            }
        }
        assertThatThrownBy(() -> OrderStatus.CANCELLED.requireMoveTo(OrderStatus.CONFIRMED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CANCELLED → CONFIRMED");
    }

    @Test
    void noStatusMovesToItself() {
        for (OrderStatus s : OrderStatus.values()) {
            assertThat(s.canMoveTo(s)).isFalse();
        }
    }
}
