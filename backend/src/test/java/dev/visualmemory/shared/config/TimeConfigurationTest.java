package dev.visualmemory.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class TimeConfigurationTest {

    @Test
    void isTheUtcSystemClockTickingInWholeMicroseconds() {
        // A tick clock equals another with the same base clock and tick; sampling the instant would
        // not prove it, since some system clocks only have microsecond resolution anyway.
        assertThat(new TimeConfiguration().clock())
                .isEqualTo(Clock.tick(Clock.systemUTC(), Duration.ofNanos(1_000)));
    }
}
