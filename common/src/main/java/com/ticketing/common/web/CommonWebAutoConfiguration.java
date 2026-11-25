package com.ticketing.common.web;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Import;

/**
 * Registered in META-INF/spring/...AutoConfiguration.imports, so every service that has
 * this jar on its classpath gets the handler without component-scanning com.ticketing.common.
 * This is the same mechanism Spring Boot starters use.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Import(GlobalExceptionHandler.class)
public class CommonWebAutoConfiguration {
}
