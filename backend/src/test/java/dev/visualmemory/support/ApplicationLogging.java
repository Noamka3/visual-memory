package dev.visualmemory.support;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.ResourcePropertySource;

/**
 * Sets up logging from the application's own properties before the first test class runs, as the
 * application does when it starts, so that every test logs the same ECS JSON lines.
 *
 * <p>Without it, a test that starts no Spring context and runs before any test that does would
 * log through Logback's plain default instead, and what it sees would depend on the order of the
 * tests. Spring Boot's JSON encoder needs a Spring {@code Environment}, which is why this is not a
 * {@code logback-test.xml}. Later Spring contexts find the logging system already set up and keep
 * it: their {@code logging.level.*} properties still apply, a format of their own would not.
 * Registered for every test class through {@code META-INF/services} and
 * {@code junit-platform.properties}.
 */
public class ApplicationLogging implements BeforeAllCallback {

    private static final AtomicBoolean initialized = new AtomicBoolean();

    @Override
    public void beforeAll(ExtensionContext context) throws IOException {
        if (!initialized.compareAndSet(false, true)) {
            return;
        }
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addLast(new ResourcePropertySource("classpath:application.properties"));
        LoggingSystem system = LoggingSystem.get(ApplicationLogging.class.getClassLoader());
        system.beforeInitialize();
        system.initialize(new LoggingInitializationContext(environment), null, null);
    }
}
