package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import org.junit.jupiter.api.Test;

class ServerErrorLogTest {

    @Test
    void namesTheExceptionClassesWithoutTheirMessages() {
        String classes = ServerErrorLog.causeClasses(
                new IllegalStateException("secret-1", new UncheckedIOException(new IOException("secret-2"))));

        assertThat(classes).isEqualTo(
                "java.lang.IllegalStateException <- java.io.UncheckedIOException <- java.io.IOException");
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
