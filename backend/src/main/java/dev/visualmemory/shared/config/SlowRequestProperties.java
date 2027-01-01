package dev.visualmemory.shared.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * How slowly a client may send the body of a request ({@code app.slow-requests.*}).
 *
 * @param maxPause           the longest time without a single byte
 * @param period             after each such period of waiting for the client, the speed is checked
 * @param minBytesPerSecond  the lowest average speed in a period
 */
@ConfigurationProperties("app.slow-requests")
public record SlowRequestProperties(Duration maxPause, Duration period, DataSize minBytesPerSecond) {

    private static final Duration SHORTEST = Duration.ofSeconds(1);
    private static final Duration LONGEST = Duration.ofMinutes(10);
    private static final DataSize SLOWEST = DataSize.ofBytes(1);
    private static final DataSize FASTEST = DataSize.ofMegabytes(100);

    public SlowRequestProperties {
        requireDuration(maxPause, "BACKEND_SLOW_REQUEST_MAX_PAUSE (app.slow-requests.max-pause)");
        requireDuration(period, "BACKEND_SLOW_REQUEST_PERIOD (app.slow-requests.period)");
        boolean isSpeedAllowed = minBytesPerSecond != null
                && minBytesPerSecond.compareTo(SLOWEST) >= 0
                && minBytesPerSecond.compareTo(FASTEST) <= 0;
        if (!isSpeedAllowed) {
            throw new IllegalStateException("BACKEND_SLOW_REQUEST_MIN_BYTES_PER_SECOND"
                    + " (app.slow-requests.min-bytes-per-second) must be between 1B and 100MB.");
        }
    }

    private static void requireDuration(Duration value, String setting) {
        if (value == null || value.compareTo(SHORTEST) < 0 || value.compareTo(LONGEST) > 0) {
            throw new IllegalStateException(setting + " must be between 1s and 10m.");
        }
    }
}
