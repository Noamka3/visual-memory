package dev.visualmemory.shared.config;

import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The application's clock: UTC, ticking in whole microseconds. PostgreSQL stores timestamps with
 * microsecond precision, so an instant taken from this clock is exactly the one saved and read
 * back. Services take it by injection, so tests can use a fixed clock.
 */
@Configuration(proxyBeanMethods = false)
public class TimeConfiguration {

    static final Duration DATABASE_TIMESTAMP_PRECISION = Duration.of(1, ChronoUnit.MICROS);

    @Bean
    Clock clock() {
        return Clock.tick(Clock.systemUTC(), DATABASE_TIMESTAMP_PRECISION);
    }
}
