package com.ticketing.ticket.payment;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import com.ticketing.ticket.payment.PaymentService.WebhookResult;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Verify, parse, process: the webhook's steps, shared by the endpoint and the simulator. */
@Component
class PaymentWebhook {

    private final WebhookSignature signature;
    private final JsonMapper json;
    private final PaymentService payments;

    PaymentWebhook(WebhookSignature signature, JsonMapper json, PaymentService payments) {
        this.signature = signature;
        this.json = json;
        this.payments = payments;
    }

    WebhookResult receive(String body, String signatureHeader, String idempotencyKey) {
        // Check the signature on the raw bytes before parsing anything an attacker could have sent.
        if (!signature.isValid(body, signatureHeader)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid webhook signature");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key header required (max 100 chars)");
        }
        PaymentNotification notification;
        try {
            notification = json.readValue(body, PaymentNotification.class);
        } catch (JacksonException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unreadable payment notification");
        }
        if (notification == null || !notification.isComplete()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Incomplete payment notification");
        }
        return payments.handle(idempotencyKey, notification);
    }
}
