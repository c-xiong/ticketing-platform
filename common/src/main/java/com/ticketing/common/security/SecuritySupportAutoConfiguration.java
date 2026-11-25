package com.ticketing.common.security;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** Active only in services that have Spring Security's JWT support on the classpath. */
@AutoConfiguration
@ConditionalOnClass(Jwt.class)
@EnableConfigurationProperties(JwtProperties.class)
@Import(SecurityExceptionHandler.class)
public class SecuritySupportAutoConfiguration {

    @Bean
    ProblemDetailSecurityHandlers problemDetailSecurityHandlers(
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver resolver) {
        return new ProblemDetailSecurityHandlers(resolver);
    }
}
