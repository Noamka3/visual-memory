package dev.visualmemory.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * A JDBC connection to the test container as the ai-service role (ai_app), used to verify
 * cross-schema privileges from the other service's side.
 *
 * <p>Deliberately not a {@link javax.sql.DataSource} bean, so Spring Boot's own data source
 * (backend_app) stays the only one. The password never leaves this class.
 */
public final class AiAppJdbc {

    public static final String AI_ROLE = "ai_app";

    private final JdbcTemplate jdbc;

    AiAppJdbc(String jdbcUrl, String password) {
        this.jdbc = new JdbcTemplate(new DriverManagerDataSource(jdbcUrl, AI_ROLE, password));
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    @Override
    public String toString() {
        return "AiAppJdbc[username=" + AI_ROLE + ", password=****]";
    }
}
