package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestConfiguration;

/**
 * Counts finished requests that carry {@link #HEADER}, so a test can wait for the one request it
 * cannot see the end of, and not be satisfied by a late notice from another test's request.
 * Spring Boot registers {@code ServletRequestListener} beans with the embedded server.
 */
@TestConfiguration(proxyBeanMethods = false)
class FinishedRequests implements ServletRequestListener {

    static final String HEADER = "X-Test-Tracked";

    private final AtomicInteger finished = new AtomicInteger();

    @Override
    public void requestDestroyed(ServletRequestEvent event) {
        if (event.getServletRequest() instanceof HttpServletRequest request && request.getHeader(HEADER) != null) {
            finished.incrementAndGet();
        }
    }

    int count() {
        return finished.get();
    }

    /** Waits until exactly {@code expected} tracked requests have finished, or fails after {@code timeout}. */
    void awaitCount(int expected, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (finished.get() < expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(finished.get()).as("tracked requests the server finished").isEqualTo(expected);
    }
}
