package com.ticketing.ticket.payment;

import io.swagger.v3.oas.annotations.media.Schema;

/** What the payment provider posts to the webhook. */
@Schema(description = "A payment notification from the provider")
public record PaymentNotification(
        @Schema(example = "17") long orderId,
        @Schema(description = "The provider's id of the payment", example = "pay_3f9c") String paymentId,
        @Schema(example = "2500") long amountCents,
        @Schema(example = "CHF") String currency,
        @Schema(allowableValues = {"SUCCEEDED", "FAILED"}) String status) {

    public static final String SUCCEEDED = "SUCCEEDED";

    public boolean isComplete() {
        return orderId > 0 && paymentId != null && !paymentId.isBlank() && currency != null && status != null;
    }
}
