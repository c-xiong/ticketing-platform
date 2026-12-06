package com.ticketing.ticket.order;

import java.util.List;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Orders for paid events; one per held seat")
@SecurityRequirement(name = "bearer")
class OrderController {

    private final OrderService orders;

    OrderController(OrderService orders) {
        this.orders = orders;
    }

    @GetMapping("/mine")
    @Operation(summary = "My orders, newest first")
    List<Order> mine(@AuthenticationPrincipal Jwt jwt) {
        return orders.mine(userId(jwt));
    }

    @GetMapping("/{id}")
    @Operation(summary = "One of my orders (404 for anyone else's)")
    Order get(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        return orders.getOwn(id, userId(jwt));
    }

    static long userId(Jwt jwt) {
        return Long.parseLong(jwt.getSubject());
    }
}
