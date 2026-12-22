package dev.visualmemory.shared.api;

import java.util.StringJoiner;
import org.slf4j.Logger;

/**
 * Logs a server-side (5xx) API failure without anything that came from the client or may contain
 * data: the stable code, the matched route template, the class names of the exception and its
 * causes and, for a database error, its SQLSTATE. Messages are never logged; database messages,
 * for example, contain row values.
 */
public final class ServerErrorLog {

    /** Enough to see the root cause behind a few wrappers; a cause cycle cannot loop. */
    static final int MAX_CAUSE_DEPTH = 5;

    private ServerErrorLog() {
    }

    public static void log(Logger log, String code, String route, Throwable failure) {
        String sqlState = DatabaseFailures.sqlState(failure).map(state -> ", sqlState=" + state).orElse("");
        log.error("API request failed: code={}, route={}, exceptions={}{}", code, route, causeClasses(failure),
                sqlState);
    }

    static String causeClasses(Throwable failure) {
        StringJoiner classes = new StringJoiner(" <- ");
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            classes.add(current.getClass().getName());
            current = current.getCause();
        }
        return classes.toString();
    }
}
