package com.ticketing.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Stands in for an email provider: logs the email instead of sending it. Users live in
 * user-service, so a real version would look up the address there (or receive it in the event).
 */
@Component
class EmailSender {

    private static final Logger log = LoggerFactory.getLogger(EmailSender.class);

    void send(long userId, String subject, String body) {
        log.info("EMAIL to user {}: {} | {}", userId, subject, body);
    }
}
