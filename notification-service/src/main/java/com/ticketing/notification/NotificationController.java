package com.ticketing.notification;

import java.util.List;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.notification.NotificationService.Notification;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@Tag(name = "Notifications", description = "What we told you about your orders (the emails, as sent)")
@SecurityRequirement(name = "bearer")
class NotificationController {

    private final NotificationService notifications;

    NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    @GetMapping("/api/notifications/mine")
    @Operation(summary = "My notifications, newest first")
    List<Notification> mine(@AuthenticationPrincipal Jwt jwt) {
        return notifications.mine(Long.parseLong(jwt.getSubject()));
    }
}
