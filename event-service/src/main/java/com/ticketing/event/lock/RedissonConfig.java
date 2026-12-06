package com.ticketing.event.lock;

import java.time.Duration;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.data.redis.autoconfigure.DataRedisConnectionDetails;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class RedissonConfig {

    /**
     * A Redisson client for the same Redis that Spring Data Redis uses. The connection details come
     * from Spring Boot (spring.data.redis.* or, in tests, the Testcontainers container).
     */
    @Bean(destroyMethod = "shutdown")
    RedissonClient redissonClient(DataRedisConnectionDetails redis,
                                  @Value("${app.jobs.lock-watchdog-timeout:30s}") Duration watchdogTimeout) {
        DataRedisConnectionDetails.Standalone standalone = redis.getStandalone();
        Config config = new Config();
        config.setLockWatchdogTimeout(watchdogTimeout.toMillis());
        SingleServerConfig server = config.useSingleServer()
                .setAddress("redis://" + standalone.getHost() + ":" + standalone.getPort())
                .setDatabase(standalone.getDatabase());
        if (redis.getPassword() != null) {
            server.setPassword(redis.getPassword());
        }
        return Redisson.create(config);
    }
}
