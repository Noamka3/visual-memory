package dev.visualmemory.shared.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;

class DatabaseCredentialsValidatorTest {

    private final DatabaseCredentialsValidator validator = new DatabaseCredentialsValidator();

    @Test
    void rejectsDataSourceWithoutPassword() {
        HikariDataSource dataSource = new HikariDataSource();

        assertThatThrownBy(() -> validator.postProcessBeforeInitialization(dataSource, "dataSource"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BACKEND_DB_PASSWORD");
    }

    @Test
    void rejectsDataSourceWithBlankPassword() {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPassword("   ");

        assertThatThrownBy(() -> validator.postProcessBeforeInitialization(dataSource, "dataSource"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BACKEND_DB_PASSWORD");
    }

    @Test
    void acceptsDataSourceWithPassword() {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPassword("any-non-blank-value");

        assertThatNoException()
                .isThrownBy(() -> validator.postProcessBeforeInitialization(dataSource, "dataSource"));
    }

    @Test
    void ignoresBeansThatAreNotDataSources() {
        Object otherBean = new Object();

        Object result = validator.postProcessBeforeInitialization(otherBean, "otherBean");

        assertThat(result).isSameAs(otherBean);
    }
}
