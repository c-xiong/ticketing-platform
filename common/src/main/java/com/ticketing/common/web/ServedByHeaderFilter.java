package com.ticketing.common.web;

import java.io.IOException;

import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Adds "X-Served-By: <instance id>" to every response. Behind the gateway, with two instances of a
 * service, this shows which instance answered (load balancing made visible).
 */
public class ServedByHeaderFilter extends OncePerRequestFilter {

    private final String instanceId;

    public ServedByHeaderFilter(String instanceId) {
        this.instanceId = instanceId;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("X-Served-By", instanceId);
        chain.doFilter(request, response);
    }
}
