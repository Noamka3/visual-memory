package dev.visualmemory.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Applies the project's real database bootstrap (infra/postgres/bootstrap) inside a test
 * container with psql, so tests get the same roles, schemas and privileges as development.
 */
final class DatabaseBootstrap {

    static final String BOOTSTRAP_SQL_RELATIVE_PATH = "infra/postgres/bootstrap/01-roles-and-schemas.sql";

    private DatabaseBootstrap() {
    }

    /** Finds the bootstrap SQL by walking up from the working directory to the repository root. */
    static Path locateBootstrapSql() {
        Path directory = Path.of("").toAbsolutePath();
        while (directory != null) {
            Path candidate = directory.resolve(BOOTSTRAP_SQL_RELATIVE_PATH);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            directory = directory.getParent();
        }
        throw new IllegalStateException("Database bootstrap SQL not found: " + BOOTSTRAP_SQL_RELATIVE_PATH);
    }

    /**
     * Runs the bootstrap file (already copied into the container) as the container's admin
     * over the local socket. Secret values are redacted from any error output.
     */
    static void apply(PostgreSQLContainer postgres, String sqlPathInContainer, Collection<String> secrets) {
        ExecResult result = exec(postgres,
                "psql", "-X", "-q", "-v", "ON_ERROR_STOP=1", "--single-transaction",
                "-U", postgres.getUsername(), "-d", postgres.getDatabaseName(),
                "-f", sqlPathInContainer);
        if (result.getExitCode() != 0) {
            throw new IllegalStateException("Database bootstrap failed (exit " + result.getExitCode() + "): "
                    + redact(result.getStderr(), secrets));
        }
    }

    private static ExecResult exec(PostgreSQLContainer postgres, String... command) {
        try {
            return postgres.execInContainer(command);
        } catch (IOException exception) {
            throw new IllegalStateException("Could not run database bootstrap in the test container", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while running database bootstrap", exception);
        }
    }

    private static String redact(String text, Collection<String> secrets) {
        String redacted = text;
        for (String secret : secrets) {
            redacted = redacted.replace(secret, "****");
        }
        return redacted;
    }
}
