package dev.visualmemory.aiservice.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AiServicePropertiesTest {

    private static final Duration VALID_TIMEOUT = Duration.ofSeconds(2);
    private static final ValidatorFactory VALIDATOR_FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = VALIDATOR_FACTORY.getValidator();

    @AfterAll
    static void closeValidator() {
        VALIDATOR_FACTORY.close();
    }

    private static AiServiceProperties withUrl(String baseUrl) {
        return new AiServiceProperties(baseUrl, VALID_TIMEOUT, VALID_TIMEOUT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:8000", "https://ai-service.internal", "http://ai-service:8000/"})
    void acceptsAbsoluteHttpUrls(String baseUrl) {
        assertThat(withUrl(baseUrl).baseUri().getHost()).isNotBlank();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ftp://ai-service", "file:///etc/passwd", "127.0.0.1:8000", "/health", "http://",
        "http://ai-service?debug=1", "http://ai-service#x", "http://bad host"
    })
    void rejectsUnsupportedUrls(String baseUrl) {
        assertThatThrownBy(() -> withUrl(baseUrl).baseUri())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("AI_SERVICE_BASE_URL");
    }

    /**
     * {@code http:/health} has no authority at all. An underscore is not allowed in a host name, so
     * {@code java.net.URI} reads {@code ai_service:8000} as a registry-based authority, with no host
     * and no user info: the host rule is the only one that stops it, credentials included.
     */
    @ParameterizedTest
    @ValueSource(strings = {"http:/health", "http://ai_service:8000", "http://admin:s3cret-value@ai_service:8000"})
    void rejectsUrlsWithoutAHostWithoutEchoingThem(String baseUrl) {
        assertThatThrownBy(() -> withUrl(baseUrl).baseUri())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("AI_SERVICE_BASE_URL (app.ai-service.base-url) must contain a host.")
                .hasNoCause();
    }

    @Test
    void rejectsCredentialsWithoutEchoingThem() {
        assertThatThrownBy(() -> withUrl("http://admin:s3cret-value@ai-service:8000").baseUri())
                .hasMessageContaining("must not contain credentials")
                .hasMessageNotContaining("s3cret-value")
                .hasMessageNotContaining("admin")
                .hasNoCause();
    }

    @Test
    void invalidUriErrorsDoNotEchoTheValue() {
        assertThatThrownBy(() -> withUrl("http://s3cret value@host").baseUri())
                .hasMessageNotContaining("s3cret")
                .hasNoCause();
    }

    @Test
    void acceptsBoundedTimeouts() {
        assertThat(VALIDATOR.validate(withUrl("http://127.0.0.1:8000"))).isEmpty();
        assertThat(VALIDATOR.validate(new AiServiceProperties("http://x", Duration.ofMillis(100), Duration.ofMillis(100)))).isEmpty();
        assertThat(VALIDATOR.validate(new AiServiceProperties("http://x", Duration.ofSeconds(30), Duration.ofSeconds(60)))).isEmpty();
    }

    @Test
    void rejectsMissingOrUnboundedTimeouts() {
        assertThat(violations(new AiServiceProperties("http://x", null, VALID_TIMEOUT))).containsExactly("connectTimeout");
        assertThat(violations(new AiServiceProperties("http://x", Duration.ofMillis(10), VALID_TIMEOUT))).containsExactly("connectTimeout");
        assertThat(violations(new AiServiceProperties("http://x", Duration.ofMinutes(1), VALID_TIMEOUT))).containsExactly("connectTimeout");
        assertThat(violations(new AiServiceProperties("http://x", VALID_TIMEOUT, Duration.ofMinutes(2)))).containsExactly("readTimeout");
        assertThat(violations(new AiServiceProperties("http://x", Duration.ofMillis(99), VALID_TIMEOUT))).containsExactly("connectTimeout");
        assertThat(violations(new AiServiceProperties("http://x", Duration.ofMillis(30_001), VALID_TIMEOUT))).containsExactly("connectTimeout");
        assertThat(violations(new AiServiceProperties("http://x", VALID_TIMEOUT, null))).containsExactly("readTimeout");
        assertThat(violations(new AiServiceProperties("http://x", VALID_TIMEOUT, Duration.ofMillis(99)))).containsExactly("readTimeout");
        assertThat(violations(new AiServiceProperties("http://x", VALID_TIMEOUT, Duration.ofMillis(60_001)))).containsExactly("readTimeout");
    }

    @Test
    void rejectsABlankBaseUrl() {
        assertThat(violations(new AiServiceProperties(" ", VALID_TIMEOUT, VALID_TIMEOUT))).containsExactly("baseUrl");
    }

    private static Set<String> violations(AiServiceProperties properties) {
        Set<ConstraintViolation<AiServiceProperties>> violations = VALIDATOR.validate(properties);
        return violations.stream().map(v -> v.getPropertyPath().toString()).collect(java.util.stream.Collectors.toSet());
    }
}
