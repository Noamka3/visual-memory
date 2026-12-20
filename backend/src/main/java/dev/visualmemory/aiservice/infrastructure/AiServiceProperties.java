package dev.visualmemory.aiservice.infrastructure;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Connection settings for the internal ai-service API ({@code app.ai-service.*}).
 *
 * <p>The base URL is bound as plain text and parsed by {@link #baseUri()}, whose error messages
 * never echo the configured value (it could contain credentials by mistake).
 */
@Validated
@ConfigurationProperties("app.ai-service")
public record AiServiceProperties(
        @NotBlank String baseUrl,
        @NotNull @DurationMin(millis = 100) @DurationMax(seconds = 30) Duration connectTimeout,
        @NotNull @DurationMin(millis = 100) @DurationMax(seconds = 60) Duration readTimeout) {

    private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https");

    /** Parses and validates the base URL: absolute http(s), a host, no credentials, query or fragment. */
    public URI baseUri() {
        URI uri = parse(baseUrl);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        require(ALLOWED_SCHEMES.contains(scheme), "must use http or https");
        require(uri.getHost() != null, "must contain a host");
        require(uri.getRawUserInfo() == null, "must not contain credentials");
        require(uri.getRawQuery() == null && uri.getRawFragment() == null, "must not contain a query or fragment");
        return uri;
    }

    private static URI parse(String value) {
        try {
            return new URI(value.strip());
        } catch (URISyntaxException ex) {
            throw invalid("is not a valid URI");
        }
    }

    private static void require(boolean condition, String rule) {
        if (!condition) {
            throw invalid(rule);
        }
    }

    private static IllegalStateException invalid(String rule) {
        return new IllegalStateException("AI_SERVICE_BASE_URL (app.ai-service.base-url) " + rule + ".");
    }
}
