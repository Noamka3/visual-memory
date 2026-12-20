package dev.visualmemory.support;

import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;

/**
 * JDBC connection details for the backend_app role in a test container.
 * {@link #toString()} never includes the password.
 */
final class BackendAppConnectionDetails implements JdbcConnectionDetails {

    private final String jdbcUrl;
    private final String username;
    private final String password;

    BackendAppConnectionDetails(String jdbcUrl, String username, String password) {
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
    }

    @Override
    public String getJdbcUrl() {
        return jdbcUrl;
    }

    @Override
    public String getUsername() {
        return username;
    }

    @Override
    public String getPassword() {
        return password;
    }

    @Override
    public String toString() {
        return "BackendAppConnectionDetails[jdbcUrl=" + jdbcUrl + ", username=" + username + ", password=****]";
    }
}
