package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceClient;
import dev.visualmemory.aiservice.AiServiceJobClient;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Builds the dedicated, bounded HTTP client for the ai-service.
 *
 * <ul>
 *   <li>The JDK {@link HttpClient} is built here explicitly, so its settings can be asserted
 *       deterministically and the timeout behavior verified by the tests is the production one.</li>
 *   <li>The connect timeout bounds connection setup; the read timeout is a deadline for the
 *       whole response (headers and body).</li>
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
    AiServiceHttp aiServiceHttp(RestClient.Builder restClientBuilder, HttpClient aiServiceHttpClient,
            AiServiceProperties properties) {
        return new AiServiceHttp(aiServiceRestClient(restClientBuilder, aiServiceHttpClient, properties));
    }

    @Bean
    AiServiceClient aiServiceClient(AiServiceHttp aiServiceHttp) {
        return new HttpAiServiceClient(aiServiceHttp);
    }

    @Bean
    AiServiceJobClient aiServiceJobClient(AiServiceHttp aiServiceHttp) {
        return new HttpAiServiceJobClient(aiServiceHttp);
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
                // By default every new connection asks for HTTP/2, which the ai-service does not speak.
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    private static ClientHttpRequestFactory requestFactory(HttpClient httpClient, Duration readTimeout) {
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        // Nothing the ai-service sends gets much smaller, and unpacking has failures of its own: Spring
        // unpacks before it hands over an answer, and at the read timeout it does so on a closed stream.
        requestFactory.enableCompression(false);
        return requestFactory;
    }
}
