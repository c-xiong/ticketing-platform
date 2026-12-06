package com.ticketing.ticket.payment;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param webhookSecret    shared with the payment provider; signs every webhook body (HMAC-SHA256)
 * @param simulatorEnabled offer POST /api/orders/{id}/pay, which plays the provider: it signs a
 *                         notification and feeds it through the real webhook path. Off in production.
 */
@ConfigurationProperties("app.payments")
public record PaymentProperties(
        String webhookSecret,
        @DefaultValue("false") boolean simulatorEnabled) {

    public PaymentProperties {
        if (webhookSecret == null || webhookSecret.length() < 16) {
            throw new IllegalArgumentException("app.payments.webhook-secret must be set (at least 16 characters)");
        }
    }
}
