package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceClient;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds the dedicated, bounded HTTP client for the ai-service.
 *
 * <ul>
 *   <li>The JDK {@link HttpClient} is built here explicitly, so its settings can be asserted
 *       deterministically and the timeout behavior verified by the tests is the production one.</li>
 *   <li>The connect timeout bounds connection setup; the read timeout is a deadline for the
 *       whole response (headers and body).</li>
 *   <li>Responses are decoded with Jackson's default mapper rather than the application-wide
 *       one, so the ai-service contract does not change with unrelated JSON settings.</li>
 *   <li>Creating the client opens no connection: the backend starts even when the ai-service is down.</li>
 *   <li>The {@link HttpClient} is a bean, so Spring closes it on shutdown.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AiServiceProperties.class)
public class AiServiceClientConfiguration {

    /**
     * The JDK client owns a selector thread and pooled connections. As a Spring bean it is
     * closed on shutdown: {@code close()} stops new requests and waits for in-flight ones, which
     * are themselves bounded by the read timeout.
     */
    @Bean(destroyMethod = "close")
    HttpClient aiServiceHttpClient(AiServiceProperties properties) {
        return httpClient(properties);
    }

    @Bean
    AiServiceClient aiServiceClient(RestClient.Builder restClientBuilder, HttpClient aiServiceHttpClient,
            AiServiceProperties properties) {
        return new HttpAiServiceClient(aiServiceRestClient(restClientBuilder, aiServiceHttpClient, properties),
                JsonMapper.shared());
    }

    static RestClient aiServiceRestClient(RestClient.Builder restClientBuilder, HttpClient httpClient,
            AiServiceProperties properties) {
        return restClientBuilder.clone()
                .baseUrl(properties.baseUri().toString())
                .requestFactory(requestFactory(httpClient, properties.readTimeout()))
                .build();
    }

    static HttpClient httpClient(AiServiceProperties properties) {
        return HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private static ClientHttpRequestFactory requestFactory(HttpClient httpClient, Duration readTimeout) {
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        return requestFactory;
    }
}
