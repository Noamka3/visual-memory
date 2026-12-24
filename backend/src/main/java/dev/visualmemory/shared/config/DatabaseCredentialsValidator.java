package dev.visualmemory.shared.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.stereotype.Component;

/**
 * Fails fast at startup when the database password was not provided, instead of letting
 * the first connection attempt fail with a misleading authentication error.
 *
 * <p>It validates the effective {@link HikariDataSource} as it is created, before Flyway or
 * Hibernate use it. Integration tests supply their own {@code JdbcConnectionDetails} (a
 * Testcontainers database with per-run credentials), so they pass without extra configuration.
 * The error message never contains credential values.
 */
@Component
public class DatabaseCredentialsValidator implements BeanPostProcessor {

    static final String MISSING_PASSWORD_MESSAGE =
            "Database password is not configured. Set the BACKEND_DB_PASSWORD environment variable.";

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) {
        if (bean instanceof HikariDataSource dataSource) {
            requirePassword(dataSource);
        }
        return bean;
    }

    private void requirePassword(HikariDataSource dataSource) {
        String password = dataSource.getPassword();
        if (password == null || password.isBlank()) {
            throw new IllegalStateException(MISSING_PASSWORD_MESSAGE);
        }
    }
}
