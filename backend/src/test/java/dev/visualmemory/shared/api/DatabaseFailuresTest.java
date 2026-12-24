package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

class DatabaseFailuresTest {

    @Test
    void aTransactionThatCouldNotStartIsUnavailableOnlyWhenAConnectionProblemCausedIt() {
        assertThat(DatabaseFailures.isUnavailable(new CannotCreateTransactionException("x",
                new SQLTransientConnectionException("pool timeout")))).as("no connection from the pool").isTrue();
        assertThat(DatabaseFailures.isUnavailable(new CannotCreateTransactionException("x",
                new RuntimeException("hibernate", new SQLException("refused", "08001"))))).as("cannot connect").isTrue();
        assertThat(DatabaseFailures.isUnavailable(new CannotCreateTransactionException("x",
                new SQLException("too many clients", "53300")))).isTrue();

        assertThat(DatabaseFailures.isUnavailable(new CannotCreateTransactionException("x"))).as("no cause").isFalse();
        assertThat(DatabaseFailures.isUnavailable(new CannotCreateTransactionException("x",
                new IllegalStateException("misconfigured")))).as("a programming or configuration error").isFalse();
        assertThat(DatabaseFailures.isUnavailable(new CannotCreateTransactionException("x",
                new SQLException("isolation level not supported", "0A000")))).as("a rejected setting").isFalse();
    }

    @Test
    void theSqlStateIsTheFirstSqlExceptionsWhenItIsAStandardCode() {
        assertThat(DatabaseFailures.sqlState(wrapped(new SQLException("secret", "23514")))).contains("23514");
        assertThat(DatabaseFailures.sqlState(new CannotCreateTransactionException("x",
                new SQLTransientConnectionException("timeout", "08001")))).contains("08001");
        assertThat(DatabaseFailures.sqlState(wrapped(new SQLException("no state")))).isEmpty();
        assertThat(DatabaseFailures.sqlState(wrapped(new SQLException("x", "secret value")))).isEmpty();
        assertThat(DatabaseFailures.sqlState(wrapped(new SQLException("x", "2350")))).isEmpty();
        // A code must be the whole state, not merely appear in it.
        assertThat(DatabaseFailures.sqlState(wrapped(new SQLException("x", "235140")))).isEmpty();
        assertThat(DatabaseFailures.sqlState(wrapped(new SQLException("x", "x23514")))).isEmpty();
        assertThat(DatabaseFailures.sqlState(wrapped(new SQLException("x", "Failing row 23514")))).isEmpty();
        assertThat(DatabaseFailures.sqlState(new IllegalStateException("x"))).isEmpty();
        assertThat(DatabaseFailures.sqlState(null)).isEmpty();
        assertThat(DatabaseFailures.sqlState(nested(DatabaseFailures.MAX_CAUSE_DEPTH, new SQLException("x", "08006"))))
                .isEmpty();
    }

    @Test
    void aLostResourceIsUnavailable() {
        assertThat(DatabaseFailures.isUnavailable(new DataAccessResourceFailureException("x"))).isTrue();
    }

    @Test
    void jdbcConnectionExceptionsAreUnavailableWhateverWrapsThem() {
        assertThat(DatabaseFailures.isUnavailable(wrapped(new SQLTransientConnectionException("pool timeout")))).isTrue();
        assertThat(DatabaseFailures.isUnavailable(wrapped(new SQLNonTransientConnectionException("closed")))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"08000", "08001", "08003", "08006", "57P01", "57P02", "57P03", "53300"})
    void connectionSqlStatesAreUnavailableWhateverWrapsThem(String state) {
        assertThat(DatabaseFailures.isUnavailable(wrapped(new SQLException("x", state)))).isTrue();
        assertThat(DatabaseFailures.isUnavailable(new TransactionSystemException("commit failed", new SQLException("x", state))))
                .isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"23505", "42P01", "22P02", "40001", "25006", "57014", "53100", "53200", "0A000", "80000", "5708"})
    void otherSqlStatesAreFailuresOfTheRequest(String state) {
        assertThat(DatabaseFailures.isUnavailable(wrapped(new SQLException("x", state)))).isFalse();
    }

    @Test
    void anSqlExceptionWithoutAStateIsAFailureOfTheRequest() {
        assertThat(DatabaseFailures.isUnavailable(wrapped(new SQLException("x")))).isFalse();
    }

    @Test
    void otherPersistenceFailuresAndCorruptedDataAreFailuresOfTheRequest() {
        assertThat(DatabaseFailures.isUnavailable(new DataIntegrityViolationException("x"))).isFalse();
        assertThat(DatabaseFailures.isUnavailable(
                new InvalidDataAccessApiUsageException("x", new IllegalStateException("stored status is not known"))))
                .isFalse();
        assertThat(DatabaseFailures.isUnavailable(new TransactionSystemException("x"))).isFalse();
        assertThat(DatabaseFailures.isUnavailable(new IllegalStateException("x"))).isFalse();
        assertThat(DatabaseFailures.isUnavailable(null)).isFalse();
    }

    @Test
    void looksOnlyAsDeepAsTheLimitAndSurvivesACauseCycle() {
        assertThat(DatabaseFailures.isUnavailable(nested(DatabaseFailures.MAX_CAUSE_DEPTH - 1, new SQLException("x", "08006"))))
                .isTrue();
        assertThat(DatabaseFailures.isUnavailable(nested(DatabaseFailures.MAX_CAUSE_DEPTH, new SQLException("x", "08006"))))
                .isFalse();

        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", first);
        first.initCause(second);
        assertThat(DatabaseFailures.isUnavailable(first)).isFalse();
    }

    private static Throwable wrapped(SQLException cause) {
        return new JpaSystemException(new RuntimeException("hibernate", new RuntimeException("jdbc", cause)));
    }

    /** {@code root} below {@code wrappers} wrapping exceptions. */
    private static Throwable nested(int wrappers, Throwable root) {
        Throwable current = root;
        for (int i = 0; i < wrappers; i++) {
            current = new RuntimeException("wrapper " + i, current);
        }
        return current;
    }
}
