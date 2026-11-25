package com.ticketing.common.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;

/**
 * Titles the generated OpenAPI spec after the service (spring.application.name).
 * Only active when springdoc is on the classpath; a service can still define its own OpenAPI bean.
 */
@AutoConfiguration
@ConditionalOnClass(OpenAPI.class)
public class OpenApiAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    OpenAPI openApi(@Value("${spring.application.name}") String serviceName) {
        return new OpenAPI().info(new Info()
                .title(serviceName + " API")
                .version("v1")
                .description("Errors are returned as RFC 9457 application/problem+json."));
    }
}
