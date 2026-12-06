package com.ticketing.ticket.payment;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.ticketing.ticket.order.Order;
import com.ticketing.ticket.order.OrderService;
import com.ticketing.ticket.payment.PaymentService.WebhookResult;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import tools.jackson.databind.json.JsonMapper;

@RestController
@Tag(name = "Payments", description = "The provider's webhook, and a simulator that plays the provider")
class PaymentController {

    private final PaymentWebhook webhook;
    private final WebhookSignature signature;
    private final OrderService orders;
    private final PaymentProperties props;
    private final JsonMapper json;

    PaymentController(PaymentWebhook webhook, WebhookSignature signature, OrderService orders,
                      PaymentProperties props, JsonMapper json) {
        this.webhook = webhook;
        this.signature = signature;
        this.orders = orders;
        this.props = props;
        this.json = json;
    }

    /**
     * Called by the payment provider. The body is taken as a String so the signature is checked
     * on exactly the bytes that were signed.
     */
    @PostMapping(path = "/api/payments/webhook", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Payment notification from the provider (HMAC-signed; one effect per Idempotency-Key)")
    WebhookResult webhook(@RequestBody String body,
                          @RequestHeader(name = WebhookSignature.HEADER, required = false) String signatureHeader,
                          @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        return webhook.receive(body, signatureHeader, idempotencyKey);
    }

    /**
     * Development stand-in for a checkout page: pays the order in full, the way the provider would
     * report it (signed body, fresh idempotency key) and through the same webhook code.
     */
    @PostMapping("/api/orders/{id}/pay")
    @Operation(summary = "Simulate a successful payment of my order (development only)")
    @SecurityRequirement(name = "bearer")
    WebhookResult pay(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        if (!props.simulatorEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        Order order = orders.getOwn(id, Long.parseLong(jwt.getSubject()));
        String body = json.writeValueAsString(new PaymentNotification(order.id(),
                "pay_" + UUID.randomUUID(), order.amountCents(), order.currency(), PaymentNotification.SUCCEEDED));
        return webhook.receive(body, signature.sign(body), UUID.randomUUID().toString());
    }
}
