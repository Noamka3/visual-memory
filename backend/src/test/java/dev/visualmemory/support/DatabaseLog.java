package dev.visualmemory.support;

import java.time.Duration;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The server log of the test database. An entry arrives a little later than the answer to its statement. */
public final class DatabaseLog {

    private static final Duration PATIENCE = Duration.ofSeconds(10);
    private static final long PAUSE_MILLIS = 50;

    private DatabaseLog() {
    }

    /** The whole log, as soon as it contains {@code text}. Fails if that takes too long. */
    public static String containing(PostgreSQLContainer postgres, String text) throws InterruptedException {
        long deadline = System.nanoTime() + PATIENCE.toNanos();
        String log = postgres.getLogs();
        while (!log.contains(text)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the database's log did not arrive in time");
            }
            Thread.sleep(PAUSE_MILLIS);
            log = postgres.getLogs();
        }
        return log;
    }
}
