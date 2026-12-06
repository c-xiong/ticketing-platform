package com.ticketing.ticket.payment;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The payments table: one row per idempotency key. */
@Repository
class PaymentRepository {

    record StoredPayment(long id, long orderId, PaymentOutcome outcome) { }

    private final JdbcClient jdbc;

    PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims the idempotency key. If another transaction is inserting the same key, this waits
     * for it (unique index) and then does nothing; it never processes the same key twice.
     * @return the new row's id, or empty if the key was seen before
     */
    Optional<Long> claim(String idempotencyKey, PaymentNotification n) {
        return jdbc.sql("""
                        INSERT INTO payments (idempotency_key, provider_payment_id, order_id, amount_cents,
                                              currency, provider_status, outcome)
                        VALUES (:key, :paymentId, :orderId, :amount, :currency, :status, 'PROCESSING')
                        ON CONFLICT (idempotency_key) DO NOTHING
                        RETURNING id
                        """)
                .param("key", idempotencyKey)
                .param("paymentId", n.paymentId())
                .param("orderId", n.orderId())
                .param("amount", n.amountCents())
                .param("currency", n.currency())
                .param("status", n.status())
                .query(Long.class)
                .optional();
    }

    Optional<StoredPayment> findByKey(String idempotencyKey) {
        return jdbc.sql("SELECT id, order_id, outcome FROM payments WHERE idempotency_key = :key")
                .param("key", idempotencyKey)
                .query((rs, n) -> new StoredPayment(rs.getLong("id"), rs.getLong("order_id"),
                        PaymentOutcome.valueOf(rs.getString("outcome"))))
                .optional();
    }

    void recordOutcome(long id, PaymentOutcome outcome) {
        jdbc.sql("UPDATE payments SET outcome = :outcome WHERE id = :id")
                .param("outcome", outcome.name())
                .param("id", id)
                .update();
    }
}
