package dev.visualmemory.video.application;

import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Runs queries in one new transaction that is read-only and {@code REPEATABLE READ}: in
 * PostgreSQL every statement of such a transaction sees the snapshot taken by its first statement.
 *
 * <p>The transaction holds one pooled connection for the duration of the queries and nothing
 * else. It refuses to run inside an existing transaction, which would keep its owner's isolation
 * level and stay open after the queries.
 *
 * <p>A failing query is rethrown unchanged after the transaction was rolled back. If the rollback
 * fails as well (typically because the connection is gone), that failure is attached to the
 * original as suppressed and does not replace it: the first failure says what went wrong. With
 * Spring's declarative transactions the rollback's failure replaces the query's, and a lost
 * connection is then reported as an error that cannot be classified.
 */
final class SnapshotRead {

    private static final TransactionDefinition DEFINITION = definition();

    private final PlatformTransactionManager transactionManager;

    SnapshotRead(PlatformTransactionManager transactionManager) {
        this.transactionManager = Objects.requireNonNull(transactionManager, "transaction manager is required");
    }

    /** Runs {@code queries} in a new read-only {@code REPEATABLE READ} transaction and returns their result. */
    <T> T read(Supplier<T> queries) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("a snapshot read must not run inside an existing transaction");
        }
        TransactionStatus transaction = transactionManager.getTransaction(DEFINITION);
        T result;
        try {
            result = queries.get();
        } catch (RuntimeException | Error failure) {
            rollbackKeeping(failure, transaction);
            throw failure;
        }
        transactionManager.commit(transaction);
        return result;
    }

    private void rollbackKeeping(Throwable failure, TransactionStatus transaction) {
        try {
            transactionManager.rollback(transaction);
        } catch (RuntimeException | Error rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private static TransactionDefinition definition() {
        DefaultTransactionDefinition definition = new DefaultTransactionDefinition();
        definition.setReadOnly(true);
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return definition;
    }
}
