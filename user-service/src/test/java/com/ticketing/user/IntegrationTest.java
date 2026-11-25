package com.ticketing.user;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Full application on a random port, backed by Testcontainers; signing key generated under target/. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.auth.private-key-path=target/test-keys/jwt-private.pem",
        "app.auth.generate-key-if-missing=true",
        "app.auth.cookie-secure=false"
})
@Import(TestcontainersConfiguration.class)
public @interface IntegrationTest {
}
