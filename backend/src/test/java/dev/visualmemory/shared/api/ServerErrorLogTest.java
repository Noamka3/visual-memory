package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.LogEvents;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class ServerErrorLogTest {

    @Test
    void namesTheExceptionClassesWithoutTheirMessages() {
        String classes = ServerErrorLog.causeClasses(
                new IllegalStateException("secret-1", new UncheckedIOException(new IOException("secret-2"))));

        assertThat(classes).isEqualTo(
                "java.lang.IllegalStateException <- java.io.UncheckedIOException <- java.io.IOException");
    }

    @Test
    void aDatabaseErrorIsLoggedWithItsSqlStateAndNeverItsMessage(CapturedOutput output) {
        Logger log = LoggerFactory.getLogger(ServerErrorLogTest.class);

        ServerErrorLog.log(log, "DATABASE_FAILED", "/api/v1/videos", new IllegalStateException("secret-1",
                new SQLException("Failing row contains (secret-2)", "23514")));
        ServerErrorLog.log(log, "INTERNAL_ERROR", "/other", new IllegalStateException("secret-3"));

        LogEvents logs = LogEvents.of(output);
        assertThat(logs.from(ServerErrorLogTest.class)).extracting(LogEvents.Event::message).containsExactly(
                "API request failed: code=DATABASE_FAILED, route=/api/v1/videos, "
                        + "exceptions=java.lang.IllegalStateException <- java.sql.SQLException, sqlState=23514",
                "API request failed: code=INTERNAL_ERROR, route=/other, exceptions=java.lang.IllegalStateException");
        assertThat(logs.from(ServerErrorLogTest.class)).extracting(LogEvents.Event::level).containsOnly("ERROR");
        assertThat(logs.text()).doesNotContain("secret-").doesNotContain("Failing row");
    }

    @Test
    void stopsAfterABoundedNumberOfCauses() {
        Throwable failure = new IOException("root");
        for (int i = 0; i < 20; i++) {
            failure = new IllegalStateException(failure);
        }

        assertThat(ServerErrorLog.causeClasses(failure).split(" <- ")).hasSize(ServerErrorLog.MAX_CAUSE_DEPTH);
    }

    @Test
    void aCauseCycleDoesNotLoop() {
        IllegalStateException first = new IllegalStateException();
        IllegalArgumentException second = new IllegalArgumentException(first);
        first.initCause(second);

        assertThat(ServerErrorLog.causeClasses(first).split(" <- ")).hasSize(ServerErrorLog.MAX_CAUSE_DEPTH);
    }
}
