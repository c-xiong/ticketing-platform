package com.ticketing.user.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import com.ticketing.user.user.Role;
import com.ticketing.user.user.User;
import com.ticketing.user.user.UserRepository;

/**
 * Demo accounts for local development (dev profile only). Created in code rather than in a SQL
 * migration because the password hash must come from the real PasswordEncoder.
 */
@Component
@Profile("dev")
class DevDataInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DevDataInitializer.class);
    static final String DEMO_PASSWORD = "password123";

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;

    DevDataInitializer(UserRepository users, PasswordEncoder passwordEncoder) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public void run(ApplicationArguments args) {
        create("alice@example.com", Role.USER);
        create("olivia@example.com", Role.ORGANIZER);
    }

    private void create(String email, Role role) {
        if (!users.existsByEmail(email)) {
            users.save(new User(email, passwordEncoder.encode(DEMO_PASSWORD), role));
            log.info("Created demo account {} ({}) with password '{}'", email, role, DEMO_PASSWORD);
        }
    }
}
