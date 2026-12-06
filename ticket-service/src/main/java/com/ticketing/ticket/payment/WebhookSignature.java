package com.ticketing.ticket.payment;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

/**
 * The webhook has no user token: anyone on the internet could call it. The provider proves it
 * sent the body by an HMAC-SHA256 over the exact bytes with a secret only the two parties know,
 * sent as "X-Signature: sha256=&lt;hex&gt;". A changed body or a wrong secret gives a different value.
 */
@Component
public class WebhookSignature {

    public static final String HEADER = "X-Signature";
    private static final String PREFIX = "sha256=";

    private final byte[] secret;

    WebhookSignature(PaymentProperties props) {
        this.secret = props.webhookSecret().getBytes(StandardCharsets.UTF_8);
    }

    public String sign(String body) {
        return PREFIX + HexFormat.of().formatHex(hmac(body));
    }

    public boolean isValid(String body, String header) {
        if (body == null || header == null || !header.startsWith(PREFIX)) {
            return false;
        }
        byte[] expected = hmac(body);
        byte[] given;
        try {
            given = HexFormat.of().parseHex(header.substring(PREFIX.length()));
        } catch (IllegalArgumentException e) {
            return false;
        }
        // Constant-time comparison: the time taken doesn't reveal how many leading bytes matched.
        return MessageDigest.isEqual(expected, given);
    }

    private byte[] hmac(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
