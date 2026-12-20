package dev.visualmemory.aiservice.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.aiservice.AiServiceClient;
import dev.visualmemory.support.AiServiceStub;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;

/**
 * Deterministic checks of the HTTP client wiring (no network). Enforcement of the read timeout
 * is verified over real sockets in {@link HttpAiServiceClientTimeoutTest}; enforcement of the
 * connect timeout is the JDK's job and has an opt-in network test there.
 */
class AiServiceClientConfigurationTest {

    private static final AiServiceProperties PROPERTIES =
            new AiServiceProperties("http://127.0.0.1:8000", Duration.ofMillis(1234), Duration.ofMillis(5678));

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(AiServiceClientConfiguration.class)
            .withBean(RestClient.Builder.class, RestClient::builder)
            .withPropertyValues(
                    "app.ai-service.base-url=http://127.0.0.1:8000",
                    "app.ai-service.connect-timeout=1s",
                    "app.ai-service.read-timeout=2s");

    @Test
    void appliesTheConfiguredConnectTimeout() {
        try (HttpClient httpClient = AiServiceClientConfiguration.httpClient(PROPERTIES)) {
            assertThat(httpClient.connectTimeout()).contains(Duration.ofMillis(1234));
        }
    }

    @Test
    void neverFollowsRedirects() {
        try (HttpClient httpClient = AiServiceClientConfiguration.httpClient(PROPERTIES)) {
            assertThat(httpClient.followRedirects()).isEqualTo(HttpClient.Redirect.NEVER);
        }
    }

    @Test
    void refusesToBuildAClientForAnInvalidBaseUrl() {
        AiServiceProperties withCredentials =
                new AiServiceProperties("http://user:pw@127.0.0.1:8000", Duration.ofSeconds(1), Duration.ofSeconds(1));

        try (HttpClient httpClient = AiServiceClientConfiguration.httpClient(withCredentials)) {
            assertThatThrownBy(() -> AiServiceClientConfiguration.aiServiceRestClient(
                    RestClient.builder(), httpClient, withCredentials))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageNotContaining("pw");
        }
    }

    @Test
    void springClosesTheHttpClientOnShutdown() {
        AtomicReference<HttpClient> httpClient = new AtomicReference<>();

        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(AiServiceClient.class);
            httpClient.set(context.getBean(HttpClient.class));
            assertThat(httpClient.get().isTerminated()).isFalse();
        });

        assertThat(httpClient.get().isTerminated()).isTrue();
    }

    @Test
    void startsWithoutContactingTheAiService() {
        contextRunner
                .withPropertyValues("app.ai-service.base-url=http://127.0.0.1:" + AiServiceStub.closedPort())
                .run(context -> assertThat(context).hasNotFailed());
    }
}
