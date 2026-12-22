package dev.visualmemory.shared.api;

import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * Tells a database that cannot be reached from a database that answered with an error, by what
 * the exception and its causes are: never by a message.
 *
 * <p>Unavailable (the client may try again later, {@code 503}), when found anywhere in the cause
 * chain:
 * <ul>
 *   <li>Spring classified the failure as a lost resource;</li>
 *   <li>a JDBC connection exception: no connection from the pool in time, or the database could
 *       not be connected to;</li>
 *   <li>an SQLSTATE of class 08 (connection exception), 57P (the server is shutting down or
 *       starting) or 53300 (too many connections). This covers a connection lost while a
 *       transaction was started, or while a query, a commit or a rollback ran.</li>
 * </ul>
 * Everything else is a failure of the request itself ({@code 500}): a rejected statement, a
 * mapping error, stored data that breaks a rule. A transaction that could not be started is not
 * unavailability by itself: Spring wraps every failure to begin one in the same exception, also a
 * configuration or programming error, so only its causes decide.
 */
public final class DatabaseFailures {

    /** Deeper than any wrapping seen from Spring, Hibernate and the driver; a cause cycle cannot loop. */
    static final int MAX_CAUSE_DEPTH = 10;

    private static final Pattern SQL_STATE = Pattern.compile("[0-9A-Z]{5}");

    private DatabaseFailures() {
    }

    public static boolean isUnavailable(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof DataAccessResourceFailureException
                    || current instanceof SQLTransientConnectionException
                    || current instanceof SQLNonTransientConnectionException
                    || current instanceof SQLException sql && isConnectionState(sql.getSQLState())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * The SQLSTATE of the first SQL exception in the cause chain, when it has the standard form
     * of five upper-case letters or digits: a code, safe to log, unlike the exception's message.
     */
    public static Optional<String> sqlState(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                return state != null && SQL_STATE.matcher(state).matches() ? Optional.of(state) : Optional.empty();
            }
            current = current.getCause();
        }
        return Optional.empty();
    }

    private static boolean isConnectionState(String sqlState) {
        return sqlState != null
                && (sqlState.startsWith("08") || sqlState.startsWith("57P") || sqlState.equals("53300"));
    }
}
